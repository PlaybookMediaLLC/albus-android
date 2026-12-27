package app.usealbus.core

/** Exception thrown when JSON parsing or encoding fails. */
class AlbusJsonException(message: String) : RuntimeException(message)

/**
 * Minimal, zero-dependency RFC-8259 JSON encoder and decoder.
 *
 * Guarantees identical behavior on pure JVM and Android runtimes without relying on Android
 * stubbed `org.json` classes or external JSON libraries.
 */
object AlbusJson {
    private const val MAX_DEPTH = 64

    fun encode(value: Any?): String {
        val sb = StringBuilder(128)
        writeValue(value, sb, 0)
        return sb.toString()
    }

    /** Encodes a single string as a quoted, escaped JSON string literal (JS-safe for U+2028/U+2029). */
    fun encodeString(value: String): String {
        val sb = StringBuilder(value.length + 2)
        writeString(value, sb)
        return sb.toString()
    }

    fun parse(raw: String): Any? {
        val parser = Parser(raw)
        val result = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.isAtEnd()) {
            throw AlbusJsonException("Unexpected trailing character at index ${parser.pos}")
        }
        return result
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObjectOrNull(raw: String?): Map<String, Any?>? {
        if (raw.isNullOrBlank()) return null
        return try {
            parse(raw) as? Map<String, Any?>
        } catch (_: AlbusJsonException) {
            null
        }
    }

    private fun writeValue(value: Any?, sb: StringBuilder, depth: Int) {
        if (depth > MAX_DEPTH) throw AlbusJsonException("Maximum JSON encoding depth exceeded")
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte -> sb.append(value.toString())
            is Double -> {
                if (!value.isFinite()) throw AlbusJsonException("Non-finite Double cannot be encoded as JSON")
                sb.append(value.toString())
            }
            is Float -> {
                if (!value.isFinite()) throw AlbusJsonException("Non-finite Float cannot be encoded as JSON")
                sb.append(value.toString())
            }
            is String -> writeString(value, sb)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    val key = k as? String
                        ?: throw AlbusJsonException("JSON object keys must be strings")
                    if (!first) sb.append(',')
                    first = false
                    writeString(key, sb)
                    sb.append(':')
                    writeValue(v, sb, depth + 1)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(item, sb, depth + 1)
                }
                sb.append(']')
            }
            is Array<*> -> {
                sb.append('[')
                for (i in value.indices) {
                    if (i > 0) sb.append(',')
                    writeValue(value[i], sb, depth + 1)
                }
                sb.append(']')
            }
            else -> throw AlbusJsonException("Unsupported JSON type: ${value::class.java.name}")
        }
    }

    private fun writeString(value: String, sb: StringBuilder) {
        sb.append('"')
        for (i in value.indices) {
            val ch = value[i]
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '<' -> sb.append("\\u003c")
                '>' -> sb.append("\\u003e")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private class Parser(private val src: String) {
        var pos: Int = 0
            private set

        fun isAtEnd(): Boolean = pos >= src.length

        fun skipWhitespace() {
            while (pos < src.length) {
                when (src[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun parseValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw AlbusJsonException("Maximum JSON nesting depth exceeded")
            skipWhitespace()
            if (isAtEnd()) throw AlbusJsonException("Unexpected end of JSON input")
            return when (src[pos]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw AlbusJsonException("Unexpected character '${src[pos]}' at index $pos")
            }
        }

        private fun parseObject(depth: Int): Map<String, Any?> {
            expect('{')
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (!isAtEnd() && src[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (isAtEnd() || src[pos] != '"') {
                    throw AlbusJsonException("Expected string key at index $pos")
                }
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue(depth)
                map[key] = value
                skipWhitespace()
                if (isAtEnd()) throw AlbusJsonException("Unterminated JSON object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw AlbusJsonException("Expected ',' or '}' at index $pos")
                }
            }
        }

        private fun parseArray(depth: Int): List<Any?> {
            expect('[')
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (!isAtEnd() && src[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue(depth))
                skipWhitespace()
                if (isAtEnd()) throw AlbusJsonException("Unterminated JSON array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw AlbusJsonException("Expected ',' or ']' at index $pos")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (isAtEnd()) throw AlbusJsonException("Unterminated escape sequence")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) {
                                    throw AlbusJsonException("Incomplete unicode escape at index $pos")
                                }
                                val hex = src.substring(pos, pos + 4)
                                val codeUnit = hex.toIntOrNull(16)
                                    ?: throw AlbusJsonException("Invalid unicode escape '\\u$hex'")
                                pos += 4
                                sb.append(codeUnit.toChar())
                            }
                            else -> throw AlbusJsonException("Invalid escape character '\\$esc'")
                        }
                    }
                    ch.code < 0x20 -> throw AlbusJsonException("Unescaped control character in JSON string")
                    else -> sb.append(ch)
                }
            }
            throw AlbusJsonException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            if (isAtEnd()) throw AlbusJsonException("Invalid number at index $start")
            if (src[pos] == '0') {
                pos++
                if (!isAtEnd() && src[pos] in '0'..'9') {
                    throw AlbusJsonException("Leading zeros are not allowed in JSON numbers")
                }
            } else if (src[pos] in '1'..'9') {
                while (!isAtEnd() && src[pos] in '0'..'9') pos++
            } else {
                throw AlbusJsonException("Invalid number at index $start")
            }

            var isFloat = false
            if (!isAtEnd() && src[pos] == '.') {
                isFloat = true
                pos++
                if (isAtEnd() || src[pos] !in '0'..'9') {
                    throw AlbusJsonException("Expected digit after decimal point at index $pos")
                }
                while (!isAtEnd() && src[pos] in '0'..'9') pos++
            }
            if (!isAtEnd() && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (!isAtEnd() && (src[pos] == '+' || src[pos] == '-')) pos++
                if (isAtEnd() || src[pos] !in '0'..'9') {
                    throw AlbusJsonException("Expected digit in exponent at index $pos")
                }
                while (!isAtEnd() && src[pos] in '0'..'9') pos++
            }

            val token = src.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull() ?: throw AlbusJsonException("Invalid floating-point number '$token'")
            } else {
                token.toLongOrNull()
                    ?: token.toDoubleOrNull()
                    ?: throw AlbusJsonException("Invalid integer '$token'")
            }
        }

        private fun <T> parseLiteral(expected: String, value: T): T {
            if (!src.startsWith(expected, pos)) {
                throw AlbusJsonException("Expected '$expected' at index $pos")
            }
            pos += expected.length
            return value
        }

        private fun expect(ch: Char) {
            if (isAtEnd() || src[pos] != ch) {
                throw AlbusJsonException("Expected '$ch' at index $pos")
            }
            pos++
        }
    }
}
