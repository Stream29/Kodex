package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationNavigationState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationTabSelection
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModel
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Composable
public actual fun ApplicationPageContent(
    viewModel: ApplicationViewModel,
    navigation: ApplicationNavigationState,
    onOperationFailure: (Throwable) -> Unit,
    newSession: @Composable (NewSessionViewModel, onSubmit: (Long) -> Unit) -> Unit,
    agentTab: @Composable (AgentTabViewModel) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val report by rememberUpdatedState(onOperationFailure)
    when (navigation.selection) {
        ApplicationTabSelection.NewSession -> key(ApplicationChildKey(viewModel.newSession)) {
            newSession(viewModel.newSession) { revision ->
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try { viewModel.submitNewSession(revision) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Throwable) { report(failure) }
                }
            }
        }
        is ApplicationTabSelection.SelectedTab -> {
            val selected = requireNotNull(navigation.selectedTab)
            key(ApplicationChildKey(selected)) { agentTab(selected) }
        }
    }
}
