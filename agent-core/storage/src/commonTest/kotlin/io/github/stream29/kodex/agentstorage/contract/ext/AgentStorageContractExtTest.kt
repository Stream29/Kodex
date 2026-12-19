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
    test("work expands directly into ordered items between top-level notes") {
        val db = storage()
        db.appendFixture(user("start"))
        val work = listOf(work("first"), work("second"))
        val index = db.appendFixture(work)
        val note = IndexEvent.NoSteer.ProgressNote("status", todo = emptyList())
        db.appendFixture(note)
        db.appendFixture(assistant("done"))
        val head = db.currentHead()
        val view = db.readHistoryWindow(InitialWindow.Latest(64), head)
        val group = view.items.filterIsInstance<UnitRow.WorkGroup>().single()
        assertEquals(2, group.itemCount)
        assertTrue(index in group.indexRange.toLongRange())
        assertTrue(view.items.filterIsInstance<UnitRow.Stable>().any { it.row.commit == note })
        val expanded = assertIs<AgentHistoryResult.Group>(db.readHistory(AgentHistoryQuery.Group(head, group.indexRange), head))
        assertEquals(work, expanded.items.map { it.row.commit })
        assertEquals(listOf(0, 1), expanded.items.map { it.row.partIndex })
        val summary = db.summarizeWorkIntervals(listOf(WorkIntervalRange(index, head.headIndex))).single()
        assertEquals(2, summary.itemCount)
        assertEquals(index, summary.lastIndex)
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
