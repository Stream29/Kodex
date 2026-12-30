package io.github.stream29.kodex.agentstorage.contract.ext

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

internal suspend fun MutableKodexAgentStorage.appendFixture(commit: AgentCommit): Long =
    appendFixture(listOf(commit))

internal suspend fun MutableKodexAgentStorage.appendFixture(
    commits: List<AgentCommit>,
    timestamp: Instant = Clock.System.now(),
): Long {
    val (_, frontier) = beginTurn()
    return commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits, timestamp)
}

private fun storage(): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage(
        KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.fresh(LlmConfig.Codex(providerId = "test-provider", model = OpenAiModelId("test-model"), effort = ReasoningEffort.Medium)),
        ),
    )

private fun user(text: String): StableUserMessage =
    StableUserMessage(listOf(ContentItem.InputText(text)))

private fun assistant(text: String): AssistantMessage.Final =
    AssistantMessage.Final(listOf(ContentItem.OutputText(text)))

private fun work(status: String): StableWebSearchCall =
    StableWebSearchCall(ResponseItem.WebSearchCall(status = status))

private fun note(message: String): IndexEvent.NoSteer.ProgressNote =
    IndexEvent.NoSteer.ProgressNote(message)

private fun askQuestion(id: String): RequestUserInputArgs =
    RequestUserInputArgs(listOf(RequestUserInputQuestion(id, "Header $id", "Question $id?")))

private fun askAnswer(id: String, value: String, answeredAt: Instant, resolvedRevertClock: RevertClock?): AskUserAnswer =
    AskUserAnswer(
        response = RequestUserInputResponse(mapOf(id to RequestUserInputAnswer(listOf(value)))),
        answeredAt = answeredAt,
        resolvedRevertClock = resolvedRevertClock,
    )

private enum class BoundaryOutcome { Keep, Replace, Clear }

private fun classifyBoundary(boundary: AgentCommit?): BoundaryOutcome = when (boundary) {
    null -> BoundaryOutcome.Keep
    is AssistantMessage.Final -> BoundaryOutcome.Replace
    else -> BoundaryOutcome.Clear
}

private fun applyBoundary(current: AssistantMessage.Final?, group: List<AgentCommit>): AssistantMessage.Final? =
    when (val boundary = group.finalAnswerBoundaryInGroup()) {
        null -> current
        is AssistantMessage.Final -> boundary
        else -> null
    }

/** Delegates only raw commit read primitives so KodexAgentStorage default implementations run. */
private class DefaultPageDelegatingStorage(
    private val delegate: KodexAgentStorage,
) : KodexAgentStorage {
    override val agentId get() = delegate.agentId
    override suspend fun currentHead(): TimelineHead = delegate.currentHead()
    override suspend fun currentMainTrackFrontier(): MainTrackFrontier = delegate.currentMainTrackFrontier()
    override suspend fun countCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        expectedRevertClock: RevertClock?,
    ): Int = delegate.countCommitsIn(range, types, expectedRevertClock)

    override suspend fun getFirstCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = delegate.getFirstCommitsIn(range, types, limit, expectedRevertClock)

    override suspend fun getLastCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = delegate.getLastCommitsIn(range, types, limit, expectedRevertClock)
}

private fun referenceCommitGroupPage(
    allGroups: List<List<IndexedAgentCommit>>,
    range: LongRange,
    types: Set<CommitType>,
    limit: Int,
    direction: CommitGroupPageDirection,
): CommitGroupPage {
    if (range.isEmpty() || types.isEmpty()) return CommitGroupPage(emptyList(), hasMore = false)
    val matching = allGroups
        .filter { group -> group.first().commitIndex in range }
        .mapNotNull { group -> group.filter { it.commit.commitType in types }.takeIf { it.isNotEmpty() } }
    val hasMore = matching.size > limit
    val visible = when {
        limit == 0 -> emptyList()
        direction == CommitGroupPageDirection.First -> matching.take(limit)
        else -> matching.takeLast(limit)
    }
    return CommitGroupPage(visible, hasMore)
}

val agentStorageContractExtTest by testSuite {
    test("progress note folds inside outer work group and work interval summary counts both") {
        val db = storage()
        db.appendFixture(user("start"))
        val work = listOf(work("first"), work("second"))
        val index = db.appendFixture(work)
        val note = IndexEvent.NoSteer.ProgressNote("status")
        val noteIndex = db.appendFixture(note)
        val doneIndex = db.appendFixture(assistant("done"))
        val head = db.currentHead()
        val view = db.readHistoryWindow(InitialWindow.Latest(64), head)
        val group = view.items.filterIsInstance<UnitRow.WorkGroup>().single()
        assertEquals(2, group.itemCount)
        assertEquals(1, group.progressNoteCount)
        assertEquals(PositionSpan(HistoryPosition(index, 0), HistoryPosition(noteIndex, 0)), group.positionRange)
        assertEquals(HistoryPosition(doneIndex, 0), group.anchorPosition)
        assertTrue(view.items.filterIsInstance<UnitRow.Stable>().none { it.row.commit == note })
        val expanded = assertIs<AgentHistoryResult.Group>(db.readHistory(AgentHistoryQuery.Group(head, group.positionRange), head))
        assertTrue(expanded.items.isEmpty())
        val projectedNote = expanded.progressNotes.single()
        assertEquals(note, projectedNote.row.commit)
        assertEquals(noteIndex, projectedNote.row.commitIndex)
        assertEquals(PositionSpan(HistoryPosition(index, 0), HistoryPosition(index, 1)), projectedNote.workPositionRange)
        assertEquals(2, projectedNote.itemCount)
        val noteWork = assertIs<AgentHistoryResult.Group>(
            db.readHistory(AgentHistoryQuery.Group(head, checkNotNull(projectedNote.workPositionRange)), head),
        )
        assertEquals(work, noteWork.items.map { it.row.commit })
        assertEquals(listOf(0, 1), noteWork.items.map { it.row.partIndex })
        val summary = db.summarizeWorkIntervals(
            listOf(PositionSpan.ofCommits(index, head.headIndex)),
            expectedRevertClock = head.revertClock,
        ).single()
        assertEquals(2, summary.itemCount)
        assertEquals(1, summary.progressNoteCount)
        assertEquals(HistoryPosition(index, 0), summary.firstPosition)
        assertEquals(HistoryPosition(noteIndex, 0), summary.lastPosition)
        assertFailsWith<RevertClockMismatchException> {
            db.summarizeWorkIntervals(listOf(PositionSpan.ofCommits(index, head.headIndex)), expectedRevertClock = RevertClock(99))
        }
    }

    test("page limits count matching groups, not parts") {
        val db = storage()
        val first = db.appendFixture(listOf(user("one"), work("processing"), user("two")))
        val last = db.appendFixture(listOf(user("three"), user("four")))
        val types = setOf(CommitType.IndexEventSteer)
        assertEquals(listOf(0, 2), db.getFirstCommitsIn(1L..last, types, 1).map { it.partIndex })
        assertEquals(listOf(last, last), db.getLastCommitsIn(first..last, types, 1).map { it.commitIndex })
        assertEquals(4, db.countCommitsIn(1L..last, types))
    }

    test("default readCommitGroupPage matches reference model and edge bounds via delegating wrapper") {
        val t0 = Instant.fromEpochSeconds(1_700_000_000L)
        val initialSettings = KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.fresh(LlmConfig.Codex(providerId = "test-provider", model = OpenAiModelId("test-model"), effort = ReasoningEffort.Medium)),
        )
        val rawRows = listOf(
            IndexedAgentCommit(1L, initialSettings, t0, 0),
            // Group A (index 2): 1 matching IndexEventSteer part + 1 Work part.
            IndexedAgentCommit(2L, user("A-0"), Instant.fromEpochSeconds(1_700_000_010L), 0),
            IndexedAgentCommit(2L, work("A-work"), Instant.fromEpochSeconds(1_700_000_010L), 1),
            // Non-steer group (index 3): ProgressNote only.
            IndexedAgentCommit(3L, note("middle"), Instant.fromEpochSeconds(1_700_000_020L), 0),
            // Group B (index 4): 3 matching IndexEventSteer parts interleaved with Work.
            IndexedAgentCommit(4L, user("B-0"), Instant.fromEpochSeconds(1_700_000_030L), 0),
            IndexedAgentCommit(4L, work("B-work"), Instant.fromEpochSeconds(1_700_000_030L), 1),
            IndexedAgentCommit(4L, user("B-2"), Instant.fromEpochSeconds(1_700_000_030L), 2),
            IndexedAgentCommit(4L, user("B-3"), Instant.fromEpochSeconds(1_700_000_030L), 3),
            // Group C (index 5): 2 matching IndexEventSteer parts + ProgressNote.
            IndexedAgentCommit(5L, user("C-0"), Instant.fromEpochSeconds(1_700_000_040L), 0),
            IndexedAgentCommit(5L, note("C-note"), Instant.fromEpochSeconds(1_700_000_040L), 1),
            IndexedAgentCommit(5L, user("C-2"), Instant.fromEpochSeconds(1_700_000_040L), 2),
        )
        val allGroups = rawRows.groupBy { it.commitIndex }.values.toList()
        val backing = InMemoryKodexAgentStorage.importCommits(agentId = null, commits = rawRows)
        val wrapper = DefaultPageDelegatingStorage(backing)
        val head = wrapper.currentHead()

        val ranges = listOf(
            LongRange.EMPTY,
            5L..2L,
            0L..0L,
            1L..1L,
            2L..4L,
            3L..4L,
            1L..head.headIndex,
            1L..Long.MAX_VALUE,
            10L..20L,
        )
        val typeSets = listOf(
            emptySet(),
            setOf(CommitType.IndexEventSteer),
            setOf(CommitType.IndexEventNoSteer),
            setOf(CommitType.IndexEventSteer, CommitType.IndexEventNoSteer),
            setOf(CommitType.WorkCompletedTool),
            CommitType.entries.toSet(),
        )
        val limits = listOf(0, 1, 2, Int.MAX_VALUE)

        for (range in ranges) {
            for (types in typeSets) {
                for (limit in limits) {
                    for (direction in CommitGroupPageDirection.entries) {
                        val expected = referenceCommitGroupPage(allGroups, range, types, limit, direction)
                        val actual = wrapper.readCommitGroupPage(range, types, limit, direction, head.revertClock)
                        assertEquals(
                            expected,
                            actual,
                            "Default readCommitGroupPage mismatch for range=$range types=$types limit=$limit direction=$direction",
                        )
                    }
                }
            }
        }

        val steer = setOf(CommitType.IndexEventSteer)

        // Negative arguments are rejected.
        for (direction in CommitGroupPageDirection.entries) {
            assertFailsWith<IllegalArgumentException> {
                wrapper.readCommitGroupPage(1L..head.headIndex, steer, limit = -1, direction, head.revertClock)
            }
            assertFailsWith<IllegalArgumentException> {
                wrapper.readCommitGroupPage((-1L)..head.headIndex, steer, limit = 1, direction, head.revertClock)
            }
        }

        // Mismatched expectedRevertClock fails on normal, empty range, and empty types.
        val wrongClock = RevertClock(head.revertClock.value + 1)
        for (direction in CommitGroupPageDirection.entries) {
            assertFailsWith<RevertClockMismatchException> {
                wrapper.readCommitGroupPage(1L..head.headIndex, steer, limit = 1, direction, wrongClock)
            }
            assertFailsWith<RevertClockMismatchException> {
                wrapper.readCommitGroupPage(LongRange.EMPTY, steer, limit = 1, direction, wrongClock)
            }
            assertFailsWith<RevertClockMismatchException> {
                wrapper.readCommitGroupPage(1L..head.headIndex, emptySet(), limit = 1, direction, wrongClock)
            }
        }
    }

    test("default readAskUserAt reads latest snapshot <= headIndex, preserves order and withdrawal, and checks revertClock at headIndex 0") {
        // 1) Empty storage (headIndex == 0L): checks revertClock first before returning null.
        val emptyBacking = InMemoryKodexAgentStorage.empty(AgentId(1))
        val emptyWrapper = DefaultPageDelegatingStorage(emptyBacking)
        val emptyHead = emptyWrapper.currentHead()
        assertEquals(0L, emptyHead.headIndex)
        assertNull(emptyWrapper.readAskUserAt(AskId(1), emptyHead))
        assertFailsWith<RevertClockMismatchException> {
            emptyWrapper.readAskUserAt(AskId(1), TimelineHead(RevertClock(emptyHead.revertClock.value + 1), 0L))
        }

        // 2) Multi-entry snapshots across history: answered, pending, withdrawn, and <= headIndex boundary.
        val t0 = Instant.fromEpochSeconds(1_700_000_000L)
        val initialSettings = KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.fresh(LlmConfig.Codex(providerId = "test-provider", model = OpenAiModelId("test-model"), effort = ReasoningEffort.Medium)),
        )
        val ask1Pending = AskUserEntry(AskId(1), askQuestion("q1"), createdAt = t0)
        val ask2Pending = AskUserEntry(
            AskId(2),
            askQuestion("q2"),
            createdAt = Instant.fromEpochSeconds(1_700_000_005L),
            deliveryMode = AskUserDeliveryMode.SynchronousCli,
        )
        val ask1Answered = ask1Pending.copy(
            answer = askAnswer("q1", "approved", Instant.fromEpochSeconds(1_700_000_010L), RevertClock(0)),
        )
        val ask3Pending = AskUserEntry(AskId(3), askQuestion("q3"), createdAt = Instant.fromEpochSeconds(1_700_000_015L))
        val ask1DuplicateTail = ask1Pending.copy(questions = askQuestion("q1-dup"))

        val rows = listOf(
            IndexedAgentCommit(1L, initialSettings, t0, 0),
            IndexedAgentCommit(2L, AskUserSnapshot(listOf(ask1Pending, ask2Pending)), Instant.fromEpochSeconds(1_700_000_006L), 0),
            IndexedAgentCommit(3L, AskUserSnapshot(listOf(ask1Answered, ask2Pending, ask3Pending)), Instant.fromEpochSeconds(1_700_000_016L), 0),
            // Commit 4 withdraws ask2 and retains ask1 + ask3 (+ duplicate ask1 tail to verify firstOrNull order).
            IndexedAgentCommit(4L, AskUserSnapshot(listOf(ask1Answered, ask3Pending, ask1DuplicateTail)), Instant.fromEpochSeconds(1_700_000_022L), 0),
            IndexedAgentCommit(5L, note("trailing-note"), Instant.fromEpochSeconds(1_700_000_030L), 0),
        )
        val backing = InMemoryKodexAgentStorage.importCommits(agentId = AgentId(2), commits = rows)
        val wrapper = DefaultPageDelegatingStorage(backing)
        val clock = wrapper.currentHead().revertClock

        // Before any Snapshot.AskUser (headIndex = 0 and 1).
        assertNull(wrapper.readAskUserAt(AskId(1), TimelineHead(clock, 0L)))
        assertNull(wrapper.readAskUserAt(AskId(1), TimelineHead(clock, 1L)))

        // At commit 2: both ask1 (pending) and ask2 (pending) are visible; ask3 is not yet visible.
        assertEquals(ask1Pending, wrapper.readAskUserAt(AskId(1), TimelineHead(clock, 2L)))
        assertEquals(ask2Pending, wrapper.readAskUserAt(AskId(2), TimelineHead(clock, 2L)))
        assertNull(wrapper.readAskUserAt(AskId(3), TimelineHead(clock, 2L)))

        // At commit 3: ask1 is answered, ask2 and ask3 are pending.
        assertEquals(ask1Answered, wrapper.readAskUserAt(AskId(1), TimelineHead(clock, 3L)))
        assertEquals(ask2Pending, wrapper.readAskUserAt(AskId(2), TimelineHead(clock, 3L)))
        assertEquals(ask3Pending, wrapper.readAskUserAt(AskId(3), TimelineHead(clock, 3L)))

        // At commit 4 and commit 5: ask2 is withdrawn (null, never falls back to commit 3),
        // duplicate ask1 returns first entry, missing ask returns null.
        for (headIndex in listOf(4L, 5L)) {
            val h = TimelineHead(clock, headIndex)
            assertEquals(ask1Answered, wrapper.readAskUserAt(AskId(1), h))
            assertNull(wrapper.readAskUserAt(AskId(2), h))
            assertEquals(ask3Pending, wrapper.readAskUserAt(AskId(3), h))
            assertNull(wrapper.readAskUserAt(AskId(999), h))
        }

        // Mismatched revertClock fails on both headIndex == 0L and headIndex > 0L.
        val wrongClock = RevertClock(clock.value + 1)
        assertFailsWith<RevertClockMismatchException> {
            wrapper.readAskUserAt(AskId(1), TimelineHead(wrongClock, 0L))
        }
        assertFailsWith<RevertClockMismatchException> {
            wrapper.readAskUserAt(AskId(1), TimelineHead(wrongClock, 5L))
        }
    }

    test("default readEarliestPendingAskUserAt, hasPendingAskUserAt, and readLatestCommitTimestampAt follow latest snapshot and check revertClock at headIndex 0") {
        val emptyBacking = InMemoryKodexAgentStorage.empty(AgentId(10))
        val emptyWrapper = DefaultPageDelegatingStorage(emptyBacking)
        val emptyHead = emptyWrapper.currentHead()
        assertEquals(0L, emptyHead.headIndex)

        assertNull(emptyWrapper.readEarliestPendingAskUserAt(emptyHead))
        assertEquals(false, emptyWrapper.hasPendingAskUserAt(emptyHead))
        assertNull(emptyWrapper.readLatestCommitTimestampAt(emptyHead))
        val emptyWrongHead = TimelineHead(RevertClock(emptyHead.revertClock.value + 1), 0L)
        assertFailsWith<RevertClockMismatchException> { emptyWrapper.readEarliestPendingAskUserAt(emptyWrongHead) }
        assertFailsWith<RevertClockMismatchException> { emptyWrapper.hasPendingAskUserAt(emptyWrongHead) }
        assertFailsWith<RevertClockMismatchException> { emptyWrapper.readLatestCommitTimestampAt(emptyWrongHead) }

        val t0 = Instant.fromEpochSeconds(1_700_000_000L)
        val t2 = Instant.fromEpochSeconds(1_700_000_006L)
        val t3 = Instant.fromEpochSeconds(1_700_000_016L)
        val t4 = Instant.fromEpochSeconds(1_700_000_022L)
        val t5 = Instant.fromEpochSeconds(1_700_000_030L)
        val t6 = Instant.fromEpochSeconds(1_700_000_040L)
        val initialSettings = KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.fresh(LlmConfig.Codex(providerId = "test-provider", model = OpenAiModelId("test-model"), effort = ReasoningEffort.Medium)),
        )
        val ask1Answered = AskUserEntry(
            AskId(1),
            askQuestion("q1"),
            answer = askAnswer("q1", "done", Instant.fromEpochSeconds(1_700_000_004L), RevertClock(0)),
            createdAt = t0,
        )
        val ask2First = AskUserEntry(AskId(2), askQuestion("q2-first"), createdAt = Instant.fromEpochSeconds(1_700_000_005L))
        val ask2DupTail = AskUserEntry(AskId(2), askQuestion("q2-dup"), createdAt = Instant.fromEpochSeconds(1_700_000_007L))
        val ask5Pending = AskUserEntry(AskId(5), askQuestion("q5"), createdAt = Instant.fromEpochSeconds(1_700_000_002L))
        val ask2Answered = ask2First.copy(
            answer = askAnswer("q2-first", "ok", Instant.fromEpochSeconds(1_700_000_014L), RevertClock(0)),
        )
        val ask5Answered = ask5Pending.copy(
            answer = askAnswer("q5", "ok", Instant.fromEpochSeconds(1_700_000_020L), RevertClock(0)),
        )

        val rows = listOf(
            IndexedAgentCommit(1L, initialSettings, t0, 0),
            // Out-of-order pending askIds with a duplicate key: smallest askId and first occurrence wins.
            IndexedAgentCommit(2L, AskUserSnapshot(listOf(ask5Pending, ask1Answered, ask2First, ask2DupTail)), t2, 0),
            // Answering ask2 advances earliest pending to ask5 (does not return answered ask1/ask2).
            IndexedAgentCommit(3L, AskUserSnapshot(listOf(ask5Pending, ask1Answered, ask2Answered)), t3, 0),
            // All entries answered -> null (never falls back to commit 2/3).
            IndexedAgentCommit(4L, AskUserSnapshot(listOf(ask5Answered, ask1Answered, ask2Answered)), t4, 0),
            // Empty withdrawal snapshot -> null (never falls back to earlier snapshots).
            IndexedAgentCommit(5L, AskUserSnapshot(emptyList()), t5, 0),
            // Trailing non-Ask snapshot updates latest timestamp without reviving old asks.
            IndexedAgentCommit(6L, note("tail"), t6, 0),
        )
        val wrapper = DefaultPageDelegatingStorage(InMemoryKodexAgentStorage.importCommits(AgentId(11), rows))
        val clock = wrapper.currentHead().revertClock

        val expectedByHead = mapOf(
            0L to (null to null),
            1L to (null to t0),
            2L to (ask2First to t2),
            3L to (ask5Pending to t3),
            4L to (null to t4),
            5L to (null to t5),
            6L to (null to t6),
        )
        for ((headIndex, expected) in expectedByHead) {
            val h = TimelineHead(clock, headIndex)
            val earliest = wrapper.readEarliestPendingAskUserAt(h)
            assertEquals(expected.first, earliest, "headIndex=$headIndex")
            assertEquals(earliest != null, wrapper.hasPendingAskUserAt(h), "headIndex=$headIndex")
            assertEquals(expected.second, wrapper.readLatestCommitTimestampAt(h), "headIndex=$headIndex")
        }

        val wrongHead = TimelineHead(RevertClock(clock.value + 1), 6L)
        assertFailsWith<RevertClockMismatchException> { wrapper.readEarliestPendingAskUserAt(wrongHead) }
        assertFailsWith<RevertClockMismatchException> { wrapper.hasPendingAskUserAt(wrongHead) }
        assertFailsWith<RevertClockMismatchException> { wrapper.readLatestCommitTimestampAt(wrongHead) }
    }

    test("explicit batch source policy rejects explicit duplicates without stripping and keeps inferred events out of explicit parts") {
        val ref1 = ScriptRunRef.forAgent(1, 1L)
        val ref2 = ScriptRunRef.forAgent(1, 2L)
        val args = SpawnTerminalArguments(cmd = "echo ok", name = "job", timeout = 0)
        fun terminalTool(ref: ScriptRunRef?, status: TerminalExecutionStatus): StableSpawnTerminal =
            StableSpawnTerminal(
                callId = "call-${ref?.value ?: "none"}-$status",
                arguments = args,
                result = StableSpawnTerminalResult.Output(
                    SpawnTerminalOutput(
                        chunkId = "c1",
                        wallTimeSeconds = 0.1,
                        exitCode = if (status == TerminalExecutionStatus.Running) null else 0,
                        originalTokenCount = 1L,
                        output = "ok",
                        terminalId = ref,
                        status = status,
                    ),
                ),
            )
        fun exitedEvent(ref: ScriptRunRef): StableScriptRunExitedEvent =
            StableScriptRunExitedEvent(
                terminalId = ref,
                name = "job",
                command = "echo ok",
                status = StableScriptRunExitedEvent.Status.Exited,
                exitCode = 0,
            )
        val infer: (AgentCommit) -> InferredSourceCandidate? = { commit ->
            inferTerminalExitSource(commit) { ref -> "terminal:${ref.value}:exited" }
        }
        val id1 = "terminal:${ref1.value}:exited"
        val id2 = "terminal:${ref2.value}:exited"

        // Truth table for inferTerminalExitSource.
        for (status in listOf(
            TerminalExecutionStatus.Exited,
            TerminalExecutionStatus.Killed,
            TerminalExecutionStatus.Disconnected,
        )) {
            assertEquals(InferredSourceCandidate(id1, isTerminalToolAbsorber = true), infer(terminalTool(ref1, status)))
        }
        assertNull(infer(terminalTool(ref1, TerminalExecutionStatus.Running)))
        assertNull(infer(terminalTool(null, TerminalExecutionStatus.Exited)))
        assertNull(infer(StableSpawnTerminal(callId = "call-fail", arguments = args, result = StableSpawnTerminalResult.Failure("boom"))))
        assertEquals(InferredSourceCandidate(id1, isTerminalToolAbsorber = false), infer(exitedEvent(ref1)))
        assertNull(infer(StableScriptRunExitedEvent(sessionId = 7, name = "job", command = "echo ok", exitCode = 0)))
        assertNull(infer(user("plain")))

        // Bounds and blankness validation on explicit source maps.
        for (bad in listOf(mapOf(-1 to "x"), mapOf(1 to "x"), mapOf(0 to ""), mapOf(0 to "   "))) {
            assertFailsWith<IllegalArgumentException> {
                collectBatchSourceEventIdCandidates(listOf(user("a")), bad, infer)
            }
            assertFailsWith<IllegalArgumentException> {
                resolveBatchSourceEventIds(listOf(user("a")), bad, emptySet(), infer)
            }
        }

        // In-batch explicit duplicates throw without stripping; exception message omits raw source ID.
        val inBatchDup = assertFailsWith<DuplicateSourceEventException> {
            collectBatchSourceEventIdCandidates(listOf(user("a"), user("b"), user("c")), mapOf(2 to "dup:secret", 0 to "dup:secret"), infer)
        }
        assertEquals("dup:secret", inBatchDup.sourceEventId)
        assertFalse(inBatchDup.message.orEmpty().contains("dup:secret"))
        val resolveDup = assertFailsWith<DuplicateSourceEventException> {
            resolveBatchSourceEventIds(listOf(user("a"), user("b"), user("c")), mapOf(2 to "dup:secret", 0 to "dup:secret"), emptySet(), infer)
        }
        assertEquals("dup:secret", resolveDup.sourceEventId)

        // Ascending partIndex wins when multiple explicit sources collide with committed IDs.
        val orderedCollision = assertFailsWith<DuplicateSourceEventException> {
            resolveBatchSourceEventIds(
                commits = listOf(user("a"), user("b"), user("c")),
                explicitSourceEventIds = mapOf(2 to "c-late", 0 to "c-first"),
                committedSourceEventIds = setOf("c-late", "c-first"),
                inferSource = infer,
            )
        }
        assertEquals("c-first", orderedCollision.sourceEventId)

        // collectBatchSourceEventIdCandidates skips inferSource on explicit parts.
        val inspected = mutableListOf<AgentCommit>()
        val collected = collectBatchSourceEventIdCandidates(
            commits = listOf(exitedEvent(ref1), exitedEvent(ref2)),
            explicitSourceEventIds = mapOf(0 to "manual:0"),
            inferSource = { commit ->
                inspected += commit
                infer(commit)
            },
        )
        assertEquals(setOf("manual:0", id2), collected)
        assertEquals(listOf<AgentCommit>(exitedEvent(ref2)), inspected)

        // Terminal tool absorber wins over exited event in either order; ties pick first part.
        assertEquals(
            mapOf(0 to id1),
            resolveBatchSourceEventIds(listOf(terminalTool(ref1, TerminalExecutionStatus.Exited), exitedEvent(ref1)), emptyMap(), emptySet(), infer),
        )
        assertEquals(
            mapOf(1 to id1),
            resolveBatchSourceEventIds(listOf(exitedEvent(ref1), terminalTool(ref1, TerminalExecutionStatus.Exited)), emptyMap(), emptySet(), infer),
        )
        assertEquals(
            mapOf(0 to id1),
            resolveBatchSourceEventIds(
                listOf(terminalTool(ref1, TerminalExecutionStatus.Exited), terminalTool(ref1, TerminalExecutionStatus.Killed)),
                emptyMap(),
                emptySet(),
                infer,
            ),
        )
        assertEquals(
            mapOf(0 to id1),
            resolveBatchSourceEventIds(listOf(exitedEvent(ref1), exitedEvent(ref1)), emptyMap(), emptySet(), infer),
        )

        // Explicit part is never polluted by inferred IDs, and explicit ID blocks inferred duplicate on another part.
        assertEquals(
            mapOf(0 to id1, 1 to "manual:evt"),
            resolveBatchSourceEventIds(
                listOf(terminalTool(ref1, TerminalExecutionStatus.Exited), exitedEvent(ref1)),
                mapOf(1 to "manual:evt"),
                emptySet(),
                infer,
            ),
        )
        assertEquals(
            mapOf(0 to id1),
            resolveBatchSourceEventIds(
                listOf(exitedEvent(ref1), terminalTool(ref1, TerminalExecutionStatus.Exited)),
                mapOf(0 to id1),
                emptySet(),
                infer,
            ),
        )

        // Pre-committed inferred source is absorbed cleanly, whereas explicit reuse of the same ID rejects the batch.
        assertEquals(
            emptyMap(),
            resolveBatchSourceEventIds(listOf(exitedEvent(ref1)), emptyMap(), setOf(id1), infer),
        )
        assertEquals(
            id1,
            assertFailsWith<DuplicateSourceEventException> {
                resolveBatchSourceEventIds(listOf(exitedEvent(ref1)), mapOf(0 to id1), setOf(id1), infer)
            }.sourceEventId,
        )
    }

    test("prepareFailureBatch removes only duplicate user progress notes, re-indexes remaining sources, and keeps ackable sets exact") {
        val failure = Completed.Failure("boom")
        val sysNote = IndexEvent.NoSteer.ProgressNote("system", systemNotice = true)
        val failNotice = IndexEvent.NoSteer.FailureNotice("notice")
        val aborted = IndexEvent.Steer.TurnAborted(TurnAbortReason.Cancelled)

        // FailureBatchInput validation guards.
        assertFailsWith<IllegalArgumentException> { FailureBatchInput(emptyList(), emptyMap(), "fail:1") }
        assertFailsWith<IllegalArgumentException> { FailureBatchInput(listOf(failure), mapOf(0 to "fail:1"), " ") }
        assertFailsWith<IllegalArgumentException> { FailureBatchInput(listOf(failure), emptyMap(), "fail:1") }
        assertFailsWith<IllegalArgumentException> { FailureBatchInput(listOf(note("u")), mapOf(0 to "fail:1"), "fail:1") }

        // Cross-role and non-note in-batch duplicates reject the batch.
        assertEquals(
            "shared:1",
            assertFailsWith<DuplicateSourceEventException> {
                prepareFailureBatch(
                    FailureBatchInput(listOf(note("u"), failNotice, failure), mapOf(0 to "shared:1", 1 to "shared:1", 2 to "fail:1"), "fail:1"),
                    emptySet(),
                )
            }.sourceEventId,
        )
        assertEquals(
            "fail:1",
            assertFailsWith<DuplicateSourceEventException> {
                prepareFailureBatch(
                    FailureBatchInput(listOf(note("u"), failure), mapOf(0 to "fail:1", 1 to "fail:1"), "fail:1"),
                    emptySet(),
                )
            }.sourceEventId,
        )
        assertEquals(
            "sys:1",
            assertFailsWith<DuplicateSourceEventException> {
                prepareFailureBatch(
                    FailureBatchInput(listOf(sysNote, note("u"), failure), mapOf(0 to "sys:1", 1 to "sys:1", 2 to "fail:1"), "fail:1"),
                    emptySet(),
                )
            }.sourceEventId,
        )
        assertEquals(
            "fail:1",
            assertFailsWith<DuplicateSourceEventException> {
                prepareFailureBatch(
                    FailureBatchInput(listOf(failure, failure), mapOf(0 to "fail:1", 1 to "fail:1"), "fail:1"),
                    emptySet(),
                )
            }.sourceEventId,
        )

        // Pre-committed non-note explicit IDs (including systemNotice = true) are never filtered as progress notes.
        for (nonNoteId in listOf("fn:1", "sys:1")) {
            assertEquals(
                nonNoteId,
                assertFailsWith<DuplicateSourceEventException> {
                    prepareFailureBatch(
                        FailureBatchInput(listOf(failNotice, sysNote, failure), mapOf(0 to "fn:1", 1 to "sys:1", 2 to "fail:1"), "fail:1"),
                        setOf(nonNoteId),
                    )
                }.sourceEventId,
            )
        }

        // Mixed batch: duplicate in-batch user note keeps first; pre-committed user note is removed and recorded
        // as absorbed; unsourced TurnAborted stays unsourced; remaining explicit IDs re-index accurately.
        val mixedInput = FailureBatchInput(
            commits = listOf(note("dup-a"), note("dup-b"), note("old"), aborted, note("fresh"), failNotice, sysNote, failure),
            sourceEventIds = mapOf(
                0 to "pn:dup",
                1 to "pn:dup",
                2 to "pn:old",
                4 to "pn:fresh",
                5 to "fn:1",
                6 to "sys:1",
                7 to "fail:1",
            ),
            primarySourceEventId = "fail:1",
        )
        val written = assertIs<FailureBatchPlan.Write>(prepareFailureBatch(mixedInput, setOf("pn:old", "unrelated")))
        assertEquals(listOf(note("dup-a"), aborted, note("fresh"), failNotice, sysNote, failure), written.commits)
        assertEquals(
            mapOf(0 to "pn:dup", 2 to "pn:fresh", 3 to "fn:1", 4 to "sys:1", 5 to "fail:1"),
            written.sourceEventIds,
        )
        assertEquals(setOf("pn:old"), written.absorbedProgressNoteSourceEventIds)
        assertEquals(setOf("pn:dup", "pn:old", "pn:fresh", "fn:1", "sys:1", "fail:1"), written.ackableSourceEventIds)

        // When a repeated user note ID is already committed, every matching occurrence is dropped and absorbed.
        val dropBoth = assertIs<FailureBatchPlan.Write>(
            prepareFailureBatch(
                FailureBatchInput(listOf(note("a"), note("b"), failure), mapOf(0 to "pn:dup", 1 to "pn:dup", 2 to "fail:1"), "fail:1"),
                setOf("pn:dup"),
            ),
        )
        assertEquals(listOf(failure), dropBoth.commits)
        assertEquals(mapOf(0 to "fail:1"), dropBoth.sourceEventIds)
        assertEquals(setOf("pn:dup"), dropBoth.absorbedProgressNoteSourceEventIds)
        assertEquals(setOf("pn:dup", "fail:1"), dropBoth.ackableSourceEventIds)

        // Committed primary source replays AlreadyCommitted with only the input's confirmed committed explicit IDs.
        val replayed = assertIs<FailureBatchPlan.AlreadyCommitted>(
            prepareFailureBatch(mixedInput, setOf("fail:1", "pn:old", "unrelated")),
        )
        assertEquals("fail:1", replayed.primarySourceEventId)
        assertEquals(setOf("pn:old", "fail:1"), replayed.ackableSourceEventIds)

        // Property sweep over committed subsets verifying exact ackable sets and preservation invariants.
        val allIds = listOf("pn:a", "pn:b", "fn:1", "sys:1", "fail:1")
        val sweepInput = FailureBatchInput(
            commits = listOf(note("a"), aborted, note("b"), failNotice, sysNote, failure),
            sourceEventIds = mapOf(0 to "pn:a", 2 to "pn:b", 3 to "fn:1", 4 to "sys:1", 5 to "fail:1"),
            primarySourceEventId = "fail:1",
        )
        val nonNoteIds = setOf("fn:1", "sys:1", "fail:1")
        val userNoteIds = setOf("pn:a", "pn:b")
        for (mask in 0 until (1 shl allIds.size)) {
            val committed = buildSet {
                for (bit in allIds.indices) {
                    if ((mask and (1 shl bit)) != 0) add(allIds[bit])
                }
            }
            when {
                "fail:1" in committed -> {
                    val plan = assertIs<FailureBatchPlan.AlreadyCommitted>(prepareFailureBatch(sweepInput, committed))
                    assertEquals(allIds.toSet() intersect committed, plan.ackableSourceEventIds)
                }
                (nonNoteIds intersect committed).isNotEmpty() -> {
                    val err = assertFailsWith<DuplicateSourceEventException> { prepareFailureBatch(sweepInput, committed) }
                    assertTrue(err.sourceEventId in (nonNoteIds intersect committed))
                }
                else -> {
                    val plan = assertIs<FailureBatchPlan.Write>(prepareFailureBatch(sweepInput, committed))
                    assertEquals(userNoteIds intersect committed, plan.absorbedProgressNoteSourceEventIds)
                    assertEquals(allIds.toSet(), plan.ackableSourceEventIds)
                    assertTrue(plan.sourceEventIds.values.none { it in committed })
                    val keptIds = plan.sourceEventIds.entries.sortedBy { it.key }.map { it.value }
                    assertEquals(allIds.filterNot { it in committed }, keptIds)
                    assertEquals(plan.commits.size - 1, plan.sourceEventIds.entries.maxOf { it.key })
                    assertEquals(failure, plan.commits[plan.sourceEventIds.entries.single { it.value == "fail:1" }.key])
                }
            }
        }
    }

    test("finalAnswerBoundaryInGroup covers all CommitType three-state outcomes and exact records") {
        assertNull(emptyList<AgentCommit>().finalAnswerBoundaryInGroup())
        assertEquals(BoundaryOutcome.Keep, classifyBoundary(emptyList<AgentCommit>().finalAnswerBoundaryInGroup()))

        val settings = KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.fresh(
                LlmConfig.Codex(providerId = "test-provider", model = OpenAiModelId("test-model"), effort = ReasoningEffort.Medium),
            ),
        )
        val finalWithPhase = AssistantMessage.Final(
            content = listOf(ContentItem.OutputText("done")),
            id = ResponseItemId("msg_final"),
            phase = MessagePhase.FinalAnswer,
        )
        val finalWithoutPhase = AssistantMessage.Final(
            content = listOf(ContentItem.OutputText("legacy")),
            id = ResponseItemId("msg_legacy"),
            phase = null,
        )
        val emptyFinal = AssistantMessage.Final(emptyList())
        val commentary = AssistantMessage.Commentary(listOf(ContentItem.OutputText("commentary")))
        val opaqueReasoning = StableReasoning(ResponseItem.Reasoning(encryptedContent = "enc-opaque"))
        val summaryReasoning = StableReasoning(
            ResponseItem.Reasoning(summary = listOf(ReasoningItemReasoningSummary.SummaryText("summary"))),
        )
        val contentReasoning = StableReasoning(
            ResponseItem.Reasoning(content = listOf(ReasoningItemContent.ReasoningText("plain"))),
        )
        val webSearch = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
        val imageGen = StableImageGenerationCall(ResponseItem.ImageGenerationCall(status = "completed", result = "img"))
        val serverSearch = StableServerToolSearch(
            call = ResponseItem.ServerToolSearchCall(status = "completed", arguments = JsonObject(emptyMap())),
            output = ResponseItem.ServerToolSearchOutput(status = "completed", tools = emptyList()),
        )
        val fallbackTool = StableFallbackJsonTool(
            callId = "call-1",
            name = "tool",
            arguments = JsonObject(emptyMap()),
            result = JsonPrimitive("ok"),
            success = true,
        )
        val nonEmptyPending = Snapshot.PendingTools(listOf(PendingAcpToolCall(toolCallId = "acp-1", title = "read")))
        val emptyPending = Snapshot.PendingTools(emptyList())
        val failure = Completed.Failure(message = "stopped", abortReason = TurnAbortReason.Cancelled)
        val resume = Resume(ResumeReason.Recovery)

        val cases = listOf<Pair<AgentCommit, BoundaryOutcome>>(
            // Keep (null) — non-state records and empty pending snapshot
            note("progress") to BoundaryOutcome.Keep,
            IndexEvent.NoSteer.FailureNotice("notice") to BoundaryOutcome.Keep,
            IndexEvent.NoSteer.CompactionRejected(
                "rejected",
                ManualCompactionResult("cmd-1", ManualCompactionResult.Status.Rejected),
            ) to BoundaryOutcome.Keep,
            IndexEvent.NoSteer.SubagentCreated(AgentId(2), "child", "prompt") to BoundaryOutcome.Keep,
            IndexEvent.NoSteer.LegacyDeveloperMessage(listOf(ContentItem.InputText("dev"))) to BoundaryOutcome.Keep,
            Continuation.Invalid("switch_llm", 0L) to BoundaryOutcome.Keep,
            settings to BoundaryOutcome.Keep,
            emptyPending to BoundaryOutcome.Keep,
            Snapshot.AskUser(emptyList()) to BoundaryOutcome.Keep,
            LlmRequestMeta.Usage(totalTokens = 10L) to BoundaryOutcome.Keep,
            LlmRequestMeta.Response(totalTokens = 10L, elapsedNanoseconds = 1_000L, outputTokens = 5L) to BoundaryOutcome.Keep,
            StableRetry(1, "retry") to BoundaryOutcome.Keep,
            StableResponsesObservation(TokenCountDiagnostics()) to BoundaryOutcome.Keep,
            StableGeminiModelSteps(scope = "g", steps = emptyList(), callIds = emptyList(), readableMessageCount = 0) to BoundaryOutcome.Keep,
            ArchivedLog.MigrationMarker to BoundaryOutcome.Keep,
            // Replace (returns exact AssistantMessage.Final)
            finalWithPhase to BoundaryOutcome.Replace,
            finalWithoutPhase to BoundaryOutcome.Replace,
            emptyFinal to BoundaryOutcome.Replace,
            // Clear (returns exact non-Final record)
            user("u") to BoundaryOutcome.Clear,
            IndexEvent.Steer.TurnAborted(TurnAbortReason.Cancelled) to BoundaryOutcome.Clear,
            commentary to BoundaryOutcome.Clear,
            CompactionPoint.Native(encryptedContent = "compaction-cipher") to BoundaryOutcome.Clear,
            CompactionPoint.Summary("summary") to BoundaryOutcome.Clear,
            Completed.Success to BoundaryOutcome.Clear,
            failure to BoundaryOutcome.Clear,
            resume to BoundaryOutcome.Clear,
            webSearch to BoundaryOutcome.Clear,
            imageGen to BoundaryOutcome.Clear,
            serverSearch to BoundaryOutcome.Clear,
            fallbackTool to BoundaryOutcome.Clear,
            Work.Event.DynamicEventObserved("evt:1", "observed") to BoundaryOutcome.Clear,
            Work.Event.AwaitTimedOut(message = "timed out", eventIds = listOf("evt:1")) to BoundaryOutcome.Clear,
            StableScriptRunExitedEvent(sessionId = 7, name = "build", command = "echo ok", exitCode = 0) to BoundaryOutcome.Clear,
            opaqueReasoning to BoundaryOutcome.Clear,
            summaryReasoning to BoundaryOutcome.Clear,
            contentReasoning to BoundaryOutcome.Clear,
            UnknownWork(JsonObject(emptyMap())) to BoundaryOutcome.Clear,
            nonEmptyPending to BoundaryOutcome.Clear,
        )

        val coveredTypes = cases.map { it.first.commitType }.toSet()
        assertEquals(CommitType.entries.toSet(), coveredTypes)

        for ((commit, expectedOutcome) in cases) {
            val actual = listOf(commit).finalAnswerBoundaryInGroup()
            assertEquals(expectedOutcome, classifyBoundary(actual), "Unexpected outcome for $commit")
            when (expectedOutcome) {
                BoundaryOutcome.Keep -> assertNull(actual)
                BoundaryOutcome.Replace, BoundaryOutcome.Clear -> assertSame(commit, actual)
            }
        }
    }

    test("finalAnswerBoundaryInGroup skips transparent checkpoints without hiding opaque checkpoints") {
        val finalMsg = AssistantMessage.Final(listOf(ContentItem.OutputText("final")), phase = MessagePhase.FinalAnswer)
        val reasoning = StableReasoning(ResponseItem.Reasoning(encryptedContent = "enc"))
        val webSearch = work("completed")
        val repaired = CompactionPoint.Repaired(emptyList())
        val repairedWrappingFinal = CompactionPoint.Repaired(listOf(finalMsg))
        val pruned = CompactionPoint.Pruned(emptyList())
        val prunedWrappingFailure = CompactionPoint.Pruned(listOf(Completed.Failure("inner")))
        val handoff = CompactionPoint.Handoff(1L, 0)
        val native = CompactionPoint.Native(encryptedContent = "native-cipher")
        val summary = CompactionPoint.Summary("summary")
        val failure = Completed.Failure("err")
        val resume = Resume(ResumeReason.UserRequest)
        val emptyPending = Snapshot.PendingTools(emptyList())

        val transparentOnlyGroups = listOf<List<AgentCommit>>(
            listOf(repaired),
            listOf(pruned),
            listOf(handoff),
            listOf(repaired, pruned, handoff),
            listOf(repaired, note("n"), emptyPending, handoff),
            listOf(repairedWrappingFinal),
            listOf(prunedWrappingFailure),
        )
        for (group in transparentOnlyGroups) {
            assertNull(group.finalAnswerBoundaryInGroup(), "Transparent group must keep candidate: $group")
        }

        assertSame(finalMsg, listOf(repaired, finalMsg, pruned, reasoning, handoff, Completed.Success).finalAnswerBoundaryInGroup())
        assertSame(finalMsg, listOf(finalMsg, repaired).finalAnswerBoundaryInGroup())
        assertSame(Completed.Success, listOf(finalMsg, webSearch, handoff, Completed.Success).finalAnswerBoundaryInGroup())
        assertSame(resume, listOf(repaired, resume, pruned).finalAnswerBoundaryInGroup())
        assertSame(failure, listOf(failure, handoff).finalAnswerBoundaryInGroup())

        for (opaque in listOf(native, summary)) {
            assertSame(opaque, listOf(opaque).finalAnswerBoundaryInGroup())
            assertSame(opaque, listOf(finalMsg, opaque).finalAnswerBoundaryInGroup())
            assertSame(Completed.Success, listOf(finalMsg, opaque, Completed.Success).finalAnswerBoundaryInGroup())
            assertSame(Completed.Success, listOf(finalMsg, reasoning, opaque, Completed.Success).finalAnswerBoundaryInGroup())
        }
    }

    test("finalAnswerBoundaryInGroup enforces reasoning skip, barriers, order, pending priority, and three-state folding") {
        val f1 = AssistantMessage.Final(listOf(ContentItem.OutputText("f1")), id = ResponseItemId("f1"), phase = MessagePhase.FinalAnswer)
        val f2 = AssistantMessage.Final(listOf(ContentItem.OutputText("f2")), id = ResponseItemId("f2"), phase = MessagePhase.FinalAnswer)
        val imageOnlyFinal = AssistantMessage.Final(listOf(ContentItem.InputImage(imageUrl = "data:image/png;base64,AAAA")))
        val emptyFinal = AssistantMessage.Final(emptyList())
        val commentary = AssistantMessage.Commentary(listOf(ContentItem.OutputText("c")))
        val opaqueReasoning = StableReasoning(ResponseItem.Reasoning(encryptedContent = "enc-1"))
        val summaryReasoning = StableReasoning(
            ResponseItem.Reasoning(summary = listOf(ReasoningItemReasoningSummary.SummaryText("thought"))),
        )
        val plainReasoning = StableReasoning(
            ResponseItem.Reasoning(content = listOf(ReasoningItemContent.Text("plain-thought"))),
        )
        val emptyReasoning = StableReasoning(ResponseItem.Reasoning())
        val webSearch = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
        val imageGen = StableImageGenerationCall(ResponseItem.ImageGenerationCall(status = "completed", result = "img"))
        val serverSearch = StableServerToolSearch(
            call = ResponseItem.ServerToolSearchCall(status = "completed", arguments = JsonObject(emptyMap())),
            output = ResponseItem.ServerToolSearchOutput(status = "completed", tools = emptyList()),
        )
        val fallbackTool = StableFallbackJsonTool(
            callId = "tool-1",
            name = "tool",
            arguments = JsonObject(emptyMap()),
            result = JsonPrimitive("ok"),
            success = true,
        )
        val userMsg = user("steer")
        val aborted = IndexEvent.Steer.TurnAborted(TurnAbortReason.Cancelled)
        val dynamicEvent = Work.Event.DynamicEventObserved("evt:2", "observed")
        val timedOut = Work.Event.AwaitTimedOut(message = "timeout", eventIds = listOf("evt:2"))
        val scriptExited = StableScriptRunExitedEvent(sessionId = 3, name = "cmd", command = "true", exitCode = 0)
        val unknownWork = UnknownWork(JsonObject(emptyMap()))
        val failure = Completed.Failure("failed")
        val resume = Resume(ResumeReason.Handoff)
        val emptyPending = Snapshot.PendingTools(emptyList())
        val pendingAcp = Snapshot.PendingTools(listOf(PendingAcpToolCall(toolCallId = "call-p", title = "run")))
        val pendingAwait = Snapshot.PendingTools(
            listOf(
                PendingAwait(
                    callId = "wait-1",
                    arguments = AwaitEventArguments(message = "wait", timeoutSeconds = 5L),
                    timeoutAt = Instant.fromEpochSeconds(1_700_000_005L),
                ),
            ),
        )
        val repaired = CompactionPoint.Repaired(emptyList())
        val usage = LlmRequestMeta.Usage(totalTokens = 42L)
        val invalidContinuation = Continuation.Invalid("switch_llm", 1L)

        // Trailing reasoning skipped under Completed.Success (G ignores reasoning payloads).
        assertSame(f1, listOf(f1, opaqueReasoning, Completed.Success).finalAnswerBoundaryInGroup())
        assertSame(f1, listOf(opaqueReasoning, f1, opaqueReasoning, Completed.Success).finalAnswerBoundaryInGroup())
        assertSame(f1, listOf(Completed.Success, f1, opaqueReasoning).finalAnswerBoundaryInGroup())
        assertSame(f2, listOf(f1, opaqueReasoning, f2, opaqueReasoning, Completed.Success).finalAnswerBoundaryInGroup())
        assertSame(f1, listOf(f1, summaryReasoning, plainReasoning, emptyReasoning, Completed.Success).finalAnswerBoundaryInGroup())
        assertSame(imageOnlyFinal, listOf(imageOnlyFinal, opaqueReasoning, Completed.Success).finalAnswerBoundaryInGroup())
        assertSame(emptyFinal, listOf(emptyFinal, opaqueReasoning, Completed.Success).finalAnswerBoundaryInGroup())
        assertSame(
            f1,
            listOf(f1, opaqueReasoning, note("n"), usage, emptyPending, repaired, Completed.Success, StableRetry(1, "r"), invalidContinuation)
                .finalAnswerBoundaryInGroup(),
        )

        // Without Completed.Success, any trailing state barrier clears the previous candidate.
        for (barrier in listOf<AgentCommit>(opaqueReasoning, webSearch, commentary, userMsg, aborted, dynamicEvent, unknownWork)) {
            assertSame(barrier, listOf(f1, barrier).finalAnswerBoundaryInGroup(), "Missing S must clear with $barrier")
        }
        assertSame(resume, listOf(f1, resume).finalAnswerBoundaryInGroup())
        assertSame(resume, listOf(resume, f1).finalAnswerBoundaryInGroup())
        assertSame(failure, listOf(f1, failure).finalAnswerBoundaryInGroup())
        assertSame(failure, listOf(failure, f1).finalAnswerBoundaryInGroup())

        // Under Completed.Success, any non-reasoning state barrier after Final returns S (Clear).
        val barriers = listOf<AgentCommit>(
            webSearch, imageGen, serverSearch, fallbackTool,
            commentary, userMsg, aborted,
            dynamicEvent, timedOut, scriptExited, unknownWork,
        )
        for (barrier in barriers) {
            assertSame(Completed.Success, listOf(f1, barrier, Completed.Success).finalAnswerBoundaryInGroup(), "Barrier $barrier")
            assertSame(
                Completed.Success,
                listOf(f1, opaqueReasoning, barrier, opaqueReasoning, Completed.Success).finalAnswerBoundaryInGroup(),
                "Reasoning must not hide barrier $barrier",
            )
        }
        for (noFinalGroup in listOf<List<AgentCommit>>(
            listOf(Completed.Success),
            listOf(opaqueReasoning, Completed.Success),
            listOf(commentary, Completed.Success),
            listOf(webSearch, Completed.Success),
        )) {
            assertSame(Completed.Success, noFinalGroup.finalAnswerBoundaryInGroup())
        }

        // Non-empty pending snapshot always wins and returns itself; empty pending never overrides.
        for (pending in listOf(pendingAcp, pendingAwait)) {
            assertSame(pending, listOf(pending).finalAnswerBoundaryInGroup())
            assertSame(pending, listOf(pending, f1, opaqueReasoning, Completed.Success).finalAnswerBoundaryInGroup())
            assertSame(pending, listOf(f1, opaqueReasoning, Completed.Success, pending).finalAnswerBoundaryInGroup())
            assertSame(pending, listOf(f1, pending).finalAnswerBoundaryInGroup())
            assertSame(pending, listOf(pending, resume).finalAnswerBoundaryInGroup())
            assertSame(pending, listOf(pending, failure).finalAnswerBoundaryInGroup())
            assertSame(pending, listOf(pending, repaired, emptyPending).finalAnswerBoundaryInGroup())
        }
        assertNull(listOf(emptyPending).finalAnswerBoundaryInGroup())
        assertSame(Completed.Success, listOf(Completed.Success, emptyPending).finalAnswerBoundaryInGroup())
        assertSame(failure, listOf(failure, emptyPending).finalAnswerBoundaryInGroup())
        assertSame(resume, listOf(resume, emptyPending).finalAnswerBoundaryInGroup())

        // Independent three-state sequence fold over a single lease candidate slot.
        var candidate: AssistantMessage.Final? = null
        val steps = listOf<Pair<List<AgentCommit>, AssistantMessage.Final?>>(
            listOf(f1, opaqueReasoning, Completed.Success) to f1,
            listOf(note("log"), usage, emptyPending, repaired) to f1,
            listOf(f2, opaqueReasoning, Completed.Success) to f2,
            listOf(Completed.Success) to null,
            listOf(f1, opaqueReasoning, Completed.Success) to f1,
            listOf(f1, webSearch, Completed.Success) to null,
            listOf(f1, opaqueReasoning, Completed.Success) to f1,
            listOf(pendingAcp) to null,
            listOf(f2, opaqueReasoning, Completed.Success) to f2,
            listOf(f2, opaqueReasoning) to null,
            listOf(f1, opaqueReasoning, Completed.Success) to f1,
            listOf(resume) to null,
            listOf(f2, opaqueReasoning, Completed.Success) to f2,
            listOf(failure) to null,
            listOf(f1, opaqueReasoning, Completed.Success) to f1,
            listOf(CompactionPoint.Summary("cut")) to null,
            listOf(f2, opaqueReasoning, Completed.Success) to f2,
            listOf(CompactionPoint.Native(encryptedContent = "cut")) to null,
        )
        for ((group, expected) in steps) {
            candidate = applyBoundary(candidate, group)
            if (expected == null) assertNull(candidate, "Expected clear for $group") else assertSame(expected, candidate)
        }
    }
}
