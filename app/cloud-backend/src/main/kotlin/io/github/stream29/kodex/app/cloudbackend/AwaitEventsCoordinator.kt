package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventAwaitRequest
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventRouterNotifications
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventSelectResult
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventWaitFrame
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.eventWaitSegment
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.AwaitEventsResult
import io.github.stream29.kodex.rpc.models.AwaitTriggeredEvent
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

internal class AwaitEventObservation(
    val initial: AwaitTriggeredEvent?,
    /** Rechecks the current level after subscribing, then emits when satisfied. */
    val triggered: Flow<AwaitTriggeredEvent>,
)

/** One process-owned hub; the channel is a dirty bit and covers Redis reconnects. */
internal typealias AwaitGroupSignals = suspend (
    UUID,
    suspend (ReceiveChannel<Unit>) -> AwaitEventsResult,
) -> AwaitEventsResult

/** One Redis Pub/Sub connection for every external select group on this backend. */
internal class RedisAwaitGroupHub(
    private val client: SharedRedisClient,
    private val namespace: String,
) : AutoCloseable {
    private val bus = RedisPubSubBus(client)

    private fun topic(groupId: UUID) = "${namespace.trimEnd(':')}:await:$groupId"

    suspend fun withSubscription(
        groupId: UUID,
        block: suspend (ReceiveChannel<Unit>) -> AwaitEventsResult,
    ): AwaitEventsResult = bus.withSubscription(topic(groupId), capacity = 1) { messages ->
        coroutineScope {
            val dirty = Channel<Unit>(Channel.CONFLATED)
            val forward = launch {
                try {
                    // Both a message and a Redis reconnect mean that PostgreSQL must be read again.
                    for (message in messages) dirty.trySend(Unit)
                } finally {
                    dirty.close()
                }
            }
            try {
                block(dirty)
            } finally {
                forward.cancel()
            }
        }
    }

    /** Use an existing command connection in the owner of the PostgreSQL-to-Redis relay. */
    suspend fun publish(
        connection: io.lettuce.core.api.StatefulRedisConnection<String, String>,
        groupId: UUID,
    ) {
        connection.async().publish(topic(groupId), "").awaitRedisCancellable()
    }

    override fun close() = bus.close()
}

/** Server-owned or integrity-protected continuation for the caller's original wait. */
internal data class AwaitEventsResume(
    val selectGroupId: UUID,
    val sources: List<PreparedAwaitSource>,
    val deadline: Instant?,
)

internal data class AwaitEventsSegment(
    val resume: AwaitEventsResume,
    val frames: Flow<EventWaitFrame<AwaitEventsResult>>,
)

internal class AwaitEventsCoordinator private constructor(
    private val observe: suspend (CliAwaitEventInput) -> AwaitEventObservation,
    private val clock: Clock,
    private val timeSource: TimeSource,
    private val sources: CloudAwaitEventSources?,
    private val groupSignals: AwaitGroupSignals?,
    private val segmentLimit: Duration,
    private val keepalive: Duration,
) {
    constructor(
        observe: suspend (CliAwaitEventInput) -> AwaitEventObservation,
        clock: Clock = Clock.System,
        timeSource: TimeSource = TimeSource.Monotonic,
    ) : this(observe, clock, timeSource, null, null, 90.seconds, 15.seconds)

    constructor(
        sources: CloudAwaitEventSources,
        groupSignals: AwaitGroupSignals,
        clock: Clock = Clock.System,
        segmentLimit: Duration = 90.seconds,
        keepalive: Duration = 15.seconds,
    ) : this(sources::observe, clock, TimeSource.Monotonic, sources, groupSignals, segmentLimit, keepalive)

    constructor(
        sources: CloudAwaitEventSources,
        notifications: EventRouterNotifications,
        clock: Clock = Clock.System,
        segmentLimit: Duration = 90.seconds,
        keepalive: Duration = 15.seconds,
    ) : this(sources, notifications::withSubscription, clock, segmentLimit, keepalive)

    private val draining = CompletableDeferred<Unit>()

    init {
        require(segmentLimit.isFinite() && segmentLimit.isPositive())
        require(keepalive.isFinite() && keepalive.isPositive())
    }

    /** Call before stopping the HTTP engine or closing the shared hub. */
    fun beginDrain() {
        draining.complete(Unit)
    }

    /** Validate and check every source before HTTP commits the SSE response. */
    suspend fun open(request: AwaitEventsRequest): Flow<AwaitEventsResult> {
        if (sources != null) {
            val wait = register(request)
            // The existing business route owns framing and has no reconnect frame.
            return flow { emit(awaitResult(wait)) }
        }
        val started = timeSource.markNow()
        val now = clock.now()
        val timeout = request.checkedDeadline(now)?.minus(now)
        val sources = request.inputs().map { observe(it) }
        val ready = sources.mapNotNull { it.initial }
        return flow {
            val triggered = if (ready.isNotEmpty()) ready else {
                val remaining = timeout?.let { (it - started.elapsedNow()).coerceAtLeast(Duration.ZERO) }
                listOfNotNull(awaitFirst(sources, remaining))
            }
            emit(AwaitEventsResult(triggered, timedOut = triggered.isEmpty(), timestamp = clock.now()))
        }
    }

    suspend fun openSegment(request: AwaitEventsRequest): AwaitEventsSegment = segment(register(request))

    /**
     * [resume] must come from the authenticated caller's original wait (or an integrity-protected
     * continuation). Resume reads that group; it never registers a new one or restarts its timeout.
     */
    suspend fun resumeSegment(resume: AwaitEventsResume): AwaitEventsSegment {
        val state = durableSources().router.read(resume.selectGroupId) ?: expired()
        return segment(DurableWait(resume, state))
    }

    private data class DurableWait(val resume: AwaitEventsResume, val registered: EventSelectResult)

    private suspend fun register(request: AwaitEventsRequest): DurableWait {
        if (draining.isCompleted) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        val sources = durableSources()
        val now = clock.now()
        val deadline = request.checkedDeadline(now)
        val groupId = UUID.randomUUID()
        val expiresAt = (deadline ?: now + segmentLimit) + ExternalGroupRetention
        val prepared = request.inputs().map { sources.prepare(it) }
        val result = sources.router.await(
            EventAwaitRequest(
                selectGroupId = groupId,
                eventKeys = prepared.map { it.eventKey },
                timeoutAt = deadline,
                expiresAt = expiresAt,
            ),
        )
        val resume = AwaitEventsResume(groupId, prepared, deadline)
        return DurableWait(resume, if (result == EventSelectResult.Pending) recheck(resume) else result)
    }

    private fun segment(wait: DurableWait): AwaitEventsSegment = AwaitEventsSegment(
        resume = wait.resume,
        frames = eventWaitSegment(
            selectGroupId = wait.resume.selectGroupId,
            timeoutAt = wait.resume.deadline,
            shutdown = draining,
            clock = clock,
            maxSegment = segmentLimit,
            heartbeat = keepalive,
        ) {
            awaitResult(wait)
        },
    )

    private suspend fun recheck(resume: AwaitEventsResume): EventSelectResult {
        val sources = durableSources()
        for (source in resume.sources) {
            val state = sources.recheck(resume.selectGroupId, source)
            if (state != EventSelectResult.Pending) return state
        }
        return EventSelectResult.Pending
    }

    private suspend fun awaitResult(wait: DurableWait): AwaitEventsResult {
        wait.registered.toResult()?.let { return it }
        val resume = wait.resume
        val router = durableSources().router
        suspend fun result() = (router.read(resume.selectGroupId) ?: expired()).toResult()
            ?: recheck(resume).toResult()
        val subscribe = checkNotNull(groupSignals)
        return subscribe(resume.selectGroupId) { changes ->
            coroutineScope {
                val localChanges = Channel<Unit>(Channel.CONFLATED)
                val monitors = resume.sources.map { source ->
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        durableSources().changes(source.input).collect { localChanges.trySend(Unit) }
                    }
                }
                try {
                    var winner = result()
                    while (winner == null && select {
                        changes.onReceiveCatching { it.isSuccess }
                        localChanges.onReceive { true }
                    }) winner = result()
                    winner ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                } finally {
                    monitors.forEach { it.cancel() }
                    localChanges.cancel()
                }
            }
        }
    }

    private fun EventSelectResult.toResult(): AwaitEventsResult? = when (this) {
        EventSelectResult.Pending -> null
        EventSelectResult.Cancelled -> expired()
        is EventSelectResult.Won -> {
            val event = durableSources().decodeWinner(eventKey, payload)
            AwaitEventsResult(listOfNotNull(event), timedOut = event == null, timestamp = clock.now())
        }
    }

    private fun durableSources(): CloudAwaitEventSources = checkNotNull(sources) { "EventRouter is not configured" }

    private fun expired(): Nothing = rejectBusiness(BusinessErrorCode.DEADLINE_EXCEEDED)

    private suspend fun awaitFirst(sources: List<AwaitEventObservation>, timeout: Duration?): AwaitTriggeredEvent? {
        suspend fun race(): AwaitTriggeredEvent = coroutineScope {
            val results = Channel<Result<AwaitTriggeredEvent>>(Channel.RENDEZVOUS)
            val readers = sources.map { source ->
                launch {
                    val outcome = try {
                        Result.success(source.triggered.firstOrNull() ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    }
                    results.send(outcome)
                }
            }
            try {
                results.receive().getOrThrow()
            } finally {
                readers.forEach { it.cancel() }
                results.cancel()
            }
        }
        return if (timeout == null) race() else withTimeoutOrNull(timeout) { race() }
    }
}

private val ExternalGroupRetention = 3.minutes

private fun AwaitEventsRequest.inputs() = events.distinct().filterNot { it is CliAwaitEventInput.Timeout }

private fun AwaitEventsRequest.checkedDeadline(now: Instant): Instant? =
    try {
        timeoutAt(now)
    } catch (_: IllegalArgumentException) {
        rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
    }
