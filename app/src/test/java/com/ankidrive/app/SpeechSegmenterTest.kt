package com.ankidrive.app

import com.ankidrive.app.anki.SpeechSegmenter
import com.ankidrive.app.anki.SpeechSegmenter.Segment
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechSegmenterTest {

    @Test
    fun `splits round and square brackets into bracketed segments`() {
        assertEquals(
            listOf(
                Segment("Strong ion difference", false),
                Segment("SID", true),
                Segment("is normally 40", false),
                Segment("normal 38 to 42", true)
            ),
            SpeechSegmenter.split("Strong ion difference (SID) is normally 40 [normal 38 to 42]")
        )
    }

    @Test
    fun `drops punctuation-only pieces so they are not read aloud`() {
        assertEquals(
            listOf(Segment("Give adrenaline", false), Segment("1 mg IV", true)),
            SpeechSegmenter.split("Give adrenaline (1 mg IV).")
        )
    }

    @Test
    fun `nested brackets form one bracketed segment`() {
        assertEquals(
            listOf(Segment("Dose", false), Segment("max 3 mg/kg with adrenaline 7 mg/kg", true)),
            SpeechSegmenter.split("Dose (max 3 mg/kg [with adrenaline 7 mg/kg])")
        )
    }

    @Test
    fun `unbalanced or empty brackets are left as plain text`() {
        assertEquals(listOf(Segment("Ratio 1:2 (approx", false)), SpeechSegmenter.split("Ratio 1:2 (approx"))
        assertEquals(listOf(Segment("a) first b) second", false)), SpeechSegmenter.split("a) first b) second"))
        assertEquals(listOf(Segment("Empty here", false)), SpeechSegmenter.split("Empty () here"))
    }

    @Test
    fun `text without brackets is one plain segment`() {
        assertEquals(listOf(Segment("What is MAC?", false)), SpeechSegmenter.split("What is MAC?"))
    }
}
