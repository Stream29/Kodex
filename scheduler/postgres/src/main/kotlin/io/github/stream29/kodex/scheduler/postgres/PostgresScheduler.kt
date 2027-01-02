package io.github.stream29.kodex.scheduler.postgres

import io.github.stream29.kodex.scheduler.contract.DeadLetterRecord
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.FireId
import io.github.stream29.kodex.scheduler.contract.Firing
import io.github.stream29.kodex.scheduler.contract.JobAdministration
import io.github.stream29.kodex.scheduler.contract.JobDeadLetters
import io.github.stream29.kodex.scheduler.contract.JobDefinition
import io.github.stream29.kodex.scheduler.contract.JobKey
import io.github.stream29.kodex.scheduler.contract.JobKind
import io.github.stream29.kodex.scheduler.contract.JobScheduler
import io.github.stream29.kodex.scheduler.contract.JobSnapshot
import io.github.stream29.kodex.scheduler.contract.SchedulerEngine
import io.github.stream29.kodex.scheduler.contract.Version
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import kotlin.time.Instant

/** Uses the current transaction's search path. The receiver must not escape [block]. */
public fun <R> JdbcTransaction.withJobs(block: JobScheduler.() -> R): R =
    JobStore(this).scoped { block() }

/**
 * Uses the current transaction's search path. The receiver must not escape [block].
 *
 * Callers mutating `schedule.fire` jobs through [JobAdministration] must already hold canonical
 * upstream business locks (`users/Tree -> agents -> schedules`) and settle `schedules.version`
 * and `projection_lane` on the same transaction before commit.
 */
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
     * Runs a bounded read-only lookup transaction (used for Phase-1 candidate key discovery
     * before domain locking and for wake-deadline reads). Defaults to [write] for source
     * compatibility; runners may override with a dedicated read-only transaction.
     */
    public suspend fun <R> read(block: JdbcTransaction.() -> R): R = write(block)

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

/**
 * Describes a scheduler-driven lifecycle transition on a single `scheduled_jobs` row that
 * requires same-connection domain locking (`users/Tree -> agents -> schedules -> scheduled_jobs -> projection_lane`)
 * and atomic projection settlement (§2.5).
 */
public sealed interface JobSettlementRequest {
    public val id: FireId
    public val due: Instant

    /**
     * Same-transaction execution and post-job settlement for a claimed firing whose [PgEffect]
     * is ready to commit. [JobSettlementTransition.execute] runs the bound [PgEffect] (acquiring
     * upstream domain locks), then locks and deletes/advances `scheduled_jobs` (Level 6) and
     * returns [JobTransitionOutcome.Completed] or [JobTransitionOutcome.Rescheduled] before the
     * domain flushes `projection_lane` (Level 7).
     */
    public data class Succeed(
        public override val id: FireId,
        public override val due: Instant,
    ) : JobSettlementRequest

    /**
     * Phase-2 settlement for a claimed firing that failed during decode, prepare, effect, or
     * next-trigger evaluation. Phase 1 verified lease ownership read-only without row locks;
     * the domain must acquire canonical upstream locks before calling [JobSettlementTransition.execute],
     * which locks `scheduled_jobs` (Level 6), rechecks ownership and deadline under lock, and
     * returns [JobTransitionOutcome.Retried], [JobTransitionOutcome.DeadLettered], or
     * [JobTransitionOutcome.Skipped].
     */
    public data class Fail(
        public override val id: FireId,
        public override val due: Instant,
        public val attempt: Int,
        public val maxAttempts: Int,
        public val errorCode: String,
        public val permanent: Boolean,
    ) : JobSettlementRequest

    /**
     * Phase-2 settlement for a bounded read-only candidate discovered by `expireExhausted`
     * (`status = 'claimed'`, `lease_until <= now`, `attempt = max_attempts`). The domain must
     * acquire canonical upstream locks before calling [JobSettlementTransition.execute], which
     * locks `scheduled_jobs` (Level 6), rechecks candidate identity, lease owner, expiry, and
     * attempt exhaustion under lock, and returns [JobTransitionOutcome.DeadLettered] or
     * [JobTransitionOutcome.Skipped].
     */
    public data class ExpireExhausted(
        public override val id: FireId,
        public override val due: Instant,
        public val attempt: Int,
        public val maxAttempts: Int,
        public val errorCode: String,
    ) : JobSettlementRequest
}

/**
 * Authoritative result returned by [JobSettlementTransition.execute] after locking `scheduled_jobs`
 * (Level 6) and rechecking candidate/claim/deadline preconditions under lock.
 *
 * All mutating variants carry [before], the locked pre-mutation [JobSnapshot], so the domain
 * callback can evaluate exact public changes without an extra query or lock-order inversion.
 */
public sealed interface JobTransitionOutcome {
    /** Locked state recheck did not match (row absent, lease lost/renewed, or identity/attempt drifted). */
    public data object Skipped : JobTransitionOutcome

    /** One-shot firing succeeded and the `scheduled_jobs` row was deleted in this transaction. */
    public data class Completed(
        public val before: JobSnapshot,
    ) : JobTransitionOutcome

    /** Periodic firing succeeded and `scheduled_jobs` advanced to [nextVersion] and [nextScheduledAt]. */
    public data class Rescheduled(
        public val before: JobSnapshot,
        public val nextVersion: Version,
        public val nextScheduledAt: Instant,
    ) : JobTransitionOutcome

    /** Claimed firing failed transiently and returned to `scheduled` at [readyAt] with [scheduledAt] unchanged. */
    public data class Retried(
        public val before: JobSnapshot,
        public val id: FireId,
        public val scheduledAt: Instant,
        public val readyAt: Instant,
        public val attempt: Int,
        public val lastError: String,
    ) : JobTransitionOutcome

    /** Firing transitioned to `dead_letter` with [record]. */
    public data class DeadLettered(
        public val before: JobSnapshot,
        public val record: DeadLetterRecord,
    ) : JobTransitionOutcome
}

/**
 * Opaque completion proof returned from [PgJobDomainSettler.settle], obtainable only from the
 * transaction-scoped [JobSettlementTransition] provided to that invocation.
 */
public sealed interface JobSettlementDecision

/**
 * Single-use, transaction-scoped capability bound to the scheduler's active [JdbcTransaction] and
 * JDBC `Connection`. Do not retain, share across threads, or invoke after the transaction returns.
 */
public interface JobSettlementTransition {
    /**
     * Executes the Level 6 `scheduled_jobs` lock, locked state recheck, and conditional mutation
     * on the active transaction. Must be called at most once, strictly after upstream domain locks
     * (`users/Tree -> agents -> schedules`) and strictly before flushing `projection_lane`.
     */
    public fun execute(): JobTransitionOutcome

    /** Finalizes settlement after [execute] returned [outcome] and domain/projection updates finished. */
    public fun complete(outcome: JobTransitionOutcome): JobSettlementDecision

    /**
     * Defers settlement without touching `scheduled_jobs` when trusted domain preconditions
     * cannot enter canonical locking (for example, principal draining during `Fail` or
     * `ExpireExhausted`). Not permitted for [JobSettlementRequest.Succeed] or after [execute].
     */
    public fun defer(): JobSettlementDecision
}

/**
 * Same-connection domain settlement port injected by an upper layer to enforce §2.5 canonical
 * lock order (`users/Tree -> agents -> schedules -> scheduled_jobs -> projection_lane`) and atomic
 * projection settlement without reverse dependencies in `scheduler-postgres`.
 *
 * Runs inside the scheduler's top-level [JdbcTransaction] (same JDBC `Connection`); do not open
 * a separate transaction or control commit/rollback directly.
 */
public fun interface PgJobDomainSettler {
    public fun JdbcTransaction.settle(
        request: JobSettlementRequest,
        transition: JobSettlementTransition,
    ): JobSettlementDecision
}

public interface PgHandlers {
    public fun <P : Any> bind(def: JobDefinition<P>, prepare: suspend (Firing<P>) -> PgEffect)

    /**
     * Registers the same-connection [PgJobDomainSettler] for [kind].
     * Mandatory for [JobKind.ScheduleFire]; duplicate registrations for the same [kind] are rejected.
     */
    public fun bindDomainSettler(kind: JobKind, settler: PgJobDomainSettler)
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
    handlers = HandlerRegistry().apply(configure).also(HandlerRegistry::validate),
    onStorageHandoff = onStorageHandoff,
)

/** Statements in dependency order, for an empty target schema selected by `search_path`. */
public val scheduledJobsDdl: List<String>
    get() = jobDdl
