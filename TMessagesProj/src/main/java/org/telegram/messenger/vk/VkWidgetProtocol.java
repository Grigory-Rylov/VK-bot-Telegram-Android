package org.telegram.messenger.vk;

import org.json.JSONObject;

/** VK bot widget protocol messages carried as JSON text in the chat. */
public class VkWidgetProtocol {
    private VkWidgetProtocol() {
    }

    public static final class WidgetManifest extends VkWidgetProtocol {
        public String id;
        public String name;
        public long version;
        public String archive;
        public int width;
        public int height;
        public boolean allowQueries;
        public boolean isShared;
        public String publicData;
        public String chatData;
        public String caption;
    }

    public static final class WidgetData extends VkWidgetProtocol {
        public String widgetId;
        public boolean hasChatData;
        public String chatData;
        public boolean hasPublicData;
        public String publicData;
        public String caption;
    }

    public static final class WidgetAnswer extends VkWidgetProtocol {
        public String widgetId;
        public String queryId;
        public String data;
    }

    public static final class Plain extends VkWidgetProtocol {
        public static final Plain INSTANCE = new Plain();
    }

    public static final class Hidden extends VkWidgetProtocol {
        public static final Hidden INSTANCE = new Hidden();
    }

    public static VkWidgetProtocol parse(String text) {
        if (text == null) return Plain.INSTANCE;
        String trimmed = text.trim();
        if (!trimmed.startsWith("{")) return Plain.INSTANCE;
        JSONObject json;
        try {
            json = new JSONObject(trimmed);
        } catch (Exception e) {
            return Plain.INSTANCE;
        }
        String compactType = json.optString("t");
        if (!compactType.isEmpty()) {
            String widgetId = json.optString("i");
            if (widgetId.isEmpty()) return Hidden.INSTANCE;
            if ("a".equals(compactType) || "x".equals(compactType)) {
                String queryId = json.optString("q");
                if (queryId.isEmpty()) return Hidden.INSTANCE;
                WidgetAnswer answer = new WidgetAnswer();
                answer.widgetId = widgetId;
                answer.queryId = queryId;
                JSONObject dataObject = json.optJSONObject("d");
                answer.data = dataObject != null ? dataObject.toString() : optStringOrNull(json, "d");
                return answer;
            }
            if ("d".equals(compactType)) {
                WidgetData data = new WidgetData();
                data.widgetId = widgetId;
                JSONObject dataObject = json.optJSONObject("d");
                if (dataObject != null) {
                    data.hasChatData = dataObject.has("chat_data");
                    data.chatData = optStringOrNull(dataObject, "chat_data");
                    data.hasPublicData = dataObject.has("public_data");
                    data.publicData = optStringOrNull(dataObject, "public_data");
                    data.caption = optStringOrNull(dataObject, "caption");
                }
                return data;
            }
            return Hidden.INSTANCE;
        }
        String type = json.optString("type");
        if ("widget".equals(type)) {
            JSONObject widget = json.optJSONObject("widget");
            if (widget == null) return Plain.INSTANCE;
            String id = widget.optString("id");
            if (id.isEmpty()) return Plain.INSTANCE;
            WidgetManifest manifest = new WidgetManifest();
            manifest.id = id;
            manifest.name = widget.optString("name", id);
            manifest.version = widget.optLong("version", 0L);
            manifest.archive = optStringOrNull(widget, "archive");
            int width = widget.optInt("width", 0);
            int height = widget.optInt("height", 0);
            manifest.width = width > 0 ? width : 0;
            manifest.height = height > 0 ? height : 0;
            manifest.allowQueries = widget.optBoolean("allow_queries", false);
            manifest.isShared = widget.optBoolean("is_shared", false);
            manifest.publicData = optStringOrNull(widget, "public_data");
            manifest.chatData = optStringOrNull(widget, "chat_data");
            manifest.caption = optStringOrNull(widget, "caption");
            return manifest;
        }
        if ("widget_data".equals(type)) {
            String id = json.optString("widget_id");
            if (id.isEmpty()) return Hidden.INSTANCE;
            WidgetData data = new WidgetData();
            data.widgetId = id;
            data.hasChatData = json.has("chat_data");
            data.chatData = optStringOrNull(json, "chat_data");
            data.hasPublicData = json.has("public_data");
            data.publicData = optStringOrNull(json, "public_data");
            data.caption = optStringOrNull(json, "caption");
            return data;
        }
        if ("widget_answer".equals(type)) {
            String queryId = json.optString("query_id");
            if (queryId.isEmpty()) return Hidden.INSTANCE;
            WidgetAnswer answer = new WidgetAnswer();
            answer.widgetId = json.optString("widget_id");
            answer.queryId = queryId;
            JSONObject dataObject = json.optJSONObject("data");
            answer.data = dataObject != null ? dataObject.toString() : optStringOrNull(json, "data");
            return answer;
        }
        if ("widget_query".equals(type)) {
            return Hidden.INSTANCE;
        }
        return Plain.INSTANCE;
    }

    private static String optStringOrNull(JSONObject json, String key) {
        if (!json.has(key) || json.isNull(key)) return null;
        return json.optString(key);
    }
}
