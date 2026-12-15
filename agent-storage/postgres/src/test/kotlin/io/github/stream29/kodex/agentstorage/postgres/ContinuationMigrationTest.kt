package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal const val v6ToV7Migration = "v6-to-v7"
internal const val v7ToV8Migration = "v7-to-v8"
internal const val v8ToV9Migration = "v8-to-v9"

internal fun JdbcTransaction.createV6Layout() {
    exec(checkNotNull(PostgresDatabase::class.java.getResource("/postgres-v6-schema.sql")).readText())
}

private fun JdbcTransaction.responsesSnapshot(agent: Int, index: Int, fields: String) {
    exec(
        """
        INSERT INTO agent_commits VALUES ($agent, $index, 'settings_snapshot', now(),
            '{"cwd":{"environmentId":"env","path":"/responses"},"runner":{"type":"responses",
              "providerConfig":{"providerId":"provider","model":"model"}$fields}}')
        """.trimIndent(),
    )
}

private fun JdbcTransaction.acpSnapshot(agent: Int, externalSessionId: String) {
    exec(
        """
        INSERT INTO agent_commits VALUES ($agent, 0, 'settings_snapshot', now(),
            '{"cwd":{"environmentId":"env","path":"/acp"},"runner":{"type":"acp",
              "providerConfig":{"clientConfigId":"client"},"externalSessionId":"$externalSessionId"}}')
        """.trimIndent(),
    )
}

private fun JdbcTransaction.checkpoint(agent: Int, index: Int, commit: CompactionCheckpoint) {
    exec("INSERT INTO agent_commits VALUES ($agent, $index, '${commit.commitType.wireName}', now(), '${commit.encodePayloadJson()}')")
}

val continuationMigrationTest by testSuite {
    test("v6 cutover backfills only active cursors and makes oversized image history safe to preview") {
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false, withReadOnlyPool = true) { db ->
            // v6 predates switch_boundary and only accepts the original two checkpoint types.
            val invalidators = setOf(AgentCommitType.CompactionReplay, AgentCommitType.SummaryCompaction) +
                AgentCommitType.ContinuationInvalidatingTypes
            val blocked = (10..<(10 + invalidators.size)).zip(invalidators)
            db.transaction {
                createV6Layout()
                for (id in (1..5) + blocked.map { it.first }) {
                    insertTestAgent(id, path = if (id in setOf(2, 4)) "/acp" else "/responses")
                    insertLegacySession(id)
                }
                exec(
                    """
                    UPDATE agents SET cwd_environment = 'env', provider_config = CASE WHEN agent_id IN (2, 4)
                        THEN '{"type":"acp","clientConfigId":"client"}'::jsonb
                        ELSE '{"type":"responses","providerId":"provider","model":"model"}'::jsonb END
                    """.trimIndent(),
                )
                exec("INSERT INTO acp_client_configs (config_id, name, environment_id, command, updated_at) VALUES ('client', 'ACP', 'env', 'acp', now())")
                responsesSnapshot(1, 1, ""","turnState":"stale"""")
                responsesSnapshot(1, 4, ""","turnState":"turn","previousResponseId":"response"""")
                // A checkpoint in the same group does not invalidate the snapshot.
                checkpoint(1, 4, StableSummaryCompaction("summary"))
                acpSnapshot(2, "external")
                responsesSnapshot(3, 0, ""","turnState":"stale"""")
                responsesSnapshot(3, 1, ""","turnState":null,"previousResponseId":null""")
                acpSnapshot(4, "   ")
                responsesSnapshot(5, 2, ""","previousResponseId":"response-only"""")
                for ((id, type) in blocked) {
                    responsesSnapshot(id, 0, ""","turnState":"superseded"""")
                    when (type) {
                        AgentCommitType.CompactionReplay -> checkpoint(id, 1, StableContextCompaction(encryptedContent = "opaque"))
                        AgentCommitType.SummaryCompaction -> checkpoint(id, 1, StableSummaryCompaction("later summary"))
                        else -> exec("INSERT INTO agent_commits VALUES ($id, 1, '${type.wireName}', now(), '{}')")
                    }
                }
            }
            val base64 = "Ab+/".repeat(PostgresAgentSqlCellBytes / 4 + 1)
            val image = StableUserMessage(listOf(ContentItem.InputImage("DATA:IMAGE/PNG;BASE64,$base64")))
            db.transaction {
                exec("INSERT INTO agent_commits VALUES (1, 5, 'user_message', now(), '${image.encodePayloadJson()}')")
            }
            assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }

            db.migrate(v6ToV7Migration)
            val (retryCode, retryOutput) = db.psqlMigration(v6ToV7Migration)
            assertTrue(retryCode != 0 && "Expected PostgreSQL schema_version = 6, found 7" in retryOutput, retryOutput)
            db.migrate(v7ToV8Migration)
            db.migrate(v8ToV9Migration)
            val v10Gate = assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }
            assertTrue("v$PostgresSchemaVersion" in v10Gate.message.orEmpty(), v10Gate.message)
            grantReadOnlySqlRole(db, readPgTestEnv().roCredentials.username, enforceReadOnlyRole = false)

            val expected = mapOf(
                1 to (6 to StableContinuation(ContinuationCursor.Responses("provider", OpenAiModelId("model"), AgentCwd("env", "/responses"), "turn", "response"), 1)),
                2 to (1 to StableContinuation(ContinuationCursor.Acp("client", AgentCwd("env", "/acp"), "external"), 1)),
                5 to (3 to StableContinuation(ContinuationCursor.Responses("provider", OpenAiModelId("model"), AgentCwd("env", "/responses"), previousResponseId = "response-only"), 1)),
            )
            for ((id, entry) in expected) {
                val (index, continuation) = entry
                val storage = PostgresAgentStorage(db, AgentId(id))
                assertEquals(TimelineHead(RevertClock(continuation.revertClock), index), storage.currentHead())
                assertEquals(continuation, storage.latestActiveContinuation(continuation.revertClock, index))
            }
            for (id in listOf(3, 4) + blocked.map { it.first }) {
                val storage = PostgresAgentStorage(db, AgentId(id))
                val head = storage.currentHead()
                assertNull(storage.latestActiveContinuation(head.revertClock.value, head.headIndex))
            }
            assertEquals(AgentCwd("env", "/responses"), PostgresAgentStorage(db, AgentId(1)).getSettingsAt(6).cwd)

            val sql = PostgresAgentSql(db)
            val preview = sql.query("SELECT payload_bytes, preview FROM agent_timeline_preview_view WHERE agent_id = 1 AND commit_index = 5")
            assertNull(preview.error)
            val row = assertNotNull(preview.rows).single()
            assertTrue(row[0].jsonObject.getValue("value").jsonPrimitive.content.toInt() > PostgresAgentSqlCellBytes)
            val text = row[1].jsonPrimitive.content
            assertTrue("[data:image redacted]" in text)
            assertFalse("Ab+/" in text)
            assertTrue(text.encodeToByteArray().size <= 1200)
            assertEquals(
                PostgresAgentSqlError.VALUE_TOO_LARGE,
                sql.query("SELECT payload_json FROM agent_commits WHERE agent_id = 1 AND commit_index = 5").error?.code,
            )
        }
    }
}
