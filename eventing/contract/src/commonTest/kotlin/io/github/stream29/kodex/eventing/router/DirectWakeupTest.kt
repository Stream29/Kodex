package io.github.stream29.kodex.eventing.router

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.DynamicEventRecordPayload
import io.github.stream29.kodex.eventbus.contract.PendingEvent
import io.github.stream29.kodex.eventbus.contract.decodeBody
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

val directWakeupTest by testSuite {
    val owner = AgentId(3)
    val observer = AgentId(12)
    val time = Instant.fromEpochSeconds(10, 123_456_000)
    val deadline = time + 24.hours

    test("emission takes the sorted union and only the answer owner targets the resolved revert clock") {
        val id = "agent:3:ask:7:2:resolved"
        val body = DynamicEventBody.AskAnswered(
            owner, RevertClock(7), AskId(2), RequestUserInputArgs(emptyList()),
            RequestUserInputResponse(emptyMap()), time,
        )
        val fact = PendingEvent(id, payload = DynamicEventRecordPayload(owner, body), deadline = deadline)
        val wakeups = fact.emissionWakeups(listOf(observer, owner, AgentId(1)))
        assertEquals(listOf(AgentId(1), owner, observer), wakeups.map { it.agentId })
        for (wakeup in wakeups) {
            assertEquals(time, wakeup.createdAt)
            val steer = assertIs<TurnControl.Steer>(wakeup.command)
            assertEquals("event:$id:${wakeup.agentId.value}", steer.commandId)
            assertEquals(steer.commandId, steer.sourceEventId)
            assertEquals(owner, steer.ownerAgentId)
            val occurred = assertNotNull(steer.occurredEvent)
            assertEquals(id, occurred.eventId)
            assertEquals(time, occurred.occurredAt)
            assertEquals(owner, occurred.ownerAgentId)
            assertEquals(body, occurred.decodeBody())
            if (wakeup.agentId == owner) {
                assertEquals(RevertClock(7), steer.targetRevertClock)
                assertIs<StableAskUserEvent>(steer.events.single())
            } else {
                assertNull(steer.targetRevertClock)
                assertEquals(id, assertIs<Work.Event.DynamicEventObserved>(steer.events.single()).eventId)
            }
        }
    }

    test("target deletion settles listeners without an owner delivery or deleted target metadata") {
        val body = DynamicEventBody.TargetDeleted
        val payload = DynamicEventRecordPayload(body = body)
        val fact = PendingEvent("agent:7:completed", payload = payload, deadline = deadline)
        assertNull(body.toOwnerSteerableOrNull())
        assertEquals(emptyList(), fact.emissionWakeups(emptyList()))
        val wakeup = fact.emissionWakeups(listOf(observer)).single()
        assertEquals(observer, wakeup.agentId)
        val steer = assertIs<TurnControl.Steer>(wakeup.command)
        assertNull(steer.ownerAgentId)
        assertIs<Work.Event.DynamicEventObserved>(steer.events.single())
        val occurred = assertNotNull(steer.occurredEvent)
        assertEquals("""{"type":"target_deleted"}""", occurred.payloadJson)
        assertEquals(body, occurred.decodeBody())
    }

    test("late terminal registration reuses the frozen command only for the new listener") {
        val ref = ScriptRunRef.fromSequence(42L)
        val body = DynamicEventBody.ScriptRunExited(ref, "build", "make", StableScriptRunExitedEvent.Status.Exited, 0)
        val id = "terminal:${ref.value}:exited"
        val fact = PendingEvent(id, payload = DynamicEventRecordPayload(owner, body), deadline = deadline)
        val unowned = fact.copy(payload = DynamicEventRecordPayload(body = body))
        assertEquals(emptyList(), unowned.emissionWakeups(emptyList()))
        val wakeups = fact.emissionWakeups(listOf(observer))
        assertEquals(listOf(owner, observer), wakeups.map { it.agentId })
        val ownerCommand = assertIs<TurnControl.Steer>(wakeups.first().command)
        assertIs<StableScriptRunExitedEvent>(ownerCommand.events.single())
        assertNull(ownerCommand.targetRevertClock)
        val late = fact.lateTerminalWakeup(observer)
        assertEquals(observer, late.agentId)
        assertNull(late.createdAt)
        assertEquals(wakeups.last().command, late.command)
        assertIs<Work.Event.DynamicEventObserved>(assertIs<TurnControl.Steer>(late.command).events.single())
    }

    test("distinct commits at the same completion address produce distinct delivery keys") {
        for (commit in listOf(41, 42)) {
            val body = DynamicEventBody.SubagentCompleted(
                AgentId(7), owner, AgentCompletionOutcome.Success, sourceEventId = "completion-commit:$commit",
            )
            val fact = PendingEvent(
                "agent:7:completed", payload = DynamicEventRecordPayload(owner, body), deadline = deadline,
            )
            val wakeup = fact.emissionWakeups(emptyList()).single()
            assertEquals(owner, wakeup.agentId)
            val steer = assertIs<TurnControl.Steer>(wakeup.command)
            assertEquals("event:completion-commit:$commit:3", steer.commandId)
            assertEquals(steer.commandId, steer.sourceEventId)
            assertEquals("agent:7:completed", steer.occurredEvent?.eventId)
        }
    }
}
