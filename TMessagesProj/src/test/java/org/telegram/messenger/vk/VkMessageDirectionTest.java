package org.telegram.messenger.vk;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VkMessageDirectionTest {
    @Test
    public void userPayloadFromCommunityIsOutgoing() {
        assertTrue(VkMessageDirection.isOutgoing("{\"sender\":\"user\"}", -240409991L, false));
    }

    @Test
    public void botPayloadFromCommunityIsIncoming() {
        assertFalse(VkMessageDirection.isOutgoing("{\"sender\":\"bot\"}", -240409991L, false));
    }

    @Test
    public void normalUserMessageIsOutgoing() {
        assertTrue(VkMessageDirection.isOutgoing(null, 5156890L, false));
    }

    @Test
    public void communityMessageWithoutPayloadIsIncoming() {
        assertFalse(VkMessageDirection.isOutgoing(null, -240409991L, false));
    }

    @Test
    public void locallySentMessageIsOutgoing() {
        assertTrue(VkMessageDirection.isOutgoing(null, -240409991L, true));
    }

    @Test
    public void whitespacePayloadStillParsed() {
        assertTrue(VkMessageDirection.isOutgoing("{ \"sender\" : \"user\" }", -1L, false));
    }
}
