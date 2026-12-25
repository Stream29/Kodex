package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val EmptyEnvironmentFilesExpandedPersistence: StateFlow<Map<EnvironmentFilesRootKey, List<String>>?> =
    MutableStateFlow(null)

/** Upper bound on explicitly expanded directory paths persisted per normalized file-tree root. */
public const val MaxPersistedEnvironmentFileExpandedPaths: Int = 64

/** Normalized `(environmentId, rootDirectory)` address for file-tree fold continuity. */
public data class EnvironmentFilesRootKey(
    public val environmentId: String,
    public val rootDirectory: String,
)

/**
 * Normalizes `(environmentId, rootDirectory)` for local persistence, or returns `null` if invalid.
 *
 * Normalization is idempotent: re-normalizing a non-null result returns the same
 * [EnvironmentFilesRootKey].
 */
public expect fun normalizeEnvironmentFilesRootKey(
    environmentId: String,
    rootDirectory: String,
): EnvironmentFilesRootKey?

/**
 * Normalizes an explicitly expanded directory [path] strictly beneath [root], or returns `null`
 * if [path] is invalid, equals [root], or lies outside [root].
 *
 * Normalization is idempotent and invariant to whether [root] has already been normalized:
 * re-normalizing a non-null result under the same root returns the same string.
 */
public expect fun normalizeEnvironmentFileExpandedPath(
    root: EnvironmentFilesRootKey,
    path: String,
): String?

/** The environment and starting directory identify the UI tree, not an RPC access boundary. */
public data class EnvironmentFilesLocation(
    val environmentId: String,
    val environmentName: String?,
    val rootDirectory: String,
)

public data class EnvironmentFilesState(
    val location: EnvironmentFilesLocation? = null,
    val expanded: Set<String> = emptySet(),
    val directories: Map<String, EnvironmentDirectoryState> = emptyMap(),
)

public sealed interface EnvironmentDirectoryState {
    public data object Loading : EnvironmentDirectoryState
    public data class Loaded(val page: EnvironmentDirectoryPage) : EnvironmentDirectoryState
    public data class Failed(val message: String) : EnvironmentDirectoryState
}

/**
 * The application-owned Files tree. It survives tool visibility and session changes. Each
 * directory has its own request; switching roots cancels outstanding listing reads, retains
 * completed snapshots per environment/root, and never changes the separate Preview slot.
 *
 * Call interactions on the application's interaction dispatcher. The renderer borrows this
 * child and should not dispose it on unmount. Use the owning Application to choose a root.
 */
public interface EnvironmentFilesViewModel {
    /** Null location means the tree is unset; the selected root is implicitly expanded. */
    public val state: StateFlow<EnvironmentFilesState>

    /**
     * Latest final persistence snapshot of explicitly expanded directory paths per user-touched
     * normalized `(environmentId, rootDirectory)`, or `null` until the user explicitly calls
     * [toggleDirectory].
     *
     * Each published root key is already normalized by [normalizeEnvironmentFilesRootKey], and
     * each value list is already normalized by [normalizeEnvironmentFileExpandedPath], deduplicated
     * in visible traversal order, and bounded to at most [MaxPersistedEnvironmentFileExpandedPaths]
     * entries (empty when all subdirectories under that root are collapsed). Downstream persistence
     * observers and encoders consume these keys and lists directly without re-projecting them.
     * Never emits for [restoreExpandedDirectories] and never includes preview files or edit buffers.
     */
    public val localExpandedPersistence: StateFlow<Map<EnvironmentFilesRootKey, List<String>>?>
        get() = EmptyEnvironmentFilesExpandedPersistence

    /** Expands a readable, listed directory lazily or collapses it without evicting loaded children. */
    public fun toggleDirectory(path: String)

    /**
     * Stages host-local restored explicit expanded paths per normalized `(environmentId, rootDirectory)`.
     * Restored paths are verified for existence and readability before being admitted into [state],
     * unrecorded subtrees are never auto-expanded, and missing/inaccessible directories are silently
     * skipped. When [onlyIfUntouched] is `true`, roots already toggled by the user are left untouched.
     */
    public fun restoreExpandedDirectories(
        byRoot: Map<EnvironmentFilesRootKey, List<String>>,
        onlyIfUntouched: Boolean = false,
    ): Unit = Unit

    /**
     * Replaces requests for the root or a currently expanded directory and its currently visible
     * expanded descendants, including after a failure, and evicts stale collapsed descendants.
     */
    public fun refreshDirectory(path: String)
}
