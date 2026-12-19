package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicLong

private val hookDispatcherLogger = KotlinLogging.logger {}
internal const val NotificationHookQueueCapacity: Int = 64

/**
 * Live edges supplied directly by the Turn/AskUser producers at commit/release points rather than
 * reconstructed by reverse-querying durable rows on every head update.
 */
internal sealed interface CloudNotificationHookEvent {
    val agentId: AgentId
    val revertClock: RevertClock
    val isTerminal: Boolean

    data class TurnCompleted(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        val commitIndex: Int,
        val ordinal: Int,
        val message: StableAssistantMessage? = null,
    ) : CloudNotificationHookEvent {
        override val isTerminal: Boolean get() = true
    }

    data class AskUserCreated(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        val askId: AskId,
        val entry: AskUserEntry? = null,
    ) : CloudNotificationHookEvent {
        override val isTerminal: Boolean get() = false
    }

    /** Live failure from turn execution. */
    data class TurnFailed(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        val error: TurnError,
    ) : CloudNotificationHookEvent {
        override val isTerminal: Boolean get() = true
    }
}

internal suspend fun Notification.toCloudAskHookEvent(agents: AgentReadService): CloudNotificationHookEvent? {
    if (this !is Notification.AskUserCreated) return null
    val storage = agents.getAgentStorage(agentId) ?: return null
    val head = storage.currentHead()
    if (head.headIndex < 0 || storage.getAskUsersAt(head.headIndex).none { it == entry }) return null
    return CloudNotificationHookEvent.AskUserCreated(agentId, head.revertClock, entry.askId, entry)
}

private val CloudNotificationHookEvent.hookType: NotificationHookType
    get() = when (this) {
        is CloudNotificationHookEvent.TurnCompleted -> NotificationHookType.StopAssistantMessage
        is CloudNotificationHookEvent.AskUserCreated -> NotificationHookType.AskUserCreated
        is CloudNotificationHookEvent.TurnFailed -> NotificationHookType.StopUnhandledError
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
    private val events: Flow<CloudNotificationHookEvent>? = null,
    private val notifications: Flow<Notification>? = null,
    private val queueCapacity: Int = NotificationHookQueueCapacity,
    private val executeHook: suspend (NotificationHook, String) -> Unit,
) {
    constructor(
        parentScope: CoroutineScope,
        events: Flow<CloudNotificationHookEvent>,
        hooksProvider: () -> List<NotificationHook>,
        agents: AgentReadService,
        queueCapacity: Int = NotificationHookQueueCapacity,
        executeHook: suspend (NotificationHook, String) -> Unit,
    ) : this(
        parentScope = parentScope,
        hooksProvider = hooksProvider,
        agents = agents,
        events = events,
        notifications = null,
        queueCapacity = queueCapacity,
        executeHook = executeHook,
    )

    constructor(
        parentScope: CoroutineScope,
        hooksProvider: () -> List<NotificationHook>,
        agents: AgentReadService,
        hub: EnvironmentConnectionHub,
        notifications: Flow<Notification>? = null,
        queueCapacity: Int = NotificationHookQueueCapacity,
    ) : this(
        parentScope = parentScope,
        hooksProvider = hooksProvider,
        agents = agents,
        events = null,
        notifications = notifications,
        queueCapacity = queueCapacity,
        executeHook = { hook, payload -> executeRemoteHook(hub, hook, payload) },
    )

    init {
        require(queueCapacity > 0) { "queueCapacity must be positive, got $queueCapacity." }
    }

    private val dispatcherScope: CoroutineScope = parentScope.supervisorChildScope()
    private val queueLock = Any()
    private val pending = ArrayDeque<CloudNotificationHookEvent>(queueCapacity)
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
    fun submit(event: CloudNotificationHookEvent): Boolean {
        if (closed) return false
        if (hooksProvider().none { event.hookType in it.types }) return false
        var dropped: CloudNotificationHookEvent? = null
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
        events?.let { source ->
            // Subscribe UNDISPATCHED so registration completes before server publishes Ready.
            dispatcherScope.launch(
                context = CoroutineName("cloud-notification-hook-collector"),
                start = CoroutineStart.UNDISPATCHED,
            ) {
                source.collect { event -> submit(event) }
            }
        }

        notifications?.let { source ->
            dispatcherScope.launch(
                context = CoroutineName("cloud-notification-hook-rpc-collector"),
                start = CoroutineStart.UNDISPATCHED,
            ) {
                source.collect { notice ->
                    if (notice !is Notification.AskUserCreated) return@collect
                    // Short-circuit with zero DB queries when no AskUserCreated hook is configured.
                    if (hooksProvider().none { NotificationHookType.AskUserCreated in it.types }) return@collect
                    val event = try {
                        notice.toCloudAskHookEvent(agents)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        hookDispatcherLogger.warn(failure.forDiagnosticLog()) {
                            "Could not project AskUser notification hook event for agent=${notice.agentId}."
                        }
                        null
                    } ?: return@collect
                    submit(event)
                }
            }
        }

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
                dispatchEvent(event)
            }
        }
    }

    suspend fun closeAndJoin() {
        synchronized(queueLock) { closed = true }
        signal.close()
        dispatcherScope.cancelAndJoin()
    }

    private suspend fun dispatchEvent(event: CloudNotificationHookEvent) {
        val selected = hooksProvider().filter { event.hookType in it.types }
        if (selected.isEmpty()) return
        val notification = try {
            resolveNotification(event)
        } catch (_: RevertClockMismatchException) {
            null // The queued event belongs to discarded history.
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            hookDispatcherLogger.warn(failure.forDiagnosticLog()) {
                "Could not resolve notification hook event for agent=${event.agentId}."
            }
            null
        } ?: return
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

    private suspend fun resolveNotification(event: CloudNotificationHookEvent): Notification? {
        val agentId = event.agentId
        val record = agents.getAgentRecord(agentId) ?: return null
        if (event is CloudNotificationHookEvent.AskUserCreated && record.parentAgentId != null) return null
        val rootId = record.rootAgentId
        val storage = agents.getAgentStorage(agentId) ?: return null
        return when (event) {
            is CloudNotificationHookEvent.TurnCompleted -> {
                val message = if (event.message != null) {
                    if (storage.currentHead().revertClock != event.revertClock) return null
                    event.message
                } else {
                    storage.getCommitExact(event.commitIndex, expectedRevertClock = event.revertClock)
                        .firstOrNull { it.ordinal == event.ordinal }?.commit as? StableAssistantMessage ?: return null
                }
                Notification.Stop.AssistantMessage(rootId, message, agentId)
            }
            is CloudNotificationHookEvent.AskUserCreated -> {
                val snapshot = storage.getLastCommitsIn(
                    0..Int.MAX_VALUE,
                    AgentCommitType.AskUserTypes,
                    limit = 1,
                    expectedRevertClock = event.revertClock,
                ).lastOrNull()?.commit as? AskUserSnapshot ?: return null
                val entry = snapshot.entries.firstOrNull { it.askId == event.askId && it.isPending } ?: return null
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
    val gateway = EnvironmentFileSystem(
        hub = hub.channel,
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
    if (result is RemoteExecutionResult.Failure) {
        hookDispatcherLogger.warn {
            "Remote notification hook '${hook.name}' failed on env='${hook.environmentId}': ${result.agentFacingMessage.protectDiagnosticCredentials().singleLineDiagnostic()}"
        }
    }
}

internal suspend fun CloudEnvironmentRuntimeBridge.reportFrontendError(unified: UnifiedSettingsStore, message: String?) {
    require(message == null || (message.length <= 8192 && message.encodeToByteArray().size <= 8192)) {
        "Frontend error message exceeds the permitted size"
    }
    val selected = unified.current.frontend.hooks.filter { NotificationHookType.StopUnhandledError in it.types }
    if (selected.isEmpty()) return
    val payloadJson = buildJsonObject {
        put("type", JsonPrimitive("unhandled_error"))
        put("message", message?.let(::JsonPrimitive) ?: JsonNull)
    }.toString()
    for (hook in selected) {
        try {
            invokeEnvironmentHook(hook, payloadJson)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            frontendHookLogger.warn(failure) {
                "Frontend error hook '${hook.name}' failed for env='${hook.environmentId}'."
            }
        }
    }
}

private val frontendHookLogger = KotlinLogging.logger {}
