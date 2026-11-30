package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId

public actual fun sessionGroupCwdKey(cwd: String?): String =
    if (cwd == null) "null" else "p:$cwd"

public actual fun PostgresSqlSession.sessionCatalogGroup(rootAgentId: AgentId): SessionCatalogGroup? =
    query(
        "SELECT cwd, environment_id FROM session_catalog_view WHERE root_agent_id = ?",
        listOf(rootAgentId.value),
    ).singleOrNull()?.let { row ->
        SessionCatalogGroup(
            cwd = row[0] as String?,
            environmentId = (row[1] as String?)?.takeIf(String::isNotBlank) ?: DefaultSessionEnvironmentId,
        )
    }

public actual fun PostgresSqlSession.recordSessionGroupMutation(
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
        val exists = group == after || query(
            """
            SELECT 1 FROM session_catalog_view
            WHERE environment_id = ? AND cwd IS NOT DISTINCT FROM CAST(? AS TEXT)
            LIMIT 1
            """.trimIndent(),
            listOf(envId, cwd),
        ).isNotEmpty()
        if (exists) {
            execute(
                """
                INSERT INTO session_groups (environment_id, cwd_key, cwd) VALUES (?, ?, ?)
                ON CONFLICT (environment_id, cwd_key) DO UPDATE SET group_nonce = session_groups.group_nonce + 1
                """.trimIndent(),
                listOf(envId, cwdKey, cwd),
            )
        } else {
            execute(
                "DELETE FROM session_groups WHERE environment_id = ? AND cwd_key = ?",
                listOf(envId, cwdKey),
            )
        }
        put(SessionCatalogGroup(cwd = cwd, environmentId = envId), exists)
    }
}
