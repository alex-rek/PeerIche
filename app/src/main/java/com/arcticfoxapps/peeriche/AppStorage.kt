package com.arcticfoxapps.peeriche

import android.content.Context
import android.text.format.Formatter
import coil.Coil
import coil.disk.DiskCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Only disposable caches are cleared; app data and downloaded models are never traversed. */
internal object AppStorage {
    const val IMAGE_LIMIT = 100L * 1024 * 1024
    private var images: DiskCache? = null
    @Synchronized fun imageCache(context: Context): DiskCache = images ?: DiskCache.Builder()
        .directory(File(context.cacheDir, "image_cache")).maxSizeBytes(IMAGE_LIMIT).build().also { images = it }
    fun size(file: File): Long = if (!file.exists()) 0 else if (file.isDirectory)
        file.walkTopDown().filter { it.isFile }.sumOf { it.length() } else file.length()
    private fun cacheRoots(context: Context): List<File> {
        val roots = mutableListOf(context.cacheDir, context.codeCacheDir)
        roots += context.externalCacheDirs.filterNotNull()
        if (android.os.Build.VERSION.SDK_INT >= 24) {
            val device = context.createDeviceProtectedStorageContext()
            roots += device.cacheDir
            roots += device.codeCacheDir
        }
        return roots.distinctBy { it.absolutePath }
    }
    data class Usage(val images: Long, val subtitles: Long, val updates: Long, val shorts: Long, val other: Long, val models: Long, val speech: Long)
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    suspend fun usage(context: Context): Usage = withContext(Dispatchers.IO) {
        val image = size(File(context.cacheDir, "image_cache"))
        val subtitles = size(File(context.cacheDir, "translated-subtitles"))
        val updates = size(File(context.cacheDir, "updates"))
        val shorts = size(File(context.cacheDir, "shorts"))
        Usage(image, subtitles, updates, shorts, (cacheRoots(context).sumOf(::size) - image - subtitles - updates - shorts).coerceAtLeast(0),
            size(File(context.noBackupFilesDir, "com.google.mlkit.translate.models")),
            size(File(context.filesDir, "speech-subtitles")))
    }
    fun format(context: Context, bytes: Long): String = Formatter.formatFileSize(context, bytes)
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    suspend fun clear(context: Context) = withContext(Dispatchers.IO) {
        Coil.imageLoader(context).memoryCache?.clear()
        imageCache(context).clear()
        // Keep files a current player may still need on seek/reopen.
        if (!withContext(Dispatchers.Main) { PlaybackService.hasMedia() }) {
            LocalTranslation.clearSubtitleCache(context)
            ShortsCache.clear(context)
        }
        // The update downloader owns this directory while it is writing/validating an APK.
        synchronized(updateLock) {
            if (!updateBusy) File(context.cacheDir, "updates").deleteRecursively()
        }
    }
    val updateLock = Any()
    var updateBusy = false
}
