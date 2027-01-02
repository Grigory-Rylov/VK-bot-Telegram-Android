package org.telegram.messenger.vk;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Minimal VK Bot API client (Bots Long Poll v2, history, documents, send). */
public final class VkApi {
    private static final String API_VERSION = "5.131";
    private static final int MAX_CALL_ATTEMPTS = 5;
    private static final long RETRY_BASE_DELAY_MS = 1000L;
    private static final long MIN_CALL_INTERVAL_MS = 400L;
    private static final Object RATE_LOCK = new Object();
    private static long nextCallAt;

    private final VkConfig.Account account;

    public VkApi(VkConfig.Account account) {
        this.account = account;
    }

    public Object call(String method, Map<String, String> params, boolean useUserToken) {
        Map<String, String> all = new LinkedHashMap<>();
        all.put("access_token", useUserToken && account.canSendAsUser() ? account.userToken : account.botToken);
        all.put("v", API_VERSION);
        if (params != null) all.putAll(params);
        String body = encode(all);
        for (int attempt = 1; attempt <= MAX_CALL_ATTEMPTS; attempt++) {
            awaitRateLimit();
            JSONObject json = requestJson(method, body, attempt);
            if (json == null) {
                if (attempt < MAX_CALL_ATTEMPTS) {
                    sleepQuietly(retryDelayMs(attempt));
                    continue;
                }
                return null;
            }
            if (json.has("error")) {
                JSONObject error = json.optJSONObject("error");
                int code = error == null ? 0 : error.optInt("error_code", 0);
                if ((code == 6 || code == 9) && attempt < MAX_CALL_ATTEMPTS) {
                    sleepQuietly(retryDelayMs(attempt));
                    continue;
                }
                FileLog.e("VkApi " + method + " error: " + json.opt("error"));
                return null;
            }
            if (!json.has("response")) return null;
            Object value = json.opt("response");
            return value == JSONObject.NULL ? null : value;
        }
        return null;
    }

    /** VK allows ~3 API calls per second per community token; space calls out and retry flood control. */
    private static void awaitRateLimit() {
        long sleep;
        synchronized (RATE_LOCK) {
            long now = System.currentTimeMillis();
            long slot = Math.max(now, nextCallAt);
            nextCallAt = slot + MIN_CALL_INTERVAL_MS;
            sleep = slot - now;
        }
        if (sleep > 0) {
            sleepQuietly(sleep);
        }
    }

    private static long retryDelayMs(int attempt) {
        return RETRY_BASE_DELAY_MS << (attempt - 1);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private JSONObject requestJson(String method, String body, int attempt) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(account.apiBase + "/" + method);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(15000 + (attempt - 1) * 5000);
            connection.setReadTimeout(30000 + (attempt - 1) * 15000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(bytes);
            }
            int code = connection.getResponseCode();
            InputStream stream = code >= 200 && code < 300 ? connection.getInputStream() : connection.getErrorStream();
            String response;
            try (InputStream in = stream) {
                response = in == null ? "" : readAll(in);
            }
            if (code < 200 || code >= 300) {
                FileLog.e("VkApi " + method + " HTTP " + code + ": " + response);
                return null;
            }
            return new JSONObject(response);
        } catch (Exception e) {
            FileLog.e("VkApi " + method + " failed", e);
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String encode(Map<String, String> params) {
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (builder.length() > 0) builder.append('&');
            builder.append(urlEncode(entry.getKey())).append('=').append(urlEncode(entry.getValue()));
        }
        return builder.toString();
    }

    private static String urlEncode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static String readAll(InputStream stream) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = stream.read(buffer)) >= 0) {
            out.write(buffer, 0, read);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    public List<VkModels.Message> getHistory(long peerId, int count) {
        return getHistory(peerId, count, 0L, 0);
    }

    /**
     * {@code startMessageId} anchors the window at a message (inclusive); {@code offset} moves the
     * start index (positive: older, negative: newer), matching Telegram's add_offset semantics.
     */
    public VkModels.Message getMessageById(long messageId) {
        List<VkModels.Message> messages = getMessagesByIds(java.util.Collections.singletonList(messageId));
        return messages.isEmpty() ? null : messages.get(0);
    }

    public List<VkModels.Message> getMessagesByIds(List<Long> messageIds) {
        List<VkModels.Message> result = new ArrayList<>();
        if (messageIds == null || messageIds.isEmpty()) return result;
        StringBuilder ids = new StringBuilder();
        for (int i = 0; i < messageIds.size(); i++) {
            if (i > 0) ids.append(',');
            ids.append(messageIds.get(i));
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("message_ids", ids.toString());
        Object response = call("messages.getById", params, false);
        if (!(response instanceof JSONObject)) return result;
        JSONArray items = ((JSONObject) response).optJSONArray("items");
        if (items == null) return result;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null) result.add(parseMessage(item, 0L));
        }
        return result;
    }

    public List<VkModels.Message> getHistory(long peerId, int count, long startMessageId, int offset) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("peer_id", Long.toString(peerId));
        params.put("count", Integer.toString(count));
        if (startMessageId > 0) params.put("start_message_id", Long.toString(startMessageId));
        if (offset != 0) params.put("offset", Integer.toString(offset));
        Object response = call("messages.getHistory", params, false);
        List<VkModels.Message> result = new ArrayList<>();
        if (!(response instanceof JSONObject)) return result;
        JSONArray items = ((JSONObject) response).optJSONArray("items");
        if (items == null) return result;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null) result.add(parseMessage(item, peerId));
        }
        // VK and Telegram both order history newest first.
        return result;
    }

    public List<VkModels.Conversation> getConversations(int count) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("count", Integer.toString(count));
        params.put("extended", "1");
        Object response = call("messages.getConversations", params, false);
        List<VkModels.Conversation> result = new ArrayList<>();
        if (!(response instanceof JSONObject)) return result;
        JSONArray items = ((JSONObject) response).optJSONArray("items");
        if (items == null) return result;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            JSONObject conversation = item.optJSONObject("conversation");
            if (conversation == null) continue;
            JSONObject peer = conversation.optJSONObject("peer");
            if (peer == null) continue;
            long peerId = peer.optLong("id", 0L);
            if (peerId == 0L) continue;
            JSONObject settings = conversation.optJSONObject("chat_settings");
            String title = settings == null ? "" : settings.optString("title", "");
            JSONObject photo = settings == null ? null : settings.optJSONObject("photo");
            String photoUrl = "";
            if (photo != null) {
                photoUrl = photo.optString("photo_200", "");
                if (photoUrl.isEmpty()) photoUrl = photo.optString("photo_100", "");
                if (photoUrl.isEmpty()) photoUrl = photo.optString("photo_50", "");
            }
            VkModels.Conversation parsed = new VkModels.Conversation();
            parsed.peerId = peerId;
            parsed.title = title;
            parsed.lastMessageId = conversation.optLong("last_message_id", 0L);
            parsed.lastMessageDate = conversation.optLong("timestamp", 0L);
            parsed.photoUrl = photoUrl;
            JSONObject lastMessage = item.optJSONObject("last_message");
            if (lastMessage != null) parsed.lastMessage = parseMessage(lastMessage, peerId);
            JSONObject currentKeyboard = conversation.optJSONObject("current_keyboard");
            if (currentKeyboard != null) parsed.currentKeyboard = parseKeyboard(currentKeyboard);
            result.add(parsed);
        }
        return result;
    }

    private VkModels.Message parseMessage(JSONObject obj, long fallbackPeerId) {
        VkModels.Message message = new VkModels.Message();
        message.id = obj.optLong("id");
        message.fromId = obj.optLong("from_id");
        message.peerId = obj.optLong("peer_id", fallbackPeerId);
        message.date = obj.optLong("date");
        message.text = unescapeHtml(obj.optString("text", ""));
        message.payload = obj.optString("payload", null);
        message.service = obj.has("action") && !obj.isNull("action");
        Object rawKeyboard = obj.opt("keyboard");
        if (rawKeyboard instanceof JSONObject) {
            message.keyboard = parseKeyboard((JSONObject) rawKeyboard);
        } else if (rawKeyboard instanceof String) {
            try {
                message.keyboard = parseKeyboard(new JSONObject((String) rawKeyboard));
            } catch (Exception ignored) {
            }
        }
        JSONArray attachments = obj.optJSONArray("attachments");
        if (attachments != null) {
            for (int i = 0; i < attachments.length(); i++) {
                JSONObject attachment = attachments.optJSONObject(i);
                if (attachment == null) continue;
                String type = attachment.optString("type");
                if ("doc".equals(type)) {
                    JSONObject doc = attachment.optJSONObject("doc");
                    if (doc != null) message.docs.add(parseDoc(doc));
                } else if ("photo".equals(type)) {
                    JSONObject photo = attachment.optJSONObject("photo");
                    if (photo != null) {
                        VkModels.Photo parsed = parsePhoto(photo);
                        if (parsed != null) message.photos.add(parsed);
                    }
                } else if ("audio_message".equals(type)) {
                    JSONObject audio = attachment.optJSONObject("audio_message");
                    if (audio != null) message.audioMessages.add(parseAudioMessage(audio));
                }
            }
        }
        return message;
    }

    private VkModels.Keyboard parseKeyboard(JSONObject obj) {
        VkModels.Keyboard keyboard = new VkModels.Keyboard();
        keyboard.oneTime = obj.optBoolean("one_time", false);
        keyboard.inline = obj.optBoolean("inline", false);
        keyboard.authorId = obj.optLong("author_id", 0L);
        JSONArray rows = obj.optJSONArray("buttons");
        if (rows == null) return keyboard;
        for (int i = 0; i < rows.length(); i++) {
            JSONArray row = rows.optJSONArray(i);
            if (row == null) continue;
            List<VkModels.KeyboardButton> buttons = new ArrayList<>();
            for (int j = 0; j < row.length(); j++) {
                JSONObject rawButton = row.optJSONObject(j);
                if (rawButton == null) continue;
                JSONObject action = rawButton.optJSONObject("action");
                if (action == null) continue;
                VkModels.KeyboardButton button = new VkModels.KeyboardButton();
                button.type = action.optString("type", "text");
                button.label = action.optString("label", "");
                button.payload = action.optString("payload", null);
                if (button.payload != null && button.payload.isEmpty()) button.payload = null;
                button.link = action.optString("link", null);
                button.color = rawButton.optString("color", "default");
                if ("open_app".equals(button.type)) {
                    long appId = action.optLong("app_id", 0L);
                    long ownerId = action.optLong("owner_id", 0L);
                    String hash = action.optString("hash", "");
                    if (appId > 0) {
                        StringBuilder link = new StringBuilder("https://vk.com/app").append(appId);
                        if (ownerId != 0) link.append('_').append(ownerId);
                        if (!hash.isEmpty()) link.append('#').append(hash);
                        button.link = link.toString();
                    }
                }
                buttons.add(button);
            }
            if (!buttons.isEmpty()) keyboard.rows.add(buttons);
        }
        return keyboard;
    }

    private VkModels.Doc parseDoc(JSONObject obj) {
        VkModels.Doc doc = new VkModels.Doc();
        doc.id = obj.optLong("id");
        doc.ownerId = obj.optLong("owner_id");
        doc.title = obj.optString("title", null);
        doc.accessKey = obj.optString("access_key", null);
        doc.url = obj.optString("url", null);
        doc.size = obj.optLong("size", 0L);
        doc.ext = obj.optString("ext", null);
        JSONObject preview = obj.optJSONObject("preview");
        JSONObject previewPhoto = preview != null ? preview.optJSONObject("photo") : null;
        JSONArray sizes = previewPhoto != null ? previewPhoto.optJSONArray("sizes") : null;
        if (sizes != null) {
            int bestArea = -1;
            String fallbackUrl = null;
            int fallbackWidth = 0;
            int fallbackHeight = 0;
            for (int i = 0; i < sizes.length(); i++) {
                JSONObject size = sizes.optJSONObject(i);
                if (size == null) continue;
                String src = size.optString("src", "");
                if (src.isEmpty()) continue;
                int width = size.optInt("width", 0);
                int height = size.optInt("height", 0);
                if (fallbackUrl == null || width > fallbackWidth) {
                    fallbackUrl = src;
                    fallbackWidth = width;
                    fallbackHeight = height;
                }
                int area = width * height;
                if (width <= 1280 && area > bestArea) {
                    bestArea = area;
                    doc.previewUrl = src;
                    doc.previewWidth = width;
                    doc.previewHeight = height;
                }
            }
            if (doc.previewUrl == null) {
                doc.previewUrl = fallbackUrl;
                doc.previewWidth = fallbackWidth;
                doc.previewHeight = fallbackHeight;
            }
        }
        return doc;
    }

    private VkModels.AudioMessage parseAudioMessage(JSONObject obj) {
        VkModels.AudioMessage audio = new VkModels.AudioMessage();
        audio.id = obj.optLong("id");
        audio.ownerId = obj.optLong("owner_id");
        audio.accessKey = obj.optString("access_key", null);
        audio.duration = obj.optInt("duration", 0);
        audio.linkOgg = obj.optString("link_ogg", null);
        audio.linkMp3 = obj.optString("link_mp3", null);
        JSONArray waveform = obj.optJSONArray("waveform");
        if (waveform != null) {
            for (int i = 0; i < waveform.length(); i++) {
                audio.waveform.add(waveform.optInt(i, 0));
            }
        }
        return audio;
    }

    private VkModels.Photo parsePhoto(JSONObject obj) {
        JSONArray sizes = obj.optJSONArray("sizes");
        if (sizes == null) return null;
        JSONObject best = null;
        int bestArea = -1;
        JSONObject smallest = null;
        int smallestWidth = Integer.MAX_VALUE;
        for (int i = 0; i < sizes.length(); i++) {
            JSONObject size = sizes.optJSONObject(i);
            if (size == null) continue;
            String url = size.optString("url");
            if (url.isEmpty()) continue;
            int width = size.optInt("width");
            int height = size.optInt("height");
            int area = width * height;
            if (width <= 1280 && area > bestArea) {
                best = size;
                bestArea = area;
            }
            if (width > 0 && width < smallestWidth) {
                smallest = size;
                smallestWidth = width;
            }
        }
        JSONObject chosen = best != null ? best : smallest;
        if (chosen == null) return null;
        VkModels.Photo photo = new VkModels.Photo();
        photo.id = obj.optLong("id");
        photo.ownerId = obj.optLong("owner_id");
        photo.url = chosen.optString("url");
        photo.width = chosen.optInt("width");
        photo.height = chosen.optInt("height");
        photo.accessKey = obj.optString("access_key", null);
        return photo;
    }

    public VkModels.LongPollServer getLongPollServer() {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("wait", "25");
        params.put("versions", "2");
        params.put("needed_updates", "message_new");
        Object response = call("messages.getLongPollServer", params, false);
        if (!(response instanceof JSONObject)) return null;
        JSONObject obj = (JSONObject) response;
        String server = obj.optString("server");
        String key = obj.optString("key");
        String ts = obj.optString("ts");
        if (server.isEmpty() || key.isEmpty() || ts.isEmpty()) return null;
        if (!server.startsWith("http://") && !server.startsWith("https://")) {
            server = "https://" + server;
        }
        return new VkModels.LongPollServer(server, key, ts);
    }

    public JSONObject longPoll(VkModels.LongPollServer server, int wait) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("key", server.key);
        params.put("ts", server.ts);
        params.put("act", "a_check");
        params.put("wait", Integer.toString(wait));
        HttpURLConnection connection = null;
        try {
            URL url = new URL(server.server);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(15000);
            connection.setReadTimeout((wait + 15) * 1000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            byte[] bytes = encode(params).getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(bytes);
            }
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) return null;
            String response = readAll(connection.getInputStream());
            JSONObject json = new JSONObject(response);
            if (json.has("failed")) return null;
            return json;
        } catch (Exception e) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    public Long sendMessage(long peerId, String text, String attachment, String payload) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("peer_id", Long.toString(peerId));
        params.put("random_id", Integer.toString((int) (System.currentTimeMillis() & 0x7fffffff)));
        if (text != null && !text.isEmpty()) params.put("message", text);
        if (attachment != null && !attachment.isEmpty()) params.put("attachment", attachment);
        if (payload != null && !payload.isEmpty()) params.put("payload", payload);
        Object response = call("messages.send", params, true);
        if (response == null) return null;
        if (response instanceof Number) return ((Number) response).longValue();
        if (response instanceof JSONObject) {
            long id = ((JSONObject) response).optLong("id", 0L);
            if (id != 0L) return id;
            return ((JSONObject) response).optLong("message_id", 0L);
        }
        return 0L;
    }

    public String uploadPhotoAttachment(long peerId, String fileName, byte[] data) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("peer_id", Long.toString(peerId));
        Object response = call("photos.getMessagesUploadServer", params, false);
        if (!(response instanceof JSONObject)) return null;
        String uploadUrl = ((JSONObject) response).optString("upload_url");
        if (uploadUrl.isEmpty()) return null;
        JSONObject uploaded = uploadFile(uploadUrl, fileName, data, guessImageMimeType(fileName, data));
        if (uploaded == null) return null;
        String photo = uploaded.optString("photo");
        String server = uploaded.optString("server");
        String hash = uploaded.optString("hash");
        if (photo.isEmpty() || server.isEmpty() || hash.isEmpty()) return null;

        Map<String, String> saveParams = new LinkedHashMap<>();
        saveParams.put("photo", photo);
        saveParams.put("server", server);
        saveParams.put("hash", hash);
        Object saved = call("photos.saveMessagesPhoto", saveParams, false);
        JSONObject photoObj = null;
        if (saved instanceof JSONArray) {
            JSONArray array = (JSONArray) saved;
            if (array.length() > 0) photoObj = array.optJSONObject(0);
        } else if (saved instanceof JSONObject) {
            photoObj = (JSONObject) saved;
        }
        if (photoObj == null) return null;
        long id = photoObj.optLong("id");
        long ownerId = photoObj.optLong("owner_id");
        if (id == 0L || ownerId == 0L) return null;
        String accessKey = photoObj.optString("access_key", "");
        return "photo" + ownerId + "_" + id + (accessKey.isEmpty() ? "" : "_" + accessKey);
    }

    public String uploadDocumentAttachment(long peerId, String fileName, byte[] data, String mimeType) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("peer_id", Long.toString(peerId));
        params.put("type", "doc");
        Object response = call("docs.getMessagesUploadServer", params, false);
        if (!(response instanceof JSONObject)) return null;
        String uploadUrl = ((JSONObject) response).optString("upload_url");
        if (uploadUrl.isEmpty()) return null;
        String uploadName = safeDocumentUploadName(fileName);
        String uploadMime = uploadName.equals(fileName) ? mimeType : "application/octet-stream";
        JSONObject uploaded = uploadFile(uploadUrl, uploadName, data, uploadMime);
        if (uploaded == null) return null;
        String file = uploaded.optString("file");
        if (file.isEmpty()) return null;

        Map<String, String> saveParams = new LinkedHashMap<>();
        saveParams.put("file", file);
        saveParams.put("title", fileName);
        Object saved = call("docs.save", saveParams, false);
        JSONObject docObj = null;
        if (saved instanceof JSONObject) {
            JSONObject obj = (JSONObject) saved;
            docObj = obj.optJSONObject("doc");
            if (docObj == null) docObj = obj;
        } else if (saved instanceof JSONArray) {
            JSONArray array = (JSONArray) saved;
            if (array.length() > 0) docObj = array.optJSONObject(0);
        }
        if (docObj == null) return null;
        long id = docObj.optLong("id");
        long ownerId = docObj.optLong("owner_id");
        if (id == 0L || ownerId == 0L) return null;
        String accessKey = docObj.optString("access_key", "");
        return "doc" + ownerId + "_" + id + (accessKey.isEmpty() ? "" : "_" + accessKey);
    }

    public String uploadAudioMessageAttachment(long peerId, String fileName, byte[] data, String mimeType) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("peer_id", Long.toString(peerId));
        params.put("type", "audio_message");
        Object response = call("docs.getMessagesUploadServer", params, false);
        if (!(response instanceof JSONObject)) return null;
        String uploadUrl = ((JSONObject) response).optString("upload_url");
        if (uploadUrl.isEmpty()) return null;
        JSONObject uploaded = uploadFile(uploadUrl, fileName, data, mimeType);
        if (uploaded == null) return null;
        String file = uploaded.optString("file");
        if (file.isEmpty()) return null;

        Map<String, String> saveParams = new LinkedHashMap<>();
        saveParams.put("file", file);
        Object saved = call("docs.save", saveParams, false);
        JSONObject audio = null;
        if (saved instanceof JSONObject) {
            audio = ((JSONObject) saved).optJSONObject("audio_message");
        } else if (saved instanceof JSONArray) {
            JSONArray array = (JSONArray) saved;
            if (array.length() > 0) {
                JSONObject obj = array.optJSONObject(0);
                if (obj != null) audio = obj.optJSONObject("audio_message");
            }
        }
        if (audio == null) return null;
        long id = audio.optLong("id");
        long ownerId = audio.optLong("owner_id");
        if (id == 0L || ownerId == 0L) return null;
        String accessKey = audio.optString("access_key", "");
        return "audio_message" + ownerId + "_" + id + (accessKey.isEmpty() ? "" : "_" + accessKey);
    }

    private static String safeDocumentUploadName(String fileName) {
        if (fileName == null || fileName.isEmpty()) return "file.txt";
        String lower = fileName.toLowerCase(Locale.ROOT);
        String ext = lower;
        int dot = lower.lastIndexOf('.');
        if (dot >= 0) ext = lower.substring(dot + 1);
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz") || lower.endsWith(".zip")
                || lower.endsWith(".rar") || lower.endsWith(".7z")
                || "html".equals(ext) || "htm".equals(ext) || "svg".equals(ext) || "js".equals(ext)
                || "mjs".equals(ext) || "php".equals(ext) || "asp".equals(ext) || "aspx".equals(ext)
                || "jsp".equals(ext) || "exe".equals(ext) || "bat".equals(ext) || "cmd".equals(ext)
                || "sh".equals(ext) || "py".equals(ext)) {
            return fileName + ".txt";
        }
        return fileName;
    }

    private JSONObject uploadFile(String uploadUrl, String fileName, byte[] data, String mimeType) {
        String safeName = fileName == null || fileName.isEmpty() ? "file" : fileName.replace("\"", "").replace("\r", "").replace("\n", "");
        String contentType = mimeType;
        if (contentType == null || contentType.isEmpty()) {
            contentType = URLConnection.guessContentTypeFromName(safeName);
        }
        if (contentType == null || contentType.isEmpty()) contentType = "application/octet-stream";
        for (int attempt = 1; attempt <= MAX_CALL_ATTEMPTS; attempt++) {
            JSONObject uploaded = uploadFileOnce(uploadUrl, safeName, contentType, data, attempt);
            if (uploaded != null) return uploaded;
            if (attempt < MAX_CALL_ATTEMPTS) {
                sleepQuietly(retryDelayMs(attempt));
            }
        }
        return null;
    }

    private JSONObject uploadFileOnce(String uploadUrl, String safeName, String contentType, byte[] data, int attempt) {
        HttpURLConnection connection = null;
        try {
            String boundary = "----vkbot" + System.currentTimeMillis();
            connection = (HttpURLConnection) new URL(uploadUrl).openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(15000 + (attempt - 1) * 5000);
            connection.setReadTimeout(60000 + (attempt - 1) * 15000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            connection.setRequestProperty("User-Agent", "VKAndroidApp/1.0");
            try (OutputStream out = connection.getOutputStream()) {
                out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(("Content-Disposition: form-data; name=\"file\"; filename=\"" + safeName + "\"\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(data);
                out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            }
            int code = connection.getResponseCode();
            InputStream stream = code >= 200 && code < 300 ? connection.getInputStream() : connection.getErrorStream();
            String response;
            try (InputStream in = stream) {
                response = in == null ? "" : readAll(in);
            }
            if (code < 200 || code >= 300) {
                FileLog.e("VkApi upload HTTP " + code + ": " + response);
                return null;
            }
            return new JSONObject(response);
        } catch (Exception e) {
            FileLog.e("VkApi upload failed", e);
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String guessImageMimeType(String fileName, byte[] data) {
        String lower = fileName == null ? "" : fileName.toLowerCase();
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        if (data != null && data.length >= 4
                && (data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G') {
            return "image/png";
        }
        return "image/jpeg";
    }

    public String getDocUrl(VkModels.Doc doc) {
        if (doc.url != null && !doc.url.isEmpty()) return doc.url;
        Map<String, String> params = new LinkedHashMap<>();
        params.put("docs", doc.ownerId + "_" + doc.id);
        if (doc.accessKey != null && !doc.accessKey.isEmpty()) params.put("access_key", doc.accessKey);
        Object response = call("docs.getById", params, false);
        JSONObject first = null;
        if (response instanceof JSONArray) {
            first = ((JSONArray) response).optJSONObject(0);
        } else if (response instanceof JSONObject) {
            JSONObject obj = (JSONObject) response;
            JSONArray items = obj.optJSONArray("items");
            if (items == null) items = obj.optJSONArray("docs");
            if (items != null) first = items.optJSONObject(0);
            else first = obj;
        }
        if (first == null) return null;
        String url = first.optString("url");
        return url.isEmpty() ? null : url;
    }

    public byte[] download(String url, String accessKey) {
        if (url == null || url.isEmpty()) return null;
        String fullUrl = url;
        if (accessKey != null && !accessKey.isEmpty() && !url.contains("access_key=")) {
            fullUrl += (url.contains("?") ? "&" : "?") + "access_key=" + urlEncode(accessKey);
        }
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(fullUrl).openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(60000);
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) return null;
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[16384];
                int read;
                while ((read = in.read(buffer)) >= 0) out.write(buffer, 0, read);
                return out.toByteArray();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    public static String unescapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&");
    }
}
