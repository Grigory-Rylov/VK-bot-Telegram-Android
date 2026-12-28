package org.telegram.messenger.vk;

import java.util.ArrayList;
import java.util.List;

/** Plain VK message/attachment models parsed from messages.getHistory. */
public final class VkModels {
    private VkModels() {
    }

    public static final class Doc {
        public long id;
        public long ownerId;
        public String title;
        public String accessKey;
        public String url;
        public long size;
        public String ext;
        public String previewUrl;
        public int previewWidth;
        public int previewHeight;
    }

    public static final class Photo {
        public long id;
        public long ownerId;
        public String url;
        public String accessKey;
        public int width;
        public int height;
    }

    public static final class AudioMessage {
        public long id;
        public long ownerId;
        public String accessKey;
        public int duration;
        public String linkOgg;
        public String linkMp3;
        public final List<Integer> waveform = new ArrayList<>();
    }

    public static final class KeyboardButton {
        public String type = "text";
        public String label = "";
        public String payload;
        public String link;
        public String color = "default";
    }

    public static final class Keyboard {
        public boolean oneTime;
        public boolean inline;
        public long authorId;
        public final List<List<KeyboardButton>> rows = new ArrayList<>();
    }

    public static final class Message {
        public long id;
        public long fromId;
        public long peerId;
        public long date;
        public String text = "";
        public String payload;
        public Keyboard keyboard;
        public boolean service;
        public final List<Doc> docs = new ArrayList<>();
        public final List<Photo> photos = new ArrayList<>();
        public final List<AudioMessage> audioMessages = new ArrayList<>();
    }

    public static final class Conversation {
        public long peerId;
        public String title;
        public long lastMessageId;
        public long lastMessageDate;
        public String photoUrl;
        public Keyboard currentKeyboard;
        public Message lastMessage;
    }

    public static final class LongPollServer {
        public final String server;
        public final String key;
        public final String ts;

        public LongPollServer(String server, String key, String ts) {
            this.server = server;
            this.key = key;
            this.ts = ts;
        }
    }
}
