package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToast

/** Workspace-local, non-modal notices. The caller owns placement and lifetime. */
@Composable
public expect fun FrontendToastOverlay(toasts: List<FrontendToast>, dismiss: (Long) -> Unit, modifier: Modifier)
