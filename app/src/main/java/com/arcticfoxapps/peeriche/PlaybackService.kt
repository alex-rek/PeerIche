package com.arcticfoxapps.peeriche

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackService : MediaSessionService() {
    companion object {
        private var playbackPlayer: ExoPlayer? = null
        private var queueAdvance: Job? = null
        fun cancelQueueAdvance() { queueAdvance?.cancel(); queueAdvance = null }
        private var pauseSpeech: (() -> Unit)? = null
        fun hasMedia(): Boolean = (playbackPlayer?.mediaItemCount ?: 0) > 0
        fun pausePlayback() { pauseSpeech?.invoke(); playbackPlayer?.pause() }
        private val ended = MutableStateFlow<String?>(null)
        val endedVideo = ended.asStateFlow()
    }
    private var session: MediaSession? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var subtitleSpeech: SubtitleSpeechManager? = null
    private var completedIdentity: String? = null
    private fun savePosition(player: Player) {
        val item = player.currentMediaItem ?: return
        if (player.playbackState == Player.STATE_ENDED) completedIdentity = item.mediaId
        else if (item.mediaId == completedIdentity && player.duration > 0 && player.currentPosition < player.duration - 1_000) completedIdentity = null
        val live = item.mediaMetadata.extras?.getBoolean("is_live") == true || player.isCurrentMediaItemLive
        val ended = player.playbackState == Player.STATE_ENDED
        PlaybackPositions(this).save(item.mediaId, player.currentPosition, player.duration, live, ended)
        // The account history gets the same checkpoints; pauses and the end are sent at once.
        if (!live) item.privatePlaybackData?.history?.takeIf { it.kind == HISTORY }?.let { row ->
            HistorySync.get(this).report(row, player.currentPosition, force = ended || !player.isPlaying)
        }
    }
    private val noisyReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action == android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY) pausePlayback()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val settings = AppPreferences.get(this).options.value
        val dataSource = androidx.media3.datasource.ResolvingDataSource.Factory(
            androidx.media3.datasource.DefaultDataSource.Factory(this,
                androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(ProxyNetwork.calls()).setUserAgent("PeerIche/Android")),
            androidx.media3.datasource.ResolvingDataSource.Resolver { spec ->
                val grant = AccountVideoPlayback.grant
                if (grant == null || !grant.accepts(spec.uri.toString())) spec
                else spec.withUri(android.net.Uri.parse(kotlinx.coroutines.runBlocking { grant.resolve(spec.uri.toString()) }))
            })
        val player = ExoPlayer.Builder(this).setSeekBackIncrementMs(settings.seekSeconds * 1000L)
            .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(ShortsCache.dataSourceFactory(this, dataSource)))
            .setSeekForwardIncrementMs(settings.seekSeconds * 1000L).build().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
                setHandleAudioBecomingNoisy(true)
                setWakeMode(C.WAKE_MODE_NETWORK)
            }
        playbackPlayer = player
        serviceScope.launch {
            PeerTubeAccounts.get(this@PlaybackService).state.collect {
                val grant = AccountVideoPlayback.grant
                if (grant != null && !grant.active()) { player.stop(); player.clearMediaItems(); AccountVideoPlayback.clear() }
            }
        }
        pauseSpeech = { subtitleSpeech?.userPause() }
        androidx.core.content.ContextCompat.registerReceiver(this, noisyReceiver,
            android.content.IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        serviceScope.launch { AppPreferences.get(this@PlaybackService).options.collect { value ->
            if (!value.speech.enabled) { subtitleSpeech?.close(); subtitleSpeech = null }
            else if (subtitleSpeech == null) subtitleSpeech = SubtitleSpeechManager(this@PlaybackService, player, value)
            else subtitleSpeech?.configure(value)
        } }
        ended.value = null
        val watchTime = WatchTimeTracker()
        fun sampleWatchTime() {
            val item = player.currentMediaItem
            if (watchTime.sample(item?.mediaId, android.os.SystemClock.elapsedRealtime(), player.isPlaying)) {
                val row = item?.privatePlaybackData?.history?.takeIf { it.kind == "history" }
                if (row != null) serviceScope.launch {
                    val library = PeerIcheDatabase.get(this@PlaybackService).library()
                    library.put(row.copy(updatedAt = System.currentTimeMillis()))
                    library.trimKind("history", MAX_HISTORY_ROWS)
                }
            }
        }
        var progressJob: Job? = null
        fun trackProgress(playing: Boolean) {
            progressJob?.cancel()
            progressJob = if (!playing) null else serviceScope.launch {
                var seconds = 0
                while (isActive) {
                    delay(1_000)
                    sampleWatchTime()
                    if (++seconds >= 10) { seconds = 0; savePosition(player) }
                }
            }
        }
        // Headset next/previous buttons seek within the current single-video session.
        val controls = object : ForwardingPlayer(player) {
            override fun pause() { subtitleSpeech?.userPause(); player.pause() }
            override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
                .addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM).build()
            override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)
            override fun getSeekBackIncrement(): Long = AppPreferences.get(this@PlaybackService).options.value.seekSeconds * 1000L
            override fun getSeekForwardIncrement(): Long = seekBackIncrement
            override fun seekBack() { player.seekTo((player.currentPosition - seekBackIncrement).coerceAtLeast(0)) }
            override fun seekForward() { player.seekTo((player.currentPosition + seekForwardIncrement).coerceAtMost(player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE)) }
            override fun seekToNext() = seekForward()
            override fun seekToPrevious() = seekBack()
            override fun seekToNextMediaItem() = seekForward()
            override fun seekToPreviousMediaItem() = seekBack()
        }
        val activity = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        session = MediaSession.Builder(this, controls).setSessionActivity(activity)
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                    if (controller.packageName == packageName) return super.onConnect(session, controller)
                    // External controllers may control playback but must not load their own media URLs.
                    val commands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                        .removeAll(Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS).build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session).setAvailablePlayerCommands(commands).build()
                }
            }).build()
        fun advanceQueue(finished: String?) {
            if (PlaybackQueue.entries.value.isEmpty()) ended.value = finished
            else {
                cancelQueueAdvance()
                queueAdvance = serviceScope.launch {
                    var started = false
                    while (isActive && player.currentMediaItem?.mediaId == finished) {
                        val queued = PlaybackQueue.take() ?: break
                        try {
                            val origin = queued.sourceServer("")
                            val video = withTimeoutOrNull(25_000) { downloadVideoDetails(this@PlaybackService, queued, origin) } ?: error("Video timed out")
                            check(video.playableUrl() != null)
                            val options = AppPreferences.get(this@PlaybackService).options.value
                            val prepared = prepareQueuedPlayback(this@PlaybackService, video, origin, options)
                            ensureActive()
                            if (player.currentMediaItem?.mediaId != finished) break
                            AccountVideoPlayback.grant = prepared.grant
                            player.setPlaybackSpeed(options.playbackSpeed)
                            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                .setMaxVideoSize(Int.MAX_VALUE, options.quality.takeIf { it > 0 } ?: Int.MAX_VALUE)
                                .setPreferredTextLanguage(if (options.translateSubtitles) options.translateTo else options.subtitleLanguage)
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !options.subtitlesEnabled && !options.speech.enabled).build()
                            player.setMediaItem(prepared.item, 0L)
                            player.prepare()
                            player.play()
                            PlaybackQueue.playing.value = video
                            started = true
                            break
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) {
                            android.widget.Toast.makeText(this@PlaybackService, R.string.playlist_video_unavailable, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                    if (!started && player.currentMediaItem?.mediaId == finished) ended.value = finished
                }
            }
        }
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { sampleWatchTime(); savePosition(player); trackProgress(isPlaying) }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                val oldItem = oldPosition.mediaItem
                if (oldItem != null && oldItem.mediaId != newPosition.mediaItem?.mediaId && oldItem.mediaId != completedIdentity) {
                    PlaybackPositions(this@PlaybackService).save(oldItem.mediaId, oldPosition.positionMs, 0,
                        oldItem.mediaMetadata.extras?.getBoolean("is_live") == true)
                } else if (reason == Player.DISCONTINUITY_REASON_SEEK) savePosition(player)
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                savePosition(player)
                if (playbackState == Player.STATE_ENDED) {
                    advanceQueue(player.currentMediaItem?.mediaId)
                }
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                ended.value = null
                sampleWatchTime()
                mediaItem ?: return
                val openPlayer = Intent(this@PlaybackService, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("playing_id", mediaItem.mediaId)
                    .putExtra("playing_title", mediaItem.mediaMetadata.title?.toString())
                    .putExtra("playing_url", mediaItem.localConfiguration?.uri?.toString())
                    .putExtra("playing_account", mediaItem.privatePlaybackData?.accountId)
                session?.setSessionActivity(PendingIntent.getActivity(this@PlaybackService, 0, openPlayer,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            }
        })
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        cancelQueueAdvance()
        PlaybackQueue.clear()
        session?.player?.let(::savePosition)
        AccountVideoPlayback.clear()
        subtitleSpeech?.close(resumeVideo = false); subtitleSpeech = null
        unregisterReceiver(noisyReceiver)
        pauseSpeech = null
        serviceScope.cancel()
        playbackPlayer = null
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }
}
