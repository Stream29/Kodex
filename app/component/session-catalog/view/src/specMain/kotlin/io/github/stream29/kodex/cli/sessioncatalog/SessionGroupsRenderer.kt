package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

/** Renderer-owned placement, invalidated when its originating row leaves layout. */
public interface SessionCatalogMenuOrigin {
    public val isPlaced: Boolean
}

/** Flat rows let both renderers virtualize the whole list, including a single large expanded group. */
public sealed interface SessionGroupRow {
    public data object Loading : SessionGroupRow
    public data object Empty : SessionGroupRow
    /** Sessions exist, but every group is hidden by the panel archive filter. */

    public data class EnvironmentHeader(
        public val environmentId: String,
        public val title: String,
        public val status: EnvironmentStatus?,
        public val expanded: Boolean,
        public val hasRunning: Boolean,
        public val directoryCount: Int,
        public val showArchived: Boolean = false,
    ) : SessionGroupRow

    public data class Header(
        public val cwd: String?,
        public val title: String,
        public val subtitle: String?,
        public val expanded: Boolean,
        public val showArchived: Boolean,
        public val hasRunning: Boolean,
        public val canToggleArchived: Boolean = true,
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
        public val entry: SessionCatalogEntry,
        public val selected: Boolean,
        public val environmentId: String = "",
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
        showArchivedDirectories: Boolean,
        onToggleArchivedDirectories: () -> Unit,
        onNewSession: () -> Unit,
        onToggleGroup: (SessionGroupKey) -> Unit,
        onNewInGroup: (SessionGroupKey) -> Unit,
        onToggleArchived: (SessionGroupKey) -> Unit,
        onToggleLimit: (SessionGroupKey) -> Unit,
        onOpen: (SessionGroupRow.Entry) -> Unit,
        onContextMenu: (SessionGroupRow.Entry, SessionCatalogMenuOrigin) -> Unit,
        onToggleEnvironment: (String) -> Unit,
        onNewInEnvironment: (String) -> Unit,
        onToggleEnvironmentArchived: (String) -> Unit,
    )

    @Composable
    public fun ContextMenu(
        row: SessionGroupRow.Entry,
        origin: SessionCatalogMenuOrigin,
        onDismiss: () -> Unit,
        onRename: () -> Unit,
        onToggleArchived: () -> Unit,
        onDelete: () -> Unit,
    )

    @Composable
    public fun Delete(viewModel: SessionDeleteViewModel, onDismiss: () -> Unit)
}
