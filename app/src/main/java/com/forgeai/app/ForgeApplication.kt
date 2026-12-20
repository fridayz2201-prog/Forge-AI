package com.forgeai.app

import android.app.Application
import android.os.Build
import com.forgeai.app.core.ForgeNative

class ForgeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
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
