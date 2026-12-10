package com.arcticfoxapps.peeriche

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class SubtitleTrackChoice(val group: TrackGroup, val index: Int, val label: String, val selected: Boolean)

// Observe available tracks, not selected cues: disabled subtitles and gaps between
// cues must keep the controls visible. Ignore tracks left over from another video.
@Composable internal fun rememberSubtitleAvailability(player: Player?, mediaId: String): Boolean {
    fun available() = player?.currentMediaItem?.mediaId == mediaId &&
        subtitleTrackChoices(player.currentTracks).isNotEmpty()
    var available by remember(player, mediaId) { mutableStateOf(available()) }
    DisposableEffect(player, mediaId) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) { available = available() }
        }
        available = available()
        player?.addListener(listener)
        onDispose { player?.removeListener(listener) }
    }
    return available
}

internal fun subtitleTrackChoices(tracks: Tracks): List<SubtitleTrackChoice> = tracks.groups.flatMap { group ->
    if (group.type != C.TRACK_TYPE_TEXT) emptyList() else (0 until group.length).mapNotNull { index ->
        if (!group.isTrackSupported(index)) null else {
            val format = group.getTrackFormat(index)
            val language = format.language?.let { java.util.Locale.forLanguageTag(it).displayLanguage }.orEmpty()
            SubtitleTrackChoice(group.mediaTrackGroup, index, format.label?.takeIf { it.isNotBlank() }
                ?: language.ifBlank { "${index + 1}" }, group.isTrackSelected(index))
        }
    }
}

// Compose dialogs use the application's Material theme. Media3's native track
// dialog can choose AppCompat's builder, which requires a different Activity theme.
@Composable internal fun SubtitleTracksDialog(player: Player?, speechVideo: Video? = null, onClose: () -> Unit) {
    val context = LocalContext.current
    val preferences = AppPreferences.get(context)
    val options by preferences.options.collectAsState()
    // Subtitles created from speech: offered for the playing video when the device can run the recognizer.
    val mediaId = player?.currentMediaItem?.mediaId
    val speechFor by SpeechSubtitles.active.collectAsState()
    val speechOn = mediaId != null && speechFor == mediaId
    var tracks by remember(player) { mutableStateOf(player?.currentTracks ?: Tracks.EMPTY) }
    DisposableEffect(player) {
        val listener = object : Player.Listener { override fun onTracksChanged(value: Tracks) { tracks = value } }
        player?.addListener(listener)
        onDispose { player?.removeListener(listener) }
    }
    val choices = subtitleTrackChoices(tracks)
    fun select(choice: SubtitleTrackChoice?) {
        SpeechSubtitles.stop()
        if (player == null || !player.isCommandAvailable(Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS)) return
        // A track can disappear during a quality change or subtitle translation.
        if (choice != null && subtitleTrackChoices(player.currentTracks).none { it.group == choice.group && it.index == choice.index }) return
        val parameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (choice != null) parameters.setOverrideForType(TrackSelectionOverride(choice.group, choice.index))
        parameters.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, choice == null && !options.speech.enabled)
        player.trackSelectionParameters = parameters.build()
        preferences.update { it.copy(subtitlesEnabled = choice != null) }
        onClose()
    }
    AlertDialog(onDismissRequest = onClose, title = { Text(uiText(R.string.ui_subtitles_4b389d)) }, text = {
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
            Row(Modifier.fillMaxWidth().clickable { select(null) }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(!options.subtitlesEnabled && !speechOn, onClick = null); Spacer(Modifier.width(12.dp)); Text(uiText(R.string.ui_off_135883))
            }
            if (choices.isEmpty() && speechVideo == null) Text(uiText(R.string.ui_no_subtitles_available_yet_71da63), Modifier.padding(vertical = 12.dp))
            choices.forEach { choice ->
                Row(Modifier.fillMaxWidth().clickable { select(choice) }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(options.subtitlesEnabled && choice.selected && !speechOn, onClick = null)
                    Spacer(Modifier.width(12.dp))
                    Text(choice.label)
                }
            }
            if (speechVideo != null && mediaId != null) {
                // The player passes [speechVideo] only when the setting is on and the model is downloaded.
                Row(Modifier.fillMaxWidth().clickable { SpeechSubtitles.start(mediaId); onClose() }
                    .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(speechOn, onClick = null)
                    Spacer(Modifier.width(12.dp))
                    Text(uiText(R.string.speech_subtitles_create))
                }
            }
        }
    }, confirmButton = { TextButton(onClick = onClose) { Text(uiText(R.string.ui_close_641636)) } })
}

/**
 * The player setting that offers subtitles created from speech. Turning it on the first time asks to download
 * the recognition model; once the model is on the device the switch just turns the offer on and off.
 */
@Composable internal fun SpeechSubtitlesSetting(options: AppOptions, preferences: AppPreferences) {
    val context = LocalContext.current
    var confirm by remember { mutableStateOf(false) }
    SettingsToggle(uiText(R.string.speech_subtitles_setting), options.speechSubtitles, uiText(R.string.speech_subtitles_setting_summary)) { on ->
        when {
            !on -> { SpeechSubtitles.stop(); preferences.update { it.copy(speechSubtitles = false) } }
            SpeechSubtitleModel.ready(context) -> preferences.update { it.copy(speechSubtitles = true) }
            else -> confirm = true
        }
    }
    if (confirm) SpeechModelDownloadDialog(options.modelsWifiOnly, onClose = { confirm = false }) {
        preferences.update { it.copy(speechSubtitles = true) }
        confirm = false
    }
}

/** Asks before downloading the speech recognition model and shows its progress; closing it stops the download. */
@Composable private fun SpeechModelDownloadDialog(wifiOnly: Boolean, onClose: () -> Unit, onReady: () -> Unit) {
    val context = LocalContext.current
    var downloading by remember { mutableStateOf<Float?>(null) }
    var error by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = onClose, title = { Text(uiText(R.string.speech_subtitles_setting)) }, text = {
        Column {
            Text(uiText(R.string.speech_subtitles_model))
            val progress = downloading
            if (progress != null) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
                Text(uiText(R.string.speech_subtitles_downloading, (progress * 100).toInt()), style = MaterialTheme.typography.bodySmall)
            }
            error?.let { Text(uiText(it), Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }, confirmButton = {
        TextButton(enabled = downloading == null, onClick = {
            error = null; downloading = 0f
            scope.launch {
                try {
                    SpeechSubtitleModel.download(context.applicationContext, wifiOnly) { value -> downloading = value }
                    onReady()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: SpeechSubtitleModel.WifiRequired) { error = R.string.speech_subtitles_wifi }
                catch (_: Exception) { error = R.string.speech_subtitles_download_failed }
                finally { downloading = null }
            }
        }) { Text(uiText(R.string.speech_subtitles_download)) }
    }, dismissButton = { TextButton(onClick = onClose) { Text(uiText(R.string.cancel)) } })
}
