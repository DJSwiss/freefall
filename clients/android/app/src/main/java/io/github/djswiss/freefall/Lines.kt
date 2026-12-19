package io.github.djswiss.freefall

/**
 * The command lines the brain sends in `computer.commands`: the same grammar
 * as the Python, Swift and Rust parsers (clients/core/src/lines.rs).
 *
 * ```
 * move X Y            click X Y [left|right|middle] [xN]    double X Y
 * drag X1 Y1 X2 Y2    scroll X Y DX DY                       type "text"
 * press KEY[+KEY]     hold KEY | release KEY                 wait MS
 * press #N            type #N "text"                         focus #N
 * open "App or link"
 * inspect/say/done/note/task/point ...   (no input: acknowledged as noop)
 * ```
 */
sealed class Line {
    data class Move(val x: Long, val y: Long) : Line()
    data class Click(val x: Long, val y: Long, val button: String, val count: Int) : Line()
    data class Double(val x: Long, val y: Long) : Line()
    data class Drag(val x1: Long, val y1: Long, val x2: Long, val y2: Long) : Line()
    data class Scroll(val x: Long, val y: Long, val dx: Long, val dy: Long) : Line()
    data class Type(val text: String) : Line()
    data class Press(val keys: List<String>) : Line()
    data class Hold(val key: String) : Line()
    data class Release(val key: String) : Line()
    data class Wait(val ms: Long) : Line()
    data class PressElement(val n: Int) : Line()
    data class TypeElement(val n: Int, val text: String) : Line()
    data class FocusElement(val n: Int) : Line()
    data class Open(val target: String) : Line()
    data class NoInput(val verb: String) : Line()

    val postsInput: Boolean get() = this !is NoInput && this !is Wait
    val isElement: Boolean get() = this is PressElement || this is TypeElement || this is FocusElement

    companion object {
        const val MAX_TYPE_CHARS = 2_000
        const val MAX_WAIT_MS = 10_000L
        const val MAX_OPEN_CHARS = 200

        class ParseError(msg: String) : Exception(msg)

        private fun tokens(rest: String): Iterator<String> =
            rest.split(Regex("[\\s,]+")).filter { it.isNotEmpty() }.iterator()

        private fun Iterator<String>.nextOrNull(): String? = if (hasNext()) next() else null

        /** A whole or decimal number in the i32 range, rounded half to even. */
        private fun int(tok: String?): Long {
            val t = tok ?: throw ParseError("missing number")
            val unsigned = t.removePrefix("-")
            val parts = unsigned.split('.', limit = 2)
            val whole = parts[0]
            val part = if (parts.size > 1) parts[1] else "0"
            if (listOf(whole, part).any { s -> s.isEmpty() || !s.all { it in '0'..'9' } }) {
                throw ParseError("not a number")
            }
            val v = t.toDoubleOrNull() ?: throw ParseError("not a number")
            if (v < Int.MIN_VALUE.toDouble() || v > Int.MAX_VALUE.toDouble()) throw ParseError("number out of range")
            return Math.rint(v).toLong()
        }

        private fun isWord(c: Char) = c.isLetterOrDigit() || c == '_'

        private fun isQuoted(s: String) =
            s.length >= 2 && (s[0] == '"' || s[0] == '\'') && s.first() == s.last()

        /** Quoted (`"` or `'`, with \\ \" \' \n \t escapes) or as written. */
        private fun unquote(raw: String): String {
            val s = raw.trim()
            val quote = s.firstOrNull()?.takeIf { it == '"' || it == '\'' } ?: return s
            var escaped = false
            var closed = false
            for (c in s.substring(1)) {
                if (!escaped && c == quote) { closed = true; break }
                escaped = !escaped && c == '\\'
            }
            if (!closed) throw ParseError("unterminated string")
            if (!isQuoted(s)) return s
            val out = StringBuilder()
            val body = s.substring(1, s.length - 1)
            var i = 0
            while (i < body.length) {
                val c = body[i++]
                if (c != '\\') { out.append(c); continue }
                if (i >= body.length) { out.append('\\'); break }
                when (val e = body[i++]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    '"', '\'', '\\' -> out.append(e)
                    else -> out.append('\\').append(e)
                }
            }
            return out.toString()
        }

        private fun typed(text: String): String {
            val n = text.codePointCount(0, text.length)
            if (n == 0) throw ParseError("type needs text")
            if (n > MAX_TYPE_CHARS) throw ParseError("text too long")
            return text
        }

        private fun combo(rest: String): List<String> {
            if (!rest.contains('+')) {
                return listOf(tokens(rest).nextOrNull()?.lowercase() ?: throw ParseError("missing key"))
            }
            val text = rest.filterNot { it.isWhitespace() }.lowercase()
            val keys = text.split('+').toMutableList()
            if (text.endsWith("++")) {
                repeat(2) { keys.removeAt(keys.size - 1) }
                keys.add("+")
            }
            if (keys.any { it.isEmpty() }) throw ParseError("empty key in combo")
            return keys
        }

        private fun canonical(verb: String) = when (verb) {
            "doubleclick", "double_click", "dblclick" -> "double"
            "rightclick", "right_click" -> "click"
            "mouse_move", "hover" -> "move"
            "key", "hotkey", "keypress" -> "press"
            "sleep" -> "wait"
            "finish" -> "done"
            "write" -> "type"
            else -> verb
        }

        fun parse(raw: String): Line {
            val line = raw.trim()
            val end = line.indexOfFirst { !(it in 'a'..'z' || it in 'A'..'Z' || it == '_') }.let { if (it < 0) line.length else it }
            val word = line.substring(0, end).lowercase()
            val restRaw = line.substring(end)
            if (restRaw.isNotEmpty() && isWord(restRaw[0])) {
                throw ParseError("unknown verb ${line.split(Regex("\\s+")).firstOrNull().orEmpty()}")
            }
            val right = word == "rightclick" || word == "right_click"
            val verb = canonical(word)
            val rest = restRaw.trim()
            if (verb == "focus" || (verb in setOf("press", "click", "type") && rest.startsWith("#"))) {
                return element(verb, right, rest)
            }
            val quoted = rest.removePrefix(":")
            val toks = tokens(rest)
            return when (verb) {
                "move" -> Move(int(toks.nextOrNull()), int(toks.nextOrNull()))
                "click" -> {
                    val x = int(toks.nextOrNull()); val y = int(toks.nextOrNull())
                    var button = if (right) "right" else "left"
                    var count = 1
                    for (t in toks) when (t.lowercase()) {
                        "left", "right", "middle" -> button = t.lowercase()
                        "x1" -> count = 1
                        "x2" -> count = 2
                        "x3" -> count = 3
                        else -> throw ParseError("unknown click option $t")
                    }
                    Click(x, y, button, count)
                }
                "double" -> Double(int(toks.nextOrNull()), int(toks.nextOrNull()))
                "drag" -> Drag(int(toks.nextOrNull()), int(toks.nextOrNull()), int(toks.nextOrNull()), int(toks.nextOrNull()))
                "scroll" -> Scroll(int(toks.nextOrNull()), int(toks.nextOrNull()), int(toks.nextOrNull()), int(toks.nextOrNull()))
                "type" -> Type(typed(unquote(quoted)))
                "press" -> Press(combo(rest))
                "hold", "release" -> {
                    var key = toks.nextOrNull()?.lowercase() ?: throw ParseError("missing key")
                    if (key == "mouse") {
                        val button = toks.nextOrNull()?.lowercase() ?: "left"
                        if (button !in setOf("left", "right", "middle")) throw ParseError("unknown mouse button $button")
                        key = "mouse_$button"
                    }
                    if (verb == "hold") Hold(key) else Release(key)
                }
                "wait" -> {
                    val ms = int(toks.nextOrNull())
                    if (ms !in 0..MAX_WAIT_MS) throw ParseError("wait out of range")
                    Wait(ms)
                }
                "open" -> {
                    val target = unquote(quoted)
                    if (target.isBlank() || target.codePointCount(0, target.length) > MAX_OPEN_CHARS || target.any { it.isISOControl() }) {
                        throw ParseError("open needs an app name or a link")
                    }
                    Open(target)
                }
                "inspect", "say", "done", "note", "task", "point" -> NoInput(verb)
                "" -> throw ParseError("empty line")
                else -> throw ParseError("unknown verb $verb")
            }
        }

        private fun element(verb: String, right: Boolean, rest: String): Line {
            val digits = rest.removePrefix("#")
            if (digits.length == rest.length) throw ParseError("missing #N")
            val endIdx = digits.indexOfFirst { it !in '0'..'9' }.let { if (it < 0) digits.length else it }
            val n = digits.substring(0, endIdx).toIntOrNull()
            val tailRaw = digits.substring(endIdx)
            if (n == null || n !in 1..100_000 || (tailRaw.isNotEmpty() && isWord(tailRaw[0]))) throw ParseError("bad element id")
            val tail = tailRaw.trim()
            if (verb == "type") {
                if (!isQuoted(tail)) throw ParseError("type #N needs quoted text")
                return TypeElement(n, typed(unquote(tail)))
            }
            if (right || tail.isNotEmpty()) throw ParseError("$verb #N takes no options")
            return if (verb == "focus") FocusElement(n) else PressElement(n)
        }
    }
}
