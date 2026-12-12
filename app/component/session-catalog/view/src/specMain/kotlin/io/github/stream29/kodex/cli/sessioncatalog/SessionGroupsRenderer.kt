package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.Composable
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
    ) : SessionGroupRow

    public data class TaskEnvironmentHeader(
        public val status: TaskSessionStatus,
        public val environmentId: String,
        public val title: String,
        public val environmentStatus: EnvironmentStatus?,
        public val expanded: Boolean,
        public val hasRunning: Boolean,
        public val taskCount: Int,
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
}

public interface SessionGroupsRenderer {
    @Composable
    public fun Panel(
        rows: List<SessionGroupRow>,
        title: String,
        showArchived: Boolean,
        showScheduled: Boolean,
        onShowArchived: (Boolean) -> Unit,
        onShowScheduled: (Boolean) -> Unit,
        onNewSession: (() -> Unit)?,
        onToggleGroup: (SessionGroupKey) -> Unit,
        onNewInGroup: (SessionGroupKey) -> Unit,
        onToggleLimit: (SessionGroupKey) -> Unit,
        onOpen: (SessionGroupRow.Entry) -> Unit,
        onContextMenu: (SessionGroupRow.Entry, SessionCatalogMenuOrigin) -> Unit,
        onToggleEnvironment: (String) -> Unit,
        onNewInEnvironment: (String) -> Unit,
    ) {
        Panel(
            rows = rows,
            title = title,
            showArchived = showArchived,
            showScheduled = showScheduled,
            onShowArchived = onShowArchived,
            onShowScheduled = onShowScheduled,
            onNewSession = onNewSession,
            onToggleGroup = onToggleGroup,
            onNewInGroup = onNewInGroup,
            onToggleLimit = onToggleLimit,
            onOpen = onOpen,
            onContextMenu = onContextMenu,
            onToggleEnvironment = onToggleEnvironment,
            onNewInEnvironment = onNewInEnvironment,
            onToggleTaskEnvironment = {},
        )
    }

    @Composable
    public fun Panel(
        rows: List<SessionGroupRow>,
        title: String,
        showArchived: Boolean,
        showScheduled: Boolean,
        onShowArchived: (Boolean) -> Unit,
        onShowScheduled: (Boolean) -> Unit,
        onNewSession: (() -> Unit)?,
        onToggleGroup: (SessionGroupKey) -> Unit,
        onNewInGroup: (SessionGroupKey) -> Unit,
        onToggleLimit: (SessionGroupKey) -> Unit,
        onOpen: (SessionGroupRow.Entry) -> Unit,
        onContextMenu: (SessionGroupRow.Entry, SessionCatalogMenuOrigin) -> Unit,
        onToggleEnvironment: (String) -> Unit,
        onNewInEnvironment: (String) -> Unit,
        onToggleTaskEnvironment: (TaskEnvironmentKey) -> Unit,
    )

    @Composable
    public fun ContextMenu(
        row: SessionGroupRow.Entry,
        origin: SessionCatalogMenuOrigin,
        onDismiss: () -> Unit,
        onRename: () -> Unit,
        onToggleArchived: () -> Unit,
        onCompleteFailed: () -> Unit,
        onDelete: (() -> Unit)?,
    )

}
