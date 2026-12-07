package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
public actual fun ApplicationPageContent(
    viewModel: ApplicationViewModel,
    navigation: ApplicationNavigationState,
    onOperationFailure: (Throwable) -> Unit,
    newSession: @Composable (NewSessionViewModel, onSubmit: (Long) -> Unit) -> Unit,
    agentTab: @Composable (AgentTabViewModel) -> Unit,
    acpTab: @Composable (AcpSessionTabViewModel) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val report by rememberUpdatedState(onOperationFailure)
    when (navigation.selection) {
        ApplicationTabSelection.NewSession -> key(ApplicationChildKey(viewModel.newSession)) {
            newSession(viewModel.newSession) { revision ->
                scope.launch {
                    try { viewModel.submitNewSession(revision) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Throwable) { report(failure) }
                }
            }
        }
        is ApplicationTabSelection.SelectedTab -> when (val selected = navigation.selectedApplicationTab) {
            is ApplicationTab.BuiltInAgent -> key(ApplicationChildKey(selected.tab)) { agentTab(selected.tab) }
            is ApplicationTab.AcpSession -> key(ApplicationChildKey(selected.tab)) { acpTab(selected.tab) }
            null -> Unit
        }
    }
}
