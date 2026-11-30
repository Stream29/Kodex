package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresSqlSession
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogGroup
import io.github.stream29.kodex.agentstorage.postgres.sessionGroupCwdKey
import kotlin.time.Instant

internal data class PostgresSessionGroupHead(
    val environmentId: String,
    val cwd: String?,
    val nonce: Long,
    val latestUpdatedAt: Instant?,
    val hasUnarchived: Boolean,
)

internal data class PostgresSessionGroupPage(
    val nonce: Long,
    /** Same ordering of columns as the root catalog entry decoder. */
    val rows: List<List<Any?>>,
    val hiddenCount: Int,
)

internal fun PostgresSqlSession.readSessionGroupNonces(): Map<SessionCatalogGroup, Long> =
    query("SELECT environment_id, cwd, group_nonce FROM session_groups")
        .associate { (envId, cwd, nonce) ->
            SessionCatalogGroup(
                cwd = cwd as String?,
                environmentId = (envId as String).ifBlank { DefaultSessionEnvironmentId },
            ) to (nonce as Number).toLong()
        }

internal fun PostgresSqlSession.readSessionGroupNonce(group: SessionCatalogGroup): Long? =
    query(
        "SELECT group_nonce FROM session_groups WHERE environment_id = ? AND cwd_key = ?",
        listOf(group.environmentId.ifBlank { DefaultSessionEnvironmentId }, sessionGroupCwdKey(group.cwd)),
    ).singleOrNull()?.let { (it[0] as Number).toLong() }

internal fun PostgresSqlSession.readSessionGroupHeads(): List<PostgresSessionGroupHead> =
    query(
        """
        SELECT g.environment_id, g.cwd, g.group_nonce, (
            SELECT c.updated_at FROM session_catalog_view AS c
            WHERE c.environment_id = g.environment_id AND c.cwd IS NOT DISTINCT FROM g.cwd
            ORDER BY c.updated_at DESC NULLS LAST, c.root_agent_id DESC
            LIMIT 1
        ) AS latest, EXISTS (
            SELECT 1 FROM session_catalog_view AS c JOIN agents AS root ON root.agent_id = c.root_agent_id
            WHERE c.environment_id = g.environment_id AND c.cwd IS NOT DISTINCT FROM g.cwd AND root.completed = FALSE
        )
        FROM session_groups AS g
        ORDER BY (g.cwd IS NULL) ASC, latest DESC NULLS LAST, g.environment_id ASC, g.cwd ASC
        """.trimIndent(),
    ).map {
        PostgresSessionGroupHead(
            environmentId = (it[0] as String).ifBlank { DefaultSessionEnvironmentId },
            cwd = it[1] as String?,
            nonce = (it[2] as Number).toLong(),
            latestUpdatedAt = it[3] as Instant?,
            hasUnarchived = it[4] as Boolean,
        )
    }

internal fun PostgresSqlSession.readSessionGroupPage(
    cwd: String?,
    includeArchived: Boolean,
    limit: Int?,
    environmentId: String = DefaultSessionEnvironmentId,
): PostgresSessionGroupPage {
    require(limit == null || limit >= 0) { "Session group limit must not be negative." }
    require(cwd == null || cwd.isNotEmpty()) { "An empty cwd is reserved for the unset-directory key." }
    val normalizedEnv = environmentId.trim().ifEmpty { DefaultSessionEnvironmentId }
    val nonce = readSessionGroupNonce(SessionCatalogGroup(cwd = cwd, environmentId = normalizedEnv))
        ?: return PostgresSessionGroupPage(0L, emptyList(), 0)
    val filter = if (includeArchived) {
        "c.environment_id = ? AND c.cwd IS NOT DISTINCT FROM CAST(? AS TEXT)"
    } else {
        "c.environment_id = ? AND c.cwd IS NOT DISTINCT FROM CAST(? AS TEXT) AND root.completed = FALSE"
    }
    val from = "FROM session_catalog_view AS c JOIN agents AS root ON root.agent_id = c.root_agent_id"
    val rows = query(
        """
        SELECT root.agent_id, root.completed, c.name, c.cwd, c.created_at, c.updated_at, c.environment_id
        $from WHERE $filter ORDER BY c.updated_at DESC NULLS LAST, c.root_agent_id DESC
        ${if (limit == null) "" else "LIMIT ?"}
        """.trimIndent(),
        if (limit == null) listOf(normalizedEnv, cwd) else listOf(normalizedEnv, cwd, limit),
    )
    val hidden = if (rows.size != limit) {
        0
    } else {
        val matching = (query("SELECT count(*) $from WHERE $filter", listOf(normalizedEnv, cwd)).single()[0] as Number).toLong()
        (matching - rows.size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    return PostgresSessionGroupPage(nonce, rows, hidden)
}
