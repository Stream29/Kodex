@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.application.contract.SubagentSidebarRow
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarState
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.time.Clock

@Composable
internal fun SubagentsSidebarRenderer(
    viewModel: SubagentsSidebarViewModel?,
    reportFailure: (Throwable) -> Unit,
    onCollapse: () -> Unit,
) {
    if (viewModel == null) {
        SubagentsNotice("Subagents are unavailable.")
        return
    }
    DisposableEffect(viewModel) {
        viewModel.setVisible(true)
        onDispose { viewModel.setVisible(false) }
    }
    val state by viewModel.state.collectAsState()
    val scroll = rememberScrollState()
    val focus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val report by rememberUpdatedState(reportFailure)
    var focusAfterNavigation by remember { mutableStateOf(0) }
    LaunchedEffect(focusAfterNavigation) {
        if (focusAfterNavigation > 0) {
            scroll.scrollTo(0)
            withFrameNanos { }
            focus.requestFocus()
        }
    }
    fun open(from: SubagentsSidebarState.Ready, row: SubagentSidebarRow) {
        scope.launch {
            try {
                if (viewModel.activate(from, row.agentId)) focusAfterNavigation++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                report(failure)
            }
        }
    }
    Column(
        Modifier.fillMaxSize().testTag("subagents-list")
            .onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && it.key == Key.Escape) {
                    onCollapse()
                    true
                } else false
            }
            .focusRequester(focus).focusable()
            .verticalScroll(scroll).padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        when (val current = state) {
            SubagentsSidebarState.Closed, SubagentsSidebarState.Loading -> SubagentsNotice("Loading subagents…")
            SubagentsSidebarState.Draft -> SubagentsNotice("Open a session to see its subagents.")
            is SubagentsSidebarState.Failed -> {
                Text(current.message, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                CompactTextButton(viewModel::retry, Modifier.testTag("subagents-retry")) { Text("Retry") }
            }
            is SubagentsSidebarState.Ready -> {
                if (current.groups.isEmpty()) SubagentsNotice("No subagents yet")
                current.groups.forEach { group ->
                    TaskGroupHeading(group.kind.label, group.rows.size)
                    group.rows.forEach { row ->
                        key(row.agentId) {
                            Row {
                                Box(Modifier.weight(1f)) { SubagentRow(row) { open(current, row) } }
                                var menu by remember(current, row) { mutableStateOf(false) }
                                Box {
                                    CompactTextButton({ menu = true }) { Text("Actions") }
                                    DropdownMenu(menu, { menu = false }) {
                                        fun select(outcome: AgentCompletionOutcome?) {
                                            menu = false
                                            scope.launch {
                                                try {
                                                    viewModel.setCompletion(current, row.agentId, outcome)
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (failure: Exception) {
                                                    report(failure)
                                                }
                                            }
                                        }
                                        if (row.completionStatus == null) {
                                            DropdownMenuItem({ Text("Complete as successful") }, { select(AgentCompletionOutcome.Success) })
                                            DropdownMenuItem({ Text("Complete as failed") }, { select(AgentCompletionOutcome.Failure) })
                                        } else DropdownMenuItem({ Text("Reopen") }, { select(null) })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SubagentsNotice(message: String) {
    Text(message, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun SubagentRow(row: SubagentSidebarRow, open: () -> Unit) {
    ToolWindowTooltip(row.title) {
        CompactTextButton(
            open, Modifier.fillMaxWidth().testTag("subagents-agent-${row.agentId.value}"),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
        ) {
            Column(Modifier.fillMaxWidth().heightIn(min = 24.dp), verticalArrangement = Arrangement.Center) {
                val time = row.updatedAt?.let { sidebarRelativeTime(it, Clock.System.now()) }
                val trailing = row.completionLabel?.let { listOfNotNull(time, it).joinToString("  ") } ?: time
                SidebarSessionTitle(row.title, row.running, trailing)
                row.cwd?.let { TaskDirectoryContext(it) }
            }
        }
    }
}
