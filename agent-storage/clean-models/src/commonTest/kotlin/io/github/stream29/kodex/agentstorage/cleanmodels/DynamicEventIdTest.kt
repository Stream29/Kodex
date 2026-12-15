package io.github.stream29.kodex.agentstorage.cleanmodels

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitIntent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val dynamicEventIdTest by testSuite {
    test("DynamicEventId encode and parse form a strict bijection across all 6 variants including lexical zeros") {
        val v8Ref = EnvironmentTerminalRef.fromSequence(123456789L)
        val cases = listOf(
            DynamicEventId.Exited(v8Ref) to "terminal:${v8Ref.value}:exited",
            DynamicEventId.Resolved(AgentId(0), RevertClock(0L), AskId(0)) to "agent:0:ask:0:0:resolved",
            DynamicEventId.Resolved(AgentId(42), RevertClock(7L), AskId(3)) to "agent:42:ask:7:3:resolved",
            DynamicEventId.Completed(AgentId(0), 0L) to "agent:0:completed:0",
            DynamicEventId.Completed(AgentId(43), Long.MAX_VALUE) to "agent:43:completed:${Long.MAX_VALUE}",
            DynamicEventId.Stopped(AgentId(42), TurnClock(1L)) to "agent:42:stopped:1",
            DynamicEventId.Stopped(AgentId(42), TurnClock(Long.MAX_VALUE)) to "agent:42:stopped:${Long.MAX_VALUE}",
            DynamicEventId.Fired(8L, 12L) to "schedule:8:fired:12",
            DynamicEventId.Timeout(AwaitId(901L)) to "await:901:timeout",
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
            "schedule:0:fired:1",
            "schedule:1:fired:0",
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

    test("DynamicEventId and AwaitId constructors enforce range invariants") {
        assertFailsWith<IllegalArgumentException> { AwaitId(0L) }
        assertFailsWith<IllegalArgumentException> { AwaitId(-1L) }
        assertFailsWith<IllegalArgumentException> { DynamicEventId.Resolved(AgentId(1), RevertClock(-1L), AskId(1)) }
        assertFailsWith<IllegalArgumentException> { DynamicEventId.Completed(AgentId(1), -1L) }
        assertFailsWith<IllegalArgumentException> { DynamicEventId.Stopped(AgentId(1), TurnClock(0L)) }
        assertFailsWith<IllegalArgumentException> { DynamicEventId.Fired(0L, 1L) }
        assertFailsWith<IllegalArgumentException> { DynamicEventId.Fired(1L, 0L) }
    }

    test("v10 clean-model extensions round-trip cleanly and omit null defaults for v9 wire compatibility") {
        val now = Instant.fromEpochSeconds(1_700_000_000L)
        val plainErrorJson = OpenAiJsonCodec.encodeToString(AgentCommit.serializer(), StableError("boom"))
        assertFalse("stop_command_id" in plainErrorJson)
        val stopError = StableError("stopped", stopCommandId = "stop-recovery:lease-1")
        assertEquals(
            stopError,
            OpenAiJsonCodec.decodeFromString(
                AgentCommit.serializer(),
                OpenAiJsonCodec.encodeToString(AgentCommit.serializer(), stopError),
            ),
        )

        val completed = StableSubagentCompletedEvent(
            childAgentId = AgentId(5),
            outcome = AgentCompletionOutcome.Success,
            completionEventId = "agent:5:completed:0",
        )
        assertEquals(
            completed,
            OpenAiJsonCodec.decodeFromString(
                AgentCommit.serializer(),
                OpenAiJsonCodec.encodeToString(AgentCommit.serializer(), completed),
            ),
        )

        val reverted = AskUserCancellation(
            reason = AskUserCancellationReason.Reverted,
            cancelledAt = now,
            resolvedEpoch = RevertClock(3L),
        )
        val revertedJson = OpenAiJsonCodec.encodeToString(AskUserCancellation.serializer(), reverted)
        assertTrue("\"reverted\"" in revertedJson)
        assertTrue("\"resolved_epoch\":3" in revertedJson)
        assertEquals(reverted, OpenAiJsonCodec.decodeFromString(AskUserCancellation.serializer(), revertedJson))

        val answer = AskUserAnswer(
            response = RequestUserInputResponse(emptyMap()),
            answeredAt = now,
            resolvedEpoch = RevertClock(2L),
        )
        assertEquals(
            answer,
            OpenAiJsonCodec.decodeFromString(
                AskUserAnswer.serializer(),
                OpenAiJsonCodec.encodeToString(AskUserAnswer.serializer(), answer),
            ),
        )

        val ref = EnvironmentTerminalRef.fromSequence(9L)
        val spawnArgs = SpawnTerminalArguments(cmd = "echo hi", name = "Echo", timeout = 5L)
        assertFailsWith<IllegalArgumentException> {
            PendingSpawnTerminal("c1", null, spawnArgs, terminalId = ref, dispatchTicket = null)
        }
        assertFailsWith<IllegalArgumentException> {
            PendingSpawnTerminal("c1", null, spawnArgs, terminalId = null, dispatchTicket = "t1")
        }
        val boundSpawn = PendingSpawnTerminal("c1", null, spawnArgs, terminalId = ref, dispatchTicket = "ticket-9")
        assertEquals(
            boundSpawn,
            OpenAiJsonCodec.decodeFromString(
                PendingSpawnTerminal.serializer(),
                OpenAiJsonCodec.encodeToString(PendingSpawnTerminal.serializer(), boundSpawn),
            ),
        )

        val intent = PendingAwaitIntent("c2", null, AwaitEventArguments(message = "wait", timeoutSeconds = 30L))
        val anchored = intent.anchor(now, AwaitId(77L))
        assertEquals(AwaitId(77L), anchored.awaitId)
        assertNull(anchored.armedForAgentId)
        val anchoredJson = OpenAiJsonCodec.encodeToString(PendingAwait.serializer(), anchored)
        assertFalse("armed_for_agent_id" in anchoredJson)
        assertEquals(anchored, OpenAiJsonCodec.decodeFromString(PendingAwait.serializer(), anchoredJson))

        val spawnAwait = PendingSpawnTerminalAwait("c3", null, spawnArgs, ref, now, now, awaitId = AwaitId(88L))
        assertEquals(
            spawnAwait,
            OpenAiJsonCodec.decodeFromString(
                PendingSpawnTerminalAwait.serializer(),
                OpenAiJsonCodec.encodeToString(PendingSpawnTerminalAwait.serializer(), spawnAwait),
            ),
        )
    }
}
