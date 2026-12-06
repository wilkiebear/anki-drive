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

    var lastDeckId: Long
        get() = prefs.getLong(KEY_LAST_DECK_ID, -1L)
        set(value) = prefs.edit().putLong(KEY_LAST_DECK_ID, value).apply()

    var lastDeckName: String
        get() = prefs.getString(KEY_LAST_DECK_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_DECK_NAME, value).apply()

    private companion object {
        const val KEY_TTS_SPEED = "tts_speed"
        const val KEY_SKIP_MEDIA = "skip_images_mathjax"
        const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        const val KEY_LAST_DECK_ID = "last_deck_id"
        const val KEY_LAST_DECK_NAME = "last_deck_name"
    }
}
