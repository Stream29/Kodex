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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal val Throwable.businessErrorCode: BusinessErrorCode?
    get() = (this as? BusinessCallException)?.reportedError?.code

internal fun Throwable.hasBusinessErrorCode(code: BusinessErrorCode): Boolean {
    val visited = mutableSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null && visited.add(current)) {
        if (current.businessErrorCode == code) return true
        current = current.cause
    }
    return false
}

internal class RpcReconnectNotifications(
    val authenticationExpired: StateFlow<String?> = MutableStateFlow(null),
    val onAuthExpired: (Throwable) -> Unit = {},
    val onFailure: (String, Throwable) -> Unit = { name, error -> reconnectLogger.warn(error) { "$name interrupted; reconnecting." } },
    val onRecovered: () -> Unit = {},
    val onlineWakeups: Flow<Unit> = emptyFlow(),
    val upgradeQuiesced: StateFlow<Boolean> = MutableStateFlow(false),
) {
    val isStopped: Boolean
        get() = authenticationExpired.value != null || upgradeQuiesced.value

    suspend fun awaitStop() {
        if (isStopped) return
        combine(authenticationExpired, upgradeQuiesced) { expired, quiesced ->
            expired != null || quiesced
        }.first { it }
    }
}

internal suspend fun RpcReconnectNotifications.waitForRetry(backoff: Duration) {
    if (isStopped) return
    withTimeoutOrNull(backoff) {
        merge(
            onlineWakeups,
            flow {
                awaitStop()
                emit(Unit)
            },
        ).first()
    }
}

internal fun FrontendApplicationContext.rpcReconnectNotifications() =
    RpcReconnectNotifications(
        authenticationExpired, onAuthExpired, onSubscriptionFailure, onSubscriptionRecovered,
        onlineWakeups, upgradeQuiesced,
    )

/** Tracks one collector's interruption episode, including its optional sustained-failure timer. */
internal class RpcOutage(
    scope: CoroutineScope,
    private val notifications: RpcReconnectNotifications,
    private val onSustained: ((Throwable) -> Unit)? = null,
) {
    private val episode = MutableStateFlow<Throwable?>(null)
    private val observer = onSustained?.let { notifySustained ->
        scope.launch {
            episode.collectLatest { failure ->
                if (failure == null) return@collectLatest
                delay(5.seconds)
                if (episode.value !== failure || notifications.isStopped) return@collectLatest
                notifySustained(failure)
            }
        }
    }

    fun interrupted(stream: String, failure: Throwable) {
        notifications.onFailure(stream, failure)
        episode.compareAndSet(null, failure)
    }

    fun recovered() {
        if (episode.getAndUpdate { null } != null) notifications.onRecovered()
    }

    fun close() {
        observer?.cancel()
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

@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T> resilientRpcFlow(
    name: String,
    getFlow: () -> Flow<T>,
    notifications: RpcReconnectNotifications,
    jitter: () -> Double = { Random.nextDouble(0.8, 1.2) },
    route: BusinessHttpRoute<*, *, *>? = null,
    retry: (Throwable) -> Boolean = Throwable::isRetryableRpcRead,
    onInterrupted: (Throwable, willRetry: Boolean) -> Unit = { _, _ -> },
    onSustained: ((Throwable) -> Unit)? = null,
    onStopped: (Throwable) -> Unit = {},
): Flow<T> = combine(notifications.authenticationExpired, notifications.upgradeQuiesced) { expired, quiesced ->
    expired to quiesced
}.distinctUntilChanged().transformLatest { (expired, quiesced) ->
    if (quiesced) return@transformLatest
    if (expired != null) {
        onStopped(IllegalStateException(expired))
        return@transformLatest
    }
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
                if (notifications.upgradeQuiesced.value) break
                if (failure.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED)) {
                    onStopped(failure)
                    notifications.onAuthExpired(failure)
                    break
                }
                if (notifications.isStopped) break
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
                if (notifications.isStopped) break
            }
        } finally {
            outage.close()
        }
    }
}

private val reconnectLogger = KotlinLogging.logger {}
