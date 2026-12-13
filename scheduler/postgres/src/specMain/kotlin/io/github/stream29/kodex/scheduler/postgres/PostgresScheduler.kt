package io.github.stream29.kodex.scheduler.postgres

import io.github.stream29.kodex.scheduler.contract.DeadLetterRecord
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.Firing
import io.github.stream29.kodex.scheduler.contract.JobAdministration
import io.github.stream29.kodex.scheduler.contract.JobDeadLetters
import io.github.stream29.kodex.scheduler.contract.JobDefinition
import io.github.stream29.kodex.scheduler.contract.JobScheduler
import io.github.stream29.kodex.scheduler.contract.SchedulerEngine
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import javax.sql.DataSource
import kotlin.time.Instant

/** Uses the current transaction's search path. The receiver must not escape [block]. */
public fun <R> JdbcTransaction.withJobs(block: JobScheduler.() -> R): R =
    JobStore(this).scoped { block() }

/** Uses the current transaction's search path. The receiver must not escape [block]. */
public fun <R> JdbcTransaction.withJobAdministration(block: JobAdministration.() -> R): R =
    JobStore(this).scoped { block() }

/** Reads retained dead letters in `(kind, job_key)` order, without decoding job payloads or plans. */
public fun <R> JdbcTransaction.withJobDeadLetters(block: JobDeadLetters.() -> R): R =
    JobStore(this).scoped { block() }

public interface PgTransactionRunner {
    /** Runs a top-level transaction and returns only after commit. An error from [block] rolls it back. */
    public suspend fun <R> write(block: JdbcTransaction.() -> R): R
}

/** A rollback-safe JDBC effect. Do not publish external effects or manipulate the transaction lifecycle. */
public fun interface PgEffect {
    public fun JdbcTransaction.commit(now: Instant)
}

public interface PgHandlers {
    public fun <P : Any> bind(def: JobDefinition<P>, prepare: suspend (Firing<P>) -> PgEffect)
}

public enum class SchedulerListenerStatus {
    Stopped,
    Polling,
    Connecting,
    Listening,
    Reconnecting,
}

public sealed interface SchedulerDiagnostic {
    public data class ListenerStatusChanged(public val status: SchedulerListenerStatus) : SchedulerDiagnostic
    public data class DeadLettered(public val record: DeadLetterRecord) : SchedulerDiagnostic
}

/** Instance-local LISTEN state for an engine created by [postgresScheduler]. */
public fun SchedulerEngine.schedulerDiagnostics(): StateFlow<SchedulerListenerStatus> =
    (this as? PostgresEngine)?.listenerStatus ?: error("Not a PostgreSQL scheduler")

/** Empty, schema-scoped wake hints. Consumers must re-read authoritative database state. */
public fun schedulerWakeupChannel(schema: String): String = schedulerChannel("ready", schema)

/** Empty, schema-scoped dead-letter hints. Recover missed hints with [withJobDeadLetters]. */
public fun schedulerDeadLetterChannel(schema: String): String = schedulerChannel("dead", schema)

/**
 * Starts no work until [SchedulerEngine.run] is called. [transactions] must target [schema].
 * The engine borrows at most one connection from [connections] and never closes the source.
 * Known small Hikari pools use polling; other sources must leave a connection available for writes.
 *
 * [diagnostics] receives best-effort local observations, possibly concurrently; keep it non-blocking.
 * Dead letters are authoritative in storage, not in the callback.
 */
public fun postgresScheduler(
    transactions: PgTransactionRunner,
    connections: DataSource,
    schema: String,
    options: EngineOptions,
    diagnostics: (SchedulerDiagnostic) -> Unit = {},
    configure: PgHandlers.() -> Unit,
): SchedulerEngine = PostgresEngine(transactions, connections, schema, options, diagnostics, HandlerRegistry().apply(configure))

/** Statements in dependency order, for an empty target schema selected by `search_path`. */
public val scheduledJobsDdl: List<String>
    get() = jobDdl
