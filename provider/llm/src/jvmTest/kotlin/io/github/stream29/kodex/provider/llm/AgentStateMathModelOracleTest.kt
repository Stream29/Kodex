package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.provider.llm.acp.AcpSwitchCodec
import io.github.stream29.kodex.provider.llm.responses.ResponsesSwitchCodec

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.utils.testmodeldsl.stateMachineSuite
import kotlin.test.*

private fun oracleProtocol(codec: SwitchCodec) = object : LlmProtocol by testGeminiProvider() {
    override val replay = codec
}

val agentStateMathModelOracleTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    stateMachineSuite(
        name = "X_a: durable group order, independent tracks, epoch and turn fences",
        modelFactory = ::XaOracleModel, sutFactory = { XaSut() }, actions = ::generateXaTrace,
        applyModel = XaOracleModel::apply, applySut = { sut, action -> sut.apply(action) },
        observeModel = XaOracleModel::observe, observeSut = { it.observe() },
        seeds = (0L until 100L).toList(), seedOverride = System.getenv("KODEX_TEST_SEED")?.toLong(),
        edgeCases = mapOf(
            "disconnect removes only a pending synchronous question" to listOf(
                XaAction.Ask(false), XaAction.Ask(true), XaAction.Disconnect, XaAction.Answer, XaAction.Rewind, XaAction.Ask(true),
            ),
            "mixed tools become waits and cannot revive after settlement" to listOf(
                XaAction.Append(listOf(Snapshot.PendingTools(listOf(oraclePendingReadMedia(1), oraclePendingAwait(2))))),
                XaAction.Append(listOf(oracleCompletedTool(oraclePendingReadMedia(1)), Snapshot.PendingTools(listOf(oraclePendingAwait(2))))),
                XaAction.Append(listOf(Snapshot.PendingTools(emptyList()), Completed.Success)),
            ),
            "transparent switch checkpoints preserve prior failure, user message, and tool completed phases" to listOf(
                XaAction.Begin,
                XaAction.Append(listOf(Completed.Failure("err"))),
                XaAction.Append(listOf(OracleInitialSettings, CompactionPoint.Repaired(listOf(testUserMessage("r"))), Continuation.Invalid("switch_llm"))),
                XaAction.Append(listOf(testUserMessage("u"))),
                XaAction.Append(listOf(OracleInitialSettings, CompactionPoint.Pruned(listOf(testUserMessage("u"))), Continuation.Invalid("switch_llm"))),
                XaAction.Append(listOf(oracleCompletedTool(oraclePendingReadMedia(1)), OracleInitialSettings, CompactionPoint.Handoff(1L, 0), Continuation.Invalid("switch_llm"))),
            ),
        ),
        invariants = listOf({ model, sut -> assertEquals(model.observe().positions, sut.observe().positions) }),
        closeSut = {},
    )

    test("switching chooses the first lossless local route and persists a single lifecycle decision") {
        val settings = OracleInitialSettings
        val cursor = Continuation.Responses(ProviderAConfig.providerId, ProviderAConfig.model, CwdA, previousResponseId = "id")
        val through = HistoryPosition(4_294_967_300L, 3)
        val codec = ResponsesSwitchCodec(
            { _, _ -> 512L },
            emptyList(),
            io.github.stream29.kodex.openai.OpenAiResponsesProtocol.CodexApi,
            agentId = OracleAgentId,
        )
        val message = testUserMessage("task")
        val progress = IndexEvent.NoSteer.ProgressNote("state")
        val secret = StableReasoning(ResponseItem.Reasoning(encryptedContent = "foreign"))
        val pair = testCompletedTool(testFunctionCall("lookup", "id"), "large")
        val cases = listOf(
            listOf(message) to null,
            listOf(message, secret) to CompactionPoint.Repaired(listOf(message)),
            listOf(message, progress, pair) to CompactionPoint.Pruned(
                listOf(message, progress, CompactionPoint.Handoff(through.commitIndex, through.partIndex)),
            ),
            listOf(testUserMessage("z".repeat(8096))) to CompactionPoint.Handoff(through.commitIndex, through.partIndex),
        )
        assertEquals(
            SwitchCommitPlan(listOf(settings, Continuation.Invalid("switch_llm"), Resume()), continuationReused = false),
            codec.switchCommits(settings, settings, listOf(message), through, cursor, true),
        )
        for ((window, checkpoint) in cases) {
            val local = object : SwitchCodec by codec {
                override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean =
                    pair !in window && codec.canReplay(window, target)
            }
            assertEquals(
                SwitchCommitPlan(listOfNotNull(settings, checkpoint), continuationReused = false),
                local.switchCommits(settings, settings, window, through, null, false),
            )
        }
    }

    test("reconfigure with resume=false preserves prior Failure, Success, UserMessage, and ToolCompleted states") {
        val codecWithHandoff = object : SwitchCodec {
            override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings): Boolean = false
            override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean = false
        }
        val baselines = listOf<Pair<AgentCommit, AgentState>>(
            Completed.Failure("prior failure") to AgentState.Completed.Failure("prior failure", cancelled = false),
            Completed.Success to AgentState.Completed.Success,
            testUserMessage("waiting user turn") to AgentState.UserMessage,
            oracleCompletedTool(oraclePendingReadMedia(1)) to AgentState.ToolCompleted,
        )
        for ((baseline, expectedState) in baselines) {
            val storage = testStateStorage()
            val host = TestTurnOwner(storage).also { it.acquire() }
            storage.appendTestCommits(baseline)
            val frontier = host.currentFrontier()
            val source = storage.getSettingsAt(frontier.mainTrackIndex)
            val applied = assertIs<SwitchLlmResult.Applied>(
                oracleProtocol(codecWithHandoff).reconfigure(
                    ModelRequest(host, host, host), frontier, source,
                    source.copy(cwd = CwdA, runner = AgentRunnerSettings.fresh(ProviderBConfig)),
                    testPrefix(), emptyList(), emptyList(), resume = false, commandId = "handoff",
                ),
            )
            val group = storage.groupAt(applied.commitIndex)
            assertTrue(group.none { it is Completed.Success || it is Resume })
            assertTrue(group.any { it is CompactionPoint.Handoff })
            assertEquals(expectedState, storage.testState())
        }
    }

    test("reconfigure checks the settled window and preserves pending on rejection or replay drift") {
        val storage = testStateStorage()
        val host = TestTurnOwner(storage).also { it.acquire() }
        val user = testUserMessage("run wait")
        storage.appendTestCommits(user)
        val pendingAwait = oraclePendingAwait(1)
        storage.appendTestCommits(Snapshot.PendingTools(listOf(pendingAwait)))
        val settledAwait = StableAwait(
            callId = pendingAwait.callId,
            itemId = pendingAwait.itemId,
            arguments = pendingAwait.arguments,
            result = StableAwaitEventResult.Output(AwaitEventOutput(OracleTimestamp, interrupted = true)),
        )
        val frozenFrontier = host.currentFrontier()
        val frozenPending: List<PendingRecord> = listOf(pendingAwait)
        val observedWindows = mutableListOf<List<AgentCommit>>()
        val codec = object : SwitchCodec {
            override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings): Boolean = false
            override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean {
                observedWindows += window
                return true
            }
        }
        val source = storage.getSettingsAt(frozenFrontier.mainTrackIndex)
        val target = source.copy(cwd = CwdA, runner = AgentRunnerSettings.fresh(ProviderBConfig))
        suspend fun settle(commandId: String, replay: SwitchCodec) = oracleProtocol(replay).reconfigure(
            ModelRequest(host, host, host), frozenFrontier, source, target, testPrefix(),
            frozenPending, listOf(settledAwait), resume = false, commandId = commandId,
        )

        // Revalidation runs after the prospective window is checked, before any write.
        val beforeRejectHead = storage.currentHead()
        val rejected = settle("reject", object : SwitchCodec by codec {
            override suspend fun prepare(
                source: KodexAgentSettings, target: KodexAgentSettings, frozen: FrozenSwitchWindow,
            ) = this
            override suspend fun revalidate() = throw SwitchContextUnavailable("acp rejected")
        })
        assertEquals(SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable, "acp rejected"), rejected)
        assertEquals(beforeRejectHead, storage.currentHead())
        assertEquals(listOf(user, settledAwait), observedWindows.single())

        // A side-track append invalidates replayThrough without moving the main frontier.
        val drifted = settle("drift", object : SwitchCodec by codec {
            override suspend fun prepare(
                source: KodexAgentSettings, target: KodexAgentSettings, frozen: FrozenSwitchWindow,
            ) = this
            override suspend fun revalidate() {
                // Simulate concurrent non-main-track append advancing head past replayThrough.
                storage.appendProgressNoteIfAt(
                    frozenFrontier.revertClock,
                    frozenFrontier.turnClock,
                    "concurrent progress",
                    "control:concurrent-progress",
                    OracleTimestamp,
                )
            }
        })
        val driftRejected = assertIs<SwitchLlmResult.Rejected>(drifted)
        assertEquals(SwitchLlmRejection.FrontierChanged, driftRejected.reason)
        assertEquals(frozenFrontier, host.currentFrontier())
        assertEquals(source, storage.getSettingsAt(storage.currentHead().headIndex))
        assertEquals(AgentState.AwaitPending(listOf(pendingAwait)), storage.testState())

        // 3. Matching frontier + expectedPending commits atomically in a single group without forging Completed.Success.
        val applied = assertIs<SwitchLlmResult.Applied>(settle("apply", codec))
        assertFalse(applied.continuationReused)
        val group = storage.groupAt(applied.commitIndex)
        assertEquals(Snapshot.PendingTools(emptyList()), group[0])
        assertEquals(settledAwait, group[1])
        assertEquals(ProviderBConfig, assertIs<KodexAgentSettings>(group[2]).runner.providerConfig)
        assertEquals(3, group.size)
        assertEquals(AgentState.ToolCompleted, storage.testState())
    }

    test("switch applies its settings and resume together and rejects stale requests without changing the head") {
        val storage = testStateStorage()
        val host = TestTurnOwner(storage).also { it.acquire() }
        val frontier = host.currentFrontier()
        val source = storage.getSettingsAt(frontier.mainTrackIndex)
        val target = source.copy(cwd = CwdB, runner = AgentRunnerSettings.fresh(AcpConfig1))
        suspend fun resumeAt(position: MainTrackFrontier, commandId: String) =
            oracleProtocol(AcpSwitchCodec).reconfigure(
                ModelRequest(host, host, host), position, source, target, testPrefix(),
                emptyList(), emptyList(), resume = true, commandId = commandId,
            )
        val applied = assertIs<SwitchLlmResult.Applied>(resumeAt(frontier, "resume"))
        assertFalse(applied.continuationReused)
        val group = storage.groupAt(applied.commitIndex)
        assertEquals(CwdB, assertIs<KodexAgentSettings>(group.first()).cwd)
        assertEquals(listOf(Resume()), group.drop(1))
        val before = storage.currentHead()
        val stale = host.currentFrontier().copy(revertClock = RevertClock(before.revertClock.value + 1))
        assertFailsWith<RevertClockMismatchException> { resumeAt(stale, "stale") }
        assertEquals(before, storage.currentHead())
    }
}
