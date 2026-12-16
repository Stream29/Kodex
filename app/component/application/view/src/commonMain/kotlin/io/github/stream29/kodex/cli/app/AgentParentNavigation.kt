package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabRole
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
    val role = target.tab.role.collectAsState().value as? AgentTabRole.Subagent ?: return
    val parentId = role.parentId
    val parentTab = navigation.builtInTabs.firstOrNull { it.agentId == parentId }
    val name = target.tab.parentNameFlow.collectAsState().value?.takeIf(String::isNotBlank)
        ?: parentTab?.name?.collectAsState()?.value?.takeIf(String::isNotBlank)
        ?: "Agent #${parentId.value}"
    val scope = rememberCoroutineScope()
    content("← $name") {
        scope.launch {
            try {
                if (target.isCurrent() && target.tab.role.value == role) application.returnToParent(target)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (target.isCurrent()) onFailure(failure)
            }
        }
    }
}
