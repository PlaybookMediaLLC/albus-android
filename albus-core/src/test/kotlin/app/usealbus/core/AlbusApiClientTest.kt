package app.usealbus.core

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class AlbusApiClientTest {
    @Test
    fun `builds nativeHostUrl with encoded query parameters and supports custom baseUrl`() {
        val client = AlbusApiClient(
            AlbusConfiguration(
                instanceUrl = "https://support.acme.test/",
                workspace = "acme",
                product = "mobile-app",
            ),
        )
        assertEquals("https://support.acme.test", client.instanceOrigin)
        assertEquals("https://support.acme.test/api/quills-public/acme/widget", client.widgetBaseUrl)

        val url = client.nativeHostUrl(
            locale = "pt-BR",
            theme = AlbusTheme.DARK,
            mode = AlbusMode.SUPPORT,
            initial = AlbusPresentOptions(
                view = AlbusView.MESSAGES,
                conversationId = "conv_123",
                query = "billing help",
            ),
        )
        assertEquals(
            "https://support.acme.test/api/quills-public/acme/widget/native" +
                "?locale=pt-BR&theme=dark&product=mobile-app&mode=support&view=messages&conversationId=conv_123&query=billing+help",
            url,
        )

        val proxied = AlbusApiClient(
            AlbusConfiguration(
                instanceUrl = "https://support.acme.test",
                workspace = "acme",
                baseUrl = "https://proxy.acme.test/support/widget/",
            ),
        )
        assertEquals("https://proxy.acme.test", proxied.instanceOrigin)
        assertEquals("https://proxy.acme.test/support/widget/native", proxied.nativeHostUrl())
    }

    @Test
    fun `validates workspace and instanceUrl schemes`() {
        assertThrows(IllegalArgumentException::class.java) {
            AlbusApiClient(AlbusConfiguration(instanceUrl = "https://support.acme.test", workspace = "../bad"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            AlbusApiClient(AlbusConfiguration(instanceUrl = "javascript:alert(1)", workspace = "acme"))
        }
    }

    @Test
    fun `parses Retry-After seconds and HTTP-date clamped between 1s and 300s`() {
        val now = 1_700_000_000_000L
        assertEquals(1_000L, AlbusApiClient.parseRetryAfterMs("0", now))
        assertEquals(30_000L, AlbusApiClient.parseRetryAfterMs("30", now))
        assertEquals(300_000L, AlbusApiClient.parseRetryAfterMs("9999", now))

        val futureDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(
            Instant.ofEpochMilli(now + 45_000L).atOffset(ZoneOffset.UTC),
        )
        assertEquals(45_000L, AlbusApiClient.parseRetryAfterMs(futureDate, now))

        val farFutureDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(
            Instant.ofEpochMilli(now + 900_000L).atOffset(ZoneOffset.UTC),
        )
        assertEquals(300_000L, AlbusApiClient.parseRetryAfterMs(farFutureDate, now))
    }

    @Test
    fun `HttpUrlConnectionTransport executes real GET POST and DELETE with body over HTTP`() = runTest {
        val seen = ArrayList<Triple<String, String, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/quills-public/acme/widget") { exchange ->
            val method = exchange.requestMethod
            val path = exchange.requestURI.path
            val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            seen.add(Triple(method, path, body))

            val (status, respJson) = when {
                method == "GET" && path.endsWith("/config.json") ->
                    200 to """{"config":{"workspaceSlug":"acme-real"}}"""
                method == "POST" && path.endsWith("/push-devices") ->
                    200 to """{"registered":true,"pushConfigured":true}"""
                method == "DELETE" && path.endsWith("/push-devices") ->
                    200 to """{"changed":true}"""
                method == "DELETE" && path.endsWith("/session") ->
                    200 to """{"revoked":true}"""
                else -> 404 to """{"message":"Not found"}"""
            }
            val bytes = respJson.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val client = AlbusApiClient(
                config = AlbusConfiguration(instanceUrl = baseUrl, workspace = "acme"),
                transport = HttpUrlConnectionTransport(),
            )
            assertEquals("acme-real", client.fetchWorkspaceSlug())
            val reg = client.registerPushDevice(
                token = "wgs_test",
                deviceToken = "fcm_tok",
                appId = "com.acme.android",
            )
            assertEquals(AlbusPushRegistrationResult(registered = true, pushConfigured = true), reg)
            assertTrue(client.unregisterPushDevice("wgs_test", "fcm_tok"))
            client.revokeSession("wgs_test")

            assertEquals(4, seen.size)
            assertEquals("DELETE", seen[2].first)
            assertTrue(seen[2].third.contains("\"token\":\"fcm_tok\""))
        } finally {
            server.stop(0)
        }
    }
}
