@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agentschedule.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresChannelBinding
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.outboxReadyChannel
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.markAgentCompletedInTransaction
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import org.postgresql.PGConnection
import java.sql.Connection
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private suspend fun <T> withIsolatedSchedulePostgres(block: suspend (PostgresDatabase) -> T): T =
    openScheduleTestDatabase().use { block(it.database) }

private fun openScheduleTestDatabase(): ScheduleTestDatabase {
    val host = System.getenv("KODEX_TEST_PG_HOST")?.takeIf(String::isNotBlank) ?: "127.0.0.1"
    val port = System.getenv("KODEX_TEST_PG_PORT")?.toIntOrNull()
        ?: error("KODEX_TEST_PG_PORT must be set to run PostgreSQL schedule tests.")
    val database = System.getenv("KODEX_TEST_PG_DB")?.takeIf(String::isNotBlank) ?: "kodex_test"
    val appUser = System.getenv("KODEX_TEST_PG_USER")?.takeIf(String::isNotBlank) ?: "kodex_app"
    val appPassword = System.getenv("KODEX_TEST_PG_PASSWORD")?.takeIf(String::isNotBlank) ?: "kodex_app_secret_pw"
    val creds = PostgresCredentials(appUser, appPassword)
    val schemaName = "sched_${Random.nextLong().toULong().toString(16)}"

    val adminConfig = PostgresConfig(
        host = host,
        port = port,
        database = database,
        schema = "public",
        sslMode = PostgresSslMode.Disable,
        channelBinding = PostgresChannelBinding.Disable,
        appPool = PostgresPoolConfig(poolName = "admin-$schemaName", maximumPoolSize = 2, minimumIdle = 0),
    )
    val admin = PostgresDatabase.open(adminConfig, creds)
    try {
        admin.transaction { exec("CREATE SCHEMA \"$schemaName\"") }
        val testConfig = adminConfig.copy(
            schema = schemaName,
            socketTimeoutSeconds = 15,
            appPool = PostgresPoolConfig(poolName = "sched-$schemaName", maximumPoolSize = 4, minimumIdle = 1),
        )
        val db = PostgresDatabase.open(testConfig, creds)
        try {
            initializeKodexPostgresSchema(db)
            return ScheduleTestDatabase(admin, schemaName, db, creds)
        } catch (failure: Throwable) {
            runCatching { db.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    } catch (failure: Throwable) {
        runCatching { dropScheduleTestSchema(admin, schemaName) }.exceptionOrNull()?.let(failure::addSuppressed)
        runCatching { admin.close() }.exceptionOrNull()?.let(failure::addSuppressed)
        throw failure
    }
}

private class ScheduleTestDatabase(
    private val admin: PostgresDatabase,
    private val schema: String,
    val database: PostgresDatabase,
    private val credentials: PostgresCredentials,
) : AutoCloseable {
    private val useLock = Mutex()

    suspend fun <T> withCleanSchedules(block: suspend (PostgresDatabase) -> T): T = useLock.withLock {
        database.transaction { exec("TRUNCATE agents, sessions, schedules RESTART IDENTITY CASCADE") }
        block(database)
    }

    fun openPeer(name: String, maximumPoolSize: Int = 2): PostgresDatabase = PostgresDatabase.open(
        database.config.copy(
            applicationName = "$schema-$name",
            appPool = PostgresPoolConfig(poolName = "$schema-$name", maximumPoolSize = maximumPoolSize, minimumIdle = 0),
        ),
        credentials,
    )

    override fun close() = admin.use {
        try {
            database.close()
        } finally {
            dropScheduleTestSchema(admin, schema)
        }
    }
}

private fun dropScheduleTestSchema(admin: PostgresDatabase, schema: String) {
    admin.transaction { exec("DROP SCHEMA IF EXISTS \"$schema\" CASCADE") }
}

private fun JdbcTransaction.seedAgent(id: Int, root: Int = id, parent: Int? = null) {
    AgentsTable.insert {
        it[agentId] = id
        it[rootAgentId] = root
        it[parentAgentId] = parent
        it[cwdEnvironment] = "test"
        it[cwdPath] = "/work"
        it[providerConfig] = AgentProviderConfig.Responses(providerId = "schedule-test", model = OpenAiModelId("synthetic"))
    }
}

private fun JdbcTransaction.seedRoot(id: Int) {
    seedAgent(id)
    SessionsTable.insert {
        it[rootAgentId] = id
        it[cwdEnvironment] = "test"
        it[cwdPath] = "/work"
    }
}

private data class WakeupRow(val agentId: AgentId, val commandId: String, val event: StableScheduleEvent)

private fun wakeupFor(schedule: ScheduleRecord): WakeupRow = WakeupRow(
    schedule.agentId,
    "schedule:${schedule.scheduleId}:${schedule.triggerAt}",
    StableScheduleEvent(schedule.scheduleId, schedule.description),
)

private suspend fun PostgresDatabase.readWakeups(): List<WakeupRow> = suspendTransaction {
    checkNotNull(exec("SELECT agent_id, command_id, payload_json, deliver_after = created_at FROM pg_wakeup_outbox ORDER BY id") { rows ->
        buildList {
            while (rows.next()) {
                val commandId = rows.getString(2)
                val control = assertIs<TurnControl.Steer>(
                    TurnControlJson.decodeFromString(TurnControl.serializer(), rows.getString(3)),
                )
                assertEquals(commandId, control.commandId)
                assertTrue(rows.getBoolean(4), "Schedule wakeups must use the immediate delivery default")
                add(
                    WakeupRow(
                        AgentId(rows.getInt(1)),
                        commandId,
                        assertIs<StableScheduleEvent>(control.events.single()),
                    ),
                )
            }
        }
    })
}

private suspend fun <T> PostgresDatabase.withHeldTestTransaction(block: suspend (Connection) -> T): T =
    jdbcDataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            block(connection)
        } finally {
            connection.rollback()
        }
    }

private suspend fun PostgresDatabase.awaitBlockedBackend(blockerPid: Int): Int = withTimeout(5.seconds) {
    var blockedPid: Int?
    do {
        blockedPid = suspendTransaction {
            exec("SELECT pid FROM pg_stat_activity WHERE $blockerPid = ANY(pg_blocking_pids(pid))") { rows ->
                if (rows.next()) rows.getInt(1) else null
            }
        }
        if (blockedPid == null) delay(20.milliseconds)
    } while (blockedPid == null)
    checkNotNull(blockedPid)
}

val postgresScheduleRepositoryTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val shared = testFixture { openScheduleTestDatabase() } closeWith { close() }

    test("two roots share the due queue but not schedule ownership or cascades") {
        runTest {
            shared().withCleanSchedules { db ->
                db.transaction {
                    seedRoot(1)
                    seedRoot(2)
                }

                val repo = backgroundScope.PostgresScheduleRepository(db)
                val first = AgentId(1)
                val second = AgentId(2)
                val created = Instant.fromEpochSeconds(0)
                val early = Instant.fromEpochSeconds(10)
                val late = Instant.fromEpochSeconds(20)
                val later = repo.create(first, late, description = "first root", createdAt = created)
                assertEquals(1L, later.scheduleId)

                val earlier = repo.create(second, early, description = "second root", createdAt = created)
                assertEquals(2L, earlier.scheduleId)
                assertEquals(earlier, repo.get(earlier.scheduleId))
                assertEquals(listOf(later), repo.list(first))
                assertEquals(listOf(earlier), repo.list(second))
                assertEquals(listOf(earlier, later), repo.listDue(late))
                assertEquals(listOf(earlier, later), repo.listAll())
                assertEquals(early, repo.nextTriggerAt.value)

                db.transaction { AgentsTable.deleteWhere { agentId eq second.value } }
                assertNull(repo.get(earlier.scheduleId))
                assertEquals(listOf(later), repo.list(first))
                repo.refreshNextTriggerAt()
                assertEquals(late, repo.nextTriggerAt.value)
                db.transaction { AgentsTable.deleteWhere { agentId eq 1 } }
                repo.refreshNextTriggerAt()
                assertNull(repo.get(later.scheduleId))
                assertNull(repo.nextTriggerAt.value)
            }
        }
    }

    test("persists schedules in PostgreSQL, preserves sub-second TIMESTAMPTZ ordering, and reloads earliest trigger on reopen") {
        runTest {
            shared().withCleanSchedules { db ->
                db.transaction { seedRoot(7) }
                val dispatcher = StandardTestDispatcher(testScheduler)
                val repo = backgroundScope.PostgresScheduleRepository(db, dispatcher)
                assertNull(repo.nextTriggerAt.value)

                val created = Instant.parse("2026-11-15T10:00:00Z")
                val exactSecond = Instant.parse("2026-11-15T10:05:00Z")
                val plusHalfSecond = Instant.parse("2026-11-15T10:05:00.500Z")
                val advanced = Instant.parse("2026-11-15T10:10:00Z")

                val later = repo.create(agentId = AgentId(7), triggerAt = plusHalfSecond, cron = "*/5 * * * *", description = "half", createdAt = created)
                val earlier = repo.create(agentId = AgentId(7), triggerAt = exactSecond, cron = null, description = "exact", createdAt = created)

                assertEquals(exactSecond, repo.nextTriggerAt.value)
                assertEquals(listOf(earlier, later), repo.list(agentId = AgentId(7)))
                assertEquals(listOf(earlier), repo.listDue(exactSecond))
                assertEquals(listOf(earlier, later), repo.listDue(plusHalfSecond))

                val reopened = backgroundScope.PostgresScheduleRepository(db, dispatcher)
                assertEquals(exactSecond, reopened.nextTriggerAt.value)

                assertTrue(reopened.delete(earlier.scheduleId))
                assertEquals(plusHalfSecond, reopened.nextTriggerAt.value)

                assertTrue(reopened.advance(later.scheduleId, advanced))
                assertFalse(reopened.advance(999L, advanced))
                assertEquals(advanced, reopened.nextTriggerAt.value)

                assertTrue(reopened.delete(later.scheduleId))
                assertNull(reopened.nextTriggerAt.value)

                // Schedule IDs remain strictly monotonic even after deleting all existing schedules.
                val afterEmpty = reopened.create(agentId = AgentId(7), triggerAt = advanced, cron = null, description = "monotonic", createdAt = created)
                assertEquals(3L, afterEmpty.scheduleId)
                assertTrue(reopened.delete(afterEmpty.scheduleId))

                assertFailsWith<IllegalArgumentException> {
                    reopened.create(agentId = AgentId(7), triggerAt = exactSecond, cron = "bad", description = "x", createdAt = created)
                }
            }
        }
    }

    test("ordered catalog and atomic edits preserve identity and publish changes only after successful writes") {
        runTest {
            shared().withCleanSchedules { db ->
                db.transaction {
                    for (id in 7..8) seedRoot(id)
                }
                val repo = backgroundScope.PostgresScheduleRepository(db, StandardTestDispatcher(testScheduler))
                val created = Instant.parse("2026-11-15T10:00:00Z")
                val earlier = Instant.parse("2026-11-15T10:05:00Z")
                val later = Instant.parse("2026-11-15T10:10:00Z")
                assertEquals(0L, repo.changesNonce.value)
                val edited = repo.create(AgentId(7), later, null, "original", created)
                val tied = repo.create(AgentId(8), later, null, "tied", created)
                val first = repo.create(AgentId(8), earlier, null, "first", created)
                assertEquals(listOf(first, edited, tied), repo.listAll())
                assertEquals(edited, repo.get(edited.scheduleId))
                assertEquals(3L, repo.changesNonce.value)

                val cron = assertNotNull(repo.update(edited.scheduleId, earlier, " */5 * * * * ", "recurring"))
                assertEquals(edited.copy(triggerAt = earlier, cron = "*/5 * * * *", description = "recurring"), cron)
                assertEquals(listOf(cron, first, tied), repo.listAll())
                assertEquals(4L, repo.changesNonce.value)

                assertFalse(repo.claimAndFireDue(created))
                assertEquals(4L, repo.changesNonce.value)
                assertTrue(repo.claimAndFireDue(earlier))
                val renamed = assertNotNull(repo.update(cron.scheduleId) { it.copy(description = "") })
                assertEquals(cron.copy(triggerAt = later, description = ""), renamed)
                assertEquals(6L, repo.changesNonce.value)

                assertFailsWith<IllegalArgumentException> { repo.update(edited.scheduleId, later, "bad cron", "rejected") }
                assertNull(repo.update(Long.MAX_VALUE, later, null, "absent"))
                assertNull(repo.get(Long.MAX_VALUE))
                assertEquals(renamed, repo.get(edited.scheduleId))
                assertEquals(6L, repo.changesNonce.value)

                assertEquals(
                    renamed.copy(triggerAt = earlier, cron = null),
                    repo.update(edited.scheduleId, earlier, null, renamed.description),
                )
                assertTrue(repo.advance(edited.scheduleId, later))
                assertTrue(repo.delete(edited.scheduleId))
                assertTrue(repo.claimAndFireDue(earlier))
                assertFalse(repo.claimAndFireDue(earlier))
                assertNull(repo.get(first.scheduleId))
                assertEquals(10L, repo.changesNonce.value)
                assertEquals(later, repo.nextTriggerAt.value)
                assertEquals(listOf(tied), repo.listAll())
            }
        }
    }

    test("child cannot create schedules or list its root's schedules, and root deletion cascades only its own schedules") {
        runTest {
            shared().withCleanSchedules { db ->
                db.transaction {
                    for (root in listOf(20, 10)) seedRoot(root)
                    seedAgent(11, root = 20, parent = 20)
                }

                val dispatcher = StandardTestDispatcher(testScheduler)
                val repo = backgroundScope.PostgresScheduleRepository(db, dispatcher)
                val created = Instant.parse("2026-11-15T10:00:00Z")
                val t1 = Instant.parse("2026-11-15T10:01:00Z")
                val t2 = Instant.parse("2026-11-15T10:02:00Z")
                val t3 = Instant.parse("2026-11-15T10:03:00Z")

                repo.create(agentId = AgentId(20), triggerAt = t1, cron = null, description = "root", createdAt = created)
                val invalid = assertFailsWith<NonRootScheduleTargetException> {
                    repo.create(agentId = AgentId(11), triggerAt = t2, cron = null, description = "child", createdAt = created)
                }
                assertEquals(AgentId(11), invalid.agentId)
                assertTrue(repo.list(AgentId(11)).isEmpty())
                assertEquals(1, repo.listAll().size)
                val survivor = repo.create(agentId = AgentId(10), triggerAt = t3, cron = null, description = "other-session", createdAt = created)
                assertEquals(t1, repo.nextTriggerAt.value)

                db.transaction { AgentsTable.deleteWhere { agentId eq 20 } }
                repo.refreshNextTriggerAt()

                assertTrue(repo.list(AgentId(20)).isEmpty())
                assertTrue(repo.list(AgentId(11)).isEmpty())
                assertEquals(listOf(survivor), repo.list(AgentId(10)))
                assertEquals(t3, repo.nextTriggerAt.value)

            }
        }
    }

    test("create, advance, and delete leave the projection unchanged when their writes fail") {
        runTest {
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    seedRoot(7)
                    exec(
                        """
                        CREATE FUNCTION reject_sched_fn() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            RAISE EXCEPTION 'injected schedule failure';
                        END;
                        $$
                        """.trimIndent(),
                    )
                }
                val repo = backgroundScope.PostgresScheduleRepository(db, StandardTestDispatcher(testScheduler))
                val first = Instant.fromEpochSeconds(10)
                val changed = Instant.fromEpochSeconds(20)

                db.transaction { exec("CREATE TRIGGER reject_insert AFTER INSERT ON schedules FOR EACH ROW EXECUTE FUNCTION reject_sched_fn()") }
                assertFailsWith<PostgresFailure> { repo.create(AgentId(7), first, null, "rollback", first) }
                assertNull(repo.nextTriggerAt.value)
                assertEquals(0L, repo.changesNonce.value)
                assertTrue(repo.list(AgentId(7)).isEmpty())

                db.transaction { exec("DROP TRIGGER reject_insert ON schedules") }
                val saved = repo.create(AgentId(7), first, null, "saved", first)
                assertEquals(first, repo.nextTriggerAt.value)

                db.transaction { exec("CREATE TRIGGER reject_update AFTER UPDATE ON schedules FOR EACH ROW EXECUTE FUNCTION reject_sched_fn()") }
                assertFailsWith<PostgresFailure> { repo.advance(saved.scheduleId, changed) }
                assertFailsWith<PostgresFailure> { repo.update(saved.scheduleId, changed, null, "rollback") }
                assertEquals(first, repo.nextTriggerAt.value)

                db.transaction { exec("CREATE TRIGGER reject_delete AFTER DELETE ON schedules FOR EACH ROW EXECUTE FUNCTION reject_sched_fn()") }
                assertFailsWith<PostgresFailure> { repo.delete(saved.scheduleId) }
                assertEquals(first, repo.nextTriggerAt.value)
                assertEquals(listOf(saved), repo.list(AgentId(7)))
                assertEquals(1L, repo.changesNonce.value)
            }
        }
    }

    test("root cascade updates local projection only on the after-commit refresh") {
        runTest {
            shared().withCleanSchedules { db ->
                db.transaction { seedRoot(7) }
                val dispatcher = StandardTestDispatcher(testScheduler)
                val writer = backgroundScope.PostgresScheduleRepository(db, dispatcher)
                val first = Instant.fromEpochSeconds(10)
                writer.create(AgentId(7), first, null, "remove with session", first)
                assertFailsWith<IllegalStateException> {
                    db.transaction {
                        AgentsTable.deleteWhere { agentId eq 7 }
                        error("outer transaction rolls back")
                    }
                }
                assertEquals(first, writer.nextTriggerAt.value)
                assertEquals(1L, writer.changesNonce.value)

                db.transaction { AgentsTable.deleteWhere { agentId eq 7 } }
                assertEquals(first, writer.nextTriggerAt.value, "Do not mutate before after-commit runs")
                assertEquals(1L, writer.changesNonce.value)
                writer.refreshNextTriggerAt()
                assertNull(writer.nextTriggerAt.value, "Local projection updates synchronously after commit")
                assertEquals(2L, writer.changesNonce.value)
            }
        }
    }

    test("a claim consumes at most one due row and refreshes the earliest trigger") {
        runTest {
            shared().withCleanSchedules { db ->
                db.transaction { seedRoot(7) }
                val repo = backgroundScope.PostgresScheduleRepository(db)
                val created = Instant.parse("2026-11-15T10:00:00Z")
                val dueAt = Instant.parse("2026-11-15T10:05:00Z")
                val nextCron = Instant.parse("2026-11-15T10:10:00Z")
                val futureAt = Instant.parse("2026-11-15T10:20:00Z")

                val oneShot = repo.create(AgentId(7), dueAt, null, "oneshot", created)
                val recurring = repo.create(AgentId(7), dueAt, "*/5 * * * *", "cron", created)
                val notYetDue = repo.create(AgentId(7), futureAt, null, "future", created)

                assertFalse(repo.claimAndFireDue(created))
                assertTrue(repo.claimAndFireDue(dueAt))
                assertNull(repo.get(oneShot.scheduleId))
                assertEquals(recurring, repo.get(recurring.scheduleId))
                assertEquals(dueAt, repo.nextTriggerAt.value)

                assertTrue(repo.claimAndFireDue(dueAt))
                assertFalse(repo.claimAndFireDue(dueAt))
                assertEquals(nextCron, repo.nextTriggerAt.value)
                assertEquals(listOf(recurring.copy(triggerAt = nextCron), notYetDue), repo.list(AgentId(7)))
            }
        }
    }

    test("a description-only edit queued behind a claim preserves the committed cron advance") {
        shared().withCleanSchedules { db ->
            db.transaction { seedRoot(7) }
            coroutineScope {
                val claimer = PostgresScheduleRepository(db)
                val editor = PostgresScheduleRepository(db)
                val created = Instant.parse("2026-11-15T10:00:00Z")
                val due = Instant.parse("2026-11-15T10:05:00Z")
                val next = Instant.parse("2026-11-15T10:10:00Z")
                val schedule = claimer.create(AgentId(7), due, "*/5 * * * *", "before edit", created)

                db.withHeldTestTransaction { blocker ->
                    val blockerPid = blocker.unwrap(PGConnection::class.java).backendPID
                    blocker.createStatement().use { it.execute("LOCK TABLE pg_wakeup_outbox IN ACCESS EXCLUSIVE MODE") }

                    // Stop the claim at the outbox INSERT with its schedule row lock still held.
                    val claim = async { claimer.claimAndFireDue(due) }
                    val claimPid = db.awaitBlockedBackend(blockerPid)
                    val edit = async { editor.update(schedule.scheduleId) { it.copy(description = "after edit") } }
                    db.awaitBlockedBackend(claimPid)
                    blocker.commit()

                    withTimeout(5.seconds) {
                        assertTrue(claim.await())
                        assertEquals(schedule.copy(triggerAt = next, description = "after edit"), edit.await())
                    }
                }
                assertEquals(next, editor.nextTriggerAt.value)
                assertEquals(listOf(wakeupFor(schedule)), db.readWakeups())
            }
        }
    }

    test("replicas skip a locked due row and persist exactly one wakeup per occurrence") {
        openScheduleTestDatabase().use { fixture ->
            val db = fixture.database
            db.transaction {
                seedRoot(7)
                seedRoot(8)
            }
            val created = Instant.parse("2026-11-15T10:00:00Z")
            val oneShotAt = Instant.parse("2026-11-15T10:05:00.123456789Z")
            val cronAt = Instant.parse("2026-11-15T10:05:00.500Z")
            val claimAt = Instant.parse("2026-11-15T10:06:00Z")
            val nextCron = Instant.parse("2026-11-15T10:10:00Z")
            val (oneShot, recurring) = coroutineScope {
                val writer = PostgresScheduleRepository(db)
                val oneShotId = writer.create(AgentId(7), oneShotAt, null, "once", created).scheduleId
                val oneShot = assertNotNull(writer.get(oneShotId))
                val recurring = writer.create(AgentId(8), cronAt, "*/5 * * * *", "recurring", created)
                assertEquals(Instant.parse("2026-11-15T10:05:00.123457Z"), oneShot.triggerAt)

                fixture.openPeer("replica-a").use { firstDb ->
                    fixture.openPeer("replica-b").use { secondDb ->
                        val first = PostgresScheduleRepository(firstDb)
                        val second = PostgresScheduleRepository(secondDb)

                        suspend fun raceClaims(): Int = withTimeout(5.seconds) {
                            val start = CompletableDeferred<Unit>()
                            val results = listOf(first, second).map { replica ->
                                async {
                                    start.await()
                                    replica.claimAndFireDue(claimAt)
                                }
                            }
                            start.complete(Unit)
                            results.awaitAll().count { it }
                        }

                        db.withHeldTestTransaction { blocker ->
                            blocker.prepareStatement("SELECT schedule_id FROM schedules WHERE schedule_id = ? FOR UPDATE").use {
                                it.queryTimeout = 5
                                it.setLong(1, oneShot.scheduleId)
                                it.executeQuery().use { row -> assertTrue(row.next()) }
                            }
                            assertEquals(1, raceClaims())
                            assertEquals(oneShot, first.get(oneShot.scheduleId))
                            assertEquals(recurring.copy(triggerAt = nextCron), second.get(recurring.scheduleId))
                            assertEquals(listOf(wakeupFor(recurring)), db.readWakeups())
                        }

                        assertEquals(1, raceClaims())
                        assertFalse(first.claimAndFireDue(claimAt))
                        assertFalse(second.claimAndFireDue(claimAt))
                    }
                }
                oneShot to recurring
            }

            // Both claimers are closed. The obligation survives even though the one-shot row is gone.
            fixture.openPeer("reopened").use { reopenedDb ->
                coroutineScope {
                    val reopened = PostgresScheduleRepository(reopenedDb)
                    assertNull(reopened.get(oneShot.scheduleId))
                    assertEquals(listOf(recurring.copy(triggerAt = nextCron)), reopened.listAll())
                    assertEquals(nextCron, reopened.nextTriggerAt.value)
                    assertEquals(listOf(wakeupFor(recurring), wakeupFor(oneShot)), reopenedDb.readWakeups())
                }
            }
        }
    }

    test("a deferred outbox failure rolls back both one-shot deletion and cron advancement") {
        openScheduleTestDatabase().use { fixture ->
            val db = fixture.database
            db.transaction {
                seedRoot(7)
                exec(
                    """
                    CREATE FUNCTION reject_schedule_wakeup() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        RAISE EXCEPTION 'injected schedule wakeup failure' USING ERRCODE = '23514';
                    END;
                    $$
                    """.trimIndent(),
                )
                exec(
                    """
                    CREATE CONSTRAINT TRIGGER reject_schedule_wakeup
                    AFTER INSERT ON pg_wakeup_outbox DEFERRABLE INITIALLY DEFERRED
                    FOR EACH ROW EXECUTE FUNCTION reject_schedule_wakeup()
                    """.trimIndent(),
                )
            }

            coroutineScope {
                val repo = PostgresScheduleRepository(db)
                val created = Instant.parse("2026-11-15T10:00:00Z")
                val due = Instant.parse("2026-11-15T10:05:00Z")
                val next = Instant.parse("2026-11-15T10:10:00Z")

                suspend fun assertFailedClaim(saved: ScheduleRecord) {
                    val nonce = repo.changesNonce.value
                    val failure = assertFailsWith<PostgresFailure> { repo.claimAndFireDue(due) }
                    assertEquals("23514", failure.sqlState)
                    assertEquals(due, repo.nextTriggerAt.value)
                    assertEquals(nonce, repo.changesNonce.value)
                    assertEquals(listOf(saved), repo.listAll())
                    assertTrue(db.readWakeups().isEmpty())
                }

                val oneShot = repo.create(AgentId(7), due, null, "retain one-shot", created)
                assertFailedClaim(oneShot)
                assertTrue(repo.delete(oneShot.scheduleId))
                val recurring = repo.create(AgentId(7), due, "*/5 * * * *", "retain cron", created)
                assertFailedClaim(recurring)

                db.transaction { exec("DROP TRIGGER reject_schedule_wakeup ON pg_wakeup_outbox") }
                assertTrue(repo.claimAndFireDue(due))
                assertEquals(next, repo.nextTriggerAt.value)
                assertEquals(listOf(wakeupFor(recurring)), db.readWakeups())
            }
        }
    }

    test("a committed claim wakes the outbox listener and reloads a different repository") {
        openScheduleTestDatabase().use { fixture ->
            val db = fixture.database
            db.transaction { seedRoot(7) }
            // A larger pool exercises LISTEN rather than the small-pool polling path.
            fixture.openPeer("listener", maximumPoolSize = 3).use { listenerDb ->
                coroutineScope {
                    val writer = PostgresScheduleRepository(db)
                    val reader = PostgresScheduleRepository(listenerDb)
                    val created = Instant.parse("2026-11-15T10:00:00Z")
                    val due = Instant.parse("2026-11-15T10:05:00Z")
                    val saved = writer.create(AgentId(7), due, null, "notified", created)
                    assertNull(reader.nextTriggerAt.value)

                    val listener = launch { reader.listenForChanges() }
                    try {
                        // Catch a change committed before LISTEN, then observe a change sent after LISTEN.
                        withTimeout(5.seconds) { reader.nextTriggerAt.first { it == due } }
                        val channel = outboxReadyChannel(db.config.schema)
                        db.jdbcDataSource.connection.use { outboxListener ->
                            outboxListener.createStatement().use { it.execute("LISTEN $channel") }
                            try {
                                assertTrue(writer.claimAndFireDue(due))
                                withTimeout(5.seconds) { reader.nextTriggerAt.first { it == null } }
                                withTimeout(5.seconds) {
                                    withContext(db.ioDispatcher) {
                                        val pg = outboxListener.unwrap(PGConnection::class.java)
                                        while (pg.getNotifications(250).orEmpty().none {
                                                it.name == channel && it.parameter.isEmpty()
                                            }
                                        ) {
                                            currentCoroutineContext().ensureActive()
                                        }
                                    }
                                }
                            } finally {
                                outboxListener.createStatement().use { it.execute("UNLISTEN $channel") }
                            }
                        }
                        assertNull(reader.get(saved.scheduleId))
                    } finally {
                        listener.cancelAndJoin()
                    }
                }
            }
        }
    }

    test("create atomically unarchives archived root, claimAndFireDue reopens completed root, notifyChangesInTransaction broadcasts, and small-pool polling tracks non-minimum changes") {
        openScheduleTestDatabase().use { fixture ->
            val db = fixture.database
            val archivedAt = Instant.parse("2026-12-10T00:00:00Z")
            val created = Instant.parse("2026-12-10T01:00:00Z")
            val due = Instant.parse("2026-12-10T02:00:00Z")
            val later = Instant.parse("2026-12-10T03:00:00Z")
            db.transaction {
                seedRoot(7)
                seedRoot(8)
                SessionsTable.update({ SessionsTable.rootAgentId eq 7 }) { it[SessionsTable.archivedAt] = archivedAt }
            }

            coroutineScope {
                val writer = PostgresScheduleRepository(db)
                // Creating a schedule on an archived root clears sessions.archived_at in the same transaction.
                val first = writer.create(AgentId(7), due, null, "unarchive me", created)
                assertNull(db.transaction {
                    SessionsTable.select(SessionsTable.archivedAt).where { SessionsTable.rootAgentId eq 7 }.single()[SessionsTable.archivedAt]
                })

                // Completing the scheduled root and then firing the due schedule atomically reopens completion_status.
                db.transaction { markAgentCompletedInTransaction(AgentId(7), AgentCompletionOutcome.Success, null) }
                assertEquals("success", db.transaction {
                    AgentsTable.select(AgentsTable.completionStatus).where { AgentsTable.agentId eq 7 }.single()[AgentsTable.completionStatus]
                })
                assertTrue(writer.claimAndFireDue(due))
                assertNull(db.transaction {
                    AgentsTable.select(AgentsTable.completionStatus).where { AgentsTable.agentId eq 7 }.single()[AgentsTable.completionStatus]
                })
                assertEquals(listOf(wakeupFor(first)), db.readWakeups())

                // notifyChangesInTransaction notifies a LISTEN peer when schedules are removed via root cascade.
                val root8Schedule = writer.create(AgentId(8), due, null, "cascade target", created)
                fixture.openPeer("listen-peer", maximumPoolSize = 3).use { listenDb ->
                    val listenerRepo = PostgresScheduleRepository(listenDb)
                    assertEquals(due, listenerRepo.nextTriggerAt.value)
                    val listenJob = launch { listenerRepo.listenForChanges() }
                    try {
                        db.transaction {
                            writer.notifyChangesInTransaction(this)
                            AgentsTable.deleteWhere { AgentsTable.agentId eq 8 }
                        }
                        withTimeout(5.seconds) { listenerRepo.nextTriggerAt.first { it == null } }
                        assertNull(listenerRepo.get(root8Schedule.scheduleId))
                    } finally {
                        listenJob.cancelAndJoin()
                    }
                }

                // Small-pool polling (maximumPoolSize <= 2) detects non-earliest inserts, description edits, and deletes.
                writer.create(AgentId(7), due, null, "earliest", created)
                fixture.openPeer("poll-peer", maximumPoolSize = 2).use { pollDb ->
                    val pollingRepo = PostgresScheduleRepository(pollDb)
                    val pollJob = launch { pollingRepo.listenForChanges() }
                    try {
                        val baseNonce = pollingRepo.changesNonce.value
                        val second = writer.create(AgentId(7), later, null, "later-v1", created)
                        val afterInsert = withTimeout(5.seconds) { pollingRepo.changesNonce.first { it > baseNonce } }
                        assertEquals(due, pollingRepo.nextTriggerAt.value)

                        assertNotNull(writer.update(second.scheduleId) { it.copy(description = "later-v2") })
                        val afterEdit = withTimeout(5.seconds) { pollingRepo.changesNonce.first { it > afterInsert } }

                        assertTrue(writer.delete(second.scheduleId))
                        withTimeout(5.seconds) { pollingRepo.changesNonce.first { it > afterEdit } }
                    } finally {
                        pollJob.cancelAndJoin()
                    }
                }
            }
        }
    }
}
