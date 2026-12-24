package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.*
import io.github.stream29.kodex.tool.requestuserinput.*
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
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
internal fun oracleAskQuestions(id: Long) = RequestUserInputArgs(listOf(RequestUserInputQuestion("q-$id", "Q$id", "Proceed with $id?")))
internal fun oracleAskResponse(id: Long) = RequestUserInputResponse(mapOf("q-$id" to RequestUserInputAnswer(answers = listOf("yes-$id"))))

internal sealed interface XaAction {
    data class Append(val records: List<AgentCommit>) : XaAction
    data object Begin : XaAction
    data object Stale : XaAction
    data class Ask(val synchronous: Boolean) : XaAction
    data object Answer : XaAction
    data object Disconnect : XaAction
    data object Rewind : XaAction
}

internal data class XaObservation(
    val epoch: Long, val turn: Long, val head: Long, val main: Long, val phase: AgentState,
    val window: List<AgentCommit>, val cursor: Continuation?, val positions: List<Pair<Long, Int>>,
    val asks: List<Pair<Long, Boolean>>,
)

/** Independent group reduction. No production selectors, projections or frontier classifiers. */
internal class XaOracleModel {
    private var epoch = 0L
    private var turn = 0L
    private var askClock = 0L
    private val asks = linkedMapOf<Long, Boolean>()
    private val sync = mutableSetOf<Long>()
    private val groups = mutableListOf<List<AgentCommit>>(listOf(OracleInitialSettings))

    fun apply(action: XaAction) {
        when (action) {
            XaAction.Begin -> turn++
            XaAction.Stale -> Unit
            XaAction.Rewind -> {
                epoch++
                groups.subList(1, groups.size).clear()
                asks.clear()
                sync.clear()
            }
            is XaAction.Append -> groups.add(action.records)
            is XaAction.Ask -> {
                asks[++askClock] = true
                if (action.synchronous) sync += askClock
                groups.add(listOf(Snapshot.AskUser(emptyList())))
            }
            XaAction.Answer -> asks.entries.firstOrNull { it.value }?.let {
                asks[it.key] = false
                groups.add(listOf(Snapshot.AskUser(emptyList())))
            }
            XaAction.Disconnect -> asks.keys.firstOrNull { it in sync && asks[it] == true }?.let {
                asks.remove(it)
                groups.add(listOf(Snapshot.AskUser(emptyList())))
            }
        }
    }

    fun observe(): XaObservation {
        var phase: AgentState = AgentState.Empty
        var main = 0L
        val replay = mutableListOf<AgentCommit>()
        var cursor: Continuation? = null
        var pending = emptyList<PendingRecord>()
        val positions = mutableListOf<Pair<Long, Int>>()
        groups.forEachIndexed { group, records ->
            val index = group + 1L
            records.forEachIndexed { part, item ->
                positions += index to part
                if (item !is Snapshot.AskUser && item !is LlmRequestMeta && item !is StableRetry && item !is IndexEvent.NoSteer) main = index
                if (item is CompactionPoint) { replay.clear(); cursor = null }
                if (item is IndexEvent || item is WorkCommit || item is AssistantMessage || item is CompactionPoint) replay += item
                when (item) {
                    is Snapshot.PendingTools -> pending = item.items
                    is Continuation -> cursor = item.takeUnless { it is Continuation.Invalid || it is Continuation.Responses }
                    is IndexEvent.Steer, is Work.Event -> phase = AgentState.UserMessage
                    is AssistantMessage.Commentary, is StableReasoning -> phase = AgentState.AssistantCommentary
                    is AssistantMessage.Final, is CompactionPoint.Native, is CompactionPoint.Summary -> phase = AgentState.Completed.Success
                    is AgentCommit.CompletedTool -> phase = AgentState.ToolCompleted
                    else -> Unit
                }
            }
            when (val decision = records.filterIsInstance<AgentLifecycleCommit>().singleOrNull()) {
                is Completed.Success -> phase = AgentState.Completed.Success
                is Completed.Failure -> phase = AgentState.Completed.Failure(
                    decision.message ?: decision.rawStopReason, decision.abortReason == TurnAbortReason.Cancelled,
                )
                is Resume -> phase = AgentState.Resuming
                else -> Unit
            }
        }
        if (pending.isNotEmpty()) phase = if (pending.all { it is PendingAwaitRecord })
            AgentState.AwaitPending(pending.filterIsInstance<PendingAwaitRecord>()) else AgentState.ToolPending(pending)
        return XaObservation(epoch, turn, groups.size.toLong(), main, phase, replay, cursor, positions, asks.toList())
    }
}

internal fun generateXaTrace(random: Random): List<XaAction> = buildList {
    add(XaAction.Begin)
    repeat(48) { step ->
        val records = when (random.nextInt(17)) {
            0 -> listOf(testUserMessage("input $step"), LlmRequestMeta.Usage(100L))
            1 -> listOf(testAssistantMessage("answer $step"))
            2 -> listOf(AssistantMessage.Commentary(listOf(ContentItem.OutputText("part $step"))))
            3 -> listOf(StableRetry(1, "retry"))
            4 -> listOf(Continuation.Acp("client", CwdA, "session", 1L))
            5 -> listOf(Continuation.Invalid("switch_llm", 1L))
            6 -> listOf(CompactionPoint.Summary("window $step"), Resume())
            7 -> listOf(Completed.Failure("failed", TurnAbortReason.Cancelled))
            8 -> listOf(IndexEvent.NoSteer.ProgressNote("note $step"))
            9 -> listOf(Work.Event.AwaitTimedOut())
            10 -> listOf(oracleCompletedTool(oraclePendingReadMedia(step)))
            11 -> listOf(Resume(), testUserMessage("same group $step"))
            12 -> { add(XaAction.Begin); add(XaAction.Stale); return@repeat }
            13 -> { add(XaAction.Ask(random.nextBoolean())); return@repeat }
            14 -> { add(XaAction.Answer); return@repeat }
            15 -> { add(XaAction.Disconnect); return@repeat }
            else -> { add(XaAction.Rewind); return@repeat }
        }
        add(XaAction.Append(records))
    }
}
