package io.github.stream29.kodex.cli.settings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

/**
 * Defaults used to construct a new thread's first settings snapshot.
 *
 * [defaultEnvironmentId] selects the default environment when no source Agent is
 * supplied. For an ACP [providerConfig], the backend must validate that the
 * configured client belongs to this environment.
 */
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
public data class KodexNewSessionSettings(
    public val defaultEnvironmentId: String? = null,
    public val providerConfig: AgentProviderSelection = AgentProviderSelection.Responses(
        model = OpenAiModelId("gpt-6.2-sol"),
        reasoningEffort = ReasoningEffort.Medium,
        serviceTier = ServiceTier.Default,
    ),
)
