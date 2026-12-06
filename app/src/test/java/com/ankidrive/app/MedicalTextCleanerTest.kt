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
    fun `strips sound and tts tags cleanly`() {
        val raw = "What is MAC? [sound:mac.mp3] {{tts en_US speed=1.1:Question}}"
        val speech = MedicalTextCleaner.cleanForSpeech(raw)
        assertEquals("What is MAC?", speech)
    }
}
