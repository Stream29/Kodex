@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AgentResumeNotAdmittedException
import io.github.stream29.kodex.agentruntime.contract.ConcurrentAgentRuntimeResumeException
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.correlatedLatestCommitIndexExpression
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.core.TurnAgentSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select

private val turnPersistenceLogger = KotlinLogging.logger {}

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
    if (isCompletedChild) {
        val frontier = readCloudAgentFrontier(database, dispatcher, agentId) ?: return null
        return TurnAgentSnapshot(
            frontier = frontier,
            hasNonAwaitPending = false,
            hasOnlyAwaitPending = false,
            isLegallyParked = true,
            pendingCalls = emptyList(),
            isCompletedChild = true,
        )
    }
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
    val pendingRecords = storage.getUnstableAtOrNull(frontier.latestIndex).orEmpty()
    val pendingCalls = pendingRecords.filterIsInstance<PendingToolCall>()
    val hasNonAwaitPending = pendingRecords.any { it !is PendingAwait }
    val hasOnlyAwaitPending = pendingRecords.isNotEmpty() && !hasNonAwaitPending
    val isLegallyParked = when {
        hasNonAwaitPending -> false
        hasOnlyAwaitPending -> true
        else -> {
            val lastType = storage.getLastCommitsIn(0..frontier.latestIndex, AgentCommitType.StatePhaseCommitTypes, limit = 1)
                .lastOrNull()
                ?.commit
                ?.commitType
            // Commentary is committed mid-stream; only TurnTerminalTypes (Final / TurnAborted) prove the turn finished.
            lastType == null || lastType in AgentCommitType.TurnTerminalTypes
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

internal suspend fun handleCloudTurnWakeup(
    agentId: AgentId,
    turnStore: TurnStore,
    sessionRepository: KodexSessionRepository,
    turnScope: CoroutineScope,
    configureControlExecutor: (KodexAgentSession) -> Unit = {},
) {
    try {
        val session = prepareCloudTurnWakeup(agentId, turnStore, sessionRepository, configureControlExecutor) ?: return
        val handoff = CompletableDeferred<Unit>()
        val turn = turnScope.async(CoroutineName("cloud-turn-agent-${agentId.value}")) {
            session.runtime.drainControls(onLeaseAcquired = { handoff.complete(Unit) })
        }
        turn.invokeOnCompletion { failure ->
            if (failure == null || failure is TurnAlreadyActiveException ||
                failure is ConcurrentAgentRuntimeResumeException || failure is AgentResumeNotAdmittedException
            ) {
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

private suspend fun prepareCloudTurnWakeup(
    agentId: AgentId,
    turnStore: TurnStore,
    sessionRepository: KodexSessionRepository,
    configureControlExecutor: (KodexAgentSession) -> Unit,
): KodexAgentSession? {
    val record = sessionRepository.getAgentRecord(agentId) ?: return null
    if (record.parentAgentId != null && record.completed) {
        turnStore.discardTerminalWorkIfIdle(agentId)
        return null
    }
    turnStore.clearPendingWakeup(agentId)
    if (turnStore.getTurnState(agentId) != null) return null

    // Wakeups are notifications, not commands; Stop's settlement queue may be the only work.
    if (!turnStore.hasPendingControls(agentId)) return null

    val session = sessionRepository.openAgent(agentId) ?: return null
    configureControlExecutor(session)
    val localTurn = session.runtime.runningTurn.value
    if (localTurn != null && session.runtime.acquiredTurnId(localTurn) != null &&
        turnStore.getTurnState(agentId) == null
    ) {
        // A release wakeup can arrive before the previous job clears its local slot.
        session.runtime.runningTurn.first { it !== localTurn }
        if (turnStore.getTurnState(agentId) != null || !turnStore.hasPendingControls(agentId)) return null
    }
    if (session.runtime.runningTurn.value != null) return null
    (session.storage as? PostgresAgentStorage)?.refreshObservableState()
    if (session.runtime.runningTurn.value == null) {
        session.runtime.modify {}
    }
    return session
}
