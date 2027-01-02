package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.app.backend.persistence.AdmissionPresealController
import io.github.stream29.kodex.app.backend.persistence.PostgresUserNotificationHookStore
import io.github.stream29.kodex.app.backend.persistence.PresealInFlightKind
import io.github.stream29.kodex.app.backend.persistence.PresealLease
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

private val frontendHookLogger = KotlinLogging.logger {}
internal const val FrontendErrorHookQueueCapacity: Int = 64

/**
 * Per-backend-instance bounded asynchronous dispatcher for G26 `reportFrontendError`.
 *
 * Allows at most 1 running event plus [queueCapacity] waiting events (64 by default),
 * rejects overflow with HTTP 429 (`BUSY / NotApplied`) and closed/unstarted states with
 * HTTP 503 (`UNAVAILABLE / NotApplied`), snapshots the caller's visible local error hooks on
 * admission, and executes each hook serially without `AgentCli` credentials.
 */
internal class CloudFrontendErrorHookDispatcher(
    parentScope: CoroutineScope,
    private val hooks: PostgresUserNotificationHookStore,
    private val queueCapacity: Int = FrontendErrorHookQueueCapacity,
    private val preseal: AdmissionPresealController? = null,
    private val executeHook: suspend (UserContext, UserNotificationHook, String) -> RemoteHookDeliveryResult,
) {
    init {
        require(queueCapacity > 0) { "queueCapacity must be positive, got $queueCapacity." }
    }

    private data class Snapshot(
        val owner: ResourceOwner.User,
        val hooks: List<UserNotificationHook>,
    ) {
        var refs: Int = 0
        private val hash: Int = 31 * owner.hashCode() + hooks.hashCode()

        override fun hashCode(): Int = hash
    }

    private data class QueuedFrontendError(
        val owner: UserContext,
        val snapshot: Snapshot,
        val payloadJson: String,
        val presealLease: PresealLease?,
    )

    private val dispatcherScope: CoroutineScope = parentScope.supervisorChildScope()
    private val queue = Channel<QueuedFrontendError>(capacity = queueCapacity)
    private val lifecycleLock = Any()
    private var snapshots: HashMap<Snapshot, Snapshot>? = HashMap()
    @Volatile
    private var started = false
    @Volatile
    private var presealed = false
    @Volatile
    private var closed = false

    /**
     * Stops new frontend error hook admissions atomically without dropping already-accepted items.
     * Accepted items hold their [PresealLease] until actually dispatched or explicitly marked unsettled.
     */
    fun preseal() {
        synchronized(lifecycleLock) {
            presealed = true
        }
    }

    /** Re-opens admissions after an authorized reversible pre-seal revoke. */
    fun reopenPreseal() {
        synchronized(lifecycleLock) {
            if (!closed) presealed = false
        }
    }

    private fun acquireSnapshotLocked(owner: UserContext, hooks: List<UserNotificationHook>): Snapshot {
        val candidate = Snapshot(ResourceOwner.User(owner.userId, owner.tenantId), hooks)
        val index = snapshots ?: return candidate
        return index.getOrPut(candidate) { candidate }.also { it.refs++ }
    }

    private fun releaseSnapshotLocked(snapshot: Snapshot) {
        val index = snapshots ?: return
        if (--snapshot.refs == 0) index.remove(snapshot)
    }

    private fun releaseSnapshot(snapshot: Snapshot) {
        synchronized(lifecycleLock) { releaseSnapshotLocked(snapshot) }
    }

    fun start() {
        synchronized(lifecycleLock) {
            if (closed || started) return
            started = true
            dispatcherScope.launch(
                context = CoroutineName("cloud-frontend-error-hook-worker"),
                start = CoroutineStart.UNDISPATCHED,
            ) {
                try {
                    for (item in queue) {
                        try {
                            releaseSnapshot(item.snapshot)
                            dispatch(item)
                        } catch (cancelled: CancellationException) {
                            preseal?.recordUnknownExternalEffect("frontend_error_hook_cancelled_unknown")
                            throw cancelled
                        } catch (handoff: StorageHandoff) {
                            preseal?.recordUnknownExternalEffect("frontend_error_hook_handoff_unknown")
                            throw handoff
                        } catch (failure: Throwable) {
                            preseal?.recordUnknownExternalEffect("frontend_error_hook_execution_unknown")
                            throw failure
                        } finally {
                            item.presealLease?.close()
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: StorageHandoff) {
                    // Primary storage version fence: exit cleanly without error log or retry.
                } catch (failure: Throwable) {
                    frontendHookLogger.error(failure.forDiagnosticLog()) {
                        "Frontend error hook worker stopped unexpectedly."
                    }
                    throw failure
                } finally {
                    val remaining = mutableListOf<QueuedFrontendError>()
                    synchronized(lifecycleLock) {
                        closed = true
                        while (true) {
                            val leftover = queue.tryReceive().getOrNull() ?: break
                            remaining += leftover
                            releaseSnapshotLocked(leftover.snapshot)
                        }
                        snapshots = null
                    }
                    if (remaining.isNotEmpty()) {
                        preseal?.recordUnknownExternalEffect("frontend_error_hook_unsettled")
                    }
                    for (leftover in remaining) {
                        leftover.presealLease?.close()
                    }
                    queue.cancel()
                }
            }
        }
    }

    suspend fun enqueue(owner: UserContext, message: String?) {
        synchronized(lifecycleLock) {
            if (presealed || preseal?.isSealed == true) {
                throw BusinessRejected(
                    BusinessErrorCode.UPGRADE_REQUIRED,
                    BusinessEffect.NotApplied,
                    message = "Frontend error hook dispatcher is pre-sealed for upgrade.",
                )
            }
            if (!started || closed) {
                throw BusinessRejected(
                    BusinessErrorCode.UNAVAILABLE,
                    BusinessEffect.NotApplied,
                    message = "Frontend error hook dispatcher is not accepting events.",
                )
            }
        }
        val selected = hooks.forDispatch(owner, UserNotificationHookKind.TuiLocalError)
        if (selected.isEmpty()) return
        val payloadJson = buildJsonObject {
            put("type", JsonPrimitive("unhandled_error"))
            put("message", message?.let(::JsonPrimitive) ?: JsonNull)
        }.toString()
        val enqueueFailure: BusinessRejected? = synchronized(lifecycleLock) {
            if (presealed || preseal?.isSealed == true) {
                return@synchronized BusinessRejected(
                    BusinessErrorCode.UPGRADE_REQUIRED,
                    BusinessEffect.NotApplied,
                    message = "Frontend error hook dispatcher is pre-sealed for upgrade.",
                )
            }
            if (!started || closed) {
                return@synchronized BusinessRejected(
                    BusinessErrorCode.UNAVAILABLE,
                    BusinessEffect.NotApplied,
                    message = "Frontend error hook dispatcher is closed.",
                )
            }
            val lease = preseal?.let { controller ->
                controller.tryEnter(PresealInFlightKind.BackgroundDispatch)
                    ?: return@synchronized BusinessRejected(
                        BusinessErrorCode.UPGRADE_REQUIRED,
                        BusinessEffect.NotApplied,
                        message = "Frontend error hook dispatcher is pre-sealed for upgrade.",
                    )
            }
            val snapshot = acquireSnapshotLocked(owner, selected)
            val result = queue.trySend(QueuedFrontendError(owner, snapshot, payloadJson, lease))
            if (result.isSuccess) {
                null
            } else {
                releaseSnapshotLocked(snapshot)
                lease?.close()
                when {
                    result.isClosed -> BusinessRejected(
                        BusinessErrorCode.UNAVAILABLE,
                        BusinessEffect.NotApplied,
                        message = "Frontend error hook dispatcher is closed.",
                    )
                    else -> BusinessRejected(
                        BusinessErrorCode.BUSY,
                        BusinessEffect.NotApplied,
                        message = "Frontend error hook queue is full (capacity=$queueCapacity).",
                    )
                }
            }
        }
        if (enqueueFailure != null) throw enqueueFailure
    }

    suspend fun closeAndJoin() {
        synchronized(lifecycleLock) { closed = true }
        queue.close()
        try {
            withContext(NonCancellable) {
                dispatcherScope.cancelAndJoin()
            }
        } finally {
            queue.cancel()
        }
    }

    private suspend fun dispatch(item: QueuedFrontendError) {
        // The member or hook may have been removed while an earlier command was running.
        val current = try {
            hooks.recheckFrontendErrorHooks(item.owner, item.snapshot.hooks.map { it.hookId })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            throw handoff
        } catch (failure: Exception) {
            preseal?.recordUnknownExternalEffect("frontend_error_hook_recheck_unknown")
            frontendHookLogger.warn(failure.forDiagnosticLog()) { "Could not recheck frontend error hooks." }
            return
        }
        for (hook in item.snapshot.hooks) {
            if (hook !in current) continue
            try {
                when (executeHook(item.owner, hook, item.payloadJson)) {
                    RemoteHookDeliveryResult.Completed,
                    is RemoteHookDeliveryResult.FailedNotSent,
                    is RemoteHookDeliveryResult.FailedConfirmed,
                    -> Unit
                    is RemoteHookDeliveryResult.OutcomeUnknown -> {
                        preseal?.recordUnknownExternalEffect("frontend_error_hook_outcome_unknown")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Exception) {
                preseal?.recordUnknownExternalEffect("frontend_error_hook_execution_unknown")
                frontendHookLogger.warn(failure.forDiagnosticLog()) {
                    "Frontend error hook '${hook.name}' failed for env='${hook.environmentId}'."
                }
            }
        }
    }
}

internal suspend fun EnvironmentConnectionHub.executeFrontendErrorHook(
    owner: UserContext,
    hook: UserNotificationHook,
    payload: String,
): RemoteHookDeliveryResult = invokeRemoteHook(owner, hook, payload).also { outcome ->
    when (outcome) {
        RemoteHookDeliveryResult.Completed -> Unit
        is RemoteHookDeliveryResult.FailedNotSent ->
            frontendHookLogger.warn { "Remote frontend error ${hook.remoteFailureDiagnostic(outcome.diagnostic)}" }
        is RemoteHookDeliveryResult.FailedConfirmed ->
            frontendHookLogger.warn { "Remote frontend error ${hook.remoteFailureDiagnostic(outcome.diagnostic)}" }
        is RemoteHookDeliveryResult.OutcomeUnknown ->
            frontendHookLogger.warn { "Remote frontend error (unknown outcome) ${hook.remoteFailureDiagnostic(outcome.diagnostic)}" }
    }
}
