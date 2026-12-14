package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.canCompactFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.canResumeFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.errorPredecessorAt
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import kotlin.test.*
import kotlin.time.Instant

val agentStateBoundaryTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("narrow-read spies: sparse getStateAt and bounded O(1) errorPredecessorAt") {
        val source = testStateStorage()
        val userAt = source.appendTestCommits(testUserMessage("Question"))
        source.appendTestCommits(StableRetry(1, "retry"), LlmRequestMeta.Usage(42))
        val sparseSpy = object : MutableKodexAgentStorage by source {
            override suspend fun getFirstCommitsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?) =
                error("Phase projection must not scan from the start")
            override suspend fun getLastCommitsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?): List<IndexedAgentCommit> {
                assertEquals(1, limit)
                return source.getLastCommitsIn(range, types, limit, expectedRevertClock)
            }
        }
        assertEquals(AgentState.UserMessage, sparseSpy.testState())
        val compactedAt = source.appendTestCommits(StableContextCompaction(encryptedContent = "compact"))
        source.appendTestCommits(StableRetry(2, "observation"))
        assertEquals(AgentState.Compacted, sparseSpy.testState())
        source.appendTestCommits(StableError("terminal failure"))
        assertEquals(AgentState.Error, sparseSpy.testState())
        val clock = source.currentHead().revertClock
        assertEquals(AgentState.UserMessage, sparseSpy.getStateAt(clock, userAt))
        assertEquals(AgentState.Compacted, sparseSpy.getStateAt(clock, compactedAt))

        val emptyError = testStateStorage()
        val emptyClock = emptyError.currentHead().revertClock
        assertEquals(AgentState.Empty, emptyError.errorPredecessorAt(emptyClock, -1))
        val emptyErrorAt = emptyError.appendTestCommits(StableError("empty error"))
        emptyError.appendTestCommits(StableSubagentCreatedEvent(AgentId(77), "child", "work"))
        val emptyPred = emptyError.errorPredecessorAt(emptyClock, emptyErrorAt)
        assertEquals(AgentState.Empty, emptyPred)
        assertFalse(emptyPred.canResumeFromErrorPredecessor)
        assertFalse(emptyPred.canCompactFromErrorPredecessor)

        val timeline = testStateStorage()
        val tClock = timeline.currentHead().revertClock
        timeline.appendTestCommits(testUserMessage("q1"))
        val finalAt = timeline.appendTestCommits(testAssistantMessage("final"))
        val finalErr1 = timeline.appendTestCommits(StableError("after final 1"))
        val finalErr2 = timeline.appendTestCommits(StableError("after final 2"))
        val positions = listOf(
            timeline.appendTestCommits(testUserMessage("q2")) to AgentState.UserMessage,
            timeline.appendTestCommits(StableError("after q2")) to AgentState.UserMessage,
            timeline.appendTestCommits(StableAssistantMessage(listOf(ContentItem.OutputText("c")), phase = MessagePhase.Commentary)) to AgentState.AssistantCommentary,
            timeline.appendTestCommits(StableError("after commentary")) to AgentState.AssistantCommentary,
            timeline.appendTestCommits(StablePlanUpdate("plan-err", arguments = UpdatePlanArgs(plan = emptyList()))) to AgentState.ToolCompleted,
            timeline.appendTestCommits(StableError("after tool")) to AgentState.ToolCompleted,
            timeline.appendTestCommits(StableSummaryCompaction("summary")) to AgentState.Compacted,
            timeline.appendTestCommits(StableError("after summary")) to AgentState.Compacted,
            timeline.appendTestCommits(StableContextCompaction(encryptedContent = "opaque")) to AgentState.Compacted,
            timeline.appendTestCommits(StableError("after native")) to AgentState.Compacted,
        )
        timeline.appendTestCommits(StableRetry(1, "obs"))

        var maxBound = -1
        val boundedSpy = object : MutableKodexAgentStorage by timeline {
            override suspend fun getLastCommitsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?): List<IndexedAgentCommit> {
                assertEquals(1, limit)
                assertFalse(AgentCommitType.Error in types)
                assertEquals(0, range.first)
                assertTrue(range.last <= maxBound, "bounded to $maxBound, got $range")
                return timeline.getLastCommitsIn(range, types, limit, expectedRevertClock)
            }
        }
        for (pos in listOf(finalAt, finalErr1, finalErr2)) {
            maxBound = pos
            val pred = boundedSpy.errorPredecessorAt(tClock, pos)
            assertEquals(AgentState.AssistantFinal, pred)
            assertFalse(pred.canResumeFromErrorPredecessor)
            assertTrue(pred.canCompactFromErrorPredecessor)
        }
        for ((pos, expected) in positions) {
            maxBound = pos
            val pred = boundedSpy.errorPredecessorAt(tClock, pos)
            assertEquals(expected, pred, "at pos=$pos")
            assertTrue(pred.canResumeFromErrorPredecessor && pred.canCompactFromErrorPredecessor)
        }
        assertFailsWith<RevertClockMismatchException> { timeline.errorPredecessorAt(RevertClock(tClock.value + 1L), finalErr2) }
    }

    test("storage batch atomicity, ordinal ties, sparse fork import, and reopened hosted tool phases") {
        val storage = InMemoryKodexAgentStorage.empty()
        assertEquals(-1, storage.currentHead().headIndex)
        storage.initialize(testResponsesSettings())
        val saved = testUserMessage("persisted")
        val at = storage.appendTestCommits(saved)
        val settings = storage.getSettingsAt(at)
        assertFailsWith<IllegalArgumentException> { storage.appendTestCommits(testUserMessage("not persisted"), settings, settings) }
        assertEquals(at, storage.currentHead().headIndex)
        assertEquals(listOf(saved), storage.groupAt(at))

        val tool = testCompletedTool(testFunctionCall("lookup", "call-1"), "done")
        val toolAt = storage.appendTestCommits(StableDeveloperMessage(listOf(ContentItem.InputText("Context"))), tool)
        val compactAt = storage.appendTestCommits(StableContextCompaction(encryptedContent = "c1"), StableRetry(1, "obs"))
        val errorAt = storage.appendTestCommits(StableContextCompaction(encryptedContent = "c2"), StableError("fail"))
        val clock = storage.currentHead().revertClock
        assertEquals(AgentState.ToolCompleted, storage.getStateAt(clock, toolAt))
        assertEquals(AgentState.Compacted, storage.getStateAt(clock, compactAt))
        assertEquals(AgentState.Error, storage.getStateAt(clock, errorAt))

        val q = testUserMessage("Question")
        val a = testAssistantMessage("Answer")
        val fork = InMemoryKodexAgentStorage.importCommits(
            null,
            testStateStorage().getCommitExact(0) + listOf(IndexedAgentCommit(2, q, Instant.DISTANT_PAST), IndexedAgentCommit(3, a, Instant.DISTANT_PAST)),
        )
        assertEquals(AgentState.AssistantFinal, fork.testState())
        val rows = fork.getCommitsIn(0..3, AgentCommitType.IndexTypes)
        assertEquals(listOf(2, 3), rows.map { it.index })
        assertEquals(listOf(q, a), rows.map { it.commit })

        for (event in listOf<AgentCommit>(
            StableServerToolSearch(testSearchCall().copy(id = ResponseItemId("search_call"), status = "completed"), testSearchOutput()),
            StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed")),
            StableImageGenerationCall(ResponseItem.ImageGenerationCall(id = ResponseItemId("img_1"), status = "completed", result = "b64")),
        )) {
            val s = testStateStorage()
            s.appendTestCommits(testUserMessage("Hosted"), event)
            assertEquals(AgentState.ToolCompleted, s.reopen().testState())
        }
    }

    test("consumeSteer enforces ownership, works providerless, preserves batch order, and rotates turnId once after final") {
        val unownedStorage = testStateStorage()
        val unowned = KodexAgentState(unownedStorage, { _, _ -> error("Unexpected answer") })
        assertFalse(unowned is AgentLlmProvider)
        assertFailsWith<IllegalStateException> { unowned.consumeSteer(listOf(testUserMessage("Unowned."))) }

        val provLessStorage = testStateStorage()
        val provLessHost = TestProviderHost(provLessStorage).also { it.acquire() }
        val provLess = KodexAgentState(provLessStorage, { id, ans -> provLessStorage.answerAskUser(id, ans) }, AgentStateExecution(null, provLessHost))
        val provLessMsg = testUserMessage("providerless steer")
        assertEquals(listOf(provLessMsg), provLessStorage.groupAt(provLess.consumeSteer(listOf(provLessMsg))))

        val storage = testStateStorage()
        withTestExecution(storage) {
            val first = testUserMessage("First.")
            val dev = StableDeveloperMessage(listOf(ContentItem.InputText("Host context.")))
            val ans = testAssistantMessage("Final.")
            val firstAt = state.consumeSteer(listOf(first))
            val nextAt = state.consumeSteer(listOf(dev, ans))
            assertEquals(listOf(dev, ans), storage.groupAt(nextAt))
            assertEquals(emptyList(), storage.recordsOf(AgentCommitType.UnstableSnapshot))
            assertEquals(AgentState.AssistantFinal, storage.testState())

            val initial = storage.getSettingsAt(nextAt)
            val turnClock = storage.currentMainTrackFrontier().turnClock
            val second = testUserMessage("Second.")
            val rotatedAt = state.consumeSteer(listOf(second))
            val rotated = storage.getSettingsAt(rotatedAt)
            assertEquals(listOf(rotated, second), storage.groupAt(rotatedAt))
            assertNotEquals(initial.turnId, rotated.turnId)
            assertEquals(initial.copy(turnId = rotated.turnId), rotated)
            assertEquals(turnClock, storage.currentMainTrackFrontier().turnClock)
            assertEquals(rotatedAt, state.consumeSteer(emptyList()))
            assertEquals(rotated, storage.getSettingsAt(state.consumeSteer(listOf(testUserMessage("Third.")))))

            val final2At = storage.appendTestCommits(testAssistantMessage("Final 2."))
            val beforeExit = storage.getSettingsAt(final2At)
            val exit1 = StableTerminalExitedEvent(sessionId = 7, name = "build", command = "make", exitCode = 0)
            val exit2 = exit1.copy(sessionId = 8)
            val exitAt = state.consumeSteer(listOf(exit1, exit2))
            val afterExit = storage.getSettingsAt(exitAt)
            assertEquals(listOf(afterExit, exit1, exit2), storage.groupAt(exitAt))
            assertNotEquals(beforeExit.turnId, afterExit.turnId)
            assertEquals(AgentState.UserMessage, storage.reopen().testState())

            val agentMsg = StableAgentMessage("/root", "/root/review", listOf(AgentMessageInputContent.InputText("Review.")))
            assertEquals(listOf(agentMsg), storage.groupAt(state.consumeSteer(listOf(agentMsg))))
            assertEquals(AgentState.UserMessage, storage.reopen().testState())

            storage.beginTurn()
            val headBeforeStale = storage.latestIndex()
            assertFailsWith<IllegalStateException> { state.consumeSteer(listOf(second)) }
            assertEquals(headBeforeStale, storage.latestIndex())
            assertEquals(firstAt + 1, nextAt)
        }
    }

    test("unclosed streaming response blocks completeToolCall; clearPending is idempotent; continuation vs full tool replay") {
        withTimeout(5_000) {
            coroutineScope {
                val storage = testStateStorage()
                val call = testFunctionCall("echo", "call_queued")
                val emitted = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                withTestExecution(storage, mock = {
                    createResponse {
                        flow {
                            emit(ResponsesStreamEvent.OutputItemDone(0, call))
                            emitted.complete(Unit)
                            release.await()
                            emit(ResponsesStreamEvent.Completed(Response(id = "response_queued", endTurn = false)))
                        }
                    }
                }) {
                    val at = state.consumeSteer(listOf(testUserMessage("Queue tool.")))
                    val response = async { request() }
                    val completed = testCompletedTool(call, "queued result")
                    try {
                        emitted.await()
                        assertFailsWith<IllegalArgumentException> { state.completeToolCall(completed) }
                        assertEquals(at, storage.currentHead().headIndex)
                        assertEquals(AgentState.UserMessage, storage.testState())
                    } finally {
                        release.complete(Unit)
                    }
                    assertEquals(RequestFinish.Continue, response.await())
                    assertEquals(listOf(testPendingTool(call)), storage.getUnstableAtOrNull(at + 1))
                    assertEquals(listOf(UnstableSnapshot(emptyList()), completed), storage.groupAt(state.completeToolCall(completed)))
                    assertEquals(AgentState.ToolCompleted, storage.testState())
                    assertEquals(storage.latestIndex(), state.clearPending(includeAwaits = true) { error("Already cleared") })
                }
            }
        }

        for (responseId in listOf("response_1", "")) {
            val s = testStateStorage()
            val call = testFunctionCall("echo", "call_1")
            val completed = testCompletedTool(call, "result")
            val question = testUserMessage("Run.")
            val requests = mutableListOf<ResponsesApiRequest>()
            withTestExecution(s, storeResponses = true, mock = {
                createResponse { req ->
                    requests += req
                    if (requests.size == 1) flowOf(ResponsesStreamEvent.OutputItemDone(0, call), ResponsesStreamEvent.Completed(Response(id = responseId, endTurn = false)))
                    else flowOf(ResponsesStreamEvent.Completed(Response(id = "response_2", output = testAssistantMessage("Finished.").toResponseHistoryItems(), endTurn = true)))
                }
            }) {
                state.consumeSteer(listOf(question))
                assertEquals(RequestFinish.Continue, request())
                state.completeToolCall(completed)
                assertEquals(RequestFinish.Finish, request())
            }
            val replay = requests[1]
            assertEquals(responseId.takeIf(String::isNotEmpty), replay.previousResponseId)
            val completion = completed.toResponseHistoryItems()
            if (responseId.isEmpty()) {
                assertEquals(question.toResponseHistoryItems() + completion, replay.input.withoutRenderedPrefix())
            } else {
                assertEquals(completion.filterIsInstance<ResponseItem.ToolCallOutput>(), replay.input)
            }
        }
    }

    test("hosted server tool search commits paired event and rejects unpaired call without publishing partial history") {
        val paired = testStateStorage()
        val call = testSearchCall().copy(id = ResponseItemId("search_call"), status = "completed")
        val output = testSearchOutput()
        val answer = testAssistantMessage("No tool found.")
        withTestExecution(paired, mock = {
            createResponse {
                flowOf(
                    ResponsesStreamEvent.OutputItemDone(0, call), ResponsesStreamEvent.OutputItemDone(1, output),
                    ResponsesStreamEvent.OutputItemDone(2, answer.toResponseHistoryItems().single()), ResponsesStreamEvent.Completed(Response(id = "r1")),
                )
            }
        }) {
            val at = state.consumeSteer(listOf(testUserMessage("Search tools.")))
            assertEquals(RequestFinish.Finish, request())
            assertEquals(listOf(StableServerToolSearch(call, output), answer), paired.groupAt(at + 1).take(2))
        }
        assertEquals(emptyList(), paired.recordsOf(AgentCommitType.UnstableSnapshot))
        assertEquals(AgentState.AssistantFinal, paired.testState())

        val unpaired = testStateStorage()
        val q = testUserMessage("Search tools.")
        withTestExecution(unpaired, mock = {
            createResponse {
                flowOf(
                    ResponsesStreamEvent.OutputItemDone(0, testAssistantMessage("Do not publish.").toResponseHistoryItems().single()),
                    ResponsesStreamEvent.OutputItemDone(1, testSearchCall()), ResponsesStreamEvent.Completed(Response(id = "r1")),
                )
            }
        }) {
            val at = state.consumeSteer(listOf(q))
            assertEquals("Server tool-search call completed without an output.", assertFailsWith<IllegalStateException> { request() }.message)
            assertEquals(at, unpaired.currentHead().headIndex)
            assertEquals(listOf(q), unpaired.activeMessageWindowAt(unpaired.currentHead().headIndex))
            assertEquals(emptyList(), unpaired.recordsOf(AgentCommitType.UnstableSnapshot))
        }
        assertEquals(AgentState.UserMessage, unpaired.testState())
    }
}
