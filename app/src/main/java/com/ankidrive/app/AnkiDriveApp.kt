package com.ankidrive.app

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AnkiDriveApp : Application() {

    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // Must be synchronous: the process is about to die.
            saveError(this, "FATAL Uncaught[${thread.name}]", throwable, synchronous = true)
            previous?.uncaughtException(thread, throwable)
        }
        recordPreviousProcessExits(this)
    }

    companion object {
        private const val PREFS_NAME = "anki_drive_crash"
        private const val KEY_LAST_CRASH = "last_crash"
        private const val KEY_LAST_EXIT_SEEN_MS = "last_exit_seen_ms"
        private const val LOG_TAG = "AnkiDrive"

        private const val MAX_ENTRY_CHARS = 4000
        private const val MAX_LOG_CHARS = 16000
        private const val ENTRY_SEPARATOR = "\n\n----------\n\n"

        private val lock = Any()

        /**
         * Records an error for the "Copy error" button. Keeps a rolling log (newest first) so a
         * fatal crash isn't overwritten by later non-fatal errors. Never throws: it's called from
         * inside catch blocks all over the app.
         */
        fun saveError(context: Context, tag: String, throwable: Throwable, synchronous: Boolean = false) {
            try {
                Log.e(LOG_TAG, tag, throwable)
                val trace = Log.getStackTraceString(throwable)
                appendEntry(
                    context,
                    "$tag: ${throwable.javaClass.simpleName}: ${throwable.message}\n$trace",
                    synchronous
                )
            } catch (_: Throwable) {
            }
        }

        private fun appendEntry(context: Context, body: String, synchronous: Boolean) {
            synchronized(lock) {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val entry = "[$stamp] ${body.take(MAX_ENTRY_CHARS)}"
                val existing = prefs.getString(KEY_LAST_CRASH, null)
                val combined = if (existing.isNullOrBlank()) entry else entry + ENTRY_SEPARATOR + existing
                val editor = prefs.edit().putString(KEY_LAST_CRASH, combined.take(MAX_LOG_CHARS))
                if (synchronous) editor.commit() else editor.apply()
            }
        }

        /**
         * The uncaught-exception handler can't see ANRs, native crashes (e.g. inside the audio or
         * TTS libraries), foreground-service timeouts or the system killing the app. Android 11+
         * records why each previous process died; log any abnormal exits since we last looked.
         */
        private fun recordPreviousProcessExits(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val prefs = context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                val lastSeen = prefs.getLong(KEY_LAST_EXIT_SEEN_MS, 0L)
                val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                    .filter { it.timestamp > lastSeen }
                if (exits.isEmpty()) return
                prefs.edit().putLong(KEY_LAST_EXIT_SEEN_MS, exits.maxOf { it.timestamp }).apply()

                // Oldest first so the newest ends up at the top of the log.
                for (exit in exits.sortedBy { it.timestamp }) {
                    if (!isAbnormal(exit.reason)) continue
                    val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(exit.timestamp))
                    val sb = StringBuilder()
                    sb.append("PREVIOUS PROCESS DIED at $time\n")
                    sb.append("reason=${reasonName(exit.reason)} status=${exit.status} ")
                    sb.append("importance=${exit.importance} pss=${exit.pss / 1024}MB rss=${exit.rss / 1024}MB\n")
                    sb.append("description=${exit.description}\n")
                    if (exit.reason == ApplicationExitInfo.REASON_ANR) {
                        val trace = try {
                            exit.traceInputStream?.bufferedReader()?.use { r ->
                                val buf = CharArray(MAX_ENTRY_CHARS)
                                val n = r.read(buf)
                                if (n > 0) String(buf, 0, n) else null
                            }
                        } catch (_: Throwable) {
                            null
                        }
                        if (trace != null) sb.append("ANR trace (start):\n").append(trace)
                    }
                    appendEntry(context, sb.toString(), synchronous = false)
                }
            } catch (t: Throwable) {
                Log.w(LOG_TAG, "Could not read exit reasons", t)
            }
        }

        private fun isAbnormal(reason: Int): Boolean = when (reason) {
            ApplicationExitInfo.REASON_EXIT_SELF,
            ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_USER_STOPPED,
            ApplicationExitInfo.REASON_PACKAGE_UPDATED -> false
            else -> true
        }

        private fun reasonName(reason: Int): String = when (reason) {
            ApplicationExitInfo.REASON_ANR -> "ANR"
            ApplicationExitInfo.REASON_CRASH -> "CRASH(java)"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
            ApplicationExitInfo.REASON_OTHER -> "OTHER"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
            ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
            ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
            else -> "code $reason"
        }

        fun getLastCrash(context: Context): String? {
            return try {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .getString(KEY_LAST_CRASH, null)
            } catch (_: Throwable) {
                null
            }
        }

        fun clearLastCrash(context: Context) {
            try {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .remove(KEY_LAST_CRASH)
                    .apply()
            } catch (_: Throwable) {
            }
        }
    }
}
