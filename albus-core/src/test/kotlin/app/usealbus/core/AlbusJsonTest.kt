package app.usealbus.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AlbusJsonTest {
    @Test
    fun `round trips nested objects arrays primitives and special unicode escapes`() {
        val input = linkedMapOf<String, Any?>(
            "str" to "hello \"world\" \\ \n\r\t\b\u000C \u0001 \u2028 \u2029 emoji:\uD83D\uDE80",
            "int" to 42,
            "long" to 9_000_000_000L,
            "double" to 3.14159,
            "boolT" to true,
            "boolF" to false,
            "nil" to null,
            "list" to listOf("a", 1, true, null, mapOf("nested" to "ok")),
        )

        val encoded = AlbusJson.encode(input)
        assertTrue(encoded.contains("\\u2028"))
        assertTrue(encoded.contains("\\u2029"))
        assertTrue(encoded.contains("\\u0001"))

        val scriptSafe = AlbusJson.encode(mapOf("html" to "</script><img src=x>"))
        assertTrue(scriptSafe.contains("\\u003c/script\\u003e"))
        assertTrue(!scriptSafe.contains("<"))
        assertTrue(!scriptSafe.contains(">"))
        @Suppress("UNCHECKED_CAST")
        val decodedHtml = AlbusJson.parse(scriptSafe) as Map<String, Any?>
        assertEquals("</script><img src=x>", decodedHtml["html"])

        @Suppress("UNCHECKED_CAST")
        val decoded = AlbusJson.parse(encoded) as Map<String, Any?>
        assertEquals(input["str"], decoded["str"])
        assertEquals(42L, decoded["int"])
        assertEquals(9_000_000_000L, decoded["long"])
        assertEquals(3.14159, decoded["double"])
        assertEquals(true, decoded["boolT"])
        assertEquals(false, decoded["boolF"])
        assertNull(decoded["nil"])
        assertEquals(listOf("a", 1L, true, null, mapOf("nested" to "ok")), decoded["list"])
    }

    @Test
    fun `parses scientific notation negative numbers and unicode escapes`() {
        @Suppress("UNCHECKED_CAST")
        val decoded = AlbusJson.parse("""{"neg":-12,"exp":1.5e2,"u":"\u0041\u0062"}""") as Map<String, Any?>
        assertEquals(-12L, decoded["neg"])
        assertEquals(150.0, decoded["exp"])
        assertEquals("Ab", decoded["u"])
    }

    @Test
    fun `rejects malformed json and excessive nesting`() {
        val malformed = listOf(
            "",
            "{",
            """{"a":1,}""",
            """{"a":01}""",
            """{"a":1} trailing""",
            "{\"a\":\"unescaped\nnewline\"}",
            "[1, 2,]",
            "undefined",
        )
        for (sample in malformed) {
            assertThrows(AlbusJsonException::class.java, { AlbusJson.parse(sample) }, "Expected failure for: $sample")
            assertNull(AlbusJson.parseObjectOrNull(sample))
        }

        val deeplyNested = "[".repeat(80) + "]".repeat(80)
        assertThrows(AlbusJsonException::class.java) { AlbusJson.parse(deeplyNested) }
    }
}
