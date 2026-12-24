package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId

/** Process ownership is shared by cloud workers; protocol state stays on the worker that opened it. */
public interface AcpBridgeDirectory {
    public suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean
    public suspend fun currentLiveAttachment(
        agentId: AgentId, invocationId: String, envId: String, generation: Long,
    ): LiveAcpAttachment?
    public suspend fun publishAttachment(attachment: LiveAcpAttachment)
    public suspend fun closeAgent(agentId: AgentId)
}
