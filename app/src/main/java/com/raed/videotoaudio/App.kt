package com.raed.videotoaudio

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/** Saves crash details so the app can show them on the next start. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = StringWriter(); e.printStackTrace(PrintWriter(sw))
                File(filesDir, "crash.txt").writeText("Thread: ${t.name}\nAndroid ${Build.VERSION.SDK_INT} • ${Build.MODEL}\n\n$sw")
            } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
    }

    companion object {
        /** Returns the last crash report not yet shown (Java or native), or null. */
        fun takeCrashReport(ctx: Context): String? {
            val f = File(ctx.filesDir, "crash.txt")
            if (f.exists()) { val s = f.readText(); f.delete(); return s.take(6000) }
            if (Build.VERSION.SDK_INT >= 30) try {
                val prefs = ctx.getSharedPreferences("crash", Context.MODE_PRIVATE)
                val seen = prefs.getLong("seen", 0L)
                val am = ctx.getSystemService(ActivityManager::class.java)
                val info = am.getHistoricalProcessExitReasons(null, 0, 5).firstOrNull {
                    it.timestamp > seen && (it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                        it.reason == ApplicationExitInfo.REASON_CRASH || it.reason == ApplicationExitInfo.REASON_ANR)
                } ?: return null
                prefs.edit().putLong("seen", info.timestamp).apply()
                val trace = try { info.traceInputStream?.bufferedReader()?.use { it.readText() } } catch (_: Throwable) { null }
                return "Exit reason ${info.reason} • ${info.description}\nAndroid ${Build.VERSION.SDK_INT} • ${Build.MODEL}\n\n" + (trace?.take(6000) ?: "")
            } catch (_: Throwable) {}
            return null
        }
    }
}
