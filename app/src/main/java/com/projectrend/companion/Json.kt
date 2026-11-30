package com.projectrend.companion

/**
 * A minimal JSON model that keeps numbers as the exact digits the game wrote.
 *
 * The timeline records the export losslessly, so a number must come back out as the same token it
 * went in as: a round trip through Double could rewrite 1E+16 or drop digits from a long, and the
 * desktop would then replay a reading the game never wrote. Comparing raw tokens also makes the
 * diff exact, with no float equality questions.
 */
sealed class JV {
    data class Obj(val map: LinkedHashMap<String, JV>) : JV()
    data class Arr(val list: ArrayList<JV>) : JV()
    data class Str(val value: String) : JV()
    data class Num(val token: String) : JV()
    data class Bool(val value: Boolean) : JV()
    object Null : JV()

    fun deepCopy(): JV = when (this) {
        is Obj -> Obj(LinkedHashMap<String, JV>(map.size).also { m -> map.forEach { (k, v) -> m[k] = v.deepCopy() } })
        is Arr -> Arr(ArrayList<JV>(list.size).also { l -> list.forEach { l.add(it.deepCopy()) } })
        else -> this
    }
}

class JsonParseException(message: String) : Exception(message)

private val BOM: Char = 0xFEFF.toChar()

object Json {
    fun parse(text: String): JV {
        val p = Parser(text)
        p.skipWs()
        // A UTF-8 BOM decoded as text.
        if (p.pos < text.length && text[p.pos] == BOM) { p.pos++; p.skipWs() }
        val v = p.value()
        p.skipWs()
        if (p.pos != text.length) throw JsonParseException("Trailing data at ${p.pos}")
        return v
    }

    fun write(v: JV, out: StringBuilder = StringBuilder()): StringBuilder {
        when (v) {
            is JV.Obj -> {
                out.append('{')
                var first = true
                for ((k, child) in v.map) {
                    if (!first) out.append(',')
                    first = false
                    writeString(k, out)
                    out.append(':')
                    write(child, out)
                }
                out.append('}')
            }
            is JV.Arr -> {
                out.append('[')
                v.list.forEachIndexed { i, child ->
                    if (i > 0) out.append(',')
                    write(child, out)
                }
                out.append(']')
            }
            is JV.Str -> writeString(v.value, out)
            is JV.Num -> out.append(v.token)
            is JV.Bool -> out.append(if (v.value) "true" else "false")
            JV.Null -> out.append("null")
        }
        return out
    }

    fun writeString(s: String, out: StringBuilder) {
        out.append('"')
        for (c in s) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (c < ' ') {
                    out.append("\\u").append(String.format("%04x", c.code))
                } else out.append(c)
            }
        }
        out.append('"')
    }

    private class Parser(val s: String) {
        var pos = 0

        fun skipWs() {
            while (pos < s.length) {
                val c = s[pos]
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') pos++ else break
            }
        }

        fun value(): JV {
            skipWs()
            if (pos >= s.length) throw JsonParseException("Unexpected end")
            return when (val c = s[pos]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> JV.Str(string())
                't' -> literal("true", JV.Bool(true))
                'f' -> literal("false", JV.Bool(false))
                'n' -> literal("null", JV.Null)
                else -> if (c == '-' || c in '0'..'9') num() else throw JsonParseException("Unexpected '$c' at $pos")
            }
        }

        private fun literal(word: String, v: JV): JV {
            if (!s.startsWith(word, pos)) throw JsonParseException("Bad literal at $pos")
            pos += word.length
            return v
        }

        private fun num(): JV {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length) {
                val c = s[pos]
                if (c in '0'..'9' || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') pos++ else break
            }
            val token = s.substring(start, pos)
            if (token == "-" || token.isEmpty()) throw JsonParseException("Bad number at $start")
            return JV.Num(token)
        }

        private fun obj(): JV {
            pos++ // {
            val map = LinkedHashMap<String, JV>()
            skipWs()
            if (pos < s.length && s[pos] == '}') { pos++; return JV.Obj(map) }
            while (true) {
                skipWs()
                if (pos >= s.length || s[pos] != '"') throw JsonParseException("Expected key at $pos")
                val key = string()
                skipWs()
                if (pos >= s.length || s[pos] != ':') throw JsonParseException("Expected ':' at $pos")
                pos++
                map[key] = value()
                skipWs()
                if (pos >= s.length) throw JsonParseException("Unterminated object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return JV.Obj(map) }
                    else -> throw JsonParseException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun arr(): JV {
            pos++ // [
            val list = ArrayList<JV>()
            skipWs()
            if (pos < s.length && s[pos] == ']') { pos++; return JV.Arr(list) }
            while (true) {
                list.add(value())
                skipWs()
                if (pos >= s.length) throw JsonParseException("Unterminated array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return JV.Arr(list) }
                    else -> throw JsonParseException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun string(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= s.length) throw JsonParseException("Unterminated string")
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= s.length) throw JsonParseException("Bad escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw JsonParseException("Bad unicode escape")
                                sb.append(s.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw JsonParseException("Bad escape '\\$e'")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }
    }
}
