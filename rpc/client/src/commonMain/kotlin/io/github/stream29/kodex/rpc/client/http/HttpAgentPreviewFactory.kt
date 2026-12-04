package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters as P
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.TextKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

public actual fun httpAgentPreview(client: BusinessHttpClient): HttpAgentPreview =
    HttpAgentPreviewImpl(client)

private class HttpAgentPreviewImpl(
    private val client: BusinessHttpClient,
) : HttpAgentPreview {
    override suspend fun getState(agentId: AgentId): AgentStateSnapshot =
        client.unary(A.getState, P.Agent(agentId), Unit)

    override fun getStateFlow(agentId: AgentId): Flow<AgentStateSnapshot> =
        client.snapshots(A.getStateFlow, P.Agent(agentId), Unit)

    @OptIn(ExperimentalAtomicApi::class)
    override fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt): Flow<String> = flow {
        coroutineScope {
            val queue = Channel<String>(capacity = 1024)
            val open = AtomicBoolean(true)
            var terminalFailure: Throwable? = null
            val producer = launch {
                try {
                    client.followText(
                        start = P.Output(agentId, nonce, textKey, offset),
                        isCurrent = { isActive && open.load() },
                    ) { _, text ->
                        val sent = queue.trySend(text)
                        if (sent.isClosed) throw CancellationException("Preview text collection closed")
                        check(sent.isSuccess) { "Preview text consumer exceeded bounded buffer" }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    terminalFailure = failure
                } finally {
                    queue.close()
                }
            }
            try {
                for (chunk in queue) {
                    emit(chunk)
                }
                producer.join()
                currentCoroutineContext().ensureActive()
                terminalFailure?.let { throw it }
            } finally {
                open.store(false)
                queue.close()
                producer.cancel()
            }
        }
    }
}
