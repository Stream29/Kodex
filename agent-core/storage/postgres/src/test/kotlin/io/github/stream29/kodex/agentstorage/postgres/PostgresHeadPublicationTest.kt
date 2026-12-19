package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.insert
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock

internal val postgresHeadPublisherTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("a failed in-flight send cannot erase the newer generation or block another agent") {
        val owner = Job()
        val first = TimelineHead(RevertClock(1), 20)
        val latest = TimelineHead(RevertClock(2), 3)
        val parent = AgentId(1)
        val other = AgentId(2)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val delivered = Channel<Pair<AgentId, TimelineHead>>(Channel.UNLIMITED)
        val stopped = CompletableDeferred<Unit>()
        val enqueue = CoroutineScope(owner).postgresHeadPublisher { id, head ->
            if (id == parent && head == first) {
                started.complete(Unit)
                release.await()
                error("Redis offline")
            }
            delivered.send(id to head)
            if (id == parent) {
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
        }
        try {
            withTimeout(5_000) {
                enqueue(parent, first)
                started.await()
                enqueue(parent, first.copy(headIndex = 21))
                enqueue(parent, latest)
                enqueue(parent, first.copy(headIndex = 99))
                enqueue(parent, latest.copy(headIndex = 2))
                enqueue(other, first)
                release.complete(Unit)
                assertEquals(other to first, delivered.receive())
                assertEquals(parent to latest, delivered.receive())
            }
        } finally {
            owner.cancelAndJoin()
        }
        assertTrue(stopped.isCompleted)
    }
}

private fun pg(key: String): String? = System.getenv("KODEX_TEST_PG_$key")

internal val postgresHeadCommitTest by testSuite(
    testConfig = if (pg("DATABASE").isNullOrBlank()) TestConfig.disable() else TestConfig.testScope(isEnabled = false),
) {
    test("commit notifies after durability; rollback, no-op and Revert do not publish") {
        val schema = "heads_${UUID.randomUUID().toString().replace("-", "")}"
        val config = PostgresConfig(
            host = pg("HOST") ?: "127.0.0.1", port = pg("PORT")?.toInt() ?: 5432,
            database = checkNotNull(pg("DATABASE")), schema = schema, sslMode = PostgresSslMode.Disable,
        )
        val credentials = PostgresCredentials(pg("USER") ?: System.getProperty("user.name"), pg("PASSWORD").orEmpty())
        PostgresDatabase.open(config, credentials).use { db ->
            db.transaction { exec("CREATE SCHEMA $schema") }
            try {
                ensureKodexPostgresSchema(db)
                val root = AgentId(1)
                val settings = KodexAgentSettings(
                    cwd = AgentCwd("test-env", "/test"),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test", OpenAiModelId("test"))),
                )
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = root.value
                        it[sessionType] = PostgresSessionType.Active.wireName
                        it[cwdEnvironment] = settings.cwd.environmentId
                        it[cwdPath] = settings.cwd.path
                        it[providerConfig] = settings.runner.providerConfig
                    }
                }
                val owner = Job()
                val attempted = Channel<TimelineHead>(Channel.UNLIMITED)
                val enqueue = CoroutineScope(owner).postgresHeadPublisher { _, head ->
                    attempted.send(head)
                    error("Redis offline after commit")
                }
                try {
                    val heads = mutableListOf<TimelineHead>()
                    val storage = PostgresAgentStorage.open(db, root, onHistoryChanged = { head, _ ->
                        heads += head
                        enqueue(root, head)
                    })
                    val epoch = storage.currentHead().revertClock
                    storage.commitInitial(epoch, listOf(settings), Clock.System.now())
                    assertEquals(storage.currentHead(), withTimeout(5_000) { attempted.receive() })
                    val entry = storage.createAskUser(
                        RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Name", "Project name?"))),
                    )
                    val committed = storage.currentHead()
                    assertEquals(committed, withTimeout(5_000) { attempted.receive() })
                    assertFailsWith<IllegalStateException> {
                        storage.answerAskUser(
                            entry.askId, RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("name")))),
                            Clock.System.now(), epoch,
                        ) { _, _ -> error("roll back after appending the answer") }
                    }
                    assertFalse(storage.removePendingAskUser(AskId(99), epoch))
                    assertEquals(committed, storage.currentHead())
                    val reverted = storage.revertTo(
                        epoch, storage.currentMainTrackFrontier().turnClock, 1, resume = false, commandId = "rewind",
                    )
                    assertEquals(reverted, storage.currentHead())
                    assertEquals(reverted.revertClock.value, storage.cacheNonce.value)
                    assertEquals(reverted.headIndex, storage.latestIndexFlow.value)
                    assertEquals(listOf(TimelineHead(epoch, 1), committed), heads)
                } finally {
                    owner.cancelAndJoin()
                }
            } finally {
                db.transaction { exec("DROP SCHEMA $schema CASCADE") }
            }
        }
    }
}
