@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.MessageSummary
import io.github.stream29.kodex.agentstorage.contract.UnitRow
import io.github.stream29.kodex.agentstorage.contract.findTurnStartCommit
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.history.testing.HistoryTestStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeSource

val indexHistoryReadTest by testSuite {
    test("open notes report the full live interval, sharing sealed summaries in one batch") {
        val storage = historyStorage()
        fun at(seconds: Long) = Instant.fromEpochSeconds(seconds)
        val note = storage.appendMessageCommit("opening", timestamp = at(10)).index
        val observed = CountingHistoryStorage(storage)
        assertEquals(MessageSummary(note, 0, Duration.ZERO), observed.olderWindow(note).openBoundary.openMessageSummary)
        assertEquals(0, observed.summarizeWorkIntervalsCalls)

        val first = storage.commit(historyWork(1), timestamp = at(12))
        storage.commit(StableRetry(1, "independent"), timestamp = at(13))
        val second = storage.commit(historyWork(2), timestamp = at(15))
        val increment = observed.newerWindow(first, previousOpenMessage = note)
        assertEquals(MessageSummary(note, 2, 5.seconds), increment.openBoundary.openMessageSummary)
        assertEquals(1, observed.summarizeWorkIntervalsCalls)
        assertEquals(listOf(WorkIntervalRange(note + 1, second)), observed.summaryBatches.single())

        val successor = storage.appendMessageCommit("successor", timestamp = at(16)).index
        val last = storage.commit(historyWork(3), timestamp = at(17))
        val folded = observed.newerWindow(second, previousOpenMessage = note)
        val sealed = folded.items.filterIsInstance<UnitRow.MessageGroup>().single()
        assertEquals(2, sealed.workItemCount)
        assertEquals(5.seconds, sealed.elapsed)
        assertEquals(MessageSummary(successor, 1, 1.seconds), folded.openBoundary.openMessageSummary)
        assertEquals(2, observed.summarizeWorkIntervalsCalls)
        assertEquals(
            listOf(WorkIntervalRange(note + 1, successor - 1), WorkIntervalRange(successor + 1, last)),
            observed.summaryBatches.last(),
        )
        val end = storage.commit(historyAssistant("done"), timestamp = at(18))
        assertNull(observed.olderWindow(end).openBoundary.openMessageSummary)
        assertEquals(3, observed.summarizeWorkIntervalsCalls)
    }

    test("an open span folds sealed notes across page boundaries without reading their actions") {
        val storage = historyStorage()
        val leading = storage.commit(historyWork(1))
        val first = storage.appendMessageCommit("first\nfull text").index
        val action = storage.commit(historyWork(2))
        val retry = storage.commit(StableRetry(1, "retry"))
        val empty = storage.appendMessageCommit("empty").index
        val last = storage.appendMessageCommit("flat tail").index
        val error = storage.commit(StableRetry(2, "second retry"))
        val trailing = storage.commit(historyWork(3))
        val counted = CountingHistoryStorage(storage)
        val full = counted.olderWindow(trailing)
        assertEquals(listOf(trailing, error, last, empty, retry, first, leading), full.items.map { it.rowKey.commitIndex })
        val group = assertIs<UnitRow.MessageGroup>(full.items[5])
        assertEquals("first\nfull text", group.message)
        assertEquals(action..retry, group.workIndexRange?.toIntRange())
        assertEquals(1, group.workItemCount)
        assertEquals(0, assertIs<UnitRow.MessageGroup>(full.items[3]).workItemCount)
        assertIs<StableMessageCommit>(assertIs<UnitRow.Stable>(full.items[2]).row.commit)
        assertEquals(2, counted.workTimeline.valuesReturned)
        assertEquals(1, counted.summarizeWorkIntervalsCalls)

        assertEquals(full.items, storage.readBackward(trailing, size = 1))
        assertEquals(full.items, storage.readForward(size = 1))
    }

    test("a sealing index emits a group even when only message commits are present") {
        val storage = historyStorage()
        val first = storage.appendMessageCommit("one").index
        val last = storage.appendMessageCommit("two").index
        val anchor = storage.commit(historyAssistant("done"))
        val page = storage.olderWindow(anchor)
        val group = assertIs<UnitRow.WorkGroup>(page.items[1])
        assertEquals(first..last, group.indexRange.toIntRange())
        assertEquals(anchor, group.anchorIndex)
        assertEquals(0, group.itemCount)
        assertEquals(2, group.messageCommitCount)
    }

    test("multi-page projection matches structural reads in both directions across sealed groups") {
        val storage = historyStorage()
        for (index in 1..2_100) {
            if (index % 3 == 0) {
                val position = index / 3
                if (position == 1 || position % 7 == 0) storage.commit(historyUser("$position"))
                else storage.commit(historyWork(index))
            } else {
                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), Instant.fromEpochSeconds(0))
            }
        }
        val expected = storage.readBackward(2_100, size = 1)
        assertEquals(expected, storage.readBackward(2_100, HistoryPaging.PageSize))
        assertEquals(expected, storage.readForward(HistoryPaging.PageSize))
    }

    test("open work page batches payloads and timestamps without crossing its cursor") {
        val mutable = historyStorage()
        mutable.commit(historyUser("prompt"))
        for (index in 2..200) {
            mutable.commit(historyWork(index), Instant.fromEpochSeconds(index.toLong()))
        }
        val counted = CountingHistoryStorage(mutable)
        val page = counted.olderWindow(200)
        assertEquals(HistoryPaging.PageSize, page.items.size)
        assertEquals(200, page.items.first().rowKey.commitIndex)
        assertEquals(137, page.items.last().rowKey.commitIndex)
        assertEquals(136, page.older.resumeIndex)
        assertEquals(HistoryPaging.PageSize + 1, counted.workTimeline.valuesReturned)
        assertEquals(1, counted.workTimeline.valueReads)
        assertEquals(0, counted.workTimeline.exactReads)
        page.items.forEach { assertEquals(1.seconds, assertIs<UnitRow.Stable>(it).elapsed) }

        val newer = counted.newerWindow(100)
        assertEquals(HistoryPaging.PageSize, newer.items.size)
        assertEquals(164, newer.items.first().rowKey.commitIndex)
        assertEquals(101, newer.items.last().rowKey.commitIndex)
        assertEquals(2, counted.workTimeline.valueReads)

        val tail = counted.newerWindow(180)
        assertEquals(20, tail.items.size, "A short newer page must not reread the already loaded suffix.")
        assertEquals(181, tail.items.last().rowKey.commitIndex)
        assertEquals(181, tail.scannedRange?.firstInclusive)
        assertNull(tail.newer.resumeIndex)
    }

    test("a singleton sealed work interval is still one work group") {
        val mutable = historyStorage()
        mutable.commit(historyUser("prompt"))
        mutable.commit(historyWork(2))
        mutable.commit(historyAssistant("done"))

        val page = mutable.olderWindow(3, size = 1)

        assertEquals(2, page.items.size)
        val group = assertIs<UnitRow.WorkGroup>(page.items[1])
        assertEquals(2..2, group.indexRange.toIntRange())
        assertEquals(1, group.itemCount)
        assertEquals(1, page.older.resumeIndex)
    }

    test("an anchor and its sealed work group are not split across pages") {
        val mutable = historyStorage()
        mutable.commit(historyUser("prompt"))
        mutable.commit(historyWork(2))
        mutable.commit(historyAssistant("done"))

        val page = mutable.olderWindow(3, size = 1)

        assertEquals(2, page.items.size)
        assertIs<UnitRow.Stable>(page.items[0])
        assertIs<UnitRow.WorkGroup>(page.items[1])
        assertEquals(1, page.older.resumeIndex)
    }

    test("compaction commit forms one index item outside the work group") {
        val mutable = historyStorage()
        mutable.commit(historyUser("prompt"))
        mutable.commit(StableContextCompaction(encryptedContent = "encrypted"))
        mutable.commit(historyWork(3))
        mutable.commit(historyAssistant("done"))
        val counted = CountingHistoryStorage(mutable)

        val page = counted.olderWindow(4)

        assertEquals(4, page.items.size)
        assertEquals(
            listOf(4, 3, 2, 1),
            page.items.map { item ->
                when (item) {
                    is UnitRow.Stable -> item.row.index
                    is UnitRow.WorkGroup -> item.indexRange.lastInclusive
                    is UnitRow.MessageGroup -> item.key.commitIndex
                }
            },
        )
        assertEquals(3..3, assertIs<UnitRow.WorkGroup>(page.items[1]).indexRange.toIntRange())
        assertEquals(
            HistoryItemKind.ContextCompaction,
            assertIs<UnitRow.Stable>(page.items[2]).descriptor().kind,
        )
        assertEquals(0, counted.workTimeline.valuesReturned)
        assertEquals(3, counted.summaryBatches.single().size)
    }

    test("one sealed work interval is one top-level item without payload reads") {
        val workCount = 50_000
        val mutable = historyStorage()
        mutable.commit(historyUser("prompt"))
        repeat(workCount) { offset ->
            mutable.commit(historyWork(offset))
        }
        val finalIndex = workCount + 2
        mutable.commit(historyAssistant("done"))

        val counted = CountingHistoryStorage(mutable)
        val started = TimeSource.Monotonic.markNow()
        val page = counted.olderWindow(finalIndex)
        val elapsed = started.elapsedNow()

        assertEquals(3, page.items.size)
        assertNull(page.older.resumeIndex)
        assertIs<UnitRow.Stable>(page.items[0])
        val group = assertIs<UnitRow.WorkGroup>(page.items[1])
        assertEquals(2..(workCount + 1), group.indexRange.toIntRange())
        assertEquals(workCount, group.itemCount)
        assertIs<UnitRow.Stable>(page.items[2])
        assertEquals(0, counted.workTimeline.exactReads)
        assertEquals(0, counted.workTimeline.valuesReturned)
        assertEquals(2, counted.summaryBatches.single().size)
        assertTrue(
            elapsed < 5.seconds,
            "Index-only projection of $workCount work items took $elapsed.",
        )
        println("index History chunk: $workCount sealed work indexes in $elapsed")
    }

    test("open work suffix reads one payload per LazyColumn demand") {
        val workCount = 20_000
        val mutable = historyStorage()
        mutable.commit(historyUser("prompt"))
        repeat(workCount) { offset ->
            mutable.commit(historyWork(offset))
        }
        val counted = CountingHistoryStorage(mutable)

        val page = counted.olderWindow(workCount + 1, size = 1)

        assertEquals(1, page.items.size)
        assertNotNull(page.older.resumeIndex)
        assertTrue(page.items.all { item -> item is UnitRow.Stable })
        assertEquals(0, counted.workTimeline.exactReads)
        assertEquals(2, counted.workTimeline.valuesReturned)
    }

    test("random index seek reads one structural chunk") {
        val mutable = historyStorage()
        repeat(20_000) { offset ->
            val index = offset + 1
            mutable.commit(historyUser("$index"))
        }
        val counted = CountingHistoryStorage(mutable)

        val page = counted.olderWindow(10_000, size = 1)

        assertEquals(1, page.items.size)
        assertEquals(
            10_000,
            assertIs<UnitRow.Stable>(page.items.first()).row.index,
        )
        assertEquals(9_999, page.older.resumeIndex)
        assertTrue(counted.indexTimeline.exactReads <= 2)
        assertEquals(0, counted.workTimeline.valuesReturned)
    }

    test("newer seek crosses one large sealed interval without payload reads") {
        val workCount = 50_000
        val mutable = historyStorage()
        mutable.commit(historyUser("prompt"))
        repeat(workCount) { offset ->
            mutable.commit(historyWork(offset))
        }
        val finalIndex = workCount + 2
        mutable.commit(historyAssistant("done"))
        val counted = CountingHistoryStorage(mutable)

        val started = TimeSource.Monotonic.markNow()
        val chunk = counted.newerWindow(1, size = 1)
        val elapsed = started.elapsedNow()

        assertEquals(2, chunk.items.size)
        assertEquals(
            finalIndex,
            assertIs<UnitRow.Stable>(chunk.items[0]).row.index,
        )
        assertEquals(
            2..(workCount + 1),
            assertIs<UnitRow.WorkGroup>(chunk.items[1]).indexRange.toIntRange(),
        )
        assertEquals(0, counted.workTimeline.exactReads)
        assertEquals(0, counted.workTimeline.valuesReturned)
        assertEquals(1, counted.summarizeWorkIntervalsCalls)
        assertTrue(
            elapsed < 5.seconds,
            "Forward index projection of $workCount sealed work items took $elapsed.",
        )
        println("newer index History chunk: $workCount sealed work indexes in $elapsed")
    }

    test("readHistoryPage and readNewerHistoryPage batch all sealed intervals into a single summarizeWorkIntervals call") {
        val mutable = historyStorage()
        for (turn in 1..20) {
            mutable.commit(historyUser("prompt $turn"))
            mutable.commit(historyWork(turn * 10 + 1))
            mutable.commit(historyWork(turn * 10 + 2))
            mutable.commit(historyAssistant("answer $turn"))
        }
        val latest = mutable.latestIndex()

        val backwardCounted = CountingHistoryStorage(mutable)
        val backwardPage = backwardCounted.olderWindow(latest, HistoryPaging.InitialLoadSize)
        assertEquals(60, backwardPage.items.size)
        assertEquals(1, backwardCounted.summarizeWorkIntervalsCalls)
        assertEquals(0, backwardCounted.workTimeline.valueReads)

        val forwardCounted = CountingHistoryStorage(mutable)
        val forwardPage = forwardCounted.newerWindow(0)
        assertEquals(60, forwardPage.items.size)
        assertEquals(1, forwardCounted.summarizeWorkIntervalsCalls)
        assertEquals(0, forwardCounted.workTimeline.valueReads)
    }

    test("turn duration lookback stops at StableTurnAborted") {
        val mutable = historyStorage()
        val t0 = Instant.fromEpochSeconds(1_000)
        mutable.commit(historyUser("aborted turn user"), t0 + 10.seconds)
        mutable.commit(StableTurnAborted(TurnAbortReason.Cancelled), t0 + 20.seconds)
        mutable.commit(historyUser("completed turn user"), t0 + 50.seconds)
        mutable.commit(historyAssistant("done"), t0 + 65.seconds)

        val page = mutable.olderWindow(4)
        assertEquals(15.seconds, assertIs<UnitRow.Stable>(page.items.first()).turnDuration)
        val clock = mutable.currentHead().revertClock
        assertEquals(t0 + 50.seconds, mutable.findTurnStartCommit(3, clock)?.createdAt)
        assertNull(mutable.findTurnStartCommit(2, clock))
    }
}

private suspend fun KodexAgentStorage.readBackward(from: Int, size: Int): List<UnitRow> {
    val items = mutableListOf<UnitRow>()
    var before = from
    while (true) {
        val page = olderWindow(before, size)
        items += page.items
        val next = page.older.resumeIndex ?: return items
        assertTrue(next < before)
        before = next
    }
}

private suspend fun KodexAgentStorage.readForward(size: Int): List<UnitRow> {
    val items = mutableListOf<UnitRow>()
    var after = 0
    while (true) {
        val page = newerWindow(after, size)
        items.addAll(0, page.items)
        val next = page.newer.resumeIndex ?: return items
        assertTrue(next > after)
        after = next
    }
}

private class CountingHistoryTimeline {
    var exactReads: Int = 0
    var valuesReturned: Int = 0
    var valueReads: Int = 0
}

private class CountingHistoryStorage(
    private val delegate: KodexAgentStorage,
) : KodexAgentStorage by delegate {
    val indexTimeline = CountingHistoryTimeline()
    val workTimeline = CountingHistoryTimeline()
    var summarizeWorkIntervalsCalls: Int = 0
    val summaryBatches = mutableListOf<List<WorkIntervalRange>>()

    override suspend fun summarizeWorkIntervals(
        ranges: List<WorkIntervalRange>,
    ): List<WorkIntervalSummary> {
        summarizeWorkIntervalsCalls += 1
        summaryBatches += ranges
        return delegate.summarizeWorkIntervals(ranges)
    }

    override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> =
        delegate.getFirstCommitsIn(range, types, limit, expectedRevertClock).also { commits ->
            record(range, types, limit, commits.size)
        }

    override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> =
        delegate.getLastCommitsIn(range, types, limit, expectedRevertClock).also { commits ->
            record(range, types, limit, commits.size)
        }

    private fun record(range: IntRange, types: Set<AgentCommitType>, limit: Int, count: Int) {
        val timeline = when (types) {
            AgentCommitType.IndexTypes -> indexTimeline
            AgentCommitType.WorkTypes -> workTimeline
            else -> return
        }
        if (range.first == range.last && limit == Int.MAX_VALUE) {
            timeline.exactReads += 1
        } else {
            timeline.valueReads += 1
            timeline.valuesReturned += count
        }
    }
}

private fun historyStorage(): HistoryTestStorage =
    HistoryTestStorage(
        KodexAgentSettings(
            cwd = AgentCwd("env-test", "."),
            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
        ),
    )

private fun historyUser(text: String): StableUserMessage =
    StableUserMessage(listOf(ContentItem.InputText(text)))

private fun historyAssistant(text: String): StableAssistantMessage =
    StableAssistantMessage(listOf(ContentItem.OutputText(text)))

private fun historyWork(index: Int): StableFallbackJsonTool =
    StableFallbackJsonTool(
        callId = "call-$index",
        name = "tool-$index",
        arguments = JsonObject(emptyMap()),
        result = JsonPrimitive("done"),
        success = true,
    )
