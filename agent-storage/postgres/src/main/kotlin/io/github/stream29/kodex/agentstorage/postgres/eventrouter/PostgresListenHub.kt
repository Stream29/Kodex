package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.scheduler.postgres.schedulerDeadLetterChannel
import io.github.stream29.kodex.scheduler.postgres.schedulerWakeupChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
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

/**
 * Single-connection schema-scoped PostgreSQL `LISTEN` multiplexer shared by all per-instance
 * listeners: L0 scheduler (`ready` + `dead`), dynamic events, wakeup outbox, schedules, and catalog.
 *
 * - Borrows at most one JDBC connection when `maximumPoolSize >= 3`.
 * - Falls back to bounded periodic polling (0 borrowed connections) when `maximumPoolSize <= 2` or
 *   when the LISTEN connection is disconnected.
 * - Immediately emits a full-resync wake pulse to every topic after subscribing / reconnecting so
 *   consumers always re-read authoritative PostgreSQL state.
 * - Runs `UNLISTEN` and returns the connection cleanly on cancellation; call [closeAndJoin] before
 *   closing [database].
 */
public class PostgresListenHub(
    private val database: PostgresDatabase,
    scope: CoroutineScope,
    private val reconnectDelay: Duration = 1.seconds,
    private val pollFallbackInterval: Duration = 500.milliseconds,
) : AutoCloseable {
    init {
        require(reconnectDelay.isFinite() && reconnectDelay.isPositive())
        require(pollFallbackInterval.isFinite() && pollFallbackInterval.isPositive())
    }

    private val schema = database.config.schema
    private val schedulerReady = schedulerWakeupChannel(schema)
    private val schedulerDead = schedulerDeadLetterChannel(schema)
    private val outboxReady = outboxReadyChannel(schema)
    private val dynamicEvents = dynamicEventsChannel(schema)
    private val schedulesChanged = schedulesChangedChannel(schema)
    private val sessionCatalog = sessionCatalogChannel(schema)
    private val allChannels = allSharedListenChannels(schema)

    private val _status = MutableStateFlow(PostgresListenStatus.Stopped)
    public val status: StateFlow<PostgresListenStatus> = _status.asStateFlow()

    private val _schedulerWakeups = conflatedSignal()
    private val _schedulerDeadLetters = conflatedSignal()
    private val _outboxWakeups = conflatedSignal()
    private val _dynamicEventWakeups = conflatedSignal()
    private val _scheduleWakeups = conflatedSignal()
    private val _catalogWakeups = conflatedSignal()

    public val schedulerWakeups: Flow<Unit> = _schedulerWakeups.asSharedFlow()
    public val schedulerDeadLetters: Flow<Unit> = _schedulerDeadLetters.asSharedFlow()
    public val outboxWakeups: Flow<Unit> = _outboxWakeups.asSharedFlow()
    public val dynamicEventWakeups: Flow<Unit> = _dynamicEventWakeups.asSharedFlow()
    public val scheduleWakeups: Flow<Unit> = _scheduleWakeups.asSharedFlow()
    public val catalogWakeups: Flow<Unit> = _catalogWakeups.asSharedFlow()

    private val job: Job = scope.launch(database.ioDispatcher) {
        try {
            if (database.config.appPool.maximumPoolSize < ListenMinPoolSize) {
                _status.value = PostgresListenStatus.Polling
                ListenHubLogger.info {
                    "Shared PostgreSQL LISTEN hub using periodic polling (pool size ${database.config.appPool.maximumPoolSize} < $ListenMinPoolSize)."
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
                        dispatch(note.name)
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

    private fun dispatch(channelName: String) {
        when (channelName) {
            schedulerReady -> _schedulerWakeups.tryEmit(Unit)
            schedulerDead -> {
                _schedulerWakeups.tryEmit(Unit)
                _schedulerDeadLetters.tryEmit(Unit)
            }
            outboxReady -> _outboxWakeups.tryEmit(Unit)
            dynamicEvents -> _dynamicEventWakeups.tryEmit(Unit)
            schedulesChanged -> _scheduleWakeups.tryEmit(Unit)
            sessionCatalog -> _catalogWakeups.tryEmit(Unit)
        }
    }

    private fun pulseAll() {
        _schedulerWakeups.tryEmit(Unit)
        _schedulerDeadLetters.tryEmit(Unit)
        _outboxWakeups.tryEmit(Unit)
        _dynamicEventWakeups.tryEmit(Unit)
        _scheduleWakeups.tryEmit(Unit)
        _catalogWakeups.tryEmit(Unit)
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
