package io.github.stream29.kodex.app.workingdirectory

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryDependencies
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.TargetDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTargetOption
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.StateFlow

/** Transfers ownership of the supplied browser without initiating a cwd update. */
public expect fun createWorkingDirectoryViewModel(
    picker: DirectoryPickerViewModel,
    dependencies: WorkingDirectoryDependencies,
): WorkingDirectoryViewModel

public expect fun createWorkspaceDirectoryViewModel(
    initialEnvironmentId: String,
    initialDirectory: String,
    environments: StateFlow<List<EnvironmentDescriptor>>,
    canChangeEnvironment: Boolean,
    createPicker: (path: String, environmentId: String) -> DirectoryPickerViewModel,
    onSelect: suspend (environmentId: String, directory: String) -> Unit,
): WorkspaceDirectoryViewModel

public expect fun createTargetDirectoryViewModel(
    initialTarget: WorkspaceTarget,
    initialDirectory: String,
    targets: StateFlow<List<WorkspaceTargetOption>>,
    createPicker: (path: String, environmentId: String) -> DirectoryPickerViewModel,
    onSelect: suspend (target: WorkspaceTarget, directory: String) -> Unit,
): TargetDirectoryViewModel
