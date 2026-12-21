package io.github.stream29.kodex.agentstorage.contract.ext

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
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

/** Delegates only raw commit read primitives so KodexAgentStorage.readCommitGroupPage default implementation runs. */
private class DefaultPageDelegatingStorage(
    private val delegate: KodexAgentStorage,
) : KodexAgentStorage {
    val recordedFirstLimits: MutableList<Int> = mutableListOf()
    val recordedLastLimits: MutableList<Int> = mutableListOf()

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
        val note = IndexEvent.NoSteer.ProgressNote("status", todo = emptyList())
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
        assertEquals(work, expanded.items.map { it.row.commit })
        assertEquals(listOf(0, 1), expanded.items.map { it.row.partIndex })
        val projectedNote = expanded.progressNotes.single()
        assertEquals(note, projectedNote.row.commit)
        assertEquals(noteIndex, projectedNote.row.commitIndex)
        assertNull(projectedNote.workPositionRange)
        assertEquals(0, projectedNote.itemCount)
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
}
