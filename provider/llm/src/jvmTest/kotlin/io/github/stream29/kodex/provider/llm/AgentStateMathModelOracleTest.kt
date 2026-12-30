package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.provider.llm.acp.AcpSwitchCodec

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
        closeSut = {},
    )

    test("switching chooses the first lossless local route and persists a single lifecycle decision") {
        val settings = OracleInitialSettings
        val cursor = Continuation.Responses(ProviderAConfig.providerId, ProviderAConfig.model, CwdA, previousResponseId = "id")
        val acpCursor = Continuation.Acp("acp-1", CwdA, "sess-1", lastDispatchedCommitIndex = 7L)
        val through = HistoryPosition(4_294_967_300L, 3)
        val message = testUserMessage("task")
        val progress = IndexEvent.NoSteer.ProgressNote("state")
        val secret = StableReasoning(ResponseItem.Reasoning(encryptedContent = "foreign"))
        val pair = testCompletedTool(testFunctionCall("lookup", "id"), "large")
        val unsupported = testUserMessage("unsupported")
        val explicitHandoff = CompactionPoint.Handoff(through.commitIndex, through.partIndex)

        val defaultCodec = object : SwitchCodec {
            override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings) = false
            override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings) =
                window.all { it == message || it == progress }
        }
        var reuseReplacementCalls = 0
        val reuseCodec = object : SwitchCodec {
            override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings) = true
            override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings) = false
            override fun replacement(
                window: List<AgentCommit>,
                through: HistoryPosition,
                target: KodexAgentSettings,
                retainedItems: List<CompactionRetainedItem>,
            ): CompactionPoint {
                reuseReplacementCalls++
                return explicitHandoff
            }
        }
        var replacementCalls = 0
        val replacementCodec = object : SwitchCodec {
            override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings) = false
            override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings) = window == listOf(message)
            override fun replacement(
                window: List<AgentCommit>,
                through: HistoryPosition,
                target: KodexAgentSettings,
                retainedItems: List<CompactionRetainedItem>,
            ): CompactionPoint {
                replacementCalls++
                return explicitHandoff
            }
        }

        // 1. Valid continuation reuse wins without calling replacement or writing Invalid/CompactionPoint.
        val reusePlan = reuseCodec.switchPlan(settings, settings, listOf(unsupported), through, cursor)
        assertEquals(SwitchWindowKind.ReuseContinuation, reusePlan.kind)
        assertEquals(through, reusePlan.boundary)
        assertNull(reusePlan.checkpoint)
        assertEquals(
            SwitchCommitPlan(listOf(settings, Resume()), continuationReused = true),
            reuseCodec.switchCommits(settings, settings, listOf(unsupported), through, cursor, true),
        )
        assertEquals(
            SwitchCommitPlan(listOf(settings), continuationReused = true),
            reuseCodec.switchCommits(settings, settings, listOf(unsupported), through, cursor, false),
        )
        assertEquals(0, reuseReplacementCalls)

        // When reuse is invalidated after settlement, fall through to replacement and preserve ACP lastDispatchedCommitIndex.
        val settledPlan = reuseCodec.switchPlan(
            settings, settings, listOf(unsupported), through, acpCursor, continuationValidAfterSettlement = false,
        )
        assertEquals(SwitchWindowKind.FreshWindow(explicitHandoff), settledPlan.kind)
        assertEquals(through, settledPlan.boundary)
        assertEquals(explicitHandoff, settledPlan.checkpoint)
        assertEquals(1, reuseReplacementCalls)
        assertEquals(
            SwitchCommitPlan(listOf(settings, explicitHandoff, Continuation.Invalid("switch_llm", 7L)), continuationReused = false),
            reuseCodec.switchCommits(
                settings, settings, listOf(unsupported), through, acpCursor, false, continuationValidAfterSettlement = false,
            ),
        )

        // 2. Full replay wins over replacement without cutting a checkpoint.
        val replayPlan = replacementCodec.switchPlan(settings, settings, listOf(message), through, cursor)
        assertEquals(SwitchWindowKind.ReplayWindow, replayPlan.kind)
        assertEquals(through, replayPlan.boundary)
        assertNull(replayPlan.checkpoint)
        assertEquals(
            SwitchCommitPlan(listOf(settings, Continuation.Invalid("switch_llm"), Resume()), continuationReused = false),
            replacementCodec.switchCommits(settings, settings, listOf(message), through, cursor, true),
        )
        assertEquals(0, replacementCalls)

        // 3. A failed replay must leave a read-back anchor, never a bare cursor invalidation.
        val cases = listOf(
            listOf(message) to true,
            listOf(message, secret) to false,
            listOf(message, progress, pair) to false,
            listOf(unsupported) to false,
        )
        for ((window, replayable) in cases) {
            val plan = defaultCodec.switchPlan(settings, settings, window, through, null)
            assertEquals(through, plan.boundary)
            val expected = if (replayable) listOf<AgentCommit>(settings) else listOf(settings, explicitHandoff)
            assertEquals(if (replayable) null else explicitHandoff, plan.checkpoint)
            val withoutCursor = defaultCodec.switchCommits(settings, settings, window, through, null, false)
            assertEquals(SwitchCommitPlan(expected, continuationReused = false), withoutCursor)
            assertEquals(
                SwitchCommitPlan(expected + Continuation.Invalid("switch_llm") + Resume(), continuationReused = false),
                defaultCodec.switchCommits(settings, settings, window, through, cursor, true),
            )
        }

        // 4. Use the target codec's replacement when available.
        val replacePlan = replacementCodec.switchPlan(settings, settings, listOf(unsupported), through, cursor)
        assertEquals(SwitchWindowKind.FreshWindow(explicitHandoff), replacePlan.kind)
        assertEquals(through, replacePlan.boundary)
        assertEquals(explicitHandoff, replacePlan.checkpoint)
        assertEquals(1, replacementCalls)
        assertEquals(
            SwitchCommitPlan(listOf(settings, explicitHandoff, Continuation.Invalid("switch_llm")), continuationReused = false),
            replacementCodec.switchCommits(settings, settings, listOf(unsupported), through, cursor, false),
        )
        assertEquals(
            SwitchCommitPlan(listOf(settings, explicitHandoff, Resume()), continuationReused = false),
            replacementCodec.switchCommits(settings, settings, listOf(unsupported), through, null, true),
        )
    }

    test("reconfigure with resume=false preserves prior Failure, Success, UserMessage, and ToolCompleted states") {
        val defaultCodec = object : SwitchCodec {
            override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings): Boolean = false
            override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean = false
        }
        val explicitHandoffCodec = object : SwitchCodec {
            override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings): Boolean = false
            override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean = false
            override fun replacement(
                window: List<AgentCommit>,
                through: HistoryPosition,
                target: KodexAgentSettings,
                retainedItems: List<CompactionRetainedItem>,
            ): CompactionPoint = CompactionPoint.Handoff(through.commitIndex, through.partIndex)
        }
        val baselines = listOf<Pair<AgentCommit, AgentState>>(
            Completed.Failure("prior failure") to AgentState.Completed.Failure("prior failure", cancelled = false),
            Completed.Success to AgentState.Completed.Success,
            testUserMessage("waiting user turn") to AgentState.UserMessage,
            oracleCompletedTool(oraclePendingReadMedia(1)) to AgentState.ToolCompleted,
        )
        for ((baseline, expectedState) in baselines) {
            for (codec in listOf(defaultCodec, explicitHandoffCodec)) {
                val storage = testStateStorage()
                val host = TestTurnOwner(storage).also { it.acquire() }
                storage.appendTestCommits(baseline)
                val frontier = host.currentFrontier()
                val source = storage.getSettingsAt(frontier.mainTrackIndex)
                val target = source.copy(cwd = CwdA, runner = AgentRunnerSettings.fresh(ProviderBConfig))
                val applied = assertIs<SwitchLlmResult.Applied>(
                    oracleProtocol(codec).reconfigure(
                        ModelRequest(host, host, host), frontier, source, target,
                        testPrefix(), emptyList(), emptyList(), resume = false, commandId = "handoff",
                    ),
                )
                assertTrue(applied.compacted)
                assertFalse(applied.continuationReused)
                val group = storage.groupAt(applied.commitIndex)
                assertEquals(2, group.size)
                val writtenSettings = assertIs<KodexAgentSettings>(group[0])
                assertEquals(target.cwd, writtenSettings.cwd)
                assertEquals(target.runner, writtenSettings.runner)
                assertEquals(source.windowNumber + 1L, writtenSettings.windowNumber)
                assertEquals(source.windowId, writtenSettings.previousWindowId)
                assertNotEquals(source.windowId, writtenSettings.windowId)
                assertEquals(CompactionPoint.Handoff(frontier.mainTrackIndex, 0), group[1])
                assertTrue(group.none { it is ArchivedLog.SwitchEvidence || it is Completed.Success || it is Resume })
                assertEquals(expectedState, storage.testState())
            }
        }
    }

    test("an unconfirmed dispatch prevents replacement before settings or cursor invalidation") {
        val storage = testStateStorage()
        val host = TestTurnOwner(storage).also { it.acquire() }
        val cursor = Continuation.Responses(ProviderAConfig.providerId, ProviderAConfig.model, CwdA, previousResponseId = "id")
        storage.appendTestCommits(testUserMessage("pending"), cursor)
        storage.appendTestCommits(StableResponsesObservation(TokenCountDiagnostics(
            responses = ResponsesRequestDiagnostics("r", "codex", "2026-12-27T00:00:00Z", 1L, "OutcomeUnconfirmed", emptyList()),
        )))
        val before = storage.currentHead()
        val source = storage.getSettingsAt(before.headIndex)
        val codec = object : SwitchCodec {
            override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings) = false
            override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings) = false
        }
        val result = oracleProtocol(codec).reconfigure(
            host.modelRequest(), host.currentFrontier(), source, source.copy(runner = AgentRunnerSettings.fresh(ProviderBConfig)),
            testPrefix(), emptyList(), emptyList(), resume = true, commandId = "pending",
        )
        assertEquals(SwitchLlmRejection.InvalidState, assertIs<SwitchLlmResult.Rejected>(result).reason)
        assertEquals(before, storage.currentHead())
    }

    test("a lost append reply confirms only the submitted batch at the frozen head without a second append") {
        val storage = testStateStorage()
        val owner = TestTurnOwner(storage)
        val frontier = owner.acquire()
        val before = storage.currentHead()
        val source = storage.getSettingsAt(before.headIndex)
        val target = source.copy(runner = AgentRunnerSettings.fresh(ProviderBConfig))
        val codec = object : SwitchCodec {
            override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings) = false
            override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings) = true
        }
        val lostReply = object : RequestWrites by owner {
            override suspend fun commit(
                expected: MainTrackFrontier,
                commits: List<AgentCommit>,
                replayThrough: Long?,
                expectedPending: List<PendingRecord>?,
            ): Long {
                owner.commit(expected, commits, replayThrough, expectedPending)
                error("reply lost")
            }
        }
        val result = oracleProtocol(codec).reconfigure(
            ModelRequest(lostReply, owner, owner), frontier, source, target, testPrefix(),
            emptyList(), emptyList(), resume = false, commandId = "lost",
        )
        val index = assertIs<SwitchLlmResult.Applied>(result).commitIndex
        assertEquals(before.headIndex + 1, index)
        assertEquals(index, storage.currentHead().headIndex)
        assertEquals(listOf<AgentCommit>(target), storage.groupAt(index))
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
        assertTrue(listOf(user, settledAwait) in observedWindows)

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
        assertEquals<RecordedLlmConfig>(
            Recorded.Current(ProviderBConfig),
            assertIs<KodexAgentSettings>(group[2]).runner.providerConfig,
        )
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
