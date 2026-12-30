@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent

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
    /** Previous Responses identity, resolved in the target's catalog frame. */
    public val resolvedPrevious: LlmConfig.Responses? = null,
)

/** Single-snapshot catalog evidence for admitting a target and optionally resolving a legacy source. */
public class CatalogPairBasis(
    /** Normalized previous Responses configuration resolved from the same catalog snapshot, when resolvable. */
    public val resolvedPrevious: LlmConfig.Responses? = null,
    /** Revalidates that the captured catalog snapshot and equivalence basis have not drifted. */
    public val revalidate: suspend () -> Unit,
)

/** Read-only admission. Resolve again when the owner consumes the intent. */
public expect class ExecutionAdmission(
    resolveResponses: suspend (Recorded<LlmConfig.Responses, FixedLegacyResponses>) -> LlmConfig.Responses?,
    resolveGemini: suspend (LlmConfig.Gemini) -> LlmConfig.Gemini?,
    acpDefaultModel: suspend (clientId: String, environmentId: String) -> String?,
    guardDirectory: suspend (previous: AgentCwd, target: AgentCwd) -> Pair<AgentCwd, () -> Unit>,
    captureCatalogBasis: (suspend (KodexAgentSettings) -> (suspend () -> Unit)?)? = null,
    captureCatalogPair: (suspend (previous: KodexAgentSettings, target: KodexAgentSettings) -> CatalogPairBasis?)? = null,
) {
    public fun canDrain(previous: KodexAgentSettings, intent: ExecutionConfigurationIntent): Boolean
    public suspend fun isUnchangedForSampling(previous: KodexAgentSettings, intent: ExecutionConfigurationIntent): Boolean
    public suspend fun resolve(previous: KodexAgentSettings, intent: ExecutionConfigurationIntent): AdmittedTarget
}
