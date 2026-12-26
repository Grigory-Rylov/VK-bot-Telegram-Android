package org.telegram.messenger.vk;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Decides whether a VK history message belongs on the user's (outgoing) side. */
public final class VkMessageDirection {
    private static final Pattern SENDER = Pattern.compile("\"sender\"\\s*:\\s*\"([^\"]*)\"");

    private VkMessageDirection() {
    }

    public static boolean isOutgoing(String payload, long fromId, boolean sentByThisClient) {
        String sender = payloadSender(payload);
        if ("user".equals(sender)) return true;
        if ("bot".equals(sender)) return false;
        return fromId > 0 || sentByThisClient;
    }

    static String payloadSender(String payload) {
        if (payload == null || payload.isEmpty()) return null;
        Matcher matcher = SENDER.matcher(payload);
        return matcher.find() ? matcher.group(1) : null;
    }
}
