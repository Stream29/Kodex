package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserver
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventRouter
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventSelectResult
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.models.AwaitAgentPhase
import io.github.stream29.kodex.rpc.models.AwaitTriggeredEvent
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import java.util.UUID

internal fun EnvironmentTerminalSummary.exitEvent(): AwaitTriggeredEvent.TerminalExited? =
    when (status) {
        EnvironmentTerminalStatus.Running -> null
        EnvironmentTerminalStatus.Exited, EnvironmentTerminalStatus.Disconnected ->
            AwaitTriggeredEvent.TerminalExited(ref, status, exitCode)
    }

internal suspend fun KodexSessionRepository.isAwaitTargetRunning(agentId: AgentId): Boolean =
    turnStore.getTurnState(agentId) is TurnState.Active

@OptIn(ExperimentalCoroutinesApi::class)
internal fun KodexSessionRepository.observeAwaitAgentChanges(agentId: AgentId): Flow<Unit> = merge(
    turnStore.subscribeTurnState(agentId).map {
        (it as? TurnState.Active)?.let { turn -> turn.leaseId to turn.turnClock }
    }.distinctUntilChanged().map { Unit },
    turnStore.subscribeHead(agentId).map { it.revertClock }.distinctUntilChanged().map { Unit },
    awaitResident(agentId).flatMapLatest { session ->
        session?.storage?.cacheNonce?.map { Unit } ?: flowOf(Unit)
    },
)

private fun KodexSessionRepository.awaitResident(agentId: AgentId) = openSessions
    .map { it[agentId]?.takeIf { session -> session.isActive } }
    .distinctUntilChanged()

@OptIn(ExperimentalCoroutinesApi::class)
internal class CloudAwaitEventSources(
    private val terminals: EnvironmentTerminalStore?,
    private val repository: KodexSessionRepository,
    private val database: PostgresDatabase,
    val router: EventRouter = EventRouter(database),
) {
    constructor(
        terminals: EnvironmentTerminalStore?,
        repository: KodexSessionRepository,
        @Suppress("UNUSED_PARAMETER") runtime: AgentRuntimeRpc,
        database: PostgresDatabase,
    ) : this(terminals, repository, database)

    /** Producer hooks borrow the router; the server owns scheduling and shutdown. */
    suspend fun emitTerminalEvent(key: String, payload: JsonElement) {
        router.emit(key, payload)
    }

    suspend fun deliverPendingTerminalEvents(): Int =
        terminals?.deliverPendingTerminalEvents(::emitTerminalEvent) ?: 0

    /** Publish after clearing execution ownership, including the local running slot. */
    suspend fun emitTurnStopped(agentId: AgentId, turnClock: Long) {
        router.emit(stoppedEdge(agentId, turnClock), JsonNull)
    }

    suspend fun emitAgentCompleted(agentId: AgentId, payload: JsonElement = JsonNull) {
        router.emit("agent:${agentId.value}:completed", payload)
    }

    /** Check existence and seed the registration from the current level/turn, before SSE commits. */
    suspend fun prepare(input: CliAwaitEventInput): PreparedAwaitSource = when (input) {
        is CliAwaitEventInput.TerminalExited -> {
            (terminals ?: rejectBusiness(UNAVAILABLE)).get(input.terminalId)
                ?: rejectBusiness(SHELL_NOT_REGISTERED)
            PreparedAwaitSource(input, "terminal:${input.terminalId.value}:exited")
        }
        is CliAwaitEventInput.AgentStopped -> {
            val id = AgentId(input.agentId)
            val snapshot = sampleStop(id, input.expectedCacheNonce)
            PreparedAwaitSource(input, stoppedEdge(id, snapshot.turnClock))
        }
        is CliAwaitEventInput.AskUserAnswered -> {
            val snapshot = readAskAnswer(input)
            PreparedAwaitSource(input, askAnsweredKey(input, snapshot.revertClock))
        }
        is CliAwaitEventInput.Timeout -> error("Timeouts are owned by the coordinator")
    }

    /** Registration and group wakeups both run the same level recheck. */
    suspend fun recheck(groupId: UUID, source: PreparedAwaitSource): EventSelectResult {
        var key = source.eventKey
        val event = when (val input = source.input) {
            is CliAwaitEventInput.AgentStopped -> {
                val id = AgentId(input.agentId)
                val registeredClock = key.substringAfter(":turn:").substringBefore(':').toLong()
                var current = sampleStop(id, input.expectedCacheNonce)
                var armedClock = registeredClock
                while (current.turnClock > armedClock) {
                    val state = router.rearm(groupId, stoppedEdge(id, armedClock), stoppedEdge(id, current.turnClock))
                    if (state != EventSelectResult.Pending) return state ?: EventSelectResult.Cancelled
                    armedClock = current.turnClock
                    current = sampleStop(id, input.expectedCacheNonce)
                }
                key = stoppedEdge(id, current.turnClock)
                current.event
            }
            is CliAwaitEventInput.TerminalExited -> terminals?.get(input.terminalId)?.exitEvent()
            is CliAwaitEventInput.AskUserAnswered -> {
                val current = readAskAnswer(input)
                // AskId allocation can be reused after a rewind; never satisfy with another generation.
                if (key != askAnsweredKey(input, current.revertClock)) rejectBusiness(CACHE_NONCE_MISMATCH)
                current.event
            }
            is CliAwaitEventInput.Timeout -> error("Timeouts are owned by the coordinator")
        } ?: return EventSelectResult.Pending
        val payload = Json.encodeToJsonElement(AwaitTriggeredEvent.serializer(), event)
        return if (event is AwaitTriggeredEvent.AgentStopped) {
            router.resolve(groupId, key, payload)
        } else {
            // Terminal exits and epoch-scoped answers are immutable facts for every waiter.
            router.emit(key, if (event is AwaitTriggeredEvent.AskUserAnswered) {
                Json.encodeToJsonElement(RequestUserInputResponse.serializer(), event.response)
            } else payload)
            router.read(groupId)
        } ?: EventSelectResult.Cancelled
    }

    fun decodeWinner(key: String, payload: JsonElement): AwaitTriggeredEvent? {
        if (key == EventRouter.TIMEOUT_EVENT_KEY) return null
        val ask = AskAnswerKey.matchEntire(key)
        return if (ask == null) Json.decodeFromJsonElement(AwaitTriggeredEvent.serializer(), payload)
        else AwaitTriggeredEvent.AskUserAnswered(
            ask.groupValues[1].toInt(),
            ask.groupValues[2].toInt(),
            Json.decodeFromJsonElement(RequestUserInputResponse.serializer(), payload),
        )
    }

    /** Compatibility adapter for the existing non-segmented, typed business endpoint. */
    suspend fun observe(input: CliAwaitEventInput): AwaitEventObservation = when (input) {
        is CliAwaitEventInput.TerminalExited -> {
            val store = terminals ?: rejectBusiness(UNAVAILABLE)
            val initial = store.get(input.terminalId) ?: rejectBusiness(SHELL_NOT_REGISTERED)
            AwaitEventObservation(initial.exitEvent(), store.observe(input.terminalId).map {
                (it ?: rejectBusiness(SHELL_NOT_REGISTERED)).exitEvent()
            }.filterNotNull())
        }
        is CliAwaitEventInput.AgentStopped -> {
            val agentId = AgentId(input.agentId)
            observation(repository.observeAwaitAgentChanges(agentId)) { sampleStop(agentId, input.expectedCacheNonce).event }
        }
        is CliAwaitEventInput.AskUserAnswered -> {
            observation(changes(input)) { readAskAnswer(input).event }
        }
        is CliAwaitEventInput.Timeout -> error("Timeouts are owned by the coordinator")
    }

    fun changes(input: CliAwaitEventInput): Flow<Unit> = when (input) {
        is CliAwaitEventInput.AgentStopped -> repository.observeAwaitAgentChanges(AgentId(input.agentId))
        is CliAwaitEventInput.AskUserAnswered -> {
            val agentId = AgentId(input.agentId)
            merge(
                repository.turnStore.subscribeHead(agentId).map { Unit },
                repository.awaitResident(agentId).flatMapLatest { session ->
                    session?.storage?.latestIndexFlow?.map { Unit } ?: flowOf(Unit)
                },
            )
        }
        else -> kotlinx.coroutines.flow.emptyFlow()
    }

    private data class AskAnswer(val revertClock: Long, val event: AwaitTriggeredEvent.AskUserAnswered?)

    private suspend fun readAskAnswer(input: CliAwaitEventInput.AskUserAnswered): AskAnswer {
        val storage = storage(AgentId(input.agentId))
        while (true) {
            val head = storage.currentHead()
            val askId = AskId(input.askId)
            val entry = if (head.headIndex < 0) null
            else storage.getAskUsersAt(head.headIndex).firstOrNull { it.askId == askId }
            if (storage.currentHead().revertClock != head.revertClock) continue
            entry ?: rejectBusiness(ASK_NOT_FOUND)
            return AskAnswer(
                head.revertClock.value,
                entry.answer?.let { AwaitTriggeredEvent.AskUserAnswered(input.agentId, input.askId, it.response) },
            )
        }
    }

    private suspend fun storage(agentId: AgentId): KodexAgentStorage =
        repository.openSessions.value[agentId]?.takeIf { it.isActive }?.storage
            ?: try {
                PostgresAgentStorage.open(database, agentId)
            } catch (_: NoSuchElementException) {
                rejectBusiness(AGENT_NOT_FOUND)
            }

    private data class StopSnapshot(val turnClock: Long, val event: AwaitTriggeredEvent.AgentStopped? = null)

    private suspend fun sampleStop(agentId: AgentId, expectedNonce: Long?): StopSnapshot {
        val storage = storage(agentId)
        while (true) {
            val frontier = storage.currentMainTrackFrontier()
            val turn = repository.turnStore.getTurnState(agentId) as? TurnState.Active
            val turnClock = maxOf(frontier.turnClock.value, turn?.turnClock?.value ?: 0L)
            val lifecycle = AwaitLifecycleObserver.Agent(
                running = turn != null,
                revertClock = frontier.revertClock,
                turnClock = frontier.turnClock,
            )
            if (!lifecycle.hasStopped(expectedNonce)) return StopSnapshot(turnClock)
            val state = try {
                storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).awaitPhase()
            } catch (_: RevertClockMismatchException) {
                continue
            }
            if (storage.currentMainTrackFrontier() != frontier) continue
            if (repository.isAwaitTargetRunning(agentId)) return StopSnapshot(turnClock)
            return StopSnapshot(turnClock, AwaitTriggeredEvent.AgentStopped(agentId.value, state, frontier.revertClock.value))
        }
    }
}

internal data class PreparedAwaitSource(
    val input: CliAwaitEventInput,
    val eventKey: String,
)

internal fun stoppedEdge(agentId: AgentId, turnClock: Long): String = "agent:${agentId.value}:turn:$turnClock:stopped"

internal fun askAnsweredKey(input: CliAwaitEventInput.AskUserAnswered, revertClock: Long): String =
    EventRouter.askUserAnsweredEventKey(AgentId(input.agentId), revertClock, input.askId.toString())

private val AskAnswerKey = Regex("""agent:(\d+):epoch:\d+:ask:(\d+):answered""")

private suspend fun observation(updates: Flow<Unit>, check: suspend () -> AwaitTriggeredEvent?) =
    AwaitEventObservation(check(), updates.map { check() }.filterNotNull())

private fun AgentState.awaitPhase(): AwaitAgentPhase = when (this) {
    AgentState.Empty -> AwaitAgentPhase.Empty
    AgentState.UserMessage -> AwaitAgentPhase.UserMessage
    AgentState.AssistantCommentary, AgentState.AssistantFinal, AgentState.Compacted -> AwaitAgentPhase.AssistantMessage
    is AgentState.ToolPending, is AgentState.AwaitPending -> AwaitAgentPhase.ToolPending
    AgentState.ToolCompleted -> AwaitAgentPhase.ToolCompleted
}
