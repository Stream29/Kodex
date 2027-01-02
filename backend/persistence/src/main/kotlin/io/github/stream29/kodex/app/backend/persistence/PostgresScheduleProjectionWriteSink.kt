package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleProjectionSinks
import io.github.stream29.kodex.agentschedule.postgres.ScheduleProjectionWriteSink
import io.github.stream29.kodex.agentsession.postgres.PostgresProjectionWriteSink
import io.github.stream29.kodex.agentsession.postgres.currentProjectionChangesOrNull
import io.github.stream29.kodex.agentsession.postgres.withProjectionChanges
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentTransactions
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionChange
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Production adapter bridging `:agent-schedule-postgres` [ScheduleProjectionWriteSink] batches
 * into U05 `:agent-session-postgres` [withProjectionChanges] on the exact same [JdbcTransaction]
 * and JDBC [Connection] (§2.3, §2.5, U08).
 *
 * Kept private so `:agent-schedule-postgres` (an `implementation` dependency of
 * `:backend-persistence`) does not leak into the public ABI of `:backend-persistence`.
 */
private object ScheduleProjectionJournalSink : ScheduleProjectionWriteSink {
    override fun recordAndFlushInTransaction(
        tx: JdbcTransaction,
        connection: Connection,
        changes: List<ProjectionChange>,
    ) {
        if (changes.isEmpty()) return
        val txConnection = tx.connection.connection as? Connection
        check(txConnection === connection) {
            "PostgresScheduleProjectionWriteSink requires the exact JDBC Connection backing the active JdbcTransaction."
        }
        check(!connection.isClosed) {
            "Cannot dispatch schedule projection changes on a closed PostgreSQL Connection."
        }
        check(!connection.isReadOnly) {
            "Cannot dispatch schedule projection changes on a read-only PostgreSQL Connection."
        }
        check(!connection.autoCommit) {
            "Schedule projection changes must be dispatched inside an active PostgreSQL transaction (autoCommit=false)."
        }
        val txCollector = tx.currentProjectionChangesOrNull()
        val connCollector = connection.currentProjectionChangesOrNull()
        if (txCollector != null && connCollector != null) {
            check(txCollector === connCollector) {
                "Conflicting ProjectionTransactionChanges collectors bound to JdbcTransaction and Connection."
            }
        }
        val activeCollector = txCollector ?: connCollector
        if (activeCollector != null) {
            activeCollector.assertBeforeLaneFlush("ScheduleProjectionWriteSink.recordAndFlushInTransaction")
            for (change in changes) {
                activeCollector.record(change)
            }
        } else {
            tx.withProjectionChanges { collector ->
                for (change in changes) {
                    collector.record(change)
                }
            }
        }
    }
}

/**
 * Database-scoped binder connecting `:agent-schedule-postgres` schedule write transactions to the
 * U05 transactional projection journal without introducing a reverse or Redis dependency into
 * `:agent-schedule-postgres`.
 */
public object PostgresScheduleProjectionWriteSink {
    /** Binds the singleton U05 schedule projection sink to [database]; rejects duplicate bindings. */
    public fun bindTo(database: PostgresDatabase): AutoCloseable =
        PostgresScheduleProjectionSinks.bind(database, ScheduleProjectionJournalSink)

    /** Returns `true` iff [database] is currently bound to this production schedule projection sink. */
    public fun isBoundTo(database: PostgresDatabase): Boolean =
        PostgresScheduleProjectionSinks.sinkOrNull(database) === ScheduleProjectionJournalSink
}

/**
 * Atomically binds both [PostgresProjectionWriteSink] and [PostgresScheduleProjectionWriteSink]
 * for the lifetime of [database]. Rolls back the first binding if the second fails, and releases
 * both in reverse order at most once on [AutoCloseable.close].
 */
public fun bindCloudProjectionWriteSinks(database: PostgresDatabase): AutoCloseable {
    val agentHandle = PostgresProjectionWriteSink.bindTo(database)
    val scheduleHandle = try {
        PostgresScheduleProjectionWriteSink.bindTo(database)
    } catch (failure: Throwable) {
        runCatching { agentHandle.close() }.onFailure { failure.addSuppressed(it) }
        throw failure
    }
    val closed = AtomicBoolean(false)
    return AutoCloseable {
        if (closed.compareAndSet(false, true)) {
            var firstFailure: Throwable? = null
            runCatching { scheduleHandle.close() }.onFailure { firstFailure = it }
            runCatching { agentHandle.close() }.onFailure { failure ->
                if (firstFailure == null) firstFailure = failure else firstFailure.addSuppressed(failure)
            }
            firstFailure?.let { throw it }
        }
    }
}

/**
 * Returns `true` iff both [PostgresProjectionWriteSink] and [PostgresScheduleProjectionWriteSink]
 * are actively bound on [database].
 */
public fun areCloudProjectionWriteSinksBound(database: PostgresDatabase): Boolean =
    PostgresAgentTransactions.projectionWriteSinkOrNull(database) === PostgresProjectionWriteSink &&
        PostgresScheduleProjectionWriteSink.isBoundTo(database)
