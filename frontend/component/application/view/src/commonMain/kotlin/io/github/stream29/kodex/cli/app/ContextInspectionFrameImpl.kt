package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import io.github.stream29.kodex.agentstorage.contract.ContextHoverBody
import io.github.stream29.kodex.agentstorage.contract.ContextHoverTarget
import io.github.stream29.kodex.agentstorage.contract.ContextTextBody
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
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionSourceKind
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionSourceMeasure
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionViewModel
import io.github.stream29.kodex.frontend.component.widgets.components.formatPopupTimestamp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.datetime.TimeZone
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

@Composable
public actual fun ContextInspectionSidebarContent(
    side: SessionSidebarSide,
    selectedAgent: AgentViewModel?,
    renderer: ContextInspectionRenderer,
    overlays: ApplicationOverlayState?,
) {
    if (selectedAgent == null) {
        ContextInspectionStaticStatusContent(
            side = side,
            status = ContextInspectionPanelStatus.NoAgentSelected,
            renderer = renderer,
            overlays = overlays,
            onRetry = null,
        )
        return
    }
    val viewModel = selectedAgent.contextInspection
    key(ApplicationChildKey(selectedAgent), ApplicationChildKey(viewModel)) {
        val controller = remember(ApplicationChildKey(selectedAgent), ApplicationChildKey(viewModel)) {
            ContextInspectionPanelController()
        }
        val latestOverlays by rememberUpdatedState(overlays)
        val latestRenderer by rememberUpdatedState(renderer)
        val latestSide by rememberUpdatedState(side)

        DisposableEffect(controller) {
            controller.isMounted = true
            viewModel.openPanel()
            onDispose {
                controller.isMounted = false
                controller.dismissOwnedHover(latestOverlays, viewModel)
                viewModel.closePanel()
            }
        }

        val lifecycle = selectedAgent.lifecycle.collectAsState().value
        val liveHead = selectedAgent.head.collectAsState().value
        val inspectionState = viewModel.state.collectAsState().value

        val isAgentOpen = lifecycle == AgentLifecycleState.Open
        val panelStatus: ContextInspectionPanelStatus? = if (!isAgentOpen) {
            ContextInspectionPanelStatus.AgentUnavailable
        } else {
            when (val axis = inspectionState.axis) {
                ContextInspectionAxisState.Idle -> ContextInspectionPanelStatus.Loading
                is ContextInspectionAxisState.NoCommittedHistory -> ContextInspectionPanelStatus.NoCommittedHistory
                is ContextInspectionAxisState.Loading -> ContextInspectionPanelStatus.Loading
                is ContextInspectionAxisState.Ready -> null
                is ContextInspectionAxisState.TooManyItems -> ContextInspectionPanelStatus.TooManyItems(axis.limit)
                is ContextInspectionAxisState.Failed -> axis.code.toPanelStatus()
                is ContextInspectionAxisState.Cleared -> axis.code.toPanelStatus()
            }
        }
        val statusPresentation = panelStatus?.let(::contextInspectionStatusPresentation)

        val observedRevertClock = (inspectionState.latestHead ?: liveHead).revertClock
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

        val effectiveSnapshot = remember(
            ApplicationChildKey(effectiveDirectory),
            inspectionState.prefixRevision,
            matchedSourcesSnapshot,
        ) {
            effectiveDirectory?.let { dir ->
                val localWeights = contextLocalTemplateWeights(dir.savedPrefix.runner, dir.meterId)
                val templateWeights = localWeights?.let { weights ->
                    ContextAxisTemplateWeights(
                        cliEstimatedTokens = weights.cliEstimatedTokens,
                        runtimeEstimatedTokens = weights.runtimeEstimatedTokens,
                        clientVersion = ContextInspectionClientVersion,
                    )
                }
                buildContextAxisViewSnapshot(
                    savedPrefix = dir.savedPrefix,
                    cut = dir.cut,
                    historyItems = dir.items,
                    meterId = dir.meterId,
                    templates = templateWeights,
                    currentSources = matchedSourcesSnapshot?.toAxisWorkspaceSources(),
                )
            }
        }

        controller.bindCurrentSnapshot(
            directory = effectiveDirectory,
            snapshot = effectiveSnapshot,
            prefixRevision = inspectionState.prefixRevision,
            currentSourcesRevision = matchedSourcesSnapshot?.revision,
        )

        val viewport = controller.viewportFor(effectiveSnapshot)
        val gestureSilenceEpoch = controller.gestureSilenceEpoch

        LaunchedEffect(controller, gestureSilenceEpoch) {
            if (gestureSilenceEpoch > 0L) {
                delay(ContextInspectionUiSpec.WebScrollEdgeSilenceMillis.milliseconds)
                controller.endGestureSilence(gestureSilenceEpoch)
            }
        }

        LaunchedEffect(
            ApplicationChildKey(effectiveSnapshot),
            ApplicationChildKey(effectiveDirectory),
            inspectionState.prefixRevision,
            statusPresentation?.clearsAxisState,
            isAgentOpen,
        ) {
            controller.resetViewportForSnapshot(effectiveSnapshot)
            controller.dismissOwnedHover(latestOverlays, viewModel)
        }

        val currentOverlayHover = overlays?.hover
        LaunchedEffect(currentOverlayHover) {
            controller.syncWithOverlayHover(currentOverlayHover)
        }

        val effectiveSupportsHover = overlays != null && renderer.supportsHover
        LaunchedEffect(effectiveSupportsHover) {
            if (!effectiveSupportsHover) {
                controller.dismissOwnedHover(latestOverlays, viewModel)
            }
        }

        val workspaceSourcesStatus = inspectionState.currentSources.toWorkspaceSourcesStatus()
        val hasNewerHead = isAgentOpen &&
            effectiveSnapshot != null &&
            inspectionState.hasNewerHead &&
            inspectionState.axis !is ContextInspectionAxisState.Loading

        val baseHeader = buildContextInspectionHeaderState(
            snapshot = effectiveSnapshot,
            viewport = viewport,
            hasNewerHead = hasNewerHead,
            currentSourcesStatus = workspaceSourcesStatus,
        )
        val header = if (effectiveSnapshot == null || effectiveDirectory == null || !isAgentOpen) {
            baseHeader.copy(
                currentSources = baseHeader.currentSources.copy(canTriggerRead = false),
            )
        } else if (workspaceSourcesStatus == ContextWorkspaceSourcesStatus.NotLoaded) {
            val prefixShape = remember(effectiveDirectory.savedPrefix) {
                contextLocalPrefixShape(effectiveDirectory.savedPrefix.runner, effectiveDirectory.savedPrefix)
            }
            baseHeader.copy(
                currentSources = baseHeader.currentSources.copy(
                    detailMessages = listOf(prefixShape.dynamicSourcesScopeNote),
                ),
            )
        } else {
            baseHeader
        }

        val activeHoveredEntryIndex = controller.visibleHoveredEntryIndex(currentOverlayHover)
        val panelViewState = ContextInspectionPanelViewState(
            header = header,
            status = statusPresentation,
            snapshot = effectiveSnapshot,
            viewport = viewport,
            activeHoveredEntryIndex = activeHoveredEntryIndex,
            supportsHover = effectiveSupportsHover,
            structureOnlyNotice = if (effectiveSupportsHover) null else ContextInspectionUiSpec.StructureOnlyNoticeLabel,
        )

        val latestDirectory by rememberUpdatedState(effectiveDirectory)
        val latestSnapshot by rememberUpdatedState(effectiveSnapshot)
        val latestPrefixRevision by rememberUpdatedState(inspectionState.prefixRevision)
        val latestCurrentSourcesRevision by rememberUpdatedState(matchedSourcesSnapshot?.revision)

        val canReadCurrentSources = isAgentOpen &&
            effectiveSnapshot != null &&
            header.currentSources.canTriggerRead
        val canRetryAxis = isAgentOpen && statusPresentation?.canRetry == true

        val actions = remember(
            controller,
            selectedAgent,
            viewModel,
            hasNewerHead,
            canReadCurrentSources,
            canRetryAxis,
        ) {
            fun onAxisGesture() {
                controller.dismissOwnedHover(latestOverlays, viewModel)
                controller.beginGestureSilence()
            }
            ContextInspectionPanelActions(
                onZoomIn = {
                    val snapshot = latestSnapshot
                    val current = controller.viewportFor(snapshot)
                    val step = zoomContextAxisViewportByButton(current, zoomIn = true)
                    if (step.changed) {
                        controller.setViewport(snapshot, step.viewport)
                        onAxisGesture()
                    }
                },
                onZoomOut = {
                    val snapshot = latestSnapshot
                    val current = controller.viewportFor(snapshot)
                    val step = zoomContextAxisViewportByButton(current, zoomIn = false)
                    if (step.changed) {
                        controller.setViewport(snapshot, step.viewport)
                        onAxisGesture()
                    }
                },
                onResetFit = {
                    val snapshot = latestSnapshot
                    val current = controller.viewportFor(snapshot)
                    val fit = ContextAxisViewportState.fit(snapshot?.totalMeasuredTokens ?: 0L)
                    if (current != fit) {
                        controller.setViewport(snapshot, fit)
                        onAxisGesture()
                    } else {
                        controller.dismissOwnedHover(latestOverlays, viewModel)
                    }
                },
                onViewportChanged = { nextViewport ->
                    val snapshot = latestSnapshot
                    val current = controller.viewportFor(snapshot)
                    if (snapshot != null && nextViewport.totalMass == snapshot.totalMeasuredTokens && nextViewport != current) {
                        controller.setViewport(snapshot, nextViewport)
                        onAxisGesture()
                    }
                },
                onInspectLatest = if (hasNewerHead) {
                    {
                        controller.dismissOwnedHover(latestOverlays, viewModel)
                        viewModel.inspectLatest()
                    }
                } else {
                    null
                },
                onReadCurrentSources = if (canReadCurrentSources) {
                    {
                        controller.dismissOwnedHover(latestOverlays, viewModel)
                        viewModel.readCurrentSources()
                    }
                } else {
                    null
                },
                onRetry = if (canRetryAxis) {
                    {
                        controller.dismissOwnedHover(latestOverlays, viewModel)
                        viewModel.retryAxis()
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
                        side = latestSide,
                        renderer = latestRenderer,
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
                        side = latestSide,
                        renderer = latestRenderer,
                    )
                },
                onDismissHover = {
                    controller.dismissOwnedHover(latestOverlays, viewModel)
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
            contextInspectionStatusPresentation(axis.code.toPanelStatus()).clearsAxisState
        is ContextInspectionAxisState.TooManyItems,
        is ContextInspectionAxisState.NoCommittedHistory,
        ContextInspectionAxisState.Idle,
        -> true
        is ContextInspectionAxisState.Loading,
        is ContextInspectionAxisState.Ready,
        -> false
    }
    val observedRevertClock = (inspectionState.latestHead ?: liveHead)?.revertClock
    val valid = selectedAgent === binding.agent &&
        lifecycle == AgentLifecycleState.Open &&
        isSideVisible(hover.side) &&
        interaction.isPlaced &&
        renderer.supportsHover &&
        !statusClearsAxis &&
        inspectionState.activeDirectory === binding.directory &&
        inspectionState.prefixRevision == binding.prefixRevision &&
        (observedRevertClock == null || observedRevertClock == binding.directory.head.revertClock) &&
        binding.target.range.endExclusive <= binding.snapshot.entries.size

    LaunchedEffect(hover, valid) {
        if (!valid) state.dismissHover(hover)
    }
    if (!valid) return

    var delayed by remember(hover) { mutableStateOf(false) }
    LaunchedEffect(hover) {
        delay(ContextInspectionUiSpec.HoverOpenDelayMillis.milliseconds)
        delayed = true
    }
    if (!delayed) return

    DisposableEffect(hover) {
        onDispose {
            state.contextAxisPopupMountChanged(hover, false)
            binding.onPopupMountChanged(false)
            binding.viewModel.cancelHoverReads()
        }
    }

    var popupMounted by remember(hover) { mutableStateOf(false) }
    var activeEntryIndex by remember(hover) { mutableStateOf(binding.target.currentEntryIndex) }
    var requestedBlock by remember(hover) { mutableStateOf<Int?>(0) }
    var alignToBottomOnOpen by remember(hover) { mutableStateOf(false) }
    var retryNonce by remember(hover) { mutableStateOf(0) }
    var resolvedPayload by remember(hover) { mutableStateOf<ResolvedHoverPayload?>(null) }

    val currentEntry = binding.snapshot.entries.getOrNull(activeEntryIndex)
    if (currentEntry == null) {
        LaunchedEffect(hover, activeEntryIndex) { state.dismissHover(hover) }
        return
    }

    val hasSufficientSpace = interaction.hasSufficientSpace && renderer.hasSufficientHoverSpace(interaction)

    val identityLocalHover = remember(currentEntry, binding.snapshot.runner, binding.directory.agentId) {
        if (currentEntry.key is ContextAxisTargetKey.AgentIdentity) {
            resolveContextLocalHoverOrNull(
                key = ContextAxisEntryKey.AgentIdentity,
                runner = binding.snapshot.runner,
                selectedAgentId = binding.directory.agentId,
                block = 0,
            )
        } else {
            null
        }
    }

    val effectiveProvenanceLabel = remember(currentEntry, identityLocalHover) {
        if (currentEntry.key is ContextAxisTargetKey.AgentIdentity && identityLocalHover != null) {
            "${identityLocalHover.subtitle} · ${currentEntry.provenanceLabel}"
        } else {
            currentEntry.provenanceLabel
        }
    }

    val currentTarget = remember(binding.target, activeEntryIndex, currentEntry, effectiveProvenanceLabel) {
        if (activeEntryIndex == binding.target.currentEntryIndex &&
            currentEntry.key == binding.target.targetKey &&
            effectiveProvenanceLabel == binding.target.provenanceLabel
        ) {
            binding.target
        } else {
            binding.target.copy(
                currentEntryIndex = activeEntryIndex,
                targetKey = currentEntry.key,
                title = currentEntry.displayLabel,
                provenanceLabel = effectiveProvenanceLabel,
            )
        }
    }

    val immediatePayload = remember(hasSufficientSpace, currentEntry, identityLocalHover) {
        if (!hasSufficientSpace) {
            ResolvedImmediatePayload(
                body = ContextInspectionHoverBodyState.InsufficientSpace,
                subtitle = null,
                disclosureNote = null,
            )
        } else if (currentEntry.key is ContextAxisTargetKey.AgentIdentity) {
            ResolvedImmediatePayload(
                body = ContextInspectionHoverBodyState.IdentityMarker,
                subtitle = identityLocalHover?.subtitle,
                disclosureNote = identityLocalHover?.disclosureNote,
            )
        } else {
            immediateContextHoverBodyOrNull(currentEntry)?.let { placeholder ->
                ResolvedImmediatePayload(body = placeholder, subtitle = null, disclosureNote = null)
            }
        }
    }

    val latestAgent by rememberUpdatedState(selectedAgent)
    val latestVisibility by rememberUpdatedState(isSideVisible)
    val latestRenderer by rememberUpdatedState(renderer)

    fun isStillCurrent(): Boolean {
        if (state.hover !== hover || !popupMounted || !interaction.isPlaced) return false
        if (!interaction.hasSufficientSpace || !latestRenderer.hasSufficientHoverSpace(interaction)) return false
        val agent = latestAgent
        if (agent !== binding.agent || !latestVisibility(hover.side)) return false
        if (agent.lifecycle.value != AgentLifecycleState.Open) return false
        val liveState = binding.viewModel.state.value
        if (liveState.activeDirectory !== binding.directory) return false
        if (liveState.prefixRevision != binding.prefixRevision) return false
        val currentClock = (liveState.latestHead ?: agent.head.value).revertClock
        if (currentClock != binding.directory.head.revertClock) return false
        val liveAxis = liveState.axis
        if (liveAxis is ContextInspectionAxisState.Cleared ||
            liveAxis is ContextInspectionAxisState.TooManyItems ||
            liveAxis is ContextInspectionAxisState.NoCommittedHistory ||
            liveAxis is ContextInspectionAxisState.Idle
        ) {
            return false
        }
        if (liveAxis is ContextInspectionAxisState.Failed &&
            contextInspectionStatusPresentation(liveAxis.code.toPanelStatus()).clearsAxisState
        ) {
            return false
        }
        return true
    }

    // Body reads start ONLY after 300ms settle, popup mount receipt, real anchor placement, and left-space check.
    LaunchedEffect(hover, popupMounted, hasSufficientSpace, activeEntryIndex, requestedBlock, retryNonce) {
        if (!popupMounted || !hasSufficientSpace || immediatePayload != null) return@LaunchedEffect
        if (!isStillCurrent()) return@LaunchedEffect

        val payload: ResolvedHoverPayload? = when (val key = currentEntry.key) {
            is ContextAxisTargetKey.LocalTemplate -> {
                val local = resolveContextLocalHoverOrNull(
                    key = ContextAxisEntryKey.LocalTemplate(key.template.toInternalTemplateKind()),
                    runner = binding.snapshot.runner,
                    selectedAgentId = binding.directory.agentId,
                    block = requestedBlock,
                )
                if (local != null) {
                    ResolvedHoverPayload(
                        entryIndex = activeEntryIndex,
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
                        subtitle = local.subtitle,
                        disclosureNote = local.disclosureNote,
                    )
                } else {
                    ResolvedHoverPayload(
                        entryIndex = activeEntryIndex,
                        requestedBlock = requestedBlock,
                        retryNonce = retryNonce,
                        body = ContextInspectionHoverBodyState.LoadFailed,
                        subtitle = null,
                        disclosureNote = null,
                    )
                }
            }
            ContextAxisTargetKey.AgentIdentity -> null
            is ContextAxisTargetKey.SavedSetting -> {
                val expectedTarget = ContextHoverTarget.Setting(key.position, key.field)
                val result = try {
                    binding.viewModel.readHistoryHover(
                        directory = binding.directory,
                        target = expectedTarget,
                        block = requestedBlock,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    ContextInspectionHoverResult.Failed(ContextInspectionAxisStatusCode.LoadFailed)
                }
                if (!isStillCurrent()) return@LaunchedEffect
                mapHoverReadResult(
                    result = result,
                    expectedTarget = expectedTarget,
                    expectedSnapshotRevision = null,
                    expectedSourceIndex = null,
                    entryIndex = activeEntryIndex,
                    requestedBlock = requestedBlock,
                    retryNonce = retryNonce,
                    onDismiss = { state.dismissHover(hover) },
                )
            }
            is ContextAxisTargetKey.HistoryItem -> {
                val expectedTarget = ContextHoverTarget.History(key.key)
                val result = try {
                    binding.viewModel.readHistoryHover(
                        directory = binding.directory,
                        target = expectedTarget,
                        block = requestedBlock,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    ContextInspectionHoverResult.Failed(ContextInspectionAxisStatusCode.LoadFailed)
                }
                if (!isStillCurrent()) return@LaunchedEffect
                mapHoverReadResult(
                    result = result,
                    expectedTarget = expectedTarget,
                    expectedSnapshotRevision = null,
                    expectedSourceIndex = null,
                    entryIndex = activeEntryIndex,
                    requestedBlock = requestedBlock,
                    retryNonce = retryNonce,
                    onDismiss = { state.dismissHover(hover) },
                )
            }
            is ContextAxisTargetKey.CurrentSource -> {
                val snapshotRevision = binding.currentSourcesRevision
                if (snapshotRevision == null ||
                    binding.viewModel.expireCurrentSourcesIfNeeded() ||
                    binding.viewModel.state.value.mergeableCurrentSources?.revision != snapshotRevision
                ) {
                    if (!isStillCurrent()) return@LaunchedEffect
                    ResolvedHoverPayload(
                        entryIndex = activeEntryIndex,
                        requestedBlock = requestedBlock,
                        retryNonce = retryNonce,
                        body = ContextInspectionHoverBodyState.SnapshotUnavailable,
                        subtitle = null,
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
                        ContextInspectionHoverResult.Failed(ContextInspectionAxisStatusCode.LoadFailed)
                    }
                    if (!isStillCurrent()) return@LaunchedEffect
                    mapHoverReadResult(
                        result = result,
                        expectedTarget = null,
                        expectedSnapshotRevision = snapshotRevision,
                        expectedSourceIndex = key.index,
                        entryIndex = activeEntryIndex,
                        requestedBlock = requestedBlock,
                        retryNonce = retryNonce,
                        onDismiss = { state.dismissHover(hover) },
                    )
                }
            }
        }
        if (payload != null && isStillCurrent()) {
            resolvedPayload = payload
        }
    }

    val matchedLoaded = resolvedPayload?.takeIf {
        it.entryIndex == activeEntryIndex &&
            it.requestedBlock == requestedBlock &&
            it.retryNonce == retryNonce
    }
    val effectiveBody: ContextInspectionHoverBodyState = when {
        immediatePayload != null -> immediatePayload.body
        matchedLoaded != null -> matchedLoaded.body
        else -> ContextInspectionHoverBodyState.Loading
    }
    val effectiveSubtitle = immediatePayload?.subtitle ?: matchedLoaded?.subtitle
    val effectiveDisclosureNote = immediatePayload?.disclosureNote ?: matchedLoaded?.disclosureNote

    val popupState = buildContextInspectionHoverPopupState(
        target = currentTarget,
        entry = currentEntry,
        body = effectiveBody,
        alignToBottomOnOpen = alignToBottomOnOpen,
        subtitle = effectiveSubtitle,
        disclosureNote = effectiveDisclosureNote,
    )

    val latestBody by rememberUpdatedState(effectiveBody)
    val latestEntryIndex by rememberUpdatedState(activeEntryIndex)

    val canRetryBody = effectiveBody is ContextInspectionHoverBodyState.LoadFailed && hasSufficientSpace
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
                                requestedBlock = current.block + 1
                                alignToBottomOnOpen = false
                                retryNonce = 0
                            } else if (!forward && current.hasPreviousBlock) {
                                resolvedPayload = null
                                requestedBlock = current.block - 1
                                alignToBottomOnOpen = true
                                retryNonce = 0
                            }
                        }
                        is ContextInspectionHoverBodyState.LocalTemplate -> {
                            if (forward && current.hasNextBlock) {
                                resolvedPayload = null
                                requestedBlock = current.block + 1
                                alignToBottomOnOpen = false
                                retryNonce = 0
                            } else if (!forward && current.hasPreviousBlock) {
                                resolvedPayload = null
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
                    val nextIndex = stepContextAxisEntryInRange(
                        range = binding.target.range,
                        currentEntryIndex = latestEntryIndex,
                        forward = forward,
                    )
                    if (nextIndex != null && nextIndex in binding.snapshot.entries.indices) {
                        resolvedPayload = null
                        activeEntryIndex = nextIndex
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
) {
    DismissContextAxisHoverForSide(overlays, side)
    val zeroViewport = ContextAxisViewportState.fit(0L)
    val baseHeader = buildContextInspectionHeaderState(
        snapshot = null,
        viewport = zeroViewport,
        hasNewerHead = false,
        currentSourcesStatus = ContextWorkspaceSourcesStatus.NotLoaded,
    )
    val header = baseHeader.copy(
        currentSources = baseHeader.currentSources.copy(canTriggerRead = false),
    )
    val statusPresentation = contextInspectionStatusPresentation(status)
    val effectiveSupportsHover = overlays != null && renderer.supportsHover
    val viewState = ContextInspectionPanelViewState(
        header = header,
        status = statusPresentation,
        snapshot = null,
        viewport = zeroViewport,
        activeHoveredEntryIndex = null,
        supportsHover = effectiveSupportsHover,
        structureOnlyNotice = if (effectiveSupportsHover) null else ContextInspectionUiSpec.StructureOnlyNoticeLabel,
    )
    val actions = remember(onRetry) {
        ContextInspectionPanelActions(
            onZoomIn = {},
            onZoomOut = {},
            onResetFit = {},
            onViewportChanged = {},
            onInspectLatest = null,
            onReadCurrentSources = null,
            onRetry = if (statusPresentation.canRetry) onRetry else null,
            onTrackHoverChanged = { _, _ -> },
            onSideLabelHoverChanged = { _, _ -> },
            onDismissHover = {},
            onAxisPlacementChanged = {},
        )
    }
    renderer.Panel(state = viewState, actions = actions)
}

private class ActiveHoverToken(
    val directory: ContextInspectionDirectory,
    val snapshot: ContextAxisViewSnapshot,
    val prefixRevision: Long,
    val originSurface: ContextAxisHoverSurface,
    val range: ContextAxisEntryRange,
    val overlayHover: ApplicationOverlayHover.ContextAxis,
)

private class AxisHoverInteractionImpl(
    override val side: SessionSidebarSide,
    override val target: ContextAxisHoverTargetState,
    private val isPanelMounted: () -> Boolean,
    private val placementSnapshot: ContextInspectionAxisPlacement?,
    private val capturedLayoutToken: Any?,
) : ContextInspectionHoverInteraction {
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

private class ContextInspectionPanelController {
    var isMounted: Boolean = false
    private var placement: ContextInspectionAxisPlacement? = null
    private var activeToken: ActiveHoverToken? = null
    private var bridgeState: ContextAxisHoverBridgeState = ContextAxisHoverBridgeState.Empty
    private var hoveredEntryIndexState by mutableStateOf<Int?>(null)
    private var viewportSnapshotRef: ContextAxisViewSnapshot? = null
    private var viewportState by mutableStateOf(ContextAxisViewportState.fit(0L))
    private var isGestureSilent: Boolean = false
    var gestureSilenceEpoch by mutableStateOf(0L)
        private set

    private var currentDirectoryRef: ContextInspectionDirectory? = null
    private var currentSnapshotRef: ContextAxisViewSnapshot? = null
    private var currentPrefixRevision: Long = 0L
    private var currentSourcesRevisionRef: Long? = null

    fun bindCurrentSnapshot(
        directory: ContextInspectionDirectory?,
        snapshot: ContextAxisViewSnapshot?,
        prefixRevision: Long,
        currentSourcesRevision: Long?,
    ) {
        currentDirectoryRef = directory
        currentSnapshotRef = snapshot
        currentPrefixRevision = prefixRevision
        currentSourcesRevisionRef = currentSourcesRevision
    }

    fun viewportFor(snapshot: ContextAxisViewSnapshot?): ContextAxisViewportState =
        if (snapshot != null && snapshot === viewportSnapshotRef) {
            viewportState
        } else {
            ContextAxisViewportState.fit(snapshot?.totalMeasuredTokens ?: 0L)
        }

    fun resetViewportForSnapshot(snapshot: ContextAxisViewSnapshot?) {
        viewportSnapshotRef = snapshot
        viewportState = ContextAxisViewportState.fit(snapshot?.totalMeasuredTokens ?: 0L)
    }

    fun setViewport(snapshot: ContextAxisViewSnapshot?, nextViewport: ContextAxisViewportState) {
        viewportSnapshotRef = snapshot
        viewportState = nextViewport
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

    fun syncWithOverlayHover(currentOverlayHover: ApplicationOverlayHover?) {
        val token = activeToken ?: return
        if (currentOverlayHover !== token.overlayHover) {
            activeToken = null
            bridgeState = ContextAxisHoverBridgeState.Empty
            hoveredEntryIndexState = null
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
            dismissOwnedHover(overlays, viewModel)
            return
        }
        if (previous != null &&
            (previous.layoutToken != nextPlacement.layoutToken ||
                previous.hasSufficientHoverSpace != nextPlacement.hasSufficientHoverSpace)
        ) {
            dismissOwnedHover(overlays, viewModel)
        }
    }

    fun dismissOwnedHover(
        overlays: ApplicationOverlayState?,
        viewModel: ContextInspectionViewModel,
    ) {
        val token = activeToken
        activeToken = null
        bridgeState = ContextAxisHoverBridgeState.Empty
        hoveredEntryIndexState = null
        if (token != null) {
            overlays?.dismissHover(token.overlayHover)
        }
        viewModel.cancelHoverReads()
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
        side: SessionSidebarSide,
        renderer: ContextInspectionRenderer,
    ) {
        val activeOverlays = overlays ?: return
        val currentToken = activeToken

        // Cross-axis bridge protection: crossing the color track from a mounted side label
        // keeps the side-label popup alive for 180ms and records only the latest track candidate.
        if (currentToken != null &&
            activeOverlays.hover === currentToken.overlayHover &&
            bridgeState.isBridgingAcrossAxis
        ) {
            if (!entered || hit == null) {
                if (hit == null || bridgeState.deferredCandidate?.range == hit.range) {
                    bridgeState = recordContextHoverCrossAxisCandidate(bridgeState, null)
                }
            } else if (snapshot != null && currentToken.snapshot === snapshot) {
                val candidate = buildHoverTarget(
                    snapshot = snapshot,
                    range = hit.range,
                    anchorY = hit.anchorY,
                    originSurface = ContextAxisHoverSurface.ColorTrack,
                )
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
            }
            return
        }

        if (!isMounted || isGestureSilent || !renderer.supportsHover || activeOverlays.menu != null) return
        val activePlacement = placement
        if (activePlacement != null && !activePlacement.isPlaced) return
        if (directory == null || snapshot == null) return
        if (currentSourcesRevision != null && viewModel.expireCurrentSourcesIfNeeded()) {
            dismissOwnedHover(activeOverlays, viewModel)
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
            return
        }

        val target = buildHoverTarget(
            snapshot = snapshot,
            range = hit.range,
            anchorY = hit.anchorY,
            originSurface = ContextAxisHoverSurface.ColorTrack,
        ) ?: return

        openFreshHoverTarget(
            target = target,
            overlays = activeOverlays,
            agent = agent,
            viewModel = viewModel,
            directory = directory,
            snapshot = snapshot,
            prefixRevision = prefixRevision,
            currentSourcesRevision = currentSourcesRevision,
            side = side,
            renderer = renderer,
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
        side: SessionSidebarSide,
        renderer: ContextInspectionRenderer,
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
            }
            return
        }

        if (!isMounted || isGestureSilent || !renderer.supportsHover || activeOverlays.menu != null) return
        val activePlacement = placement
        if (activePlacement != null && !activePlacement.isPlaced) return
        if (directory == null || snapshot == null) return
        if (currentSourcesRevision != null && viewModel.expireCurrentSourcesIfNeeded()) {
            dismissOwnedHover(activeOverlays, viewModel)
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
            return
        }

        bridgeState = cancelContextHoverCrossAxisBridge(bridgeState)
        val target = buildHoverTarget(
            snapshot = snapshot,
            range = label.range,
            anchorY = label.anchorY,
            originSurface = ContextAxisHoverSurface.SideLabel,
        ) ?: return

        openFreshHoverTarget(
            target = target,
            overlays = activeOverlays,
            agent = agent,
            viewModel = viewModel,
            directory = directory,
            snapshot = snapshot,
            prefixRevision = prefixRevision,
            currentSourcesRevision = currentSourcesRevision,
            side = side,
            renderer = renderer,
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
        side: SessionSidebarSide,
        renderer: ContextInspectionRenderer,
    ) {
        val currentPlacement = placement
        val interaction = AxisHoverInteractionImpl(
            side = side,
            target = target,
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
            onPopupMountChanged = { mounted ->
                val expected = createdHover
                if (expected != null && activeToken?.overlayHover === expected && overlays.hover === expected) {
                    bridgeState = bridgeState.copy(isMounted = mounted)
                    if (!mounted) {
                        bridgeState = cancelContextHoverCrossAxisBridge(bridgeState)
                    }
                }
            },
            onPopupEntered = {
                val expected = createdHover
                if (expected != null && activeToken?.overlayHover === expected && overlays.hover === expected) {
                    bridgeState = cancelContextHoverCrossAxisBridge(bridgeState)
                }
            },
            onActiveEntryIndexChanged = { entryIndex ->
                val expected = createdHover
                if (expected != null && activeToken?.overlayHover === expected && overlays.hover === expected) {
                    hoveredEntryIndexState = entryIndex
                }
            },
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
            originSurface = target.originSurface,
            range = target.range,
            overlayHover = overlayHover,
        )
        activeToken = token
        bridgeState = ContextAxisHoverBridgeState(
            active = target,
            isMounted = false,
            isBridgingAcrossAxis = false,
            deferredCandidate = null,
        )
        hoveredEntryIndexState = target.currentEntryIndex
        overlays.hoverChanged(overlayHover, entered = true)
        if (overlays.hover !== overlayHover) {
            activeToken = null
            bridgeState = ContextAxisHoverBridgeState.Empty
            hoveredEntryIndexState = null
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
        side: SessionSidebarSide,
        renderer: ContextInspectionRenderer,
    ) {
        val currentToken = activeToken
        if (currentToken == null || currentToken.overlayHover !== expiredHover) return
        val deferred = settleContextHoverCrossAxisBridge(bridgeState)
        activeToken = null
        bridgeState = ContextAxisHoverBridgeState.Empty
        hoveredEntryIndexState = null
        if (deferred == null) return
        if (!isMounted || isGestureSilent || !renderer.supportsHover || overlays.menu != null) return
        val activePlacement = placement
        if (activePlacement != null && !activePlacement.isPlaced) return
        if (currentDirectoryRef !== directory ||
            currentSnapshotRef !== snapshot ||
            currentPrefixRevision != prefixRevision ||
            currentSourcesRevisionRef != currentSourcesRevision
        ) {
            return
        }
        if (deferred.range.endExclusive > snapshot.entries.size) return
        openFreshHoverTarget(
            target = deferred,
            overlays = overlays,
            agent = agent,
            viewModel = viewModel,
            directory = directory,
            snapshot = snapshot,
            prefixRevision = prefixRevision,
            currentSourcesRevision = currentSourcesRevision,
            side = side,
            renderer = renderer,
        )
    }
}

private data class ResolvedImmediatePayload(
    val body: ContextInspectionHoverBodyState,
    val subtitle: String?,
    val disclosureNote: String?,
)

private data class ResolvedHoverPayload(
    val entryIndex: Int,
    val requestedBlock: Int?,
    val retryNonce: Int,
    val body: ContextInspectionHoverBodyState,
    val subtitle: String?,
    val disclosureNote: String?,
)

private fun buildHoverTarget(
    snapshot: ContextAxisViewSnapshot,
    range: ContextAxisEntryRange,
    anchorY: Double,
    originSurface: ContextAxisHoverSurface,
): ContextAxisHoverTargetState? {
    val entryIndex = range.startInclusive
    val entry = snapshot.entries.getOrNull(entryIndex) ?: return null
    return ContextAxisHoverTargetState(
        range = range,
        currentEntryIndex = entryIndex,
        anchorY = anchorY,
        originSurface = originSurface,
        targetKey = entry.key,
        title = entry.displayLabel,
        provenanceLabel = entry.provenanceLabel,
    )
}

private fun mapHoverReadResult(
    result: ContextInspectionHoverResult,
    expectedTarget: ContextHoverTarget?,
    expectedSnapshotRevision: Long?,
    expectedSourceIndex: Int?,
    entryIndex: Int,
    requestedBlock: Int?,
    retryNonce: Int,
    onDismiss: () -> Unit,
): ResolvedHoverPayload? = when (result) {
    is ContextInspectionHoverResult.HistoryOrSetting -> {
        val body = if (expectedTarget != null && result.found.target == expectedTarget) {
            result.found.body.toHoverBodyState()
        } else {
            ContextInspectionHoverBodyState.LoadFailed
        }
        ResolvedHoverPayload(entryIndex, requestedBlock, retryNonce, body, subtitle = null, disclosureNote = null)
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
        ResolvedHoverPayload(entryIndex, requestedBlock, retryNonce, body, subtitle = null, disclosureNote = null)
    }
    ContextInspectionHoverResult.StaleOrSuperseded -> {
        onDismiss()
        null
    }
    ContextInspectionHoverResult.SnapshotUnavailable -> ResolvedHoverPayload(
        entryIndex = entryIndex,
        requestedBlock = requestedBlock,
        retryNonce = retryNonce,
        body = ContextInspectionHoverBodyState.SnapshotUnavailable,
        subtitle = null,
        disclosureNote = null,
    )
    ContextInspectionHoverResult.SourceUnavailable -> ResolvedHoverPayload(
        entryIndex = entryIndex,
        requestedBlock = requestedBlock,
        retryNonce = retryNonce,
        body = ContextInspectionHoverBodyState.SourceUnavailable,
        subtitle = null,
        disclosureNote = null,
    )
    is ContextInspectionHoverResult.Failed -> {
        if (contextInspectionStatusPresentation(result.code.toPanelStatus()).clearsAxisState) {
            onDismiss()
            null
        } else {
            ResolvedHoverPayload(
                entryIndex = entryIndex,
                requestedBlock = requestedBlock,
                retryNonce = retryNonce,
                body = ContextInspectionHoverBodyState.LoadFailed,
                subtitle = null,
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
    ContextInspectionCurrentSourcesState.Failed -> ContextWorkspaceSourcesStatus.Failed
}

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
