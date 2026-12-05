package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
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
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select

private val hookDispatcherLogger = KotlinLogging.logger {}
private const val NotificationHookQueueCapacity: Int = 64

private data class QueuedNotificationHook(
    val notification: Notification,
    val capturedCacheNonce: Long?,
)

/**
 * In-process bounded notification hook dispatcher registered before server readiness (§2.3.4).
 *
 * - Decouples slow notification hook execution from RPC notification fanout via a bounded
 *   `DROP_OLDEST` channel.
 * - Drops stale queued items after session deletion or history revert.
 * - Executes each matching hook on its explicitly bound client-agent ([NotificationHook.environmentId])
 *   via [EnvironmentOperation.InvokeEnvironmentHook] (non-login, non-TTY, no replay, no `AgentCli` credentials).
 */
internal class CloudNotificationHookDispatcher(
    parentScope: CoroutineScope,
    private val notifications: Flow<Notification>,
    private val hooksProvider: () -> List<NotificationHook>,
    private val database: PostgresDatabase,
    private val hub: EnvironmentConnectionHub,
) {
    private val dispatcherScope: CoroutineScope = parentScope.supervisorChildScope()
    private val queue: Channel<QueuedNotificationHook> = Channel(
        capacity = NotificationHookQueueCapacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    fun start() {
        // Subscribe UNDISPATCHED so registration completes before server publishes Ready.
        dispatcherScope.launch(
            context = CoroutineName("cloud-notification-hook-collector"),
            start = CoroutineStart.UNDISPATCHED,
        ) {
            notifications.collect { notification ->
                val matchingHooks = hooksProvider().filter { notification.hookType in it.types }
                if (matchingHooks.isEmpty()) return@collect
                val cacheNonce = runCatching { captureCacheNonce(notification.agentId) }.getOrNull() ?: return@collect
                queue.trySend(
                    QueuedNotificationHook(
                        notification = notification,
                        capturedCacheNonce = cacheNonce,
                    ),
                )
            }
        }

        dispatcherScope.launch(CoroutineName("cloud-notification-hook-worker")) {
            for (item in queue) {
                val selected = hooksProvider().filter { item.notification.hookType in it.types }
                if (selected.isEmpty()) continue
                val stillValid = runCatching { isQueuedItemStillValid(item) }.getOrDefault(false)
                if (!stillValid) continue
                val payloadJson = Json.encodeToString(Notification.serializer(), item.notification)
                for (hook in selected) {
                    try {
                        executeRemoteHook(hook, payloadJson)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        hookDispatcherLogger.warn(failure) {
                            "Notification hook '${hook.name}' failed for env='${hook.environmentId}' agent=${item.notification.agentId}."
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

    private suspend fun captureCacheNonce(agentId: AgentId): Long? =
        database.suspendTransaction(database.ioDispatcher) {
            AgentsTable
                .select(AgentsTable.cacheNonce)
                .where { AgentsTable.agentId eq agentId.value }
                .limit(1)
                .singleOrNull()
                ?.get(AgentsTable.cacheNonce)
        }

    private suspend fun isQueuedItemStillValid(item: QueuedNotificationHook): Boolean {
        val agentId = item.notification.agentId
        return database.suspendTransaction(database.ioDispatcher) {
            val currentNonce = AgentsTable
                .select(AgentsTable.cacheNonce)
                .where { AgentsTable.agentId eq agentId.value }
                .limit(1)
                .singleOrNull()
                ?.get(AgentsTable.cacheNonce)
                ?: return@suspendTransaction false

            // Drop stale queued items after history revert (cache_nonce bumped).
            if (item.capturedCacheNonce != null && currentNonce != item.capturedCacheNonce) {
                return@suspendTransaction false
            }

            when (val notification = item.notification) {
                is Notification.AskUserCreated -> {
                    val latestAskPayload = AgentCommitsTable
                        .select(AgentCommitsTable.payloadJson)
                        .where {
                            (AgentCommitsTable.agentId eq agentId.value) and
                                (AgentCommitsTable.type eq AgentCommitType.AskUserSnapshot.name)
                        }
                        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
                        .limit(1)
                        .singleOrNull()
                        ?.get(AgentCommitsTable.payloadJson)
                        ?: return@suspendTransaction false
                    val snapshot = runCatching {
                        AgentCommitType.AskUserSnapshot.decodePayloadJson(latestAskPayload) as? AskUserSnapshot
                    }.getOrNull() ?: return@suspendTransaction false
                    snapshot.entries.any { it.askId == notification.entry.askId }
                }
                is Notification.Stop.AssistantMessage -> {
                    AgentCommitsTable
                        .select(AgentCommitsTable.commitIndex)
                        .where {
                            (AgentCommitsTable.agentId eq agentId.value) and
                                (AgentCommitsTable.type eq AgentCommitType.AssistantMessageFinal.name)
                        }
                        .limit(1)
                        .any() || AgentCommitsTable
                        .select(AgentCommitsTable.commitIndex)
                        .where {
                            (AgentCommitsTable.agentId eq agentId.value) and
                                (AgentCommitsTable.type eq AgentCommitType.AssistantMessageCommentary.name)
                        }
                        .limit(1)
                        .any()
                }
                is Notification.Stop.UnhandledError -> true
            }
        }
    }

    private suspend fun executeRemoteHook(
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
                "Remote notification hook '${hook.name}' failed on env='${hook.environmentId}': ${result.agentFacingMessage}"
            }
        }
    }
}

private val Notification.hookType: NotificationHookType
    get() = when (this) {
        is Notification.Stop.AssistantMessage -> NotificationHookType.StopAssistantMessage
        is Notification.AskUserCreated -> NotificationHookType.AskUserCreated
        is Notification.Stop.UnhandledError -> NotificationHookType.StopUnhandledError
    }
