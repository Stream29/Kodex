package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentruntime.composition.BoundTerminalInspector
import io.github.stream29.kodex.agentruntime.composition.BoundTerminalReadOnlyState
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.toInterruptedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.publicPayloadElement
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.spawnterminal.*
import kotlinx.coroutines.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.*

internal enum class TerminalUnprovenReason { FrozenWithoutExit, MissingEvidence, ForeignTicket, TerminatedPendingAck, StorageUnavailable }
internal enum class WaitingInterruptionMode { Reconfigure, ManualCompaction, StopOrRevert }

/** Immutable Δ projection (no closures, no cross-layer callbacks, no pre-commit control ACKs). */
internal data class WaitingDelta(
    val boundary: ExecutionBoundary, val pending: List<PendingRecord>,
    val commits: List<AgentCommit>, val settledTools: List<AgentCommit.CompletedTool>,
    val reviewedAwaitOutcomes: Map<String, EventOutcome>, val watchedTerminalRefs: Set<ScriptRunRef>,
    val terminalExits: Map<ScriptRunRef, DynamicEventBody.ScriptRunExited>, val absorbedTerminalRefs: Set<ScriptRunRef>,
    val terminalsToDisableNotify: List<ScriptRunRef>, val hasDeliveredOrTimedOutAwait: Boolean,
    val inboundOccurred: EventOutcome.Occurred? = null,
)

internal sealed interface ReadOnlyDeltaPreview {
    data class Ready(val delta: WaitingDelta) : ReadOnlyDeltaPreview
    /** Unproven read-only terminals: never guess, clear, or re-dispatch; defer to T's freeze adjudication. */
    data class RequiresAdjudication(
        val boundary: ExecutionBoundary, val pending: List<PendingRecord>, val unresolved: Map<String, TerminalUnprovenReason>,
    ) : ReadOnlyDeltaPreview
}

internal data class AwaitBatchSettlement(
    val commitIndex: Long?, val absorbedTerminalRefs: Set<ScriptRunRef>, val terminalsToDisableNotify: List<ScriptRunRef>,
)

internal fun EventOutcome?.toAwaitEventOutput(now: Instant, preserveTargets: List<String>? = null): AwaitEventOutput = when (this) {
    is EventOutcome.Occurred -> AwaitEventOutput(now, eventId = eventId, occurredAt = occurredAt, payload = publicPayloadElement())
    is EventOutcome.TimedOut -> AwaitEventOutput(now, timedOut = true, eventId = eventId, occurredAt = occurredAt)
    is EventOutcome.Retired -> AwaitEventOutput(now, eventId = eventId, retiredReason = reason)
    is EventOutcome.DeliveryFailed -> AwaitEventOutput(now, deliveryFailedReason = reason)
    null -> AwaitEventOutput(now, interrupted = true, eventIds = preserveTargets)
}

internal fun PendingAwait.localAwaitOutcome(inbound: EventOutcome.Occurred? = null): EventOutcome? = when {
    outcomeFrozen -> EventOutcome.Retired(arguments.eventIds.orEmpty().firstOrNull().orEmpty(), "Event unavailable.")
    immediateOutcome != null -> immediateOutcome
    else -> arguments.eventIds.orEmpty().firstNotNullOfOrNull { id -> inbound?.takeIf { it.eventId == id } }
}

internal fun PendingSpawnTerminalAwait.toRetiredCommit(outcome: EventOutcome.Retired): StableSpawnTerminal =
    StableSpawnTerminal(callId, itemId, arguments, StableSpawnTerminalResult.Failure(outcome.reason))

/** RL33 §5 waiting & terminal projection bound to narrow per-agent ports; never derives a new owner or ACKs controls. */
internal class WaitingProjection(
    private val storage: MutableKodexAgentStorage,
    private val spawnTerminalClient: SpawnTerminalClient,
    private val inspectBoundTerminal: BoundTerminalInspector,
    private val currentControls: suspend () -> RawControlsSnapshot,
    private val clock: Clock,
    private val verifyOwnership: suspend () -> Unit = {},
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    suspend fun readTerminalExits(
        revertClock: RevertClock, refs: Set<ScriptRunRef>, inboundOccurred: EventOutcome.Occurred? = null,
        verdictExits: Map<ScriptRunRef, DynamicEventBody.ScriptRunExited> = emptyMap(),
    ): Map<ScriptRunRef, DynamicEventBody.ScriptRunExited> {
        if (refs.isEmpty()) return emptyMap()
        val queued = recoveryOperation { currentControls() }.terminalExits(revertClock)
        val ledger = (storage as? DynamicEventAgentStorage)?.let { d -> recoveryOperation { d.readTerminalExits(refs) } }.orEmpty()
        return mergeAuthoritativeTerminalExits(refs, inboundOccurred, queued, ledger, verdictExits)
    }

    /** Pure read-only W Δ preview: never calls `freezePreparingTicket` or mutates Redis/storage. */
    suspend fun previewDeltaReadOnly(
        position: DurablePosition, mode: WaitingInterruptionMode, inboundOccurred: EventOutcome.Occurred? = null,
    ): ReadOnlyDeltaPreview {
        val (pending, boundStarts) = preparePendingForDelta(position, mode)
            ?: return ReadOnlyDeltaPreview.Ready(emptyDelta(position.boundary, inboundOccurred))
        val batchDeadline = timeSource.markNow() + TerminalObservationBatchBudgetMillis.milliseconds
        val unresolved = LinkedHashMap<String, TerminalUnprovenReason>()
        val verdictExits = LinkedHashMap<ScriptRunRef, DynamicEventBody.ScriptRunExited>()
        val boundObs = LinkedHashMap<PendingSpawnTerminal, TerminalObservation>()
        for ((record, bound) in boundStarts) {
            verifyOwnership()
            when (val verdict = recoveryOperation { inspectBoundTerminal.inspect(bound.ref, bound.dispatchTicket) }) {
                is BoundTerminalReadOnlyState.Exited -> {
                    verdictExits[bound.ref] = verdict.exit
                    boundObs[record] = if (verdict.exit.status == StableScriptRunExitedEvent.Status.Disconnected || record.arguments.timeout == 0L) {
                        TerminalObservation(bound.ref, bound.startedAt, record.arguments, TerminalObservation.Sample.Returned(null))
                    } else spawnTerminalClient.observeTerminalWithBudget(bound.ref, record.arguments, bound.startedAt, batchDeadline)
                }
                is BoundTerminalReadOnlyState.Dispatching -> if (verdict.ticket != bound.dispatchTicket) {
                    unresolved[record.callId] = TerminalUnprovenReason.ForeignTicket
                } else boundObs[record] = if (record.arguments.timeout == 0L) {
                    TerminalObservation(bound.ref, bound.startedAt, record.arguments, TerminalObservation.Sample.Returned(unsampledRunningTerminalOutput(bound.ref, record.arguments)))
                } else spawnTerminalClient.observeTerminalWithBudget(bound.ref, record.arguments, bound.startedAt, batchDeadline)
                BoundTerminalReadOnlyState.Frozen -> unresolved[record.callId] = TerminalUnprovenReason.FrozenWithoutExit
                BoundTerminalReadOnlyState.MissingEvidence -> unresolved[record.callId] = TerminalUnprovenReason.MissingEvidence
                BoundTerminalReadOnlyState.ForeignTicket -> unresolved[record.callId] = TerminalUnprovenReason.ForeignTicket
                BoundTerminalReadOnlyState.TerminatedPendingAck -> unresolved[record.callId] = TerminalUnprovenReason.TerminatedPendingAck
                is BoundTerminalReadOnlyState.Unavailable -> unresolved[record.callId] = TerminalUnprovenReason.StorageUnavailable
            }
        }
        if (unresolved.isNotEmpty()) return ReadOnlyDeltaPreview.RequiresAdjudication(position.boundary, pending, unresolved)
        val awaitObs = observeTerminalAwaits(pending.filterIsInstance<PendingSpawnTerminalAwait>(), batchDeadline) { false }
        return ReadOnlyDeltaPreview.Ready(assembleDelta(position, pending, mode, boundObs, awaitObs, verdictExits, inboundOccurred))
    }

    /** Explicit T-owned mutating freeze adjudication path; only this path writes real `UnknownOutcome` failures. */
    suspend fun projectDeltaWithAdjudication(
        position: DurablePosition, mode: WaitingInterruptionMode, inboundOccurred: EventOutcome.Occurred? = null,
        checkOwnership: suspend () -> Unit = verifyOwnership,
    ): WaitingDelta {
        val (pending, boundStarts) = preparePendingForDelta(position, mode)
            ?: return emptyDelta(position.boundary, inboundOccurred)
        val batchDeadline = timeSource.markNow() + TerminalObservationBatchBudgetMillis.milliseconds
        val boundObs = boundStarts.keys.associateWith { record ->
            checkOwnership()
            spawnTerminalClient.adjudicateBindingWithFreeze(record, closing = true, batchDeadline = batchDeadline)
        }
        val awaitObs = observeTerminalAwaits(pending.filterIsInstance<PendingSpawnTerminalAwait>(), batchDeadline, checkOwnership) { false }
        return assembleDelta(position, pending, mode, boundObs, awaitObs, emptyMap(), inboundOccurred)
    }

    /** Re-verifies original pending cut, await outcomes, and authoritative exits before atomic commit. */
    suspend fun verifyDeltaUnchanged(delta: WaitingDelta): DurablePosition {
        val latest = recoveryOperation { storage.readDurablePosition() }
        if (latest.boundary != delta.boundary) throw PositionChanged()
        val rc = latest.boundary.frontier.revertClock
        if (reviewAwaitOutcomes(rc, delta.pending) != delta.reviewedAwaitOutcomes) throw PositionChanged()
        if (delta.watchedTerminalRefs.isNotEmpty()) {
            val verdictExits = buildMap {
                if (storage !is DynamicEventAgentStorage) for (bound in boundTerminalStarts(delta.pending).values) if (bound.ref in delta.watchedTerminalRefs) {
                    (recoveryOperation { inspectBoundTerminal.inspect(bound.ref, bound.dispatchTicket) } as? BoundTerminalReadOnlyState.Exited)?.let { put(bound.ref, it.exit) }
                }
            }
            if (readTerminalExits(rc, delta.watchedTerminalRefs, delta.inboundOccurred, verdictExits) != delta.terminalExits) throw PositionChanged()
        }
        return latest
    }

    /** Settles active awaits in frozen-value -> target-order -> timeout precedence without pre-ACKing controls. */
    suspend fun settleAwaitsBatch(
        expected: ExecutionBoundary, leaseId: String, targets: List<PendingAwaitRecord>,
        trailingCommits: List<AgentCommit> = emptyList(), trailingSourceEventIds: Map<Int, String> = emptyMap(),
        inboundOccurred: EventOutcome.Occurred? = null, preserveInterruptedTargets: Boolean = false,
        timedOut: (PendingAwaitRecord) -> Boolean,
    ): AwaitBatchSettlement {
        require(expected.status == TurnStatus.Open && leaseId.isNotBlank()) { "Await settlement requires an open leased turn." }
        require(targets.isNotEmpty() && targets.all { it in expected.pending.items }) { "Targets must match expected pending snapshot." }
        val batchDeadline = timeSource.markNow() + TerminalObservationBatchBudgetMillis.milliseconds
        val prepared = observeTerminalAwaits(targets.filterIsInstance<PendingSpawnTerminalAwait>().onEach { it.requireValidBindingStart() }, batchDeadline) { timedOut(it) }
        val queuedExits = if (prepared.isEmpty()) emptyMap() else recoveryOperation { currentControls() }.terminalExits(expected.frontier.revertClock)
        val disableNotify = mutableListOf<ScriptRunRef>()
        fun resolveTerminal(record: PendingSpawnTerminalAwait, outcome: EventOutcome?): StableSpawnTerminal {
            if (outcome is EventOutcome.Retired) return record.toRetiredCommit(outcome)
            val ledger = (outcome as? EventOutcome.Occurred)?.let { mapOf(record.terminalId to it) }.orEmpty()
            val exit = mergeAuthoritativeTerminalExits(setOf(record.terminalId), inboundOccurred, queuedExits, ledger)[record.terminalId]
            val obs = prepared.getValue(record)
            if (exit != null) checkSnapshotExitConsistency(record.terminalId, exit, obs.snapshot)
            return obs.awaitCommit(record, clock, exit, outcome is EventOutcome.TimedOut)
        }
        val dynamic = storage as? DynamicEventAgentStorage
        if (dynamic != null) {
            val result = dynamic.settleBuiltinAwaitsBatchIfAt(
                expected.frontier.revertClock, expected.frontier.turnClock, leaseId, targets, trailingCommits, trailingSourceEventIds,
                buildCompletedCommit = { record, outcome, pgNow ->
                    when (record) {
                        is PendingAwait -> StableAwait(record.callId, record.itemId, record.arguments, StableAwaitEventResult.Output(outcome.toAwaitEventOutput(pgNow, record.arguments.eventIds.takeIf { preserveInterruptedTargets })))
                        is PendingSpawnTerminalAwait -> resolveTerminal(record, outcome).also { settled ->
                            if (outcome !is EventOutcome.Retired && !record.arguments.notifyOnExit && !(settled.result as? StableSpawnTerminalResult.Output)?.value.isFinalExit) disableNotify += record.terminalId
                        }
                        else -> error("Unexpected non-await record: ${record::class.simpleName}")
                    }
                },
                timestamp = clock.now(), inboundOccurred = inboundOccurred,
            )
            return AwaitBatchSettlement(result.commitIndex, result.absorbedTerminalRefs, disableNotify.distinct())
        }
        val now = clock.now()
        val absorbed = linkedSetOf<ScriptRunRef>()
        var lastCommit: Long? = null
        for ((idx, record) in targets.withIndex()) {
            val completed = when (record) {
                is PendingAwait -> {
                    val outcome = record.localAwaitOutcome(inboundOccurred)
                    val out = outcome?.toAwaitEventOutput(now) ?: if (timedOut(record)) AwaitEventOutput(now, timedOut = true) else AwaitEventOutput(now, interrupted = true, eventIds = record.arguments.eventIds.takeIf { preserveInterruptedTargets })
                    StableAwait(record.callId, record.itemId, record.arguments, StableAwaitEventResult.Output(out))
                }
                is PendingSpawnTerminalAwait -> resolveTerminal(record, inboundOccurred).also { settled ->
                    if ((settled.result as? StableSpawnTerminalResult.Output)?.value.isFinalExit) absorbed += record.terminalId else if (!record.arguments.notifyOnExit) disableNotify += record.terminalId
                }
            }
            val surviving = if (idx == targets.lastIndex) trailingCommits.withIndex().filterNot { (_, c) -> c is StableScriptRunExitedEvent && c.terminalId in absorbed } else emptyList()
            val remapped = buildMap { for ((newIdx, item) in surviving.withIndex()) trailingSourceEventIds[item.index]?.let { put(newIdx, it) } }
            lastCommit = storage.settlePendingIfAt(expected.frontier.revertClock, expected.frontier.turnClock, record, completed, now, surviving.map { it.value }, leaseId, remapped)
        }
        return AwaitBatchSettlement(lastCommit, absorbed, disableNotify.distinct())
    }

    /** Post-commit best-effort notification opt-out by exact original [ScriptRunRef]. */
    suspend fun disableTerminalNotificationsBestEffort(refs: Collection<ScriptRunRef>) {
        for (ref in refs) try { spawnTerminalClient.disableExitNotification(ref) } catch (c: CancellationException) { throw c } catch (_: Exception) {}
    }

    private fun preparePendingForDelta(position: DurablePosition, mode: WaitingInterruptionMode): Pair<List<PendingRecord>, Map<PendingSpawnTerminal, BoundTerminalIdentity>>? {
        val pending = position.execution.pending
        if (mode == WaitingInterruptionMode.Reconfigure) require(pending.all { it is PendingAwaitRecord }) { "Ordinary tools are pending." }
        if (pending.isEmpty()) return null
        val boundStarts = boundTerminalStarts(pending)
        for (record in pending) if (record is PendingSpawnTerminalAwait) record.requireValidBindingStart()
        return pending to boundStarts
    }

    private suspend fun assembleDelta(
        position: DurablePosition, pending: List<PendingRecord>, mode: WaitingInterruptionMode,
        boundObs: Map<PendingSpawnTerminal, TerminalObservation>, awaitObs: Map<PendingSpawnTerminalAwait, TerminalObservation>,
        verdictExits: Map<ScriptRunRef, DynamicEventBody.ScriptRunExited>, inboundOccurred: EventOutcome.Occurred?,
    ): WaitingDelta {
        val rc = position.boundary.frontier.revertClock
        val watched = buildSet {
            for (obs in boundObs.values) if (obs.decision !is BoundTerminalRecoveryResult.UnknownOutcome) add(obs.ref)
            for (obs in awaitObs.values) add(obs.ref)
        }
        val exits = readTerminalExits(rc, watched, inboundOccurred, verdictExits)
        val reviewed = reviewAwaitOutcomes(rc, pending)
        val now = clock.now()
        val commits = mutableListOf<AgentCommit>(Snapshot.PendingTools(emptyList()))
        val settledTools = mutableListOf<AgentCommit.CompletedTool>()
        val absorbed = linkedSetOf<ScriptRunRef>()
        val disableNotify = mutableListOf<ScriptRunRef>()
        var hasDelivered = false
        fun recordCommit(c: AgentCommit) { commits += c; if (c is AgentCommit.CompletedTool) settledTools += c }
        val reason = if (mode == WaitingInterruptionMode.ManualCompaction) "tool execution interrupted before manual compaction" else "tool execution interrupted before completion"
        for (record in pending) when (record) {
            is PendingAwait -> recordCommit(
                if (mode == WaitingInterruptionMode.StopOrRevert) checkNotNull(record.toInterruptedCommitOrNull(reason)) else {
                    val outcome = if (storage is DynamicEventAgentStorage) {
                        reviewed[record.callId] ?: record.arguments.eventIds.orEmpty().firstNotNullOfOrNull { id -> inboundOccurred?.takeIf { it.eventId == id } }
                    } else record.localAwaitOutcome(inboundOccurred)
                    if (outcome is EventOutcome.Occurred || outcome is EventOutcome.TimedOut) hasDelivered = true
                    StableAwait(record.callId, record.itemId, record.arguments, StableAwaitEventResult.Output(outcome.toAwaitEventOutput(now, record.arguments.eventIds.takeIf { mode == WaitingInterruptionMode.ManualCompaction })))
                },
            )
            is PendingSpawnTerminalAwait -> {
                val denied = reviewed[record.callId] as? EventOutcome.Retired
                val obs = awaitObs.getValue(record)
                val exit = exits[record.terminalId]
                if (exit != null) checkSnapshotExitConsistency(record.terminalId, exit, obs.snapshot)
                recordCommit(
                    when {
                        denied != null -> record.toRetiredCommit(denied)
                        mode == WaitingInterruptionMode.StopOrRevert -> obs.output(clock, exit)?.takeIf { it.value.isFinalExit }?.let {
                            absorbed += record.terminalId; StableSpawnTerminal(record.callId, record.itemId, record.arguments, it)
                        } ?: run { if (!record.arguments.notifyOnExit) disableNotify += record.terminalId; checkNotNull(record.toInterruptedCommitOrNull(reason)) }
                        else -> resolveInterruptedTerminalAwait(record, obs, exit).also { settled ->
                            if (exit != null || (settled.result as? StableSpawnTerminalResult.Output)?.value.isFinalExit) { hasDelivered = true; absorbed += record.terminalId }
                            else if (!record.arguments.notifyOnExit) disableNotify += record.terminalId
                        }
                    },
                )
            }
            is PendingSpawnTerminal -> boundObs[record]?.let { obs ->
                val decision = obs.decision
                val exit = exits[obs.ref]
                if (exit != null) checkSnapshotExitConsistency(obs.ref, exit, obs.snapshot)
                val result = when {
                    decision is BoundTerminalRecoveryResult.UnknownOutcome -> StableSpawnTerminalResult.Failure(decision.message)
                    decision.isExited -> { absorbed += obs.ref; checkNotNull(obs.output(clock, null)) }
                    exit != null -> { absorbed += obs.ref; checkNotNull(obs.output(clock, exit)) }
                    else -> obs.output(clock, null)?.takeIf { it.value.isFinalExit }?.also { absorbed += obs.ref } ?: run {
                        if (!obs.arguments.notifyOnExit) disableNotify += obs.ref
                        StableSpawnTerminalResult.Failure("${reason.replaceFirstChar(Char::uppercaseChar)}; terminal ${obs.ref.value} may still be running.")
                    }
                }
                recordCommit(StableSpawnTerminal(record.callId, record.itemId, obs.arguments, result))
            } ?: record.toInterruptedCommitOrNull(reason)?.let(::recordCommit)
            else -> record.toInterruptedCommitOrNull(reason)?.let(::recordCommit)
        }
        return WaitingDelta(position.boundary, pending, commits, settledTools, reviewed, watched, exits, absorbed, disableNotify.distinct(), hasDelivered, inboundOccurred)
    }

    private suspend fun reviewAwaitOutcomes(revertClock: RevertClock, pending: List<PendingRecord>): Map<String, EventOutcome> =
        if (storage is DynamicEventAgentStorage && pending.any { it is PendingAwaitRecord }) recoveryOperation { storage.reconfigureAwaitOutcomes(revertClock, pending) } else emptyMap()

    private suspend fun observeTerminalAwaits(
        records: List<PendingSpawnTerminalAwait>, batchDeadline: TimeMark,
        checkOwnership: suspend () -> Unit = verifyOwnership,
        timedOut: (PendingSpawnTerminalAwait) -> Boolean,
    ): Map<PendingSpawnTerminalAwait, TerminalObservation> = records.associateWith { record ->
        checkOwnership()
        spawnTerminalClient.observeTerminalWithBudget(record.terminalId, record.arguments, record.startedAt, batchDeadline, timedOut(record))
    }

    private fun resolveInterruptedTerminalAwait(record: PendingSpawnTerminalAwait, observation: TerminalObservation, exit: DynamicEventBody.ScriptRunExited?): StableSpawnTerminal {
        val out = observation.output(clock, exit)
        val result = if (out == null || (out.value.status == TerminalExecutionStatus.Running && !observation.hasRunningSample)) StableSpawnTerminalResult.Failure("等待已中断，终端状态未知") else out
        return StableSpawnTerminal(record.callId, record.itemId, record.arguments, result)
    }

    private fun emptyDelta(boundary: ExecutionBoundary, inboundOccurred: EventOutcome.Occurred?) = WaitingDelta(
        boundary, emptyList(), emptyList(), emptyList(), emptyMap(), emptySet(), emptyMap(), emptySet(), emptyList(), false, inboundOccurred,
    )
}
