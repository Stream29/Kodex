package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.ContextHoverTarget
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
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
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionState
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionViewModel
import io.github.stream29.kodex.rpc.contract.http.ContextSourceKind
import io.github.stream29.kodex.rpc.contract.http.ContextSourceMetric
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesCoverage
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesIssue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope

/**
 * Creates the binding-scoped [ContextInspectionViewModel] owned by [RpcAgentViewModel].
 *
 * Bridges [RpcSessionBinding.contextAxis] (A68 axis/hover + shared SQLite cache) and
 * [RpcSessionBinding.contextCurrentSources] (A73 ephemeral personal sources) into the pure
 * `:frontend-component-agent-contract` ViewModel contract. Observes [RpcSessionBinding.head]
 * strictly while validly open, follows in overview, pauses normal settlement during detail
 * reading, and runs at most one in-flight read per domain.
 */
internal fun createRpcContextInspectionViewModel(
    binding: RpcSessionBinding,
    ownerScope: CoroutineScope,
): ContextInspectionViewModel = RpcContextInspectionViewModel(
    binding = binding,
    ownerScope = ownerScope,
)

private class RpcContextInspectionViewModel(
    private val binding: RpcSessionBinding,
    ownerScope: CoroutineScope,
) : ContextInspectionViewModel {
    private val vmJob = SupervisorJob(ownerScope.coroutineContext[Job])
    private val vmScope = CoroutineScope(ownerScope.coroutineContext + vmJob)
    private val closed = MutableStateFlow(false)
    private val panelOpen = MutableStateFlow(false)
    private val openSessionJob = MutableStateFlow<Job?>(null)
    private val axisManualRetrySignal = MutableStateFlow(0L)
    private val sourcesManualRetrySignal = MutableStateFlow(0L)
    private val overviewResumeSignal = MutableStateFlow(0L)
    private val activeDirectoryCache =
        MutableStateFlow<Pair<AcceptedContextAxisDirectory, ContextInspectionDirectory>?>(null)

    private val settlementGate: ContextInspectionSettlementGate
        get() = binding.contextAxis.settlementGate

    @OptIn(InternalCoroutinesApi::class, ExperimentalForInheritanceCoroutinesApi::class)
    override val state: StateFlow<ContextInspectionState> = object : StateFlow<ContextInspectionState> {
        override val value: ContextInspectionState
            get() = projectCompositeState(
                observedHead = binding.head.value,
                axisState = binding.contextAxis.state.value,
                sourcesState = binding.contextCurrentSources.state.value,
                gateFlags = GateFlags(
                    isPaused = settlementGate.isPaused.value,
                    hasWaitingSettlement = settlementGate.hasWaitingSettlement.value,
                    isClosed = closed.value,
                ),
            )

        override val replayCache: List<ContextInspectionState>
            get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<ContextInspectionState>): Nothing {
            val gateFlags = combine(
                settlementGate.isPaused,
                settlementGate.hasWaitingSettlement,
                closed,
                ::GateFlags,
            )
            combine(
                binding.head,
                binding.contextAxis.state,
                binding.contextCurrentSources.state,
                gateFlags,
                ::projectCompositeState,
            ).distinctUntilChanged().collect(collector)
            awaitCancellation()
        }
    }

    init {
        vmJob.invokeOnCompletion {
            closed.value = true
            panelOpen.value = false
            openSessionJob.getAndUpdate { null }?.cancel()
            activeDirectoryCache.value = null
            settlementGate.onPanelClosed()
        }
    }

    override fun openPanel() {
        if (closed.value || !binding.isActive) return
        if (!panelOpen.compareAndSet(expect = false, update = true)) return

        settlementGate.onPanelOpened()
        val sessionJob = vmScope.launch {
            supervisorScope {
                launch { runAxisFollowLoop() }
                launch { runSourcesFollowLoop() }
            }
        }
        val previous = openSessionJob.getAndUpdate { sessionJob }
        previous?.cancel()
        sessionJob.invokeOnCompletion {
            openSessionJob.compareAndSet(expect = sessionJob, update = null)
        }
    }

    override fun closePanel() {
        panelOpen.value = false
        openSessionJob.getAndUpdate { null }?.cancel()
        activeDirectoryCache.value = null
        settlementGate.onPanelClosed()
        binding.contextAxis.closePanel()
        binding.contextCurrentSources.onPanelClosed()
    }

    override fun setReadingPaused(paused: Boolean, activeOverviewResume: Boolean) {
        if (closed.value || !panelOpen.value || !binding.isActive) return
        settlementGate.setPaused(paused)
        if (!paused && activeOverviewResume) {
            overviewResumeSignal.update { it + 1L }
        }
    }

    override fun retryAxis() {
        if (closed.value || !panelOpen.value || !binding.isActive) return
        val axisState = binding.contextAxis.state.value
        if (axisState !is ContextAxisPanelState.Failed || !axisState.reason.isRetryableLocally()) return
        if (binding.contextAxis.isOperationInFlight()) return
        axisManualRetrySignal.update { it + 1L }
    }

    override fun retryCurrentSources() {
        if (closed.value || !panelOpen.value || !binding.isActive) return
        if (binding.contextCurrentSources.isAccessDenied) return
        if (binding.contextCurrentSources.isScanInFlight()) return
        val canRetry = when (val scan = binding.contextCurrentSources.state.value.scan) {
            is ContextCurrentSourcesScanState.Unavailable -> true
            is ContextCurrentSourcesScanState.Failed -> scan.failure.isRetryableLocally()
            ContextCurrentSourcesScanState.Idle,
            ContextCurrentSourcesScanState.Scanning,
            is ContextCurrentSourcesScanState.Ready,
            ContextCurrentSourcesScanState.Expired,
            -> false
        }
        if (!canRetry) return
        sourcesManualRetrySignal.update { it + 1L }
    }

    override fun expireCurrentSourcesIfNeeded(): Boolean =
        binding.contextCurrentSources.expireIfNeeded()

    override suspend fun readHistoryHover(
        directory: ContextInspectionDirectory,
        target: ContextHoverTarget,
        block: Int?,
    ): ContextInspectionHoverResult {
        if (closed.value || !binding.isActive) {
            return ContextInspectionHoverResult.StaleOrSuperseded
        }
        val cached = activeDirectoryCache.value
        if (cached == null || cached.second !== directory) {
            return ContextInspectionHoverResult.StaleOrSuperseded
        }
        binding.contextCurrentSources.clearHoverBlock()
        return when (
            val outcome = binding.contextAxis.readHover(
                expectedDirectory = cached.first,
                target = target,
                block = block,
            )
        ) {
            is ContextAxisHoverOutcome.Loaded -> {
                if (closed.value || !binding.isActive || activeDirectoryCache.value?.second !== directory) {
                    ContextInspectionHoverResult.StaleOrSuperseded
                } else {
                    ContextInspectionHoverResult.HistoryOrSetting(outcome.found)
                }
            }
            ContextAxisHoverOutcome.StaleDirectory,
            ContextAxisHoverOutcome.Superseded,
            -> ContextInspectionHoverResult.StaleOrSuperseded
            is ContextAxisHoverOutcome.Failed ->
                ContextInspectionHoverResult.Failed(
                    code = outcome.reason.toStatusCode(),
                    retryable = outcome.reason.isRetryableLocally(),
                )
        }
    }

    override suspend fun readCurrentSourceHover(
        snapshotRevision: Long,
        index: Int,
        block: Int?,
    ): ContextInspectionHoverResult {
        if (closed.value || !binding.isActive) {
            return ContextInspectionHoverResult.StaleOrSuperseded
        }
        if (binding.contextCurrentSources.expireIfNeeded()) {
            return ContextInspectionHoverResult.SnapshotUnavailable
        }
        val beforeState = binding.contextCurrentSources.state.value
        if (beforeState.prefixRevision != snapshotRevision || beforeState.activeSnapshot == null) {
            return ContextInspectionHoverResult.StaleOrSuperseded
        }
        binding.contextAxis.cancelInFlightHover()
        return when (val outcome = binding.contextCurrentSources.readItem(index = index, block = block)) {
            is ContextCurrentSourcesReadOutcome.Loaded -> {
                val afterState = binding.contextCurrentSources.state.value
                if (closed.value || !binding.isActive || afterState.prefixRevision != snapshotRevision) {
                    ContextInspectionHoverResult.StaleOrSuperseded
                } else {
                    ContextInspectionHoverResult.CurrentSource(
                        snapshotRevision = snapshotRevision,
                        index = outcome.block.index,
                        body = outcome.block.body,
                    )
                }
            }
            is ContextCurrentSourcesReadOutcome.Unavailable -> when (outcome.reason) {
                ContextCurrentSourcesUnavailableReason.SnapshotUnavailable ->
                    ContextInspectionHoverResult.SnapshotUnavailable
                ContextCurrentSourcesUnavailableReason.SourceUnavailable ->
                    ContextInspectionHoverResult.SourceUnavailable
            }
            ContextCurrentSourcesReadOutcome.NoActiveSnapshot ->
                ContextInspectionHoverResult.SnapshotUnavailable
            ContextCurrentSourcesReadOutcome.Superseded ->
                ContextInspectionHoverResult.StaleOrSuperseded
            is ContextCurrentSourcesReadOutcome.Failed ->
                ContextInspectionHoverResult.Failed(
                    code = outcome.failure.toStatusCode(),
                    retryable = outcome.failure.isRetryableLocally(),
                )
        }
    }

    override fun cancelHoverReads() {
        binding.contextAxis.cancelInFlightHover()
        binding.contextCurrentSources.clearHoverBlock()
    }

    override fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return
        panelOpen.value = false
        openSessionJob.getAndUpdate { null }?.cancel()
        activeDirectoryCache.value = null
        settlementGate.onPanelClosed()
        binding.contextAxis.cancelInFlightAxis()
        binding.contextAxis.cancelInFlightHover()
        binding.contextCurrentSources.close()
        vmJob.cancel()
    }

    /**
     * Observes `binding.head` strictly while the panel is validly open, running at most one
     * in-flight A68 read and conflating newer targets without cancelling in-flight same-generation
     * reads (§2).
     */
    private suspend fun runAxisFollowLoop() {
        var handledRetryToken = axisManualRetrySignal.value
        var observedClock: RevertClock? = null
        var stoppedOnFailure = false
        var lastTooManyItemsHead: TimelineHead? = null

        while (currentCoroutineContext().isActive && panelOpen.value && !closed.value && binding.isActive) {
            currentCoroutineContext().ensureActive()

            if (binding.contextAxis.terminalResetReason.value != null) {
                handledRetryToken = axisManualRetrySignal.value
                awaitAxisSignalChange(
                    lastHead = binding.head.value,
                    lastRetryToken = handledRetryToken,
                    lastPaused = settlementGate.isPaused.value,
                    lastRejected = binding.contextAxis.rejectedRevertClock.value,
                )
                continue
            }

            val head = binding.head.value
            val rejected = binding.contextAxis.rejectedRevertClock.value
            if (rejected != null && head.revertClock.value <= rejected.value) {
                binding.contextAxis.enforceGenerationRejectedIfCurrent(rejected)
                stoppedOnFailure = false
                lastTooManyItemsHead = null
                handledRetryToken = axisManualRetrySignal.value
                awaitAxisSignalChange(
                    lastHead = head,
                    lastRetryToken = handledRetryToken,
                    lastPaused = settlementGate.isPaused.value,
                    lastRejected = rejected,
                )
                continue
            }

            if (observedClock != null && head.revertClock != observedClock) {
                stoppedOnFailure = false
                lastTooManyItemsHead = null
            }
            observedClock = head.revertClock

            if (head.headIndex <= 0L) {
                binding.contextAxis.publishNoHistoryIfCurrent(head.revertClock)
                handledRetryToken = axisManualRetrySignal.value
                awaitAxisSignalChange(
                    lastHead = head,
                    lastRetryToken = handledRetryToken,
                    lastPaused = settlementGate.isPaused.value,
                    lastRejected = rejected,
                )
                continue
            }

            val retryPending = axisManualRetrySignal.value != handledRetryToken
            if (retryPending) {
                handledRetryToken = axisManualRetrySignal.value
                stoppedOnFailure = false
                lastTooManyItemsHead = null
                // Explicit Retry may launch the read, but normal results must still respect the pause
                // settlement gate if detail reading or occlusion is active when they return (§1–§2).
                val outcome = inspectAxisHandlingSuperseded(
                    targetHead = head,
                    forceOnlineRevalidate = true,
                )
                when (outcome) {
                    is ContextAxisLoadOutcome.Loaded -> {
                        stoppedOnFailure = false
                        lastTooManyItemsHead = null
                    }
                    is ContextAxisLoadOutcome.NoHistory -> {
                        stoppedOnFailure = false
                        lastTooManyItemsHead = null
                    }
                    is ContextAxisLoadOutcome.TooManyItems -> {
                        stoppedOnFailure = false
                        lastTooManyItemsHead = outcome.head
                    }
                    ContextAxisLoadOutcome.SkippedStaleTooManyItems,
                    ContextAxisLoadOutcome.Superseded,
                    -> Unit
                    is ContextAxisLoadOutcome.Failed -> {
                        if (!outcome.reason.isHardAxisFailure()) {
                            stoppedOnFailure = true
                        }
                    }
                }
                continue
            }

            if (stoppedOnFailure) {
                awaitAxisSignalChange(
                    lastHead = head,
                    lastRetryToken = handledRetryToken,
                    lastPaused = settlementGate.isPaused.value,
                    lastRejected = rejected,
                )
                continue
            }

            if (lastTooManyItemsHead == head) {
                awaitAxisSignalChange(
                    lastHead = head,
                    lastRetryToken = handledRetryToken,
                    lastPaused = settlementGate.isPaused.value,
                    lastRejected = rejected,
                )
                continue
            }

            val axisState = binding.contextAxis.state.value
            val currentReady = (axisState as? ContextAxisPanelState.Ready)?.directory
            if (currentReady != null && currentReady.head == head) {
                awaitAxisSignalChange(
                    lastHead = head,
                    lastRetryToken = handledRetryToken,
                    lastPaused = settlementGate.isPaused.value,
                    lastRejected = rejected,
                )
                continue
            }

            val paused = settlementGate.isPaused.value
            // While paused (detail reading, hover, or occlusion), defer all regular initial and follow
            // A68 reads until unpaused so occluded empty sessions do not issue reads (§1–§2).
            if (paused) {
                awaitAxisSignalChange(
                    lastHead = head,
                    lastRetryToken = handledRetryToken,
                    lastPaused = paused,
                    lastRejected = rejected,
                )
                continue
            }

            val outcome = inspectAxisHandlingSuperseded(
                targetHead = head,
                forceOnlineRevalidate = false,
            )
            when (outcome) {
                is ContextAxisLoadOutcome.Loaded -> {
                    stoppedOnFailure = false
                    lastTooManyItemsHead = null
                }
                is ContextAxisLoadOutcome.NoHistory -> {
                    stoppedOnFailure = false
                    lastTooManyItemsHead = null
                }
                is ContextAxisLoadOutcome.TooManyItems -> {
                    stoppedOnFailure = false
                    lastTooManyItemsHead = outcome.head
                }
                ContextAxisLoadOutcome.SkippedStaleTooManyItems,
                ContextAxisLoadOutcome.Superseded,
                -> Unit
                is ContextAxisLoadOutcome.Failed -> {
                    if (!outcome.reason.isHardAxisFailure()) {
                        stoppedOnFailure = true
                    }
                }
            }
        }
    }

    /**
     * Coordinates concurrent first-positive-head A73 `scan_current`, ordered `settingsPosition`
     * reconciliation, failure-lock unlocking, and post-expiry on-demand rescans (§3).
     */
    private suspend fun runSourcesFollowLoop() {
        var handledRetryToken = sourcesManualRetrySignal.value
        var handledResumeToken = overviewResumeSignal.value
        var pendingExpiredOverviewResume = false
        var observedClock: RevertClock? = null
        var initialScanTriggeredClock: RevertClock? = null
        var lastAutoRescanTarget: Pair<RevertClock, HistoryPosition>? = null
        var expiredAtHead: TimelineHead? = null

        while (currentCoroutineContext().isActive && panelOpen.value && !closed.value && binding.isActive) {
            currentCoroutineContext().ensureActive()

            val currentRetryToken = sourcesManualRetrySignal.value
            val currentResumeToken = overviewResumeSignal.value

            if (binding.contextAxis.terminalResetReason.value != null ||
                binding.contextCurrentSources.isAccessDenied
            ) {
                handledRetryToken = currentRetryToken
                handledResumeToken = currentResumeToken
                pendingExpiredOverviewResume = false
                expiredAtHead = null
                awaitSourcesSignalChange(
                    lastHead = binding.head.value,
                    lastAxisState = binding.contextAxis.state.value,
                    lastSourcesState = binding.contextCurrentSources.state.value,
                    lastRetryToken = handledRetryToken,
                    lastResumeToken = handledResumeToken,
                    lastPaused = settlementGate.isPaused.value,
                )
                continue
            }

            val head = binding.head.value
            val rejected = binding.contextAxis.rejectedRevertClock.value
            if (rejected != null && head.revertClock.value <= rejected.value) {
                initialScanTriggeredClock = null
                lastAutoRescanTarget = null
                expiredAtHead = null
                pendingExpiredOverviewResume = false
                handledRetryToken = currentRetryToken
                handledResumeToken = currentResumeToken
                awaitSourcesSignalChange(
                    lastHead = head,
                    lastAxisState = binding.contextAxis.state.value,
                    lastSourcesState = binding.contextCurrentSources.state.value,
                    lastRetryToken = handledRetryToken,
                    lastResumeToken = handledResumeToken,
                    lastPaused = settlementGate.isPaused.value,
                )
                continue
            }

            if (head.headIndex <= 0L) {
                expiredAtHead = null
                pendingExpiredOverviewResume = false
                handledRetryToken = currentRetryToken
                handledResumeToken = currentResumeToken
                awaitSourcesSignalChange(
                    lastHead = head,
                    lastAxisState = binding.contextAxis.state.value,
                    lastSourcesState = binding.contextCurrentSources.state.value,
                    lastRetryToken = handledRetryToken,
                    lastResumeToken = handledResumeToken,
                    lastPaused = settlementGate.isPaused.value,
                )
                continue
            }

            if (observedClock != head.revertClock) {
                observedClock = head.revertClock
                initialScanTriggeredClock = null
                lastAutoRescanTarget = null
                expiredAtHead = null
                pendingExpiredOverviewResume = false
            }

            binding.contextCurrentSources.expireIfNeeded()

            var axisState = binding.contextAxis.state.value
            var sourcesState = binding.contextCurrentSources.state.value
            val paused = settlementGate.isPaused.value
            val activeDir = rawActiveDirectoryOf(axisState)?.takeIf { it.head.revertClock == head.revertClock }

            // Track head when snapshot entered Expired so only a subsequent advance or genuine active
            // overview resume rescans. Consume overviewResumeSignal into pendingExpiredOverviewResume
            // so awaitSourcesSignalChange never busy-loops if activeDir is absent or paused.
            if (sourcesState.scan is ContextCurrentSourcesScanState.Expired) {
                if (expiredAtHead == null) {
                    expiredAtHead = head
                }
                if (currentResumeToken != handledResumeToken) {
                    handledResumeToken = currentResumeToken
                    pendingExpiredOverviewResume = true
                }
            } else {
                expiredAtHead = null
                pendingExpiredOverviewResume = false
                handledResumeToken = currentResumeToken
            }

            // Ordered settingsPosition comparison (§3): revoke stale sources when directory settings advanced;
            // keep sources when ahead of directory; do not loop on same-position contradiction.
            val activeSnapshot = sourcesState.activeSnapshot
            if (activeDir != null && activeSnapshot != null &&
                activeSnapshot.observedHead.revertClock == activeDir.head.revertClock &&
                activeDir.savedPrefix.settingsPosition > activeSnapshot.settingsPosition
            ) {
                binding.contextCurrentSources.revokeStaleSnapshotForNewerSettings(activeSnapshot.snapshotId)
                sourcesState = binding.contextCurrentSources.state.value
            }

            val retryPending = currentRetryToken != handledRetryToken
            if (retryPending) {
                handledRetryToken = currentRetryToken
                handledResumeToken = overviewResumeSignal.value
                pendingExpiredOverviewResume = false
                expiredAtHead = null
                lastAutoRescanTarget = activeDir?.let { it.head.revertClock to it.savedPrefix.settingsPosition }
                initialScanTriggeredClock = head.revertClock
                // Explicit Retry may initiate the scan, but normal results must still respect the pause
                // settlement gate if detail reading or occlusion is active when they return (§1–§3).
                binding.contextCurrentSources.scanCurrent(
                    initiatingHead = head,
                    knownSettingsPosition = activeDir?.savedPrefix?.settingsPosition,
                    bypassPauseGate = false,
                    clearFailureLock = true,
                )
                continue
            }

            val currentFailureLock = binding.contextCurrentSources.failureLock
            val canTriggerInitialScan = initialScanTriggeredClock != head.revertClock &&
                sourcesState.scan is ContextCurrentSourcesScanState.Idle &&
                !paused &&
                currentFailureLock == null &&
                axisState !is ContextAxisPanelState.TooManyItems &&
                axisState !is ContextAxisPanelState.Cleared &&
                !(axisState is ContextAxisPanelState.Failed && activeDir == null)

            if (canTriggerInitialScan) {
                initialScanTriggeredClock = head.revertClock
                handledResumeToken = overviewResumeSignal.value
                pendingExpiredOverviewResume = false
                binding.contextCurrentSources.scanCurrent(
                    initiatingHead = head,
                    knownSettingsPosition = activeDir?.savedPrefix?.settingsPosition,
                    bypassPauseGate = false,
                    clearFailureLock = false,
                )
                continue
            }

            val unlockedFailureLock = activeDir != null &&
                currentFailureLock != null &&
                currentFailureLock.isUnlockedBy(activeDir)
            val needsSingleSettingsRescan = activeDir != null &&
                !paused &&
                sourcesState.activeSnapshot == null &&
                (
                    unlockedFailureLock ||
                        (
                            currentFailureLock == null &&
                                sourcesState.scan is ContextCurrentSourcesScanState.Idle &&
                                lastAutoRescanTarget != (activeDir.head.revertClock to activeDir.savedPrefix.settingsPosition)
                            )
                    )

            if (needsSingleSettingsRescan) {
                val targetDir = checkNotNull(activeDir)
                lastAutoRescanTarget = targetDir.head.revertClock to targetDir.savedPrefix.settingsPosition
                handledResumeToken = overviewResumeSignal.value
                pendingExpiredOverviewResume = false
                binding.contextCurrentSources.scanCurrent(
                    initiatingHead = head,
                    knownSettingsPosition = targetDir.savedPrefix.settingsPosition,
                    bypassPauseGate = false,
                    clearFailureLock = unlockedFailureLock,
                )
                continue
            }

            val headAdvancedSinceExpiry = expiredAtHead?.let { recorded ->
                head.revertClock != recorded.revertClock || head.headIndex > recorded.headIndex
            } == true
            val needsExpiredOnDemandRescan = sourcesState.scan is ContextCurrentSourcesScanState.Expired &&
                activeDir != null &&
                !paused &&
                (pendingExpiredOverviewResume || headAdvancedSinceExpiry)

            if (needsExpiredOnDemandRescan) {
                val targetDir = checkNotNull(activeDir)
                handledResumeToken = overviewResumeSignal.value
                pendingExpiredOverviewResume = false
                expiredAtHead = null
                binding.contextCurrentSources.scanCurrent(
                    initiatingHead = head,
                    knownSettingsPosition = targetDir.savedPrefix.settingsPosition,
                    bypassPauseGate = false,
                    clearFailureLock = true,
                )
                continue
            }

            axisState = binding.contextAxis.state.value
            sourcesState = binding.contextCurrentSources.state.value
            awaitSourcesSignalChange(
                lastHead = head,
                lastAxisState = axisState,
                lastSourcesState = sourcesState,
                lastRetryToken = handledRetryToken,
                lastResumeToken = handledResumeToken,
                lastPaused = paused,
            )
        }
    }

    private suspend fun inspectAxisHandlingSuperseded(
        targetHead: TimelineHead,
        forceOnlineRevalidate: Boolean,
    ): ContextAxisLoadOutcome = try {
        binding.contextAxis.inspectAt(
            targetHead = targetHead,
            forceOnlineRevalidate = forceOnlineRevalidate,
            bypassPauseGate = false,
            hasNewerTarget = { hasNewerSameGenerationHead(targetHead) },
        )
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        ContextAxisLoadOutcome.Superseded
    }

    private suspend fun awaitAxisSignalChange(
        lastHead: TimelineHead,
        lastRetryToken: Long,
        lastPaused: Boolean,
        lastRejected: RevertClock?,
    ) {
        val control = combine(
            axisManualRetrySignal,
            settlementGate.isPaused,
            binding.contextAxis.rejectedRevertClock,
            binding.contextAxis.terminalResetReason,
            panelOpen,
        ) { retry, paused, rejected, terminal, open ->
            AxisWakeSnapshot(retry, paused, rejected, terminal, open)
        }
        combine(binding.head, control) { head, wake -> head to wake }.first { (head, wake) ->
            !wake.open ||
                closed.value ||
                !binding.isActive ||
                head != lastHead ||
                wake.retryToken != lastRetryToken ||
                wake.paused != lastPaused ||
                wake.rejected != lastRejected
        }
    }

    private suspend fun awaitSourcesSignalChange(
        lastHead: TimelineHead,
        lastAxisState: ContextAxisPanelState,
        lastSourcesState: ContextCurrentSourcesState,
        lastRetryToken: Long,
        lastResumeToken: Long,
        lastPaused: Boolean,
    ) {
        val signals = combine(
            sourcesManualRetrySignal,
            overviewResumeSignal,
            settlementGate.isPaused,
            panelOpen,
        ) { retry, resume, paused, open ->
            SourcesWakeSnapshot(retry, resume, paused, open)
        }
        combine(
            binding.head,
            binding.contextAxis.state,
            binding.contextCurrentSources.state,
            signals,
        ) { head, axis, sources, wake ->
            SourcesCombinedWake(head, axis, sources, wake)
        }.first { current ->
            !current.wake.open ||
                closed.value ||
                !binding.isActive ||
                current.head != lastHead ||
                current.axis != lastAxisState ||
                current.sources != lastSourcesState ||
                current.wake.retryToken != lastRetryToken ||
                current.wake.resumeToken != lastResumeToken ||
                current.wake.paused != lastPaused
        }
    }

    private fun hasNewerSameGenerationHead(targetHead: TimelineHead): Boolean {
        val latest = binding.head.value
        return latest.revertClock == targetHead.revertClock && latest.headIndex > targetHead.headIndex
    }

    private fun projectCompositeState(
        observedHead: TimelineHead,
        axisState: ContextAxisPanelState,
        sourcesState: ContextCurrentSourcesState,
        gateFlags: GateFlags,
    ): ContextInspectionState {
        if (gateFlags.isClosed) {
            activeDirectoryCache.value = null
            val terminalAxis = when (axisState) {
                is ContextAxisPanelState.Cleared ->
                    if (axisState.reason == ContextAxisResetReason.PanelClosed) {
                        ContextInspectionAxisState.Idle
                    } else {
                        ContextInspectionAxisState.Cleared(axisState.reason.toStatusCode())
                    }
                else -> ContextInspectionAxisState.Idle
            }
            return ContextInspectionState(
                agentId = binding.agentId,
                latestHead = observedHead,
                axis = terminalAxis,
                currentSources = ContextInspectionCurrentSourcesState.NotLoaded,
                mergeableCurrentSources = null,
                prefixRevision = sourcesState.prefixRevision,
                isReadingPaused = false,
                hasPendingUpdate = false,
            )
        }

        val rawActiveDirectory = rawActiveDirectoryOf(axisState)
        if (rawActiveDirectory == null) {
            activeDirectoryCache.value = null
        }

        val projectedAxis = when (axisState) {
            ContextAxisPanelState.Idle -> ContextInspectionAxisState.Idle
            is ContextAxisPanelState.NoHistory ->
                ContextInspectionAxisState.NoCommittedHistory(axisState.revertClock)
            is ContextAxisPanelState.Loading ->
                ContextInspectionAxisState.Loading(
                    retainedDirectory = axisState.retainedDirectory?.let(::projectDirectory),
                )
            is ContextAxisPanelState.Ready ->
                ContextInspectionAxisState.Ready(
                    directory = projectDirectory(axisState.directory),
                )
            is ContextAxisPanelState.TooManyItems ->
                ContextInspectionAxisState.TooManyItems(
                    head = axisState.head,
                    meterId = axisState.meterId,
                    savedPrefix = axisState.savedPrefix,
                    limit = axisState.limit,
                    exceededDuringMerge = axisState.exceededDuringMerge,
                )
            is ContextAxisPanelState.Failed ->
                ContextInspectionAxisState.Failed(
                    code = axisState.reason.toStatusCode(),
                    retainedDirectory = axisState.retainedDirectory?.let(::projectDirectory),
                    retryable = axisState.reason.isRetryableLocally(),
                )
            is ContextAxisPanelState.Cleared ->
                if (axisState.reason == ContextAxisResetReason.PanelClosed) {
                    ContextInspectionAxisState.Idle
                } else {
                    ContextInspectionAxisState.Cleared(axisState.reason.toStatusCode())
                }
        }

        val projectedSources = projectSourcesState(sourcesState)
        val mergeableSources = if (rawActiveDirectory != null && sourcesState.activeSnapshot != null) {
            when (
                val merge = evaluateContextCurrentSourcesMerge(
                    snapshot = sourcesState.activeSnapshot,
                    agentId = binding.agentId,
                    directory = rawActiveDirectory,
                )
            ) {
                is ContextCurrentSourcesMergeResult.Eligible ->
                    projectCurrentSourcesSnapshot(merge.snapshot, sourcesState.prefixRevision)
                is ContextCurrentSourcesMergeResult.Incompatible,
                ContextCurrentSourcesMergeResult.Absent,
                -> null
            }
        } else {
            null
        }

        val behindHead = rawActiveDirectory != null &&
            observedHead.revertClock == rawActiveDirectory.head.revertClock &&
            observedHead.headIndex > rawActiveDirectory.head.headIndex
        val retainedAfterFailure = axisState is ContextAxisPanelState.Failed && axisState.retainedDirectory != null
        val hasPendingUpdate = gateFlags.hasWaitingSettlement || behindHead || retainedAfterFailure

        return ContextInspectionState(
            agentId = binding.agentId,
            latestHead = observedHead,
            axis = projectedAxis,
            currentSources = projectedSources,
            mergeableCurrentSources = mergeableSources,
            prefixRevision = sourcesState.prefixRevision,
            isReadingPaused = gateFlags.isPaused,
            hasPendingUpdate = hasPendingUpdate,
        )
    }

    private fun projectDirectory(raw: AcceptedContextAxisDirectory): ContextInspectionDirectory =
        checkNotNull(
            activeDirectoryCache.updateAndGet { existing ->
                if (existing != null && existing.first === raw) {
                    existing
                } else {
                    raw to ContextInspectionDirectory(
                        agentId = binding.agentId,
                        head = raw.head,
                        meterId = raw.meterId,
                        savedPrefix = raw.savedPrefix,
                        cut = raw.cut,
                        items = raw.items,
                        baselineToken = raw.baselineToken,
                    )
                }
            },
        ).second

    private data class GateFlags(
        val isPaused: Boolean,
        val hasWaitingSettlement: Boolean,
        val isClosed: Boolean,
    )

    private data class AxisWakeSnapshot(
        val retryToken: Long,
        val paused: Boolean,
        val rejected: RevertClock?,
        val terminal: ContextAxisResetReason?,
        val open: Boolean,
    )

    private data class SourcesWakeSnapshot(
        val retryToken: Long,
        val resumeToken: Long,
        val paused: Boolean,
        val open: Boolean,
    )

    private data class SourcesCombinedWake(
        val head: TimelineHead,
        val axis: ContextAxisPanelState,
        val sources: ContextCurrentSourcesState,
        val wake: SourcesWakeSnapshot,
    )
}

private fun ContextAxisFailureReason.isHardAxisFailure(): Boolean = when (this) {
    ContextAxisFailureReason.Unauthenticated,
    ContextAxisFailureReason.AccessDenied,
    ContextAxisFailureReason.TargetUnavailable,
    ContextAxisFailureReason.UpgradeRequired,
    ContextAxisFailureReason.RevertClockMismatch,
    ContextAxisFailureReason.BindingClosed,
    -> true
    ContextAxisFailureReason.InvalidTargetHead,
    ContextAxisFailureReason.InvalidRequest,
    ContextAxisFailureReason.TimedOut,
    ContextAxisFailureReason.Busy,
    ContextAxisFailureReason.ResponseTooLarge,
    ContextAxisFailureReason.Unavailable,
    is ContextAxisFailureReason.InvalidResponse,
    ContextAxisFailureReason.UnexpectedError,
    -> false
}

private fun rawActiveDirectoryOf(state: ContextAxisPanelState): AcceptedContextAxisDirectory? = when (state) {
    is ContextAxisPanelState.Ready -> state.directory
    is ContextAxisPanelState.Loading -> state.retainedDirectory
    is ContextAxisPanelState.Failed -> state.retainedDirectory
    ContextAxisPanelState.Idle,
    is ContextAxisPanelState.NoHistory,
    is ContextAxisPanelState.TooManyItems,
    is ContextAxisPanelState.Cleared,
    -> null
}

private fun projectSourcesState(
    sourcesState: ContextCurrentSourcesState,
): ContextInspectionCurrentSourcesState = when (val scan = sourcesState.scan) {
    ContextCurrentSourcesScanState.Idle -> ContextInspectionCurrentSourcesState.NotLoaded
    ContextCurrentSourcesScanState.Scanning -> ContextInspectionCurrentSourcesState.Loading
    is ContextCurrentSourcesScanState.Ready -> {
        val snapshot = scan.snapshot
        if (snapshot.isExpired()) {
            ContextInspectionCurrentSourcesState.Expired
        } else {
            ContextInspectionCurrentSourcesState.Ready(
                snapshot = projectCurrentSourcesSnapshot(snapshot, sourcesState.prefixRevision),
            )
        }
    }
    is ContextCurrentSourcesScanState.Unavailable ->
        ContextInspectionCurrentSourcesState.Unavailable(
            issues = scan.issues.map(ContextSourcesIssue::toContractIssue),
        )
    ContextCurrentSourcesScanState.Expired -> ContextInspectionCurrentSourcesState.Expired
    is ContextCurrentSourcesScanState.Failed -> when (scan.failure) {
        ContextCurrentSourcesFailure.Forbidden -> ContextInspectionCurrentSourcesState.AccessDenied
        ContextCurrentSourcesFailure.Busy -> ContextInspectionCurrentSourcesState.Busy
        ContextCurrentSourcesFailure.Unauthenticated,
        ContextCurrentSourcesFailure.UpgradeRequired,
        ContextCurrentSourcesFailure.RevertClockMismatch,
        ContextCurrentSourcesFailure.TargetNotFound,
        ContextCurrentSourcesFailure.AgentNotInitialized,
        ContextCurrentSourcesFailure.InvalidEnvironmentOrDirectory,
        ContextCurrentSourcesFailure.Timeout,
        ContextCurrentSourcesFailure.Unavailable,
        ContextCurrentSourcesFailure.InvalidRequest,
        ContextCurrentSourcesFailure.ResponseTooLarge,
        ContextCurrentSourcesFailure.ProtocolMismatch,
        ContextCurrentSourcesFailure.Unexpected,
        -> ContextInspectionCurrentSourcesState.Failed(
            retryable = scan.failure.isRetryableLocally(),
        )
    }
}

private fun projectCurrentSourcesSnapshot(
    snapshot: ContextCurrentSourcesSnapshot,
    revision: Long,
): ContextInspectionCurrentSourcesSnapshot = ContextInspectionCurrentSourcesSnapshot(
    revision = revision,
    agentId = snapshot.agentId,
    revertClock = snapshot.observedHead.revertClock,
    settingsPosition = snapshot.settingsPosition,
    runner = snapshot.runner,
    meterId = snapshot.meterId,
    readAt = snapshot.readAt,
    coverage = snapshot.coverage.toContractCoverage(),
    issues = snapshot.issues.map(ContextSourcesIssue::toContractIssue),
    items = snapshot.items.map { item ->
        ContextInspectionSourceItem(
            index = item.index,
            kind = item.kind.toContractKind(),
            measure = item.metric.toContractMeasure(),
        )
    },
)

private fun ContextSourceKind.toContractKind(): ContextInspectionSourceKind = when (this) {
    ContextSourceKind.Skill -> ContextInspectionSourceKind.Skill
    ContextSourceKind.AgentsMd -> ContextInspectionSourceKind.AgentsMd
}

private fun ContextSourceMetric.toContractMeasure(): ContextInspectionSourceMeasure = when (this) {
    is ContextSourceMetric.Measured -> ContextInspectionSourceMeasure.Measured(estimatedTokens)
    is ContextSourceMetric.Restricted -> ContextInspectionSourceMeasure.Restricted(reason)
}

private fun ContextSourcesCoverage.toContractCoverage(): ContextInspectionSourceCoverage = when (this) {
    ContextSourcesCoverage.Complete -> ContextInspectionSourceCoverage.Complete
    ContextSourcesCoverage.Partial -> ContextInspectionSourceCoverage.Partial
    ContextSourcesCoverage.Unavailable -> ContextInspectionSourceCoverage.Unavailable
}

private fun ContextSourcesIssue.toContractIssue(): ContextInspectionSourceIssue = when (this) {
    ContextSourcesIssue.WorkingDirectoryMissing -> ContextInspectionSourceIssue.WorkingDirectoryMissing
    ContextSourcesIssue.EnvironmentOffline -> ContextInspectionSourceIssue.EnvironmentOffline
    ContextSourcesIssue.ScanTruncated -> ContextInspectionSourceIssue.ScanTruncated
    ContextSourcesIssue.OptionalSourceFailed -> ContextInspectionSourceIssue.OptionalSourceFailed
    ContextSourcesIssue.MergeTailDropped -> ContextInspectionSourceIssue.MergeTailDropped
    ContextSourcesIssue.ProjectBudgetTruncated -> ContextInspectionSourceIssue.ProjectBudgetTruncated
    ContextSourcesIssue.SnapshotLimitReached -> ContextInspectionSourceIssue.SnapshotLimitReached
}

private fun ContextAxisFailureReason.toStatusCode(): ContextInspectionAxisStatusCode = when (this) {
    ContextAxisFailureReason.Unauthenticated -> ContextInspectionAxisStatusCode.AuthenticationExpired
    ContextAxisFailureReason.AccessDenied -> ContextInspectionAxisStatusCode.AccessDenied
    ContextAxisFailureReason.TargetUnavailable -> ContextInspectionAxisStatusCode.AgentUnavailable
    ContextAxisFailureReason.UpgradeRequired -> ContextInspectionAxisStatusCode.ProtocolIncompatible
    ContextAxisFailureReason.RevertClockMismatch -> ContextInspectionAxisStatusCode.GenerationChanged
    ContextAxisFailureReason.BindingClosed -> ContextInspectionAxisStatusCode.AgentUnavailable
    ContextAxisFailureReason.TimedOut -> ContextInspectionAxisStatusCode.TimedOut
    ContextAxisFailureReason.InvalidTargetHead,
    ContextAxisFailureReason.InvalidRequest,
    ContextAxisFailureReason.Busy,
    ContextAxisFailureReason.ResponseTooLarge,
    ContextAxisFailureReason.Unavailable,
    is ContextAxisFailureReason.InvalidResponse,
    ContextAxisFailureReason.UnexpectedError,
    -> ContextInspectionAxisStatusCode.LoadFailed
}

private fun ContextAxisResetReason.toStatusCode(): ContextInspectionAxisStatusCode = when (this) {
    ContextAxisResetReason.PanelClosed -> ContextInspectionAxisStatusCode.LoadFailed
    ContextAxisResetReason.RevertClockChanged -> ContextInspectionAxisStatusCode.GenerationChanged
    ContextAxisResetReason.AuthExpired -> ContextInspectionAxisStatusCode.AuthenticationExpired
    ContextAxisResetReason.AccessDenied -> ContextInspectionAxisStatusCode.AccessDenied
    ContextAxisResetReason.UpgradeRequired -> ContextInspectionAxisStatusCode.ProtocolIncompatible
    ContextAxisResetReason.TargetUnavailable -> ContextInspectionAxisStatusCode.AgentUnavailable
    ContextAxisResetReason.BindingClosed -> ContextInspectionAxisStatusCode.AgentUnavailable
}

private fun ContextCurrentSourcesFailure.toStatusCode(): ContextInspectionAxisStatusCode = when (this) {
    ContextCurrentSourcesFailure.Unauthenticated -> ContextInspectionAxisStatusCode.AuthenticationExpired
    ContextCurrentSourcesFailure.UpgradeRequired -> ContextInspectionAxisStatusCode.ProtocolIncompatible
    ContextCurrentSourcesFailure.Forbidden -> ContextInspectionAxisStatusCode.AccessDenied
    ContextCurrentSourcesFailure.RevertClockMismatch -> ContextInspectionAxisStatusCode.GenerationChanged
    ContextCurrentSourcesFailure.TargetNotFound -> ContextInspectionAxisStatusCode.AgentUnavailable
    ContextCurrentSourcesFailure.Timeout -> ContextInspectionAxisStatusCode.TimedOut
    ContextCurrentSourcesFailure.AgentNotInitialized,
    ContextCurrentSourcesFailure.InvalidEnvironmentOrDirectory,
    ContextCurrentSourcesFailure.Busy,
    ContextCurrentSourcesFailure.Unavailable,
    ContextCurrentSourcesFailure.InvalidRequest,
    ContextCurrentSourcesFailure.ResponseTooLarge,
    ContextCurrentSourcesFailure.ProtocolMismatch,
    ContextCurrentSourcesFailure.Unexpected,
    -> ContextInspectionAxisStatusCode.LoadFailed
}
