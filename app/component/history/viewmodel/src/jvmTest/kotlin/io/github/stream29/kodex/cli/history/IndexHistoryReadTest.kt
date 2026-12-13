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
        assertEquals(OpenMessageCommitSummary(note, 0, Duration.ZERO), observed.readHistoryPage(note, note).openMessageSummary)
        assertEquals(0, observed.summarizeWorkIntervalsCalls)

        val first = storage.commit(historyWork(1), timestamp = at(12))
        storage.commit(StableRetry(1, "independent"), timestamp = at(13))
        val second = storage.commit(historyWork(2), timestamp = at(15))
        val increment = assertNotNull(observed.readNewerHistoryPage(first, second, previousOpenMessage = note))
        assertEquals(OpenMessageCommitSummary(note, 2, 5.seconds), increment.openMessageSummary)
        assertEquals(1, observed.summarizeWorkIntervalsCalls)
        assertEquals(listOf(WorkIntervalRange(note + 1, second)), observed.summaryBatches.single())

        val successor = storage.appendMessageCommit("successor", timestamp = at(16)).index
        val last = storage.commit(historyWork(3), timestamp = at(17))
        val folded = assertNotNull(observed.readNewerHistoryPage(second, last, previousOpenMessage = note))
        val sealed = folded.items.filterIsInstance<HistoryProjectionItem.MessageCommitGroup>().single()
        assertEquals(2, sealed.workItemCount)
        assertEquals(5.seconds, sealed.elapsed)
        assertEquals(OpenMessageCommitSummary(successor, 1, 1.seconds), folded.openMessageSummary)
        assertEquals(2, observed.summarizeWorkIntervalsCalls)
        assertEquals(
            listOf(WorkIntervalRange(note + 1, successor - 1), WorkIntervalRange(successor + 1, last)),
            observed.summaryBatches.last(),
        )
        val end = storage.commit(historyAssistant("done"), timestamp = at(18))
        assertNull(observed.readHistoryPage(end, end).openMessageSummary)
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
        val full = counted.readHistoryPage(trailing, trailing)
        assertEquals(listOf(trailing, error, last, empty, retry, first, leading), full.items.map { it.rowKey.commitIndex })
        val group = assertIs<HistoryProjectionItem.MessageCommitGroup>(full.items[5])
        assertEquals("first\nfull text", group.message)
        assertEquals(action..retry, group.workIndexRange)
        assertEquals(1, group.workItemCount)
        assertEquals(0, assertIs<HistoryProjectionItem.MessageCommitGroup>(full.items[3]).workItemCount)
        assertIs<StableMessageCommit>(assertIs<HistoryProjectionItem.Stable>(full.items[2]).descriptor.event)
        assertEquals(2, counted.workTimeline.valuesReturned)
        assertEquals(1, counted.summarizeWorkIntervalsCalls)

        val backward = mutableListOf<HistoryProjectionItem>()
        var cursor: Int? = trailing
        while (cursor != null) {
            val page = storage.readHistoryPage(cursor, trailing, size = 1)
            backward += page.items
            cursor = page.nextOlderIndex
        }
        assertEquals(full.items, backward)
        val forward = mutableListOf<HistoryProjectionItem>()
        var after = 0
        while (true) {
            val page = storage.readNewerHistoryChunk(after, trailing) ?: break
            forward.addAll(0, page.items)
            after = page.items.first().rowKey.commitIndex
        }
        assertEquals(full.items, forward)
    }

    test("a sealing index emits a group even when only message commits are present") {
        val storage = historyStorage()
        val first = storage.appendMessageCommit("one").index
        val last = storage.appendMessageCommit("two").index
        val anchor = storage.commit(historyAssistant("done"))
        val page = storage.readHistoryPage(anchor, anchor)
        val group = assertIs<HistoryProjectionItem.WorkGroup>(page.items[1])
        assertEquals(first..last, group.indexRange)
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
        val expected = storage.readAllHistory(2_100).items
        val backward = mutableListOf<HistoryProjectionItem>()
        var cursor: Int? = 2_100
        while (cursor != null) {
            val page = storage.readHistoryPage(cursor, 2_100)
            backward += page.items
            cursor = page.nextOlderIndex
        }
        assertEquals(expected, backward)

        var forward = emptyList<HistoryProjectionItem>()
        var after = 0
        while (after < 2_100) {
            val page = storage.readNewerHistoryPage(after, 2_100) ?: break
            assertTrue(page.items.first().newestStorageIndex > after)
            forward = page.items + forward.filter { it.newestStorageIndex < page.items.last().oldestStorageIndex }
            after = page.items.first().newestStorageIndex
        }
        assertEquals(expected, forward)
    }

    test("open work page batches payloads and timestamps without crossing its cursor") {
        val mutable = historyStorage()
        mutable.commit(historyUser("prompt"))
        for (index in 2..200) {
            mutable.commit(historyWork(index), Instant.fromEpochSeconds(index.toLong()))
        }
        val counted = CountingHistoryStorage(mutable)
        val page = counted.readHistoryPage(fromInclusive = 200, snapshotIndex = 200)
        assertEquals(HistoryPaging.PageSize, page.items.size)
        assertEquals(200, page.items.first().newestStorageIndex)
        assertEquals(137, page.items.last().oldestStorageIndex)
        assertEquals(136, page.nextOlderIndex)
        assertEquals(HistoryPaging.PageSize + 1, counted.workTimeline.valuesReturned)
        assertEquals(1, counted.workTimeline.valueReads)
        assertEquals(0, counted.workTimeline.exactReads)
        page.items.forEach { assertEquals(1.seconds, assertIs<HistoryProjectionItem.Stable>(it).descriptor.elapsed) }

        val newer = counted.readNewerHistoryPage(afterExclusive = 100, snapshotIndex = 200)!!
        assertEquals(HistoryPaging.PageSize, newer.items.size)
        assertEquals(164, newer.items.first().newestStorageIndex)
        assertEquals(101, newer.items.last().oldestStorageIndex)
        assertEquals(2, counted.workTimeline.valueReads)

        val tail = counted.readNewerHistoryPage(afterExclusive = 180, snapshotIndex = 200)!!
        assertEquals(20, tail.items.size, "A short newer page must not reread the already loaded suffix.")
        assertEquals(181, tail.items.last().oldestStorageIndex)
        assertEquals(180, tail.nextOlderIndex)
    }

    test("a singleton sealed work interval is still one work group") {
        val mutable = historyStorage()
        mutable.commit(historyUser("prompt"))
        mutable.commit(historyWork(2))
        mutable.commit(historyAssistant("done"))

        val page = mutable.readHistoryChunk(fromInclusive = 3)

        assertEquals(2, page.items.size)
        val group = assertIs<HistoryProjectionItem.WorkGroup>(page.items[1])
        assertEquals(2..2, group.indexRange)
        assertEquals(1, group.itemCount)
        assertEquals(1, page.nextOlderIndex)
    }

    test("an anchor and its sealed work group are not split across pages") {
        val mutable = historyStorage()
        mutable.commit(historyUser("prompt"))
        mutable.commit(historyWork(2))
        mutable.commit(historyAssistant("done"))

        val page = mutable.readHistoryChunk(fromInclusive = 3)

        assertEquals(2, page.items.size)
        assertIs<HistoryProjectionItem.Stable>(page.items[0])
        assertIs<HistoryProjectionItem.WorkGroup>(page.items[1])
        assertEquals(1, page.nextOlderIndex)
    }

    test("compaction commit forms one index item outside the work group") {
        val mutable = historyStorage()
        mutable.commit(historyUser("prompt"))
        mutable.commit(StableContextCompaction(encryptedContent = "encrypted"))
        mutable.commit(historyWork(3))
        mutable.commit(historyAssistant("done"))
        val counted = CountingHistoryStorage(mutable)

        val page = counted.readAllHistory(fromInclusive = 4)

        assertEquals(4, page.items.size)
        assertEquals(
            listOf(4, 3, 2, 1),
            page.items.map { item ->
                when (item) {
                    is HistoryProjectionItem.Stable -> item.descriptor.index
                    is HistoryProjectionItem.WorkGroup -> item.indexRange.last
                    is HistoryProjectionItem.MessageCommitGroup -> item.key.commitIndex
                }
            },
        )
        assertEquals(3..3, assertIs<HistoryProjectionItem.WorkGroup>(page.items[1]).indexRange)
        assertEquals(
            HistoryItemKind.ContextCompaction,
            assertIs<HistoryProjectionItem.Stable>(page.items[2]).descriptor.kind,
        )
        assertEquals(0, counted.workTimeline.valuesReturned)
        // Each anchor checks its own index too: the compaction group may also contain Work.
        assertEquals(3, counted.summarizeWorkIntervalsCalls)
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
        val page = counted.readAllHistory(fromInclusive = finalIndex)
        val elapsed = started.elapsedNow()

        assertEquals(3, page.items.size)
        assertEquals(null, page.nextOlderIndex)
        assertIs<HistoryProjectionItem.Stable>(page.items[0])
        val group = assertIs<HistoryProjectionItem.WorkGroup>(page.items[1])
        assertEquals(2..(workCount + 1), group.indexRange)
        assertEquals(workCount, group.itemCount)
        assertIs<HistoryProjectionItem.Stable>(page.items[2])
        assertEquals(0, counted.workTimeline.exactReads)
        assertEquals(0, counted.workTimeline.valuesReturned)
        assertEquals(2, counted.summarizeWorkIntervalsCalls)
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

        val page = counted.readHistoryChunk(fromInclusive = workCount + 1)

        assertEquals(1, page.items.size)
        assertNotNull(page.nextOlderIndex)
        assertTrue(page.items.all { item -> item is HistoryProjectionItem.Stable })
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

        val page = counted.readHistoryChunk(fromInclusive = 10_000)

        assertEquals(1, page.items.size)
        assertEquals(
            10_000,
            assertIs<HistoryProjectionItem.Stable>(page.items.first()).descriptor.index,
        )
        assertEquals(9_999, page.nextOlderIndex)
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
        val chunk = assertNotNull(
            counted.readNewerHistoryChunk(
                afterExclusive = 1,
                snapshotIndex = finalIndex,
            ),
        )
        val elapsed = started.elapsedNow()

        assertEquals(2, chunk.items.size)
        assertEquals(
            finalIndex,
            assertIs<HistoryProjectionItem.Stable>(chunk.items[0]).descriptor.index,
        )
        assertEquals(
            2..(workCount + 1),
            assertIs<HistoryProjectionItem.WorkGroup>(chunk.items[1]).indexRange,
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
        val backwardPage = backwardCounted.readHistoryPage(fromInclusive = latest, snapshotIndex = latest, size = 192)
        assertEquals(60, backwardPage.items.size)
        assertEquals(1, backwardCounted.summarizeWorkIntervalsCalls)
        assertEquals(0, backwardCounted.workTimeline.valueReads)

        val forwardCounted = CountingHistoryStorage(mutable)
        val forwardPage = assertNotNull(forwardCounted.readNewerHistoryPage(afterExclusive = 0, snapshotIndex = latest))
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

        val page = mutable.readHistoryPage(fromInclusive = 4, snapshotIndex = 4)
        val finalItem = assertIs<HistoryProjectionItem.Stable>(page.items.first())
        assertEquals(15.seconds, finalItem.descriptor.turnDuration)

        val resolver = HistoryTurnDurationResolver(mutable)
        assertEquals(15.seconds, resolver.finalDuration(finalIndex = 4, finalCreatedAt = t0 + 65.seconds))
        assertEquals(t0 + 50.seconds, resolver.activeTurnStartTimestamp(atIndex = 3))
        assertEquals(null, resolver.activeTurnStartTimestamp(atIndex = 2))
    }
}

private suspend fun KodexAgentStorage.readAllHistory(
    fromInclusive: Int,
): LoadedHistoryChunk {
    val items = mutableListOf<HistoryProjectionItem>()
    var nextIndex: Int? = fromInclusive
    while (nextIndex != null) {
        val chunk = readHistoryChunk(nextIndex)
        items += chunk.items
        nextIndex = chunk.nextOlderIndex
    }
    return LoadedHistoryChunk(items, null)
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
