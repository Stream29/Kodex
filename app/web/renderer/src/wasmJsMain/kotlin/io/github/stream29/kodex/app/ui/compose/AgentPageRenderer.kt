package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.frontend.component.agent.contract.*
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.*
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.frontend.component.widgets.ui.UiEditorFocusHandle
import io.github.stream29.kodex.frontend.component.widgets.ui.isUiEditorObscured
import io.github.stream29.kodex.frontend.component.widgets.ui.rememberUiEditorFocusHandle
import io.github.stream29.kodex.frontend.component.agent.view.agent.*
import io.github.stream29.kodex.frontend.component.composer.view.agent.*
import io.github.stream29.kodex.frontend.component.composer.viewmodel.agent.*
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.agent.*
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.agent.*
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.frontend.component.history.view.AgentHistoryContent
import io.github.stream29.kodex.cli.settings.NewLineKey
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Composable
internal fun rememberComposeAgentPageRenderer(
    historyState: ComposeHistoryViewState,
    onOpenHistoryContextMenu: ((generation: Long, storageIndex: Long, item: HistoryItemViewModel, placement: ApplicationHistoryMenuPlacement) -> Unit)? = null,
    composerFocus: UiEditorFocusHandle? = null,
    onOpenStreamingHistoryContextMenu: ((generation: Long, item: HistoryStreamingItem.Output, placement: ApplicationHistoryMenuPlacement) -> Unit)? = null,
    sessionTitle: String? = null,
    onCancel: (() -> Unit)? = null,
    executionUnavailable: ExecutionUnavailableReason? = null,
    runtimeConfiguration: RuntimeConfigurationState? = null,
    agent: AgentViewModel? = null,
    sessionConfigExpanded: Boolean = false,
): AgentPageRenderer {
    val currentTitle = rememberUpdatedState(sessionTitle)
    val currentCancel = rememberUpdatedState(onCancel)
    val currentUnavailable = rememberUpdatedState(executionUnavailable)
    val currentRuntimeConfiguration = rememberUpdatedState(runtimeConfiguration)
    val currentConfigExpanded = rememberUpdatedState(sessionConfigExpanded)
    val separator = rememberComposeAgentHistorySeparatorRenderer(historyState)
    return remember(historyState, onOpenHistoryContextMenu, onOpenStreamingHistoryContextMenu, separator, composerFocus, agent) {
        ComposeAgentPageRenderer(
            historyState = historyState,
            onOpenHistoryContextMenu = onOpenHistoryContextMenu,
            separator = separator,
            composerFocus = composerFocus,
            onOpenStreamingHistoryContextMenu = onOpenStreamingHistoryContextMenu,
            sessionTitle = currentTitle,
            onCancel = currentCancel,
            executionUnavailable = currentUnavailable,
            runtimeConfiguration = currentRuntimeConfiguration,
            agent = agent,
            sessionConfigExpanded = currentConfigExpanded,
        )
    }
}

private class ComposeAgentPageRenderer(
    private val historyState: ComposeHistoryViewState,
    private val onOpenHistoryContextMenu: ((Long, Long, HistoryItemViewModel, ApplicationHistoryMenuPlacement) -> Unit)?,
    override val separator: AgentHistorySeparatorRenderer,
    private val composerFocus: UiEditorFocusHandle?,
    private val onOpenStreamingHistoryContextMenu: ((Long, HistoryStreamingItem.Output, ApplicationHistoryMenuPlacement) -> Unit)?,
    private val sessionTitle: State<String?>,
    private val onCancel: State<(() -> Unit)?>,
    private val executionUnavailable: State<ExecutionUnavailableReason?>,
    private val runtimeConfiguration: State<RuntimeConfigurationState?>,
    private val agent: AgentViewModel?,
    private val sessionConfigExpanded: State<Boolean>,
) : AgentPageRenderer {
    @Composable
    override fun Frame(inputs: AgentPageMeasureInputs, content: @Composable (AgentPageRenderScope) -> Unit) {
        val handle = composerFocus ?: rememberUiEditorFocusHandle()
        val scene = LocalSceneFocusScope.current
        val obscured by rememberUpdatedState(isUiEditorObscured())
        val ready by rememberUpdatedState(inputs.coreSync == AgentCoreSyncState.Ready)
        val asks = remember { WebAskFocusOwner() }
        SideEffect { asks.update(obscured, ready) }
        LaunchedEffect(asks.mountedAsk) {
            val departed = asks.lastDepartedAsk ?: return@LaunchedEffect
            withFrameNanos { }
            if (asks.consume(departed)) {
                val composer = agent?.composer?.state?.value ?: inputs.composer
                if (ready && !obscured && (agent == null || agent.coreSync.value == AgentCoreSyncState.Ready) &&
                    composer.lifecycle == ComposerLifecycle.Open && composer.submission !is ComposerSubmissionState.Submitting &&
                    departed.canReturn() && scene?.host?.browser?.allowsRecovery != false
                ) handle.requestFocus()
            }
        }
        ComposeSessionPageLayout(
            description = "Agent page",
            header = {
                ComposeBuiltInSessionHeader(
                    sessionTitle = sessionTitle.value,
                    inputs = inputs,
                    executionUnavailable = executionUnavailable.value,
                    runtimeConfiguration = runtimeConfiguration.value,
                    agent = agent,
                    sessionConfigExpanded = sessionConfigExpanded.value,
                )
            },
        ) {
            content(
                ComposeAgentPageScope(
                    inputs = inputs,
                    agent = agent,
                    onCancel = onCancel.value,
                    historyState = historyState,
                    onOpenHistoryContextMenu = onOpenHistoryContextMenu,
                    composerFocus = handle,
                    mount = asks::mount,
                    unmount = asks::unmount,
                    onOpenStreamingHistoryContextMenu = onOpenStreamingHistoryContextMenu,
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

internal class WebAskFocusOwner {
    var mountedAsk by mutableStateOf<WebAskFocus?>(null)
        private set
    var lastDepartedAsk: WebAskFocus? = null
        private set

    fun mount(ask: WebAskFocus) {
        mountedAsk = ask
        lastDepartedAsk = null
    }

    fun unmount(ask: WebAskFocus) {
        if (mountedAsk !== ask) return
        lastDepartedAsk = ask.takeIf { it.depart() }
        mountedAsk = null
    }

    fun update(obscured: Boolean, ready: Boolean) {
        if (obscured) mountedAsk?.revoke()
        if (obscured || !ready) lastDepartedAsk = null
    }

    fun consume(departed: WebAskFocus): Boolean {
        if (mountedAsk != null || lastDepartedAsk !== departed) return false
        lastDepartedAsk = null
        return true
    }
}

internal class WebAskFocus(
    private val scene: SceneFocusScope?,
    private val live: () -> RequestUserInputState,
) {
    private val generation get() = scene?.generation ?: 0L
    private val revocation get() = scene?.host?.revocationGeneration ?: 0L
    private var editableRevocation: Long? = null
    private var armedGeneration: Long? = null
    private var armedRevocation: Long? = null
    private var formHasFocus = false
    private var frozen = false

    fun revoke() {
        editableRevocation = null
        armedGeneration = null
        armedRevocation = null
    }

    fun focusChanged(focused: Boolean) {
        formHasFocus = focused
        val current = live() as? RequestUserInputState.Pending ?: return
        if (!current.canEdit) return
        editableRevocation = if (focused) revocation else null
    }

    fun update(editable: Boolean) {
        if (editable == !frozen) return
        if (editable) {
            revoke()
            if (formHasFocus) editableRevocation = revocation
        } else if (editableRevocation == revocation) arm()
        frozen = !editable
    }

    private fun arm() {
        armedGeneration = generation
        armedRevocation = revocation
        frozen = true
    }

    fun submit(click: () -> Unit) {
        if ((live() as? RequestUserInputState.Pending)?.canSubmit != true) return
        if (scene == null || scene.isTop && scene.enabled && scene.host.browser?.hostAllowsProjection != false) arm()
        click()
        if ((live() as? RequestUserInputState.Pending)?.canEdit == true) update(true)
    }

    fun depart(): Boolean {
        if (live() !== RequestUserInputState.Idle) return false
        if (!frozen && editableRevocation == revocation) arm()
        return armedGeneration != null
    }

    fun canReturn(): Boolean {
        val armed = armedGeneration ?: return false
        val unchanged = generation == armed || scene != null &&
            scene.autoRecoveryFromGeneration == armed && scene.autoRecoveryToGeneration == generation
        return unchanged && armedRevocation == revocation && live() === RequestUserInputState.Idle &&
            (scene == null || scene.isTop && scene.enabled)
    }
}

private class ComposeAgentPageScope(
    private val inputs: AgentPageMeasureInputs,
    private val agent: AgentViewModel?,
    private val onCancel: (() -> Unit)?,
    private val historyState: ComposeHistoryViewState,
    private val onOpenHistoryContextMenu: ((Long, Long, HistoryItemViewModel, ApplicationHistoryMenuPlacement) -> Unit)?,
    private val composerFocus: UiEditorFocusHandle?,
    private val mount: (WebAskFocus) -> Unit,
    private val unmount: (WebAskFocus) -> Unit,
    private val onOpenStreamingHistoryContextMenu: ((Long, HistoryStreamingItem.Output, ApplicationHistoryMenuPlacement) -> Unit)?,
) : AgentPageRenderScope {
    @Composable
    override fun History(viewModel: AgentHistoryViewModel, canEdit: Boolean) {
        Box(Modifier.fillMaxWidth().layoutId(SessionHistoryRegion).semantics { contentDescription = SessionHistoryRegion }) {
            AgentHistoryContent(
                viewModel, rememberComposeHistoryListRenderer(historyState, onOpenHistoryContextMenu, canEdit, onOpenStreamingHistoryContextMenu),
            )
        }
    }

    @Composable
    override fun UserInput(viewModel: RequestUserInputViewModel, state: RequestUserInputState.Pending) {
        val scene = LocalSceneFocusScope.current
        val ask = remember(viewModel, state.askId, state.expectedEpoch, state.instanceId, scene) {
            WebAskFocus(scene) { viewModel.state.value }
        }
        DisposableEffect(ask) {
            mount(ask)
            onDispose { unmount(ask) }
        }
        SideEffect { ask.update(state.canEdit) }
        Box(Modifier.fillMaxWidth().heightIn(max = 280.dp).onFocusChanged { ask.focusChanged(it.hasFocus) }.focusGroup()) {
            RequestUserInputContent(viewModel, state, rememberComposeUserInputRenderer(ask))
        }
    }

    @Composable
    override fun PendingSteer() {
        val lines = remember(inputs.pendingSteer) {
            pendingSteerPreviewContent(inputs.pendingSteer, maximumRows = 6)
        }
        if (lines.isEmpty()) return
        val colors = MaterialTheme.colorScheme
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            color = colors.surfaceContainerLow,
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.6f)),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    lines.first(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurfaceVariant,
                )
                lines.drop(1).forEach { line ->
                    Text(
                        line,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurface,
                    )
                }
            }
        }
    }

    @Composable
    override fun Composer(viewModel: ComposerViewModel, newLineKey: NewLineKey, autoFocus: Boolean) {
        val composerState by viewModel.state.collectAsState()
        val scope = rememberCoroutineScope()
        val action = composerPrimaryAction(
            inputs.turnState,
            composerState,
            inputs.coreSync,
            inputs.providerSelectionRequired,
            canStopParked = inputs.canStopParked,
        )
        ComposeComposerCard(
            variant = ComposerCardVariant.Docked,
            focusHandle = composerFocus,
            editor = {
                Column {
                    ComposerContent(viewModel, newLineKey, autoFocus = autoFocus)
                    if (inputs.providerSelectionRequired) {
                        Text(io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SelectProviderToSend, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            trailingAction = {
                val stopping = action is ComposerPrimaryAction.Stop
                ComposerPrimaryActionButton(
                    label = if (stopping) "Stop" else "Send",
                    enabled = when (action) {
                        is ComposerPrimaryAction.Stop -> action.enabled
                        is ComposerPrimaryAction.Send -> action.enabled
                    },
                    stopStyle = stopping,
                    onClick = {
                        val currentDraft = viewModel.state.value
                        val liveTurn = agent?.turnState?.value ?: inputs.turnState
                        val liveCanStopParked = if (agent != null) {
                            canStopParkedAwait(
                                turnState = liveTurn,
                                state = agent.state.value.value,
                                pendingSnapshotIndex = agent.pendingSnapshotIndex.value,
                                hasPendingAsk = agent.requestUserInput.state.value is RequestUserInputState.Pending,
                            )
                        } else {
                            inputs.canStopParked
                        }
                        val liveAction = composerPrimaryAction(
                            liveTurn,
                            currentDraft,
                            agent?.coreSync?.value ?: inputs.coreSync,
                            if (agent != null) agent.pendingWorkspace.value != null else inputs.providerSelectionRequired,
                            canStopParked = liveCanStopParked,
                        )
                        when {
                            stopping && liveAction is ComposerPrimaryAction.Stop && liveAction.enabled ->
                                agent?.cancel() ?: onCancel?.invoke()
                            !stopping && liveAction is ComposerPrimaryAction.Send && liveAction.enabled ->
                                scope.launch(start = CoroutineStart.UNDISPATCHED) { viewModel.submit(currentDraft.revision) }
                            else -> Unit
                        }
                    },
                )
            },
        )
    }
}

internal const val SessionHistoryRegion = "Agent page history"
