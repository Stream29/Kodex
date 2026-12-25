package io.github.stream29.kodex.app.workingdirectory

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.pathpicker.contract.RecentDirectoriesRegistry
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryDependencies
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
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
    recentDirectories: RecentDirectoriesRegistry? = null,
    onSelect: suspend (environmentId: String, directory: String) -> Unit,
): WorkspaceDirectoryViewModel
