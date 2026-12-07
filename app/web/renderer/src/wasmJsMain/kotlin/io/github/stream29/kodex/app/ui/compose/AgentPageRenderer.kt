package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.ui.UiEditorFocusHandle
import io.github.stream29.kodex.cli.agent.*
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.cli.history.AgentHistoryContent
import io.github.stream29.kodex.cli.settings.NewLineKey

@Composable
internal fun rememberComposeAgentPageRenderer(
    historyState: ComposeHistoryViewState,
    onOpenHistoryContextMenu: ((generation: Long, storageIndex: Int, item: HistoryItemViewModel, placement: ApplicationHistoryMenuPlacement) -> Unit)? = null,
    composerFocus: UiEditorFocusHandle? = null,
    onOpenStreamingHistoryContextMenu: ((generation: Long, item: HistoryStreamingItem.Output, placement: ApplicationHistoryMenuPlacement) -> Unit)? = null,
    workspaceSyncState: AgentWorkspaceSyncState = AgentWorkspaceSyncState.Synced,
    onRetryWorkspaceSync: () -> Unit = {},
): AgentPageRenderer {
    val status = rememberComposeAgentStatusRenderer(workspaceSyncState, onRetryWorkspaceSync)
    val separator = rememberComposeAgentHistorySeparatorRenderer()
    return remember(historyState, onOpenHistoryContextMenu, onOpenStreamingHistoryContextMenu, status, separator, composerFocus) {
        ComposeAgentPageRenderer(historyState, onOpenHistoryContextMenu, status, separator, composerFocus, onOpenStreamingHistoryContextMenu)
    }
}

private class ComposeAgentPageRenderer(
    private val historyState: ComposeHistoryViewState,
    private val onOpenHistoryContextMenu: ((Long, Int, HistoryItemViewModel, ApplicationHistoryMenuPlacement) -> Unit)?,
    override val status: AgentStatusRenderer,
    override val separator: AgentHistorySeparatorRenderer,
    private val composerFocus: UiEditorFocusHandle?,
    private val onOpenStreamingHistoryContextMenu: ((Long, HistoryStreamingItem.Output, ApplicationHistoryMenuPlacement) -> Unit)?,
) : AgentPageRenderer {
    @Composable
    override fun Frame(inputs: AgentPageMeasureInputs, content: @Composable (AgentPageRenderScope) -> Unit) {
        ComposeSessionPageLayout("Agent page") {
            content(ComposeAgentPageScope(inputs, historyState, onOpenHistoryContextMenu, composerFocus, onOpenStreamingHistoryContextMenu))
        }
    }
}

@Composable
internal fun ComposeSessionPageLayout(
    description: String,
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val viewport = constraints.maxHeight
        Layout(
            modifier = Modifier.widthIn(max = 1040.dp).fillMaxWidth().semantics { contentDescription = description }
                .verticalScroll(rememberScrollState()).padding(8.dp),
            content = { content() },
        ) { children, bounds ->
            val available = (viewport - 16.dp.roundToPx()).coerceAtLeast(0)
            val gap = 8.dp.roundToPx()
            val measured = arrayOfNulls<Placeable>(children.size)
            val history = children.indexOfFirst { it.layoutId == SessionHistoryRegion }
            val childBounds = Constraints(maxWidth = bounds.maxWidth)
            children.forEachIndexed { index, child ->
                if (index != history) measured[index] = child.measure(childBounds)
            }
            val fixedHeight = measured.sumOf { it?.height ?: 0 } + gap * (children.size - 1).coerceAtLeast(0)
            if (history >= 0) {
                // Keep the virtual history finite. Overflowing auxiliary content belongs
                // to the outer viewport, rather than measuring later controls at zero height.
                val minimumHistory = minOf(96.dp.roundToPx(), available / 3)
                val historyHeight = (available - fixedHeight).coerceAtLeast(minimumHistory)
                measured[history] = children[history].measure(childBounds.copy(
                    minHeight = historyHeight, maxHeight = historyHeight,
                ))
            }
            val contentHeight = measured.sumOf { it?.height ?: 0 } + gap * (children.size - 1).coerceAtLeast(0)
            layout(bounds.maxWidth, maxOf(available, contentHeight)) {
                var y = 0
                measured.forEach { child ->
                    child?.placeRelative(0, y)
                    y += (child?.height ?: 0) + gap
                }
            }
        }
    }
}

private class ComposeAgentPageScope(
    private val inputs: AgentPageMeasureInputs,
    private val historyState: ComposeHistoryViewState,
    private val onOpenHistoryContextMenu: ((Long, Int, HistoryItemViewModel, ApplicationHistoryMenuPlacement) -> Unit)?,
    private val composerFocus: UiEditorFocusHandle?,
    private val onOpenStreamingHistoryContextMenu: ((Long, HistoryStreamingItem.Output, ApplicationHistoryMenuPlacement) -> Unit)?,
) : AgentPageRenderScope {
    @Composable
    override fun History(viewModel: AgentHistoryViewModel, shellSessions: AgentShellSessionRegistry, canEdit: Boolean) {
        Box(Modifier.fillMaxWidth().layoutId(SessionHistoryRegion).semantics { contentDescription = SessionHistoryRegion }) {
            AgentHistoryContent(
                viewModel, rememberComposeHistoryListRenderer(historyState, onOpenHistoryContextMenu, canEdit, onOpenStreamingHistoryContextMenu),
                shellSessions,
            )
        }
    }

    @Composable
    override fun UserInput(viewModel: RequestUserInputViewModel, state: RequestUserInputState.Pending) {
        Box(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
            RequestUserInputContent(viewModel, state, rememberComposeUserInputRenderer())
        }
    }

    @Composable
    override fun PendingSteer() {
        Column(Modifier.fillMaxWidth()) {
            pendingSteerPreviewContent(inputs.pendingSteer, maximumRows = 6).forEach { line ->
                Text(line, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    @Composable
    override fun Composer(viewModel: ComposerViewModel, newLineKey: NewLineKey, autoFocus: Boolean) {
        ComposeComposerCard(
            variant = ComposerCardVariant.Docked,
            focusHandle = composerFocus,
            editor = {
                ComposerContent(viewModel, newLineKey, autoFocus = autoFocus)
            },
        )
    }
}

internal const val SessionHistoryRegion = "Agent page history"
