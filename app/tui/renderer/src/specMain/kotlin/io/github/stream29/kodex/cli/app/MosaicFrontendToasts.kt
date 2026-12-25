package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.ui.BoxScope
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToast

/** Non-modal overlay. Only the explicit dismiss control accepts pointer input. */
@Composable
public expect fun BoxScope.MosaicFrontendToasts(
    toasts: List<FrontendToast>, columns: Int, rows: Int, dismiss: (Long) -> Unit,
)
