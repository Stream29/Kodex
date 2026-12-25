package io.github.stream29.kodex.app.workingdirectory.contract

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.flow.StateFlow

/** A draft location and its exact directory browser. It is not the committed cwd. */
public data class WorkspaceDirectoryDraft(
    public val environmentId: String,
    public val picker: DirectoryPickerViewModel,
    public val submitting: Boolean = false,
    public val error: String? = null,
    /**
     * Workspace-registry snapshot for drafts created by
     * [io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel].
     * Initial draft creation and a successful environment switch read the workspace registry's
     * list for the draft's environment after creating its child picker, or use an empty list when
     * no registry was injected. Restoring recent directories or confirming a directory does not
     * refresh this value.
     *
     * To present the current recent list, loading state, and filter, read `recentDirectories`,
     * `loadState`, and `filterQuery` from the same
     * [DirectoryPickerState][io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerState]
     * collected from `draft.picker.state`. This is not a deep-copy guarantee; callers may still
     * construct drafts directly or `copy` them.
     */
    public val recentDirectories: List<String> = emptyList(),
)

public interface WorkspaceDirectoryViewModel : WorkingDirectoryViewModel {
    public val draft: StateFlow<WorkspaceDirectoryDraft>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    public val canChangeEnvironment: Boolean

    /** Replaces and closes the previous browser, resolving `~` on the selected online host without writing cwd. */
    public fun chooseEnvironment(environmentId: String): Unit

    /** A callback from a browser replaced by a later selection cannot submit the old location. */
    public suspend fun select(expectedPicker: DirectoryPickerViewModel, directory: String): Boolean
}

/** UI and commit gate against the same inventory; local callers may have no inventory of their own. */
public fun WorkspaceDirectoryViewModel.isEnvironmentUnavailable(
    environmentId: String,
    inventory: List<EnvironmentDescriptor>,
): Boolean {
    val descriptor = inventory.firstOrNull { it.environmentId.value == environmentId }
    return if (descriptor != null) descriptor.status != EnvironmentStatus.Online
    else inventory.isNotEmpty() || (canChangeEnvironment && environmentId.isNotEmpty())
}
