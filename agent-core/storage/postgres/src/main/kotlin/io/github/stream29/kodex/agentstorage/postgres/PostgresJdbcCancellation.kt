package io.github.stream29.kodex.agentstorage.postgres

import com.zaxxer.hikari.HikariDataSource
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import org.postgresql.PGConnection
import org.postgresql.core.BaseConnection
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Savepoint
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val JdbcCancelLogger = KotlinLogging.logger {}

private const val SlowPoolWaitThresholdMs: Long = 200L
private const val SlowHoldThresholdMs: Long = 500L

/**
 * Ephemeral, anonymous diagnostic correlation context propagated across admission, catalog,
 * and PostgreSQL JDBC operations. Carries no user, tenant, SQL, or credential data.
 */
public class PostgresDiagnosticContext(
    public val requestToken: String,
) : AbstractCoroutineContextElement(Key) {
    public companion object Key : CoroutineContext.Key<PostgresDiagnosticContext> {
        public val processGeneration: String = UUID.randomUUID().toString().substring(0, 8)
        private val processOrigin: TimeMark = TimeSource.Monotonic.markNow()
        private val requestSequence: AtomicLong = AtomicLong(0L)

        public fun create(): PostgresDiagnosticContext =
            PostgresDiagnosticContext("r-${requestSequence.incrementAndGet()}")

        public fun monotonicOffsetUs(): Long = processOrigin.elapsedNow().inWholeMicroseconds
    }
}

private object JdbcConnectionTokens {
    private val sequence = AtomicLong(0L)
    private val tokens = WeakHashMap<Connection, String>()

    fun tokenFor(connection: Connection): String = synchronized(tokens) {
        tokens.getOrPut(connection) { "conn-${sequence.incrementAndGet()}" }
    }
}

private val LeaseBorrowSequence = AtomicLong(0L)

private val CancelThreadFactory: ThreadFactory =
    Thread.ofVirtual().name("kodex-pg-cancel-", 0).factory()

internal fun rethrowMappedJdbcFailure(
    error: Throwable,
    secrets: List<String>,
    onStorageHandoff: () -> Unit = {},
): Nothing {
    when {
        error is CancellationException -> throw error
        error is StorageHandoff -> {
            onStorageHandoff()
            throw error
        }
        error is PostgresFailure -> throw error
        isPrimaryStorageHandoff(error) -> {
            onStorageHandoff()
            throw StorageHandoff()
        }
        error is SQLException -> throw mapPostgresException(error, secrets)
        findSqlException(error) != null || hasConnectionCause(error) ->
            throw mapPostgresException(error, secrets)
        else -> throw error
    }
}

internal fun attachOrLogCleanupFailure(primary: Throwable, stage: String, error: Throwable) {
    if (primary is CancellationException || primary is StorageHandoff || error === primary) {
        logCleanupFailure(stage, error)
    } else {
        primary.addSuppressed(error)
    }
}

private fun logCleanupFailure(stage: String, error: Throwable) {
    val sqlState = findSqlException(error)?.sqlState
    val type = error::class.simpleName ?: error.javaClass.name
    if (sqlState != null) {
        JdbcCancelLogger.warn { "PostgreSQL cancel cleanup failed: stage=$stage type=$type sqlState=$sqlState" }
    } else {
        JdbcCancelLogger.warn { "PostgreSQL cancel cleanup failed: stage=$stage type=$type" }
    }
}

private fun abortPhysicalConnection(phys: Connection) {
    try {
        phys.abort(Runnable::run)
    } catch (securityFailure: SecurityException) {
        // pgJDBC 42.7.5 PgConnection.abort(Executor) calls SQLPermission.checkGuard(),
        // which unconditionally throws SecurityException on JDK 24+/25 (JEP 486).
        // Fall back to the identical BaseConnection.getQueryExecutor().abort() path.
        val base = phys as? BaseConnection
            ?: runCatching { phys.unwrap(BaseConnection::class.java) }.getOrNull()
        if (base != null) {
            base.queryExecutor.abort()
        } else {
            throw securityFailure
        }
    }
}

private fun isJdbcFailure(error: Throwable): Boolean =
    error is SQLException ||
        error is PostgresFailure ||
        findSqlException(error) != null ||
        hasConnectionCause(error)

private fun awaitUninterruptibly(latch: CountDownLatch) {
    var interrupted = false
    try {
        while (true) {
            try {
                latch.await()
                return
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

@OptIn(InternalCoroutinesApi::class)
private fun cancellationFor(job: Job?): CancellationException =
    if (job != null && !job.isActive) {
        job.getCancellationException()
    } else {
        CancellationException("PostgreSQL operation was cancelled.")
    }

/**
 * Per-operation cancellation lease shared by Exposed `suspendTransaction` and direct primary-pool
 * borrows. Only `getConnection` may interrupt the borrowing thread; once handed off, cancellation
 * claims at most one virtual-thread `cancelQuery()` + physical `abort(Runnable::run)` pair and
 * retires/evicts the original Hikari proxy after draining.
 */
internal class JdbcCancelLease(
    private val dataSource: HikariDataSource,
    private val job: Job?,
    private val requestToken: String = "none",
    private val txKind: String = "tx",
    private val onStorageHandoff: () -> Unit = {},
    private val tagHandle: LogicalStatementTagHandle = LogicalStatementTagHandle(),
) {
    private enum class Phase {
        IDLE,
        BORROWING,
        INTERRUPTING_BORROW,
        INTERRUPTED_BORROW,
        HANDING_OFF,
        CANCEL_PENDING_HANDOFF,
        ACTIVE,
        CANCEL_CLAIMED,
        SEALED,
    }

    private val lock = ReentrantLock()
    private val stateChanged = lock.newCondition()

    internal val borrowSeq: Long = LeaseBorrowSequence.incrementAndGet()

    @Volatile
    private var connectionToken: String = "none"

    @Volatile
    private var pgPid: Int = -1

    @Volatile
    private var borrowAttempted: Boolean = false

    @Volatile
    private var poolWaitMs: Long = -1L

    @Volatile
    private var poolActive: Int = -1

    @Volatile
    private var poolPending: Int = -1

    @Volatile
    private var handoffMark: TimeMark? = null

    @Volatile
    private var holdMs: Long = -1L

    @Volatile
    private var lastStage: String = "idle"

    @Volatile
    private var cancelTriggerStage: String = "none"

    @Volatile
    private var cancelClaimedOffsetUs: Long = -1L

    @Volatile
    private var cancelQueryMs: Long = -1L

    @Volatile
    private var cancelQueryOutcome: String = "skipped"

    @Volatile
    private var abortMs: Long = -1L

    @Volatile
    private var abortOutcome: String = "skipped"

    @Volatile
    private var drainWaitMs: Long = -1L

    @Volatile
    private var proxyAlreadyClosed: Boolean? = null

    @Volatile
    private var evictOutcome: String = "none"

    @Volatile
    private var cleanupFailureCount: Int = 0

    private val summaryEmitted = AtomicBoolean(false)

    private var phase: Phase = Phase.IDLE
    private var borrowThread: Thread? = null
    private var cancelHandle: DisposableHandle? = null
    private var heldProxy: Connection? = null
    private var pgConnection: PGConnection? = null
    private var physicalConnection: Connection? = null
    private var activeWrapper: LeaseConnection? = null

    private var borrowCancelled: Boolean = false
    private var claimed: Boolean = false
    private var blockExited: Boolean = false
    private var cancelDone: CountDownLatch? = null
    private var workerStartFailure: Throwable? = null
    private var workerCancelFailure: Throwable? = null
    private var workerAbortFailure: Throwable? = null
    private var needsHolderAbort: Boolean = false
    private var finalized: Boolean = false
    private var evictAttempted: Boolean = false
    private val cleanupFailures = mutableListOf<Pair<String, Throwable>>()

    @Volatile
    var isRetired: Boolean = false
        private set

    @OptIn(InternalCoroutinesApi::class)
    fun acquireConnection(): Connection {
        job?.takeIf { !it.isActive }?.let { throw it.getCancellationException() }

        lock.withLock {
            if (phase != Phase.IDLE) {
                if (claimed || borrowCancelled || job?.isActive == false) {
                    throw cancellationFor(job)
                }
                throw SQLException("JDBC cancel lease cannot borrow again in phase $phase.")
            }
            phase = Phase.BORROWING
            borrowThread = Thread.currentThread()
        }

        val registeredHandle: DisposableHandle?
        try {
            registeredHandle = job?.invokeOnCompletion(
                onCancelling = true,
                invokeImmediately = true,
                handler = ::onCancel,
            )
        } catch (error: Throwable) {
            val interrupted = lock.withLock {
                awaitInterruptCompletionLocked()
                val wasInterrupted = phase == Phase.INTERRUPTED_BORROW
                borrowThread = null
                phase = Phase.SEALED
                if (wasInterrupted) borrowCancelled = true
                wasInterrupted
            }
            if (interrupted) Thread.interrupted()
            throw error
        }

        val cancelledBeforeBorrow = lock.withLock {
            awaitInterruptCompletionLocked()
            if (phase == Phase.INTERRUPTED_BORROW) {
                borrowThread = null
                phase = Phase.SEALED
                borrowCancelled = true
                true
            } else {
                cancelHandle = registeredHandle
                false
            }
        }
        if (cancelledBeforeBorrow) {
            Thread.interrupted()
            registeredHandle?.dispose()
            throw cancellationFor(job)
        }

        borrowAttempted = true
        lastStage = "borrowing"
        val borrowStart = TimeSource.Monotonic.markNow()
        val proxy: Connection
        try {
            proxy = dataSource.connection
        } catch (error: Throwable) {
            poolWaitMs = borrowStart.elapsedNow().inWholeMilliseconds
            capturePoolStats()
            val handleToDispose: DisposableHandle?
            val wasInterruptedByUs: Boolean
            lock.withLock {
                awaitInterruptCompletionLocked()
                wasInterruptedByUs = phase == Phase.INTERRUPTED_BORROW
                borrowThread = null
                phase = Phase.SEALED
                if (wasInterruptedByUs || job?.isActive == false) {
                    borrowCancelled = true
                }
                handleToDispose = cancelHandle
                cancelHandle = null
            }
            if (wasInterruptedByUs) Thread.interrupted()
            handleToDispose?.dispose()
            if ((wasInterruptedByUs || job?.isActive == false) && (error is InterruptedException || isJdbcFailure(error))) {
                throw cancellationFor(job)
            }
            throw error
        }
        poolWaitMs = borrowStart.elapsedNow().inWholeMilliseconds
        capturePoolStats()
        lastStage = "handing_off"

        var handleToDispose: DisposableHandle? = null
        val cancelledAtBorrowExit = lock.withLock {
            awaitInterruptCompletionLocked()
            val interrupted = phase == Phase.INTERRUPTED_BORROW
            borrowThread = null
            if (interrupted) {
                phase = Phase.SEALED
                borrowCancelled = true
                handleToDispose = cancelHandle
                cancelHandle = null
                true
            } else {
                phase = Phase.HANDING_OFF
                heldProxy = proxy
                false
            }
        }
        if (cancelledAtBorrowExit) {
            Thread.interrupted()
            handleToDispose?.dispose()
            closeAbortedBorrow(proxy)
            throw cancellationFor(job)
        }

        val pg: PGConnection
        val phys: Connection
        try {
            pg = proxy.unwrap(PGConnection::class.java)
            phys = (pg as? Connection) ?: proxy.unwrap(Connection::class.java)
            pgPid = runCatching { pg.backendPID }.getOrDefault(-1)
            connectionToken = JdbcConnectionTokens.tokenFor(phys)
        } catch (unwrapError: Throwable) {
            val cancelledDuringUnwrap = lock.withLock {
                val cancelled = phase == Phase.CANCEL_PENDING_HANDOFF || job?.isActive == false
                phase = Phase.SEALED
                heldProxy = null
                if (cancelled) borrowCancelled = true
                handleToDispose = cancelHandle
                cancelHandle = null
                cancelled
            }
            handleToDispose?.dispose()
            if (cancelledDuringUnwrap) {
                closeAbortedBorrow(proxy)
                throw cancellationFor(job)
            }
            try {
                proxy.close()
            } catch (closeError: Throwable) {
                recordCleanupFailure("init-close", closeError)
            }
            throw unwrapError
        }

        val wrapper = LeaseConnection(proxy, this, tagHandle)
        val cancelledAtHandoff = lock.withLock {
            if (phase == Phase.CANCEL_PENDING_HANDOFF || job?.isActive == false) {
                phase = Phase.SEALED
                heldProxy = null
                borrowCancelled = true
                handleToDispose = cancelHandle
                cancelHandle = null
                true
            } else {
                pgConnection = pg
                physicalConnection = phys
                activeWrapper = wrapper
                phase = Phase.ACTIVE
                handoffMark = TimeSource.Monotonic.markNow()
                lastStage = "active"
                false
            }
        }
        if (cancelledAtHandoff) {
            handleToDispose?.dispose()
            closeAbortedBorrow(proxy)
            throw cancellationFor(job)
        }
        return wrapper
    }

    fun sealForCommit() {
        val wasClaimed = sealAndDrain()
        if (wasClaimed || job?.isActive == false) {
            drainCleanupFailures(primary = null)
            throw cancellationFor(job)
        }
        drainCleanupFailures(primary = null)
    }

    @OptIn(InternalCoroutinesApi::class)
    fun finishWithFailure(error: Throwable): Throwable {
        val wasClaimed = sealAndDrain()
        // Detect an already-arrived primary version fence BEFORE replacing JDBC failures with
        // CancellationException in a cancel race, so admission closes and finally blocks skip settlement.
        val handoffDetected = isPrimaryStorageHandoff(error)
        if (handoffDetected) {
            onStorageHandoff()
        }
        val outcome = when {
            error is CancellationException -> error
            (wasClaimed || borrowCancelled) && (handoffDetected || isJdbcFailure(error)) ->
                if (job != null && !job.isActive) {
                    job.getCancellationException()
                } else if (handoffDetected) {
                    StorageHandoff()
                } else {
                    error
                }
            handoffDetected -> StorageHandoff()
            else -> error
        }
        drainCleanupFailures(primary = outcome)
        return outcome
    }

    fun closeFromWrapper(wrapper: LeaseConnection) {
        if (wrapper.isLocallyClosed) return
        sealAndDrain()
        val shouldCloseProxy = lock.withLock {
            if (wrapper.isLocallyClosed) {
                false
            } else {
                wrapper.markClosed()
                !isRetired
            }
        }
        if (shouldCloseProxy) {
            wrapper.proxy.close()
        }
    }

    private fun awaitInterruptCompletionLocked() {
        while (phase == Phase.INTERRUPTING_BORROW) {
            stateChanged.awaitUninterruptibly()
        }
    }

    private fun onCancel(cause: Throwable?) {
        if (cause == null || job?.isActive != false) return
        val threadToInterrupt: Thread?
        val claimedWork: Triple<PGConnection, Connection, CountDownLatch>?
        lock.withLock {
            when (phase) {
                Phase.BORROWING -> {
                    phase = Phase.INTERRUPTING_BORROW
                    cancelTriggerStage = "borrowing"
                    cancelClaimedOffsetUs = PostgresDiagnosticContext.monotonicOffsetUs()
                    threadToInterrupt = borrowThread
                    claimedWork = null
                }
                Phase.HANDING_OFF -> {
                    phase = Phase.CANCEL_PENDING_HANDOFF
                    cancelTriggerStage = "handing_off"
                    cancelClaimedOffsetUs = PostgresDiagnosticContext.monotonicOffsetUs()
                    threadToInterrupt = null
                    claimedWork = null
                }
                Phase.ACTIVE -> {
                    val pg = pgConnection
                    val phys = physicalConnection
                    if (pg == null || phys == null) {
                        phase = Phase.SEALED
                        threadToInterrupt = null
                        claimedWork = null
                    } else {
                        val done = CountDownLatch(1)
                        phase = Phase.CANCEL_CLAIMED
                        claimed = true
                        cancelTriggerStage = "active_claimed"
                        cancelClaimedOffsetUs = PostgresDiagnosticContext.monotonicOffsetUs()
                        cancelDone = done
                        threadToInterrupt = null
                        claimedWork = Triple(pg, phys, done)
                    }
                }
                Phase.IDLE,
                Phase.INTERRUPTING_BORROW,
                Phase.INTERRUPTED_BORROW,
                Phase.CANCEL_PENDING_HANDOFF,
                Phase.CANCEL_CLAIMED,
                Phase.SEALED,
                -> {
                    threadToInterrupt = null
                    claimedWork = null
                }
            }
        }

        if (threadToInterrupt != null) {
            try {
                threadToInterrupt.interrupt()
            } finally {
                lock.withLock {
                    if (phase == Phase.INTERRUPTING_BORROW) {
                        phase = Phase.INTERRUPTED_BORROW
                        borrowCancelled = true
                        borrowThread = null
                        stateChanged.signalAll()
                    }
                }
            }
        } else if (claimedWork != null) {
            val (pg, phys, done) = claimedWork
            startCancelWorker(pg, phys, done)
        }
    }

    private fun startCancelWorker(
        pg: PGConnection,
        phys: Connection,
        done: CountDownLatch,
    ) {
        try {
            CancelThreadFactory.newThread {
                runClaimedCancel(pg, phys, done)
            }.start()
        } catch (startFailure: Throwable) {
            try {
                lock.withLock {
                    workerStartFailure = startFailure
                    needsHolderAbort = true
                }
            } finally {
                done.countDown()
            }
        }
    }

    private fun runClaimedCancel(
        pg: PGConnection,
        phys: Connection,
        done: CountDownLatch,
    ) {
        var cancelFailure: Throwable? = null
        var abortFailure: Throwable? = null
        try {
            val exited = lock.withLock { blockExited }
            if (!exited) {
                val cancelStart = TimeSource.Monotonic.markNow()
                try {
                    pg.cancelQuery()
                    cancelQueryOutcome = "ok"
                } catch (error: Throwable) {
                    cancelFailure = error
                    cancelQueryOutcome = "failed_${error::class.simpleName ?: "error"}"
                } finally {
                    cancelQueryMs = cancelStart.elapsedNow().inWholeMilliseconds
                }
            } else {
                cancelQueryOutcome = "skipped_exited"
            }
        } finally {
            val abortStart = TimeSource.Monotonic.markNow()
            try {
                abortPhysicalConnection(phys)
                abortOutcome = "ok"
            } catch (error: Throwable) {
                abortFailure = error
                abortOutcome = "failed_${error::class.simpleName ?: "error"}"
            } finally {
                abortMs = abortStart.elapsedNow().inWholeMilliseconds
            }
            try {
                lock.withLock {
                    workerCancelFailure = cancelFailure
                    workerAbortFailure = abortFailure
                }
            } finally {
                done.countDown()
            }
        }
    }

    private fun sealAndDrain(): Boolean {
        val handleToDispose: DisposableHandle?
        val done: CountDownLatch?
        val wasClaimed: Boolean
        lock.withLock {
            blockExited = true
            handleToDispose = cancelHandle
            cancelHandle = null
            wasClaimed = claimed
            done = cancelDone
            if (phase == Phase.IDLE || phase == Phase.ACTIVE) {
                phase = Phase.SEALED
            }
        }
        if (holdMs < 0L) {
            handoffMark?.let { holdMs = it.elapsedNow().inWholeMilliseconds }
        }
        lastStage = "sealed"
        handleToDispose?.dispose()
        if (done != null) {
            val drainStart = TimeSource.Monotonic.markNow()
            awaitUninterruptibly(done)
            drainWaitMs = drainStart.elapsedNow().inWholeMilliseconds
            finalizeClaimedRetirement()
        }
        return wasClaimed
    }

    private fun finalizeClaimedRetirement() {
        val startFailure: Throwable?
        val cancelFailure: Throwable?
        val abortFailure: Throwable?
        val holderAbort: Boolean
        val physToAbort: Connection?
        val proxyToEvict: Connection?
        val wrapperToRetire: LeaseConnection?
        val shouldFinalize = lock.withLock {
            if (finalized) {
                startFailure = null
                cancelFailure = null
                abortFailure = null
                holderAbort = false
                physToAbort = null
                proxyToEvict = null
                wrapperToRetire = null
                false
            } else {
                finalized = true
                startFailure = workerStartFailure
                cancelFailure = workerCancelFailure
                abortFailure = workerAbortFailure
                workerStartFailure = null
                workerCancelFailure = null
                workerAbortFailure = null
                holderAbort = needsHolderAbort
                physToAbort = physicalConnection
                proxyToEvict = heldProxy
                wrapperToRetire = activeWrapper
                phase = Phase.SEALED
                true
            }
        }
        if (!shouldFinalize) return

        startFailure?.let { recordCleanupFailure("cancel-thread-start", it) }
        cancelFailure?.let { recordCleanupFailure("cancel-query", it) }
        abortFailure?.let { recordCleanupFailure("abort", it) }

        if (holderAbort && physToAbort != null) {
            val abortStart = TimeSource.Monotonic.markNow()
            try {
                abortPhysicalConnection(physToAbort)
                abortOutcome = "holder_ok"
            } catch (error: Throwable) {
                abortOutcome = "holder_failed_${error::class.simpleName ?: "error"}"
                recordCleanupFailure("abort", error)
            } finally {
                abortMs = abortStart.elapsedNow().inWholeMilliseconds
            }
        }

        isRetired = true
        wrapperToRetire?.markRetired()
        evictProxyOnce(proxyToEvict)
    }

    private fun evictProxyOnce(proxy: Connection?) {
        if (proxy == null) return
        val shouldAttempt = lock.withLock {
            if (evictAttempted) {
                false
            } else {
                evictAttempted = true
                true
            }
        }
        if (!shouldAttempt) return
        val alreadyBroken = try {
            proxy.isClosed
        } catch (error: Throwable) {
            recordCleanupFailure("proxy-isClosed", error)
            false
        }
        proxyAlreadyClosed = alreadyBroken
        if (!alreadyBroken) {
            try {
                dataSource.evictConnection(proxy)
                evictOutcome = "evicted"
            } catch (error: Throwable) {
                evictOutcome = "failed_${error::class.simpleName ?: "error"}"
                recordCleanupFailure("evict", error)
            }
        } else {
            evictOutcome = "already_closed"
        }
    }

    private fun closeAbortedBorrow(proxy: Connection) {
        try {
            proxy.close()
        } catch (error: Throwable) {
            recordCleanupFailure("borrow-abort-close", error)
        }
    }

    private fun recordCleanupFailure(stage: String, error: Throwable) {
        lock.withLock {
            cleanupFailureCount += 1
            cleanupFailures += stage to error
        }
    }

    private fun capturePoolStats() {
        val mx = runCatching { dataSource.hikariPoolMXBean }.getOrNull() ?: return
        poolActive = runCatching { mx.activeConnections }.getOrDefault(-1)
        poolPending = runCatching { mx.threadsAwaitingConnection }.getOrDefault(-1)
    }

    internal fun emitSummaryIfNeeded(stage: String, rawError: Throwable?, mappedError: Throwable?) {
        if (!summaryEmitted.compareAndSet(false, true)) return
        if (holdMs < 0L) {
            handoffMark?.let { holdMs = it.elapsedNow().inWholeMilliseconds }
        }
        val (wasClaimed, wasBorrowCancelled, cleanupCount) = lock.withLock {
            Triple(claimed, borrowCancelled, cleanupFailureCount)
        }
        val rawSqlState = rawError?.let(::findSqlException)?.sqlState
        val mappedSqlState = (mappedError as? PostgresFailure)?.sqlState
            ?: mappedError?.let(::findSqlException)?.sqlState
        val sqlState = rawSqlState ?: mappedSqlState ?: "none"
        val isConnectionFailure = sqlState.startsWith("08") ||
            (rawError != null && hasConnectionCause(rawError)) ||
            (mappedError != null && hasConnectionCause(mappedError))
        val isSlow = poolWaitMs >= SlowPoolWaitThresholdMs || holdMs >= SlowHoldThresholdMs
        val isCancelPath = wasClaimed || wasBorrowCancelled || cancelTriggerStage != "none" ||
            rawError is CancellationException || mappedError is CancellationException
        val hasCleanupFailure = cleanupCount > 0
        if (!isSlow && !isConnectionFailure && !hasCleanupFailure && !(isCancelPath && borrowAttempted)) {
            return
        }
        val outcome = when (mappedError) {
            null -> "ok"
            is CancellationException -> "cancelled"
            is PostgresFailure -> "pg_${mappedError.kind.name.lowercase()}"
            else -> "error_${mappedError::class.simpleName ?: "unknown"}"
        }
        val jobActive = job?.isActive?.toString() ?: "none"
        val msg = "pg_jdbc_diag processGeneration=${PostgresDiagnosticContext.processGeneration} " +
            "requestToken=$requestToken txKind=$txKind borrowSeq=$borrowSeq " +
            "connectionToken=$connectionToken pgPid=$pgPid " +
            "monotonicOffsetUs=${PostgresDiagnosticContext.monotonicOffsetUs()} " +
            "stage=$stage lastStage=$lastStage claimWon=$wasClaimed " +
            "cancelTrigger=$cancelTriggerStage cancelOffsetUs=$cancelClaimedOffsetUs " +
            "jobActive=$jobActive sqlState=$sqlState poolWaitMs=$poolWaitMs holdMs=$holdMs " +
            "poolActive=$poolActive poolPending=$poolPending " +
            "cancelQueryMs=$cancelQueryMs cancelQuery=$cancelQueryOutcome " +
            "abortMs=$abortMs abort=$abortOutcome drainWaitMs=$drainWaitMs " +
            "proxyClosed=${proxyAlreadyClosed?.toString() ?: "none"} evict=$evictOutcome " +
            "cleanupFailures=$cleanupCount outcome=$outcome"
        if (outcome == "ok" && !isCancelPath && !isConnectionFailure && !hasCleanupFailure) {
            JdbcCancelLogger.info { msg }
        } else {
            JdbcCancelLogger.warn { msg }
        }
    }

    private fun drainCleanupFailures(primary: Throwable?) {
        val pending = lock.withLock {
            if (cleanupFailures.isEmpty()) {
                emptyList()
            } else {
                cleanupFailures.toList().also { cleanupFailures.clear() }
            }
        }
        for ((stage, failure) in pending) {
            if (primary != null) {
                attachOrLogCleanupFailure(primary, stage, failure)
            } else {
                logCleanupFailure(stage, failure)
            }
        }
    }
}

/**
 * Thin `Connection by proxy` wrapper so retired (evicted) leases appear closed to Exposed and
 * direct callers and never call `rollback`, `reset`, or `close` on an evicted Hikari proxy.
 */
internal class LeaseConnection(
    internal val proxy: Connection,
    private val lease: JdbcCancelLease,
    override val logicalTagHandle: LogicalStatementTagHandle = LogicalStatementTagHandle(),
) : Connection by proxy, LogicalPhaseAwareConnection {
    @Volatile
    private var retired: Boolean = false

    @Volatile
    private var closed: Boolean = false

    internal val isLocallyClosed: Boolean
        get() = closed

    internal fun markRetired() {
        retired = true
    }

    internal fun markClosed() {
        closed = true
    }

    override fun isClosed(): Boolean = retired || closed || proxy.isClosed

    override fun close() {
        logicalTagHandle.phase = PostgresLogicalPhase.PurePhysical
        lease.closeFromWrapper(this)
    }

    override fun rollback() {
        if (!retired) proxy.rollback()
    }

    override fun rollback(savepoint: Savepoint?) {
        if (!retired) proxy.rollback(savepoint)
    }

    override fun commit() {
        if (retired) throw SQLException("Connection is closed")
        proxy.commit()
    }

    override fun prepareStatement(sql: String): PreparedStatement =
        proxy.prepareStatement(tagPreparedSqlForPhase(sql, logicalTagHandle.phase))

    override fun prepareStatement(sql: String, resultSetType: Int, resultSetConcurrency: Int): PreparedStatement =
        proxy.prepareStatement(tagPreparedSqlForPhase(sql, logicalTagHandle.phase), resultSetType, resultSetConcurrency)

    override fun prepareStatement(
        sql: String,
        resultSetType: Int,
        resultSetConcurrency: Int,
        resultSetHoldability: Int,
    ): PreparedStatement = proxy.prepareStatement(
        tagPreparedSqlForPhase(sql, logicalTagHandle.phase),
        resultSetType,
        resultSetConcurrency,
        resultSetHoldability,
    )

    override fun prepareStatement(sql: String, autoGeneratedKeys: Int): PreparedStatement =
        proxy.prepareStatement(tagPreparedSqlForPhase(sql, logicalTagHandle.phase), autoGeneratedKeys)

    override fun prepareStatement(sql: String, columnIndexes: IntArray?): PreparedStatement =
        proxy.prepareStatement(tagPreparedSqlForPhase(sql, logicalTagHandle.phase), columnIndexes)

    override fun prepareStatement(sql: String, columnNames: Array<out String>?): PreparedStatement =
        proxy.prepareStatement(tagPreparedSqlForPhase(sql, logicalTagHandle.phase), columnNames)
}
