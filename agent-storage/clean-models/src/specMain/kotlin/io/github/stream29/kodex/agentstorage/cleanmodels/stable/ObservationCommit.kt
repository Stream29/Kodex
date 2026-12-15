package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** No measurable response: preserve dispatch evidence without creating a usage or TPS sample. */
@Serializable
@SerialName("responses_observation")
public data class StableResponsesObservation(
    public val diagnostics: TokenCountDiagnostics,
) : AgentCommit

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
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("stop_command_id")
    public val stopCommandId: String? = null,
) : IndexCommit

/** A progress note on the timeline, not replay input. */
@Serializable
@SerialName("message_commit")
public data class StableMessageCommit(
    public val message: String,
) : AgentCommit
