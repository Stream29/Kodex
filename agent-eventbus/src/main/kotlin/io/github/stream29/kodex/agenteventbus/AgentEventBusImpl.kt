@file:OptIn(ExperimentalCoroutinesApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentruntime.contract.submitUserMessage
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlInterruptMode
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.publishTurnWakeup
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecProcessSession
import io.github.stream29.kodex.utils.mq.MqBroker
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlin.uuid.Uuid

/**
 * Creates an [AgentEventBus] backed by [repository] and [broker], and starts watched terminal
 * exit observation in [repository]'s scope.
 *
 * When [turnStore] is provided, steer submissions route through [turnStore] + `kodex.turn.wakeups`
 * instead of opening a local session. Optional [readTargetEpoch] and [answerAskUser] hooks let
 * distributed hosts supply frontier epochs and direct database AskUser updates without opening a session.
 */
public fun AgentEventBus(
    repository: KodexSessionRepository,
    broker: MqBroker,
    turnStore: TurnStore? = null,
    readTargetEpoch: (suspend (AgentId) -> Long?)? = null,
    answerAskUser: (suspend (AgentId, AskId, RequestUserInputResponse) -> Pair<AskUserEntry, Long?>)? = null,
): AgentEventBus =
    RepositoryAgentEventBus(
        repository = repository,
        broker = broker,
        turnStore = turnStore,
        readTargetEpoch = readTargetEpoch,
        answerAskUser = answerAskUser,
    ).also { bus ->
        bus.attachWatchedTerminalExitObserver()
    }

private class RepositoryAgentEventBus(
    private val repository: KodexSessionRepository,
    override val broker: MqBroker,
    private val turnStore: TurnStore?,
    private val readTargetEpoch: (suspend (AgentId) -> Long?)?,
    private val answerAskUser: (suspend (AgentId, AskId, RequestUserInputResponse) -> Pair<AskUserEntry, Long?>)?,
) : AgentEventBus {
    override suspend fun submitUserMessage(
        agentId: AgentId,
        content: List<ContentItem>,
    ) {
        if (content.isEmpty()) return
        dispatchSteer(agentId, listOf(StableUserMessage(content))) { session ->
            submitUserMessage(session, content)
        }
    }

    override suspend fun submitUserMessage(session: KodexAgentSession, content: List<ContentItem>) {
        if (content.isNotEmpty()) session.runtime.submitUserMessage(content)
    }

    override suspend fun recordSubagentCreation(parent: KodexAgentSession, event: StableSubagentCreatedEvent) {
        parent.runtime.modify { it.commit(event) }
    }

    override suspend fun submitSubagentCompletion(parentAgentId: AgentId, childAgentId: AgentId) {
        val events = listOf(StableSubagentCompletedEvent(childAgentId))
        dispatchSteer(parentAgentId, events) { session ->
            session.runtime.submit(events)
        }
    }

    override suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
    ) {
        val distributedStore = turnStore
        val directAnswer = answerAskUser
        val hasLocalSession = repository.openSessions.value[agentId]?.coroutineContext?.job?.isActive == true
        if (distributedStore != null && directAnswer != null && !hasLocalSession) {
            requireNotNull(repository.getAgentRecord(agentId)) { "Agent $agentId does not exist." }
            val (answered, targetEpoch) = directAnswer(agentId, askId, response)
            enqueueSteerAndWakeup(
                distributedStore = distributedStore,
                agentId = agentId,
                targetEpoch = targetEpoch,
                events = listOf(
                    StableAskUserEvent(
                        askId = answered.askId,
                        arguments = answered.questions,
                        response = response,
                    ),
                ),
            )
            return
        }
        requireAgent(agentId).runtime.submitAskUserAnswer(askId, response)
    }

    override suspend fun submitScheduleTrigger(
        agentId: AgentId,
        scheduleId: Long,
        description: String,
    ) {
        val events = listOf(StableScheduleEvent(scheduleId, description))
        dispatchSteer(agentId, events) { session ->
            session.runtime.submit(events)
        }
    }

    override suspend fun submitAwaitDeadline(agentId: AgentId, expected: PendingAwaitDeadline) {
        repository.openForAwaitDeadline(agentId, expected)?.runtime?.requestAwaitDeadlineCheck(expected)?.join()
    }

    private suspend fun dispatchSteer(
        agentId: AgentId,
        events: List<AgentCommit.Steerable>,
        localSubmit: suspend (KodexAgentSession) -> Unit,
    ) {
        val distributedStore = turnStore
        if (distributedStore != null) {
            requireNotNull(repository.getAgentRecord(agentId)) { "Agent $agentId does not exist." }
            enqueueSteerAndWakeup(
                distributedStore = distributedStore,
                agentId = agentId,
                targetEpoch = readTargetEpoch?.invoke(agentId),
                events = events,
            )
            return
        }
        localSubmit(requireAgent(agentId))
    }

    private suspend fun enqueueSteerAndWakeup(
        distributedStore: TurnStore,
        agentId: AgentId,
        targetEpoch: Long?,
        events: List<AgentCommit.Steerable>,
    ) {
        distributedStore.enqueueControl(
            agentId = agentId,
            control = TurnControl.Steer(
                commandId = Uuid.generateV7().toString(),
                targetEpoch = targetEpoch,
                events = events,
            ),
            interruptMode = TurnControlInterruptMode.Steer,
        )
        publishTurnWakeup(broker, agentId)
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
                        for (id in pending.arguments.terminalIds) if (id !in this) put(id, pending)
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
                            snapshot.activeSessions.getValue(id).exitCode.map { exitCode ->
                                exitCode?.let { WatchedTerminalCheck(pending, id) }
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
