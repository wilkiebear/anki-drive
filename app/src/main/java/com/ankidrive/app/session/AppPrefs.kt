package com.ankidrive.app.session

import android.content.Context

class AppPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("anki_drive_prefs", Context.MODE_PRIVATE)

    var ttsSpeed: Float
        get() = prefs.getFloat(KEY_TTS_SPEED, 1.1f).coerceIn(0.7f, 1.5f)
        set(value) = prefs.edit().putFloat(KEY_TTS_SPEED, value.coerceIn(0.7f, 1.5f)).apply()

    var skipImagesMathJax: Boolean
        get() = prefs.getBoolean(KEY_SKIP_MEDIA, true)
        set(value) = prefs.edit().putBoolean(KEY_SKIP_MEDIA, value).apply()

    var keepScreenOn: Boolean
        get() = prefs.getBoolean(KEY_KEEP_SCREEN_ON, false)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON, value).apply()

    var bracketVoice: Boolean
        get() = prefs.getBoolean(KEY_BRACKET_VOICE, true)
        set(value) = prefs.edit().putBoolean(KEY_BRACKET_VOICE, value).apply()

    /** TTS voice name for normal text; blank = engine default. */
    var normalVoiceName: String
        get() = prefs.getString(KEY_NORMAL_VOICE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_NORMAL_VOICE, value).apply()

    /** TTS voice name for bracketed text; blank = normal voice at a lower pitch. */
    var bracketVoiceName: String
        get() = prefs.getString(KEY_BRACKET_VOICE_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BRACKET_VOICE_NAME, value).apply()

    /** Pitch for bracketed text (1.0 = same as normal). */
    var bracketPitch: Float
        get() = prefs.getFloat(KEY_BRACKET_PITCH, DEFAULT_BRACKET_PITCH).coerceIn(MIN_BRACKET_PITCH, MAX_BRACKET_PITCH)
        set(value) = prefs.edit().putFloat(KEY_BRACKET_PITCH, value.coerceIn(MIN_BRACKET_PITCH, MAX_BRACKET_PITCH)).apply()

    var lastDeckId: Long
        get() = prefs.getLong(KEY_LAST_DECK_ID, -1L)
        set(value) = prefs.edit().putLong(KEY_LAST_DECK_ID, value).apply()

    var lastDeckName: String
        get() = prefs.getString(KEY_LAST_DECK_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_DECK_NAME, value).apply()

    companion object {
        const val DEFAULT_BRACKET_PITCH = 0.9f
        const val MIN_BRACKET_PITCH = 0.7f
        const val MAX_BRACKET_PITCH = 1.3f
        private const val KEY_BRACKET_PITCH = "bracket_pitch"
        private const val KEY_TTS_SPEED = "tts_speed"
        private const val KEY_SKIP_MEDIA = "skip_images_mathjax"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        private const val KEY_BRACKET_VOICE = "bracket_voice"
        private const val KEY_NORMAL_VOICE = "normal_voice_name"
        private const val KEY_BRACKET_VOICE_NAME = "bracket_voice_name"
        private const val KEY_LAST_DECK_ID = "last_deck_id"
        private const val KEY_LAST_DECK_NAME = "last_deck_name"
    }
}
