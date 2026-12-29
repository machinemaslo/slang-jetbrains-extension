package slanglsp.renderdoc

import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.update

internal enum class CaptureStatus { DISCOVERED, ANALYZING, READY, FAILED, MISSING, STALE }

@Service(Service.Level.PROJECT)
@State(name = "SlangRenderDocCaptures", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
internal class CaptureRegistry : SerializablePersistentStateComponent<CaptureRegistry.State>(State()) {
    data class State(
        var captures: Map<String, String> = emptyMap(),
        var excluded: List<String> = emptyList(),
        var configurations: Map<String, String> = emptyMap(),
        var statuses: Map<String, String> = emptyMap(),
        var disabled: List<String> = emptyList(),
        var discover: Boolean = false,
        var automatic: Boolean = true,
        var probable: Boolean = false,
        var recordedRoot: String = "",
        var localRoot: String = "",
        var launches: Map<String, String> = emptyMap(),
        var revisions: Map<String, String> = emptyMap(),
    ) {
        fun ready(path: String, digest: String) =
            statuses[path] == CaptureStatus.READY.name && captures[path] == digest && path in revisions && path !in disabled
    }

    val changes = MutableStateFlow(0L)
    val policyRevision = MutableStateFlow(0L)

    fun invalidateRequests() {
        policyRevision.update { it + 1 }
    }

    fun mapSources(recorded: String, local: String) {
        updateState { it.copy(recordedRoot = recorded, localRoot = local) }
        changes.update { it + 1 }
    }
    val replacements = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val statusChanges = MutableStateFlow(0L)
    val status = ConcurrentHashMap<String, CaptureStatus>()
    val refreshes = ConcurrentHashMap<String, Long>()
    val errors = ConcurrentHashMap<String, Failure>()

    fun preferences(discover: Boolean, automatic: Boolean, probable: Boolean) {
        val changed = automatic != state.automatic
        updateState { it.copy(discover = discover, automatic = automatic, probable = probable) }
        if (changed) invalidateRequests()
        if (!discover) status.entries.removeIf { it.value == CaptureStatus.DISCOVERED }
        changes.update { it + 1 }
    }

    @Synchronized
    fun enable(path: String, enabled: Boolean) {
        updateState {
            it.copy(disabled = if (enabled) it.disabled - path else (it.disabled + path).distinct())
        }
        changes.update { it + 1 }
    }

    fun associateLaunch(directory: Path, configuration: String) {
        updateState { it.copy(launches = it.launches + (directory.toString() to configuration)) }
    }

    @Synchronized
    fun remove(path: String) {
        remove(path, null)
    }

    @Synchronized
    fun retireDisabled(path: String, token: String, delete: () -> Unit): Boolean {
        if (path !in state.disabled || state.revisions[path] != token) return false
        delete()
        return remove(path, token)
    }

    private fun remove(path: String, token: String?): Boolean {
        val digest = state.captures[path]
        var removed = false
        updateState {
            removed = token == null || path in it.disabled && it.revisions[path] == token
            if (!removed) return@updateState it
            it.copy(
                captures = it.captures - path, excluded = if (token == null) (it.excluded + path).distinct() else it.excluded,
                configurations = it.configurations - path, statuses = it.statuses - path,
                disabled = it.disabled - path,
                revisions = it.revisions - path,
            )
        }
        if (!removed) return false
        status.remove(path)
        errors.remove(path)
        refreshes.remove(path)
        changes.update { it + 1 }
        if (digest != null && digest !in state.captures.values) service<PreviewCache>().forget(digest)
        return true
    }

    fun mark(path: String, value: CaptureStatus) {
        if (status.put(path, value) != value) statusChanges.update { it + 1 }
        if (path in state.captures && state.statuses[path] != value.name) {
            updateState { it.copy(statuses = it.statuses + (path to value.name)) }
            changes.update { it + 1 }
        }
    }

    suspend fun importCapture(
        path: Path,
        configuration: String = "",
        refresh: Boolean = false,
        discovered: CaptureRevision? = null,
    ): ImportedCapture {
        val key = path.toString()
        errors.remove(key)
        status[key] = CaptureStatus.ANALYZING
        statusChanges.update { it + 1 }
        try {
            val capture = service<CaptureAnalysis>().inspect(path, refresh, discovered)
            if (discovered == null || capture.revision.path !in state.excluded) associate(capture, configuration)
            if (refresh) {
                refreshes.merge(capture.revision.path, 1L, Long::plus)
                changes.update { it + 1 }
            }
            return capture
        } catch (error: IOException) {
            errors[key] = (error as? RenderDocException)?.reason ?: Failure.OPEN
            mark(key, CaptureStatus.FAILED)
            throw error
        } finally {
            status.remove(key, CaptureStatus.ANALYZING)
            statusChanges.update { it + 1 }
        }
    }

    @Synchronized
    fun associate(capture: ImportedCapture, configuration: String = "", supersedes: String? = null) {
        val entry = capture.revision.path to capture.metadata.sha256
        val previous = state
        updateState {
            val keep = it.captures[entry.first] == entry.second && entry.first in it.configurations
            it.copy(
                captures = it.captures + entry, excluded = it.excluded - entry.first,
                disabled = if (supersedes != null && supersedes != entry.first && supersedes in it.captures)
                    (it.disabled + supersedes).distinct() else it.disabled,
                configurations = if (keep) it.configurations else it.configurations + (entry.first to configuration),
                statuses = it.statuses + (entry.first to CaptureStatus.READY.name),
                revisions = it.revisions + (entry.first to capture.revision.token()),
            )
        }
        status[entry.first] = CaptureStatus.READY
        if (previous != state) changes.update { it + 1 }
        if (supersedes != null && supersedes != entry.first) replacements.tryEmit(supersedes to entry.first)
    }
}

internal fun CaptureRevision.token() = "$size:$modified:$key"
