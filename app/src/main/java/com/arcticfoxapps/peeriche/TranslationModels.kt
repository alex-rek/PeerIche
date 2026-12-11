package com.arcticfoxapps.peeriche

import android.content.Context
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateRemoteModel
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val MODEL_IDLE_GUARD = 15L * 60 * 1000
/** Limit applies to unpinned languages; protected and actively used languages are extra. */
internal fun modelsToRemove(downloaded: Set<String>, protected: Set<String>, used: Map<String, Long>,
    keep: Int, now: Long): Set<String> = downloaded.minus(protected)
    .sortedWith(compareByDescending<String> { used[it] ?: 0L }.thenBy { it })
    .drop(keep.coerceIn(1, 20)).filter { now - (used[it] ?: now) > MODEL_IDLE_GUARD }.toSet()

internal object TranslationModels {
    private lateinit var context: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private val active = mutableMapOf<String, Int>()
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val pins get() = context.getSharedPreferences("translation_model_usage", Context.MODE_PRIVATE)
    @Synchronized fun start(app: Context) {
        if (::context.isInitialized) return
        context = app.applicationContext
        scope.launch { for (request in requests) { delay(800); runCatching { prune() } } }
        scope.launch { delay(30_000); while (isActive) { requestCleanup(); delay(MODEL_IDLE_GUARD) } }
    }
    fun pinned(): Set<String> = pins.getStringSet("pinned", emptySet()).orEmpty().toSet()
    private fun writePin(language: String, enabled: Boolean) {
        synchronized(active) {
            pins.edit().putStringSet("pinned", if (enabled) pinned() + language else pinned() - language).apply()
        }
        requestCleanup()
    }
    suspend fun pin(language: String, enabled: Boolean) = gate.withLock { writePin(language, enabled) }
    fun requestCleanup() { requests.trySend(Unit) }
    suspend fun acquire(languages: Set<String>): () -> Unit {
        gate.withLock {
            synchronized(active) {
                val edit = pins.edit()
                (languages + "en").forEach { language ->
                    active[language] = (active[language] ?: 0) + 1
                    edit.putLong("used:$language", System.currentTimeMillis())
                }
                edit.apply()
            }
        }
        return {
            synchronized(active) {
                val edit = pins.edit()
                (languages + "en").forEach { language ->
                    val remaining = (active[language] ?: 1) - 1
                    if (remaining == 0) active.remove(language) else active[language] = remaining
                    edit.putLong("used:$language", System.currentTimeMillis())
                }
                edit.apply()
            }
            requestCleanup()
        }
    }
    suspend fun delete(language: String) = gate.withLock {
        check(synchronized(active) { active[language] == null }) { "Model is in use" }
        awaitModelTask(RemoteModelManager.getInstance().deleteDownloadedModel(TranslateRemoteModel.Builder(language).build()))
        writePin(language, false)
        cleanOrphans()
    }
    private suspend fun prune() = gate.withLock {
        val options = AppPreferences.get(context).options.value
        if (!options.modelAutoCleanup) return@withLock
        val manager = RemoteModelManager.getInstance()
        val downloaded = awaitModelTask(manager.getDownloadedModels(TranslateRemoteModel::class.java)).map { it.language }.toSet()
        val now = System.currentTimeMillis()
        // Legacy models have no usage timestamp: start their grace period now, never delete on first encounter.
        val used = downloaded.associateWith { language ->
            pins.getLong("used:$language", 0).takeIf { it > 0 } ?: now.also {
                pins.edit().putLong("used:$language", it).apply()
            }
        }
        val protected = pinned() + "en" + options.translateTo + AppPreferences.get(context).interfaceLanguageCode() +
            synchronized(active) { active.keys.toSet() }
        for (language in modelsToRemove(downloaded, protected, used, options.modelKeepCount, now)) {
            // Settings may change while ML Kit is responding. Recheck before every deletion.
            if (AppPreferences.get(context).options.value != options) break
            if (language in pinned()) continue
            awaitModelTask(manager.deleteDownloadedModel(TranslateRemoteModel.Builder(language).build()))
            LocalTranslation.modelsChanged()
        }
        cleanOrphans()
    }

    private suspend fun cleanOrphans() {
        val kept = LocalTranslation.downloaded() + pinned() + synchronized(active) { active.keys.toSet() }
        val pair = Regex("^([a-z]{2,3})_([a-z]{2,3})$")
        java.io.File(context.noBackupFilesDir, "com.google.mlkit.translate.models").listFiles().orEmpty()
            .filter { it.isDirectory }.forEach { folder ->
                val languages = pair.matchEntire(folder.name)?.groupValues?.drop(1)
                if (languages != null && languages.any { it != "en" && it !in kept }) folder.deleteRecursively()
            }
    }
}
