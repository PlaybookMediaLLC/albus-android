package app.usealbus.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AlbusPushTest {
    @Test
    fun `parses fcm flat maps nested data userInfo expo and apns shapes`() {
        val flatFcm: Map<String, String> = mapOf(
            "quills_v" to "1",
            "workspace" to "acme-slug",
            "conversation_id" to "conv_123",
            "message_id" to "msg_456",
        )
        val parsedFlat = AlbusPush.parse(flatFcm)
        assertEquals(AlbusPushPayload(1, "acme-slug", "conv_123", "msg_456"), parsedFlat)
        assertTrue(AlbusPush.isAlbusPush(flatFcm))

        val nestedData = mapOf("data" to flatFcm)
        assertEquals(parsedFlat, AlbusPush.parse(nestedData))

        val expoShape = mapOf(
            "notification" to mapOf(
                "request" to mapOf(
                    "content" to mapOf("data" to flatFcm),
                ),
            ),
        )
        assertEquals(parsedFlat, AlbusPush.parse(expoShape))

        val apnsShape = mapOf(
            "userInfo" to mapOf(
                "quills" to mapOf(
                    "v" to 1,
                    "workspace" to "acme-slug",
                    "conversationId" to "conv_999",
                    "messageId" to "msg_888",
                ),
            ),
        )
        assertEquals(
            AlbusPushPayload(1, "acme-slug", "conv_999", "msg_888"),
            AlbusPush.parse(apnsShape),
        )
    }

    @Test
    fun `rejects non albus payloads invalid versions and unsafe identifiers`() {
        assertNull(AlbusPush.parse(null))
        assertFalse(AlbusPush.isAlbusPush(mapOf("foo" to "bar")))
        assertNull(
            AlbusPush.parse(
                mapOf(
                    "quills_v" to "2",
                    "workspace" to "acme",
                    "conversation_id" to "conv_1",
                    "message_id" to "msg_1",
                ),
            ),
        )
        assertNull(
            AlbusPush.parse(
                mapOf(
                    "quills_v" to "1",
                    "workspace" to "../evil",
                    "conversation_id" to "conv_1",
                    "message_id" to "msg_1",
                ),
            ),
        )
        assertNull(
            AlbusPush.parse(
                mapOf(
                    "quills_v" to "1",
                    "workspace" to "acme",
                    "conversation_id" to "a".repeat(201),
                    "message_id" to "msg_1",
                ),
            ),
        )
    }

    @Test
    fun `matches workspace case insensitively and enforces foreground suppression rules`() {
        assertTrue(AlbusPush.matchesWorkspace("Acme-Slug", "ws_123", "acme-slug"))
        assertTrue(AlbusPush.matchesWorkspace("WS_123", "ws_123", "acme-slug"))
        assertFalse(AlbusPush.matchesWorkspace("other", "ws_123", "acme-slug"))

        val fcm = mapOf(
            "quills_v" to "1",
            "workspace" to "acme-slug",
            "conversation_id" to "conv_1",
            "message_id" to "msg_1",
        )
        // Closed -> show banner
        assertTrue(AlbusPush.shouldShowForeground(fcm, isOpen = false, activeConversationId = "conv_1", workspace = "ws_123", workspaceSlug = "acme-slug"))
        // Open on same conversation -> suppress
        assertFalse(AlbusPush.shouldShowForeground(fcm, isOpen = true, activeConversationId = "conv_1", workspace = "ws_123", workspaceSlug = "acme-slug"))
        // Open on home (no specific activeConversationId) -> suppress
        assertFalse(AlbusPush.shouldShowForeground(fcm, isOpen = true, activeConversationId = null, workspace = "ws_123", workspaceSlug = "acme-slug"))
        // Open on different conversation -> show banner
        assertTrue(AlbusPush.shouldShowForeground(fcm, isOpen = true, activeConversationId = "conv_2", workspace = "ws_123", workspaceSlug = "acme-slug"))
        // Open on different workspace -> show banner
        assertTrue(AlbusPush.shouldShowForeground(fcm, isOpen = true, activeConversationId = "conv_1", workspace = "other", workspaceSlug = "other-slug"))
        // Non-Albus push -> never suppress
        assertTrue(AlbusPush.shouldShowForeground(mapOf("type" to "marketing"), isOpen = true, activeConversationId = null, workspace = "ws_123", workspaceSlug = "acme-slug"))
    }
}
