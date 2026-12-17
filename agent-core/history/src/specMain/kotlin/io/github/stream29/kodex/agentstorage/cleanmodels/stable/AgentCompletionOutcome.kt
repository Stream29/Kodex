package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public enum class AgentCompletionOutcome(public val wireName: String) {
    @SerialName("success") Success("success"),
    @SerialName("failure") Failure("failure");

    public companion object {
        public fun fromWireName(wireName: String): AgentCompletionOutcome =
            entries.first { it.wireName == wireName }
    }
}
