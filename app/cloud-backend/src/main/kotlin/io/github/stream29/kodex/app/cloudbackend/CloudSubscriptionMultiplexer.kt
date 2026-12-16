package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessMaxUrlBytes
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpResponse
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.decode
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionItem
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionMaxPerStream
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionTarget
import io.github.stream29.kodex.rpc.models.OpenSubscriptionStreamRequest
import io.github.stream29.kodex.rpc.models.SubscriptionStreamFrame
import io.github.stream29.kodex.rpc.models.SubscriptionStreamRef
import io.github.stream29.kodex.rpc.models.UpdateSubscriptionStreamRequest
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.RoutingCall
import io.ktor.utils.io.ByteWriteChannel
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val SubscriptionMuxRedisRoot: String = "kodex:sse-mux:v1"
internal const val DefaultStreamRedisTtlMs: Long = 90_000L
internal val DefaultStreamRedisRefreshInterval: Duration = 30.seconds
private const val OutboundFrameBufferCapacity: Int = 32
private val muxKeepaliveBytes: ByteArray = BusinessSseKeepalive.encodeToByteArray()
private val muxRefRandom: SecureRandom = SecureRandom()
private val muxLogger = KotlinLogging.logger {}

private fun nextSubscriptionStreamRef(): SubscriptionStreamRef {
    val bytes = ByteArray(16)
    muxRefRandom.nextBytes(bytes)
    return SubscriptionStreamRef(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
}

private val createStreamLua = RedisLuaScript(
    """
    local key = KEYS[1]
    local cred = ARGV[1]
    local maxSub = ARGV[2]
    local ttlMs = tonumber(ARGV[3])
    redis.call('DEL', key)
    redis.call('HSET', key, '_cred', cred, '_rev', '0', '_maxSub', maxSub)
    local idx = 4
    while idx <= #ARGV do
        redis.call('HSET', key, 'sub:' .. ARGV[idx], ARGV[idx + 1])
        idx = idx + 2
    end
    redis.call('PEXPIRE', key, ttlMs)
    return 1
    """.trimIndent(),
)

private val updateStreamLua = RedisLuaScript(
    """
    local function decGt(a, b)
        if #a ~= #b then return #a > #b end
        return a > b
    end

    local key = KEYS[1]
    if redis.call('EXISTS', key) == 0 then return -1 end

    local callerCred = ARGV[1]
    if redis.call('HGET', key, '_cred') ~= callerCred then return -2 end

    local newRev = ARGV[2]
    local curRev = redis.call('HGET', key, '_rev') or '0'
    if not decGt(newRev, curRev) then return 0 end

    local ttlMs = tonumber(ARGV[3])
    local maxSubs = tonumber(ARGV[4])
    local wakeupChan = ARGV[5]
    local unsubCount = tonumber(ARGV[6])

    local maxSub = redis.call('HGET', key, '_maxSub') or '0'
    local curCount = redis.call('HLEN', key) - 3
    if curCount < 0 then curCount = 0 end

    local willRemove = 0
    local idx = 7
    for _ = 1, unsubCount do
        local subField = 'sub:' .. ARGV[idx]
        if redis.call('HEXISTS', key, subField) == 1 then
            willRemove = willRemove + 1
        end
        idx = idx + 1
    end

    local subStartIdx = idx
    local willAdd = 0
    local nextMaxSub = maxSub
    while idx <= #ARGV do
        local subId = ARGV[idx]
        local itemJson = ARGV[idx + 1]
        local existing = redis.call('HGET', key, 'sub:' .. subId)
        if existing then
            if existing ~= itemJson then return -4 end
        elseif decGt(subId, maxSub) then
            willAdd = willAdd + 1
        end
        if decGt(subId, nextMaxSub) then
            nextMaxSub = subId
        end
        idx = idx + 2
    end

    if (curCount - willRemove + willAdd) > maxSubs then
        return -3
    end

    idx = 7
    for _ = 1, unsubCount do
        redis.call('HDEL', key, 'sub:' .. ARGV[idx])
        idx = idx + 1
    end

    idx = subStartIdx
    while idx <= #ARGV do
        local subId = ARGV[idx]
        local itemJson = ARGV[idx + 1]
        local existing = redis.call('HGET', key, 'sub:' .. subId)
        if not existing and decGt(subId, maxSub) then
            redis.call('HSET', key, 'sub:' .. subId, itemJson)
        end
        idx = idx + 2
    end

    redis.call('HSET', key, '_rev', newRev, '_maxSub', nextMaxSub)
    redis.call('PEXPIRE', key, ttlMs)
    redis.call('PUBLISH', wakeupChan, newRev)
    return 1
    """.trimIndent(),
)

internal data class RedisDesiredSnapshot(
    val revision: Long,
    val items: Map<Long, BusinessSubscriptionItem>,
    val maxSubscribedId: Long,
)

internal class CloudSubscriptionMultiplexer(
    private val sharedRedis: SharedRedisClient? = null,
    private val namespace: String = "default",
    private val streamTtlMs: Long = DefaultStreamRedisTtlMs,
    private val ttlRefreshInterval: Duration = DefaultStreamRedisRefreshInterval,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val localSessions = ConcurrentHashMap<SubscriptionStreamRef, LocalMultiplexedSession>()
    private val redisLock = Mutex()
    private val resourceLock = Any()
    @Volatile private var redisConn: StatefulRedisConnection<String, String>? = null
    @Volatile private var pubSubBus: RedisPubSubBus? = null

    private fun streamKey(ref: SubscriptionStreamRef): String = "$SubscriptionMuxRedisRoot:$namespace:stream:${ref.value}"
    private fun wakeupChannel(ref: SubscriptionStreamRef): String = "$SubscriptionMuxRedisRoot:$namespace:wakeup:${ref.value}"

    private suspend fun conn(): StatefulRedisConnection<String, String> {
        check(!closed.get())
        return redisConn?.takeIf { it.isOpen } ?: redisLock.withLock {
            check(!closed.get())
            redisConn?.takeIf { it.isOpen } ?: checkNotNull(sharedRedis).connectStrings().also { connection ->
                synchronized(resourceLock) {
                    if (closed.get()) {
                        connection.closeAsync()
                        error("Subscription multiplexer is closed")
                    }
                    redisConn = connection
                }
            }
        }
    }

    private fun bus(): RedisPubSubBus = synchronized(resourceLock) {
        check(!closed.get())
        pubSubBus ?: RedisPubSubBus(checkNotNull(sharedRedis)).also { pubSubBus = it }
    }

    override fun close() {
        synchronized(resourceLock) {
            if (!closed.compareAndSet(false, true)) return
            pubSubBus?.let { runCatching { it.close() } }
            pubSubBus = null
            redisConn?.let { runCatching { it.closeAsync() } }
            redisConn = null
        }
    }

    suspend fun updateStream(
        callerIdentity: CloudBusinessIdentity,
        ref: SubscriptionStreamRef,
        request: UpdateSubscriptionStreamRequest,
    ) {
        if (closed.get()) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        val callerCred = credentialDigest(checkNotNull(callerIdentity.credential).key)
        if (sharedRedis == null) {
            val local = localSessions[ref] ?: rejectBusiness(BusinessErrorCode.SUBSCRIPTION_STREAM_NOT_FOUND)
            if (local.credentialDigest != callerCred) rejectBusiness(BusinessErrorCode.FORBIDDEN)
            local.applyInMemoryUpdate(request)
            return
        }

        val argv = buildList {
            val unsubIds = request.unsubscribe.distinct()
            add(callerCred)
            add(request.revision.toString())
            add(streamTtlMs.toString())
            add(BusinessSubscriptionMaxPerStream.toString())
            add(wakeupChannel(ref))
            add(unsubIds.size.toString())
            for (unsubId in unsubIds) add(unsubId.toString())
            for (item in request.subscribe) {
                add(item.subId.toString())
                add(BusinessJson.encode(BusinessSubscriptionItem.serializer(), item))
            }
        }.toTypedArray()

        val code = try {
            withTimeoutOrNull(5.seconds) {
                conn().evalLuaScript<String, String, Long>(
                    updateStreamLua,
                    ScriptOutputType.INTEGER,
                    arrayOf(streamKey(ref)),
                    argv,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Could not update subscription state in Redis.", failure)
        } ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Subscription state update returned no Redis receipt within 5s.")

        when (code) {
            1L, 0L -> localSessions[ref]?.reconcileFromRedis { loadRedisDesired(ref) }
            -1L -> rejectBusiness(BusinessErrorCode.SUBSCRIPTION_STREAM_NOT_FOUND)
            -2L -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
            -3L -> rejectBusiness(BusinessErrorCode.BUSY)
            -4L -> rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
            else -> rejectBusiness(BusinessErrorCode.INTERNAL)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun serveStream(
        call: RoutingCall,
        spec: BusinessHttpRoute<Unit, OpenSubscriptionStreamRequest, SubscriptionStreamFrame>,
        observation: BusinessObservation,
        subscriptions: CloudBusinessSubscriptions,
        lease: CloudBusinessSubscriptions.Lease,
        timing: BusinessIoTiming,
        context: CloudBusinessCall,
        initialRequest: OpenSubscriptionStreamRequest,
        lookupStreamById: (String) -> RegisteredBusinessStream<*, *, *>?,
    ) = call.withClientDisconnectCancellation {
        coroutineScope {
        if (closed.get()) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        val idle = checkNotNull(spec.budget.streamIdleTimeout)
        val streamRef = nextSubscriptionStreamRef()
        val credDigest = credentialDigest(checkNotNull(context.identity.credential).key)
        val outbound = Channel<ByteArray>(OutboundFrameBufferCapacity)
        val redisStateLost = CompletableDeferred<BusinessRejected>()
        fun redisStreamMissing() {
            redisStateLost.complete(BusinessRejected(BusinessErrorCode.UNAVAILABLE, message = "Subscription state expired in Redis."))
        }

        fun encodePacket(packet: SubscriptionStreamFrame): ByteArray {
            val sseText = BusinessSse.frame(BusinessSseEvent.Snapshot, SubscriptionStreamFrame.serializer(), packet)
            if (BusinessUtf8.byteCount(sseText) > spec.budget.responseBytes.toUInt()) {
                throw BusinessRejected(BusinessErrorCode.RESPONSE_LIMIT)
            }
            return sseText.encodeToByteArray()
        }

        fun reservePacket(bytes: ByteArray) = BusinessFrame(bytes, subscriptions.reserveFrame(bytes.size))

        val session = LocalMultiplexedSession(
            ref = streamRef,
            credentialDigest = credDigest,
            streamScope = this,
            context = context,
            lookupStreamById = lookupStreamById,
            sendFrame = { outbound.send(encodePacket(it)) },
            onSubCompletedInRedis = if (sharedRedis != null) { subId ->
                withContext(NonCancellable) {
                    runCatching {
                        withTimeoutOrNull(2.seconds) {
                            conn().async().hdel(streamKey(streamRef), "sub:$subId").awaitRedisCancellable()
                        }
                    }
                }
            } else null,
        )

        val openedFrame = reservePacket(encodePacket(SubscriptionStreamFrame.Opened(streamRef)))
        localSessions[streamRef] = session
        var wakeupJob: Job? = null
        var ttlRefreshJob: Job? = null
        try {
            if (sharedRedis != null) {
                val maxInitialSub = initialRequest.subscriptions.maxOfOrNull { it.subId } ?: 0L
                val createArgs = buildList {
                    add(credDigest)
                    add(maxInitialSub.toString())
                    add(streamTtlMs.toString())
                    for (item in initialRequest.subscriptions) {
                        add(item.subId.toString())
                        add(BusinessJson.encode(BusinessSubscriptionItem.serializer(), item))
                    }
                }.toTypedArray()
                val created = try {
                    withTimeoutOrNull(observation.remaining(spec.wait)) {
                        conn().evalLuaScript<String, String, Long>(
                            createStreamLua,
                            ScriptOutputType.INTEGER,
                            arrayOf(streamKey(streamRef)),
                            createArgs,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Could not create subscription state in Redis.", failure)
                }
                if (created != 1L) rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Redis did not confirm subscription state creation.")

                val readyGate = CompletableDeferred<Boolean>()
                wakeupJob = launch {
                    bus().withSubscription(
                        channelName = wakeupChannel(streamRef),
                        capacity = 64,
                        onBufferOverflow = BufferOverflow.DROP_OLDEST,
                    ) { events ->
                        // Listen before loading so no update can fall between the snapshot and subscription.
                        val ready = session.reconcileFromRedis { loadRedisDesired(streamRef) }
                        readyGate.complete(ready)
                        if (!ready) return@withSubscription
                        for (ignored in events) {
                            if (!session.reconcileFromRedis { loadRedisDesired(streamRef) }) {
                                redisStreamMissing()
                                break
                            }
                        }
                    }
                }
                when (withTimeoutOrNull(observation.remaining(spec.wait)) { readyGate.await() }) {
                    null -> throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
                    false -> rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                    true -> Unit
                }
                ttlRefreshJob = launch {
                    while (isActive) {
                        delay(ttlRefreshInterval)
                        val refreshed = try {
                            withTimeoutOrNull(2.seconds) {
                                conn().async().pexpire(streamKey(streamRef), streamTtlMs).awaitRedisCancellable()
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            muxLogger.debug(failure) { "Subscription state TTL refresh failed." }
                            null
                        }
                        // A lost receipt is not proof of expiry. An authoritative miss is.
                        if (refreshed == false) {
                            redisStreamMissing()
                            break
                        }
                    }
                }
            } else {
                session.initializeInMemory(initialRequest.subscriptions)
            }

            if (observation.remaining(spec.wait) == Duration.ZERO) throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
            lease.ensureActive()
            call.response.header("X-Accel-Buffering", "no")
            observation.observeTransport(call, coroutineContext.job)
            var pendingOpened: BusinessFrame? = openedFrame
            call.respond(object : OutgoingContent.WriteChannelContent() {
                override val contentType: ContentType = ContentType.parse(BusinessSseContentType)
                override val status: HttpStatusCode = HttpStatusCode.OK

                override suspend fun writeTo(channel: ByteWriteChannel) {
                    observation.sseHandshake()
                    var first = true
                    suspend fun write(bytes: ByteArray, businessFrame: Boolean = true) {
                        try {
                            lease.whileValid { channel.writeFrame(bytes, timing.write, lease::ensureActive) }
                        } catch (stopped: BusinessSubscriptionStopped) {
                            throw BusinessInterruptedFrame(stopped)
                        } catch (failure: IOException) {
                            if (failure is BusinessSlowWriter) throw failure
                            throw BusinessFrameWriteFailure(failure)
                        }
                        if (first) {
                            first = false
                            lease.firstFrameWritten()
                        }
                        if (businessFrame) observation.firstFrame()
                    }
                    try {
                        val firstOpened = pendingOpened
                        pendingOpened = null
                        if (firstOpened != null) firstOpened.use { write(it.bytes) }
                        var lastKeepalive = TimeSource.Monotonic.markNow()
                        while (true) {
                            if (timing.keepalive < idle && lastKeepalive.elapsedNow() >= timing.keepalive) {
                                write(muxKeepaliveBytes, businessFrame = false)
                                lastKeepalive = TimeSource.Monotonic.markNow()
                                continue
                            }
                            val selectWait = if (timing.keepalive < idle) {
                                (timing.keepalive - lastKeepalive.elapsedNow()).coerceAtLeast(Duration.ZERO)
                            } else {
                                idle
                            }
                            val next = select {
                                lease.ended.onAwait { throw it }
                                redisStateLost.onAwait { throw it }
                                outbound.onReceiveCatching { it }
                                onTimeout(selectWait.inWholeMilliseconds) { null }
                            }
                            if (next == null) {
                                if (timing.keepalive >= idle) throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
                                write(muxKeepaliveBytes, businessFrame = false)
                                lastKeepalive = TimeSource.Monotonic.markNow()
                            } else if (next.isClosed) {
                                next.exceptionOrNull()?.let { throw it }
                                observation.finish(BusinessOutcome.Eof, 200)
                                break
                            } else {
                                // Only the frame being written holds socket write quota.
                                reservePacket(next.getOrThrow()).use { write(it.bytes) }
                            }
                        }
                    } catch (failure: BusinessInterruptedFrame) {
                        observation.observeWriteFailure(failure)
                        observation.error(failure.stopped, 200)
                        channel.cancel(failure)
                        call.abortBusinessTransport(failure)
                    } catch (failure: BusinessSlowWriter) {
                        observation.observeWriteFailure(failure)
                        observation.finish(BusinessOutcome.SlowWriter, 200, BusinessErrorCode.DEADLINE_EXCEEDED, BusinessSseLimitReason.SlowWriter)
                        channel.cancel(failure)
                        call.abortBusinessTransport(failure)
                    } catch (failure: CancellationException) {
                        channel.cancel(failure)
                        throw failure
                    } catch (failure: BusinessFrameWriteFailure) {
                        observation.observeWriteFailure(failure)
                        observation.finish(BusinessOutcome.Cancelled, 200)
                        channel.cancel(failure)
                        call.abortBusinessTransport(failure)
                    } catch (failure: Exception) {
                        val error = observation.error(failure, 200)
                        try {
                            val terminal = BusinessSse.frame(BusinessSseEvent.Error, BusinessError.serializer(), error)
                            subscriptions.encodeFrame(terminal, spec.budget.responseBytes).use {
                                channel.writeFrame(it.bytes, timing.write)
                            }
                        } catch (cancelled: CancellationException) {
                            channel.cancel(cancelled)
                            throw cancelled
                        } catch (writeFailure: Exception) {
                            observation.observeWriteFailure(writeFailure)
                            when (writeFailure) {
                                is BusinessSlowWriter -> observation.terminalWriteLimited(BusinessSseLimitReason.SlowWriter)
                                is BusinessRejected -> writeFailure.sseLimit?.let(observation::terminalWriteLimited)
                            }
                            channel.cancel(writeFailure)
                            call.abortBusinessTransport(writeFailure)
                        }
                    } finally {
                        pendingOpened?.close()
                    }
                }
            })
        } finally {
            withContext(NonCancellable) {
                localSessions.remove(streamRef)
                ttlRefreshJob?.cancel()
                wakeupJob?.cancel()
                session.closeAll()
                outbound.cancel()
                openedFrame.close()
                if (sharedRedis != null) {
                    runCatching {
                        withTimeoutOrNull(2.seconds) {
                            conn().async().unlink(streamKey(streamRef)).awaitRedisCancellable()
                        }
                    }
                }
            }
        }
        }
    }

    private suspend fun loadRedisDesired(ref: SubscriptionStreamRef): RedisDesiredSnapshot? {
        val raw = try {
            withTimeoutOrNull(3.seconds) {
                conn().async().hgetall(streamKey(ref)).awaitRedisCancellable()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw BusinessRejected(BusinessErrorCode.UNAVAILABLE, message = "Could not read subscription state from Redis.", cause = failure)
        } ?: throw BusinessRejected(BusinessErrorCode.UNAVAILABLE, message = "Reading subscription state from Redis timed out after 3s.")
        if (raw.isEmpty()) return null
        val revision = raw["_rev"]?.toLongOrNull()
            ?: throw BusinessRejected(BusinessErrorCode.UNAVAILABLE, message = "Redis subscription state lacks a valid revision.")
        val maxSubscribedId = raw["_maxSub"]?.toLongOrNull()
            ?: throw BusinessRejected(BusinessErrorCode.UNAVAILABLE, message = "Redis subscription state lacks a valid subscription high-water mark.")
        val desired = LinkedHashMap<Long, BusinessSubscriptionItem>()
        for ((field, value) in raw) {
            if (!field.startsWith("sub:")) continue
            val item = try {
                BusinessJson.decode(BusinessSubscriptionItem.serializer(), value)
            } catch (failure: IllegalArgumentException) {
                throw BusinessRejected(BusinessErrorCode.UNAVAILABLE, message = "Invalid Redis subscription entry.", cause = failure)
            }
            desired[item.subId] = item
        }
        return RedisDesiredSnapshot(revision, desired, maxSubscribedId)
    }
}

internal class LocalMultiplexedSession(
    val ref: SubscriptionStreamRef,
    val credentialDigest: String,
    private val streamScope: CoroutineScope,
    private val context: CloudBusinessCall,
    private val lookupStreamById: (String) -> RegisteredBusinessStream<*, *, *>?,
    private val sendFrame: suspend (SubscriptionStreamFrame) -> Unit,
    private val onSubCompletedInRedis: (suspend (Long) -> Unit)?,
) {
    private val mutex = Mutex()
    private val desired = LinkedHashMap<Long, BusinessSubscriptionItem>()
    private val activeJobs = HashMap<Long, Job>()
    private var lastRevision: Long = 0L
    private var appliedRedisRevision: Long = -1L
    private var maxSubscribedId: Long = 0L
    private var closed: Boolean = false

    suspend fun initializeInMemory(initial: List<BusinessSubscriptionItem>) {
        mutex.withLock {
            if (closed) return
            for (item in initial) {
                desired[item.subId] = item
                if (item.subId > maxSubscribedId) maxSubscribedId = item.subId
            }
            reconcileLocked()
        }
    }

    suspend fun applyInMemoryUpdate(request: UpdateSubscriptionStreamRequest) {
        mutex.withLock {
            if (closed) rejectBusiness(BusinessErrorCode.SUBSCRIPTION_STREAM_NOT_FOUND)
            if (request.revision <= lastRevision) return
            val next = LinkedHashMap(desired)
            for (unsubId in request.unsubscribe) {
                next.remove(unsubId)
            }
            var nextMax = maxSubscribedId
            for (item in request.subscribe) {
                val existing = next[item.subId]
                if (existing != null) {
                    if (existing != item) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
                } else if (item.subId > maxSubscribedId) {
                    next[item.subId] = item
                }
                if (item.subId > nextMax) nextMax = item.subId
            }
            if (next.size > BusinessSubscriptionMaxPerStream) {
                rejectBusiness(BusinessErrorCode.BUSY)
            }
            desired.clear()
            desired.putAll(next)
            lastRevision = request.revision
            maxSubscribedId = nextMax
            reconcileLocked()
        }
    }

    suspend fun reconcileFromRedis(load: suspend () -> RedisDesiredSnapshot?): Boolean {
        val snapshot = load() ?: return false
        mutex.withLock {
            if (closed) return false
            if (snapshot.revision <= appliedRedisRevision) return true
            appliedRedisRevision = snapshot.revision
            // Below the prior high-water mark, only retained IDs may survive. A stale field
            // captured before completion (or not yet removed by HDEL) must not restart a job.
            desired.keys.retainAll(snapshot.items.keys)
            for ((subId, item) in snapshot.items) if (subId > maxSubscribedId) desired[subId] = item
            maxSubscribedId = snapshot.maxSubscribedId
            reconcileLocked()
        }
        return true
    }

    suspend fun closeAll() {
        val jobs = mutex.withLock {
            closed = true
            desired.clear()
            activeJobs.values.toList().also { activeJobs.clear() }
        }
        jobs.forEach { it.cancel() }
    }

    private fun reconcileLocked() {
        val toRemove = activeJobs.keys.filter { it !in desired }
        for (subId in toRemove) {
            activeJobs.remove(subId)?.cancel()
        }
        for ((subId, item) in desired) {
            if (subId !in activeJobs) {
                activeJobs[subId] = startSubscriptionJob(item)
            }
        }
    }

    private fun startSubscriptionJob(item: BusinessSubscriptionItem): Job = streamScope.launch {
        val job = coroutineContext[Job]
        var naturalCompletion = false
        try {
            runSubscription(item)
            naturalCompletion = true
            sendFrame(SubscriptionStreamFrame.SubEof(item.subId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            naturalCompletion = true
            val error = classifyBusinessException(failure, item.requestId)
            logInternalBusinessFailure(
                operation = item.target.routeId,
                route = lookupStreamById(item.target.routeId)?.spec?.pathTemplate ?: item.target.routeId,
                requestId = item.requestId,
                status = error.code.status,
                error = error,
                failure = failure,
                subId = item.subId,
            )
            runCatching { sendFrame(SubscriptionStreamFrame.SubError(item.subId, error)) }
        } finally {
            if (naturalCompletion) {
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (activeJobs[item.subId] === job) {
                            activeJobs.remove(item.subId)
                            desired.remove(item.subId)
                        }
                    }
                    onSubCompletedInRedis?.invoke(item.subId)
                }
            }
        }
    }

    private suspend fun runSubscription(item: BusinessSubscriptionItem) {
        val target = item.target
        val registered = lookupStreamById(target.routeId)
            ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        val spec = registered.spec
        if (spec.recovery == BusinessRecovery.SingleSnapshot || spec == GlobalBusinessRoutes.openSubscriptionStream) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        }
        executeRegisteredStream(item.subId, registered, target)
    }

    private suspend fun <P, B, R> executeRegisteredStream(
        subId: Long,
        registered: RegisteredBusinessStream<P, B, R>,
        target: BusinessSubscriptionTarget,
    ) {
        val spec = registered.spec
        authorizeRoute(spec)

        val estimatedUrlBytes = spec.pathTemplate.length +
            target.path.entries.sumOf { it.key.length + it.value.length + 2 } +
            target.query.entries.sumOf { it.key.length + it.value.length + 2 }
        if (estimatedUrlBytes > BusinessMaxUrlBytes) {
            rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE)
        }

        val params: P = decodeRequest {
            spec.url.decode(
                target.path.mapValues { listOf(it.value) },
                target.query.mapValues { listOf(it.value) },
            )
        }

        val reqSerializer = spec.requestSerializer
        val body: B = if (reqSerializer == null) {
            if (target.body != null) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
            @Suppress("UNCHECKED_CAST")
            Unit as B
        } else {
            val rawBody = target.body ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
            if (BusinessUtf8.byteCount(rawBody) > spec.requestBytes.toUInt()) {
                rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE)
            }
            decodeRequest {
                BusinessJson.decode(reqSerializer, rawBody)
            }
        }

        spec.validateStream(registered.open.invoke(context, params, body)).collect { value ->
            val packet = if (spec.response == BusinessHttpResponse.Text) {
                // The legacy producer chunks text; retain its envelope, not its producer limit.
                SubscriptionStreamFrame.Text(subId, value as String)
            } else {
                SubscriptionStreamFrame.Snapshot(subId, BusinessJson.encodeToElement(spec.responseSerializer, value))
            }
            sendFrame(packet)
        }
    }

    private fun authorizeRoute(route: BusinessHttpRoute<*, *, *>) {
        when (context.identity.caller) {
            BusinessCaller.Unauthenticated -> rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
            BusinessCaller.EnvironmentAgent -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
            BusinessCaller.OperatorCookie -> if (route.requiresBearer) {
                rejectBusiness(BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER)
            }
            BusinessCaller.OperatorBearer, BusinessCaller.AgentCli -> Unit
        }
    }
}

private fun credentialDigest(key: BusinessCredentialKey): String = when (key) {
    is BusinessCredentialKey.Browser -> "browser:${key.sessionHash}"
    is BusinessCredentialKey.Device -> "device:${key.tokenId}"
    is BusinessCredentialKey.AgentCli -> "cli:${key.credentialId}"
}
