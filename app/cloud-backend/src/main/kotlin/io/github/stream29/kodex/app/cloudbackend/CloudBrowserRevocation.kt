package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.postgresql.PGConnection
import java.sql.Connection
import java.sql.SQLException
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/** Receives committed session revocations even when made by a separate backend CLI process. */
internal suspend fun listenForBrowserRevocations(database: PostgresDatabase, reverify: suspend () -> Unit) {
    // Never monopolize the only connection in a deliberately single-connection pool.
    if (database.config.appPool.maximumPoolSize == 1) return
    val channel = browserRevocationChannel(database)
    withContext(database.ioDispatcher) {
        while (isActive) {
            try {
                val lease = database.exposedDatabase.connector()
                try {
                    val connection = lease.connection as Connection
                    val pg = connection.unwrap(PGConnection::class.java)
                    connection.createStatement().use { it.execute("LISTEN $channel") }
                    try {
                        // Cover changes while the listener was reconnecting.
                        reverify()
                        while (currentCoroutineContext().isActive) {
                            if (pg.getNotifications(1000).isNotEmpty()) reverify()
                        }
                    } finally {
                        // The connection may be returned to the normal pool.
                        connection.createStatement().use { it.execute("UNLISTEN $channel") }
                    }
                } finally {
                    lease.close()
                }
            } catch (_: SQLException) {
                logger.warn { "Browser revocation listener disconnected; periodic session verification remains active." }
                delay(1.seconds)
            } catch (_: PostgresFailure) {
                logger.warn { "Could not reverify browser sessions after revocation; retrying." }
                delay(1.seconds)
            }
        }
    }
}
