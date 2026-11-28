package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Instant

internal fun PostgresSqlSession.appendSessionCatalog(
    rootAgentId: Int,
    commitIndex: Int,
    timestamp: Instant,
    settings: KodexAgentSettings?,
    environmentId: String = DefaultSessionEnvironmentId,
) {
    val createdAt = if (commitIndex == 0) timestamp else null
    if (settings == null) {
        execute(
            """
            INSERT INTO session_catalog_view (root_agent_id, environment_id, created_at, updated_at)
            VALUES (?, ?, ?, ?)
            ON CONFLICT (root_agent_id) DO UPDATE SET
                created_at = CASE WHEN ? = 0 THEN EXCLUDED.created_at ELSE session_catalog_view.created_at END,
                updated_at = EXCLUDED.updated_at
            """.trimIndent(),
            listOf(rootAgentId, environmentId, createdAt, timestamp, commitIndex),
        )
    } else {
        execute(
            """
            INSERT INTO session_catalog_view (root_agent_id, environment_id, name, cwd, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (root_agent_id) DO UPDATE SET
                created_at = CASE WHEN ? = 0 THEN EXCLUDED.created_at ELSE session_catalog_view.created_at END,
                updated_at = EXCLUDED.updated_at,
                name = EXCLUDED.name,
                cwd = EXCLUDED.cwd
            """.trimIndent(),
            listOf(rootAgentId, environmentId, settings.name, settings.cwd.toString(), createdAt, timestamp, commitIndex),
        )
    }
}

public actual fun PostgresSqlSession.recomputeSessionCatalog(rootAgentId: AgentId) {
    val id = rootAgentId.value
    val exists = query("SELECT 1 FROM session_catalog_view WHERE root_agent_id = ?", listOf(id)).isNotEmpty()
    if (!exists) return

    val settingsPayload = query(
        """
        SELECT payload_json
        FROM agent_commits
        WHERE agent_id = ? AND type = 'settings_snapshot'
        ORDER BY commit_index DESC
        LIMIT 1
        """.trimIndent(),
        listOf(id),
    ).singleOrNull()?.get(0) as String?

    val (name, cwd) = if (settingsPayload == null) {
        null to null
    } else {
        val obj = OpenAiJsonCodec.parseToJsonElement(settingsPayload) as? JsonObject
        val extractedName = (obj?.get("name") as? JsonPrimitive)?.contentOrNull ?: ""
        val extractedCwd = (obj?.get("cwd") as? JsonPrimitive)?.contentOrNull ?: "."
        extractedName to extractedCwd
    }

    val createdAt = query(
        """
        SELECT created_at
        FROM agent_commits
        WHERE agent_id = ? AND commit_index = 0
        ORDER BY type ASC
        LIMIT 1
        """.trimIndent(),
        listOf(id),
    ).singleOrNull()?.get(0) as Instant?

    val updatedAt = query(
        """
        SELECT created_at
        FROM agent_commits
        WHERE agent_id = ?
        ORDER BY commit_index DESC, type DESC
        LIMIT 1
        """.trimIndent(),
        listOf(id),
    ).singleOrNull()?.get(0) as Instant?

    execute(
        """
        UPDATE session_catalog_view
        SET name = ?, cwd = ?, created_at = ?, updated_at = ?
        WHERE root_agent_id = ?
        """.trimIndent(),
        listOf(name, cwd, createdAt, updatedAt, id),
    )
}
