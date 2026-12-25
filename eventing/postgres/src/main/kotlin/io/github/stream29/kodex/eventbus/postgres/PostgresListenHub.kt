package io.github.stream29.kodex.eventbus.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.scheduler.postgres.schedulerDeadLetterChannel
import io.github.stream29.kodex.scheduler.postgres.schedulerWakeupChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.postgresql.PGConnection
import java.sql.SQLException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val ListenHubLogger = KotlinLogging.logger {}
private const val ListenMinPoolSize = 3
private const val ListenSocketWaitMillis = 1_000

public enum class PostgresListenStatus {
    Stopped,
    Polling,
    Connecting,
    Listening,
    Reconnecting,
}

/** Share one LISTEN connection across topics; small pools poll instead. Pulse all readers after
 * reconnect so they refresh durable state. Call [closeAndJoin] before closing [database]. */
public class PostgresListenHub(
    private val database: EventDatabase,
    scope: CoroutineScope,
    private val reconnectDelay: Duration = 1.seconds,
    private val pollFallbackInterval: Duration = 500.milliseconds,
) : AutoCloseable {
    init {
        require(reconnectDelay.isFinite() && reconnectDelay.isPositive())
        require(pollFallbackInterval.isFinite() && pollFallbackInterval.isPositive())
    }

    private val schema = database.schema
    private val schedulerReady = schedulerWakeupChannel(schema)
    private val schedulerDead = schedulerDeadLetterChannel(schema)
    private val outboxReady = outboxReadyChannel(schema)
    private val dynamicEvents = pendingEventsChannel(schema)
    private val schedulesChanged = schedulesChangedChannel(schema)
    private val sessionCatalog = sessionCatalogChannel(schema)
    private val acpConfigs = acpClientConfigsChannel(schema)
    private val allChannels = allSharedListenChannels(schema)

    private val dynamicWaitersLock = Any()
    private val allDynamicWaiters = LinkedHashSet<Channel<Unit>>()
    private val dynamicWaitersByEventId = HashMap<String, MutableSet<Channel<Unit>>>()

    private val _status = MutableStateFlow(PostgresListenStatus.Stopped)
    public val status: StateFlow<PostgresListenStatus> = _status.asStateFlow()

    private val _schedulerWakeups = conflatedSignal()
    private val _schedulerDeadLetters = conflatedSignal()
    private val _outboxWakeups = conflatedSignal()
    private val _scheduleWakeups = conflatedSignal()
    private val _catalogWakeups = conflatedSignal()
    private val _acpConfigWakeups = conflatedSignal()

    public val schedulerWakeups: Flow<Unit> = _schedulerWakeups.asSharedFlow()
    public val schedulerDeadLetters: Flow<Unit> = _schedulerDeadLetters.asSharedFlow()
    public val outboxWakeups: Flow<Unit> = _outboxWakeups.asSharedFlow()
    public val dynamicEventWakeups: Flow<Unit> = flow {
        withDynamicKeys(setOf(pendingEventKey(currentUser().tenantId))) { wake ->
            for (pulse in wake) emit(pulse)
        }
    }
    public val scheduleWakeups: Flow<Unit> = _scheduleWakeups.asSharedFlow()
    public val catalogWakeups: Flow<Unit> = _catalogWakeups.asSharedFlow()
    public val acpConfigWakeups: Flow<Unit> = _acpConfigWakeups.asSharedFlow()

    /**
     * Synchronously registers a conflated wakeup channel for canonical [eventIds] before running
     * [block], and unregisters all entries (pruning empty buckets) on normal exit, failure, or cancellation.
     */
    public suspend fun <T> withDynamicEventWakeups(
        eventIds: Collection<String>,
        block: suspend (ReceiveChannel<Unit>) -> T,
    ): T {
        require(eventIds.isNotEmpty()) { "eventIds must not be empty." }
        val tenant = currentUser().tenantId
        val keys = LinkedHashSet<String>(eventIds.size)
        for (eventId in eventIds) {
            require(eventId.isNotBlank()) { "eventId must not be blank." }
            keys += pendingEventKey(tenant, eventId)
        }
        return withDynamicKeys(keys, block)
    }

    private suspend fun <T> withDynamicKeys(keys: Set<String>, block: suspend (ReceiveChannel<Unit>) -> T): T {
        val wake = Channel<Unit>(Channel.CONFLATED)
        synchronized(dynamicWaitersLock) {
            allDynamicWaiters.add(wake)
            for (id in keys) {
                dynamicWaitersByEventId.getOrPut(id) { HashSet() }.add(wake)
            }
        }
        return try {
            block(wake)
        } finally {
            synchronized(dynamicWaitersLock) {
                allDynamicWaiters.remove(wake)
                for (id in keys) {
                    val bucket = dynamicWaitersByEventId[id]
                    if (bucket != null && bucket.remove(wake) && bucket.isEmpty()) {
                        dynamicWaitersByEventId.remove(id)
                    }
                }
            }
            wake.close()
        }
    }

    private val job: Job = scope.launch(database.ioDispatcher) {
        try {
            if (database.poolSize < ListenMinPoolSize) {
                _status.value = PostgresListenStatus.Polling
                ListenHubLogger.info {
                    "Shared PostgreSQL LISTEN hub using periodic polling (pool size ${database.poolSize} < $ListenMinPoolSize)."
                }
                while (true) {
                    currentCoroutineContext().ensureActive()
                    pulseAll()
                    delay(pollFallbackInterval)
                }
            }
            _status.value = PostgresListenStatus.Connecting
            while (true) {
                currentCoroutineContext().ensureActive()
                try {
                    listenOnSingleConnection()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    _status.value = PostgresListenStatus.Reconnecting
                    ListenHubLogger.warn(error) { "Shared PostgreSQL LISTEN hub disconnected; reconnecting with fallback pulses." }
                    pulseAll()
                    delay(reconnectDelay)
                }
            }
        } finally {
            _status.value = PostgresListenStatus.Stopped
        }
    }

    private suspend fun listenOnSingleConnection() {
        database.jdbcDataSource.connection.use { connection ->
            connection.autoCommit = true
            val pg = connection.unwrap(PGConnection::class.java)
            val subscribed = mutableListOf<String>()
            try {
                connection.createStatement().use { stmt ->
                    for (channel in allChannels) {
                        stmt.execute("LISTEN $channel")
                        subscribed += channel
                    }
                }
                _status.value = PostgresListenStatus.Listening
                // Full resync pulse immediately after subscribing so nothing committed before LISTEN is missed.
                pulseAll()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val notifications = pg.getNotifications(ListenSocketWaitMillis)
                    if (notifications.isNullOrEmpty()) continue
                    for (note in notifications) {
                        dispatch(note.name, note.parameter)
                    }
                }
            } finally {
                if (subscribed.isNotEmpty()) {
                    try {
                        connection.createStatement().use { stmt ->
                            for (channel in subscribed) {
                                stmt.execute("UNLISTEN $channel")
                            }
                        }
                    } catch (_: SQLException) {
                        // Connection may already be broken; closing returns or discards it.
                    }
                }
            }
        }
    }

    private fun dispatch(channelName: String, payload: String?) {
        when (channelName) {
            schedulerReady -> _schedulerWakeups.tryEmit(Unit)
            schedulerDead -> {
                _schedulerWakeups.tryEmit(Unit)
                _schedulerDeadLetters.tryEmit(Unit)
            }
            outboxReady -> _outboxWakeups.tryEmit(Unit)
            dynamicEvents -> notifyDynamicEvent(payload)
            schedulesChanged -> _scheduleWakeups.tryEmit(Unit)
            sessionCatalog -> _catalogWakeups.tryEmit(Unit)
            acpConfigs -> _acpConfigWakeups.tryEmit(Unit)
        }
    }

    private fun notifyDynamicEvent(payload: String?) {
        if (payload == null || ':' !in payload) return
        for (key in listOf(payload, payload.substringBefore(':'))) {
            val waiters = synchronized(dynamicWaitersLock) {
                dynamicWaitersByEventId[key]?.toTypedArray()
            } ?: continue
            for (waiter in waiters) waiter.trySend(Unit)
        }
    }

    private fun pulseAll() {
        _schedulerWakeups.tryEmit(Unit)
        _schedulerDeadLetters.tryEmit(Unit)
        _outboxWakeups.tryEmit(Unit)
        _scheduleWakeups.tryEmit(Unit)
        _catalogWakeups.tryEmit(Unit)
        _acpConfigWakeups.tryEmit(Unit)
        val waiters = synchronized(dynamicWaitersLock) {
            if (allDynamicWaiters.isEmpty()) null else allDynamicWaiters.toTypedArray()
        } ?: return
        for (waiter in waiters) {
            waiter.trySend(Unit)
        }
    }

    public suspend fun closeAndJoin() {
        withContext(NonCancellable) {
            job.cancelAndJoin()
        }
    }

    override fun close() {
        job.cancel()
    }
}

private fun conflatedSignal(): MutableSharedFlow<Unit> =
    MutableSharedFlow(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
