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
 * Protocol-agnostic transient context resolved for one LLM sampling or compaction boundary.
 *
 * @property cwd Agent working directory captured from its current settings.
 * @property agentMd Current AGENTS.md-derived instruction sources.
 * @property availableSkills Current skill metadata catalog visible to the model.
 * @property sessionMeta Stable identity metadata for the current Session.
 * @property requestUserInputMode Current user-question policy controlling whether asking the user is allowed.
 * @property offlineContext Offline scan metadata when the bound daemon is unreachable.
 * @property qualifiedCwd Qualified `<env_name>:<path>` workspace when known.
 * @property workingDirectoryMissing The daemon reported that the configured path is missing or is not a directory.
 * @property agentPath Stored Agent IDs from root to the current Agent, or empty if unavailable.
 * @property availableShells Available shell names registered on the bound environment (empty when offline or unavailable).
 */
public data class AgentContextPrefix(
    public val cwd: String,
    public val agentMd: AgentsMdInstructions = AgentsMdInstructions(),
    public val availableSkills: List<AvailableSkill> = emptyList(),
    public val sessionMeta: AgentSessionMeta = AgentSessionMeta(agentId = null, name = ""),
    public val requestUserInputMode: RequestUserInputMode = RequestUserInputMode.AskUser,
    public val offlineContext: RemoteContextScan.Offline? = null,
    public val qualifiedCwd: QualifiedCwd? = null,
    public val workingDirectoryMissing: Boolean = false,
    public val agentPath: List<Int> = emptyList(),
    public val availableShells: List<String> = emptyList(),
    public val contextScanTruncated: Boolean = false,
)
