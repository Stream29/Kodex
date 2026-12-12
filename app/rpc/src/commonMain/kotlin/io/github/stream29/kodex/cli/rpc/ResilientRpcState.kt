package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.app.FrontendApplicationContext
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal val Throwable.businessErrorCode: BusinessErrorCode?
    get() = (this as? BusinessCallException)?.reportedError?.code

internal class RpcReconnectNotifications(
    val authenticationExpired: StateFlow<String?> = MutableStateFlow(null),
    val onAuthExpired: (Throwable) -> Unit = {},
    val onFailure: (String, Throwable) -> Unit = { name, error -> reconnectLogger.warn(error) { "$name interrupted; reconnecting." } },
    val onRecovered: () -> Unit = {},
    val outages: RpcOutages? = null,
    val onlineWakeups: Flow<Unit> = emptyFlow(),
)

internal suspend fun RpcReconnectNotifications.waitForRetry(backoff: Duration) {
    withTimeoutOrNull(backoff) {
        merge(onlineWakeups, authenticationExpired.filterNotNull()).first()
    }
}

internal fun FrontendApplicationContext.rpcReconnectNotifications() =
    RpcReconnectNotifications(
        authenticationExpired, onAuthExpired, onSubscriptionFailure, onSubscriptionRecovered,
        scope.coroutineContext[RpcOutages],
        onlineWakeups,
    )

internal class RpcOutages : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RpcOutages>

    class Incident(val stream: String, val failure: Throwable)

    private val active = MutableStateFlow<Map<Any, Incident>>(emptyMap())
    val incidents = active.asStateFlow()

    fun put(key: Any, incident: Incident) = active.update { it + (key to incident) }
    fun remove(key: Any) = active.update { it - key }
}

/** A single collector owns its incident, including its grace timer and cancellation cleanup. */
internal class RpcOutage(
    scope: CoroutineScope,
    private val notifications: RpcReconnectNotifications,
    private val onSustained: (Throwable) -> Unit = {},
) {
    private val episode = MutableStateFlow<RpcOutages.Incident?>(null)
    private val observer = scope.launch {
        episode.collectLatest { incident ->
            if (incident == null) return@collectLatest
            delay(5.seconds)
            if (episode.value !== incident) return@collectLatest
            try {
                notifications.outages?.put(this@RpcOutage, incident)
                onSustained(incident.failure)
                awaitCancellation()
            } finally {
                notifications.outages?.remove(this@RpcOutage)
            }
        }
    }

    fun interrupted(stream: String, failure: Throwable) {
        notifications.onFailure(stream, failure)
        episode.compareAndSet(null, RpcOutages.Incident(stream, failure))
    }

    fun recovered() {
        if (episode.getAndUpdate { null } != null) notifications.onRecovered()
        notifications.outages?.remove(this)
    }

    fun close() {
        observer.cancel()
        notifications.outages?.remove(this)
    }
}

/** Recognize transport loss without treating a malformed or authoritative rejection as temporary. */
internal fun Throwable.isRetryableRpcRead(): Boolean = when (this) {
    is BusinessTransportUnavailable -> true
    is BusinessCallException -> when (reportedError?.code) {
        BusinessErrorCode.BUSY, BusinessErrorCode.UNAVAILABLE, BusinessErrorCode.DEADLINE_EXCEEDED -> true
        null -> failure == BusinessCallFailure.Transient ||
            (failure == BusinessCallFailure.Unconfirmed || failure == BusinessCallFailure.NotSent) &&
            cause is BusinessTransportUnavailable
        else -> false
    }
    else -> false
}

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
    route: BusinessHttpRoute<*, *, *>? = null,
    retry: (Throwable) -> Boolean = { true },
    onInterrupted: (Throwable, willRetry: Boolean) -> Unit = { _, _ -> },
    onSustained: (Throwable) -> Unit = {},
): Flow<T> = notifications.authenticationExpired.transformLatest { expired ->
    if (expired != null) return@transformLatest
    coroutineScope {
        val stream = if (route == null) name else "$name (${route.id} ${route.pathTemplate})"
        val outage = RpcOutage(this, notifications, onSustained)
        var failures = 0
        var lastBusy: Boolean? = null
        try {
            while (true) {
                val failure = try {
                    getFlow().collect {
                        if (failures > 0) outage.recovered()
                        failures = 0
                        lastBusy = null
                        emit(it)
                    }
                    BusinessCallException(BusinessCallFailure.Transient, route?.id, "$stream subscription ended unexpectedly (EOF)")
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
                val willRetry = retry(failure)
                onInterrupted(failure, willRetry)
                if (!willRetry) break
                val busy = failure.businessErrorCode == BusinessErrorCode.BUSY
                if (lastBusy != busy) failures = 0
                lastBusy = busy
                val (initial, max) = if (busy) 2.seconds to 30.seconds else 500.milliseconds to 15.seconds
                val base = (initial * (1 shl failures)).coerceAtMost(max)
                outage.interrupted(stream, failure)
                failures = (failures + 1).coerceAtMost(6)
                notifications.waitForRetry((base.coerceAtMost(max / 1.2) * jitter()).coerceAtMost(max))
            }
        } finally {
            outage.close()
        }
    }
}

private val reconnectLogger = KotlinLogging.logger {}
