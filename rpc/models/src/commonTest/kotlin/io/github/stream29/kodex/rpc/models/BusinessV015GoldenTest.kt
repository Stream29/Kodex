package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.PendingClearPartiallyCommittedCode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseFrame
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.KSerializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

class BusinessV015GoldenTest {
    @Test
    fun orthogonalStreamsAndAcceptedReceiptHaveSeparatePayloads() {
        val clock = RevertClock(9_007_199_254_740_993L)
        val stream = TurnStream(clock, TurnClock(6), "flow-1", 8)
        golden(TimelineHead.serializer(), TimelineHead(clock, 9), """{"revertClock":"9007199254740993","headIndex":9}""")
        golden(
            TurnState.serializer(),
            TurnState.Active(TurnLeaseId("lease-1"), stream.turnClock, TurnPhase.RequestLlm(stream)),
            """{"type":"active","leaseId":"lease-1","turnClock":"6","phase":{"type":"request_llm","stream":{"revertClock":"9007199254740993","turnClock":"6","flowId":"flow-1","mainTrackIndex":8}},"promptSeq":"0"}""",
        )
        golden(
            ControlsSnapshot.serializer(),
            ControlsSnapshot(4, listOf(TurnControl.Compact("cmd-1", clock), TurnControl.ClearPending("cmd-2", null))),
            """{"version":"4","commands":[{"type":"compact","commandId":"cmd-1","targetEpoch":"9007199254740993","resume":null,"traceparent":null,"enqueuedAtEpochMs":null},{"type":"clear_pending","commandId":"cmd-2","targetEpoch":null,"traceparent":null,"enqueuedAtEpochMs":null,"resume":null}]}""",
        )
        assertEquals(PendingClearPartiallyCommittedCode, BusinessErrorCode.PENDING_CLEAR_PARTIALLY_COMMITTED.name)
        golden(
            TurnError.serializer(), TurnError("cmd-2", "clear_pending", PendingClearPartiallyCommittedCode, "One item remained"),
            """{"commandId":"cmd-2","kind":"clear_pending","code":"PENDING_CLEAR_PARTIALLY_COMMITTED","message":"One item remained"}""",
        )
        golden(TurnControlAccepted.serializer(), TurnControlAccepted("cmd-2"), """{"commandId":"cmd-2"}""")
        golden(
            TurnControlRequests.RevertTo.serializer(), TurnControlRequests.RevertTo("cmd-3", clock, 2, resume = false),
            """{"commandId":"cmd-3","targetEpoch":"9007199254740993","untilExclusive":2,"resume":false}""",
        )
    }

    @Test
    fun queueSnapshotCarriesAwaitTimeoutAndExecutionReconfiguredResume() {
        val clock = RevertClock(7)
        golden(
            ControlsSnapshot.serializer(),
            ControlsSnapshot(
                4,
                listOf(
                    TurnControl.AwaitTimeout("timeout-1", clock, callId = "await-1", enqueuedAtEpochMs = 123),
                    TurnControl.Resume("resume-1", clock, reason = ResumeReason.ExecutionReconfigured),
                ),
            ),
            """{"version":"4","commands":[""" +
                """{"type":"await_timeout","commandId":"timeout-1","targetEpoch":"7","call_id":"await-1","traceparent":null,"enqueuedAtEpochMs":"123"},""" +
                """{"type":"resume","commandId":"resume-1","targetEpoch":"7","interruptedAtIndex":null,"reason":"execution_reconfigured","traceparent":null,"enqueuedAtEpochMs":null}]}""",
        )
    }

    @Test
    fun orderedContentUsesOneCursorForAllDeltaKinds() {
        val ser = StreamingContentFrame.serializer()
        val cursor = StreamingCursor(RevertClock(7), TurnClock(6), "flow-1", 9_007_199_254_740_993uL)
        val cursorJson = """{"epoch":"7","turnClock":"6","flowId":"flow-1","offset":"9007199254740993"}"""
        golden(
            ser, StreamingContentFrame.Snapshot(cursor),
            """{"type":"snapshot","cursor":$cursorJson}""",
        )
        for ((delta, payload) in listOf(
            StreamingDelta.PartStarted(2u) to """{"type":"part_started","partIndex":2}""",
            StreamingDelta.ReasoningDelta(2u, "思考") to """{"type":"reasoning_delta","partIndex":2,"text":"思考"}""",
            StreamingDelta.MessageDelta(2u, MessagePhase.Commentary, "Update") to
                """{"type":"message_delta","partIndex":2,"phase":"commentary","text":"Update"}""",
            StreamingDelta.MessageDelta(2u, MessagePhase.FinalAnswer, "Done") to
                """{"type":"message_delta","partIndex":2,"phase":"final_answer","text":"Done"}""",
            StreamingDelta.ToolCallDelta(2u, "call-1", "run", "{") to
                """{"type":"tool_call_delta","partIndex":2,"callId":"call-1","toolName":"run","argsDelta":"{"}""",
            StreamingDelta.PartEnded(2u) to """{"type":"part_ended","partIndex":2}""",
        )) {
            val value = StreamingContentFrame.Deltas(cursor, listOf(delta))
            val body = """{"type":"deltas","cursor":$cursorJson,"deltas":[$payload]}"""
            golden(ser, value, body)
            val frame = BusinessSse.frame(BusinessSseEvent.Snapshot, ser, value)
            assertEquals("event: snapshot\ndata: $body\n\n", frame)
            assertEquals(BusinessSseFrame.Value(value), BusinessSse.decodeFrame(frame.encodeToByteArray(), BusinessSseEvent.Snapshot, ser))
        }
        assertFailsWith<IllegalArgumentException> { StreamingContentFrame.Deltas(cursor, emptyList()) }
        assertFailsWith<IllegalArgumentException> {
            StreamingContentFrame.Deltas(cursor.copy(offset = ULong.MAX_VALUE - 1uL),
                listOf(StreamingDelta.PartStarted(0u), StreamingDelta.PartEnded(0u)))
        }
    }

    @Test
    fun mixedPendingIsToolPendingAndAwaitOnlyIsAwaitPending() {
        val ser = AgentStateValue.serializer()
        val startedAt = Instant.parse("2026-12-11T00:00:00Z")
        val timeoutAt = Instant.parse("2026-12-11T00:00:05Z")
        val awaits: List<PendingAwaitRecord> = listOf(
            PendingAwait("await", arguments = AwaitEventArguments("Wait for input", 5), timeoutAt = timeoutAt),
            PendingSpawnTerminalAwait(
                callId = "spawn",
                arguments = SpawnTerminalArguments(cmd = "echo done", name = "fixture", timeout = 5),
                terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
                startedAt = startedAt,
                timeoutAt = timeoutAt,
            ),
        )
        golden(
            ser,
            AgentStateValue.AwaitPending(awaits),
            """{"type":"await_pending","events":[""" +
                """{"type":"await_event","call_id":"await","item_id":null,"arguments":{"message":"Wait for input","timeout":5},"timeout_at":"$timeoutAt","toolName":"await_event","toolNamespace":null},""" +
                """{"type":"spawn_terminal_await","call_id":"spawn","item_id":null,"arguments":{"cmd":"echo done","name":"fixture","timeout":"5","notify_on_exit":true,"workdir":null,"shell":null,"max_output_tokens":"10000"},"terminal_id":"AAAAAAAAAAAAAAAAAAAAAA","started_at":"$startedAt","timeout_at":"$timeoutAt"}]}""",
        )
        val invalid = PendingInvalidToolCall(
            callId = "invalid",
            invocation = PendingInvalidToolInvocation.Function("fixture", arguments = "{}"),
            message = "Invalid argument",
        )
        val tools = AgentStateValue.ToolPending(awaits + invalid)
        assertEquals(tools, BusinessJson.decode(ser, BusinessJson.encode(ser, tools)))
        for (records in listOf(emptyList(), awaits, listOf(awaits[0]), listOf(awaits[1]))) {
            assertFailsWith<IllegalArgumentException> { AgentStateValue.ToolPending(records) }
        }
        assertFailsWith<IllegalArgumentException> { AgentStateValue.AwaitPending(emptyList()) }
    }

    @Test
    fun awaitPendingAcceptsHistoricalArgumentsWithoutADeadline() {
        val legacy = """{"type":"await_pending","events":[{"type":"await_event","call_id":"legacy","arguments":{"name":"Wait for input","events":[{"type":"user_message"}]}}]}"""
        val await = PendingAwait(
            callId = "legacy",
            arguments = AwaitEventArguments(message = "Wait for input", events = listOf(AwaitEventInput.UserMessage)),
        )
        assertEquals(
            AgentStateValue.AwaitPending(listOf(await)),
            BusinessJson.decode(AgentStateValue.serializer(), legacy),
        )
    }

    private fun <T> golden(serializer: KSerializer<T>, value: T, wire: String) {
        assertEquals(wire, BusinessJson.encode(serializer, value))
        assertEquals(value, BusinessJson.decode(serializer, wire))
    }
}
