package io.github.stream29.kodex.cli.rpc

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
val subagentReturnAnchorsTest by testSuite {
    test("observing completion skips other children, reads new indexes, and resets on history replacement") {
        runTest {
            val store = ParentHistoryFixture()
            val updates = Channel<Boolean>(Channel.UNLIMITED)
            store.rows = listOf(created(3, 91))
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                store.observeSubagentCompletionAnchor(store.head, AgentId(91)) { store.active }.collect { updates.send(it) }
            }
            runCurrent()
            assertFalse(updates.tryReceive().getOrThrow())
            store.rows = store.rows + completed(4, 92)
            runCurrent()
            assertTrue(updates.tryReceive().isFailure)
            store.rows = store.rows + completed(5, 91)
            runCurrent()
            assertTrue(updates.tryReceive().getOrThrow())
            assertEquals(listOf(0..3, 4..4, 5..5), store.requests.map { it.first })

            store.rows = store.rows + completed(6, 92)
            runCurrent()
            assertTrue(updates.tryReceive().isFailure)
            assertEquals(3, store.requests.size)

            store.rows = listOf(created(3, 91), completed(5, 92), completed(6, 92))
            store.revert()
            runCurrent()
            assertFalse(updates.tryReceive().getOrThrow())
            assertTrue(updates.tryReceive().isFailure)
        }
    }

    test("creation and completion search separate bounded pages on the supplied parent") {
        val store = ParentHistoryFixture()
        val a = 91
        val b = 92
        store.rows = listOf(created(3, a), completed(5, a)) +
            (6..160).flatMap { index ->
                if (index % 2 == 0) listOf(created(index, b), created(index, b + 1, ordinal = 1))
                else listOf(completed(index, b), completed(index, b + 1, ordinal = 1))
            }
        assertEquals(SubagentReturnAnchorResult.Found(3, RevertClock(41)), store.find(a, AgentCommitType.EventSubagentCreated))
        assertEquals(listOf(0..160, 0..33), store.requests.map { it.first })
        assertTrue(store.requests.all { it.second == setOf(AgentCommitType.EventSubagentCreated) })
        store.requests.clear()
        assertEquals(SubagentReturnAnchorResult.Found(5, RevertClock(41)), store.find(a, AgentCommitType.EventSubagentCompleted))
        assertEquals(2, store.requests.size)
        assertTrue(store.requests.all { it.second == setOf(AgentCommitType.EventSubagentCompleted) })
        assertEquals(SubagentReturnAnchorResult.Found(159, RevertClock(41)), store.find(b, AgentCommitType.EventSubagentCompleted))
    }

    test("missing, reused positions, invalidation and failed reads have distinct outcomes") {
        val store = ParentHistoryFixture()
        val type = AgentCommitType.EventSubagentCreated
        assertEquals(SubagentReturnAnchorResult.Missing, store.find(91, type))
        assertTrue(store.requests.isEmpty())
        store.rows = listOf(created(3, 91))
        store.afterRead = {
            store.revert()
            store.rows = listOf(created(3, 92))
        }
        assertEquals(SubagentReturnAnchorResult.Invalidated, store.find(91, type))
        store.afterRead = {}
        assertEquals(SubagentReturnAnchorResult.Missing, store.find(91, type))
        assertEquals(SubagentReturnAnchorResult.Found(3, RevertClock(42)), store.find(92, type))
        store.afterRead = { store.active = false }
        assertEquals(SubagentReturnAnchorResult.Invalidated, store.find(92, type))
        store.active = true
        store.afterRead = { throw RevertClockMismatchException(RevertClock(42), RevertClock(43)) }
        assertEquals(SubagentReturnAnchorResult.Invalidated, store.find(92, type))
        val failure = IllegalArgumentException("fixture read failure")
        store.afterRead = { throw failure }
        assertSame(failure, assertIs<SubagentReturnAnchorResult.ReadFailed>(store.find(92, type)).cause)
        store.afterRead = { throw CancellationException("fixture cancellation") }
        assertFailsWith<CancellationException> { store.find(92, type) }
    }
}

private fun created(index: Int, child: Int, ordinal: Int = 0) =
    IndexedAgentCommit(index, StableSubagentCreatedEvent(AgentId(child)), Instant.DISTANT_PAST, ordinal = ordinal)

private fun completed(index: Int, child: Int, ordinal: Int = 0) =
    IndexedAgentCommit(index, StableSubagentCompletedEvent(AgentId(child)), Instant.DISTANT_PAST, ordinal = ordinal)

private class ParentHistoryFixture : KodexAgentStorage {
    val head = MutableStateFlow(TimelineHead(RevertClock(41), -1))
    var rows = emptyList<IndexedAgentCommit>()
        set(value) {
            field = value
            head.value = head.value.copy(headIndex = value.lastOrNull()?.index ?: -1)
        }
    var active = true
    var afterRead: () -> Unit = {}
    val requests = mutableListOf<Pair<IntRange, Set<AgentCommitType>>>()
    fun revert() {
        head.value = head.value.copy(revertClock = RevertClock(head.value.revertClock.value + 1))
    }
    override suspend fun currentHead(): TimelineHead = error("Use the observed Head")
    override suspend fun currentMainTrackFrontier(): MainTrackFrontier = error("Unexpected frontier read")
    override suspend fun countCommitsIn(
        range: IntRange, types: Set<AgentCommitType>, expectedRevertClock: RevertClock?,
    ): Int = error("Unexpected count")
    override suspend fun getFirstCommitsIn(
        range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = error("Expected a descending-page search")

    override suspend fun getLastCommitsIn(
        range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        assertEquals(64, limit)
        assertEquals(head.value.revertClock, expectedRevertClock)
        requests += range to types
        val result = rows.filter { it.index in range && it.commit.commitType in types }
            .groupBy { it.index }.values.toList().takeLast(limit).flatten()
        afterRead()
        return result
    }

    suspend fun find(child: Int, type: AgentCommitType): SubagentReturnAnchorResult =
        findSubagentReturnAnchor(this, head, AgentId(child), type) { active }
}
