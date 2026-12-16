package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.openai.RequestUserInputMode
import kotlinx.serialization.Serializable

/** A claimed invocation must match a live Agent owner on the backend accepting the request. */
@Serializable
public data class SessionSpawnSource(public val agentId: AgentId, public val invocationId: String)

/** Creation-time overrides only; provider session identities and history are not inputs. */
@Serializable
public data class SessionSpawnRequest(
    public val cwd: AgentCwd? = null,
    public val providerConfig: AgentProviderSelection? = null,
    public val requestUserInputMode: RequestUserInputMode? = null,
    public val source: SessionSpawnSource? = null,
)

@Serializable
public sealed interface SessionSpawnResult {
    @Serializable
    public data class Created(
        public val rootAgentId: AgentId,
        public val invocationId: String,
        public val initialRevertClock: RevertClock,
    ) : SessionSpawnResult

    @Serializable
    public data class Rejected(public val reason: SessionSpawnRejection) : SessionSpawnResult
}

@Serializable
public enum class SessionSpawnRejection {
    InvalidSource, InvalidDirectory, InvalidConfiguration,
    EnvironmentRequired, UnknownEnvironment, EnvironmentOffline, EnvironmentRevoked, ProviderUnavailable,
}
