package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpPubSignal
import io.github.stream29.kodex.acp.backend.AcpSessionService
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserver
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AwaitAgentPhase
import io.github.stream29.kodex.rpc.models.AwaitTriggeredEvent
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal fun EnvironmentTerminalSummary.exitEvent(): AwaitTriggeredEvent.TerminalExited? =
    when (status) {
        EnvironmentTerminalStatus.Running -> null
        EnvironmentTerminalStatus.Exited, EnvironmentTerminalStatus.Disconnected ->
            AwaitTriggeredEvent.TerminalExited(ref, status, exitCode)
    }

internal fun AcpSessionStateValue.satisfiesAcpStop(expectedTurnId: String?): Boolean =
    this !is AcpSessionStateValue.Running || (expectedTurnId != null && turnId != expectedTurnId)

internal suspend fun KodexSessionRepository.isAwaitTargetRunning(agentId: AgentId): Boolean =
    openSessions.value[agentId]?.takeIf { it.isActive }?.runtime?.runningTurn?.value != null ||
        turnStore.getTurnState(agentId) != null

@OptIn(ExperimentalCoroutinesApi::class)
internal fun KodexSessionRepository.observeAwaitAgentChanges(agentId: AgentId): Flow<Unit> = merge(
    turnStore.subscribeTurnState(agentId).map { Unit },
    awaitResident(agentId).flatMapLatest { session ->
        if (session == null) flowOf(Unit) else merge(
            session.runtime.runningTurn.map { Unit },
            session.storage.cacheNonce.map { Unit },
        )
    },
    reconciliation(),
)

private fun KodexSessionRepository.awaitResident(agentId: AgentId) = openSessions
    .map { it[agentId]?.takeIf { session -> session.isActive } }
    .distinctUntilChanged()

@OptIn(ExperimentalCoroutinesApi::class)
internal class CloudAwaitEventSources(
    private val terminals: EnvironmentTerminalStore?,
    private val acp: AcpSessionService,
    private val acpStops: CloudAcpStopEvents,
    private val acpPubSub: RedisPubSubBus?,
    private val acpPrefix: String,
    private val repository: KodexSessionRepository,
    private val runtime: AgentRuntimeRpc,
    private val database: PostgresDatabase,
) {
    suspend fun observe(input: CliAwaitEventInput): AwaitEventObservation = when (input) {
        is CliAwaitEventInput.TerminalExited -> {
            val store = terminals ?: rejectBusiness(UNAVAILABLE)
            val initial = store.get(input.terminalId) ?: rejectBusiness(SHELL_NOT_REGISTERED)
            AwaitEventObservation(initial.exitEvent(), store.observe(input.terminalId).map {
                (it ?: rejectBusiness(SHELL_NOT_REGISTERED)).exitEvent()
            }.filterNotNull())
        }
        is CliAwaitEventInput.AcpSessionStopped -> observeAcp(input)
        is CliAwaitEventInput.AgentStopped -> {
            val agentId = AgentId(input.agentId)
            observation(repository.observeAwaitAgentChanges(agentId)) { checkAgentStop(agentId, input.expectedCacheNonce) }
        }
        is CliAwaitEventInput.AskUserAnswered -> {
            val agentId = AgentId(input.agentId)
            val askId = AskId(input.askId)
            val controlSignals = repository.turnStore.subscribeControls(agentId).transformLatest { controls ->
                emit(Unit)
                // The remote control can precede the durable AskUserSnapshot commit.
                if (controls.any { envelope ->
                        (envelope.control as? TurnControl.Steer)?.events?.any { it is StableAskUserEvent && it.askId == askId } == true
                    }
                ) {
                    delay(100.milliseconds)
                    emit(Unit)
                    delay(500.milliseconds)
                    emit(Unit)
                }
            }
            val updates = merge(
                controlSignals,
                repository.turnStore.subscribeTurnState(agentId).map { Unit },
                repository.awaitResident(agentId).flatMapLatest { session ->
                    session?.storage?.latestIndexFlow?.map { Unit } ?: flowOf(Unit)
                },
                reconciliation(), // A remote answer can commit after its Redis control was published.
            )
            observation(updates) {
                val storage = storage(agentId)
                val latest = storage.latestIndex()
                val entry = if (latest < 0) null else storage.getAskUsersAt(latest).firstOrNull { it.askId == askId }
                entry ?: rejectBusiness(ASK_NOT_FOUND)
                entry.answer?.let { AwaitTriggeredEvent.AskUserAnswered(input.agentId, input.askId, it.response) }
            }
        }
        is CliAwaitEventInput.Timeout -> error("Timeouts are owned by the coordinator")
    }

    private suspend fun observeAcp(input: CliAwaitEventInput.AcpSessionStopped): AwaitEventObservation {
        val id = AcpSessionId(input.acpSessionId)
        suspend fun read() = acp.getSessionSummary(id) ?: rejectBusiness(SESSION_NOT_FOUND)
        val initial = read()
        suspend fun result(state: AcpSessionStateValue, seq: Int, turnId: String?): AwaitTriggeredEvent.AcpSessionStopped {
            val reason = if (state is AcpSessionStateValue.Running || seq < 0) null else {
                val tail = acp.queryCommits(
                    id, seq, seq, setOf(AcpCommitType.TurnFinished, AcpCommitType.Error), AcpCommitDirection.Desc, 1,
                ).records.singleOrNull()
                when (tail?.type) {
                    AcpCommitType.TurnFinished -> {
                        val payload = Json.parseToJsonElement(tail.payloadJson) as? JsonObject
                        (payload?.get("stopReason") as? JsonPrimitive)?.content
                    }
                    AcpCommitType.Error -> "failed"
                    else -> null
                }
            }
            return AwaitTriggeredEvent.AcpSessionStopped(id.value, state, turnId, reason, seq)
        }
        val ready = if (initial.state.satisfiesAcpStop(input.expectedTurnId)) {
            result(initial.state, initial.latestSeq, input.expectedTurnId)
        } else null
        return AwaitEventObservation(ready, flow {
            var lastRunning = (initial.state as? AcpSessionStateValue.Running)?.turnId
            acpChanges(id).collect { signal ->
                // A queued turn can start before an authoritative re-read. Keep the published
                // stopped state rather than reading it away; initial/reconnect reads use the store.
                val summary = if (signal == null) read() else null
                val state = signal?.state ?: checkNotNull(summary).state
                val seq = signal?.latestSeq ?: checkNotNull(summary).latestSeq
                if (state.satisfiesAcpStop(input.expectedTurnId)) {
                    emit(result(state, seq, input.expectedTurnId ?: lastRunning))
                } else {
                    lastRunning = (state as? AcpSessionStateValue.Running)?.turnId
                }
            }
        })
    }

    private fun acpChanges(id: AcpSessionId): Flow<AcpPubSignal?> = if (acpPubSub == null) {
        merge(acpStops.observeStopSignals(id), reconciliation()).map { null }
    } else flow {
        // Share the invalidation channel owned by RedisAcpHotStateBacking. Redis confirms
        // SUBSCRIBE before the initial recheck; reconnect signals use the same durable read path.
        acpPubSub.withSubscription("$acpPrefix:{${id.value}}:pub") { wakeups ->
            emit(null)
            while (true) {
                val next = withTimeoutOrNull(ReconciliationInterval) { wakeups.receiveCatching() }
                if (next?.isClosed == true) throw next.exceptionOrNull() ?: BusinessRejected(UNAVAILABLE)
                val message = next?.getOrNull() as? RedisPubSubEvent.Message
                val signal = message?.let {
                    runCatching { AcpContractJson.decodeFromString(AcpPubSignal.serializer(), it.payload) }
                        .getOrNull()?.takeIf { update -> update.sessionId == id }
                }
                emit(signal)
            }
        }
    }

    private suspend fun storage(agentId: AgentId): KodexAgentStorage =
        repository.openSessions.value[agentId]?.takeIf { it.isActive }?.storage
            ?: try {
                PostgresAgentStorage.open(database, agentId)
            } catch (_: NoSuchElementException) {
                rejectBusiness(AGENT_NOT_FOUND)
            }

    private suspend fun checkAgentStop(agentId: AgentId, expectedNonce: Long?): AwaitTriggeredEvent.AgentStopped? {
        val storage = storage(agentId)
        if (repository.isAwaitTargetRunning(agentId)) return null
        val frontier = storage.currentFrontier()
        if (!AwaitLifecycleObserver.Agent(running = false, cacheNonce = frontier.epoch).hasStopped(expectedNonce)) return null
        val state = try {
            runtime.getState(agentId).awaitPhase()
        } catch (_: AgentNotActive) {
            storage.readDormantState(frontier.latestIndex)
        }
        if (repository.isAwaitTargetRunning(agentId)) return null
        return AwaitTriggeredEvent.AgentStopped(agentId.value, state, frontier.epoch)
    }
}

private suspend fun observation(updates: Flow<Unit>, check: suspend () -> AwaitTriggeredEvent?) =
    AwaitEventObservation(check(), updates.map { check() }.filterNotNull())

private val ReconciliationInterval = 20.seconds

private fun reconciliation(): Flow<Unit> = flow {
    while (true) {
        delay(ReconciliationInterval)
        emit(Unit)
    }
}

// Mirror the stable timeline projection used to initialize a runtime without opening a Session.
private val DormantAgentPhases = buildMap<AgentCommitType, AwaitAgentPhase> {
    for (type in listOf(
        AgentCommitType.UserMessage, AgentCommitType.AgentMessage, AgentCommitType.EventAskUser,
        AgentCommitType.EventSchedule, AgentCommitType.EventSubagentCompleted,
        AgentCommitType.EventTerminalExited, AgentCommitType.EventAcpSessionStopped,
    )) put(type, AwaitAgentPhase.UserMessage)
    for (type in listOf(AgentCommitType.AssistantMessageCommentary, AgentCommitType.AssistantMessageFinal)) {
        put(type, AwaitAgentPhase.AssistantMessage)
    }
    for (type in listOf(
        AgentCommitType.ToolAwaitEvent, AgentCommitType.PlanUpdate, AgentCommitType.ToolCommandExecution,
        AgentCommitType.ToolPatch, AgentCommitType.ToolReadMedia, AgentCommitType.ToolInvalidCall,
        AgentCommitType.ToolServerSearch, AgentCommitType.ToolHostedWebSearch, AgentCommitType.ToolHostedImageGeneration,
        AgentCommitType.ToolJson, AgentCommitType.ToolText, AgentCommitType.ToolCustom,
    )) put(type, AwaitAgentPhase.ToolCompleted)
}

private suspend fun KodexAgentStorage.readDormantState(latest: Int): AwaitAgentPhase {
    if (latest < 0) return AwaitAgentPhase.Empty
    if (getUnstableAtOrNull(latest).orEmpty().any { it is PendingToolCall }) return AwaitAgentPhase.ToolPending
    val type = getLastCommitsIn(0..latest, DormantAgentPhases.keys, limit = 1).lastOrNull()?.commit?.commitType
    return DormantAgentPhases[type] ?: AwaitAgentPhase.Empty
}

private fun AgentStateValue.awaitPhase(): AwaitAgentPhase = when (this) {
    AgentStateValue.Empty -> AwaitAgentPhase.Empty
    AgentStateValue.UserMessage -> AwaitAgentPhase.UserMessage
    AgentStateValue.AssistantMessage -> AwaitAgentPhase.AssistantMessage
    is AgentStateValue.ToolPending -> AwaitAgentPhase.ToolPending
    AgentStateValue.ToolCompleted -> AwaitAgentPhase.ToolCompleted
    AgentStateValue.ExternalWrite -> AwaitAgentPhase.ExternalWrite
    AgentStateValue.Compacting -> AwaitAgentPhase.Compacting
    is AgentStateValue.RequestResponse -> AwaitAgentPhase.RequestResponse
}
