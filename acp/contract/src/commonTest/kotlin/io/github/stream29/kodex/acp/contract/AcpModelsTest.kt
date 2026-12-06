@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

class AcpModelsTest {
    @Test
    fun `AcpSessionId enforces positive integer invariant`() {
        assertEquals(1, AcpSessionId(1).value)
        assertFailsWith<IllegalArgumentException> { AcpSessionId(0) }
        assertFailsWith<IllegalArgumentException> { AcpSessionId(-5) }
    }

    @Test
    fun `AcpSessionStateValue round-trips all five states`() {
        val states: List<AcpSessionStateValue> = listOf(
            AcpSessionStateValue.Detached(AcpDetachReason.ExternalMissing),
            AcpSessionStateValue.Attaching,
            AcpSessionStateValue.Idle,
            AcpSessionStateValue.AwaitingAnswer(
                listOf(AcpQuestion(question = "Proceed?", options = listOf("Yes", "No"), isMultiSelect = false)),
            ),
            AcpSessionStateValue.Running(
                turnId = "turn-01",
                phase = AcpRunningPhase.Streaming,
                activeTextKey = "txt-1",
                activeThoughtKey = "thought-1",
                activeToolCalls = listOf(AcpActiveToolCall("call-1", "Read", "pending", "read")),
            ),
        )
        for (state in states) {
            val encoded = AcpContractJson.encodeToString(AcpSessionStateValue.serializer(), state)
            val decoded = AcpContractJson.decodeFromString(AcpSessionStateValue.serializer(), encoded)
            assertEquals(state, decoded)
        }
    }

    @Test
    fun `old running snapshots decode with empty live additions`() {
        val previous = """{"type":"running","turnId":"turn","phase":"streaming","activeTextKey":"message"}"""
        assertEquals(
            AcpSessionStateValue.Running("turn", AcpRunningPhase.Streaming, "message"),
            AcpContractJson.decodeFromString(AcpSessionStateValue.serializer(), previous),
        )
    }

    @Test
    fun `AwaitingAnswer rejects empty questions`() {
        assertFailsWith<IllegalArgumentException> {
            AcpSessionStateValue.AwaitingAnswer(emptyList())
        }
    }

    @Test
    fun `AcpEventType wire names round-trip`() {
        for (type in AcpEventType.entries) {
            assertEquals(type, AcpEventType.fromWireNameOrNull(type.wireName))
        }
    }

    @Test
    fun `AcpSessionSummary round-trips with config and usage`() {
        val now = Instant.fromEpochMilliseconds(1_765_000_000_000L)
        val summary = AcpSessionSummary(
            sessionId = AcpSessionId(12),
            provider = AcpProvider.Agy,
            environmentName = "thinkpad-ubuntu",
            cwd = "/home/stream/ACodeSpace/push/BuildKodex",
            title = "BuildKodex",
            archived = false,
            online = true,
            state = AcpSessionStateValue.Idle,
            latestSeq = 4,
            pendingInputCount = 0,
            configOptions = listOf(
                AcpConfigOption(
                    id = "model",
                    name = "Model",
                    category = "model",
                    currentValue = "gemini-4-neon",
                    options = listOf(AcpConfigChoice("gemini-4-neon", "Gemini 4 Neon")),
                ),
            ),
            usage = AcpContextUsage(used = 13_550L, size = 1_048_576L),
            createdAt = now,
            updatedAt = now,
        )
        val encoded = AcpContractJson.encodeToString(AcpSessionSummary.serializer(), summary)
        val decoded = AcpContractJson.decodeFromString(AcpSessionSummary.serializer(), encoded)
        assertEquals(summary, decoded)
    }
}
