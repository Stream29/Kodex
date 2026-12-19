package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.Serializable

/**
 * Checkpoint prefix candidates include both index events and selected progress notes.
 */
@Serializable
public sealed interface CompactionRetainedItem : AgentCommit
