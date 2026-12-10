package com.arcticfoxapps.peeriche

import android.content.ComponentName
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import androidx.media3.ui.AspectRatioFrameLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class CaptionPage(val data: List<VideoCaption> = emptyList())
data class CaptionLanguage(val id: String = "", val label: String = "")
data class VideoCaption(val language: CaptionLanguage? = null, val captionPath: String? = null, val fileUrl: String? = null) {
    fun resolvedUrl(server: String): String? = runCatching {
        java.net.URI(server.trimEnd('/') + "/").resolve(fileUrl?.takeIf(String::isNotBlank) ?: captionPath ?: return null)
            .takeIf { it.scheme == "https" && !it.host.isNullOrBlank() }?.toString()
    }.getOrNull()
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun BackgroundVideoPlayer(video: Video, server: String, modifier: Modifier,
    compact: Boolean = false, onExpand: () -> Unit = {}, onClose: () -> Unit = {},
    fullscreen: Boolean = false, onFullscreenToggle: () -> Unit = {}, onController: (Player?) -> Unit = {},
    onBack: () -> Unit = {}, pip: Boolean = false, onMiniPlayer: () -> Unit = {}) {
    val context = LocalContext.current
    val options by AppPreferences.get(context).options.collectAsState()
    var subtitleCues by remember(video.apiId()) { mutableStateOf<List<Cue>>(emptyList()) }
    var translationFailed by remember(video.apiId()) { mutableStateOf(false) }
    var controller by remember { mutableStateOf<MediaController?>(null) }
    var failed by remember(video.apiId()) { mutableStateOf(false) }
    var captionsFailed by remember(video.apiId()) { mutableStateOf(false) }
    var captionRetry by remember { mutableIntStateOf(0) }
    var connectionAttempt by remember { mutableIntStateOf(0) }
    DisposableEffect(context, connectionAttempt) {
        val future = MediaController.Builder(context,
            SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
        var disposed = false
        future.addListener({ if (!disposed) try { controller = future.get() } catch (_: Exception) { failed = true } },
            ContextCompat.getMainExecutor(context))
        onDispose { disposed = true; controller = null; MediaController.releaseFuture(future) }
    }
    val player = controller
    val hasSubtitles = rememberSubtitleAvailability(player, video.sourceServer(server) + "|" + video.apiId())
    // Subtitles created from the video's speech, while the user has asked for them for this video.
    val mediaId = video.sourceServer(server) + "|" + video.apiId()
    val speechFor by SpeechSubtitles.active.collectAsState()
    val speechActive = speechFor == mediaId
    var speechCues by remember(mediaId) { mutableStateOf<List<SpeechCue>>(emptyList()) }
    var speechState by remember(mediaId) { mutableStateOf("off") }
    var speechText by remember(mediaId) { mutableStateOf<String?>(null) }
    // With subtitle translation on, each recognized line is translated on the device as soon as it is heard;
    // recognition runs ahead of playback, so the translation is normally ready before the line is shown.
    val speechTranslations = remember(mediaId, options.translateSubtitles, options.translateTo) { mutableStateMapOf<String, String>() }
    val shownTranslations by rememberUpdatedState(speechTranslations)
    LaunchedEffect(speechActive, options.translateSubtitles, options.translateTo) {
        if (!speechActive || !options.translateSubtitles) return@LaunchedEffect
        val source = video.speechSourceLanguage()
        val tried = HashSet<String>()
        snapshotFlow { speechCues }.collect { cues ->
            for (cue in cues) if (tried.add(cue.text)) try {
                speechTranslations[cue.text] = LocalTranslation.translate(context.applicationContext, cue.text, source, options.translateTo)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* The line stays in the language it was spoken in. */ }
        }
    }
    LaunchedEffect(speechActive, player) {
        speechCues = emptyList(); speechText = null
        if (!speechActive || player == null) { speechState = "off"; return@LaunchedEffect }
        val url = video.speechAudioUrl()
        if (url == null || !SpeechSubtitleModel.ready(context)) { speechState = "failed"; return@LaunchedEffect }
        val session = SpeechSubtitleSession(context.applicationContext, url, video.speechAudioPlaylist(url))
        // The session reads playback position off the main thread, where the controller cannot be asked.
        val position = java.util.concurrent.atomic.AtomicLong(player.currentPosition)
        kotlinx.coroutines.coroutineScope {
            launch { session.cues.collect { speechCues = it } }
            launch { session.state.collect { speechState = it } }
            launch { while (true) {
                position.set(player.currentPosition)
                speechText = SubtitleCueAdapter.current(speechCues, player.currentPosition)?.text?.let { shownTranslations[it] ?: it }
                kotlinx.coroutines.delay(150)
            } }
            session.run { position.get() }
        }
    }
    // Subtitles from speech are offered only when turned on in the player settings, which also download the model.
    val speechAvailable = remember(options.speechSubtitles, video.isLive) {
        options.speechSubtitles && SpeechSubtitles.supported && !video.isLive && SpeechSubtitleModel.ready(context)
    }
    LaunchedEffect(speechAvailable) { if (!speechAvailable && speechActive) SpeechSubtitles.stop() }
    val canChooseSubtitles = hasSubtitles || speechAvailable
    val controlsBottomInset = if (fullscreen) WindowInsets.systemBarsIgnoringVisibility.getBottom(androidx.compose.ui.platform.LocalDensity.current) else 0
    var playing by remember { mutableStateOf(false) }
    var playRequested by remember { mutableStateOf(false) }
    var nativeAspect by remember { mutableFloatStateOf(16f / 9f) }
    var sourceBounds by remember { mutableStateOf<android.graphics.Rect?>(null) }
    val pipOwner = remember { Any() }
    val pipSupport = context.playerActivity()?.pipSupport
    LaunchedEffect(player, playRequested, sourceBounds, options.videoAspect, nativeAspect) {
        pipSupport?.update(pipOwner, player != null, playRequested, sourceBounds, videoAspectRatio(options.videoAspect) ?: nativeAspect)
    }
    DisposableEffect(pipOwner) { onDispose { pipSupport?.clear(pipOwner) } }
    var progress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(player, compact) {
        while (compact && player != null) {
            progress = if (player.duration > 0) (player.currentPosition.toFloat() / player.duration).coerceIn(0f, 1f) else 0f
            kotlinx.coroutines.delay(1000)
        }
    }
    LaunchedEffect(player, video.apiId(), options.playbackSpeed, options.quality, options.subtitlesEnabled, options.subtitleLanguage, options.speech.enabled) {
        player ?: return@LaunchedEffect
        val language = options.subtitleLanguage.ifBlank {
            androidx.core.os.ConfigurationCompat.getLocales(android.content.res.Resources.getSystem().configuration)[0]?.language.orEmpty()
        }
        player.setPlaybackSpeed(options.playbackSpeed)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setMaxVideoSize(Int.MAX_VALUE, if (options.quality > 0) options.quality else Int.MAX_VALUE)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !options.subtitlesEnabled && !options.speech.enabled)
            .setPreferredTextLanguage(language).build()
    }
    LaunchedEffect(player, video.apiId(), video.playableUrl(), video.playbackAccountId, captionRetry, options.quality, options.translateSubtitles, options.translateTo) {
        if (player == null) return@LaunchedEffect
        if (video.playableUrl() == null) return@LaunchedEffect
        val identity = video.sourceServer(server) + "|" + video.apiId()
        val desiredTranslation = if (options.translateSubtitles) options.translateTo else ""
        if (!PlaybackQueue.starts(identity) && player.currentMediaItem?.mediaId == identity && captionRetry == 0 &&
            player.currentMediaItem?.privatePlaybackData?.let { it.accountId == video.playbackAccountId } == true &&
            player.currentMediaItem?.mediaMetadata?.extras?.getInt("quality", -1) == options.quality &&
            player.currentMediaItem?.mediaMetadata?.extras?.getString("translation", "") == desiredTranslation) return@LaunchedEffect
        val playlistStart = PlaybackQueue.consumeStart(identity)
        val previousPosition = if (playlistStart) 0L else if (player.currentMediaItem?.mediaId == identity) player.currentPosition
            else PlaybackPositions(context).read(identity, video.isLive)
        val wasPlaying = if (playlistStart) true else if (player.currentMediaItem?.mediaId == identity) player.playWhenReady else options.autoplay
        val accounts = PeerTubeAccounts.get(context)
        val playbackAccount = video.playbackAccountId
        if (playbackAccount != null) try { accounts.initialize() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true; return@LaunchedEffect }
        if (playbackAccount != null && accounts.state.value.active?.let { it.id == playbackAccount && !it.needsLogin } != true) {
            failed = true; return@LaunchedEffect
        }
        val captions = try {
            captionsFailed = false
            withTimeoutOrNull(8000) {
                if (playbackAccount == null) PeerTubeClients.server(video.sourceServer(server)).captions(video.apiId()).data
                else com.google.gson.Gson().fromJson(accounts.request(playbackAccount, AccountOperation.videoCaptions(video.apiId())), CaptionPage::class.java).data
            }
                ?: run { captionsFailed = true; emptyList() }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { captionsFailed = true; emptyList() }
        val nativeTranslation = options.translateSubtitles && captions.any { it.language?.id?.substringBefore('-') == options.translateTo }
        val tracks = captions.mapIndexedNotNull { index, caption -> caption.resolvedUrl(video.sourceServer(server))?.let { url ->
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(url)).setMimeType(MimeTypes.TEXT_VTT)
                .setLanguage(caption.language?.id).setLabel(caption.language?.label)
                .setSelectionFlags(if (index == 0) C.SELECTION_FLAG_DEFAULT else 0).build()
        } }
        val item = playbackMediaItem(video, server, options, tracks, if (nativeTranslation) options.translateTo else "")
        if (playbackAccount != null && accounts.state.value.active?.let { it.id == playbackAccount && !it.needsLogin } != true) return@LaunchedEffect
        AccountVideoPlayback.grant = playbackAccount?.let { AccountVideoGrant(it, video, accounts) }
        player.setMediaItem(item, previousPosition)
        player.prepare()
        player.playWhenReady = wasPlaying
        if (nativeTranslation) player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredTextLanguage(options.translateTo).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !options.subtitlesEnabled && !options.speech.enabled).build()
        translationFailed = false
        if (options.translateSubtitles && !nativeTranslation && captions.isNotEmpty()) {
            val source = captions.firstOrNull { it.language?.id?.substringBefore('-') == options.subtitleLanguage && it.language?.id?.substringBefore('-') != options.translateTo }
                ?: captions.firstOrNull { it.language?.id?.substringBefore('-') == "en" && options.translateTo != "en" }
                ?: captions.firstOrNull { it.language?.id?.substringBefore('-') != options.translateTo }
            if (source != null) try {
                val file = LocalTranslation.subtitle(context, source, video.sourceServer(server))
                if (file != null && player.currentMediaItem?.mediaId == identity) {
                    val translated = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file)).setMimeType(MimeTypes.TEXT_VTT)
                        .setLanguage(options.translateTo).setLabel(java.util.Locale.forLanguageTag(options.translateTo).displayLanguage + " · " + context.getString(R.string.translated_track)).build()
                    val position = player.currentPosition
                    val keepPlaying = player.playWhenReady
                    val translatedItem = item.buildUpon().setSubtitleConfigurations(tracks + translated)
                        .setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(android.os.Bundle(item.mediaMetadata.extras).apply { putString("translation", options.translateTo) }).build()).build()
                    player.setMediaItem(translatedItem, position)
                    player.prepare()
                    player.playWhenReady = keepPlaying
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setPreferredTextLanguage(options.translateTo)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !options.subtitlesEnabled && !options.speech.enabled).build()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { translationFailed = true }
        }
    }
    DisposableEffect(player) {
        onController(player)
        val listener = object : Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) { failed = true }
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { playRequested = playWhenReady }
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (videoSize.height > 0) nativeAspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
            }
            override fun onCues(cueGroup: CueGroup) { subtitleCues = cueGroup.cues }
        }
        subtitleCues = player?.currentCues?.cues.orEmpty()
        playing = player?.isPlaying == true
        playRequested = player?.playWhenReady == true
        player?.addListener(listener)
        onDispose { player?.removeListener(listener); onController(null) }
    }
    if (compact) Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 6.dp) {
        Column {
        Row(modifier.heightIn(min = 72.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            VideoThumbnail(video, server, Modifier.width(80.dp).height(48.dp).clickable(onClick = onExpand))
            Column(Modifier.weight(1f).clickable(onClick = onExpand).padding(horizontal = 16.dp)) {
                Text(translatedMetadata(video.name), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Text(video.channel?.displayName ?: video.account?.displayName.orEmpty(), maxLines = 1, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(enabled = player != null, onClick = { if (player?.playWhenReady == true) player.pause() else player?.play() }) {
                Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, stringResource(if (playing) R.string.pause_playback else R.string.resume_playback))
            }
            IconButton(onClick = onClose) { Icon(Icons.Default.Close, stringResource(R.string.stop_playback)) }
        }
        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(2.dp))
        }
    } else Box(modifier.onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInWindow()
        sourceBounds = android.graphics.Rect(bounds.left.toInt(), bounds.top.toInt(), bounds.right.toInt(), bounds.bottom.toInt())
    }) {
        var controlsVisible by remember { mutableStateOf(true) }
        var menu by remember { mutableStateOf(false) }
        var subtitleDialog by remember { mutableStateOf(false) }
        AndroidView(factory = { AspectPlayerView(it).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            useController = true
            setShowSubtitleButton(false)
            setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visible -> controlsVisible = visible == android.view.View.VISIBLE })
            // Media3 animates this view's visibility/alpha when controls appear; clear
            // its drawable so those animations cannot shade the picture again.
            findViewById<android.view.View>(androidx.media3.ui.R.id.exo_controls_background)?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            findViewById<android.view.View>(androidx.media3.ui.R.id.exo_settings)?.visibility = android.view.View.GONE
            val customSubtitles = SubtitleView(context).apply { tag = "peeriche-subtitles"; isClickable = false; isFocusable = false }
            val original = subtitleView
            val parent = original?.parent as? android.view.ViewGroup ?: this
            val index = original?.let { parent.indexOfChild(it) + 1 } ?: 0
            parent.addView(customSubtitles, index, android.widget.FrameLayout.LayoutParams(-1, -1))

            // Leave space for the always-visible Compose fullscreen control.
            findViewById<android.view.View>(androidx.media3.ui.R.id.exo_bottom_bar)?.let { bar ->
                bar.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                bar.setPaddingRelative(bar.paddingStart, bar.paddingTop, (48 * resources.displayMetrics.density).toInt(), bar.paddingBottom)
            }
        } }, update = {
            it.player = player
            it.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_bottom_bar)?.translationY = -controlsBottomInset.toFloat()
            it.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_progress)?.translationY = -controlsBottomInset.toFloat()
            it.useController = !pip
            it.setDisplayFormat(options.videoAspect)
            it.subtitleView?.visibility = android.view.View.GONE
            it.findViewWithTag<SubtitleView>("peeriche-subtitles")?.let { subtitles ->
            subtitles.setApplyEmbeddedStyles(false)
            subtitles.setApplyEmbeddedFontSizes(false)
            subtitles.setFixedTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, options.subtitleSize.toFloat())
            subtitles.setStyle(CaptionStyleCompat(subtitleArgb(options.subtitleColor), android.graphics.Color.argb(160, 0, 0, 0),
                android.graphics.Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, android.graphics.Color.BLACK, android.graphics.Typeface.DEFAULT))
            val shown = if (speechActive) speechText?.let { text -> listOf(Cue.Builder().setText(text).build()) }.orEmpty()
                else if (options.subtitlesEnabled) subtitleCues else emptyList()
            subtitles.setCues(shown.map { cue -> cue.buildUpon()
                .setPosition(options.subtitleHorizontal / 100f).setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
                .setLine(1 - options.subtitleBottom / 100f, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_END).build() })
            }
            it.controllerShowTimeoutMs = options.controlsTimeout * 1000
            it.resizeMode = when (options.resizeMode) { "zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM; "fill" -> AspectRatioFrameLayout.RESIZE_MODE_FILL; else -> AspectRatioFrameLayout.RESIZE_MODE_FIT }
        }, onRelease = { it.player = null }, modifier = Modifier.fillMaxSize())
        if (!pip && controlsVisible) {
            Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().then(if (fullscreen) Modifier.windowInsetsPadding(WindowInsets.systemBarsIgnoringVisibility.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)) else Modifier).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = Color.White) }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onMiniPlayer, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Default.PictureInPictureAlt, uiText(R.string.ui_picture_in_picture_481ea8), tint = Color.White)
                }
                if (hasSubtitles) SpeechQuickControl(transparent = true, showSettings = false)
                if (canChooseSubtitles) IconButton(onClick = { subtitleDialog = true }, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Default.Subtitles, stringResource(R.string.subtitles), tint = Color.White)
                }
                IconButton(onClick = { menu = true }, modifier = Modifier.size(40.dp)) { Icon(Icons.Default.Settings, uiText(R.string.ui_player_settings_2989d1), tint = Color.White) }
            }
        IconButton(onClick = onFullscreenToggle,
            modifier = Modifier.align(Alignment.BottomEnd).then(if (fullscreen) Modifier.windowInsetsPadding(WindowInsets.systemBarsIgnoringVisibility.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)) else Modifier).padding(4.dp)) {
            Icon(if (fullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                stringResource(if (fullscreen) R.string.exit_fullscreen else R.string.enter_fullscreen), tint = Color.White)
        }
        }
        if (menu && !pip) PlayerMenuSheet(player, hasSubtitles, onPip = onMiniPlayer, onClose = { menu = false })
        LaunchedEffect(canChooseSubtitles) { if (!canChooseSubtitles) subtitleDialog = false }
        if (subtitleDialog && canChooseSubtitles && !pip) SubtitleTracksDialog(player, speechVideo = video.takeIf { speechAvailable }) { subtitleDialog = false }
        // What speech subtitles are doing until the first line appears, or why there are none.
        val speechNote = when {
            !speechActive -> null
            speechState == "failed" -> R.string.speech_subtitles_failed
            speechState == "preparing" -> R.string.speech_subtitles_preparing
            speechCues.isEmpty() && speechState == "running" -> R.string.speech_subtitles_listening
            else -> null
        }
        if (!pip && speechNote != null) Text(uiText(speechNote), Modifier.align(Alignment.BottomCenter).padding(bottom = 64.dp)
            .background(Color.Black.copy(alpha = .6f), androidx.compose.foundation.shape.RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 6.dp),
            color = Color.White, style = MaterialTheme.typography.bodySmall)
    }
    if (!pip && player == null && !failed) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (!pip && captionsFailed) TextButton(onClick = { captionRetry++ }) { Text(stringResource(R.string.retry_captions)) }
    if (!pip && translationFailed && !fullscreen && !compact) TextButton(onClick = { captionRetry++ }) { Text(uiText(R.string.ui_retry_subtitle_translation_377fcd)) }
    if (!pip && failed) TextButton(onClick = {
        failed = false
        if (player == null) connectionAttempt++ else { player.prepare(); player.play() }
    }) {
        Text(stringResource(R.string.retry))
    }
}
