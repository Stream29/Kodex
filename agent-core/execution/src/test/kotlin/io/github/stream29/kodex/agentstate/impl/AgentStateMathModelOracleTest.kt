package io.github.stream29.kodex.agentstate.impl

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
            io.github.stream29.kodex.openai.OpenAiResponsesProtocol.Unknown,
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
            SwitchCommitPlan(listOf(settings, Resume()), continuationReused = false),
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

    test("switchLlm with resume=false preserves prior Failure, Success, UserMessage, and ToolCompleted states") {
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
            val host = TestProviderHost(storage).also { it.acquire() }
            storage.appendTestCommits(baseline)
            val request = SwitchLlmRequest(CwdA, ProviderBConfig, resume = false)
            val applied = assertIs<SwitchLlmResult.Applied>(host.switchLlm(request, codecWithHandoff))
            val group = storage.groupAt(applied.commitIndex)
            assertTrue(group.none { it is Completed.Success || it is Resume })
            assertTrue(group.any { it is CompactionPoint.Handoff })
            assertEquals(expectedState, storage.testState())
        }
    }

    test("switchLlm with frozenPending uses prospectiveWindow, rejects beforeCommit zero-write, and compensates on drift") {
        val storage = testStateStorage()
        val host = TestProviderHost(storage).also { it.acquire() }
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
        val request = SwitchLlmRequest(CwdA, ProviderBConfig, resume = false)

        // 1. beforeCommit rejection leaves storage completely untouched.
        val beforeRejectHead = storage.currentHead()
        val rejected = host.switchLlm(
            frozenFrontier = frozenFrontier,
            request = request,
            targetCodec = codec,
            commitPreparation = SwitchCommitPreparation { _, _, _, _ ->
                SwitchCommitPreparationResult.Rejected(SwitchLlmRejection.MigrationFailed, "acp rejected")
            },
            frozenPending = frozenPending,
            settled = listOf(settledAwait),
        )
        assertEquals(SwitchLlmResult.Rejected(SwitchLlmRejection.MigrationFailed, "acp rejected"), rejected)
        assertEquals(beforeRejectHead, storage.currentHead())
        assertEquals(listOf(user, settledAwait), observedWindows.single())

        // 2. Head drift during beforeCommit triggers MainTrackFrontierMismatchException and invokes onCommitFailed(false).
        val compensations = mutableListOf<Boolean>()
        val drifted = host.switchLlm(
            frozenFrontier = frozenFrontier,
            request = request,
            targetCodec = codec,
            commitPreparation = SwitchCommitPreparation { _, _, _, _ ->
                // Simulate concurrent non-main-track append advancing head past replayThrough.
                storage.appendProgressNoteIfAt(
                    frozenFrontier.revertClock,
                    frozenFrontier.turnClock,
                    "concurrent progress",
                    "control:concurrent-progress",
                    OracleTimestamp,
                )
                SwitchCommitPreparationResult.Ready { outcomeUnknown -> compensations += outcomeUnknown }
            },
            frozenPending = frozenPending,
            settled = listOf(settledAwait),
        )
        val driftRejected = assertIs<SwitchLlmResult.Rejected>(drifted)
        assertEquals(SwitchLlmRejection.FrontierChanged, driftRejected.reason)
        assertEquals(listOf(false), compensations)
        assertEquals(AgentState.AwaitPending(listOf(pendingAwait)), storage.testState())

        // 3. Matching frontier + expectedPending commits atomically in a single group without forging Completed.Success.
        val applied = assertIs<SwitchLlmResult.Applied>(
            host.switchLlm(
                frozenFrontier = host.currentFrontier(),
                request = request,
                targetCodec = codec,
                frozenPending = frozenPending,
                settled = listOf(settledAwait),
            ),
        )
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
        val host = TestProviderHost(storage).also { it.acquire() }
        val request = SwitchLlmRequest(CwdB, AcpConfig1, resume = true)
        val applied = assertIs<SwitchLlmResult.Applied>(host.switchLlm(request, acpSwitchCodec()))
        assertFalse(applied.continuationReused)
        val group = storage.groupAt(applied.commitIndex)
        assertEquals(CwdB, assertIs<KodexAgentSettings>(group.first()).cwd)
        assertEquals(listOf(Resume()), group.drop(1))
        val before = storage.currentHead()
        val stale = request.copy(expectedRevertClock = RevertClock(before.revertClock.value + 1))
        assertIs<SwitchLlmResult.Rejected>(host.switchLlm(stale, acpSwitchCodec()))
        assertEquals(before, storage.currentHead())
    }
}
