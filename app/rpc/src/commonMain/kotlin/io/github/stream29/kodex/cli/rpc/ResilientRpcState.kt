package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.app.FrontendApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal val Throwable.businessErrorCode: BusinessErrorCode?
    get() = (this as? BusinessCallException)?.reportedError?.code

internal class RpcReconnectNotifications(
    val authenticationExpired: StateFlow<String?> = MutableStateFlow(null),
    val onAuthExpired: (Throwable) -> Unit = {},
    val onFailure: (String, Throwable) -> Unit = { name, error -> reconnectLogger.warn(error) { "$name interrupted; reconnecting." } },
    val onRecovered: () -> Unit = {},
)

internal fun FrontendApplicationContext.rpcReconnectNotifications() =
    RpcReconnectNotifications(authenticationExpired, onAuthExpired, onSubscriptionFailure, onSubscriptionRecovered)

/** The GET runs in the caller. Only the subscription retries, under its caller's supervised owner. */
internal suspend fun <T> CoroutineScope.resilientRpcStateIn(
    name: String,
    get: suspend () -> T,
    getFlow: () -> Flow<T>,
    notifications: RpcReconnectNotifications,
): StateFlow<T> {
    val initial = get()
    return resilientRpcFlow(name, getFlow, notifications).stateIn(this, SharingStarted.Eagerly, initial)
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T> resilientRpcFlow(
    name: String,
    getFlow: () -> Flow<T>,
    notifications: RpcReconnectNotifications,
    jitter: () -> Double = { Random.nextDouble(0.8, 1.2) },
): Flow<T> = notifications.authenticationExpired.transformLatest { expired ->
    if (expired != null) return@transformLatest
    emitAll(flow {
        var failures = 0
        var lastBusy: Boolean? = null
        while (true) {
            val failure = try {
                getFlow().collect {
                    if (failures > 0) notifications.onRecovered()
                    failures = 0
                    lastBusy = null
                    emit(it)
                }
                IllegalStateException("$name subscription ended unexpectedly (EOF)")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                error
            }
            currentCoroutineContext().ensureActive()
            if (failure.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) {
                notifications.onAuthExpired(failure)
                break
            }
            if (notifications.authenticationExpired.value != null) break
            val busy = failure.businessErrorCode == BusinessErrorCode.BUSY
            if (lastBusy != busy) failures = 0
            lastBusy = busy
            val (initial, max) = if (busy) 2.seconds to 30.seconds else 500.milliseconds to 15.seconds
            val base = (initial * (1 shl failures)).coerceAtMost(max)
            notifications.onFailure(name, failure)
            failures = (failures + 1).coerceAtMost(6)
            delay((base.coerceAtMost(max / 1.2) * jitter()).coerceAtMost(max))
        }
    })
}

private val reconnectLogger = KotlinLogging.logger {}
