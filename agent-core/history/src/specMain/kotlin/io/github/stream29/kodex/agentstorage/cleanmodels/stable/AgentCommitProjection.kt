package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.ResponseItem

/**
 * Projects a conversation commit to ordered OpenAI history items.
 *
 * @throws IllegalArgumentException if the commit is not a conversation record.
 */
public expect fun AgentCommit.toResponseHistoryItems(): List<ResponseItem.HistoryItem>

public expect fun CompactionRetainedItem.toCompactionRetainedResponseHistoryItems(): List<ResponseItem.HistoryItem>

/** Projects checkpoints using the current agent identity, including on forks. */
public expect fun AgentCommit.toResponseHistoryItems(agentId: AgentId, revertClock: Long): List<ResponseItem.HistoryItem>
