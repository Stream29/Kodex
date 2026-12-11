package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.models.TextKey

public actual fun httpAgentPreview(client: BusinessHttpClient): HttpAgentPreview = RetiredAgentPreview

private object RetiredAgentPreview : HttpAgentPreview {
    override suspend fun getState(agentId: AgentId): Nothing = retiredAgentHttpMethod("getStateAt")
    override fun getStateFlow(agentId: AgentId): Nothing = retiredAgentHttpMethod("Head and TurnState")
    override fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt): Nothing =
        retiredAgentHttpMethod("stateless StreamingContent")
}
