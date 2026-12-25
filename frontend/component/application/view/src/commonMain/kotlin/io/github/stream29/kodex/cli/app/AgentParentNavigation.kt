package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.frontend.component.widgets.ui.readSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.role
import io.github.stream29.kodex.app.sessioncatalog.contract.displayTitleOrFallback
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.AgentPageActionTarget
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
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
    val role = readSummary(target.tab.agentId)?.role as? AgentTabRole.Subagent ?: return
    val name = readSummary(role.parentId).displayTitleOrFallback(role.parentId)
    val scope = rememberCoroutineScope()
    content("← $name") {
        scope.launch {
            try {
                if (target.isCurrent() && application.summaries.value[target.tab.agentId]?.role == role) application.returnToParent(target)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (target.isCurrent()) onFailure(failure)
            }
        }
    }
}
