package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Exact confirmation owned by one catalog VM. Compare handles by reference, not index.
 *
 * [target] is the row snapshot captured at request time; [viewModel] is the existing
 * Session Delete component, not mirrored delete state. Only owner-issued handles
 * can be dismissed by that owner. Replacement/owner close rejects new child calls;
 * an already accepted backend command is not rolled back.
 *
 * The child's delete command also throws IllegalStateException if its queued
 * handle became stale before dispatch, CancellationException when its caller or
 * catalog closes, and the original dependency/reload exception on failure.
 * True after successful reload removes this exact handle; false/failure retains it
 * unless independently dismissed/replaced. Rendering never creates a second child.
 */
public class SessionCatalogDeleteHandle(
    public val target: SessionCatalogEntry,
    public val viewModel: SessionDeleteViewModel,
)

/** The exact `(environmentId, cwd)` group and persisted row captured when the action was requested. */
public data class SessionGroupTarget(
    public val key: SessionGroupKey,
    public val entry: SessionCatalogEntry,
) {
    public constructor(cwd: String?, entry: SessionCatalogEntry) :
        this(SessionGroupKey(cwd = cwd), entry)

    public val cwd: String?
        get() = key.cwd

    public val environmentId: String
        get() = key.environmentId
}

/** Application navigation and existing Session management commands. */
public interface SessionGroupActions {
    public suspend fun open(entry: SessionCatalogEntry)
    public suspend fun rename(entry: SessionCatalogEntry)
    public suspend fun setArchived(entry: SessionCatalogEntry, archived: Boolean)
    public suspend fun delete(entry: SessionCatalogEntry): Boolean
}

/** Application-owned; observing one mounted panel is the only source of group subscriptions. */
public interface SessionGroupsViewModel : AutoCloseable {
    public val state: StateFlow<SessionGroupsState>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
        get() = defaultSessionCatalogEnvironmentsState()
    public val deleteTarget: StateFlow<SessionCatalogDeleteHandle?>
    public suspend fun observeGroups(focus: Flow<SessionGroupFocus?>, onFailure: (Throwable) -> Unit)
    public fun refresh()
    /** Show or hide archive-only groups without changing the per-group archive filters. */
    public fun toggleArchivedDirectories()
    public fun toggleEnvironment(environmentId: String, focus: SessionGroupFocus?): Unit = Unit
    public fun toggleEnvironmentArchived(environmentId: String)
    public fun toggleGroup(key: SessionGroupKey, focus: SessionGroupFocus?)
    public fun toggleGroup(cwd: String?, focus: SessionGroupFocus?): Unit =
        toggleGroup(SessionGroupKey(cwd = cwd), focus)
    public fun toggleArchived(key: SessionGroupKey)
    public fun toggleArchived(cwd: String?): Unit =
        toggleArchived(SessionGroupKey(cwd = cwd))
    public fun toggleLimit(key: SessionGroupKey)
    public fun toggleLimit(cwd: String?): Unit =
        toggleLimit(SessionGroupKey(cwd = cwd))
    public suspend fun requestOpen(target: SessionGroupTarget)
    public suspend fun requestRename(target: SessionGroupTarget)
    public suspend fun requestArchive(target: SessionGroupTarget)
    public fun requestDelete(target: SessionGroupTarget): SessionCatalogDeleteHandle?
    public fun dismissDelete(handle: SessionCatalogDeleteHandle)
    override fun close()
}

public expect fun createSessionGroupsViewModel(
    scope: CoroutineScope, reads: SessionGroupReads, actions: SessionGroupActions,
): SessionGroupsViewModel
