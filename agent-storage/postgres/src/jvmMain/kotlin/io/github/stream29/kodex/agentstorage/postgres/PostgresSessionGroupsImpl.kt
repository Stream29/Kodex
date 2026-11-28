package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId

public actual fun PostgresSqlSession.sessionCatalogGroup(rootAgentId: AgentId): SessionCatalogGroup? =
    query("SELECT cwd FROM session_catalog_view WHERE root_agent_id = ?", listOf(rootAgentId.value))
        .singleOrNull()?.let { SessionCatalogGroup(it[0] as String?) }

public actual fun PostgresSqlSession.recordSessionGroupMutation(
    before: SessionCatalogGroup?,
    after: SessionCatalogGroup?,
): Map<String?, Boolean> = buildMap {
    val ordered = setOfNotNull(before, after).sortedBy { it.cwd.orEmpty() }
    for (group in ordered) {
        val cwd = group.cwd
        require(cwd == null || cwd.isNotEmpty()) { "An empty cwd is reserved for the unset-directory key." }
        val exists = group == after || query(
            "SELECT 1 FROM session_catalog_view WHERE cwd IS NOT DISTINCT FROM CAST(? AS TEXT) LIMIT 1",
            listOf(cwd),
        ).isNotEmpty()
        if (exists) {
            execute(
                """
                INSERT INTO session_groups (cwd_key, cwd) VALUES (?, ?)
                ON CONFLICT (cwd_key) DO UPDATE SET group_nonce = session_groups.group_nonce + 1
                """.trimIndent(),
                listOf(cwd.orEmpty(), cwd),
            )
        } else {
            execute("DELETE FROM session_groups WHERE cwd_key = ?", listOf(cwd.orEmpty()))
        }
        put(cwd, exists)
    }
}
