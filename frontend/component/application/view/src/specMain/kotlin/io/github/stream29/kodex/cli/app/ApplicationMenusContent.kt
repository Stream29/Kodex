package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationNavigationState

/**
 * Root menu command wiring over captured owners and boundaries, without retries.
 * Directly observes overlays for the current Tab/History opening, synchronously checks
 * opening reference identity and calls overlays.dismissMenu(current) for action admission
 * and invalidation dismissal; stale callbacks return false without clearing a replacement menu.
 * Ordinary failures use the existing application outlet; cancellation only ends the caller's wait.
 * After a successful edit, focus is requested after a frame only if that Agent is still selected
 * and no Application popup is open. The host must focus only its matching mounted editor.
 */
@Composable
public expect fun ApplicationMenusContent(
    viewModel: ApplicationViewModel,
    navigation: ApplicationNavigationState,
    selectedAgent: AgentViewModel?,
    overlays: ApplicationOverlayState,
    renderer: ApplicationMenuRenderer,
    focusEditedComposer: (AgentViewModel) -> Unit,
    onOperationFailure: (Throwable) -> Unit,
    onCopyText: ((text: String) -> Unit)? = null,
): Unit
