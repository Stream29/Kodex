package io.github.stream29.kodex.cli.rpc

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.agentstorage.contract.ChildMatch
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.Row
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.cli.history.HistoryProjectionPort
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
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
    test("completion advances only after a complete prefix and resets on history replacement") {
        runTest {
            val parent = ParentHistoryFixture()
            val updates = Channel<Boolean>(Channel.UNLIMITED)
            parent.publish(300)
            parent.reply = { query ->
                if (query.beforeRowExclusive == null) ChildMatch.ScanBudgetReached(45) else ChildMatch.NotFound
            }
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                parent.observeSubagentCompletionAnchor(AgentId(91)) { parent.active }.collect { updates.send(it) }
            }
            runCurrent()
            assertFalse(updates.tryReceive().getOrThrow())
            assertEquals(listOf(null, Row(45, 0)), parent.requests.map { it.beforeRowExclusive })
            parent.reply = { ChildMatch.NotFound }
            parent.publish(301)
            runCurrent()
            assertTrue(updates.tryReceive().isFailure)
            parent.reply = { it.matched(302, 1) }
            parent.publish(302)
            runCurrent()
            assertTrue(updates.tryReceive().getOrThrow())
            assertEquals(listOf(-1, -1, 300, 301), parent.requests.map { it.afterExclusive })
            assertTrue(parent.requests.all { it.childId == AgentId(91) && it.event == ChildKind.Completion })
            parent.publish(303)
            runCurrent()
            assertEquals(4, parent.requests.size)
            parent.reply = { ChildMatch.NotFound }
            parent.publish(303, 42)
            runCurrent()
            assertFalse(updates.tryReceive().getOrThrow())
            assertEquals(-1, parent.requests.last().afterExclusive)
            assertTrue(updates.tryReceive().isFailure)
        }
    }

    test("bounded child event search retains the parent head and exact ordinal across pages") {
        val parent = ParentHistoryFixture()
        parent.publish(300)
        parent.reply = { query ->
            if (query.beforeRowExclusive == null) {
                parent.publish(301)
                ChildMatch.ScanBudgetReached(45)
            } else query.matched(3, 1)
        }
        assertEquals(SubagentReturnAnchorResult.Found(3, RevertClock(41), 1), parent.find())
        assertEquals(listOf(null, Row(45, 0)), parent.requests.map { it.beforeRowExclusive })
        assertTrue(parent.requests.all { it.atHead.headIndex == 300 && it.event == ChildKind.Creation })
    }

    test("missing, reused positions, invalidation and failed reads have distinct outcomes") {
        val parent = ParentHistoryFixture()
        assertEquals(SubagentReturnAnchorResult.Missing(-1), parent.find())
        assertTrue(parent.requests.isEmpty())
        parent.publish(3)
        parent.reply = {
            parent.publish(3, 42)
            it.matched(3)
        }
        assertEquals(SubagentReturnAnchorResult.Invalidated, parent.find())
        parent.reply = { ChildMatch.NotFound }
        assertEquals(SubagentReturnAnchorResult.Missing(3), parent.find())
        parent.reply = { it.matched(3) }
        assertEquals(SubagentReturnAnchorResult.Found(3, RevertClock(42), 0), parent.find())
        parent.reply = { parent.active = false; it.matched(3) }
        assertEquals(SubagentReturnAnchorResult.Invalidated, parent.find())
        parent.active = true
        parent.reply = { throw RevertClockMismatchException(RevertClock(42), RevertClock(43)) }
        assertEquals(SubagentReturnAnchorResult.Invalidated, parent.find())
        val failure = IllegalArgumentException("fixture read failure")
        parent.reply = { throw failure }
        assertSame(failure, assertIs<SubagentReturnAnchorResult.ReadFailed>(parent.find()).cause)
        parent.reply = { throw CancellationException("fixture cancellation") }
        assertFailsWith<CancellationException> { parent.find() }
    }
}

private fun AgentHistoryQuery.ChildEvent.matched(index: Int, ordinal: Int = 0): ChildMatch.Matched {
    val commit = when (event) {
        ChildKind.Creation -> StableSubagentCreatedEvent(childId)
        ChildKind.Completion -> StableSubagentCompletedEvent(childId)
    }
    return ChildMatch.Matched(IndexedAgentCommit(index, commit, Instant.DISTANT_PAST, ordinal))
}

private class ParentHistoryFixture : HistoryProjectionPort {
    override val agentId = AgentId(1)
    override val head = MutableStateFlow(TimelineHead(RevertClock(41), -1))
    override val initialWindow: AgentHistoryResult.Window? = null
    override val publishedCore = MutableStateFlow<AgentSnapshotResult?>(null)
    var active = true
    val requests = mutableListOf<AgentHistoryQuery.ChildEvent>()
    var reply: (AgentHistoryQuery.ChildEvent) -> ChildMatch = { error("Unexpected child event read") }

    fun publish(index: Int, generation: Long = head.value.revertClock.value) {
        head.value = TimelineHead(RevertClock(generation), index)
    }

    override suspend fun read(query: AgentHistoryQuery): AgentHistoryResult.ChildEvent {
        require(query is AgentHistoryQuery.ChildEvent)
        requests += query
        val match = reply(query)
        val checked = if (match is ChildMatch.ScanBudgetReached) query.afterExclusive
            else query.beforeRowExclusive?.commitIndex?.minus(1) ?: query.atHead.headIndex
        return AgentHistoryResult.ChildEvent(query.atHead, match, checked)
    }

    suspend fun find() = findSubagentReturnAnchor(this, AgentId(91), ChildKind.Creation) { active }
}
