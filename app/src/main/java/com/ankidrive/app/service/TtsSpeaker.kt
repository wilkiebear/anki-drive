package com.ankidrive.app.service

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import com.ankidrive.app.AnkiDriveApp
import java.util.Locale

class TtsSpeaker(context: Context) {

    private val appContext = context.applicationContext
    private var tts: TextToSpeech? = null

    @Volatile
    private var isReady = false
    private var pendingSpeech: Pair<String, Float>? = null

    init {
        try {
            tts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    setupEngine()
                    isReady = true
                    pendingSpeech?.let { (text, rate) ->
                        pendingSpeech = null
                        speak(text, rate)
                    }
                }
            }
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(appContext, "TtsInit", t)
        }
    }

    private fun setupEngine() {
        try {
            val engine = tts ?: return
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            engine.setAudioAttributes(attrs)

            val res = engine.setLanguage(Locale.US)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.getDefault())
            }
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(appContext, "TtsSetup", t)
        }
    }

    fun speak(text: String, rate: Float) {
        val maxLen = try {
            TextToSpeech.getMaxSpeechInputLength().coerceAtMost(3500)
        } catch (_: Throwable) {
            3500
        }
        val clean = text.trim().take(maxLen)
        if (clean.isEmpty()) return

        if (!isReady || tts == null) {
            pendingSpeech = clean to rate
            return
        }

        try {
            val engine = tts ?: return
            engine.setSpeechRate(rate.coerceIn(0.7f, 1.5f))
            engine.playSilentUtterance(250L, TextToSpeech.QUEUE_FLUSH, "anki_leadin")
            engine.speak(clean, TextToSpeech.QUEUE_ADD, null, "anki_speech_${System.currentTimeMillis()}")
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(appContext, "TtsSpeak", t)
        }
    }

    fun stop() {
        pendingSpeech = null
        if (isReady) {
            try {
                tts?.stop()
            } catch (_: Throwable) {
            }
        }
    }

    fun shutdown() {
        pendingSpeech = null
        isReady = false
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Throwable) {
        } finally {
            tts = null
        }
    }
}
