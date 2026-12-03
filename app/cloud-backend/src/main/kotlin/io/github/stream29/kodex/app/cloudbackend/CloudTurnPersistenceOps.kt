@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AgentResumeNotAdmittedException
import io.github.stream29.kodex.agentruntime.contract.ConcurrentAgentRuntimeResumeException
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
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.TurnAgentSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select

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

internal suspend fun handleCloudTurnWakeup(
    agentId: AgentId,
    database: PostgresDatabase,
    turnStore: TurnStore,
    sessionRepository: KodexSessionRepository,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
) {
    val record = sessionRepository.getAgentRecord(agentId) ?: return
    if (record.parentAgentId != null && record.completed) return
    if (turnStore.getTurnState(agentId) != null) return

    val snapshot = inspectPostgresAgentSnapshot(database, agentId, dispatcher) ?: return
    val controls = turnStore.listControls(agentId)
    if (!snapshot.hasNonAwaitPending && controls.isEmpty() && snapshot.isLegallyParked) {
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
