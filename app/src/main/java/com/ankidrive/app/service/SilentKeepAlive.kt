package com.ankidrive.app.service

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps an ultra-low-overhead silent audio stream open while a driving session is active.
 * This preserves Android Auto media focus with the phone locked and prevents Bluetooth
 * head units from sleeping and clipping the first syllable of TTS utterances.
 */
class SilentKeepAlive {
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val thread = Thread({
            var track: AudioTrack? = null
            try {
                val sampleRate = 16000
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(3200)

                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()

                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()

                track = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                track.play()
                val silence = ByteArray(minBuf)
                while (running.get()) {
                    val written = track.write(silence, 0, silence.size)
                    if (written < 0) break
                }
            } catch (_: Throwable) {
                // Ignore audio hardware teardown exceptions
            } finally {
                try {
                    track?.pause()
                    track?.flush()
                    track?.release()
                } catch (_: Throwable) {
                }
                running.set(false)
            }
        }, "AnkiDriveKeepAlive")
        thread.isDaemon = true
        workerThread = thread
        thread.start()
    }

    fun stop() {
        running.set(false)
        workerThread?.interrupt()
        workerThread = null
    }
}
