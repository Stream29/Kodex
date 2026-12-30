package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentschedule.postgres.SchedulesChanged
import io.github.stream29.kodex.agentsession.closeBackendResources
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.eventbus.postgres.OutboxReady
import io.github.stream29.kodex.eventbus.postgres.pendingEventKey
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.scheduler.postgres.BoundedKeyHints
import io.github.stream29.kodex.scheduler.postgres.CommitHint
import io.github.stream29.kodex.scheduler.postgres.CommitHints
import io.github.stream29.kodex.scheduler.postgres.JobHint
import io.github.stream29.kodex.scheduler.postgres.MaxBoundedHintKeys
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal enum class ConfigHint : CommitHint { Providers, Acp }
internal data object MemberRemovalsPending : CommitHint

private const val AllEvents = "*"
private val eventKey = Regex("[0-9a-f]{24}:[0-9a-f]{24}")

/** One dirty bit per topic and a bounded set of event digests. Never suspend under the lock. */
private class Mailbox {
    private var pending = CommitHints()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    fun offer(update: CommitHints.() -> Unit) {
        synchronized(this) { pending.update() }
        wake.trySend(Unit)
    }

    suspend fun drain(consume: suspend (CommitHints) -> Unit) {
        for (signal in wake) {
            currentCoroutineContext().ensureActive()
            val batch = synchronized(this) { pending.also { pending = CommitHints() } }
            if (!batch.empty()) consume(batch)
        }
    }
}

/** Lossless bounded batch of internal catalog routing keys (<=256 keys or [overflow]). */
public data class CatalogHintBatch(
    public val keys: Set<String>,
    public val overflow: Boolean,
)

private fun CommitHints.empty(): Boolean =
    fixed.isEmpty() && routingKeys.isEmpty() && !refreshAll && catalog.isEmpty

/** Owner closes this after storage and Provider, before returning the borrowed Redis and database handles. */
public suspend fun bindCloudCommitHints(
    database: PostgresDatabase,
    redis: SharedRedisClient?,
    namespace: String,
    runsWorker: Boolean,
    runsApi: Boolean,
): CloudCommitHints {
    val hints = CloudCommitHints(database, redis, namespace)
    try {
        hints.start(runsWorker, runsApi)
        return hints
    } catch (failure: Throwable) {
        hints.closeAndJoin()
        throw failure
    }
}

/** Binds publish-only commit hints for the Admin backend lifetime without subscribing to Redis topics. */
public suspend fun <T> withAdminCommitHints(
    database: PostgresDatabase,
    redis: SharedRedisClient,
    namespace: String,
    block: suspend () -> T,
): T {
    val hints = CloudCommitHints(database, redis, namespace)
    var primary: Throwable? = null
    return try {
        hints.startPublishing()
        block()
    } catch (failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        closeBackendResources(primary, hints::closeAndJoin)
    }
}

public class CloudCommitHints internal constructor(
    internal val database: PostgresDatabase,
    private val redis: SharedRedisClient?,
    namespace: String,
) {
    private val lifetime = SupervisorJob()
    private val scope = CoroutineScope(lifetime + Dispatchers.Default + CoroutineName("cloud-commit-hints"))
    private val prefix = listOf(namespace, database.config.database, database.schema)
        .joinToString(separator = "", prefix = "kodex:hints:", postfix = ":") { "${it.length}:$it" }
    private val outgoing = Mailbox()
    private val incoming = Mailbox()
    private val drops = AtomicLong()
    public val droppedBatches: Long get() = drops.get()
    private var binding: AutoCloseable? = null

    private val topics = mapOf(
        JobHint.Ready to "ready",
        OutboxReady to "outbox",
        SchedulesChanged to "schedules",
        MemberRemovalsPending to "member-removals",
        ConfigHint.Acp to "acp",
        ConfigHint.Providers to "providers",
    )
    private val pulses = topics.keys.associateWith {
        MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    }
    internal val schedulerWakeups: Flow<Unit> get() = pulses.getValue(JobHint.Ready)
    public val outboxWakeups: Flow<Unit> get() = pulses.getValue(OutboxReady)
    internal val scheduleWakeups: Flow<Unit> get() = pulses.getValue(SchedulesChanged)
    public val memberRemovalWakeups: Flow<Unit> get() = pulses.getValue(MemberRemovalsPending)
    internal val acpConfigWakeups: Flow<Unit> get() = pulses.getValue(ConfigHint.Acp)
    public val providerChanges: Flow<Unit> get() = pulses.getValue(ConfigHint.Providers)

    private val waiters = mutableSetOf<Channel<Unit>>()
    private val buckets = mutableMapOf<String, MutableSet<Channel<Unit>>>()
    private class MutableCatalogListener {
        private var pending = BoundedKeyHints(MaxBoundedHintKeys)
        val wake = Channel<Unit>(Channel.CONFLATED)

        fun offer(batch: BoundedKeyHints) {
            synchronized(this) { pending.merge(batch) }
            wake.trySend(Unit)
        }

        fun drain(): CatalogHintBatch? = synchronized(this) {
            if (pending.isEmpty) return@synchronized null
            val out = pending
            pending = BoundedKeyHints(MaxBoundedHintKeys)
            CatalogHintBatch(
                keys = if (out.overflow) emptySet() else out.keys,
                overflow = out.overflow,
            )
        }

        fun close() { wake.close() }
    }
    private val catalogListeners = mutableSetOf<MutableCatalogListener>()
    private var catalogConfirmed = false
    private val events = redis?.let { client ->
        scope.launch(start = CoroutineStart.LAZY) {
            subscribe(client, "events") { payload ->
                incoming.offer { addKey(payload?.takeIf(eventKey::matches)) }
            }
        }
    }
    private val catalogSub = redis?.let { client ->
        scope.launch(start = CoroutineStart.LAZY) {
            subscribe(
                client = client,
                topic = "catalog",
                onClosed = { synchronized(catalogListeners) { catalogConfirmed = false } },
            ) { payload ->
                if (payload == null) {
                    synchronized(catalogListeners) { catalogConfirmed = true }
                }
                incoming.offer {
                    when {
                        payload == null || payload.isEmpty() || payload == AllEvents -> addCatalogKey(null)
                        else -> for (line in payload.split('\n')) {
                            if (line.isNotEmpty()) addCatalogKey(line)
                        }
                    }
                }
            }
        }
    }

    internal fun startPublishing() {
        binding = database.bindCommitHints { batch ->
            if (!batch.empty() && lifetime.isActive) outgoing.offer { merge(batch) }
        }
        scope.launch {
            outgoing.drain { batch ->
                if (JobHint.Dead in batch.fixed) {
                    batch.add(JobHint.Ready)
                    batch.add(SchedulesChanged)
                }
                if (redis == null) dispatch(batch) else publish(redis, batch)
            }
        }
    }

    internal fun start(runsWorker: Boolean, runsApi: Boolean) {
        startPublishing()
        scope.launch { incoming.drain(::dispatch) }
        if (redis != null) for ((topic, name) in topics) {
            if (!runsWorker && (topic == JobHint.Ready || topic == OutboxReady || topic == MemberRemovalsPending)) continue
            if (!runsApi && topic == SchedulesChanged) continue
            scope.launch { subscribe(redis, name) { incoming.offer { add(topic) } } }
        }
    }

    private suspend fun publish(client: SharedRedisClient, batch: CommitHints) {
        try {
            withTimeout(1.seconds) {
                val commands = client.connectStrings().async()
                for ((topic, name) in topics) {
                    if (topic in batch.fixed) commands.publish(prefix + name, "").awaitRedisCancellable()
                }
                if (batch.refreshAll || batch.routingKeys.any { !eventKey.matches(it) }) {
                    commands.publish(prefix + "events", AllEvents).awaitRedisCancellable()
                } else for (key in batch.routingKeys) {
                    ensureActive()
                    commands.publish(prefix + "events", key).awaitRedisCancellable()
                }
                if (!batch.catalog.isEmpty) {
                    val payload = if (batch.catalog.overflow || batch.catalog.keys.any { '\n' in it }) {
                        AllEvents
                    } else {
                        batch.catalog.keys.joinToString("\n")
                    }
                    commands.publish(prefix + "catalog", payload).awaitRedisCancellable()
                }
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            drops.incrementAndGet()
        }
    }

    private suspend fun subscribe(
        client: SharedRedisClient,
        topic: String,
        onClosed: () -> Unit = {},
        dirty: (String?) -> Unit,
    ) {
        var backoff = 2_000L
        while (currentCoroutineContext().isActive && !client.isClosed) {
            val closed = CompletableDeferred<Unit>()
            try {
                client.bus.withSubscription(
                    channelName = prefix + topic,
                    onEvent = { dirty((it as? RedisPubSubEvent.Message)?.payload) },
                    onClose = {
                        onClosed()
                        closed.complete(Unit)
                    },
                ) {
                    dirty(null) // confirmed subscription covers the gap before admission
                    closed.await()
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            } finally {
                onClosed()
            }
            if (client.isClosed) return
            delay(Random.nextLong(backoff / 2, backoff + 1))
            backoff = minOf(30_000L, backoff * 2)
        }
    }

    private fun dispatch(batch: CommitHints) {
        for (topic in batch.fixed) pulses[topic]?.tryEmit(Unit)
        if (!batch.catalog.isEmpty) {
            val listeners = synchronized(catalogListeners) { catalogListeners.toList() }
            for (listener in listeners) listener.offer(batch.catalog)
        }
        if (!batch.refreshAll && batch.routingKeys.isEmpty()) return
        val targets = synchronized(waiters) {
            if (batch.refreshAll) waiters.toList()
            else batch.routingKeys.flatMapTo(mutableSetOf()) { buckets[it].orEmpty() }
        }
        targets.forEach { it.trySend(Unit) }
    }

    /**
     * Subscribes to the independent scoped catalog hint topic without `conflate` or `DROP_OLDEST`
     * on keys. Emits an initial overflow batch after Redis confirms subscription (or immediately
     * for single-process mode without Redis) so callers close the subscribe/read gap.
     */
    internal fun subscribeCatalogHints(): Flow<CatalogHintBatch> = kotlinx.coroutines.flow.flow {
        val listener = MutableCatalogListener()
        val alreadyConfirmed = synchronized(catalogListeners) {
            catalogListeners.add(listener)
            catalogSub == null || catalogConfirmed
        }
        try {
            if (alreadyConfirmed) {
                listener.offer(BoundedKeyHints(MaxBoundedHintKeys).apply { add(null) })
            } else {
                catalogSub?.start()
            }
            for (ignored in listener.wake) {
                val batch = listener.drain()
                if (batch != null) emit(batch)
            }
        } finally {
            synchronized(catalogListeners) { catalogListeners.remove(listener) }
            listener.close()
        }
    }

    internal suspend fun <T> withDynamicEventWakeups(
        ids: Collection<String>,
        block: suspend (ReceiveChannel<Unit>) -> T,
    ): T {
        require(ids.isNotEmpty() && ids.none(String::isBlank))
        val tenant = currentUser().tenantId
        val keys = ids.mapTo(mutableSetOf()) { pendingEventKey(tenant, it) }
        val wake = Channel<Unit>(Channel.CONFLATED)
        synchronized(waiters) {
            waiters.add(wake)
            for (key in keys) buckets.getOrPut(key) { mutableSetOf() }.add(wake)
        }
        return try {
            events?.start()
            block(wake)
        } finally {
            synchronized(waiters) {
                waiters.remove(wake)
                for (key in keys) {
                    val bucket = buckets.getValue(key)
                    bucket.remove(wake)
                    if (bucket.isEmpty()) buckets.remove(key)
                }
            }
            wake.close()
        }
    }

    public suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        binding?.close()
        synchronized(catalogListeners) {
            catalogListeners.toList().also { catalogListeners.clear() }
        }.forEach(MutableCatalogListener::close)
        lifetime.cancelAndJoin()
    }
}
