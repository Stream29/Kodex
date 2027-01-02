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

/** Extract only from closed work. [trustedSpawnName] requires proof of a native display label. */
public expect fun AgentCommit.toCompactionRetainedItemOrNull(
    trustedSpawnName: Boolean = false,
): CompactionRetainedItem?

/** Projects checkpoints using the current agent identity, including on forks. */
public expect fun AgentCommit.toResponseHistoryItems(agentId: AgentId, revertClock: Long): List<ResponseItem.HistoryItem>

/**
 * Estimates visible tokens for projected history items and any independent additional text fields.
 * Accumulated counts saturate at [Long.MAX_VALUE].
 */
public expect fun estimateHistoryItemsTokens(
    input: List<ResponseItem.HistoryItem>,
    vararg additionalText: String,
): Long
