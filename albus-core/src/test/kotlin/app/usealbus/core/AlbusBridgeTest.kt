package app.usealbus.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AlbusBridgeTest {
    private val origin = "https://support.acme.test"

    @Test
    fun `buildNativeCommandScript double json encodes arbitrary payloads safely`() {
        val script = AlbusBridge.buildNativeCommandScript(
            AlbusNativeCommand.Metadata(
                mapOf(
                    "note" to "\"); alert(1); //\n\u2028</script>",
                    "cleared" to null,
                ),
            ),
        )
        assertTrue(script.startsWith("window.QuillsNative&&window.QuillsNative.receive(\""))
        assertTrue(script.endsWith("\");true;"))
        // Extract outer JSON string literal passed to receive(...)
        val argLiteral = script.removePrefix("window.QuillsNative&&window.QuillsNative.receive(")
            .removeSuffix(");true;")
        val innerJson = AlbusJson.parse(argLiteral) as String
        @Suppress("UNCHECKED_CAST")
        val cmdObj = AlbusJson.parse(innerJson) as Map<String, Any?>
        assertEquals("metadata", cmdObj["type"])
        @Suppress("UNCHECKED_CAST")
        val meta = cmdObj["metadata"] as Map<String, Any?>
        assertEquals("\"); alert(1); //\n\u2028</script>", meta["note"])
        assertTrue(meta.containsKey("cleared"))
        assertNull(meta["cleared"])
    }

    @Test
    fun `session command omits user unless includeUser is set and encodes null token on logout`() {
        val anonScript = AlbusBridge.buildNativeCommandScript(
            AlbusNativeCommand.Session(token = "wgs_anon_1"),
        )
        val anonInner = extractInnerJson(anonScript)
        assertEquals("session", anonInner["type"])
        assertEquals("wgs_anon_1", anonInner["token"])
        assertFalse(anonInner.containsKey("user"))

        val clearScript = AlbusBridge.buildNativeCommandScript(
            AlbusNativeCommand.Session(token = null),
        )
        val clearInner = extractInnerJson(clearScript)
        assertTrue(clearInner.containsKey("token"))
        assertNull(clearInner["token"])
    }

    @Test
    fun `classifyWebViewNavigation enforces strict origin allowlist and blocks dangerous schemes`() {
        assertEquals(NavigationDecision.ALLOW, AlbusBridge.classifyWebViewNavigation("about:blank", origin))
        assertEquals(
            NavigationDecision.ALLOW,
            AlbusBridge.classifyWebViewNavigation("$origin/api/quills-public/acme/widget/native", origin),
        )
        assertEquals(
            NavigationDecision.ALLOW,
            AlbusBridge.classifyWebViewNavigation("HTTPS://SUPPORT.ACME.TEST:443/path", origin),
        )
        assertEquals(
            NavigationDecision.EXTERNAL,
            AlbusBridge.classifyWebViewNavigation("https://docs.acme.test/help", origin),
        )
        assertEquals(
            NavigationDecision.EXTERNAL,
            AlbusBridge.classifyWebViewNavigation("http://support.acme.test/downgrade", origin),
        )
        assertEquals(
            NavigationDecision.EXTERNAL,
            AlbusBridge.classifyWebViewNavigation("https://support.acme.test.evil.com/phish", origin),
        )
        assertEquals(NavigationDecision.BLOCK, AlbusBridge.classifyWebViewNavigation("file:///etc/passwd", origin))
        assertEquals(NavigationDecision.BLOCK, AlbusBridge.classifyWebViewNavigation("content://com.app/secret", origin))
        assertEquals(NavigationDecision.BLOCK, AlbusBridge.classifyWebViewNavigation("javascript:alert(1)", origin))
        assertEquals(NavigationDecision.BLOCK, AlbusBridge.classifyWebViewNavigation("data:text/html,<h1>x</h1>", origin))
        assertEquals(NavigationDecision.BLOCK, AlbusBridge.classifyWebViewNavigation("not a url", origin))
    }

    @Test
    fun `parseWebViewBridgeMessage fails closed on missing url origin mismatch malformed json and unknown types`() {
        val validReady = """{"type":"ready","data":{}}"""
        assertNull(AlbusBridge.parseWebViewBridgeMessage(validReady, null, origin))
        assertNull(AlbusBridge.parseWebViewBridgeMessage(validReady, "", origin))
        assertNull(AlbusBridge.parseWebViewBridgeMessage(validReady, "   ", origin))
        assertNull(AlbusBridge.parseWebViewBridgeMessage(validReady, "https://evil.test/page", origin))
        assertNull(AlbusBridge.parseWebViewBridgeMessage(validReady, "https://support.acme.test.evil.com/", origin))
        assertNull(AlbusBridge.parseWebViewBridgeMessage("not-json", "$origin/widget/native", origin))
        assertNull(AlbusBridge.parseWebViewBridgeMessage("""{"type":"eval","data":{}}""", "$origin/widget/native", origin))
        assertNull(AlbusBridge.parseWebViewBridgeMessage("""[1,2,3]""", "$origin/widget/native", origin))

        val parsed = AlbusBridge.parseWebViewBridgeMessage(
            """{"type":"unread","data":{"count":3}}""",
            "$origin/api/quills-public/acme/widget/native",
            origin,
        )
        assertNotNull(parsed)
        assertEquals("unread", parsed?.type)
        assertEquals(3L, parsed?.data?.get("count"))
    }

    @Test
    fun `command queue gates sendIfReady and clears pending on detach or clearPending`() {
        val queue = WebViewCommandQueue()
        val sent = ArrayList<String>()
        val host = AlbusWebViewHost { sent.add(it) }

        queue.attach(host)
        queue.sendIfReady(AlbusNativeCommand.Locale("fr"))
        assertTrue(sent.isEmpty())

        queue.send(AlbusNativeCommand.Theme(AlbusTheme.DARK))
        assertTrue(sent.isEmpty())
        queue.clearPending()

        queue.send(AlbusNativeCommand.Locale("de"))
        queue.markReady()
        queue.flush()
        assertEquals(1, sent.size)
        assertTrue(sent[0].contains("de"))

        queue.sendIfReady(AlbusNativeCommand.Close)
        assertEquals(2, sent.size)

        queue.attach(null)
        assertFalse(queue.isReady())
        queue.sendIfReady(AlbusNativeCommand.Close)
        assertEquals(2, sent.size)

        // markReady with a detached WebView must NOT mark ready
        queue.markReady()
        assertFalse(queue.isReady())
        assertFalse(queue.replaceAndSendIfReady(listOf(AlbusNativeCommand.Session("wgs_stale"))))
        assertEquals(2, sent.size)

        // Re-attaching later must NOT flush anything from replaceAndSendIfReady while detached
        queue.attach(host)
        queue.markReady()
        queue.flush()
        assertEquals(2, sent.size)
        assertTrue(queue.replaceAndSendIfReady(listOf(AlbusNativeCommand.Session("wgs_fresh"))))
        assertEquals(3, sent.size)
        assertTrue(sent[2].contains("wgs_fresh"))
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractInnerJson(script: String): Map<String, Any?> {
        val literal = script.removePrefix("window.QuillsNative&&window.QuillsNative.receive(")
            .removeSuffix(");true;")
        val inner = AlbusJson.parse(literal) as String
        return AlbusJson.parse(inner) as Map<String, Any?>
    }
}
