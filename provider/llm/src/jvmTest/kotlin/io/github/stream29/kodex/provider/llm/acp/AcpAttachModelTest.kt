@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

class AcpAttachModelTest {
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
    fun externalMissingClassifierMatchesContract() {
        val methodNotFoundWithSuppressed = AcpRpcException(MethodNotFound, "Method not found").apply {
            addSuppressed(AcpRpcException("-32002", "Session not found"))
        }
        val resourceNotFoundWithSuppressed = AcpRpcException("-32002", "Resource not found").apply {
            addSuppressed(AcpRpcException("-32002", "Session not found"))
        }
        for (nonMissing in listOf(
            methodNotFoundWithSuppressed,
            resourceNotFoundWithSuppressed,
            AcpRpcException(MethodNotFound, "Session not found"),
            AcpRpcException(InvalidParams, "session not found"),
            AcpRpcException("-32002", "Resource not found"),
            AcpRpcException("-32002", "Resource not found for session s-1"),
            AcpRpcException("-32603", "configuration not found"),
            AcpRpcException("-32603", "configuration not found for session s-1"),
            AcpRpcException("-32603", "model not found"),
            AcpRpcException("-32603", "model not found for session s-1"),
            AcpRpcException("-32603", "session model not found"),
            AcpRpcException("-32603", "session resource not found"),
            AcpRpcException("-32603", "Method not found"),
            AcpRpcException("-32001", "Permission denied for session s-1"),
            AcpRpcException("-32603", "Session s-1 timed out"),
            AcpRpcException("-32603", "Session s-1 disconnected"),
        )) {
            assertFalse(
                AcpBridgeHandle.isExternalMissingError(nonMissing),
                "Expected non-missing for (${nonMissing.code}): ${nonMissing.rpcMessage}",
            )
        }
        for (missing in listOf(
            AcpRpcException("-32002", "Session not found"),
            AcpRpcException("-32002", "Session not found: ext-1"),
            AcpRpcException("-32002", "Session 'ext-1' was not found"),
            AcpRpcException("-32603", "unknown session s-1"),
            AcpRpcException("-32603", "No such session"),
            AcpRpcException("-32603", "SESSION_NOT_FOUND"),
            AcpRpcException("-32603", "Conversation c-1 not found"),
            AcpRpcException("-32603", "Session ext-1 does not exist"),
            AcpRpcException("-32603", "Could not find session ext-1"),
        )) {
            assertTrue(
                AcpBridgeHandle.isExternalMissingError(missing),
                "Expected external-missing for (${missing.code}): ${missing.rpcMessage}",
            )
        }
    }

    @Test
    fun onlineRejectionOutranksSubsequentEof() {
        val eof = AcpTransportClosedException("EOF", null, null)
        assertNull(AcpBridgeHandle.confirmedOnlineFailure(eof) { eof })
        assertTrue(AcpBridgeHandle.isDisconnectError(eof))
        val rejection = AcpAttachFailure(false, "session_resume", "rejected")
        assertSame(rejection, AcpBridgeHandle.confirmedOnlineFailure(rejection) { eof })
        assertSame(eof, rejection.suppressedExceptions.single())
        assertFalse(AcpBridgeHandle.isDisconnectError(rejection))
    }

    @Test
    fun promptUpdatesAndUnknownWritesAreFencedBySendEntry() {
        val failure = IllegalStateException()
        val aborted = AcpV1Bridge.PromptRpcGate(Any())
        assertFalse(aborted.acceptsUpdates())
        assertFalse(aborted.failedWriteIsUnknown(failure))
        aborted.sealNotSent()
        assertFalse(aborted.acceptsUpdates())
        assertFalse(aborted.isWireSendEntered())

        val sent = AcpV1Bridge.PromptRpcGate(Any())
        sent.markWireSendEntered()
        assertTrue(sent.acceptsUpdates())
        assertTrue(sent.failedWriteIsUnknown(failure))
        assertFalse(sent.failedWriteIsUnknown(AcpPromptNotAttemptedException("not sent")))
        assertTrue(sent.tryFailOrTimeout(failure))
        assertFalse(sent.acceptsUpdates())
    }

    @Test
    fun stageAndWriteBudgetsDistinguishRejectionFromUnknownOutcome() = runTest {
        val stage = assertFailsWith<StageTimedOutInternal> {
            withAttachStageBudget<Unit>("resume", null) { awaitCancellation() }
        }
        assertEquals("resume", stage.stage)
        assertEquals(30_000L, testScheduler.currentTime)
        var retired = false
        assertFailsWith<AcpRpcException> {
            withLiveConfigBudget<Unit>({ throw AcpRpcException(InvalidParams, "unsupported") }) { retired = true }
        }
        assertFalse(retired)
        assertNull(withLiveConfigBudget<Unit>({ awaitCancellation() }) { retired = true })
        assertTrue(retired)
        assertEquals(60_000L, testScheduler.currentTime)
        val timeout = assertFailsWith<IllegalStateException> {
            withPromptWriteTimeout(PromptWriteTimeoutMs) { awaitCancellation() }
        }
        assertFalse(timeout is CancellationException)
        assertEquals(90_000L, testScheduler.currentTime)
    }

    private val client = AcpClientConfig(
        id = "c", name = "c", environmentId = "env", command = "agy",
        defaults = mapOf("model" to "C", "thought_level" to "xhigh"),
        updatedAt = Instant.fromEpochMilliseconds(0),
    )

    @Test
    fun onlyFreshObservationsCanConfirmTheExpectedModel() {
        val stale = AcpV1Bridge.ConfigOptionObservation(1, "A")
        assertNull(stale.after(1))
        assertEquals("A", stale.after(0)?.value)
        assertNull(AcpV1Bridge.ConfigOptionObservation(2, null).after(1)?.value)
        for (active in listOf("", "C", "A")) {
            val option = AcpConfigOption(
                "model", "model", currentValue = active, options = listOf(AcpConfigChoice("A", "A"), AcpConfigChoice("C", "C")),
            )
            fun verify() = requireAgyActiveModelReady(
                client, "s", listOf(option), "A", AcpConfigOptionSource.FrozenDefault, "compact",
            )
            if (active == "A") verify() else assertFalse(assertFailsWith<AcpAttachFailure> { verify() }.retryable)
        }
    }

    @Test
    fun frozenDefaultModelAndRuntimeDefaultToleranceMatrix() {
        val frozen = AcpConfigOptionSource.FrozenDefault
        val explicit = AcpConfigOptionSource.PersistedOverride
        val runtime = AcpConfigOptionSource.RuntimeDefault
        for (defaults in listOf(false, true)) {
            fun resolve(overrides: Map<String, String>, model: String?) =
                resolveExpectedAcpModel(overrides, model, client.defaults, defaults)
            assertEquals("B" to explicit, resolve(mapOf("model" to "B"), "A"))
            assertEquals("A" to frozen, resolve(emptyMap(), "A"))
            assertEquals(if (defaults) "C" to runtime else null to null, resolve(emptyMap(), null))
            for (agy in listOf(false, true)) {
                fun plan(overrides: Map<String, String>) = AcpBridgeHandle.buildConfigPlan(
                    client, overrides, "A", includeDefaults = defaults, includeAgyFixedMode = false, isAgy = agy,
                )
                val inherited = plan(emptyMap())
                val model = inherited.first()
                assertEquals("A", model.value)
                assertEquals(frozen, model.source)
                assertTrue(model.unavailable(agy, listOf("C")) && model.required(agy))
                if (!defaults) assertEquals(listOf("model"), inherited.map { it.id })
                val choices = listOf("low", "medium")
                val overridden = plan(mapOf("thought_level" to "xhigh", "model" to "B"))
                assertEquals(listOf("model", "thought_level"), overridden.map { it.id })
                val strict = overridden.last()
                assertTrue(strict.unavailable(agy, choices) && strict.required(agy))
                if (defaults) {
                    val optional = plan(mapOf("model" to "B")).last()
                    assertEquals(runtime, optional.source)
                    assertTrue(optional.unavailable(agy, choices))
                    assertFalse(optional.required(agy))
                }
            }
        }
    }
}
