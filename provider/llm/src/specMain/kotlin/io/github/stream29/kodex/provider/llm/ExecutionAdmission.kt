@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerChange
import io.github.stream29.kodex.agentturn.contract.GeminiReasoningEffortChange
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ServiceTier

public class RejectedControl(
    public val code: String,
    message: String,
    cause: Throwable? = null,
    public val unavailable: Boolean = false,
) : IllegalArgumentException(message, cause)

public class AdmittedTarget(
    public val settings: KodexAgentSettings,
    public val unchanged: Boolean,
    /** Release exactly once in finally after preflight or the fenced commit attempt. */
    public val releaseGuard: (() -> Unit)?,
    /** Revalidates the catalog basis captured at initial target resolution. */
    public val revalidateCatalog: (suspend () -> Unit)? = null,
)

/** Read-only admission. Resolve again when the owner consumes the intent. */
public expect class ExecutionAdmission(
    resolveResponses: suspend (AgentProviderConfig.Responses?, ResponsesPatch) -> AgentProviderConfig.Responses?,
    resolveGemini: suspend (AgentProviderConfig.Gemini) -> AgentProviderConfig.Gemini?,
    acpDefaultModel: suspend (clientId: String, environmentId: String) -> String?,
    guardDirectory: suspend (previous: AgentCwd, target: AgentCwd) -> Pair<AgentCwd, () -> Unit>,
    captureCatalogBasis: (suspend (KodexAgentSettings) -> (suspend () -> Unit)?)? = null,
) {
    public fun canDrain(previous: KodexAgentSettings, intent: ExecutionConfigurationIntent): Boolean
    public fun isUnchangedForSampling(previous: KodexAgentSettings, intent: ExecutionConfigurationIntent): Boolean
    public suspend fun resolve(previous: KodexAgentSettings, intent: ExecutionConfigurationIntent): AdmittedTarget
    public fun providerChange(
        current: AgentRunnerSettings,
        providerId: String?,
        model: OpenAiModelId?,
        effort: GeminiReasoningEffortChange?,
        tier: ServiceTier?,
        geminiDefault: OpenAiModelId?,
    ): ExecutionRunnerChange
}
