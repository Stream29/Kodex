package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

private val hookDispatcherLogger = KotlinLogging.logger {}
private const val NotificationHookQueueCapacity: Int = 64

/**
 * Live edges supplied by the stateless Turn/AskUser producers, not reconstructed from historical
 * rows. The producer provides the generation in which the event occurred, not the generation
 * observed later at dispatch. Turn completion names the exact assistant record, not just a group.
 */
internal sealed interface CloudNotificationHookEvent {
    val agentId: AgentId
    val revertClock: RevertClock

    data class TurnCompleted(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        val commitIndex: Int,
        val ordinal: Int,
    ) : CloudNotificationHookEvent

    data class AskUserCreated(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        val askId: AskId,
    ) : CloudNotificationHookEvent

    /** Live failure from AgentEventBus's control submission error stream. */
    data class TurnFailed(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        val error: TurnError,
    ) : CloudNotificationHookEvent
}

internal suspend fun Notification.toCloudAskHookEvent(agents: AgentReadService): CloudNotificationHookEvent? {
    if (this !is Notification.AskUserCreated) return null
    val storage = agents.getAgentStorage(agentId) ?: return null
    val head = storage.currentHead()
    if (head.headIndex < 0 || storage.getAskUsersAt(head.headIndex).none { it == entry }) return null
    return CloudNotificationHookEvent.AskUserCreated(agentId, head.revertClock, entry.askId)
}

private val CloudNotificationHookEvent.hookType: NotificationHookType
    get() = when (this) {
        is CloudNotificationHookEvent.TurnCompleted -> NotificationHookType.StopAssistantMessage
        is CloudNotificationHookEvent.AskUserCreated -> NotificationHookType.AskUserCreated
        is CloudNotificationHookEvent.TurnFailed -> NotificationHookType.StopUnhandledError
    }

/**
 * In-process bounded notification hook dispatcher registered before server readiness (§2.3.4).
 *
 * - Decouples slow notification hook execution from live domain event fanout via a bounded
 *   `DROP_OLDEST` channel.
 * - Drops stale queued items after session deletion or history revert.
 * - Executes each matching hook on its explicitly bound client-agent ([NotificationHook.environmentId])
 *   via [EnvironmentOperation.InvokeEnvironmentHook] (non-login, non-TTY, no replay, no `AgentCli` credentials).
 */
internal class CloudNotificationHookDispatcher(
    parentScope: CoroutineScope,
    private val events: Flow<CloudNotificationHookEvent>,
    private val hooksProvider: () -> List<NotificationHook>,
    private val agents: AgentReadService,
    private val executeHook: suspend (NotificationHook, String) -> Unit,
) {
    constructor(
        parentScope: CoroutineScope,
        events: Flow<CloudNotificationHookEvent>,
        hooksProvider: () -> List<NotificationHook>,
        agents: AgentReadService,
        hub: EnvironmentConnectionHub,
    ) : this(parentScope, events, hooksProvider, agents, { hook, payload ->
        executeRemoteHook(hub, hook, payload)
    })

    private val dispatcherScope: CoroutineScope = parentScope.supervisorChildScope()
    private val queue: Channel<CloudNotificationHookEvent> = Channel(
        capacity = NotificationHookQueueCapacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    fun start() {
        // Subscribe UNDISPATCHED so registration completes before server publishes Ready.
        dispatcherScope.launch(
            context = CoroutineName("cloud-notification-hook-collector"),
            start = CoroutineStart.UNDISPATCHED,
        ) {
            events.collect { event ->
                // Unmatched events must not evict queued work. Re-select on dispatch so removed hooks do not run.
                if (hooksProvider().any { event.hookType in it.types }) queue.trySend(event)
            }
        }

        dispatcherScope.launch(CoroutineName("cloud-notification-hook-worker")) {
            for (event in queue) {
                val selected = hooksProvider().filter { event.hookType in it.types }
                if (selected.isEmpty()) continue
                val notification = try {
                    resolveNotification(event)
                } catch (_: RevertClockMismatchException) {
                    null // The queued event belongs to discarded history.
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    hookDispatcherLogger.warn(failure.forDiagnosticLog()) { "Could not resolve notification hook event for agent=${event.agentId}." }
                    null
                } ?: continue
                val payloadJson = Json.encodeToString(Notification.serializer(), notification)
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
    }

    suspend fun closeAndJoin() {
        queue.close()
        dispatcherScope.cancelAndJoin()
    }

    private suspend fun resolveNotification(event: CloudNotificationHookEvent): Notification? {
        val agentId = event.agentId
        val rootId = agents.getAgentRecord(agentId)?.rootAgentId ?: return null
        val storage = agents.getAgentStorage(agentId) ?: return null
        return when (event) {
            is CloudNotificationHookEvent.TurnCompleted -> {
                val message = storage.getCommitExact(event.commitIndex, expectedRevertClock = event.revertClock)
                    .firstOrNull { it.ordinal == event.ordinal }?.commit as? StableAssistantMessage ?: return null
                Notification.Stop.AssistantMessage(rootId, message, agentId)
            }
            is CloudNotificationHookEvent.AskUserCreated -> {
                val snapshot = storage.getLastCommitsIn(
                    0..Int.MAX_VALUE,
                    AgentCommitType.AskUserTypes,
                    limit = 1,
                    expectedRevertClock = event.revertClock,
                ).lastOrNull()?.commit as? AskUserSnapshot ?: return null
                val entry = snapshot.entries.firstOrNull { it.askId == event.askId && it.answer == null } ?: return null
                Notification.AskUserCreated(rootId, entry, agentId)
            }
            is CloudNotificationHookEvent.TurnFailed -> {
                if (storage.currentHead().revertClock != event.revertClock) return null
                Notification.Stop.UnhandledError(rootId, event.error.message, agentId)
            }
        }
    }
}

private suspend fun executeRemoteHook(
    hub: EnvironmentConnectionHub,
    hook: NotificationHook,
    payloadJson: String,
) {
    val gateway = RemoteEnvironmentExecutionGateway(
        hub = hub,
        environmentId = EnvironmentId(hook.environmentId),
        agentId = null, // Never issue or inject AgentCli credentials for hooks.
    )
    val result = gateway.invokeEnvironmentHook(
        EnvironmentOperation.InvokeEnvironmentHook(
            hookName = hook.name,
            command = hook.command,
            payloadJson = payloadJson,
        ),
    )
    if (result is RemoteExecutionResult.Failure) {
        hookDispatcherLogger.warn {
            "Remote notification hook '${hook.name}' failed on env='${hook.environmentId}': ${result.agentFacingMessage.protectDiagnosticCredentials().singleLineDiagnostic()}"
        }
    }
}
