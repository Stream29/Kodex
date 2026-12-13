package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresChannelBinding
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.PostgresInstantColumnType
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.insertTestAgent
import io.github.stream29.kodex.agentstorage.postgres.insertTestSession
import io.github.stream29.kodex.agentstorage.postgres.readPgTestEnv
import io.github.stream29.kodex.agentstorage.postgres.withIsolatedPostgresDatabaseSuspend
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.TextColumnType
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private fun await(callId: String, deadline: Instant) =
    PendingAwait(callId, arguments = AwaitEventArguments("Await $callId", timeoutSeconds = 1), timeoutAt = deadline)

private data class StoredWakeup(val agentId: AgentId, val commandId: String, val deadline: Instant, val payload: String)

private suspend fun PostgresDatabase.wakeups(): List<StoredWakeup> = suspendTransaction {
    checkNotNull(exec("SELECT agent_id, command_id, deliver_after, payload_json FROM pg_wakeup_outbox ORDER BY id") { rows ->
        buildList {
            while (rows.next()) {
                val time = rows.getObject(3, OffsetDateTime::class.java).toInstant()
                add(StoredWakeup(
                    AgentId(rows.getInt(1)), rows.getString(2),
                    Instant.fromEpochSeconds(time.epochSecond, time.nano), rows.getString(4),
                ))
            }
        }
    })
}

private fun PostgresDatabase.seed() = transaction {
    insertTestAgent(12)
    insertTestSession(12)
    insertTestAgent(13, root = 12, parent = 12)
}

private suspend fun PostgresDatabase.enqueue(commandId: String, deadline: Instant, notify: Boolean = false) =
    suspendTransaction {
        exec(
            """
            INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, deliver_after, created_at)
            VALUES (12, ?, '{}', ?, statement_timestamp())
            """.trimIndent(),
            args = listOf(TextColumnType() to commandId, PostgresInstantColumnType() to deadline),
        )
        if (notify) exec(
            "SELECT pg_notify(?, '')",
            args = listOf(TextColumnType() to outboxReadyChannel(config.schema)),
        )
    }

private suspend fun PostgresDatabase.waitUntilEmpty() = withTimeout(5.seconds) {
    while (wakeups().isNotEmpty()) delay(15.milliseconds)
}

val wakeupOutboxWorkerTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("due rows are delivered cleanly and future rows report positive nextFutureDelay") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seed()
            val now = Clock.System.now()
            db.jdbcDataSource.connection.use { assertNull(it.nextFutureDelay()) }
            db.enqueue("future-row", now + 60.seconds)
            db.jdbcDataSource.connection.use {
                val delay = it.nextFutureDelay()
                assertTrue(delay != null && delay > 0.seconds)
            }
            db.enqueue("probe", now - 1.seconds)
            val delivered = Channel<String>(Channel.UNLIMITED)
            coroutineScope {
                WakeupOutboxWorker(db, this, { _, entry -> delivered.send(entry.commandId) }).use {
                    assertEquals("probe", withTimeout(5.seconds) { delivered.receive() })
                    withTimeout(5.seconds) {
                        while (db.wakeups().any { it.commandId == "probe" }) delay(15.milliseconds)
                    }
                    assertEquals(listOf("future-row"), db.wakeups().map { it.commandId })
                    assertTrue(delivered.tryReceive().isFailure)
                }
            }
        }
    }

    test("await timeout writes deduplicate and follow replacement, settlement, and revert") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seed()
            val agent = AgentId(12)
            val storage = PostgresAgentStorage.open(db, agent)
            val sibling = PostgresAgentStorage.open(db, AgentId(13))
            val (_, turn) = storage.beginTurn()
            val (_, siblingTurn) = sibling.beginTurn()
            val deadline = Instant.parse("2040-01-01T12:34:56.123456Z")
            val original = await("original", deadline)
            val replacement = await("replacement", deadline + 30.seconds)
            val other = await("other", deadline)
            suspend fun recordSnapshot(await: PendingAwait) {
                storage.commitIfAt(turn.revertClock, turn.turnClock, null, listOf(UnstableSnapshot(listOf(await))))
            }
            val beforeCommit = storage.currentHead()
            db.transaction { exec("ALTER TABLE pg_wakeup_outbox ADD CONSTRAINT reject_original CHECK (command_id NOT LIKE '%:original')") }
            assertFailsWith<PostgresFailure> { recordSnapshot(original) }
            assertEquals(beforeCommit, storage.currentHead())
            assertFailsWith<PostgresFailure> {
                storage.addPendingIfAt(turn.revertClock, turn.turnClock, original, Clock.System.now())
            }
            assertEquals(beforeCommit, storage.currentHead())
            assertTrue(db.wakeups().isEmpty())
            db.transaction { exec("ALTER TABLE pg_wakeup_outbox DROP CONSTRAINT reject_original") }
            val added = storage.addPendingIfAt(turn.revertClock, turn.turnClock, original, Clock.System.now())
            assertEquals(beforeCommit.headIndex + 1, added)
            val originalRow = db.wakeups().single()
            val originalId = awaitTimeoutCommandId(turn.revertClock, original.callId)
            assertEquals(StoredWakeup(agent, originalId, deadline, originalRow.payload), originalRow)
            assertEquals(
                TurnControl.AwaitTimeout(originalId, turn.revertClock, original.callId),
                TurnControlJson.decodeFromString(TurnControl.serializer(), originalRow.payload),
            )
            recordSnapshot(original)
            assertEquals(listOf(originalRow), db.wakeups())

            // Reject the new outbox insert after appending the snapshot and deleting the old timer.
            val beforeReplace = storage.currentHead()
            db.transaction { exec("ALTER TABLE pg_wakeup_outbox ADD CONSTRAINT reject_replacement CHECK (command_id NOT LIKE '%:replacement')") }
            assertFailsWith<PostgresFailure> {
                storage.replacePendingIfAt(turn.revertClock, turn.turnClock, original, replacement, Clock.System.now())
            }
            assertEquals(beforeReplace, storage.currentHead())
            assertEquals(listOf(originalRow), db.wakeups())
            db.transaction { exec("ALTER TABLE pg_wakeup_outbox DROP CONSTRAINT reject_replacement") }
            storage.replacePendingIfAt(turn.revertClock, turn.turnClock, original, replacement, Clock.System.now())
            val replacementRow = db.wakeups().single()
            assertEquals(awaitTimeoutCommandId(turn.revertClock, replacement.callId), replacementRow.commandId)
            assertEquals(replacement.timeoutAt, replacementRow.deadline)

            storage.settlePendingIfAt(turn.revertClock, turn.turnClock, replacement, completed = null)
            assertTrue(db.wakeups().isEmpty())
            recordSnapshot(other)
            sibling.commitIfAt(siblingTurn.revertClock, siblingTurn.turnClock, null, listOf(UnstableSnapshot(listOf(other))))
            db.enqueue("unrelated-wakeup", deadline)
            storage.revertTo(turn.revertClock, turn.turnClock, storage.currentHead().headIndex)
            assertEquals(
                listOf(AgentId(13) to awaitTimeoutCommandId(siblingTurn.revertClock, other.callId), agent to "unrelated-wakeup"),
                db.wakeups().map { it.agentId to it.commandId },
            )
        }
    }

    test("LISTEN interrupts idle sleep and the deadline wakes the worker before its sweep") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seed()
            val storage = PostgresAgentStorage.open(db, AgentId(12))
            val (_, turn) = storage.beginTurn()
            val delivered = Channel<Pair<WakeupOutboxEntry, Instant>>(Channel.UNLIMITED)
            coroutineScope {
                db.enqueue("probe", Clock.System.now())
                WakeupOutboxWorker(db, this, { _, entry -> delivered.send(entry to Clock.System.now()) }, outboxSweepInterval = 30.seconds).use {
                    assertEquals("probe", withTimeout(5.seconds) { delivered.receive() }.first.commandId)
                    db.waitUntilEmpty()
                    val deadline = Clock.System.now() + 1.seconds
                    val timer = await("timer", deadline)
                    storage.commitIfAt(turn.revertClock, turn.turnClock, null, listOf(UnstableSnapshot(listOf(timer))))
                    val (entry, at) = withTimeout(5.seconds) { delivered.receive() }
                    assertEquals(awaitTimeoutCommandId(turn.revertClock, timer.callId), entry.commandId)
                    assertTrue(at >= deadline, "Delivered at $at before deadline $deadline")
                    assertEquals(
                        TurnControl.AwaitTimeout(entry.commandId, turn.revertClock, timer.callId),
                        TurnControlJson.decodeFromJsonElement(TurnControl.serializer(), entry.payload),
                    )
                    db.waitUntilEmpty()
                }
            }
        }
    }

    test("delivery timeout rolls back the claim, does not block later rows, and is retried before distant work") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seed()
            val now = Clock.System.now()
            db.enqueue("timed-out", now)
            db.enqueue("ready", now)
            db.enqueue("distant", now + 60.seconds)
            val attempts = AtomicInteger()
            val delivered = Channel<String>(Channel.UNLIMITED)
            coroutineScope {
                WakeupOutboxWorker(db, this, delivery = { _, entry ->
                    if (entry.commandId == "timed-out" && attempts.incrementAndGet() == 1) awaitCancellation()
                    delivered.send(entry.commandId)
                }, outboxSweepInterval = 100.milliseconds, deliveryTimeout = 200.milliseconds).use {
                    assertEquals("ready", withTimeout(5.seconds) { delivered.receive() })
                    assertEquals("timed-out", withTimeout(5.seconds) { delivered.receive() })
                    withTimeout(5.seconds) {
                        while (db.wakeups().map { it.commandId } != listOf("distant")) delay(15.milliseconds)
                    }
                    assertEquals(2, attempts.get())
                }
            }
        }
    }

    test("a second worker skips an in-flight locked row without duplicate delivery") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seed()
            db.enqueue("locked", Clock.System.now())
            db.enqueue("available", Clock.System.now())
            val claimed = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val delivered = Channel<String>(Channel.UNLIMITED)
            coroutineScope {
                WakeupOutboxWorker(db, this, delivery = { _, entry ->
                    if (entry.commandId == "locked") {
                        claimed.complete(Unit)
                        release.await()
                    }
                    delivered.send(entry.commandId)
                }, deliveryTimeout = 10.seconds).use {
                    withTimeout(5.seconds) { claimed.await() }
                    WakeupOutboxWorker(db, this, delivery = { _, entry -> delivered.send(entry.commandId) }).use {
                        assertEquals("available", withTimeout(5.seconds) { delivered.receive() })
                        release.complete(Unit)
                        assertEquals("locked", withTimeout(5.seconds) { delivered.receive() })
                        db.waitUntilEmpty()
                        assertTrue(delivered.tryReceive().isFailure)
                    }
                }
            }
        }
    }

    test("single-connection pool uses short polling, reuses the locked connection in delivery, and yields between rows") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 1) { db ->
            db.seed()
            val now = Clock.System.now()
            db.enqueue("single-1", now)
            db.enqueue("single-2", now)
            db.enqueue("single-3", now)
            val delivered = Channel<Pair<String, Int>>(Channel.UNLIMITED)
            coroutineScope {
                WakeupOutboxWorker(db, this, delivery = { conn, entry ->
                    // Pre-check query runs on the worker's own locked connection (no nested pool borrow!).
                    val agentFromSameConn = conn.prepareStatement("SELECT agent_id FROM agents WHERE agent_id = ?").use { stmt ->
                        stmt.setInt(1, entry.agentId.value)
                        stmt.executeQuery().use { rs -> check(rs.next()); rs.getInt(1) }
                    }
                    delivered.send(entry.commandId to agentFromSameConn)
                }, outboxSweepInterval = 30.seconds).use {
                    val received = List(3) { withTimeout(5.seconds) { delivered.receive() } }
                    assertEquals(listOf("single-1" to 12, "single-2" to 12, "single-3" to 12), received)
                    db.waitUntilEmpty()
                }
            }
        }
    }

    test("small pool bounds delivery by monotonic borrow budget strictly under connectionTimeoutMillis / 4") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 2) { baseDb ->
            baseDb.seed()
            val env = readPgTestEnv()
            val constrainedConfig = PostgresConfig(
                host = env.host,
                port = env.port,
                database = env.database,
                schema = baseDb.config.schema,
                sslMode = PostgresSslMode.Disable,
                channelBinding = PostgresChannelBinding.Disable,
                appPool = PostgresPoolConfig(
                    poolName = "small-budget-${baseDb.config.schema}",
                    maximumPoolSize = 2,
                    minimumIdle = 0,
                    connectionTimeoutMillis = 1_000L,
                ),
            )
            PostgresDatabase.open(constrainedConfig, env.appCredentials).use { smallDb ->
                baseDb.enqueue("slow-budget", Clock.System.now())
                val firstAttemptElapsed = CompletableDeferred<kotlin.time.Duration>()
                val attempts = AtomicInteger(0)
                val delivered = Channel<String>(Channel.UNLIMITED)
                coroutineScope {
                    WakeupOutboxWorker(
                        database = smallDb,
                        scope = this,
                        delivery = { _, entry ->
                            if (attempts.incrementAndGet() == 1) {
                                val started = TimeSource.Monotonic.markNow()
                                try {
                                    awaitCancellation()
                                } finally {
                                    firstAttemptElapsed.complete(started.elapsedNow())
                                }
                            }
                            delivered.send(entry.commandId)
                        },
                        outboxSweepInterval = 30.seconds,
                        // Intentionally much larger than connectionTimeoutMillis / 4 (250ms).
                        deliveryTimeout = 10.seconds,
                    ).use {
                        val elapsed = withTimeout(5.seconds) { firstAttemptElapsed.await() }
                        assertTrue(
                            elapsed < 500.milliseconds,
                            "Expected small-pool borrow budget (< 250ms) to cancel stalled delivery promptly, took $elapsed",
                        )
                        assertEquals("slow-budget", withTimeout(5.seconds) { delivered.receive() })
                        baseDb.waitUntilEmpty()
                    }
                }
            }
        }
    }
}
