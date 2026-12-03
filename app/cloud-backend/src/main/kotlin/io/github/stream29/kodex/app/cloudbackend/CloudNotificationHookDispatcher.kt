package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.shellclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.ShellProcessCommand
import io.github.stream29.kodex.utils.shellclient.default
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.time.Duration.Companion.seconds

private val hookDispatcherLogger = KotlinLogging.logger {}
private const val NotificationHookQueueCapacity: Int = 64
private val LocalHookTimeout = 10.seconds

private data class QueuedNotificationHook(
    val notification: Notification,
    val environmentId: String,
    val workingDirectory: String,
    val capturedCacheNonce: Long?,
)

/**
 * In-process bounded notification hook dispatcher registered before server readiness (§2.3.4).
 *
 * - Decouples slow notification hook execution from RPC notification fanout via a bounded
 *   `DROP_OLDEST` channel.
 * - Carries root/agent ID, event identity, bound environment, and `cwd`.
 * - Drops stale queued items after session deletion or history revert.
 * - Executes `"local"` hooks on the backend host (non-login, non-TTY, no `AgentCli` credentials)
 *   and remote hooks on the bound Environment Agent via [EnvironmentOperation.InvokeEnvironmentHook]
 *   (non-login, non-TTY, no replay, no `AgentCli` credentials).
 */
internal class CloudNotificationHookDispatcher(
    parentScope: CoroutineScope,
    private val notifications: Flow<Notification>,
    private val hooksProvider: () -> List<NotificationHook>,
    private val database: PostgresDatabase,
    private val sessionRepository: KodexSessionRepository,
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
                val metadata = runCatching { captureEventMetadata(notification.agentId) }.getOrNull() ?: return@collect
                queue.trySend(
                    QueuedNotificationHook(
                        notification = notification,
                        environmentId = metadata.environmentId,
                        workingDirectory = metadata.workingDirectory,
                        capturedCacheNonce = metadata.cacheNonce,
                    ),
                )
            }
        }

        dispatcherScope.launch(CoroutineName("cloud-notification-hook-worker")) {
            val localShellScope = supervisorChildScope()
            val localShell = localShellScope.ShellClient()
            try {
                for (item in queue) {
                    val selected = hooksProvider().filter { item.notification.hookType in it.types }
                    if (selected.isEmpty()) continue
                    val stillValid = runCatching { isQueuedItemStillValid(item) }.getOrDefault(false)
                    if (!stillValid) continue
                    val payloadJson = Json.encodeToString(Notification.serializer(), item.notification)
                    for (hook in selected) {
                        try {
                            if (item.environmentId == DefaultSessionEnvironmentId) {
                                executeLocalHook(localShell, hook, item.workingDirectory, payloadJson)
                            } else {
                                executeRemoteHook(item.environmentId, hook, item.workingDirectory, payloadJson)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            hookDispatcherLogger.warn(failure) {
                                "Notification hook '${hook.name}' failed for env='${item.environmentId}' agent=${item.notification.agentId}."
                            }
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    runCatching<Unit> { localShell.close() }
                    localShellScope.cancelAndJoin()
                }
            }
        }
    }

    suspend fun closeAndJoin() {
        queue.close()
        dispatcherScope.cancelAndJoin()
    }

    private data class EventMetadata(
        val environmentId: String,
        val workingDirectory: String,
        val cacheNonce: Long?,
    )

    private suspend fun captureEventMetadata(agentId: AgentId): EventMetadata? {
        val envId = sessionRepository.getSessionEnvironmentId(agentId)?.trim()?.takeIf(String::isNotEmpty)
            ?: return null
        val (cwd, cacheNonce) = database.suspendTransaction(database.ioDispatcher) {
            val nonce = AgentsTable
                .select(AgentsTable.cacheNonce)
                .where { AgentsTable.agentId eq agentId.value }
                .limit(1)
                .singleOrNull()
                ?.get(AgentsTable.cacheNonce)
                ?: return@suspendTransaction null
            val latestSettingsPayload = AgentCommitsTable
                .select(AgentCommitsTable.payloadJson)
                .where {
                    (AgentCommitsTable.agentId eq agentId.value) and
                        (AgentCommitsTable.type eq AgentCommitType.SettingsSnapshot.name)
                }
                .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
                .limit(1)
                .singleOrNull()
                ?.get(AgentCommitsTable.payloadJson)
            val resolvedCwd = latestSettingsPayload?.let { payload ->
                runCatching {
                    (AgentCommitType.SettingsSnapshot.decodePayloadJson(payload) as? KodexAgentSettings)?.cwd
                }.getOrNull()
            } ?: "."
            resolvedCwd to nonce
        } ?: return null
        return EventMetadata(
            environmentId = envId,
            workingDirectory = cwd,
            cacheNonce = cacheNonce,
        )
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

    private suspend fun executeLocalHook(
        shellClient: ShellClient,
        hook: NotificationHook,
        workingDirectory: String,
        payloadJson: String,
    ) {
        var process: ProcessSession? = null
        try {
            withTimeout(LocalHookTimeout) {
                val started = shellClient.start(
                    ShellProcessCommand(
                        command = hook.command,
                        workingDirectory = Path(workingDirectory),
                        shell = Shell.default,
                        login = false,
                        tty = false,
                        environment = emptyMap(),
                    ),
                ).also { process = it }
                started.stdin.send(payloadJson)
                started.stdin.close()
                val code = started.exitCode.await()
                if (code != 0) {
                    hookDispatcherLogger.warn {
                        "Local notification hook '${hook.name}' exited with code $code."
                    }
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            hookDispatcherLogger.warn(timeout) {
                "Local notification hook '${hook.name}' timed out after ${LocalHookTimeout.inWholeSeconds}s."
            }
        } finally {
            withContext(NonCancellable) {
                process?.let { started ->
                    runCatching { started.close() }
                    runCatching { started.exitCode.await() }
                }
            }
        }
    }

    private suspend fun executeRemoteHook(
        environmentId: String,
        hook: NotificationHook,
        workingDirectory: String,
        payloadJson: String,
    ) {
        val gateway = RemoteEnvironmentExecutionGateway(
            hub = hub,
            environmentId = EnvironmentId(environmentId),
            agentId = null, // Never issue or inject AgentCli credentials for hooks.
        )
        val result = gateway.invokeEnvironmentHook(
            EnvironmentOperation.InvokeEnvironmentHook(
                hookName = hook.name,
                command = hook.command,
                workingDirectory = workingDirectory,
                payloadJson = payloadJson,
            ),
        )
        if (result is RemoteExecutionResult.Failure) {
            hookDispatcherLogger.warn {
                "Remote notification hook '${hook.name}' failed on env='$environmentId': ${result.agentFacingMessage}"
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
