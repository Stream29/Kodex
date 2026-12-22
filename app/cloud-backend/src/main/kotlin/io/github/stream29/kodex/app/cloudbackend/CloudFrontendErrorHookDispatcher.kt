package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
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
 * HTTP 503 (`UNAVAILABLE / NotApplied`), snapshots matching `StopUnhandledError` hooks on
 * admission, and executes each hook serially without `AgentCli` credentials.
 */
internal class CloudFrontendErrorHookDispatcher(
    parentScope: CoroutineScope,
    private val hooksProvider: () -> List<NotificationHook>,
    private val queueCapacity: Int = FrontendErrorHookQueueCapacity,
    private val executeHook: suspend (NotificationHook, String) -> Unit,
) {
    init {
        require(queueCapacity > 0) { "queueCapacity must be positive, got $queueCapacity." }
    }

    private data class QueuedFrontendError(
        val hooks: List<NotificationHook>,
        val payloadJson: String,
    )

    private val dispatcherScope: CoroutineScope = parentScope.supervisorChildScope()
    private val queue = Channel<QueuedFrontendError>(capacity = queueCapacity)
    private val lifecycleLock = Any()
    @Volatile
    private var started = false
    @Volatile
    private var closed = false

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
                        dispatch(item)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    frontendHookLogger.error(failure.forDiagnosticLog()) {
                        "Frontend error hook worker stopped unexpectedly."
                    }
                    throw failure
                } finally {
                    synchronized(lifecycleLock) { closed = true }
                    queue.cancel()
                }
            }
        }
    }

    fun enqueue(message: String?) {
        if (!started || closed) {
            throw BusinessRejected(
                BusinessErrorCode.UNAVAILABLE,
                BusinessEffect.NotApplied,
                message = "Frontend error hook dispatcher is not accepting events.",
            )
        }
        val selected = hooksProvider().filter { NotificationHookType.StopUnhandledError in it.types }
        if (selected.isEmpty()) return
        val payloadJson = buildJsonObject {
            put("type", JsonPrimitive("unhandled_error"))
            put("message", message?.let(::JsonPrimitive) ?: JsonNull)
        }.toString()
        val result = queue.trySend(QueuedFrontendError(selected, payloadJson))
        when {
            result.isSuccess -> return
            result.isClosed -> throw BusinessRejected(
                BusinessErrorCode.UNAVAILABLE,
                BusinessEffect.NotApplied,
                message = "Frontend error hook dispatcher is closed.",
            )
            else -> throw BusinessRejected(
                BusinessErrorCode.BUSY,
                BusinessEffect.NotApplied,
                message = "Frontend error hook queue is full (capacity=$queueCapacity).",
            )
        }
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
        for (hook in item.hooks) {
            try {
                executeHook(hook, item.payloadJson)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                frontendHookLogger.warn(failure.forDiagnosticLog()) {
                    "Frontend error hook '${hook.name}' failed for env='${hook.environmentId}'."
                }
            }
        }
    }
}

internal suspend fun EnvironmentConnectionHub.executeFrontendErrorHook(hook: NotificationHook, payload: String) {
    invokeRemoteHook(hook, payload)?.let { message ->
        frontendHookLogger.warn {
            "Remote frontend error hook '${hook.name}' failed on env='${hook.environmentId}': ${message.protectDiagnosticCredentials().singleLineDiagnostic()}"
        }
    }
}
