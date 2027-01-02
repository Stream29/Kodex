package io.github.stream29.kodex.scheduler.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.scheduler.contract.DeadLetterRecord
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.Firing
import io.github.stream29.kodex.scheduler.contract.JobDefinition
import io.github.stream29.kodex.scheduler.contract.JobKind
import io.github.stream29.kodex.scheduler.contract.PermanentJobFailure
import io.github.stream29.kodex.scheduler.contract.RetryPolicy
import io.github.stream29.kodex.scheduler.contract.SchedulerEngine
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.StorageHandoffObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration

private val logger = KotlinLogging.logger {}
private const val ExpiredBatchSize = 64

internal class PostgresEngine(
    private val transactions: PgTransactionRunner,
    private val options: EngineOptions,
    private val diagnostics: (SchedulerDiagnostic) -> Unit,
    private val externalWakeups: Flow<Unit>?,
    private val handlers: HandlerRegistry,
    private val onStorageHandoff: () -> Unit = {},
) : SchedulerEngine {
    private val running = AtomicBoolean()
    private val draining = AtomicBoolean()
    private val externalStatus = MutableStateFlow(SchedulerListenerStatus.Stopped)
    val listenerStatus: StateFlow<SchedulerListenerStatus>
        get() = externalStatus.asStateFlow()

    private fun handleStorageHandoff() {
        draining.set(true)
        runCatching { onStorageHandoff() }
    }

    override suspend fun run() {
        check(running.compareAndSet(false, true)) { "This scheduler is already running" }
        try {
            coroutineScope {
                Channel<Unit>(Channel.CONFLATED).useWakeups { wakeups ->
                    val inFlight = AtomicInteger()
                    val listening = launch {
                        runExternalWakeups(externalWakeups) { wakeups.trySend(Unit) }
                    }
                    try {
                        var expiredFirst = true
                        while (isActive && !draining.get()) {
                            val available = options.capacity - inFlight.get()
                            val wait = try {
                                val dead = expireExhaustedBatch()
                                dead.forEach { report(SchedulerDiagnostic.DeadLettered(it)) }
                                val claims = if (available == 0) {
                                    emptyList()
                                } else {
                                    transactions.write { JobStore(this).scoped { claim(available, expiredFirst, options.lease) } }.also {
                                        expiredFirst = !expiredFirst
                                    }
                                }
                                for (claim in claims) {
                                    inFlight.incrementAndGet()
                                    launch {
                                        try {
                                            execute(claim)
                                        } finally {
                                            inFlight.decrementAndGet()
                                            wakeups.trySend(Unit)
                                        }
                                    }
                                }
                                when {
                                    dead.size == ExpiredBatchSize -> Duration.ZERO
                                    options.capacity == inFlight.get() -> options.rescan
                                    else -> transactions.read { JobStore(this).scoped { nextWakeIn() } }
                                        ?.takeIf { it > Duration.ZERO }?.coerceAtMost(options.rescan) ?: options.rescan
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: StorageHandoff) {
                                handleStorageHandoff()
                                break
                            } catch (_: Exception) {
                                logger.warn { "Could not scan or claim PostgreSQL scheduler jobs; will rescan." }
                                options.rescan
                            }
                            if (wait > Duration.ZERO) withTimeoutOrNull(wait) { wakeups.receive() }
                        }
                    } finally {
                        withContext(NonCancellable) { listening.cancelAndJoin() }
                    }
                }
            }
        } finally {
            running.set(false)
        }
    }

    private fun requiresDomainSettlement(kind: JobKind): Boolean =
        kind == JobKind.ScheduleFire || handlers.domainSettler(kind) != null

    private suspend fun execute(claim: Claim) {
        val handler = handlers[claim.id.kind]
        val settler = if (requiresDomainSettlement(claim.id.kind)) {
            handlers.domainSettler(claim.id.kind) ?: run {
                logger.error { missingDomainSettlerException(claim.id.kind, "execute").message }
                return
            }
        } else {
            null
        }
        try {
            try {
                if (handler == null) throw JobExecutionFailure("UNBOUND_JOB_KIND", permanent = true)
                val effect = prepareWithHeartbeat(claim, handler)
                val context = currentCoroutineContext()
                val effectHandoff = AtomicBoolean(false)
                val succeedHandoff = StorageHandoffObserver()
                val fencedEffect = PgEffect { now ->
                    try {
                        with(effect) { commit(now) }
                    } catch (failure: Throwable) {
                        if (transactions.isStorageHandoff(failure)) {
                            effectHandoff.set(true)
                        }
                        throw failure
                    }
                }
                withContext(succeedHandoff) {
                    try {
                        if (settler != null) {
                            settleDomainTransaction(
                                settler = settler,
                                request = JobSettlementRequest.Succeed(claim.id, claim.due),
                                allowDefer = false,
                                afterSettler = context::ensureActive,
                            ) {
                                JobStore(this).scoped { settleSucceedLocked(claim, fencedEffect, context::ensureActive) }
                            }
                        } else {
                            transactions.write { JobStore(this).scoped { succeedDirect(claim, fencedEffect, context::ensureActive) } }
                        }
                    } catch (failure: JobExecutionFailure) {
                        if (effectHandoff.get() || succeedHandoff.observed) throw StorageHandoff()
                        throw failure
                    }
                }
            } catch (_: LeaseLost) {
                return
            } catch (_: HeartbeatLost) {
                return
            } catch (_: StorageHandoff) {
                handleStorageHandoff()
                return
            } catch (failure: JobExecutionFailure) {
                val record = if (settler != null) {
                    failDomainManaged(claim, handler?.retry, failure, settler)
                } else {
                    transactions.write { JobStore(this).scoped { failDirect(claim, handler?.retry, failure) } }
                }
                if (record != null) report(SchedulerDiagnostic.DeadLettered(record))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: StorageHandoff) {
            handleStorageHandoff()
        } catch (_: Exception) {
            // A transaction failure can have an unknown commit outcome; the persisted lease decides recovery.
            logger.warn { "Could not finish a PostgreSQL scheduler transaction; recovery will follow the lease." }
        }
    }

    private suspend fun expireExhaustedBatch(): List<DeadLetterRecord> {
        // Phase 1: bounded read-only candidate key discovery without holding job row locks.
        val candidates = transactions.read { JobStore(this).scoped { findExpiredExhaustedCandidates(ExpiredBatchSize) } }
        if (candidates.isEmpty()) return emptyList()
        val directCandidates = ArrayList<ExpiredExhaustedCandidate>()
        val domainCandidates = ArrayList<ExpiredExhaustedCandidate>()
        for (candidate in candidates) {
            if (requiresDomainSettlement(candidate.id.kind)) {
                domainCandidates.add(candidate)
            } else {
                directCandidates.add(candidate)
            }
        }
        val deadLetters = ArrayList<DeadLetterRecord>(candidates.size)
        if (directCandidates.isNotEmpty()) {
            deadLetters.addAll(
                transactions.write { JobStore(this).scoped { expireExhaustedDirect(directCandidates) } },
            )
        }
        var missingSettlerError: IllegalStateException? = null
        for (candidate in domainCandidates) {
            val settler = handlers.domainSettler(candidate.id.kind)
            if (settler == null) {
                if (missingSettlerError == null) {
                    val failure = missingDomainSettlerException(candidate.id.kind, "expireExhausted")
                    logger.error { failure.message }
                    missingSettlerError = failure
                }
                continue
            }
            try {
                val outcome = settleDomainTransaction(
                    settler = settler,
                    request = JobSettlementRequest.ExpireExhausted(
                        id = candidate.id,
                        due = candidate.due,
                        attempt = candidate.attempt,
                        maxAttempts = candidate.maxAttempts,
                        errorCode = LeaseExpiredUnknownError,
                    ),
                    allowDefer = true,
                ) {
                    JobStore(this).scoped { settleExpiredExhaustedLocked(candidate) }
                }
                if (outcome is JobTransitionOutcome.DeadLettered) {
                    deadLetters.add(outcome.record)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                handleStorageHandoff()
                throw handoff
            } catch (_: Exception) {
                logger.warn {
                    "Could not settle expired PostgreSQL scheduler job " +
                        "kind=${candidate.id.kind.value} key=${candidate.id.key.value}; will retry on rescan."
                }
            }
        }
        if (missingSettlerError != null) {
            deadLetters.forEach { report(SchedulerDiagnostic.DeadLettered(it)) }
            throw missingSettlerError
        }
        return deadLetters
    }

    private suspend fun failDomainManaged(
        claim: Claim,
        retry: RetryPolicy?,
        failure: JobExecutionFailure,
        settler: PgJobDomainSettler,
    ): DeadLetterRecord? {
        // Phase 1: bounded read-only ownership check without acquiring scheduled_jobs row locks.
        val candidate = transactions.read { JobStore(this).scoped { peekOwnedFailCandidate(claim) } } ?: return null
        val outcome = settleDomainTransaction(
            settler = settler,
            request = JobSettlementRequest.Fail(
                id = candidate.id,
                due = candidate.due,
                attempt = candidate.attempt,
                maxAttempts = candidate.maxAttempts,
                errorCode = failure.code,
                permanent = failure.permanent,
            ),
            allowDefer = true,
        ) {
            JobStore(this).scoped { settleClaimFailureLocked(claim, retry, failure) }
        }
        return (outcome as? JobTransitionOutcome.DeadLettered)?.record
    }

    private suspend fun settleDomainTransaction(
        settler: PgJobDomainSettler,
        request: JobSettlementRequest,
        allowDefer: Boolean,
        afterSettler: () -> Unit = {},
        action: JdbcTransaction.() -> JobTransitionOutcome,
    ): JobTransitionOutcome? = transactions.write {
        val transition = ScopedJobSettlementTransition(allowDefer = allowDefer) { action() }
        val outcome = try {
            val decision = with(settler) { settle(request, transition) }
            transition.finish(decision)
        } catch (failure: Throwable) {
            transition.closeOnFailure()
            throw failure
        }
        afterSettler()
        outcome
    }

    private suspend fun prepareWithHeartbeat(claim: Claim, handler: BoundHandler): PgEffect = supervisorScope {
        val claimHandoff = StorageHandoffObserver()
        val work = async(claimHandoff) { handler.prepare(claim) }
        val heartbeatLost = AtomicBoolean()
        val heartbeat = launch(claimHandoff) {
            while (isActive) {
                delay(options.heartbeat)
                val renewed = try {
                    transactions.write { JobStore(this).scoped { renew(claim, options.lease) } }
                } catch (cancelled: CancellationException) {
                    if (claimHandoff.observed) handleStorageHandoff()
                    throw cancelled
                } catch (_: StorageHandoff) {
                    claimHandoff.markObserved()
                    handleStorageHandoff()
                    work.cancel(HeartbeatLost())
                    return@launch
                } catch (_: Exception) {
                    logger.warn { "Could not renew a PostgreSQL scheduler lease; abandoning local preparation." }
                    false
                }
                if (!renewed) {
                    heartbeatLost.set(true)
                    work.cancel(HeartbeatLost())
                    return@launch
                }
            }
        }
        val prepared = try {
            Result.success(work.await())
        } catch (failure: Exception) {
            Result.failure(failure)
        } finally {
            withContext(NonCancellable) { heartbeat.cancelAndJoin() }
        }
        if (claimHandoff.observed || prepared.exceptionOrNull() is StorageHandoff) {
            handleStorageHandoff()
            currentCoroutineContext().ensureActive()
            throw StorageHandoff()
        }
        currentCoroutineContext().ensureActive()
        if (heartbeatLost.get()) throw HeartbeatLost()
        prepared.getOrElse { failure ->
            if (failure is StorageHandoff) throw failure
            if (failure is CancellationException) throw failure.asJobFailure("PREPARE_FAILED")
            throw failure
        }
    }

    private suspend fun runExternalWakeups(source: Flow<Unit>?, wake: () -> Unit) {
        try {
            if (source != null) {
                updateExternalStatus(SchedulerListenerStatus.External)
                wake()
                try {
                    source.collect { wake() }
                } catch (_: StorageHandoff) {
                    handleStorageHandoff()
                    return
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    logger.warn { "External scheduler wakeups interrupted; periodic scans continue." }
                }
            }
            updateExternalStatus(SchedulerListenerStatus.Polling)
            awaitCancellation()
        } finally {
            updateExternalStatus(SchedulerListenerStatus.Stopped)
        }
    }

    private fun updateExternalStatus(value: SchedulerListenerStatus) {
        if (externalStatus.value != value) {
            externalStatus.value = value
            report(SchedulerDiagnostic.ListenerStatusChanged(value))
        }
    }

    private fun report(event: SchedulerDiagnostic) {
        try {
            diagnostics(event)
        } catch (_: Throwable) {
            logger.warn { "A PostgreSQL scheduler diagnostic callback failed." }
        }
    }
}

private inline fun <T> Channel<Unit>.useWakeups(block: (Channel<Unit>) -> T): T =
    try {
        block(this)
    } finally {
        cancel()
    }

internal class HandlerRegistry : PgHandlers {
    private val handlers = mutableMapOf<JobKind, BoundHandler>()
    private val settlers = mutableMapOf<JobKind, PgJobDomainSettler>()

    override fun <P : Any> bind(def: JobDefinition<P>, prepare: suspend (Firing<P>) -> PgEffect) {
        check(def.kind !in handlers) { "Duplicate scheduler job kind" }
        handlers[def.kind] = BoundHandler(def.retry) { claim ->
            val payload = try {
                def.codec.decode(claim.payload)
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                throw JobExecutionFailure("INVALID_PAYLOAD", permanent = true)
            } catch (_: Exception) {
                throw JobExecutionFailure("INVALID_PAYLOAD", permanent = true)
            }
            try {
                prepare(Firing(claim.id, claim.due, payload))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Exception) {
                throw failure.asJobFailure("PREPARE_FAILED")
            }
        }
    }

    override fun bindDomainSettler(kind: JobKind, settler: PgJobDomainSettler) {
        check(kind !in settlers) { "Duplicate scheduler domain settler for job kind '${kind.value}'" }
        settlers[kind] = settler
    }

    fun validate() {
        if (JobKind.ScheduleFire in handlers && JobKind.ScheduleFire !in settlers) {
            throw missingDomainSettlerException(JobKind.ScheduleFire, "postgresScheduler")
        }
    }

    operator fun get(kind: JobKind): BoundHandler? = handlers[kind]

    fun domainSettler(kind: JobKind): PgJobDomainSettler? = settlers[kind]
}

internal class ScopedJobSettlementDecision(
    val transition: ScopedJobSettlementTransition,
    val outcome: JobTransitionOutcome?,
) : JobSettlementDecision

internal class ScopedJobSettlementTransition(
    private val allowDefer: Boolean,
    private val action: () -> JobTransitionOutcome,
) : JobSettlementTransition {
    private val ownerThread: Thread = Thread.currentThread()
    private var open: Boolean = true
    private var executed: Boolean = false
    private var deferred: Boolean = false
    private var executedOutcome: JobTransitionOutcome? = null
    private var thrown: Throwable? = null
    private var completedDecision: ScopedJobSettlementDecision? = null

    private fun checkScope() {
        check(Thread.currentThread() === ownerThread && open) {
            "JobSettlementTransition is local to its JDBC transaction block."
        }
    }

    override fun execute(): JobTransitionOutcome {
        checkScope()
        check(!executed) { "JobSettlementTransition.execute() may only be invoked once per transaction." }
        check(!deferred) { "JobSettlementTransition.execute() cannot be called after defer()." }
        executed = true
        return try {
            action().also { executedOutcome = it }
        } catch (failure: Throwable) {
            thrown = failure
            throw failure
        }
    }

    override fun complete(outcome: JobTransitionOutcome): JobSettlementDecision {
        checkScope()
        check(executed) { "JobSettlementTransition.complete() requires execute() to succeed first." }
        check(thrown == null) { "JobSettlementTransition.complete() cannot be called after execute() failed." }
        check(executedOutcome === outcome) {
            "JobSettlementTransition.complete() must receive the exact JobTransitionOutcome returned by execute()."
        }
        val decision = ScopedJobSettlementDecision(this, outcome)
        completedDecision = decision
        return decision
    }

    override fun defer(): JobSettlementDecision {
        checkScope()
        check(allowDefer) { "JobSettlementTransition.defer() is not permitted for this settlement request." }
        check(!executed) { "JobSettlementTransition.defer() cannot be called after execute()." }
        deferred = true
        val decision = ScopedJobSettlementDecision(this, outcome = null)
        completedDecision = decision
        return decision
    }

    fun finish(decision: JobSettlementDecision): JobTransitionOutcome? {
        checkScope()
        open = false
        thrown?.let { throw it }
        val scoped = decision as? ScopedJobSettlementDecision
        check(scoped != null && scoped.transition === this && scoped === completedDecision) {
            "PgJobDomainSettler returned an unrecognized or stale JobSettlementDecision."
        }
        if (executed) {
            check(!deferred && scoped.outcome === executedOutcome) {
                "PgJobDomainSettler must complete with the exact outcome produced by execute()."
            }
            return executedOutcome
        }
        check(deferred && scoped.outcome == null) {
            "PgJobDomainSettler must call execute() + complete(outcome) or defer()."
        }
        return null
    }

    fun closeOnFailure() {
        open = false
    }
}

private fun missingDomainSettlerException(kind: JobKind, phase: String): IllegalStateException = IllegalStateException(
    "No PgJobDomainSettler is registered for job kind '${kind.value}' during $phase; " +
        "refusing to settle without canonical domain lock order and atomic projection update.",
)

internal class BoundHandler(val retry: RetryPolicy, val prepare: suspend (Claim) -> PgEffect)

internal class LeaseLost : RuntimeException()

private class HeartbeatLost : CancellationException("Scheduler lease no longer belongs to this worker")

internal class JobExecutionFailure(val code: String, val permanent: Boolean) : RuntimeException(code)

internal fun Exception.asEffectFailure(): JobExecutionFailure = asJobFailure("EFFECT_FAILED")

private fun Exception.asJobFailure(fallback: String): JobExecutionFailure {
    if (this !is PermanentJobFailure) return JobExecutionFailure(fallback, permanent = false)
    val token = code.takeIf {
        it.length in 1..64 && it[0] in 'A'..'Z' && it.all { char -> char in 'A'..'Z' || char in '0'..'9' || char == '_' }
    }
    return JobExecutionFailure(token ?: "PERMANENT_JOB_FAILURE", permanent = true)
}
