package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPrivateBinding
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning

/** Effective target authorization domain for evaluating whether persisted private replay content may be reused. */
public data class PrivateAuthorizationTarget(
    public val protocol: String,
    public val providerId: String,
    public val model: String,
    public val cwd: AgentCwd,
    public val generation: String?,
    public val agentId: AgentId?,
    public val revertClock: Long,
    public val protocolAllowsNative: Boolean,
    public val invalidThrough: HistoryPosition?,
)

/**
 * Single source of truth for private content reuse across normal requests, switches, compaction, and recovery:
 * protocol allowed ∧ trusted provenance ∧ compatible original binding ∧ matching agent/revertClock domain
 * ∧ original position strictly after [PrivateAuthorizationTarget.invalidThrough].
 */
public fun isPrivateContentReusable(
    target: PrivateAuthorizationTarget,
    provenance: CompactionPrivateBinding?,
    originPosition: HistoryPosition?,
): Boolean {
    if (!target.protocolAllowsNative) return false
    val expectedGeneration = target.generation?.takeIf(String::isNotBlank) ?: return false
    val source = provenance ?: return false
    if (originPosition == null) return false
    if (target.invalidThrough != null && originPosition <= target.invalidThrough) return false
    if (source.agentId == null || source.agentId != target.agentId) return false
    if (source.revertClock != target.revertClock) return false
    return source.protocol == target.protocol &&
        source.providerId == target.providerId &&
        source.model == target.model &&
        source.cwd == target.cwd &&
        source.generation == expectedGeneration
}

/** A legacy source requires the same catalog frame as the admitted target. */
public fun isPrivateBindingCompatible(
    source: KodexAgentSettings,
    target: KodexAgentSettings,
    resolvedPrevious: LlmConfig.Responses? = null,
): Boolean {
    val sourceConfig = when (val recorded = (source.runner as? AgentRunnerSettings.Responses)?.providerConfig) {
        null -> null
        is Recorded.Current -> recorded.value
        is Recorded.Legacy -> resolvedPrevious?.takeIf {
            it.providerId == recorded.value.providerId && it.model == recorded.value.model
        }
    }
    val targetConfig = ((target.runner as? AgentRunnerSettings.Responses)?.providerConfig as? Recorded.Current)?.value
    return sourceConfig is LlmConfig.Codex &&
        targetConfig is LlmConfig.Codex &&
        sourceConfig.providerId == targetConfig.providerId &&
        sourceConfig.model == targetConfig.model &&
        source.cwd == target.cwd
}

/** Returns true when a commit carries encrypted private reasoning or a native compaction artifact. */
public fun AgentCommit.containsPrivateContent(): Boolean = when (this) {
    is CompactionPoint.Native -> true
    is CompactionPoint.Pruned -> items.any { it.containsPrivateContent() }
    is CompactionPoint.Repaired -> items.any { it.containsPrivateContent() }
    is StableReasoning -> !item.encryptedContent.isNullOrEmpty()
    else -> false
}
