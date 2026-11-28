package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId

/** A catalog row exists in this group; a null wrapper means the root has no catalog row. */
public data class SessionCatalogGroup(public val cwd: String?)

/** Captures one root's directory within the transaction that will change the catalog or archive flag. */
public expect fun PostgresSqlSession.sessionCatalogGroup(rootAgentId: AgentId): SessionCatalogGroup?

/**
 * Records a root mutation once, after its primary writes but before commit.
 *
 * The returned keys are the groups to invalidate only after successful commit. The boolean says
 * whether that group still exists. Equal before/after groups still count as one mutation.
 */
public expect fun PostgresSqlSession.recordSessionGroupMutation(
    before: SessionCatalogGroup?,
    after: SessionCatalogGroup?,
): Map<String?, Boolean>
