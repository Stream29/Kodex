package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.notification.Notification
import io.github.stream29.kodex.agentsession.notification.resolveNotification
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.backend.persistence.AdmissionPresealController
import io.github.stream29.kodex.app.backend.persistence.PostgresUserNotificationHookStore
import io.github.stream29.kodex.app.backend.persistence.PresealInFlightKind
import io.github.stream29.kodex.app.backend.persistence.PresealLease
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
    private val preseal: AdmissionPresealController? = null,
    private val executeHook: suspend (UserContext, UserNotificationHook, String) -> RemoteHookDeliveryResult,
) {
    init {
        require(queueCapacity > 0) { "queueCapacity must be positive, got $queueCapacity." }
    }

    private data class QueuedNotification(
        val event: TurnFact,
        val presealLease: PresealLease?,
    )

    private val dispatcherScope: CoroutineScope = parentScope.supervisorChildScope()
    private val queueLock = Any()
    private val pending = ArrayDeque<QueuedNotification>(queueCapacity)
    private val signal = Channel<Unit>(capacity = Channel.CONFLATED)
    private val droppedCounter = AtomicLong(0L)
    @Volatile
    private var presealed = false
    @Volatile
    private var closed = false

    val droppedCount: Long get() = droppedCounter.get()

    /**
     * Stops new hook admissions atomically without discarding already-accepted items.
     * Accepted items retain their [PresealLease] until actually dispatched.
     */
    fun preseal() {
        synchronized(queueLock) {
            presealed = true
        }
    }

    /** Re-opens admissions after an authorized reversible pre-seal revoke. */
    fun reopenPreseal() {
        synchronized(queueLock) {
            if (!closed) presealed = false
        }
    }

    /** Non-blocking admission. Preserve terminal events ahead of non-terminal events on overflow. */
    fun submit(event: TurnFact): Boolean {
        var dropped: TurnFact? = null
        var evictedLease: PresealLease? = null
        var droppedTotal = 0L
        var accepted = false
        synchronized(queueLock) {
            if (closed || presealed || preseal?.isSealed == true) return false
            if (pending.size < queueCapacity) {
                val lease = preseal?.let { it.tryEnter(PresealInFlightKind.BackgroundDispatch) ?: return false }
                pending.addLast(QueuedNotification(event, lease))
                accepted = true
            } else {
                val nonTerminalIndex = pending.indexOfFirst { !it.event.isTerminal }
                if (event.isTerminal) {
                    val lease = preseal?.let { it.tryEnter(PresealInFlightKind.BackgroundDispatch) ?: return false }
                    val evicted = if (nonTerminalIndex >= 0) pending.removeAt(nonTerminalIndex) else pending.removeFirst()
                    dropped = evicted.event
                    evictedLease = evicted.presealLease
                    pending.addLast(QueuedNotification(event, lease))
                    accepted = true
                } else if (nonTerminalIndex >= 0) {
                    val lease = preseal?.let { it.tryEnter(PresealInFlightKind.BackgroundDispatch) ?: return false }
                    val evicted = pending.removeAt(nonTerminalIndex)
                    dropped = evicted.event
                    evictedLease = evicted.presealLease
                    pending.addLast(QueuedNotification(event, lease))
                    accepted = true
                } else {
                    // Queue is full of terminal events; preserve them by dropping incoming non-terminal event.
                    dropped = event
                    accepted = false
                }
                droppedTotal = droppedCounter.incrementAndGet()
            }
        }
        evictedLease?.close()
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
            try {
                while (true) {
                    val queued = synchronized(queueLock) {
                        if (pending.isNotEmpty()) pending.removeFirst() else null
                    }
                    if (queued == null) {
                        if (closed) break
                        val wakeup = signal.receiveCatching()
                        if (wakeup.isClosed) break
                        continue
                    }
                    try {
                        dispatchEvent(queued.event)
                    } catch (cancelled: CancellationException) {
                        preseal?.recordUnknownExternalEffect("notification_hook_cancelled_unknown")
                        throw cancelled
                    } catch (_: StorageHandoff) {
                        // Primary storage version fence: accepted item could not be settled cleanly.
                        preseal?.recordUnknownExternalEffect("notification_hook_handoff_unknown")
                    } catch (failure: Exception) {
                        preseal?.recordUnknownExternalEffect("notification_hook_prepare_unknown")
                        hookDispatcherLogger.warn(failure.forDiagnosticLog()) {
                            "Could not dispatch notification hook event for agent=${queued.event.agentId}."
                        }
                    } finally {
                        queued.presealLease?.close()
                    }
                }
            } finally {
                releaseRemainingQueuedLeases()
            }
        }
    }

    suspend fun closeAndJoin() {
        synchronized(queueLock) { closed = true }
        signal.close()
        try {
            dispatcherScope.cancelAndJoin()
        } finally {
            releaseRemainingQueuedLeases()
        }
    }

    private fun releaseRemainingQueuedLeases() {
        val leftover = synchronized(queueLock) {
            if (pending.isEmpty()) {
                emptyList()
            } else {
                pending.toList().also { pending.clear() }
            }
        }
        if (leftover.isNotEmpty()) {
            preseal?.recordUnknownExternalEffect("notification_hook_unsettled")
        }
        for (item in leftover) {
            item.presealLease?.close()
        }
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
                when (executeHook(owner, hook, payloadJson)) {
                    RemoteHookDeliveryResult.Completed,
                    is RemoteHookDeliveryResult.FailedNotSent,
                    is RemoteHookDeliveryResult.FailedConfirmed,
                    -> Unit
                    is RemoteHookDeliveryResult.OutcomeUnknown -> {
                        preseal?.recordUnknownExternalEffect("notification_hook_outcome_unknown")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Throwable) {
                preseal?.recordUnknownExternalEffect("notification_hook_execution_unknown")
                hookDispatcherLogger.warn(failure.forDiagnosticLog()) {
                    "Notification hook '${hook.name}' failed for env='${hook.environmentId}' agent=${event.agentId}."
                }
            }
        }
    }
}

/**
 * Classifies remote hook execution for pre-seal external-effect accounting (`P1-7`):
 * distinguishes confirmed completion and confirmed non-dispatch from dispatched-but-unknown outcomes.
 */
internal sealed interface RemoteHookDeliveryResult {
    data object Completed : RemoteHookDeliveryResult
    data class FailedNotSent(val diagnostic: String) : RemoteHookDeliveryResult
    data class FailedConfirmed(val diagnostic: String) : RemoteHookDeliveryResult
    data class OutcomeUnknown(val diagnostic: String) : RemoteHookDeliveryResult
}

internal suspend fun EnvironmentConnectionHub.invokeRemoteHook(
    owner: UserContext,
    hook: UserNotificationHook,
    payloadJson: String,
): RemoteHookDeliveryResult = withContext(userContextElement(owner)) {
    val environmentId = EnvironmentId(hook.environmentId)
    // Queued events can outlive the environment binding seen when the hooks were selected.
    if (!channel.inventory.canBindEnvironment(owner, environmentId)) {
        return@withContext RemoteHookDeliveryResult.FailedNotSent("Environment unavailable.")
    }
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
        is RemoteExecutionResult.Failure -> when (result.state) {
            is io.github.stream29.kodex.env.protocol.RemoteCallState.FailedNotDispatched ->
                RemoteHookDeliveryResult.FailedNotSent(result.agentFacingMessage)
            is io.github.stream29.kodex.env.protocol.RemoteCallState.FailedToolError ->
                RemoteHookDeliveryResult.FailedConfirmed(result.agentFacingMessage)
            is io.github.stream29.kodex.env.protocol.RemoteCallState.FailedDisconnectedUnknownOutcome,
            is io.github.stream29.kodex.env.protocol.RemoteCallState.CancelledByBackend,
            -> RemoteHookDeliveryResult.OutcomeUnknown(result.agentFacingMessage)
            is io.github.stream29.kodex.env.protocol.RemoteCallState.Succeeded ->
                RemoteHookDeliveryResult.Completed
        }
        is RemoteExecutionResult.Success -> {
            val code = result.value.exitCode
            if (code == 0) RemoteHookDeliveryResult.Completed
            else RemoteHookDeliveryResult.FailedConfirmed("Command exited with exit code $code.")
        }
    }
}

internal fun UserNotificationHook.remoteFailureDiagnostic(message: String): String {
    fun field(text: String) = text.protectEnvironmentDiagnostic().singleLineDiagnostic()
    return "hook '${field(name)}' failed on env='${field(environmentId)}': ${field(message)}"
}

internal suspend fun EnvironmentConnectionHub.executeBackendHook(
    owner: UserContext,
    hook: UserNotificationHook,
    payload: String,
): RemoteHookDeliveryResult = invokeRemoteHook(owner, hook, payload).also { outcome ->
    when (outcome) {
        RemoteHookDeliveryResult.Completed -> Unit
        is RemoteHookDeliveryResult.FailedNotSent ->
            hookDispatcherLogger.warn { "Remote notification ${hook.remoteFailureDiagnostic(outcome.diagnostic)}" }
        is RemoteHookDeliveryResult.FailedConfirmed ->
            hookDispatcherLogger.warn { "Remote notification ${hook.remoteFailureDiagnostic(outcome.diagnostic)}" }
        is RemoteHookDeliveryResult.OutcomeUnknown ->
            hookDispatcherLogger.warn { "Remote notification (unknown outcome) ${hook.remoteFailureDiagnostic(outcome.diagnostic)}" }
    }
}
