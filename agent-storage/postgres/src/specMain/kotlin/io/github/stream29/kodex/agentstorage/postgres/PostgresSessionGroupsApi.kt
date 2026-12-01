package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

/** A catalog row exists in this `(environmentId, cwd)` group; a null wrapper means the root has no catalog row. */
public data class SessionCatalogGroup(
    public val cwd: String?,
    public val environmentId: String = DefaultSessionEnvironmentId,
)

/** Canonical non-null primary-key encoding for nullable [cwd] in `session_groups.cwd_key`. */
public expect fun sessionGroupCwdKey(cwd: String?): String

/** Captures one root's `(environmentId, cwd)` group within the Exposed transaction that will change the catalog or archive flag. */
public expect fun JdbcTransaction.sessionCatalogGroup(rootAgentId: AgentId): SessionCatalogGroup?

/**
 * Records a root mutation once, after its primary writes but before commit.
 *
 * The returned keys are the `(environmentId, cwd)` groups to invalidate only after successful commit.
 * The boolean says whether that group still exists. Equal before/after groups still count as one mutation.
 */
public expect fun JdbcTransaction.recordSessionGroupMutation(
    before: SessionCatalogGroup?,
    after: SessionCatalogGroup?,
): Map<SessionCatalogGroup, Boolean>
