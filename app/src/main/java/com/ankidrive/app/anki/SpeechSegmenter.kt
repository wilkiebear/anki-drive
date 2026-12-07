package com.ankidrive.app.anki

/**
 * Splits speech text into plain and bracketed parts so the bracketed parts can be spoken in a
 * slightly different voice.
 *
 * Round "( )" and square "[ ]" brackets count, including nested ones (the whole outer
 * bracketed span is one bracketed segment). Brackets are removed from the output: the change of
 * voice is the cue. An opening bracket without a matching close is left as ordinary text, so
 * stray symbols never swallow the rest of a card.
 */
object SpeechSegmenter {

    data class Segment(val text: String, val bracketed: Boolean)

    private val OPENERS = mapOf('(' to ')', '[' to ']')

    fun split(input: String): List<Segment> {
        val out = mutableListOf<Segment>()
        val plain = StringBuilder()
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            val close = OPENERS[ch]
            val end = if (close != null) findMatching(input, i) else -1
            if (end > i) {
                val inner = input.substring(i + 1, end).trim()
                if (inner.isNotEmpty()) {
                    flushPlain(plain, out)
                    out.add(Segment(stripBrackets(inner), bracketed = true))
                }
                i = end + 1
            } else {
                plain.append(ch)
                i++
            }
        }
        flushPlain(plain, out)
        // A punctuation-only piece (e.g. the "." after a closing bracket) spoken on its own can
        // be read out literally ("full stop"), so drop pieces with nothing pronounceable.
        return out.filter { seg -> seg.text.any { it.isLetterOrDigit() } }
    }

    /** Index of the bracket closing the one at [openIdx], honouring nesting; -1 if unbalanced. */
    private fun findMatching(s: String, openIdx: Int): Int {
        val stack = ArrayDeque<Char>()
        for (j in openIdx until s.length) {
            val c = s[j]
            val expectedClose = OPENERS[c]
            if (expectedClose != null) {
                stack.addLast(expectedClose)
            } else if (c == ')' || c == ']') {
                if (stack.isEmpty() || stack.last() != c) return -1
                stack.removeLast()
                if (stack.isEmpty()) return j
            }
        }
        return -1
    }

    /** Inner brackets of a nested span are dropped; the whole span already sounds different. */
    private fun stripBrackets(s: String): String =
        s.replace(Regex("""[()\[\]]"""), " ").replace(Regex("""\s+"""), " ").trim()

    private fun flushPlain(sb: StringBuilder, out: MutableList<Segment>) {
        val text = sb.toString().replace(Regex("""\s+"""), " ").trim()
        if (text.isNotEmpty()) out.add(Segment(text, bracketed = false))
        sb.clear()
    }
}
