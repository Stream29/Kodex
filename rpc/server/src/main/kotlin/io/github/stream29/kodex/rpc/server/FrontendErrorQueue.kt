package io.github.stream29.kodex.rpc.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val frontendErrorLogger = KotlinLogging.logger {}

/**
 * Backend-owned admission and execution for frontend error observations.
 * Admission does not guarantee completion if the backend shuts down.
 */
internal class FrontendErrorQueue(
    scope: CoroutineScope,
    private val hooks: () -> List<NotificationHook> = { emptyList() },
    private val runHook: suspend (List<NotificationHook>, String?) -> Unit,
) {
    internal enum class Admission { ADMITTED, OVERLOADED, CLOSED }

    private class Event(val message: String?, val hooks: List<NotificationHook>)

    private val events = Channel<Event>(capacity = 64)
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val worker = CoroutineScope(scope.coroutineContext + owner).launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            for (event in events) {
                try {
                    runHook(event.hooks, event.message)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    // Do not log the event; one failed hook must not stop later events.
                    frontendErrorLogger.warn { "Frontend error hook failed: ${openAiFailureSummary(failure)}" }
                }
            }
        } finally {
            events.cancel()
        }
    }

    fun admit(message: String?): Admission {
        require(message == null || (message.length <= MAX_MESSAGE_BYTES && message.encodeToByteArray().size <= MAX_MESSAGE_BYTES)) {
            "Frontend error message exceeds the permitted size"
        }
        val result = events.trySend(Event(message, hooks().toList()))
        return when {
            result.isSuccess -> Admission.ADMITTED
            result.isClosed -> Admission.CLOSED
            else -> Admission.OVERLOADED
        }
    }

    fun report(message: String?): FrontendErrorAdmission = when (admit(message)) {
        Admission.ADMITTED -> FrontendErrorAdmission.Admitted
        Admission.OVERLOADED -> FrontendErrorAdmission.RejectedOverload
        Admission.CLOSED -> throw globalRejection(BusinessErrorCode.UNAVAILABLE, "Frontend error admission is closed.")
    }

    suspend fun closeAndJoin() {
        withContext(NonCancellable) {
            events.cancel()
            owner.cancel()
            worker.join()
        }
    }

    private companion object {
        const val MAX_MESSAGE_BYTES = 8192
    }
}
