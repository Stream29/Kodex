package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.MaxReplicaTerminalPullCalls
import io.github.stream29.kodex.env.protocol.MaxReplicaTerminalPullExecutions
import io.github.stream29.kodex.env.protocol.MaxTerminalOutputPullEncodedBytes
import io.github.stream29.kodex.env.protocol.TerminalOutputPullTimeoutMillis
import io.github.stream29.kodex.environment.host.EnvironmentChannel
import io.github.stream29.kodex.environment.host.EnvironmentOwner
import io.github.stream29.kodex.environment.host.TerminalOutputPullRelayPort
import io.github.stream29.kodex.environment.host.TerminalOutputPullWireResult
import io.github.stream29.kodex.environment.host.findLiveTerminalPullSession
import io.github.stream29.kodex.environment.host.pullTerminalOutputLocal
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.lettuce.core.RedisChannelHandler
import io.lettuce.core.RedisConnectionStateAdapter
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.pubsub.RedisPubSubAdapter
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private val pullRelayLogger = KotlinLogging.logger {}
private const val MaxPullRelayMessageChars: Int = MaxTerminalOutputPullEncodedBytes + 64 * 1024
private const val PullRelayReconnectDelayMillis: Long = 500L
private const val PullRelayCancelTimeoutMillis: Long = 500L
private const val PullRelayInboundCapacity: Int = MaxReplicaTerminalPullCalls + MaxReplicaTerminalPullExecutions + 16

private val PullRelayJson: Json = Json {
    classDiscriminator = "kind"
    encodeDefaults = true
    ignoreUnknownKeys = false
}

@Serializable
private sealed interface PullRelayMessage {
    @Serializable
    @SerialName("req")
    data class Request(
        val replyReplicaId: String,
        val callId: ExecutionCallId,
        val caller: UserContext,
        val envOwner: ResourceOwner,
        val environmentId: EnvironmentId,
        val expectedGeneration: ConnectionGeneration,
        val request: EnvironmentOperation.ReadTerminalOutput,
    ) : PullRelayMessage

    @Serializable
    @SerialName("rep")
    data class Reply(
        val callId: ExecutionCallId,
        val environmentId: EnvironmentId,
        val expectedGeneration: ConnectionGeneration,
        val result: TerminalOutputPullWireResult,
    ) : PullRelayMessage

    @Serializable
    @SerialName("cancel")
    data class Cancel(
        val replyReplicaId: String,
        val callId: ExecutionCallId,
        val environmentId: EnvironmentId,
        val expectedGeneration: ConnectionGeneration,
    ) : PullRelayMessage
}

/**
 * Directed Redis Pub/Sub relay for cross-replica terminal output pulls.
 *
 * Uses one dedicated Pub/Sub subscriber connection and one dedicated publish connection, completely
 * isolated from [SharedRedisClient.bus]. Never writes Redis keys, streams, or caches; only
 * publishes bounded envelopes directly to the owning or calling replica's inbox channel.
 */
public class RedisTerminalOutputPullRelay(
    private val currentChannel: () -> EnvironmentChannel,
    private val redis: SharedRedisClient,
    private val scope: CoroutineScope,
    namespace: String,
    private val replicaId: String,
) : TerminalOutputPullRelayPort, AutoCloseable {
    init {
        require(replicaId.isNotBlank() && ':' !in replicaId) { "Invalid replicaId for pull relay." }
    }

    private val prefix = "${namespace.trimEnd(':')}:env:pull"
    private val replyChannel = "$prefix:reply:$replicaId"
    private val requestChannelPrefix = "$prefix:req:"
    private val replyChannelPrefix = "$prefix:reply:"
    private val requestChannel = "$requestChannelPrefix$replicaId"

    private class PendingPull(
        val environmentId: EnvironmentId,
        val expectedGeneration: ConnectionGeneration,
        val deferred: CompletableDeferred<TerminalOutputPullWireResult> = CompletableDeferred(),
    )

    private class ActiveOwnerPull(
        val replyReplicaId: String,
        val environmentId: EnvironmentId,
        val expectedGeneration: ConnectionGeneration,
        val job: Job,
    )

    private data class InboundFrame(val channel: String, val payload: String)

    private val closed = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private var started = false
    private var ready = CompletableDeferred<Unit>()
    private var subConn: StatefulRedisPubSubConnection<String, String>? = null
    private var pubConn: StatefulRedisConnection<String, String>? = null
    private val reconnectSignals = Channel<Unit>(Channel.CONFLATED)
    private val inbound = Channel<InboundFrame>(capacity = PullRelayInboundCapacity)
    private val waiters = ConcurrentHashMap<String, PendingPull>()
    private val ownerJobs = ConcurrentHashMap<String, ActiveOwnerPull>()
    private var maintainerJob: Job? = null
    private var dispatcherJob: Job? = null

    public fun start() {
        ensureStarted()
    }

    private fun ensureStarted() {
        synchronized(lifecycleLock) {
            check(!closed.get()) { "Terminal output pull relay is closed." }
            if (started) return
            started = true
            dispatcherJob = scope.launch(Dispatchers.Default + CoroutineName("terminal-pull-relay-dispatch")) {
                for (frame in inbound) {
                    handleInbound(frame)
                }
            }
            maintainerJob = scope.launch(Dispatchers.IO + CoroutineName("terminal-pull-relay-conn")) {
                maintainConnections()
            }
        }
    }

    private suspend fun maintainConnections() {
        while (!closed.get()) {
            val opened = try {
                val sub = redis.connectDedicatedPubSubStrings()
                val pub = try {
                    redis.connectDedicatedStrings()
                } catch (failure: Throwable) {
                    sub.closeAsync()
                    throw failure
                }
                val seenDisconnect = AtomicBoolean(false)
                sub.addListener(object : RedisPubSubAdapter<String, String>() {
                    override fun message(channel: String, message: String) {
                        if (closed.get() || message.length > MaxPullRelayMessageChars) return
                        // Never block Netty event loop or decode payload here.
                        inbound.trySend(InboundFrame(channel, message))
                    }
                })
                sub.addListener(object : RedisConnectionStateAdapter() {
                    override fun onRedisDisconnected(connection: RedisChannelHandler<*, *>) {
                        if (synchronized(lifecycleLock) { subConn === connection }) {
                            seenDisconnect.set(true)
                            onConnectionLost()
                        }
                    }

                    override fun onRedisConnected(connection: RedisChannelHandler<*, *>, socketAddress: SocketAddress) {
                        // Resubscribe after Lettuce reconnect; wake callers so they retry with a fresh callId.
                        if (seenDisconnect.get() && synchronized(lifecycleLock) { subConn === connection }) {
                            onConnectionLost()
                        }
                    }
                })
                sub.async().subscribe(replyChannel, requestChannel).awaitRedisCancellable()
                sub to pub
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                pullRelayLogger.warn { "Terminal pull relay connection setup failed (${failure::class.simpleName})." }
                val prevReady = synchronized(lifecycleLock) { ready.also { ready = CompletableDeferred() } }
                prevReady.completeExceptionally(failure)
                wakeAllWaiters()
                delay(PullRelayReconnectDelayMillis)
                continue
            }

            var oldSub: StatefulRedisPubSubConnection<String, String>? = null
            var oldPub: StatefulRedisConnection<String, String>? = null
            var prevReady: CompletableDeferred<Unit>? = null
            var droppedDuringSetup = false
            synchronized(lifecycleLock) {
                if (closed.get()) {
                    opened.first.closeAsync()
                    opened.second.closeAsync()
                    return
                }
                if (!opened.first.isOpen) {
                    opened.first.closeAsync()
                    opened.second.closeAsync()
                    droppedDuringSetup = true
                    return@synchronized
                }
                oldSub = subConn
                oldPub = pubConn
                subConn = opened.first
                pubConn = opened.second
                prevReady = ready
            }
            oldSub?.closeAsync()
            oldPub?.closeAsync()
            if (droppedDuringSetup) {
                wakeAllWaiters()
                delay(PullRelayReconnectDelayMillis)
                continue
            }
            prevReady?.complete(Unit)

            if (reconnectSignals.receiveCatching().isClosed || closed.get()) return
            synchronized(lifecycleLock) {
                if (!ready.isCompleted) return@synchronized
                ready = CompletableDeferred()
            }
            wakeAllWaiters()
            delay(PullRelayReconnectDelayMillis)
        }
    }

    private fun onConnectionLost() {
        if (closed.get()) return
        wakeAllWaiters()
        reconnectSignals.trySend(Unit)
    }

    private fun wakeAllWaiters() {
        val snapshot = waiters.entries.toList()
        for ((callId, pending) in snapshot) {
            if (waiters.remove(callId, pending)) {
                pending.deferred.complete(TerminalOutputPullWireResult.Unavailable)
            }
        }
    }

    private fun handleInbound(frame: InboundFrame) {
        val decoded = try {
            PullRelayJson.decodeFromString(PullRelayMessage.serializer(), frame.payload)
        } catch (_: Exception) {
            return
        }
        when (frame.channel) {
            replyChannel -> {
                val reply = decoded as? PullRelayMessage.Reply ?: return
                val pending = waiters[reply.callId.value] ?: return
                if (pending.environmentId != reply.environmentId || pending.expectedGeneration != reply.expectedGeneration) {
                    return
                }
                if (waiters.remove(reply.callId.value, pending)) {
                    pending.deferred.complete(reply.result)
                }
            }
            requestChannel -> when (decoded) {
                is PullRelayMessage.Request -> handleOwnerRequest(decoded)
                is PullRelayMessage.Cancel -> handleOwnerCancel(decoded)
                is PullRelayMessage.Reply -> Unit
            }
        }
    }

    private fun handleOwnerRequest(req: PullRelayMessage.Request) {
        if (req.replyReplicaId.isBlank() || ':' in req.replyReplicaId || req.request.dispatchTicket.isBlank()) return
        if (ownerJobs.size >= MaxReplicaTerminalPullExecutions) {
            scope.launch(Dispatchers.Default) {
                publishReply(req.replyReplicaId, req.callId, req.environmentId, req.expectedGeneration, TerminalOutputPullWireResult.Busy)
            }
            return
        }
        val channel = currentChannel()
        val live = channel.findLiveTerminalPullSession(
            environmentId = req.environmentId,
            expectedGeneration = req.expectedGeneration,
            envOwner = req.envOwner,
            caller = req.caller,
        )
        if (live == null) {
            scope.launch(Dispatchers.Default) {
                publishReply(
                    req.replyReplicaId, req.callId, req.environmentId, req.expectedGeneration,
                    TerminalOutputPullWireResult.Unavailable,
                )
            }
            return
        }
        lateinit var activeEntry: ActiveOwnerPull
        val job = scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
            val result = try {
                channel.pullTerminalOutputLocal(
                    exactSession = live,
                    caller = req.caller,
                    environmentId = req.environmentId,
                    expectedGeneration = req.expectedGeneration,
                    callId = req.callId,
                    request = req.request,
                    timeoutMillis = TerminalOutputPullTimeoutMillis,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                TerminalOutputPullWireResult.Unavailable
            } finally {
                ownerJobs.remove(req.callId.value, activeEntry)
            }
            publishReply(req.replyReplicaId, req.callId, req.environmentId, req.expectedGeneration, result)
        }
        activeEntry = ActiveOwnerPull(req.replyReplicaId, req.environmentId, req.expectedGeneration, job)
        if (ownerJobs.putIfAbsent(req.callId.value, activeEntry) != null) {
            job.cancel()
            return
        }
        job.invokeOnCompletion { ownerJobs.remove(req.callId.value, activeEntry) }
        job.start()
    }

    private fun handleOwnerCancel(cancel: PullRelayMessage.Cancel) {
        val entry = ownerJobs[cancel.callId.value] ?: return
        if (entry.replyReplicaId != cancel.replyReplicaId ||
            entry.environmentId != cancel.environmentId ||
            entry.expectedGeneration != cancel.expectedGeneration
        ) return
        entry.job.cancel(CancellationException("Cancelled by calling replica"))
    }

    private suspend fun publishReply(
        targetReplicaId: String,
        callId: ExecutionCallId,
        environmentId: EnvironmentId,
        expectedGeneration: ConnectionGeneration,
        result: TerminalOutputPullWireResult,
    ) {
        val encoded = try {
            PullRelayJson.encodeToString(
                PullRelayMessage.serializer(),
                PullRelayMessage.Reply(callId, environmentId, expectedGeneration, result),
            )
        } catch (_: Exception) {
            return
        }
        if (encoded.length > MaxPullRelayMessageChars) {
            val fallback = PullRelayJson.encodeToString(
                PullRelayMessage.serializer(),
                PullRelayMessage.Reply(callId, environmentId, expectedGeneration, TerminalOutputPullWireResult.Unavailable),
            )
            publishRaw("$replyChannelPrefix$targetReplicaId", fallback)
            return
        }
        publishRaw("$replyChannelPrefix$targetReplicaId", encoded)
    }

    private suspend fun publishRaw(targetChannel: String, payload: String): Boolean {
        val conn = synchronized(lifecycleLock) { if (closed.get()) null else pubConn } ?: return false
        return try {
            conn.async().publish(targetChannel, payload).awaitRedisCancellable()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun pull(
        owner: EnvironmentOwner,
        environmentId: EnvironmentId,
        callId: ExecutionCallId,
        request: EnvironmentOperation.ReadTerminalOutput,
        timeoutMillis: Long,
    ): TerminalOutputPullWireResult {
        if (closed.get()) return TerminalOutputPullWireResult.Unavailable
        ensureStarted()
        val boundedMs = timeoutMillis.coerceIn(1L, TerminalOutputPullTimeoutMillis)
        val subscribed = try {
            withTimeoutOrNull(boundedMs) {
                synchronized(lifecycleLock) { ready }.await()
                true
            } ?: return TerminalOutputPullWireResult.Unavailable
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            return TerminalOutputPullWireResult.Unavailable
        }
        if (!subscribed || closed.get()) return TerminalOutputPullWireResult.Unavailable
        if (waiters.size >= MaxReplicaTerminalPullCalls) return TerminalOutputPullWireResult.Busy
        val pending = PendingPull(environmentId, owner.generation)
        if (waiters.putIfAbsent(callId.value, pending) != null) return TerminalOutputPullWireResult.Unavailable
        var published = false
        try {
            val encoded = PullRelayJson.encodeToString(
                PullRelayMessage.serializer(),
                PullRelayMessage.Request(
                    replyReplicaId = replicaId,
                    callId = callId,
                    caller = currentUser(),
                    envOwner = owner.envOwner,
                    environmentId = environmentId,
                    expectedGeneration = owner.generation,
                    request = request,
                ),
            )
            if (encoded.length > MaxPullRelayMessageChars) return TerminalOutputPullWireResult.Unavailable
            published = publishRaw("$requestChannelPrefix${owner.replicaId}", encoded)
            if (!published) return TerminalOutputPullWireResult.Unavailable
            return withTimeoutOrNull(boundedMs) { pending.deferred.await() }
                ?: TerminalOutputPullWireResult.Unavailable
        } finally {
            waiters.remove(callId.value, pending)
            if (published && !pending.deferred.isCompleted) {
                withContext(NonCancellable) {
                    val cancel = PullRelayJson.encodeToString(
                        PullRelayMessage.serializer(),
                        PullRelayMessage.Cancel(replicaId, callId, environmentId, owner.generation),
                    )
                    withTimeoutOrNull(PullRelayCancelTimeoutMillis) {
                        publishRaw("$requestChannelPrefix${owner.replicaId}", cancel)
                    }
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val sub: StatefulRedisPubSubConnection<String, String>?
        val pub: StatefulRedisConnection<String, String>?
        val readyToFail: CompletableDeferred<Unit>
        synchronized(lifecycleLock) {
            sub = subConn
            pub = pubConn
            subConn = null
            pubConn = null
            readyToFail = ready
        }
        readyToFail.completeExceptionally(CancellationException("Terminal output pull relay closed"))
        reconnectSignals.close()
        inbound.close()
        wakeAllWaiters()
        for ((_, entry) in ownerJobs.entries.toList()) {
            entry.job.cancel()
        }
        ownerJobs.clear()
        maintainerJob?.cancel()
        dispatcherJob?.cancel()
        sub?.closeAsync()
        pub?.closeAsync()
    }
}
