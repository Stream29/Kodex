package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import kotlinx.coroutines.flow.StateFlow

/** The exact target's current revision and inputs for session management. */
public data class SessionSettingsSnapshot(
    public val revision: Long,
    public val sessionName: String,
    public val canRenameSession: Boolean = true,
) {
    init {
        require(revision >= 0) { "A Session Settings revision must not be negative." }
        require(sessionName.isNotBlank()) { "A Session Settings name must not be blank." }
    }
}

/** Whether the session panel has editable session-level settings. */
public fun SessionSettingsSnapshot.hasConfigurableSettings(): Boolean = canRenameSession

public sealed interface SessionSettingsDataState {
    /** Opened without any captured session target (for example Global settings or New session). */
    public data object Unavailable : SessionSettingsDataState
    /** Opened with a captured session target whose initial snapshot is not ready yet. */
    public data object Loading : SessionSettingsDataState
    /** Snapshot for the exact captured session target. */
    public data class Available(
        public val snapshot: SessionSettingsSnapshot,
    ) : SessionSettingsDataState
    /** Captured session target expired mid-flight (closed, deleted, or rebound). */
    public data object Expired : SessionSettingsDataState
}

/** Bound to an exact persisted target. Delayed writes must never resolve the active tab again. */
public interface SessionSettingsDataSource : AutoCloseable {
    public val state: StateFlow<SessionSettingsDataState>

    /** Persists a trimmed nonblank name. This does not require ready execution state. */
    public suspend fun tryRenameSession(expectedRevision: Long, sessionName: String): Boolean

    override fun close(): Unit
}

/** Slot type retained for the existing Settings host; Current Session no longer opens this picker. */
public class SessionWorkingDirectoryPicker(public val selection: WorkingDirectoryViewModel)

/** The exact child owns the draft; stale callbacks cannot edit or dismiss a replacement. */
public class SessionSettingsRename(public val viewModel: SessionRenameViewModel)

/** The editor owns the source. */
public class SessionSettingsDependencies(
    public val source: SessionSettingsDataSource,
    public val reportUnhandledError: ((Throwable, String) -> Unit)? = null,
)

/** Session management only. Execution settings are owned by the Agent runtime configuration. */
public interface SessionSettingsViewModel : AutoCloseable {
    public val state: StateFlow<SessionSettingsDataState>
    public val rename: StateFlow<SessionSettingsRename?>
    public fun requestRename(expectedRevision: Long): Unit
    public fun dismissRename(expected: SessionSettingsRename): Boolean
    public fun hidePage(): Unit
    override fun close(): Unit
}
