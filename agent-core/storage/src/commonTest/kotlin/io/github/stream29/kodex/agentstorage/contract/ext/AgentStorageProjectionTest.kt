package io.github.stream29.kodex.agentstorage.contract.ext

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

val agentStorageProjectionTest by testSuite {
    test("a cut at any part selects the last visible checkpoint and only the requested strict suffix") {
        val usage = LlmRequestMeta.Usage(totalTokens = 7)
        val note = IndexEvent.NoSteer.ProgressNote("x")
        val rows = listOf(
            IndexedAgentCommit(1, note),
            IndexedAgentCommit(2, CompactionPoint.Summary("a"), partIndex = 1),
            IndexedAgentCommit(2, usage, partIndex = 3),
            IndexedAgentCommit(4, note),
            IndexedAgentCommit(4, CompactionPoint.Handoff(1L, 0), partIndex = 2),
            IndexedAgentCommit(4, note, partIndex = 5),
            IndexedAgentCommit(4, usage, partIndex = Int.MAX_VALUE),
            IndexedAgentCommit(Long.MAX_VALUE, note),
        )
        val db = InMemoryKodexAgentStorage.importCommits(null, rows)
        val all = CommitType.entries.toSet()
        for (index in listOf(0L, 1L, 2L, 3L, 4L, Long.MAX_VALUE)) {
            val head = TimelineHead(RevertClock(0), index)
            for (part in listOf(0, 1, 2, 3, 4, 5, Int.MAX_VALUE)) {
                val visible = rows.takeWhile { it.commitIndex < index || it.commitIndex == index && it.partIndex <= part }
                val cut = visible.indexOfLast { it.commit is CompactionPoint }
                for (types in listOf(all, setOf(CommitType.LogProviderRequest), emptySet())) {
                    val expected = visible.drop(cut + 1).filter { it.commit.commitType in types }
                    val actual = db.modelWindowAt(head, types, part)
                    assertEquals(visible.getOrNull(cut), actual.checkpoint)
                    assertEquals(expected, actual.suffix)
                }
                for (lower in -1..rows.lastIndex) {
                    val after = rows.getOrNull(lower)?.position
                    val suffix = visible.drop(lower + 1)
                    assertEquals(suffix.take(2), db.readCommitParts(head, all, after, part, 2))
                    assertEquals(suffix.takeLast(2), db.readCommitParts(head, all, after, part, 2, CommitGroupPageDirection.Last))
                }
            }
        }
    }

    test("changing earlier checkpoints and same-group pre-cut evidence cannot change a window") {
        val cursor = Continuation.Acp("client", AgentCwd("env", "/repo"), "session", 1)
        val point = IndexedAgentCommit(500, CompactionPoint.Pruned(listOf(CompactionPoint.Handoff(1L, 0))), partIndex = 4)
        val note = IndexedAgentCommit(500, IndexEvent.NoSteer.ProgressNote("x"), partIndex = 5)
        val usage = IndexedAgentCommit(500, LlmRequestMeta.Usage(totalTokens = 7), partIndex = 6)
        val head = TimelineHead(RevertClock(0), 500)
        val all = CommitType.entries.toSet()
        for (count in listOf(0, 225, 450)) {
            val prefix = List(count) { IndexedAgentCommit(it + 1L, CompactionPoint.Summary("old")) }
            val db = InMemoryKodexAgentStorage.importCommits(null, prefix + listOf(
                IndexedAgentCommit(500, cursor),
                usage.copy(partIndex = 1),
                note.copy(partIndex = 2),
                point, note, usage,
            ))
            assertEquals(ModelWindow(point, emptyList()), db.modelWindowAt(head, all, point.partIndex))
            assertEquals(ModelWindow(point, listOf(note, usage)), db.modelWindowAt(head, all))
            assertEquals(listOf(point, note), db.modelWindowAt(500, head.revertClock))
            assertNull(db.latestActiveContinuationWithIndex(0, 500))
            assertFailsWith<IllegalArgumentException> {
                db.modelWindowAt(500, head.revertClock, IndexedContinuation(500, 0, cursor))
            }
        }
    }

    test("a failed lookup and a stale revert clock are not empty windows") {
        val db = InMemoryKodexAgentStorage.empty()
        val head = db.currentHead()
        assertEquals(ModelWindow(null, emptyList()), db.modelWindowAt(head, emptySet()))
        val unavailable = db.withAccess(requireAccess = { throw NoSuchElementException() })
        assertFailsWith<NoSuchElementException> { unavailable.modelWindowAt(head, emptySet()) }
        val stale = TimelineHead(RevertClock(1), 0)
        assertFailsWith<RevertClockMismatchException> { db.modelWindowAt(stale, emptySet()) }
        assertFailsWith<RevertClockMismatchException> { db.readCommitParts(stale, emptySet(), limit = 0) }
    }

    test("continuation is explicit and ordered against checkpoints by part") {
        val db = InMemoryKodexAgentStorage(
            KodexAgentSettings(
                cwd = AgentCwd("env", "/repo"),
                runner = AgentRunnerSettings.fresh(
                    LlmConfig.Codex(providerId = "test-provider", model = OpenAiModelId("gpt-5"), effort = ReasoningEffort.Medium),
                ),
            ),
        )
        val cursor = Continuation.Acp("client", AgentCwd("env", "/repo"), "session", 1)
        val cp = CompactionPoint.Summary("checkpoint")
        val first = db.appendFixture(listOf(cursor, cp))
        assertNull(db.latestActiveContinuationWithIndex(0, first))
        val second = db.appendFixture(listOf(cp, cursor))
        val last = db.appendFixture(AssistantMessage.Final(listOf(ContentItem.OutputText("after"))))
        val selected = assertNotNull(db.latestActiveContinuationWithIndex(0, last))
        assertEquals(second, selected.commitIndex)
        assertEquals(1, selected.partIndex)
        assertEquals(cursor, selected.cursor)
        assertEquals(last, db.modelWindowAt(last, RevertClock(0), selected).single().commitIndex)
        val invalid = db.appendFixture(Continuation.Invalid("switch_llm", 1))
        assertNull(db.latestActiveContinuationWithIndex(0, invalid))
        val acpAfterInvalid = db.appendFixture(cursor)
        assertEquals(cursor, assertNotNull(db.latestActiveContinuationWithIndex(0, acpAfterInvalid)).cursor)
        val legacyResponses = db.appendFixture(
            Continuation.Responses("provider", OpenAiModelId("gpt-5"), AgentCwd("env", "/repo"), previousResponseId = "resp_old"),
        )
        assertNull(db.latestActiveContinuationWithIndex(0, legacyResponses))
        val head = db.revertTo(RevertClock(0), db.currentMainTrackFrontier().turnClock, last, resume = false)
        assertNull(db.latestActiveContinuationWithIndex(head.revertClock.value, head.headIndex))
    }
}
