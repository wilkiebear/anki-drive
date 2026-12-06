package com.ankidrive.app

import android.app.Application
import android.content.Context
import android.util.Log

class AnkiDriveApp : Application() {

    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // Must be synchronous: the process is about to die.
            saveError(this, "Uncaught[${thread.name}]", throwable, synchronous = true)
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        private const val PREFS_NAME = "anki_drive_crash"
        private const val KEY_LAST_CRASH = "last_crash"
        private const val LOG_TAG = "AnkiDrive"

        /**
         * Records an error for the "Copy error" button. Never throws: it's called from inside
         * catch blocks all over the app, so a failure here must not become a new crash.
         * Non-fatal errors are written asynchronously to avoid disk I/O on the main thread.
         */
        fun saveError(context: Context, tag: String, throwable: Throwable, synchronous: Boolean = false) {
            try {
                Log.e(LOG_TAG, tag, throwable)
                val trace = Log.getStackTraceString(throwable)
                val entry = "$tag: ${throwable.javaClass.simpleName}: ${throwable.message}\n$trace"
                val editor = context.applicationContext
                    .getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST_CRASH, entry.take(8000))
                if (synchronous) editor.commit() else editor.apply()
            } catch (_: Throwable) {
            }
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
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .remove(KEY_LAST_CRASH)
                .apply()
        }
    }
}
