package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.*
import io.github.stream29.kodex.tool.requestuserinput.*
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlinx.serialization.json.JsonObject
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

internal val OracleAgentId = AgentId(42)
internal val OracleTimestamp = Instant.fromEpochSeconds(1_700_000_000L)
internal val OracleClock = object : Clock { override fun now(): Instant = OracleTimestamp }
internal val ProviderAConfig = AgentProviderConfig.Responses("provider-a", OpenAiModelId("model-a"), ReasoningEffort.Medium)
internal val ProviderAAltModelConfig = ProviderAConfig.copy(model = OpenAiModelId("model-a-2"))
internal val ProviderAAliasConfig = ProviderAConfig.copy(providerId = "provider-a-alias")
internal val ProviderBConfig = AgentProviderConfig.Responses("provider-b", OpenAiModelId("model-b"), ReasoningEffort.Medium)
internal val AcpConfig1 = AgentProviderConfig.Acp("acp-1")
internal val AcpConfig2 = AgentProviderConfig.Acp("acp-2")
internal val CwdA = AgentCwd("env-a", "/repo/a")
internal val CwdB = AgentCwd("env-b", "/repo/b")
internal val OracleInitialSettings = KodexAgentSettings(
    cwd = CwdA, name = "oracle-agent", instructions = "Follow the math model.",
    runner = AgentRunnerSettings.Responses(ProviderAConfig), threadId = "oracle-thread",
    turnId = "initial-turn", windowNumber = 0L, firstWindowId = "win-0", previousWindowId = null, windowId = "win-0",
)

internal enum class TrackKind { HState, HMeta, P, A, O }

/** Independent five-track classifier defined over concrete [AgentCommit] variants (never calls production `commitType.track`). */
internal fun classifyTrack(commit: AgentCommit): TrackKind = when (commit) {
    is StableUserMessage, is StableAskUserEvent, is StableScheduleEvent, is StableTerminalExitedEvent,
    is StableSubagentCreatedEvent, is StableSubagentCompletedEvent, is StableSubagentAskEvent, is StableAssistantMessage,
    is StableDeveloperMessage, is StableAgentMessage, is StablePlanUpdate, is StableAcpPlanUpdate,
    is StableContextCompaction, is StableSummaryCompaction, is StableTurnAborted, is StableReasoning,
    is StableSpawnTerminal, is StableAwait, is StablePatch, is StableReadMedia, is StableFallbackJsonTool,
    is StableAcpToolCall, is StableInvalidToolCall, is StableServerToolSearch, is StableWebSearchCall,
    is StableImageGenerationCall, is StableError, is StableAgentCompleted, is StableAgentReopened,
    -> TrackKind.HState
    is KodexAgentSettings, is StableContinuation, is StableContinuationInvalid, is StableSwitchHandoff -> TrackKind.HMeta
    is UnstableSnapshot -> TrackKind.P
    is AskUserSnapshot -> TrackKind.A
    is LlmRequestMeta.Usage, is LlmRequestMeta.Initialization, is LlmRequestMeta.Compaction,
    is LlmRequestMeta.Response, is StableRetry, is StableMessageCommit, is StableResponsesObservation, is StableGeminiModelSteps,
    -> TrackKind.O
}

internal fun isContinuationInvalidatingCommit(commit: AgentCommit): Boolean = when (commit) {
    is StableAssistantMessage, is StableTurnAborted, is StableReasoning, is StableAcpToolCall,
    is StableAcpPlanUpdate, is StableWebSearchCall, is StableImageGenerationCall,
    -> true
    else -> false
}

internal fun independentTrackVectors(): List<Pair<AgentCommit, TrackKind>> = listOf(
    StableUserMessage(listOf(ContentItem.InputText("u"))) to TrackKind.HState,
    StableAssistantMessage(listOf(ContentItem.OutputText("c")), phase = MessagePhase.Commentary) to TrackKind.HState,
    StableAssistantMessage(listOf(ContentItem.OutputText("f")), phase = MessagePhase.FinalAnswer) to TrackKind.HState,
    StableDeveloperMessage(listOf(ContentItem.InputText("d"))) to TrackKind.HState,
    StableSubagentCreatedEvent(AgentId(7), "child", "prompt") to TrackKind.HState,
    StablePlanUpdate("p1", arguments = UpdatePlanArgs(plan = emptyList())) to TrackKind.HState,
    StableContextCompaction(encryptedContent = "enc") to TrackKind.HState,
    StableSummaryCompaction(summary = "sum") to TrackKind.HState,
    StableTurnAborted(TurnAbortReason.Cancelled, "abort") to TrackKind.HState,
    StableError("err") to TrackKind.HState,
    oracleCompletedTool(oraclePendingReadMedia(1)) to TrackKind.HState,
    StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed")) to TrackKind.HState,
    StableImageGenerationCall(ResponseItem.ImageGenerationCall(id = ResponseItemId("img"), status = "completed", result = "b64")) to TrackKind.HState,
    OracleInitialSettings to TrackKind.HMeta,
    StableContinuation(ContinuationCursor.Responses("provider-a", OpenAiModelId("model-a"), CwdA, "ts", "resp"), 1L) to TrackKind.HMeta,
    StableContinuationInvalid("reason") to TrackKind.HMeta,
    UnstableSnapshot(listOf(oraclePendingReadMedia(1))) to TrackKind.P,
    AskUserSnapshot(emptyList()) to TrackKind.A,
    StableRetry(1, "transient") to TrackKind.O,
    StableMessageCommit("progress") to TrackKind.O,
    LlmRequestMeta.Initialization(0L) to TrackKind.O,
    LlmRequestMeta.Usage(64L) to TrackKind.O,
    LlmRequestMeta.Compaction(0L) to TrackKind.O,
    LlmRequestMeta.Response(100L, 1_000L, 10L) to TrackKind.O,
)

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
    ResponsesSameBindingReasoning, ResponsesAltModel, ResponsesSameUpstreamAlias, ResponsesOtherUpstream,
    ResponsesProviderA, ResponsesDifferentCwd, Acp1, Acp2, StaleEpochAcp,
}
internal enum class BudgetBoundary(val deltaFromEstimated: Long?) { Unlimited(null), UnderByOne(1L), Exact(0L), OverByOne(-1L) }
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
        add(XaAction.BeginTurn)
        repeat(length - 1) {
            val roll = random.nextInt(100)
            add(when {
                roll < 8 -> XaAction.BeginTurn
                roll < 28 -> XaAction.CommitMainTrack(when (random.nextInt(13)) {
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
                })
                roll < 35 -> XaAction.CommitObservationOnly(ObservationKind.entries.random(random))
                roll < 40 -> XaAction.AttemptStaleTurnClockWrite
                roll < 50 -> XaAction.CreateAskUser(if (random.nextBoolean()) AskUserDeliveryMode.SynchronousCli else AskUserDeliveryMode.SteerTurn)
                roll < 55 -> XaAction.AnswerAskUser(random.nextInt(0, 4), random.nextBoolean())
                roll < 59 -> XaAction.CancelAskUser(random.nextInt(0, 4), AskUserCancellationReason.entries.random(random))
                roll < 62 -> XaAction.CancelPendingAskUsers(AskUserCancellationReason.entries.random(random))
                roll < 64 -> XaAction.CompleteToolCall(random.nextBoolean())
                roll < 70 -> XaAction.ClearPending(random.nextBoolean())
                roll < 82 -> XaAction.SwitchLlm(SwitchTargetKind.entries.random(random), BudgetBoundary.entries.random(random))
                roll < 86 -> XaAction.RevertTo(RevertTarget.entries.random(random))
                roll < 93 -> XaAction.EnqueueControl(
                    ControlKind.entries.random(random),
                    when (random.nextInt(5)) { 0 -> EnqueueIdMode.SameIdSamePayload; 1 -> EnqueueIdMode.SameIdDifferentPayload; else -> EnqueueIdMode.New },
                )
                roll < 96 -> XaAction.SignalCancel
                else -> XaAction.SafePointStep
            })
        }
    }
}

internal enum class XaPhaseTag { Empty, UserMessage, AssistantCommentary, AssistantFinal, ToolPending, AwaitPending, ToolCompleted, Compacted, Error }

internal fun AgentState.toPhaseTag(): XaPhaseTag = when (this) {
    AgentState.Empty -> XaPhaseTag.Empty
    AgentState.UserMessage -> XaPhaseTag.UserMessage
    AgentState.AssistantCommentary -> XaPhaseTag.AssistantCommentary
    AgentState.Completed.Success -> XaPhaseTag.AssistantFinal
    is AgentState.ToolPending -> XaPhaseTag.ToolPending
    is AgentState.AwaitPending -> XaPhaseTag.AwaitPending
    AgentState.ToolCompleted -> XaPhaseTag.ToolCompleted
    AgentState.Resuming -> XaPhaseTag.Compacted
    is AgentState.Completed.Failure -> XaPhaseTag.Error
}

internal data class XaRow(val index: Int, val ordinal: Int, val commit: AgentCommit, val track: TrackKind)
internal data class XaGroup(val index: Int, val rows: List<XaRow>) {
    val isMainTrack: Boolean get() = rows.any { it.track != TrackKind.A && it.commit !is StableMessageCommit && it.commit !is StableSubagentCreatedEvent }
}

/** Coarse structural witness compared by `stateMachineSuite`; fine-grained fields are checked in numbered invariants. */
internal data class XaObservation(
    val head: TimelineHead, val frontier: MainTrackFrontier, val phaseTagAtMain: XaPhaseTag, val phaseTagAtHead: XaPhaseTag,
    val activeWindowSize: Int, val pendingCount: Int, val askCount: Int, val controlCount: Int, val turnPhase: TurnPhase?,
)

internal data class XaDetailedSnapshot(
    val head: TimelineHead, val frontier: MainTrackFrontier, val phaseAtMain: AgentState, val phaseAtHead: AgentState,
    val activeWindow: List<AgentCommit>, val pendingRecords: List<PendingRecord>, val activeSettings: KodexAgentSettings?,
    val activeContinuation: ContinuationCursor?, val askUsers: List<AskUserEntry>, val cancelledByAction: List<AskUserEntry>,
    val controls: ControlsSnapshot, val turnState: TurnState, val lastOutcome: String, val lastRejectionCategory: String?,
    val groupRowCounts: List<Pair<Int, Int>>, val allRows: List<IndexedAgentCommit>,
) {
    fun toCoarseObservation() = XaObservation(
        head, frontier, phaseAtMain.toPhaseTag(), phaseAtHead.toPhaseTag(),
        activeWindow.size, pendingRecords.size, askUsers.size, controls.commands.size, (turnState as? TurnState.Active)?.phase,
    )
}

internal fun rejectionCategoryOf(outcome: String): String? = when {
    outcome.startsWith("switch_rejected:") -> outcome
    outcome.startsWith("ask_answer_not_found:") -> "ask_answer_not_found"
    outcome.startsWith("ask_answer_already_answered:") -> "ask_answer_already_answered"
    outcome.startsWith("ask_answer_already_cancelled:") -> "ask_answer_already_cancelled"
    outcome == "complete_tool_no_owner" || outcome == "complete_tool_unmatched" || outcome == "clear_pending_no_owner" || outcome == "stale_turn_fenced" -> outcome
    outcome.startsWith("enqueue:PayloadConflict:") -> "enqueue:PayloadConflict"
    outcome == "safepoint_no_lease" || outcome == "safepoint_cancelling_preempt" -> outcome
    else -> null
}

/** Pure reference state machine for X_a = (H_state, H_meta, P, A, O, clocks, indices, controls, turnState). */
internal class XaOracleModel {
    val groups = mutableListOf<XaGroup>()
    var revertClock: Long = 1L
    var turnClock: Long = 0L
    var headIndex: Int = -1
    var mainTrackIndex: Int = -1
    val hState: List<XaRow> get() = groups.flatMap { it.rows }.filter { it.track == TrackKind.HState }
    val hMeta: List<XaRow> get() = groups.flatMap { it.rows }.filter { it.track == TrackKind.HMeta }
    val pTrack: List<XaRow> get() = groups.flatMap { it.rows }.filter { it.track == TrackKind.P }
    val aTrack: List<XaRow> get() = groups.flatMap { it.rows }.filter { it.track == TrackKind.A }

    private var leaseSeq = 0
    private var cmdSeq = 0
    var turnState: TurnState = TurnState.NotActive
    val controls = mutableListOf<TurnControl>()
    var controlVersion: Long = 0L
    private val dedupFingerprints = mutableMapOf<String, String>()
    private var lastEnqueuedControl: TurnControl? = null

    var lastAction: XaAction? = null
    var previousHeadIndex: Int = -1
    var previousMainTrackIndex: Int = -1
    var previousWindow: List<AgentCommit> = emptyList()
    var previousCheckpointCount: Int = 0
    var previousHeadBeforeStep: TimelineHead = TimelineHead(RevertClock(1L), -1)
    var previousFrontierBeforeStep: MainTrackFrontier = MainTrackFrontier(RevertClock(1L), TurnClock(0L), -1)
    var lastSwitchRejected: Boolean = false
    var lastSwitchDelta: List<AgentCommit> = emptyList()
    var lastOutcome: String = "init"
    var steerTurnWakeupCount: Int = 0
    var cancelledByAction: List<AskUserEntry> = emptyList()
        private set

    init { appendGroup(listOf(OracleInitialSettings, LlmRequestMeta.Initialization(0L))) }

    fun detailedSnapshot() = XaDetailedSnapshot(
        head = TimelineHead(RevertClock(revertClock), headIndex),
        frontier = MainTrackFrontier(RevertClock(revertClock), TurnClock(turnClock), mainTrackIndex),
        phaseAtMain = projectStateAt(mainTrackIndex), phaseAtHead = projectStateAt(headIndex),
        activeWindow = activeWindowAt(headIndex), pendingRecords = currentPendingRecords(),
        activeSettings = settingsAt(mainTrackIndex), activeContinuation = activeContinuationAt(mainTrackIndex),
        askUsers = currentAskUsers(), cancelledByAction = cancelledByAction,
        controls = ControlsSnapshot(controlVersion, controls.toList()), turnState = turnState,
        lastOutcome = lastOutcome, lastRejectionCategory = rejectionCategoryOf(lastOutcome),
        groupRowCounts = groups.map { it.index to it.rows.size }, allRows = emptyList(),
    )

    fun observe(): XaObservation = detailedSnapshot().toCoarseObservation()

    fun apply(action: XaAction) {
        lastAction = action
        previousHeadIndex = headIndex
        previousMainTrackIndex = mainTrackIndex
        previousHeadBeforeStep = TimelineHead(RevertClock(revertClock), headIndex)
        previousFrontierBeforeStep = MainTrackFrontier(RevertClock(revertClock), TurnClock(turnClock), mainTrackIndex)
        previousWindow = activeWindowAt(headIndex)
        previousCheckpointCount = hState.count { it.commit is StableContextCompaction || it.commit is StableSummaryCompaction }
        lastSwitchRejected = false
        lastSwitchDelta = emptyList()
        cancelledByAction = emptyList()

        when (action) {
            XaAction.BeginTurn -> {
                turnClock += 1L
                turnState = TurnState.Active(TurnLeaseId("lease-${++leaseSeq}"), TurnClock(turnClock), TurnPhase.Running)
                lastOutcome = "begin_turn:$turnClock"
            }
            is XaAction.CommitMainTrack -> { appendGroup(buildMainTrackBatch(action.kind, revertClock, settingsAt(mainTrackIndex))); lastOutcome = "commit_main:$headIndex" }
            is XaAction.CommitObservationOnly -> { appendGroup(listOf(buildObservationCommit(action.kind))); lastOutcome = "commit_obs:$headIndex" }
            XaAction.AttemptStaleTurnClockWrite -> lastOutcome = if (turnClock > 0L) "stale_turn_fenced" else "stale_turn_noop"
            is XaAction.CreateAskUser -> {
                val existing = currentAskUsers()
                val nextId = (existing.maxOfOrNull { it.askId.value } ?: 0) + 1
                val created = AskUserEntry(askId = AskId(nextId), questions = oracleAskQuestions(nextId), createdAt = OracleTimestamp, deliveryMode = action.deliveryMode)
                appendGroup(listOf(AskUserSnapshot(existing + created)))
                lastOutcome = "ask_created:${created.askId.value}"
            }
            is XaAction.AnswerAskUser -> {
                val existing = currentAskUsers()
                val targetId = AskId(action.slot + 1)
                val pos = existing.indexOfFirst { it.askId == targetId }
                lastOutcome = when {
                    pos < 0 -> "ask_answer_not_found:${targetId.value}"
                    !existing[pos].isPending -> if (existing[pos].cancelled != null) "ask_answer_already_cancelled:${targetId.value}" else "ask_answer_already_answered:${targetId.value}"
                    else -> {
                        val answered = existing[pos].copy(
                            answer = AskUserAnswer(oracleAskResponse(targetId.value), OracleTimestamp, resolvedEpoch = RevertClock(revertClock)),
                        )
                        appendGroup(listOf(AskUserSnapshot(existing.toMutableList().apply { set(pos, answered) })))
                        if (answered.deliveryMode == AskUserDeliveryMode.SteerTurn) steerTurnWakeupCount++
                        "ask_answered:${targetId.value}:${answered.deliveryMode}"
                    }
                }
            }
            is XaAction.CancelAskUser -> {
                val targetId = AskId(action.slot + 1)
                cancelAsks(action.reason) { it.askId == targetId }
                lastOutcome = "ask_cancel:${targetId.value}:${cancelledByAction.isNotEmpty()}"
            }
            is XaAction.CancelPendingAskUsers -> { cancelAsks(action.reason) { true }; lastOutcome = "ask_cancel_pending:${cancelledByAction.size}" }
            is XaAction.CompleteToolCall -> {
                if (turnState !is TurnState.Active) { lastOutcome = "complete_tool_no_owner"; return }
                val pending = (projectStateAt(headIndex) as? AgentState.ToolPending)?.events.orEmpty()
                val chosen = pending.filterIsInstance<PendingReadMedia>().let { if (action.pickFromBack) it.lastOrNull() else it.firstOrNull() }
                if (chosen == null) { lastOutcome = "complete_tool_unmatched" } else {
                    appendGroup(listOf(UnstableSnapshot(pending.toMutableList().apply { removeAt(indexOf(chosen)) }), oracleCompletedTool(chosen)))
                    lastOutcome = "complete_tool:${chosen.callId}"
                }
            }
            is XaAction.AddPendingOverCurrent -> {
                val record: PendingRecord = if (action.orphan) oraclePendingServerToolSearch(action.tag) else oraclePendingReadMedia(action.tag)
                appendGroup(listOf(UnstableSnapshot(currentPendingRecords() + record)))
                lastOutcome = "add_pending:$headIndex:${action.orphan}"
            }
            is XaAction.SingleTransactionFailActiveTurn -> {
                val pending = currentPendingRecords()
                appendGroup(buildList {
                    if (pending.isNotEmpty()) { add(UnstableSnapshot(emptyList())); addAll(pending.mapNotNull { it.toFailedCommitOrNull(INTERRUPTED_MESSAGE) }) }
                    add(StableError("fail-active-turn-${action.tag}"))
                })
                lastOutcome = "fail_active_turn:$headIndex:cleared=${pending.size}"
            }
            is XaAction.ClearPending -> {
                if (turnState !is TurnState.Active) { lastOutcome = "clear_pending_no_owner"; return }
                var cleared = 0
                for (record in currentPendingRecords()) {
                    if (!action.includeAwaits && record is PendingAwaitRecord) continue
                    val cur = currentPendingRecords()
                    val pos = cur.indexOf(record)
                    if (pos >= 0) {
                        appendGroup(listOfNotNull(UnstableSnapshot(cur.toMutableList().apply { removeAt(pos) }), record.toFailedCommitOrNull(INTERRUPTED_MESSAGE)))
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
                val syncCancelled = existingAsks.filter { it.isPending && it.deliveryMode == AskUserDeliveryMode.SynchronousCli }
                    .associate {
                        it.askId to it.copy(
                            cancelled = AskUserCancellation(
                                AskUserCancellationReason.WaiterDisconnected,
                                OracleTimestamp,
                                resolvedEpoch = RevertClock(revertClock),
                            ),
                        )
                    }
                if (syncCancelled.isNotEmpty()) appendGroup(listOf(AskUserSnapshot(existingAsks.map { syncCancelled[it.askId] ?: it })))
                val removed = controls.filter { it.targetEpoch?.value?.let { e -> e <= oldClock } == true }
                if (removed.isNotEmpty()) { controls.removeAll(removed); controlVersion++ }
                lastOutcome = "revert_to:$targetIndex:clock=$revertClock:pruned=${removed.size}"
            }
            is XaAction.EnqueueControl -> applyEnqueueControl(action)
            XaAction.SignalCancel -> {
                val active = turnState as? TurnState.Active
                val result = when {
                    active == null -> StopResult.NoActiveLease
                    active.phase == TurnPhase.Cancelling -> StopResult.AlreadyRequested
                    else -> { turnState = active.copy(phase = TurnPhase.Cancelling); StopResult.Requested }
                }
                lastOutcome = "signal_cancel:$result"
            }
            XaAction.SafePointStep -> applySafePointStep()
        }
    }

    private fun cancelAsks(reason: AskUserCancellationReason, matches: (AskUserEntry) -> Boolean) {
        val existing = currentAskUsers()
        val cancelled = existing.filter { it.isPending && matches(it) }.associate {
            it.askId to it.copy(cancelled = AskUserCancellation(reason, OracleTimestamp, resolvedEpoch = RevertClock(revertClock)))
        }
        if (cancelled.isEmpty()) return
        appendGroup(listOf(AskUserSnapshot(existing.map { cancelled[it.askId] ?: it })))
        cancelledByAction = cancelled.values.toList()
    }

    private fun applySwitchLlm(action: XaAction.SwitchLlm) {
        fun reject(outcome: String) { lastSwitchRejected = true; lastOutcome = outcome }
        if (turnState !is TurnState.Active) return reject("switch_rejected:InvalidState")
        val request = buildSwitchRequest(action.target, RevertClock(revertClock))
        if (request.expectedRevertClock != null && request.expectedRevertClock?.value != revertClock) return reject("switch_rejected:StaleEpoch")
        val source = settingsAt(mainTrackIndex) ?: return reject("switch_rejected:InvalidState")
        val pending = when (val phase = projectStateAt(mainTrackIndex)) {
            is AgentState.ToolPending -> phase.events
            is AgentState.AwaitPending -> phase.events
            else -> emptyList()
        }
        val targetSettings = computeSwitchedSettings(source, request)
        val activeCursor = activeContinuationAt(mainTrackIndex)
        val canReuseWithoutDelta = activeCursor != null && canReuseContinuation(source, activeCursor, request)
        if (targetSettings == source && (canReuseWithoutDelta || activeCursor == null)) {
            lastOutcome = "switch_noop:reuse=$canReuseWithoutDelta"
            return
        }
        val delta = oracleSwitchSettlement(pending)
        val reuse = canReuseWithoutDelta && delta.none { isContinuationInvalidatingCommit(it) }
        val targetCfg = request.providerConfig
        if (targetCfg is AgentProviderConfig.Responses) {
            val projectedWindow = activeWindowAt(headIndex) + delta
            val nativeCps = projectedWindow.filterIsInstance<StableContextCompaction>()
            if (nativeCps.isNotEmpty() && (nativeCps.any { it.encryptedContent.isBlank() } || !sameUpstream(latestCheckpointProviderId(headIndex), targetCfg.providerId))) {
                return reject("switch_rejected:MigrationFailed:UnreadableNativeCheckpoint")
            }
            if (action.budget == BudgetBoundary.OverByOne) return reject("switch_rejected:MigrationFailed:ContextBudgetExceeded")
        }
        lastSwitchDelta = delta
        val commits = buildList {
            if (pending.isNotEmpty()) {
                add(UnstableSnapshot(emptyList()))
                addAll(delta)
            }
            add(targetSettings)
            if (!reuse && activeCursor != null) {
                add(StableContinuationInvalid("switch_llm"))
            }
            if (targetCfg is AgentProviderConfig.Responses) {
                add(StableSwitchHandoff(if (reuse) SwitchMode.Continue else SwitchMode.Replay, MAX_RETRIES))
            } else if (groups.flatMap { it.rows }.lastOrNull {
                    it.commit is StableSwitchHandoff || it.commit is CompactionCheckpoint
                }?.commit is StableSwitchHandoff
            ) {
                add(StableSwitchHandoff(SwitchMode.Replay, 0, accepted = true))
            }
        }
        appendGroup(commits)
        lastOutcome = "switch_applied:$headIndex:reuse=$reuse"
    }

    private fun applyEnqueueControl(action: XaAction.EnqueueControl) {
        val control = when (action.idMode) {
            EnqueueIdMode.New -> buildControl("cmd-${++cmdSeq}", action.kind, RevertClock(revertClock))
            EnqueueIdMode.SameIdSamePayload -> lastEnqueuedControl ?: buildControl("cmd-${++cmdSeq}", action.kind, RevertClock(revertClock))
            EnqueueIdMode.SameIdDifferentPayload -> lastEnqueuedControl?.let { prior ->
                buildControl(prior.commandId, if (prior is TurnControl.Steer) ControlKind.Compact else ControlKind.Steer, RevertClock(revertClock))
            } ?: buildControl("cmd-${++cmdSeq}", action.kind, RevertClock(revertClock))
        }
        val fp = control.canonicalIdentity()
        val existingFp = dedupFingerprints[control.commandId]
        val admission = when {
            existingFp == null -> { dedupFingerprints[control.commandId] = fp; controls.add(control); controlVersion++; lastEnqueuedControl = control; ControlAdmission.Accepted }
            existingFp == fp -> ControlAdmission.AlreadyAccepted
            else -> ControlAdmission.PayloadConflict
        }
        lastOutcome = "enqueue:$admission:${control.commandId}"
    }

    private fun applySafePointStep() {
        val active = turnState as? TurnState.Active ?: run { lastOutcome = "safepoint_no_lease"; return }
        if (active.phase == TurnPhase.Cancelling) { lastOutcome = "safepoint_cancelling_preempt"; return }
        val phase = projectStateAt(mainTrackIndex)
        val head = controls.firstOrNull()
        val selectedIndex = when {
            head == null -> -1
            phase !is AgentState.ToolPending || (head !is TurnControl.Steer && head !is TurnControl.AwaitTimeout) -> 0
            else -> {
                val firstNonPrefix = controls.indexOfFirst { it !is TurnControl.Steer && it !is TurnControl.AwaitTimeout }
                when (controls.getOrNull(firstNonPrefix)) { is TurnControl.Resume, is TurnControl.ClearPending -> firstNonPrefix; else -> -1 }
            }
        }
        lastOutcome = if (selectedIndex < 0) "safepoint_none" else {
            val removed = controls.removeAt(selectedIndex)
            controlVersion++
            "safepoint_dequeued:${removed.commandId}:${removed::class.simpleName}"
        }
    }

    private fun appendGroup(commits: List<AgentCommit>) {
        val nextIndex = headIndex + 1
        val group = XaGroup(nextIndex, commits.mapIndexed { ord, commit -> XaRow(nextIndex, ord, commit, classifyTrack(commit)) })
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
        val sealed = latestState is StableError || latestState is StableTurnAborted || latestState is StableAgentCompleted
        if (latestPending.isNotEmpty() && (!sealed || checkNotNull(latestPendingRow).index > checkNotNull(latestStateRow).index)) {
            val awaits = latestPending.filterIsInstance<PendingAwaitRecord>()
            return if (awaits.size == latestPending.size) AgentState.AwaitPending(awaits) else AgentState.ToolPending(latestPending)
        }
        return projectNonPendingState(latestState)
    }

    fun projectErrorPredecessorAt(commitIndex: Int): AgentState {
        require(commitIndex >= -1)
        return projectNonPendingState(hState.lastOrNull {
            it.index <= commitIndex && it.commit !is StableSubagentCreatedEvent &&
                projectNonPendingState(it.commit) !is AgentState.Completed.Failure
        }?.commit)
    }

    private fun projectNonPendingState(latestState: AgentCommit?): AgentState = when (latestState) {
        null -> AgentState.Empty
        is StableUserMessage, is StableAgentMessage, is StableAskUserEvent,
        is StableScheduleEvent, is StableTerminalExitedEvent, is StableSubagentCompletedEvent, is StableSubagentAskEvent,
        -> AgentState.UserMessage
        is StableAssistantMessage -> if (latestState.phase == MessagePhase.Commentary) AgentState.AssistantCommentary else AgentState.Completed.Success
        is StableError -> AgentState.Completed.Failure(latestState.message, latestState.stopCommandId != null)
        is StableTurnAborted -> AgentState.Completed.Failure(
            latestState.message ?: latestState.rawStopReason, latestState.reason == TurnAbortReason.Cancelled,
        )
        is StableAgentCompleted -> when (latestState.outcome) {
            AgentCompletionOutcome.Success -> AgentState.Completed.Success
            AgentCompletionOutcome.Failure -> AgentState.Completed.Failure(latestState.reason, false)
        }
        is StableAgentReopened -> AgentState.Resuming
        is CompactionCheckpoint -> if (latestState.resume) AgentState.Resuming else AgentState.Completed.Success
        is StablePlanUpdate, is StableAcpPlanUpdate, is StableSpawnTerminal, is StableAwait,
        is StablePatch, is StableReadMedia, is StableFallbackJsonTool, is StableAcpToolCall,
        is StableInvalidToolCall, is StableServerToolSearch, is StableWebSearchCall, is StableImageGenerationCall,
        -> AgentState.ToolCompleted
        else -> AgentState.AssistantCommentary
    }

    fun activeWindowAt(throughIndex: Int): List<AgentCommit> {
        if (throughIndex < 0) return emptyList()
        val cp = hState.lastOrNull { it.index <= throughIndex && (it.commit is StableContextCompaction || it.commit is StableSummaryCompaction) }
        return hState.filter { row -> row.index <= throughIndex && (cp == null || row.index > cp.index || (row.index == cp.index && row.ordinal >= cp.ordinal)) }.map { it.commit }
    }

    fun settingsAt(throughIndex: Int): KodexAgentSettings? =
        if (throughIndex < 0) null else hMeta.lastOrNull { it.index <= throughIndex && it.commit is KodexAgentSettings }?.commit as? KodexAgentSettings

    fun activeContinuationAt(throughIndex: Int): ContinuationCursor? {
        if (throughIndex < 0) return null
        val start = hState.lastOrNull { it.index <= throughIndex && (it.commit is StableContextCompaction || it.commit is StableSummaryCompaction) }?.index ?: 0
        val latest = hMeta.lastOrNull { it.index in start..throughIndex && (it.commit is StableContinuation || it.commit is StableContinuationInvalid) } ?: return null
        val cont = (latest.commit as? StableContinuation)?.takeIf { it.revertClock == revertClock } ?: return null
        return if (hState.any { it.index in (latest.index + 1)..throughIndex && isContinuationInvalidatingCommit(it.commit) }) null else cont.cursor
    }

    fun currentAskUsers(): List<AskUserEntry> = (aTrack.lastOrNull()?.commit as? AskUserSnapshot)?.entries.orEmpty()
    private fun currentPendingRecords(): List<PendingRecord> = (pTrack.lastOrNull()?.commit as? UnstableSnapshot)?.events.orEmpty()
    private fun latestCheckpointProviderId(throughIndex: Int): String? = hState.lastOrNull {
        it.index <= throughIndex && (it.commit is StableContextCompaction || it.commit is StableSummaryCompaction)
    }?.index?.let { (settingsAt(it)?.runner as? AgentRunnerSettings.Responses)?.providerConfig?.providerId }

    private fun canReuseContinuation(source: KodexAgentSettings, cursor: ContinuationCursor, request: SwitchLlmRequest): Boolean = when (val t = request.providerConfig) {
        is AgentProviderConfig.Responses -> cursor is ContinuationCursor.Responses && matchesResponses(cursor, source.runner.providerConfig, source.cwd) && matchesResponses(cursor, t, request.cwd)
        is AgentProviderConfig.Acp -> cursor is ContinuationCursor.Acp && cursor.clientConfigId == t.clientConfigId && cursor.cwd == request.cwd
        is AgentProviderConfig.Gemini -> cursor is ContinuationCursor.Gemini && source.runner.providerConfig == t && source.cwd == request.cwd
    }

    private fun matchesResponses(c: ContinuationCursor.Responses, cfg: AgentProviderConfig, cwd: AgentCwd): Boolean =
        cfg is AgentProviderConfig.Responses && c.providerId == cfg.providerId && c.model == cfg.model && c.cwd == cwd

    private fun computeSwitchedSettings(source: KodexAgentSettings, request: SwitchLlmRequest): KodexAgentSettings {
        val nextRunner = when (val target = request.providerConfig) {
            is AgentProviderConfig.Acp -> AgentRunnerSettings.Acp(target)
            is AgentProviderConfig.Gemini -> AgentRunnerSettings.Gemini(target)
            is AgentProviderConfig.Responses -> {
                val existing = source.runner as? AgentRunnerSettings.Responses
                val sameBinding = existing?.takeIf { source.cwd == request.cwd && it.providerConfig.providerId == target.providerId }
                (existing ?: AgentRunnerSettings.Responses(target)).copy(providerConfig = target, installationId = sameBinding?.installationId, sessionId = sameBinding?.sessionId)
            }
        }
        return source.copy(cwd = request.cwd, runner = nextRunner)
    }

    private fun sameUpstream(originId: String?, targetId: String): Boolean =
        originId == targetId || (originId in setOf("provider-a", "provider-a-alias") && targetId in setOf("provider-a", "provider-a-alias"))
}

internal const val INTERRUPTED_MESSAGE = "tool execution interrupted before completion"

internal fun buildObservationCommit(kind: ObservationKind): AgentCommit = when (kind) {
    ObservationKind.Retry -> StableRetry(1, "transient")
    ObservationKind.Error -> StableError("observed-error")
    ObservationKind.Usage -> LlmRequestMeta.Usage(128L)
    ObservationKind.MessageCommit -> StableMessageCommit("progress note")
}

internal fun buildMainTrackBatch(kind: MainTrackBatchKind, revertClock: Long, settings: KodexAgentSettings?): List<AgentCommit> = when (kind) {
    is MainTrackBatchKind.UserText -> listOf(StableUserMessage(listOf(ContentItem.InputText("user-${kind.tag}"))))
    is MainTrackBatchKind.AssistantCommentary -> listOf(StableAssistantMessage(listOf(ContentItem.OutputText("commentary-${kind.tag}")), phase = MessagePhase.Commentary))
    is MainTrackBatchKind.AssistantFinal -> listOf(StableAssistantMessage(listOf(ContentItem.OutputText("final-${kind.tag}")), phase = MessagePhase.FinalAnswer))
    is MainTrackBatchKind.TurnAborted -> listOf(StableTurnAborted(TurnAbortReason.Cancelled, "aborted-${kind.tag}"))
    is MainTrackBatchKind.SubagentCreated -> listOf(StableSubagentCreatedEvent(AgentId(100 + kind.tag), "child-${kind.tag}", "work-${kind.tag}"))
    is MainTrackBatchKind.PlanUpdate -> listOf(StablePlanUpdate("plan-${kind.tag}", arguments = UpdatePlanArgs("step-${kind.tag}", listOf(PlanItemArg("task-${kind.tag}", StepStatus.InProgress)))))
    is MainTrackBatchKind.UserWithContinuation -> {
        val cursor = when (val runner = settings?.runner) {
            is AgentRunnerSettings.Responses -> ContinuationCursor.Responses(runner.providerConfig.providerId, runner.providerConfig.model, settings.cwd, "ts-${kind.tag}", "resp-${kind.tag}")
            is AgentRunnerSettings.Acp -> ContinuationCursor.Acp(runner.providerConfig.clientConfigId, settings.cwd, "acp-session-${kind.tag}")
            is AgentRunnerSettings.Gemini -> ContinuationCursor.Gemini("gemini-${kind.tag}", "scope", "history")
            null -> ContinuationCursor.Responses(ProviderAConfig.providerId, ProviderAConfig.model, CwdA, "ts-${kind.tag}", "resp-${kind.tag}")
        }
        listOf(StableUserMessage(listOf(ContentItem.InputText("user-cont-${kind.tag}"))), StableContinuation(cursor, revertClock), LlmRequestMeta.Usage(64L))
    }
    is MainTrackBatchKind.MultiRowUserAndObservation -> listOf(StableUserMessage(listOf(ContentItem.InputText("multi-${kind.tag}"))), StableRetry(1, "multi-retry-${kind.tag}"), LlmRequestMeta.Usage(96L))
    is MainTrackBatchKind.PendingTwoTools -> listOf(UnstableSnapshot(listOf(oraclePendingReadMedia(kind.tag1), oraclePendingReadMedia(kind.tag2))))
    is MainTrackBatchKind.PendingMixed -> listOf(UnstableSnapshot(listOf(oraclePendingReadMedia(kind.toolTag), oraclePendingAwait(kind.awaitTag), oracleSpawnAwait(kind.awaitTag))))
    is MainTrackBatchKind.PendingAwaitOnly -> listOf(UnstableSnapshot(listOf(oraclePendingAwait(kind.awaitTag), oracleSpawnAwait(kind.awaitTag))))
    is MainTrackBatchKind.CompactionNative -> listOf(StableContextCompaction(encryptedContent = "opaque-native-${kind.tag}", retainedItems = listOf(StableUserMessage(listOf(ContentItem.InputText("retained-${kind.tag}"))))), StableContinuationInvalid("compaction"))
    is MainTrackBatchKind.CompactionSummary -> listOf(StableSummaryCompaction(summary = "summary-${kind.tag}", retainedItems = listOf(StableUserMessage(listOf(ContentItem.InputText("retained-${kind.tag}"))))), StableContinuationInvalid("compaction_summary"))
    is MainTrackBatchKind.LegacyDirtyErrorWithPending -> listOf(UnstableSnapshot(listOf(oraclePendingReadMedia(kind.toolTag))), StableError("dirty-error-${kind.errorTag}"))
    MainTrackBatchKind.ReinitializeSettings -> listOf(OracleInitialSettings, LlmRequestMeta.Initialization(0L))
}

internal fun buildSwitchRequest(kind: SwitchTargetKind, currentClock: RevertClock): SwitchLlmRequest = when (kind) {
    SwitchTargetKind.ResponsesSameBindingReasoning -> SwitchLlmRequest(CwdA, ProviderAConfig.copy(reasoningEffort = ReasoningEffort.High, serviceTier = ServiceTier.Fast), currentClock)
    SwitchTargetKind.ResponsesAltModel -> SwitchLlmRequest(CwdA, ProviderAAltModelConfig, currentClock)
    SwitchTargetKind.ResponsesSameUpstreamAlias -> SwitchLlmRequest(CwdA, ProviderAAliasConfig, currentClock)
    SwitchTargetKind.ResponsesOtherUpstream -> SwitchLlmRequest(CwdA, ProviderBConfig, currentClock)
    SwitchTargetKind.ResponsesProviderA -> SwitchLlmRequest(CwdA, ProviderAConfig, currentClock)
    SwitchTargetKind.ResponsesDifferentCwd -> SwitchLlmRequest(CwdB, ProviderAConfig, currentClock)
    SwitchTargetKind.Acp1 -> SwitchLlmRequest(CwdA, AcpConfig1, currentClock)
    SwitchTargetKind.Acp2 -> SwitchLlmRequest(CwdB, AcpConfig2, currentClock)
    SwitchTargetKind.StaleEpochAcp -> SwitchLlmRequest(CwdA, AcpConfig1, RevertClock(currentClock.value + 1L))
}

internal fun buildControl(commandId: String, kind: ControlKind, epoch: RevertClock): TurnControl = when (kind) {
    ControlKind.Steer -> TurnControl.Steer(commandId, epoch, listOf(StableUserMessage(listOf(ContentItem.InputText("steer-$commandId")))))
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

internal fun oraclePendingReadMedia(tag: Int) = PendingReadMedia("media-$tag", ResponseItemId("item-media-$tag"), ReadMediaToolArguments(path = "img-$tag.png"))
internal fun oraclePendingServerToolSearch(tag: Int) = PendingServerToolSearch(ResponseItem.ServerToolSearchCall(id = ResponseItemId("item-search-$tag"), arguments = JsonObject(emptyMap())))
internal fun oracleCompletedTool(pending: PendingReadMedia) = StableReadMedia(
    pending.callId, pending.itemId, pending.arguments, StableReadMediaResult.Success(ReadMediaToolOutput("data:image/png;base64,ok-${pending.callId}", MediaDetail.High)),
)
internal fun oraclePendingAwait(tag: Int) = PendingAwait(
    "await-$tag", ResponseItemId("item-await-$tag"), AwaitEventArguments("wait-$tag", 10), Instant.fromEpochSeconds(OracleTimestamp.epochSeconds + 10),
)
internal fun oracleSpawnAwait(tag: Int) = PendingSpawnTerminalAwait(
    callId = "spawn-$tag", arguments = SpawnTerminalArguments(cmd = "pwd", name = "spawn-$tag", timeout = 5),
    terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"), startedAt = OracleTimestamp,
    timeoutAt = Instant.fromEpochSeconds(OracleTimestamp.epochSeconds + 5),
)
internal fun oracleSwitchSettlement(pending: List<PendingRecord>): List<AgentCommit> =
    pending.mapNotNull { record ->
        when (record) {
            is PendingSpawnTerminalAwait -> StableSpawnTerminal(
                callId = record.callId,
                itemId = record.itemId,
                arguments = record.arguments,
                result = StableSpawnTerminalResult.Output(
                    SpawnTerminalOutput(
                        chunkId = "oracle-chunk-${record.callId}",
                        wallTimeSeconds = 1.0,
                        exitCode = null,
                        originalTokenCount = 4L,
                        output = "running-${record.callId}",
                        terminalId = record.terminalId,
                        status = TerminalExecutionStatus.Running,
                        shell = "bash",
                    ),
                ),
            )
            is PendingAwait -> record.toFailedCommitOrNull("await interrupted due to execution reconfiguration")
            else -> record.toFailedCommitOrNull("tool execution interrupted due to execution reconfiguration")
        }
    }

internal fun oracleAskQuestions(id: Long) = RequestUserInputArgs(listOf(RequestUserInputQuestion("q-$id", "Q$id", "Proceed with $id?")))
internal fun oracleAskResponse(id: Long) = RequestUserInputResponse(mapOf("q-$id" to RequestUserInputAnswer(answers = listOf("yes-$id"))))
