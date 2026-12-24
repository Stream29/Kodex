package io.github.stream29.kodex.agentstorage.contract.ext

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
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
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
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

private data class RecordedLastCommitCall(
    val range: LongRange,
    val types: Set<CommitType>,
    val limit: Int,
    val expectedRevertClock: RevertClock?,
)

/** Delegates only raw commit read primitives so KodexAgentStorage default implementations run. */
private class DefaultPageDelegatingStorage(
    private val delegate: KodexAgentStorage,
) : KodexAgentStorage {
    val recordedFirstLimits: MutableList<Int> = mutableListOf()
    val recordedLastLimits: MutableList<Int> = mutableListOf()
    val recordedLastCalls: MutableList<RecordedLastCommitCall> = mutableListOf()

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
    ): List<IndexedAgentCommit> {
        recordedFirstLimits += limit
        return delegate.getFirstCommitsIn(range, types, limit, expectedRevertClock)
    }

    override suspend fun getLastCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        recordedLastLimits += limit
        recordedLastCalls += RecordedLastCommitCall(range, types, limit, expectedRevertClock)
        return delegate.getLastCommitsIn(range, types, limit, expectedRevertClock)
    }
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
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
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

        // Verify probeLimit arithmetic avoids Int overflow on Int.MAX_VALUE and passes limit + 1 otherwise.
        val steer = setOf(CommitType.IndexEventSteer)
        wrapper.recordedFirstLimits.clear()
        wrapper.recordedLastLimits.clear()
        wrapper.readCommitGroupPage(1L..head.headIndex, steer, limit = 0, CommitGroupPageDirection.First, head.revertClock)
        wrapper.readCommitGroupPage(1L..head.headIndex, steer, limit = 1, CommitGroupPageDirection.First, head.revertClock)
        wrapper.readCommitGroupPage(1L..head.headIndex, steer, limit = Int.MAX_VALUE, CommitGroupPageDirection.First, head.revertClock)
        wrapper.readCommitGroupPage(1L..head.headIndex, steer, limit = 2, CommitGroupPageDirection.Last, head.revertClock)
        wrapper.readCommitGroupPage(1L..head.headIndex, steer, limit = Int.MAX_VALUE, CommitGroupPageDirection.Last, head.revertClock)
        assertEquals(listOf(1, 2, Int.MAX_VALUE), wrapper.recordedFirstLimits)
        assertEquals(listOf(3, Int.MAX_VALUE), wrapper.recordedLastLimits)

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
        assertEquals(
            RecordedLastCommitCall(1L..0L, setOf(CommitType.SnapshotAskUser), 1, emptyHead.revertClock),
            emptyWrapper.recordedLastCalls.single(),
        )
        assertFailsWith<RevertClockMismatchException> {
            emptyWrapper.readAskUserAt(AskId(1), TimelineHead(RevertClock(emptyHead.revertClock.value + 1), 0L))
        }

        // 2) Multi-entry snapshots across history: answered, pending, withdrawn, and <= headIndex boundary.
        val t0 = Instant.fromEpochSeconds(1_700_000_000L)
        val initialSettings = KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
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
        val ask4OlderPart = AskUserEntry(AskId(4), askQuestion("q4-part0"), createdAt = Instant.fromEpochSeconds(1_700_000_020L))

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

        // Same-commit multi-part Snapshot.AskUser picks the last part (.lastOrNull()).
        val multiPartStorage = object : KodexAgentStorage {
            override suspend fun currentHead(): TimelineHead = TimelineHead(clock, 4L)
            override suspend fun currentMainTrackFrontier(): MainTrackFrontier = error("unused")
            override suspend fun countCommitsIn(range: LongRange, types: Set<CommitType>, expectedRevertClock: RevertClock?): Int = error("unused")
            override suspend fun getFirstCommitsIn(
                range: LongRange,
                types: Set<CommitType>,
                limit: Int,
                expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> = error("unused")

            override suspend fun getLastCommitsIn(
                range: LongRange,
                types: Set<CommitType>,
                limit: Int,
                expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> = listOf(
                IndexedAgentCommit(4L, AskUserSnapshot(listOf(ask4OlderPart)), Instant.fromEpochSeconds(1_700_000_021L), 0),
                IndexedAgentCommit(4L, AskUserSnapshot(listOf(ask1Answered)), Instant.fromEpochSeconds(1_700_000_022L), 1),
            )
        }
        assertEquals(ask1Answered, multiPartStorage.readAskUserAt(AskId(1), TimelineHead(clock, 4L)))
        assertNull(multiPartStorage.readAskUserAt(AskId(4), TimelineHead(clock, 4L)))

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
        assertEquals(
            listOf(
                RecordedLastCommitCall(1L..0L, setOf(CommitType.SnapshotAskUser), 1, emptyHead.revertClock),
                RecordedLastCommitCall(1L..0L, setOf(CommitType.SnapshotAskUser), 1, emptyHead.revertClock),
                RecordedLastCommitCall(1L..0L, CommitType.entries.toSet(), 1, emptyHead.revertClock),
            ),
            emptyWrapper.recordedLastCalls,
        )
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
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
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

        // Same-commit multi-part Snapshot.AskUser picks last part for both pending ask and timestamp.
        val tPart0 = Instant.fromEpochSeconds(1_700_000_050L)
        val tPart1 = Instant.fromEpochSeconds(1_700_000_051L)
        val multiPartStorage = object : KodexAgentStorage {
            override suspend fun currentHead(): TimelineHead = TimelineHead(clock, 4L)
            override suspend fun currentMainTrackFrontier(): MainTrackFrontier = error("unused")
            override suspend fun countCommitsIn(range: LongRange, types: Set<CommitType>, expectedRevertClock: RevertClock?): Int = error("unused")
            override suspend fun getFirstCommitsIn(
                range: LongRange,
                types: Set<CommitType>,
                limit: Int,
                expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> = error("unused")

            override suspend fun getLastCommitsIn(
                range: LongRange,
                types: Set<CommitType>,
                limit: Int,
                expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> = listOf(
                IndexedAgentCommit(4L, AskUserSnapshot(listOf(ask2First)), tPart0, 0),
                IndexedAgentCommit(4L, AskUserSnapshot(listOf(ask5Pending)), tPart1, 1),
            )
        }
        val multiHead = TimelineHead(clock, 4L)
        assertEquals(ask5Pending, multiPartStorage.readEarliestPendingAskUserAt(multiHead))
        assertEquals(true, multiPartStorage.hasPendingAskUserAt(multiHead))
        assertEquals(tPart1, multiPartStorage.readLatestCommitTimestampAt(multiHead))

        val wrongHead = TimelineHead(RevertClock(clock.value + 1), 6L)
        assertFailsWith<RevertClockMismatchException> { wrapper.readEarliestPendingAskUserAt(wrongHead) }
        assertFailsWith<RevertClockMismatchException> { wrapper.hasPendingAskUserAt(wrongHead) }
        assertFailsWith<RevertClockMismatchException> { wrapper.readLatestCommitTimestampAt(wrongHead) }
    }
}
