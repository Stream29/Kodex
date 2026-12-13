package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlClaim
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

internal enum class MutantKind {
    None,
    BrokenTurnClockFence,
    ATrackAdvancesMainTrack,
    WrongSafePointQueueJump,
}

internal class XaSut(
    val storage: MutableKodexAgentStorage,
    val turnStore: TurnStore,
    private val unownedState: KodexAgentState,
    private val ownedState: KodexAgentState,
    val provider: ResponsesLlmProvider,
    private val host: OracleProviderHost,
    private val client: OpenAiClient,
    private val budgetBox: MutableBudgetBox,
) {
    private val state: KodexAgentState get() = if (currentLeaseId != null) ownedState else unownedState
    private var leaseSeq = 0
    private var cmdSeq = 0
    private var currentLeaseId: TurnLeaseId? = null
    private var lastEnqueuedControl: TurnControl? = null
    private var cancelledByAction: List<AskUserEntry> = emptyList()
    var lastOutcome: String = "init"
    var steerTurnWakeupCount: Int = 0
    var lastBudgetCheck: Triple<BudgetBoundary, Long, Long>? = null

    suspend fun observe(): XaObservation {
        val head = storage.currentHead()
        val frontier = storage.currentMainTrackFrontier()
        val mainIndex = frontier.mainTrackIndex
        return XaObservation(
            head = head,
            frontier = frontier,
            phaseAtMain = storage.getStateAt(head.revertClock, mainIndex),
            phaseAtHead = storage.getStateAt(head.revertClock, head.headIndex),
            activeWindowSize = if (head.headIndex >= 0) storage.activeMessageWindowAt(head.headIndex, head.revertClock).size else 0,
            activeSettings = if (mainIndex >= 0) storage.getSettingsAtOrNull(mainIndex) else null,
            activeContinuation = if (mainIndex >= 0) storage.latestActiveContinuation(head.revertClock.value, mainIndex)?.cursor else null,
            askUsers = if (head.headIndex >= 0) {
                storage.getAskUsersAt(head.headIndex).map { entry ->
                    val cancelled = entry.cancelled
                    if (cancelled != null &&
                        cancelled.reason == AskUserCancellationReason.WaiterDisconnected &&
                        cancelled.cancelledAt != OracleTimestamp
                    ) {
                        entry.copy(cancelled = cancelled.copy(cancelledAt = OracleTimestamp))
                    } else {
                        entry
                    }
                }
            } else {
                emptyList()
            },
            cancelledByAction = cancelledByAction,
            controls = turnStore.listControlsWithVersion(OracleAgentId),
            turnState = turnStore.getTurnState(OracleAgentId),
            lastOutcome = lastOutcome,
        )
    }

    suspend fun apply(action: XaAction) {
        lastBudgetCheck = null
        cancelledByAction = emptyList()
        when (action) {
            XaAction.BeginTurn -> {
                currentLeaseId?.let { turnStore.releaseAndWake(OracleAgentId, it) }
                val leaseId = TurnLeaseId("lease-${++leaseSeq}")
                turnStore.startTurn(OracleAgentId, leaseId)
                val (_, frontier) = storage.beginTurn()
                val bound = turnStore.transitionTurnState(
                    OracleAgentId,
                    TurnState.Active(leaseId, null, TurnPhase.Running),
                    TurnState.Active(leaseId, frontier.turnClock, TurnPhase.Running),
                )
                assertTrue(bound, "Binding durable turnClock to fresh lease must succeed")
                currentLeaseId = leaseId
                host.bind(frontier)
                lastOutcome = "begin_turn:${frontier.turnClock.value}"
            }

            is XaAction.CommitMainTrack -> {
                val frontier = storage.currentMainTrackFrontier()
                val settings = if (frontier.mainTrackIndex >= 0) storage.getSettingsAtOrNull(frontier.mainTrackIndex) else null
                val batch = buildMainTrackBatch(action.kind, frontier.revertClock.value, settings)
                val committedIndex = storage.commitIfAt(
                    frontier.revertClock,
                    frontier.turnClock,
                    frontier.mainTrackIndex,
                    batch,
                    OracleTimestamp,
                )
                lastOutcome = "commit_main:$committedIndex"
            }

            is XaAction.CommitObservationOnly -> {
                val frontier = storage.currentMainTrackFrontier()
                val committedIndex = storage.commitIfAt(
                    frontier.revertClock,
                    frontier.turnClock,
                    frontier.mainTrackIndex,
                    listOf(buildObservationCommit(action.kind)),
                    OracleTimestamp,
                )
                lastOutcome = "commit_obs:$committedIndex"
            }

            XaAction.AttemptStaleTurnClockWrite -> {
                val frontier = storage.currentMainTrackFrontier()
                if (frontier.turnClock.value > 0L) {
                    val staleClock = TurnClock(frontier.turnClock.value - 1L)
                    assertFailsWith<MainTrackFrontierMismatchException>(
                        "Stale turn_clock ${staleClock.value} must be fenced even when MainTrackCommitIndex=${frontier.mainTrackIndex} is unchanged",
                    ) {
                        storage.commitIfAt(
                            frontier.revertClock,
                            staleClock,
                            frontier.mainTrackIndex,
                            listOf(StableError("must-be-fenced")),
                            OracleTimestamp,
                        )
                    }
                    lastOutcome = "stale_turn_fenced"
                } else {
                    lastOutcome = "stale_turn_noop"
                }
            }

            is XaAction.CreateAskUser -> {
                val existingCount = if (storage.currentHead().headIndex >= 0) {
                    storage.getAskUsersAt(storage.currentHead().headIndex).size
                } else {
                    0
                }
                val created = state.createAskUser(oracleAskQuestions(existingCount + 1), action.deliveryMode)
                lastOutcome = "ask_created:${created.askId.value}"
            }

            is XaAction.AnswerAskUser -> {
                val targetId = AskId(action.slot + 1)
                val result = runCatching { state.answerAskUser(targetId, oracleAskResponse(targetId.value)) }
                lastOutcome = result.fold(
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
                    assertFailsWith<IllegalStateException> {
                        state.completeToolCall(oracleCompletedTool(oraclePendingReadMedia(999)))
                    }
                    lastOutcome = "complete_tool_no_owner"
                    return
                }
                val head = storage.currentHead()
                val pending = (storage.getStateAt(head.revertClock, head.headIndex) as? AgentState.ToolPending)?.events.orEmpty()
                val candidates = pending.filterIsInstance<PendingReadMedia>()
                val chosen = if (action.pickFromBack) candidates.lastOrNull() else candidates.firstOrNull()
                if (chosen == null) {
                    assertFailsWith<IllegalArgumentException> {
                        state.completeToolCall(oracleCompletedTool(oraclePendingReadMedia(999)))
                    }
                    lastOutcome = "complete_tool_unmatched"
                } else {
                    state.completeToolCall(oracleCompletedTool(chosen))
                    lastOutcome = "complete_tool:${chosen.callId}"
                }
            }

            is XaAction.AddPendingOverCurrent -> {
                val frontier = storage.currentMainTrackFrontier()
                val record: PendingRecord = if (action.orphan) {
                    oraclePendingServerToolSearch(action.tag)
                } else {
                    oraclePendingReadMedia(action.tag)
                }
                val committedIndex = storage.addPendingIfAt(
                    frontier.revertClock,
                    frontier.turnClock,
                    record,
                    OracleTimestamp,
                )
                lastOutcome = "add_pending:$committedIndex:${action.orphan}"
            }

            is XaAction.SingleTransactionFailActiveTurn -> {
                val frontier = storage.currentMainTrackFrontier()
                val pending = if (frontier.mainTrackIndex >= 0) {
                    storage.getUnstableAtOrNull(frontier.mainTrackIndex).orEmpty()
                } else {
                    emptyList()
                }
                val commits = buildList {
                    if (pending.isNotEmpty()) {
                        add(UnstableSnapshot(emptyList()))
                        addAll(pending.mapNotNull { it.toFailedCommitOrNull(INTERRUPTED_MESSAGE) })
                    }
                    add(StableError("fail-active-turn-${action.tag}"))
                }
                val committedIndex = storage.commitIfAt(
                    frontier.revertClock,
                    frontier.turnClock,
                    frontier.mainTrackIndex,
                    commits,
                    OracleTimestamp,
                )
                lastOutcome = "fail_active_turn:$committedIndex:cleared=${pending.size}"
            }

            is XaAction.ClearPending -> {
                if (currentLeaseId == null) {
                    assertFailsWith<IllegalStateException> { state.clearPending(action.includeAwaits) }
                    lastOutcome = "clear_pending_no_owner"
                    return
                }
                var callbacks = 0
                state.clearPending(action.includeAwaits) { callbacks++ }
                lastOutcome = "clear_pending:$callbacks:${action.includeAwaits}"
            }

            is XaAction.SwitchLlm -> applySwitchLlm(action)

            is XaAction.RevertTo -> {
                val head = storage.currentHead()
                val frontier = storage.currentMainTrackFrontier()
                val targetIndex = resolveRevertIndex(action.target, head.headIndex)
                val newHead = storage.revertTo(frontier.revertClock, frontier.turnClock, targetIndex)
                // Immediately verify the old revertClock is fenced on both reads and writes.
                assertFailsWith<RevertClockMismatchException> {
                    storage.getStateAt(frontier.revertClock, -1)
                }
                assertFailsWith<RevertClockMismatchException> {
                    storage.commitIfAt(frontier.revertClock, frontier.turnClock, null, listOf(StableError("old-epoch")))
                }
                val pruned = turnStore.pruneControls(OracleAgentId, frontier.revertClock)
                host.rebindRevertClock(newHead.revertClock)
                lastOutcome = "revert_to:$targetIndex:clock=${newHead.revertClock.value}:pruned=${pruned.size}"
            }

            is XaAction.EnqueueControl -> applyEnqueueControl(action)

            XaAction.SignalCancel -> {
                val result = turnStore.signalCancel(OracleAgentId, currentLeaseId)
                lastOutcome = "signal_cancel:$result"
            }

            XaAction.SafePointStep -> applySafePointStep()
        }
    }

    private suspend fun applySwitchLlm(action: XaAction.SwitchLlm) {
        val frontier = storage.currentMainTrackFrontier()
        val request = buildSwitchRequest(action.target, frontier.revertClock)
        val delta = action.budget.deltaFromEstimated
        if (delta != null && request.providerConfig is AgentProviderConfig.Responses && frontier.mainTrackIndex >= 0) {
            val source = storage.getSettingsAtOrNull(frontier.mainTrackIndex)
            if (source != null) {
                val window = storage.activeMessageWindowAt(storage.currentHead().headIndex, frontier.revertClock)
                val estimated = estimateResponsesInputTokens(
                    ModelHistoryProjection().project(window),
                    source.instructions,
                    emptyList(),
                )
                val budget = (estimated + delta).coerceAtLeast(0L)
                budgetBox.budget = budget
                lastBudgetCheck = Triple(action.budget, estimated, budget)
            } else {
                budgetBox.budget = null
            }
        } else {
            budgetBox.budget = null
        }

        val codec = if (request.providerConfig is AgentProviderConfig.Acp) OracleAcpSwitchCodec else provider.switchCodec
        val result = state.switchLlm(request, codec)
        lastOutcome = when (result) {
            is SwitchLlmResult.Applied -> {
                assertFalse(result.compacted, "Explicit switchLlm must never implicitly compact")
                if (result.commitIndex == frontier.mainTrackIndex) {
                    "switch_noop:reuse=${result.continuationReused}"
                } else {
                    "switch_applied:${result.commitIndex}:reuse=${result.continuationReused}"
                }
            }
            is SwitchLlmResult.Rejected -> {
                val suffix = result.replayFailure?.let { ":${it.name}" }.orEmpty()
                "switch_rejected:${result.reason.name}$suffix"
            }
        }
    }

    private suspend fun applyEnqueueControl(action: XaAction.EnqueueControl) {
        val head = storage.currentHead()
        val control = when (action.idMode) {
            EnqueueIdMode.New -> buildControl("cmd-${++cmdSeq}", action.kind, head.revertClock)
            EnqueueIdMode.SameIdSamePayload -> lastEnqueuedControl ?: buildControl("cmd-${++cmdSeq}", action.kind, head.revertClock)
            EnqueueIdMode.SameIdDifferentPayload -> {
                val prior = lastEnqueuedControl
                if (prior == null) {
                    buildControl("cmd-${++cmdSeq}", action.kind, head.revertClock)
                } else {
                    val alternateKind = when (prior) {
                        is TurnControl.Steer -> ControlKind.Compact
                        else -> ControlKind.Steer
                    }
                    buildControl(prior.commandId, alternateKind, head.revertClock)
                }
            }
        }
        val admission = turnStore.enqueueControl(OracleAgentId, control)
        if (admission == ControlAdmission.Accepted && lastEnqueuedControl?.commandId != control.commandId) {
            lastEnqueuedControl = control
        }
        lastOutcome = "enqueue:$admission:${control.commandId}"
    }

    private suspend fun applySafePointStep() {
        val leaseId = currentLeaseId
        if (leaseId == null) {
            assertFailsWith<TurnInvalidException> {
                turnStore.claimHead(OracleAgentId, TurnLeaseId("nonexistent"), ControlSelection.Head)
            }
            lastOutcome = "safepoint_no_lease"
            return
        }
        val stateNow = turnStore.getTurnState(OracleAgentId)
        if (stateNow is TurnState.Active && stateNow.phase == TurnPhase.Cancelling) {
            assertFailsWith<TurnCancellingException> {
                turnStore.claimHead(OracleAgentId, leaseId, ControlSelection.Head)
            }
            assertFailsWith<TurnCancellingException> {
                turnStore.claimHead(OracleAgentId, leaseId, ControlSelection.ResumeBehindSteers)
            }
            lastOutcome = "safepoint_cancelling_preempt"
            return
        }
        val frontier = storage.currentMainTrackFrontier()
        val phase = storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)
        val head = turnStore.listControlsWithVersion(OracleAgentId).commands.firstOrNull()
        val selection = if (phase is AgentState.ToolPending && (head is TurnControl.Steer || head is TurnControl.AwaitTimeout)) {
            ControlSelection.ResumeBehindSteers
        } else {
            ControlSelection.Head
        }
        val claim = turnStore.claimHead(OracleAgentId, leaseId, selection)
        if (claim == null) {
            lastOutcome = "safepoint_none"
            return
        }
        val dequeued = turnStore.dequeueHead(OracleAgentId, leaseId, claim)
        assertTrue(dequeued, "Uncontended safe-point dequeue must succeed for $claim")
        lastOutcome = "safepoint_dequeued:${claim.control.commandId}:${claim.control::class.simpleName}"
    }

    fun close() {
        turnStore.close()
        client.close()
    }

    companion object {
        suspend fun create(mutant: MutantKind = MutantKind.None): XaSut {
            val baseStorage = InMemoryKodexAgentStorage.empty(OracleAgentId)
            baseStorage.commitInitial(
                RevertClock(1L),
                listOf(OracleInitialSettings, LlmRequestMeta.Initialization(0L)),
                OracleTimestamp,
            )
            val storage: MutableKodexAgentStorage = when (mutant) {
                MutantKind.BrokenTurnClockFence -> object : MutableKodexAgentStorage by baseStorage {
                    override suspend fun commitIfAt(
                        revertClock: RevertClock,
                        turnClock: TurnClock,
                        mainTrackIndex: MainTrackCommitIndex?,
                        commits: List<AgentCommit>,
                        timestamp: Instant,
                    ): Int {
                        val actual = baseStorage.currentMainTrackFrontier()
                        // Deliberate bug: ignore stale turnClock when revertClock & mainTrackIndex match!
                        val effectiveClock = if (revertClock == actual.revertClock && mainTrackIndex == actual.mainTrackIndex) {
                            actual.turnClock
                        } else {
                            turnClock
                        }
                        return baseStorage.commitIfAt(revertClock, effectiveClock, mainTrackIndex, commits, timestamp)
                    }
                }
                MutantKind.ATrackAdvancesMainTrack -> object : MutableKodexAgentStorage by baseStorage {
                    override suspend fun currentMainTrackFrontier(): MainTrackFrontier {
                        val actual = baseStorage.currentMainTrackFrontier()
                        val head = baseStorage.currentHead()
                        // Deliberate bug: report Head index as MainTrackCommitIndex even after A-track commits!
                        return actual.copy(mainTrackIndex = head.headIndex)
                    }
                }
                else -> baseStorage
            }
            val baseTurnStore = InMemoryTurnStore(leaseTtlMs = 60_000L, claimTtlMs = 60_000L)
            val turnStore: TurnStore = if (mutant == MutantKind.WrongSafePointQueueJump) {
                WrongQueueJumpTurnStoreMutant(baseTurnStore)
            } else {
                baseTurnStore
            }
            val host = OracleProviderHost(storage)
            val budgetBox = MutableBudgetBox()
            val client = mockOpenAiClient()
            val provider = ResponsesLlmProvider(
                client = client,
                toolSpecs = emptyList(),
                providerResolver = { id ->
                    when (id) {
                        "provider-a", "provider-a-alias" -> ProviderExecutionTarget(
                            id,
                            ProviderTarget("https://upstream-a.invalid/v1", "token-a"),
                            ResponsesCompactionMode.Disabled,
                        )
                        "provider-b" -> ProviderExecutionTarget(
                            id,
                            ProviderTarget("https://upstream-b.invalid/v1", "token-b"),
                            ResponsesCompactionMode.Disabled,
                        )
                        else -> null
                    }
                },
                contextBudgetTokens = { _, _ -> budgetBox.budget },
                clock = OracleClock,
            )
            val answerFn: suspend (AskId, RequestUserInputResponse) -> AskUserEntry = { id, response ->
                storage.answerAskUser(id, response, OracleTimestamp)
            }
            val unownedState = KodexAgentState(
                storage = storage,
                answerAskUser = answerFn,
                execution = null,
                clock = OracleClock,
            )
            val ownedState = KodexAgentState(
                storage = storage,
                answerAskUser = answerFn,
                execution = AgentStateExecution(provider, host),
                clock = OracleClock,
            )
            return XaSut(storage, turnStore, unownedState, ownedState, provider, host, client, budgetBox)
        }
    }
}

internal class MutableBudgetBox(var budget: Long? = null)

internal class OracleProviderHost(
    override val storage: MutableKodexAgentStorage,
) : ProviderHost {
    private var owner: MainTrackFrontier? = null

    fun bind(frontier: MainTrackFrontier) {
        owner = frontier
    }

    fun rebindRevertClock(newClock: RevertClock) {
        owner = owner?.copy(revertClock = newClock)
    }

    override suspend fun currentFrontier(): MainTrackFrontier = storage.currentMainTrackFrontier()

    override suspend fun requireActiveTurn() {
        val bound = checkNotNull(owner) { "No active turn bound" }
        val actual = currentFrontier()
        check(actual.revertClock == bound.revertClock && actual.turnClock == bound.turnClock) {
            "Turn ownership changed: expected=$bound, actual=$actual"
        }
    }

    override fun observePreemptingControl() = emptyFlow<Unit>()
    override suspend fun hasValidPreemptingControl() = false

    override suspend fun <T> withStreamingOutput(
        block: suspend ProviderStreamSink.() -> T,
    ): T {
        requireActiveTurn()
        return ProviderStreamSink {}.block()
    }

    override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>): Int {
        requireActiveTurn()
        return storage.commitIfAt(expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits, OracleTimestamp)
    }

    override suspend fun append(commits: List<AgentCommit>, patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?): Int {
        requireActiveTurn()
        val bound = checkNotNull(owner)
        return if (patchSettings == null) storage.commitIfAt(bound.revertClock, bound.turnClock, null, commits, OracleTimestamp)
        else storage.patchSettingsIfAt(bound.revertClock, bound.turnClock, commits, OracleTimestamp, patchSettings)
            ?: currentFrontier().mainTrackIndex
    }

    override suspend fun addPending(pending: PendingRecord): Int {
        requireActiveTurn()
        val bound = checkNotNull(owner)
        return storage.addPendingIfAt(bound.revertClock, bound.turnClock, pending, OracleTimestamp)
    }

    override suspend fun settlePending(
        pending: PendingRecord, completed: AgentCommit.CompletedTool?, trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Int {
        requireActiveTurn()
        val bound = checkNotNull(owner)
        return storage.settlePendingIfAt(bound.revertClock, bound.turnClock, pending, completed, OracleTimestamp, trailingCommits, patchSettings)
    }

    override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Int {
        requireActiveTurn()
        val bound = checkNotNull(owner)
        return storage.replacePendingIfAt(bound.revertClock, bound.turnClock, oldPending, newPending, OracleTimestamp)
    }

    override suspend fun createAskUser(questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode): AskUserEntry =
        storage.createAskUser(questions, OracleTimestamp, deliveryMode, owner?.revertClock)

    override suspend fun rollbackAcpContinuationIfPresent(
        externalSessionId: String,
        created: Boolean,
        expectedNextWatermark: Int,
        previousWatermark: Int?,
    ): Boolean {
        requireActiveTurn()
        return storage.rollbackAcpContinuationAt(
            checkNotNull(owner),
            externalSessionId,
            created,
            expectedNextWatermark,
            previousWatermark,
            OracleTimestamp,
        )
    }

    override suspend fun invalidateAcpContinuationIfCurrent(
        externalSessionId: String,
        reason: String,
    ): Boolean {
        requireActiveTurn()
        return storage.invalidateAcpContinuationAt(checkNotNull(owner), externalSessionId, reason, OracleTimestamp)
    }
}

internal object OracleAcpSwitchCodec : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ContinuationCursor,
        target: SwitchLlmRequest,
    ): Boolean = continuation is ContinuationCursor.Acp &&
        continuation.clientConfigId == (target.providerConfig as? AgentProviderConfig.Acp)?.clientConfigId &&
        continuation.cwd == target.cwd

    override suspend fun validateReplay(
        window: List<AgentCommit>,
        target: SwitchLlmRequest,
        targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
    ) = error("ACP switch must not run Responses replay validation")
}

/**
 * Mutant [TurnStore] that wrongly skips a blocking non-prefix command
 * (such as Compact) to reach a later Resume or ClearPending.
 */
private class WrongQueueJumpTurnStoreMutant(
    private val delegate: TurnStore,
) : TurnStore by delegate {
    private val removedIds = mutableSetOf<String>()
    private var extraVersion = 0L

    override suspend fun listControlsWithVersion(agentId: AgentId): ControlsSnapshot {
        val base = delegate.listControlsWithVersion(agentId)
        return ControlsSnapshot(base.version + extraVersion, base.commands.filterNot { it.commandId in removedIds })
    }

    override suspend fun claimHead(agentId: AgentId, leaseId: TurnLeaseId, selection: ControlSelection): ControlClaim? {
        val claim = delegate.claimHead(agentId, leaseId, selection)
        if (claim != null || selection != ControlSelection.ResumeBehindSteers) return claim
        val snap = listControlsWithVersion(agentId)
        val wrongRecovery = snap.commands.drop(1).firstOrNull { it is TurnControl.Resume || it is TurnControl.ClearPending }
        return wrongRecovery?.let { ControlClaim(it, snap.version, selection) }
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
