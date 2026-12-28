package io.github.stream29.kodex.eventbus.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

val dynamicEventIdTest by testSuite {
    test("DynamicEventId encode and parse form a strict bijection including lexical zeros") {
        val v8Ref = ScriptRunRef.fromSequence(123456789L)
        val cases = listOf(
            DynamicEventId.Exited(v8Ref) to "terminal:${v8Ref.value}:exited",
            DynamicEventId.Resolved(AgentId(0), RevertClock(0L), AskId(0)) to "agent:0:ask:0:0:resolved",
            DynamicEventId.Resolved(AgentId(42), RevertClock(7L), AskId(3)) to "agent:42:ask:7:3:resolved",
            DynamicEventId.Completed(AgentId(0)) to "agent:0:completed",
            DynamicEventId.Completed(AgentId(43)) to "agent:43:completed",
            DynamicEventId.Stopped(AgentId(42), TurnClock(1L)) to "agent:42:stopped:1",
            DynamicEventId.Stopped(AgentId(42), TurnClock(Long.MAX_VALUE)) to "agent:42:stopped:${Long.MAX_VALUE}",
        )
        for ((id, canonical) in cases) {
            assertEquals(canonical, id.encode())
            assertEquals(id, parseDynamicEventId(canonical))
            assertEquals(canonical, parseDynamicEventId(canonical).encode())
        }
    }

    test("DynamicEventId parser rejects leading zeros, non-positive pos segments, overflows, bad refs, and whitespace") {
        val invalid = listOf(
            "",
            "terminal:short:exited",
            "terminal:AAAAAAAAAAAAAAAAAAAAAB:exited", // bad last base64url char
            "terminal:AAAAAAAAAAAAAAAAAAAAAA:exited:extra",
            "agent:01:ask:1:1:resolved",
            "agent:1:ask:01:1:resolved",
            "agent:1:ask:1:01:resolved",
            "agent:-1:ask:1:1:resolved",
            "agent:2147483648:ask:1:1:resolved", // Int overflow
            "agent:1:ask:9223372036854775808:1:resolved", // Long overflow
            "agent:1:completed:00",
            "agent:1:completed:-1",
            "agent:1:stopped:0", // pos must be >= 1
            "agent:1:stopped:01",
            "schedule:1:fired:1",
            "schedule:1:fire:1",
            "await:0:timeout",
            "await:01:timeout",
            "await:9223372036854775808:timeout",
            " agent:1:stopped:1",
            "agent:1:stopped:1 ",
            "AGENT:1:stopped:1",
        )
        for (raw in invalid) {
            assertNull(parseDynamicEventIdOrNull(raw), "Expected null for invalid event id: '$raw'")
            assertFailsWith<IllegalArgumentException>("Expected failure for invalid event id: '$raw'") {
                parseDynamicEventId(raw)
            }
        }
    }

    test("script exit aliases normalize to canonical internal exit keys and reject invalid spellings") {
        val refs = listOf(
            ScriptRunRef.fromSequence(123456789L),
            ScriptRunRef.forAgent(12, 7L),
            ScriptRunRef.forCli(9L),
            ScriptRunRef("AAAAAAAAAAAAAAAAAAAAAA"),
        )
        for (ref in refs) {
            val publicId = "script:${ref.value}:exited"
            val internalId = "terminal:${ref.value}:exited"
            assertEquals(DynamicEventId.Exited(ref), parseDynamicEventId(publicId))
            assertEquals(internalId, parseDynamicEventId(publicId).encode())
            assertEquals(parseDynamicEventId(internalId), parseDynamicEventId(publicId))
        }
        val invalid = listOf(
            "script:exited",
            "script::exited",
            "script:short:exited",
            "script:AAAAAAAAAAAAAAAAAAAAAB:exited",
            "script:AAAAAAAAAAAAAAAAAAAAAA:exited:extra",
            "script:01:7:exited",
            "script:12:0:exited",
            "script:12:01:exited",
            "script:12:7:8:exited",
            "script:bad ref:exited",
            "script:terminal:12:exited",
            "terminal:script:12:exited",
            " script:12:7:exited",
            "script:12:7:exited ",
            "SCRIPT:12:7:exited",
        )
        for (raw in invalid) {
            assertNull(parseDynamicEventIdOrNull(raw), "Expected null for invalid script event id: '$raw'")
            assertFailsWith<IllegalArgumentException>("Expected failure for invalid script event id: '$raw'") {
                parseDynamicEventId(raw)
            }
        }
    }

    test("observed, flat and legacy wrapped outcomes expose the same body independently of ownership") {
        val agent = AgentId(7)
        val ref = ScriptRunRef.fromSequence(42L)
        val events = listOf(
            Triple(
                DynamicEventId.Exited(ref),
                DynamicEventBody.ScriptRunExited(
                    ref, "Build", "make", StableScriptRunExitedEvent.Status.Exited, 0,
                ),
                """{"type":"terminal_exited","terminal_id":"S0RYVAAAgACAAAAAAAAAKg","name":"Build","command":"make","status":"exited","exit_code":0}""",
            ),
            Triple(
                DynamicEventId.Resolved(agent, RevertClock(0), AskId(2)),
                DynamicEventBody.AskAnswered(
                    agent, RevertClock(0), AskId(2), RequestUserInputArgs(emptyList()),
                    RequestUserInputResponse(emptyMap()), Instant.fromEpochMilliseconds(0),
                ),
                """{"type":"ask_answered","agent_id":7,"resolved_revert_clock":0,"ask_id":2,"questions":{"questions":[]},"response":{"answers":{}},"answered_at":"1970-01-01T00:00:00Z"}""",
            ),
            Triple(
                DynamicEventId.Completed(agent),
                DynamicEventBody.SubagentCompleted(agent, AgentId(3), AgentCompletionOutcome.Success),
                """{"type":"subagent_completed","child_agent_id":7,"parent_agent_id":3,"outcome":"success"}""",
            ),
            Triple(
                DynamicEventId.Stopped(agent, TurnClock(4)),
                DynamicEventBody.AgentStopped(agent, TurnClock(4)),
                """{"type":"agent_stopped","agent_id":7,"turn_clock":4}""",
            ),
        )
        for ((id, body, bodyWire) in events) {
            val bodyElement = Json.parseToJsonElement(bodyWire)
            val record = DynamicEventRecordPayload(agent, body)
            val legacy = """{"owner_agent_id":7,"auth_scope":{"creator_principal":"internal"},"body":$bodyWire}"""
            assertEquals(record, DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), legacy))
            assertFalse("auth_scope" in DynamicEventJson.encodeToJsonElement(DynamicEventRecordPayload.serializer(), record).jsonObject)
            val row = PendingEvent(id.encode(), payload = record, deadline = Instant.fromEpochSeconds(100_000))
            val occurred = checkNotNull(row.toOccurredOrNull())
            assertEquals(agent, occurred.ownerAgentId)
            assertEquals(bodyElement, Json.parseToJsonElement(occurred.payloadJson))
            for (value in listOf(occurred, occurred.copy(payloadJson = legacy))) {
                assertEquals(bodyElement, value.publicPayloadElement())
                assertEquals(body, value.decodeBody())
                assertEquals(id.encode(), value.ownerSourceEventId())
            }
            val observed = record.toObservedSteerable(id.encode())
            assertEquals(id.encode(), observed.eventId)
            assertEquals(CommitType.WorkEvent, observed.commitType)
            assertEquals(bodyElement, observed.payload)
            assertEquals(observed, record.copy(ownerAgentId = null).toObservedSteerable(id.encode()))
            assertEquals(body is DynamicEventBody.AgentStopped, record.toOwnerSteerableOrNull() == null)
            assertNull(record.copy(ownerAgentId = null).toOwnerSteerableOrNull())
        }
    }

    test("a pending event has listeners or an expiring payload") {
        val id = DynamicEventId.Completed(AgentId(7)).encode()
        val pending = PendingEvent(id, listOf(AgentId(0)))
        val payload = DynamicEventRecordPayload(body = DynamicEventBody.AgentStopped(AgentId(7), TurnClock(1)))
        val deadline = Instant.fromEpochMilliseconds(0) + DefaultOccurredEventRetention
        assertNull(pending.occurredAt)
        assertNull(pending.toOccurredOrNull())
        assertFailsWith<IllegalArgumentException> { pending.copy(payload = payload) }
        assertFailsWith<IllegalArgumentException> { pending.copy(payload = payload, deadline = deadline) }
        val occurred = PendingEvent(id, payload = payload, deadline = deadline)
        assertEquals(payload, occurred.payload)
        assertEquals(Instant.fromEpochMilliseconds(0), occurred.occurredAt)
        assertEquals(occurred.occurredAt, occurred.toOccurredOrNull()?.occurredAt)
        assertFailsWith<IllegalArgumentException> { parseDynamicEventId("await:901:timeout") }
    }

    test("deliveryEventKey, deliveryCommandId, and ownerSourceEventId isolate SubagentCompleted per commit while preserving public addresses and non-completion keys") {
        val parent = AgentId(3)
        val child = AgentId(7)
        val observer = AgentId(9)
        val completedId = DynamicEventId.Completed(child).encode()
        assertEquals("agent:7:completed", completedId)

        val completedWithSource = DynamicEventRecordPayload(
            ownerAgentId = parent,
            body = DynamicEventBody.SubagentCompleted(
                childAgentId = child,
                parentAgentId = parent,
                outcome = AgentCompletionOutcome.Success,
                sourceEventId = "completion-commit:42",
            ),
        )
        assertEquals("completion-commit:42", completedWithSource.deliveryEventKey(completedId))
        assertEquals("event:completion-commit:42:3", completedWithSource.deliveryCommandId(completedId, parent))
        assertEquals("event:completion-commit:42:9", completedWithSource.deliveryCommandId(completedId, observer))
        assertEquals(completedId, completedWithSource.toObservedSteerable(completedId).eventId)
        val ownerSteerable = assertIs<StableSubagentCompletedEvent>(completedWithSource.toOwnerSteerableOrNull())
        assertEquals(completedId, ownerSteerable.completionEventId)
        val occurredWithSource = EventOutcome.Occurred(
            eventId = completedId,
            occurredAt = Instant.fromEpochSeconds(10),
            payloadJson = DynamicEventJson.encodeToString(DynamicEventRecordPayload.serializer(), completedWithSource),
            ownerAgentId = parent,
        )
        assertEquals("completion-commit:42", occurredWithSource.ownerSourceEventId())
        val flat = completedWithSource.body.toOccurred(completedId, occurredWithSource.occurredAt, parent)
        assertEquals("completion-commit:42", flat.ownerSourceEventId())
        assertEquals(occurredWithSource.publicPayloadElement(), flat.publicPayloadElement())

        for (missingSource in listOf(null, "", "   ")) {
            val fallback = completedWithSource.copy(
                body = (completedWithSource.body as DynamicEventBody.SubagentCompleted).copy(sourceEventId = missingSource),
            )
            assertEquals(completedId, fallback.deliveryEventKey(completedId))
            assertEquals("event:$completedId:3", fallback.deliveryCommandId(completedId, parent))
            val occurredFallback = EventOutcome.Occurred(
                eventId = completedId,
                occurredAt = Instant.fromEpochSeconds(10),
                payloadJson = DynamicEventJson.encodeToString(DynamicEventRecordPayload.serializer(), fallback),
                ownerAgentId = parent,
            )
            assertEquals(completedId, occurredFallback.ownerSourceEventId())
        }

        val ref = ScriptRunRef.fromSequence(42L)
        val otherCases = listOf(
            DynamicEventId.Exited(ref).encode() to DynamicEventBody.ScriptRunExited(
                ref, "Build", "make", StableScriptRunExitedEvent.Status.Exited, 0,
            ),
            DynamicEventId.Resolved(parent, RevertClock(0), AskId(2)).encode() to DynamicEventBody.AskAnswered(
                parent, RevertClock(0), AskId(2), RequestUserInputArgs(emptyList()),
                RequestUserInputResponse(emptyMap()), Instant.fromEpochMilliseconds(0),
            ),
            DynamicEventId.Stopped(child, TurnClock(4)).encode() to DynamicEventBody.AgentStopped(child, TurnClock(4)),
        )
        for ((eventId, body) in otherCases) {
            val payload = DynamicEventRecordPayload(
                ownerAgentId = parent.takeUnless { body is DynamicEventBody.AgentStopped },
                body = body,
            )
            assertEquals(eventId, payload.deliveryEventKey(eventId))
            assertEquals("event:$eventId:3", payload.deliveryCommandId(eventId, parent))
            assertEquals("event:$eventId:9", payload.deliveryCommandId(eventId, observer))
            assertEquals(eventId, payload.toObservedSteerable(eventId).eventId)
            val occurred = EventOutcome.Occurred(
                eventId = eventId,
                occurredAt = Instant.fromEpochSeconds(10),
                payloadJson = DynamicEventJson.encodeToString(DynamicEventRecordPayload.serializer(), payload),
                ownerAgentId = payload.ownerAgentId,
            )
            assertEquals(eventId, occurred.ownerSourceEventId())
        }
    }
}
