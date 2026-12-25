package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationNavigationState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModel
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel

/**
 * Selects the exact child from one navigation snapshot and wires singleton submission.
 * Slots borrow children; switching/removing this renderer never closes them or stops backend work.
 * The caller supplies the Application's existing failure outlet; cancellation is not reported.
 */
@Composable
public expect fun ApplicationPageContent(
    viewModel: ApplicationViewModel,
    navigation: ApplicationNavigationState,
    onOperationFailure: (Throwable) -> Unit,
    newSession: @Composable (NewSessionViewModel, onSubmit: (Long) -> Unit) -> Unit,
    agentTab: @Composable (AgentTabViewModel) -> Unit,
)
