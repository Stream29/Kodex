package io.github.stream29.kodex.agentcontext.prefix.contract

import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.workspace.QualifiedCwd
import io.github.stream29.kodex.openai.RequestUserInputMode

/** Stable identity metadata for the Agent that owns one context prefix. */
public data class AgentSessionMeta(
    public val agentId: AgentId?,
    public val name: String,
)

/**
 * Structured transient context resolved for one Responses request.
 *
 * @property cwd Agent working directory captured from its current settings.
 * @property agentMd Current AGENTS.md-derived instruction sources.
 * @property availableSkills Current skill metadata catalog visible to the model.
 * @property sessionMeta Stable identity metadata for the current Session.
 * @property requestUserInputMode Current user-question policy controlling whether `kodex ask` is allowed.
 * @property workingDirectoryMissing The daemon reported that the configured path is missing or is not a directory.
 * @property agentPath Stored Agent IDs from root to the current Agent, or empty if unavailable.
 */
public data class AgentContextPrefix(
    public val cwd: String,
    public val agentMd: AgentsMdInstructions,
    public val availableSkills: List<AvailableSkill>,
    public val sessionMeta: AgentSessionMeta,
    public val requestUserInputMode: RequestUserInputMode = RequestUserInputMode.AskUser,
    public val offlineContext: RemoteContextScan.Offline? = null,
    public val qualifiedCwd: QualifiedCwd? = null,
    public val workingDirectoryMissing: Boolean = false,
    public val agentPath: List<Int> = emptyList(),
)
