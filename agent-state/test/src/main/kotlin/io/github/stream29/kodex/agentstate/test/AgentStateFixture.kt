package io.github.stream29.kodex.agentstate.test

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import kotlin.time.Instant

/** Seeds durable history for projection tests without launching an agent or a provider. */
public class AgentStateFixture(initialSettings: KodexAgentSettings) {
    public val storage: InMemoryKodexAgentStorage = InMemoryKodexAgentStorage(initialSettings)

    /** Appends one durable commit group during the current turn and returns its projection position. */
    public suspend fun append(vararg commits: AgentCommit, timestamp: Instant = Instant.DISTANT_PAST): TimelineHead {
        val frontier = storage.currentMainTrackFrontier()
        val index = storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits.toList(), timestamp)
        return TimelineHead(frontier.revertClock, index)
    }

    public suspend fun stateAt(head: TimelineHead): AgentState = storage.getStateAt(head.revertClock, head.headIndex)

    public suspend fun currentState(): AgentState = stateAt(storage.currentHead())
}
