package io.github.stream29.kodex.agentstorage.inmemory

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

private fun settings(model: String = "initial-model"): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd("test-env", "."),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId(model))),
    )

private fun storage(): InMemoryKodexAgentStorage = InMemoryKodexAgentStorage(settings())
private fun timestamp(seconds: Long): Instant = Instant.fromEpochSeconds(seconds)
private fun userMessage(text: String): StableUserMessage = StableUserMessage(listOf(ContentItem.InputText(text)))

val inMemoryKodexAgentStorageTest by testSuite {
    test("initialized settings are the only part of group one") {
        val db = storage()
        assertEquals(1L, db.latestIndexFlow.value)
        assertEquals(0L, db.cacheNonce.value)
        assertEquals(CommitType.SnapshotLlmSettings, db.getCommitExact(1).single().commit.commitType)
        val (_, f) = db.beginTurn()
        val updated = settings("new")
        db.commitIfAt(f.revertClock, f.turnClock, 1, listOf(updated))
        assertEquals(updated.runner.providerConfig, db.getExecutionBinding().second)
        db.revertTo(f.revertClock, f.turnClock, 1, resume = false)
        assertEquals(settings().runner.providerConfig, db.getExecutionBinding().second)
    }

    test("sparse imports preserve Long and part positions and reject overflow") {
        val last = IndexedAgentCommit(Long.MAX_VALUE, userMessage("last"), timestamp(1), 17)
        val db = InMemoryKodexAgentStorage.importCommits(agentId = null, commits = listOf(last))
        assertEquals(listOf(last), db.getLastCommitsIn(1L..Long.MAX_VALUE))
        assertFailsWith<IllegalStateException> { db.appendMessageCommit("overflow") }
        assertEquals(0L, db.revertTo(RevertClock(0), TurnClock(0), 0, resume = false).headIndex)
    }

    test("only actual NUL is replaced") {
        val row = storage().appendMessageCommit("a\u0000b\\u0000")
        assertEquals("a\uFFFDb\\u0000", assertIs<IndexEvent.NoSteer.ProgressNote>(row.commit).message)
    }

    test("history projection scopes filter before limit and summarize work spans accurately") {
        val db = storage()
        val (_, f1) = db.beginTurn()
        val u1 = db.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(userMessage("start")), timestamp(10))
        val w1 = db.commitIfAt(
            f1.revertClock,
            f1.turnClock,
            u1,
            listOf(StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))),
            timestamp(12),
        )
        val noteIndexes = (1..70).map { offset ->
            db.appendMessageCommit("note-$offset", timestamp(12L + offset)).commitIndex
        }
        val failureIdx = db.commitIfAt(
            f1.revertClock,
            f1.turnClock,
            w1,
            listOf(IndexEvent.NoSteer.FailureNotice("outer anchor")),
            timestamp(90),
        )
        val head = db.currentHead()

        // OuterAnchors must skip all 70 ProgressNotes before applying limit = 1.
        assertEquals(
            listOf(u1),
            db.getLastHistoryCommitsIn(1L until failureIdx, HistoryProjectionScope.OuterAnchors, limit = 1, head.revertClock)
                .map { it.commitIndex },
        )
        assertEquals(
            listOf(failureIdx),
            db.getFirstHistoryCommitsIn((u1 + 1)..head.headIndex, HistoryProjectionScope.OuterAnchors, limit = 1, head.revertClock)
                .map { it.commitIndex },
        )
        // ProgressNotes excludes FailureNotice.
        assertEquals(
            listOf(noteIndexes.last()),
            db.getLastHistoryCommitsIn(1L..head.headIndex, HistoryProjectionScope.ProgressNotes, limit = 1, head.revertClock)
                .map { it.commitIndex },
        )
        // WorkSpan includes W and P, excludes FailureNotice.
        val summary = db.summarizeWorkIntervals(
            listOf(
                WorkIntervalRange(u1 + 1, failureIdx),
                WorkIntervalRange(noteIndexes.first(), failureIdx),
                WorkIntervalRange(failureIdx, failureIdx),
            ),
        )
        assertEquals(
            listOf(
                WorkIntervalSummary(w1, noteIndexes.last(), itemCount = 1, lastCreatedAt = timestamp(82), progressNoteCount = 70),
                WorkIntervalSummary(noteIndexes.first(), noteIndexes.last(), itemCount = 0, lastCreatedAt = timestamp(82), progressNoteCount = 70),
                WorkIntervalSummary(),
            ),
            summary,
        )
        assertFailsWith<RevertClockMismatchException> {
            db.getLastHistoryCommitsIn(1L..head.headIndex, HistoryProjectionScope.OuterAnchors, limit = 1, RevertClock(99))
        }
    }
}
