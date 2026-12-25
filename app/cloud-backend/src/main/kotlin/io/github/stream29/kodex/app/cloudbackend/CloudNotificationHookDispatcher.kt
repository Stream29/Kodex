package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.notification.Notification
import io.github.stream29.kodex.agentsession.notification.resolveNotification
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.eventing.router.TurnFact
import io.github.stream29.kodex.rpc.models.Notification as HookNotification
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

private val hookDispatcherLogger = KotlinLogging.logger {}
internal const val NotificationHookQueueCapacity: Int = 64

private val TurnFact.hookType: NotificationHookType
    get() = when (this) {
        is TurnFact.TurnCompleted -> NotificationHookType.StopAssistantMessage
        is TurnFact.AskCreated -> NotificationHookType.AskUserCreated
        is TurnFact.TurnFailed -> NotificationHookType.StopUnhandledError
    }

private val TurnFact.isTerminal: Boolean get() = this !is TurnFact.AskCreated

private fun Notification.toHookNotification(): HookNotification = when (this) {
    is Notification.QuestionAsked -> HookNotification.AskUserCreated(rootAgentId, pendingQuestion, agentId)
    is Notification.FinalAnswer -> HookNotification.Stop.AssistantMessage(rootAgentId, message, agentId)
    is Notification.TurnFailed -> HookNotification.Stop.UnhandledError(rootAgentId, error.message, agentId)
}

/**
 * Single-layer bounded asynchronous notification hook dispatcher registered before server readiness.
 *
 * - Short-circuits with zero storage/Redis queries when no matching hook is configured.
 * - Uses one bounded queue; on overflow, logs a structured warning, increments [droppedCount],
 *   and prioritizes retaining terminal events (`TurnCompleted` / `TurnFailed`) over non-terminal events.
 * - Drops stale queued items after session deletion or history revert.
 * - Executes each matching hook on its explicitly bound client-agent ([NotificationHook.environmentId])
 *   via [EnvironmentOperation.InvokeEnvironmentHook] (non-login, non-TTY, no replay, no `AgentCli` credentials).
 */
internal class CloudNotificationHookDispatcher(
    parentScope: CoroutineScope,
    private val hooksProvider: () -> List<NotificationHook>,
    private val agents: AgentReadService,
    private val queueCapacity: Int = NotificationHookQueueCapacity,
    private val executeHook: suspend (NotificationHook, String) -> Unit,
) {
    init {
        require(queueCapacity > 0) { "queueCapacity must be positive, got $queueCapacity." }
    }

    private val dispatcherScope: CoroutineScope = parentScope.supervisorChildScope()
    private val queueLock = Any()
    private val pending = ArrayDeque<TurnFact>(queueCapacity)
    private val signal = Channel<Unit>(capacity = Channel.CONFLATED)
    private val droppedCounter = AtomicLong(0L)
    @Volatile
    private var closed = false

    val droppedCount: Long get() = droppedCounter.get()

    /**
     * Non-blocking single-queue admission. Short-circuits with zero I/O when no configured hook
     * matches [event]. On overflow, preserves terminal events ahead of non-terminal events and logs
     * a structured warning with cumulative drop count.
     */
    fun submit(event: TurnFact): Boolean {
        if (closed) return false
        if (hooksProvider().none { event.hookType in it.types }) return false
        var dropped: TurnFact? = null
        var droppedTotal = 0L
        var accepted = false
        synchronized(queueLock) {
            if (closed) return false
            if (pending.size < queueCapacity) {
                pending.addLast(event)
                accepted = true
            } else {
                val nonTerminalIndex = pending.indexOfFirst { !it.isTerminal }
                if (event.isTerminal) {
                    dropped = if (nonTerminalIndex >= 0) pending.removeAt(nonTerminalIndex) else pending.removeFirst()
                    pending.addLast(event)
                    accepted = true
                } else if (nonTerminalIndex >= 0) {
                    dropped = pending.removeAt(nonTerminalIndex)
                    pending.addLast(event)
                    accepted = true
                } else {
                    // Queue is full of terminal events; preserve them by dropping incoming non-terminal event.
                    dropped = event
                    accepted = false
                }
                droppedTotal = droppedCounter.incrementAndGet()
            }
        }
        dropped?.let { evicted ->
            hookDispatcherLogger.warn {
                "Notification hook queue overflow (capacity=$queueCapacity, droppedTotal=$droppedTotal): " +
                    "dropped=${evicted.hookType.name} droppedAgent=${evicted.agentId.value} " +
                    "incoming=${event.hookType.name} incomingAgent=${event.agentId.value}."
            }
        }
        if (accepted) {
            signal.trySend(Unit)
        }
        return accepted
    }

    fun start() {
        dispatcherScope.launch(CoroutineName("cloud-notification-hook-worker")) {
            while (true) {
                val event = synchronized(queueLock) {
                    if (pending.isNotEmpty()) pending.removeFirst() else null
                }
                if (event == null) {
                    if (closed) break
                    val wakeup = signal.receiveCatching()
                    if (wakeup.isClosed) break
                    continue
                }
                try {
                    dispatchEvent(event)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    hookDispatcherLogger.warn(failure.forDiagnosticLog()) {
                        "Could not dispatch notification hook event for agent=${event.agentId}."
                    }
                }
            }
        }
    }

    suspend fun closeAndJoin() {
        synchronized(queueLock) { closed = true }
        signal.close()
        dispatcherScope.cancelAndJoin()
    }

    private suspend fun dispatchEvent(event: TurnFact) {
        val selected = hooksProvider().filter { event.hookType in it.types }
        if (selected.isEmpty()) return
        val notification = resolveNotification(agents, event) ?: return
        val payloadJson = Json.encodeToString(HookNotification.serializer(), notification.toHookNotification())
        for (hook in selected) {
            try {
                executeHook(hook, payloadJson)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                hookDispatcherLogger.warn(failure.forDiagnosticLog()) {
                    "Notification hook '${hook.name}' failed for env='${hook.environmentId}' agent=${event.agentId}."
                }
            }
        }
    }
}

internal suspend fun EnvironmentConnectionHub.invokeRemoteHook(
    hook: NotificationHook,
    payloadJson: String,
): String? {
    val gateway = EnvironmentFileSystem(
        hub = channel,
        environmentId = EnvironmentId(hook.environmentId),
        agentId = null, // Never issue or inject AgentCli credentials for hooks.
    )
    val result = gateway.invokeHook(
        EnvironmentOperation.InvokeEnvironmentHook(
            hookName = hook.name,
            command = hook.command,
            payloadJson = payloadJson,
        ),
    )
    return (result as? RemoteExecutionResult.Failure)?.agentFacingMessage
}

internal suspend fun EnvironmentConnectionHub.executeBackendHook(hook: NotificationHook, payload: String) {
    invokeRemoteHook(hook, payload)?.let { message ->
        hookDispatcherLogger.warn {
            "Remote notification hook '${hook.name}' failed on env='${hook.environmentId}': ${message.protectDiagnosticCredentials().singleLineDiagnostic()}"
        }
    }
}
