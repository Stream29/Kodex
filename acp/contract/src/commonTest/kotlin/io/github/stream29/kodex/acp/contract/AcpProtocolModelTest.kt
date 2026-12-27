@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.acp.contract

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AcpProtocolModelTest {
    @Test
    fun capabilityParsingAndResumeRoutingMatrix() {
        fun parse(fields: String) = Json.parseToJsonElement("""{"agentCapabilities":{$fields}}""")
            .jsonObject.initializedCapabilities()
        val dual = parse(
            """"loadSession":null,"load_session":true,"sessionCapabilities":null,
                "session_capabilities":{"resume":{},"system_prompt":{"append":true}}""",
        )
        assertEquals(AcpSystemPromptCapability.StandardAppend, dual.systemPrompt)
        assertEquals("session/resume", dual.restoreMethod())
        assertTrue(dual.canFallbackToLoad(MethodNotFound))
        assertFalse(dual.canFallbackToLoad("-32002"))
        assertFalse(dual.canFallbackToLoad(InvalidParams))
        val canonical = parse(
            """"loadSession":false,"load_session":true,"sessionCapabilities":{"resume":{},"load":{}}""",
        )
        assertEquals(false, canonical.load)
        assertEquals("session/resume", canonical.restoreMethod())
        assertFalse(canonical.canFallbackToLoad(MethodNotFound))
        assertEquals("session/load", parse(""""sessionCapabilities":{"load":{}}""").restoreMethod())
        val disabled = parse(""""loadSession":false,"sessionCapabilities":{"resume":false}""")
        assertFalse(assertFailsWith<AcpAttachFailure> { disabled.restoreMethod() }.retryable)
        val malformed = parse(
            """"loadSession":"yes","sessionCapabilities":{"resume":123,"systemPrompt":{"append":"true"}}""",
        )
        assertEquals(InitializedCapabilities(null, null, AcpSystemPromptCapability.Unsupported), malformed)
        assertEquals(parse(""), malformed)
        assertEquals("session/resume", malformed.restoreMethod())
        assertFalse(malformed.canFallbackToLoad(MethodNotFound))
    }

    @Test
    fun promptUpdatesAndUnknownWritesAreFencedBySendEntry() {
        val failure = IllegalStateException()
        val aborted = AcpV1Bridge.PromptRpcGate(SynchronizedObject())
        assertFalse(aborted.acceptsUpdates())
        assertFalse(aborted.failedWriteIsUnknown(failure))
        aborted.sealNotSent()
        assertFailsWith<AcpPromptNotAttemptedException> { aborted.markWireSendEntered() }
        assertFalse(aborted.acceptsUpdates())
        assertFalse(aborted.isWireSendEntered())

        val sent = AcpV1Bridge.PromptRpcGate(SynchronizedObject())
        sent.markWireSendEntered()
        assertFailsWith<IllegalStateException> { sent.markWireSendEntered() }
        assertTrue(sent.acceptsUpdates())
        assertTrue(sent.failedWriteIsUnknown(failure))
        assertFalse(sent.failedWriteIsUnknown(AcpPromptNotAttemptedException("not sent")))
        assertTrue(sent.tryFailOrTimeout(failure))
        assertFalse(sent.acceptsUpdates())
    }

    @Test
    fun replyFreezesTheCancelWriteAtAdmission() {
        for (race in listOf("during", "failed", "complete")) {
            val gate = AcpV1Bridge.PromptRpcGate(SynchronizedObject())
            gate.markWireSendEntered()
            assertNull(gate.tryEnterCancelWrite { true })
            gate.markPromptSendCompleted()
            assertNull(gate.tryEnterCancelWrite { false })
            assertEquals(1, gate.tryEnterCancelWrite { true })
            assertNull(gate.tryEnterCancelWrite { true })
            if (race != "during") gate.finishCancelWrite(race == "complete")
            assertTrue(gate.admitReply(AcpV1Bridge.RpcResult(JsonObject(emptyMap()), null)) {})
            if (race == "during") gate.finishCancelWrite(true)
            assertEquals(1 to (race != "complete"), gate.frozenCancelFacts())
            assertNull(gate.tryEnterCancelWrite { true })
            assertFalse(gate.tryFailOrTimeout(IllegalStateException()))
        }
    }

    @Test
    fun writeTimeoutIsNotCallerCancellation() = runTest {
        val timeout = assertFailsWith<IllegalStateException> {
            withPromptWriteTimeout(30_000L) { awaitCancellation() }
        }
        assertFalse(timeout is CancellationException)
        assertEquals(30_000L, testScheduler.currentTime)
    }

    @Test
    fun onlyNewerObservationsConfirmOptions() {
        val stale = AcpV1Bridge.ConfigOptionObservation(1, "A")
        assertNull(stale.after(1))
        assertEquals("A", stale.after(0)?.value)
        assertNull(AcpV1Bridge.ConfigOptionObservation(2, null).after(1)?.value)
    }
}
