package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

public actual fun BusinessHttpClient.withFailureObserver(onFailure: (BusinessCallException) -> Unit): BusinessHttpClient =
    if (this is SessionHttpAttempts) ObservedSessionAttempts(this, onFailure) else ObservedCalls(this, onFailure)

private open class ObservedCalls(
    private val delegate: BusinessHttpClient,
    private val onFailure: (BusinessCallException) -> Unit,
) : BusinessHttpClient {
    protected inline fun <R> observe(call: () -> R): R = try {
        call()
    } catch (failure: BusinessCallException) {
        onFailure(failure)
        throw failure
    }

    protected fun <R> observeFlow(source: () -> Flow<R>): Flow<R> =
        flow { emitAll(source()) }.catch { failure ->
            if (failure is BusinessCallException) onFailure(failure)
            throw failure
        }

    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
    ): R = observe { delegate.unary(route, parameters, body, mayRetry) }

    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> =
        observeFlow { delegate.snapshots(route, parameters, body) }

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> =
        observeFlow { delegate.oauthAttemptStates(ref) }

    override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) =
        observe { delegate.followText(start, isCurrent, apply) }
}

private class ObservedSessionAttempts(
    private val delegate: SessionHttpAttempts,
    onFailure: (BusinessCallException) -> Unit,
) : ObservedCalls(delegate, onFailure), SessionHttpAttempts {
    override suspend fun <P, B, R> unaryOnce(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): R =
        observe { delegate.unaryOnce(route, parameters, body) }

    override fun <P, B, R> observeOnce(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, healthy: () -> Unit,
    ): Flow<R> = observeFlow { delegate.observeOnce(route, parameters, body, healthy) }
}
