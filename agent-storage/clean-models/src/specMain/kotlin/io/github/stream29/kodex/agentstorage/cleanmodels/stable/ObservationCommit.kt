package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A planned retry. Its attempt number and reason are observational, not replay input. */
@Serializable
@SerialName("retry")
public data class StableRetry(
    public val attempt: Int,
    public val message: String,
) : AgentCommit

/** A terminal execution error, distinct from model-visible tool failures. */
@Serializable
@SerialName("error")
public data class StableError(
    public val message: String,
) : AgentCommit

/** A progress note on the timeline, not replay input. */
@Serializable
@SerialName("message_commit")
public data class StableMessageCommit(
    public val message: String,
) : AgentCommit
