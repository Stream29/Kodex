@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecProcessSession
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Creates an [AgentEventBus] backed by [repository], and starts watched terminal
 * exit observation in [repository]'s scope.
 *
 * When [turnStore] is provided, steer submissions route through [turnStore] + `kodex.turn.wakeups`
 * instead of opening a local session. [readControlStorage] supplies durable receipt queries
 * and [readTargetEpoch] supplies a direct frontier read for distributed hosts.
 */
public fun AgentEventBus(
    repository: KodexSessionRepository,
    turnStore: TurnStore? = null,
    readTargetEpoch: (suspend (AgentId) -> Long?)? = null,
    readControlStorage: (suspend (AgentId) -> KodexAgentStorage?)? = null,
    checkAdmission: () -> Unit = {},
): AgentEventBus =
    RepositoryAgentEventBus(
        repository = repository,
        controlSubmission = AgentControlSubmission(repository, turnStore, readControlStorage, readTargetEpoch, checkAdmission),
    ).also { bus ->
        bus.attachWatchedTerminalExitObserver()
    }

private class RepositoryAgentEventBus(
    private val repository: KodexSessionRepository,
    override val controlSubmission: AgentControlSubmission,
) : AgentEventBus {
    override suspend fun submitUserMessage(
        agentId: AgentId,
        content: List<ContentItem>,
    ) {
        if (content.isEmpty()) return
        controlSubmission.submitSteer(agentId, StableUserMessage(content))
    }

    override suspend fun submitUserMessage(session: KodexAgentSession, content: List<ContentItem>) {
        if (content.isEmpty()) return
        val id = requireNotNull(session.storage.agentId)
        require(repository.openSessions.value[id] === session) { "Agent $id owner changed." }
        controlSubmission.submitSteer(id, StableUserMessage(content))
    }

    override suspend fun recordSubagentCreation(parent: KodexAgentSession, event: StableSubagentCreatedEvent) {
        parent.runtime.recordSubagentCreation(event)
    }

    override suspend fun submitSubagentCompletion(parentAgentId: AgentId, childAgentId: AgentId) {
        controlSubmission.submitSteer(parentAgentId, StableSubagentCompletedEvent(childAgentId))
    }

    override suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
    ) {
        requireAgent(agentId).runtime.submitAskUserAnswer(askId, response)
    }

    override suspend fun submitScheduleTrigger(
        agentId: AgentId,
        scheduleId: Long,
        description: String,
    ) {
        controlSubmission.submitSteer(agentId, StableScheduleEvent(scheduleId, description))
    }

    override suspend fun submitAwaitDeadline(agentId: AgentId, expected: PendingAwaitDeadline) {
        repository.openForAwaitDeadline(agentId, expected)?.runtime?.requestAwaitDeadlineCheck(expected)?.join()
    }

    private suspend fun requireAgent(agentId: AgentId): KodexAgentSession =
        requireNotNull(repository.openAgent(agentId)) { "Agent $agentId does not exist." }

    fun attachWatchedTerminalExitObserver() {
        val watchers = mutableMapOf<AgentId, Pair<KodexAgentSession, Job>>()
        repository.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                repository.openSessions.collect { openByAgent ->
                    val removedIds = watchers.keys.filter { id -> openByAgent[id] !== watchers[id]?.first }
                    for (id in removedIds) {
                        watchers.remove(id)?.second?.cancel()
                    }
                    for ((agentId, session) in openByAgent) {
                        if (watchers[agentId]?.first === session) continue
                        val job = session.launch(start = CoroutineStart.UNDISPATCHED) {
                            observeSessionWatchedTerminals(session)
                        }
                        watchers[agentId] = session to job
                    }
                }
            } finally {
                watchers.values.forEach { (_, job) -> job.cancel() }
                watchers.clear()
            }
        }
    }

    private suspend fun observeSessionWatchedTerminals(session: KodexAgentSession) {
        val runtime = session.runtime

        combine(
            runtime.state,
            runtime.runningTurn,
            runtime.unifiedExecToolClient.activeSessions,
        ) { stateValue, runningTurn, activeSessions ->
            val awaitEvents = (stateValue as? KodexAgentStateValue.ToolPending)
                ?.events
                ?.takeIf { events -> events.all { it is PendingAwait } }
                ?.filterIsInstance<PendingAwait>()
                .orEmpty()
            WatchedAwaitSnapshot(
                awaitEvents = awaitEvents,
                parked = runningTurn == null && awaitEvents.isNotEmpty(),
                activeSessions = activeSessions,
            )
        }.flatMapLatest { snapshot ->
            if (!snapshot.parked) {
                flowOf(null)
            } else {
                val watched = buildMap {
                    for (pending in snapshot.awaitEvents) {
                        for (id in pending.arguments.legacyTerminalIds) if (id !in this) put(id, pending)
                    }
                }
                val missing = watched.entries.firstOrNull { (id, _) -> id !in snapshot.activeSessions }
                if (missing != null) {
                    flowOf(WatchedTerminalCheck(missing.value, missing.key))
                } else if (watched.isEmpty()) {
                    flowOf(null)
                } else {
                    combine(
                        watched.map { (id, pending) ->
                            val session = snapshot.activeSessions.getValue(id)
                            combine(session.exitCode, session.unavailableState) { exitCode, unavailable ->
                                if (exitCode != null || unavailable != null) {
                                    WatchedTerminalCheck(pending, id)
                                } else {
                                    null
                                }
                            }
                        },
                    ) { candidates ->
                        candidates.firstOrNull { it != null }
                    }
                }
            }
        }.collect { check ->
            if (check != null) {
                runtime.requestAwaitTerminalCheck(check.pending, check.terminalId).join()
            }
        }
    }
}

private data class WatchedAwaitSnapshot(
    val awaitEvents: List<PendingAwait>,
    val parked: Boolean,
    val activeSessions: Map<Int, UnifiedExecProcessSession>,
)

private data class WatchedTerminalCheck(
    val pending: PendingAwait,
    val terminalId: Int,
)
