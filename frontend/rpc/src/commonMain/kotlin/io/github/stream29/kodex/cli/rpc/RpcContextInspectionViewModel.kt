package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.contract.ContextHoverTarget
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Creates the binding-scoped [ContextInspectionViewModel] owned by [RpcAgentViewModel].
 *
 * Bridges [RpcSessionBinding.contextAxis] (A68 axis/hover + shared SQLite cache) and
 * [RpcSessionBinding.contextCurrentSources] (A73 ephemeral personal sources) into the pure
 * `:frontend-component-agent-contract` ViewModel contract without leaking RPC/storage internals,
 * adding background listeners, or enabling offline direct display.
 */
internal fun createRpcContextInspectionViewModel(
    binding: RpcSessionBinding,
    ownerScope: CoroutineScope,
    now: () -> Instant = { Clock.System.now() },
): ContextInspectionViewModel = RpcContextInspectionViewModel(
    binding = binding,
    ownerScope = ownerScope,
    now = now,
)

private class RpcContextInspectionViewModel(
    private val binding: RpcSessionBinding,
    ownerScope: CoroutineScope,
    private val now: () -> Instant,
) : ContextInspectionViewModel {
    private val vmJob = SupervisorJob(ownerScope.coroutineContext[Job])
    private val vmScope = CoroutineScope(ownerScope.coroutineContext + vmJob)
    private val closed = MutableStateFlow(false)
    private val activeAxisLaunch = MutableStateFlow<Job?>(null)
    private val activeDirectoryCache =
        MutableStateFlow<Pair<AcceptedContextAxisDirectory, ContextInspectionDirectory>?>(null)

    @OptIn(InternalCoroutinesApi::class, ExperimentalForInheritanceCoroutinesApi::class)
    override val state: StateFlow<ContextInspectionState> = object : StateFlow<ContextInspectionState> {
        override val value: ContextInspectionState
            get() = projectCompositeState(
                observedHead = binding.head.value,
                axisState = binding.contextAxis.state.value,
                sourcesState = binding.contextCurrentSources.state.value,
                isClosed = closed.value,
            )

        override val replayCache: List<ContextInspectionState>
            get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<ContextInspectionState>): Nothing {
            combine(
                binding.head,
                binding.contextAxis.state,
                binding.contextCurrentSources.state,
                closed,
                ::projectCompositeState,
            ).distinctUntilChanged().collect(collector)
            awaitCancellation()
        }
    }

    init {
        vmJob.invokeOnCompletion {
            closed.value = true
            activeAxisLaunch.getAndUpdate { null }?.cancel()
            activeDirectoryCache.value = null
        }
    }

    override fun openPanel() {
        launchAxisAction(forceOnlineRevalidate = false)
    }

    override fun closePanel() {
        activeAxisLaunch.getAndUpdate { null }?.cancel()
        activeDirectoryCache.value = null
        binding.contextAxis.closePanel()
        binding.contextCurrentSources.onPanelClosed()
    }

    override fun inspectLatest() {
        launchAxisAction(forceOnlineRevalidate = false)
    }

    override fun retryAxis() {
        launchAxisAction(forceOnlineRevalidate = true)
    }

    override fun readCurrentSources() {
        if (closed.value || !binding.isActive) return
        binding.contextCurrentSources.requestScanCurrent()
    }

    override fun releaseCurrentSources() {
        binding.contextCurrentSources.releaseSources()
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
                ContextInspectionHoverResult.Failed(outcome.reason.toStatusCode())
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
                ContextInspectionHoverResult.Failed(outcome.failure.toStatusCode())
        }
    }

    override fun cancelHoverReads() {
        binding.contextAxis.cancelInFlightHover()
        binding.contextCurrentSources.clearHoverBlock()
    }

    override fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return
        activeAxisLaunch.getAndUpdate { null }?.cancel()
        activeDirectoryCache.value = null
        binding.contextAxis.cancelInFlightAxis()
        binding.contextAxis.cancelInFlightHover()
        binding.contextCurrentSources.close()
        vmJob.cancel()
    }

    private fun launchAxisAction(forceOnlineRevalidate: Boolean) {
        if (closed.value || !binding.isActive) return
        val job = vmScope.launch {
            binding.contextAxis.openOrInspectLatest(forceOnlineRevalidate = forceOnlineRevalidate)
        }
        val previous = activeAxisLaunch.getAndUpdate { job }
        previous?.cancel()
        job.invokeOnCompletion {
            activeAxisLaunch.compareAndSet(expect = job, update = null)
        }
    }

    private fun projectCompositeState(
        observedHead: TimelineHead,
        axisState: ContextAxisPanelState,
        sourcesState: ContextCurrentSourcesState,
        isClosed: Boolean,
    ): ContextInspectionState {
        if (isClosed) {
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
                )
            is ContextAxisPanelState.Cleared ->
                if (axisState.reason == ContextAxisResetReason.PanelClosed) {
                    ContextInspectionAxisState.Idle
                } else {
                    ContextInspectionAxisState.Cleared(axisState.reason.toStatusCode())
                }
        }

        val currentTime = now()
        val projectedSources = projectSourcesState(sourcesState, currentTime)
        val mergeableSources = if (rawActiveDirectory != null && sourcesState.activeSnapshot != null) {
            when (
                val merge = evaluateContextCurrentSourcesMerge(
                    snapshot = sourcesState.activeSnapshot,
                    agentId = binding.agentId,
                    directory = rawActiveDirectory,
                    now = currentTime,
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

        return ContextInspectionState(
            agentId = binding.agentId,
            latestHead = observedHead,
            axis = projectedAxis,
            currentSources = projectedSources,
            mergeableCurrentSources = mergeableSources,
            prefixRevision = sourcesState.prefixRevision,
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
                    )
                }
            },
        ).second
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
    now: Instant,
): ContextInspectionCurrentSourcesState = when (val scan = sourcesState.scan) {
    ContextCurrentSourcesScanState.Idle -> ContextInspectionCurrentSourcesState.NotLoaded
    ContextCurrentSourcesScanState.Scanning -> ContextInspectionCurrentSourcesState.Loading
    is ContextCurrentSourcesScanState.Ready -> {
        val snapshot = scan.snapshot
        when {
            snapshot.isExpired(now) -> ContextInspectionCurrentSourcesState.Expired
            snapshot.coverage == ContextSourcesCoverage.Unavailable ->
                ContextInspectionCurrentSourcesState.Unavailable(
                    issues = snapshot.issues.map(ContextSourcesIssue::toContractIssue),
                )
            else -> ContextInspectionCurrentSourcesState.Ready(
                snapshot = projectCurrentSourcesSnapshot(snapshot, sourcesState.prefixRevision),
            )
        }
    }
    ContextCurrentSourcesScanState.Unavailable -> ContextInspectionCurrentSourcesState.Unavailable()
    ContextCurrentSourcesScanState.Expired -> ContextInspectionCurrentSourcesState.Expired
    is ContextCurrentSourcesScanState.Failed -> when (scan.failure) {
        ContextCurrentSourcesFailure.Forbidden -> ContextInspectionCurrentSourcesState.AccessDenied
        ContextCurrentSourcesFailure.Busy -> ContextInspectionCurrentSourcesState.Busy
        ContextCurrentSourcesFailure.SourceUnavailable -> ContextInspectionCurrentSourcesState.Unavailable()
        ContextCurrentSourcesFailure.Unauthenticated,
        ContextCurrentSourcesFailure.UpgradeRequired,
        ContextCurrentSourcesFailure.RevertClockMismatch,
        ContextCurrentSourcesFailure.TargetNotFound,
        ContextCurrentSourcesFailure.AgentNotInitialized,
        ContextCurrentSourcesFailure.Timeout,
        ContextCurrentSourcesFailure.Unavailable,
        ContextCurrentSourcesFailure.InvalidRequest,
        ContextCurrentSourcesFailure.ProtocolMismatch,
        ContextCurrentSourcesFailure.Unexpected,
        -> ContextInspectionCurrentSourcesState.Failed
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
    ContextCurrentSourcesFailure.SourceUnavailable,
    ContextCurrentSourcesFailure.Busy,
    ContextCurrentSourcesFailure.Unavailable,
    ContextCurrentSourcesFailure.InvalidRequest,
    ContextCurrentSourcesFailure.ProtocolMismatch,
    ContextCurrentSourcesFailure.Unexpected,
    -> ContextInspectionAxisStatusCode.LoadFailed
}
