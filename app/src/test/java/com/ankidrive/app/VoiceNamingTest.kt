package com.ankidrive.app

import com.ankidrive.app.ui.VoiceNaming
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceNamingTest {

    @Test
    fun `shortens google voice names`() {
        assertEquals("aub", VoiceNaming.shortName("en-au-x-aub-local"))
        assertEquals("tpf", VoiceNaming.shortName("en-us-x-tpf-network"))
        assertEquals("standard", VoiceNaming.shortName("en-AU-language"))
    }

    @Test
    fun `keeps other engines names as they are`() {
        assertEquals("SMTl03", VoiceNaming.shortName("SMTl03"))
    }

    @Test
    fun `labels online voices`() {
        assertEquals(
            "English (Australia) · aub · online",
            VoiceNaming.label("English (Australia)", "en-au-x-aub-network", needsNetwork = true)
        )
        assertEquals(
            "English (Australia) · aub",
            VoiceNaming.label("English (Australia)", "en-au-x-aub-local", needsNetwork = false)
        )
    }
}
