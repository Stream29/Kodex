package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessSseLimitReason
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.BusinessRejected
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList

private fun CloudBusinessSubscriptions.hasNoReadersOrFrames(): Boolean =
    snapshot().let { it.pending == 0 && it.open == 0 && it.inFlightBytes == 0 }

val cloudBusinessSubscriptionsTest by testSuite {
    test("A50 forwards equal heads when live ACP options change without a commit") {
        val head = TimelineHead(RevertClock(1), 4)
        assertEquals(listOf(head, head), StatelessAgentRoutes.headChanges.validateStream(flowOf(head, head)).toList())
        with(GlobalBusinessRoutes) {
            assertFalse(listAllSchedules.awaitsFirstSnapshot())
            assertFalse(getProviderAccountUsage.awaitsFirstSnapshot())
            assertFalse(getAcpClientAccountUsage.awaitsFirstSnapshot())
        }
    }

    test("SSE waits for the four stateless snapshots but not the A54 live tap") {
        assertEquals(
            StatelessAgentRoutes.subscriptions,
            StatelessAgentRoutes.subscriptions.filter { it.awaitsFirstSnapshot() },
        )
        assertFalse(GlobalBusinessRoutes.turnErrors.awaitsFirstSnapshot())
    }

    test("A53 requires a snapshot and validates within one cold collection") {
        val spec = StatelessAgentRoutes.streamingContent
        val cursor = StreamingCursor(RevertClock(3), TurnClock(4), "stream-test", 7uL)
        val snapshot = StreamingContentFrame.Snapshot(cursor)
        val delta = StreamingContentFrame.Deltas(cursor, listOf(StreamingDelta.PartStarted(0u)))
        var collections = 0
        val frames = spec.validateStream(flow {
            collections++
            emit(snapshot)
            emit(delta)
        })
        assertEquals(0, collections)
        assertEquals(listOf(snapshot, delta), frames.toList())
        assertEquals(1, collections)

        assertFailsWith<IllegalStateException> { spec.validateStream(flowOf(delta)).toList() }
        assertEquals(
            BusinessErrorCode.UNAVAILABLE,
            assertFailsWith<BusinessRejected> { spec.validateStream(emptyFlow()).toList() }.code,
        )
        assertEquals(
            BusinessErrorCode.STREAM_NOT_RETAINED,
            assertFailsWith<BusinessRejected> {
                spec.validateStream(flow { rejectBusiness(BusinessErrorCode.STREAM_NOT_RETAINED) }).toList()
            }.code,
        )
    }

    test("SSE frame reservations are bounded and double close cannot credit bytes twice") {
        coroutineScope {
            val registry = CloudBusinessSubscriptions(this, CloudBackendServerConfig(), frameBudget = 64)
            val first = registry.reserveFrame(48)
            registry.reserveFrame(16).use {
                val rejected = assertFailsWith<BusinessRejected> { registry.reserveFrame(1) }
                assertEquals(BusinessSseLimitReason.FrameBudget, rejected.sseLimit)
                first.close()
                first.close()
                assertEquals(16, registry.snapshot().inFlightBytes)
            }
            registry.reserveFrame(64).use { assertEquals(64, registry.snapshot().inFlightBytes) }
            assertEquals(64, registry.snapshot().peakInFlightBytes)
            assertTrue(registry.hasNoReadersOrFrames())
        }
    }
}
