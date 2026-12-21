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
}
