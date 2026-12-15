package io.github.stream29.kodex.app.application.contract

import kotlinx.coroutines.flow.StateFlow

/** The environment and starting directory identify the UI tree, not an RPC access boundary. */
public data class WorkspaceFilesLocation(
    val environmentId: String,
    val environmentName: String?,
    val rootDirectory: String,
)

public data class WorkspaceFilesState(
    val location: WorkspaceFilesLocation? = null,
    val expanded: Set<String> = emptySet(),
    val directories: Map<String, WorkspaceDirectoryState> = emptyMap(),
)

public sealed interface WorkspaceDirectoryState {
    public data object Loading : WorkspaceDirectoryState
    public data class Loaded(val page: WorkspaceDirectoryPage) : WorkspaceDirectoryState
    public data class Failed(val message: String) : WorkspaceDirectoryState
}

/**
 * The application-owned Files tree. It survives tool visibility and session changes. Each
 * directory has its own request; switching roots cancels outstanding listing reads, retains
 * completed snapshots per environment/root, and never changes the separate Preview slot.
 *
 * Call interactions on the application's interaction dispatcher. The renderer borrows this
 * child and should not dispose it on unmount. Use the owning Application to choose a root.
 */
public interface WorkspaceFilesViewModel {
    /** Null location means the tree is unset; the selected root is implicitly expanded. */
    public val state: StateFlow<WorkspaceFilesState>

    /** Expands a readable, listed directory lazily or collapses it without evicting loaded children. */
    public fun toggleDirectory(path: String)

    /**
     * Replaces requests for the root or a currently expanded directory and its currently visible
     * expanded descendants, including after a failure, and evicts stale collapsed descendants.
     */
    public fun refreshDirectory(path: String)
}
