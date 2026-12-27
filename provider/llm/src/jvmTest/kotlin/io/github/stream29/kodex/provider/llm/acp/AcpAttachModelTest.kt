@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpAttachFailure
import io.github.stream29.kodex.acp.contract.AcpRpcException
import io.github.stream29.kodex.acp.contract.AcpTransportClosedException
import io.github.stream29.kodex.acp.contract.InvalidParams
import io.github.stream29.kodex.acp.contract.MethodNotFound
import io.github.stream29.kodex.acp.contract.isExternalMissingError
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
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
                nonMissing.isExternalMissingError(),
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
                missing.isExternalMissingError(),
                "Expected external-missing for (${missing.code}): ${missing.rpcMessage}",
            )
        }
    }

    @Test
    fun onlineRejectionOutranksSubsequentEof() {
        val eof = AcpTransportClosedException("EOF", null, null)
        assertNull(AcpProviderSupport.confirmedOnlineFailure(eof) { eof })
        assertTrue(AcpProviderSupport.isDisconnectError(eof))
        val rejection = AcpAttachFailure(false, "session_resume", "rejected")
        assertSame(rejection, AcpProviderSupport.confirmedOnlineFailure(rejection) { eof })
        assertSame(eof, rejection.suppressedExceptions.single())
        assertFalse(AcpProviderSupport.isDisconnectError(rejection))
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
    }

    private val client = AcpClientConfig(
        id = "c", name = "c", environmentId = "env", command = "agy",
        defaults = mapOf("model" to "C", "thought_level" to "xhigh"),
        updatedAt = Instant.fromEpochMilliseconds(0),
    )

    @Test
    fun onlyFreshObservationsCanConfirmTheExpectedModel() {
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
                fun plan(overrides: Map<String, String>) = AcpProviderSupport.buildConfigPlan(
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
