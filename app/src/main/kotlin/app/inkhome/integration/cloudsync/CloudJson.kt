package app.inkhome.integration.cloudsync

/**
 * Minimal pure-Kotlin RFC 8259 JSON parser so cloud API clients can be thoroughly
 * unit-tested on JVM without stubbed android.jar org.json or third-party dependencies.
 */
internal sealed interface JsonVal {
    data class Obj(val map: Map<String, JsonVal>) : JsonVal {
        fun obj(key: String): Obj? = map[key] as? Obj
        fun arr(key: String): Arr? = map[key] as? Arr
        fun str(key: String): String? = (map[key] as? Str)?.value
        fun long(key: String): Long? = when (val v = map[key]) {
            is Num -> v.raw.toLongOrNull() ?: v.raw.toDoubleOrNull()?.toLong()
            is Str -> v.value.toLongOrNull()
            else -> null
        }
    }

    data class Arr(val items: List<JsonVal>) : JsonVal
    data class Str(val value: String) : JsonVal
    data class Num(val raw: String) : JsonVal
    data class Bool(val value: Boolean) : JsonVal
    data object Null : JsonVal
}

internal object CloudJson {
    private const val MAX_DEPTH = 32

    fun parseObject(text: String): JsonVal.Obj {
        val value = parse(text)
        return value as? JsonVal.Obj ?: throw IllegalArgumentException("Expected JSON object")
    }

    fun parse(text: String): JsonVal {
        val parser = Parser(text)
        val result = parser.readValue(0)
        parser.skipWs()
        if (!parser.eof()) throw IllegalArgumentException("Trailing JSON content at ${parser.pos}")
        return result
    }

    private class Parser(private val s: String) {
        var pos: Int = 0

        fun eof(): Boolean = pos >= s.length

        fun skipWs() {
            while (pos < s.length && s[pos] <= ' ') pos++
        }

        fun readValue(depth: Int): JsonVal {
            if (depth > MAX_DEPTH) throw IllegalArgumentException("JSON nesting too deep")
            skipWs()
            if (eof()) throw IllegalArgumentException("Unexpected end of JSON")
            return when (val ch = s[pos]) {
                '{' -> readObject(depth + 1)
                '[' -> readArray(depth + 1)
                '"' -> JsonVal.Str(readString())
                't' -> { expect("true"); JsonVal.Bool(true) }
                'f' -> { expect("false"); JsonVal.Bool(false) }
                'n' -> { expect("null"); JsonVal.Null }
                '-', in '0'..'9' -> JsonVal.Num(readNumber())
                else -> throw IllegalArgumentException("Unexpected JSON char '$ch' at $pos")
            }
        }

        private fun readObject(depth: Int): JsonVal.Obj {
            pos++ // '{'
            skipWs()
            val map = LinkedHashMap<String, JsonVal>()
            if (!eof() && s[pos] == '}') {
                pos++
                return JsonVal.Obj(map)
            }
            while (true) {
                skipWs()
                if (eof() || s[pos] != '"') throw IllegalArgumentException("Expected key at $pos")
                val key = readString()
                skipWs()
                if (eof() || s[pos] != ':') throw IllegalArgumentException("Expected ':' at $pos")
                pos++
                map[key] = readValue(depth)
                skipWs()
                if (eof()) throw IllegalArgumentException("Unterminated object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return JsonVal.Obj(map) }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun readArray(depth: Int): JsonVal.Arr {
            pos++ // '['
            skipWs()
            val list = ArrayList<JsonVal>()
            if (!eof() && s[pos] == ']') {
                pos++
                return JsonVal.Arr(list)
            }
            while (true) {
                list += readValue(depth)
                skipWs()
                if (eof()) throw IllegalArgumentException("Unterminated array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return JsonVal.Arr(list) }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun readString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < s.length) {
                val ch = s[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= s.length) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = s[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw IllegalArgumentException("Short unicode escape")
                                val hex = s.substring(pos, pos + 4)
                                pos += 4
                                val code = hex.toIntOrNull(16)
                                    ?: throw IllegalArgumentException("Invalid unicode escape: $hex")
                                sb.append(code.toChar())
                            }
                            else -> throw IllegalArgumentException("Unknown escape '\\$esc'")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun readNumber(): String {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && s[pos] in '0'..'9') pos++
            if (pos < s.length && s[pos] == '.') {
                pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            return s.substring(start, pos)
        }

        private fun expect(literal: String) {
            if (!s.startsWith(literal, pos)) {
                throw IllegalArgumentException("Expected '$literal' at $pos")
            }
            pos += literal.length
        }
    }
}
