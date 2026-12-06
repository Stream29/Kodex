@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agentschedule.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresChannelBinding
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.eq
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

private suspend fun <T> withIsolatedSchedulePostgres(block: suspend (PostgresDatabase) -> T): T {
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
    PostgresDatabase.open(adminConfig, creds).use { admin ->
        admin.transaction { exec("CREATE SCHEMA \"$schemaName\"") }
        val testConfig = PostgresConfig(
            host = host,
            port = port,
            database = database,
            schema = schemaName,
            sslMode = PostgresSslMode.Disable,
            channelBinding = PostgresChannelBinding.Disable,
            appPool = PostgresPoolConfig(poolName = "sched-$schemaName", maximumPoolSize = 4, minimumIdle = 1),
        )
        try {
            PostgresDatabase.open(testConfig, creds).use { db ->
                initializeKodexPostgresSchema(db)
                return block(db)
            }
        } finally {
            runCatching {
                admin.transaction { exec("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE") }
            }
        }
    }
}

val postgresScheduleRepositoryTest by testSuite {
    test("legacy schedules migrate in place and ACP schedules share the due queue without sharing ownership") {
        runTest {
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = 7
                        it[rootAgentId] = 7
                    }
                    exec(
                        """
                        ALTER TABLE schedules
                            DROP CONSTRAINT schedules_target_check,
                            DROP COLUMN target_type,
                            DROP COLUMN acp_session_id,
                            ALTER COLUMN agent_id SET NOT NULL
                        """.trimIndent(),
                    )
                    exec("INSERT INTO schedules (agent_id, trigger_at, description, created_at) VALUES (7, to_timestamp(20), 'legacy', to_timestamp(0))")
                }
                ensureKodexPostgresSchema(db)
                ensureKodexPostgresSchema(db)

                val repo = backgroundScope.PostgresScheduleRepository(db)
                val agent = ScheduleTarget.BuiltInAgent(AgentId(7))
                val acp = ScheduleTarget.AcpSession(AcpSessionId(7))
                val created = Instant.fromEpochSeconds(0)
                val early = Instant.fromEpochSeconds(10)
                val late = Instant.fromEpochSeconds(20)
                val legacy = repo.list(AgentId(7)).single()
                assertEquals(1L, legacy.scheduleId)
                assertEquals(agent, legacy.target)
                assertEquals(late, legacy.triggerAt)

                val acpSchedule = repo.create(acp, early, description = "ACP", createdAt = created)
                assertEquals(2L, acpSchedule.scheduleId)
                assertEquals(acpSchedule, repo.get(acpSchedule.scheduleId))
                assertEquals(listOf(legacy), repo.list(agent))
                assertEquals(listOf(acpSchedule), repo.list(acp))
                assertEquals(listOf(acpSchedule, legacy), repo.listDue(late))
                assertEquals(early, repo.nextTriggerAt.value)

                for (values in listOf("7, 'agent', 7", "NULL, 'agent', NULL", "7, 'acp_session', NULL", "NULL, 'unknown', 7")) {
                    val failure = assertFailsWith<PostgresFailure> {
                        db.transaction {
                            exec(
                                "INSERT INTO schedules (agent_id, target_type, acp_session_id, description, created_at) " +
                                    "VALUES ($values, 'invalid', to_timestamp(0))",
                            )
                        }
                    }
                    assertEquals(PostgresErrorKind.CheckViolation, failure.kind)
                }

                db.transaction { AgentsTable.deleteWhere { agentId eq 7 } }
                assertNull(repo.get(legacy.scheduleId))
                assertEquals(listOf(acpSchedule), repo.list(acp))
                repo.deleteForAcpSession(acp.acpSessionId)
                repo.deleteForAcpSession(acp.acpSessionId)
                assertNull(repo.get(acpSchedule.scheduleId))
                assertNull(repo.nextTriggerAt.value)
            }
        }
    }

    test("persists schedules in PostgreSQL, preserves sub-second TIMESTAMPTZ ordering, and reloads earliest trigger on reopen") {
        runTest {
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = 7
                        it[rootAgentId] = 7
                    }
                }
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
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    for (id in 7..8) {
                        AgentsTable.insert {
                            it[agentId] = id
                            it[rootAgentId] = id
                        }
                    }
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

    test("deleteForSessionInTransaction and FK ON DELETE CASCADE remove root and child agent schedules cleanly") {
        runTest {
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    for (root in listOf(20, 10, 30)) {
                        AgentsTable.insert {
                            it[agentId] = root
                            it[rootAgentId] = root
                        }
                    }
                    AgentsTable.insert {
                        it[agentId] = 11
                        it[rootAgentId] = 20
                        it[parentAgentId] = 20
                    }
                    AgentsTable.insert {
                        it[agentId] = 31
                        it[rootAgentId] = 30
                        it[parentAgentId] = 30
                    }
                }

                val dispatcher = StandardTestDispatcher(testScheduler)
                val repo = backgroundScope.PostgresScheduleRepository(db, dispatcher)
                val created = Instant.parse("2026-11-15T10:00:00Z")
                val t1 = Instant.parse("2026-11-15T10:01:00Z")
                val t2 = Instant.parse("2026-11-15T10:02:00Z")
                val t3 = Instant.parse("2026-11-15T10:03:00Z")

                repo.create(agentId = AgentId(20), triggerAt = t1, cron = null, description = "root", createdAt = created)
                repo.create(agentId = AgentId(11), triggerAt = t2, cron = null, description = "child", createdAt = created)
                val survivor = repo.create(agentId = AgentId(10), triggerAt = t3, cron = null, description = "other-session", createdAt = created)
                assertEquals(t1, repo.nextTriggerAt.value)

                val afterCommit = db.transaction {
                    repo.deleteForSessionInTransaction(this, AgentId(20)).also {
                        AgentsTable.deleteWhere { agentId eq 20 }
                    }
                }
                afterCommit()

                assertTrue(repo.list(AgentId(20)).isEmpty())
                assertTrue(repo.list(AgentId(11)).isEmpty())
                assertEquals(listOf(survivor), repo.list(AgentId(10)))
                assertEquals(t3, repo.nextTriggerAt.value)

                // Direct DELETE FROM agents cascades to schedules via FK ON DELETE CASCADE.
                repo.create(agentId = AgentId(30), triggerAt = t3, cron = null, description = "cascade-root", createdAt = created)
                repo.create(agentId = AgentId(31), triggerAt = t3, cron = null, description = "cascade-child", createdAt = created)
                db.transaction {
                    AgentsTable.deleteWhere { agentId eq 30 }
                }
                assertTrue(repo.list(AgentId(30)).isEmpty())
                assertTrue(repo.list(AgentId(31)).isEmpty())
            }
        }
    }

    test("create, advance, and delete leave the projection unchanged when COMMIT fails") {
        runTest {
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = 7
                        it[rootAgentId] = 7
                    }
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

    test("deleteForSessionInTransaction updates local projection only after commit") {
        runTest {
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = 7
                        it[rootAgentId] = 7
                    }
                }
                val dispatcher = StandardTestDispatcher(testScheduler)
                val writer = backgroundScope.PostgresScheduleRepository(db, dispatcher)
                val first = Instant.fromEpochSeconds(10)
                writer.create(AgentId(7), first, null, "remove with session", first)
                runCurrent()
                assertFailsWith<IllegalStateException> {
                    db.transaction {
                        writer.deleteForSessionInTransaction(this, AgentId(7))
                        error("outer transaction rolls back")
                    }
                }
                assertEquals(first, writer.nextTriggerAt.value)
                assertEquals(1L, writer.changesNonce.value)

                val afterCommit = db.transaction { writer.deleteForSessionInTransaction(this, AgentId(7)) }
                assertEquals(first, writer.nextTriggerAt.value, "Do not mutate before after-commit runs")
                assertEquals(1L, writer.changesNonce.value)
                afterCommit()
                assertNull(writer.nextTriggerAt.value, "Local projection updates synchronously after commit")
                assertEquals(2L, writer.changesNonce.value)
            }
        }
    }

    test("conditional deleteIfAt and advanceIfAt match exact (scheduleId, triggerAt) and refresh nextTriggerAt under projectionMutex") {
        runTest {
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = 7
                        it[rootAgentId] = 7
                    }
                }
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
