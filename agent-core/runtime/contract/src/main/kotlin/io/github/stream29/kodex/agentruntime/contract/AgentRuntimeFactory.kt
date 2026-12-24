package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage

/** The host binds execution services; the repository supplies only the opened session and reads. */
public fun interface AgentRuntimeFactory {
    public fun create(
        storage: MutableKodexAgentStorage,
        isSubagent: Boolean,
        loadAgentPath: suspend (AgentId) -> List<AgentId>,
        readAgentState: suspend (AgentId) -> AgentState?,
        readAcpHistoryBound: suspend (AgentId, MainTrackFrontier) -> Long,
    ): AgentRuntime
}
