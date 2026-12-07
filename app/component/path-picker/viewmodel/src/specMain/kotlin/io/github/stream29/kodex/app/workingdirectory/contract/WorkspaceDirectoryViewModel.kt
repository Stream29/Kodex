package io.github.stream29.kodex.app.workingdirectory.contract

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.StateFlow

/** A draft location and its exact directory browser. It is not the committed cwd. */
public data class WorkspaceDirectoryDraft(
    public val environmentId: String,
    public val picker: DirectoryPickerViewModel,
    public val submitting: Boolean = false,
    public val error: String? = null,
)

public interface WorkspaceDirectoryViewModel : WorkingDirectoryViewModel {
    public val draft: StateFlow<WorkspaceDirectoryDraft>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    public val canChangeEnvironment: Boolean

    /** Replaces and closes the previous browser without changing the caller's workspace. */
    public fun chooseEnvironment(environmentId: String): Unit

    /** A callback from a browser replaced by a later selection cannot submit the old location. */
    public suspend fun select(expectedPicker: DirectoryPickerViewModel, directory: String): Boolean
}

/** A filesystem daemon and, for ACP, the registered client profile used to launch there. */
public sealed interface WorkspaceTarget {
    public val environmentId: String

    public data class BuiltIn(override val environmentId: String) : WorkspaceTarget
    public data class AcpClient(public val clientConfigId: String, override val environmentId: String) : WorkspaceTarget
}

public data class WorkspaceTargetOption(
    public val target: WorkspaceTarget,
    public val label: String,
    public val online: Boolean,
)

public data class TargetDirectoryDraft(
    public val selectedTarget: WorkspaceTarget,
    public val picker: DirectoryPickerViewModel,
    public val submitting: Boolean = false,
    public val error: String? = null,
)

/** Owns the uncommitted target and browser together. Only validated Select commits the pair. */
public interface TargetDirectoryViewModel : WorkingDirectoryViewModel {
    public val targets: StateFlow<List<WorkspaceTargetOption>>
    public val draft: StateFlow<TargetDirectoryDraft>
    public fun chooseTarget(target: WorkspaceTarget)
    public suspend fun select(expected: TargetDirectoryDraft, directory: String): Boolean
}
