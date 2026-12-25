package io.github.stream29.kodex.env.protocol

import kotlinx.serialization.Serializable

/** Authorization role bound to an authentication token or session credential. */
@Serializable
public enum class TokenRole {
    FrontendClient,
    EnvironmentAgent,
    AgentCli,
}
