package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.rpc.server.credentialFailure
import kotlinx.coroutines.CancellationException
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
                AutoCloseable { lease.close() }.use {
                    val connection = lease.connection as Connection
                    val pg = connection.unwrap(PGConnection::class.java)
                    connection.createStatement().use { it.execute("LISTEN $channel") }
                    AutoCloseable {
                        // The connection may be returned to the normal pool.
                        connection.createStatement().use { it.execute("UNLISTEN $channel") }
                    }.use {
                        // Cover changes while the listener was reconnecting.
                        reverify()
                        while (currentCoroutineContext().isActive) {
                            if (pg.getNotifications(1000).isNotEmpty()) reverify()
                        }
                    }
                }
            } catch (failure: SQLException) {
                logger.warn(credentialFailure("Listening for browser session revocations", failure)) {
                    "Browser revocation listener disconnected; periodic session verification remains active."
                }
                delay(1.seconds)
            } catch (failure: PostgresFailure) {
                logger.warn(credentialFailure("Reverifying browser sessions (${failure.kind})", failure)) {
                    "Could not reverify browser sessions after revocation; retrying."
                }
                delay(1.seconds)
            } catch (cancelled: CancellationException) {
                // UNLISTEN / lease close may have failed during cancellation.
                cancelled.suppressed.forEach {
                    logger.warn(credentialFailure("Closing browser revocation listener", it)) { "Listener cleanup failed." }
                }
                throw cancelled
            } catch (failure: Exception) {
                throw credentialFailure("Listening for browser revocations", failure)
            }
        }
    }
}
