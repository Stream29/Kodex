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
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.ui.UiEditorFocusHandle
import io.github.stream29.kodex.cli.agent.*
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.cli.history.AgentHistoryContent
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Composable
internal fun rememberComposeAgentPageRenderer(
    historyState: ComposeHistoryViewState,
    onOpenHistoryContextMenu: ((generation: Long, storageIndex: Int, item: HistoryItemViewModel, placement: ApplicationHistoryMenuPlacement) -> Unit)? = null,
    composerFocus: UiEditorFocusHandle? = null,
    onOpenStreamingHistoryContextMenu: ((generation: Long, item: HistoryStreamingItem.Output, placement: ApplicationHistoryMenuPlacement) -> Unit)? = null,
    workspaceSyncState: AgentWorkspaceSyncState = AgentWorkspaceSyncState.Synced,
    onRetryWorkspaceSync: () -> Unit = {},
    sessionTitle: String? = null,
    onCancel: (() -> Unit)? = null,
    acpConfigOptions: List<AcpConfigOption> = emptyList(),
    executionUnavailable: ExecutionUnavailableReason? = null,
    runtimeConfiguration: RuntimeConfigurationState? = null,
): AgentPageRenderer {
    val currentSyncState = rememberUpdatedState(workspaceSyncState)
    val currentTitle = rememberUpdatedState(sessionTitle)
    val currentCancel = rememberUpdatedState(onCancel)
    val currentAcpOptions = rememberUpdatedState(acpConfigOptions)
    val currentUnavailable = rememberUpdatedState(executionUnavailable)
    val currentRuntimeConfiguration = rememberUpdatedState(runtimeConfiguration)
    val separator = rememberComposeAgentHistorySeparatorRenderer()
    return remember(historyState, onOpenHistoryContextMenu, onOpenStreamingHistoryContextMenu, separator, composerFocus) {
        ComposeAgentPageRenderer(
            historyState = historyState,
            onOpenHistoryContextMenu = onOpenHistoryContextMenu,
            status = PurifiedAgentPageStatusRenderer,
            separator = separator,
            composerFocus = composerFocus,
            onOpenStreamingHistoryContextMenu = onOpenStreamingHistoryContextMenu,
            workspaceSyncState = currentSyncState,
            sessionTitle = currentTitle,
            onCancel = currentCancel,
            acpConfigOptions = currentAcpOptions,
            executionUnavailable = currentUnavailable,
            runtimeConfiguration = currentRuntimeConfiguration,
        )
    }
}

private object PurifiedAgentPageStatusRenderer : AgentStatusRenderer {
    @Composable override fun Frame(regular: @Composable () -> Unit, settings: @Composable () -> Unit) = Unit
    @Composable override fun Text(value: String) = Unit
    @Composable override fun Action(label: String, enabled: Boolean, onClick: () -> Unit) = Unit
    @Composable override fun Configuration(viewModel: RuntimeConfigurationViewModel) = Unit
    @Composable override fun Environment(environment: AgentEnvironmentStatus) = Unit
    @Composable override fun EnvironmentSelector(
        selectedEnvironmentId: String,
        environments: List<EnvironmentDescriptor>,
        onSelectEnvironment: (String) -> Unit,
    ) = Unit
    @Composable override fun Directory(directory: String, onBrowse: () -> Unit) = Unit
    @Composable override fun Settings(onOpen: () -> Unit) = Unit
}

private class ComposeAgentPageRenderer(
    private val historyState: ComposeHistoryViewState,
    private val onOpenHistoryContextMenu: ((Long, Int, HistoryItemViewModel, ApplicationHistoryMenuPlacement) -> Unit)?,
    override val status: AgentStatusRenderer,
    override val separator: AgentHistorySeparatorRenderer,
    private val composerFocus: UiEditorFocusHandle?,
    private val onOpenStreamingHistoryContextMenu: ((Long, HistoryStreamingItem.Output, ApplicationHistoryMenuPlacement) -> Unit)?,
    private val workspaceSyncState: State<AgentWorkspaceSyncState>,
    private val sessionTitle: State<String?>,
    private val onCancel: State<(() -> Unit)?>,
    private val acpConfigOptions: State<List<AcpConfigOption>>,
    private val executionUnavailable: State<ExecutionUnavailableReason?>,
    private val runtimeConfiguration: State<RuntimeConfigurationState?>,
) : AgentPageRenderer {
    @Composable
    override fun Frame(inputs: AgentPageMeasureInputs, content: @Composable (AgentPageRenderScope) -> Unit) {
        ComposeSessionPageLayout(
            description = "Agent page",
            header = {
                ComposeBuiltInSessionHeader(
                    sessionTitle = sessionTitle.value,
                    inputs = inputs,
                    workspaceSyncState = workspaceSyncState.value,
                    acpConfigOptions = acpConfigOptions.value,
                    executionUnavailable = executionUnavailable.value,
                    runtimeConfiguration = runtimeConfiguration.value,
                )
            },
        ) {
            content(
                ComposeAgentPageScope(
                    inputs = inputs,
                    historyState = historyState,
                    onOpenHistoryContextMenu = onOpenHistoryContextMenu,
                    composerFocus = composerFocus,
                    onOpenStreamingHistoryContextMenu = onOpenStreamingHistoryContextMenu,
                    onCancel = onCancel.value,
                ),
            )
        }
    }
}

@Composable
internal fun ComposeSessionPageLayout(
    description: String,
    header: (@Composable () -> Unit)? = null,
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        header?.invoke()
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            val viewport = constraints.maxHeight
            Layout(
                modifier = Modifier.widthIn(max = 1040.dp).fillMaxWidth().semantics { contentDescription = description }
                    .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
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
}

private class ComposeAgentPageScope(
    private val inputs: AgentPageMeasureInputs,
    private val historyState: ComposeHistoryViewState,
    private val onOpenHistoryContextMenu: ((Long, Int, HistoryItemViewModel, ApplicationHistoryMenuPlacement) -> Unit)?,
    private val composerFocus: UiEditorFocusHandle?,
    private val onOpenStreamingHistoryContextMenu: ((Long, HistoryStreamingItem.Output, ApplicationHistoryMenuPlacement) -> Unit)?,
    private val onCancel: (() -> Unit)?,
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
        val composerState by viewModel.state.collectAsState()
        val scope = rememberCoroutineScope()
        val coreReady = inputs.coreSync == AgentCoreSyncState.Ready
        ComposeComposerCard(
            variant = ComposerCardVariant.Docked,
            focusHandle = composerFocus,
            editor = {
                Column {
                    ComposerContent(viewModel, newLineKey, autoFocus = autoFocus)
                    if (inputs.providerSelectionRequired) {
                        Text(io.github.stream29.kodex.app.session.contract.SelectProviderToSend, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            trailingAction = if (coreReady) {
                {
                    if (AgentRuntimeControl.Stop in inputs.runtimeControls) {
                        ComposerPrimaryActionButton(
                            label = "Stop",
                            enabled = true,
                            stopStyle = true,
                            onClick = { onCancel?.invoke() },
                        )
                    } else {
                        val canSend = !inputs.providerSelectionRequired && composerState.submitEnabled &&
                            composerState.text.isNotEmpty() &&
                            composerState.submission !is ComposerSubmissionState.Submitting
                        ComposerPrimaryActionButton(
                            label = "Send",
                            enabled = canSend,
                            stopStyle = false,
                            onClick = {
                                val current = viewModel.state.value
                                if (current.submitEnabled && current.text.isNotEmpty()) {
                                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                        viewModel.submit(current.revision)
                                    }
                                }
                            },
                        )
                    }
                }
            } else null,
        )
    }
}

internal const val SessionHistoryRegion = "Agent page history"
