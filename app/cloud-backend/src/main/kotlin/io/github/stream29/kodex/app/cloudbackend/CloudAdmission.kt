package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentstorage.postgres.PostgresDiagnosticContext
import io.github.stream29.kodex.app.backend.persistence.AdmissionPresealController
import io.github.stream29.kodex.app.backend.persistence.AdmissionPresealedException
import io.github.stream29.kodex.app.backend.persistence.PresealInFlightKind
import io.github.stream29.kodex.auth.AuthenticatedAgentCaller
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.opentelemetry.context.Context
import io.opentelemetry.extension.kotlin.asContextElement
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

private val admissionLogger = KotlinLogging.logger {}
private const val SlowAdmissionThresholdMs: Long = 500L

/** Writes survive client disconnect; only cancellable reads follow the request lifetime. */
internal class CloudAdmission(
    private val scope: CoroutineScope,
    private val checkAdmission: () -> Unit,
    private val preseal: AdmissionPresealController? = null,
) {
    private val operations: CoroutineScope = scope.supervisorChildScope()

    fun ensureAdmission() {
        if (!scope.isActive) throw BackendStopping()
        if (preseal?.isSealed == true) throw AdmissionPresealedException(operationNotStarted = false)
        checkAdmission()
    }

    inline fun <T> read(block: () -> T): T {
        ensureAdmission()
        return block()
    }

    suspend fun <T> run(cancelWithCaller: Boolean = false, block: suspend () -> T): T =
        runWithContext(cancelWithCaller, includeUser = true, block)

    /** Host-managed execution for anonymous routes (e.g. invitation flows) without reading [currentUser]. */
    suspend fun <T> runAnonymous(cancelWithCaller: Boolean = false, block: suspend () -> T): T =
        runWithContext(cancelWithCaller, includeUser = false, block)

    private suspend fun <T> runWithContext(
        cancelWithCaller: Boolean,
        includeUser: Boolean,
        block: suspend () -> T,
    ): T {
        val callerContext = currentCoroutineContext()
        callerContext.ensureActive()
        ensureOperationAdmission()
        // Track detached host-managed writes for pre-seal join even if the HTTP caller disconnects.
        val presealLease = preseal?.let { controller ->
            controller.tryEnter(PresealInFlightKind.BackgroundDispatch)
                ?: throw AdmissionPresealedException(operationNotStarted = true)
        }
        val launchedAt = TimeSource.Monotonic.markNow()
        val dispatchWaitMs = AtomicLong(-1L)
        val operationMs = AtomicLong(-1L)
        val operationCompletedAt = AtomicReference<TimeMark?>(null)
        val operationOutcome = AtomicReference("not_started")
        val diagContext = callerContext[PostgresDiagnosticContext] ?: PostgresDiagnosticContext.create()

        val operation = try {
            val principalContext = if (includeUser) {
                val agentCaller = callerContext[AuthenticatedAgentCaller] ?: EmptyCoroutineContext
                userContextElement(currentUser()) + agentCaller
            } else {
                EmptyCoroutineContext
            }
            val otelContext = Context.current()
            val otelElement = if (otelContext !== Context.root()) otelContext.asContextElement() else EmptyCoroutineContext
            operations.async(
                principalContext + otelElement + diagContext,
                start = kotlinx.coroutines.CoroutineStart.LAZY,
            ) {
                val startedAt = TimeSource.Monotonic.markNow()
                dispatchWaitMs.set(launchedAt.elapsedNow().inWholeMilliseconds)
                try {
                    ensureOperationAdmission(allowPresealedAlreadyAdmitted = presealLease != null)
                    val value = block()
                    operationOutcome.set("ok")
                    value
                } catch (cancelled: CancellationException) {
                    operationOutcome.set("cancelled")
                    throw cancelled
                } catch (failure: Throwable) {
                    operationOutcome.set(failure::class.simpleName ?: "error")
                    throw failure
                } finally {
                    operationMs.set(startedAt.elapsedNow().inWholeMilliseconds)
                    operationCompletedAt.set(TimeSource.Monotonic.markNow())
                }
            }
        } catch (launchFailure: Throwable) {
            presealLease?.close()
            throw launchFailure
        }
        // Release the lease strictly on Job completion so cancellation before first dispatch
        // and any structured child coroutines are always covered without leaking or releasing early.
        if (presealLease != null) {
            try {
                operation.invokeOnCompletion { presealLease.close() }
            } catch (hookFailure: Throwable) {
                operation.cancel()
                presealLease.close()
                throw hookFailure
            }
        }
        try {
            operation.start()
        } catch (startFailure: Throwable) {
            operation.cancel()
            presealLease?.close()
            throw startFailure
        }
        var awaitExit = "completed"
        var operationCancelRequested = false
        try {
            return operation.await()
        } catch (cancelled: CancellationException) {
            val callerActive = currentCoroutineContext().isActive
            val scopeActive = scope.isActive
            awaitExit = when {
                !callerActive -> "caller_cancelled"
                !scopeActive -> "backend_stopping"
                else -> "operation_cancelled"
            }
            currentCoroutineContext().ensureActive()
            // The owner can stop after the first check but before scheduling, or during work.
            if (!scopeActive) throw BackendStopping()
            throw cancelled
        } catch (failure: Throwable) {
            awaitExit = "failed_${failure::class.simpleName ?: "error"}"
            throw failure
        } finally {
            if (cancelWithCaller) {
                operationCancelRequested = !operation.isCompleted
                operation.cancel()
            }
            val totalMs = launchedAt.elapsedNow().inWholeMilliseconds
            if (totalMs >= SlowAdmissionThresholdMs || awaitExit != "completed" || operationCancelRequested) {
                val dispatchWaitSnapshot = dispatchWaitMs.get()
                val completedAt = if (dispatchWaitSnapshot >= 0L) operationCompletedAt.get() else null
                val operationSnapshotMs: Long
                val awaitResumeMs: Long
                val outcomeSnapshot: String
                when {
                    dispatchWaitSnapshot < 0L -> {
                        operationSnapshotMs = -1L
                        awaitResumeMs = -1L
                        outcomeSnapshot = "not_started"
                    }

                    completedAt == null -> {
                        operationSnapshotMs = -1L
                        awaitResumeMs = -1L
                        outcomeSnapshot = "in_progress"
                    }

                    else -> {
                        operationSnapshotMs = operationMs.get()
                        awaitResumeMs = completedAt.elapsedNow().inWholeMilliseconds
                        outcomeSnapshot = operationOutcome.get()
                    }
                }
                val callerJobActive = callerContext[Job]?.isActive ?: true
                val opJobActive = operation.isActive
                val msg = "cloud_admission processGeneration=${PostgresDiagnosticContext.processGeneration} " +
                    "requestToken=${diagContext.requestToken} " +
                    "monotonicOffsetUs=${PostgresDiagnosticContext.monotonicOffsetUs()} " +
                    "cancelWithCaller=$cancelWithCaller totalMs=$totalMs " +
                    "dispatchWaitMs=$dispatchWaitSnapshot operationMs=$operationSnapshotMs " +
                    "awaitResumeMs=$awaitResumeMs awaitExit=$awaitExit " +
                    "operationCancelRequested=$operationCancelRequested " +
                    "callerJobActive=$callerJobActive operationJobActive=$opJobActive " +
                    "scopeActive=${scope.isActive} operationOutcome=$outcomeSnapshot"
                if (awaitExit == "completed" && !operationCancelRequested) {
                    admissionLogger.info { msg }
                } else {
                    admissionLogger.warn { msg }
                }
            }
        }
    }

    private fun ensureOperationAdmission(allowPresealedAlreadyAdmitted: Boolean = false) {
        try {
            if (!scope.isActive) throw BackendStopping()
            if (!allowPresealedAlreadyAdmitted && preseal?.isSealed == true) {
                throw AdmissionPresealedException(operationNotStarted = true)
            }
            checkAdmission()
        } catch (failure: BackendStopping) {
            // The operation body has not begun. A later rejection inside it cannot make this claim.
            throw failure.beforeOperation()
        }
    }

}
