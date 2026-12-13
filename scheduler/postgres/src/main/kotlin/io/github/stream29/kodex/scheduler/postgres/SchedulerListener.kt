package io.github.stream29.kodex.scheduler.postgres

import com.zaxxer.hikari.HikariDataSource
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.postgresql.PGConnection
import java.security.MessageDigest
import java.sql.SQLException
import java.util.HexFormat
import javax.sql.DataSource
import kotlin.time.Duration

private val logger = KotlinLogging.logger {}
private const val SocketWaitMillis = 1_000

internal fun schedulerChannel(topic: String, schema: String): String {
    val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(schema.encodeToByteArray()))
    return "kodex_jobs_${topic}_${hash.take(24)}"
}

internal class SchedulerListener(
    private val source: DataSource,
    schema: String,
    private val rescan: Duration,
    private val onStatus: (SchedulerListenerStatus) -> Unit,
) {
    private val channels = listOf(schedulerWakeupChannel(schema), schedulerDeadLetterChannel(schema))
    private val mutableStatus = MutableStateFlow(SchedulerListenerStatus.Stopped)
    val status: StateFlow<SchedulerListenerStatus> = mutableStatus.asStateFlow()

    suspend fun run(wake: () -> Unit) {
        try {
            if (hikariPoolSize()?.let { it <= 2 } == true) {
                status(SchedulerListenerStatus.Polling)
                logger.warn { "PostgreSQL scheduler uses periodic scans to preserve the small Hikari pool." }
                awaitCancellation()
            }
            withContext(Dispatchers.IO) {
                status(SchedulerListenerStatus.Connecting)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    try {
                        onConnection(wake)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        status(SchedulerListenerStatus.Reconnecting)
                        logger.warn { "PostgreSQL scheduler LISTEN unavailable; periodic scans continue." }
                        delay(rescan)
                    }
                }
            }
        } finally {
            status(SchedulerListenerStatus.Stopped)
        }
    }

    private fun hikariPoolSize(): Int? = (source as? HikariDataSource)?.maximumPoolSize ?: try {
        if (source.isWrapperFor(HikariDataSource::class.java)) source.unwrap(HikariDataSource::class.java).maximumPoolSize
        else null
    } catch (_: SQLException) {
        null
    }

    private suspend fun onConnection(wake: () -> Unit) {
        source.connection.use { connection ->
            connection.autoCommit = true
            val pg = connection.unwrap(PGConnection::class.java)
            val registered = mutableListOf<String>()
            try {
                connection.createStatement().use { statement ->
                    for (channel in channels) {
                        statement.execute("LISTEN $channel")
                        registered += channel
                    }
                }
                status(SchedulerListenerStatus.Listening)
                wake()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (pg.getNotifications(SocketWaitMillis).orEmpty().any { it.name in channels }) wake()
                }
            } finally {
                try {
                    if (registered.isNotEmpty()) {
                        connection.createStatement().use { statement ->
                            for (channel in registered) statement.execute("UNLISTEN $channel")
                        }
                    }
                } catch (_: SQLException) {
                    // The session may already be gone. Closing returns or discards the borrowed connection.
                }
            }
        }
    }

    private fun status(value: SchedulerListenerStatus) {
        if (mutableStatus.value != value) {
            mutableStatus.value = value
            onStatus(value)
        }
    }
}
