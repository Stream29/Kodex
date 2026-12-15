package io.github.stream29.kodex.agentturn.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

val acpPromptModelsTest by testSuite {
    val large = 9_007_199_254_740_993L
    val scope = AcpPromptScope(
        TurnLeaseId("lease"), TurnClock(large), large + 2, "invocation", large + 4, RevertClock(large + 6),
    )
    val control = TurnControl.AcpAwaitEvent(
        "wait:$large", scope.epoch, AwaitId(large), scope.leaseId, scope.turnClock, scope.promptSeq,
        EventOutcome.Occurred(eventId = "event", payloadJson = "{}"),
    )

    test("prompt sequence starts at zero and can advance only after clock binding") {
        val unbound = TurnState.Active(scope.leaseId)
        assertEquals(0L, unbound.promptSeq)
        assertFailsWith<IllegalArgumentException> { unbound.copy(promptSeq = 1L) }
        val bound = unbound.copy(turnClock = scope.turnClock, promptSeq = large)
        assertFailsWith<IllegalArgumentException> { bound.copy(promptSeq = -1L) }
        val encoded = TurnControlJson.encodeToString(TurnState.serializer(), bound)
        assertEquals(bound, TurnControlJson.decodeFromString(TurnState.serializer(), encoded))
    }

    test("scope and ticket enforce their distinct bounds and retain exact Long coordinates") {
        assertFailsWith<IllegalArgumentException> { scope.copy(turnClock = TurnClock(0)) }
        assertFailsWith<IllegalArgumentException> { scope.copy(promptSeq = 0L) }
        assertFailsWith<IllegalArgumentException> { scope.copy(invocationId = " ") }
        assertFailsWith<IllegalArgumentException> { scope.copy(attachmentGeneration = 0L) }
        assertFailsWith<IllegalArgumentException> { scope.copy(epoch = RevertClock(0)) }
        val encodedScope = TurnControlJson.encodeToString(AcpPromptScope.serializer(), scope)
        assertEquals(scope, TurnControlJson.decodeFromString(AcpPromptScope.serializer(), encodedScope))

        val initial = AcpWaitTicket(0L, 1L, "handle")
        assertFailsWith<IllegalArgumentException> { initial.copy(attachVersion = -1L) }
        assertFailsWith<IllegalArgumentException> { initial.copy(attachSeq = 0L) }
        assertFailsWith<IllegalArgumentException> { initial.copy(attachHandle = " ") }
        val ticket = initial.copy(attachVersion = large, attachSeq = large + 2)
        val encodedTicket = TurnControlJson.encodeToString(AcpWaitTicket.serializer(), ticket)
        assertEquals(ticket, TurnControlJson.decodeFromString(AcpWaitTicket.serializer(), encodedTicket))
    }

    test("ACP control preserves wire coordinates and ignores only queue observation in its identity") {
        assertFailsWith<IllegalArgumentException> { control.copy(commandId = " ") }
        assertFailsWith<IllegalArgumentException> { control.copy(turnClock = TurnClock(0)) }
        assertFailsWith<IllegalArgumentException> { control.copy(promptSeq = 0L) }
        val observed = control.withQueueObservation("trace", 123L)
        assertEquals(control.copy(traceparent = "trace", enqueuedAtEpochMs = 123L), observed)
        val encoded = TurnControlJson.encodeToString(TurnControl.serializer(), observed)
        val fields = TurnControlJson.parseToJsonElement(encoded).jsonObject
        assertEquals(JsonPrimitive("acp_await_event"), fields["type"])
        assertEquals(JsonPrimitive(large), fields["await_id"])
        assertEquals(JsonPrimitive(scope.leaseId.value), fields["lease_id"])
        assertEquals(JsonPrimitive(scope.turnClock.value), fields["turn_clock"])
        assertEquals(JsonPrimitive(scope.promptSeq), fields["prompt_seq"])
        assertEquals(observed, TurnControlJson.decodeFromString(TurnControl.serializer(), encoded))
        assertEquals(control.canonicalIdentity(), observed.canonicalIdentity())
        assertNotEquals(control.canonicalIdentity(), control.copy(promptSeq = scope.promptSeq + 1).canonicalIdentity())
    }

    test("sealed proof belongs to the queue entry and ACP blocks ResumeBehindSteers") {
        val entry = QueuedControlEntry.Valid("raw", 1, control)
        assertNull(entry.sealedScope)
        val sealed = entry.copy(rawToken = "wrapped", sealedScope = scope)
        assertEquals(scope, sealed.sealedScope)
        assertEquals(control, sealed.control)
        val steer = TurnControl.Steer("steer", events = emptyList())
        val resume = TurnControl.Resume("resume")
        val selection = ControlSelection.ResumeBehindSteers
        assertEquals(1, listOf(steer, resume).candidateIndex(selection))
        assertEquals(-1, listOf(steer, sealed.control, resume).candidateIndex(selection))
    }
}
