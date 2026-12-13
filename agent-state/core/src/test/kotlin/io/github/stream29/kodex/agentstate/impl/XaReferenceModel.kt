package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.canonicalIdentity
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.serialization.json.JsonObject
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

internal val OracleAgentId = AgentId(42)
internal val OracleTimestamp = Instant.fromEpochSeconds(1_700_000_000L)
internal val OracleClock = object : Clock {
    override fun now(): Instant = OracleTimestamp
}

internal val ProviderAConfig = AgentProviderConfig.Responses(
    providerId = "provider-a",
    model = OpenAiModelId("model-a"),
    reasoningEffort = ReasoningEffort.Medium,
)
internal val ProviderAAltModelConfig = ProviderAConfig.copy(model = OpenAiModelId("model-a-2"))
internal val ProviderAAliasConfig = ProviderAConfig.copy(providerId = "provider-a-alias")
internal val ProviderBConfig = AgentProviderConfig.Responses(
    providerId = "provider-b",
    model = OpenAiModelId("model-b"),
    reasoningEffort = ReasoningEffort.Medium,
)
internal val AcpConfig1 = AgentProviderConfig.Acp("acp-1")
internal val AcpConfig2 = AgentProviderConfig.Acp("acp-2")
internal val CwdA = AgentCwd("env-a", "/repo/a")
internal val CwdB = AgentCwd("env-b", "/repo/b")

internal val OracleInitialSettings = KodexAgentSettings(
    cwd = CwdA,
    name = "oracle-agent",
    instructions = "Follow the math model.",
    runner = AgentRunnerSettings.Responses(ProviderAConfig),
    threadId = "oracle-thread",
    turnId = "initial-turn",
    windowNumber = 0L,
    firstWindowId = "win-0",
    previousWindowId = null,
    windowId = "win-0",
)

internal enum class TrackKind { HState, HMeta, P, A, O }

internal fun classifyTrack(commit: AgentCommit): TrackKind = when (commit.commitType.track) {
    AgentCommitTrack.State -> TrackKind.HState
    AgentCommitTrack.Meta -> TrackKind.HMeta
    AgentCommitTrack.Pending -> TrackKind.P
    AgentCommitTrack.AskUser -> TrackKind.A
    AgentCommitTrack.Observation -> TrackKind.O
}

internal enum class ObservationKind { Retry, Error, Usage, MessageCommit }

internal sealed interface MainTrackBatchKind {
    data class UserText(val tag: Int) : MainTrackBatchKind
    data class AssistantCommentary(val tag: Int) : MainTrackBatchKind
    data class AssistantFinal(val tag: Int) : MainTrackBatchKind
    data class TurnAborted(val tag: Int) : MainTrackBatchKind
    data class SubagentCreated(val tag: Int) : MainTrackBatchKind
    data class PlanUpdate(val tag: Int) : MainTrackBatchKind
    data class UserWithContinuation(val tag: Int) : MainTrackBatchKind
    data class MultiRowUserAndObservation(val tag: Int) : MainTrackBatchKind
    data class PendingTwoTools(val tag1: Int, val tag2: Int) : MainTrackBatchKind
    data class PendingMixed(val toolTag: Int, val awaitTag: Int) : MainTrackBatchKind
    data class PendingAwaitOnly(val awaitTag: Int) : MainTrackBatchKind
    data class CompactionNative(val tag: Int) : MainTrackBatchKind
    data class CompactionSummary(val tag: Int) : MainTrackBatchKind
    data class LegacyDirtyErrorWithPending(val toolTag: Int, val errorTag: Int) : MainTrackBatchKind
    data object ReinitializeSettings : MainTrackBatchKind
}

internal enum class SwitchTargetKind {
    ResponsesSameBindingReasoning,
    ResponsesAltModel,
    ResponsesSameUpstreamAlias,
    ResponsesOtherUpstream,
    ResponsesProviderA,
    ResponsesDifferentCwd,
    Acp1,
    Acp2,
    StaleEpochAcp,
}

internal enum class BudgetBoundary(val deltaFromEstimated: Long?) {
    Unlimited(null),
    UnderByOne(1L), // budget = estimated + 1 => estimated = B - 1 (must succeed)
    Exact(0L), // budget = estimated => estimated = B (must succeed)
    OverByOne(-1L), // budget = estimated - 1 => estimated = B + 1 (must reject)
}

internal enum class ControlKind { Steer, AwaitTimeout, Resume, Compact, ClearPending }
internal enum class EnqueueIdMode { New, SameIdSamePayload, SameIdDifferentPayload }
internal enum class RevertTarget { Empty, InitialSettings, Middle, HeadNoOp }

internal sealed interface XaAction {
    data object BeginTurn : XaAction
    data class CommitMainTrack(val kind: MainTrackBatchKind) : XaAction
    data class CommitObservationOnly(val kind: ObservationKind) : XaAction
    data object AttemptStaleTurnClockWrite : XaAction
    data class CreateAskUser(val deliveryMode: AskUserDeliveryMode) : XaAction
    data class AnswerAskUser(val slot: Int, val expectWaitForAnswer: Boolean) : XaAction
    data class CancelAskUser(val slot: Int, val reason: AskUserCancellationReason) : XaAction
    data class CancelPendingAskUsers(val reason: AskUserCancellationReason) : XaAction
    data class CompleteToolCall(val pickFromBack: Boolean) : XaAction
    data class AddPendingOverCurrent(val tag: Int, val orphan: Boolean = false) : XaAction
    data class SingleTransactionFailActiveTurn(val tag: Int) : XaAction
    data class ClearPending(val includeAwaits: Boolean) : XaAction
    data class SwitchLlm(val target: SwitchTargetKind, val budget: BudgetBoundary) : XaAction
    data class RevertTo(val target: RevertTarget) : XaAction
    data class EnqueueControl(val kind: ControlKind, val idMode: EnqueueIdMode) : XaAction
    data object SignalCancel : XaAction
    data object SafePointStep : XaAction
}

internal fun generateXaTrace(random: Random): List<XaAction> {
    val length = random.nextInt(18, 30)
    var tag = 1
    return buildList(length) {
        // Start with an active turn so stateful operations exercise real transitions early.
        add(XaAction.BeginTurn)
        repeat(length - 1) {
            val roll = random.nextInt(100)
            val action = when {
                roll < 8 -> XaAction.BeginTurn
                roll < 28 -> XaAction.CommitMainTrack(
                    when (random.nextInt(13)) {
                        0 -> MainTrackBatchKind.UserText(tag++)
                        1 -> MainTrackBatchKind.AssistantCommentary(tag++)
                        2 -> MainTrackBatchKind.AssistantFinal(tag++)
                        3 -> MainTrackBatchKind.TurnAborted(tag++)
                        4 -> MainTrackBatchKind.SubagentCreated(tag++)
                        5 -> MainTrackBatchKind.PlanUpdate(tag++)
                        6 -> MainTrackBatchKind.UserWithContinuation(tag++)
                        7 -> MainTrackBatchKind.MultiRowUserAndObservation(tag++)
                        8 -> MainTrackBatchKind.PendingTwoTools(tag++, tag++)
                        9 -> MainTrackBatchKind.PendingMixed(tag++, tag++)
                        10 -> MainTrackBatchKind.PendingAwaitOnly(tag++)
                        11 -> MainTrackBatchKind.CompactionNative(tag++)
                        else -> MainTrackBatchKind.CompactionSummary(tag++)
                    },
                )
                roll < 35 -> XaAction.CommitObservationOnly(ObservationKind.entries.random(random))
                roll < 40 -> XaAction.AttemptStaleTurnClockWrite
                roll < 50 -> XaAction.CreateAskUser(
                    if (random.nextBoolean()) AskUserDeliveryMode.SynchronousCli else AskUserDeliveryMode.SteerTurn,
                )
                roll < 55 -> XaAction.AnswerAskUser(random.nextInt(0, 4), random.nextBoolean())
                roll < 59 -> XaAction.CancelAskUser(random.nextInt(0, 4), AskUserCancellationReason.entries.random(random))
                roll < 62 -> XaAction.CancelPendingAskUsers(AskUserCancellationReason.entries.random(random))
                roll < 64 -> XaAction.CompleteToolCall(random.nextBoolean())
                roll < 70 -> XaAction.ClearPending(random.nextBoolean())
                roll < 82 -> XaAction.SwitchLlm(
                    target = SwitchTargetKind.entries.random(random),
                    budget = BudgetBoundary.entries.random(random),
                )
                roll < 86 -> XaAction.RevertTo(RevertTarget.entries.random(random))
                roll < 93 -> XaAction.EnqueueControl(
                    kind = ControlKind.entries.random(random),
                    idMode = when (random.nextInt(5)) {
                        0 -> EnqueueIdMode.SameIdSamePayload
                        1 -> EnqueueIdMode.SameIdDifferentPayload
                        else -> EnqueueIdMode.New
                    },
                )
                roll < 96 -> XaAction.SignalCancel
                else -> XaAction.SafePointStep
            }
            add(action)
        }
    }
}

internal data class XaRow(val index: Int, val ordinal: Int, val commit: AgentCommit, val track: TrackKind)

internal data class XaGroup(val index: Int, val rows: List<XaRow>) {
    val isMainTrack: Boolean get() = rows.any {
        it.track != TrackKind.A && it.commit !is StableMessageCommit && it.commit !is StableSubagentCreatedEvent
    }
}

internal data class XaObservation(
    val head: TimelineHead,
    val frontier: MainTrackFrontier,
    val phaseAtMain: AgentState,
    val phaseAtHead: AgentState,
    val activeWindowSize: Int,
    val activeSettings: KodexAgentSettings?,
    val activeContinuation: ContinuationCursor?,
    val askUsers: List<AskUserEntry>,
    val cancelledByAction: List<AskUserEntry>,
    val controls: ControlsSnapshot,
    val turnState: TurnState,
    val lastOutcome: String,
)

/**
 * Pure reference state machine for X_a = (H_state, H_meta, P, A, O, revertClock, turnClock,
 * headIndex, mainTrackIndex, controls, turnState).
 *
 * Computes all projections independently from persisted track lists without calling production
 * state-machine transitions or storage query helpers.
 */
internal class XaOracleModel {
    val groups = mutableListOf<XaGroup>()
    var revertClock: Long = 1L
    var turnClock: Long = 0L
    var headIndex: Int = -1
    var mainTrackIndex: Int = -1

    // Explicit five-track views derived from groups.
    val hState: List<XaRow> get() = groups.flatMap { it.rows }.filter { it.track == TrackKind.HState }
    val hMeta: List<XaRow> get() = groups.flatMap { it.rows }.filter { it.track == TrackKind.HMeta }
    val pTrack: List<XaRow> get() = groups.flatMap { it.rows }.filter { it.track == TrackKind.P }
    val aTrack: List<XaRow> get() = groups.flatMap { it.rows }.filter { it.track == TrackKind.A }
    val oTrack: List<XaRow> get() = groups.flatMap { it.rows }.filter { it.track == TrackKind.O }

    // Control queue & TurnState model.
    private var leaseSeq = 0
    private var cmdSeq = 0
    var turnState: TurnState = TurnState.NotActive
    val controls = mutableListOf<TurnControl>()
    var controlVersion: Long = 0L
    private val dedupFingerprints = mutableMapOf<String, String>()
    private var lastEnqueuedControl: TurnControl? = null

    // Per-step verification metadata.
    var lastAction: XaAction? = null
    var previousHeadIndex: Int = -1
    var previousMainTrackIndex: Int = -1
    var previousWindow: List<AgentCommit> = emptyList()
    var previousCheckpointCount: Int = 0
    var previousHeadBeforeStep: TimelineHead = TimelineHead(RevertClock(1L), -1)
    var previousFrontierBeforeStep: MainTrackFrontier = MainTrackFrontier(RevertClock(1L), TurnClock(0L), -1)
    var lastSwitchRejected: Boolean = false
    var lastOutcome: String = "init"
    var steerTurnWakeupCount: Int = 0
    var cancelledByAction: List<AskUserEntry> = emptyList()
        private set

    init {
        appendGroup(listOf(OracleInitialSettings, LlmRequestMeta.Initialization(0L)))
    }

    fun observe(): XaObservation = XaObservation(
        head = TimelineHead(RevertClock(revertClock), headIndex),
        frontier = MainTrackFrontier(RevertClock(revertClock), TurnClock(turnClock), mainTrackIndex),
        phaseAtMain = projectStateAt(mainTrackIndex),
        phaseAtHead = projectStateAt(headIndex),
        activeWindowSize = activeWindowAt(headIndex).size,
        activeSettings = settingsAt(mainTrackIndex),
        activeContinuation = activeContinuationAt(mainTrackIndex),
        askUsers = currentAskUsers(),
        cancelledByAction = cancelledByAction,
        controls = ControlsSnapshot(controlVersion, controls.toList()),
        turnState = turnState,
        lastOutcome = lastOutcome,
    )

    fun apply(action: XaAction) {
        lastAction = action
        previousHeadIndex = headIndex
        previousMainTrackIndex = mainTrackIndex
        previousHeadBeforeStep = TimelineHead(RevertClock(revertClock), headIndex)
        previousFrontierBeforeStep = MainTrackFrontier(RevertClock(revertClock), TurnClock(turnClock), mainTrackIndex)
        previousWindow = activeWindowAt(headIndex)
        previousCheckpointCount = hState.count { it.commit is StableContextCompaction || it.commit is StableSummaryCompaction }
        lastSwitchRejected = false
        cancelledByAction = emptyList()

        when (action) {
            XaAction.BeginTurn -> {
                turnClock += 1L
                val leaseId = TurnLeaseId("lease-${++leaseSeq}")
                turnState = TurnState.Active(leaseId, TurnClock(turnClock), TurnPhase.Running)
                lastOutcome = "begin_turn:$turnClock"
            }

            is XaAction.CommitMainTrack -> {
                val batch = buildMainTrackBatch(action.kind, revertClock, settingsAt(mainTrackIndex))
                appendGroup(batch)
                lastOutcome = "commit_main:$headIndex"
            }

            is XaAction.CommitObservationOnly -> {
                val commit = buildObservationCommit(action.kind)
                appendGroup(listOf(commit))
                lastOutcome = "commit_obs:$headIndex"
            }

            XaAction.AttemptStaleTurnClockWrite -> {
                lastOutcome = if (turnClock > 0L) "stale_turn_fenced" else "stale_turn_noop"
            }

            is XaAction.CreateAskUser -> {
                val existing = currentAskUsers()
                val nextId = (existing.maxOfOrNull { it.askId.value } ?: 0) + 1
                val created = AskUserEntry(
                    askId = AskId(nextId),
                    questions = oracleAskQuestions(nextId),
                    createdAt = OracleTimestamp,
                    deliveryMode = action.deliveryMode,
                )
                appendGroup(listOf(AskUserSnapshot(existing + created)))
                lastOutcome = "ask_created:${created.askId.value}"
            }

            is XaAction.AnswerAskUser -> {
                val existing = currentAskUsers()
                val targetId = AskId(action.slot + 1)
                val pos = existing.indexOfFirst { it.askId == targetId }
                if (pos < 0) {
                    lastOutcome = "ask_answer_not_found:${targetId.value}"
                } else if (!existing[pos].isPending) {
                    lastOutcome = if (existing[pos].cancelled != null) {
                        "ask_answer_already_cancelled:${targetId.value}"
                    } else {
                        "ask_answer_already_answered:${targetId.value}"
                    }
                } else {
                    val answered = existing[pos].copy(answer = AskUserAnswer(oracleAskResponse(targetId.value), OracleTimestamp))
                    val updated = existing.toMutableList().apply { set(pos, answered) }
                    appendGroup(listOf(AskUserSnapshot(updated)))
                    if (answered.deliveryMode == AskUserDeliveryMode.SteerTurn) {
                        steerTurnWakeupCount++
                    }
                    lastOutcome = "ask_answered:${targetId.value}:${answered.deliveryMode}"
                }
            }

            is XaAction.CancelAskUser -> {
                val targetId = AskId(action.slot + 1)
                cancelAsks(action.reason) { it.askId == targetId }
                lastOutcome = "ask_cancel:${targetId.value}:${cancelledByAction.isNotEmpty()}"
            }

            is XaAction.CancelPendingAskUsers -> {
                cancelAsks(action.reason) { true }
                lastOutcome = "ask_cancel_pending:${cancelledByAction.size}"
            }

            is XaAction.CompleteToolCall -> {
                if (turnState !is TurnState.Active) {
                    lastOutcome = "complete_tool_no_owner"
                    return
                }
                val pending = (projectStateAt(headIndex) as? AgentState.ToolPending)?.events.orEmpty()
                val candidates = pending.filterIsInstance<PendingReadMedia>()
                val chosen = if (action.pickFromBack) candidates.lastOrNull() else candidates.firstOrNull()
                if (chosen == null) {
                    lastOutcome = "complete_tool_unmatched"
                } else {
                    val remaining = pending.toMutableList().apply { removeAt(indexOf(chosen)) }
                    val completed = oracleCompletedTool(chosen)
                    appendGroup(listOf(UnstableSnapshot(remaining), completed))
                    lastOutcome = "complete_tool:${chosen.callId}"
                }
            }

            is XaAction.AddPendingOverCurrent -> {
                val record: PendingRecord = if (action.orphan) {
                    oraclePendingServerToolSearch(action.tag)
                } else {
                    oraclePendingReadMedia(action.tag)
                }
                appendGroup(listOf(UnstableSnapshot(currentPendingRecords() + record)))
                lastOutcome = "add_pending:$headIndex:${action.orphan}"
            }

            is XaAction.SingleTransactionFailActiveTurn -> {
                val pending = currentPendingRecords()
                val commits = buildList {
                    if (pending.isNotEmpty()) {
                        add(UnstableSnapshot(emptyList()))
                        addAll(pending.mapNotNull { it.toFailedCommitOrNull(INTERRUPTED_MESSAGE) })
                    }
                    add(StableError("fail-active-turn-${action.tag}"))
                }
                appendGroup(commits)
                lastOutcome = "fail_active_turn:$headIndex:cleared=${pending.size}"
            }

            is XaAction.ClearPending -> {
                if (turnState !is TurnState.Active) {
                    lastOutcome = "clear_pending_no_owner"
                    return
                }
                var cleared = 0
                val snapshotAtStart = currentPendingRecords()
                for (record in snapshotAtStart) {
                    if (!action.includeAwaits && record is PendingAwaitRecord) continue
                    val current = currentPendingRecords()
                    val pos = current.indexOf(record)
                    if (pos >= 0) {
                        val remaining = current.toMutableList().apply { removeAt(pos) }
                        val failed = record.toFailedCommitOrNull(INTERRUPTED_MESSAGE)
                        appendGroup(listOfNotNull(UnstableSnapshot(remaining), failed))
                        cleared++
                    }
                }
                lastOutcome = "clear_pending:$cleared:${action.includeAwaits}"
            }

            is XaAction.SwitchLlm -> applySwitchLlm(action)

            is XaAction.RevertTo -> {
                val targetIndex = resolveRevertIndex(action.target, headIndex)
                val oldClock = revertClock
                groups.removeAll { it.index > targetIndex }
                revertClock += 1L
                headIndex = groups.lastOrNull()?.index ?: -1
                mainTrackIndex = groups.lastOrNull { it.isMainTrack }?.index ?: -1
                val existingAsks = currentAskUsers()
                val syncCancelled = existingAsks.filter {
                    it.isPending && it.deliveryMode == AskUserDeliveryMode.SynchronousCli
                }.associate { entry ->
                    entry.askId to entry.copy(
                        cancelled = AskUserCancellation(AskUserCancellationReason.WaiterDisconnected, OracleTimestamp),
                    )
                }
                if (syncCancelled.isNotEmpty()) {
                    appendGroup(listOf(AskUserSnapshot(existingAsks.map { syncCancelled[it.askId] ?: it })))
                }
                val removed = controls.filter { it.targetEpoch?.value?.let { e -> e <= oldClock } == true }
                if (removed.isNotEmpty()) {
                    controls.removeAll(removed)
                    controlVersion++
                }
                lastOutcome = "revert_to:$targetIndex:clock=$revertClock:pruned=${removed.size}"
            }

            is XaAction.EnqueueControl -> applyEnqueueControl(action)

            XaAction.SignalCancel -> {
                val active = turnState as? TurnState.Active
                val result = when {
                    active == null -> StopResult.NoActiveLease
                    active.phase == TurnPhase.Cancelling -> StopResult.AlreadyRequested
                    else -> {
                        turnState = active.copy(phase = TurnPhase.Cancelling)
                        StopResult.Requested
                    }
                }
                lastOutcome = "signal_cancel:$result"
            }

            XaAction.SafePointStep -> applySafePointStep()
        }
    }

    private fun cancelAsks(reason: AskUserCancellationReason, matches: (AskUserEntry) -> Boolean) {
        val existing = currentAskUsers()
        val cancelled = existing.filter { it.isPending && matches(it) }.associate { entry ->
            entry.askId to entry.copy(cancelled = AskUserCancellation(reason, OracleTimestamp))
        }
        if (cancelled.isEmpty()) return
        appendGroup(listOf(AskUserSnapshot(existing.map { cancelled[it.askId] ?: it })))
        cancelledByAction = cancelled.values.toList()
    }

    private fun applySwitchLlm(action: XaAction.SwitchLlm) {
        if (turnState !is TurnState.Active) {
            lastSwitchRejected = true
            lastOutcome = "switch_rejected:InvalidState"
            return
        }
        val request = buildSwitchRequest(action.target, RevertClock(revertClock))
        val expectedEpoch = request.expectedRevertClock
        if (expectedEpoch != null && expectedEpoch.value != revertClock) {
            lastSwitchRejected = true
            lastOutcome = "switch_rejected:StaleEpoch"
            return
        }
        when (projectStateAt(mainTrackIndex)) {
            is AgentState.ToolPending, is AgentState.AwaitPending -> {
                lastSwitchRejected = true
                lastOutcome = "switch_rejected:PendingTools"
                return
            }
            else -> Unit
        }
        val source = settingsAt(mainTrackIndex)
        if (source == null) {
            lastSwitchRejected = true
            lastOutcome = "switch_rejected:InvalidState"
            return
        }
        val targetSettings = computeSwitchedSettings(source, request)
        val activeCursor = activeContinuationAt(mainTrackIndex)
        val reuse = activeCursor != null && canReuseContinuation(source, activeCursor, request)
        if (targetSettings == source && (reuse || activeCursor == null)) {
            lastOutcome = "switch_noop:reuse=$reuse"
            return
        }
        val targetProviderConfig = request.providerConfig
        if (!reuse && targetProviderConfig is AgentProviderConfig.Responses) {
            val window = activeWindowAt(headIndex)
            val nativeCheckpoints = window.filterIsInstance<StableContextCompaction>()
            if (nativeCheckpoints.isNotEmpty()) {
                val originProviderId = latestCheckpointProviderId(mainTrackIndex)
                val targetProviderId = targetProviderConfig.providerId
                val readable = nativeCheckpoints.none { it.encryptedContent.isBlank() } &&
                    sameUpstream(originProviderId, targetProviderId)
                if (!readable) {
                    lastSwitchRejected = true
                    lastOutcome = "switch_rejected:MigrationFailed:UnreadableNativeCheckpoint"
                    return
                }
            }
            if (action.budget == BudgetBoundary.OverByOne) {
                lastSwitchRejected = true
                lastOutcome = "switch_rejected:MigrationFailed:ContextBudgetExceeded"
                return
            }
        }
        val commits = if (!reuse && activeCursor != null) {
            listOf(targetSettings, StableContinuationInvalid("switch_llm"))
        } else {
            listOf(targetSettings)
        }
        appendGroup(commits)
        lastOutcome = "switch_applied:$headIndex:reuse=$reuse"
    }

    private fun applyEnqueueControl(action: XaAction.EnqueueControl) {
        val control = when (action.idMode) {
            EnqueueIdMode.New -> buildControl("cmd-${++cmdSeq}", action.kind, RevertClock(revertClock))
            EnqueueIdMode.SameIdSamePayload -> lastEnqueuedControl ?: buildControl("cmd-${++cmdSeq}", action.kind, RevertClock(revertClock))
            EnqueueIdMode.SameIdDifferentPayload -> {
                val prior = lastEnqueuedControl
                if (prior == null) {
                    buildControl("cmd-${++cmdSeq}", action.kind, RevertClock(revertClock))
                } else {
                    val alternateKind = when (prior) {
                        is TurnControl.Steer -> ControlKind.Compact
                        else -> ControlKind.Steer
                    }
                    buildControl(prior.commandId, alternateKind, RevertClock(revertClock))
                }
            }
        }
        val fp = control.canonicalIdentity()
        val existingFp = dedupFingerprints[control.commandId]
        val admission = when {
            existingFp == null -> {
                dedupFingerprints[control.commandId] = fp
                controls.add(control)
                controlVersion++
                lastEnqueuedControl = control
                ControlAdmission.Accepted
            }
            existingFp == fp -> ControlAdmission.AlreadyAccepted
            else -> ControlAdmission.PayloadConflict
        }
        lastOutcome = "enqueue:$admission:${control.commandId}"
    }

    private fun applySafePointStep() {
        val active = turnState as? TurnState.Active
        if (active == null) {
            lastOutcome = "safepoint_no_lease"
            return
        }
        if (active.phase == TurnPhase.Cancelling) {
            lastOutcome = "safepoint_cancelling_preempt"
            return
        }
        val phase = projectStateAt(mainTrackIndex)
        val head = controls.firstOrNull()
        val selectedIndex = when {
            head == null -> -1
            phase !is AgentState.ToolPending || (head !is TurnControl.Steer && head !is TurnControl.AwaitTimeout) -> 0
            else -> {
                val firstNonPrefix = controls.indexOfFirst { it !is TurnControl.Steer && it !is TurnControl.AwaitTimeout }
                when (controls.getOrNull(firstNonPrefix)) {
                    is TurnControl.Resume, is TurnControl.ClearPending -> firstNonPrefix
                    else -> -1
                }
            }
        }
        if (selectedIndex < 0) {
            lastOutcome = "safepoint_none"
        } else {
            val removed = controls.removeAt(selectedIndex)
            controlVersion++
            lastOutcome = "safepoint_dequeued:${removed.commandId}:${removed::class.simpleName}"
        }
    }

    private fun appendGroup(commits: List<AgentCommit>) {
        val nextIndex = headIndex + 1
        val rows = commits.mapIndexed { ord, commit -> XaRow(nextIndex, ord, commit, classifyTrack(commit)) }
        val group = XaGroup(nextIndex, rows)
        groups.add(group)
        headIndex = nextIndex
        if (group.isMainTrack) mainTrackIndex = nextIndex
    }

    fun projectStateAt(commitIndex: Int): AgentState {
        require(commitIndex >= -1)
        val latestPendingRow = pTrack.lastOrNull { it.index <= commitIndex }
        val latestPending = (latestPendingRow?.commit as? UnstableSnapshot)?.events.orEmpty()
        val latestStateRow = hState.lastOrNull { it.index <= commitIndex && it.commit !is StableSubagentCreatedEvent }
        val latestState = latestStateRow?.commit
        if (latestPending.isNotEmpty() &&
            (latestState !is StableError || checkNotNull(latestPendingRow).index > checkNotNull(latestStateRow).index)
        ) {
            val awaits = latestPending.filterIsInstance<PendingAwaitRecord>()
            return if (awaits.size == latestPending.size) AgentState.AwaitPending(awaits) else AgentState.ToolPending(latestPending)
        }
        if (latestState is StableError) return AgentState.Error
        return projectNonPendingState(latestState)
    }

    fun projectErrorPredecessorAt(commitIndex: Int): AgentState {
        require(commitIndex >= -1)
        val latestNonError = hState.lastOrNull {
            it.index <= commitIndex &&
                it.commit !is StableSubagentCreatedEvent &&
                it.commit !is StableError
        }?.commit
        return projectNonPendingState(latestNonError)
    }

    private fun projectNonPendingState(latestState: AgentCommit?): AgentState {
        if (latestState == null) return AgentState.Empty
        return when (latestState) {
            is StableUserMessage,
            is StableAgentMessage,
            is StableAskUserEvent,
            is StableScheduleEvent,
            is StableTerminalExitedEvent,
            is StableSubagentCompletedEvent,
            -> AgentState.UserMessage

            is StableAssistantMessage -> if (latestState.phase == MessagePhase.Commentary) {
                AgentState.AssistantCommentary
            } else {
                AgentState.AssistantFinal
            }

            is StableTurnAborted -> AgentState.AssistantFinal
            is StableContextCompaction, is StableSummaryCompaction -> AgentState.Compacted
            is StablePlanUpdate,
            is StableAcpPlanUpdate,
            is StableSpawnTerminal,
            is StableAwait,
            is StablePatch,
            is StableReadMedia,
            is StableFallbackJsonTool,
            is StableAcpToolCall,
            is StableInvalidToolCall,
            is StableServerToolSearch,
            is StableWebSearchCall,
            is StableImageGenerationCall,
            -> AgentState.ToolCompleted

            else -> AgentState.AssistantCommentary
        }
    }

    fun activeWindowAt(throughIndex: Int): List<AgentCommit> {
        if (throughIndex < 0) return emptyList()
        val checkpoint = hState.lastOrNull {
            it.index <= throughIndex && (it.commit is StableContextCompaction || it.commit is StableSummaryCompaction)
        }
        return hState.filter { row ->
            row.index <= throughIndex && (
                checkpoint == null || row.index > checkpoint.index ||
                    (row.index == checkpoint.index && row.ordinal >= checkpoint.ordinal)
                )
        }.map { it.commit }
    }

    fun settingsAt(throughIndex: Int): KodexAgentSettings? {
        if (throughIndex < 0) return null
        return hMeta.lastOrNull { it.index <= throughIndex && it.commit is KodexAgentSettings }?.commit as? KodexAgentSettings
    }

    fun activeContinuationAt(throughIndex: Int): ContinuationCursor? {
        if (throughIndex < 0) return null
        val contextStart = hState.lastOrNull {
            it.index <= throughIndex && (it.commit is StableContextCompaction || it.commit is StableSummaryCompaction)
        }?.index ?: 0
        val latest = hMeta.lastOrNull {
            it.index in contextStart..throughIndex &&
                (it.commit is StableContinuation || it.commit is StableContinuationInvalid)
        } ?: return null
        val continuation = latest.commit as? StableContinuation ?: return null
        if (continuation.revertClock != revertClock) return null
        val invalidated = hState.any {
            it.index in (latest.index + 1)..throughIndex && it.commit.commitType in AgentCommitType.ContinuationInvalidatingTypes
        }
        return if (invalidated) null else continuation.cursor
    }

    fun currentAskUsers(): List<AskUserEntry> =
        (aTrack.lastOrNull()?.commit as? AskUserSnapshot)?.entries.orEmpty()

    private fun currentPendingRecords(): List<PendingRecord> =
        (pTrack.lastOrNull()?.commit as? UnstableSnapshot)?.events.orEmpty()

    private fun latestCheckpointProviderId(throughIndex: Int): String? {
        val cpIndex = hState.lastOrNull {
            it.index <= throughIndex && (it.commit is StableContextCompaction || it.commit is StableSummaryCompaction)
        }?.index ?: return null
        val cpSettings = settingsAt(cpIndex) ?: return null
        return (cpSettings.runner as? AgentRunnerSettings.Responses)?.providerConfig?.providerId
    }

    private fun canReuseContinuation(
        source: KodexAgentSettings,
        cursor: ContinuationCursor,
        request: SwitchLlmRequest,
    ): Boolean = when (val targetConfig = request.providerConfig) {
        is AgentProviderConfig.Responses -> cursor is ContinuationCursor.Responses &&
            matchesResponses(cursor, source.runner.providerConfig, source.cwd) &&
            matchesResponses(cursor, targetConfig, request.cwd)
        is AgentProviderConfig.Acp -> cursor is ContinuationCursor.Acp &&
            cursor.clientConfigId == targetConfig.clientConfigId &&
            cursor.cwd == request.cwd
    }

    private fun matchesResponses(
        cursor: ContinuationCursor.Responses,
        config: AgentProviderConfig,
        cwd: AgentCwd,
    ): Boolean = config is AgentProviderConfig.Responses &&
        cursor.providerId == config.providerId &&
        cursor.model == config.model &&
        cursor.cwd == cwd

    private fun computeSwitchedSettings(source: KodexAgentSettings, request: SwitchLlmRequest): KodexAgentSettings {
        val nextRunner = when (val target = request.providerConfig) {
            is AgentProviderConfig.Acp -> AgentRunnerSettings.Acp(target)
            is AgentProviderConfig.Responses -> {
                val existing = source.runner as? AgentRunnerSettings.Responses
                val defaults = existing ?: AgentRunnerSettings.Responses(target)
                val sameBinding = existing?.takeIf { source.cwd == request.cwd && it.providerConfig.providerId == target.providerId }
                defaults.copy(
                    providerConfig = target,
                    installationId = sameBinding?.installationId,
                    sessionId = sameBinding?.sessionId,
                )
            }
        }
        return source.copy(cwd = request.cwd, runner = nextRunner)
    }

    private fun sameUpstream(originProviderId: String?, targetProviderId: String): Boolean {
        if (originProviderId == targetProviderId) return true
        val upstreamA = setOf("provider-a", "provider-a-alias")
        return originProviderId in upstreamA && targetProviderId in upstreamA
    }
}

// ============================================================================
// Deterministic fixture builders for actions
// ============================================================================

internal const val INTERRUPTED_MESSAGE = "tool execution interrupted before completion"

internal fun buildObservationCommit(kind: ObservationKind): AgentCommit = when (kind) {
    ObservationKind.Retry -> StableRetry(1, "transient")
    ObservationKind.Error -> StableError("observed-error")
    ObservationKind.Usage -> LlmRequestMeta.Usage(128L)
    ObservationKind.MessageCommit -> StableMessageCommit("progress note")
}

internal fun buildMainTrackBatch(
    kind: MainTrackBatchKind,
    revertClock: Long,
    settings: KodexAgentSettings?,
): List<AgentCommit> = when (kind) {
    is MainTrackBatchKind.UserText -> listOf(StableUserMessage(listOf(ContentItem.InputText("user-${kind.tag}"))))
    is MainTrackBatchKind.AssistantCommentary -> listOf(
        StableAssistantMessage(listOf(ContentItem.OutputText("commentary-${kind.tag}")), phase = MessagePhase.Commentary),
    )
    is MainTrackBatchKind.AssistantFinal -> listOf(
        StableAssistantMessage(listOf(ContentItem.OutputText("final-${kind.tag}")), phase = MessagePhase.FinalAnswer),
    )
    is MainTrackBatchKind.TurnAborted -> listOf(StableTurnAborted(TurnAbortReason.Cancelled, "aborted-${kind.tag}"))
    is MainTrackBatchKind.SubagentCreated -> listOf(
        StableSubagentCreatedEvent(
            childAgentId = AgentId(100 + kind.tag),
            childName = "child-${kind.tag}",
            prompt = "work-${kind.tag}",
        ),
    )
    is MainTrackBatchKind.PlanUpdate -> listOf(
        StablePlanUpdate(
            callId = "plan-${kind.tag}",
            arguments = UpdatePlanArgs(
                explanation = "step-${kind.tag}",
                plan = listOf(PlanItemArg("task-${kind.tag}", StepStatus.InProgress)),
            ),
        ),
    )
    is MainTrackBatchKind.UserWithContinuation -> {
        val cursor = when (val runner = settings?.runner) {
            is AgentRunnerSettings.Responses -> ContinuationCursor.Responses(
                providerId = runner.providerConfig.providerId,
                model = runner.providerConfig.model,
                cwd = settings.cwd,
                turnState = "ts-${kind.tag}",
                previousResponseId = "resp-${kind.tag}",
            )
            is AgentRunnerSettings.Acp -> ContinuationCursor.Acp(
                clientConfigId = runner.providerConfig.clientConfigId,
                cwd = settings.cwd,
                externalSessionId = "acp-session-${kind.tag}",
            )
            null -> ContinuationCursor.Responses(
                providerId = ProviderAConfig.providerId,
                model = ProviderAConfig.model,
                cwd = CwdA,
                turnState = "ts-${kind.tag}",
                previousResponseId = "resp-${kind.tag}",
            )
        }
        listOf(
            StableUserMessage(listOf(ContentItem.InputText("user-cont-${kind.tag}"))),
            StableContinuation(cursor, revertClock),
            LlmRequestMeta.Usage(64L),
        )
    }
    is MainTrackBatchKind.MultiRowUserAndObservation -> listOf(
        StableUserMessage(listOf(ContentItem.InputText("multi-${kind.tag}"))),
        StableRetry(1, "multi-retry-${kind.tag}"),
        LlmRequestMeta.Usage(96L),
    )
    is MainTrackBatchKind.PendingTwoTools -> listOf(
        UnstableSnapshot(listOf(oraclePendingReadMedia(kind.tag1), oraclePendingReadMedia(kind.tag2))),
    )
    is MainTrackBatchKind.PendingMixed -> listOf(
        UnstableSnapshot(listOf(oraclePendingReadMedia(kind.toolTag), oraclePendingAwait(kind.awaitTag), oracleSpawnAwait(kind.awaitTag))),
    )
    is MainTrackBatchKind.PendingAwaitOnly -> listOf(
        UnstableSnapshot(listOf(oraclePendingAwait(kind.awaitTag), oracleSpawnAwait(kind.awaitTag))),
    )
    is MainTrackBatchKind.CompactionNative -> listOf(
        StableContextCompaction(
            encryptedContent = "opaque-native-${kind.tag}",
            retainedItems = listOf(StableUserMessage(listOf(ContentItem.InputText("retained-${kind.tag}")))),
        ),
        StableContinuationInvalid("compaction"),
    )
    is MainTrackBatchKind.CompactionSummary -> listOf(
        StableSummaryCompaction(
            summary = "summary-${kind.tag}",
            retainedItems = listOf(StableUserMessage(listOf(ContentItem.InputText("retained-${kind.tag}")))),
        ),
        StableContinuationInvalid("compaction_summary"),
    )
    is MainTrackBatchKind.LegacyDirtyErrorWithPending -> listOf(
        UnstableSnapshot(listOf(oraclePendingReadMedia(kind.toolTag))),
        StableError("dirty-error-${kind.errorTag}"),
    )
    MainTrackBatchKind.ReinitializeSettings -> listOf(OracleInitialSettings, LlmRequestMeta.Initialization(0L))
}

internal fun buildSwitchRequest(kind: SwitchTargetKind, currentClock: RevertClock): SwitchLlmRequest = when (kind) {
    SwitchTargetKind.ResponsesSameBindingReasoning -> SwitchLlmRequest(
        cwd = CwdA,
        providerConfig = ProviderAConfig.copy(reasoningEffort = ReasoningEffort.High, serviceTier = ServiceTier.Fast),
        expectedRevertClock = currentClock,
    )
    SwitchTargetKind.ResponsesAltModel -> SwitchLlmRequest(
        cwd = CwdA,
        providerConfig = ProviderAAltModelConfig,
        expectedRevertClock = currentClock,
    )
    SwitchTargetKind.ResponsesSameUpstreamAlias -> SwitchLlmRequest(
        cwd = CwdA,
        providerConfig = ProviderAAliasConfig,
        expectedRevertClock = currentClock,
    )
    SwitchTargetKind.ResponsesOtherUpstream -> SwitchLlmRequest(
        cwd = CwdA,
        providerConfig = ProviderBConfig,
        expectedRevertClock = currentClock,
    )
    SwitchTargetKind.ResponsesProviderA -> SwitchLlmRequest(
        cwd = CwdA,
        providerConfig = ProviderAConfig,
        expectedRevertClock = currentClock,
    )
    SwitchTargetKind.ResponsesDifferentCwd -> SwitchLlmRequest(
        cwd = CwdB,
        providerConfig = ProviderAConfig,
        expectedRevertClock = currentClock,
    )
    SwitchTargetKind.Acp1 -> SwitchLlmRequest(
        cwd = CwdA,
        providerConfig = AcpConfig1,
        expectedRevertClock = currentClock,
    )
    SwitchTargetKind.Acp2 -> SwitchLlmRequest(
        cwd = CwdB,
        providerConfig = AcpConfig2,
        expectedRevertClock = currentClock,
    )
    SwitchTargetKind.StaleEpochAcp -> SwitchLlmRequest(
        cwd = CwdA,
        providerConfig = AcpConfig1,
        expectedRevertClock = RevertClock(currentClock.value + 1L),
    )
}

internal fun buildControl(commandId: String, kind: ControlKind, epoch: RevertClock): TurnControl = when (kind) {
    ControlKind.Steer -> TurnControl.Steer(
        commandId = commandId,
        targetEpoch = epoch,
        events = listOf(StableUserMessage(listOf(ContentItem.InputText("steer-$commandId")))),
    )
    ControlKind.AwaitTimeout -> TurnControl.AwaitTimeout(commandId, epoch, callId = "await-$commandId")
    ControlKind.Resume -> TurnControl.Resume(commandId = commandId, targetEpoch = epoch)
    ControlKind.Compact -> TurnControl.Compact(commandId = commandId, targetEpoch = epoch)
    ControlKind.ClearPending -> TurnControl.ClearPending(commandId = commandId, targetEpoch = epoch, includeAwaits = false)
}

internal fun resolveRevertIndex(target: RevertTarget, headIndex: Int): Int = when (target) {
    RevertTarget.Empty -> -1
    RevertTarget.InitialSettings -> if (headIndex >= 0) 0 else -1
    RevertTarget.Middle -> if (headIndex >= 2) headIndex / 2 else headIndex.coerceAtLeast(-1)
    RevertTarget.HeadNoOp -> headIndex.coerceAtLeast(-1)
}

internal fun oraclePendingReadMedia(tag: Int) = PendingReadMedia(
    callId = "media-$tag",
    itemId = ResponseItemId("item-media-$tag"),
    arguments = ReadMediaToolArguments(path = "img-$tag.png"),
)

internal fun oraclePendingServerToolSearch(tag: Int) = PendingServerToolSearch(
    call = ResponseItem.ServerToolSearchCall(
        id = ResponseItemId("item-search-$tag"),
        arguments = JsonObject(emptyMap()),
    ),
)

internal fun oracleCompletedTool(pending: PendingReadMedia) = StableReadMedia(
    callId = pending.callId,
    itemId = pending.itemId,
    arguments = pending.arguments,
    result = StableReadMediaResult.Success(
        ReadMediaToolOutput(imageUrl = "data:image/png;base64,ok-${pending.callId}", detail = MediaDetail.High),
    ),
)

internal fun oraclePendingAwait(tag: Int) = PendingAwait(
    callId = "await-$tag",
    itemId = ResponseItemId("item-await-$tag"),
    arguments = AwaitEventArguments(message = "wait-$tag", timeoutSeconds = 10),
    timeoutAt = Instant.fromEpochSeconds(OracleTimestamp.epochSeconds + 10),
)

internal fun oracleSpawnAwait(tag: Int) = PendingSpawnTerminalAwait(
    callId = "spawn-$tag",
    arguments = SpawnTerminalArguments(cmd = "pwd", name = "spawn-$tag", timeout = 5),
    terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
    startedAt = OracleTimestamp,
    timeoutAt = Instant.fromEpochSeconds(OracleTimestamp.epochSeconds + 5),
)

internal fun oracleAskQuestions(id: Int) = RequestUserInputArgs(
    listOf(RequestUserInputQuestion(id = "q-$id", header = "Q$id", question = "Proceed with $id?")),
)

internal fun oracleAskResponse(id: Int) = RequestUserInputResponse(
    mapOf("q-$id" to RequestUserInputAnswer(answers = listOf("yes-$id"))),
)
