package com.sergplayer.lite

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SergApp : Application() {
    var totalRamMb: Long = 1024L
        private set
    var isLowRam: Boolean = true
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        installCrashLogger()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        if (am != null) {
            am.getMemoryInfo(mi)
            totalRamMb = (mi.totalMem / (1024L * 1024L)).coerceAtLeast(512L)
            isLowRam = am.isLowRamDevice || totalRamMb <= 1280L
        }
        PosterLoader.init(this, totalRamMb, isLowRam)
        CoreBridge.init(
            filesDir.absolutePath,
            cacheDir.absolutePath,
            totalRamMb,
            isLowRam,
        )
    }

    private fun installCrashLogger() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                val pw = PrintWriter(sw)
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                pw.println("[$ts] Thread=${thread.name}")
                throwable.printStackTrace(pw)
                pw.flush()
                File(filesDir, CRASH_FILE).writeText(sw.toString().take(12_000))
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            PosterLoader.evictAll()
            CoreBridge.trimMemory(level)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        PosterLoader.evictAll()
        CoreBridge.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
    }

    companion object {
        lateinit var instance: SergApp
            private set

        const val TRIM_PLAYBACK = 99
        const val CRASH_FILE = "last_crash.txt"

        fun readLastCrash(ctx: Context): String {
            return try {
                val f = File(ctx.filesDir, CRASH_FILE)
                if (f.exists()) f.readText().trim() else ""
            } catch (_: Throwable) {
                ""
            }
        }

        fun clearLastCrash(ctx: Context) {
            try {
                File(ctx.filesDir, CRASH_FILE).delete()
            } catch (_: Throwable) {
            }
        }
    }
}
