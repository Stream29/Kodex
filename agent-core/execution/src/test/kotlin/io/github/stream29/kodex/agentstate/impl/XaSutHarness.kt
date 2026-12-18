package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

internal enum class MutantKind { None, BrokenTurnClockFence, ATrackAdvancesMainTrack, WrongSafePointQueueJump, EqualLengthWindowReorder }

/**
 * SUT harness for the X_a reference state machine.
 * Directly exercises `MutableKodexAgentStorage`, provider transitions, `ResponsesSwitchCodec`, and
 * `InMemoryTurnStore`. `applySafePointStep` drives `TurnStore` from harness code rather than a
 * production actor loop.
 */
internal class XaSut(
    val storage: MutableKodexAgentStorage,
    val turnStore: TurnStore,
    val provider: ResponsesLlmProvider,
    private val host: TestProviderHost,
    private val budgetBox: MutableBudgetBox,
    private val mutant: MutantKind,
    private val settlementPreparer: SwitchPendingSettlementPreparer,
) {
    private val acpCodec = acpSwitchCodec(allowReuse = true)
    private var leaseSeq = 0
    private var cmdSeq = 0
    private var currentLeaseId: TurnLeaseId? = null
    private var lastEnqueuedControl: TurnControl? = null
    private var cancelledByAction: List<AskUserEntry> = emptyList()
    var lastOutcome: String = "init"
    var steerTurnWakeupCount: Int = 0
    var lastBudgetCheck: Triple<BudgetBoundary, Long, Long>? = null
    var lastSnapshot: XaDetailedSnapshot? = null
        private set

    fun requireSnapshot(): XaDetailedSnapshot = checkNotNull(lastSnapshot) { "observe() must run before invariants" }

    suspend fun observe(): XaObservation {
        val head = storage.currentHead()
        val frontier = storage.currentMainTrackFrontier()
        val mainIndex = frontier.mainTrackIndex
        val allRows = if (head.headIndex >= 0) storage.getCommitsIn(0..head.headIndex, AgentCommitType.All, head.revertClock) else emptyList()
        val rawWindow = if (head.headIndex >= 0) storage.activeMessageWindowAt(head.headIndex, head.revertClock) else emptyList()
        val activeWindow = if (mutant == MutantKind.EqualLengthWindowReorder && rawWindow.size >= 2) {
            rawWindow.dropLast(2) + rawWindow.last() + rawWindow[rawWindow.lastIndex - 1]
        } else rawWindow
        val pendingRecords = if (head.headIndex >= 0) storage.getUnstableAtOrNull(head.headIndex).orEmpty() else emptyList()
        val askUsers = if (head.headIndex >= 0) {
            storage.getAskUsersAt(head.headIndex).map { entry ->
                val c = entry.cancelled
                if (c != null && c.reason == AskUserCancellationReason.WaiterDisconnected && c.cancelledAt != OracleTimestamp) {
                    entry.copy(cancelled = c.copy(cancelledAt = OracleTimestamp))
                } else entry
            }
        } else emptyList()
        val activeSettings = if (mainIndex >= 0) {
            storage.getSettingsAtOrNull(mainIndex)?.let { settings ->
                assertTrue(settings.windowId.isNotBlank(), "windowId must never be blank")
                if (settings.windowNumber > 0L) {
                    assertTrue(settings.windowId != settings.previousWindowId, "nextContextWindow must advance windowId")
                    settings.copy(
                        windowId = "win-${settings.windowNumber}",
                        previousWindowId = "win-${settings.windowNumber - 1}",
                    )
                } else settings
            }
        } else null
        val snapshot = XaDetailedSnapshot(
            head = head, frontier = frontier,
            phaseAtMain = storage.getStateAt(head.revertClock, mainIndex),
            phaseAtHead = storage.getStateAt(head.revertClock, head.headIndex),
            activeWindow = activeWindow, pendingRecords = pendingRecords,
            activeSettings = activeSettings,
            activeContinuation = if (mainIndex >= 0) storage.latestActiveContinuation(head.revertClock.value, mainIndex)?.cursor else null,
            askUsers = askUsers, cancelledByAction = cancelledByAction,
            controls = turnStore.listControlsWithVersion(OracleAgentId),
            turnState = turnStore.getTurnState(OracleAgentId),
            lastOutcome = lastOutcome, lastRejectionCategory = rejectionCategoryOf(lastOutcome),
            groupRowCounts = allRows.groupingBy { it.index }.eachCount().entries.sortedBy { it.key }.map { it.key to it.value },
            allRows = allRows,
        )
        lastSnapshot = snapshot
        return snapshot.toCoarseObservation()
    }

    private suspend fun commitTurnBatch(frontier: MainTrackFrontier, commits: List<AgentCommit>, kind: String, suffix: String = "") {
        lastOutcome = try {
            val index = storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits, OracleTimestamp)
            "$kind:$index$suffix"
        } catch (_: TurnErrorAlreadyCommittedException) {
            "duplicate_turn_error"
        } catch (failure: IllegalArgumentException) {
            if (failure.message != "Cannot resume or complete successfully while tools are pending.") throw failure
            "pending_blocks_completion"
        }
    }

    suspend fun apply(action: XaAction) {
        lastBudgetCheck = null
        cancelledByAction = emptyList()
        when (action) {
            XaAction.BeginTurn -> {
                currentLeaseId?.let { turnStore.releaseAndWake(OracleAgentId, it, stopSettled = true) }
                val leaseId = TurnLeaseId("lease-${++leaseSeq}")
                turnStore.startTurn(OracleAgentId, leaseId)
                val (_, frontier) = storage.beginTurn()
                assertTrue(turnStore.transitionTurnState(OracleAgentId, TurnState.Active(leaseId, null, TurnPhase.Running), TurnState.Active(leaseId, frontier.turnClock, TurnPhase.Running)))
                currentLeaseId = leaseId
                host.bind(frontier)
                lastOutcome = "begin_turn:${frontier.turnClock.value}"
            }
            is XaAction.CommitMainTrack -> {
                val f = storage.currentMainTrackFrontier()
                val settings = if (f.mainTrackIndex >= 0) storage.getSettingsAtOrNull(f.mainTrackIndex) else null
                commitTurnBatch(f, buildMainTrackBatch(action.kind, f.revertClock.value, settings), "commit_main")
            }
            is XaAction.CommitObservationOnly -> {
                val f = storage.currentMainTrackFrontier()
                commitTurnBatch(f, listOf(buildObservationCommit(action.kind)), "commit_obs")
            }
            XaAction.AttemptStaleTurnClockWrite -> {
                val f = storage.currentMainTrackFrontier()
                lastOutcome = if (f.turnClock.value > 0L) {
                    val stale = TurnClock(f.turnClock.value - 1L)
                    assertFailsWith<MainTrackFrontierMismatchException>("Stale turn_clock ${stale.value} must be fenced") {
                        storage.commitIfAt(f.revertClock, stale, f.mainTrackIndex, listOf(StableError("must-be-fenced")), OracleTimestamp)
                    }
                    "stale_turn_fenced"
                } else "stale_turn_noop"
            }
            is XaAction.CreateAskUser -> {
                val count = if (storage.currentHead().headIndex >= 0) storage.getAskUsersAt(storage.currentHead().headIndex).size else 0
                val epoch = if (currentLeaseId != null) {
                    host.requireActiveTurn()
                    host.currentFrontier().revertClock
                } else storage.currentHead().revertClock
                val entry = storage.createAskUser(oracleAskQuestions(count + 1L), OracleTimestamp, action.deliveryMode, epoch)
                lastOutcome = "ask_created:${entry.askId.value}"
            }
            is XaAction.AnswerAskUser -> {
                val targetId = AskId(action.slot + 1)
                lastOutcome = runCatching { storage.answerAskUser(targetId, oracleAskResponse(targetId.value), OracleTimestamp) }.fold(
                    onSuccess = { entry ->
                        if (entry.deliveryMode == AskUserDeliveryMode.SteerTurn) steerTurnWakeupCount++
                        "ask_answered:${entry.askId.value}:${entry.deliveryMode}"
                    },
                    onFailure = { err ->
                        when (err) {
                            is AskUserEntryNotFound -> "ask_answer_not_found:${targetId.value}"
                            is AskUserAlreadyAnswered -> "ask_answer_already_answered:${targetId.value}"
                            is AskUserAlreadyCancelled -> "ask_answer_already_cancelled:${targetId.value}"
                            else -> throw err
                        }
                    },
                )
            }
            is XaAction.CancelAskUser -> {
                val targetId = AskId(action.slot + 1)
                cancelledByAction = listOfNotNull(storage.cancelAskUser(targetId, action.reason, OracleTimestamp))
                lastOutcome = "ask_cancel:${targetId.value}:${cancelledByAction.isNotEmpty()}"
            }
            is XaAction.CancelPendingAskUsers -> {
                cancelledByAction = storage.cancelPendingAskUsers(action.reason, OracleTimestamp)
                lastOutcome = "ask_cancel_pending:${cancelledByAction.size}"
            }
            is XaAction.CompleteToolCall -> {
                if (currentLeaseId == null) {
                    assertFailsWith<IllegalStateException> { provider.completeToolCall(host, oracleCompletedTool(oraclePendingReadMedia(999))) }
                    lastOutcome = "complete_tool_no_owner"
                    return
                }
                val head = storage.currentHead()
                val candidates = (storage.getStateAt(head.revertClock, head.headIndex) as? AgentState.ToolPending)?.events.orEmpty().filterIsInstance<PendingReadMedia>()
                val chosen = if (action.pickFromBack) candidates.lastOrNull() else candidates.firstOrNull()
                if (chosen == null) {
                    assertFailsWith<IllegalArgumentException> { provider.completeToolCall(host, oracleCompletedTool(oraclePendingReadMedia(999))) }
                    lastOutcome = "complete_tool_unmatched"
                } else {
                    provider.completeToolCall(host, oracleCompletedTool(chosen))
                    lastOutcome = "complete_tool:${chosen.callId}"
                }
            }
            is XaAction.AddPendingOverCurrent -> {
                val f = storage.currentMainTrackFrontier()
                val rec: PendingRecord = if (action.orphan) oraclePendingServerToolSearch(action.tag) else oraclePendingReadMedia(action.tag)
                lastOutcome = "add_pending:${storage.addPendingIfAt(f.revertClock, f.turnClock, rec, OracleTimestamp)}:${action.orphan}"
            }
            is XaAction.SingleTransactionFailActiveTurn -> {
                val f = storage.currentMainTrackFrontier()
                val pending = if (f.mainTrackIndex >= 0) storage.getUnstableAtOrNull(f.mainTrackIndex).orEmpty() else emptyList()
                val commits = buildList {
                    if (pending.isNotEmpty()) { add(UnstableSnapshot(emptyList())); addAll(pending.mapNotNull { it.toFailedCommitOrNull(INTERRUPTED_MESSAGE) }) }
                    add(StableError("fail-active-turn-${action.tag}"))
                }
                commitTurnBatch(f, commits, "fail_active_turn", ":cleared=${pending.size}")
            }
            is XaAction.ClearPending -> {
                if (currentLeaseId == null) { assertFailsWith<IllegalStateException> { host.clearInterruptedPending(provider, action.includeAwaits) }; lastOutcome = "clear_pending_no_owner"; return }
                var callbacks = 0
                host.clearInterruptedPending(provider, action.includeAwaits) { callbacks++ }
                lastOutcome = "clear_pending:$callbacks:${action.includeAwaits}"
            }
            is XaAction.SwitchLlm -> applySwitchLlm(action)
            is XaAction.RevertTo -> {
                val head = storage.currentHead()
                val f = storage.currentMainTrackFrontier()
                val targetIndex = resolveRevertIndex(action.target, head.headIndex)
                val newHead = storage.revertTo(f.revertClock, f.turnClock, targetIndex)
                assertFailsWith<RevertClockMismatchException> { storage.getStateAt(f.revertClock, -1) }
                assertFailsWith<RevertClockMismatchException> { storage.commitIfAt(f.revertClock, f.turnClock, null, listOf(StableError("old-epoch")), OracleTimestamp) }
                val pruned = turnStore.pruneControls(OracleAgentId, f.revertClock)
                host.rebindRevertClock(newHead.revertClock)
                lastOutcome = "revert_to:$targetIndex:clock=${newHead.revertClock.value}:pruned=${pruned.size}"
            }
            is XaAction.EnqueueControl -> applyEnqueueControl(action)
            XaAction.SignalCancel -> lastOutcome = "signal_cancel:${turnStore.signalCancel(OracleAgentId, currentLeaseId)}"
            XaAction.SafePointStep -> applySafePointStep()
        }
    }

    private suspend fun applySwitchLlm(action: XaAction.SwitchLlm) {
        val f = storage.currentMainTrackFrontier()
        val request = buildSwitchRequest(action.target, f.revertClock)
        val delta = action.budget.deltaFromEstimated
        val source = if (delta != null && request.providerConfig is AgentProviderConfig.Responses && f.mainTrackIndex >= 0) storage.getSettingsAtOrNull(f.mainTrackIndex) else null
        if (source != null && delta != null) {
            val activePending = when (val phase = storage.getStateAt(f.revertClock, f.mainTrackIndex)) {
                is AgentState.ToolPending -> phase.events
                is AgentState.AwaitPending -> phase.events
                else -> emptyList()
            }
            val projectedWindow = storage.activeMessageWindowAt(storage.currentHead().headIndex, f.revertClock) +
                oracleSwitchSettlement(activePending)
            val estimated = estimateResponsesInputTokens(
                ModelHistoryProjection().project(projectedWindow),
                source.instructions,
                emptyList(),
            )
            val budget = (estimated + delta).coerceAtLeast(0L)
            budgetBox.budget = budget
            lastBudgetCheck = Triple(action.budget, estimated, budget)
        } else budgetBox.budget = null
        if (currentLeaseId == null) {
            assertFailsWith<IllegalStateException> { host.switchLlm(request, provider.switchCodec, settlementPreparer) }
            lastOutcome = "switch_rejected:${SwitchLlmRejection.InvalidState.name}"
            return
        }
        val codec = if (request.providerConfig is AgentProviderConfig.Acp) acpCodec else provider.switchCodec
        val result = host.switchLlm(request, codec, settlementPreparer)
        lastOutcome = when (result) {
            is SwitchLlmResult.Applied -> {
                if (result.commitIndex == f.mainTrackIndex) {
                    assertFalse(result.compacted, "No-op switchLlm must never compact")
                    "switch_noop:reuse=${result.continuationReused}"
                } else if (result.compacted) {
                    assertFalse(result.continuationReused, "Compacted switchLlm fallback must not reuse continuation")
                    "switch_applied:${result.commitIndex}:reuse=false:compacted=true"
                } else {
                    "switch_applied:${result.commitIndex}:reuse=${result.continuationReused}"
                }
            }
            is SwitchLlmResult.Rejected -> "switch_rejected:${result.reason.name}${result.replayFailure?.let { ":${it.name}" }.orEmpty()}"
        }
    }

    private suspend fun applyEnqueueControl(action: XaAction.EnqueueControl) {
        val head = storage.currentHead()
        val control = when (action.idMode) {
            EnqueueIdMode.New -> buildControl("cmd-${++cmdSeq}", action.kind, head.revertClock)
            EnqueueIdMode.SameIdSamePayload -> lastEnqueuedControl ?: buildControl("cmd-${++cmdSeq}", action.kind, head.revertClock)
            EnqueueIdMode.SameIdDifferentPayload -> lastEnqueuedControl?.let { prior ->
                buildControl(prior.commandId, if (prior is TurnControl.Steer) ControlKind.Compact else ControlKind.Steer, head.revertClock)
            } ?: buildControl("cmd-${++cmdSeq}", action.kind, head.revertClock)
        }
        val admission = turnStore.enqueueControl(OracleAgentId, control)
        if (admission == ControlAdmission.Accepted && lastEnqueuedControl?.commandId != control.commandId) lastEnqueuedControl = control
        lastOutcome = "enqueue:$admission:${control.commandId}"
    }

    private suspend fun applySafePointStep() {
        val leaseId = currentLeaseId ?: run {
            assertFailsWith<TurnInvalidException> { turnStore.peekHeadEntry(OracleAgentId, TurnLeaseId("nonexistent"), ControlSelection.Head) }
            lastOutcome = "safepoint_no_lease"
            return
        }
        val stateNow = turnStore.getTurnState(OracleAgentId)
        if (stateNow is TurnState.Active && stateNow.phase is TurnPhase.Cancelling) {
            assertFailsWith<TurnCancellingException> { turnStore.peekHeadEntry(OracleAgentId, leaseId, ControlSelection.Head) }
            assertFailsWith<TurnCancellingException> { turnStore.peekHeadEntry(OracleAgentId, leaseId, ControlSelection.ResumeBehindSteers) }
            lastOutcome = "safepoint_cancelling_preempt"
            return
        }
        val f = storage.currentMainTrackFrontier()
        val phase = storage.getStateAt(f.revertClock, f.mainTrackIndex)
        val head = turnStore.listControlsWithVersion(OracleAgentId).commands.firstOrNull()
        val selection = if (phase is AgentState.ToolPending && (head is TurnControl.Steer || head is TurnControl.AwaitTimeout)) {
            ControlSelection.ResumeBehindSteers
        } else ControlSelection.Head
        val peek = turnStore.peekHeadEntry(OracleAgentId, leaseId, selection) ?: run { lastOutcome = "safepoint_none"; return }
        val entry = peek.entry as QueuedControlEntry.Valid
        val claim = ControlClaim(entry.control, peek.version, peek.selection, entry.rawToken, entry.index, entry.sealedScope)
        assertTrue(turnStore.dequeueHead(OracleAgentId, leaseId, claim), "Uncontended safe-point dequeue must succeed for $claim")
        lastOutcome = "safepoint_dequeued:${claim.control.commandId}:${claim.control::class.simpleName}"
    }

    fun close() = turnStore.close()

    companion object {
        suspend fun create(mutant: MutantKind = MutantKind.None): XaSut {
            val baseStorage = InMemoryKodexAgentStorage.empty(OracleAgentId)
            baseStorage.commitInitial(RevertClock(1L), listOf(OracleInitialSettings, LlmRequestMeta.Initialization(0L)), OracleTimestamp)
            val storage: MutableKodexAgentStorage = when (mutant) {
                MutantKind.BrokenTurnClockFence -> object : MutableKodexAgentStorage by baseStorage {
                    override suspend fun commitIfAt(
                        revertClock: RevertClock,
                        turnClock: TurnClock,
                        mainTrackIndex: MainTrackCommitIndex?,
                        commits: List<AgentCommit>,
                        timestamp: Instant,
                        replayThrough: Int?,
                        expectedLeaseId: String?,
                        pendingDrafts: List<PendingToolDraft>?,
                        sourceEventIds: Map<Int, String>,
                    ): Int {
                        val actual = baseStorage.currentMainTrackFrontier()
                        val effective = if (revertClock == actual.revertClock && mainTrackIndex == actual.mainTrackIndex) actual.turnClock else turnClock
                        return baseStorage.commitIfAt(
                            revertClock, effective, mainTrackIndex, commits, timestamp, replayThrough, expectedLeaseId, pendingDrafts, sourceEventIds,
                        )
                    }
                }
                MutantKind.ATrackAdvancesMainTrack -> object : MutableKodexAgentStorage by baseStorage {
                    override suspend fun currentMainTrackFrontier() = baseStorage.currentMainTrackFrontier().copy(mainTrackIndex = baseStorage.currentHead().headIndex)
                }
                else -> baseStorage
            }
            val baseTurnStore = InMemoryTurnStore(leaseTtlMs = 60_000L, claimTtlMs = 60_000L, nowMs = { OracleTimestamp.toEpochMilliseconds() })
            try {
                val turnStore: TurnStore = if (mutant == MutantKind.WrongSafePointQueueJump) WrongQueueJumpTurnStoreMutant(baseTurnStore) else baseTurnStore
                val host = TestProviderHost(storage, OracleClock)
                val budgetBox = MutableBudgetBox()
                val provider = testResponsesProvider(
                    client = OfflineModelClient, toolSpecs = emptyList(),
                    providerResolver = { id ->
                        when (id) {
                            "provider-a", "provider-a-alias" -> ProviderExecutionTarget(id, ProviderTarget("https://upstream-a.invalid/v1", "token-a"), ResponsesCompactionMode.Disabled)
                            "provider-b" -> ProviderExecutionTarget(id, ProviderTarget("https://upstream-b.invalid/v1", "token-b"), ResponsesCompactionMode.Disabled)
                            else -> null
                        }
                    },
                    contextBudgetTokens = { _, _ -> budgetBox.budget }, clock = OracleClock,
                )
                val settlementPreparer = SwitchPendingSettlementPreparer { _, pending -> oracleSwitchSettlement(pending) }
                return XaSut(
                    storage, turnStore, provider, host, budgetBox, mutant, settlementPreparer,
                )
            } catch (error: Throwable) {
                try { baseTurnStore.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
        }
    }
}

internal class MutableBudgetBox(var budget: Long? = null)

private class WrongQueueJumpTurnStoreMutant(private val delegate: TurnStore) : TurnStore by delegate {
    private val removedIds = mutableSetOf<String>()
    private var extraVersion = 0L

    override suspend fun listControlsWithVersion(agentId: AgentId) = delegate.listControlsWithVersion(agentId).let {
        ControlsSnapshot(it.version + extraVersion, it.commands.filterNot { cmd -> cmd.commandId in removedIds })
    }

    override suspend fun peekHeadEntry(
        agentId: AgentId, leaseId: TurnLeaseId, selection: ControlSelection, allowCancellingForFailTurn: Boolean,
    ): PeekedControlEntry? {
        val peek = delegate.peekHeadEntry(agentId, leaseId, selection, allowCancellingForFailTurn)
        if (peek != null || selection != ControlSelection.ResumeBehindSteers) return peek
        val snap = listControlsWithVersion(agentId)
        val index = snap.commands.indices.drop(1).firstOrNull {
            snap.commands[it] is TurnControl.Resume || snap.commands[it] is TurnControl.ClearPending
        } ?: return null
        return PeekedControlEntry(QueuedControlEntry.Valid("", index, snap.commands[index]), snap.version, selection)
    }

    override suspend fun dequeueHead(agentId: AgentId, leaseId: TurnLeaseId, claim: ControlClaim): Boolean {
        if (claim.selection == ControlSelection.ResumeBehindSteers) {
            val snap = listControlsWithVersion(agentId)
            if (snap.version == claim.version && snap.commands.any { it.commandId == claim.control.commandId }) {
                removedIds += claim.control.commandId
                extraVersion++
                return true
            }
        }
        return delegate.dequeueHead(agentId, leaseId, claim)
    }
}
