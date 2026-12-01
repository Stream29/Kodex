package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.upsert

public actual fun sessionGroupCwdKey(cwd: String?): String =
    if (cwd == null) "null" else "p:$cwd"

public actual fun JdbcTransaction.sessionCatalogGroup(rootAgentId: AgentId): SessionCatalogGroup? =
    SessionCatalogViewTable
        .select(SessionCatalogViewTable.cwd, SessionCatalogViewTable.environmentId)
        .where { SessionCatalogViewTable.rootAgentId eq rootAgentId.value }
        .singleOrNull()
        ?.let { row ->
            SessionCatalogGroup(
                cwd = row[SessionCatalogViewTable.cwd],
                environmentId = row[SessionCatalogViewTable.environmentId].takeIf(String::isNotBlank)
                    ?: DefaultSessionEnvironmentId,
            )
        }

public actual fun JdbcTransaction.recordSessionGroupMutation(
    before: SessionCatalogGroup?,
    after: SessionCatalogGroup?,
): Map<SessionCatalogGroup, Boolean> = buildMap {
    val ordered = setOfNotNull(before, after).sortedWith(
        compareBy<SessionCatalogGroup> { it.environmentId }.thenBy { it.cwd.orEmpty() },
    )
    for (group in ordered) {
        val envId = group.environmentId.ifBlank { DefaultSessionEnvironmentId }
        val cwd = group.cwd
        require(cwd == null || cwd.isNotEmpty()) { "An empty cwd is reserved for the unset-directory key." }
        val cwdKey = sessionGroupCwdKey(cwd)
        val exists = group == after || !SessionCatalogViewTable
            .select(SessionCatalogViewTable.rootAgentId)
            .where {
                val cwdMatch = if (cwd == null) {
                    SessionCatalogViewTable.cwd.isNull()
                } else {
                    SessionCatalogViewTable.cwd eq cwd
                }
                (SessionCatalogViewTable.environmentId eq envId) and cwdMatch
            }
            .limit(1)
            .empty()
        if (exists) {
            SessionGroupsTable.upsert(
                SessionGroupsTable.environmentId,
                SessionGroupsTable.cwdKey,
                onUpdate = {
                    it[SessionGroupsTable.groupNonce] = SessionGroupsTable.groupNonce + 1L
                },
            ) {
                it[SessionGroupsTable.environmentId] = envId
                it[SessionGroupsTable.cwdKey] = cwdKey
                it[SessionGroupsTable.cwd] = cwd
            }
        } else {
            SessionGroupsTable.deleteWhere {
                (environmentId eq envId) and (SessionGroupsTable.cwdKey eq cwdKey)
            }
        }
        put(SessionCatalogGroup(cwd = cwd, environmentId = envId), exists)
    }
}
