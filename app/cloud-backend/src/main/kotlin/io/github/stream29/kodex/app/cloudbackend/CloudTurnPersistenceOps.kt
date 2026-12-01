@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agenteventbus.AgentNotificationSignal
import io.github.stream29.kodex.agenteventbus.BackendMqExchanges
import io.github.stream29.kodex.agenteventbus.BackendSignalKeys
import io.github.stream29.kodex.agentruntime.contract.AgentResumeNotAdmittedException
import io.github.stream29.kodex.agentruntime.contract.ConcurrentAgentRuntimeResumeException
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.answerAskUser
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.correlatedLatestCommitIndexExpression
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlReply
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.TurnAgentSnapshot
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.time.Clock
import kotlin.uuid.Uuid

private val turnPersistenceLogger = KotlinLogging.logger {}

private val InspectStateCommitTypes: Set<AgentCommitType> = setOf(
    AgentCommitType.UserMessage,
    AgentCommitType.AgentMessage,
    AgentCommitType.EventAskUser,
    AgentCommitType.EventSchedule,
    AgentCommitType.EventSubagentCompleted,
    AgentCommitType.EventTerminalExited,
    AgentCommitType.AssistantMessageCommentary,
    AgentCommitType.AssistantMessageFinal,
    AgentCommitType.ToolAwaitEvent,
    AgentCommitType.PlanUpdate,
    AgentCommitType.ToolCommandExecution,
    AgentCommitType.ToolPatch,
    AgentCommitType.ToolReadMedia,
    AgentCommitType.ToolInvalidCall,
    AgentCommitType.ToolServerSearch,
    AgentCommitType.ToolHostedWebSearch,
    AgentCommitType.ToolHostedImageGeneration,
    AgentCommitType.ToolJson,
    AgentCommitType.ToolText,
    AgentCommitType.ToolCustom,
)

internal suspend fun openDirectCloudStorage(
    database: PostgresDatabase,
    agentId: AgentId,
    dispatcher: CoroutineDispatcher,
    broker: MqBroker,
    requireAccess: () -> Unit,
): PostgresAgentStorage = PostgresAgentStorage.open(
    database = database,
    agentId = agentId,
    dispatcher = dispatcher,
    requireAccess = requireAccess,
    onHistoryChanged = { changedTypes ->
        tryPublishBroadcastSignal(broker, BackendSignalKeys.agentTimeline(agentId))
        if (changedTypes == null || AgentCommitType.UnstableSnapshot in changedTypes) {
            tryPublishBroadcastSignal(broker, BackendSignalKeys.agentAwaitDeadline(agentId))
        }
    },
    onSessionGroupsChanged = { changes ->
        if (changes.isNotEmpty()) {
            tryPublishBroadcastSignal(broker, BackendSignalKeys.SessionGroups)
        }
    },
)

private fun tryPublishBroadcastSignal(broker: MqBroker, routingKey: String) {
    try {
        broker.tryPublish(BackendMqExchanges.Broadcast, routingKey, byteArrayOf())
    } catch (_: Exception) {
        // Best-effort peer invalidation after PG commit.
    }
}

internal suspend fun projectCloudNotification(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    isStopping: () -> Boolean,
    signal: AgentNotificationSignal,
): Notification? = when (signal) {
    is AgentNotificationSignal.AskUserCreated -> {
        if (isStopping()) {
            null
        } else {
            val payload = database.suspendTransaction(dispatcher) {
                if (isStopping()) return@suspendTransaction null
                AgentCommitsTable
                    .innerJoin(AgentsTable, { agentId }, { agentId })
                    .select(AgentCommitsTable.payloadJson)
                    .where {
                        (AgentsTable.agentId eq signal.agentId.value) and
                            (AgentsTable.rootAgentId eq signal.rootAgentId.value) and
                            (AgentCommitsTable.type eq AgentCommitType.AskUserSnapshot.wireName)
                    }
                    .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
                    .limit(1)
                    .singleOrNull()
                    ?.get(AgentCommitsTable.payloadJson)
            }
            payload?.let { raw ->
                val snapshot = AgentCommitType.AskUserSnapshot.decodePayloadJson(raw) as AskUserSnapshot
                snapshot.entries.firstOrNull { it.askId == signal.askId }
                    ?.let { Notification.AskUserCreated(signal.rootAgentId, it, signal.agentId) }
            }
        }
    }

    is AgentNotificationSignal.StopAssistantMessage ->
        if (signal.commitIndex < 0 || isStopping()) {
            null
        } else {
            val rawRow = database.suspendTransaction(dispatcher) {
                if (isStopping()) return@suspendTransaction null
                AgentCommitsTable
                    .innerJoin(AgentsTable, { agentId }, { agentId })
                    .select(AgentCommitsTable.type, AgentCommitsTable.payloadJson)
                    .where {
                        (AgentsTable.agentId eq signal.agentId.value) and
                            (AgentsTable.rootAgentId eq signal.rootAgentId.value) and
                            (AgentCommitsTable.commitIndex eq signal.commitIndex) and
                            (AgentCommitsTable.type inList listOf(
                                AgentCommitType.AssistantMessageCommentary.wireName,
                                AgentCommitType.AssistantMessageFinal.wireName,
                            ))
                    }
                    .limit(1)
                    .singleOrNull()
                    ?.let { row -> row[AgentCommitsTable.type] to row[AgentCommitsTable.payloadJson] }
            }
            rawRow?.let { (wireType, payloadJson) ->
                val message = AgentCommitType.fromWireName(wireType)
                    .decodePayloadJson(payloadJson) as? StableAssistantMessage
                message?.let { Notification.Stop.AssistantMessage(signal.rootAgentId, it, signal.agentId) }
            }
        }

    is AgentNotificationSignal.StopUnhandledError ->
        Notification.Stop.UnhandledError(signal.rootAgentId, signal.message, signal.agentId)
}

internal suspend fun readCloudAgentFrontier(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    agentId: AgentId,
): StorageFrontier? {
    val latestExpr = correlatedLatestCommitIndexExpression()
    return database.suspendTransaction(dispatcher) {
        val row = AgentsTable
            .select(AgentsTable.cacheNonce, latestExpr)
            .where { AgentsTable.agentId eq agentId.value }
            .singleOrNull() ?: return@suspendTransaction null
        StorageFrontier(
            epoch = row[AgentsTable.cacheNonce],
            latestIndex = row[latestExpr] ?: -1,
        )
    }
}

internal suspend fun answerCloudAskUserDirect(
    storageFactory: suspend () -> PostgresAgentStorage,
    askId: AskId,
    response: RequestUserInputResponse,
    clock: Clock,
): Pair<AskUserEntry, StorageFrontier>? {
    val storage = try {
        storageFactory()
    } catch (_: NoSuchElementException) {
        return null
    }
    val answered = storage.answerAskUser(askId, response, clock.now())
    return answered to storage.currentFrontier()
}

internal suspend fun revertCloudHistoryDirect(
    storageFactory: suspend () -> PostgresAgentStorage,
    untilExclusive: Int,
    expectedCacheNonce: Long,
): Long? {
    val storage = try {
        storageFactory()
    } catch (_: NoSuchElementException) {
        return null
    }
    val latest = storage.latestIndex()
    require(untilExclusive > 0 && untilExclusive <= latest + 1) {
        "History boundary must retain initialization and lie within storage."
    }
    return try {
        storage.revertIfAt(expectedCacheNonce, untilExclusive)
    } catch (_: StorageFrontierMismatchException) {
        throw CacheNonceMismatch()
    }
}

/**
 * Performs a pure-read inspection of [agentId] directly against PostgreSQL without opening or
 * loading a resident session into memory. Returns `null` if [agentId] does not exist.
 */
public suspend fun inspectPostgresAgentSnapshot(
    database: PostgresDatabase,
    agentId: AgentId,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): TurnAgentSnapshot? {
    val storage = try {
        PostgresAgentStorage.open(database = database, agentId = agentId, dispatcher = dispatcher)
    } catch (_: NoSuchElementException) {
        return null
    }
    val frontier = storage.currentFrontier()
    if (frontier.latestIndex < 0) {
        return TurnAgentSnapshot(
            frontier = frontier,
            hasNonAwaitPending = false,
            hasOnlyAwaitPending = false,
            isLegallyParked = true,
            pendingCalls = emptyList(),
        )
    }
    val pendingCalls = storage.getUnstableAtOrNull(frontier.latestIndex)
        .orEmpty()
        .filterIsInstance<PendingToolCall>()
    val hasNonAwaitPending = pendingCalls.any { it !is PendingAwait }
    val hasOnlyAwaitPending = pendingCalls.isNotEmpty() && !hasNonAwaitPending
    val isLegallyParked = when {
        hasNonAwaitPending -> false
        hasOnlyAwaitPending -> true
        else -> {
            val lastType = storage.getLastCommitsIn(0..frontier.latestIndex, InspectStateCommitTypes, limit = 1)
                .lastOrNull()
                ?.commit
                ?.commitType
            lastType == null ||
                lastType == AgentCommitType.AssistantMessageFinal ||
                lastType == AgentCommitType.AssistantMessageCommentary
        }
    }
    return TurnAgentSnapshot(
        frontier = frontier,
        hasNonAwaitPending = hasNonAwaitPending,
        hasOnlyAwaitPending = hasOnlyAwaitPending,
        isLegallyParked = isLegallyParked,
        pendingCalls = pendingCalls,
    )
}

internal suspend fun clearPendingCallsInPostgres(
    database: PostgresDatabase,
    agentId: AgentId,
    reason: String,
    clock: Clock = Clock.System,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    storageFactory: (suspend () -> PostgresAgentStorage)? = null,
): Int? {
    val storage = try {
        storageFactory?.invoke() ?: PostgresAgentStorage.open(database = database, agentId = agentId, dispatcher = dispatcher)
    } catch (_: NoSuchElementException) {
        return null
    }
    val frontier = storage.currentFrontier()
    if (frontier.latestIndex < 0) return frontier.latestIndex
    val unstable = storage.getUnstableAtOrNull(frontier.latestIndex).orEmpty()
    val pendingCalls = unstable.filterIsInstance<PendingToolCall>()
    if (pendingCalls.isEmpty()) return frontier.latestIndex
    val remaining = unstable.filterNot { it is PendingToolCall }
    val commits = buildList<AgentCommit> {
        for (pending in pendingCalls) add(pending.toFailedToolEvent(reason))
        add(UnstableSnapshot(remaining))
    }
    return storage.commitIfAt(frontier, commits, clock.now())
}

internal suspend fun handleCloudTurnWakeup(
    agentId: AgentId,
    database: PostgresDatabase,
    turnStore: TurnStore,
    sessionRepository: KodexSessionRepository,
    clock: Clock = Clock.System,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
) {
    val record = sessionRepository.getAgentRecord(agentId) ?: return
    if (record.parentAgentId != null && record.completed) return
    if (turnStore.getTurnState(agentId).isActive) return

    val snapshot = inspectPostgresAgentSnapshot(database, agentId, dispatcher) ?: return
    val controls = turnStore.listControls(agentId)

    if (snapshot.hasNonAwaitPending) {
        val hasActionable = controls.any { envelope ->
            envelope.control is TurnControl.Resume ||
                envelope.control is TurnControl.ClearPending ||
                envelope.control is TurnControl.RevertTo
        }
        if (!hasActionable) return

        val recoveryTurnId = Uuid.generateV7().toString()
        try {
            turnStore.startTurn(
                agentId = agentId,
                turnId = recoveryTurnId,
                initialState = TurnState.ExecuteTool.Cancelling(
                    epoch = snapshot.frontier.epoch,
                    latestIndex = snapshot.frontier.latestIndex,
                ),
            )
        } catch (_: TurnAlreadyActiveException) {
            return
        }

        var shouldResumeAfterRecovery = false
        try {
            for (envelope in turnStore.listControls(agentId)) {
                when (val cmd = envelope.control) {
                    is TurnControl.RevertTo -> {
                        val storage = PostgresAgentStorage.open(database, agentId, dispatcher)
                        try {
                            val newEpoch = storage.revertIfAt(cmd.expectedEpoch, cmd.untilExclusive)
                            turnStore.removeControlMatching(agentId, envelope.raw)
                            turnStore.pruneControls(agentId, cmd.expectedEpoch)
                            if (cmd.replyNeeded) {
                                turnStore.publishCommandReply(
                                    cmd.commandId,
                                    TurnControlReply(ok = true, newEpoch = newEpoch, latestIndex = storage.latestIndex()),
                                )
                            }
                        } catch (e: StorageFrontierMismatchException) {
                            turnStore.removeControlMatching(agentId, envelope.raw)
                            if (cmd.replyNeeded) {
                                turnStore.publishCommandReply(
                                    cmd.commandId,
                                    TurnControlReply(ok = false, errorCode = "epoch_mismatch", errorMessage = e.message),
                                )
                            }
                        }
                    }

                    is TurnControl.ClearPending -> {
                        clearPendingCallsInPostgres(database, agentId, "clear pending", clock, dispatcher)
                        turnStore.removeControlMatching(agentId, envelope.raw)
                    }

                    is TurnControl.Resume -> {
                        clearPendingCallsInPostgres(database, agentId, "tool call cleared on resume", clock, dispatcher)
                        turnStore.removeControlMatching(agentId, envelope.raw)
                        shouldResumeAfterRecovery = true
                    }

                    else -> Unit
                }
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { turnStore.finishTurn(agentId, recoveryTurnId, force = true) }
            }
        }

        if (!shouldResumeAfterRecovery) return
    } else if (controls.isEmpty() && snapshot.isLegallyParked) {
        return
    }

    val session = sessionRepository.openAgent(agentId) ?: return
    if (session.runtime.runningTurn.value != null) return
    (session.storage as? PostgresAgentStorage)?.refreshObservableState()
    if (session.runtime.runningTurn.value == null) {
        runCatching { session.runtime.modify {} }
    }
    try {
        session.runtime.resume()
    } catch (_: TurnAlreadyActiveException) {
        // Another worker acquired the Turn lease concurrently.
    } catch (_: ConcurrentAgentRuntimeResumeException) {
        // Another Turn is already active locally or remotely.
    } catch (_: AgentResumeNotAdmittedException) {
        // Agent cannot resume in its current state.
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Throwable) {
        turnPersistenceLogger.warn(failure) { "Wakeup-driven Turn failed for agent=${agentId.value}." }
    }
}
