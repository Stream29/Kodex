package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.SubagentTabAncestry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Renders the direct parent of the exact mounted Agent page. */
@Composable
public actual fun AgentParentNavigation(
    application: ApplicationViewModel,
    target: AgentPageActionTarget,
    onFailure: (Throwable) -> Unit,
    content: @Composable (label: String, onReturn: () -> Unit) -> Unit,
) {
    val navigation = application.navigation.collectAsState().value
    val parentId = navigation.parentAgentIds[target.tab.agentId] ?: return
    val parentTab = navigation.builtInTabs.firstOrNull { it.agentId == parentId }
    val name = parentTab?.name?.collectAsState()?.value
        ?: (target.tab as? SubagentTabAncestry)?.parentName?.takeIf(String::isNotBlank)
        ?: "Agent #${parentId.value}"
    val scope = rememberCoroutineScope()
    content("← $name") {
        scope.launch {
            try {
                application.returnToParent(target)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (target.isCurrent()) onFailure(failure)
            }
        }
    }
}
