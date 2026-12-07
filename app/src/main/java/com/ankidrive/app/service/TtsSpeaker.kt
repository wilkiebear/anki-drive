package com.ankidrive.app.service

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.ankidrive.app.AnkiDriveApp
import com.ankidrive.app.anki.SpeechSegmenter
import java.util.Locale

/**
 * Thin wrapper around [TextToSpeech] that:
 *  - queues the most recent request until the engine is ready,
 *  - retries initialisation if the engine fails to bind,
 *  - re-creates the engine if it dies (e.g. the TTS app is updated or killed mid-drive).
 *
 * All public methods are expected to be called on the main thread.
 */
class TtsSpeaker(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null

    @Volatile
    private var isReady = false

    @Volatile
    private var isShutdown = false

    @Volatile
    private var pendingSpeech: Pair<String, Float>? = null

    private var initAttempts = 0

    /** Speak text inside ( ) or [ ] at [bracketPitch] (and in [bracketVoiceName], if set). */
    @Volatile
    var distinctBracketVoice: Boolean = true

    /** Voice name for normal text; blank = the engine's default voice for the language. */
    @Volatile
    var normalVoiceName: String = ""

    /** Voice name for bracketed text; blank = same voice as normal text. */
    @Volatile
    var bracketVoiceName: String = ""

    /** Pitch for bracketed text (1.0 = normal). */
    @Volatile
    var bracketPitch: Float = 0.9f

    private var engineDefaultVoice: Voice? = null
    private var voiceByName: Map<String, Voice> = emptyMap()
    private var lastAppliedVoiceName: String? = null

    init {
        initEngine()
    }

    private fun initEngine() {
        if (isShutdown) return
        initAttempts++
        isReady = false
        try {
            var created: TextToSpeech? = null
            created = TextToSpeech(appContext) { status ->
                // onInit may be delivered on a binder thread on some engines; hop to main.
                mainHandler.post { onEngineInit(created, status) }
            }
            tts = created
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(appContext, "TtsInit", t)
            scheduleReinit()
        }
    }

    private fun onEngineInit(engine: TextToSpeech?, status: Int) {
        Log.i(LOG_TAG, "TTS init status=$status engine=${engine?.defaultEngine}")
        if (isShutdown || engine == null || engine !== tts) return
        if (status == TextToSpeech.SUCCESS) {
            setupEngine(engine)
            isReady = true
            initAttempts = 0
            pendingSpeech?.let { (text, rate) ->
                pendingSpeech = null
                speak(text, rate)
            }
        } else {
            AnkiDriveApp.saveError(appContext, "TtsInit", IllegalStateException("TextToSpeech init failed: status=$status"))
            scheduleReinit()
        }
    }

    private fun scheduleReinit() {
        if (isShutdown || initAttempts >= MAX_INIT_ATTEMPTS) return
        try {
            tts?.shutdown()
        } catch (_: Throwable) {
        }
        tts = null
        isReady = false
        mainHandler.postDelayed({ initEngine() }, REINIT_DELAY_MS * initAttempts)
    }

    private fun setupEngine(engine: TextToSpeech) {
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            engine.setAudioAttributes(attrs)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    if (utteranceId?.startsWith("anki_speech") == true) Log.i(LOG_TAG, "speak start $utteranceId")
                }

                override fun onDone(utteranceId: String?) {
                    if (utteranceId?.startsWith("anki_speech") == true) Log.i(LOG_TAG, "speak done $utteranceId")
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    if (utteranceId?.startsWith("anki_speech") == true) Log.i(LOG_TAG, "speak stopped $utteranceId")
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    Log.w(LOG_TAG, "speak ERROR $utteranceId")
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    Log.w(LOG_TAG, "speak ERROR $utteranceId code=$errorCode")
                }
            })

            val res = engine.setLanguage(Locale.US)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.getDefault())
            }
            engineDefaultVoice = try { engine.voice } catch (_: Throwable) { null }
            refreshVoiceCache(engine)
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(appContext, "TtsSetup", t)
        }
    }

    private fun refreshVoiceCache(engine: TextToSpeech) {
        voiceByName = try {
            engine.voices?.associateBy { it.name } ?: emptyMap()
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(appContext, "TtsVoices", t)
            emptyMap()
        }
        lastAppliedVoiceName = null
    }

    /** The installed voice called [name], or null for blank / no-longer-installed names. */
    private fun findVoice(engine: TextToSpeech, name: String): Voice? {
        if (name.isBlank()) return null
        voiceByName[name]?.let { return it }
        // Voices can be installed after start-up; look once more before giving up.
        refreshVoiceCache(engine)
        return voiceByName[name]
    }

    private fun applyVoice(engine: TextToSpeech, voice: Voice?) {
        if (voice == null || voice.name == lastAppliedVoiceName) return
        try {
            engine.setVoice(voice)
            lastAppliedVoiceName = voice.name
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(appContext, "TtsSetVoice", t)
        }
    }

    fun speak(text: String, rate: Float) {
        if (isShutdown) return
        val maxLen = try {
            TextToSpeech.getMaxSpeechInputLength().coerceAtMost(3500)
        } catch (_: Throwable) {
            3500
        }
        val clean = text.trim().take(maxLen)
        if (clean.isEmpty()) return

        val engine = tts
        if (!isReady || engine == null) {
            pendingSpeech = clean to rate
            if (engine == null && initAttempts >= MAX_INIT_ATTEMPTS) {
                // Previous attempts exhausted: a new speak request is a good moment to try again.
                initAttempts = 0
                initEngine()
            }
            return
        }

        try {
            val baseRate = rate.coerceIn(0.7f, 1.5f)
            engine.playSilentUtterance(250L, TextToSpeech.QUEUE_FLUSH, "anki_leadin")

            // Voice, pitch and rate are captured per speak() call, so each piece can sound different.
            val segments = if (distinctBracketVoice) {
                SpeechSegmenter.split(clean).ifEmpty { listOf(SpeechSegmenter.Segment(clean, false)) }
            } else {
                listOf(SpeechSegmenter.Segment(clean, false))
            }
            val normalVoice = findVoice(engine, normalVoiceName) ?: engineDefaultVoice
            // No bracket voice chosen: use the normal voice at a lower pitch instead.
            val bracketVoice = findVoice(engine, bracketVoiceName)
            val stamp = System.currentTimeMillis()
            var result = TextToSpeech.SUCCESS
            segments.forEachIndexed { idx, seg ->
                if (seg.bracketed) {
                    // Same voice as normal text unless a separate bracket voice was chosen;
                    // either way only the pitch changes, never the speed.
                    applyVoice(engine, bracketVoice ?: normalVoice)
                    engine.setPitch(bracketPitch)
                    engine.setSpeechRate(baseRate)
                } else {
                    applyVoice(engine, normalVoice)
                    engine.setPitch(NORMAL_PITCH)
                    engine.setSpeechRate(baseRate)
                }
                val r = engine.speak(seg.text, TextToSpeech.QUEUE_ADD, null, "anki_speech_${stamp}_$idx")
                if (r == TextToSpeech.ERROR) result = r
            }
            engine.setPitch(NORMAL_PITCH)
            engine.setSpeechRate(baseRate)

            if (result == TextToSpeech.ERROR) {
                // Engine connection is likely dead; rebuild it and speak once it's back.
                pendingSpeech = clean to rate
                initAttempts = 0
                scheduleReinit()
            }
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(appContext, "TtsSpeak", t)
            pendingSpeech = clean to rate
            initAttempts = 0
            scheduleReinit()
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
        isShutdown = true
        pendingSpeech = null
        isReady = false
        mainHandler.removeCallbacksAndMessages(null)
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Throwable) {
        } finally {
            tts = null
        }
    }

    private companion object {
        const val LOG_TAG = "AnkiDriveTts"
        const val MAX_INIT_ATTEMPTS = 3
        const val NORMAL_PITCH = 1.0f
        const val REINIT_DELAY_MS = 1500L
    }
}
