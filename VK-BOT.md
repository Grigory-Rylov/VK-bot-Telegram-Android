# VK Bot mode

This fork runs the real Telegram Android client UI (`DialogsActivity`, `ChatActivity`,
Telegram's native widget cells) against VK Bots Long Poll instead of Telegram MTProto.

## What works

- VK accounts from `vk.accounts` in `local.properties` are discovered via
  `messages.getConversations`; community chats with `peer_id >= 2000000002`
  become Telegram dialogs (the widget service chat `2000000001` is hidden but
  still polled for protocol messages).
- `messages.getLongPollServer` + `a_check` (Bots Long Poll v2) and a 3 s
  `messages.getHistory` fallback feed new messages into Telegram's update processor.
- `widget` / `widget_data` / `widget_query` / `widget_answer` protocol messages:
  - `*.widgethtml.tar.gz` is downloaded, unpacked, zlib-compressed and inserted as
    `TLRPC.TL_messageMediaWidget`, rendered by Telegram's own `WidgetMedia` / `twidget`.
  - widget requests are sent to the service chat `2000000001` as compact JSON
    (`{"i":"w<instance>-<id>","t":"q","q":"<query_id>","d":{...}}`); the gateway
    answers with `{"i":...,"t":"a","q":...,"d":{"text":"..."}}`.
  - `widget_data` updates the live widget through `WidgetMedia.onDataEdited`.
- Plain text messages render in Telegram chat bubbles; text can be sent back
  (`messages.send`; a user token is used when present, otherwise the bot token).
  Messages sent by the app carry `payload={"sender":"user"}` so the client can
  distinguish them from bot messages even though VK sends them as the community.
- Chat folders (dialog filters) work locally: created, edited, reordered and
  deleted folders are stored in the local database; the folder API requests are
  answered in-process and never hit the Telegram API (`VkBridge.handleLocalRequest`).
- VK document attachments download through the VK API inside `FileLoader`
  (`VkBridge.downloadDocument`): the chat bubble shows real progress, completion
  and cancellation state, and the downloaded file stays available locally.

## Sender marker (bot vs user)

VK always sends messages from the community token as `from_id=-<community_id>`.
The client marks its own outgoing messages at the transport level with VK's
`payload` field:

- app/user message: `payload={"sender":"user"}`
- bot message: `payload={"sender":"bot"}` (optional; when missing, the client
  falls back to `from_id > 0` for users and `from_id < 0` for communities)

`payload` is returned by `messages.getHistory`, so the marker survives reloads.
It is a service field and is not visible in the message text.

## Sending a widget through VK API

A widget message is a JSON manifest in `message` plus one document attachment
`doc<owner>_<id>`:

```json
{"type":"widget","widget":{
  "id":"vk-test-20261223","name":"VK Widget Test","version":1798009735,
  "archive":"vk-test.widgethtml.tar.gz",
  "width":0,"height":0,"allow_queries":true,"is_shared":false,
  "public_data":"{\"r\":1}","chat_data":"{\"n\":1}",
  "caption":"Тестовый виджет из VK"
}}
```

The archive is a `.tar.gz` with `index.html` (or the first `*.html`) at its root.
`width`/`height` 0 means auto-size; `version` must grow for an existing `id`;
`allow_queries: true` enables `TelegramWidget.request()` only when the client
has a `user_token` (`can_query` is false otherwise).

**VK upload quirk.** `docs.getMessagesUploadServer` rejects `.tar.gz`, `.gz` and
`.tgz` archives with `wrong_arch_file`. The working sequence is:

1. Pack `index.html` into `<name>.widgethtml.tar.gz`.
2. Upload the gzip bytes to `docs.getMessagesUploadServer` with multipart
   filename `<name>.widgethtml.tar.gz.txt` and `Content-Type: text/plain`.
3. Call `docs.save` with `file=<upload file>` and `title=<name>.widgethtml.tar.gz`.
   VK returns a document whose `title` is exactly `<name>.widgethtml.tar.gz`
   (`ext` will be `txt`; that is fine).
4. Call `messages.send` with `peer_id`, `message=<manifest JSON>`,
   `attachment=doc<owner>_<id>` and `random_id`.

The client matches the document by `widget.archive == doc.title` (or a title
ending in `.widgethtml.tar.gz` / `.tar.gz`), downloads it with its
`access_key`, gunzips the tar and renders `index.html`. Do not send `.tar.gz`
directly with `UploadAndSendDocument`: VK rejects it.

Use the helper script at repo root:

```bash
python3 scripts/vk-send-widget.py \
  --config ~/omp-vk-gateway/config.json \
  --html /path/to/index.html \
  --archive-name vk-test.widgethtml.tar.gz \
  --widget-id vk-test-20261223 \
  --caption "Тестовый виджет из VK"
```

`--dry-run` packs the archive and prints the manifest without calling VK.

## Configuration

`telegram-android/local.properties` (gitignored):

```properties
sdk.dir=/path/to/Android/Sdk
vk.accounts=[{"id":"omp","title":"OMP","bot_token":"...","peer_id":2000000002,"user_token":"...","api_base":"https://api.vk.com/method"}]
```

`user_token` is optional. Without it messages are sent with the community token and
widgets cannot send requests (`can_query` is false).

The current build uses the OMP community token (`group_id=238786465`) configured
in `local.properties` with `peer_id=2000000002`. The community layout is:

- `2000000001` - widget service chat (hidden from the dialog list, polled).
- `2000000002` / `2000000003` - omp#1 chat / reasoning.
- `2000000004` / `2000000005` - omp#2 chat / reasoning.
- `2000000006` / `2000000008` - omp#3 chat / reasoning.
- `2000000010` / `2000000011` - omp#4 chat / reasoning.

Each gateway uses the same community token but only handles its own chat pair
and the service chat (`instance_id`, `peer_id`, `thinking_peer_id` in
`config.local.json`). The service chat is hidden from the client dialog list but
still polled for compact widget protocol messages.

## Build

```bash
cd telegram-android
ANDROID_HOME=$HOME/Android/Sdk ./gradlew :TMessagesProj_App:assembleAfatDebug \
  -Pandroid.injected.build.abi=arm64-v8a \
  -Pandroid.injected.testOnly=false
# APK: TMessagesProj_App/build/intermediates/apk/afat/debug/app.apk
```

`-Pandroid.injected.build.abi` limits the native build to the chosen ABI (for the
Xiaomi Mi 9 use `arm64-v8a`; for the emulator use `x86_64`). Drop it for a full
multi-ABI build. `-Pandroid.injected.testOnly=false` removes `android:testOnly`
so `adb install` works without `-t`.

## Limits

- Photo/document attachments are currently shown as text/caption; they are not yet
  mapped to Telegram media/downloads.
- Sending with only a bot token sends as the community; a user token is required for
  real user-side sends. Widget requests work with the community token and use
  `payload={"sender":"user"}` to keep them distinguishable from bot messages.
- VK widgets are arbitrary HTML, not Telegram profile-1 widgets. `VkBridge.init`
  calls `WidgetMedia.relaxLimitsForVkWidgets()` (compat limits, 10 s CPU quota)
  so a large inline MQTT dashboard can boot; without it the engine stops the
  widget at 500 ms. The sandbox still has no network/WebSocket, so the
  server-status widget renders its UI but its MQTT connection stays offline.
