@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agentschedule.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresChannelBinding
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
            appPool = PostgresPoolConfig(poolName = "sched-$schemaName", maximumPoolSize = 4, minimumIdle = 1),
        )
        val db = PostgresDatabase.open(testConfig, creds)
        try {
            initializeKodexPostgresSchema(db)
            return ScheduleTestDatabase(admin, schemaName, db)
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
) : AutoCloseable {
    private val useLock = Mutex()

    suspend fun <T> withCleanSchedules(block: suspend (PostgresDatabase) -> T): T = useLock.withLock {
        database.transaction { exec("TRUNCATE agents, sessions, schedules RESTART IDENTITY CASCADE") }
        block(database)
    }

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

val postgresScheduleRepositoryTest by testSuite {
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

                // An edit waiting for handoff settlement must preserve the advanced trigger.
                val descriptionOnly = repo.withHandoffLock {
                    val pending = async { repo.update(cron.scheduleId) { it.copy(description = "") } }
                    runCurrent()
                    assertFalse(pending.isCompleted)
                    assertFalse(repo.advanceIfAt(cron.scheduleId, later, later))
                    assertEquals(4L, repo.changesNonce.value)
                    assertTrue(repo.advanceIfAt(cron.scheduleId, earlier, later))
                    pending
                }
                val renamed = assertNotNull(descriptionOnly.await())
                assertEquals(cron.copy(triggerAt = later, description = ""), renamed)
                assertEquals(6L, repo.changesNonce.value)

                assertFailsWith<IllegalArgumentException> { repo.update(edited.scheduleId, later, "bad cron", "rejected") }
                assertNull(repo.update(Long.MAX_VALUE, later, null, "absent"))
                assertNull(repo.get(Long.MAX_VALUE))
                assertFalse(repo.deleteIfAt(edited.scheduleId, earlier))
                assertEquals(renamed, repo.get(edited.scheduleId))
                assertEquals(6L, repo.changesNonce.value)

                assertEquals(
                    renamed.copy(triggerAt = earlier, cron = null),
                    repo.update(edited.scheduleId, earlier, null, renamed.description),
                )
                assertTrue(repo.advance(edited.scheduleId, later))
                assertTrue(repo.delete(edited.scheduleId))
                assertTrue(repo.deleteIfAt(first.scheduleId, earlier))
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

    test("create, advance, and delete leave the projection unchanged when COMMIT fails") {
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
                runCurrent()
                assertNull(repo.nextTriggerAt.value)
                assertEquals(0L, repo.changesNonce.value)
                assertTrue(repo.list(AgentId(7)).isEmpty())

                db.transaction { exec("DROP TRIGGER reject_insert ON schedules") }
                val saved = repo.create(AgentId(7), first, null, "saved", first)
                runCurrent()
                assertEquals(first, repo.nextTriggerAt.value)

                db.transaction { exec("CREATE TRIGGER reject_update AFTER UPDATE ON schedules FOR EACH ROW EXECUTE FUNCTION reject_sched_fn()") }
                assertFailsWith<PostgresFailure> { repo.advance(saved.scheduleId, changed) }
                assertFailsWith<PostgresFailure> { repo.update(saved.scheduleId, changed, null, "rollback") }
                runCurrent()
                assertEquals(first, repo.nextTriggerAt.value)

                db.transaction { exec("CREATE TRIGGER reject_delete AFTER DELETE ON schedules FOR EACH ROW EXECUTE FUNCTION reject_sched_fn()") }
                assertFailsWith<PostgresFailure> { repo.delete(saved.scheduleId) }
                runCurrent()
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
                runCurrent()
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

    test("conditional deleteIfAt and advanceIfAt match exact (scheduleId, triggerAt) and refresh nextTriggerAt under projectionMutex") {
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

                assertTrue(repo.existsAt(oneShot.scheduleId, dueAt))
                assertFalse(repo.existsAt(oneShot.scheduleId, futureAt))
                assertFalse(repo.deleteIfAt(oneShot.scheduleId, futureAt))
                assertTrue(repo.deleteIfAt(oneShot.scheduleId, dueAt))
                assertFalse(repo.existsAt(oneShot.scheduleId, dueAt))

                assertFalse(repo.advanceIfAt(recurring.scheduleId, futureAt, nextCron))
                assertTrue(repo.advanceIfAt(recurring.scheduleId, dueAt, nextCron))

                val remaining = repo.list(AgentId(7))
                assertEquals(2, remaining.size)
                assertEquals(nextCron, repo.nextTriggerAt.value)
                assertTrue(remaining.any { it.scheduleId == notYetDue.scheduleId && it.triggerAt == futureAt })
                assertEquals(nextCron, remaining.first { it.scheduleId == recurring.scheduleId }.triggerAt)
            }
        }
    }
}
