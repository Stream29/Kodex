package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.StateFlow

/** The exact target's current revision and inputs for session management. */
public data class SessionSettingsSnapshot(
    public val revision: Long,
    public val sessionName: String,
    public val settings: KodexAgentSettings,
    public val editable: Boolean,
    public val canRenameSession: Boolean = true,
) {
    init {
        require(revision >= 0) { "A Session Settings revision must not be negative." }
        require(sessionName.isNotBlank()) { "A Session Settings name must not be blank." }
        val limit = settings.autoCompactionTokenLimit
        require(limit == null || limit > 0L) { "A Session Settings autoCompactionTokenLimit must be null or positive." }
    }
}

public fun AgentRunnerSettings.supportsSessionLimit(): Boolean =
    this is AgentRunnerSettings.Responses || this is AgentRunnerSettings.Gemini

/** Whether this session snapshot exposes any editable session-level settings on CurrentSession. */
public fun SessionSettingsSnapshot.hasConfigurableSettings(): Boolean =
    canRenameSession || settings.runner.supportsSessionLimit()

public sealed interface SessionSettingsDataState {
    /** Opened without any captured session target (for example Global settings or New session). */
    public data object Unavailable : SessionSettingsDataState
    /** Opened with a captured session target whose initial snapshot is not ready yet. */
    public data object Loading : SessionSettingsDataState
    /** Captured session target snapshot is ready. */
    public data class Available(public val snapshot: SessionSettingsSnapshot) : SessionSettingsDataState
    /** Captured session target expired mid-flight (closed, deleted, or rebound). */
    public data object Expired : SessionSettingsDataState
}

/**
 * Whether Settings navigation should display [SettingsPage.CurrentSession] for this state.
 *
 * Loading keeps the destination visible to avoid navigation flicker while awaiting readiness;
 * explicitly targetless, confirmed non-configurable, and expired targets hide it.
 */
public fun SessionSettingsDataState.showsCurrentSessionPage(): Boolean = when (this) {
    SessionSettingsDataState.Unavailable -> false
    SessionSettingsDataState.Loading -> true
    is SessionSettingsDataState.Available -> snapshot.hasConfigurableSettings()
    SessionSettingsDataState.Expired -> false
}

/** Bound to an exact persisted target. Delayed writes must never resolve the active tab again. */
public interface SessionSettingsDataSource : AutoCloseable {
    public val state: StateFlow<SessionSettingsDataState>

    /** Persists only the auto-compaction limit, if the captured revision remains writable. */
    public suspend fun tryUpdateSettings(expectedRevision: Long, settings: KodexAgentSettings): Boolean

    /** Persists a trimmed nonblank name. This does not require ready execution state. */
    public suspend fun tryRenameSession(expectedRevision: Long, sessionName: String): Boolean

    override fun close(): Unit
}

/** Slot type retained for the existing Settings host; Current Session no longer opens this picker. */
public class SessionWorkingDirectoryPicker(public val selection: WorkingDirectoryViewModel)

/** The exact child owns the draft; stale callbacks cannot edit or dismiss a replacement. */
public class SessionSettingsRename(public val viewModel: SessionRenameViewModel)

/** The source is owned; the former runtime inputs remain accepted by the frontend factory. */
@Suppress("UNUSED_PARAMETER")
public class SessionSettingsDependencies(
    public val source: SessionSettingsDataSource,
    providerCatalogs: StateFlow<List<ProviderCatalogEntry>>,
    acpClients: StateFlow<List<AcpClientConfig>>? = null,
    environments: StateFlow<List<EnvironmentDescriptor>>? = null,
    defaultNewSessionSettings: StateFlow<KodexNewSessionSettings>? = null,
    createDirectoryPicker: (environmentId: String, currentDirectory: String) -> DirectoryPickerViewModel? = { _, _ -> null },
    public val reportUnhandledError: ((Throwable, String) -> Unit)? = null,
)

/** Transient feedback for the current session's auto-compaction token limit submission. */
public sealed interface SessionLimitUpdateState {
    public data object Idle : SessionLimitUpdateState
    public data class Saving(public val requestedLimit: Long?) : SessionLimitUpdateState
    /** Current observed value; does not attribute a concurrent settings commit to this command. */
    public data class Applied(public val limit: Long?) : SessionLimitUpdateState
    public data class Failed(public val message: String) : SessionLimitUpdateState
}

/** Session management only. Execution settings are owned by the Agent runtime configuration. */
public interface SessionSettingsViewModel : AutoCloseable {
    public val state: StateFlow<SessionSettingsDataState>
    public val rename: StateFlow<SessionSettingsRename?>
    public val limitUpdateState: StateFlow<SessionLimitUpdateState>
    public fun updateAutoCompactionTokenLimit(expectedRevision: Long, limit: Long?): Unit
    public fun requestRename(expectedRevision: Long): Unit
    public fun dismissRename(expected: SessionSettingsRename): Boolean
    public fun hidePage(): Unit
    override fun close(): Unit
}
