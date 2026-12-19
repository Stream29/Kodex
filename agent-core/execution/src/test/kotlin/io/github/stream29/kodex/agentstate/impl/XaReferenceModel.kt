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

/** Independent history partition defined over concrete [AgentCommit] variants. */
internal fun classifyTrack(commit: AgentCommit): TrackKind = when (commit) {
    is StableUserMessage, is StableAskUserEvent, is StableScheduleEvent, is StableTerminalExitedEvent,
    is StableSubagentCreatedEvent, is StableSubagentCompletedEvent, is StableSubagentAskEvent, is StableAssistantMessage,
    is StableDeveloperMessage, is StableAgentMessage, is StablePlanUpdate, is StableAcpPlanUpdate,
    is StableContextCompaction, is StableSummaryCompaction, is StableReasoning,
    is StableSpawnTerminal, is StableAwait, is StablePatch, is StableReadMedia, is StableFallbackJsonTool,
    is StableAcpToolCall, is StableInvalidToolCall, is StableServerToolSearch, is StableWebSearchCall,
    is StableImageGenerationCall, is StableError, is AgentLifecycleCommit,
    -> TrackKind.HState
    is KodexAgentSettings, is StableContinuation, is StableContinuationInvalid, is StableSwitchHandoff -> TrackKind.HMeta
    is UnstableSnapshot -> TrackKind.P
    is AskUserSnapshot -> TrackKind.A
    is LlmRequestMeta.Usage, is LlmRequestMeta.Initialization, is LlmRequestMeta.Compaction,
    is LlmRequestMeta.Response, is StableRetry, is StableMessageCommit, is StableResponsesObservation, is StableGeminiModelSteps,
    -> TrackKind.O
}

internal fun isContinuationInvalidatingCommit(commit: AgentCommit): Boolean = when (commit) {
    is StableError -> commit.modelVisible
    is StableAssistantMessage, is StableReasoning, is StableAcpToolCall,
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
    StableError("abort", abortReason = TurnAbortReason.Cancelled) to TrackKind.HState,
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
    data class Cancelled(val tag: Int) : MainTrackBatchKind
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
                    3 -> MainTrackBatchKind.Cancelled(tag++)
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

internal enum class XaPhaseTag { Empty, UserMessage, AssistantCommentary, AssistantFinal, ToolPending, AwaitPending, ToolCompleted, Resuming, Error }

internal fun AgentState.toPhaseTag(): XaPhaseTag = when (this) {
    AgentState.Empty -> XaPhaseTag.Empty
    AgentState.UserMessage -> XaPhaseTag.UserMessage
    AgentState.AssistantCommentary -> XaPhaseTag.AssistantCommentary
    AgentState.Completed.Success -> XaPhaseTag.AssistantFinal
    is AgentState.ToolPending -> XaPhaseTag.ToolPending
    is AgentState.AwaitPending -> XaPhaseTag.AwaitPending
    AgentState.ToolCompleted -> XaPhaseTag.ToolCompleted
    AgentState.Resuming -> XaPhaseTag.Resuming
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
    private var askClock = 0L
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
    var lastSwitchCompacted: Boolean = false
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
        lastSwitchCompacted = false
        lastSwitchDelta = emptyList()
        cancelledByAction = emptyList()

        when (action) {
            XaAction.BeginTurn -> {
                turnClock += 1L
                turnState = TurnState.Active(TurnLeaseId("lease-${++leaseSeq}"), TurnClock(turnClock), TurnPhase.Running)
                lastOutcome = "begin_turn:$turnClock"
            }
            is XaAction.CommitMainTrack -> commitTurnBatch(buildMainTrackBatch(action.kind, revertClock, settingsAt(mainTrackIndex)), "commit_main")
            is XaAction.CommitObservationOnly -> commitTurnBatch(listOf(buildObservationCommit(action.kind)), "commit_obs")
            XaAction.AttemptStaleTurnClockWrite -> lastOutcome = if (turnClock > 0L) "stale_turn_fenced" else "stale_turn_noop"
            is XaAction.CreateAskUser -> {
                val existing = currentAskUsers()
                val nextId = ++askClock
                val created = AskUserEntry(askId = AskId(nextId), questions = oracleAskQuestions(existing.size + 1L), createdAt = OracleTimestamp, deliveryMode = action.deliveryMode)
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
                commitTurnBatch(buildList {
                    if (pending.isNotEmpty()) { add(UnstableSnapshot(emptyList())); addAll(pending.mapNotNull { it.toFailedCommitOrNull(INTERRUPTED_MESSAGE) }) }
                    add(StableError("fail-active-turn-${action.tag}"))
                }, "fail_active_turn", ":cleared=${pending.size}")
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
                val discarded = groups.filter { it.index > targetIndex }.flatMap { it.rows }.map { it.commit }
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
                val settlement = buildList<AgentCommit> {
                    if (syncCancelled.isNotEmpty()) add(AskUserSnapshot(existingAsks.map { syncCancelled[it.askId] ?: it }))
                    val pending = currentPendingRecords()
                    if (pending.isNotEmpty()) {
                        add(UnstableSnapshot(emptyList()))
                        val evidence = RevertedPendingEvidence(discarded.asSequence())
                        pending.mapNotNullTo(this) { evidence.settle(it) }
                    }
                }
                if (settlement.isNotEmpty()) appendGroup(settlement)
                val removed = controls.filter { it.targetEpoch?.value?.let { e -> e <= oldClock } == true }
                if (removed.isNotEmpty()) { controls.removeAll(removed); controlVersion++ }
                lastOutcome = "revert_to:$targetIndex:clock=$revertClock:pruned=${removed.size}"
            }
            is XaAction.EnqueueControl -> applyEnqueueControl(action)
            XaAction.SignalCancel -> {
                val active = turnState as? TurnState.Active
                val result = when {
                    active == null -> StopResult.NoActiveLease
                    active.phase is TurnPhase.Cancelling -> StopResult.AlreadyRequested
                    else -> { turnState = active.copy(phase = TurnPhase.Cancelling(TurnStopReason.Cancelled)); StopResult.Requested }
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
        var fallbackCheckpoint: StableSummaryCompaction? = null
        if (targetCfg is AgentProviderConfig.Responses) {
            val projectedWindow = activeWindowAt(headIndex) + delta
            val estimated = estimateResponsesInputTokens(
                ModelHistoryProjection().project(projectedWindow),
                source.instructions,
                emptyList(),
            )
            val budget = action.budget.deltaFromEstimated?.let { (estimated + it).coerceAtLeast(0L) }
            fun costOf(window: List<AgentCommit>): Long = estimateResponsesInputTokens(
                ModelHistoryProjection().project(window),
                targetSettings.instructions,
                emptyList(),
            )
            fun fits(tokens: Long): Boolean = budget == null || tokens <= budget
            val fixed = costOf(emptyList())
            if (!fits(fixed)) return reject("switch_rejected:MigrationFailed:ContextBudgetExceeded")
            val nativeCps = projectedWindow.filterIsInstance<StableContextCompaction>()
            val readable = nativeCps.isEmpty() || (
                nativeCps.all { it.encryptedContent.isNotBlank() } &&
                    sameUpstream(latestCheckpointProviderId(headIndex), targetCfg.providerId)
                )
            if (!readable || !fits(estimated)) {
                val extract = buildOracleLocalExtract(delta, ::costOf, ::fits)
                    ?: return reject(
                        if (!readable) "switch_rejected:MigrationFailed:UnreadableNativeCheckpoint"
                        else "switch_rejected:MigrationFailed:ContextBudgetExceeded",
                    )
                fallbackCheckpoint = extract
            }
        }
        val compacted = fallbackCheckpoint != null
        val effectiveReuse = if (compacted) false else reuse
        val nextSettings = if (compacted) {
            targetSettings.copy(
                windowNumber = targetSettings.windowNumber + 1,
                previousWindowId = targetSettings.windowId,
                windowId = "win-${targetSettings.windowNumber + 1}",
            )
        } else targetSettings
        lastSwitchCompacted = compacted
        lastSwitchDelta = delta
        val commits = buildList {
            if (pending.isNotEmpty()) {
                add(UnstableSnapshot(emptyList()))
                addAll(delta)
            }
            fallbackCheckpoint?.let { add(it) }
            add(nextSettings)
            if (compacted) add(LlmRequestMeta.Compaction(0))
            if (!effectiveReuse && activeCursor != null) {
                add(StableContinuationInvalid("switch_llm"))
            }
            if (targetCfg is AgentProviderConfig.Responses) {
                val mode = when {
                    compacted -> SwitchMode.ReadHistory
                    effectiveReuse -> SwitchMode.Continue
                    else -> SwitchMode.Replay
                }
                add(StableSwitchHandoff(mode, MAX_RETRIES))
            } else if (groups.flatMap { it.rows }.lastOrNull {
                    it.commit is StableSwitchHandoff || it.commit is CompactionCheckpoint
                }?.commit is StableSwitchHandoff
            ) {
                add(StableSwitchHandoff(SwitchMode.Replay, 0, accepted = true))
            }
        }
        appendGroup(commits)
        lastOutcome = if (compacted) "switch_applied:$headIndex:reuse=false:compacted=true" else "switch_applied:$headIndex:reuse=$effectiveReuse"
    }

    private fun buildOracleLocalExtract(
        delta: List<AgentCommit>,
        costOf: (List<AgentCommit>) -> Long,
        fits: (Long) -> Boolean,
    ): StableSummaryCompaction? {
        val lastAnswer = hState.lastOrNull {
            it.index <= headIndex && it.commit.commitType == AgentCommitType.AssistantMessageFinal
        }
        val work = hState.filter { row ->
            row.index <= headIndex && (lastAnswer == null || row.index > lastAnswer.index || (row.index == lastAnswer.index && row.ordinal > lastAnswer.ordinal))
        }.map { it.commit } + delta
        val required = work.filterIsInstance<CompactionRetainedItem>().filter {
            it.commitType in AgentCommitType.InboundSteerTypes
        }
        val messages = work.filterIsInstance<StableAgentMessage>().mapNotNull { it.oracleRecoveryFact() }
        val facts = work.filterNot { it is StableAgentMessage }.mapNotNull { it.oracleRecoveryFact() }
        val lastProgress = work.filterIsInstance<StableAssistantMessage>().lastOrNull()?.text
        val warning = "Partial history. ${facts.size} activity records. Do not repeat actions; verify unknown outcomes."
        val active = groups.flatMap { it.rows }.map { it.commit }
        val point = active.indexOfLast { it is CompactionCheckpoint }
        val prefix = (active.getOrNull(point) as? CompactionCheckpoint)?.retainedItems.orEmpty()
        val current = (prefix + active.drop(point + 1)).filterIsInstance<CompactionRetainedItem>().lastOrNull {
            it is StableMessageCommit && !it.isSystemNotice && it.todo != null || it is StableAcpPlanUpdate ||
                it is StablePlanUpdate && it.result == StablePlanUpdateResult.Success
        }
        val minimum = StableSummaryCompaction(
            (listOf(warning) + messages).joinToString("\n"), required + listOfNotNull(current), SwitchBoundary(null),
        )
        if (!fits(costOf(listOf(minimum)))) return null
        val previousRequest = lastAnswer?.let { answer ->
            hState.lastOrNull {
                it.commit is StableUserMessage && (it.index < answer.index || (it.index == answer.index && it.ordinal < answer.ordinal))
            }?.commit as? StableUserMessage
        }
        val details = listOfNotNull(
            facts.takeIf { it.isNotEmpty() }?.joinToString("\n"),
            lastProgress?.takeIf { it.isNotBlank() }?.let { "Last progress: $it" },
            work.filterIsInstance<StableSpawnTerminal>().lastOrNull()?.let {
                (it.result as? StableSpawnTerminalResult.Output)?.value?.output?.takeIf(String::isNotBlank)
                    ?.let { text -> "Terminal ${it.callId} output:\n$text" }
            },
            (lastAnswer?.commit as? StableAssistantMessage)?.text?.takeIf(String::isNotBlank)
                ?.let { "Previous answer: $it" },
        )
        var extract = minimum
        for ((i, detail) in details.withIndex()) {
            val richer = extract.copy(summary = "${extract.summary}\n$detail")
            if (fits(costOf(listOf(richer)))) {
                extract = richer
            } else if (i == 0 && facts.size > 1) {
                val latest = extract.copy(summary = "${extract.summary}\nLast activity: ${facts.last()}")
                if (fits(costOf(listOf(latest)))) extract = latest
            }
        }
        if (previousRequest != null) {
            val withPrior = extract.copy(retainedItems = listOf(previousRequest) + extract.retainedItems)
            if (fits(costOf(listOf(withPrior)))) extract = withPrior
        }
        return extract
    }

    private fun AgentCommit.oracleRecoveryFact(): String? = when (this) {
        is StableAgentMessage -> "Agent $author -> $recipient: " + content.joinToString("\n") {
            (it as? AgentMessageInputContent.InputText)?.text ?: "[encrypted content unavailable]"
        }
        is StableTerminalExitedEvent -> "Terminal $name: $status, exit=$exitCode"
        is StableSubagentAskEvent -> notice
        is StableSubagentCompletedEvent -> notice
        is StableSubagentCreatedEvent -> notice
        is StableAcpToolCall -> "External tool $toolCallId ($title): $status"
        is StableSpawnTerminal -> when (val outcome = result) {
            is StableSpawnTerminalResult.Output -> with(outcome.value) {
                "Terminal $callId: ${status ?: "status unknown"}, exit=$exitCode, ref=$terminalId"
            }
            is StableSpawnTerminalResult.Failure -> "Terminal $callId: failed, effects unknown"
        }
        is StablePatch -> "Patch $callId: " +
            if (result is StablePatchToolExecutionResult.Success) "applied" else "failed, verify effects"
        is StableFallbackJsonTool -> "$name $callId: success=${success ?: "unknown"}"
        is AgentCommit.CompletedTool -> "${commitType.wireName} $callId: recorded, details unavailable"
        else -> null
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
        if (active.phase is TurnPhase.Cancelling) { lastOutcome = "safepoint_cancelling_preempt"; return }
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

    private fun commitTurnBatch(commits: List<AgentCommit>, kind: String, suffix: String = "") {
        if (commits.any { it is StableError } && hState.any {
                it.commit is StableError && it.commit.turnClock == turnClock && it.commit.revertClock == revertClock
            }) {
            lastOutcome = "duplicate_turn_error"
            return
        }
        if (commits.any { it is StableResume || it is StableAssistantMessage && it.phase == MessagePhase.FinalAnswer } &&
            currentPendingRecords().isNotEmpty()
        ) {
            lastOutcome = "pending_blocks_completion"
            return
        }
        appendGroup(commits.map { if (it is StableError) it.copy(turnClock = turnClock, revertClock = revertClock) else it })
        lastOutcome = "$kind:$headIndex$suffix"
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
        val latestPending = currentPendingRecords(commitIndex)
        val latestStateRow = hState.lastOrNull { it.index <= commitIndex && it.commit !is StableSubagentCreatedEvent && it.commit !is CompactionCheckpoint }
        val latestState = latestStateRow?.commit
        if (latestPending.isNotEmpty()) {
            val awaits = latestPending.filterIsInstance<PendingAwaitRecord>()
            return if (awaits.size == latestPending.size) AgentState.AwaitPending(awaits) else AgentState.ToolPending(latestPending)
        }
        return projectNonPendingState(latestState)
    }

    fun projectErrorPredecessorAt(commitIndex: Int): AgentState {
        require(commitIndex >= -1)
        for (group in groups.asReversed()) {
            if (group.index > commitIndex) continue
            val row = group.rows.lastOrNull {
                it.track == TrackKind.HState && it.commit !is StableSubagentCreatedEvent && it.commit !is CompactionCheckpoint
            } ?: continue
            val state = projectNonPendingState(row.commit)
            if (state !is AgentState.Completed.Failure) return state
        }
        return AgentState.Empty
    }

    private fun projectNonPendingState(latestState: AgentCommit?): AgentState = when (latestState) {
        null -> AgentState.Empty
        is StableUserMessage, is StableAgentMessage, is StableAskUserEvent,
        is StableScheduleEvent, is StableTerminalExitedEvent, is StableSubagentCompletedEvent, is StableSubagentAskEvent,
        -> AgentState.UserMessage
        is StableAssistantMessage -> if (latestState.phase == MessagePhase.Commentary) AgentState.AssistantCommentary else AgentState.Completed.Success
        is StableError -> AgentState.Completed.Failure(latestState.detail, latestState.wasCancelled)
        is StableAgentCompleted -> when (latestState.outcome) {
            AgentCompletionOutcome.Success -> AgentState.Completed.Success
            AgentCompletionOutcome.Failure -> AgentState.Completed.Failure(latestState.reason, false)
        }
        is StableResume -> AgentState.Resuming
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
        val latest = hMeta.lastOrNull { it.index <= throughIndex && (it.commit is StableContinuation || it.commit is StableContinuationInvalid) } ?: return null
        val cont = (latest.commit as? StableContinuation)?.takeIf { it.revertClock == revertClock } ?: return null
        val invalidated = hState.any {
            it.index <= throughIndex && (it.index > latest.index || it.index == latest.index && it.ordinal > latest.ordinal) &&
                (it.commit is CompactionCheckpoint || isContinuationInvalidatingCommit(it.commit))
        }
        return if (invalidated) null else cont.cursor
    }

    fun currentAskUsers(): List<AskUserEntry> = (aTrack.lastOrNull()?.commit as? AskUserSnapshot)?.entries.orEmpty()
    private fun currentPendingRecords(through: Int = headIndex): List<PendingRecord> {
        val snapshot = pTrack.lastOrNull { it.index <= through } ?: return emptyList()
        if (hState.any { it.index in snapshot.index..through && (it.commit is StableError || it.commit is StableAgentCompleted) }) {
            return emptyList()
        }
        return (snapshot.commit as UnstableSnapshot).events
    }
    private fun latestCheckpointProviderId(throughIndex: Int): String? = hState.lastOrNull {
        it.index <= throughIndex && (it.commit is StableContextCompaction || it.commit is StableSummaryCompaction)
    }?.index?.let { (settingsAt(it)?.runner as? AgentRunnerSettings.Responses)?.providerConfig?.providerId }

    private fun canReuseContinuation(source: KodexAgentSettings, cursor: ContinuationCursor, request: SwitchLlmRequest): Boolean = when (val t = request.providerConfig) {
        is AgentProviderConfig.Responses -> false
        is AgentProviderConfig.Acp -> cursor is ContinuationCursor.Acp && cursor.clientConfigId == t.clientConfigId && cursor.cwd == request.cwd
        is AgentProviderConfig.Gemini -> cursor is ContinuationCursor.Gemini && source.runner.providerConfig == t && source.cwd == request.cwd
    }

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
    is MainTrackBatchKind.Cancelled -> listOf(StableError("aborted-${kind.tag}", abortReason = TurnAbortReason.Cancelled))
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
    is MainTrackBatchKind.CompactionNative -> listOf(StableContextCompaction(encryptedContent = "opaque-native-${kind.tag}", retainedItems = listOf(StableUserMessage(listOf(ContentItem.InputText("retained-${kind.tag}"))))), StableContinuationInvalid("compaction"), StableResume())
    is MainTrackBatchKind.CompactionSummary -> listOf(StableSummaryCompaction(summary = "summary-${kind.tag}", retainedItems = listOf(StableUserMessage(listOf(ContentItem.InputText("retained-${kind.tag}"))))), StableContinuationInvalid("compaction_summary"), StableResume())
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
