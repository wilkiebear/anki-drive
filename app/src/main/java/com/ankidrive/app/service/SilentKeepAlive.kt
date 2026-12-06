package com.ankidrive.app.service

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps an ultra-low-overhead silent audio stream open while a driving session is active.
 * This preserves Android Auto media focus with the phone locked and prevents Bluetooth
 * head units from sleeping and clipping the first syllable of TTS utterances.
 *
 * Each start() gets its own run flag, so a quick stop() -> start() (pause then resume, or
 * grade then next card) can never leave two AudioTracks running or let the old worker's
 * teardown cancel the new one.
 */
class SilentKeepAlive {
    private val lock = Any()
    private var currentRun: AtomicBoolean? = null
    private var workerThread: Thread? = null

    fun start() {
        synchronized(lock) {
            if (currentRun?.get() == true && workerThread?.isAlive == true) return
            currentRun?.set(false)

            val run = AtomicBoolean(true)
            currentRun = run
            val thread = Thread({ runLoop(run) }, "AnkiDriveKeepAlive")
            thread.isDaemon = true
            workerThread = thread
            thread.start()
        }
    }

    fun stop() {
        synchronized(lock) {
            currentRun?.set(false)
            currentRun = null
            workerThread = null
        }
    }

    private fun runLoop(run: AtomicBoolean) {
        var track: AudioTrack? = null
        try {
            val sampleRate = 16000
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).let { if (it <= 0) 3200 else it }.coerceAtLeast(3200)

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

            if (track.state != AudioTrack.STATE_INITIALIZED) return

            track.play()
            val silence = ByteArray(minBuf)
            var consecutiveFailures = 0
            while (run.get()) {
                val written = track.write(silence, 0, silence.size)
                if (written < 0) {
                    // Transient routing changes (Bluetooth reconnect) can fail a write; don't spin.
                    if (++consecutiveFailures >= 5) break
                    Thread.sleep(200)
                } else {
                    consecutiveFailures = 0
                }
            }
        } catch (_: InterruptedException) {
            // Stopping.
        } catch (_: Throwable) {
            // Ignore audio hardware teardown exceptions
        } finally {
            try {
                track?.pause()
                track?.flush()
            } catch (_: Throwable) {
            }
            try {
                track?.release()
            } catch (_: Throwable) {
            }
            run.set(false)
        }
    }
}
