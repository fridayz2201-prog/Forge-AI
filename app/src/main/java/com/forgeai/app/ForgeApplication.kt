package com.forgeai.app

import android.app.Application
import android.os.Build
import com.forgeai.app.core.ForgeNative
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

class ForgeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val report = "Thread: ${thread.name}\n" + sw.toString().take(4000)
                File(filesDir, "last_crash.txt").writeText(report)
            }
            prev?.uncaughtException(thread, throwable)
        }
        ForgeNative.safeInit(
            dataDir = filesDir.absolutePath,
            androidVersion = Build.VERSION.RELEASE ?: "12",
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}"
        )
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (ForgeNative.isLoaded) {
            ForgeNative.nativeOnTrimMemory(level)
        }
    }
}
