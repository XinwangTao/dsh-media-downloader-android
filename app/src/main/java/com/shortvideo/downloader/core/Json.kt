package com.shortvideo.downloader.core

/**
 * Minimal JSON tree + parser + renderer.
 *
 * Why not kotlinx.serialization or org.json:
 *  - org.json is a stub in the Android *unit test* JVM (android.jar), so the
 *    contract parity test could not run off-device.
 *  - kotlinx.serialization needs an extra compiler plugin artifact, i.e. one
 *    more thing that must download over a 0.04 MB/s Maven link.
 * The parser below is the whole JSON grammar (RFC 8259). The provider bodies in
 * fixtures/raw/ are JSON.parse-clean, so a standard parser is sufficient.
 *
 * Number rendering keeps 25 -> "25" (never "25.0") so the app's JSON output
 * stays byte-comparable with the positive fixtures under fixtures/positive.
 * Comparisons in tests are numeric anyway, but identical rendering makes diffs
 * readable.
 */
sealed interface J {
    data object Null : J
    data class Bool(val value: Boolean) : J
    data class Num(val value: Double) : J
    data class Str(val value: String) : J
    data class Arr(val items: List<J>) : J
    data class Obj(val map: LinkedHashMap<String, J>) : J
}

// ---- accessors -------------------------------------------------------------

val J.isNull: Boolean get() = this is J.Null

fun J.obj(): J.Obj? = this as? J.Obj
fun J.arr(): J.Arr? = this as? J.Arr
fun J.str(): String? = (this as? J.Str)?.value

fun J.Obj.get(key: String): J? = map[key]
fun J.Obj.str(key: String): String? = map[key]?.str()
fun J.Obj.long(key: String): Long? = (map[key] as? J.Num)?.value?.toLong()
fun J.Obj.int(key: String): Int? = long(key)?.toInt()
fun J.Obj.dbl(key: String): Double? = (map[key] as? J.Num)?.value
fun J.Obj.bool(key: String): Boolean? = (map[key] as? J.Bool)?.value
fun J.Obj.obj(key: String): J.Obj? = map[key] as? J.Obj
fun J.Obj.arr(key: String): J.Arr? = map[key] as? J.Arr

/** `null`-safe helper: returns null both when absent and when explicitly `null`. */
fun J.Obj.nullableStr(key: String): String? = str(key)

fun jobj(vararg pairs: Pair<String, J>): J.Obj {
    val m = LinkedHashMap<String, J>(pairs.size)
    for ((k, v) in pairs) m[k] = v
    return J.Obj(m)
}

fun jarr(items: List<J>): J.Arr = J.Arr(items)
fun J.Str.toJson(): J = this
fun String.j(): J = J.Str(this)
fun String?.jOrNull(): J = if (this == null) J.Null else J.Str(this)
fun Int?.jOrNull(): J = if (this == null) J.Null else J.Num(this.toDouble())
fun Long?.jOrNull(): J = if (this == null) J.Null else J.Num(this.toDouble())
fun Double?.jOrNull(): J = if (this == null) J.Null else J.Num(this)
fun Boolean.j(): J = J.Bool(this)
fun Boolean?.jOrNull(): J = if (this == null) J.Null else J.Bool(this)
fun Map<String, String>.toJson(): J.Obj {
    val m = LinkedHashMap<String, J>(size)
    for ((k, v) in this) m[k] = J.Str(v)
    return J.Obj(m)
}

// ---- parser ----------------------------------------------------------------

class JsonParseException(message: String, val offset: Int) : Exception("$message at offset $offset")

object JsonParser {
    fun parse(text: String): J {
        val p = Cursor(text)
        p.skipWs()
        val v = p.value()
        p.skipWs()
        if (!p.eof()) throw JsonParseException("trailing data", p.i)
        return v
    }

    private class Cursor(val s: String) {
        var i = 0
        fun eof() = i >= s.length
        fun peek(): Char = s[i]
        fun skipWs() {
            while (i < s.length) {
                when (s[i]) {
                    ' ', '\t', '\n', '\r' -> i++
                    else -> return
                }
            }
        }

        fun expect(c: Char) {
            if (eof() || s[i] != c) throw JsonParseException("expected '$c'", i)
            i++
        }

        fun value(): J {
            if (eof()) throw JsonParseException("unexpected end", i)
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> J.Str(string())
                't' -> literal("true", J.Bool(true))
                'f' -> literal("false", J.Bool(false))
                'n' -> literal("null", J.Null)
                else -> if (c == '-' || c in '0'..'9') num() else throw JsonParseException("unexpected '$c'", i)
            }
        }

        fun literal(word: String, v: J): J {
            if (!s.startsWith(word, i)) throw JsonParseException("bad literal", i)
            i += word.length
            return v
        }

        fun obj(): J {
            expect('{')
            val m = LinkedHashMap<String, J>()
            skipWs()
            if (!eof() && peek() == '}') { i++; return J.Obj(m) }
            while (true) {
                skipWs()
                val k = string()
                skipWs()
                expect(':')
                skipWs()
                m[k] = value()
                skipWs()
                if (eof()) throw JsonParseException("unterminated object", i)
                when (peek()) {
                    ',' -> { i++ }
                    '}' -> { i++; return J.Obj(m) }
                    else -> throw JsonParseException("expected , or }", i)
                }
            }
        }

        fun arr(): J {
            expect('[')
            val out = ArrayList<J>()
            skipWs()
            if (!eof() && peek() == ']') { i++; return J.Arr(out) }
            while (true) {
                skipWs()
                out.add(value())
                skipWs()
                if (eof()) throw JsonParseException("unterminated array", i)
                when (peek()) {
                    ',' -> { i++ }
                    ']' -> { i++; return J.Arr(out) }
                    else -> throw JsonParseException("expected , or ]", i)
                }
            }
        }

        fun string(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                if (eof()) throw JsonParseException("unterminated string", i)
                val c = s[i++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (eof()) throw JsonParseException("bad escape", i)
                        when (val e = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw JsonParseException("bad \\u escape", i)
                                val hex = s.substring(i, i + 4)
                                i += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> throw JsonParseException("bad escape '\\$e'", i)
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun num(): J {
            val start = i
            if (i < s.length && s[i] == '-') i++
            while (i < s.length && s[i] in '0'..'9') i++
            if (i < s.length && s[i] == '.') {
                i++
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                while (i < s.length && s[i] in '0'..'9') i++
            }
            val raw = s.substring(start, i)
            return J.Num(raw.toDoubleOrNull() ?: throw JsonParseException("bad number '$raw'", start))
        }
    }
}

// ---- renderer --------------------------------------------------------------

object JsonRenderer {
    fun render(v: J, pretty: Boolean = true): String {
        val sb = StringBuilder(4096)
        write(v, sb, if (pretty) 0 else -1)
        return sb.toString()
    }

    private fun indent(sb: StringBuilder, level: Int) {
        if (level < 0) return
        sb.append('\n')
        repeat(level) { sb.append("  ") }
    }

    private fun write(v: J, sb: StringBuilder, level: Int) {
        when (v) {
            is J.Null -> sb.append("null")
            is J.Bool -> sb.append(if (v.value) "true" else "false")
            is J.Num -> sb.append(numText(v.value))
            is J.Str -> quote(v.value, sb)
            is J.Arr -> {
                if (v.items.isEmpty()) { sb.append("[]"); return }
                sb.append('[')
                v.items.forEachIndexed { idx, item ->
                    if (idx > 0) sb.append(',')
                    if (level >= 0) indent(sb, level + 1)
                    write(item, sb, if (level >= 0) level + 1 else -1)
                }
                if (level >= 0) indent(sb, level)
                sb.append(']')
            }
            is J.Obj -> {
                if (v.map.isEmpty()) { sb.append("{}"); return }
                sb.append('{')
                var first = true
                for ((k, item) in v.map) {
                    if (!first) sb.append(',')
                    first = false
                    if (level >= 0) indent(sb, level + 1)
                    quote(k, sb)
                    sb.append(':')
                    if (level >= 0) sb.append(' ')
                    write(item, sb, if (level >= 0) level + 1 else -1)
                }
                if (level >= 0) indent(sb, level)
                sb.append('}')
            }
        }
    }

    /** 25.0 -> "25", not "25.0": matches JSON.stringify for integral values. */
    fun numText(d: Double): String {
        if (d.isNaN() || d.isInfinite()) return "null"
        if (d == Math.floor(d) && Math.abs(d) < 1e15) return d.toLong().toString()
        val t = d.toString()
        return t.removeSuffix(".0")
    }

    fun quote(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000c' -> sb.append("\\f")
                else -> if (c < ' ' || c.code == 0x7f) {
                    sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    fun quote(s: String): String {
        val sb = StringBuilder(s.length + 8)
        quote(s, sb)
        return sb.toString()
    }
}
