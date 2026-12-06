package com.ankidrive.app.anki

object MedicalTextCleaner {

    private val IMG_REGEX = Regex("""<img\b""", RegexOption.IGNORE_CASE)
    private val MATHJAX_REGEX = Regex("""\\\(|\\\[|\[\$\]|\$\$""")

    private val STYLE_REGEX = Regex("""<style\b[^>]*>.*?</style>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val SCRIPT_REGEX = Regex("""<script\b[^>]*>.*?</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val COMMENT_REGEX = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)
    private val SOUND_TAG_REGEX = Regex("""\[sound:[^\]]*\]""", RegexOption.IGNORE_CASE)
    private val TTS_TAG_REGEX = Regex("""\{\{tts[^}]*\}\}""", RegexOption.IGNORE_CASE)

    private val BLOCK_BREAK_REGEX = Regex("""<br\s*/?>|</div>|</p>|</li>|</tr>|<hr\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val SUB_SUP_TAG_REGEX = Regex("""</?(?:sub|sup)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val ANY_TAG_REGEX = Regex("""<[^>]+>""")
    private val NUMERIC_ENTITY_DEC = Regex("""&#(\d+);""")
    private val NUMERIC_ENTITY_HEX = Regex("""&#x([0-9a-fA-F]+);""")

    private val SUB_SUP_UNICODE = mapOf(
        '₀' to "0", '₁' to "1", '₂' to "2", '₃' to "3", '₄' to "4",
        '₅' to "5", '₆' to "6", '₇' to "7", '₈' to "8", '₉' to "9",
        '⁰' to "0", '¹' to "1", '²' to "2", '³' to "3", '⁴' to "4",
        '⁵' to "5", '⁶' to "6", '⁷' to "7", '⁸' to "8", '⁹' to "9",
        '⁺' to "+", '⁻' to "-"
    )

    private val SPEECH_SYMBOLS = listOf(
        "°C" to " degrees Celsius ",
        "°F" to " degrees Fahrenheit ",
        "°" to " degrees ",
        "↑" to " increased ",
        "↓" to " decreased ",
        "→" to " leads to ",
        "←" to " from ",
        "↔" to " equilibrium with ",
        "⇌" to " equilibrium with ",
        "≥" to " greater than or equal to ",
        "≤" to " less than or equal to ",
        "≈" to " approximately ",
        "±" to " plus or minus ",
        "≠" to " not equal to ",
        "µ" to " micro",
        "μ" to " micro",
        "α" to " alpha ",
        "β" to " beta ",
        "γ" to " gamma ",
        "δ" to " delta ",
        "Δ" to " delta ",
        "κ" to " kappa ",
        "Ω" to " ohms ",
        "×" to " times ",
        "÷" to " divided by ",
        "—" to ", ",
        "–" to ", ",
        "•" to ". "
    )

    fun hasImageOrMathJax(rawHtml: String): Boolean {
        return IMG_REGEX.containsMatchIn(rawHtml) || MATHJAX_REGEX.containsMatchIn(rawHtml)
    }

    fun cleanForSpeech(rawHtml: String): String {
        var text = stripNonContent(rawHtml)
        text = BLOCK_BREAK_REGEX.replace(text, ". ")
        text = SUB_SUP_TAG_REGEX.replace(text, "")
        text = ANY_TAG_REGEX.replace(text, " ")
        text = decodeEntities(text, forSpeech = true)
        text = replaceUnicodeSubSup(text)

        for ((sym, spoken) in SPEECH_SYMBOLS) {
            if (text.contains(sym)) {
                text = text.replace(sym, spoken)
            }
        }

        text = text.replace(Regex("""\s+"""), " ")
            .replace(Regex("""\s*([.,;:])\s*"""), "$1 ")
            .replace(Regex("""([.,])\s*([.,])+"""), "$1 ")
            .trim()
        return text
    }

    fun cleanForDisplay(rawHtml: String): String {
        var text = stripNonContent(rawHtml)
        text = BLOCK_BREAK_REGEX.replace(text, "\n")
        text = SUB_SUP_TAG_REGEX.replace(text, "")
        text = ANY_TAG_REGEX.replace(text, "")
        text = decodeEntities(text, forSpeech = false)
        text = replaceUnicodeSubSup(text)

        return text.lines()
            .map { it.replace(Regex("""[ \t]+"""), " ").trim() }
            .filterIndexed { index, line ->
                line.isNotEmpty() || index > 0
            }
            .joinToString("\n")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
    }

    private fun stripNonContent(rawHtml: String): String {
        var text = STYLE_REGEX.replace(rawHtml, "")
        text = SCRIPT_REGEX.replace(text, "")
        text = COMMENT_REGEX.replace(text, "")
        text = SOUND_TAG_REGEX.replace(text, "")
        text = TTS_TAG_REGEX.replace(text, "")
        return text
    }

    private fun decodeEntities(input: String, forSpeech: Boolean): String {
        var text = input
            .replace("&nbsp;", " ", ignoreCase = true)
            .replace("\u00A0", " ")
            .replace("&amp;", if (forSpeech) " and " else "&", ignoreCase = true)
            .replace("&lt;", if (forSpeech) " less than " else "<", ignoreCase = true)
            .replace("&gt;", if (forSpeech) " greater than " else ">", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'")
            .replace("&apos;", "'", ignoreCase = true)

        text = NUMERIC_ENTITY_DEC.replace(text) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null && code in 1..0x10FFFF) code.toChar().toString() else m.value
        }
        text = NUMERIC_ENTITY_HEX.replace(text) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code != null && code in 1..0x10FFFF) code.toChar().toString() else m.value
        }
        return text
    }

    private fun replaceUnicodeSubSup(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val rep = SUB_SUP_UNICODE[ch]
            if (rep != null) sb.append(rep) else sb.append(ch)
        }
        return sb.toString()
    }
}
