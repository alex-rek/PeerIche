package com.arcticfoxapps.peeriche

import android.content.ComponentName
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material.icons.outlined.WatchLater
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long a Short's cover takes to fade into the playing video. */
private const val SHORTS_COVER_FADE_MS = 250

/**
 * The Shorts section behind the feed: the first video starts by itself, so this shows only loading,
 * or why nothing plays, with a way to try again.
 */
@Composable internal fun ShortsPage(busy: Boolean, failed: Boolean, onRetry: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (busy) CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(uiText(if (failed) R.string.shorts_failed else R.string.shorts_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = onRetry) { Text(uiText(R.string.retry)) }
        }
    }
}

/**
 * Full-screen vertical feed. Uses the app's playback service, so History, account views and positions
 * behave as for any video. Each video repeats until the next one is chosen with a swipe.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable internal fun ShortsFeed(videos: List<Video>, start: Int, server: String,
    subscribed: (Video) -> Boolean, onSubscribe: (Video) -> Unit, onChannel: (Video) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val options by AppPreferences.get(context).options.collectAsState()
    val scope = rememberCoroutineScope()
    var controller by remember { mutableStateOf<MediaController?>(null) }
    /** The shared player's track settings before the feed changed them, given back when it closes. */
    var savedParameters by remember { mutableStateOf<androidx.media3.common.TrackSelectionParameters?>(null) }
    DisposableEffect(context) {
        val future = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
        var disposed = false
        future.addListener({ if (!disposed) runCatching { controller = future.get() } }, ContextCompat.getMainExecutor(context))
        onDispose {
            disposed = true
            // Leave the shared player as an ordinary player: no repeat, its own track settings, nothing loaded.
            controller?.let {
                it.repeatMode = Player.REPEAT_MODE_OFF
                it.trackSelectionParameters = savedParameters ?: it.trackSelectionParameters.buildUpon()
                    .setForceHighestSupportedBitrate(false).setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE).build()
                it.stop(); it.clearMediaItems()
            }
            controller = null
            MediaController.releaseFuture(future)
            context.stopService(Intent(context, PlaybackService::class.java))
        }
    }
    // The cover shows until the video's first frame, then the letterbox stays black.
    var renderedKey by remember { mutableStateOf<String?>(null) }
    /** Videos that failed while the phone was offline, by key; the page then shows why, with Retry. */
    val unavailable = remember { mutableStateMapOf<String, Boolean>() }
    val feed = remember { videos.toMutableStateList() }
    fun keyOf(video: Video) = video.sourceServer(server) + "|" + video.apiId()
    // A video that fails while the phone is online is unavailable for good: it leaves the feed and the section.
    // Offline, nothing is dropped, so a lost connection cannot empty the feed.
    fun online() = context.getSystemService(android.net.ConnectivityManager::class.java)?.let { manager ->
        manager.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    } ?: true
    fun failed(video: Video) {
        val key = keyOf(video)
        if (!online()) { unavailable[key] = true; return }
        ShortsSkipped.add(key)
        feed.remove(video)
        if (feed.isEmpty()) onClose()
    }
    DisposableEffect(controller) {
        val player = controller
        val listener = object : Player.Listener {
            // The controller learns of frames after the fact: a "first frame" may be the previous video's last one,
            // redrawn on the new page's surface. Only a ready player has really drawn the current video.
            override fun onRenderedFirstFrame() {
                if (player?.playbackState == Player.STATE_READY) renderedKey = player.currentMediaItem?.mediaId
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) renderedKey = player?.currentMediaItem?.mediaId
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                val id = player?.currentMediaItem?.mediaId ?: return
                feed.firstOrNull { keyOf(it) == id }?.let(::failed)
            }
        }
        player?.addListener(listener)
        onDispose { player?.removeListener(listener) }
    }
    BackHandler(onBack = onClose)
    val pager = rememberPagerState(initialPage = start.coerceIn(0, (videos.size - 1).coerceAtLeast(0))) { feed.size }
    val details = remember { mutableStateMapOf<String, Video>() }
    var playing by remember { mutableStateOf(true) }
    var retry by remember { mutableIntStateOf(0) }
    val later by remember(context) { PeerIcheDatabase.get(context).library().observe(WATCH_LATER) }.collectAsState(emptyList())
    suspend fun detailsOf(video: Video): Video? {
        val key = video.sourceServer(server) + "|" + video.apiId()
        details[key]?.let { return it }
        // A second attempt covers a brief network drop, which is common while swiping on mobile data.
        repeat(2) { attempt ->
            try { return downloadVideoDetails(context, video, server).takeIf { it.playableUrl() != null }?.also { details[key] = it } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (attempt == 0) delay(1_000) }
        }
        return null
    }
    // Play the page the user settled on; fetch the next one's details meanwhile so its start is quicker.
    // Keyed by the video, not the page: when a failed video leaves the feed, the next one takes its page.
    val currentKey = feed.getOrNull(pager.settledPage)?.let(::keyOf)
    LaunchedEffect(controller, currentKey, retry) {
        val player = controller ?: return@LaunchedEffect
        val video = feed.getOrNull(pager.settledPage) ?: return@LaunchedEffect
        val key = keyOf(video)
        // Unload the previous video at once, so neither its last frame nor its sound stays on this page.
        player.stop()
        player.clearMediaItems()
        renderedKey = null
        unavailable.remove(key)
        val ready = detailsOf(video)
        if (ready == null) { failed(video); return@LaunchedEffect }
        AccountVideoPlayback.grant = null
        player.repeatMode = Player.REPEAT_MODE_ONE
        // One fixed rendition, the one fetched ahead, so the player reads its start from the Shorts cache.
        // The feed shows no subtitles, so none are loaded: a broken subtitle track cannot stop the video.
        val resolution = ready.shortsResolution(options.quality)
        val base = savedParameters ?: player.trackSelectionParameters.also { savedParameters = it }
        player.trackSelectionParameters = base.buildUpon().setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, true)
            .setMaxVideoSize(resolution ?: Int.MAX_VALUE, Int.MAX_VALUE).setForceHighestSupportedBitrate(resolution != null).build()
        ShortsCache.use(ready)
        player.setMediaItem(playbackMediaItem(ready, server, options, emptyList(), ""), 0L)
        player.prepare()
        player.play()
        playing = true
        // Fetch the start of the next video while this one plays, so a swipe starts it without waiting.
        // A next video that cannot be loaded leaves the feed before the user reaches it.
        repeat(3) {
            val upcoming = feed.getOrNull(feed.indexOf(video) + 1) ?: return@LaunchedEffect
            val next = detailsOf(upcoming)
            if (next == null) { if (online()) failed(upcoming) else return@LaunchedEffect }
            else {
                next.shortsResolution(options.quality)?.let { scope.launch { ShortsCache.prefetch(context, next, it) } }
                return@LaunchedEffect
            }
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        VerticalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 1, key = { keyOf(feed[it]) }) { page ->
            val video = feed[page]
            val key = keyOf(video)
            val current = page == pager.settledPage
            Box(Modifier.fillMaxSize().clickable {
                val player = controller ?: return@clickable
                if (player.isPlaying) { player.pause(); playing = false } else { player.play(); playing = true }
            }) {
                if (current && controller != null && unavailable[key] != true) AndroidView(factory = { PlayerView(it).apply {
                    useController = false
                    setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    setKeepContentOnPlayerReset(false)
                } }, update = { it.player = controller }, onRelease = { it.player = null }, modifier = Modifier.fillMaxSize())
                // The cover lies over the video surface until this video's own first frame: the surface may still
                // hold the previous video's last frame while the next one loads. It appears at once, so that frame
                // never shows, and fades out once the video plays, so the switch from cover to video is soft.
                val started = current && renderedKey == key
                val cover = remember { Animatable(1f) }
                LaunchedEffect(started) { if (started) cover.animateTo(0f, tween(SHORTS_COVER_FADE_MS)) else cover.snapTo(1f) }
                if (!started || cover.value > 0f) VideoThumbnail(video, server,
                    Modifier.fillMaxSize().graphicsLayer { alpha = if (started) cover.value else 1f }.background(Color.Black))
                if (current && !playing && unavailable[key] != true) Icon(Icons.Default.PlayArrow, uiText(R.string.resume_playback), Modifier.align(Alignment.Center).size(72.dp), tint = Color.White.copy(alpha = .85f))
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.6f to Color.Transparent, 1f to Color.Black.copy(alpha = .7f))))
                if (unavailable[key] == true) Column(Modifier.align(Alignment.Center).padding(horizontal = 24.dp)
                    .background(Color.Black.copy(alpha = .7f), RoundedCornerShape(12.dp)).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(uiText(R.string.video_unavailable), color = Color.White)
                    if (current) TextButton(onClick = { retry++ }, colors = ButtonDefaults.textButtonColors(contentColor = Color.White)) {
                        Text(uiText(R.string.retry), fontWeight = FontWeight.SemiBold)
                    }
                }
                ShortsOverlay(video, server, current, later.any { watchLaterKey(it.identity) == watchLaterKey(video.apiId()) }, subscribed(video),
                    onWatchLater = { saved -> scope.launch {
                        try { WatchLaterSync.get(context).setSaved(video, server, !saved) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
                    } },
                    onShare = {
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, video.shareText(server)), null))
                    },
                    onSubscribe = { onSubscribe(video) }, onChannel = { onChannel(video) })
            }
        }
        IconButton(onClick = onClose, modifier = Modifier.align(Alignment.TopStart).windowInsetsPadding(WindowInsets.statusBars).padding(4.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, uiText(R.string.ui_back_02b74f), tint = Color.White)
        }
    }
}

/** Shorts that could not be loaded in this session: they stay out of the section until the app restarts. */
internal object ShortsSkipped {
    private val keys = androidx.compose.runtime.mutableStateMapOf<String, Unit>()
    fun add(key: String) { keys[key] = Unit }
    operator fun contains(key: String) = key in keys
}

@Composable private fun BoxScope.ShortsOverlay(video: Video, server: String, current: Boolean, inWatchLater: Boolean, subscribed: Boolean,
    onWatchLater: (Boolean) -> Unit, onShare: () -> Unit, onSubscribe: () -> Unit, onChannel: () -> Unit) {
    Column(Modifier.align(Alignment.BottomEnd).windowInsetsPadding(WindowInsets.navigationBars).padding(end = 8.dp, bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ShortsLike(video, server, current)
        ShortsAction(if (inWatchLater) Icons.Default.WatchLater else Icons.Outlined.WatchLater, uiText(R.string.watch_later)) { onWatchLater(inWatchLater) }
        ShortsAction(Icons.Default.Share, uiText(R.string.ui_share_0e2e41), onClick = onShare)
    }
    Column(Modifier.align(Alignment.BottomStart).fillMaxWidth(0.8f).windowInsetsPadding(WindowInsets.navigationBars).padding(start = 16.dp, bottom = 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(video.channel?.displayName ?: video.account?.displayName.orEmpty(), Modifier.weight(1f, fill = false).clickable(enabled = video.channel?.name != null, onClick = onChannel),
                color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (video.channel?.name != null) TextButton(onClick = onSubscribe, colors = ButtonDefaults.textButtonColors(contentColor = Color.White)) {
                Text(uiText(if (subscribed) R.string.ui_subscribed_b31c7d else R.string.ui_subscribe_7a95fd), fontWeight = FontWeight.SemiBold)
            }
        }
        Text(translatedMetadata(video.name), color = Color.White, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        Text(video.sourceServer(server).removePrefix("https://"), color = Color.White.copy(alpha = .7f), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable private fun ShortsAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, description: String = label, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable(onClick = onClick).padding(4.dp)) {
        Box(Modifier.size(48.dp).clip(RoundedCornerShape(24.dp)).background(Color.Black.copy(alpha = .35f)), contentAlignment = Alignment.Center) {
            Icon(icon, description, tint = Color.White)
        }
        Text(label, color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}

/**
 * Like for the account's server, as on the video page: the video is found there and rated there.
 * Only the video on screen asks the server; without an account the button shows the count and how to sign in.
 */
@Composable private fun ShortsLike(video: Video, server: String, current: Boolean) {
    val context = LocalContext.current
    val manager = remember(context) { PeerTubeAccounts.get(context) }
    val accounts by manager.state.collectAsState()
    val owner = accounts.active?.takeUnless { it.needsLogin }
    val library = remember(context) { AccountLibraries.get(context) }
    val scope = rememberCoroutineScope()
    val key = video.sourceServer(server) + "|" + video.apiId()
    var resolved by remember(key, owner?.id) { mutableStateOf<Video?>(null) }
    var rating by remember(key, owner?.id) { mutableStateOf("none") }
    var counts by remember(key, owner?.id) { mutableStateOf(RatingCounts(video.likes, video.dislikes)) }
    var busy by remember(key, owner?.id) { mutableStateOf(false) }
    var error by remember(key, owner?.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(key, owner?.id, current) {
        val account = owner ?: return@LaunchedEffect
        if (!current || resolved != null) return@LaunchedEffect
        busy = true
        try {
            val remote = library.resolveVideo(account.id, video, server)
            rating = library.rating(account.id, remote.apiId())
            counts = RatingCounts(remote.likes, remote.dislikes)
            resolved = remote
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* The count stays as listed; a tap tries again. */ }
        finally { busy = false }
    }
    val signIn = uiText(R.string.shorts_like_sign_in)
    val errorText = error?.let { accountErrorText(it) }
    LaunchedEffect(errorText) { errorText?.let { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show() } }
    fun like() {
        val account = owner
        if (account == null) { android.widget.Toast.makeText(context, signIn, android.widget.Toast.LENGTH_LONG).show(); return }
        if (busy) return
        busy = true; error = null
        scope.launch {
            try {
                val target = resolved ?: library.resolveVideo(account.id, video, server).also {
                    rating = library.rating(account.id, it.apiId()); counts = RatingCounts(it.likes, it.dislikes); resolved = it
                }
                val previous = rating
                val next = if (previous == "like") "none" else "like"
                library.rate(account.id, target.apiId(), next)
                if (manager.state.value.activeId == account.id) { counts = updatedRatingCounts(counts.likes, counts.dislikes, previous, next); rating = next }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (manager.state.value.activeId == account.id) error = accountErrorCode(failure) }
            finally { busy = false }
        }
    }
    ShortsAction(if (rating == "like") Icons.Default.ThumbUp else Icons.Outlined.ThumbUp, counts.likes.toString(),
        uiText(R.string.ui_like_95fa84), onClick = ::like)
}

