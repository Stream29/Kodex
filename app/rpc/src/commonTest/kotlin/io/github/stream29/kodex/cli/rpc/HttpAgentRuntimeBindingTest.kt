package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.HttpAgentPreview
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.ShellSessionState
import io.github.stream29.kodex.rpc.models.TextKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HttpAgentRuntimeBindingTest {
    @Test
    fun explicitKeepAliveAndHistoryAreOwnedByOneBindingWithoutPreviewOrStop() = runTest {
        val id = AgentId(41)
        val http = TrackingHttp()
        val binding = backgroundScope.bindHttpAgentRuntime(id, httpAgentBusiness(http, NoPreview)) { throw it }
        runCurrent()
        assertEquals(1, http.calls.count { it.first == "A03" })
        assertEquals(9_007_199_254_740_997L, binding.storage.cacheNonce.value)
        assertEquals(5, http.activeStreams)
        assertFalse(binding.running.value)
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(2, http.calls.count { it.first == "A03" })

        val submit = async { binding.submit(listOf(ContentItem.InputText("original")), "old-exact-invocation") }
        http.submitWait.await()
        binding.close()
        runCurrent()
        assertTrue(submit.isCancelled)
        assertEquals(0, http.activeStreams)
        assertEquals(
            BusinessRequests.Submit(listOf(ContentItem.InputText("original")), "old-exact-invocation"),
            http.calls.single { it.first == "A15" }.third,
        )
        advanceTimeBy(40_000)
        runCurrent()
        assertEquals(2, http.calls.count { it.first == "A03" })
        assertTrue(http.calls.all { it.second == BusinessParameters.Agent(id) })
        assertTrue(http.calls.none { it.first in setOf("A12", "A13", "A14", "A34") })
    }

    @Test
    fun unknownRevertDoesNotRefreshNonceOrResend() = runTest {
        val http = TrackingHttp()
        val binding = backgroundScope.bindHttpAgentRuntime(AgentId(7), httpAgentBusiness(http, NoPreview)) { throw it }
        try {
            val old = -9_007_199_254_740_997L
            val failure = assertFailsWith<BusinessCallException> { binding.revertHistory(11, old) }
            assertEquals(BusinessCallFailure.Unconfirmed, failure.failure)
            assertEquals(BusinessRequests.HistoryBoundary(11, old), http.calls.single { it.first == "A26" }.third)
            assertEquals(1, http.calls.count { it.first == "A04" })
        } finally {
            binding.close()
        }
    }
}

private object NoPreview : HttpAgentPreview {
    override suspend fun getState(agentId: AgentId): AgentStateSnapshot = error("History must not request a preview")
    override fun getStateFlow(agentId: AgentId): Flow<AgentStateSnapshot> = error("History must not subscribe to a preview")
    override fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt): Flow<String> =
        error("Not a preview test")
}

private class TrackingHttp : BusinessHttpClient {
    val calls = mutableListOf<Triple<String, Any?, Any?>>()
    val submitWait = CompletableDeferred<Unit>()
    var activeStreams = 0
        private set

    @Suppress("UNCHECKED_CAST")
    override suspend fun <P, B, R> unary(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean): R {
        calls.add(Triple(route.id, parameters, body))
        return when (route) {
            A.keepAgentAlive -> Unit
            A.getCacheNonce -> 9_007_199_254_740_997L
            A.getLatestIndex -> 1
            A.getRunningTurn -> false
            A.getPendingSteer -> emptyList<Nothing>()
            A.getShellSessions -> emptyMap<Int, ShellSessionState>()
            A.submit -> {
                submitWait.complete(Unit)
                awaitCancellation()
            }
            A.revertHistory -> throw BusinessCallException(BusinessCallFailure.Unconfirmed)
            else -> error("Unexpected Agent route ${route.id}")
        } as R
    }

    @Suppress("UNCHECKED_CAST")
    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
        activeStreams++
        try {
            emit(when (route) {
                A.getCacheNonceFlow -> 9_007_199_254_740_997L
                A.getLatestIndexFlow -> 1
                A.getRunningTurnFlow -> false
                A.getPendingSteerFlow -> emptyList<Nothing>()
                A.getShellSessionsFlow -> emptyMap<Int, ShellSessionState>()
                else -> error("Unexpected Agent stream ${route.id}")
            } as R)
            awaitCancellation()
        } finally {
            activeStreams--
        }
    }

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = error("Not an OAuth test")
    override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) {
        error("Not a preview test")
    }
}
