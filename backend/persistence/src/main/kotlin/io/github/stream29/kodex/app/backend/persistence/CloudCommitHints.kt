package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentschedule.postgres.SchedulesChanged
import io.github.stream29.kodex.agentsession.closeBackendResources
import io.github.stream29.kodex.agentsession.postgres.ProjectionCommitHintKeys
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.eventbus.postgres.OutboxReady
import io.github.stream29.kodex.eventbus.postgres.pendingEventKey
import io.github.stream29.kodex.identity.TenantId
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
import kotlinx.coroutines.Job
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal enum class ConfigHint : CommitHint { Providers, Acp }
internal data object MemberRemovalsPending : CommitHint

private const val AllEvents = "*"
private val eventKey = Regex("[0-9a-f]{24}:[0-9a-f]{24}")
private const val PersonalProjectionTopic = "projection-personal"
private const val ResourceProjectionTopic = "projection-resource"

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

/** Reason requiring an immediate lightweight watermark recheck across subscribed projection scopes (§2.6, W70). */
public enum class ProjectionHintRecheckReason {
    /** Initial subscription confirmed (or single-process mode ready); covers the subscribe/read gap. */
    SubscriptionConfirmed,

    /** Shared Redis hint channel disconnected or failed to subscribe; verify watermarks immediately (§2.6). */
    NotificationDisconnected,

    /** Shared Redis hint channel reconnected after interruption; verify watermarks immediately (§2.6). */
    NotificationReconnected,

    /** Bounded hint capacity exceeded (>256 distinct keys) or wildcard/malformed wire hint received. */
    Overflow,
}

/**
 * Narrow, non-sensitive post-commit wakeup hint for personal durable projections (`H_agent`, §2.6, U11).
 *
 * Never carries change bodies, durable snapshots, watermarks, or authorization decisions; consumers
 * must read authoritative state from PostgreSQL.
 */
public sealed interface PersonalProjectionHint {
    /** Bounded set (`1..256`) of personal owners whose durable projection lanes committed changes. */
    public data class Owners(
        public val owners: Set<ProjectionOwner>,
    ) : PersonalProjectionHint {
        init {
            require(owners.isNotEmpty() && owners.size <= MaxBoundedHintKeys) {
                "PersonalProjectionHint.Owners must carry 1..$MaxBoundedHintKeys owners (got ${owners.size})."
            }
        }
    }

    /** Immediate lightweight watermark verification required across all subscribed personal owners. */
    public data class RecheckAll(
        public val reason: ProjectionHintRecheckReason,
    ) : PersonalProjectionHint
}

/**
 * Narrow, non-sensitive post-commit wakeup hint for tenant resource projections (`h_resource`, §2.6, U11).
 *
 * Carries only `TenantId` routing keys (never fanned out per tenant user and never carrying resource
 * payloads, watermarks, or authorization grants). Consumers must filter changes by current authorization;
 * unmatched principals receive no business events.
 */
public sealed interface ResourceProjectionHint {
    /** Bounded set (`1..256`) of tenants whose resource projection lane committed changes. */
    public data class Tenants(
        public val tenantIds: Set<TenantId>,
    ) : ResourceProjectionHint {
        init {
            require(tenantIds.isNotEmpty() && tenantIds.size <= MaxBoundedHintKeys) {
                "ResourceProjectionHint.Tenants must carry 1..$MaxBoundedHintKeys tenants (got ${tenantIds.size})."
            }
        }
    }

    /** Immediate lightweight watermark verification required across all subscribed tenant resource lanes. */
    public data class RecheckAll(
        public val reason: ProjectionHintRecheckReason,
    ) : ResourceProjectionHint
}

private fun CommitHints.empty(): Boolean =
    fixed.isEmpty() &&
        routingKeys.isEmpty() &&
        !refreshAll &&
        personalProjections.isEmpty &&
        resourceProjections.isEmpty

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
    @Volatile
    private var subscribesApi: Boolean = false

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

    private enum class HubSubscriptionState { Idle, Confirmed, Disconnected }

    private class MutableProjectionHintListener<T, H>(
        private val makeKeys: (Set<T>) -> H,
        private val makeRecheck: (ProjectionHintRecheckReason) -> H,
    ) {
        private val lock = Any()
        private val pendingKeys = LinkedHashSet<T>()
        private var pendingRecheck: ProjectionHintRecheckReason? = null
        private var lastLifecycleSeq: Long = 0L
        val wake = Channel<Unit>(Channel.CONFLATED)

        fun offerKeys(keys: Set<T>) {
            if (keys.isEmpty()) return
            val shouldWake = synchronized(lock) {
                if (pendingRecheck != null) return@synchronized false
                for (key in keys) {
                    if (pendingKeys.add(key) && pendingKeys.size > MaxBoundedHintKeys) {
                        pendingKeys.clear()
                        pendingRecheck = ProjectionHintRecheckReason.Overflow
                        break
                    }
                }
                true
            }
            if (shouldWake) wake.trySend(Unit)
        }

        fun offerOverflow() {
            synchronized(lock) {
                pendingKeys.clear()
                pendingRecheck = mergeRecheckReason(pendingRecheck, ProjectionHintRecheckReason.Overflow)
            }
            wake.trySend(Unit)
        }

        fun offerLifecycleRecheck(reason: ProjectionHintRecheckReason, lifecycleSeq: Long) {
            val shouldWake = synchronized(lock) {
                if (lifecycleSeq < lastLifecycleSeq) return@synchronized false
                lastLifecycleSeq = lifecycleSeq
                pendingKeys.clear()
                pendingRecheck = mergeRecheckReason(pendingRecheck, reason)
                true
            }
            if (shouldWake) wake.trySend(Unit)
        }

        fun drain(): H? = synchronized(lock) {
            val recheck = pendingRecheck
            if (recheck != null) {
                pendingRecheck = null
                pendingKeys.clear()
                return@synchronized makeRecheck(recheck)
            }
            if (pendingKeys.isEmpty()) return@synchronized null
            val snapshot = pendingKeys.toSet()
            pendingKeys.clear()
            makeKeys(snapshot)
        }

        fun close() { wake.close() }
    }

    private class ProjectionHintHub<T, H>(
        private val decodeKeyOrNull: (String) -> T?,
        private val makeKeys: (Set<T>) -> H,
        private val makeRecheck: (ProjectionHintRecheckReason) -> H,
    ) {
        private val lock = Any()
        private val listeners = LinkedHashSet<MutableProjectionHintListener<T, H>>()
        private var state: HubSubscriptionState = HubSubscriptionState.Idle
        private var everConfirmed: Boolean = false
        private var activeAttempt: Long = 0L
        private var attemptHasLifecycleTransition: Boolean = false
        private var lifecycleSeq: Long = 0L
        private var closed: Boolean = false

        fun beginSubscriptionAttempt(): Long = synchronized(lock) {
            activeAttempt += 1L
            attemptHasLifecycleTransition = false
            activeAttempt
        }

        fun offerLocalBatch(batch: BoundedKeyHints) {
            val targets = snapshotListenersIfActive()
            if (targets.isEmpty()) return
            if (batch.overflow || batch.keys.size > MaxBoundedHintKeys) {
                deliverOverflow(targets)
                return
            }
            val decoded = LinkedHashSet<T>(batch.keys.size)
            for (raw in batch.keys) {
                val parsed = decodeKeyOrNull(raw)
                if (parsed == null) {
                    deliverOverflow(targets)
                    return
                }
                decoded.add(parsed)
            }
            if (decoded.isEmpty()) return
            for (listener in targets) listener.offerKeys(decoded)
        }

        fun offerWirePayload(attempt: Long, payload: String) {
            val targets = synchronized(lock) {
                if (closed || attempt != activeAttempt || listeners.isEmpty()) emptyList() else listeners.toList()
            }
            if (targets.isEmpty()) return
            if (payload.isEmpty() || payload == AllEvents) {
                deliverOverflow(targets)
                return
            }
            val decoded = LinkedHashSet<T>()
            for (line in payload.split('\n')) {
                val parsed = decodeKeyOrNull(line)
                if (parsed == null) {
                    deliverOverflow(targets)
                    return
                }
                if (decoded.add(parsed) && decoded.size > MaxBoundedHintKeys) {
                    deliverOverflow(targets)
                    return
                }
            }
            if (decoded.isEmpty()) {
                deliverOverflow(targets)
                return
            }
            for (listener in targets) listener.offerKeys(decoded)
        }

        fun onConfirmed(attempt: Long) {
            val targets: List<MutableProjectionHintListener<T, H>>
            val reason: ProjectionHintRecheckReason
            val seq: Long
            synchronized(lock) {
                if (closed || attempt != activeAttempt || attemptHasLifecycleTransition) return
                reason = if (everConfirmed || state == HubSubscriptionState.Disconnected) {
                    ProjectionHintRecheckReason.NotificationReconnected
                } else {
                    ProjectionHintRecheckReason.SubscriptionConfirmed
                }
                everConfirmed = true
                state = HubSubscriptionState.Confirmed
                seq = ++lifecycleSeq
                targets = listeners.toList()
            }
            deliverLifecycleRecheck(targets, reason, seq)
        }

        fun onReconnected(attempt: Long) {
            val targets: List<MutableProjectionHintListener<T, H>>
            val seq: Long
            synchronized(lock) {
                if (closed || attempt != activeAttempt) return
                attemptHasLifecycleTransition = true
                everConfirmed = true
                state = HubSubscriptionState.Confirmed
                seq = ++lifecycleSeq
                targets = listeners.toList()
            }
            deliverLifecycleRecheck(targets, ProjectionHintRecheckReason.NotificationReconnected, seq)
        }

        fun onDisconnected(attempt: Long) {
            val targets: List<MutableProjectionHintListener<T, H>>
            val seq: Long
            synchronized(lock) {
                if (closed || attempt != activeAttempt) return
                attemptHasLifecycleTransition = true
                if (state == HubSubscriptionState.Disconnected) return
                state = HubSubscriptionState.Disconnected
                seq = ++lifecycleSeq
                targets = listeners.toList()
            }
            deliverLifecycleRecheck(targets, ProjectionHintRecheckReason.NotificationDisconnected, seq)
        }

        fun subscribe(subscriptionJob: Job?): Flow<H> = flow {
            val listener = MutableProjectionHintListener(makeKeys, makeRecheck)
            var initialReason: ProjectionHintRecheckReason? = null
            var initialSeq = 0L
            var shouldStart = false
            synchronized(lock) {
                if (closed) return@flow
                listeners.add(listener)
                initialSeq = lifecycleSeq
                when {
                    subscriptionJob == null -> initialReason = ProjectionHintRecheckReason.SubscriptionConfirmed
                    state == HubSubscriptionState.Confirmed -> initialReason = ProjectionHintRecheckReason.SubscriptionConfirmed
                    state == HubSubscriptionState.Disconnected -> initialReason = ProjectionHintRecheckReason.NotificationDisconnected
                    else -> shouldStart = true
                }
            }
            try {
                initialReason?.let { reason ->
                    listener.offerLifecycleRecheck(reason, initialSeq)
                }
                if (shouldStart) {
                    subscriptionJob?.start()
                }
                for (ignored in listener.wake) {
                    val item = listener.drain()
                    if (item != null) emit(item)
                }
            } finally {
                synchronized(lock) { listeners.remove(listener) }
                listener.close()
            }
        }

        fun close() {
            val targets = synchronized(lock) {
                closed = true
                listeners.toList().also { listeners.clear() }
            }
            for (listener in targets) listener.close()
        }

        private fun snapshotListenersIfActive(): List<MutableProjectionHintListener<T, H>> = synchronized(lock) {
            if (closed || listeners.isEmpty()) emptyList() else listeners.toList()
        }

        private fun deliverOverflow(targets: List<MutableProjectionHintListener<T, H>>) {
            for (listener in targets) listener.offerOverflow()
        }

        private fun deliverLifecycleRecheck(
            targets: List<MutableProjectionHintListener<T, H>>,
            reason: ProjectionHintRecheckReason,
            lifecycleSeq: Long,
        ) {
            for (listener in targets) listener.offerLifecycleRecheck(reason, lifecycleSeq)
        }
    }

    private val personalProjectionHub = ProjectionHintHub(
        decodeKeyOrNull = ProjectionCommitHintKeys::decodePersonalOwnerOrNull,
        makeKeys = PersonalProjectionHint::Owners,
        makeRecheck = PersonalProjectionHint::RecheckAll,
    )
    private val resourceProjectionHub = ProjectionHintHub(
        decodeKeyOrNull = ProjectionCommitHintKeys::decodeResourceTenantOrNull,
        makeKeys = ResourceProjectionHint::Tenants,
        makeRecheck = ResourceProjectionHint::RecheckAll,
    )

    private val events = redis?.let { client ->
        scope.launch(start = CoroutineStart.LAZY) {
            subscribe(client, "events") { payload ->
                incoming.offer { addKey(payload?.takeIf(eventKey::matches)) }
            }
        }
    }
    private val personalProjectionSub = redis?.let { client ->
        scope.launch(start = CoroutineStart.LAZY) {
            subscribeProjectionTopic(client, PersonalProjectionTopic, personalProjectionHub)
        }
    }
    private val resourceProjectionSub = redis?.let { client ->
        scope.launch(start = CoroutineStart.LAZY) {
            subscribeProjectionTopic(client, ResourceProjectionTopic, resourceProjectionHub)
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
        subscribesApi = runsApi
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
                if (!batch.personalProjections.isEmpty) {
                    ensureActive()
                    val payload = encodeProjectionHintPayload(
                        batch = batch.personalProjections,
                        isValidKey = { ProjectionCommitHintKeys.decodePersonalOwnerOrNull(it) != null },
                    )
                    commands.publish(prefix + PersonalProjectionTopic, payload).awaitRedisCancellable()
                }
                if (!batch.resourceProjections.isEmpty) {
                    ensureActive()
                    val payload = encodeProjectionHintPayload(
                        batch = batch.resourceProjections,
                        isValidKey = { ProjectionCommitHintKeys.decodeResourceTenantOrNull(it) != null },
                    )
                    commands.publish(prefix + ResourceProjectionTopic, payload).awaitRedisCancellable()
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
                        closed.complete(Unit)
                    },
                ) {
                    dirty(null) // confirmed subscription covers the gap before admission
                    closed.await()
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
            if (client.isClosed) return
            delay(Random.nextLong(backoff / 2, backoff + 1))
            backoff = minOf(30_000L, backoff * 2)
        }
    }

    private suspend fun subscribeProjectionTopic(
        client: SharedRedisClient,
        topic: String,
        hub: ProjectionHintHub<*, *>,
    ) {
        var backoff = 2_000L
        while (currentCoroutineContext().isActive && !client.isClosed) {
            val closed = CompletableDeferred<Unit>()
            val attempt = hub.beginSubscriptionAttempt()
            try {
                client.bus.withSubscription(
                    channelName = prefix + topic,
                    onEvent = { event ->
                        when (event) {
                            is RedisPubSubEvent.Message -> hub.offerWirePayload(attempt, event.payload)
                            RedisPubSubEvent.Reconnected -> hub.onReconnected(attempt)
                        }
                    },
                    onClose = {
                        hub.onDisconnected(attempt)
                        closed.complete(Unit)
                    },
                    onDisconnected = {
                        hub.onDisconnected(attempt)
                    },
                ) {
                    backoff = 2_000L
                    hub.onConfirmed(attempt)
                    closed.await()
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            } finally {
                hub.onDisconnected(attempt)
            }
            if (client.isClosed) return
            delay(Random.nextLong(backoff / 2, backoff + 1))
            backoff = minOf(30_000L, backoff * 2)
        }
    }

    private fun dispatch(batch: CommitHints) {
        for (topic in batch.fixed) pulses[topic]?.tryEmit(Unit)
        if (!batch.personalProjections.isEmpty) personalProjectionHub.offerLocalBatch(batch.personalProjections)
        if (!batch.resourceProjections.isEmpty) resourceProjectionHub.offerLocalBatch(batch.resourceProjections)
        if (!batch.refreshAll && batch.routingKeys.isEmpty()) return
        val targets = synchronized(waiters) {
            if (batch.refreshAll) waiters.toList()
            else batch.routingKeys.flatMapTo(mutableSetOf()) { buckets[it].orEmpty() }
        }
        targets.forEach { it.trySend(Unit) }
    }

    /**
     * Subscribes to bounded, non-sensitive personal-owner durable commit hints (`H_agent`, §2.6, U11)
     * for API-role schedulers without `conflate` or `DROP_OLDEST` on owner keys.
     *
     * Fails closed when this [CloudCommitHints] instance does not run API subscriptions (role isolation).
     * Emits [PersonalProjectionHint.RecheckAll] on initial confirmation, disconnect, reconnect, or overflow.
     */
    public fun subscribePersonalProjectionHints(): Flow<PersonalProjectionHint> {
        check(subscribesApi) {
            "Personal projection commit hints require runsApi=true on CloudCommitHints."
        }
        return personalProjectionHub.subscribe(personalProjectionSub)
    }

    /**
     * Subscribes to bounded, non-sensitive tenant-resource durable commit hints (`h_resource`, §2.6, U11)
     * for API-role resource readers without `conflate` or `DROP_OLDEST` on tenant keys.
     *
     * Fails closed when this [CloudCommitHints] instance does not run API subscriptions (role isolation).
     * Emits [ResourceProjectionHint.RecheckAll] on initial confirmation, disconnect, reconnect, or overflow.
     */
    public fun subscribeResourceProjectionHints(): Flow<ResourceProjectionHint> {
        check(subscribesApi) {
            "Resource projection commit hints require runsApi=true on CloudCommitHints."
        }
        return resourceProjectionHub.subscribe(resourceProjectionSub)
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
        personalProjectionHub.close()
        resourceProjectionHub.close()
        lifetime.cancelAndJoin()
    }
}

private fun encodeProjectionHintPayload(
    batch: BoundedKeyHints,
    isValidKey: (String) -> Boolean,
): String = if (batch.overflow || batch.keys.size > MaxBoundedHintKeys || batch.keys.isEmpty() || batch.keys.any { !isValidKey(it) }) {
    AllEvents
} else {
    batch.keys.joinToString("\n")
}

private fun mergeRecheckReason(
    existing: ProjectionHintRecheckReason?,
    incoming: ProjectionHintRecheckReason,
): ProjectionHintRecheckReason = when {
    existing == null -> incoming
    incoming == ProjectionHintRecheckReason.NotificationDisconnected ||
        incoming == ProjectionHintRecheckReason.NotificationReconnected -> incoming
    existing == ProjectionHintRecheckReason.NotificationDisconnected ||
        existing == ProjectionHintRecheckReason.NotificationReconnected -> existing
    existing == ProjectionHintRecheckReason.SubscriptionConfirmed -> existing
    else -> incoming
}
