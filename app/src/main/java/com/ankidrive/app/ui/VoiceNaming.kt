package com.ankidrive.app.ui

/** Turns raw TTS voice names into something readable in a picker. */
object VoiceNaming {

    /**
     * Short id for a voice name.
     *  - Google: "en-au-x-aub-local" -> "aub", "en-us-x-tpf-network" -> "tpf"
     *  - Google locale default: "en-AU-language" -> "standard"
     *  - Anything else (other engines) is returned unchanged.
     */
    fun shortName(name: String): String {
        val lower = name.lowercase()
        val x = lower.indexOf("-x-")
        if (x >= 0) {
            val rest = lower.substring(x + 3)
            val id = rest.substringBefore('-')
            if (id.isNotBlank()) return id
        }
        if (lower.endsWith("-language")) return "standard"
        return name
    }

    /** e.g. "English (Australia) · aub" or "English (United States) · tpf · online". */
    fun label(localeDisplayName: String, name: String, needsNetwork: Boolean): String {
        val base = "$localeDisplayName · ${shortName(name)}"
        return if (needsNetwork) "$base · online" else base
    }
}
