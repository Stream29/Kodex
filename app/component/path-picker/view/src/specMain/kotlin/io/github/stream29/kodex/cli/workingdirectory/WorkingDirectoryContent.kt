package io.github.stream29.kodex.cli.workingdirectory

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.cli.pathpicker.DirectoryPickerRenderer

/** Label for a workspace trigger; the directory stays opaque, including any colons in it. */
public fun workspaceDirectoryButtonLabel(environmentName: String?, directory: String): String =
    when {
        directory.isBlank() -> environmentName.orEmpty()
        environmentName.isNullOrBlank() -> directory
        else -> "$environmentName: $directory"
    }

/** Owns this short-lived selection child; the nested Picker is borrowed and is not independently closed. */
@Composable
public expect fun WorkingDirectoryContent(
    viewModel: WorkingDirectoryViewModel,
    renderer: DirectoryPickerRenderer,
    onDismissRequest: () -> Unit,
    onSelected: () -> Unit = {},
): Unit
