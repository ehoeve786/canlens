package com.ehoeve.canlens.core

/**
 * JSON enough to build a request body and read a reply: objects, arrays, strings, numbers, booleans and null.
 * The official org.json library is not on the plain JVM [core] module, so this stays here.
 */
internal sealed class Json {
    class Obj(val fields: Map<String, Json>) : Json() {
        operator fun get(key: String): Json? = fields[key]
    }
    class Arr(val items: List<Json>) : Json()
    class Str(val value: String) : Json()
    class Num(val value: Double) : Json()
    class Bool(val value: Boolean) : Json()
    data object Null : Json()

    val asObj: Obj? get() = this as? Obj
    val asArr: List<Json>? get() = (this as? Arr)?.items
    val asStr: String? get() = (this as? Str)?.value
    val asBool: Boolean? get() = (this as? Bool)?.value

    companion object {
        /** A JSON string literal, quotes included. */
        fun str(s: String) = "\"" + escape(s) + "\""

        /** An object; each [pairs] value is already JSON (a literal, [str], or a nested object or array). */
        fun obj(vararg pairs: Pair<String, String>) =
            "{" + pairs.joinToString(",") { (k, v) -> str(k) + ":" + v } + "}"

        fun arr(vararg items: String) = "[" + items.joinToString(",") + "]"

        fun escape(s: String) = buildString(s.length) {
            for (c in s) when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
            }
        }

        fun parse(text: String): Json = Parser(text).parse()
    }

    private class Parser(val s: String) {
        var i = 0

        fun parse(): Json {
            val value = value()
            skip()
            if (i != s.length) error("trailing JSON at $i")
            return value
        }

        fun value(): Json {
            skip()
            if (i >= s.length) error("cut off JSON")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> Str(string())
                't' -> keyword("true", Bool(true))
                'f' -> keyword("false", Bool(false))
                'n' -> keyword("null", Null)
                '-', in '0'..'9' -> num()
                else -> error("unexpected '$c' at $i")
            }
        }

        fun obj(): Obj {
            i++
            val fields = LinkedHashMap<String, Json>()
            skip()
            if (eat('}')) return Obj(fields)
            while (true) {
                skip()
                if (i >= s.length || s[i] != '"') error("object key at $i")
                val key = string()
                skip()
                if (!eat(':')) error("expected ':' at $i")
                fields[key] = value()
                skip()
                when {
                    eat('}') -> return Obj(fields)
                    eat(',') -> { }
                    else -> error("expected ',' or '}' at $i")
                }
            }
        }

        fun arr(): Arr {
            i++
            val items = ArrayList<Json>()
            skip()
            if (eat(']')) return Arr(items)
            while (true) {
                items += value()
                skip()
                when {
                    eat(']') -> return Arr(items)
                    eat(',') -> { }
                    else -> error("expected ',' or ']' at $i")
                }
            }
        }

        fun string(): String {
            i++
            val out = StringBuilder()
            while (i < s.length) {
                when (val c = s[i++]) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (i >= s.length) error("cut off escape")
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> out.append(e)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) error("cut off unicode escape")
                                out.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> error("bad escape '\\$e'")
                        }
                    }
                    else -> out.append(c)
                }
            }
            error("cut off string")
        }

        fun num(): Num {
            val start = i
            if (s[i] == '-') i++
            if (i < s.length && s[i] == '0') i++
            else while (i < s.length && s[i] in '0'..'9') i++
            if (i < s.length && s[i] == '.') {
                i++
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                while (i < s.length && s[i] in '0'..'9') i++
            }
            return Num(s.substring(start, i).toDouble())
        }

        fun keyword(word: String, value: Json): Json {
            if (!s.startsWith(word, i)) error("expected $word at $i")
            i += word.length
            return value
        }

        fun skip() { while (i < s.length && s[i] <= ' ') i++ }

        fun eat(c: Char): Boolean = if (i < s.length && s[i] == c) { i++; true } else false
    }
}
