package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.postgres.PostgresSqlSession
import kotlin.time.Instant

internal data class PostgresSessionGroupHead(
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

internal fun PostgresSqlSession.readSessionGroupNonces(): Map<String?, Long> =
    query("SELECT cwd, group_nonce FROM session_groups")
        .associate { (cwd, nonce) -> cwd as String? to (nonce as Number).toLong() }

internal fun PostgresSqlSession.readSessionGroupNonce(cwd: String?): Long? =
    query("SELECT group_nonce FROM session_groups WHERE cwd_key = ?", listOf(cwd.orEmpty()))
        .singleOrNull()?.let { (it[0] as Number).toLong() }

internal fun PostgresSqlSession.readSessionGroupHeads(): List<PostgresSessionGroupHead> =
    query(
        """
        SELECT g.cwd, g.group_nonce, (
            SELECT c.updated_at FROM session_catalog_view AS c
            WHERE c.cwd IS NOT DISTINCT FROM g.cwd
            ORDER BY c.updated_at DESC NULLS LAST, c.root_agent_id DESC
            LIMIT 1
        ) AS latest, EXISTS (
            SELECT 1 FROM session_catalog_view AS c JOIN agents AS root ON root.agent_id = c.root_agent_id
            WHERE c.cwd IS NOT DISTINCT FROM g.cwd AND root.completed = FALSE
        )
        FROM session_groups AS g
        ORDER BY (g.cwd IS NULL) ASC, latest DESC NULLS LAST, g.cwd ASC
        """.trimIndent(),
    ).map {
        PostgresSessionGroupHead(
            cwd = it[0] as String?,
            nonce = (it[1] as Number).toLong(),
            latestUpdatedAt = it[2] as Instant?,
            hasUnarchived = it[3] as Boolean,
        )
    }

internal fun PostgresSqlSession.readSessionGroupPage(
    cwd: String?,
    includeArchived: Boolean,
    limit: Int?,
): PostgresSessionGroupPage {
    require(limit == null || limit >= 0) { "Session group limit must not be negative." }
    require(cwd == null || cwd.isNotEmpty()) { "An empty cwd is reserved for the unset-directory key." }
    val nonce = readSessionGroupNonce(cwd)
        ?: return PostgresSessionGroupPage(0L, emptyList(), 0)
    val filter = if (includeArchived) {
        "c.cwd IS NOT DISTINCT FROM CAST(? AS TEXT)"
    } else {
        "c.cwd IS NOT DISTINCT FROM CAST(? AS TEXT) AND root.completed = FALSE"
    }
    val from = "FROM session_catalog_view AS c JOIN agents AS root ON root.agent_id = c.root_agent_id"
    val rows = query(
        """
        SELECT root.agent_id, root.completed, c.name, c.cwd, c.created_at, c.updated_at, c.environment_id
        $from WHERE $filter ORDER BY c.updated_at DESC NULLS LAST, c.root_agent_id DESC
        ${if (limit == null) "" else "LIMIT ?"}
        """.trimIndent(),
        if (limit == null) listOf(cwd) else listOf(cwd, limit),
    )
    val hidden = if (rows.size != limit) {
        0
    } else {
        val matching = (query("SELECT count(*) $from WHERE $filter", listOf(cwd)).single()[0] as Number).toLong()
        (matching - rows.size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    return PostgresSessionGroupPage(nonce, rows, hidden)
}
