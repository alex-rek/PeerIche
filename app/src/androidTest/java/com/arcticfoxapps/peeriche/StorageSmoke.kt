package com.arcticfoxapps.peeriche

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import kotlinx.coroutines.runBlocking
import java.io.File

/** Device-side filesystem and model lease checks; no network or model downloads. */
internal fun storageSmoke(test: Instrumentation) {
    val context = test.targetContext
    TranslationModels.start(context)
    coil.Coil.setImageLoader { coil.ImageLoader.Builder(context).diskCache { AppStorage.imageCache(context) }.build() }
    val result = Bundle()
    val saved = File(context.filesDir, "storage-smoke-preserve")
    val privateData = File(context.noBackupFilesDir, "storage-smoke-preserve")
    val cache = File(context.cacheDir, "translated-subtitles/storage-smoke.vtt")
    val update = File(context.cacheDir, "updates/update.apk")
    val originalUpdate = update.takeIf { it.exists() }?.readBytes()
    val pinned = TranslationModels.pinned()
    val options = AppPreferences.get(context).options.value
    var code = Activity.RESULT_OK
    try {
        saved.writeText("saved video sentinel"); privateData.writeText("account sentinel")
        cache.parentFile?.mkdirs(); cache.writeText("WEBVTT\n")
        update.parentFile?.mkdirs(); update.writeText("update sentinel")
        runBlocking {
            TranslationModels.pin("fr", true)
            val release = TranslationModels.acquire(setOf("fr"))
            try {
                check(runCatching { TranslationModels.delete("fr") }.exceptionOrNull() is IllegalStateException)
                check("fr" in TranslationModels.pinned())
            } finally { release() }
            check(AppStorage.usage(context).subtitles >= cache.length())
            AppStorage.clear(context)
            check(!cache.exists() && !update.exists())
            check(saved.readText() == "saved video sentinel" && privateData.readText() == "account sentinel")
            check(AppPreferences.get(context).options.value == options)
            synchronized(AppStorage.updateLock) { AppStorage.updateBusy = true }
            try {
                update.parentFile?.mkdirs(); update.writeText("in use")
                AppStorage.clear(context)
                check(update.readText() == "in use")
            } finally { synchronized(AppStorage.updateLock) { AppStorage.updateBusy = false } }
        }
        result.putString("stream", "PASS: cache removed; private data/settings preserved; active model and update protected\n")
    } catch (error: Throwable) {
        code = Activity.RESULT_CANCELED
        result.putString("stream", "FAIL storage: ${error.javaClass.simpleName}: ${error.message}\n")
    } finally {
        runBlocking { TranslationModels.pin("fr", "fr" in pinned) }
        saved.delete(); privateData.delete(); cache.delete(); update.delete()
        originalUpdate?.let { update.parentFile?.mkdirs(); update.writeBytes(it) }
    }
    test.finish(code, result)
}
