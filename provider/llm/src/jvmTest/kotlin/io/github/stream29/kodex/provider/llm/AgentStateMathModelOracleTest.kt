package io.github.stream29.kodex.provider.llm

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.utils.testmodeldsl.stateMachineSuite
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

private fun oracleResponsesTarget(
    providerId: String,
    model: OpenAiModelId,
    contextWindow: Long = 16_384L,
    catalogIdentity: Any = Any(),
): ProviderExecutionTarget = ProviderExecutionTarget(
    providerId = providerId,
    target = ProviderTarget("https://gateway.invalid", "fixture", protocol = OpenAiResponsesProtocol.CodexApi),
    compactionMode = ResponsesCompactionMode.LocalSummary(),
    baseModels = listOf(
        ModelInfo(
            slug = model,
            displayName = model.value,
            contextWindow = contextWindow,
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "medium")),
        ),
    ),
    catalogIdentity = catalogIdentity,
)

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
                XaAction.Append(listOf(OracleInitialSettings, testCompactionPoint(active = listOf(testUserMessage("r"))), Continuation.Invalid("switch_llm"))),
                XaAction.Append(listOf(testUserMessage("u"))),
                XaAction.Append(listOf(OracleInitialSettings, testCompactionPoint(CompactionPoint.Summary("s"), active = listOf(testUserMessage("u"))), Continuation.Invalid("switch_llm"))),
                XaAction.Append(listOf(oracleCompletedTool(oraclePendingReadMedia(1)), OracleInitialSettings, testCompactionPoint(CompactionPoint.Handoff(1L, 0)), Continuation.Invalid("switch_llm"))),
            ),
        ),
        closeSut = {},
    )

    test("window planner chooses the first lossless local route across reuse, direct replay, and handoff cut") {
        val targetB = oracleResponsesTarget(ProviderBConfig.providerId, ProviderBConfig.model)
        val planner = createWindowPlanner(
            toolSpecs = emptyList(),
            providerResolver = { id -> targetB.takeIf { it.providerId == id } },
            geminiProviderResolver = { null },
        )

        // 1. Same-domain ACP with matching private cursor and empty settled work reuses continuation without cutting.
        val acpSource = OracleInitialSettings.copy(cwd = CwdA, runner = AgentRunnerSettings.fresh(AcpConfig1))
        val acpStorage = InMemoryKodexAgentStorage(acpSource, OracleAgentId)
        acpStorage.appendTestCommits(testUserMessage("task"))
        val acpOwner = TestTurnOwner(acpStorage).also { it.acquire() }
        val acpHead = assertNotNull(acpStorage.executionBoundary().head)
        val acpCursor = AcpSessionCursor(AcpConfig1.clientConfigId, CwdA, "sess-1", acpHead)
        val acpInput = acpOwner.modelInput(acpSource, acpCursor = acpCursor)
        val reused = assertIs<SwitchWindowPlan.Apply>(planner.planSwitch(OracleAgentId, acpSource, acpSource, acpInput))
        assertTrue(reused.continuationReused)
        assertNull(reused.checkpoint)
        assertEquals(acpSource.windowNumber, reused.nextSettings.windowNumber)

        // Settled tool invalidates ACP cursor reuse; direct replay wins when portable and within budget.
        val settledTool = oracleCompletedTool(oraclePendingReadMedia(1))
        val settledPlan = assertIs<SwitchWindowPlan.Apply>(
            planner.planSwitch(OracleAgentId, acpSource, acpSource, acpInput, settled = listOf(settledTool), interruptedPending = true),
        )
        assertFalse(settledPlan.continuationReused)
        assertNull(settledPlan.checkpoint)

        // 2. Replayable Responses window replays directly without cutting a checkpoint.
        val respStorage = InMemoryKodexAgentStorage(OracleInitialSettings, OracleAgentId)
        respStorage.appendTestCommits(testUserMessage("task"))
        val respOwner = TestTurnOwner(respStorage).also { it.acquire() }
        val respTarget = OracleInitialSettings.copy(cwd = CwdA, runner = AgentRunnerSettings.fresh(ProviderBConfig))
        val replayPlan = assertIs<SwitchWindowPlan.Apply>(
            planner.planSwitch(OracleAgentId, OracleInitialSettings, respTarget, respOwner.modelInput()),
        )
        assertFalse(replayPlan.continuationReused)
        assertNull(replayPlan.checkpoint)
        assertEquals(OracleInitialSettings.windowNumber, replayPlan.nextSettings.windowNumber)

        // 3. Unreplayable UnknownWork cuts a Handoff checkpoint and advances the window identity.
        respStorage.appendTestCommits(UnknownWork(JsonObject(emptyMap())))
        val cutInput = respOwner.modelInput()
        val cutHead = assertNotNull(cutInput.boundary.head)
        val cutPlan = assertIs<SwitchWindowPlan.Apply>(
            planner.planSwitch(OracleAgentId, OracleInitialSettings, respTarget, cutInput),
        )
        assertFalse(cutPlan.continuationReused)
        val cutCheckpoint = assertNotNull(cutPlan.checkpoint)
        assertEquals(CompactionPoint.Handoff(cutHead.commitIndex, cutHead.partIndex), cutCheckpoint.artifact)
        assertEquals(OracleInitialSettings.windowNumber + 1L, cutPlan.nextSettings.windowNumber)
        assertEquals(OracleInitialSettings.windowId, cutPlan.nextSettings.previousWindowId)
        assertNotEquals(OracleInitialSettings.windowId, cutPlan.nextSettings.windowId)
    }

    test("committing a switch handoff with resume=false preserves prior Failure, Success, UserMessage, and ToolCompleted states") {
        val targetB = oracleResponsesTarget(ProviderBConfig.providerId, ProviderBConfig.model)
        val planner = createWindowPlanner(
            toolSpecs = emptyList(),
            providerResolver = { id -> targetB.takeIf { it.providerId == id } },
            geminiProviderResolver = { null },
        )
        val baselines = listOf<Pair<AgentCommit, AgentState>>(
            Completed.Failure("prior failure") to AgentState.Completed.Failure("prior failure", cancelled = false),
            Completed.Success to AgentState.Completed.Success,
            testUserMessage("waiting user turn") to AgentState.UserMessage,
            oracleCompletedTool(oraclePendingReadMedia(1)) to AgentState.ToolCompleted,
        )
        for ((baseline, expectedState) in baselines) {
            val storage = InMemoryKodexAgentStorage(OracleInitialSettings, OracleAgentId)
            val host = TestTurnOwner(storage).also { it.acquire() }
            storage.appendTestCommits(UnknownWork(JsonObject(emptyMap())))
            storage.appendTestCommits(baseline)
            val frontier = host.currentFrontier()
            val source = storage.getSettingsAt(frontier.mainTrackIndex)
            val target = source.copy(cwd = CwdA, runner = AgentRunnerSettings.fresh(ProviderBConfig))
            val input = host.modelInput(source)
            val head = assertNotNull(input.boundary.head)
            val plan = assertIs<SwitchWindowPlan.Apply>(planner.planSwitch(OracleAgentId, source, target, input))
            assertFalse(plan.continuationReused)
            val checkpoint = assertNotNull(plan.checkpoint)
            val commitIndex = host.commit(frontier, listOf(plan.nextSettings, checkpoint))
            val group = storage.groupAt(commitIndex)
            assertEquals(2, group.size)
            val writtenSettings = assertIs<KodexAgentSettings>(group[0])
            assertEquals(target.cwd, writtenSettings.cwd)
            assertEquals(target.runner, writtenSettings.runner)
            assertEquals(source.windowNumber + 1L, writtenSettings.windowNumber)
            assertEquals(source.windowId, writtenSettings.previousWindowId)
            assertNotEquals(source.windowId, writtenSettings.windowId)
            assertEquals(CompactionPoint.Handoff(head.commitIndex, head.partIndex), assertIs<CompactionPoint>(group[1]).artifact)
            assertTrue(group.none { it is ArchivedLog.SwitchEvidence || it is Completed.Success || it is Resume })
            assertEquals(expectedState, storage.testState())
        }
    }

    test("switch planning rejects unavailable or insufficient targets and detects binding drift on revalidate") {
        var liveTarget: ProviderExecutionTarget? = oracleResponsesTarget(ProviderBConfig.providerId, ProviderBConfig.model)
        val planner = createWindowPlanner(
            toolSpecs = emptyList(),
            providerResolver = { id -> liveTarget?.takeIf { it.providerId == id } },
            geminiProviderResolver = { null },
        )
        val storage = InMemoryKodexAgentStorage(OracleInitialSettings, OracleAgentId)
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
        val frozenHead = storage.currentHead()
        val frozenPending: List<PendingRecord> = listOf(pendingAwait)
        val source = storage.getSettingsAt(frozenFrontier.mainTrackIndex)
        val target = source.copy(cwd = CwdA, runner = AgentRunnerSettings.fresh(ProviderBConfig))

        // 1. Unavailable target returns SwitchWindowPlan.Rejected(TargetUnavailable) without mutating storage.
        liveTarget = null
        val unavailable = assertIs<SwitchWindowPlan.Rejected>(
            planner.planSwitch(OracleAgentId, source, target, host.modelInput(source), settled = listOf(settledAwait), interruptedPending = true),
        )
        assertEquals(SwitchLlmRejection.TargetUnavailable.name, unavailable.code)
        assertTrue(unavailable.unavailable)
        assertEquals(frozenHead, storage.currentHead())

        // 2. Revalidate catches catalog drift after planning and before write.
        liveTarget = oracleResponsesTarget(ProviderBConfig.providerId, ProviderBConfig.model, catalogIdentity = Any())
        val planned = assertIs<SwitchWindowPlan.Apply>(
            planner.planSwitch(OracleAgentId, source, target, host.modelInput(source), settled = listOf(settledAwait), interruptedPending = true),
        )
        planned.revalidate()
        liveTarget = oracleResponsesTarget(ProviderBConfig.providerId, ProviderBConfig.model, catalogIdentity = Any())
        assertFailsWith<ProviderUnavailableException> { planned.revalidate() }
        assertEquals(frozenHead, storage.currentHead())

        // 3. A side-track progress append invalidates replayThrough without moving the main frontier or dropping pending.
        val replayThrough = storage.currentHead().headIndex
        storage.appendProgressNoteIfAt(
            frozenFrontier.revertClock,
            frozenFrontier.turnClock,
            "concurrent progress",
            "control:concurrent-progress",
            OracleTimestamp,
        )
        assertFailsWith<MainTrackFrontierMismatchException> {
            host.commit(
                frozenFrontier,
                listOf(Snapshot.PendingTools(emptyList()), settledAwait, planned.nextSettings),
                replayThrough = replayThrough,
                expectedPending = frozenPending,
            )
        }
        assertEquals(frozenFrontier, host.currentFrontier())
        assertEquals(source, storage.getSettingsAt(storage.currentHead().headIndex))
        assertEquals(AgentState.AwaitPending(listOf(pendingAwait)), storage.testState())

        // 4. Matching frontier + current replayThrough + expectedPending commits atomically without forging Completed.Success.
        val commitIndex = host.commit(
            frozenFrontier,
            listOf(Snapshot.PendingTools(emptyList()), settledAwait, planned.nextSettings),
            replayThrough = storage.currentHead().headIndex,
            expectedPending = frozenPending,
        )
        val group = storage.groupAt(commitIndex)
        assertEquals(Snapshot.PendingTools(emptyList()), group[0])
        assertEquals(settledAwait, group[1])
        assertEquals<RecordedLlmConfig>(
            Recorded.Current(ProviderBConfig),
            assertIs<KodexAgentSettings>(group[2]).runner.providerConfig,
        )
        assertEquals(3, group.size)
        assertEquals(AgentState.ToolCompleted, storage.testState())
    }

    test("switch applies its settings and resume together and rejects stale requests without changing the head") {
        val planner = createWindowPlanner(emptyList(), { null }, { null })
        val storage = InMemoryKodexAgentStorage(OracleInitialSettings, OracleAgentId)
        val host = TestTurnOwner(storage).also { it.acquire() }
        val frontier = host.currentFrontier()
        val source = storage.getSettingsAt(frontier.mainTrackIndex)
        val target = source.copy(cwd = CwdB, runner = AgentRunnerSettings.fresh(AcpConfig1))
        val plan = assertIs<SwitchWindowPlan.Apply>(planner.planSwitch(OracleAgentId, source, target, host.modelInput(source)))
        assertFalse(plan.continuationReused)
        assertNull(plan.checkpoint)
        val commitIndex = host.commit(frontier, listOf(plan.nextSettings, Resume()))
        val group = storage.groupAt(commitIndex)
        assertEquals(CwdB, assertIs<KodexAgentSettings>(group.first()).cwd)
        assertEquals(listOf(Resume()), group.drop(1))
        val before = storage.currentHead()
        val stale = host.currentFrontier().copy(revertClock = RevertClock(before.revertClock.value + 1))
        assertFailsWith<RevertClockMismatchException> { host.commit(stale, listOf(plan.nextSettings, Resume())) }
        assertEquals(before, storage.currentHead())
    }
}
