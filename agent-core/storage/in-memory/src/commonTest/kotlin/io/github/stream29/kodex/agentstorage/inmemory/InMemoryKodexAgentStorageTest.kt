package io.github.stream29.kodex.agentstorage.inmemory

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.appendCompaction
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrAfter
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private fun settings(model: String = "initial-model"): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd("test-env", "."),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId(model))),
    )

private fun storage(): InMemoryKodexAgentStorage = InMemoryKodexAgentStorage(settings())
private fun timestamp(seconds: Long): Instant = Instant.fromEpochSeconds(seconds)
private fun userMessage(text: String): StableUserMessage = StableUserMessage(listOf(ContentItem.InputText(text)))
private fun workEvent(status: String): StableWebSearchCall = StableWebSearchCall(ResponseItem.WebSearchCall(status = status))
private fun pendingTool(callId: String): PendingReadMedia =
    PendingReadMedia(callId = callId, arguments = ReadMediaToolArguments(path = "/work/$callId.png"))

private val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion(id = "q1", header = "Confirm", question = "Ship?")))
private val answer = RequestUserInputResponse(answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))

private suspend fun MutableKodexAgentStorage.append(
    frontier: MainTrackFrontier,
    vararg commits: AgentCommit,
    timestamp: Instant = Instant.DISTANT_PAST,
): Int = commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits.toList(), timestamp)

private suspend fun MutableKodexAgentStorage.append(vararg commits: AgentCommit): Int =
    append(currentMainTrackFrontier(), *commits)

val inMemoryKodexAgentStorageTest by testSuite {
    test("a persisted execution binding follows settings commits and revert") {
        val initial = settings()
        val provider = initial.runner.providerConfig
        val storage = InMemoryKodexAgentStorage.empty(AgentId(14), initial.cwd, provider)
        val handle = storage.withAccess(requireAccess = {})
        val head = handle.currentHead()
        assertEquals(-1, head.headIndex)
        assertEquals(initial.cwd to provider, handle.getExecutionBinding())
        handle.commitInitial(head.revertClock, listOf(initial), timestamp(1))
        val other = AgentCwd("other-env", "/other")
        handle.append(handle.currentMainTrackFrontier(), initial.copy(cwd = other), timestamp = timestamp(2))
        assertEquals(other to provider, storage.getExecutionBinding())
        assertEquals(1, storage.currentMainTrackFrontier().mainTrackIndex)
        val acp = AgentProviderConfig.Acp("acp-fixture")
        handle.append(initial.copy(cwd = other, runner = AgentRunnerSettings.fresh(acp)))
        assertEquals(other to acp, storage.getExecutionBinding())
        val firstRevert = handle.revertTo(head.revertClock, TurnClock(0), 1)
        assertEquals(other to provider, storage.getExecutionBinding())
        handle.revertTo(firstRevert.revertClock, TurnClock(0), 0)
        assertEquals(initial.cwd to provider, storage.getExecutionBinding())
    }

    test("initialization writes snapshot zero once without starting a turn") {
        val initialized = storage()
        assertNull(initialized.agentId)
        assertEquals(TimelineHead(RevertClock(1), 0), initialized.currentHead())
        assertEquals(MainTrackFrontier(RevertClock(1), TurnClock(0), 0), initialized.currentMainTrackFrontier())
        val initial = initialized.getSettingsAt(0)
        assertEquals(OpenAiModelId("initial-model"), (initial.runner as AgentRunnerSettings.Responses).providerConfig.model)
        assertTrue(initial.turnId.isNotEmpty())
        assertEquals(0L, initial.windowNumber)
        assertEquals(emptyList(), initialized.getCommitExact(0, AgentCommitType.IndexTypes))
        assertEquals(listOf(initial, LlmRequestMeta.Initialization(0L)), initialized.getCommitExact(0).map { it.commit })
        assertFailsWith<IllegalStateException> {
            initialized.commitInitial(RevertClock(1), listOf(settings()), timestamp(1))
        }
        val empty = InMemoryKodexAgentStorage.empty()
        assertFailsWith<RevertClockMismatchException> {
            empty.commitInitial(RevertClock(0), listOf(settings()), timestamp(1))
        }
        assertEquals(-1, empty.latestIndex())
    }

    test("type filtering precedes distinct group pagination without changing ordinals") {
        val storage = storage()
        val first = workEvent("first")
        val second = workEvent("second")
        val third = workEvent("third")
        val newest = workEvent("newest")
        val message = userMessage("between work rows")
        storage.append(storage.currentMainTrackFrontier(), first, message, second, timestamp = timestamp(4))
        storage.append(userMessage("nonmatching group"))
        storage.append(storage.currentMainTrackFrontier(), third, newest, timestamp = timestamp(3))

        val work = AgentCommitType.WorkTypes
        val firstGroup = listOf(IndexedAgentCommit(1, first, timestamp(4), 0), IndexedAgentCommit(1, second, timestamp(4), 2))
        val lastGroup = listOf(IndexedAgentCommit(3, third, timestamp(3), 0), IndexedAgentCommit(3, newest, timestamp(3), 1))
        assertEquals(listOf(first, message, second), storage.getCommitExact(1).map { it.commit })
        assertEquals(firstGroup, storage.getFirstCommitsIn(0..3, work, limit = 1))
        assertEquals(lastGroup, storage.getLastCommitsIn(0..Int.MAX_VALUE, work, limit = 1))
        assertEquals(firstGroup + lastGroup, storage.getLastCommitsIn(0..3, work, limit = 2))
        assertEquals(firstGroup, storage.getCommitExact(1, work))
        assertEquals(emptyList(), storage.getCommitExact(2, work))
        assertEquals(second, storage.getCommitAtOrBefore(2, work)?.commit)
        assertEquals(third, storage.getCommitAtOrAfter(2, work)?.commit)
        assertEquals(4, storage.countCommitsIn(0..3, work))
        assertEquals(
            listOf(WorkIntervalSummary(1, 3, 4, timestamp(4)), WorkIntervalSummary()),
            storage.summarizeWorkIntervals(listOf(WorkIntervalRange(0, 3), WorkIntervalRange(2, 2))),
        )
        assertFailsWith<IllegalArgumentException> { storage.append(UnstableSnapshot(emptyList()), UnstableSnapshot(emptyList())) }
        assertEquals(3, storage.latestIndex())
    }

    test("import preserves sparse indices and original ordinals and starts independent clocks") {
        val source = storage()
        val (_, frontier) = source.beginTurn()
        source.append(frontier, workEvent("work"), userMessage("user"), timestamp = timestamp(2))
        source.append(workEvent("not forked"))
        source.createAskUser(questions, timestamp(4))
        val note = source.appendMessageCommit("retained note", timestamp(5))
        val retained = source.getCommitsIn(0..note.index).filter { it.commit.commitType !in AgentCommitType.WorkTypes }
        val fork = InMemoryKodexAgentStorage.importCommits(AgentId(55), retained.asReversed())
        assertEquals(retained, fork.getCommitsIn(0..note.index))
        assertEquals(1, fork.getCommitExact(1).single().ordinal)
        assertEquals(emptyList(), fork.getCommitExact(2))
        assertEquals(listOf(note), fork.getCommitExact(note.index))
        assertEquals(TimelineHead(RevertClock(1), note.index), fork.currentHead())
        assertEquals(MainTrackFrontier(RevertClock(1), TurnClock(0), 1), fork.currentMainTrackFrontier())
        val laterWork = fork.append(workEvent("fork only"))
        assertEquals(note.index + 1, laterWork)
        fork.revertTo(RevertClock(1), TurnClock(0), note.index)
        assertEquals(MainTrackFrontier(RevertClock(2), TurnClock(0), 1), fork.currentMainTrackFrontier())
        assertEquals(note.index, source.latestIndex())
    }

    test("append compaction stores checkpoint, settings, metadata and continuation sentinel at one index") {
        val storage = storage()
        val previousSettings = storage.getSettingsAt(0)
        val output = StableContextCompaction(encryptedContent = "encrypted")
        storage.append(LlmRequestMeta.Response(99L, elapsedNanoseconds = 1_000_000L, outputTokens = 0))
        val index = storage.appendCompaction(storage.currentMainTrackFrontier(), output, timestamp(10), "window-1", previousSettings)
        assertEquals(2, index)
        val group = storage.getCommitExact(index)
        assertEquals(output, group.first().commit)
        assertEquals(listOf(0, 1, 2, 3, 4), group.map { it.ordinal })
        assertTrue(group.all { it.createdAt == timestamp(10) })
        assertEquals(StableContinuationInvalid("compaction"), group.last().commit)
        assertEquals(previousSettings.copy(windowNumber = 1, previousWindowId = previousSettings.windowId, windowId = "window-1"),
            storage.getSettingsAt(index))
        assertEquals(0L, storage.getLlmRequestMetaAtOrNull(index)?.totalTokens)
    }

    test("continuation stays out of model history and survives asks and notes, not a revert generation") {
        val storage = storage()
        val (_, frontier) = storage.beginTurn()
        val user = userMessage("question")
        val continuation = StableContinuation(
            ContinuationCursor.Responses("test-provider", OpenAiModelId("initial-model"), settings().cwd, previousResponseId = "response"),
            frontier.revertClock.value,
        )
        val index = storage.append(frontier, user, continuation)
        val ask = storage.createAskUser(questions)
        storage.answerAskUser(ask.askId, answer)
        storage.appendMessageCommit("Working on it")
        assertEquals(index, storage.currentMainTrackFrontier().mainTrackIndex)
        assertEquals(listOf(user), storage.activeMessageWindowAt(storage.latestIndex()))
        assertEquals(continuation, storage.latestActiveContinuation(frontier.revertClock.value, storage.latestIndex()))
        storage.append(StableAssistantMessage(listOf(ContentItem.OutputText("new output"))))
        assertNull(storage.latestActiveContinuation(frontier.revertClock.value, storage.latestIndex()))
        val reverted = storage.revertTo(frontier.revertClock, frontier.turnClock, index)
        assertEquals(listOf(continuation), storage.getCommitExact(index, AgentCommitType.ContinuationTypes).map { it.commit })
        assertNull(storage.latestActiveContinuation(reverted.revertClock.value, index))
        assertNull(storage.latestActiveContinuation(frontier.revertClock.value, index))
    }

    test("StableError is rejected by commitInitial, settlePendingIfAt, and patchSettingsIfAt") {
        val empty = InMemoryKodexAgentStorage.empty()
        val head = empty.currentHead()
        assertFailsWith<IllegalArgumentException> {
            empty.commitInitial(head.revertClock, listOf(settings(), StableError("not initial")), timestamp(1))
        }

        val storage = storage()
        val (_, turn) = storage.beginTurn()
        val pending = pendingTool("p1")
        storage.addPendingIfAt(turn.revertClock, turn.turnClock, pending, timestamp(2))
        assertFailsWith<IllegalArgumentException> {
            storage.settlePendingIfAt(
                turn.revertClock, turn.turnClock, pending, completed = null, timestamp = timestamp(3),
                trailingCommits = listOf(StableError("not settle")),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            storage.patchSettingsIfAt(
                turn.revertClock, turn.turnClock, trailingCommits = listOf(StableError("not patch")), timestamp = timestamp(4),
            ) { it }
        }
    }
}
