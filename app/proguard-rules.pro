# Keep JNI entrypoints and callback classes
-keep class com.forgeai.app.core.ForgeNative { *; }
-keep interface com.forgeai.app.core.TokenCallback { *; }
-keep interface com.forgeai.app.core.DownloadProgressCallback { *; }
-keep class com.forgeai.app.core.TokenCallback { *; }
-keep class com.forgeai.app.core.DownloadProgressCallback { *; }
