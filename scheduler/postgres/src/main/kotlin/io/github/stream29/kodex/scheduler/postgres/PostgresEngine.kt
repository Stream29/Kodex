package io.github.stream29.kodex.scheduler.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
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
    private val stateLock = Any()
    private val running = AtomicBoolean()
    @Volatile private var draining = false
    @Volatile private var activeWakeups: Channel<Unit>? = null
    private val externalStatus = MutableStateFlow(SchedulerListenerStatus.Stopped)
    val listenerStatus: StateFlow<SchedulerListenerStatus>
        get() = externalStatus.asStateFlow()
    internal val isRunning: Boolean
        get() = running.get() && !draining

    internal fun beginDrain() {
        val wakeups = synchronized(stateLock) {
            draining = true
            activeWakeups
        }
        wakeups?.trySend(Unit)
    }

    private fun handleStorageHandoff() {
        beginDrain()
        runCatching { onStorageHandoff() }
    }

    override suspend fun run() {
        synchronized(stateLock) {
            if (draining) return
            check(running.compareAndSet(false, true)) { "This scheduler is already running" }
        }
        try {
            coroutineScope {
                Channel<Unit>(Channel.CONFLATED).useWakeups { wakeups ->
                    val alreadyDraining = synchronized(stateLock) {
                        if (draining) {
                            true
                        } else {
                            activeWakeups = wakeups
                            false
                        }
                    }
                    if (alreadyDraining) return@useWakeups
                    val inFlight = AtomicInteger()
                    val listening = launch {
                        runExternalWakeups(externalWakeups) { wakeups.trySend(Unit) }
                    }
                    try {
                        var expiredFirst = true
                        while (isActive && !draining) {
                            val available = options.capacity - inFlight.get()
                            val wait = try {
                                if (draining) break
                                val dead = transactions.write { JobStore(this).expireExhausted(ExpiredBatchSize) }
                                dead.forEach { report(SchedulerDiagnostic.DeadLettered(it)) }
                                if (draining) break
                                val claims = if (available == 0) {
                                    emptyList()
                                } else {
                                    transactions.write { JobStore(this).claim(available, expiredFirst, options.lease) }.also {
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
                                if (draining) break
                                when {
                                    dead.size == ExpiredBatchSize -> Duration.ZERO
                                    options.capacity == inFlight.get() -> options.rescan
                                    else -> transactions.write { JobStore(this).nextWakeIn() }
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
                            if (draining) break
                            if (wait > Duration.ZERO) withTimeoutOrNull(wait) { wakeups.receive() }
                        }
                    } finally {
                        synchronized(stateLock) {
                            if (activeWakeups === wakeups) activeWakeups = null
                        }
                        withContext(NonCancellable) { listening.cancelAndJoin() }
                    }
                }
            }
        } finally {
            running.set(false)
        }
    }

    private suspend fun execute(claim: Claim) {
        val handler = handlers[claim.id.kind]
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
                    transactions.write {
                        try {
                            JobStore(this).succeed(claim, fencedEffect, context::ensureActive)
                        } catch (failure: JobExecutionFailure) {
                            if (effectHandoff.get() || succeedHandoff.observed) throw StorageHandoff()
                            throw failure
                        }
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
                val record = transactions.write { JobStore(this).fail(claim, handler?.retry, failure) }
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

    private suspend fun prepareWithHeartbeat(claim: Claim, handler: BoundHandler): PgEffect = supervisorScope {
        val claimHandoff = StorageHandoffObserver()
        val work = async(claimHandoff) { handler.prepare(claim) }
        val heartbeatLost = AtomicBoolean()
        val heartbeat = launch(claimHandoff) {
            while (isActive) {
                delay(options.heartbeat)
                val renewed = try {
                    transactions.write { JobStore(this).renew(claim, options.lease) }
                } catch (cancelled: CancellationException) {
                    if (claimHandoff.observed) handleStorageHandoff()
                    throw cancelled
                } catch (_: StorageHandoff) {
                    // Record fence cause BEFORE stopping local preparation so post-join never enters fail().
                    claimHandoff.markObserved()
                    handleStorageHandoff()
                    work.cancel(HeartbeatLost())
                    return@launch
                } catch (_: Exception) {
                    if (claimHandoff.observed) {
                        handleStorageHandoff()
                        work.cancel(HeartbeatLost())
                        return@launch
                    }
                    logger.warn { "Could not renew a PostgreSQL scheduler lease; abandoning local preparation." }
                    false
                }
                if (!renewed) {
                    if (claimHandoff.observed) {
                        handleStorageHandoff()
                        work.cancel(HeartbeatLost())
                        return@launch
                    }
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
            withContext(NonCancellable) {
                heartbeat.cancelAndJoin()
                if (!work.isCompleted) work.cancelAndJoin()
            }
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

/**
 * Signals a PostgreSQL [SchedulerEngine] to stop new scans and claims via a non-cancellation
 * wakeup so already-claimed in-flight jobs finish heartbeats, effects, and final lease checks.
 */
public fun SchedulerEngine.beginDrain() {
    (this as? PostgresEngine)?.beginDrain() ?: error("Not a PostgreSQL scheduler")
}

/** Returns whether this PostgreSQL [SchedulerEngine] has entered its active loop and is not draining. */
public fun SchedulerEngine.isRunning(): Boolean =
    (this as? PostgresEngine)?.isRunning == true

private inline fun <T> Channel<Unit>.useWakeups(block: (Channel<Unit>) -> T): T =
    try {
        block(this)
    } finally {
        cancel()
    }

internal class HandlerRegistry : PgHandlers {
    private val handlers = mutableMapOf<JobKind, BoundHandler>()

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

    operator fun get(kind: JobKind): BoundHandler? = handlers[kind]
}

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
