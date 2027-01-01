package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.ContextHoverBody
import io.github.stream29.kodex.agentstorage.contract.ContextHoverFound
import io.github.stream29.kodex.agentstorage.contract.ContextHoverTarget
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.ContextTextBody
import io.github.stream29.kodex.agentstorage.contract.ContextToolCallFormat
import io.github.stream29.kodex.frontend.component.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionAxisState
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionAxisStatusCode
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionCurrentSourcesSnapshot
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionCurrentSourcesState
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionDirectory
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionHoverResult
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionSourceCoverage
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionSourceIssue
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionSourceItem
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionSourceKind
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionSourceMeasure
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionViewModel
import io.github.stream29.kodex.frontend.component.widgets.components.formatPopupTimestamp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

public actual val LocalContextInspectionPanelHost: ProvidableCompositionLocal<ContextInspectionPanelHost?> =
    compositionLocalOf { null }

public actual val LocalContextInspectionHostEnvironment: ProvidableCompositionLocal<ContextInspectionHostEnvironment> =
    compositionLocalOf { ContextInspectionHostEnvironment() }

@Composable
public actual fun rememberContextInspectionPanelHost(): ContextInspectionPanelHost {
    val scope = rememberCoroutineScope()
    val host = remember(scope) { ContextInspectionPanelHostImpl(scope) }
    DisposableEffect(host) {
        onDispose { host.close() }
    }
    return host
}

/**
 * Host-level controller container mounted above Web's docked and drawer branches so reparenting
 * between branches keeps the exact same controller and `openPanel()` session alive (§1).
 */
internal class ContextInspectionPanelHostImpl(
    private val scope: CoroutineScope,
) : ContextInspectionPanelHost {
    private class HostedSession(
        val agent: AgentViewModel,
        val viewModel: ContextInspectionViewModel,
        val controller: ContextInspectionPanelController,
        val mountTokens: MutableSet<Any> = mutableSetOf(),
        var pendingCloseJob: Job? = null,
    )

    private var activeSession: HostedSession? = null

    internal fun acquireController(
        agent: AgentViewModel,
        viewModel: ContextInspectionViewModel,
    ): ContextInspectionPanelController {
        val current = activeSession
        if (current != null && current.agent === agent && current.viewModel === viewModel) {
            current.pendingCloseJob?.cancel()
            current.pendingCloseJob = null
            return current.controller
        }
        closeActiveSessionImmediately(overlays = null)
        val controller = ContextInspectionPanelController()
        activeSession = HostedSession(
            agent = agent,
            viewModel = viewModel,
            controller = controller,
        )
        return controller
    }

    internal fun attachMount(
        agent: AgentViewModel,
        viewModel: ContextInspectionViewModel,
        mountToken: Any,
    ): ContextInspectionPanelController {
        val controller = acquireController(agent, viewModel)
        val session = activeSession
        if (session != null && session.controller === controller) {
            session.pendingCloseJob?.cancel()
            session.pendingCloseJob = null
            session.mountTokens.add(mountToken)
            controller.isMounted = true
        }
        return controller
    }

    internal fun detachMount(
        controller: ContextInspectionPanelController,
        mountToken: Any,
        overlays: ApplicationOverlayState?,
        closeImmediately: Boolean,
    ) {
        val session = activeSession ?: return
        if (session.controller !== controller) return
        session.mountTokens.remove(mountToken)
        if (session.mountTokens.isNotEmpty()) return

        if (closeImmediately) {
            closeActiveSessionImmediately(overlays)
            return
        }
        // Defer teardown to the next dispatch tick so a same-frame docked <-> drawer reparenting
        // reattaches the new mountToken before closePanel() runs (§1).
        session.pendingCloseJob?.cancel()
        session.pendingCloseJob = scope.launch {
            val live = activeSession
            if (live === session && live.mountTokens.isEmpty()) {
                closeActiveSessionImmediately(overlays)
            }
        }
    }

    internal fun closeActiveSessionImmediately(overlays: ApplicationOverlayState?) {
        val session = activeSession ?: return
        activeSession = null
        session.pendingCloseJob?.cancel()
        session.pendingCloseJob = null
        session.mountTokens.clear()
        session.controller.teardownAndClose(overlays, session.viewModel)
    }

    override fun close() {
        closeActiveSessionImmediately(overlays = null)
    }
}

@Composable
public actual fun ContextInspectionSidebarContent(
    side: SessionSidebarSide,
    selectedAgent: AgentViewModel?,
    renderer: ContextInspectionRenderer,
    overlays: ApplicationOverlayState?,
) {
    ContextInspectionSidebarContentImpl(
        side = side,
        selectedAgent = selectedAgent,
        renderer = renderer,
        overlays = overlays,
        isPopupOpen = false,
    )
}

@Composable
internal fun ContextInspectionSidebarContentImpl(
    side: SessionSidebarSide,
    selectedAgent: AgentViewModel?,
    renderer: ContextInspectionRenderer,
    overlays: ApplicationOverlayState?,
    isPopupOpen: Boolean,
) {
    val hostEnv = LocalContextInspectionHostEnvironment.current
    val panelHost = LocalContextInspectionPanelHost.current as? ContextInspectionPanelHostImpl

    if (!hostEnv.canShowContent) {
        DismissContextAxisHoverForSide(overlays, side)
        DisposableEffect(panelHost) {
            panelHost?.closeActiveSessionImmediately(overlays)
            onDispose {}
        }
        return
    }

    if (selectedAgent == null) {
        panelHost?.closeActiveSessionImmediately(overlays)
        ContextInspectionStaticStatusContent(
            side = side,
            status = ContextInspectionPanelStatus.NoAgentSelected,
            renderer = renderer,
            overlays = overlays,
            onRetry = null,
            retryableOverride = false,
        )
        return
    }

    val viewModel = selectedAgent.contextInspection
    key(ApplicationChildKey(selectedAgent), ApplicationChildKey(viewModel)) {
        val controller = remember(panelHost, ApplicationChildKey(selectedAgent), ApplicationChildKey(viewModel)) {
            panelHost?.acquireController(selectedAgent, viewModel) ?: ContextInspectionPanelController()
        }
        val mountToken = remember { Any() }
        val latestOverlays by rememberUpdatedState(overlays)
        val latestRenderer by rememberUpdatedState(renderer)
        val latestSide by rememberUpdatedState(side)
        val latestHostEnv by rememberUpdatedState(hostEnv)

        val lifecycle = selectedAgent.lifecycle.collectAsState().value
        val liveHead = selectedAgent.head.collectAsState().value
        val inspectionState = viewModel.state.collectAsState().value
        val isAgentOpen = lifecycle == AgentLifecycleState.Open

        val isOccluded = hostEnv.isOccluded || overlays?.menu != null || isPopupOpen
        val isWindowFocused = hostEnv.isWindowFocused

        DisposableEffect(panelHost, controller, mountToken) {
            if (panelHost != null) {
                panelHost.attachMount(selectedAgent, viewModel, mountToken)
            } else {
                controller.isMounted = true
            }
            onDispose {
                if (panelHost != null) {
                    panelHost.detachMount(
                        controller = controller,
                        mountToken = mountToken,
                        overlays = latestOverlays,
                        closeImmediately = !latestHostEnv.canShowContent || selectedAgent.lifecycle.value != AgentLifecycleState.Open,
                    )
                } else {
                    controller.teardownAndClose(latestOverlays, viewModel)
                }
            }
        }

        // Open gate (§1): open only when agent is Open and not initially occluded; close immediately if agent leaves Open.
        LaunchedEffect(controller, isAgentOpen, isOccluded) {
            if (!isAgentOpen) {
                controller.closePanelKeepMount(latestOverlays, viewModel)
            } else if (!controller.hasOpenedPanel && !isOccluded) {
                controller.openPanelIfNeeded(viewModel)
            }
        }

        val currentOverlayHover = overlays?.hover
        // Occlusion & window-focus handling (§1): clear gestures and hover without counting as active overview resume.
        LaunchedEffect(controller, isOccluded, isWindowFocused) {
            controller.updateOcclusionAndFocus(
                isOccluded = isOccluded,
                isWindowFocused = isWindowFocused,
                overlays = latestOverlays,
                viewModel = viewModel,
                currentOverlayHover = latestOverlays?.hover,
                currentSourcesState = viewModel.state.value.currentSources,
                hasPendingUpdate = viewModel.state.value.hasPendingUpdate,
            )
        }

        val observedRevertClock = (inspectionState.latestHead ?: liveHead).revertClock
        val rawAxis = inspectionState.axis
        val panelStatus: ContextInspectionPanelStatus? = if (!isAgentOpen) {
            ContextInspectionPanelStatus.AgentUnavailable
        } else {
            when (rawAxis) {
                ContextInspectionAxisState.Idle ->
                    if (controller.hasOpenedPanel) ContextInspectionPanelStatus.Loading else null
                is ContextInspectionAxisState.NoCommittedHistory -> ContextInspectionPanelStatus.NoCommittedHistory
                is ContextInspectionAxisState.Loading ->
                    // Preserving graph updates must never insert a Loading status row (§2).
                    if (rawAxis.retainedDirectory == null) ContextInspectionPanelStatus.Loading else null
                is ContextInspectionAxisState.Ready -> null
                is ContextInspectionAxisState.TooManyItems -> ContextInspectionPanelStatus.TooManyItems(rawAxis.limit)
                is ContextInspectionAxisState.Failed -> rawAxis.code.toPanelStatus()
                is ContextInspectionAxisState.Cleared -> rawAxis.code.toPanelStatus()
            }
        }
        val statusRetryableOverride: Boolean? = when {
            !isAgentOpen -> false
            rawAxis is ContextInspectionAxisState.Failed -> rawAxis.retryable
            else -> null
        }
        val statusPresentation = panelStatus?.let { status ->
            contextInspectionStatusPresentation(status, retryableOverride = statusRetryableOverride)
        }

        val effectiveDirectory = if (isAgentOpen && statusPresentation?.clearsAxisState != true) {
            inspectionState.activeDirectory?.takeIf { dir ->
                observedRevertClock == dir.head.revertClock
            }
        } else {
            null
        }

        val matchedSourcesSnapshot = effectiveDirectory?.let { dir ->
            inspectionState.mergeableCurrentSources?.takeIf { src ->
                src.agentId == dir.agentId &&
                    src.revertClock == dir.head.revertClock &&
                    src.settingsPosition == dir.savedPrefix.settingsPosition &&
                    src.runner == dir.savedPrefix.runner &&
                    src.meterId == dir.meterId &&
                    src.coverage != ContextInspectionSourceCoverage.Unavailable
            }
        }
        val matchedSourcesReadAtLabel = remember(matchedSourcesSnapshot?.readAt) {
            matchedSourcesSnapshot?.readAt?.let(::formatReadAtLabelOrNull)
        }

        val templateWeights = remember(effectiveDirectory?.savedPrefix?.runner, effectiveDirectory?.meterId) {
            effectiveDirectory?.let { dir ->
                contextLocalTemplateWeights(dir.savedPrefix.runner, dir.meterId)?.let { weights ->
                    ContextAxisTemplateWeights(
                        cliEstimatedTokens = weights.cliEstimatedTokens,
                        runtimeEstimatedTokens = weights.runtimeEstimatedTokens,
                        clientVersion = ContextInspectionClientVersion,
                    )
                }
            }
        }

        // Incremental graph build, reuse, same-graph viewport anchoring, and surviving hover remapping (§3, §3.1).
        val reconcileResult = controller.reconcileCommittedGraph(
            directory = effectiveDirectory,
            templateWeights = templateWeights,
            matchedSourcesSnapshot = matchedSourcesSnapshot,
            matchedSourcesReadAtLabel = matchedSourcesReadAtLabel,
            prefixRevision = inspectionState.prefixRevision,
            currentOverlayHover = currentOverlayHover,
        )
        val effectiveSnapshot = reconcileResult.snapshot
        if (reconcileResult.dismissOwnedHover) {
            SideEffect {
                controller.dismissOwnedHover(latestOverlays, viewModel, userInitiated = false)
            }
        }

        val viewport = controller.viewportFor(effectiveSnapshot)
        val gestureSilenceEpoch = controller.gestureSilenceEpoch

        LaunchedEffect(controller, gestureSilenceEpoch) {
            if (gestureSilenceEpoch > 0L) {
                delay(ContextInspectionUiSpec.WebScrollEdgeSilenceMillis.milliseconds)
                controller.endGestureSilence(gestureSilenceEpoch)
            }
        }

        LaunchedEffect(
            currentOverlayHover,
            effectiveSnapshot,
            viewport,
            isOccluded,
            inspectionState.hasPendingUpdate,
            inspectionState.currentSources,
        ) {
            controller.syncWithOverlayHover(
                currentOverlayHover = currentOverlayHover,
                viewModel = viewModel,
                currentSourcesState = inspectionState.currentSources,
                hasPendingUpdate = inspectionState.hasPendingUpdate,
            )
        }

        val effectiveSupportsHover = overlays != null && renderer.supportsHover
        LaunchedEffect(effectiveSupportsHover) {
            if (!effectiveSupportsHover) {
                controller.dismissOwnedHover(latestOverlays, viewModel, userInitiated = false)
            }
        }

        val workspaceSourcesStatus = inspectionState.currentSources.toWorkspaceSourcesStatus()
        val legend = buildContextInspectionLegendState(
            snapshot = effectiveSnapshot,
            supportsHover = effectiveSupportsHover,
            currentSourcesStatus = workspaceSourcesStatus,
            isReadingPaused = inspectionState.isReadingPaused,
            hasPendingUpdate = inspectionState.hasPendingUpdate,
        )

        val activeHoveredEntryIndex = controller.visibleHoveredEntryIndex(currentOverlayHover)
        val panelViewState = ContextInspectionPanelViewState(
            legend = legend,
            status = statusPresentation,
            snapshot = effectiveSnapshot,
            viewport = viewport,
            activeHoveredEntryIndex = activeHoveredEntryIndex,
            supportsHover = effectiveSupportsHover,
            isInteractionBlocked = isOccluded,
        )

        val latestDirectory by rememberUpdatedState(effectiveDirectory)
        val latestSnapshot by rememberUpdatedState(effectiveSnapshot)
        val latestPrefixRevision by rememberUpdatedState(inspectionState.prefixRevision)
        val latestCurrentSourcesRevision by rememberUpdatedState(matchedSourcesSnapshot?.revision)
        val latestReadAtLabel by rememberUpdatedState(matchedSourcesReadAtLabel)
        val latestSourcesState by rememberUpdatedState(inspectionState.currentSources)
        val latestHasPendingUpdate by rememberUpdatedState(inspectionState.hasPendingUpdate)
        val latestOccluded by rememberUpdatedState(isOccluded)
        val latestWindowFocused by rememberUpdatedState(isWindowFocused)

        val canRetryAxis = isAgentOpen && !isOccluded &&
            (statusPresentation?.canRetry == true || inspectionState.canRetryAxis)
        val canRetryCurrentSources = isAgentOpen && !isOccluded &&
            inspectionState.canRetryCurrentSources

        val actions = remember(
            controller,
            selectedAgent,
            viewModel,
            canRetryAxis,
            canRetryCurrentSources,
        ) {
            ContextInspectionPanelActions(
                onViewportChanged = { nextViewport ->
                    if (latestOccluded) return@ContextInspectionPanelActions
                    val snapshot = latestSnapshot
                    val current = controller.viewportFor(snapshot)
                    if (snapshot != null && nextViewport.totalMass == snapshot.totalMeasuredTokens && nextViewport != current) {
                        controller.dismissOwnedHover(latestOverlays, viewModel, userInitiated = false)
                        controller.setViewport(
                            snapshot = snapshot,
                            nextViewport = nextViewport,
                            viewModel = viewModel,
                            currentOverlayHover = latestOverlays?.hover,
                            activeOverviewResume = nextViewport.isFit,
                        )
                        controller.beginGestureSilence()
                    }
                },
                onResetFit = {
                    if (latestOccluded) return@ContextInspectionPanelActions
                    val snapshot = latestSnapshot
                    val current = controller.viewportFor(snapshot)
                    val fit = ContextAxisViewportState.fit(snapshot?.totalMeasuredTokens ?: 0L)
                    if (current != fit) {
                        controller.dismissOwnedHover(latestOverlays, viewModel, userInitiated = false)
                        controller.setViewport(
                            snapshot = snapshot,
                            nextViewport = fit,
                            viewModel = viewModel,
                            currentOverlayHover = latestOverlays?.hover,
                            activeOverviewResume = true,
                        )
                        controller.beginGestureSilence()
                    } else {
                        controller.dismissOwnedHover(latestOverlays, viewModel, userInitiated = true)
                    }
                },
                onZoomStep = { zoomIn ->
                    if (latestOccluded) return@ContextInspectionPanelActions
                    val snapshot = latestSnapshot
                    val current = controller.viewportFor(snapshot)
                    val step = zoomContextAxisViewportByButton(current, zoomIn = zoomIn)
                    if (step.changed) {
                        controller.dismissOwnedHover(latestOverlays, viewModel, userInitiated = false)
                        controller.setViewport(
                            snapshot = snapshot,
                            nextViewport = step.viewport,
                            viewModel = viewModel,
                            currentOverlayHover = latestOverlays?.hover,
                            activeOverviewResume = step.viewport.isFit,
                        )
                        controller.beginGestureSilence()
                    }
                },
                onGestureActiveChanged = { active, userInitiated ->
                    controller.setGestureActive(
                        active = active && !latestOccluded,
                        overlays = latestOverlays,
                        viewModel = viewModel,
                        currentOverlayHover = latestOverlays?.hover,
                        userInitiated = userInitiated && !latestOccluded && latestWindowFocused,
                    )
                },
                onRetryAxis = if (canRetryAxis) {
                    {
                        controller.dismissOwnedHover(latestOverlays, viewModel, userInitiated = false)
                        viewModel.retryAxis()
                    }
                } else {
                    null
                },
                onRetryCurrentSources = if (canRetryCurrentSources) {
                    {
                        viewModel.retryCurrentSources()
                    }
                } else {
                    null
                },
                onTrackHoverChanged = { hit, entered ->
                    controller.onTrackHoverChanged(
                        hit = hit,
                        entered = entered,
                        overlays = latestOverlays,
                        agent = selectedAgent,
                        viewModel = viewModel,
                        directory = latestDirectory,
                        snapshot = latestSnapshot,
                        prefixRevision = latestPrefixRevision,
                        currentSourcesRevision = latestCurrentSourcesRevision,
                        currentSourcesReadAtLabel = latestReadAtLabel,
                        side = latestSide,
                        renderer = latestRenderer,
                        currentSourcesState = latestSourcesState,
                        hasPendingUpdate = latestHasPendingUpdate,
                    )
                },
                onSideLabelHoverChanged = { label, entered ->
                    controller.onSideLabelHoverChanged(
                        label = label,
                        entered = entered,
                        overlays = latestOverlays,
                        agent = selectedAgent,
                        viewModel = viewModel,
                        directory = latestDirectory,
                        snapshot = latestSnapshot,
                        prefixRevision = latestPrefixRevision,
                        currentSourcesRevision = latestCurrentSourcesRevision,
                        currentSourcesReadAtLabel = latestReadAtLabel,
                        side = latestSide,
                        renderer = latestRenderer,
                        currentSourcesState = latestSourcesState,
                        hasPendingUpdate = latestHasPendingUpdate,
                    )
                },
                onDismissHover = {
                    // System/guard/focus/resize/press dismissals never count as an active overview resume (#4b).
                    controller.dismissOwnedHover(latestOverlays, viewModel, userInitiated = false)
                },
                onAxisPlacementChanged = { nextPlacement ->
                    controller.updatePlacement(nextPlacement, latestOverlays, viewModel)
                },
            )
        }

        renderer.Panel(state = panelViewState, actions = actions)
    }
}

@Composable
public actual fun ContextInspectionHoverOverlayContent(
    state: ApplicationOverlayState,
    hover: ApplicationOverlayHover.ContextAxis,
    selectedAgent: AgentViewModel?,
    renderer: ContextInspectionRenderer,
    isSideVisible: (SessionSidebarSide) -> Boolean,
) {
    val binding = hover.binding
    val interaction = hover.interaction

    val live = binding.liveSnapshot?.value ?: ContextInspectionHoverLiveSnapshot(
        directory = binding.directory,
        snapshot = binding.snapshot,
        prefixRevision = binding.prefixRevision,
        currentSourcesRevision = binding.currentSourcesRevision,
        currentSourcesReadAtLabel = binding.currentSourcesReadAtLabel,
        target = binding.target,
    )

    val inspectionState = key(ApplicationChildKey(binding.viewModel)) {
        binding.viewModel.state.collectAsState().value
    }
    val lifecycle = selectedAgent?.let { agent ->
        key(ApplicationChildKey(agent)) { agent.lifecycle.collectAsState().value }
    }
    val liveHead = selectedAgent?.let { agent ->
        key(ApplicationChildKey(agent)) { agent.head.collectAsState().value }
    }

    val statusClearsAxis = when (val axis = inspectionState.axis) {
        is ContextInspectionAxisState.Cleared ->
            contextInspectionStatusPresentation(axis.code.toPanelStatus()).clearsAxisState
        is ContextInspectionAxisState.Failed ->
            contextInspectionStatusPresentation(axis.code.toPanelStatus(), axis.retryable).clearsAxisState
        is ContextInspectionAxisState.TooManyItems,
        is ContextInspectionAxisState.NoCommittedHistory,
        ContextInspectionAxisState.Idle,
        -> true
        is ContextInspectionAxisState.Loading,
        is ContextInspectionAxisState.Ready,
        -> false
    }
    var activeTargetKey by remember(hover) { mutableStateOf(live.target.targetKey) }
    val prefixMatchesOrRemappingNonSource = inspectionState.prefixRevision == live.prefixRevision ||
        (binding.liveSnapshot != null && activeTargetKey !is ContextAxisTargetKey.CurrentSource)
    val observedRevertClock = (inspectionState.latestHead ?: liveHead)?.revertClock
    val valid = selectedAgent === binding.agent &&
        lifecycle == AgentLifecycleState.Open &&
        isSideVisible(hover.side) &&
        interaction.isPlaced &&
        renderer.supportsHover &&
        !statusClearsAxis &&
        inspectionState.activeDirectory === live.directory &&
        prefixMatchesOrRemappingNonSource &&
        (observedRevertClock == null || observedRevertClock == live.directory.head.revertClock) &&
        live.target.range.endExclusive <= live.snapshot.entryCount

    LaunchedEffect(hover, valid) {
        if (!valid) state.dismissHover(hover)
    }
    LaunchedEffect(hover, inspectionState.prefixRevision, live.prefixRevision) {
        if (inspectionState.prefixRevision != live.prefixRevision &&
            binding.liveSnapshot != null &&
            activeTargetKey !is ContextAxisTargetKey.CurrentSource
        ) {
            // Allow same-frame panel reconciliation to remap surviving non-source target; dismiss if still stale.
            delay(16.milliseconds)
            val currentLive = binding.liveSnapshot.value
            if (binding.viewModel.state.value.prefixRevision != currentLive.prefixRevision) {
                state.dismissHover(hover)
            }
        }
    }
    if (!valid) return

    var delayed by remember(hover) { mutableStateOf(false) }
    LaunchedEffect(hover) {
        delay(ContextInspectionUiSpec.HoverOpenDelayMillis.milliseconds)
        delayed = true
    }
    if (!delayed) return

    var popupMounted by remember(hover) { mutableStateOf(false) }
    var requestedBlock by remember(hover) { mutableStateOf<Int?>(0) }
    var alignToBottomOnOpen by remember(hover) { mutableStateOf(false) }
    var retryNonce by remember(hover) { mutableStateOf(0) }
    var resolvedPayload by remember(hover) { mutableStateOf<ResolvedHoverPayload?>(null) }
    var cachedLineIndex by remember(hover) { mutableStateOf<CachedHoverLineIndex?>(null) }

    DisposableEffect(hover) {
        onDispose {
            state.contextAxisPopupMountChanged(hover, false)
            binding.onPopupMountChanged(false)
            binding.viewModel.cancelHoverReads()
            cachedLineIndex = null
        }
    }

    val activeEntryIndex = live.snapshot.entryIndexOfKey(activeTargetKey)?.takeIf { it in live.target.range }
    if (activeEntryIndex == null) {
        LaunchedEffect(hover, activeTargetKey, live.prefixRevision) { state.dismissHover(hover) }
        return
    }
    val currentEntry = live.snapshot.entryOrNull(activeEntryIndex)
    if (currentEntry == null) {
        LaunchedEffect(hover, activeEntryIndex) { state.dismissHover(hover) }
        return
    }

    val hasSufficientSpace = interaction.hasSufficientSpace && renderer.hasSufficientHoverSpace(interaction)

    val identityLocalHover = remember(currentEntry.key, live.snapshot.runner, live.directory.agentId) {
        if (currentEntry.key is ContextAxisTargetKey.AgentIdentity) {
            resolveContextLocalHoverOrNull(
                key = ContextAxisEntryKey.AgentIdentity,
                runner = live.snapshot.runner,
                selectedAgentId = live.directory.agentId,
                block = 0,
            )
        } else {
            null
        }
    }

    val effectiveProvenanceLabel = remember(currentEntry.provenanceLabel, currentEntry.key, identityLocalHover) {
        if (currentEntry.key is ContextAxisTargetKey.AgentIdentity && identityLocalHover != null) {
            identityLocalHover.subtitle
        } else {
            currentEntry.provenanceLabel
        }
    }

    val currentTarget = remember(live.target, activeEntryIndex, currentEntry, effectiveProvenanceLabel) {
        if (activeEntryIndex == live.target.currentEntryIndex &&
            currentEntry.key == live.target.targetKey &&
            currentEntry.displayLabel == live.target.title &&
            effectiveProvenanceLabel == live.target.provenanceLabel
        ) {
            live.target
        } else {
            live.target.copy(
                currentEntryIndex = activeEntryIndex,
                targetKey = currentEntry.key,
                title = currentEntry.displayLabel,
                provenanceLabel = effectiveProvenanceLabel,
            )
        }
    }

    val immediatePayload = remember(hasSufficientSpace, currentEntry.key, currentEntry.weight, identityLocalHover) {
        if (!hasSufficientSpace) {
            ResolvedImmediatePayload(
                body = ContextInspectionHoverBodyState.InsufficientSpace,
                disclosureNote = null,
            )
        } else if (currentEntry.key is ContextAxisTargetKey.AgentIdentity) {
            ResolvedImmediatePayload(
                body = ContextInspectionHoverBodyState.IdentityMarker,
                disclosureNote = identityLocalHover?.disclosureNote,
            )
        } else {
            immediateContextHoverBodyOrNull(currentEntry)?.let { placeholder ->
                ResolvedImmediatePayload(body = placeholder, disclosureNote = null)
            }
        }
    }

    val latestLive by rememberUpdatedState(live)
    val latestAgent by rememberUpdatedState(selectedAgent)
    val latestVisibility by rememberUpdatedState(isSideVisible)
    val latestRenderer by rememberUpdatedState(renderer)

    fun contentRevisionForKey(key: ContextAxisTargetKey, snapshot: ContextInspectionHoverLiveSnapshot): Any? =
        when (key) {
            is ContextAxisTargetKey.CurrentSource -> snapshot.currentSourcesRevision
            is ContextAxisTargetKey.LocalTemplate -> snapshot.snapshot.clientVersion
            ContextAxisTargetKey.AgentIdentity -> snapshot.directory.agentId
            is ContextAxisTargetKey.SavedSetting,
            is ContextAxisTargetKey.HistoryItem,
            -> snapshot.directory
        }

    fun isStillCurrent(targetKey: ContextAxisTargetKey): Boolean {
        val currentLive = latestLive
        if (state.hover !== hover || !popupMounted || !interaction.isPlaced) return false
        if (!interaction.hasSufficientSpace || !latestRenderer.hasSufficientHoverSpace(interaction)) return false
        if (activeTargetKey != targetKey) return false
        val agent = latestAgent
        if (agent !== binding.agent || !latestVisibility(hover.side)) return false
        if (agent.lifecycle.value != AgentLifecycleState.Open) return false
        val liveState = binding.viewModel.state.value
        if (liveState.activeDirectory !== currentLive.directory) return false
        // Only CurrentSource bodies are bound to current-workspace prefixRevision/snapshotRevision;
        // non-source history/setting/template bodies stay bound to directory + key/block identity so
        // an in-flight history read returning during source revocation is never discarded (#6).
        if (targetKey is ContextAxisTargetKey.CurrentSource) {
            if (liveState.prefixRevision != currentLive.prefixRevision) return false
            val expectedSourcesRevision = currentLive.currentSourcesRevision
            if (expectedSourcesRevision == null ||
                liveState.mergeableCurrentSources?.revision != expectedSourcesRevision
            ) {
                return false
            }
        }
        val currentClock = (liveState.latestHead ?: agent.head.value).revertClock
        if (currentClock != currentLive.directory.head.revertClock) return false
        val liveAxis = liveState.axis
        if (liveAxis is ContextInspectionAxisState.Cleared ||
            liveAxis is ContextInspectionAxisState.TooManyItems ||
            liveAxis is ContextInspectionAxisState.NoCommittedHistory ||
            liveAxis is ContextInspectionAxisState.Idle
        ) {
            return false
        }
        if (liveAxis is ContextInspectionAxisState.Failed &&
            contextInspectionStatusPresentation(liveAxis.code.toPanelStatus(), liveAxis.retryable).clearsAxisState
        ) {
            return false
        }
        return true
    }

    val activeContentRevision = contentRevisionForKey(activeTargetKey, live)

    // Body reads start ONLY after 300ms settle, popup mount receipt, real anchor placement, and left-space check.
    // Keyed by targetKey + contentRevision (NOT entryIndex) so prefix shifts never re-fetch a valid block (§6.1).
    LaunchedEffect(hover, popupMounted, hasSufficientSpace, activeTargetKey, activeContentRevision, requestedBlock, retryNonce) {
        if (!popupMounted || !hasSufficientSpace || immediatePayload != null) return@LaunchedEffect
        val key = activeTargetKey
        if (!isStillCurrent(key)) return@LaunchedEffect
        val currentLive = latestLive

        val payload: ResolvedHoverPayload? = when (key) {
            is ContextAxisTargetKey.LocalTemplate -> {
                val local = resolveContextLocalHoverOrNull(
                    key = ContextAxisEntryKey.LocalTemplate(key.template.toInternalTemplateKind()),
                    runner = currentLive.snapshot.runner,
                    selectedAgentId = currentLive.directory.agentId,
                    block = requestedBlock,
                )
                if (local != null) {
                    ResolvedHoverPayload(
                        targetKey = key,
                        contentRevision = activeContentRevision,
                        requestedBlock = requestedBlock,
                        retryNonce = retryNonce,
                        body = ContextInspectionHoverBodyState.LocalTemplate(
                            template = key.template,
                            clientVersion = local.clientVersion,
                            text = local.body.text,
                            block = local.body.block,
                            lastBlock = local.body.lastBlock,
                            startUtf16 = local.body.start,
                            totalUtf16 = local.body.total,
                            disclosureNote = local.disclosureNote,
                        ),
                        toolCallFormat = null,
                        retryable = false,
                        disclosureNote = local.disclosureNote,
                    )
                } else {
                    ResolvedHoverPayload(
                        targetKey = key,
                        contentRevision = activeContentRevision,
                        requestedBlock = requestedBlock,
                        retryNonce = retryNonce,
                        body = ContextInspectionHoverBodyState.LoadFailed,
                        toolCallFormat = null,
                        retryable = false,
                        disclosureNote = null,
                    )
                }
            }
            ContextAxisTargetKey.AgentIdentity -> null
            is ContextAxisTargetKey.SavedSetting -> {
                val expectedTarget = ContextHoverTarget.Setting(key.position, key.field)
                val result = try {
                    binding.viewModel.readHistoryHover(
                        directory = currentLive.directory,
                        target = expectedTarget,
                        block = requestedBlock,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    ContextInspectionHoverResult.Failed(ContextInspectionAxisStatusCode.LoadFailed, retryable = false)
                }
                if (!isStillCurrent(key)) return@LaunchedEffect
                mapHoverReadResult(
                    result = result,
                    expectedTarget = expectedTarget,
                    expectedSnapshotRevision = null,
                    expectedSourceIndex = null,
                    targetKey = key,
                    contentRevision = activeContentRevision,
                    requestedBlock = requestedBlock,
                    retryNonce = retryNonce,
                    onDismiss = { state.dismissHover(hover) },
                )
            }
            is ContextAxisTargetKey.HistoryItem -> {
                val expectedTarget = ContextHoverTarget.History(key.key)
                val result = try {
                    binding.viewModel.readHistoryHover(
                        directory = currentLive.directory,
                        target = expectedTarget,
                        block = requestedBlock,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    ContextInspectionHoverResult.Failed(ContextInspectionAxisStatusCode.LoadFailed, retryable = false)
                }
                if (!isStillCurrent(key)) return@LaunchedEffect
                mapHoverReadResult(
                    result = result,
                    expectedTarget = expectedTarget,
                    expectedSnapshotRevision = null,
                    expectedSourceIndex = null,
                    targetKey = key,
                    contentRevision = activeContentRevision,
                    requestedBlock = requestedBlock,
                    retryNonce = retryNonce,
                    onDismiss = { state.dismissHover(hover) },
                )
            }
            is ContextAxisTargetKey.CurrentSource -> {
                val snapshotRevision = currentLive.currentSourcesRevision
                if (snapshotRevision == null ||
                    binding.viewModel.expireCurrentSourcesIfNeeded() ||
                    binding.viewModel.state.value.mergeableCurrentSources?.revision != snapshotRevision
                ) {
                    if (!isStillCurrent(key)) return@LaunchedEffect
                    ResolvedHoverPayload(
                        targetKey = key,
                        contentRevision = activeContentRevision,
                        requestedBlock = requestedBlock,
                        retryNonce = retryNonce,
                        body = ContextInspectionHoverBodyState.SnapshotUnavailable,
                        toolCallFormat = null,
                        retryable = false,
                        disclosureNote = null,
                    )
                } else {
                    val result = try {
                        binding.viewModel.readCurrentSourceHover(
                            snapshotRevision = snapshotRevision,
                            index = key.index,
                            block = requestedBlock,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        ContextInspectionHoverResult.Failed(ContextInspectionAxisStatusCode.LoadFailed, retryable = false)
                    }
                    if (!isStillCurrent(key)) return@LaunchedEffect
                    mapHoverReadResult(
                        result = result,
                        expectedTarget = null,
                        expectedSnapshotRevision = snapshotRevision,
                        expectedSourceIndex = key.index,
                        targetKey = key,
                        contentRevision = activeContentRevision,
                        requestedBlock = requestedBlock,
                        retryNonce = retryNonce,
                        onDismiss = { state.dismissHover(hover) },
                    )
                }
            }
        }
        if (payload != null && isStillCurrent(payload.targetKey)) {
            resolvedPayload = payload
        }
    }

    val matchedLoaded = resolvedPayload?.takeIf {
        it.targetKey == activeTargetKey &&
            it.contentRevision == activeContentRevision &&
            it.requestedBlock == requestedBlock &&
            it.retryNonce == retryNonce
    }
    val effectiveBody: ContextInspectionHoverBodyState = when {
        immediatePayload != null -> immediatePayload.body
        matchedLoaded != null -> matchedLoaded.body
        else -> ContextInspectionHoverBodyState.Loading
    }
    val effectiveToolCallFormat = matchedLoaded?.toolCallFormat
    val effectiveDisclosureNote = immediatePayload?.disclosureNote ?: matchedLoaded?.disclosureNote

    // Single-pass UTF-16 logical line boundary index keyed strictly by ContextBlockContentIdentity (§6.1).
    val blockIdentity = contextBlockContentIdentityOrNull(
        targetKey = activeTargetKey,
        contentRevision = activeContentRevision,
        body = effectiveBody,
    )
    val lineIndex: ContextBlockLineIndex? = if (blockIdentity == null) {
        if (cachedLineIndex != null) cachedLineIndex = null
        null
    } else {
        val existing = cachedLineIndex
        if (existing != null && existing.identity == blockIdentity) {
            existing.index
        } else {
            val built = buildContextBlockLineIndexOrNull(effectiveBody)
            cachedLineIndex = built?.let { CachedHoverLineIndex(blockIdentity, it) }
            built
        }
    }

    val canRetryBody = hasSufficientSpace && when (effectiveBody) {
        ContextInspectionHoverBodyState.SourceUnavailable -> true
        ContextInspectionHoverBodyState.LoadFailed -> matchedLoaded?.retryable == true
        else -> false
    }

    val popupState = buildContextInspectionHoverPopupState(
        target = currentTarget,
        entry = currentEntry,
        body = effectiveBody,
        cut = live.snapshot.cut,
        toolCallFormat = effectiveToolCallFormat,
        readAtLabel = live.currentSourcesReadAtLabel,
        blockIdentity = blockIdentity,
        lineIndex = lineIndex,
        canRetryBody = canRetryBody,
        alignToBottomOnOpen = alignToBottomOnOpen,
        disclosureNote = effectiveDisclosureNote,
    )

    val latestBody by rememberUpdatedState(effectiveBody)
    val latestEntryIndex by rememberUpdatedState(activeEntryIndex)

    val popupActions = remember(hover, canRetryBody) {
        ContextInspectionHoverPopupActions(
            onPopupHoverChanged = { entered ->
                if (state.hover === hover) {
                    if (entered) binding.onPopupEntered()
                    state.popupHoverChanged(hover, entered)
                }
            },
            onPopupMountChanged = { mounted ->
                if (state.hover === hover) {
                    popupMounted = mounted
                    state.contextAxisPopupMountChanged(hover, mounted)
                    binding.onPopupMountChanged(mounted)
                    if (!mounted) {
                        resolvedPayload = null
                        cachedLineIndex = null
                        binding.viewModel.cancelHoverReads()
                    }
                }
            },
            onStepBlock = { forward ->
                if (state.hover === hover && latestBody !is ContextInspectionHoverBodyState.Loading) {
                    when (val current = latestBody) {
                        is ContextInspectionHoverBodyState.TextBlock -> {
                            if (forward && current.hasNextBlock) {
                                resolvedPayload = null
                                cachedLineIndex = null
                                requestedBlock = current.block + 1
                                alignToBottomOnOpen = false
                                retryNonce = 0
                            } else if (!forward && current.hasPreviousBlock) {
                                resolvedPayload = null
                                cachedLineIndex = null
                                requestedBlock = current.block - 1
                                alignToBottomOnOpen = true
                                retryNonce = 0
                            }
                        }
                        is ContextInspectionHoverBodyState.LocalTemplate -> {
                            if (forward && current.hasNextBlock) {
                                resolvedPayload = null
                                cachedLineIndex = null
                                requestedBlock = current.block + 1
                                alignToBottomOnOpen = false
                                retryNonce = 0
                            } else if (!forward && current.hasPreviousBlock) {
                                resolvedPayload = null
                                cachedLineIndex = null
                                requestedBlock = current.block - 1
                                alignToBottomOnOpen = true
                                retryNonce = 0
                            }
                        }
                        else -> Unit
                    }
                }
            },
            onStepItemInRange = { forward ->
                if (state.hover === hover && latestBody !is ContextInspectionHoverBodyState.Loading) {
                    val currentLive = latestLive
                    val nextIndex = stepContextAxisEntryInRange(
                        range = currentLive.target.range,
                        currentEntryIndex = latestEntryIndex,
                        forward = forward,
                    )
                    if (nextIndex != null && nextIndex in 0 until currentLive.snapshot.entryCount) {
                        resolvedPayload = null
                        cachedLineIndex = null
                        activeTargetKey = currentLive.snapshot.entryKeyAt(nextIndex)
                        requestedBlock = if (forward) 0 else null
                        alignToBottomOnOpen = !forward
                        retryNonce = 0
                        binding.onActiveEntryIndexChanged(nextIndex)
                    }
                }
            },
            onRetryBody = if (canRetryBody) {
                {
                    if (state.hover === hover) {
                        resolvedPayload = null
                        cachedLineIndex = null
                        retryNonce += 1
                    }
                }
            } else {
                null
            },
        )
    }

    renderer.HoverPopup(
        interaction = interaction,
        state = popupState,
        actions = popupActions,
    )
}

@Composable
internal fun DismissContextAxisHoverForSide(
    overlays: ApplicationOverlayState?,
    side: SessionSidebarSide,
) {
    LaunchedEffect(overlays, side) {
        val current = overlays?.hover as? ApplicationOverlayHover.ContextAxis
        if (current != null && current.side == side) {
            overlays.dismissHover(current)
        }
    }
}

@Composable
internal fun ContextInspectionStaticStatusContent(
    side: SessionSidebarSide,
    status: ContextInspectionPanelStatus,
    renderer: ContextInspectionRenderer,
    overlays: ApplicationOverlayState?,
    onRetry: (() -> Unit)?,
    retryableOverride: Boolean? = null,
) {
    DismissContextAxisHoverForSide(overlays, side)
    val zeroViewport = ContextAxisViewportState.fit(0L)
    val statusPresentation = contextInspectionStatusPresentation(status, retryableOverride = retryableOverride)
    val effectiveSupportsHover = overlays != null && renderer.supportsHover
    val legend = buildContextInspectionLegendState(
        snapshot = null,
        supportsHover = effectiveSupportsHover,
        currentSourcesStatus = ContextWorkspaceSourcesStatus.NotLoaded,
    )
    val viewState = ContextInspectionPanelViewState(
        legend = legend,
        status = statusPresentation,
        snapshot = null,
        viewport = zeroViewport,
        activeHoveredEntryIndex = null,
        supportsHover = effectiveSupportsHover,
        isInteractionBlocked = false,
    )
    val actions = remember(onRetry, statusPresentation.canRetry) {
        ContextInspectionPanelActions(
            onViewportChanged = {},
            onResetFit = {},
            onZoomStep = {},
            onGestureActiveChanged = { _, _ -> },
            onRetryAxis = if (statusPresentation.canRetry) onRetry else null,
            onRetryCurrentSources = null,
            onTrackHoverChanged = { _, _ -> },
            onSideLabelHoverChanged = { _, _ -> },
            onDismissHover = {},
            onAxisPlacementChanged = {},
        )
    }
    renderer.Panel(state = viewState, actions = actions)
}

private data class MergedSourcesIdentity(
    val revision: Long,
    val settingsPosition: HistoryPosition,
    val runner: ContextRunnerKind,
    val meterId: String,
    val coverage: ContextInspectionSourceCoverage,
    val items: List<ContextInspectionSourceItem>,
)

private data class CommittedGraphRecord(
    val directory: ContextInspectionDirectory,
    val templateWeights: ContextAxisTemplateWeights?,
    val mergedSourcesKey: MergedSourcesIdentity?,
    val snapshot: ContextAxisViewSnapshot,
)

private class ActiveHoverToken(
    var directory: ContextInspectionDirectory,
    var snapshot: ContextAxisViewSnapshot,
    var prefixRevision: Long,
    var currentSourcesRevision: Long?,
    var originSurface: ContextAxisHoverSurface,
    var range: ContextAxisEntryRange,
    val liveState: MutableState<ContextInspectionHoverLiveSnapshot>,
    val overlayHover: ApplicationOverlayHover.ContextAxis,
)

private class AxisHoverInteractionImpl(
    override val side: SessionSidebarSide,
    private val liveTarget: () -> ContextAxisHoverTargetState,
    private val isPanelMounted: () -> Boolean,
    private val placementSnapshot: ContextInspectionAxisPlacement?,
    private val capturedLayoutToken: Any?,
) : ContextInspectionHoverInteraction {
    override val target: ContextAxisHoverTargetState
        get() = liveTarget()

    override val placement: ContextInspectionAxisPlacement?
        get() = placementSnapshot

    override val isPlaced: Boolean
        get() {
            if (!isPanelMounted()) return false
            val currentPlacement = placementSnapshot ?: return true
            return currentPlacement.isPlaced && currentPlacement.layoutToken == capturedLayoutToken
        }

    override val hasSufficientSpace: Boolean
        get() = placementSnapshot?.hasSufficientHoverSpace ?: true
}

internal class ContextInspectionPanelController {
    var isMounted: Boolean = false
    var hasOpenedPanel: Boolean = false
        private set

    private var placement: ContextInspectionAxisPlacement? = null
    private var committedGraph: CommittedGraphRecord? = null
    private var activeToken: ActiveHoverToken? = null
    private var bridgeState: ContextAxisHoverBridgeState = ContextAxisHoverBridgeState.Empty
    private var hoveredEntryIndexState by mutableStateOf<Int?>(null)
    private var viewportSnapshotRef: ContextAxisViewSnapshot? = null
    private var viewportState by mutableStateOf(ContextAxisViewportState.fit(0L))

    private var isGestureActive: Boolean = false
    private var isPopupReading: Boolean = false
    private var isOccludedState: Boolean = false
    private var isWindowFocusedState: Boolean = true
    private var lastReportedPaused: Boolean? = null

    private var isGestureSilent: Boolean = false
    var gestureSilenceEpoch by mutableStateOf(0L)
        private set

    private var currentDirectoryRef: ContextInspectionDirectory? = null
    private var currentSnapshotRef: ContextAxisViewSnapshot? = null
    private var currentPrefixRevision: Long = 0L
    private var currentSourcesRevisionRef: Long? = null
    private var currentSourcesReadAtLabelRef: String? = null

    fun openPanelIfNeeded(viewModel: ContextInspectionViewModel) {
        if (hasOpenedPanel) return
        hasOpenedPanel = true
        lastReportedPaused = null
        viewModel.openPanel()
    }

    fun closePanelKeepMount(
        overlays: ApplicationOverlayState?,
        viewModel: ContextInspectionViewModel,
    ) {
        dismissOwnedHover(overlays, viewModel, userInitiated = false)
        committedGraph = null
        currentDirectoryRef = null
        currentSnapshotRef = null
        currentPrefixRevision = 0L
        currentSourcesRevisionRef = null
        currentSourcesReadAtLabelRef = null
        viewportSnapshotRef = null
        viewportState = ContextAxisViewportState.fit(0L)
        isGestureActive = false
        isPopupReading = false
        lastReportedPaused = null
        if (hasOpenedPanel) {
            hasOpenedPanel = false
            viewModel.closePanel()
        }
    }

    fun teardownAndClose(
        overlays: ApplicationOverlayState?,
        viewModel: ContextInspectionViewModel,
    ) {
        isMounted = false
        placement = null
        closePanelKeepMount(overlays, viewModel)
    }

    /**
     * Reconciles the latest committed directory + prefix inputs into an immutable
     * [ContextAxisViewSnapshot], performing incremental Direct-tail append when eligible (§3.1)
     * and preserving zoom/hover anchors across same-graph prefix/source changes (§3).
     */
    fun reconcileCommittedGraph(
        directory: ContextInspectionDirectory?,
        templateWeights: ContextAxisTemplateWeights?,
        matchedSourcesSnapshot: ContextInspectionCurrentSourcesSnapshot?,
        matchedSourcesReadAtLabel: String?,
        prefixRevision: Long,
        currentOverlayHover: ApplicationOverlayHover?,
    ): ReconcileGraphResult {
        if (directory == null) {
            val hadGraph = committedGraph != null || viewportSnapshotRef != null
            committedGraph = null
            currentDirectoryRef = null
            currentSnapshotRef = null
            currentPrefixRevision = prefixRevision
            currentSourcesRevisionRef = null
            currentSourcesReadAtLabelRef = null
            if (hadGraph) {
                viewportSnapshotRef = null
                viewportState = ContextAxisViewportState.fit(0L)
            }
            return ReconcileGraphResult(snapshot = null, dismissOwnedHover = hadGraph || activeToken != null)
        }

        val mergedSourcesKey = matchedSourcesSnapshot?.toMergedSourcesIdentity()
        val prev = committedGraph

        val nextSnapshot: ContextAxisViewSnapshot
        val isSameDirectoryOnlyPrefixChanged: Boolean
        val isIncrementalDirectContinuation: Boolean

        if (prev != null &&
            prev.directory === directory &&
            prev.templateWeights == templateWeights &&
            prev.mergedSourcesKey == mergedSourcesKey
        ) {
            nextSnapshot = prev.snapshot
            isSameDirectoryOnlyPrefixChanged = false
            isIncrementalDirectContinuation = false
        } else if (prev != null &&
            prev.directory.agentId == directory.agentId &&
            prev.directory.head.revertClock == directory.head.revertClock &&
            prev.directory.baselineToken === directory.baselineToken &&
            prev.directory.meterId == directory.meterId &&
            prev.directory.cut == directory.cut &&
            prev.directory.savedPrefix == directory.savedPrefix &&
            prev.templateWeights == templateWeights &&
            prev.mergedSourcesKey == mergedSourcesKey &&
            directory.head.headIndex >= prev.directory.head.headIndex &&
            directory.items.size >= prev.snapshot.historyEntryCount
        ) {
            val extended = prev.snapshot.appendDirectEntriesIfCompatible(directory.items)
            if (extended != null) {
                nextSnapshot = extended
                isSameDirectoryOnlyPrefixChanged = false
                isIncrementalDirectContinuation = true
            } else {
                nextSnapshot = buildContextAxisViewSnapshot(
                    savedPrefix = directory.savedPrefix,
                    cut = directory.cut,
                    historyItems = directory.items,
                    meterId = directory.meterId,
                    templates = templateWeights,
                    currentSources = matchedSourcesSnapshot?.toAxisWorkspaceSources(),
                )
                isSameDirectoryOnlyPrefixChanged = false
                isIncrementalDirectContinuation = false
            }
        } else {
            nextSnapshot = buildContextAxisViewSnapshot(
                savedPrefix = directory.savedPrefix,
                cut = directory.cut,
                historyItems = directory.items,
                meterId = directory.meterId,
                templates = templateWeights,
                currentSources = matchedSourcesSnapshot?.toAxisWorkspaceSources(),
            )
            isSameDirectoryOnlyPrefixChanged = prev != null &&
                prev.directory === directory &&
                prev.mergedSourcesKey != mergedSourcesKey
            isIncrementalDirectContinuation = false
        }

        val snapshotChanged = prev == null || prev.snapshot !== nextSnapshot
        val directoryChanged = prev == null || prev.directory !== directory
        val prefixChanged = currentPrefixRevision != prefixRevision

        committedGraph = CommittedGraphRecord(
            directory = directory,
            templateWeights = templateWeights,
            mergedSourcesKey = mergedSourcesKey,
            snapshot = nextSnapshot,
        )
        currentDirectoryRef = directory
        currentSnapshotRef = nextSnapshot
        currentPrefixRevision = prefixRevision
        currentSourcesRevisionRef = matchedSourcesSnapshot?.revision
        currentSourcesReadAtLabelRef = matchedSourcesReadAtLabel

        var shouldDismissHover = false
        if (snapshotChanged || directoryChanged || prefixChanged) {
            when {
                prev == null -> {
                    viewportSnapshotRef = nextSnapshot
                    viewportState = ContextAxisViewportState.fit(nextSnapshot.totalMeasuredTokens)
                }
                !snapshotChanged && !directoryChanged -> {
                    // Graph geometry and directory are completely reused (e.g. unmerged/leading source
                    // status or prefixRevision changed without affecting the plotted graph): preserve
                    // current viewport and synchronize hover metadata without resetting Fit (#7).
                    viewportSnapshotRef = nextSnapshot
                    syncActiveHoverPrefixMetadata(
                        prefixRevision = prefixRevision,
                        currentSourcesRevision = matchedSourcesSnapshot?.revision,
                        currentSourcesReadAtLabel = matchedSourcesReadAtLabel,
                        currentOverlayHover = currentOverlayHover,
                    )
                }
                isSameDirectoryOnlyPrefixChanged -> {
                    // Same-graph source revocation / addition (§3): anchor surviving non-source viewport & hover.
                    val oldViewport = viewportFor(prev.snapshot)
                    val remappedViewport = remapViewportForSameGraphPrefixChange(
                        oldSnapshot = prev.snapshot,
                        oldViewport = oldViewport,
                        newSnapshot = nextSnapshot,
                    )
                    viewportSnapshotRef = nextSnapshot
                    viewportState = remappedViewport
                    shouldDismissHover = !tryRemapOwnedHoverForPrefixChange(
                        oldSnapshot = prev.snapshot,
                        newSnapshot = nextSnapshot,
                        directory = directory,
                        prefixRevision = prefixRevision,
                        currentSourcesRevision = matchedSourcesSnapshot?.revision,
                        currentSourcesReadAtLabel = matchedSourcesReadAtLabel,
                        currentOverlayHover = currentOverlayHover,
                    )
                }
                isIncrementalDirectContinuation -> {
                    val oldViewport = viewportFor(prev.snapshot)
                    viewportSnapshotRef = nextSnapshot
                    viewportState = if (oldViewport.isFit) {
                        ContextAxisViewportState.fit(nextSnapshot.totalMeasuredTokens)
                    } else {
                        remapViewportForSameGraphPrefixChange(prev.snapshot, oldViewport, nextSnapshot)
                    }
                    if (directoryChanged) {
                        shouldDismissHover = activeToken != null
                    }
                }
                else -> {
                    viewportSnapshotRef = nextSnapshot
                    viewportState = ContextAxisViewportState.fit(nextSnapshot.totalMeasuredTokens)
                    if (directoryChanged || snapshotChanged) {
                        shouldDismissHover = activeToken != null
                    }
                }
            }
        }
        return ReconcileGraphResult(snapshot = nextSnapshot, dismissOwnedHover = shouldDismissHover)
    }

    fun viewportFor(snapshot: ContextAxisViewSnapshot?): ContextAxisViewportState =
        if (snapshot != null && snapshot === viewportSnapshotRef) {
            viewportState
        } else {
            ContextAxisViewportState.fit(snapshot?.totalMeasuredTokens ?: 0L)
        }

    fun setViewport(
        snapshot: ContextAxisViewSnapshot?,
        nextViewport: ContextAxisViewportState,
        viewModel: ContextInspectionViewModel,
        currentOverlayHover: ApplicationOverlayHover?,
        activeOverviewResume: Boolean,
    ) {
        viewportSnapshotRef = snapshot
        viewportState = nextViewport
        syncReadingPause(
            viewModel = viewModel,
            currentOverlayHover = currentOverlayHover,
            activeOverviewResume = activeOverviewResume,
        )
    }

    fun setGestureActive(
        active: Boolean,
        overlays: ApplicationOverlayState?,
        viewModel: ContextInspectionViewModel,
        currentOverlayHover: ApplicationOverlayHover?,
        userInitiated: Boolean,
    ) {
        if (isGestureActive == active) return
        isGestureActive = active
        if (active) {
            dismissOwnedHover(overlays, viewModel, userInitiated = false)
        }
        syncReadingPause(
            viewModel = viewModel,
            currentOverlayHover = currentOverlayHover,
            activeOverviewResume = !active && userInitiated && viewportFor(currentSnapshotRef).isFit,
        )
    }

    fun updateOcclusionAndFocus(
        isOccluded: Boolean,
        isWindowFocused: Boolean,
        overlays: ApplicationOverlayState?,
        viewModel: ContextInspectionViewModel,
        currentOverlayHover: ApplicationOverlayHover?,
        currentSourcesState: ContextInspectionCurrentSourcesState,
        hasPendingUpdate: Boolean,
    ) {
        val becameOccluded = isOccluded && !isOccludedState
        val becameUnfocused = !isWindowFocused && isWindowFocusedState
        isOccludedState = isOccluded
        isWindowFocusedState = isWindowFocused

        if (becameOccluded || becameUnfocused) {
            isGestureActive = false
            dismissOwnedHover(overlays, viewModel, userInitiated = false)
        }
        // Lifting external occlusion or regaining focus settles pending heads when unpaused,
        // but NEVER counts as an active overview resume for expired workspace sources (#4b).
        syncReadingPause(
            viewModel = viewModel,
            currentOverlayHover = currentOverlayHover,
            activeOverviewResume = false,
        )
    }

    fun visibleHoveredEntryIndex(currentOverlayHover: ApplicationOverlayHover?): Int? {
        val token = activeToken ?: return null
        return if (currentOverlayHover === token.overlayHover) hoveredEntryIndexState else null
    }

    fun beginGestureSilence(): Long {
        val next = gestureSilenceEpoch + 1L
        gestureSilenceEpoch = next
        isGestureSilent = true
        return next
    }

    fun endGestureSilence(epoch: Long) {
        if (epoch == gestureSilenceEpoch) {
            isGestureSilent = false
        }
    }

    fun syncWithOverlayHover(
        currentOverlayHover: ApplicationOverlayHover?,
        viewModel: ContextInspectionViewModel,
        currentSourcesState: ContextInspectionCurrentSourcesState,
        hasPendingUpdate: Boolean,
    ) {
        val token = activeToken
        if (token != null && currentOverlayHover !== token.overlayHover) {
            activeToken = null
            bridgeState = ContextAxisHoverBridgeState.Empty
            hoveredEntryIndexState = null
            isPopupReading = false
        }
        // External/system overlay dismissal (e.g. SnapshotUnavailable, menu open, invalidation)
        // never counts as an active user return to overview (#4b).
        syncReadingPause(
            viewModel = viewModel,
            currentOverlayHover = currentOverlayHover,
            activeOverviewResume = false,
        )
    }

    fun syncReadingPause(
        viewModel: ContextInspectionViewModel,
        currentOverlayHover: ApplicationOverlayHover?,
        activeOverviewResume: Boolean,
    ) {
        if (!hasOpenedPanel) return
        val activeHoverAlive = activeToken != null &&
            (currentOverlayHover === activeToken?.overlayHover || bridgeState.active != null)
        val effectivePaused = isOccludedState ||
            !viewportFor(currentSnapshotRef).isFit ||
            isGestureActive ||
            bridgeState.isBridgingAcrossAxis ||
            bridgeState.active != null ||
            activeHoverAlive ||
            isPopupReading

        val wasPaused = lastReportedPaused == true
        val shouldReportActiveResume =
            wasPaused && !effectivePaused && activeOverviewResume && !isOccludedState && isWindowFocusedState
        if (lastReportedPaused != effectivePaused) {
            lastReportedPaused = effectivePaused
            viewModel.setReadingPaused(
                paused = effectivePaused,
                activeOverviewResume = shouldReportActiveResume,
            )
        }
    }

    fun updatePlacement(
        nextPlacement: ContextInspectionAxisPlacement?,
        overlays: ApplicationOverlayState?,
        viewModel: ContextInspectionViewModel,
    ) {
        val previous = placement
        placement = nextPlacement
        if (nextPlacement == null || !nextPlacement.isPlaced) {
            dismissOwnedHover(overlays, viewModel, userInitiated = false)
            return
        }
        if (previous != null &&
            (previous.layoutToken != nextPlacement.layoutToken ||
                previous.hasSufficientHoverSpace != nextPlacement.hasSufficientHoverSpace)
        ) {
            dismissOwnedHover(overlays, viewModel, userInitiated = false)
        }
    }

    fun dismissOwnedHover(
        overlays: ApplicationOverlayState?,
        viewModel: ContextInspectionViewModel,
        userInitiated: Boolean,
    ) {
        val token = activeToken
        activeToken = null
        bridgeState = ContextAxisHoverBridgeState.Empty
        hoveredEntryIndexState = null
        isPopupReading = false
        if (token != null) {
            overlays?.dismissHover(token.overlayHover)
        }
        viewModel.cancelHoverReads()
        syncReadingPause(
            viewModel = viewModel,
            currentOverlayHover = overlays?.hover,
            activeOverviewResume = userInitiated,
        )
    }

    private fun syncActiveHoverPrefixMetadata(
        prefixRevision: Long,
        currentSourcesRevision: Long?,
        currentSourcesReadAtLabel: String?,
        currentOverlayHover: ApplicationOverlayHover?,
    ) {
        val token = activeToken ?: return
        if (currentOverlayHover !== token.overlayHover) return
        token.prefixRevision = prefixRevision
        token.currentSourcesRevision = currentSourcesRevision
        val currentLive = token.liveState.value
        if (currentLive.prefixRevision != prefixRevision ||
            currentLive.currentSourcesRevision != currentSourcesRevision ||
            currentLive.currentSourcesReadAtLabel != currentSourcesReadAtLabel
        ) {
            token.liveState.value = currentLive.copy(
                prefixRevision = prefixRevision,
                currentSourcesRevision = currentSourcesRevision,
                currentSourcesReadAtLabel = currentSourcesReadAtLabel,
            )
        }
    }

    /**
     * Attempts to remap a surviving non-source hover target across a same-graph prefix update (§3).
     * Returns `true` if no hover is active or the hover was remapped cleanly, `false` if it must dismiss.
     */
    private fun tryRemapOwnedHoverForPrefixChange(
        oldSnapshot: ContextAxisViewSnapshot,
        newSnapshot: ContextAxisViewSnapshot,
        directory: ContextInspectionDirectory,
        prefixRevision: Long,
        currentSourcesRevision: Long?,
        currentSourcesReadAtLabel: String?,
        currentOverlayHover: ApplicationOverlayHover?,
    ): Boolean {
        val token = activeToken ?: return true
        if (currentOverlayHover !== token.overlayHover) {
            return false
        }
        val currentLive = token.liveState.value
        val activeIdx = hoveredEntryIndexState ?: currentLive.target.currentEntryIndex
        val activeKey = oldSnapshot.entryOrNull(activeIdx)?.key ?: currentLive.target.targetKey

        // Current-workspace source targets disappear when sources are revoked/replaced (§3).
        if (activeKey is ContextAxisTargetKey.CurrentSource) return false
        val newEntryIndex = newSnapshot.entryIndexOfKey(activeKey) ?: return false
        val newEntry = newSnapshot.entryOrNull(newEntryIndex) ?: return false

        val remappedPair = remapHoverRangeAndContext(
            oldHitContext = currentLive.target.hitContext,
            oldRange = currentLive.target.range,
            oldSnapshot = oldSnapshot,
            newSnapshot = newSnapshot,
            newEntryIndex = newEntryIndex,
        ) ?: return false
        val (newRange, newHitContext) = remappedPair
        val remappedTarget = currentLive.target.copy(
            range = newRange,
            currentEntryIndex = newEntryIndex,
            targetKey = newEntry.key,
            title = newEntry.displayLabel,
            provenanceLabel = newEntry.provenanceLabel,
            hitContext = newHitContext,
        )

        token.directory = directory
        token.snapshot = newSnapshot
        token.prefixRevision = prefixRevision
        token.currentSourcesRevision = currentSourcesRevision
        token.range = newRange
        hoveredEntryIndexState = newEntryIndex
        bridgeState = bridgeState.copy(active = remappedTarget, deferredCandidate = null)
        token.liveState.value = ContextInspectionHoverLiveSnapshot(
            directory = directory,
            snapshot = newSnapshot,
            prefixRevision = prefixRevision,
            currentSourcesRevision = currentSourcesRevision,
            currentSourcesReadAtLabel = currentSourcesReadAtLabel,
            target = remappedTarget,
        )
        return true
    }

    fun onTrackHoverChanged(
        hit: ContextAxisTrackHit?,
        entered: Boolean,
        overlays: ApplicationOverlayState?,
        agent: AgentViewModel,
        viewModel: ContextInspectionViewModel,
        directory: ContextInspectionDirectory?,
        snapshot: ContextAxisViewSnapshot?,
        prefixRevision: Long,
        currentSourcesRevision: Long?,
        currentSourcesReadAtLabel: String?,
        side: SessionSidebarSide,
        renderer: ContextInspectionRenderer,
        currentSourcesState: ContextInspectionCurrentSourcesState,
        hasPendingUpdate: Boolean,
    ) {
        val activeOverlays = overlays ?: return
        val currentToken = activeToken

        // Cross-axis bridge protection: crossing the color track from a mounted side label keeps
        // reading paused and records only the latest track candidate without dropping pause (§2).
        if (currentToken != null &&
            activeOverlays.hover === currentToken.overlayHover &&
            bridgeState.isBridgingAcrossAxis
        ) {
            if (!entered || hit == null) {
                if (hit == null || bridgeState.deferredCandidate?.range == hit.range) {
                    bridgeState = recordContextHoverCrossAxisCandidate(bridgeState, null)
                }
            } else if (snapshot != null && currentToken.snapshot === snapshot) {
                val candidate = buildTrackHoverTarget(snapshot, hit)
                bridgeState = recordContextHoverCrossAxisCandidate(bridgeState, candidate)
            }
            return
        }

        if (!entered || hit == null) {
            if (currentToken != null &&
                activeOverlays.hover === currentToken.overlayHover &&
                currentToken.originSurface == ContextAxisHoverSurface.ColorTrack &&
                (hit == null || currentToken.range == hit.range)
            ) {
                activeOverlays.hoverChanged(currentToken.overlayHover, entered = false)
                if (activeOverlays.hover !== currentToken.overlayHover) {
                    activeToken = null
                    bridgeState = ContextAxisHoverBridgeState.Empty
                    hoveredEntryIndexState = null
                    isPopupReading = false
                    syncReadingPause(
                        viewModel = viewModel,
                        currentOverlayHover = activeOverlays.hover,
                        activeOverviewResume = true,
                    )
                }
            }
            return
        }

        if (!isMounted || isOccludedState || isGestureSilent || !renderer.supportsHover || activeOverlays.menu != null) return
        val activePlacement = placement
        if (activePlacement != null && !activePlacement.isPlaced) return
        if (directory == null || snapshot == null) return
        if (currentSourcesRevision != null && viewModel.expireCurrentSourcesIfNeeded()) {
            return
        }

        if (currentToken != null &&
            activeOverlays.hover === currentToken.overlayHover &&
            currentToken.directory === directory &&
            currentToken.snapshot === snapshot &&
            currentToken.prefixRevision == prefixRevision &&
            currentToken.originSurface == ContextAxisHoverSurface.ColorTrack &&
            currentToken.range == hit.range
        ) {
            activeOverlays.hoverChanged(currentToken.overlayHover, entered = true)
            syncReadingPause(viewModel, activeOverlays.hover, activeOverviewResume = false)
            return
        }

        val target = buildTrackHoverTarget(snapshot, hit) ?: return
        openFreshHoverTarget(
            target = target,
            overlays = activeOverlays,
            agent = agent,
            viewModel = viewModel,
            directory = directory,
            snapshot = snapshot,
            prefixRevision = prefixRevision,
            currentSourcesRevision = currentSourcesRevision,
            currentSourcesReadAtLabel = currentSourcesReadAtLabel,
            side = side,
            renderer = renderer,
            currentSourcesState = currentSourcesState,
            hasPendingUpdate = hasPendingUpdate,
        )
    }

    fun onSideLabelHoverChanged(
        label: ContextAxisSideLabelView?,
        entered: Boolean,
        overlays: ApplicationOverlayState?,
        agent: AgentViewModel,
        viewModel: ContextInspectionViewModel,
        directory: ContextInspectionDirectory?,
        snapshot: ContextAxisViewSnapshot?,
        prefixRevision: Long,
        currentSourcesRevision: Long?,
        currentSourcesReadAtLabel: String?,
        side: SessionSidebarSide,
        renderer: ContextInspectionRenderer,
        currentSourcesState: ContextInspectionCurrentSourcesState,
        hasPendingUpdate: Boolean,
    ) {
        val activeOverlays = overlays ?: return
        val currentToken = activeToken

        if (!entered || label == null) {
            if (currentToken != null &&
                activeOverlays.hover === currentToken.overlayHover &&
                currentToken.originSurface == ContextAxisHoverSurface.SideLabel &&
                (label == null || currentToken.range == label.range)
            ) {
                if (bridgeState.isMounted) {
                    bridgeState = beginContextHoverCrossAxisBridge(bridgeState)
                }
                activeOverlays.hoverChanged(currentToken.overlayHover, entered = false)
                if (activeOverlays.hover !== currentToken.overlayHover) {
                    activeToken = null
                    bridgeState = ContextAxisHoverBridgeState.Empty
                    hoveredEntryIndexState = null
                    isPopupReading = false
                    syncReadingPause(
                        viewModel = viewModel,
                        currentOverlayHover = activeOverlays.hover,
                        activeOverviewResume = true,
                    )
                }
            }
            return
        }

        if (!isMounted || isOccludedState || isGestureSilent || !renderer.supportsHover || activeOverlays.menu != null) return
        val activePlacement = placement
        if (activePlacement != null && !activePlacement.isPlaced) return
        if (directory == null || snapshot == null) return
        if (currentSourcesRevision != null && viewModel.expireCurrentSourcesIfNeeded()) {
            return
        }

        if (currentToken != null &&
            activeOverlays.hover === currentToken.overlayHover &&
            currentToken.directory === directory &&
            currentToken.snapshot === snapshot &&
            currentToken.prefixRevision == prefixRevision &&
            currentToken.originSurface == ContextAxisHoverSurface.SideLabel &&
            currentToken.range == label.range
        ) {
            bridgeState = cancelContextHoverCrossAxisBridge(bridgeState)
            activeOverlays.hoverChanged(currentToken.overlayHover, entered = true)
            syncReadingPause(viewModel, activeOverlays.hover, activeOverviewResume = false)
            return
        }

        bridgeState = cancelContextHoverCrossAxisBridge(bridgeState)
        val target = buildSideLabelHoverTarget(snapshot, label) ?: return
        openFreshHoverTarget(
            target = target,
            overlays = activeOverlays,
            agent = agent,
            viewModel = viewModel,
            directory = directory,
            snapshot = snapshot,
            prefixRevision = prefixRevision,
            currentSourcesRevision = currentSourcesRevision,
            currentSourcesReadAtLabel = currentSourcesReadAtLabel,
            side = side,
            renderer = renderer,
            currentSourcesState = currentSourcesState,
            hasPendingUpdate = hasPendingUpdate,
        )
    }

    private fun openFreshHoverTarget(
        target: ContextAxisHoverTargetState,
        overlays: ApplicationOverlayState,
        agent: AgentViewModel,
        viewModel: ContextInspectionViewModel,
        directory: ContextInspectionDirectory,
        snapshot: ContextAxisViewSnapshot,
        prefixRevision: Long,
        currentSourcesRevision: Long?,
        currentSourcesReadAtLabel: String?,
        side: SessionSidebarSide,
        renderer: ContextInspectionRenderer,
        currentSourcesState: ContextInspectionCurrentSourcesState,
        hasPendingUpdate: Boolean,
    ) {
        val currentPlacement = placement
        val liveState = mutableStateOf(
            ContextInspectionHoverLiveSnapshot(
                directory = directory,
                snapshot = snapshot,
                prefixRevision = prefixRevision,
                currentSourcesRevision = currentSourcesRevision,
                currentSourcesReadAtLabel = currentSourcesReadAtLabel,
                target = target,
            ),
        )
        val interaction = AxisHoverInteractionImpl(
            side = side,
            liveTarget = { liveState.value.target },
            isPanelMounted = { isMounted },
            placementSnapshot = currentPlacement,
            capturedLayoutToken = currentPlacement?.layoutToken,
        )
        var createdHover: ApplicationOverlayHover.ContextAxis? = null
        val binding = ContextInspectionHoverBinding(
            agent = agent,
            viewModel = viewModel,
            directory = directory,
            snapshot = snapshot,
            prefixRevision = prefixRevision,
            currentSourcesRevision = currentSourcesRevision,
            target = target,
            currentSourcesReadAtLabel = currentSourcesReadAtLabel,
            onPopupMountChanged = { mounted ->
                val expected = createdHover
                if (expected != null && activeToken?.overlayHover === expected && overlays.hover === expected) {
                    isPopupReading = mounted
                    bridgeState = bridgeState.copy(isMounted = mounted)
                    if (!mounted) {
                        bridgeState = cancelContextHoverCrossAxisBridge(bridgeState)
                    }
                    syncReadingPause(
                        viewModel = viewModel,
                        currentOverlayHover = overlays.hover,
                        activeOverviewResume = false,
                    )
                }
            },
            onPopupEntered = {
                val expected = createdHover
                if (expected != null && activeToken?.overlayHover === expected && overlays.hover === expected) {
                    isPopupReading = true
                    bridgeState = cancelContextHoverCrossAxisBridge(bridgeState)
                    syncReadingPause(
                        viewModel = viewModel,
                        currentOverlayHover = overlays.hover,
                        activeOverviewResume = false,
                    )
                }
            },
            onActiveEntryIndexChanged = { entryIndex ->
                val expected = createdHover
                if (expected != null && activeToken?.overlayHover === expected && overlays.hover === expected) {
                    hoveredEntryIndexState = entryIndex
                }
            },
            liveSnapshot = liveState,
        )
        val overlayHover = ApplicationOverlayHover.ContextAxis(
            side = side,
            interaction = interaction,
            binding = binding,
            rowIdentity = interaction,
            onGraceExpired = {
                val expected = createdHover ?: return@ContextAxis
                promoteDeferredCandidateAfterGrace(
                    expiredHover = expected,
                    overlays = overlays,
                    agent = agent,
                    viewModel = viewModel,
                    directory = directory,
                    snapshot = snapshot,
                    prefixRevision = prefixRevision,
                    currentSourcesRevision = currentSourcesRevision,
                    currentSourcesReadAtLabel = currentSourcesReadAtLabel,
                    side = side,
                    renderer = renderer,
                )
            },
        )
        createdHover = overlayHover
        val token = ActiveHoverToken(
            directory = directory,
            snapshot = snapshot,
            prefixRevision = prefixRevision,
            currentSourcesRevision = currentSourcesRevision,
            originSurface = target.originSurface,
            range = target.range,
            liveState = liveState,
            overlayHover = overlayHover,
        )
        // Install new token BEFORE replacing overlay hover so reading pause NEVER releases mid-swap (§2).
        activeToken = token
        bridgeState = ContextAxisHoverBridgeState(
            active = target,
            isMounted = false,
            isBridgingAcrossAxis = false,
            deferredCandidate = null,
        )
        hoveredEntryIndexState = target.currentEntryIndex
        syncReadingPause(viewModel, overlayHover, activeOverviewResume = false)

        overlays.hoverChanged(overlayHover, entered = true)
        if (overlays.hover !== overlayHover) {
            activeToken = null
            bridgeState = ContextAxisHoverBridgeState.Empty
            hoveredEntryIndexState = null
            isPopupReading = false
            syncReadingPause(viewModel, overlays.hover, activeOverviewResume = false)
        }
    }

    private fun promoteDeferredCandidateAfterGrace(
        expiredHover: ApplicationOverlayHover.ContextAxis,
        overlays: ApplicationOverlayState,
        agent: AgentViewModel,
        viewModel: ContextInspectionViewModel,
        directory: ContextInspectionDirectory,
        snapshot: ContextAxisViewSnapshot,
        prefixRevision: Long,
        currentSourcesRevision: Long?,
        currentSourcesReadAtLabel: String?,
        side: SessionSidebarSide,
        renderer: ContextInspectionRenderer,
    ) {
        val currentToken = activeToken
        if (currentToken == null || currentToken.overlayHover !== expiredHover) return
        val deferred = settleContextHoverCrossAxisBridge(bridgeState)
        val canPromote = deferred != null &&
            isMounted &&
            !isOccludedState &&
            !isGestureSilent &&
            renderer.supportsHover &&
            overlays.menu == null &&
            (placement == null || placement?.isPlaced == true) &&
            currentDirectoryRef === directory &&
            currentSnapshotRef === snapshot &&
            currentPrefixRevision == prefixRevision &&
            currentSourcesRevisionRef == currentSourcesRevision &&
            deferred.range.endExclusive <= snapshot.entryCount

        if (canPromote) {
            // Directly hand off to deferred target WITHOUT dropping reading pause in between (§2).
            openFreshHoverTarget(
                target = deferred,
                overlays = overlays,
                agent = agent,
                viewModel = viewModel,
                directory = directory,
                snapshot = snapshot,
                prefixRevision = prefixRevision,
                currentSourcesRevision = currentSourcesRevision,
                currentSourcesReadAtLabel = currentSourcesReadAtLabel,
                side = side,
                renderer = renderer,
                currentSourcesState = viewModel.state.value.currentSources,
                hasPendingUpdate = viewModel.state.value.hasPendingUpdate,
            )
            return
        }

        activeToken = null
        bridgeState = ContextAxisHoverBridgeState.Empty
        hoveredEntryIndexState = null
        isPopupReading = false
        // Natural pointer exit grace expiration with no replacement target is an active return to overview (§3, #4b).
        syncReadingPause(
            viewModel = viewModel,
            currentOverlayHover = overlays.hover,
            activeOverviewResume = true,
        )
    }
}

internal data class ReconcileGraphResult(
    val snapshot: ContextAxisViewSnapshot?,
    val dismissOwnedHover: Boolean,
)

private data class ResolvedImmediatePayload(
    val body: ContextInspectionHoverBodyState,
    val disclosureNote: String?,
)

private data class ResolvedHoverPayload(
    val targetKey: ContextAxisTargetKey,
    val contentRevision: Any?,
    val requestedBlock: Int?,
    val retryNonce: Int,
    val body: ContextInspectionHoverBodyState,
    val toolCallFormat: ContextToolCallFormat?,
    val retryable: Boolean,
    val disclosureNote: String?,
)

private data class CachedHoverLineIndex(
    val identity: ContextBlockContentIdentity,
    val index: ContextBlockLineIndex,
)

private fun buildTrackHoverTarget(
    snapshot: ContextAxisViewSnapshot,
    hit: ContextAxisTrackHit,
): ContextAxisHoverTargetState? {
    val entryIndex = hit.range.startInclusive
    val entry = snapshot.entryOrNull(entryIndex) ?: return null
    val hitContext = when (hit) {
        is ContextAxisTrackHit.Band -> when (val band = hit.band) {
            is ContextAxisBandView.SingleItem ->
                ContextAxisHoverHitContext.SingleItem(band.entryIndex)
            is ContextAxisBandView.DenseCluster ->
                ContextAxisHoverHitContext.DenseCluster(
                    range = band.range,
                    measuredTokens = band.measuredTokens,
                    shareOfAxis = band.shareOfAxis,
                    itemCount = band.range.count,
                    unmeasuredCount = band.unmeasuredCount,
                )
        }
        is ContextAxisTrackHit.Notch ->
            ContextAxisHoverHitContext.EdgeNotch(
                range = hit.notch.range,
                itemCount = hit.notch.count,
                unmeasuredCount = hit.notch.unmeasuredCount,
            )
    }
    return ContextAxisHoverTargetState(
        range = hit.range,
        currentEntryIndex = entryIndex,
        anchorY = hit.anchorY,
        originSurface = ContextAxisHoverSurface.ColorTrack,
        targetKey = entry.key,
        title = entry.displayLabel,
        provenanceLabel = entry.provenanceLabel,
        hitContext = hitContext,
    )
}

private fun buildSideLabelHoverTarget(
    snapshot: ContextAxisViewSnapshot,
    label: ContextAxisSideLabelView,
): ContextAxisHoverTargetState? {
    val entryIndex = label.range.startInclusive
    val entry = snapshot.entryOrNull(entryIndex) ?: return null
    val hitContext = when (val kind = label.kind) {
        is ContextAxisSideLabelKind.ParentGroup ->
            ContextAxisHoverHitContext.ParentGroup(kind.summary)
        is ContextAxisSideLabelKind.Subclass ->
            ContextAxisHoverHitContext.Subclass(
                summary = kind.summary,
                parentShortLabel = label.parentShortLabel
                    ?: contextAxisParentGroupShortLabel(kind.summary.parentGroup),
            )
        is ContextAxisSideLabelKind.SingleItem ->
            ContextAxisHoverHitContext.SingleItem(kind.entryIndex)
    }
    return ContextAxisHoverTargetState(
        range = label.range,
        currentEntryIndex = entryIndex,
        anchorY = label.anchorY,
        originSurface = ContextAxisHoverSurface.SideLabel,
        targetKey = entry.key,
        title = entry.displayLabel,
        provenanceLabel = entry.provenanceLabel,
        hitContext = hitContext,
    )
}

private fun remapHoverRangeAndContext(
    oldHitContext: ContextAxisHoverHitContext,
    oldRange: ContextAxisEntryRange,
    oldSnapshot: ContextAxisViewSnapshot,
    newSnapshot: ContextAxisViewSnapshot,
    newEntryIndex: Int,
): Pair<ContextAxisEntryRange, ContextAxisHoverHitContext>? = when (oldHitContext) {
    is ContextAxisHoverHitContext.ParentGroup -> {
        val nextGroup = newSnapshot.parentGroups.firstOrNull { it.kind == oldHitContext.summary.kind }
        if (nextGroup == null || newEntryIndex !in nextGroup.range) {
            null
        } else {
            nextGroup.range to ContextAxisHoverHitContext.ParentGroup(nextGroup)
        }
    }
    is ContextAxisHoverHitContext.Subclass -> {
        val nextSub = newSnapshot.subclasses.firstOrNull { it.kind == oldHitContext.summary.kind }
        if (nextSub == null || newEntryIndex !in nextSub.range) {
            null
        } else {
            nextSub.range to ContextAxisHoverHitContext.Subclass(nextSub, oldHitContext.parentShortLabel)
        }
    }
    is ContextAxisHoverHitContext.SingleItem -> {
        ContextAxisEntryRange(newEntryIndex, newEntryIndex + 1) to
            ContextAxisHoverHitContext.SingleItem(newEntryIndex)
    }
    is ContextAxisHoverHitContext.DenseCluster,
    is ContextAxisHoverHitContext.EdgeNotch,
    -> {
        var minIdx = Int.MAX_VALUE
        var maxIdx = -1
        for (i in oldRange.startInclusive until oldRange.endExclusive) {
            val oldKey = oldSnapshot.entryOrNull(i)?.key ?: continue
            if (oldKey is ContextAxisTargetKey.CurrentSource) continue
            val mapped = newSnapshot.entryIndexOfKey(oldKey) ?: continue
            if (mapped < minIdx) minIdx = mapped
            if (mapped > maxIdx) maxIdx = mapped
        }
        if (minIdx > maxIdx || newEntryIndex !in minIdx..maxIdx) {
            null
        } else {
            val remappedRange = ContextAxisEntryRange(minIdx, maxIdx + 1)
            val nextContext = if (oldHitContext is ContextAxisHoverHitContext.DenseCluster) {
                var measured = 0L
                var unmeasured = 0
                for (i in remappedRange.startInclusive until remappedRange.endExclusive) {
                    val w = newSnapshot.entryAt(i).weight
                    measured += w.mass
                    if (w.isUnmeasured) unmeasured += 1
                }
                val share = if (newSnapshot.totalMeasuredTokens > 0L) {
                    measured.toDouble() / newSnapshot.totalMeasuredTokens.toDouble()
                } else {
                    null
                }
                ContextAxisHoverHitContext.DenseCluster(
                    range = remappedRange,
                    measuredTokens = measured,
                    shareOfAxis = share,
                    itemCount = remappedRange.count,
                    unmeasuredCount = unmeasured,
                )
            } else {
                var unmeasured = 0
                for (i in remappedRange.startInclusive until remappedRange.endExclusive) {
                    if (newSnapshot.entryAt(i).weight.isUnmeasured) unmeasured += 1
                }
                ContextAxisHoverHitContext.EdgeNotch(
                    range = remappedRange,
                    itemCount = remappedRange.count,
                    unmeasuredCount = unmeasured,
                )
            }
            remappedRange to nextContext
        }
    }
}

private fun mapHoverReadResult(
    result: ContextInspectionHoverResult,
    expectedTarget: ContextHoverTarget?,
    expectedSnapshotRevision: Long?,
    expectedSourceIndex: Int?,
    targetKey: ContextAxisTargetKey,
    contentRevision: Any?,
    requestedBlock: Int?,
    retryNonce: Int,
    onDismiss: () -> Unit,
): ResolvedHoverPayload? = when (result) {
    is ContextInspectionHoverResult.HistoryOrSetting -> {
        if (expectedTarget != null && result.found.target == expectedTarget) {
            val toolCallFormat = (result.found as? ContextHoverFound.History)?.toolCallFormat
            ResolvedHoverPayload(
                targetKey = targetKey,
                contentRevision = contentRevision,
                requestedBlock = requestedBlock,
                retryNonce = retryNonce,
                body = result.found.body.toHoverBodyState(),
                toolCallFormat = toolCallFormat,
                retryable = false,
                disclosureNote = null,
            )
        } else {
            ResolvedHoverPayload(
                targetKey = targetKey,
                contentRevision = contentRevision,
                requestedBlock = requestedBlock,
                retryNonce = retryNonce,
                body = ContextInspectionHoverBodyState.LoadFailed,
                toolCallFormat = null,
                retryable = false,
                disclosureNote = null,
            )
        }
    }
    is ContextInspectionHoverResult.CurrentSource -> {
        val body = if (expectedSnapshotRevision != null &&
            expectedSourceIndex != null &&
            result.snapshotRevision == expectedSnapshotRevision &&
            result.index == expectedSourceIndex
        ) {
            result.body.toHoverBodyState()
        } else {
            ContextInspectionHoverBodyState.LoadFailed
        }
        ResolvedHoverPayload(
            targetKey = targetKey,
            contentRevision = contentRevision,
            requestedBlock = requestedBlock,
            retryNonce = retryNonce,
            body = body,
            toolCallFormat = null,
            retryable = false,
            disclosureNote = null,
        )
    }
    ContextInspectionHoverResult.StaleOrSuperseded -> {
        onDismiss()
        null
    }
    ContextInspectionHoverResult.SnapshotUnavailable -> ResolvedHoverPayload(
        targetKey = targetKey,
        contentRevision = contentRevision,
        requestedBlock = requestedBlock,
        retryNonce = retryNonce,
        body = ContextInspectionHoverBodyState.SnapshotUnavailable,
        toolCallFormat = null,
        retryable = false,
        disclosureNote = null,
    )
    ContextInspectionHoverResult.SourceUnavailable -> ResolvedHoverPayload(
        targetKey = targetKey,
        contentRevision = contentRevision,
        requestedBlock = requestedBlock,
        retryNonce = retryNonce,
        body = ContextInspectionHoverBodyState.SourceUnavailable,
        toolCallFormat = null,
        retryable = true,
        disclosureNote = null,
    )
    is ContextInspectionHoverResult.Failed -> {
        if (contextInspectionStatusPresentation(result.code.toPanelStatus(), result.retryable).clearsAxisState) {
            onDismiss()
            null
        } else {
            ResolvedHoverPayload(
                targetKey = targetKey,
                contentRevision = contentRevision,
                requestedBlock = requestedBlock,
                retryNonce = retryNonce,
                body = ContextInspectionHoverBodyState.LoadFailed,
                toolCallFormat = null,
                retryable = result.retryable,
                disclosureNote = null,
            )
        }
    }
}

private fun ContextHoverBody.toHoverBodyState(): ContextInspectionHoverBodyState = when (this) {
    is ContextTextBody.Content -> ContextInspectionHoverBodyState.TextBlock(
        block = block,
        lastBlock = lastBlock,
        startUtf16 = start,
        totalUtf16 = total,
        text = text,
    )
    is ContextTextBody.Restricted -> ContextInspectionHoverBodyState.Restricted(
        reason = reason,
        explanation = contextRestrictedReasonLabel(reason),
    )
    is ContextHoverBody.Media -> ContextInspectionHoverBodyState.Media(
        category = category,
        safeDetail = safeDetail,
        explanation = contextMediaPlaceholderLabel(category, safeDetail),
    )
    ContextHoverBody.Unknown -> ContextInspectionHoverBodyState.Unknown
}

private fun ContextInspectionAxisStatusCode.toPanelStatus(): ContextInspectionPanelStatus = when (this) {
    ContextInspectionAxisStatusCode.TimedOut -> ContextInspectionPanelStatus.TimedOut
    ContextInspectionAxisStatusCode.AccessDenied -> ContextInspectionPanelStatus.AccessDenied
    ContextInspectionAxisStatusCode.AuthenticationExpired -> ContextInspectionPanelStatus.AuthenticationExpired
    ContextInspectionAxisStatusCode.AgentUnavailable -> ContextInspectionPanelStatus.AgentUnavailable
    ContextInspectionAxisStatusCode.ProtocolIncompatible -> ContextInspectionPanelStatus.ProtocolIncompatible
    ContextInspectionAxisStatusCode.GenerationChanged -> ContextInspectionPanelStatus.GenerationChanged
    ContextInspectionAxisStatusCode.LoadFailed -> ContextInspectionPanelStatus.LoadFailed
}

private fun ContextInspectionSourceIssue.toWorkspaceSourceIssueCode(): ContextWorkspaceSourceIssueCode = when (this) {
    ContextInspectionSourceIssue.WorkingDirectoryMissing -> ContextWorkspaceSourceIssueCode.WorkingDirectoryMissing
    ContextInspectionSourceIssue.EnvironmentOffline -> ContextWorkspaceSourceIssueCode.EnvironmentOffline
    ContextInspectionSourceIssue.ScanTruncated -> ContextWorkspaceSourceIssueCode.ScanTruncated
    ContextInspectionSourceIssue.OptionalSourceFailed -> ContextWorkspaceSourceIssueCode.OptionalSourceFailed
    ContextInspectionSourceIssue.MergeTailDropped -> ContextWorkspaceSourceIssueCode.MergeTailDropped
    ContextInspectionSourceIssue.ProjectBudgetTruncated -> ContextWorkspaceSourceIssueCode.ProjectBudgetTruncated
    ContextInspectionSourceIssue.SnapshotLimitReached -> ContextWorkspaceSourceIssueCode.SnapshotLimitReached
}

private fun ContextInspectionCurrentSourcesState.toWorkspaceSourcesStatus(): ContextWorkspaceSourcesStatus = when (this) {
    ContextInspectionCurrentSourcesState.NotLoaded -> ContextWorkspaceSourcesStatus.NotLoaded
    ContextInspectionCurrentSourcesState.Loading -> ContextWorkspaceSourcesStatus.Loading
    is ContextInspectionCurrentSourcesState.Ready -> {
        val readAtLabel = formatReadAtLabelOrNull(snapshot.readAt)
        when (snapshot.coverage) {
            ContextInspectionSourceCoverage.Complete ->
                if (snapshot.items.isEmpty()) {
                    ContextWorkspaceSourcesStatus.CompleteEmpty(readAtLabel)
                } else {
                    ContextWorkspaceSourcesStatus.Complete(snapshot.items.size, readAtLabel)
                }
            ContextInspectionSourceCoverage.Partial -> ContextWorkspaceSourcesStatus.Partial(
                itemCount = snapshot.items.size,
                issues = snapshot.issues.map(ContextInspectionSourceIssue::toWorkspaceSourceIssueCode),
                readAtLabel = readAtLabel,
            )
            ContextInspectionSourceCoverage.Unavailable -> ContextWorkspaceSourcesStatus.Unavailable(
                issues = snapshot.issues.map(ContextInspectionSourceIssue::toWorkspaceSourceIssueCode),
            )
        }
    }
    is ContextInspectionCurrentSourcesState.Unavailable -> ContextWorkspaceSourcesStatus.Unavailable(
        issues = issues.map(ContextInspectionSourceIssue::toWorkspaceSourceIssueCode),
    )
    ContextInspectionCurrentSourcesState.Expired -> ContextWorkspaceSourcesStatus.SnapshotExpired
    ContextInspectionCurrentSourcesState.AccessDenied -> ContextWorkspaceSourcesStatus.AccessDenied
    ContextInspectionCurrentSourcesState.Busy -> ContextWorkspaceSourcesStatus.Busy
    is ContextInspectionCurrentSourcesState.Failed -> ContextWorkspaceSourcesStatus.Failed(retryable = retryable)
}

private fun ContextInspectionCurrentSourcesSnapshot.toMergedSourcesIdentity(): MergedSourcesIdentity =
    MergedSourcesIdentity(
        revision = revision,
        settingsPosition = settingsPosition,
        runner = runner,
        meterId = meterId,
        coverage = coverage,
        items = items,
    )

private fun ContextInspectionCurrentSourcesSnapshot.toAxisWorkspaceSources(): ContextAxisWorkspaceSources =
    ContextAxisWorkspaceSources(
        settingsPosition = settingsPosition,
        runner = runner,
        meterId = meterId,
        items = items.map { item ->
            ContextAxisWorkspaceSourceItem(
                index = item.index,
                kind = when (item.kind) {
                    ContextInspectionSourceKind.Skill -> ContextAxisWorkspaceSourceKind.Skill
                    ContextInspectionSourceKind.AgentsMd -> ContextAxisWorkspaceSourceKind.AgentsMd
                },
                measure = when (val m = item.measure) {
                    is ContextInspectionSourceMeasure.Measured ->
                        ContextAxisWorkspaceSourceMeasure.Measured(m.estimatedTokens)
                    is ContextInspectionSourceMeasure.Restricted ->
                        ContextAxisWorkspaceSourceMeasure.Restricted(m.reason)
                },
            )
        },
    )

private fun ContextAxisTemplateKind.toInternalTemplateKind(): ContextLocalTemplateKind = when (this) {
    ContextAxisTemplateKind.KodexCli -> ContextLocalTemplateKind.KodexCli
    ContextAxisTemplateKind.BuiltInRuntime -> ContextLocalTemplateKind.BuiltInRuntime
    ContextAxisTemplateKind.AcpRuntime -> ContextLocalTemplateKind.AcpRuntime
}

private fun formatReadAtLabelOrNull(instant: Instant): String? =
    try {
        formatPopupTimestamp(instant, TimeZone.currentSystemDefault())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
