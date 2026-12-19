package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.contract.DynamicEventAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.SealedAcpWaitConsumptionResult
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.AcpPromptScope
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import kotlinx.coroutines.CancellationException
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock

private suspend fun verifyConsumption(
    result: SealedAcpWaitConsumptionResult,
    expectedCalls: List<String>,
    publishFailure: Exception? = null,
) {
    val agent = AgentId(1)
    val scope = AcpPromptScope(TurnLeaseId("lease"), TurnClock(1), 1, "invocation", 1, RevertClock(1))
    val frontier = MainTrackFrontier(scope.epoch, scope.turnClock, 4)
    val current = TimelineHead(scope.epoch, 6)
    val control = TurnControl.AcpAwaitEvent(
        "wait:1", scope.epoch, AwaitId(1), scope.leaseId, scope.turnClock, scope.promptSeq,
        EventOutcome.Occurred("event", payloadJson = "{}", ownerAgentId = agent),
    )
    val entry = QueuedControlEntry.Valid("sealed", 0, control, scope)
    val calls = mutableListOf<String>()
    val type = DynamicEventAgentStorage::class.java
    val storage = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
        // Value-class parameters add a JVM suffix to the storage method name.
        when (method.name.substringBefore('-')) {
            "consumeSealedAcpWaitIfAt" -> result.also { calls.add("consume") }
            "currentHead" -> current.also { calls.add("read") }
            else -> error("Unexpected storage operation: $method")
        }
    } as DynamicEventAgentStorage
    InMemoryTurnStore().use { delegate ->
        val store = object : TurnStore by delegate {
            override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {
                assertEquals(agent, agentId)
                assertEquals(current, head)
                calls.add("publish")
                if (publishFailure != null) throw publishFailure
            }

            override suspend fun ackControl(
                agentId: AgentId, leaseId: TurnLeaseId, rawToken: String, expectedVersion: Long?, expectedIndex: Int?,
            ): Boolean {
                assertEquals(agent, agentId)
                assertEquals(scope.leaseId, leaseId)
                assertEquals(entry.rawToken, rawToken)
                assertEquals(7L, expectedVersion)
                assertEquals(entry.index, expectedIndex)
                calls.add("ack")
                return true
            }
        }
        val lifecycle = AcpWaitLifecycle(storage, store, agent, scope.leaseId, Clock.System)
        if (publishFailure is CancellationException) {
            assertSame(publishFailure, assertFailsWith<CancellationException> { lifecycle.consume(entry, frontier, 7) })
        } else {
            assertTrue(lifecycle.consume(entry, frontier, 7))
        }
        assertEquals(expectedCalls, calls)
    }
}

internal val acpWaitLifecycleTest by testSuite {
    val published = listOf("consume", "read", "publish", "ack")
    test("consumption without a commit acknowledges without publishing") {
        verifyConsumption(SealedAcpWaitConsumptionResult(false, null), listOf("consume", "ack"))
    }
    test("a new Owner commit publishes the current head before acknowledgement") {
        verifyConsumption(SealedAcpWaitConsumptionResult(false, 5), published)
    }
    test("publication failure does not prevent acknowledgement") {
        verifyConsumption(SealedAcpWaitConsumptionResult(false, 5), published, IllegalStateException("offline"))
    }
    test("publication cancellation leaves the sealed entry for recovery") {
        verifyConsumption(
            SealedAcpWaitConsumptionResult(false, 5), listOf("consume", "read", "publish"), CancellationException("stop"),
        )
    }
    test("replay republishes a possibly missed head before acknowledgement") {
        verifyConsumption(SealedAcpWaitConsumptionResult(true, null), published)
    }
}
