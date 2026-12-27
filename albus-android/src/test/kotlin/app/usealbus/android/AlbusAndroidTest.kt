package app.usealbus.android

import app.usealbus.core.AlbusBridge
import app.usealbus.core.AlbusConfiguration
import app.usealbus.core.AlbusController
import app.usealbus.core.AlbusEvent
import app.usealbus.core.AlbusHttpResponse
import app.usealbus.core.AlbusHttpTransport
import app.usealbus.core.AlbusPresentOptions
import app.usealbus.core.AlbusTheme
import app.usealbus.core.AlbusView
import app.usealbus.core.InMemoryAlbusStorage
import app.usealbus.core.NavigationDecision
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AlbusAndroidTest {
    private val origin = "https://support.acme.test"

    @Test
    fun `exposes exact QuillsAndroid javascript interface name matching host protocol`() {
        assertEquals("QuillsAndroid", AlbusWebView.JAVASCRIPT_INTERFACE_NAME)
    }

    @Test
    fun `shouldAllowPopupUrl permits same-origin and external http(s) while blocking about blank and unsafe schemes`() {
        assertTrue(AlbusWebView.shouldAllowPopupUrl("$origin/portal/acme", origin))
        assertTrue(AlbusWebView.shouldAllowPopupUrl("https://docs.acme.test/guide", origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl("about:blank", origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl("", origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl(null, origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl("javascript:alert(1)", origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl("file:///etc/passwd", origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl("content://com.app/file", origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl("data:text/html,<h1>x</h1>", origin))
    }

    @Test
    fun `Albus singleton push classification delegates accurately`() {
        val fcmData = mapOf(
            "quills_v" to "1",
            "workspace" to "acme",
            "conversation_id" to "conv_42",
            "message_id" to "msg_99",
        )
        assertTrue(Albus.isAlbusPush(fcmData))
        assertFalse(Albus.isAlbusPush(mapOf("other" to "value")))
        assertFalse(Albus.isAlbusPush(null as Map<String, Any?>?))
    }

    @Test
    fun `navigation classification and controller lifecycle work cleanly inside android module`() = runTest {
        val transport = AlbusHttpTransport { request ->
            when {
                request.url.endsWith("/config.json") ->
                    AlbusHttpResponse(200, body = """{"config":{"workspaceSlug":"acme"}}""")
                request.url.endsWith("/anonymous-session") ->
                    AlbusHttpResponse(200, body = """{"sessionToken":"wgs_android_1"}""")
                else -> AlbusHttpResponse(404, body = """{"message":"Not found"}""")
            }
        }
        val controller = AlbusController(transport = transport)
        controller.configure(
            AlbusConfiguration(instanceUrl = origin, workspace = "acme", theme = AlbusTheme.AUTO),
            storage = InMemoryAlbusStorage(),
        )
        val events = ArrayList<AlbusEvent>()
        val sub = controller.on { events.add(it) }

        controller.present(AlbusPresentOptions(view = AlbusView.MESSAGES, conversationId = "conv_1"))
        assertTrue(controller.getSnapshot().visible)
        assertEquals(
            NavigationDecision.ALLOW,
            AlbusBridge.classifyWebViewNavigation(controller.getSnapshot().url!!, origin),
        )
        assertFalse(
            controller.shouldShowForeground(
                mapOf(
                    "quills_v" to "1",
                    "workspace" to "acme",
                    "conversation_id" to "conv_1",
                    "message_id" to "msg_1",
                ),
            ),
        )

        controller.dismiss()
        assertFalse(controller.getSnapshot().visible)
        assertTrue(events.any { it is AlbusEvent.Open })
        assertTrue(events.any { it is AlbusEvent.Close })
        sub.unsubscribe()
    }
}
