package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.contract.RevalidatingDirectoryGuard
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ResumeIntent
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.provider.llm.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val compactionLogger = KotlinLogging.logger {}
private const val MAX_WINDOW_PROJECTIONS: Int = 4
private const val MAX_MANUAL_REMOTE_ATTEMPTS: Int = 2
private const val EMPTY_HISTORY_REASON: String = "empty_history"
private const val NO_SAFE_IMPROVEMENT_REASON: String = "no_safe_improvement"
private const val ACP_COMPACT_UNCONFIRMED_REASON: String = "acp_compact_unconfirmed"
private const val ACP_NATIVE_COMPACTED_REASON: String = "acp_native_compacted"
private val MAIN_TRACK_COMMIT_TYPES: Set<CommitType> = CommitType.entries.toSet() - CommitType.NonMainTrackCommitTypes

/** Outcome of one native ACP `/compact` attempt on an existing external session cursor `K`. */
internal sealed interface AcpNativeCompactionOutcome {
    data class RetainedCursor(val cursor: AcpSessionCursor, val usageTokens: Long? = null) : AcpNativeCompactionOutcome
    data object Unsupported : AcpNativeCompactionOutcome
    data object NotAttempted : AcpNativeCompactionOutcome
    data object Unconfirmed : AcpNativeCompactionOutcome
}

/** Narrow remote compaction port bound by composition root; W never touches driver internals. */
internal interface CompactionRemotePort {
    suspend fun compactResponsesRemoteV2(input: ModelInput, commandId: String?): CompactionPoint?
    suspend fun compactAcpNative(input: ModelInput, commandId: String, resumeIntent: ResumeIntent): AcpNativeCompactionOutcome
}

/** Narrow per-Agent state, storage, admission, prefix, and receipt-write boundary for [CompactionLayer]. */
internal interface CompactionStateAccess {
    val agentId: AgentId; val storage: MutableKodexAgentStorage; val admission: ExecutionAdmission
    val leaseId: String; val prefix: AgentContextPrefixSource
    fun createWorkspacePrefix(): AgentContextPrefixSource = prefix
    suspend fun readPosition(): DurablePosition = storage.readDurablePosition()
    suspend fun verifyOwnership()
    suspend fun publishHead(head: TimelineHead)
    suspend fun publishTurnError(error: TurnError) {}
    suspend fun commitManualCompaction(
        commandId: String, targetRevertClock: Long?, resumeIntent: ResumeIntent, outcome: ManualCompactionWriteOutcome,
        executionFollowup: ManualCompactionFollowup, expected: ExecutionBoundary, commits: List<AgentCommit>,
        timestamp: Instant, sourceEventIds: Map<Int, String> = emptyMap(),
        pendingFence: ManualCompactionPendingFence? = null, acp: AcpCursorChange? = null,
    ): ManualCompactionCommitResult {
        return storage.commitManualCompactionIfAt(
            commandId, targetRevertClock, resumeIntent, outcome, executionFollowup,
            expected.frontier.revertClock, expected.frontier.turnClock, expected.frontier.mainTrackIndex,
            commits, timestamp, expected.through.headIndex, leaseId, sourceEventIds, pendingFence, acp,
        )
    }
}

internal fun ControlStateAccess.asCompactionStateAccess(
    prefixSource: AgentContextPrefixSource, workspacePrefixFactory: () -> AgentContextPrefixSource = { prefixSource },
): CompactionStateAccess = object : CompactionStateAccess {
    override val agentId: AgentId get() = this@asCompactionStateAccess.agentId
    override val storage: MutableKodexAgentStorage get() = this@asCompactionStateAccess.storage
    override val admission: ExecutionAdmission get() = this@asCompactionStateAccess.admission
    override val leaseId: String get() = this@asCompactionStateAccess.leaseId
    override val prefix: AgentContextPrefixSource get() = prefixSource
    override fun createWorkspacePrefix(): AgentContextPrefixSource = workspacePrefixFactory()
    override suspend fun readPosition(): DurablePosition = this@asCompactionStateAccess.readPosition()
    override suspend fun verifyOwnership() = this@asCompactionStateAccess.verifyOwnership()
    override suspend fun publishHead(head: TimelineHead) = this@asCompactionStateAccess.publishHead(head)
    override suspend fun publishTurnError(error: TurnError) = this@asCompactionStateAccess.publishTurnError(error)
}

private data class NoImprovementKey(val frontier: MainTrackFrontier, val head: HistoryPosition?, val inputTokens: Long)
private data class ManualCompactPolicy(val shouldResume: Boolean, val shouldPause: Boolean, val followup: ManualCompactionFollowup, val resumeReason: ResumeReason)
private data class ManualCompactBatch(val commits: List<AgentCommit>, val sourceIds: Map<Int, String>, val outcome: ManualCompactionWriteOutcome, val acp: AcpCursorChange?)
private sealed interface ManualCompactResolution {
    data class Checkpoint(val checkpoint: CompactionPoint, val nextInvalid: HistoryPosition? = null, val detachCursor: AcpSessionCursor? = null) : ManualCompactResolution
    data class RevokeOnly(val dropPreviousId: Boolean, val nextInvalid: HistoryPosition?) : ManualCompactResolution
    data class RetainedAcpCursor(val cursor: AcpSessionCursor, val usageTokens: Long?) : ManualCompactResolution
    data class Unchanged(val reason: String) : ManualCompactResolution
}

/**
 * RL33 §2 & §6 CompactionLayer (`ToolAndAwaitLayer(T) -> CompactionLayer(W) -> RetryLayer`).
 * Owns pricing, pre-steer/pre-request/post-Final auto maintenance, 4-tier unexposed failure
 * downgrade, manual Compact, and ReconfigureExecution window/switch commits via narrow ports only.
 */
internal class CompactionLayer(
    private val state: CompactionStateAccess, private val controlView: ControlView, private val waiting: WaitingProjection,
    private val turn: LlmTurn, private val planner: LlmWindowPlanner, private val remote: CompactionRemotePort,
    private val inner: RuntimeLayer, private val clock: Clock = Clock.System,
    private val windowTypes: Set<CommitType> = SamplingModelWindowTypes,
    private val nextWindowId: () -> String = { @OptIn(ExperimentalUuidApi::class) Uuid.generateV7().toString() },
) : RuntimeLayer {
    private var lastNoImprovementKey: NoImprovementKey? = null
    private var lastAutoMaintainedFinal: HistoryPosition? = null

    override suspend fun resume() {
        currentCoroutineContext().ensureActive(); state.verifyOwnership()
        when (val slice = controlView.activeSlice()) {
            null -> handleNormalWork()
            else -> when (slice.kind) {
                ControlDelegationKind.SteerPreMaintenance -> handleSteerPreMaintenance(slice)
                ControlDelegationKind.CompactOrReconfigure -> when (val cmd = slice.owner?.controlOrNull) {
                    is TurnControl.Compact -> handleManualCompact(cmd)
                    is TurnControl.ReconfigureExecution -> handleReconfigure(cmd)
                    else -> Unit
                }
                ControlDelegationKind.NormalWork -> handleNormalWork()
                ControlDelegationKind.SteerAwaitSettle, ControlDelegationKind.AwaitTimeoutSettle, ControlDelegationKind.RevertPreAdjudicate -> Unit
            }
        }
    }

    private suspend fun handleSteerPreMaintenance(slice: ControlSlice) {
        val pos = state.readPosition(); val settings = pos.settings ?: return
        if (pos.boundary.status != TurnStatus.Open || pos.boundary.head == null || settings.runner is AgentRunnerSettings.Acp || pos.execution.pending.isNotEmpty()) return
        val incoming = (slice.owner?.controlOrNull as? TurnControl.Steer)?.liveSteerEvents(pos, state.storage)?.ifEmpty { return } ?: return
        try {
            val input = buildModelInput(pos, settings, acpCursor = null); val price = turn.price(input)
            if (price.autoCompactThreshold == null && price.fits) return
            val plan = planner.planLocalCompaction(state.agentId, input, LocalCompactionCause.SoftAuto, incomingEvents = incoming, allowBareHandoff = !price.fits, pendingEmptyAtGroup = pendingEmptyResolver(pos, input.window))
            if (plan is LocalCompactionPlan.Selected) commitTransparentCheckpoint(pos, settings, plan.checkpoint, plan.nextPrivateInvalidThrough)
        } catch (failure: Exception) {
            if (failure.isWLayerFatalOrDriftEscape()) throw failure
            compactionLogger.warn(failure) { "Pre-steer local maintenance skipped for agent=${state.agentId.value}." }
        }
    }

    private suspend fun handleNormalWork() {
        val initial = state.readPosition()
        if (!initial.isEligibleForSampling()) return
        val beforeBoundary = initial.boundary
        if (!runPreRequestAutoMaintenance(initial)) return

        var projectionsUsed = 0; var revokedOnce = false; var usedBareHandoff = false; var priorRejectedCost: Long? = null
        while (true) {
            currentCoroutineContext().ensureActive(); state.verifyOwnership()
            val pos = state.readPosition()
            if (!pos.isEligibleForSampling() || controlView.isPreempted(ControlPreemptionScope.Sampling)) return
            val settings = checkNotNull(pos.settings)
            val sentCost = if (settings.runner is AgentRunnerSettings.Acp) 0L else safePrice(buildModelInput(pos, settings, null))?.inputTokens ?: 0L
            projectionsUsed += 1
            try { inner.resume(); break } catch (failure: SamplingFailure) {
                currentCoroutineContext().ensureActive()
                if (failure.exposed || !failure.isWindowDowngradeKind() || settings.runner is AgentRunnerSettings.Acp) {
                    commitTerminalFailure(pos, failure, "SAMPLING_FAILED"); return
                }
                val latest = state.readPosition()
                if (latest.boundary != pos.boundary || !latest.isEligibleForSampling()) throw PositionChanged()
                if (projectionsUsed >= MAX_WINDOW_PROJECTIONS) { commitTerminalFailure(latest, failure, "WINDOW_PROJECTION_EXHAUSTED"); return }
                val latestSettings = checkNotNull(latest.settings)
                val latestInput = buildModelInput(latest, latestSettings, acpCursor = null)
                val effectiveCost = sentCost.takeIf { it > 0L } ?: safePrice(latestInput)?.inputTokens ?: 0L
                val plan = try {
                    planner.planFailureDowngrade(state.agentId, latestInput, failure, effectiveCost, priorRejectedCost, revokedOnce, usedBareHandoff, pendingEmptyResolver(latest, latestInput.window))
                } catch (e: Exception) {
                    if (e.isWLayerFatalOrDriftEscape()) throw e
                    if (e !== failure) e.addSuppressed(failure)
                    commitTerminalFailure(latest, e, "COMPACTION_FAILED"); return
                }
                when (plan) {
                    is LocalCompactionPlan.RevokeOnly -> {
                        if (failure.kind == SamplingFailure.Kind.ContextLengthExceeded || revokedOnce) { commitTerminalFailure(latest, failure, "CONTEXT_LENGTH_EXCEEDED"); return }
                        revokedOnce = true; commitRevocationOnly(latest, latestSettings, plan)
                    }
                    is LocalCompactionPlan.Selected -> {
                        val shrink = failure.kind == SamplingFailure.Kind.ContextLengthExceeded
                        val ceiling = listOfNotNull(effectiveCost.takeIf { it > 0L }, priorRejectedCost).minOrNull()
                        if (shrink && ceiling != null && plan.projectedCost >= ceiling) { commitTerminalFailure(latest, failure, "CONTEXT_LENGTH_EXCEEDED"); return }
                        if (shrink && effectiveCost > 0L) priorRejectedCost = minOf(priorRejectedCost ?: effectiveCost, effectiveCost)
                        if (plan.nextPrivateInvalidThrough != null) revokedOnce = true
                        if (plan.checkpoint.isBareHandoff()) usedBareHandoff = true
                        commitTransparentCheckpoint(latest, latestSettings, plan.checkpoint, plan.nextPrivateInvalidThrough)
                    }
                    LocalCompactionPlan.Unchanged -> { commitTerminalFailure(latest, failure, "COMPACTION_UNCHANGED"); return }
                    is LocalCompactionPlan.Refused -> {
                        commitTerminalFailure(latest, plan.cause ?: failure, if (plan.minimumCapacityExceeded) "MINIMUM_CAPACITY_EXCEEDED" else "COMPACTION_REFUSED", plan.message); return
                    }
                }
            } catch (terminal: RetryTerminalFailureException) {
                currentCoroutineContext().ensureActive()
                commitTerminalFailure(state.readPosition(), terminal.cause ?: terminal, terminal.reason.name); return
            }
        }
        runPostFinalAutoMaintenanceOnce(beforeBoundary)
    }

    /** Returns `false` only when hard overflow cannot fit and a terminal failure was already committed. */
    private suspend fun runPreRequestAutoMaintenance(initial: DurablePosition): Boolean {
        var pos = initial; var settings = pos.settings ?: return true
        if (settings.runner is AgentRunnerSettings.Acp) return true
        var input = buildModelInput(pos, settings, acpCursor = null)
        var price = safePrice(input) ?: return true
        if (price.fits && !price.exceedsAutoThreshold) return true
        val key = NoImprovementKey(pos.boundary.frontier, pos.boundary.head, price.inputTokens)
        if (price.fits && lastNoImprovementKey == key) return true
        if (settings.runner is AgentRunnerSettings.Responses) {
            tryRemoteAutoResponsesOnce(input, propagateDrift = true)?.let { remoteCp ->
                commitTransparentCheckpoint(pos, settings, remoteCp, null); lastNoImprovementKey = null
                pos = state.readPosition(); if (!pos.isEligibleForSampling()) return true
                settings = checkNotNull(pos.settings); input = buildModelInput(pos, settings, acpCursor = null)
                price = safePrice(input) ?: return true; if (price.fits) return true
            }
        }
        val hard = !price.fits
        suspend fun failHard(cause: Throwable, code: String, msg: String? = null): Boolean =
            if (!hard) { lastNoImprovementKey = key; true } else { commitTerminalFailure(pos, cause, code, msg); false }
        val plan = try {
            planner.planLocalCompaction(state.agentId, input, if (hard) LocalCompactionCause.HardOverflow else LocalCompactionCause.SoftAuto, allowBareHandoff = hard, pendingEmptyAtGroup = pendingEmptyResolver(pos, input.window))
        } catch (e: Exception) { if (e.isWLayerFatalOrDriftEscape()) throw e; return failHard(e, "COMPACTION_FAILED") }
        return when (plan) {
            is LocalCompactionPlan.Selected -> if (hard && plan.projectedCost >= price.inputTokens) failHard(IllegalStateException("Hard auto compaction did not reduce token cost."), "CONTEXT_LENGTH_EXCEEDED")
                else { commitTransparentCheckpoint(pos, settings, plan.checkpoint, plan.nextPrivateInvalidThrough); lastNoImprovementKey = null; true }
            is LocalCompactionPlan.RevokeOnly -> if (!hard) { commitRevocationOnly(pos, settings, plan); true } else failHard(IllegalStateException("Hard overflow requires a smaller window."), "CONTEXT_LENGTH_EXCEEDED")
            LocalCompactionPlan.Unchanged -> failHard(IllegalStateException("Window exceeds model context capacity."), "CONTEXT_LENGTH_EXCEEDED")
            is LocalCompactionPlan.Refused -> failHard(plan.cause ?: IllegalStateException(plan.message), if (plan.minimumCapacityExceeded) "MINIMUM_CAPACITY_EXCEEDED" else "COMPACTION_REFUSED", plan.message)
        }
    }

    private suspend fun runPostFinalAutoMaintenanceOnce(beforeBoundary: ExecutionBoundary) {
        val after = try { state.readPosition() } catch (e: Exception) { if (e.isWLayerFatalEscape()) throw e; return }
        val settings = after.settings ?: return; val stateCommit = after.execution.stateCommit ?: return
        if (settings.runner is AgentRunnerSettings.Acp || after.boundary.status != TurnStatus.Open ||
            after.boundary.frontier.revertClock != beforeBoundary.frontier.revertClock ||
            after.boundary.frontier.turnClock != beforeBoundary.frontier.turnClock ||
            after.boundary.frontier.mainTrackIndex <= beforeBoundary.frontier.mainTrackIndex ||
            after.execution.pending.isNotEmpty() || after.execution.state !is AgentState.Completed.Success ||
            stateCommit.commit !is AssistantMessage.Final || stateCommit.commitIndex <= beforeBoundary.frontier.mainTrackIndex ||
            stateCommit.position == lastAutoMaintainedFinal || controlView.isPreempted(ControlPreemptionScope.Sampling)
        ) return
        lastAutoMaintainedFinal = stateCommit.position
        try {
            val input = buildModelInput(after, settings, acpCursor = null); val price = turn.price(input)
            if (price.fits && !price.exceedsAutoThreshold) return
            if (settings.runner is AgentRunnerSettings.Responses) {
                tryRemoteAutoResponsesOnce(input, propagateDrift = false)?.let { commitTransparentCheckpoint(after, settings, it, null); return }
            }
            val plan = planner.planLocalCompaction(state.agentId, input, LocalCompactionCause.SoftAuto, allowBareHandoff = false, pendingEmptyAtGroup = pendingEmptyResolver(after, input.window))
            if (plan is LocalCompactionPlan.Selected && plan.projectedCost < price.inputTokens) commitTransparentCheckpoint(after, settings, plan.checkpoint, plan.nextPrivateInvalidThrough)
        } catch (failure: Exception) {
            if (failure.isWLayerFatalEscape()) throw failure
            compactionLogger.warn(failure) { "Post-Final auto maintenance failed without overriding completion on agent=${state.agentId.value}." }
        }
    }

    private suspend fun handleManualCompact(cmd: TurnControl.Compact) {
        val pos = state.readPosition()
        if (pos.boundary.status != TurnStatus.Open) return
        if (cmd.commandId.isBlank() || '\u0000' in cmd.commandId) throw RejectedControl("INVALID_PAYLOAD", "Compaction commandId is invalid.")
        if (!cmd.matchesRevertClock(pos.boundary.frontier.revertClock)) throw RejectedControl("REVERT_CLOCK_MISMATCH", "Revert clock mismatch for manual compaction.")
        val requestedIntent = cmd.resumeIntent()
        val preReclaimed = when (state.storage.lookupManualCompactionSettlement(cmd.commandId, requestedIntent, pos.boundary.through, state.agentId)) {
            is ManualCompactionSettlementLookup.NarrowTerminal -> { publishHeadBestEffort(state.storage.currentHead()); return }
            ManualCompactionSettlementLookup.None -> false
            is ManualCompactionSettlementLookup.PreReclaimed -> true
            is ManualCompactionSettlementLookup.NarrowIntentConflict, is ManualCompactionSettlementLookup.LegacySourceConflict,
            is ManualCompactionSettlementLookup.PreReclaimIntentConflict, is ManualCompactionSettlementLookup.PreReclaimSourceConflict,
            -> throw RejectedControl("SOURCE_CONFLICT", "Compaction command ${cmd.commandId} conflicts with prior record.")
        }
        val hasPending = pos.execution.pending.isNotEmpty()
        val delta = previewDeltaOrRequireAdjudication(pos, WaitingInterruptionMode.ManualCompaction)
        val policy = resolveManualCompactPolicy(pos, cmd.resume, delta?.hasDeliveredOrTimedOutAwait == true)
        val pendingFence = if (hasPending) ManualCompactionPendingFence.Settle(pos.execution.pending) else ManualCompactionPendingFence.CompareOnly(emptyList())
        val preSettings = pos.settings
        if (pos.execution.state == AgentState.Empty || preSettings == null) {
            commitManualCompactionWithReconcile(cmd, requestedIntent, ManualCompactionWriteOutcome.Unchanged(if (preReclaimed) ACP_COMPACT_UNCONFIRMED_REASON else EMPTY_HISTORY_REASON), policy.followup, pos.boundary, emptyList(), emptyMap(), pendingFence, null)
            return
        }
        val resolution = resolveManualCompactOutcome(pos, preSettings, cmd, requestedIntent, preReclaimed, delta)
        val effectiveBoundary = resolveEffectiveCompactBoundary(pos, cmd, requestedIntent, !preReclaimed && preSettings.runner is AgentRunnerSettings.Acp)
        if (delta != null && effectiveBoundary == pos.boundary) waiting.verifyDeltaUnchanged(delta)
        val batch = buildManualCompactBatch(pos, preSettings, cmd, policy, resolution, delta?.commits.orEmpty(), effectiveBoundary.through.headIndex + 1L)
        commitManualCompactionWithReconcile(cmd, requestedIntent, batch.outcome, policy.followup, effectiveBoundary, batch.commits, batch.sourceIds, pendingFence, batch.acp)
        if (delta != null) waiting.disableTerminalNotificationsBestEffort(delta.terminalsToDisableNotify)
    }

    private fun buildManualCompactBatch(
        pos: DurablePosition, preSettings: KodexAgentSettings, cmd: TurnControl.Compact,
        policy: ManualCompactPolicy, resolution: ManualCompactResolution, deltaCommits: List<AgentCommit>, plannedIndex: Long,
    ): ManualCompactBatch {
        val needsResume = policy.shouldResume && (pos.execution.state is AgentState.Completed || pos.paused || pos.execution.pending.isNotEmpty())
        fun unchangedBatch(base: KodexAgentSettings, extra: List<AgentCommit>, reason: String, acp: AcpCursorChange? = null): ManualCompactBatch {
            val next = when { policy.shouldPause -> base.copy(pausedThrough = plannedIndex); needsResume && base.pausedThrough != null -> base.copy(pausedThrough = null); else -> base }
            val commits = buildList<AgentCommit> { addAll(deltaCommits); addAll(extra); if (next != preSettings) add(next); if (needsResume) add(Resume(policy.resumeReason)) }
            return ManualCompactBatch(commits, emptyMap(), ManualCompactionWriteOutcome.Unchanged(reason.replace("\u0000", "").trim().ifEmpty { NO_SAFE_IMPROVEMENT_REASON }), acp)
        }
        return when (resolution) {
            is ManualCompactResolution.Checkpoint -> {
                val nextBase = preSettings.nextContextWindow(nextWindowId).withMonotonePrivateInvalid(resolution.nextInvalid)
                val nextSettings = nextBase.copy(pausedThrough = when { policy.shouldPause -> plannedIndex; policy.shouldResume -> null; else -> nextBase.pausedThrough })
                val commits = buildList<AgentCommit> {
                    addAll(deltaCommits); add(nextSettings); add(resolution.checkpoint)
                    if (preSettings.runner is AgentRunnerSettings.Gemini) add(Continuation.Invalid(CompactionSummaryInvalidationReason))
                    if (policy.shouldResume) add(Resume(policy.resumeReason))
                }
                val detach = resolution.detachCursor?.let { AcpCursorChange(it, null, AcpNativeAskBatchEffect.Unbind(it.externalSessionId)) }
                ManualCompactBatch(commits, mapOf(commits.indexOfFirst { it is CompactionPoint } to "control:${cmd.commandId}"), ManualCompactionWriteOutcome.Compacted, detach)
            }
            is ManualCompactResolution.RevokeOnly -> {
                val updated = preSettings.withMonotonePrivateInvalid(resolution.nextInvalid)
                val extra = if (resolution.dropPreviousId || updated == preSettings) listOf(Continuation.Invalid(if (resolution.dropPreviousId) ExternalSessionMissingInvalidationReason else CompactionSummaryInvalidationReason)) else emptyList()
                unchangedBatch(updated, extra, "revoked_only")
            }
            is ManualCompactResolution.RetainedAcpCursor -> unchangedBatch(
                preSettings, resolution.usageTokens?.takeIf { it >= 0L }?.let { listOf(LlmRequestMeta.Usage(it)) }.orEmpty(),
                ACP_NATIVE_COMPACTED_REASON, AcpCursorChange(null, resolution.cursor, AcpNativeAskBatchEffect.None),
            )
            is ManualCompactResolution.Unchanged -> unchangedBatch(preSettings, emptyList(), resolution.reason)
        }
    }

    private suspend fun resolveManualCompactOutcome(
        pos: DurablePosition, settings: KodexAgentSettings, cmd: TurnControl.Compact,
        requestedIntent: ResumeIntent, preReclaimed: Boolean, delta: WaitingDelta?,
    ): ManualCompactResolution {
        if (preReclaimed) return ManualCompactResolution.Unchanged(ACP_COMPACT_UNCONFIRMED_REASON)
        val hasPending = pos.execution.pending.isNotEmpty()
        val currentCursor = if (settings.runner is AgentRunnerSettings.Acp) state.storage.readAcpCursor(pos.boundary) else null
        if (currentCursor != null && !hasPending) {
            val nativeOutcome = try { remote.compactAcpNative(buildModelInput(pos, settings, currentCursor), cmd.commandId, requestedIntent) } catch (e: Exception) {
                if (e.isWLayerFatalOrDriftEscape()) throw e
                if (isPreReclaimedAfterAcp(cmd, requestedIntent, pos.boundary.frontier.revertClock, e)) AcpNativeCompactionOutcome.Unconfirmed else AcpNativeCompactionOutcome.NotAttempted
            }
            when (nativeOutcome) {
                is AcpNativeCompactionOutcome.RetainedCursor -> return ManualCompactResolution.RetainedAcpCursor(nativeOutcome.cursor, nativeOutcome.usageTokens)
                AcpNativeCompactionOutcome.Unconfirmed -> return ManualCompactResolution.Unchanged(ACP_COMPACT_UNCONFIRMED_REASON)
                AcpNativeCompactionOutcome.Unsupported, AcpNativeCompactionOutcome.NotAttempted ->
                    if (isPreReclaimedAfterAcp(cmd, requestedIntent, pos.boundary.frontier.revertClock)) return ManualCompactResolution.Unchanged(ACP_COMPACT_UNCONFIRMED_REASON)
            }
        }
        val input = buildModelInput(pos, settings, currentCursor)
        if (settings.runner is AgentRunnerSettings.Responses && !hasPending) {
            compactResponsesRemoteV2WithManualRetry(pos, input, cmd.commandId)?.let { return ManualCompactResolution.Checkpoint(it) }
        }
        val plan = try {
            planner.planLocalCompaction(state.agentId, input, LocalCompactionCause.Manual, delta?.settledTools.orEmpty(), hasPending, allowBareHandoff = true, pendingEmptyAtGroup = pendingEmptyResolver(pos, input.window))
        } catch (e: Exception) { if (e.isWLayerFatalOrDriftEscape()) throw e; return ManualCompactResolution.Unchanged(NO_SAFE_IMPROVEMENT_REASON) }
        return when (plan) {
            is LocalCompactionPlan.Selected -> ManualCompactResolution.Checkpoint(plan.checkpoint, plan.nextPrivateInvalidThrough, currentCursor)
            is LocalCompactionPlan.RevokeOnly -> ManualCompactResolution.RevokeOnly(plan.dropPreviousId, plan.nextPrivateInvalidThrough)
            LocalCompactionPlan.Unchanged -> ManualCompactResolution.Unchanged(NO_SAFE_IMPROVEMENT_REASON)
            is LocalCompactionPlan.Refused -> ManualCompactResolution.Unchanged(plan.message.ifBlank { NO_SAFE_IMPROVEMENT_REASON })
        }
    }

    private suspend fun compactResponsesRemoteV2WithManualRetry(pos: DurablePosition, input: ModelInput, commandId: String): CompactionPoint? {
        repeat(MAX_MANUAL_REMOTE_ATTEMPTS) { attempt ->
            currentCoroutineContext().ensureActive(); state.verifyOwnership()
            if (attempt > 0 && state.readPosition().boundary != pos.boundary) throw PositionChanged()
            try { return remote.compactResponsesRemoteV2(input, commandId) } catch (failure: SamplingFailure) {
                if (failure.exposed || failure.kind != SamplingFailure.Kind.Transient || attempt + 1 >= MAX_MANUAL_REMOTE_ATTEMPTS) return null
            } catch (e: Exception) { if (e.isWLayerFatalOrDriftEscape()) throw e; return null }
        }
        return null
    }

    private suspend fun handleReconfigure(cmd: TurnControl.ReconfigureExecution) {
        val pos = state.readPosition()
        if (pos.boundary.status != TurnStatus.Open) return
        val preSettings = pos.settings?.takeIf { pos.boundary.frontier.mainTrackIndex > 0L }
            ?: throw RejectedControl(SwitchLlmRejection.InvalidState.name, "Agent is not initialized.")
        if (pos.execution.pending.any { it !is PendingAwaitRecord }) throw RejectedControl(SwitchLlmRejection.InvalidState.name, "Ordinary tools are pending.")
        val admitted = mapUnavailable("Target provider unavailable.") { state.admission.resolve(preSettings, cmd.intent) }
        try {
            val preState = pos.execution.state; val existingResume = pos.execution.stateCommit?.commit as? Resume
            if (admitted.unchanged && !reconfigureNeedsLifecycleWrite(cmd.resume, preState, pos.paused)) return
            val delta = previewDeltaOrRequireAdjudication(pos, WaitingInterruptionMode.Reconfigure)
            val settled = delta?.settledTools.orEmpty()
            val expectedResume = resolveReconfigureResume(cmd.resume, preState, pos.paused, settled, delta?.hasDeliveredOrTimedOutAwait == true)
            val targetIndex = pos.boundary.through.headIndex + 1L
            val needsResume = expectedResume && (preState is AgentState.Completed || pos.paused || settled.isNotEmpty())
            val prevCursor = if (!admitted.unchanged && preSettings.runner is AgentRunnerSettings.Acp) state.storage.readAcpCursor(pos.boundary) else null
            val applyPlan = if (admitted.unchanged) null else {
                val input = buildModelInput(pos, preSettings, prevCursor)
                when (val plan = mapUnavailable("Target provider unavailable.") {
                    planner.planSwitch(state.agentId, preSettings, admitted.settings, input, settled, pos.execution.pending.isNotEmpty(), admitted.resolvedPrevious, pendingEmptyResolver(pos, input.window))
                }) {
                    is SwitchWindowPlan.Rejected -> throw RejectedControl(plan.code, plan.message, plan.cause, plan.unavailable)
                    is SwitchWindowPlan.Apply -> plan
                }
            }
            val compacted = applyPlan?.checkpoint != null
            val baseSettings = if (applyPlan == null) preSettings else (
                if (compacted && applyPlan.nextSettings.windowNumber == admitted.settings.windowNumber) applyPlan.nextSettings.nextContextWindow(nextWindowId)
                else applyPlan.nextSettings
                ).withMonotonePrivateInvalid(preSettings.privateInvalidThrough)
            val applied = baseSettings.withReconfigurePause(expectedResume, preState, pos.paused, settled.isNotEmpty(), targetIndex)
            val detachingCursor = prevCursor?.takeIf {
                applyPlan != null && (!applyPlan.continuationReused || compacted || applied.runner !is AgentRunnerSettings.Acp ||
                    applied.cwd != preSettings.cwd || (applied.runner as? AgentRunnerSettings.Acp)?.providerConfig?.value?.clientConfigId !=
                    (preSettings.runner as? AgentRunnerSettings.Acp)?.providerConfig?.value?.clientConfigId)
            }
            val acpChange = detachingCursor?.let { AcpCursorChange(it, null, AcpNativeAskBatchEffect.Unbind(it.externalSessionId)) }
            val needsInvalidation = applyPlan != null && !applyPlan.continuationReused && (detachingCursor != null || preSettings.runner is AgentRunnerSettings.Gemini)
            mapUnavailable("Target provider unavailable.") {
                applyPlan?.revalidate?.invoke(); admitted.revalidateCatalog?.invoke()
                (admitted.releaseGuard as? RevalidatingDirectoryGuard)?.revalidate()
            }
            if (delta != null) waiting.verifyDeltaUnchanged(delta)
            state.verifyOwnership()
            if (state.readPosition().boundary != pos.boundary) throw PositionChanged()
            val commits = buildList<AgentCommit> {
                delta?.let { addAll(it.commits) }; add(applied); applyPlan?.checkpoint?.let(::add)
                if (needsInvalidation) add(Continuation.Invalid(SwitchLlmInvalidationReason))
                if (needsResume) add(Resume(mergeResumeReason(existingResume?.reason, ResumeReason.UserRequest)))
            }
            commitProtectedExecution(pos.boundary, commits, acp = acpChange)
            if (delta != null) waiting.disableTerminalNotificationsBestEffort(delta.terminalsToDisableNotify)
        } finally { admitted.releaseGuard?.invoke() }
    }

    private suspend fun previewDeltaOrRequireAdjudication(pos: DurablePosition, mode: WaitingInterruptionMode): WaitingDelta? =
        if (pos.execution.pending.isEmpty()) null else when (val preview = waiting.previewDeltaReadOnly(pos, mode)) {
            is ReadOnlyDeltaPreview.Ready -> preview.delta
            is ReadOnlyDeltaPreview.RequiresAdjudication -> throw TerminalAdjudicationRequiredException(preview.boundary, preview.unresolved)
        }
    private suspend fun tryRemoteAutoResponsesOnce(input: ModelInput, propagateDrift: Boolean): CompactionPoint? = try {
        remote.compactResponsesRemoteV2(input, commandId = null)
    } catch (e: Exception) { if (if (propagateDrift) e.isWLayerFatalOrDriftEscape() else e.isWLayerFatalEscape()) throw e; null }
    private suspend fun safePrice(input: ModelInput): WindowPrice? = try { turn.price(input) } catch (e: Exception) { if (e.isWLayerFatalOrDriftEscape()) throw e; null }
    private suspend fun commitTransparentCheckpoint(pos: DurablePosition, settings: KodexAgentSettings, checkpoint: CompactionPoint, nextInvalid: HistoryPosition?): Long {
        val commits = buildList<AgentCommit> {
            add(settings.nextContextWindow(nextWindowId).withMonotonePrivateInvalid(nextInvalid)); add(checkpoint)
            if (settings.runner is AgentRunnerSettings.Gemini) add(Continuation.Invalid(CompactionSummaryInvalidationReason))
        }
        return commitProtectedExecution(pos.boundary, commits)
    }
    private suspend fun commitRevocationOnly(pos: DurablePosition, settings: KodexAgentSettings, plan: LocalCompactionPlan.RevokeOnly): Long {
        val updated = settings.withMonotonePrivateInvalid(plan.nextPrivateInvalidThrough)
        val commits = buildList<AgentCommit> {
            if (updated != settings) add(updated)
            if (plan.dropPreviousId || updated == settings) add(Continuation.Invalid(if (plan.dropPreviousId) ExternalSessionMissingInvalidationReason else CompactionSummaryInvalidationReason))
        }
        return commitProtectedExecution(pos.boundary, commits)
    }
    private suspend fun commitTerminalFailure(pos: DurablePosition, cause: Throwable, code: String, explicitMessage: String? = null) {
        val latest = try { state.readPosition() } catch (_: PositionChanged) { pos }
        if (latest.boundary.status != TurnStatus.Open || latest.execution.state is AgentState.Completed) { publishHeadBestEffort(state.storage.currentHead()); return }
        val frontier = latest.boundary.frontier; val failureSourceId = frontier.turnFailureSourceId()
        if (failureSourceId in state.storage.findCommittedSourceEventIds(setOf(failureSourceId), frontier.revertClock)) { publishHeadBestEffort(state.storage.currentHead()); return }
        val rootCause = (cause as? SamplingFailure)?.cause ?: cause
        val summary = cause.responsesExitSummary()?.let { "$it " }.orEmpty()
        val detail = explicitMessage?.takeIf(String::isNotBlank) ?: "$summary${rootCause.failureMessage()}".trim().ifBlank { code }
        commitProtectedExecution(latest.boundary, listOf(IndexEvent.NoSteer.FailureNotice(detail), Completed.Failure(detail, abortReason = null)), mapOf(1 to failureSourceId))
        try { state.publishTurnError(TurnError(state.leaseId, "turn", code, detail)) } catch (e: Exception) { if (e.isWLayerFatalEscape()) throw e }
    }
    private suspend fun commitProtectedExecution(
        expected: ExecutionBoundary, commits: List<AgentCommit>, sourceEventIds: Map<Int, String> = emptyMap(), acp: AcpCursorChange? = null,
    ): Long = controlView.withProtectedWrite {
        val write = ExecutionWrite(expected, state.leaseId, commits, sourceEventIds, acp = acp); var retried = false
        var committedIndex: Long? = null
        while (committedIndex == null) {
            currentCoroutineContext().ensureActive(); state.verifyOwnership()
            val written = try { state.storage.commitExecutionIfAt(write) } catch (failure: Exception) {
                if (failure.isDeterministicWriteEscape()) throw failure
                currentCoroutineContext().ensureActive()
                val reconciled = try { state.verifyOwnership(); state.storage.reconcileExecution(write) } catch (e: Exception) {
                    if (e.isWLayerFatalEscape()) throw e; if (e !== failure) failure.addSuppressed(e)
                    throw RecoverableTurnInterruptionException("Failed to reconcile compaction/switch write.", failure)
                }
                when (reconciled) {
                    is ExecutionWriteResult.Written -> reconciled.commitIndex
                    ExecutionWriteResult.NotWritten -> if (!retried) { retried = true; continue } else throw RecoverableTurnInterruptionException("Compaction/switch write unconfirmed after local retry.", failure)
                    ExecutionWriteResult.Unknown -> throw RecoverableTurnInterruptionException("Compaction/switch write outcome unknown.", failure)
                }
            }
            publishHeadBestEffort(TimelineHead(expected.frontier.revertClock, written))
            committedIndex = written
        }
        committedIndex
    }
    private suspend fun commitManualCompactionWithReconcile(
        cmd: TurnControl.Compact, requestedIntent: ResumeIntent, outcome: ManualCompactionWriteOutcome, followup: ManualCompactionFollowup,
        expected: ExecutionBoundary, commits: List<AgentCommit>, sourceEventIds: Map<Int, String>, pendingFence: ManualCompactionPendingFence, acp: AcpCursorChange?,
    ): ManualCompactionCommitResult = controlView.withProtectedWrite {
        currentCoroutineContext().ensureActive(); state.verifyOwnership()
        try {
            state.commitManualCompaction(cmd.commandId, cmd.targetRevertClock?.value, requestedIntent, outcome, followup, expected, commits, clock.now(), sourceEventIds, pendingFence, acp)
                .also { publishHeadBestEffort(state.storage.currentHead()) }
        } catch (failure: Exception) {
            if (failure.isDeterministicWriteEscape()) throw failure
            currentCoroutineContext().ensureActive(); state.verifyOwnership()
            val receipt = try { recoveryOperation { state.storage.getManualCompactionReceipt(state.agentId, cmd.commandId) } } catch (e: Exception) {
                if (e.isWLayerFatalEscape()) throw e; if (e !== failure) failure.addSuppressed(e); null
            } ?: throw RecoverableTurnInterruptionException("Manual compaction ${cmd.commandId} receipt unconfirmed.", failure)
            if (receipt.resumeIntent != requestedIntent) throw ManualCompactionReceiptConflictException(state.agentId, cmd.commandId, receipt.resumeIntent, requestedIntent)
            publishHeadBestEffort(state.storage.currentHead())
            ManualCompactionCommitResult(receipt = receipt, commitIndex = null, replayed = true)
        }
    }
    private suspend fun resolveEffectiveCompactBoundary(initial: DurablePosition, cmd: TurnControl.Compact, requestedIntent: ResumeIntent, allowPreReclaim: Boolean): ExecutionBoundary {
        val latest = state.readPosition()
        if (latest.boundary == initial.boundary) return latest.boundary
        val initF = initial.boundary.frontier; val curF = latest.boundary.frontier
        if (!allowPreReclaim || latest.boundary.status != TurnStatus.Open || curF.revertClock != initF.revertClock ||
            curF.turnClock != initF.turnClock || curF.mainTrackIndex <= initF.mainTrackIndex || latest.boundary.pending != initial.boundary.pending
        ) throw PositionChanged()
        val match = state.storage.findManualCompactionPreReclaim(cmd.commandId, requestedIntent, latest.boundary.through, state.agentId)
        if (match !is ManualCompactionPreReclaimLookup.Matched || match.row.commitIndex != curF.mainTrackIndex) throw PositionChanged()
        val gap = (initF.mainTrackIndex + 1L) until curF.mainTrackIndex
        if (!gap.isEmpty() && state.storage.countCommitsIn(gap, MAIN_TRACK_COMMIT_TYPES, initF.revertClock) > 0) throw PositionChanged()
        val group = state.storage.getCommitsIn(curF.mainTrackIndex..curF.mainTrackIndex, expectedRevertClock = initF.revertClock)
        if (group.size != 1 || group.single() != match.row) throw PositionChanged()
        return latest.boundary
    }
    private suspend fun isPreReclaimedAfterAcp(cmd: TurnControl.Compact, intent: ResumeIntent, revertClock: RevertClock, cause: Throwable? = null): Boolean {
        val head = state.storage.currentHead()
        if (head.revertClock != revertClock) throw RevertClockMismatchException(revertClock, head.revertClock)
        return when (state.storage.findManualCompactionPreReclaim(cmd.commandId, intent, head, state.agentId)) {
            is ManualCompactionPreReclaimLookup.Matched -> true
            ManualCompactionPreReclaimLookup.NotFound -> false
            is ManualCompactionPreReclaimLookup.IntentConflict, is ManualCompactionPreReclaimLookup.SourceConflict ->
                throw RejectedControl("SOURCE_CONFLICT", "Manual compaction pre-reclaim conflict for ${cmd.commandId}.", cause)
        }
    }
    private suspend fun buildModelInput(position: DurablePosition, settings: KodexAgentSettings, acpCursor: AcpSessionCursor?): ModelInput {
        val head = position.boundary.head
        val window = if (head == null) ModelWindow(null, emptyList()) else state.storage.modelWindowAt(position.boundary.through, windowTypes, throughPartIndex = head.partIndex)
        val validCursor = acpCursor?.takeIf { c ->
            val runner = settings.runner as? AgentRunnerSettings.Acp ?: return@takeIf false
            head != null && c.cwd == settings.cwd && c.clientConfigId == runner.providerConfig.value.clientConfigId && c.through <= head
        }
        return ModelInput(position.boundary, settings, window, state.prefix, state.createWorkspacePrefix(), validCursor)
    }
    private suspend fun publishHeadBestEffort(head: TimelineHead) {
        try { state.publishHead(head) } catch (e: Exception) { if (e.isWLayerFatalEscape()) throw e }
    }
}

private inline fun <T> mapUnavailable(defaultMsg: String, block: () -> T): T = try { block() } catch (u: ProviderUnavailableException) {
    throw RejectedControl(SwitchLlmRejection.TargetUnavailable.name, u.message?.takeIf(String::isNotBlank) ?: defaultMsg, u, unavailable = true)
}
private fun resolveManualCompactPolicy(pos: DurablePosition, resume: Boolean?, hasDeliveredAwait: Boolean): ManualCompactPolicy {
    val existing = (pos.execution.stateCommit?.commit as? Resume)?.reason
    return when (val pre = pos.execution.state) {
        AgentState.Empty -> ManualCompactPolicy(false, false, if (resume == true) ManualCompactionFollowup.Blocked else ManualCompactionFollowup.Parked, ResumeReason.UserRequest)
        is AgentState.Completed -> ManualCompactPolicy(resume == true, false, if (resume == true) ManualCompactionFollowup.Continued else ManualCompactionFollowup.Parked, ResumeReason.UserRequest)
        is AgentState.AwaitPending -> (resume == true || (resume == null && (pre.hasImmediateOutcome || hasDeliveredAwait))).let { c ->
            ManualCompactPolicy(c, !c, if (c) ManualCompactionFollowup.Continued else ManualCompactionFollowup.Parked, if (resume == true) ResumeReason.UserRequest else ResumeReason.Recovery)
        }
        is AgentState.ToolPending -> (resume != false).let { c ->
            ManualCompactPolicy(c, !c, if (c) ManualCompactionFollowup.Continued else ManualCompactionFollowup.Parked, if (resume == true) ResumeReason.UserRequest else ResumeReason.Recovery)
        }
        else -> (resume == true || (resume == null && !pos.paused)).let { c ->
            val r = if (resume == true) mergeResumeReason(existing, ResumeReason.UserRequest) else if (resume == null && c) mergeResumeReason(existing, existing ?: ResumeReason.Recovery) else ResumeReason.Recovery
            ManualCompactPolicy(c, !c, if (c) ManualCompactionFollowup.Continued else ManualCompactionFollowup.Parked, r)
        }
    }
}
private fun resolveReconfigureResume(resume: Boolean?, preState: AgentState, prePaused: Boolean, settled: List<AgentCommit.CompletedTool>, hasDeliveredAwait: Boolean): Boolean = when (resume) {
    true -> settled.isNotEmpty() || preState.canResume(ResumeReason.UserRequest); false -> false
    null -> (preState as? AgentState.AwaitPending)?.let { it.hasImmediateOutcome || hasDeliveredAwait } ?: (preState.canRequestLlm && !prePaused)
}
private fun KodexAgentSettings.withReconfigurePause(expectedResume: Boolean, preState: AgentState, prePaused: Boolean, settledPending: Boolean, targetIndex: Long): KodexAgentSettings = when {
    expectedResume -> if (pausedThrough != null) copy(pausedThrough = null) else this
    preState.canRequestLlm || settledPending -> copy(pausedThrough = if (!settledPending && prePaused && pausedThrough != null) pausedThrough else targetIndex)
    else -> this
}
private fun KodexAgentSettings.nextContextWindow(nextId: () -> String): KodexAgentSettings = copy(windowNumber = windowNumber + 1L, previousWindowId = windowId, windowId = nextId())
private fun KodexAgentSettings.withMonotonePrivateInvalid(candidate: HistoryPosition?): KodexAgentSettings {
    val current = privateInvalidThrough
    return if (candidate == null || (current != null && candidate <= current)) this else copy(privateInvalidThrough = candidate)
}
private fun pendingEmptyResolver(position: DurablePosition, window: ModelWindow): (Long) -> Boolean {
    val suffixPending = window.suffix.filter { it.commit is Snapshot.PendingTools }; val pending = position.boundary.pending
    return { g -> (suffixPending.lastOrNull { it.commitIndex <= g }?.commit as? Snapshot.PendingTools)?.items?.isEmpty() ?: (pending.position?.takeIf { it.commitIndex <= g }?.let { pending.items.isEmpty() } ?: true) }
}
private fun DurablePosition.isEligibleForSampling(): Boolean =
    boundary.status == TurnStatus.Open && boundary.head != null && settings != null && !paused && execution.state.canRequestLlm && execution.pending.isEmpty() && boundary.pending.items.isEmpty()
private fun SamplingFailure.isWindowDowngradeKind(): Boolean =
    kind == SamplingFailure.Kind.PreviousIdRejected || kind == SamplingFailure.Kind.PrivateDataRejected || kind == SamplingFailure.Kind.ContextLengthExceeded
private fun CompactionPoint.isBareHandoff(): Boolean = artifact is CompactionPoint.Handoff && retainedItems.isEmpty() && active.isEmpty()
private fun Throwable.isWLayerDriftEscape(): Boolean = this is PositionChanged || this is ControlVersionDrift || this is RevertClockMismatchException || this is MainTrackFrontierMismatchException
private fun Throwable.isWLayerFatalEscape(): Boolean =
    this is CancellationException || containsStorageHandoff() || this is RecoverableTurnInterruptionException || this is TurnInvalidException ||
        this is TurnCancellingException || this is TurnAgentDeletedException || this is TurnErrorAlreadyCommittedException ||
        this is AgentWriteDenied || isProviderWriteOwnershipLost()
private fun Throwable.isWLayerFatalOrDriftEscape(): Boolean = isWLayerFatalEscape() || isWLayerDriftEscape()
private fun Throwable.isDeterministicWriteEscape(): Boolean =
    isWLayerFatalOrDriftEscape() || this is PendingRecordMismatchException || this is DuplicateSourceEventException ||
        this is RejectedControl || this is ManualCompactionReceiptConflictException
