package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

/** Renderer-owned placement, invalidated when its originating row leaves layout. */
public interface SessionCatalogMenuOrigin {
    public val isPlaced: Boolean
}

/** Flat rows let both renderers virtualize the whole list, including a single large expanded group. */
public sealed interface SessionGroupRow {
    public data object Loading : SessionGroupRow
    public data object Empty : SessionGroupRow
    public data class Notice(public val message: String) : SessionGroupRow
    public data class Failed(public val message: String) : SessionGroupRow
    public data object Retry : SessionGroupRow
    public data class TaskHeader(
        public val status: TaskSessionStatus,
        public val title: String,
        public val count: Int = 0,
    ) : SessionGroupRow

    public data class EnvironmentHeader(
        public val environmentId: String,
        public val title: String,
        public val status: EnvironmentStatus?,
        public val expanded: Boolean,
        public val hasRunning: Boolean,
        public val directoryCount: Int,
        public val hasError: Boolean = false,
    ) : SessionGroupRow

    public data class TaskEnvironmentHeader(
        public val status: TaskSessionStatus,
        public val environmentId: String,
        public val title: String,
        public val environmentStatus: EnvironmentStatus?,
        public val expanded: Boolean,
        public val hasRunning: Boolean,
        public val taskCount: Int,
        public val hasError: Boolean = false,
    ) : SessionGroupRow {
        public val key: TaskEnvironmentKey
            get() = TaskEnvironmentKey(status = status, environmentId = environmentId)
    }

    public data class Header(
        public val cwd: String?,
        public val title: String,
        public val subtitle: String?,
        public val expanded: Boolean,
        public val hasRunning: Boolean,
        public val environmentId: String = "",
        public val environmentLabel: String? = null,
        public val environmentStatus: EnvironmentStatus? = null,
        public val hasError: Boolean = false,
    ) : SessionGroupRow {
        public val key: SessionGroupKey
            get() = SessionGroupKey(environmentId = environmentId, cwd = cwd)
    }

    public data class LoadingEntries(
        public val cwd: String?,
        public val environmentId: String = "",
    ) : SessionGroupRow {
        public val key: SessionGroupKey
            get() = SessionGroupKey(environmentId = environmentId, cwd = cwd)
    }

    public data class Entry(
        public val cwd: String?,
        public val entry: SessionCatalogRow,
        public val selected: Boolean,
        public val environmentId: String = "",
        public val taskStatus: TaskSessionStatus? = null,
        public val environmentLabel: String? = null,
    ) : SessionGroupRow {
        public val key: SessionGroupKey
            get() = SessionGroupKey(environmentId = environmentId, cwd = cwd)
    }

    /** Null [hiddenCount] denotes Show less, otherwise this is the exact omitted count. */
    public data class Limit(
        public val cwd: String?,
        public val hiddenCount: Int?,
        public val environmentId: String = "",
    ) : SessionGroupRow {
        public val key: SessionGroupKey
            get() = SessionGroupKey(environmentId = environmentId, cwd = cwd)
    }

    /** Idle pagination for Tasks and Subagents. Null [hiddenCount] denotes Show less. */
    public data class IdleLimit(public val hiddenCount: Int?) : SessionGroupRow
}

public data class SessionCatalogMenuAction(
    public val label: String,
    public val invoke: () -> Unit,
    public val enabled: Boolean = true,
    public val destructive: Boolean = false,
)

/** Text, ordering, and availability are shared across renderer implementations. */
public expect fun sessionCatalogMenuActions(
    row: SessionCatalogRow,
    onRename: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    deleteEnabled: Boolean,
    onCopyId: ((AgentId) -> Unit)?,
    copyIdLabel: String,
    onSetCompletion: ((AgentId, AgentCompletionOutcome?) -> Unit)? = null,
    onSetArchived: ((AgentId, Boolean) -> Unit)? = null,
): List<SessionCatalogMenuAction>

/** Read-only header lines shared across Web and TUI catalog context menus. */
public expect fun sessionCatalogMenuInformationLines(
    row: SessionCatalogRow,
    createdAt: String? = null,
    updatedAt: String? = null,
): List<String>

public interface SessionGroupsRenderer {
    @Composable
    public fun Panel(
        rows: List<SessionGroupRow>,
        title: String,
        showArchived: Boolean,
        showArchivedLabel: String,
        showScheduled: Boolean,
        onShowArchived: (Boolean) -> Unit,
        onShowScheduled: ((Boolean) -> Unit)?,
        onNewSession: (() -> Unit)?,
        onToggleGroup: (SessionGroupKey) -> Unit,
        onNewInGroup: (SessionGroupKey) -> Unit,
        onLimit: (SessionGroupRow.Limit) -> Unit,
        onOpen: (SessionGroupRow.Entry) -> Unit,
        onContextMenu: (SessionGroupRow.Entry, SessionCatalogMenuOrigin) -> Unit,
        onToggleEnvironment: (String) -> Unit,
        onNewInEnvironment: (String) -> Unit,
        onToggleTaskEnvironment: (TaskEnvironmentKey) -> Unit,
        onIdleLimit: (SessionGroupRow.IdleLimit) -> Unit,
        onRetry: () -> Unit,
        onCollapse: (() -> Unit)?,
    )

    @Composable
    public fun ContextMenu(
        row: SessionGroupRow.Entry,
        origin: SessionCatalogMenuOrigin,
        onDismiss: () -> Unit,
        onRename: (() -> Unit)?,
        onDelete: (() -> Unit)?,
        deleteEnabled: Boolean,
        onCopyId: ((AgentId) -> Unit)?,
        copyIdLabel: String,
        onSetArchived: ((AgentId, Boolean) -> Unit)?,
        onSetCompletion: ((AgentId, AgentCompletionOutcome?) -> Unit)? = null,
    )

}
