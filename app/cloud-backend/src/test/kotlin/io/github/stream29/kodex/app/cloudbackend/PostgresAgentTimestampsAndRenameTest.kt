package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.composition.AcpProviderFactory
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val timestampDatabase = System.getenv("KODEX_TEST_PG_DATABASE")
private val settings = KodexAgentSettings(
    cwd = AgentCwd("test", "/"),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test"))),
)
private val input = StableUserMessage(listOf(ContentItem.InputText("continue")))

internal suspend fun withAgentTree(
    nowMs: () -> Long = System::currentTimeMillis,
    acp: AcpProviderFactory? = null,
    readOnly: PostgresCredentials? = null,
    block: suspend (PostgresDatabase, PostgresKodexSessionRepository, AgentId, AgentId) -> Unit,
) = withContext(Dispatchers.Default) {
    val schema = "timestamps_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = "127.0.0.1", port = System.getenv("KODEX_TEST_PG_PORT")?.toInt() ?: 5432,
        database = checkNotNull(timestampDatabase), schema = schema, sslMode = PostgresSslMode.Disable,
        appPool = PostgresPoolConfig(maximumPoolSize = 3),
    )
    val credentials = PostgresCredentials(
        System.getenv("KODEX_TEST_PG_USER") ?: System.getProperty("user.name"),
        System.getenv("KODEX_TEST_PG_PASSWORD").orEmpty(),
    )
    PostgresDatabase.open(config, credentials, readOnlyCredentials = readOnly).use { db ->
        db.transaction { exec("CREATE SCHEMA $schema") }
        try {
            initializeKodexPostgresSchema(db)
            val provider = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))
            ownedProviderModelCatalog(OfflineModelClient, provider).use { catalog ->
                InMemoryTurnStore(nowMs = nowMs).use { store ->
                    val dependencies = KodexAgentDependencies(
                        OfflineModelClient, catalog, TestAgentContextSettings, turnStore = store, acpProviderFactory = acp,
                    )
                    val sessions = PostgresKodexSessionRepository(db, dependencies)
                    try {
                        val root = sessions.create(settings.cwd, settings.runner.providerConfig)
                        val storage = PostgresAgentStorage.open(db, root)
                        storage.commitInitial(storage.currentHead().revertClock, listOf(settings), Instant.fromEpochSeconds(1))
                        val child = sessions.spawnSubagent(root, settings.copy(name = "child"), input).agentId
                        block(db, sessions, root, child)
                    } finally {
                        sessions.closeAndJoin()
                    }
                }
            }
        } finally {
            db.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}

private fun PostgresDatabase.timestamps(id: AgentId): Pair<Instant?, Instant?> = transaction {
    val row = AgentsTable.select(AgentsTable.createdAt, AgentsTable.updatedAt)
        .where { AgentsTable.agentId eq id.value }.single()
    row[AgentsTable.createdAt] to row[AgentsTable.updatedAt]
}

private suspend fun PostgresDatabase.checkBoundaries(id: AgentId): Instant {
    val history = PostgresAgentStorage.open(this, id).getCommitsIn(1L..Long.MAX_VALUE)
    assertEquals(history.first().createdAt to history.last().createdAt, timestamps(id))
    return history.last().createdAt
}

val postgresAgentTimestampsAndRenameTest by testSuite(
    testConfig = if (timestampDatabase == null) TestConfig.disable() else TestConfig,
) {
    test("child creation, execution, nested spawn and revert track the retained commit boundaries") {
        withAgentTree { db, sessions, root, child ->
            val created = db.checkBoundaries(child)
            assertEquals(created, db.checkBoundaries(root))
            val storage = PostgresAgentStorage.open(db, child)
            val turn = storage.beginTurn().second
            val retained = storage.commitIfAt(
                turn.revertClock, turn.turnClock, turn.mainTrackIndex, listOf(input), timestamp = created + 1.seconds,
            )
            assertEquals(created + 1.seconds, db.checkBoundaries(child))
            assertTrue(storage.stopTurn(turn.turnClock))
            val grandchild = sessions.spawnSubagent(child, settings.copy(name = "grandchild"), input).agentId
            assertEquals(db.checkBoundaries(grandchild), db.checkBoundaries(child))
            storage.appendMessageCommit("discard", timestamp = created + 2.seconds)
            assertEquals(created + 2.seconds, db.checkBoundaries(child))
            val head = storage.revertTo(turn.revertClock, turn.turnClock, retained, resume = false)
            // A retained user input is parked with Completed.Success when resume is false.
            assertEquals(retained + 1L, head.headIndex)
            assertEquals(storage.getCommitsIn(head.headIndex..head.headIndex).single().createdAt, db.checkBoundaries(child))
            storage.revertTo(head.revertClock, turn.turnClock, 0L, resume = false)
            assertEquals(null to null, db.timestamps(child))
        }
    }

    test("renaming changes only the stored name and session rename remains root-only") {
        withAgentTree { db, sessions, root, child ->
            for (id in listOf(root, child)) {
                val storage = PostgresAgentStorage.open(db, id)
                val turn = storage.beginTurn().second
                val head = storage.currentHead()
                val timestamps = db.timestamps(id)
                val history = storage.getCommitsIn(1L..head.headIndex)
                val name = "renamed-${id.value}"
                sessions.renameAgent(id, "  $name  ")
                assertEquals(name, sessions.getAgentName(id))
                assertEquals(head, storage.currentHead())
                assertEquals(turn.turnClock, storage.currentTurnStop().turnClock)
                assertEquals(timestamps, db.timestamps(id))
                assertEquals(history, storage.getCommitsIn(1L..head.headIndex))
                assertTrue(storage.stopTurn(turn.turnClock))
            }
            assertFailsWith<AgentNotFound> { sessions.renameAgent(AgentId(Int.MAX_VALUE), "missing") }
            assertFailsWith<SessionNotFound> { sessions.renameSession(child, "invalid") }
            sessions.renameSession(root, "session")
            assertEquals("session", sessions.getAgentName(root))
            assertEquals("renamed-${child.value}", sessions.getAgentName(child))
        }
    }
}
