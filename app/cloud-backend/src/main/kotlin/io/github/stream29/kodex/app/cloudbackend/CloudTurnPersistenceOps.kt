package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.correlatedLatestCommitIndexExpression
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.WakeupOutboxEntry
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.TurnAgentSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select

private val turnPersistenceLogger = KotlinLogging.logger {}

/** Relay both transactional outbox payloads into the existing idempotent turn queue. */
internal suspend fun deliverCloudEventWakeup(
    entry: WakeupOutboxEntry,
    turnStore: TurnStore,
    sessions: KodexSessionRepository,
) {
    val payload = entry.payload as JsonObject
    val pendingCallId = payload["pendingCallId"]?.jsonPrimitive?.content
    val control = if (pendingCallId == null) {
        TurnControlJson.decodeFromJsonElement(TurnControl.serializer(), payload)
    } else {
        val epoch = RevertClock(payload.getValue("epoch").jsonPrimitive.long)
        val storage = sessions.getAgentStorage(entry.agentId) ?: return
        val frontier = storage.currentMainTrackFrontier()
        if (frontier.revertClock != epoch) return
        val awaiting = storage.getStateAt(epoch, frontier.mainTrackIndex) as? AgentState.AwaitPending ?: return
        if (awaiting.events.none { it.callId == pendingCallId }) return
        // The runner rechecks the durable select winner before taking a control. The empty
        // Steer wakes it without admitting an input or acting as a manual Resume.
        TurnControl.Steer(entry.commandId, epoch, emptyList())
    }
    check(control.commandId == entry.commandId) { "Outbox control identity does not match its row." }
    check(turnStore.enqueueControl(entry.agentId, control) == ControlAdmission.Accepted) {
        "Conflicting wakeup outbox command ${entry.commandId}."
    }
}

internal suspend fun readCloudAgentFrontier(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    agentId: AgentId,
): TimelineHead? {
    val latestExpr = correlatedLatestCommitIndexExpression()
    return database.suspendTransaction(dispatcher) {
        val row = AgentsTable
            .select(AgentsTable.cacheNonce, latestExpr)
            .where { AgentsTable.agentId eq agentId.value }
            .singleOrNull() ?: return@suspendTransaction null
        TimelineHead(
            revertClock = RevertClock(row[AgentsTable.cacheNonce]),
            headIndex = row[latestExpr] ?: -1,
        )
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
    val isCompletedChild = database.suspendTransaction(dispatcher) {
        val row = AgentsTable
            .select(AgentsTable.parentAgentId, AgentsTable.completed)
            .where { AgentsTable.agentId eq agentId.value }
            .singleOrNull() ?: return@suspendTransaction null
        row[AgentsTable.parentAgentId] != null && row[AgentsTable.completed]
    } ?: return null
    val (storage, frontier) = try {
        val storage = PostgresAgentStorage.open(database = database, agentId = agentId, dispatcher = dispatcher)
        storage to storage.currentMainTrackFrontier()
    } catch (_: NoSuchElementException) {
        // The Agent can be deleted after the metadata read.
        return null
    }
    val isLegallyParked = when (storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)) {
        AgentState.Empty, AgentState.AssistantFinal, is AgentState.AwaitPending, AgentState.Compacted -> true
        AgentState.UserMessage, AgentState.AssistantCommentary, is AgentState.ToolPending, AgentState.ToolCompleted -> false
    }
    return TurnAgentSnapshot(
        frontier = frontier,
        isLegallyParked = isLegallyParked,
        isCompletedChild = isCompletedChild,
    )
}

internal suspend fun handleCloudTurnWakeup(
    agentId: AgentId,
    turnStore: TurnStore,
    sessionRepository: KodexSessionRepository,
    turnScope: CoroutineScope,
    configureControlExecutor: (KodexAgentSession) -> Unit = {},
) {
    try {
        turnStore.clearPendingWakeup(agentId)
        if (turnStore.getTurnState(agentId) != TurnState.NotActive) return
        // A wakeup is a notification, not an implicit Resume.
        if (turnStore.listControlsWithVersion(agentId).commands.isEmpty()) return
        val runtime = if (sessionRepository is PostgresKodexSessionRepository) {
            sessionRepository.newRuntime(agentId)
        } else {
            sessionRepository.openAgent(agentId)?.also(configureControlExecutor)?.runtime
        } ?: return
        val handoff = CompletableDeferred<Unit>()
        val turn = turnScope.async(CoroutineName("cloud-turn-agent-${agentId.value}")) {
            runtime.drainControls(onLeaseAcquired = { handoff.complete(Unit) })
        }
        turn.invokeOnCompletion { failure ->
            if (failure == null || failure is TurnAlreadyActiveException) {
                handoff.complete(Unit)
            } else if (!handoff.completeExceptionally(failure) && failure !is CancellationException) {
                // The lease now owns recovery; a turn failure cannot change the wakeup disposition.
                turnPersistenceLogger.warn(failure) { "Wakeup-driven Turn failed after lease handoff for agent=${agentId.value}." }
            }
        }
        handoff.await()
    } catch (cancellation: CancellationException) {
        currentCoroutineContext().ensureActive()
        // The worker treats cancellation as business Stop. Before handoff, leave the wakeup pending instead.
        throw IllegalStateException("Wakeup cancelled before lease handoff for agent=${agentId.value}.", cancellation)
    }
}
