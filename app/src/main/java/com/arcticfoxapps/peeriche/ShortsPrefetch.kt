package com.arcticfoxapps.peeriche

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** How much of the next Short's video is fetched ahead: enough for its first seconds to start without waiting. */
private const val SHORTS_PREFETCH_VIDEO_BYTES = 3L * 1024 * 1024
/** The same for a separate audio file, which is much smaller per second. */
private const val SHORTS_PREFETCH_AUDIO_BYTES = 512L * 1024
private const val SHORTS_CACHE_BYTES = 200L * 1024 * 1024
/** Without a quality setting Shorts play at most at this resolution, so they start quickly on mobile data. */
private const val SHORTS_DEFAULT_RESOLUTION = 720

/**
 * The HLS rendition a Short plays in: the best one within [quality] (or 720p when unset), else the smallest.
 * PeerTube names a rendition by its shorter side, which for a vertical video is the width.
 */
internal fun Video.shortsResolution(quality: Int): Int? {
    val heights = streamingPlaylists.orEmpty().flatMap { it.files.orEmpty() }
        .filter { it.hasVideo != false }.mapNotNull { it.resolution?.id?.takeIf { id -> id > 0 } }
    val limit = if (quality > 0) quality else SHORTS_DEFAULT_RESOLUTION
    return heights.filter { it <= limit }.maxOrNull() ?: heights.minOrNull()
}

/** The files whose start is fetched ahead for [resolution]: that rendition and any separate audio. */
internal fun Video.shortsPrefetchFiles(resolution: Int): List<Pair<String, Long>> =
    streamingPlaylists.orEmpty().flatMap { it.files.orEmpty() }.mapNotNull { file ->
        val url = file.fileUrl?.takeIf { it.startsWith("https://") } ?: return@mapNotNull null
        when {
            file.hasVideo == false || (file.resolution?.id ?: 0) == 0 -> url to SHORTS_PREFETCH_AUDIO_BYTES
            file.resolution?.id == resolution -> url to SHORTS_PREFETCH_VIDEO_BYTES
            else -> null
        }
    }

/** Media playlists named in an HLS master playlist, resolved against [master]. */
internal fun hlsVariantPlaylists(master: String, text: String): List<String> = text.lineSequence()
    .flatMap { line ->
        val trimmed = line.trim()
        when {
            trimmed.isEmpty() -> emptySequence()
            !trimmed.startsWith("#") -> sequenceOf(trimmed)
            else -> Regex("""URI="([^"]+)"""").findAll(trimmed).map { it.groupValues[1] }
        }
    }
    .filter { it.substringBefore('?').endsWith(".m3u8") }
    .map { java.net.URI(master).resolve(it).toString() }.distinct().toList()

/**
 * Disk cache for Shorts. Only the HLS folders of Shorts go through it, so ordinary videos never fill it;
 * the player reads what [prefetch] stored and keeps adding to it while playing.
 */
@UnstableApi
internal object ShortsCache {
    private var cache: SimpleCache? = null
    private val folders: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap())

    @Synchronized fun get(context: Context): SimpleCache = cache ?: SimpleCache(
        File(context.applicationContext.cacheDir, "shorts"), LeastRecentlyUsedCacheEvictor(SHORTS_CACHE_BYTES),
        StandaloneDatabaseProvider(context.applicationContext)).also { cache = it }

    /** Sends this Short's playlists and segments through the cache. */
    fun use(video: Video) {
        video.streamingPlaylists.orEmpty().mapNotNull { it.playlistUrl?.substringBeforeLast('/', "")?.takeIf(String::isNotEmpty) }
            .forEach { folders += "$it/" }
    }
    fun routes(uri: Uri): Boolean = uri.toString().let { address -> folders.any { address.startsWith(it) } }

    private fun cached(context: Context) = CacheDataSource.Factory().setCache(get(context))
        .setUpstreamDataSourceFactory(OkHttpDataSource.Factory(ProxyNetwork.calls()).setUserAgent("PeerIche/Android"))
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    /**
     * Stores the playlists and the first seconds of [resolution] for [video]. Failures are ignored:
     * the player then simply fetches the video itself.
     */
    suspend fun prefetch(context: Context, video: Video, resolution: Int) = withContext(Dispatchers.IO) {
        use(video)
        val factory = cached(context)
        fun store(url: String, length: Long = androidx.media3.common.C.LENGTH_UNSET.toLong()) {
            CacheWriter(factory.createDataSource(), DataSpec.Builder().setUri(url).setLength(length).build(), null, null).cache()
        }
        try {
            video.streamingPlaylists.orEmpty().mapNotNull { it.playlistUrl?.takeIf { url -> url.startsWith("https://") } }.forEach { master ->
                store(master)
                val text = DataSourceInputStream(factory.createDataSource(), DataSpec(Uri.parse(master))).use { it.readBytes().decodeToString() }
                hlsVariantPlaylists(master, text).forEach { store(it) }
            }
            video.shortsPrefetchFiles(resolution).forEach { (url, bytes) -> store(url, bytes) }
        } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
    }

    /** The player's sources: Shorts folders read through the cache, everything else goes straight to [normal]. */
    fun dataSourceFactory(context: Context, normal: DataSource.Factory): DataSource.Factory {
        val cached = CacheDataSource.Factory().setCache(get(context)).setUpstreamDataSourceFactory(normal)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        return DataSource.Factory { RoutingDataSource(normal.createDataSource(), cached.createDataSource()) }
    }

    private class RoutingDataSource(private val normal: DataSource, private val cached: DataSource) : DataSource {
        private var active: DataSource? = null
        override fun addTransferListener(transferListener: TransferListener) {
            normal.addTransferListener(transferListener); cached.addTransferListener(transferListener)
        }
        override fun open(dataSpec: DataSpec): Long = (if (routes(dataSpec.uri)) cached else normal).also { active = it }.open(dataSpec)
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = checkNotNull(active).read(buffer, offset, length)
        override fun getUri(): Uri? = active?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders ?: emptyMap()
        override fun close() { try { active?.close() } finally { active = null } }
    }
}
