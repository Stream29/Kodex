package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.rpc.models.AwaitAgentPhase
import io.github.stream29.kodex.rpc.models.AwaitTriggeredEvent
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge

internal fun EnvironmentTerminalSummary.exitEvent(): AwaitTriggeredEvent.TerminalExited? =
    if (status == EnvironmentTerminalStatus.Running) null
    else AwaitTriggeredEvent.TerminalExited(ref, status, exitCode)

@OptIn(ExperimentalCoroutinesApi::class)
internal fun KodexSessionRepository.observeAwaitAgentChanges(agentId: AgentId): Flow<Unit> = merge(
    turnStore.subscribeTurnState(agentId).map { Unit },
    turnStore.subscribeHead(agentId).map { Unit },
)

internal class CloudAwaitEventSources(
    private val terminals: EnvironmentTerminalStore?,
    private val repository: KodexSessionRepository,
) {
    suspend fun observe(input: CliAwaitEventInput): AwaitEventObservation = when (input) {
        is CliAwaitEventInput.TerminalExited -> {
            val store = terminals ?: rejectBusiness(UNAVAILABLE)
            val initial = store.get(input.terminalId) ?: rejectBusiness(SHELL_NOT_REGISTERED)
            AwaitEventObservation(initial.exitEvent(), store.observe(input.terminalId).mapNotNull {
                (it ?: rejectBusiness(SHELL_NOT_REGISTERED)).exitEvent()
            })
        }
        is CliAwaitEventInput.AgentStopped -> {
            val id = AgentId(input.agentId)
            AwaitEventObservation(sampleStop(id, input.expectedCacheNonce),
                repository.observeAwaitAgentChanges(id).mapNotNull { sampleStop(id, input.expectedCacheNonce) })
        }
        is CliAwaitEventInput.AskUserAnswered -> {
            val id = AgentId(input.agentId)
            val (epoch, initial) = readAsk(input)
            AwaitEventObservation(initial, repository.turnStore.subscribeHead(id).mapNotNull {
                val (currentEpoch, answer) = readAsk(input)
                if (currentEpoch != epoch) rejectBusiness(CACHE_NONCE_MISMATCH)
                answer
            })
        }
        is CliAwaitEventInput.Timeout -> error("Timeouts are owned by the coordinator.")
    }

    private suspend fun readAsk(input: CliAwaitEventInput.AskUserAnswered): Pair<Long, AwaitTriggeredEvent?> {
        val storage = repository.getAgentStorage(AgentId(input.agentId)) ?: rejectBusiness(AGENT_NOT_FOUND)
        while (true) {
            val head = storage.currentHead()
            val entry = storage.getAskUsersAt(head.headIndex).firstOrNull { it.askId == AskId(input.askId) }
            if (storage.currentHead().revertClock != head.revertClock) continue
            entry ?: rejectBusiness(ASK_NOT_FOUND)
            return head.revertClock.value to entry.answer?.let {
                AwaitTriggeredEvent.AskUserAnswered(input.agentId, input.askId, it.response)
            }
        }
    }

    private suspend fun sampleStop(agentId: AgentId, expectedNonce: Long?): AwaitTriggeredEvent.AgentStopped? {
        val storage = repository.getAgentStorage(agentId) ?: rejectBusiness(AGENT_NOT_FOUND)
        while (true) {
            val frontier = storage.currentMainTrackFrontier()
            if (expectedNonce != null && frontier.revertClock.value <= expectedNonce) return null
            if (repository.turnStore.getTurnState(agentId) is TurnState.Active) return null
            val phase = try {
                storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).awaitPhase()
            } catch (_: RevertClockMismatchException) {
                continue
            }
            if (storage.currentMainTrackFrontier() != frontier) continue
            if (repository.turnStore.getTurnState(agentId) is TurnState.Active) return null
            return AwaitTriggeredEvent.AgentStopped(agentId.value, phase, frontier.revertClock.value)
        }
    }
}

private fun AgentState.awaitPhase(): AwaitAgentPhase = when (this) {
    AgentState.Empty -> AwaitAgentPhase.Empty
    AgentState.UserMessage -> AwaitAgentPhase.UserMessage
    AgentState.AssistantCommentary, AgentState.AssistantFinal, AgentState.Compacted, AgentState.Error -> AwaitAgentPhase.AssistantMessage
    is AgentState.ToolPending, is AgentState.AwaitPending -> AwaitAgentPhase.ToolPending
    AgentState.ToolCompleted -> AwaitAgentPhase.ToolCompleted
}
