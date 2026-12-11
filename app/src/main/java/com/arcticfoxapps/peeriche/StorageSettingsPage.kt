package com.arcticfoxapps.peeriche

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable internal fun StorageSettingsPage(onModels: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var usage by remember { mutableStateOf<AppStorage.Usage?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (isActive) {
            try { usage = AppStorage.usage(context) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
            delay(5000)
        }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item { Text(uiText(R.string.storage_hint), Modifier.padding(24.dp)) }
        val current = usage
        if (current != null) {
            item { SettingsRow(uiText(R.string.storage_images), AppStorage.format(context, current.images)) }
            item { SettingsRow(uiText(R.string.storage_subtitles), AppStorage.format(context, current.subtitles)) }
            item { SettingsRow(uiText(R.string.storage_updates), AppStorage.format(context, current.updates)) }
            item { SettingsRow("Shorts", AppStorage.format(context, current.shorts)) }
            item { SettingsRow(uiText(R.string.storage_other), AppStorage.format(context, current.other)) }
            item { SettingsRow(uiText(R.string.storage_models), AppStorage.format(context, current.models), onClick = onModels) }
            item { SettingsRow(uiText(R.string.storage_speech), AppStorage.format(context, current.speech)) }
        }
        item { FilledTonalButton(enabled = !busy && usage != null, onClick = { confirm = true }, modifier = Modifier.padding(horizontal = 24.dp)) {
            Text(uiText(R.string.storage_clear))
        } }
        item { TextButton(onClick = onModels, Modifier.padding(horizontal = 24.dp)) { Text(uiText(R.string.storage_manage_models)) } }
        if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(24.dp)) }
        if (failed) item { Text(uiText(R.string.storage_failed), Modifier.padding(24.dp), color = MaterialTheme.colorScheme.error) }
        item { Spacer(Modifier.height(24.dp)) }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text(uiText(R.string.storage_clear)) },
        text = { Text(uiText(R.string.storage_clear_hint)) }, confirmButton = {
            TextButton(onClick = {
                confirm = false; busy = true; failed = false
                scope.launch {
                    try { AppStorage.clear(context); usage = AppStorage.usage(context) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { failed = true }
                    finally { busy = false }
                }
            }) { Text(uiText(R.string.storage_clear)) }
        }, dismissButton = { TextButton(onClick = { confirm = false }) { Text(uiText(R.string.ui_cancel_28fb55)) } })
}
