package org.telegram.messenger.vk;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Looper;
import android.text.TextUtils;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.RequestDelegateTimestamp;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.ChatActivity;
import org.telegram.utils.twidget.WidgetMedia;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bridges the VK Bot API into Telegram's account/dialog/message model so the
 * original Telegram UI (DialogsActivity, ChatActivity, widget cells) renders VK
 * chats and VK widget archives.
 */
public final class VkBridge {
    public static final int ACCOUNT = 0;
    private static final int CURRENT_USER_ID = 900000;
    private static final int DIALOG_ID_BASE = 100000;
    private static final long SERVICE_PEER_ID = 2000000001L;
    private static final long MIN_CHAT_PEER_ID = SERVICE_PEER_ID;
    private static final String USER_SENDER_PAYLOAD = "{\"sender\":\"user\"}";
    public static final String VK_CALLBACK_URL_PREFIX = "vkcb:";

    private static final class VkChat {
        final VkConfig.Account account;
        final VkApi api;
        final int index;
        final long peerId;
        final long dialogId;
        final boolean hidden;
        final TLRPC.TL_user botUser;
        volatile long lastSeenMessageId;
        volatile long lastMessageId;
        volatile long lastMessageDate;
        volatile VkModels.Message lastMessage;
        volatile boolean seenInitialized;
        VkModels.Keyboard currentKeyboard;
        String keyboardSignature = "";
        int keyboardMessageId;
        final Object lock = new Object();

        VkChat(VkConfig.Account account, int index, long peerId, TLRPC.TL_user botUser) {
            this.account = account;
            this.index = index;
            this.peerId = peerId;
            this.dialogId = dialogIdForPeer(peerId);
            this.hidden = peerId == SERVICE_PEER_ID;
            this.api = new VkApi(account);
            this.botUser = botUser;
        }
    }

    private static long dialogIdForPeer(long peerId) {
        long localId = peerId >= 2000000000L ? peerId - 2000000000L : peerId;
        return DIALOG_ID_BASE + (localId & 0x7FFFFFFFL);
    }

    private static final class LocalEcho {
        final VkChat chat;
        final TLRPC.TL_message message;
        final int localId;
        final long randomId;
        final String path;
        final String caption;
        final boolean asDocument;
        final boolean asVoice;
        final String mimeType;
        final String fileName;
        volatile boolean completed;

        LocalEcho(VkChat chat, TLRPC.TL_message message, String path, String caption,
                  boolean asDocument, boolean asVoice, String mimeType, String fileName) {
            this.chat = chat;
            this.message = message;
            this.localId = message.id;
            this.randomId = message.random_id;
            this.path = path;
            this.caption = caption;
            this.asDocument = asDocument;
            this.asVoice = asVoice;
            this.mimeType = mimeType;
            this.fileName = fileName;
        }
    }

    private static final class PendingQuery {
        final String queryId;
        final int messageId;
        final String widgetId;
        final Utilities.Callback2<TLRPC.TL_messages_botWidgetQueryAnswer, TLRPC.TL_error> done;
        final long createdAt;

        PendingQuery(String queryId, int messageId, String widgetId,
                     Utilities.Callback2<TLRPC.TL_messages_botWidgetQueryAnswer, TLRPC.TL_error> done) {
            this.queryId = queryId;
            this.messageId = messageId;
            this.widgetId = widgetId;
            this.done = done;
            this.createdAt = System.currentTimeMillis();
        }
    }

    private static volatile boolean initialized;
    private static volatile boolean pollingStarted;
    private static final List<VkChat> chats = new CopyOnWriteArrayList<>();
    private static final Map<Long, VkChat> chatsByDialog = new ConcurrentHashMap<>();
    private static final Map<Long, String> avatarUrls = new ConcurrentHashMap<>();
    private static final long VK_MEDIA_VOLUME_ID = 0x564B4D44L;
    private static final AtomicInteger vkMediaLocalId = new AtomicInteger(1);
    private static final Map<Integer, String> vkMediaUrls = new ConcurrentHashMap<>();
    private static final Map<Integer, String> vkPhotoUrlsByMessageId = new ConcurrentHashMap<>();
    private static final Set<Integer> pendingPhotoLookups = ConcurrentHashMap.newKeySet();
    private static final Set<Integer> attemptedImageDocUpgrades = ConcurrentHashMap.newKeySet();
    private static final Set<Integer> pendingImageDocUpgrades = ConcurrentHashMap.newKeySet();
    private static TLRPC.TL_user currentUser;
    private static final Set<Long> sentMessageIds = Collections.synchronizedSet(new HashSet<>());
    private static final Set<LocalEcho> activeEchoes = Collections.synchronizedSet(new HashSet<>());
    private static final Map<Long, TLRPC.Message> builtMessages = new ConcurrentHashMap<>();
    private static final Map<Long, VkModels.Doc> vkDocs = new ConcurrentHashMap<>();
    private static final Map<Long, VkChat> vkDocChats = new ConcurrentHashMap<>();
    private static final Set<Long> htmlArchiveDownloads = Collections.synchronizedSet(new HashSet<>());
    private static final String HTML_ARCHIVE_PREFS = "vk_html_archive";
    private static final Map<String, Long> widgetMessageIds = new ConcurrentHashMap<>();
    private static final Map<Integer, String> messageWidgetIds = new ConcurrentHashMap<>();
    private static final Map<Integer, String> serviceWidgetIds = new ConcurrentHashMap<>();
    private static final Map<String, Long> serviceWidgetMessageIds = new ConcurrentHashMap<>();
    private static final Map<String, PendingQuery> pendingQueries = new ConcurrentHashMap<>();

    private VkBridge() {
    }

    public static boolean isEnabled() {
        return VkConfig.isEnabled();
    }

    /**
     * Answers folder (dialog filter) requests locally so the Telegram UI works
     * without a Telegram connection: filters live in the local SQLite database
     * and never touch the Telegram API in VK bot mode.
     */
    public static boolean handleLocalRequest(TLObject object, RequestDelegate onComplete, RequestDelegateTimestamp onCompleteTimestamp) {
        if (!isEnabled() || object == null) {
            return false;
        }
        boolean filtersRequest = object instanceof TLRPC.TL_messages_updateDialogFilter
                || object instanceof TLRPC.TL_messages_updateDialogFiltersOrder
                || object instanceof TLRPC.TL_messages_toggleDialogFilterTags
                || object instanceof TLRPC.TL_messages_getSuggestedDialogFilters;
        if (!filtersRequest) {
            return false;
        }
        TLObject response = object instanceof TLRPC.TL_messages_getSuggestedDialogFilters ? null : new TLRPC.TL_boolTrue();
        Runnable deliver = () -> {
            if (onComplete != null) {
                onComplete.run(response, null);
            } else if (onCompleteTimestamp != null) {
                onCompleteTimestamp.run(response, null, 0);
            }
        };
        Utilities.stageQueue.postRunnable(deliver);
        return true;
    }

    public static String avatarUrlForUser(long userId) {
        return avatarUrls.get(userId);
    }

    public static boolean isVkMediaLocation(TLRPC.FileLocation location) {
        return location != null && location.volume_id == VK_MEDIA_VOLUME_ID;
    }

    public static String mediaUrlForLocation(TLRPC.FileLocation location) {
        if (location == null || location.volume_id != VK_MEDIA_VOLUME_ID) return null;
        String url = vkUrlFromReference(location.file_reference);
        if (url != null) return url;
        return vkMediaUrls.get(location.local_id);
    }

    public static String mediaUrlForPhoto(TLRPC.PhotoSize size, TLRPC.Photo photo) {
        if (photo != null) {
            String url = vkUrlFromReference(photo.file_reference);
            if (url != null) return url;
        }
        if (size != null && size.location != null && size.location.volume_id == VK_MEDIA_VOLUME_ID) {
            String url = vkUrlFromReference(size.location.file_reference);
            if (url != null) return url;
            url = vkMediaUrls.get(size.location.local_id);
            if (url != null) return url;
            if (photo != null && photo.id > 0 && photo.id <= Integer.MAX_VALUE) {
                int messageId = (int) photo.id;
                url = vkPhotoUrlsByMessageId.get(messageId);
                if (url != null) return url;
                resolvePhotoUrlAsync(messageId);
            }
        }
        return null;
    }

    private static String vkUrlFromReference(byte[] reference) {
        if (reference == null || reference.length < 8) return null;
        String value = new String(reference, StandardCharsets.UTF_8);
        return value.startsWith("http") ? value : null;
    }

    private static void resolvePhotoUrlAsync(int messageId) {
        if (!pendingPhotoLookups.add(messageId)) return;
        Utilities.globalQueue.postRunnable(() -> {
            try {
                VkModels.Message vm = null;
                for (VkConfig.Account account : VkConfig.accounts()) {
                    vm = new VkApi(account).getMessageById(messageId);
                    if (vm != null) break;
                }
                if (vm == null || vm.photos.isEmpty()) return;
                VkModels.Photo vkPhoto = vm.photos.get(0);
                if (vkPhoto.url == null || vkPhoto.url.isEmpty()) return;
                vkPhotoUrlsByMessageId.put(messageId, vkPhoto.url);
                VkChat chat = chatsByDialog.get(dialogIdForPeer(vm.peerId));
                if (chat == null) return;
                TLRPC.Message message = buildMessage(chat, vm);
                if (message != null && message.media instanceof TLRPC.TL_messageMediaPhoto) {
                    AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(ACCOUNT).postNotificationName(
                            NotificationCenter.updateMessageMedia, message));
                }
            } catch (Exception e) {
                FileLog.e("VkBridge photo url lookup failed", e);
            } finally {
                pendingPhotoLookups.remove(messageId);
            }
        });
    }

    public static void init() {
        if (initialized || !VkConfig.isEnabled()) return;
        WidgetMedia.relaxLimitsForVkWidgets();
        synchronized (VkBridge.class) {
            if (initialized) return;
            List<VkConfig.Account> accounts = VkConfig.accounts();
            chats.clear();
            chatsByDialog.clear();
            avatarUrls.clear();
            vkMediaUrls.clear();
            vkPhotoUrlsByMessageId.clear();
            pendingPhotoLookups.clear();
            attemptedImageDocUpgrades.clear();
            pendingImageDocUpgrades.clear();
            builtMessages.clear();
            widgetMessageIds.clear();
            messageWidgetIds.clear();
            serviceWidgetIds.clear();
            serviceWidgetMessageIds.clear();
            pendingQueries.clear();
            sentMessageIds.clear();

            currentUser = createUser(CURRENT_USER_ID, "VK", "User", "vkuser", false);
            for (VkConfig.Account account : accounts) {
                if (account.peerId < MIN_CHAT_PEER_ID) continue;
                long dialogId = dialogIdForPeer(account.peerId);
                TLRPC.TL_user bot = createUser(dialogId, account.title, "", "vkbot", true);
                int index = (int) (account.peerId - 2000000000L);
                VkChat chat = new VkChat(account, index, account.peerId, bot);
                chats.add(chat);
                chatsByDialog.put(chat.dialogId, chat);
            }

            UserConfig.getInstance(ACCOUNT).setCurrentUser(currentUser);
            MessagesController controller = MessagesController.getInstance(ACCOUNT);
            ArrayList<TLRPC.User> users = new ArrayList<>();
            users.add(currentUser);
            for (VkChat chat : chats) users.add(chat.botUser);
            controller.putUsers(users, true);

            initialized = true;
        }
    }

    private static TLRPC.TL_user createUser(long id, String first, String last, String username, boolean bot) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = id;
        user.first_name = first == null ? "" : first;
        user.last_name = last == null ? "" : last;
        user.username = username == null ? "" : username;
        user.phone = "";
        user.bot = bot;
        user.flags = 0;
        user.flags = TLObject.setFlag(user.flags, TLObject.FLAG_1, !user.first_name.isEmpty());
        user.flags = TLObject.setFlag(user.flags, TLObject.FLAG_2, !user.last_name.isEmpty());
        user.flags = TLObject.setFlag(user.flags, TLObject.FLAG_3, !user.username.isEmpty());
        user.flags = TLObject.setFlag(user.flags, TLObject.FLAG_4, true);
        user.flags = TLObject.setFlag(user.flags, TLObject.FLAG_14, bot);
        return user;
    }

    private static TLRPC.TL_peerUser peerUser(long userId) {
        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
        peer.user_id = userId;
        return peer;
    }

    private static VkChat chatForDialog(long dialogId) {
        return chatsByDialog.get(dialogId);
    }

    public static boolean isVkDialog(long dialogId) {
        return chatForDialog(dialogId) != null;
    }

    /** Paired reasoning chat: matched by "<name> chat" -> "<name> reasoning", falling back to dialog id + 1. */
    public static long reasoningDialogIdFor(long dialogId) {
        VkChat chat = chatsByDialog.get(dialogId);
        if (chat == null || chat.hidden) return 0;
        String title = chat.botUser != null ? chat.botUser.first_name : null;
        if (title != null) {
            title = title.trim();
            if (title.endsWith(" chat")) {
                String reasoningTitle = title.substring(0, title.length() - " chat".length()).trim() + " reasoning";
                for (VkChat candidate : chats) {
                    if (candidate.hidden || candidate.botUser == null) continue;
                    if (reasoningTitle.equals(candidate.botUser.first_name.trim())) return candidate.dialogId;
                }
                return 0;
            }
        }
        if ((dialogId & 1L) != 0) return 0;
        long next = dialogId + 1;
        VkChat nextChat = chatsByDialog.get(next);
        return nextChat != null && !nextChat.hidden ? next : 0;
    }

    private static TLRPC.Message buildMessage(VkChat chat, VkModels.Message vm) {
        if (vm.service) return null;
        TLRPC.Message cached = builtMessages.get(vm.id);
        if (cached != null) return cached;

        VkWidgetProtocol protocol = VkWidgetProtocol.parse(vm.text);
        TLRPC.TL_messageMediaWidget widgetMedia = null;
        if (protocol instanceof VkWidgetProtocol.WidgetManifest) {
            widgetMedia = buildWidgetMedia(chat, (VkWidgetProtocol.WidgetManifest) protocol, vm);
            if (widgetMedia == null) return null;
        } else if (protocol instanceof VkWidgetProtocol.Plain) {
            // plain text (attachments are handled below)
        } else {
            // widget_data / widget_answer / widget_query are protocol messages, not chat bubbles
            return null;
        }

        boolean out = VkMessageDirection.isOutgoing(vm.payload, vm.fromId, sentMessageIds.contains(vm.id));
        TLRPC.TL_message msg = new TLRPC.TL_message();
        msg.id = (int) vm.id;
        msg.from_id = peerUser(out ? CURRENT_USER_ID : chat.dialogId);
        msg.peer_id = peerUser(chat.dialogId);
        msg.dialog_id = chat.dialogId;
        msg.date = (int) vm.date;
        msg.out = out;
        msg.unread = false;
        msg.media_unread = false;
        msg.message = "";
        msg.media = new TLRPC.TL_messageMediaEmpty();
        msg.flags = 0;
        msg.flags = TLObject.setFlag(msg.flags, TLObject.FLAG_1, out);
        msg.flags = TLObject.setFlag(msg.flags, TLObject.FLAG_8, true);
        msg.realId = (int) vm.id;

        if (widgetMedia != null) {
            msg.media = widgetMedia;
            msg.flags = TLObject.setFlag(msg.flags, TLObject.FLAG_9, true);
            VkWidgetProtocol.WidgetManifest manifest = (VkWidgetProtocol.WidgetManifest) protocol;
            msg.message = manifest.caption != null ? manifest.caption : "";
        } else if (!vm.photos.isEmpty() && vm.photos.get(0).url != null && !vm.photos.get(0).url.isEmpty()) {
            VkModels.Photo vkPhoto = vm.photos.get(0);
            msg.media = buildPhotoMedia(vm.id, vm.date, vkPhoto.url, vkPhoto.width, vkPhoto.height);
            msg.flags = TLObject.setFlag(msg.flags, TLObject.FLAG_9, true);
            msg.message = vm.text == null ? "" : vm.text;
        } else if (!vm.audioMessages.isEmpty()) {
            VkModels.AudioMessage vkAudio = vm.audioMessages.get(0);
            TLRPC.TL_document document = new TLRPC.TL_document();
            document.id = vkAudio.id;
            document.access_hash = 0;
            document.file_reference = new byte[0];
            document.dc_id = 1;
            document.size = 0;
            document.mime_type = "audio/ogg";
            document.file_name = "voice.ogg";
            document.attributes = new ArrayList<>();
            TLRPC.TL_documentAttributeAudio audio = new TLRPC.TL_documentAttributeAudio();
            audio.voice = true;
            audio.duration = vkAudio.duration;
            if (!vkAudio.waveform.isEmpty()) {
                byte[] waveform = new byte[vkAudio.waveform.size()];
                for (int i = 0; i < waveform.length; i++) {
                    waveform[i] = (byte) (int) vkAudio.waveform.get(i);
                }
                audio.waveform = waveform;
                audio.flags = TLObject.setFlag(audio.flags, TLObject.FLAG_2, true);
            }
            document.attributes.add(audio);
            TLRPC.TL_documentAttributeFilename filename = new TLRPC.TL_documentAttributeFilename();
            filename.file_name = "voice.ogg";
            document.attributes.add(filename);
            String localPath = downloadVoiceFile(vkAudio);
            if (localPath != null) document.localPath = localPath;
            TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
            media.document = document;
            msg.media = media;
            msg.flags = TLObject.setFlag(msg.flags, TLObject.FLAG_9, true);
            msg.message = vm.text == null ? "" : vm.text;
        } else if (!vm.docs.isEmpty() && vm.docs.get(0).title != null) {
            VkModels.Doc vkDoc = vm.docs.get(0);
            if (vkDoc.previewUrl != null && !vkDoc.previewUrl.isEmpty() && isImageDocName(vkDoc.title)) {
                msg.media = buildPhotoMedia(vm.id, vm.date, vkDoc.previewUrl, vkDoc.previewWidth, vkDoc.previewHeight);
                msg.flags = TLObject.setFlag(msg.flags, TLObject.FLAG_9, true);
                msg.message = vm.text == null ? "" : vm.text;
            } else {
                TLRPC.TL_document document = new TLRPC.TL_document();
                document.id = vkDoc.id;
                document.access_hash = 0;
                document.file_reference = new byte[0];
                document.dc_id = 1;
                document.size = vkDoc.size;
                document.file_name = vkDoc.title;
                document.mime_type = guessMimeType(vkDoc.title);
                document.attributes = new ArrayList<>();
                TLRPC.TL_documentAttributeFilename filename = new TLRPC.TL_documentAttributeFilename();
                filename.file_name = vkDoc.title;
                document.attributes.add(filename);
                vkDocs.put(vkDoc.id, vkDoc);
                vkDocChats.put(vkDoc.id, chat);
                TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
                media.document = document;
                msg.media = media;
                msg.flags = TLObject.setFlag(msg.flags, TLObject.FLAG_9, true);
                msg.message = vm.text == null ? "" : vm.text;
            }
        } else {
            String text = vm.text;
            msg.message = text == null ? "" : text;
        }
        if (vm.keyboard != null) {
            TLRPC.ReplyMarkup markup = buildReplyMarkup(vm.keyboard);
            if (markup != null) {
                msg.reply_markup = markup;
                msg.flags = TLObject.setFlag(msg.flags, TLObject.FLAG_6, true);
            }
        }
        builtMessages.put(vm.id, msg);
        return msg;
    }

    private static TLRPC.TL_messageMediaPhoto buildPhotoMedia(long messageId, long date, String url, int width, int height) {
        TLRPC.TL_photo photo = new TLRPC.TL_photo();
        photo.id = messageId;
        photo.access_hash = 0;
        photo.file_reference = url.getBytes(StandardCharsets.UTF_8);
        photo.date = (int) date;
        photo.dc_id = 1;
        photo.sizes = new ArrayList<>();
        TLRPC.TL_photoSize size = new TLRPC.TL_photoSize();
        size.type = "x";
        size.w = width > 0 ? width : 1;
        size.h = height > 0 ? height : 1;
        size.size = 0;
        TLRPC.TL_fileLocationToBeDeprecated location = new TLRPC.TL_fileLocationToBeDeprecated();
        location.volume_id = VK_MEDIA_VOLUME_ID;
        location.local_id = vkMediaLocalId.getAndIncrement();
        location.secret = 0;
        location.dc_id = 1;
        size.location = location;
        photo.sizes.add(size);
        vkMediaUrls.put(location.local_id, url);
        vkPhotoUrlsByMessageId.put((int) messageId, url);
        TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
        media.photo = photo;
        return media;
    }

    private static boolean isImageDocName(String name) {
        if (name == null) return false;
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return false;
        String ext = name.substring(dot + 1).toLowerCase(java.util.Locale.US);
        return "png".equals(ext) || "jpg".equals(ext) || "jpeg".equals(ext) || "webp".equals(ext) || "bmp".equals(ext);
    }

    /** Upgrades cached VK image documents (sent as doc attachments) into photo messages. */
    public static void upgradeImageDocs(long dialogId, List<TLRPC.Message> messages) {
        if (messages == null || messages.isEmpty()) return;
        List<Long> ids = new ArrayList<>();
        for (TLRPC.Message message : messages) {
            if (message == null || message.id <= 0) continue;
            if (!(message.media instanceof TLRPC.TL_messageMediaDocument)) continue;
            TLRPC.Document document = message.media.document;
            if (document == null || !isImageDocName(document.file_name)) continue;
            if (!attemptedImageDocUpgrades.contains(message.id) && pendingImageDocUpgrades.add(message.id)) {
                ids.add((long) message.id);
            }
        }
        if (ids.isEmpty()) return;
        Utilities.globalQueue.postRunnable(() -> {
            try {
                List<VkModels.Message> fetched = null;
                for (VkConfig.Account account : VkConfig.accounts()) {
                    fetched = new VkApi(account).getMessagesByIds(ids);
                    if (fetched != null && !fetched.isEmpty()) break;
                }
                if (fetched == null || fetched.isEmpty()) return;
                List<TLRPC.Message> upgraded = new ArrayList<>();
                for (VkModels.Message vm : fetched) {
                    if (vm == null) continue;
                    attemptedImageDocUpgrades.add((int) vm.id);
                    VkChat chat = chatsByDialog.get(dialogIdForPeer(vm.peerId));
                    if (chat == null) continue;
                    TLRPC.Message built = buildMessage(chat, vm);
                    if (built != null && built.media instanceof TLRPC.TL_messageMediaPhoto) {
                        upgraded.add(built);
                    }
                }
                if (upgraded.isEmpty()) return;
                for (TLRPC.Message message : upgraded) {
                    AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(ACCOUNT).postNotificationName(
                            NotificationCenter.updateMessageMedia, message));
                }
                TLRPC.TL_messages_messages persist = new TLRPC.TL_messages_messages();
                persist.messages.addAll(upgraded);
                VkChat chat = chatsByDialog.get(dialogId);
                if (chat != null) {
                    persist.users.add(currentUser);
                    persist.users.add(chat.botUser);
                }
                MessagesStorage.getInstance(ACCOUNT).putMessages(persist, dialogId, -2, 0, false, 0, 0);
            } catch (Exception e) {
                FileLog.e("VkBridge image doc upgrade failed", e);
            } finally {
                for (Long id : ids) pendingImageDocUpgrades.remove(id.intValue());
            }
        });
    }

    private static TLRPC.ReplyMarkup buildReplyMarkup(VkModels.Keyboard keyboard) {
        if (keyboard == null || keyboard.rows.isEmpty()) return null;
        if (keyboard.inline) {
            TLRPC.TL_replyInlineMarkup markup = new TLRPC.TL_replyInlineMarkup();
            for (List<VkModels.KeyboardButton> row : keyboard.rows) {
                TL_keyboard.KeyboardInlineButtonRow buttonRow = new TL_keyboard.TL_keyboardInlineButtonRow();
                for (VkModels.KeyboardButton source : row) {
                    TL_keyboard.TL_keyboardInlineButton button = new TL_keyboard.TL_keyboardInlineButton();
                    button.text = source.label;
                    button.type = keyboardInlineButtonType(source);
                    button.style = keyboardButtonStyle(source.color);
                    buttonRow.buttons.add(button);
                }
                if (!buttonRow.buttons.isEmpty()) markup.rows.add(buttonRow);
            }
            return markup.rows.isEmpty() ? null : markup;
        }
        TLRPC.TL_replyKeyboardMarkup markup = new TLRPC.TL_replyKeyboardMarkup();
        markup.resize = true;
        markup.single_use = keyboard.oneTime;
        markup.is_persistent = !keyboard.oneTime;
        for (List<VkModels.KeyboardButton> row : keyboard.rows) {
            TL_keyboard.KeyboardButtonRow buttonRow = new TL_keyboard.KeyboardButtonRow();
            for (VkModels.KeyboardButton source : row) {
                TL_keyboard.TL_keyboardButton button = new TL_keyboard.TL_keyboardButton();
                button.text = source.label;
                button.type = keyboardReplyButtonType(source);
                button.style = keyboardButtonStyle(source.color);
                buttonRow.buttons.add(button);
            }
            if (!buttonRow.buttons.isEmpty()) markup.rows.add(buttonRow);
        }
        return markup.rows.isEmpty() ? null : markup;
    }

    private static TL_keyboard.InlineButtonType keyboardInlineButtonType(VkModels.KeyboardButton source) {
        if ("open_link".equals(source.type) && source.link != null && !source.link.isEmpty()) {
            TL_keyboard.TL_inlineButtonTypeUrl url = new TL_keyboard.TL_inlineButtonTypeUrl();
            url.url = source.link;
            return url;
        }
        TL_keyboard.TL_inlineButtonTypeCallback callback = new TL_keyboard.TL_inlineButtonTypeCallback();
        String data = source.payload != null && !source.payload.isEmpty() ? source.payload : source.label;
        callback.data = data.getBytes(StandardCharsets.UTF_8);
        return callback;
    }

    private static TL_keyboard.ButtonType keyboardReplyButtonType(VkModels.KeyboardButton source) {
        if ("text".equals(source.type)) {
            return new TL_keyboard.TL_buttonTypeDefault();
        }
        if ("open_link".equals(source.type) && source.link != null && !source.link.isEmpty()) {
            TL_keyboard.TL_buttonTypeSimpleWebView webView = new TL_keyboard.TL_buttonTypeSimpleWebView();
            webView.url = source.link;
            return webView;
        }
        String data = source.payload != null && !source.payload.isEmpty() ? source.payload : source.label;
        if (data != null && !data.isEmpty()) {
            TL_keyboard.TL_buttonTypeSimpleWebView webView = new TL_keyboard.TL_buttonTypeSimpleWebView();
            webView.url = VK_CALLBACK_URL_PREFIX + data;
            return webView;
        }
        return new TL_keyboard.TL_buttonTypeDefault();
    }

    private static TL_keyboard.KeyboardButtonStyle keyboardButtonStyle(String color) {
        TL_keyboard.KeyboardButtonStyle style = new TL_keyboard.KeyboardButtonStyle();
        if ("primary".equals(color)) {
            style.bg_primary = true;
        } else if ("negative".equals(color)) {
            style.bg_danger = true;
        } else if ("positive".equals(color)) {
            style.bg_success = true;
        } else {
            return null;
        }
        return style;
    }

    /** Presses a VK keyboard button: sends the label as a user message carrying the button payload. */
    public static boolean pressKeyboardButton(int account, long dialogId, String label, String payload) {
        if (account != ACCOUNT) return false;
        VkChat chat = chatForDialog(dialogId);
        if (chat == null) return false;
        String text = label != null && !label.isEmpty() ? label : (payload != null ? payload : "");
        if (text.isEmpty()) return false;
        String wirePayload = userPayloadWithCallback(payload);
        LocalEcho echo = addLocalEcho(chat, text, null, null, text, false, false, null, null);
        Utilities.globalQueue.postRunnable(() -> {
            Long sentId = chat.api.sendMessage(chat.peerId, text, null, wirePayload);
            if (sentId == null) {
                failLocalEcho(echo);
                return;
            }
            if (sentId > 0) sentMessageIds.add(sentId);
            finishLocalEcho(echo, sentId);
        });
        return true;
    }

    private static String userPayloadWithCallback(String payload) {
        if (payload == null || payload.isEmpty()) return USER_SENDER_PAYLOAD;
        try {
            JSONObject object = new JSONObject(payload);
            object.put("sender", "user");
            return object.toString();
        } catch (Exception e) {
            return USER_SENDER_PAYLOAD;
        }
    }

    private static TLRPC.Message buildPlaceholderMessage(VkChat chat) {
        TLRPC.TL_message msg = new TLRPC.TL_message();
        msg.id = chat.lastSeenMessageId > 0 ? (int) chat.lastSeenMessageId : (int) (System.currentTimeMillis() / 1000L);
        msg.from_id = peerUser(chat.dialogId);
        msg.peer_id = peerUser(chat.dialogId);
        msg.dialog_id = chat.dialogId;
        msg.date = chat.lastMessageDate > 0 ? (int) chat.lastMessageDate : (int) (System.currentTimeMillis() / 1000L);
        msg.out = false;
        msg.message = "";
        msg.media = new TLRPC.TL_messageMediaEmpty();
        msg.flags = 0;
        msg.flags = TLObject.setFlag(msg.flags, TLObject.FLAG_8, true);
        msg.realId = msg.id;
        return msg;
    }

    private static TLRPC.TL_messageMediaWidget buildWidgetMedia(VkChat chat, VkWidgetProtocol.WidgetManifest manifest, VkModels.Message vm) {
        VkModels.Doc archive = null;
        for (VkModels.Doc doc : vm.docs) {
            String title = doc.title == null ? "" : doc.title;
            if (manifest.archive != null && manifest.archive.equals(title)) {
                archive = doc;
                break;
            }
            if (archive == null && (title.endsWith(".widgethtml.tar.gz") || title.endsWith(".tar.gz"))) {
                archive = doc;
            }
        }
        if (archive == null && !vm.docs.isEmpty()) archive = vm.docs.get(0);
        if (archive == null) return null;
        String url = chat.api.getDocUrl(archive);
        if (url == null) return null;
        byte[] bytes = chat.api.download(url, archive.accessKey);
        if (bytes == null) return null;
        String html;
        try {
            html = VkWidgetArchive.extractHtml(bytes);
        } catch (Exception e) {
            FileLog.e("VkBridge: cannot unpack widget archive", e);
            return null;
        }
        TLRPC.TL_messageMediaWidget media = new TLRPC.TL_messageMediaWidget();
        media.width = manifest.width;
        media.height = manifest.height;
        media.payload = VkWidgetArchive.compressHtml(html);
        media.can_query = manifest.allowQueries && chat.account.canSendMessages();
        media.background_query = false;
        media.is_copy = false;
        media.public_data = manifest.publicData;
        media.chat_data = manifest.chatData;
        media.public_data_hash = dataHash(manifest.publicData);
        media.widget_id = manifest.isShared ? manifest.id.hashCode() : 0;
        widgetMessageIds.put(manifest.id, vm.id);
        messageWidgetIds.put((int) vm.id, manifest.id);
        String serviceWidgetId = serviceWidgetIdForChat(chat, manifest.id, vm.id);
        serviceWidgetIds.put((int) vm.id, serviceWidgetId);
        serviceWidgetMessageIds.put(serviceWidgetId, vm.id);
        return media;
    }

    private static String guessMimeType(String fileName) {
        if (fileName == null) return "application/octet-stream";
        String lower = fileName.toLowerCase();
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".txt")) return "text/plain";
        if (lower.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    private static long dataHash(String data) {
        if (data == null || data.isEmpty()) return 0;
        return (long) java.util.Arrays.hashCode(data.getBytes(StandardCharsets.UTF_8));
    }

    private static void handleProtocol(VkChat chat, VkModels.Message vm, VkWidgetProtocol protocol) {
        if (protocol instanceof VkWidgetProtocol.WidgetData) {
            VkWidgetProtocol.WidgetData data = (VkWidgetProtocol.WidgetData) protocol;
            Long messageId = widgetMessageIds.get(data.widgetId);
            if (messageId == null) messageId = serviceWidgetMessageIds.get(data.widgetId);
            if (messageId != null) {
                int msgId = messageId.intValue();
                AndroidUtilities.runOnUIThread(() -> WidgetMedia.onDataEdited(
                        ACCOUNT,
                        chat.dialogId,
                        msgId,
                        data.hasPublicData ? data.publicData : null,
                        dataHash(data.publicData),
                        data.hasChatData ? data.chatData : null));
            }
        } else if (protocol instanceof VkWidgetProtocol.WidgetAnswer) {
            VkWidgetProtocol.WidgetAnswer answer = (VkWidgetProtocol.WidgetAnswer) protocol;
            PendingQuery pending = pendingQueries.get(answer.queryId);
            if (pending != null) {
                if (answer.widgetId != null && !answer.widgetId.isEmpty()
                        && pending.widgetId != null && !pending.widgetId.equals(answer.widgetId)) {
                    return;
                }
                pendingQueries.remove(answer.queryId);
                TLRPC.TL_messages_botWidgetQueryAnswer result = new TLRPC.TL_messages_botWidgetQueryAnswer();
                result.result = answer.data == null ? "" : answer.data;
                AndroidUtilities.runOnUIThread(() -> pending.done.run(result, null));
            }
        }
    }

    /** Loads a history window, newest first. {@code advanceLastSeen} is false for preview-only reads. */
    private static List<TLRPC.Message> fetchChatHistory(VkChat chat, int count, long startMessageId, int offset,
                                                       boolean processProtocol, boolean advanceLastSeen) {
        synchronized (chat.lock) {
            List<VkModels.Message> history = chat.api.getHistory(chat.peerId, count, startMessageId, offset);
            List<TLRPC.Message> result = new ArrayList<>();
            long maxId = chat.lastSeenMessageId;
            for (VkModels.Message vm : history) {
                VkWidgetProtocol protocol = VkWidgetProtocol.parse(vm.text);
                if (processProtocol) handleProtocol(chat, vm, protocol);
                TLRPC.Message msg = buildMessage(chat, vm);
                if (msg != null) result.add(msg);
                if (vm.id > maxId) maxId = vm.id;
            }
            if (advanceLastSeen) chat.lastSeenMessageId = maxId;
            return result;
        }
    }

    private static boolean refreshConversations() {
        Map<Long, VkChat> discovered = new TreeMap<>();
        Map<Long, String> discoveredAvatars = new TreeMap<>();
        for (VkConfig.Account account : VkConfig.accounts()) {
            VkApi api = new VkApi(account);
            List<VkModels.Conversation> conversations = api.getConversations(100);
            for (VkModels.Conversation conversation : conversations) {
                if (conversation.peerId < MIN_CHAT_PEER_ID) continue;
                if (discovered.containsKey(conversation.peerId)) continue;
                long dialogId = dialogIdForPeer(conversation.peerId);
                String title = conversation.title == null || conversation.title.isEmpty()
                        ? account.title : conversation.title;
                VkChat existing = chatsByDialog.get(dialogId);
                VkChat chat;
                if (existing != null && existing.peerId == conversation.peerId && existing.account.id.equals(account.id)) {
                    chat = existing;
                    if (chat.botUser != null) chat.botUser.first_name = title;
                    updateChatKeyboard(chat, conversation.currentKeyboard);
                } else {
                    TLRPC.TL_user bot = createUser(dialogId, title, "", "vkbot", true);
                    int index = (int) (conversation.peerId - 2000000000L);
                    chat = new VkChat(account, index, conversation.peerId, bot);
                    chat.currentKeyboard = conversation.currentKeyboard;
                    chat.keyboardSignature = keyboardSignature(conversation.currentKeyboard);
                }
                if (!chat.seenInitialized) {
                    chat.lastSeenMessageId = conversation.lastMessageId;
                    chat.seenInitialized = true;
                }
                chat.lastMessageId = conversation.lastMessageId;
                chat.lastMessageDate = conversation.lastMessageDate;
                chat.lastMessage = conversation.lastMessage;
                discovered.put(conversation.peerId, chat);
                if (conversation.photoUrl != null && !conversation.photoUrl.isEmpty()) {
                    discoveredAvatars.put(dialogId, conversation.photoUrl);
                }
            }
        }
        if (discovered.isEmpty()) return false;
        chats.clear();
        chatsByDialog.clear();
        avatarUrls.clear();
        avatarUrls.putAll(discoveredAvatars);
        for (VkChat chat : discovered.values()) {
            chats.add(chat);
            chatsByDialog.put(chat.dialogId, chat);
        }
        ArrayList<TLRPC.User> users = new ArrayList<>();
        users.add(currentUser);
        for (VkChat chat : chats) users.add(chat.botUser);
        AndroidUtilities.runOnUIThread(() -> MessagesController.getInstance(ACCOUNT).putUsers(users, true));
        return true;
    }

    /** Synthetic bot-keyboard message backed by the VK conversation's current_keyboard. */
    public static TLRPC.Message botKeyboardMessage(long dialogId) {
        VkChat chat = chatForDialog(dialogId);
        if (chat == null) return null;
        synchronized (chat.lock) {
            if (chat.currentKeyboard == null || chat.currentKeyboard.inline || chat.currentKeyboard.rows.isEmpty()) {
                return null;
            }
            if (chat.keyboardMessageId == 0) {
                chat.keyboardMessageId = (int) (System.currentTimeMillis() & 0x7fffffff);
            }
            TLRPC.TL_message msg = new TLRPC.TL_message();
            msg.id = chat.keyboardMessageId;
            msg.from_id = peerUser(chat.dialogId);
            msg.peer_id = peerUser(chat.dialogId);
            msg.dialog_id = chat.dialogId;
            msg.date = (int) (System.currentTimeMillis() / 1000L);
            msg.out = false;
            msg.unread = false;
            msg.media = new TLRPC.TL_messageMediaEmpty();
            msg.message = "";
            msg.reply_markup = buildReplyMarkup(chat.currentKeyboard);
            msg.flags = TLObject.setFlag(msg.flags, TLObject.FLAG_6, msg.reply_markup != null);
            return msg;
        }
    }

    private static String keyboardSignature(VkModels.Keyboard keyboard) {
        if (keyboard == null) return "";
        StringBuilder builder = new StringBuilder();
        builder.append(keyboard.oneTime ? '1' : '0').append(keyboard.inline ? '1' : '0');
        for (List<VkModels.KeyboardButton> row : keyboard.rows) {
            builder.append('|');
            for (VkModels.KeyboardButton button : row) {
                builder.append(button.type).append(',')
                        .append(button.label).append(',')
                        .append(button.color).append(',')
                        .append(button.payload == null ? "" : button.payload).append(',')
                        .append(button.link == null ? "" : button.link).append(';');
            }
        }
        return builder.toString();
    }

    private static void updateChatKeyboard(VkChat chat, VkModels.Keyboard keyboard) {
        String signature = keyboardSignature(keyboard);
        synchronized (chat.lock) {
            if (signature.equals(chat.keyboardSignature)) return;
            chat.keyboardSignature = signature;
            chat.currentKeyboard = keyboard;
            chat.keyboardMessageId = 0;
        }
        TLRPC.Message message = botKeyboardMessage(chat.dialogId);
        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(ACCOUNT).postNotificationName(
                NotificationCenter.botKeyboardDidLoad, message, MessagesStorage.TopicKey.of(chat.dialogId, 0)));
    }

    private static void refreshChangedChats() {
        for (VkChat chat : chats) {
            if (chat.lastMessageId > chat.lastSeenMessageId) {
                try {
                    refreshChat(chat);
                } catch (Exception e) {
                    FileLog.e("VkBridge refresh failed", e);
                }
            }
        }
    }

    /** Keeps locally stored mute state when dialogs are reloaded from VK. */
    private static TLRPC.TL_peerNotifySettings dialogNotifySettings(long dialogId) {
        TLRPC.TL_peerNotifySettings settings = new TLRPC.TL_peerNotifySettings();
        SharedPreferences preferences = MessagesController.getNotificationsSettings(ACCOUNT);
        String key = NotificationsController.getSharedPrefKey(dialogId, 0);
        int muteType = preferences.getInt("notify2_" + key, -1);
        if (muteType == 2) {
            settings.flags |= 4;
            settings.mute_until = Integer.MAX_VALUE;
        } else if (muteType == 3) {
            settings.flags |= 4;
            settings.mute_until = preferences.getInt("notifyuntil_" + key, 0);
        }
        return settings;
    }

    /** Initial dialog list load: MessagesController.loadDialogs hook. */
    public static void loadDialogs(int folderId, int count) {
        if (folderId != 0) {
            // No archived folders in VK mode; mark the folder loaded and empty.
            TLRPC.TL_messages_dialogs empty = new TLRPC.TL_messages_dialogs();
            MessagesController.getInstance(ACCOUNT).processLoadedDialogs(empty, null, null, folderId, 0, count, 0, false, false, false);
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            refreshConversations();
            TLRPC.TL_messages_dialogs dialogsRes = new TLRPC.TL_messages_dialogs();
            for (VkChat chat : chats) {
                if (chat.hidden) continue;
                TLRPC.Message latest = null;
                VkModels.Message lastVm = chat.lastMessage;
                if (lastVm != null) {
                    latest = buildMessage(chat, lastVm);
                }
                if (latest == null) {
                    List<TLRPC.Message> recent = fetchChatHistory(chat, 5, 0L, 0, false, false);
                    if (!recent.isEmpty()) latest = recent.get(0);
                }
                if (latest == null) latest = buildPlaceholderMessage(chat);
                dialogsRes.messages.add(latest);
                TLRPC.TL_dialog dialog = new TLRPC.TL_dialog();
                dialog.peer = peerUser(chat.dialogId);
                dialog.id = chat.dialogId;
                dialog.top_message = latest.id;
                dialog.last_message_date = latest.date;
                dialog.read_inbox_max_id = latest.out ? 0 : latest.id;
                dialog.read_outbox_max_id = latest.out ? latest.id : 0;
                dialog.unread_count = 0;
                dialog.folder_id = 0;
                dialog.notify_settings = dialogNotifySettings(chat.dialogId);
                dialogsRes.dialogs.add(dialog);
                dialogsRes.users.add(chat.botUser);
            }
            if (!dialogsRes.users.contains(currentUser)) dialogsRes.users.add(currentUser);
            startPolling();
            UserConfig.getInstance(ACCOUNT).setDialogsLoadOffset(0, -1, -1, -1, -1, -1, -1);
            UserConfig.getInstance(ACCOUNT).setTotalDialogsCount(0, 0);
            MessagesController.getInstance(ACCOUNT).processLoadedDialogs(dialogsRes, null, null, folderId, 0, count, 0, false, false, false);
        });
    }

    /** Initial chat history load: MessagesController.loadMessagesInternal hook. */
    public static void loadMessages(long dialogId, long mergeDialogId, int count, int max_id, int offset_date,
                                    int classGuid, int load_type, int last_message_id, int mode, long threadMessageId,
                                    int loadIndex, int first_unread, int unread_count, int last_date,
                                    boolean queryFromServer, int mentionsCount, boolean processMessages, boolean isTopic) {
        Utilities.globalQueue.postRunnable(() -> {
            TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
            VkChat chat = chatForDialog(dialogId);
            if (chat != null) {
                if (mode == ChatActivity.MODE_DEFAULT) {
                    int requestCount = Math.max(count, 1);
                    long startMessageId = 0L;
                    int offset = 0;
                    if (max_id > 0) {
                        if (load_type == MessagesController.LOAD_AROUND_MESSAGE) {
                            startMessageId = max_id;
                            offset = -(requestCount / 2);
                        } else if (load_type == MessagesController.LOAD_FORWARD) {
                            startMessageId = max_id;
                            offset = -requestCount;
                        } else if (load_type == MessagesController.LOAD_FROM_UNREAD) {
                            startMessageId = max_id;
                            offset = -(requestCount - 6);
                        } else if (load_type != MessagesController.LOAD_AROUND_DATE) {
                            startMessageId = max_id;
                            offset = 1;
                        }
                    }
                    res.messages.addAll(fetchChatHistory(chat, requestCount, startMessageId, offset, true, true));
                }
                res.users.add(chat.botUser);
            }
            if (!res.users.contains(currentUser)) res.users.add(currentUser);
            MessagesController.getInstance(ACCOUNT).processLoadedMessages(
                    res, res.messages.size(), dialogId, mergeDialogId, count, max_id, offset_date,
                    false, classGuid, first_unread, last_message_id, unread_count, last_date,
                    load_type, false, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount,
                    processMessages, isTopic, null);
        });
    }

    /** Live refresh: injects messages newer than the last seen one via processUpdateArray. */
    private static void refreshChat(VkChat chat) {
        synchronized (chat.lock) {
            List<VkModels.Message> history = chat.api.getHistory(chat.peerId, 50);
            if (history.isEmpty()) return;
            List<TLRPC.Message> fresh = new ArrayList<>();
            long maxId = chat.lastSeenMessageId;
            for (int i = history.size() - 1; i >= 0; i--) {
                VkModels.Message vm = history.get(i);
                VkWidgetProtocol protocol = VkWidgetProtocol.parse(vm.text);
                handleProtocol(chat, vm, protocol);
                if (vm.id > chat.lastSeenMessageId && !sentMessageIds.contains(vm.id)
                        && !shouldSkipOwnPendingEcho(chat, vm)) {
                    TLRPC.Message msg = buildMessage(chat, vm);
                    if (msg != null) fresh.add(msg);
                }
                if (vm.id > maxId) maxId = vm.id;
            }
            chat.lastSeenMessageId = maxId;
            if (!fresh.isEmpty() && !chat.hidden) injectMessages(chat, fresh);
        }
    }

    private static void injectMessages(VkChat chat, List<TLRPC.Message> messages) {
        if (messages.isEmpty()) return;
        ArrayList<TLRPC.Update> updates = new ArrayList<>();
        for (TLRPC.Message message : messages) {
            TL_update.TL_updateNewMessage update = new TL_update.TL_updateNewMessage();
            update.message = message;
            updates.add(update);
        }
        ArrayList<TLRPC.User> users = new ArrayList<>();
        users.add(currentUser);
        users.add(chat.botUser);
        MessagesController.getInstance(ACCOUNT).processUpdateArray(updates, users, null, false,
                (int) (System.currentTimeMillis() / 1000L));
    }

    /** Send a plain text message from the user (or bot token if no user token is configured). */
    public static boolean sendTextMessage(int account, long dialogId, String text) {
        if (account != ACCOUNT || text == null) return false;
        VkChat chat = chatForDialog(dialogId);
        if (chat == null) return false;
        LocalEcho echo = addLocalEcho(chat, text, null, null, text, false, false, null, null);
        Utilities.globalQueue.postRunnable(() -> {
            Long sentId = chat.api.sendMessage(chat.peerId, text, null, USER_SENDER_PAYLOAD);
            if (sentId == null) {
                failLocalEcho(echo);
                return;
            }
            if (sentId > 0) sentMessageIds.add(sentId);
            finishLocalEcho(echo, sentId);
        });
        return true;
    }

    public static boolean sendMediaMessage(int account, long dialogId, String path, String caption,
                                           boolean asDocument, String mimeType, String fileName) {
        return sendMediaMessage(account, dialogId, path, caption, asDocument, mimeType, fileName, false, null, null);
    }

    public static boolean sendMediaMessage(int account, long dialogId, String path, String caption,
                                           boolean asDocument, String mimeType, String fileName, boolean asVoice) {
        return sendMediaMessage(account, dialogId, path, caption, asDocument, mimeType, fileName, asVoice, null, null);
    }

    public static boolean sendMediaMessage(int account, long dialogId, String path, String caption,
                                           boolean asDocument, String mimeType, String fileName, boolean asVoice,
                                           TLRPC.TL_document localDocument, TLRPC.TL_photo localPhoto) {
        if (account != ACCOUNT || path == null) return false;
        VkChat chat = chatForDialog(dialogId);
        if (chat == null) return false;
        File file = new File(path);
        if (!file.isFile()) return false;
        String name = fileName != null && !fileName.isEmpty() ? fileName : file.getName();
        String mime = mimeType;
        if (mime == null || mime.isEmpty()) {
            mime = asVoice ? "audio/ogg" : guessMimeType(name);
        }
        TLRPC.MessageMedia media;
        if (asVoice) {
            media = buildLocalDocumentMedia(path, name, mime, localDocument, true);
        } else if (asDocument) {
            media = buildLocalDocumentMedia(path, name, mime, localDocument, false);
        } else {
            media = buildLocalPhotoMedia(path, localPhoto);
        }
        LocalEcho echo = addLocalEcho(chat, caption, media, path, caption, asDocument, asVoice, mime, name);
        if (!asDocument && !asVoice && localPhoto == null) {
            Utilities.searchQueue.postRunnable(() -> {
                TLRPC.TL_photo generated = SendMessagesHelper.getInstance(ACCOUNT).generatePhotoSizes(path, null);
                if (generated != null && !generated.sizes.isEmpty()) {
                    TLRPC.PhotoSize largest = generated.sizes.get(generated.sizes.size() - 1);
                    String attachPath = FileLoader.getInstance(ACCOUNT).getPathToAttach(largest.location, true).toString();
                    updateLocalPhoto(echo, generated, attachPath);
                }
            });
        }
        Utilities.globalQueue.postRunnable(() -> uploadLocalEcho(echo));
        return true;
    }

    private static void runOnUI(Runnable runnable) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runnable.run();
        } else {
            AndroidUtilities.runOnUIThread(runnable);
        }
    }

    private static TLRPC.TL_message createLocalMessage(VkChat chat, String text, TLRPC.MessageMedia media) {
        TLRPC.TL_message msg = new TLRPC.TL_message();
        int localId = UserConfig.getInstance(ACCOUNT).getNewMessageId();
        msg.id = msg.local_id = localId;
        msg.random_id = SendMessagesHelper.getInstance(ACCOUNT).getNextRandomId();
        msg.peer_id = peerUser(chat.dialogId);
        msg.from_id = peerUser(CURRENT_USER_ID);
        msg.dialog_id = chat.dialogId;
        msg.date = (int) (System.currentTimeMillis() / 1000L);
        msg.out = true;
        msg.unread = false;
        msg.send_state = MessageObject.MESSAGE_SEND_STATE_SENDING;
        msg.message = text == null ? "" : text;
        msg.flags = TLObject.setFlag(msg.flags, TLObject.FLAG_1, true);
        msg.flags = TLObject.setFlag(msg.flags, TLObject.FLAG_8, true);
        if (media != null) {
            msg.media = media;
            msg.flags = TLObject.setFlag(msg.flags, TLObject.FLAG_9, true);
        } else {
            msg.media = new TLRPC.TL_messageMediaEmpty();
        }
        return msg;
    }

    private static LocalEcho addLocalEcho(VkChat chat, String text, TLRPC.MessageMedia media,
                                          String path, String caption, boolean asDocument,
                                          boolean asVoice, String mimeType, String fileName) {
        TLRPC.TL_message msg = createLocalMessage(chat, text, media);
        if (path != null) msg.attachPath = path;
        LocalEcho echo = new LocalEcho(chat, msg, path, caption, asDocument, asVoice, mimeType, fileName);
        activeEchoes.add(echo);
        runOnUI(() -> {
            MessageObject obj = new MessageObject(ACCOUNT, msg, (MessageObject) null, true, true);
            obj.wasJustSent = true;
            ArrayList<MessageObject> objArr = new ArrayList<>();
            objArr.add(obj);
            ArrayList<TLRPC.Message> arr = new ArrayList<>();
            arr.add(msg);
            MessagesStorage.getInstance(ACCOUNT).putMessages(arr, false, true, false, 0, 0, 0);
            MessagesController.getInstance(ACCOUNT).updateInterfaceWithMessages(chat.dialogId, objArr, 0);
            NotificationCenter.getInstance(ACCOUNT).postNotificationName(NotificationCenter.dialogsNeedReload);
        });
        return echo;
    }

    private static TLRPC.MessageMedia buildLocalPhotoMedia(String path, TLRPC.TL_photo localPhoto) {
        TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
        media.flags |= 3;
        if (localPhoto != null) {
            media.photo = localPhoto;
        } else {
            TLRPC.TL_photo photo = new TLRPC.TL_photo();
            photo.date = (int) (System.currentTimeMillis() / 1000L);
            photo.file_reference = new byte[0];
            photo.sizes = new ArrayList<>();
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, options);
            TLRPC.TL_photoSize size = new TLRPC.TL_photoSize();
            size.w = options.outWidth > 0 ? options.outWidth : 1;
            size.h = options.outHeight > 0 ? options.outHeight : 1;
            size.size = 0;
            size.type = "x";
            size.location = new TLRPC.TL_fileLocationUnavailable();
            photo.sizes.add(size);
            media.photo = photo;
        }
        return media;
    }

    private static TLRPC.MessageMedia buildLocalDocumentMedia(String path, String name, String mime,
                                                              TLRPC.TL_document localDocument, boolean voice) {
        TLRPC.TL_document document = localDocument;
        if (document == null) {
            document = new TLRPC.TL_document();
            document.id = 0;
            document.access_hash = 0;
            document.file_reference = new byte[0];
            document.dc_id = 1;
            document.file_name = name;
            document.mime_type = mime;
            document.size = new File(path).length();
            document.attributes = new ArrayList<>();
            if (voice) {
                TLRPC.TL_documentAttributeAudio audio = new TLRPC.TL_documentAttributeAudio();
                audio.voice = true;
                audio.duration = 0;
                document.attributes.add(audio);
            }
            TLRPC.TL_documentAttributeFilename filename = new TLRPC.TL_documentAttributeFilename();
            filename.file_name = name;
            document.attributes.add(filename);
        }
        document.localPath = path;
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        media.document = document;
        media.flags |= 3;
        return media;
    }

    private static void updateLocalPhoto(LocalEcho echo, TLRPC.TL_photo photo, String attachPath) {
        runOnUI(() -> {
            if (echo.completed || echo.message.id != echo.localId
                    || echo.message.send_state != MessageObject.MESSAGE_SEND_STATE_SENDING) {
                return;
            }
            TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
            media.photo = photo;
            media.flags |= 3;
            echo.message.media = media;
            echo.message.attachPath = attachPath;
            echo.message.flags = TLObject.setFlag(echo.message.flags, TLObject.FLAG_9, true);
            MessageObject obj = new MessageObject(ACCOUNT, echo.message, (MessageObject) null, true, true);
            obj.wasJustSent = true;
            ArrayList<MessageObject> list = new ArrayList<>();
            list.add(obj);
            NotificationCenter.getInstance(ACCOUNT).postNotificationName(
                    NotificationCenter.replaceMessagesObjects, echo.chat.dialogId, list);
        });
    }

    private static void uploadLocalEcho(LocalEcho echo) {
        if (echo.path == null) {
            Long sentId = echo.chat.api.sendMessage(echo.chat.peerId, echo.message.message, null, USER_SENDER_PAYLOAD);
            if (sentId == null) {
                failLocalEcho(echo);
                return;
            }
            if (sentId > 0) sentMessageIds.add(sentId);
            finishLocalEcho(echo, sentId);
            return;
        }
        File file = new File(echo.path);
        byte[] data = readFileBytes(file);
        if (data == null) {
            failLocalEcho(echo);
            return;
        }
        String attachment = echo.asVoice
                ? echo.chat.api.uploadAudioMessageAttachment(echo.chat.peerId, echo.fileName, data, echo.mimeType)
                : echo.asDocument
                ? echo.chat.api.uploadDocumentAttachment(echo.chat.peerId, echo.fileName, data, echo.mimeType)
                : echo.chat.api.uploadPhotoAttachment(echo.chat.peerId, echo.fileName, data);
        if (attachment == null) {
            failLocalEcho(echo);
            return;
        }
        Long sentId = echo.chat.api.sendMessage(echo.chat.peerId,
                echo.caption == null ? "" : echo.caption, attachment, USER_SENDER_PAYLOAD);
        if (sentId == null) {
            failLocalEcho(echo);
            return;
        }
        if (sentId > 0) sentMessageIds.add(sentId);
        finishLocalEcho(echo, sentId);
    }

    private static void finishLocalEcho(LocalEcho echo, long sentId) {
        echo.completed = true;
        try {
            Thread.sleep(300);
        } catch (InterruptedException ignored) {
        }
        TLRPC.Message serverMessage = refreshChatAfterSend(echo.chat, sentId);
        final TLRPC.Message finalServerMessage = serverMessage;
        runOnUI(() -> {
            if (finalServerMessage != null) {
                finalServerMessage.id = (int) sentId;
                finalServerMessage.realId = (int) sentId;
                finalServerMessage.random_id = echo.randomId;
                finalServerMessage.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
                finalServerMessage.out = true;
                finalServerMessage.from_id = peerUser(CURRENT_USER_ID);
                finalServerMessage.peer_id = peerUser(echo.chat.dialogId);
                finalServerMessage.dialog_id = echo.chat.dialogId;
            }
            NotificationCenter.getInstance(ACCOUNT).postNotificationName(
                    NotificationCenter.messageReceivedByServer,
                    echo.localId, (int) sentId, finalServerMessage, echo.chat.dialogId, 0L, 0, false);
            NotificationCenter.getInstance(ACCOUNT).postNotificationName(
                    NotificationCenter.messageReceivedByServer2,
                    echo.localId, (int) sentId, finalServerMessage, echo.chat.dialogId, 0L, 0, false);
            activeEchoes.remove(echo);
        });
        MessagesStorage.getInstance(ACCOUNT).getStorageQueue().postRunnable(() -> {
            MessagesStorage.getInstance(ACCOUNT).updateMessageStateAndId(
                    echo.randomId, echo.chat.dialogId, echo.localId, (int) sentId, 0, false, 0, 0);
            ArrayList<TLRPC.Message> arr = new ArrayList<>();
            arr.add(finalServerMessage != null ? finalServerMessage : echo.message);
            MessagesStorage.getInstance(ACCOUNT).putMessages(arr, false, true, false, 0, 0, 0);
        });
    }

    private static void failLocalEcho(LocalEcho echo) {
        echo.completed = true;
        MessagesStorage.getInstance(ACCOUNT).markMessageAsSendError(echo.message, 0);
        runOnUI(() -> {
            NotificationCenter.getInstance(ACCOUNT).postNotificationName(
                    NotificationCenter.messageSendError, echo.localId);
            activeEchoes.remove(echo);
            showSendError();
        });
    }

    public static boolean retryMessage(int account, long dialogId, MessageObject retryMessageObject) {
        if (account != ACCOUNT || retryMessageObject == null || retryMessageObject.messageOwner == null) {
            return false;
        }
        if (!(retryMessageObject.messageOwner instanceof TLRPC.TL_message)) return false;
        TLRPC.TL_message message = (TLRPC.TL_message) retryMessageObject.messageOwner;
        if (message.id >= 0) return false;
        VkChat chat = chatForDialog(dialogId);
        if (chat == null) return false;

        String text = message.message == null ? "" : message.message;
        String path = message.attachPath;
        if (path != null && path.isEmpty()) path = null;
        boolean asDocument = false;
        boolean asVoice = false;
        String mime = null;
        String name = null;
        if (message.media instanceof TLRPC.TL_messageMediaDocument && message.media.document != null) {
            asDocument = true;
            TLRPC.TL_document document = (TLRPC.TL_document) message.media.document;
            if (document.attributes != null) {
                for (TLRPC.DocumentAttribute attribute : document.attributes) {
                    if (attribute instanceof TLRPC.TL_documentAttributeAudio
                            && ((TLRPC.TL_documentAttributeAudio) attribute).voice) {
                        asVoice = true;
                        break;
                    }
                }
            }
            mime = document.mime_type;
            name = document.file_name;
            if (path == null) path = document.localPath;
        }
        if (path == null && (message.media instanceof TLRPC.TL_messageMediaPhoto
                || message.media instanceof TLRPC.TL_messageMediaDocument)) {
            return false;
        }
        LocalEcho echo = new LocalEcho(chat, message, path, text, asDocument, asVoice, mime, name);
        activeEchoes.add(echo);
        message.send_state = MessageObject.MESSAGE_SEND_STATE_SENDING;
        runOnUI(() -> {
            MessageObject obj = new MessageObject(ACCOUNT, message, (MessageObject) null, true, true);
            obj.wasJustSent = true;
            ArrayList<MessageObject> list = new ArrayList<>();
            list.add(obj);
            NotificationCenter.getInstance(ACCOUNT).postNotificationName(
                    NotificationCenter.replaceMessagesObjects, chat.dialogId, list);
        });
        Utilities.globalQueue.postRunnable(() -> uploadLocalEcho(echo));
        return true;
    }

    private static boolean shouldSkipOwnPendingEcho(VkChat chat, VkModels.Message vm) {
        if (vm == null || vm.fromId >= 0) return false;
        if (!"user".equals(VkMessageDirection.payloadSender(vm.payload))) return false;
        synchronized (activeEchoes) {
            for (LocalEcho echo : activeEchoes) {
                if (echo.chat == chat && !echo.completed) return true;
            }
        }
        return false;
    }

    private static TLRPC.Message refreshChatAfterSend(VkChat chat, long sentId) {
        synchronized (chat.lock) {
            List<VkModels.Message> history = chat.api.getHistory(chat.peerId, 50);
            TLRPC.Message sentMessage = null;
            List<TLRPC.Message> fresh = new ArrayList<>();
            long maxId = chat.lastSeenMessageId;
            for (int i = history.size() - 1; i >= 0; i--) {
                VkModels.Message vm = history.get(i);
                VkWidgetProtocol protocol = VkWidgetProtocol.parse(vm.text);
                handleProtocol(chat, vm, protocol);
                if (vm.id == sentId) {
                    sentMessage = buildMessage(chat, vm);
                } else if (vm.id > chat.lastSeenMessageId && !sentMessageIds.contains(vm.id)
                        && !shouldSkipOwnPendingEcho(chat, vm)) {
                    TLRPC.Message msg = buildMessage(chat, vm);
                    if (msg != null) fresh.add(msg);
                }
                if (vm.id > maxId) maxId = vm.id;
            }
            chat.lastSeenMessageId = maxId;
            if (!fresh.isEmpty() && !chat.hidden) injectMessages(chat, fresh);
            return sentMessage;
        }
    }

    public static boolean isVkDocument(TLRPC.Document document) {
        return isEnabled() && document != null && document.id != 0 && vkDocs.containsKey(document.id);
    }

    public static final class DownloadControl {
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private volatile HttpURLConnection connection;

        public void cancel() {
            cancelled.set(true);
            HttpURLConnection c = connection;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                }
            }
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        void attach(HttpURLConnection c) {
            connection = c;
            if (cancelled.get()) {
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    public interface DownloadProgress {
        void onProgress(long loaded, long total);
    }

    public static boolean downloadDocument(TLRPC.Document document, File target, DownloadControl control, DownloadProgress progress) {
        if (document == null || target == null || !isEnabled()) return false;
        VkModels.Doc doc = vkDocs.get(document.id);
        VkChat chat = vkDocChats.get(document.id);
        if (doc == null || chat == null) return false;
        String url = chat.api.getDocUrl(doc);
        if (url == null || url.isEmpty()) return false;
        if (doc.accessKey != null && !doc.accessKey.isEmpty() && !url.contains("access_key=")) {
            try {
                url += (url.contains("?") ? "&" : "?") + "access_key=" + URLEncoder.encode(doc.accessKey, "UTF-8");
            } catch (Exception e) {
                return false;
            }
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File temp = new File(target.getAbsolutePath() + ".vkpart");
        temp.delete();
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            if (control != null) {
                control.attach(connection);
            }
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                return false;
            }
            long total = doc.size > 0 ? doc.size : connection.getContentLengthLong();
            long loaded = 0;
            try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(temp)) {
                byte[] buffer = new byte[16384];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    if (control != null && control.isCancelled()) {
                        return false;
                    }
                    out.write(buffer, 0, read);
                    loaded += read;
                    if (progress != null) {
                        progress.onProgress(loaded, total > 0 ? total : loaded);
                    }
                }
            }
            if (control != null && control.isCancelled()) {
                return false;
            }
            if (target.exists()) {
                target.delete();
            }
            if (temp.renameTo(target)) {
                return true;
            }
            try (InputStream in = new FileInputStream(temp); FileOutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[16384];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    out.write(buffer, 0, read);
                }
            }
            return true;
        } catch (Exception e) {
            FileLog.e("VkBridge: document download failed", e);
            return false;
        } finally {
            temp.delete();
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    public static boolean isHtmlArchive(MessageObject message) {
        if (!isEnabled() || message == null || message.messageOwner == null) return false;
        TLRPC.Document document = message.getDocument();
        if (document == null) return false;
        String fileName = document.file_name != null ? document.file_name : message.getFileName();
        return VkHtmlArchive.isHtmlArchiveName(fileName);
    }

    /** Opens an extracted HTML archive, downloading the attachment through FileLoader if needed. */
    public static boolean handleHtmlArchive(MessageObject message, Activity activity) {
        if (!isEnabled() || message == null || activity == null || message.messageOwner == null) return false;
        if (!isHtmlArchive(message)) return false;
        final TLRPC.Document document = message.getDocument();
        final String fileName = document.file_name != null ? document.file_name : message.getFileName();
        final long docId = document.id;

        SharedPreferences prefs = ApplicationLoader.applicationContext
                .getSharedPreferences(HTML_ARCHIVE_PREFS, Context.MODE_PRIVATE);
        final String key = "doc_" + docId;
        String savedUri = prefs.getString(key, null);
        if (savedUri != null) {
            Uri uri = Uri.parse(savedUri);
            if (VkHtmlArchive.isReadable(ApplicationLoader.applicationContext, uri)) {
                VkHtmlArchive.openHtml(activity, uri, fileName);
                return true;
            }
            prefs.edit().remove(key).apply();
        }

        if (!htmlArchiveDownloads.add(docId)) {
            Toast.makeText(ApplicationLoader.applicationContext,
                    "VK: HTML уже скачивается", Toast.LENGTH_SHORT).show();
            return true;
        }
        final int account = UserConfig.selectedAccount;
        final FileLoader fileLoader = FileLoader.getInstance(account);
        final String attachFileName = FileLoader.getAttachFileName(document);
        File localFile = null;
        if (!TextUtils.isEmpty(document.localPath)) {
            File f = new File(document.localPath);
            if (f.exists() && f.length() > 0) localFile = f;
        }
        if (localFile == null) {
            File candidate = fileLoader.getPathToAttach(document);
            if (candidate.exists() && candidate.length() > 0) localFile = candidate;
        }
        if (localFile != null) {
            if (!message.mediaExists) {
                fileLoader.finishVkDocumentDownload(document, message, localFile);
            }
            openLocalHtmlArchive(document, fileName, localFile, prefs, key, activity);
            return true;
        }

        Toast.makeText(ApplicationLoader.applicationContext,
                "VK: скачивание HTML…", Toast.LENGTH_SHORT).show();
        final NotificationCenter.NotificationCenterDelegate observer = new NotificationCenter.NotificationCenterDelegate() {
            @Override
            public void didReceivedNotification(int id, int account, Object... args) {
                if (args.length == 0 || !attachFileName.equals(args[0])) {
                    return;
                }
                if (id == NotificationCenter.fileLoaded) {
                    NotificationCenter.getInstance(account).removeObserver(this, NotificationCenter.fileLoaded);
                    NotificationCenter.getInstance(account).removeObserver(this, NotificationCenter.fileLoadFailed);
                    File file = args.length > 1 && args[1] instanceof File ? (File) args[1] : null;
                    if (file == null || !file.exists()) {
                        file = fileLoader.getPathToAttach(document);
                    }
                    if (file.exists() && file.length() > 0) {
                        openLocalHtmlArchive(document, fileName, file, prefs, key, activity);
                    } else {
                        htmlArchiveDownloads.remove(docId);
                        Toast.makeText(ApplicationLoader.applicationContext,
                                "VK: не удалось скачать HTML", Toast.LENGTH_SHORT).show();
                    }
                } else if (id == NotificationCenter.fileLoadFailed) {
                    NotificationCenter.getInstance(account).removeObserver(this, NotificationCenter.fileLoaded);
                    NotificationCenter.getInstance(account).removeObserver(this, NotificationCenter.fileLoadFailed);
                    htmlArchiveDownloads.remove(docId);
                    Toast.makeText(ApplicationLoader.applicationContext,
                            "VK: не удалось скачать HTML", Toast.LENGTH_SHORT).show();
                }
            }
        };
        NotificationCenter.getInstance(account).addObserver(observer, NotificationCenter.fileLoaded);
        NotificationCenter.getInstance(account).addObserver(observer, NotificationCenter.fileLoadFailed);
        if (!fileLoader.isLoadingFile(attachFileName)) {
            fileLoader.loadFile(document, message, FileLoader.PRIORITY_NORMAL_UP, 0);
        }
        return true;
    }

    private static void openLocalHtmlArchive(final TLRPC.Document document, final String fileName, final File localFile,
                                             final SharedPreferences prefs, final String key, final Activity activity) {
        new Thread(() -> {
            try {
                byte[] archive = readFileBytes(localFile);
                Map<String, byte[]> entries = VkWidgetArchive.extractEntries(archive);
                VkHtmlArchive.SavedHtml saved = VkHtmlArchive.saveToDownloads(
                        ApplicationLoader.applicationContext, fileName, entries);
                prefs.edit().putString(key, saved.uri.toString()).apply();
                AndroidUtilities.runOnUIThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    VkHtmlArchive.openHtml(activity, saved.uri, saved.displayName);
                    Toast.makeText(ApplicationLoader.applicationContext,
                            "HTML сохранён: " + saved.displayPath, Toast.LENGTH_LONG).show();
                });
            } catch (Exception e) {
                FileLog.e("VkBridge: cannot save HTML archive", e);
                AndroidUtilities.runOnUIThread(() -> Toast.makeText(ApplicationLoader.applicationContext,
                        "VK: не удалось распаковать HTML", Toast.LENGTH_SHORT).show());
            } finally {
                htmlArchiveDownloads.remove(document.id);
            }
        }, "vk-html-archive").start();
    }

    private static String downloadVoiceFile(VkModels.AudioMessage audio) {
        if (audio == null || audio.linkOgg == null || audio.linkOgg.isEmpty()) return null;
        File dir = new File(ApplicationLoader.applicationContext.getCacheDir(), "vk_voice");
        if (!dir.exists()) dir.mkdirs();
        File file = new File(dir, "voice_" + audio.ownerId + "_" + audio.id + ".ogg");
        if (file.exists() && file.length() > 0) return file.getAbsolutePath();
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(audio.linkOgg).openConnection();
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(20000);
            connection.setRequestProperty("User-Agent", "VKAndroidApp/1.0");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return null;
            try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            }
            return file.getAbsolutePath();
        } catch (Exception e) {
            FileLog.e("VkBridge: voice download failed", e);
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static byte[] readFileBytes(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (Exception e) {
            FileLog.e("VkBridge: cannot read file " + file, e);
            return null;
        }
    }

    private static void showSendError() {
        AndroidUtilities.runOnUIThread(() -> Toast.makeText(ApplicationLoader.applicationContext,
                "VK: не удалось отправить файл", Toast.LENGTH_SHORT).show());
    }

    private static int instanceNumberForChat(VkChat chat) {
        if (chat == null) return 0;
        String title = chat.botUser == null || chat.botUser.first_name == null ? "" : chat.botUser.first_name;
        int hash = title.indexOf('#');
        if (hash >= 0) {
            int value = 0;
            for (int i = hash + 1; i < title.length() && Character.isDigit(title.charAt(i)); i++) {
                value = value * 10 + (title.charAt(i) - '0');
            }
            if (value > 0) return value;
        }
        if (chat.peerId >= 2000000002L) {
            return (int) ((chat.peerId - 2000000002L) / 2 + 1);
        }
        return 0;
    }

    private static String serviceWidgetIdForChat(VkChat chat, String manifestId, long messageId) {
        String base = manifestId == null || manifestId.isEmpty() ? String.valueOf(messageId) : manifestId;
        return "w" + instanceNumberForChat(chat) + "-" + base + "-" + messageId;
    }

    /** Widget request from the widget runtime: compact protocol in the service chat. */
    public static void widgetQuery(int account, long dialogId, int messageId, byte[] data, int[] requestId,
                                   Utilities.Callback2<TLRPC.TL_messages_botWidgetQueryAnswer, TLRPC.TL_error> done) {
        if (account != ACCOUNT) {
            AndroidUtilities.runOnUIThread(() -> done.run(null, new TLRPC.TL_error(400, "WIDGET_QUERY_FAILED")));
            return;
        }
        VkChat chat = chatForDialog(dialogId);
        if (chat == null || !chat.account.canSendMessages()) {
            AndroidUtilities.runOnUIThread(() -> done.run(null, new TLRPC.TL_error(400, "WIDGET_QUERY_NO_USER_TOKEN")));
            return;
        }
        String widgetId = serviceWidgetIds.get(messageId);
        if (widgetId == null) {
            widgetId = serviceWidgetIdForChat(chat, messageWidgetIds.get(messageId), messageId);
            serviceWidgetIds.put(messageId, widgetId);
        }
        String queryId = "vk-" + UUID.randomUUID().toString();
        PendingQuery pending = new PendingQuery(queryId, messageId, widgetId, done);
        pendingQueries.put(queryId, pending);

        String payload;
        try {
            String raw = new String(data, StandardCharsets.UTF_8);
            JSONObject dataObject;
            try {
                dataObject = new JSONObject(raw);
            } catch (Exception e) {
                dataObject = new JSONObject().put("raw", raw);
            }
            JSONObject json = new JSONObject();
            json.put("i", widgetId);
            json.put("t", "q");
            json.put("q", queryId);
            json.put("d", dataObject);
            payload = json.toString();
        } catch (Exception e) {
            pendingQueries.remove(queryId);
            AndroidUtilities.runOnUIThread(() -> done.run(null, new TLRPC.TL_error(400, "WIDGET_QUERY_FAILED")));
            return;
        }

        Utilities.globalQueue.postRunnable(() -> {
            Long sentId = chat.api.sendMessage(SERVICE_PEER_ID, payload, null, USER_SENDER_PAYLOAD);
            if (sentId == null) {
                PendingQuery removed = pendingQueries.remove(queryId);
                if (removed != null) {
                    AndroidUtilities.runOnUIThread(() -> removed.done.run(null, new TLRPC.TL_error(400, "WIDGET_QUERY_FAILED")));
                }
            } else if (sentId > 0) {
                sentMessageIds.add(sentId);
            }
        });

        AndroidUtilities.runOnUIThread(() -> {
            Utilities.globalQueue.postRunnable(() -> {
                try {
                    Thread.sleep(120_000);
                } catch (InterruptedException ignored) {
                }
                PendingQuery removed = pendingQueries.remove(queryId);
                if (removed != null) {
                    AndroidUtilities.runOnUIThread(() -> removed.done.run(null, new TLRPC.TL_error(400, "WIDGET_RESPONSE_TIMEOUT")));
                }
            });
        });
    }

    private static void startPolling() {
        synchronized (VkBridge.class) {
            if (pollingStarted) return;
            pollingStarted = true;
        }
        Set<String> startedAccounts = new HashSet<>();
        for (VkConfig.Account account : VkConfig.accounts()) {
            if (!startedAccounts.add(account.id)) continue;
            Thread longPollThread = new Thread(() -> runLongPoll(account), "vk-longpoll-" + account.id);
            longPollThread.setDaemon(true);
            longPollThread.start();
        }
        Thread historyThread = new Thread(() -> {
            while (true) {
                try {
                    refreshConversations();
                    refreshChangedChats();
                } catch (Exception e) {
                    FileLog.e("VkBridge refresh failed", e);
                }
                try {
                    Thread.sleep(20000);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
        }, "vk-history-poll");
        historyThread.setDaemon(true);
        historyThread.start();
    }

    private static void refreshAccountChats(VkConfig.Account account, Set<Long> peerIds) {
        for (VkChat chat : chats) {
            if (!chat.account.id.equals(account.id)) continue;
            if (peerIds != null && !peerIds.isEmpty() && !peerIds.contains(chat.peerId)) continue;
            try {
                refreshChat(chat);
            } catch (Exception e) {
                FileLog.e("VkBridge account refresh failed", e);
            }
        }
    }

    private static void runLongPoll(VkConfig.Account account) {
        VkApi api = new VkApi(account);
        VkModels.LongPollServer server = null;
        long lastFullRefresh = 0;
        while (true) {
            try {
                if (server == null) {
                    server = api.getLongPollServer();
                    if (server == null) {
                        Thread.sleep(5000);
                        continue;
                    }
                }
                JSONObject response = api.longPoll(server, 25);
                if (response == null) {
                    server = null;
                    Thread.sleep(1000);
                    continue;
                }
                String ts = response.optString("ts");
                if (!ts.isEmpty()) {
                    server = new VkModels.LongPollServer(server.server, server.key, ts);
                }
                JSONArray updates = response.optJSONArray("updates");
                if (updates != null && updates.length() > 0) {
                    Set<Long> peerIds = new HashSet<>();
                    for (int i = 0; i < updates.length(); i++) {
                        JSONArray update = updates.optJSONArray(i);
                        if (update == null || update.length() == 0) continue;
                        int type = update.optInt(0, 0);
                        long peerId = 0;
                        if (type == 4 && update.length() > 3) {
                            peerId = update.optLong(3, 0L);
                        } else if ((type == 2 || type == 3) && update.length() > 2) {
                            peerId = update.optLong(2, 0L);
                        }
                        if (peerId != 0) peerIds.add(peerId);
                    }
                    if (!peerIds.isEmpty()) {
                        refreshConversations();
                        refreshAccountChats(account, peerIds);
                        lastFullRefresh = System.currentTimeMillis();
                    } else if (System.currentTimeMillis() - lastFullRefresh > 10000) {
                        refreshConversations();
                        refreshChangedChats();
                        lastFullRefresh = System.currentTimeMillis();
                    }
                }
            } catch (Exception e) {
                FileLog.e("VkBridge long poll failed", e);
                server = null;
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
        }
    }
}
