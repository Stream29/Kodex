package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.SealedAcpWaitConsumptionResult
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.eventbus.contract.DynamicEventAuthScope
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.DynamicEventJson
import io.github.stream29.kodex.eventbus.contract.DynamicEventRecordPayload
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.openai.OpenAiModelId
import java.sql.Connection
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

private val acpDatabase = System.getenv("KODEX_TEST_PG_DATABASE")
private val owner = AgentId(1)
private val completedChild = AgentId(2)
private val completionId = DynamicEventId.Completed(completedChild).encode()
private const val completionSource = "completion-commit:2:1:3"
private val completionCommit = StableSubagentCompletedEvent(completedChild, completionEventId = completionId)
private val completionOutcome = EventOutcome.Occurred(
    completionId,
    payloadJson = DynamicEventJson.encodeToString(
        DynamicEventRecordPayload.serializer(),
        DynamicEventRecordPayload(
            owner, DynamicEventAuthScope(agentId = completedChild, parentAgentId = owner),
            DynamicEventBody.SubagentCompleted(
                completedChild, owner, AgentCompletionOutcome.Success, sourceEventId = completionSource,
            ),
        ),
    ),
    ownerAgentId = owner,
)

private class AcpWaitFixture(val db: PostgresDatabase, val storage: PostgresAgentStorage) {
    private val id = AwaitId(1)

    suspend fun seal(outcome: EventOutcome) {
        val frontier = storage.currentMainTrackFrontier()
        db.transaction {
            (connection.connection as Connection).prepareStatement(
                """
                INSERT INTO event_awaits (
                    await_id, mode, principal, host_binding, agent_id, epoch, turn_clock, lease_id,
                    prompt_seq, expires_at, attach_seq, attached_until, result_json
                ) VALUES (?, 'acp', 'owner', '{"invocationId":"test","attachmentGeneration":1}',
                          ?, ?, ?, 'lease', 1, now(), 1, now(), ?)
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, this@AcpWaitFixture.id.value)
                stmt.setInt(2, owner.value)
                stmt.setLong(3, frontier.revertClock.value)
                stmt.setLong(4, frontier.turnClock.value)
                stmt.setString(5, DynamicEventJson.encodeToString(EventOutcome.serializer(), outcome))
                stmt.executeUpdate()
            }
        }
    }

    private fun commitCount(): Int = db.transaction {
        (connection.connection as Connection).createStatement().use { stmt ->
            stmt.executeQuery("SELECT count(*) FROM agent_commits WHERE agent_id = 1").use { rows ->
                check(rows.next())
                rows.getInt(1)
            }
        }
    }

    suspend fun consume(outcome: EventOutcome, expected: SealedAcpWaitConsumptionResult) {
        val before = commitCount()
        val frontier = storage.currentMainTrackFrontier()
        val result = storage.consumeSealedAcpWaitIfAt(
            frontier.revertClock, frontier.turnClock, null, id, outcome, Clock.System.now(),
        )
        assertEquals(expected, result)
        val wait = assertNotNull(storage.inspectManagedWait(id))
        assertTrue(wait.consumed)
        assertEquals(outcome, wait.outcome)
        assertEquals(if (expected.commitIndex == null) 0 else 1, commitCount() - before)
    }
}

private suspend fun withSealedWait(outcome: EventOutcome, block: suspend AcpWaitFixture.() -> Unit) {
    val schema = "acp_wait_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = "127.0.0.1", port = System.getenv("KODEX_TEST_PG_PORT")?.toInt() ?: 5432,
        database = checkNotNull(acpDatabase), schema = schema, sslMode = PostgresSslMode.Disable,
        appPool = PostgresPoolConfig(maximumPoolSize = 1),
    )
    val credentials = PostgresCredentials(
        System.getenv("KODEX_TEST_PG_USER") ?: System.getProperty("user.name"),
        System.getenv("KODEX_TEST_PG_PASSWORD").orEmpty(),
    )
    PostgresDatabase.open(config, credentials).use { db ->
        db.transaction { exec("CREATE SCHEMA $schema") }
        try {
            initializeKodexPostgresSchema(db)
            db.transaction {
                exec(
                    """
                    INSERT INTO agents (agent_id, parent_agent_id, session_type, cwd_environment, cwd_path, provider_config)
                    VALUES (1, NULL, 'Root.Active', 'test', '/', '{"type":"responses","providerId":"test"}')
                    """.trimIndent(),
                )
            }
            val storage = PostgresAgentStorage.open(db, owner)
            val settings = KodexAgentSettings(
                cwd = AgentCwd("test", "/"), name = "owner",
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test"))),
            )
            storage.commitInitial(RevertClock(1), listOf(settings), Clock.System.now())
            storage.beginTurn()
            val fixture = AcpWaitFixture(db, storage)
            fixture.seal(outcome)
            fixture.block()
        } finally {
            db.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}

internal val postgresAcpWaitConsumptionTest by testSuite(
    testConfig = if (acpDatabase == null) TestConfig.disable() else TestConfig,
) {
    val noCommit = SealedAcpWaitConsumptionResult(false, null)
    for ((name, outcome) in listOf(
        "timeout" to EventOutcome.TimedOut("timeout:1", Clock.System.now()),
        "retirement" to EventOutcome.Retired(completionId, "retired"),
        "delivery failure" to EventOutcome.DeliveryFailed("failed"),
        "another owner's event" to EventOutcome.Occurred(completionId, payloadJson = "opaque", ownerAgentId = completedChild),
        "ownerless event" to EventOutcome.Occurred(completionId, payloadJson = "opaque"),
    )) {
        test("$name consumes the wait without appending history") {
            withSealedWait(outcome) { consume(outcome, noCommit) }
        }
    }
    test("a missing Owner completion is appended once under the source id and replay is idempotent") {
        withSealedWait(completionOutcome) {
            val index = storage.latestIndex() + 1
            consume(completionOutcome, SealedAcpWaitConsumptionResult(false, index))
            assertEquals(completionCommit, storage.getCommitsIn(index..index).single().commit)
            assertEquals(setOf(completionSource), storage.findCommittedSourceEventIds(setOf(completionSource, completionId)))
            consume(completionOutcome, SealedAcpWaitConsumptionResult(true, null))
        }
    }
    test("an ordinary Steer committed first suppresses the duplicate Owner event") {
        withSealedWait(completionOutcome) {
            val frontier = storage.currentMainTrackFrontier()
            val steer = TurnControl.Steer(
                "completion", frontier.revertClock, listOf(completionCommit), sourceEventId = completionSource,
            )
            storage.commitIfAt(
                frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, steer.events,
                sourceEventIds = mapOf(0 to checkNotNull(steer.sourceEventId)),
            )
            consume(completionOutcome, noCommit)
        }
    }
}
