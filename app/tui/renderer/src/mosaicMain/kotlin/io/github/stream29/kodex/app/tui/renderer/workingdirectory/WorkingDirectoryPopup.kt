package io.github.stream29.kodex.app.tui.renderer.workingdirectory

import io.github.stream29.kodex.frontend.component.pathpicker.view.workingdirectory.WorkingDirectoryContent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.ui.BoxScope
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.app.tui.renderer.pathpicker.MosaicDirectoryPickerRenderer

@Composable
internal fun BoxScope.WorkingDirectoryPopup(
    viewModel: WorkingDirectoryViewModel,
    onDismissRequest: () -> Unit,
    onSelected: () -> Unit,
    baseOverlayCount: Int = 0,
) {
    WorkingDirectoryContent(
        viewModel,
        remember(this, baseOverlayCount) { MosaicDirectoryPickerRenderer(this, baseOverlayCount) },
        onDismissRequest,
        onSelected,
    )
}
