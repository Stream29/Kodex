package io.github.stream29.kodex.agentstorage.inmemory

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserDisabledException
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.PendingRecordMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.appendCompaction
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrAfter
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

    test("guarded handles share clocks and tail, and no-op reverts advance the generation") {
        val root = InMemoryKodexAgentStorage.empty()
        var active = true
        val first = root.withAccess(requireAccess = { check(active) })
        val (emptyHead, frontier) = first.beginTurn()
        assertEquals(TimelineHead(RevertClock(1), -1), emptyHead)
        assertEquals(MainTrackFrontier(RevertClock(1), TurnClock(1), -1), frontier)
        assertEquals(frontier, root.currentMainTrackFrontier())
        assertEquals(0, first.append(frontier, userMessage("first")))
        val noOp = first.revertTo(frontier.revertClock, frontier.turnClock, 0)
        assertEquals(TimelineHead(RevertClock(2), 0), noOp)
        assertEquals(2L, first.cacheNonce.value)
        assertEquals(0, first.latestIndexFlow.value)
        active = false
        assertFailsWith<IllegalStateException> { first.cacheNonce() }
        assertFailsWith<IllegalStateException> { first.beginTurn() }
        val reopened = root.withAccess(requireAccess = {})
        assertEquals(TimelineHead(RevertClock(3), -1), reopened.revertTo(noOp.revertClock, frontier.turnClock, -1))
        assertEquals(MainTrackFrontier(RevertClock(3), TurnClock(1), -1), root.currentMainTrackFrontier())
        assertEquals(-1, first.latestIndexFlow.value)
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

    test("message commits publish the shared tail without notifying pending-state observers") {
        val root = storage()
        val notifications = mutableListOf<IndexedAgentCommit?>()
        var active = true
        val handle = root.withAccess(requireAccess = { check(active) }, onUnstableChanged = { notifications.add(it) })
        val pending = UnstableSnapshot(listOf(pendingTool("running")))
        val index = handle.append(pending)
        val frontier = root.currentMainTrackFrontier()

        val note = handle.appendMessageCommit("Tool is running", timestamp(2))
        assertEquals(IndexedAgentCommit(index + 1, StableMessageCommit("Tool is running"), timestamp(2)), note)
        assertEquals(note.index, root.latestIndexFlow.value)
        assertEquals(note.index, handle.latestIndexFlow.value)
        assertEquals(frontier, root.currentMainTrackFrontier())
        assertEquals(pending.events, root.getUnstableAtOrNull(note.index))
        assertEquals(listOf(index), notifications.map { it?.index })

        active = false
        assertFailsWith<IllegalStateException> { handle.appendMessageCommit("guarded") }
        assertEquals(note.index, root.latestIndexFlow.value)
    }

    test("parallel pending completions merge the latest snapshot and reject replaced records") {
        val changes = mutableListOf<IndexedAgentCommit?>()
        val storage = storage().withAccess(requireAccess = {}, onUnstableChanged = { changes.add(it) })
        val (_, frontier) = storage.beginTurn()
        val first = pendingTool("first")
        val second = pendingTool("second")
        val replacement = pendingTool("replaced").copy(callId = "first")
        val initial = storage.append(frontier, UnstableSnapshot(listOf(replacement, second)))
        assertFailsWith<PendingRecordMismatchException> {
            storage.settlePendingIfAt(frontier.revertClock, frontier.turnClock, first, null)
        }
        assertEquals(initial, storage.latestIndex())
        val firstResult = workEvent("first-result")
        val (firstIndex, secondIndex) = coroutineScope {
            listOf(
                async(Dispatchers.Default) { storage.settlePendingIfAt(frontier.revertClock, frontier.turnClock, replacement, firstResult) },
                async(Dispatchers.Default) { storage.settlePendingIfAt(frontier.revertClock, frontier.turnClock, second, null) },
            ).awaitAll()
        }
        assertEquals(setOf(2, 3), setOf(firstIndex, secondIndex))
        assertEquals(emptyList(), storage.getUnstableAtOrNull(3))
        val firstGroup = storage.getCommitExact(firstIndex)
        assertTrue(firstGroup.first().commit is UnstableSnapshot)
        assertEquals(firstResult, firstGroup.last().commit)
        assertEquals(listOf(0, 1), firstGroup.map { it.ordinal })
        assertEquals(listOf(1, 2, 3), changes.map { it?.index })
        assertFailsWith<PendingRecordMismatchException> {
            storage.settlePendingIfAt(frontier.revertClock, frontier.turnClock, second, null)
        }
        storage.revertTo(frontier.revertClock, frontier.turnClock, initial)
        assertEquals(initial, changes.last()?.index)
        assertEquals(listOf(replacement, second), storage.getUnstableAtOrNull(initial))
    }

    test("pending replacement publishes exactly one updated unstable snapshot across guarded handles") {
        val root = storage()
        val notifications = mutableListOf<IndexedAgentCommit?>()
        val handle = root.withAccess(requireAccess = {}, onUnstableChanged = { notifications.add(it) })
        val (_, frontier) = root.beginTurn()
        val old = pendingTool("old")
        val new = pendingTool("new").copy(callId = old.callId)
        root.append(frontier, UnstableSnapshot(listOf(old)))

        val index = handle.replacePendingIfAt(frontier.revertClock, frontier.turnClock, old, new, timestamp(2))
        assertEquals(index, root.latestIndexFlow.value)
        assertEquals(IndexedAgentCommit(index, UnstableSnapshot(listOf(new)), timestamp(2), ordinal = 0), notifications.single())
        assertFailsWith<PendingRecordMismatchException> {
            handle.replacePendingIfAt(frontier.revertClock, frontier.turnClock, old, new, timestamp(3))
        }
        assertEquals(index, root.latestIndexFlow.value)
        assertEquals(1, notifications.size)
    }

    test("revert truncates every track above the retained index and fences empty reads") {
        val storage = storage()
        val (_, turn) = storage.beginTurn()
        val oldAsk = storage.createAskUser(questions, timestamp(1))
        storage.append(
            userMessage("later"), workEvent("later"), UnstableSnapshot(listOf(pendingTool("call"))),
            settings("later"), StableContinuationInvalid(), LlmRequestMeta.Initialization(10L),
        )
        storage.answerAskUser(oldAsk.askId, answer, timestamp(3))
        val reverted = storage.revertTo(turn.revertClock, turn.turnClock, 1)
        assertEquals(TimelineHead(RevertClock(2), 1), reverted)
        assertEquals(turn.copy(revertClock = RevertClock(2)), storage.currentMainTrackFrontier())
        assertEquals(listOf(oldAsk), storage.getAskUsersAt(1))
        assertEquals(emptyList(), storage.getCommitsIn(2..3))
        assertEquals(0, storage.getCommitAtOrBefore(1, AgentCommitType.LlmRequestMetaTypes)?.index)
        assertFailsWith<RevertClockMismatchException> { storage.countCommitsIn(0..-1, expectedRevertClock = turn.revertClock) }
        assertFailsWith<RevertClockMismatchException> { storage.getFirstCommitsIn(0..1, limit = 0, expectedRevertClock = turn.revertClock) }
        assertFailsWith<RevertClockMismatchException> { storage.getLastCommitsIn(0..1, types = emptySet(), expectedRevertClock = turn.revertClock) }
        assertFailsWith<RevertClockMismatchException> { storage.createAskUser(questions, expectedRevertClock = turn.revertClock) }
        assertFailsWith<RevertClockMismatchException> { storage.answerAskUser(oldAsk.askId, answer, expectedRevertClock = turn.revertClock) }
        assertFailsWith<RevertClockMismatchException> { storage.append(turn, userMessage("obsolete")) }
        assertEquals(2, storage.append(userMessage("replacement")))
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
        assertEquals(listOf(0, 1, 2, 3), group.map { it.ordinal })
        assertTrue(group.all { it.createdAt == timestamp(10) })
        assertEquals(StableContinuationInvalid("compaction"), group.last().commit)
        assertEquals(previousSettings.copy(windowNumber = 1, previousWindowId = previousSettings.windowId, windowId = "window-1"),
            storage.getSettingsAt(index))
        assertEquals(0L, storage.getLlmRequestMetaAtOrNull(index)?.totalTokens)
    }

    test("parallel A-track creates and answers leave an active turn frontier intact") {
        val storage = storage()
        val (_, frontier) = storage.beginTurn()
        val entries = coroutineScope {
            (1..8).map {
                async(Dispatchers.Default) {
                    storage.createAskUser(questions, timestamp(it.toLong()), AskUserDeliveryMode.SynchronousCli, frontier.revertClock)
                }
            }.awaitAll()
        }
        assertEquals((1..8).map(::AskId).toSet(), entries.map { it.askId }.toSet())
        val target = entries.first()
        val answers = coroutineScope {
            (1..4).map {
                async(Dispatchers.Default) { runCatching { storage.answerAskUser(target.askId, answer) } }
            }.awaitAll()
        }
        assertEquals(1, answers.count { it.isSuccess })
        assertEquals(3, answers.count { it.exceptionOrNull() is AskUserAlreadyAnswered })
        assertEquals(answer, storage.getAskUsersAt(9).single { it.askId == target.askId }.answer?.response)
        assertEquals(entries.size, storage.getAskUsersAt(9).size)
        assertFailsWith<AskUserEntryNotFound> { storage.answerAskUser(AskId(99), answer) }
        assertEquals(frontier, storage.currentMainTrackFrontier())
        val event = StableAskUserEvent(target.askId, questions, answer)
        assertEquals(10, storage.append(frontier, event))
        assertEquals(10, storage.currentMainTrackFrontier().mainTrackIndex)
        assertEquals(listOf(event), storage.buildCompactionRetainedItems(10))
    }

    test("beginTurn atomically advances the turn clock and fences stale writers even at the same main index") {
        val storage = storage()
        val starts = coroutineScope {
            (1..8).map { async(Dispatchers.Default) { storage.beginTurn() } }.awaitAll()
        }
        assertEquals((1L..8L).map(::TurnClock).toSet(), starts.map { it.second.turnClock }.toSet())
        assertTrue(starts.all { (head, frontier) -> head.revertClock == frontier.revertClock && head.headIndex == frontier.mainTrackIndex })
        val current = storage.currentMainTrackFrontier()
        val stale = current.copy(turnClock = TurnClock(7))
        assertEquals(current, assertFailsWith<MainTrackFrontierMismatchException> {
            storage.append(stale, userMessage("stale turn"))
        }.actual)
        assertFailsWith<MainTrackFrontierMismatchException> {
            storage.commitIfAt(stale.revertClock, stale.turnClock, null, listOf(AskUserSnapshot(emptyList())))
        }
        assertFailsWith<MainTrackFrontierMismatchException> { storage.revertTo(stale.revertClock, stale.turnClock, -1) }
        val writes = coroutineScope {
            (1..8).map {
                async(Dispatchers.Default) { runCatching { storage.append(current, userMessage("racer-$it")) } }
            }.awaitAll()
        }
        assertEquals(1, writes.count { it.getOrNull() == 1 })
        assertEquals(7, writes.count { it.exceptionOrNull() is MainTrackFrontierMismatchException })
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

    test("frontierKind, hasPendingAsk, and lastErrorTurnClock track error, pending overlay, ask, revert, and import") {
        val storage = storage()
        assertEquals(ExecutionFrontierKind.Empty, storage.currentFrontierKind())
        assertFalse(storage.hasPendingAsk())
        assertNull(storage.lastErrorTurnClock())

        val (_, turn1) = storage.beginTurn()
        storage.append(turn1, userMessage("fail me"))
        assertEquals(ExecutionFrontierKind.UserMessage, storage.currentFrontierKind())
        assertNull(storage.lastErrorTurnClock())

        val errorIndex = storage.append(StableError("boom"))
        assertEquals(ExecutionFrontierKind.Error, storage.currentFrontierKind())
        assertEquals(turn1.turnClock, storage.lastErrorTurnClock())

        // Orthogonal writes preserve frontierKind and lastErrorTurnClock while tracking hasPendingAsk.
        val ask = storage.createAskUser(questions, timestamp(10))
        assertTrue(storage.hasPendingAsk())
        assertEquals(ExecutionFrontierKind.Error, storage.currentFrontierKind())
        assertEquals(turn1.turnClock, storage.lastErrorTurnClock())

        storage.appendMessageCommit("progress note", timestamp(11))
        assertEquals(ExecutionFrontierKind.Error, storage.currentFrontierKind())
        assertEquals(turn1.turnClock, storage.lastErrorTurnClock())

        storage.answerAskUser(ask.askId, answer, timestamp(12))
        assertFalse(storage.hasPendingAsk())
        assertEquals(ExecutionFrontierKind.Error, storage.currentFrontierKind())
        assertEquals(turn1.turnClock, storage.lastErrorTurnClock())

        // Adding pending over Error (pIdx > sIdx) leaves Error and clears lastErrorTurnClock.
        val (_, turn2) = storage.beginTurn()
        val orphan = pendingTool("orphan")
        storage.addPendingIfAt(turn2.revertClock, turn2.turnClock, orphan, timestamp(13))
        assertEquals(ExecutionFrontierKind.ToolPending, storage.currentFrontierKind())
        assertNull(storage.lastErrorTurnClock())

        // Clearing orphan pending without a completed tool re-exposes the old Error with null lastErrorTurnClock.
        storage.settlePendingIfAt(turn2.revertClock, turn2.turnClock, orphan, completed = null, timestamp = timestamp(14))
        assertEquals(ExecutionFrontierKind.Error, storage.currentFrontierKind())
        assertNull(storage.lastErrorTurnClock())

        // A new Error records the new turn clock, while revert and import clear it.
        storage.append(StableError("boom again"))
        assertEquals(turn2.turnClock, storage.lastErrorTurnClock())
        val imported = InMemoryKodexAgentStorage.importCommits(AgentId(9), storage.getCommitsIn(0..storage.latestIndex()))
        assertEquals(ExecutionFrontierKind.Error, imported.currentFrontierKind())
        assertNull(imported.lastErrorTurnClock())

        storage.revertTo(turn2.revertClock, turn2.turnClock, errorIndex)
        assertEquals(ExecutionFrontierKind.Error, storage.currentFrontierKind())
        assertNull(storage.lastErrorTurnClock())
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

    test("createAskUser atomically rejects uninitialized and NoQuestion timelines without allocating AskId or writing snapshots") {
        val uninitialized = InMemoryKodexAgentStorage.empty(AgentId(42), settings().cwd, settings().runner.providerConfig)
        val uninitEx = assertFailsWith<AskUserDisabledException> {
            uninitialized.createAskUser(questions, timestamp(1))
        }
        assertEquals(AgentId(42), uninitEx.agentId)
        assertEquals(-1, uninitialized.latestIndex())
        assertFalse(uninitialized.hasPendingAsk())

        val notifications = mutableListOf<IndexedAgentCommit?>()
        val root = InMemoryKodexAgentStorage(settings(), agentId = AgentId(43))
        val handle = root.withAccess(requireAccess = {}, onUnstableChanged = { notifications += it })
        val first = handle.createAskUser(questions, timestamp(2))
        assertEquals(AskId(1), first.askId)
        assertTrue(root.hasPendingAsk())

        root.append(settings().copy(requestUserInputMode = RequestUserInputMode.NoQuestion))
        val before = root.currentHead()
        notifications.clear()
        val disabledEx = assertFailsWith<AskUserDisabledException> {
            handle.createAskUser(questions, timestamp(3))
        }
        assertEquals(AgentId(43), disabledEx.agentId)
        assertEquals(before, root.currentHead())
        assertEquals(before.headIndex, root.latestIndexFlow.value)
        assertEquals(listOf(first), root.getAskUsersAt(before.headIndex))
        assertTrue(notifications.isEmpty())

        root.append(settings().copy(requestUserInputMode = RequestUserInputMode.AskUser))
        val second = handle.createAskUser(questions, timestamp(4))
        assertEquals(AskId(2), second.askId)
    }
}
