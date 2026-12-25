package io.github.stream29.kodex.frontend.component.pathpicker.view.workingdirectory

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerRenderer
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.env.protocol.formatEnvironmentDirectory

/** Label for a workspace trigger; the directory stays opaque, including any colons in it. */
public fun workspaceDirectoryButtonLabel(environmentName: String?, directory: String): String =
    if (directory.isBlank()) environmentName.orEmpty()
    else formatEnvironmentDirectory(environmentName?.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel, directory)

/** Owns this short-lived selection child; the nested Picker is borrowed and is not independently closed. */
@Composable
public expect fun WorkingDirectoryContent(
    viewModel: WorkingDirectoryViewModel,
    renderer: DirectoryPickerRenderer,
    onDismissRequest: () -> Unit,
    onSelected: () -> Unit = {},
): Unit
