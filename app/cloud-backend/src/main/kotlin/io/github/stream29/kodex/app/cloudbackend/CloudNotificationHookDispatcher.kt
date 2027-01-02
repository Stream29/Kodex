package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.notification.Notification
import io.github.stream29.kodex.agentsession.notification.resolveNotification
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.backend.persistence.PostgresUserNotificationHookStore
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.environment.host.protectEnvironmentDiagnostic
import io.github.stream29.kodex.eventing.router.TurnFact
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.rpc.models.Notification as HookNotification
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private val hookDispatcherLogger = KotlinLogging.logger {}
internal const val NotificationHookQueueCapacity: Int = 64

private val TurnFact.isTerminal: Boolean get() = this !is TurnFact.AskCreated

private fun Notification.toHookNotification(): HookNotification = when (this) {
    is Notification.QuestionAsked -> HookNotification.AskUserCreated(rootAgentId, pendingQuestion, agentId)
    is Notification.FinalAnswer -> HookNotification.Stop.AssistantMessage(rootAgentId, message, agentId)
    is Notification.TurnFailed -> HookNotification.Stop.UnhandledError(rootAgentId, error.message, agentId)
}

/**
 * Single-layer bounded asynchronous notification hook dispatcher registered before server readiness.
 *
 * - Resolves the root owner and visible hook environments in the worker, never on the event producer.
 * - Uses one bounded queue; on overflow, logs a structured warning, increments [droppedCount],
 *   and prioritizes retaining terminal events (`TurnCompleted` / `TurnFailed`) over non-terminal events.
 * - Drops stale queued items after session deletion or history revert.
 * - Sends the full event to each enabled hook on its bound client-agent ([UserNotificationHook.environmentId])
 *   via [EnvironmentOperation.InvokeEnvironmentHook] (non-login, non-TTY, no replay, no `AgentCli` credentials).
 */
internal class CloudNotificationHookDispatcher(
    parentScope: CoroutineScope,
    private val hooks: PostgresUserNotificationHookStore,
    private val ownerOf: suspend (AgentId) -> UserContext?,
    private val agents: AgentReadService,
    private val queueCapacity: Int = NotificationHookQueueCapacity,
    private val executeHook: suspend (UserContext, UserNotificationHook, String) -> Unit,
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

    /** Non-blocking admission. Preserve terminal events ahead of non-terminal events on overflow. */
    fun submit(event: TurnFact): Boolean {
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
                    "dropped=${evicted::class.simpleName} droppedAgent=${evicted.agentId.value} " +
                    "incoming=${event::class.simpleName} incomingAgent=${event.agentId.value}."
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
                } catch (_: StorageHandoff) {
                    // Primary storage version fence: exit this item cleanly without warning or retry.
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
        // History reads are tenant-scoped. A subagent must still belong to its root's owner.
        val owner = ownerOf(event.agentId) ?: return
        val notification = withContext(userContextElement(owner)) { resolveNotification(agents, event) } ?: return
        if (notification.rootAgentId != event.agentId && ownerOf(notification.rootAgentId) != owner) return
        val selected = hooks.forDispatch(owner, UserNotificationHookKind.Notification)
        if (selected.isEmpty()) return
        val payloadJson = Json.encodeToString(HookNotification.serializer(), notification.toHookNotification())
        for (hook in selected) {
            try {
                executeHook(owner, hook, payloadJson)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Throwable) {
                hookDispatcherLogger.warn(failure.forDiagnosticLog()) {
                    "Notification hook '${hook.name}' failed for env='${hook.environmentId}' agent=${event.agentId}."
                }
            }
        }
    }
}

internal suspend fun EnvironmentConnectionHub.invokeRemoteHook(
    owner: UserContext,
    hook: UserNotificationHook,
    payloadJson: String,
): String? = withContext(userContextElement(owner)) {
    val environmentId = EnvironmentId(hook.environmentId)
    // Queued events can outlive the environment binding seen when the hooks were selected.
    if (!channel.inventory.canBindEnvironment(owner, environmentId)) return@withContext "Environment unavailable."
    val gateway = EnvironmentFileSystem(
        hub = channel,
        environmentId = environmentId,
        agentId = null, // Never issue or inject AgentCli credentials for hooks.
    )
    val result = gateway.invokeHook(
        EnvironmentOperation.InvokeEnvironmentHook(
            hookName = hook.name,
            command = hook.command,
            payloadJson = payloadJson,
        ),
    )
    when (result) {
        is RemoteExecutionResult.Failure -> result.agentFacingMessage
        is RemoteExecutionResult.Success -> {
            val code = result.value.exitCode
            if (code == 0) null else "Command exited with exit code $code."
        }
    }
}

internal fun UserNotificationHook.remoteFailureDiagnostic(message: String): String {
    fun field(text: String) = text.protectEnvironmentDiagnostic().singleLineDiagnostic()
    return "hook '${field(name)}' failed on env='${field(environmentId)}': ${field(message)}"
}

internal suspend fun EnvironmentConnectionHub.executeBackendHook(owner: UserContext, hook: UserNotificationHook, payload: String) {
    invokeRemoteHook(owner, hook, payload)?.let { message ->
        hookDispatcherLogger.warn { "Remote notification ${hook.remoteFailureDiagnostic(message)}" }
    }
}
