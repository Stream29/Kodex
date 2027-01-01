package io.github.stream29.kodex.scheduler.postgres

import io.github.stream29.kodex.scheduler.contract.DeadLetterRecord
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.Firing
import io.github.stream29.kodex.scheduler.contract.JobAdministration
import io.github.stream29.kodex.scheduler.contract.JobDeadLetters
import io.github.stream29.kodex.scheduler.contract.JobDefinition
import io.github.stream29.kodex.scheduler.contract.JobKey
import io.github.stream29.kodex.scheduler.contract.JobScheduler
import io.github.stream29.kodex.scheduler.contract.SchedulerEngine
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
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

/**
 * Cancels `schedule.fire` jobs for [keys] in job-key (`COLLATE "C"`) order in one statement.
 * Only for callers already holding the owning tree's exclusive lock.
 */
public fun JdbcTransaction.cancelScheduleFireJobs(keys: Collection<JobKey>): Unit {
    if (keys.isEmpty()) return
    JobStore(this).scoped { this.cancelScheduleFireJobs(keys) }
}

public interface PgTransactionRunner {
    /** Runs a top-level transaction and returns only after commit. An error from [block] rolls it back. */
    public suspend fun <R> write(block: JdbcTransaction.() -> R): R

    /**
     * Identifies a primary-storage version fence (`KD426` / [StorageHandoff]) before
     * effect-boundary wrappers erase the underlying database error.
     */
    public fun isStorageHandoff(error: Throwable): Boolean = error is StorageHandoff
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
    External,
}

public sealed interface SchedulerDiagnostic {
    public data class ListenerStatusChanged(public val status: SchedulerListenerStatus) : SchedulerDiagnostic
    public data class DeadLettered(public val record: DeadLetterRecord) : SchedulerDiagnostic
}

/** Instance-local wakeup source for an engine created by [postgresScheduler]. */
public fun SchedulerEngine.schedulerDiagnostics(): StateFlow<SchedulerListenerStatus> =
    (this as? PostgresEngine)?.listenerStatus ?: error("Not a PostgreSQL scheduler")

/**
 * Starts no work until [SchedulerEngine.run] is called. Periodic scans remain active with or
 * without [externalWakeups]. Recover missed dead letters by paging [withJobDeadLetters] from
 * the beginning on each inspection, not by treating callbacks as an audit log.
 *
 * [diagnostics] receives best-effort local observations, possibly concurrently; keep it non-blocking.
 * Dead letters are authoritative in storage, not in the callback.
 */
public fun postgresScheduler(
    transactions: PgTransactionRunner,
    options: EngineOptions,
    diagnostics: (SchedulerDiagnostic) -> Unit = {},
    externalWakeups: Flow<Unit>? = null,
    onStorageHandoff: () -> Unit = {},
    configure: PgHandlers.() -> Unit,
): SchedulerEngine = PostgresEngine(
    transactions = transactions,
    options = options,
    diagnostics = diagnostics,
    externalWakeups = externalWakeups,
    handlers = HandlerRegistry().apply(configure),
    onStorageHandoff = onStorageHandoff,
)

/** Statements in dependency order, for an empty target schema selected by `search_path`. */
public val scheduledJobsDdl: List<String>
    get() = jobDdl
