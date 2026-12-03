package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.ContentItem

internal suspend fun KodexAgentState.appendUserMessage(content: List<ContentItem>): Int {
    steer(listOf(StableUserMessage(content)))
    consumeSteer()
    return latestIndex.value
}
