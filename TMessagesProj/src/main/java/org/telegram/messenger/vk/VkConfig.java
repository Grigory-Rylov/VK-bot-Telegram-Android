package org.telegram.messenger.vk;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.BuildConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** VK bot accounts baked into the build (vk.accounts in local.properties). */
public final class VkConfig {
    public static final String DEFAULT_API_BASE = "https://api.vk.com/method";

    public static final class Account {
        public final String id;
        public final String title;
        public final String botToken;
        public final String userToken;
        public final long peerId;
        public final String apiBase;

        Account(String id, String title, String botToken, String userToken, long peerId, String apiBase) {
            this.id = id;
            this.title = title;
            this.botToken = botToken;
            this.userToken = userToken;
            this.peerId = peerId;
            this.apiBase = apiBase == null || apiBase.isEmpty() ? DEFAULT_API_BASE : apiBase;
        }

        public boolean canSendAsUser() {
            return userToken != null && !userToken.isEmpty();
        }

        public boolean canSendMessages() {
            return (botToken != null && !botToken.isEmpty()) || canSendAsUser();
        }
    }

    private static volatile List<Account> accounts;

    private VkConfig() {
    }

    public static boolean isEnabled() {
        return !accounts().isEmpty();
    }

    public static List<Account> accounts() {
        List<Account> local = accounts;
        if (local == null) {
            synchronized (VkConfig.class) {
                local = accounts;
                if (local == null) {
                    local = parse(BuildConfig.VK_ACCOUNTS);
                    accounts = local;
                }
            }
        }
        return local;
    }

    private static List<Account> parse(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptyList();
        }
        try {
            JSONArray array = new JSONArray(raw);
            List<Account> result = new ArrayList<>(array.length());
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.optJSONObject(i);
                if (obj == null) continue;
                String botToken = obj.optString("bot_token");
                long peerId = obj.optLong("peer_id", 0L);
                if (botToken.isEmpty() || peerId == 0L) continue;
                String id = obj.optString("id", "vk" + i);
                String title = obj.optString("title", id);
                String userToken = obj.optString("user_token");
                String apiBase = obj.optString("api_base");
                result.add(new Account(id, title, botToken, userToken, peerId, apiBase));
            }
            return Collections.unmodifiableList(result);
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }
}
