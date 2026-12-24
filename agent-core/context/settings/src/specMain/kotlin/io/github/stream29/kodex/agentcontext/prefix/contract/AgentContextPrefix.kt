package io.github.stream29.kodex.agentcontext.prefix.contract

import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.QualifiedCwd

/** The current Agent and its strict ancestors. Only a root has an empty [agentPath]. */
@ConsistentCopyVisibility
public data class AgentSessionMeta private constructor(
    public val agentId: AgentId,
    public val name: String,
    /** Root first, direct parent last. Never includes [agentId]. */
    public val agentPath: List<AgentId>,
) {
    /** @throws IllegalArgumentException if the path contains this Agent or repeats an ancestor. */
    public constructor(agentId: AgentId, name: String, agentPath: Collection<AgentId>) :
        this(agentId, name, buildList(agentPath.size) { addAll(agentPath) })

    init {
        require(agentId !in agentPath) { "An Agent cannot be its own ancestor." }
        require(agentPath.toSet().size == agentPath.size) { "Repeated Agent in ancestry." }
    }
}

/** An explicit workspace scan rejection, distinct from loading history or losing the lease. */
public class ContextScanRejected(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Context available for one sampling or compaction boundary. */
public data class AgentContextPrefix(
    /** The Agent's configured workspace for display, not a claim that the directory is accessible. */
    public val qualifiedCwd: QualifiedCwd,
    public val sessionMeta: AgentSessionMeta,
    /** Global documents first, then project documents from the repository root to the working directory. */
    public val agentMd: List<AgentsMdInstruction> = emptyList(),
    public val availableSkills: List<AvailableSkill> = emptyList(),
    public val availableShells: List<String> = emptyList(),
)
