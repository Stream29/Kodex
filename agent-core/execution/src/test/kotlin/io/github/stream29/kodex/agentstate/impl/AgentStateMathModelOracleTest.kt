package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.openai.ResponseItem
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
        ),
        invariants = listOf({ model, sut -> assertEquals(model.observe().positions, sut.observe().positions) }),
        closeSut = {},
    )

    test("switching chooses the first lossless local route and persists a single lifecycle decision") {
        val settings = OracleInitialSettings
        val cursor = Continuation.Responses(ProviderAConfig.providerId, ProviderAConfig.model, CwdA, previousResponseId = "id")
        val through = HistoryPosition(4_294_967_300L, 3)
        val codec = ResponsesSwitchCodec({ _, _ -> 512L }, emptyList(), true, io.github.stream29.kodex.openai.OpenAiResponsesProtocol.Unknown)
        val message = testUserMessage("task")
        val progress = IndexEvent.NoSteer.ProgressNote("state", todo = emptyList())
        val secret = StableReasoning(ResponseItem.Reasoning(encryptedContent = "foreign"))
        val pair = testCompletedTool(testFunctionCall("lookup", "id"), "large")
        val cases = listOf(
            listOf(message) to null,
            listOf(message, secret) to CompactionPoint.Repaired(listOf(message)),
            listOf(message, progress, pair) to CompactionPoint.Pruned(listOf(message, progress)),
            listOf(testUserMessage("z".repeat(8096))) to CompactionPoint.Handoff(through.commitIndex, through.partIndex),
        )
        assertEquals(listOf(settings, Resume()), codec.switchCommits(settings, settings, listOf(message), through, cursor, true))
        for ((window, checkpoint) in cases) {
            val local = object : SwitchCodec by codec {
                override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean =
                    pair !in window && codec.canReplay(window, target)
            }
            assertEquals(listOfNotNull(settings, checkpoint, Continuation.Invalid("switch_llm"), Completed.Success),
                local.switchCommits(settings, settings, window, through, null, false))
        }
    }

    test("switch applies its settings and resume together and rejects stale requests without changing the head") {
        val storage = testStateStorage()
        val host = TestProviderHost(storage).also { it.acquire() }
        val request = SwitchLlmRequest(CwdB, AcpConfig1, resume = true)
        val applied = assertIs<SwitchLlmResult.Applied>(host.switchLlm(request, acpSwitchCodec()))
        val group = storage.groupAt(applied.commitIndex)
        assertEquals(CwdB, assertIs<KodexAgentSettings>(group.first()).cwd)
        assertEquals(listOf(Continuation.Invalid("switch_llm"), Resume()), group.drop(1))
        val before = storage.currentHead()
        val stale = request.copy(expectedRevertClock = RevertClock(before.revertClock.value + 1))
        assertIs<SwitchLlmResult.Rejected>(host.switchLlm(stale, acpSwitchCodec()))
        assertEquals(before, storage.currentHead())
    }
}
