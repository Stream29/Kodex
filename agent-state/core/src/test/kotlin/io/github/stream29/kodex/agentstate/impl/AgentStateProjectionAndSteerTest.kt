package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.time.Instant

val agentStateProjectionAndSteerTest by testSuite {
    test("state does not start a turn or permit turn transitions without ownership") {
        val storage = testStateStorage()
        val before = storage.currentMainTrackFrontier()
        val state = KodexAgentState(storage, { _, _ -> error("Unexpected answer") })

        assertEquals(before, storage.currentMainTrackFrontier())
        assertFailsWith<IllegalStateException> { state.consumeSteer(listOf(testUserMessage("Unowned."))) }
        assertFailsWith<IllegalStateException> { state.clearPending(includeAwaits = true) }
        assertEquals(before, storage.currentMainTrackFrontier())
        assertEquals(AgentState.Empty, state.storage.testState())
    }

    test("initialization and later failed batches preserve the durable phase and committed history") {
        val storage = InMemoryKodexAgentStorage.empty()
        assertEquals(-1, storage.currentHead().headIndex)
        assertEquals(AgentState.Empty, storage.testState())

        storage.initialize(testResponsesSettings())
        assertEquals(0, storage.currentHead().headIndex)
        assertEquals(AgentState.Empty, storage.testState())
        val saved = testUserMessage("persisted")
        val at = storage.appendTestCommits(saved)
        val settings = storage.getSettingsAt(at)
        assertFailsWith<IllegalArgumentException> {
            storage.appendTestCommits(testUserMessage("not persisted"), settings, settings)
        }

        assertEquals(at, storage.currentHead().headIndex)
        assertEquals(AgentState.UserMessage, storage.testState())
        assertEquals(listOf(saved), storage.groupAt(at))
    }

    test("competing fenced writes cannot publish a stale batch") {
        val storage = testStateStorage()
        val captured = storage.currentMainTrackFrontier()
        val first = testUserMessage("wins")
        val at = storage.appendTestCommits(first)

        assertFailsWith<MainTrackFrontierMismatchException> {
            storage.commitIfAt(
                captured.revertClock,
                captured.turnClock,
                captured.mainTrackIndex,
                listOf(testUserMessage("must not be written"), testAssistantMessage("must not be written")),
            )
        }
        assertEquals(at, storage.currentHead().headIndex)
        assertEquals(listOf(first), storage.groupAt(at))
        assertEquals(AgentState.UserMessage, storage.testState())
    }

    test("sparse phase projection skips observational entries without enumerating history") {
        val source = testStateStorage()
        val userAt = source.appendTestCommits(testUserMessage("Question"))
        source.appendTestCommits(StableRetry(1, "retry"), LlmRequestMeta.Usage(42))
        val observed = object : MutableKodexAgentStorage by source {
            override suspend fun getFirstCommitsIn(
                range: IntRange,
                types: Set<AgentCommitType>,
                limit: Int,
                expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> = error("Phase projection must not scan from the start")

            override suspend fun getLastCommitsIn(
                range: IntRange,
                types: Set<AgentCommitType>,
                limit: Int,
                expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> {
                assertEquals(1, limit)
                return source.getLastCommitsIn(range, types, limit, expectedRevertClock)
            }
        }
        assertEquals(AgentState.UserMessage, observed.testState())
        val compacted = source.appendTestCommits(StableContextCompaction(encryptedContent = "compact"))
        source.appendTestCommits(StableRetry(2, "observation"))
        assertEquals(AgentState.Compacted, observed.testState())
        source.appendTestCommits(StableError("terminal failure"))
        assertEquals(AgentState.Error, observed.testState())
        assertEquals(AgentState.UserMessage, observed.getStateAt(source.currentHead().revertClock, userAt))
        assertEquals(AgentState.Compacted, observed.getStateAt(source.currentHead().revertClock, compacted))
    }

    test("phase projection uses the latest state-bearing row, including ordinal ties") {
        val storage = testStateStorage()
        val question = storage.appendTestCommits(testUserMessage("Question"))
        val tool = testCompletedTool(testFunctionCall("lookup", "call-1"), "done")
        val toolAt = storage.appendTestCommits(StableDeveloperMessage(listOf(ContentItem.InputText("Context"))), tool)
        val compactAt = storage.appendTestCommits(StableContextCompaction(encryptedContent = "compact"), StableRetry(1, "observation"))
        val errorAt = storage.appendTestCommits(StableContextCompaction(encryptedContent = "compact2"), StableError("failure"))
        val clock = storage.currentHead().revertClock

        assertEquals(AgentState.UserMessage, storage.getStateAt(clock, question))
        assertEquals(AgentState.ToolCompleted, storage.getStateAt(clock, toolAt))
        assertEquals(AgentState.Compacted, storage.getStateAt(clock, compactAt))
        assertEquals(AgentState.Error, storage.getStateAt(clock, errorAt))
    }

    test("imported fork history reconstructs final assistant state with sparse indexes") {
        val storage = testStateStorage()
        val question = testUserMessage("Question")
        val answer = testAssistantMessage("Answer")
        val fork = InMemoryKodexAgentStorage.importCommits(
            null,
            storage.getCommitExact(0) + listOf(
                IndexedAgentCommit(2, question, Instant.DISTANT_PAST),
                IndexedAgentCommit(3, answer, Instant.DISTANT_PAST),
            ),
        )

        assertEquals(AgentState.AssistantFinal, fork.testState())
        val rows = fork.getCommitsIn(0..3, AgentCommitType.IndexTypes)
        assertEquals(listOf(2, 3), rows.map { it.index })
        assertEquals(listOf(question, answer), rows.map { it.commit })
    }

    test("completed hosted tools reconstruct the requestable ToolCompleted phase") {
        val completed = listOf(
            StableServerToolSearch(testSearchCall().copy(id = ResponseItemId("search_call"), status = "completed"), testSearchOutput()),
            StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed")),
            StableImageGenerationCall(ResponseItem.ImageGenerationCall(id = ResponseItemId("img_1"), status = "completed", result = "b64")),
        )
        for (event in completed) {
            val storage = testStateStorage()
            storage.appendTestCommits(testUserMessage("Search or generate."))
            storage.appendTestCommits(event)
            assertEquals(AgentState.ToolCompleted, storage.reopen().testState())
        }
    }

    test("claimed user, developer and assistant inputs are stable and preserve batch order") {
        val storage = testStateStorage()
        val question = testUserMessage("Implement.")
        val developer = StableDeveloperMessage(listOf(ContentItem.InputText("Host context.")))
        val answer = testAssistantMessage("Prior answer.")
        mockOpenAiClient().use { client ->
            val execution = testResponsesExecution(client, storage)
            val firstAt = execution.state.consumeSteer(listOf(question))
            val nextAt = execution.state.consumeSteer(listOf(developer, answer))
            assertEquals(firstAt + 1, nextAt)
            assertEquals(listOf(question), storage.groupAt(firstAt))
            assertEquals(listOf(developer, answer), storage.groupAt(nextAt))
        }
        assertEquals(emptyList(), storage.recordsOf(AgentCommitType.UnstableSnapshot))
        assertEquals(AgentState.AssistantFinal, storage.testState())
    }

    test("claimed agent messages restore requestable user phase on the live and imported history") {
        val storage = testStateStorage()
        val event = StableAgentMessage("/root", "/root/review", listOf(AgentMessageInputContent.InputText("Review this.")))
        mockOpenAiClient().use { client ->
            val execution = testResponsesExecution(client, storage)
            assertEquals(listOf(event), storage.groupAt(execution.state.consumeSteer(listOf(event))))
        }
        assertEquals(AgentState.UserMessage, storage.testState())
        assertEquals(AgentState.UserMessage, storage.reopen().testState())
    }

    test("a user message after a final assistant rotates request turn identity only once") {
        val storage = testStateStorage()
        mockOpenAiClient().use { client ->
            val execution = testResponsesExecution(client, storage)
            val first = testUserMessage("First.")
            val second = testUserMessage("Second.")
            val firstAt = execution.state.consumeSteer(listOf(first))
            val finalAt = storage.appendTestCommits(testAssistantMessage("Final."))
            val initial = storage.getSettingsAt(firstAt)
            val turnClock = storage.currentMainTrackFrontier().turnClock
            val secondAt = execution.state.consumeSteer(listOf(second))
            val rotated = storage.getSettingsAt(secondAt)

            assertEquals(finalAt + 1, secondAt)
            assertEquals(listOf(first), storage.groupAt(firstAt))
            assertEquals(listOf(rotated, second), storage.groupAt(secondAt))
            assertNotEquals(initial.turnId, rotated.turnId)
            assertEquals(initial.copy(turnId = rotated.turnId), rotated)
            assertEquals(turnClock, storage.currentMainTrackFrontier().turnClock)
            assertEquals(AgentState.UserMessage, storage.testState())

            val third = testUserMessage("Third.")
            val thirdAt = execution.state.consumeSteer(listOf(third))
            assertEquals(rotated, storage.getSettingsAt(thirdAt))
            assertEquals(listOf(third), storage.groupAt(thirdAt))
        }
    }

    test("a terminal-exit steer batch opens one request turn and restores user phase on reload") {
        val storage = testStateStorage()
        mockOpenAiClient().use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(testUserMessage("Start.")))
            val finalAt = storage.appendTestCommits(testAssistantMessage("Final."))
            assertEquals(AgentState.AssistantFinal, storage.testState())
            val before = storage.getSettingsAt(finalAt)
            val first = StableTerminalExitedEvent(sessionId = 7, name = "build", command = "make", exitCode = 0)
            val second = first.copy(sessionId = 8)

            val at = execution.state.consumeSteer(listOf(first, second))
            val after = storage.getSettingsAt(at)
            assertEquals(finalAt + 1, at)
            assertEquals(listOf(after, first, second), storage.groupAt(at))
            assertNotEquals(before.turnId, after.turnId)
            assertEquals(before.copy(turnId = after.turnId), after)
            assertEquals(AgentState.UserMessage, storage.testState())
            assertEquals(AgentState.UserMessage, storage.reopen().testState())
        }
    }
}
