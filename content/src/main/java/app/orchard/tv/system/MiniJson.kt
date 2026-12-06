package app.orchard.tv.system

/**
 * 零依赖轻量 JSON 编解码器。
 *
 * `content` 模块的 JVM 单测不引 Robolectric 或外部 `org.json`，Android 桩包在纯 JVM 下
 * 会把 `org.json.JSONObject` 变成空桩；因此与磁盘缓存、分类解析相关的代码统一走这里，
 * 保证离线环境、单测与真机行为完全一致。
 */
object MiniJson {

    fun parse(text: String): Any? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        return Parser(trimmed).readValue()
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?>? = parse(text) as? Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    fun parseArray(text: String): List<Any?>? = parse(text) as? List<Any?>

    fun encode(value: Any?): String {
        val sb = StringBuilder(256)
        writeValue(sb, value)
        return sb.toString()
    }

    fun str(map: Map<String, Any?>?, key: String, default: String = ""): String {
        val v = map?.get(key) ?: return default
        return when (v) {
            is String -> v
            is Number, is Boolean -> v.toString()
            else -> default
        }
    }

    fun lng(map: Map<String, Any?>?, key: String, default: Long = 0L): Long {
        val v = map?.get(key) ?: return default
        return when (v) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull() ?: default
            else -> default
        }
    }

    fun int(map: Map<String, Any?>?, key: String, default: Int = 0): Int =
        lng(map, key, default.toLong()).toInt()

    @Suppress("UNCHECKED_CAST")
    fun objList(map: Map<String, Any?>?, key: String): List<Map<String, Any?>> {
        val arr = map?.get(key) as? List<Any?> ?: return emptyList()
        return arr.mapNotNull { it as? Map<String, Any?> }
    }

    @Suppress("UNCHECKED_CAST")
    fun strList(map: Map<String, Any?>?, key: String): List<String> {
        val arr = map?.get(key) as? List<Any?> ?: return emptyList()
        return arr.mapNotNull { it?.toString() }
    }

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Number -> sb.append(value.toString())
            is String -> writeString(sb, value)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (k == null) continue
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    writeValue(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, item)
                }
                sb.append(']')
            }
            else -> writeString(sb, value.toString())
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) {
                    sb.append(String.format(java.util.Locale.US, "\\u%04x", c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    private class Parser(private val s: String) {
        private var pos = 0

        fun readValue(): Any? {
            skipWs()
            if (pos >= s.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (val ch = s[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                '-', in '0'..'9' -> readNumber()
                else -> throw IllegalArgumentException("Unexpected char '$ch' at $pos")
            }
        }

        private fun readObject(): Map<String, Any?> {
            pos++ // '{'
            skipWs()
            val map = LinkedHashMap<String, Any?>()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return map
            }
            while (pos < s.length) {
                skipWs()
                if (pos >= s.length || s[pos] != '"') {
                    throw IllegalArgumentException("Expected string key at $pos")
                }
                val key = readString()
                skipWs()
                if (pos >= s.length || s[pos] != ':') {
                    throw IllegalArgumentException("Expected ':' at $pos")
                }
                pos++
                map[key] = readValue()
                skipWs()
                if (pos >= s.length) break
                when (s[pos]) {
                    ',' -> {
                        pos++
                        skipWs()
                        if (pos < s.length && s[pos] == '}') {
                            pos++
                            return map
                        }
                    }
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
            throw IllegalArgumentException("Unclosed object")
        }

        private fun readArray(): List<Any?> {
            pos++ // '['
            skipWs()
            val list = ArrayList<Any?>()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return list
            }
            while (pos < s.length) {
                list += readValue()
                skipWs()
                if (pos >= s.length) break
                when (s[pos]) {
                    ',' -> {
                        pos++
                        skipWs()
                        if (pos < s.length && s[pos] == ']') {
                            pos++
                            return list
                        }
                    }
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
            throw IllegalArgumentException("Unclosed array")
        }

        private fun readString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (pos >= s.length) throw IllegalArgumentException("Unterminated escape")
                    when (val esc = s[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > s.length) throw IllegalArgumentException("Bad unicode escape")
                            val code = s.substring(pos, pos + 4).toInt(16)
                            sb.append(code.toChar())
                            pos += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun readLiteral(lit: String, result: Any?): Any? {
            if (!s.regionMatches(pos, lit, 0, lit.length)) {
                throw IllegalArgumentException("Expected $lit at $pos")
            }
            pos += lit.length
            return result
        }

        private fun readNumber(): Number {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && s[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < s.length && s[pos] == '.') {
                isFloat = true
                pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            val raw = s.substring(start, pos)
            return if (isFloat) raw.toDouble() else raw.toLongOrNull() ?: raw.toDouble()
        }

        private fun skipWs() {
            while (pos < s.length) {
                val c = s[pos]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++ else break
            }
        }
    }
}
