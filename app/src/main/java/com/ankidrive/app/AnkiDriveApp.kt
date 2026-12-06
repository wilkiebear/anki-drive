package com.ankidrive.app

import android.app.Application
import android.content.Context
import android.util.Log

class AnkiDriveApp : Application() {

    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                saveError(this, "Uncaught[${thread.name}]", throwable)
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        private const val PREFS_NAME = "anki_drive_crash"
        private const val KEY_LAST_CRASH = "last_crash"

        fun saveError(context: Context, tag: String, throwable: Throwable) {
            val trace = Log.getStackTraceString(throwable)
            val entry = "$tag: ${throwable.javaClass.simpleName}: ${throwable.message}\n$trace"
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_CRASH, entry.take(8000))
                .commit()
        }

        fun getLastCrash(context: Context): String? {
            return context.applicationContext
                .getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getString(KEY_LAST_CRASH, null)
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
