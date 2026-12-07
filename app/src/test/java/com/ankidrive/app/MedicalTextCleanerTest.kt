package com.ankidrive.app

import com.ankidrive.app.anki.MedicalTextCleaner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MedicalTextCleanerTest {

    @Test
    fun `strips subscripts and superscripts cleanly for speech`() {
        val raw = "PaCO<sub>2</sub> 40 mmHg, Ca<sup>2+</sup>, HCO<sub>3</sub><sup>-</sup>, dyn·s·cm<sup>-5</sup>"
        val speech = MedicalTextCleaner.cleanForSpeech(raw)
        assertEquals("PaCO2 40 mmHg, Ca2+, HCO3-, dyn·s·cm-5", speech)
    }

    @Test
    fun `expands medical symbols for natural speech`() {
        val raw = "↑ JVP &amp; ↓ CO → pulmonary oedema (≥ 20 µg/kg at 37°C)"
        val speech = MedicalTextCleaner.cleanForSpeech(raw)
        assertTrue(speech.contains("increased JVP"))
        assertTrue(speech.contains("decreased CO"))
        assertTrue(speech.contains("leads to pulmonary oedema"))
        assertTrue(speech.contains("greater than or equal to 20 microg/kg"))
        assertTrue(speech.contains("37 degrees Celsius"))
    }

    @Test
    fun `detects images and mathjax without false positives on normal parentheses`() {
        assertTrue(MedicalTextCleaner.hasImageOrMathJax("Look at <img src=\"foo.jpg\">"))
        assertTrue(MedicalTextCleaner.hasImageOrMathJax("Formula: \\(P_A O_2 = P_i O_2\\)"))
        assertTrue(MedicalTextCleaner.hasImageOrMathJax("Block: \\[ CPP = MAP - ICP \\]"))
        assertTrue(MedicalTextCleaner.hasImageOrMathJax("Legacy: [\$]x^2[/\$]"))

        // Normal medical parentheses & brackets must NOT be flagged as MathJax
        assertFalse(MedicalTextCleaner.hasImageOrMathJax("Strong ion difference (SID) and [Na<sup>+</sup>]"))
        assertFalse(MedicalTextCleaner.hasImageOrMathJax("What is normal CO<sub>2</sub>? [normal 35-45]"))
    }

    @Test
    fun `does not split decimals thousands or ratios when speaking`() {
        val speech = MedicalTextCleaner.cleanForSpeech("Dose 2.5 mg/kg, max 1,000 mg; ratio 1:2.Next")
        assertEquals("Dose 2.5 mg/kg, max 1,000 mg; ratio 1:2. Next", speech)
    }

    @Test
    fun `tidies spacing around punctuation from block breaks`() {
        val speech = MedicalTextCleaner.cleanForSpeech("Causes<br>Hypoxia<br><br>Hypercarbia")
        assertEquals("Causes. Hypoxia. Hypercarbia", speech)
    }

    @Test
    fun `decodes numeric entities above the BMP without corruption`() {
        val display = MedicalTextCleaner.cleanForDisplay("Heart &#x1F493; &#955; &#65;")
        assertEquals("Heart 💓 λ A", display)
    }

    @Test
    fun `detects legacy latex tags`() {
        assertTrue(MedicalTextCleaner.hasImageOrMathJax("[latex]x^2[/latex]"))
        assertTrue(MedicalTextCleaner.hasImageOrMathJax("[\$\$]x^2[/\$\$]"))
    }

    @Test
    fun `reads dashes between numbers as ranges`() {
        assertEquals("pH 7.35 to 7.45", MedicalTextCleaner.cleanForSpeech("pH 7.35-7.45"))
        assertEquals("Dose 10 to 20 mg/kg", MedicalTextCleaner.cleanForSpeech("Dose 10 – 20 mg/kg"))
        assertEquals("MAC 1.1 to 1.3%", MedicalTextCleaner.cleanForSpeech("MAC 1.1—1.3%"))
        assertEquals("1 to 2 to 3", MedicalTextCleaner.cleanForSpeech("1-2-3"))
        assertEquals("35 to 45 mmHg", MedicalTextCleaner.cleanForSpeech("35−45 mmHg"))
    }

    @Test
    fun `reads ranges written with html entities or split by tags`() {
        assertEquals("4 to 6 hours", MedicalTextCleaner.cleanForSpeech("4&ndash;6 hours"))
        assertEquals("100 to 120 ms", MedicalTextCleaner.cleanForSpeech("<b>100</b>&mdash;<b>120</b> ms"))
    }

    @Test
    fun `leaves dashes that are not between two numbers alone`() {
        // Units with negative exponents, ion charges and words keep their old handling.
        assertEquals("dyn·s·cm-5", MedicalTextCleaner.cleanForSpeech("dyn·s·cm<sup>-5</sup>"))
        assertEquals("HCO3-, Cl-", MedicalTextCleaner.cleanForSpeech("HCO<sub>3</sub><sup>-</sup>, Cl<sup>-</sup>"))
        assertEquals("Type 2, insulin resistance", MedicalTextCleaner.cleanForSpeech("Type 2 — insulin resistance"))
        // Display text is never rewritten.
        assertEquals("7.35–7.45", MedicalTextCleaner.cleanForDisplay("7.35–7.45"))
    }

    @Test
    fun `strips sound and tts tags cleanly`() {
        val raw = "What is MAC? [sound:mac.mp3] {{tts en_US speed=1.1:Question}}"
        val speech = MedicalTextCleaner.cleanForSpeech(raw)
        assertEquals("What is MAC?", speech)
    }
}
