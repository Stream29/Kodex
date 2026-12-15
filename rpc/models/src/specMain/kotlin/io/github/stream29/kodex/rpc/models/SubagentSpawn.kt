package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.openai.RequestUserInputMode
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public data class SubagentSpawnRequest(
    public val source: SessionSpawnSource,
    public val name: String,
    public val message: String,
    public val cwd: AgentCwd? = null,
    public val providerConfig: AgentProviderSelection? = null,
    public val requestUserInputMode: RequestUserInputMode? = null,
)

@Serializable
public sealed interface SubagentSpawnResult {
    /** The child was initialized, recorded on the parent, and its first input was accepted. */
    @Serializable
    @OptIn(ExperimentalSerializationApi::class)
    public data class Created(
        public val rootAgentId: AgentId,
        public val parentAgentId: AgentId,
        public val agentId: AgentId,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        @SerialName("completion_event_id")
        public val completionEventId: String? = null,
    ) : SubagentSpawnResult

    @Serializable
    public data class Rejected(public val reason: SubagentSpawnRejection) : SubagentSpawnResult

    /** The child exists; retrying spawn could create another child. */
    @Serializable
    @OptIn(ExperimentalSerializationApi::class)
    public data class Partial(
        public val rootAgentId: AgentId,
        public val parentAgentId: AgentId,
        public val agentId: AgentId,
        public val stage: SubagentSpawnStage,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        @SerialName("completion_event_id")
        public val completionEventId: String? = null,
    ) : SubagentSpawnResult
}

@Serializable
public enum class SubagentSpawnRejection {
    InvalidSource,
    CreationRejected,
    InvalidDirectory,
    InvalidConfiguration,
    InvalidMessage,
    UnknownEnvironment,
    EnvironmentOffline,
    EnvironmentRevoked,
    ProviderUnavailable,
}

@Serializable
public enum class SubagentSpawnStage {
    @SerialName("record")
    Record,

    @SerialName("submit")
    Submit,
}
