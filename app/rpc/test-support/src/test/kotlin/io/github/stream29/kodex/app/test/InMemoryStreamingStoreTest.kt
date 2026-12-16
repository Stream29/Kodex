package io.github.stream29.kodex.app.test

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import io.github.stream29.kodex.rpc.server.AgentOperationRejected
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

val inMemoryStreamingStoreTest by testSuite {
    test("multi-subscriber replay, mid-stream resume, and idempotent append follow T16c semantics") {
        InMemoryTurnStore().use { turns ->
            InMemoryStreamingStore(turns).use { store ->
                val agentId = AgentId(1)
                val leaseId = TurnLeaseId("lease-1")
                turns.startTurn(agentId, leaseId)
                val stream = TurnStream(RevertClock(1L), TurnClock(1L), "flow-1", 0)
                val initial = turns.getTurnState(agentId) as TurnState.Active
                val active = initial.copy(turnClock = TurnClock(1L), phase = TurnPhase.RequestLlm(stream))
                assertTrue(turns.transitionTurnState(agentId, initial, active))
                assertTrue(store.initialize(agentId, stream))
                assertFalse(store.initialize(agentId, stream))

                val d0 = StreamingDelta.PartStarted(0u)
                val d1 = StreamingDelta.ReasoningDelta(0u, "thinking ")
                val d2 = StreamingDelta.PartEnded(0u)
                val d3 = StreamingDelta.PartStarted(1u)
                val d4 = StreamingDelta.MessageDelta(1u, MessagePhase.FinalAnswer, "answer")
                val d5 = StreamingDelta.PartEnded(1u)

                assertTrue(store.append(agentId, stream.streamingCursor(0uL), d0))
                // Idempotent retry at offset 0 succeeds; conflicting payload is rejected; gap is rejected.
                assertTrue(store.append(agentId, stream.streamingCursor(0uL), d0))
                assertFalse(store.append(agentId, stream.streamingCursor(0uL), d2))
                assertFalse(store.append(agentId, stream.streamingCursor(2uL), d2))
                assertTrue(store.append(agentId, stream.streamingCursor(1uL), d1))
                assertTrue(store.append(agentId, stream.streamingCursor(2uL), d2))

                suspend fun read(offset: ULong): List<StreamingDelta> {
                    val deltas = mutableListOf<StreamingDelta>()
                    val cursor = stream.streamingCursor(offset)
                    store.follow(agentId, cursor).first { frame ->
                        assertEquals(cursor.copy(offset = offset + deltas.size.toULong()), frame.cursor)
                        when (frame) {
                            is StreamingContentFrame.Snapshot -> assertTrue(deltas.isEmpty())
                            is StreamingContentFrame.Deltas -> deltas.addAll(frame.deltas)
                        }
                        offset + deltas.size.toULong() >= 6uL
                    }
                    return deltas
                }
                val subA = async { read(0uL) }
                val subB = async { read(2uL) }

                assertTrue(store.append(agentId, stream.streamingCursor(3uL), d3))
                assertTrue(store.append(agentId, stream.streamingCursor(4uL), d4))
                assertTrue(store.append(agentId, stream.streamingCursor(5uL), d5))

                assertEquals(listOf(d0, d1, d2, d3, d4, d5), subA.await())
                assertEquals(listOf(d2, d3, d4, d5), subB.await())
            }
        }
    }

    test("parallel head updates do not invalidate active stream; retiring TurnStream terminates follow with STREAM_NOT_CURRENT") {
        InMemoryTurnStore().use { turns ->
            InMemoryStreamingStore(turns).use { store ->
                val agentId = AgentId(2)
                val leaseId = TurnLeaseId("lease-2")
                turns.startTurn(agentId, leaseId)
                val stream = TurnStream(RevertClock(1L), TurnClock(1L), "flow-2", 0)
                val initial = turns.getTurnState(agentId) as TurnState.Active
                val active = initial.copy(turnClock = TurnClock(1L), phase = TurnPhase.RequestLlm(stream))
                assertTrue(turns.transitionTurnState(agentId, initial, active))
                store.initialize(agentId, stream)

                // Out-of-range offset fails immediately.
                val oor = assertFailsWith<AgentOperationRejected> {
                    store.follow(agentId, stream.streamingCursor(5uL)).take(1).toList()
                }
                assertEquals(BusinessErrorCode.OFFSET_OUT_OF_RANGE, oor.code)

                // Simulating an A-track (AskUser) or O-track Head advance must not invalidate the active stream.
                turns.publishHead(agentId, TimelineHead(RevertClock(1L), 1))
                val observed = mutableListOf<StreamingContentFrame>()
                val gotDeltas = kotlinx.coroutines.CompletableDeferred<Unit>()
                val reader = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    assertFailsWith<AgentOperationRejected> {
                        store.follow(agentId, stream.streamingCursor(0uL)).collect {
                            observed += it
                            if (it is StreamingContentFrame.Deltas && it.cursor.offset + it.deltas.size.toULong() >= 3uL) {
                                gotDeltas.complete(Unit)
                            }
                        }
                    }
                }
                store.publish(agentId, stream, AgentStreamEvent.MessageStarted(phase = MessagePhase.Commentary))
                store.publish(agentId, stream, AgentStreamEvent.TextDelta(delta = "step 1"))
                store.publish(agentId, stream, AgentStreamEvent.PartEnded)
                gotDeltas.await()

                // Retiring RequestLlm(stream) after MainTrackCommitIndex advancement terminates follow.
                assertTrue(turns.transitionTurnState(agentId, active, active.copy(phase = TurnPhase.Running)))
                val retired = reader.await()
                assertEquals(BusinessErrorCode.STREAM_NOT_CURRENT, retired.code)
                assertIs<StreamingContentFrame.Snapshot>(observed.first())
                val deltas = observed.drop(1).flatMap { (it as StreamingContentFrame.Deltas).deltas }
                assertEquals(
                    listOf(
                        StreamingDelta.PartStarted(0u),
                        StreamingDelta.MessageDelta(0u, MessagePhase.Commentary, "step 1"),
                        StreamingDelta.PartEnded(0u),
                    ),
                    deltas,
                )
            }
        }
    }
}
