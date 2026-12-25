package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.AgentPageActionTarget
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel

/** Renders the direct parent of the exact mounted Agent page. */
@Composable
public expect fun AgentParentNavigation(
    application: ApplicationViewModel,
    target: AgentPageActionTarget,
    onFailure: (Throwable) -> Unit,
    content: @Composable (label: String, onReturn: () -> Unit) -> Unit,
)
