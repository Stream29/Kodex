package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome

import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.time.OffsetDateTime
import kotlin.time.toKotlinInstant

internal fun JdbcTransaction.readAgentNeighborhood(agentId: AgentId): AgentNeighborhood? {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(
        """
        SELECT a.agent_id, a.root_agent_id, a.parent_agent_id, a.completion_status,
               a.cwd_environment, a.cwd_path, a.provider_config, s.name, settings.payload_json, activity.created_at
        FROM agents selected
        LEFT JOIN agents a ON a.root_agent_id = selected.root_agent_id
            AND (a.agent_id = selected.parent_agent_id OR a.parent_agent_id = selected.agent_id)
        LEFT JOIN sessions s ON s.root_agent_id = a.agent_id AND a.parent_agent_id IS NULL
        LEFT JOIN LATERAL (
            SELECT payload_json FROM agent_commits
            WHERE agent_id = a.agent_id AND type = ?
            ORDER BY commit_index DESC, ordinal DESC LIMIT 1
        ) settings ON a.parent_agent_id IS NOT NULL
        LEFT JOIN LATERAL (
            SELECT created_at FROM agent_commits
            WHERE agent_id = a.agent_id
            ORDER BY commit_index DESC, type DESC LIMIT 1
        ) activity ON TRUE
        WHERE selected.agent_id = ?
        ORDER BY activity.created_at DESC NULLS LAST, a.agent_id DESC
        """.trimIndent(),
    ).use { statement ->
        statement.setString(1, AgentCommitType.SettingsSnapshot.wireName)
        statement.setInt(2, agentId.value)
        statement.executeQuery().use result@{ rows ->
            if (!rows.next()) return@result null
            val children = mutableListOf<StoredAgentSummary>()
            var parent: StoredAgentSummary? = null
            do {
                val id = rows.getInt(1)
                if (rows.wasNull()) continue
                val parentId = rows.getInt(3).let { if (rows.wasNull()) null else AgentId(it) }
                val summary = StoredAgentSummary(
                    identity = StoredAgent(AgentId(id), AgentId(rows.getInt(2)), parentId,
                        rows.getString(4)?.let(AgentCompletionOutcome::fromWireName)),
                    name = if (parentId == null) {
                        rows.getString(8)?.takeIf(String::isNotBlank)
                    } else {
                        rows.getString(9)?.let {
                            (AgentCommitType.SettingsSnapshot.decodePayloadJson(it) as KodexAgentSettings).name
                        }
                    },
                    cwd = AgentCwd(rows.getString(5), rows.getString(6)),
                    providerConfig = OpenAiJsonCodec.decodeFromString(AgentProviderConfig.serializer(), rows.getString(7)),
                    updatedAt = rows.getObject(10, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
                )
                if (parentId == agentId) children += summary else parent = summary
            } while (rows.next())
            AgentNeighborhood(children, parent)
        }
    }
}
