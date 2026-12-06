package app.orchard.tv.system

import org.json.JSONArray
import org.json.JSONObject

/**
 * 宽松 JSON：TVBox 配置几乎都是手写/脚本生成的，经常带注释、单引号、裸键、尾逗号。
 *
 * 直接用 `JSONObject(text)` 会因为 `// 注释` 这种小毛病整份配置失败——用户看到的只是
 * 「导入失败」，而真正的站点明明在文件里。这里先做一遍文本规整再交给 org.json：
 *
 * - BOM；各种注释（行注释、星号块注释、行首 `#`）
 * - 单引号字符串 → 双引号（内部的 `"` 自动转义）
 * - 裸键 `{key: 1}` → `{"key": 1}`
 * - `[1,2,]`、`{"a":1,}` 的尾逗号
 * - 字符串里裸的换行/制表符转义掉
 *
 * 全部按字符状态机走，不做正则替换——正则分不清「字符串里的逗号」和「结构里的逗号」。
 */
object LenientJson {

    fun objectOrNull(text: String): JSONObject? = runCatching { JSONObject(sanitize(text)) }.getOrNull()

    fun arrayOrNull(text: String): JSONArray? = runCatching { JSONArray(sanitize(text)) }.getOrNull()

    /** 规整后交给调用方自己解析（需要拿到异常时用）。 */
    fun sanitize(raw: String): String = Cleaner(raw).run()

    private class Cleaner(private val src: String) {
        private val out = StringBuilder(src.length + 64)
        private var i = 0

        fun run(): String {
            // BOM 会让 JSONObject 直接报 "not a primitive"
            if (src.isNotEmpty() && src[0] == '\uFEFF') i = 1
            var lineStart = true
            while (i < src.length) {
                val c = src[i]
                when {
                    c == '"' -> { copyDoubleQuoted(); lineStart = false }
                    c == '\'' -> { copySingleQuoted(); lineStart = false }
                    c == '/' && peek(1) == '/' -> skipLine()
                    c == '/' && peek(1) == '*' -> skipBlock()
                    c == '#' && lineStart -> skipLine()
                    c == '\n' -> { out.append(c); i++; lineStart = true }
                    c == ' ' || c == '\t' || c == '\r' -> { out.append(c); i++ }
                    c == ',' -> { i++; if (eatsTrailingComma()) continue else out.append(','); lineStart = false }
                    c == '{' || c == '[' -> { out.append(c); i++; lineStart = false }
                    c == '}' || c == ']' -> { i++; eatsTrailingComma(); out.append(c); lineStart = false }
                    isKeyStart(c) && expectingKey() -> { copyBareKey(); lineStart = false }
                    else -> { out.append(c); i++; lineStart = false }
                }
            }
            // 数组/对象后面多出来的逗号已经在上面吃掉了；结尾的空格无关紧要
            return out.toString()
        }

        private fun peek(delta: Int): Char? = src.getOrNull(i + delta)

        private fun skipLine() {
            while (i < src.length && src[i] != '\n') i++
        }

        private fun skipBlock() {
            i += 2
            while (i < src.length && !(src[i] == '*' && peek(1) == '/')) i++
            i = (i + 2).coerceAtMost(src.length)
        }

        private fun copyDoubleQuoted() {
            out.append('"'); i++
            while (i < src.length) {
                val c = src[i]
                when {
                    c == '\\' && i + 1 < src.length -> { out.append(c).append(src[i + 1]); i += 2 }
                    c == '"' -> { out.append('"'); i++; return }
                    c == '\n' -> { out.append("\\n"); i++ }
                    c == '\r' -> i++
                    c == '\t' -> { out.append("\\t"); i++ }
                    c < ' ' -> i++
                    else -> { out.append(c); i++ }
                }
            }
        }

        private fun copySingleQuoted() {
            out.append('"'); i++
            while (i < src.length) {
                val c = src[i]
                when {
                    c == '\\' && i + 1 < src.length -> {
                        val n = src[i + 1]
                        when (n) {
                            '\'' -> out.append('\'')          // 单引号里的 \' 只是转义引号本身
                            '"' -> out.append("\\\"")         // 输出到双引号字符串里要再转义
                            else -> out.append('\\').append(n)
                        }
                        i += 2
                    }
                    c == '\'' -> { out.append('"'); i++; return }
                    c == '"' -> { out.append("\\\""); i++ }   // 单引号串里的 " 必须转义
                    c == '\n' -> { out.append("\\n"); i++ }
                    c == '\t' -> { out.append("\\t"); i++ }
                    else -> { out.append(c); i++ }
                }
            }
        }

        private fun isKeyStart(c: Char): Boolean = c.isLetter() || c == '_' || c == '$'

        /** 上一个有意义的字符是 `{` 或 `,` 时，接下来出现的标识符是「键」。 */
        private fun expectingKey(): Boolean {
            var j = out.length - 1
            while (j >= 0 && out[j].isWhitespace()) j--
            return j >= 0 && (out[j] == '{' || out[j] == ',')
        }

        private fun copyBareKey() {
            val start = i
            while (i < src.length && (src[i].isLetterOrDigit() || src[i] == '_' || src[i] == '$' || src[i] == '-')) i++
            val name = src.substring(start, i)
            var j = i
            while (j < src.length && src[j].isWhitespace()) j++
            if (j < src.length && src[j] == ':') {
                out.append('"').append(name).append('"')
            } else {
                out.append(name)   // 不是键（例如裸字面量），原样写回
            }
        }

        /** 删掉 `,]` / `,}` 这种尾逗号：当前字符是逗号/花括号时判断前面那个非空白是不是逗号。 */
        private fun eatsTrailingComma(): Boolean {
            var j = out.length - 1
            while (j >= 0 && out[j].isWhitespace()) j--
            if (j >= 0 && out[j] == ',') { out.setLength(j); return true }
            return false
        }
    }
}
