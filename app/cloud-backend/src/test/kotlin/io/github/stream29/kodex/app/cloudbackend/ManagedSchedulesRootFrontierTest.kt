package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentschedule.ManagedScheduleCatalogPort
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleSummary
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleStore
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleTargetGuard
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleWakeupPort
import io.github.stream29.kodex.agentschedule.postgres.ScheduleColumns
import io.github.stream29.kodex.agentschedule.postgres.ScheduleJoin
import io.github.stream29.kodex.agentschedule.postgres.ScheduleOrder
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.pendingAskSql
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSessionCatalog
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.eventbus.postgres.pgClockTimestamp
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.Types
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private val frontierTestDatabase = System.getenv("KODEX_TEST_PG_DATABASE")

private const val OnlineEnvId = "env-online"
private const val OfflineEnvId = "env-offline"
private const val FrontierCallsSetting = "kodex_test.frontier_calls"

private val defaultTestEnvironments = listOf(
    EnvironmentDescriptor(
        environmentId = EnvironmentId(OnlineEnvId),
        displayName = "Online Host",
        osPlatform = OsPlatform.Linux,
        hostname = "online.local",
        status = EnvironmentStatus.Online,
    ),
    EnvironmentDescriptor(
        environmentId = EnvironmentId(OfflineEnvId),
        displayName = "Offline Host",
        osPlatform = OsPlatform.Macos,
        hostname = "offline.local",
        status = EnvironmentStatus.Offline,
    ),
)

private val managedSchedulesSql: String =
    """
    WITH root_states AS MATERIALIZED (
        SELECT r.root_agent_id,
               agent_history_frontier(r.root_agent_id) AS frontier,
               ${pendingAskSql("r.root_agent_id")} AS has_pending_ask
        FROM (SELECT DISTINCT root_agent_id FROM schedules) r
    )
    SELECT a.cwd_environment, a.cwd_path, a.name, rs.frontier, rs.has_pending_ask,
           a.created_at AS session_created_at, a.updated_at, $ScheduleColumns
    $ScheduleJoin
    JOIN agents a ON a.agent_id = s.root_agent_id
    JOIN root_states rs ON rs.root_agent_id = s.root_agent_id
    $ScheduleOrder
    """.trimIndent()

private class ManagedSchedulesFixture(
    val db: PostgresDatabase,
    val turnStore: InMemoryTurnStore,
    val sessions: PostgresKodexSessionRepository,
    val schedules: ScheduleService,
    val catalog: PostgresUnifiedSessionCatalog,
) {
    private val provider = AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test"))

    fun now(): Instant = db.transaction { pgClockTimestamp() }

    suspend fun createRoot(
        environmentId: String,
        cwdPath: String,
        name: String? = null,
        createdAt: Instant? = null,
        updatedAt: Instant? = null,
    ): AgentId {
        val root = sessions.create(AgentCwd(environmentId, cwdPath), provider)
        db.transaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                """
                UPDATE agents
                SET name = ?, created_at = ?::timestamptz, updated_at = ?::timestamptz
                WHERE agent_id = ?
                """.trimIndent(),
            ).use { stmt ->
                if (name == null) stmt.setNull(1, Types.VARCHAR) else stmt.setString(1, name)
                if (createdAt == null) stmt.setNull(2, Types.VARCHAR) else stmt.setString(2, createdAt.toString())
                if (updatedAt == null) stmt.setNull(3, Types.VARCHAR) else stmt.setString(3, updatedAt.toString())
                stmt.setInt(4, root.value)
                assertEquals(1, stmt.executeUpdate())
            }
        }
        return root
    }

    fun insertCommit(
        agentId: AgentId,
        commitIndex: Long,
        commitType: String,
        payloadJson: String,
        createdAt: Instant,
        partIndex: Int = 0,
    ) {
        db.transaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                """
                INSERT INTO agent_commits (agent_id, commit_index, part_index, commit_type, created_at, payload)
                VALUES (?, ?, ?, ?, ?::timestamptz, ?::jsonb)
                """.trimIndent(),
            ).use { stmt ->
                stmt.setInt(1, agentId.value)
                stmt.setLong(2, commitIndex)
                stmt.setInt(3, partIndex)
                stmt.setString(4, commitType)
                stmt.setString(5, createdAt.toString())
                stmt.setString(6, payloadJson)
                assertEquals(1, stmt.executeUpdate())
            }
        }
    }

    fun markDeadLetter(scheduleId: Long, errorMessage: String) {
        db.transaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                """
                UPDATE scheduled_jobs
                SET status = 'dead_letter', attempt = 1, last_error = ?
                WHERE kind = 'schedule.fire' AND job_key = ?
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, errorMessage)
                stmt.setString(2, scheduleId.toString())
                assertEquals(1, stmt.executeUpdate())
            }
        }
    }

    fun analyzeTables() {
        db.transaction {
            exec("ANALYZE schedules")
            exec("ANALYZE agents")
            exec("ANALYZE scheduled_jobs")
        }
    }

    fun explain(sql: String, verbose: Boolean = false): List<String> = db.transaction {
        val options = if (verbose) "COSTS OFF, VERBOSE" else "COSTS OFF"
        val jdbc = connection.connection as Connection
        jdbc.createStatement().use { stmt ->
            stmt.executeQuery("EXPLAIN ($options) $sql").use { rows ->
                buildList {
                    while (rows.next()) add(rows.getString(1))
                }
            }
        }
    }

    /** Wraps `agent_history_frontier` only inside this test's isolated schema to count invocations. */
    fun installFrontierCallCounter() {
        db.transaction {
            exec("ALTER FUNCTION agent_history_frontier(integer, bigint) RENAME TO original_agent_history_frontier")
            exec(
                """
                CREATE FUNCTION agent_history_frontier(
                    target INTEGER, through_index BIGINT DEFAULT 9223372036854775807
                ) RETURNS TEXT LANGUAGE plpgsql STABLE SET search_path FROM CURRENT AS ${'$'}fn${'$'}
                DECLARE
                    prev TEXT := COALESCE(current_setting('$FrontierCallsSetting', true), '');
                BEGIN
                    PERFORM set_config(
                        '$FrontierCallsSetting',
                        CASE WHEN prev = '' THEN target::text ELSE prev || ',' || target::text END,
                        false
                    );
                    RETURN original_agent_history_frontier(target, through_index);
                END;
                ${'$'}fn${'$'}
                """.trimIndent(),
            )
        }
    }

    fun resetFrontierCalls() {
        db.transaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement("SELECT set_config(?, '', false)").use { stmt ->
                stmt.setString(1, FrontierCallsSetting)
                stmt.executeQuery().close()
            }
        }
    }

    fun readFrontierCalls(): List<AgentId> = db.transaction {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement("SELECT COALESCE(current_setting(?, true), '')").use { stmt ->
            stmt.setString(1, FrontierCallsSetting)
            stmt.executeQuery().use { rows ->
                assertTrue(rows.next())
                val raw = rows.getString(1)
                if (raw.isEmpty()) emptyList() else raw.split(',').map { AgentId(it.toInt()) }
            }
        }
    }
}

private suspend fun withManagedSchedulesFixture(
    environments: List<EnvironmentDescriptor> = defaultTestEnvironments,
    block: suspend ManagedSchedulesFixture.() -> Unit,
) = withContext(Dispatchers.Default) {
    val schema = "sched_frontier_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = "127.0.0.1",
        port = System.getenv("KODEX_TEST_PG_PORT")?.toInt() ?: 5432,
        database = checkNotNull(frontierTestDatabase),
        schema = schema,
        sslMode = PostgresSslMode.Disable,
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
            val provider = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))
            ownedProviderModelCatalog(OfflineModelClient, provider).use { modelCatalog ->
                InMemoryTurnStore(nowMs = { 1_000_000L }).use { turnStore ->
                    val dependencies = KodexAgentDependencies(
                        OfflineModelClient,
                        modelCatalog,
                        TestAgentContextSettings,
                        turnStore = turnStore,
                    )
                    val sessions = PostgresKodexSessionRepository(db, dependencies)
                    try {
                        PostgresScheduleStore(db).use { scheduleStore ->
                            PostgresUnifiedSessionCatalog(
                                database = db,
                                dispatcher = db.ioDispatcher,
                                sessions = sessions,
                                environments = { environments },
                            ).use { catalog ->
                                val schedules = ScheduleService(
                                    store = scheduleStore,
                                    targetGuard = PostgresScheduleTargetGuard(db),
                                    wakeup = PostgresScheduleWakeupPort(db),
                                    managedCatalog = object : ManagedScheduleCatalogPort {
                                        override suspend fun listAll(): List<ManagedScheduleEntry> = catalog.managedSchedules()
                                        override suspend fun listSummaries(): List<ScheduleSummary> = catalog.scheduleSummaries()
                                    },
                                )
                                ManagedSchedulesFixture(db, turnStore, sessions, schedules, catalog).block()
                            }
                        }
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

private fun extractPlanSubtree(planLines: List<String>, headerPrefix: String): List<String> {
    val start = planLines.indexOfFirst { it.trimStart().startsWith(headerPrefix) }
    assertTrue(start >= 0, "Expected '$headerPrefix' in plan:\n${planLines.joinToString("\n")}")
    val baseIndent = planLines[start].takeWhile { it == ' ' }.length
    val section = mutableListOf(planLines[start])
    for (i in (start + 1) until planLines.size) {
        val line = planLines[i]
        if (line.takeWhile { it == ' ' }.length <= baseIndent) break
        section += line
    }
    return section
}

private fun assertMaterializedRootStatesPlan(plan: List<String>, verbosePlan: List<String>) {
    val renderedPlan = plan.joinToString("\n")
    val renderedVerbose = verbosePlan.joinToString("\n")

    val cteSection = extractPlanSubtree(plan, "CTE root_states")
    assertTrue(
        cteSection.any { "HashAggregate" in it || "Unique" in it },
        "Expected DISTINCT deduplication inside CTE root_states:\n$renderedPlan",
    )
    assertTrue(
        cteSection.any { "schedules" in it },
        "Expected CTE root_states to read schedules:\n$renderedPlan",
    )
    assertTrue(
        plan.any { "CTE Scan on root_states" in it },
        "Expected outer query to join materialized CTE root_states:\n$renderedPlan",
    )
    assertTrue(
        plan.any { "schedules s" in it },
        "Expected outer query to join back to schedules s:\n$renderedPlan",
    )

    val verboseCteSection = extractPlanSubtree(verbosePlan, "CTE root_states")
    assertEquals(
        1,
        verboseCteSection.count { "agent_history_frontier(" in it },
        "Expected agent_history_frontier evaluated once inside CTE root_states:\n$renderedVerbose",
    )
    assertEquals(
        1,
        verbosePlan.count { "agent_history_frontier(" in it },
        "Expected agent_history_frontier absent outside CTE root_states:\n$renderedVerbose",
    )
    val frontierIdx = verboseCteSection.indexOfFirst { "agent_history_frontier(" in it }
    val distinctIdx = verboseCteSection.indexOfFirst { "HashAggregate" in it || "Unique" in it }
    val scanIdx = verboseCteSection.indexOfFirst { "Scan on " in it && "schedules" in it }
    assertTrue(
        distinctIdx > 0 && scanIdx > distinctIdx,
        "Expected DISTINCT node above schedules scan inside CTE root_states (distinctIdx=$distinctIdx, scanIdx=$scanIdx):\n$renderedVerbose",
    )
    assertTrue(
        frontierIdx in 1 until scanIdx,
        "Expected agent_history_frontier projected after DISTINCT (frontierIdx=$frontierIdx, distinctIdx=$distinctIdx, scanIdx=$scanIdx):\n$renderedVerbose",
    )
}

val postgresManagedSchedulesRootFrontierTest by testSuite(
    testConfig = if (frontierTestDatabase == null) TestConfig.disable() else TestConfig.testScope(isEnabled = false),
) {
    test("same root enabled s2 and paused s1 return [s2, s1] with shared awaiting, pending ask and session metadata") {
        withManagedSchedulesFixture {
            val sessionCreatedAt = Instant.parse("2026-01-10T01:02:03Z")
            val sessionUpdatedAt = Instant.parse("2026-01-11T04:05:06Z")
            val root = createRoot(
                environmentId = OnlineEnvId,
                cwdPath = "/workspace/await-root",
                name = "  \t \n ",
                createdAt = sessionCreatedAt,
                updatedAt = sessionUpdatedAt,
            )
            insertCommit(
                agentId = root,
                commitIndex = 1L,
                commitType = "Completed.Failure",
                payloadJson = """{"type":"Completed.Failure","message":"older failure"}""",
                createdAt = sessionCreatedAt,
            )
            insertCommit(
                agentId = root,
                commitIndex = 2L,
                commitType = "Snapshot.PendingTools",
                payloadJson = """{"type":"Snapshot.PendingTools","items":[{"type":"await_event"}]}""",
                createdAt = sessionUpdatedAt,
            )
            insertCommit(
                agentId = root,
                commitIndex = 3L,
                commitType = "Snapshot.AskUser",
                payloadJson = """{"type":"Snapshot.AskUser","entries":[{"ask_id":1,"answer":null}]}""",
                createdAt = sessionUpdatedAt,
            )

            val base = now()
            val createdS1 = schedules.create(
                agentId = root,
                trigger = ScheduleTriggerSpec.At(base + 1.hours),
                description = "paused-s1",
                message = "run paused s1",
            )
            val s1 = schedules.update(createdS1.scheduleId, enabled = false)
            val s2 = schedules.create(
                agentId = root,
                trigger = ScheduleTriggerSpec.Cron("CRON_TZ=UTC 0 9 * * *"),
                description = "enabled-s2",
                message = "run enabled s2",
            )
            assertTrue(s1.scheduleId < s2.scheduleId, "Expected s1.id < s2.id")

            val lease = turnStore.startTurn(root, TurnLeaseId("lease-await")).leaseId
            try {
                val entries = catalog.managedSchedules()
                assertEquals(entries, schedules.listAll())
                assertEquals(listOf(s2.scheduleId, s1.scheduleId), entries.map { it.record.scheduleId })

                val entryS2 = entries[0]
                val entryS1 = entries[1]
                assertEquals(s2, entryS2.record)
                assertEquals(s1, entryS1.record)
                assertNotEquals(entryS2.record, entryS1.record)

                for (entry in entries) {
                    assertEquals(root, entry.rootAgentId)
                    assertNull(entry.sessionName)
                    assertEquals("/workspace/await-root", entry.cwd)
                    assertEquals(OnlineEnvId, entry.environmentId)
                    assertTrue(entry.sessionRunning)
                    assertTrue(entry.sessionHasPendingAsk)
                    assertTrue(entry.sessionAwaitingEvent)
                    assertFalse(entry.sessionHasError)
                    assertTrue(entry.environmentOnline)
                    assertEquals(sessionCreatedAt, entry.createdAt)
                    assertEquals(sessionUpdatedAt, entry.updatedAt)
                    assertNotEquals(entry.createdAt, entry.record.createdAt)
                }
            } finally {
                turnStore.releaseAndWake(root, lease)
            }

            val afterRelease = catalog.managedSchedules()
            assertEquals(listOf(s2.scheduleId, s1.scheduleId), afterRelease.map { it.record.scheduleId })
            assertTrue(afterRelease.none { it.sessionRunning })
            assertTrue(afterRelease.all { it.sessionAwaitingEvent && it.sessionHasPendingAsk && !it.sessionHasError })
        }
    }

    test("multi-root status matrix covers failure, pending precedence, success, empty history, dead letter, paused order and empty table") {
        withManagedSchedulesFixture {
            assertTrue(catalog.managedSchedules().isEmpty())

            val t1 = Instant.parse("2026-02-01T00:00:00Z")
            val t2 = Instant.parse("2026-02-02T00:00:00Z")

            val failureRoot = createRoot(OfflineEnvId, "/repo/failure", "failure-root", t1, t2)
            insertCommit(failureRoot, 1L, "Completed.Failure", """{"type":"Completed.Failure","message":"err"}""", t2)

            val nonAwaitingPendingRoot = createRoot(OnlineEnvId, "/repo/non-await", "non-await-root", t1, t2)
            insertCommit(nonAwaitingPendingRoot, 1L, "Completed.Failure", """{"type":"Completed.Failure","message":"err"}""", t1)
            insertCommit(
                nonAwaitingPendingRoot,
                2L,
                "Snapshot.PendingTools",
                """{"type":"Snapshot.PendingTools","items":[{"type":"shell_command"}]}""",
                t2,
            )
            insertCommit(
                nonAwaitingPendingRoot,
                3L,
                "Snapshot.AskUser",
                """{"type":"Snapshot.AskUser","entries":[{"ask_id":1,"answer":{"selected":["yes"]}}]}""",
                t2,
            )

            val mixedPendingRoot = createRoot(OnlineEnvId, "/repo/mixed", "mixed-root", t1, t2)
            insertCommit(mixedPendingRoot, 1L, "Completed.Failure", """{"type":"Completed.Failure","message":"err"}""", t1)
            insertCommit(
                mixedPendingRoot,
                2L,
                "Snapshot.PendingTools",
                """{"type":"Snapshot.PendingTools","items":[{"type":"await_event"},{"type":"shell_command"}]}""",
                t2,
            )

            val successRoot = createRoot(OnlineEnvId, "/repo/success", "success-root", t1, t2)
            insertCommit(successRoot, 1L, "Completed.Success", """{"type":"Completed.Success"}""", t1)
            insertCommit(
                successRoot,
                2L,
                "Snapshot.PendingTools",
                """{"type":"Snapshot.PendingTools","items":[]}""",
                t2,
            )

            val emptyHistoryRoot = createRoot(OfflineEnvId, "/repo/empty", "   ", null, null)

            val base = now()
            val deadLetterEarly = schedules.create(
                failureRoot,
                ScheduleTriggerSpec.At(base + 1.hours),
                "dead-letter-early",
                "fail early",
            )
            markDeadLetter(deadLetterEarly.scheduleId, "dead-letter-boom")

            val pausedEarlyId = schedules.update(
                schedules.create(
                    emptyHistoryRoot,
                    ScheduleTriggerSpec.At(base + 30.minutes),
                    "paused-empty-early-id",
                    "paused empty",
                ).scheduleId,
                enabled = false,
            )
            val tiedFirst = schedules.create(
                nonAwaitingPendingRoot,
                ScheduleTriggerSpec.At(base + 2.hours),
                "tied-first",
                "non-await enabled",
            )
            val tiedSecond = schedules.create(
                mixedPendingRoot,
                ScheduleTriggerSpec.At(base + 2.hours),
                "tied-second",
                "mixed enabled",
            )
            val laterSuccess = schedules.create(
                successRoot,
                ScheduleTriggerSpec.At(base + 3.hours),
                "later-success",
                "success enabled",
            )
            val laterEmpty = schedules.create(
                emptyHistoryRoot,
                ScheduleTriggerSpec.At(base + 4.hours),
                "later-empty",
                "empty enabled",
            )
            val pausedFailCron = schedules.update(
                schedules.create(
                    failureRoot,
                    ScheduleTriggerSpec.Cron("CRON_TZ=UTC 0 8 * * *"),
                    "paused-fail-cron",
                    "fail paused",
                ).scheduleId,
                enabled = false,
            )
            val pausedNonAwait = schedules.update(
                schedules.create(
                    nonAwaitingPendingRoot,
                    ScheduleTriggerSpec.At(base + 5.hours),
                    "paused-non-await",
                    "non-await paused",
                ).scheduleId,
                enabled = false,
            )
            val pausedMixed = schedules.update(
                schedules.create(
                    mixedPendingRoot,
                    ScheduleTriggerSpec.At(base + 6.hours),
                    "paused-mixed",
                    "mixed paused",
                ).scheduleId,
                enabled = false,
            )
            val pausedSuccess = schedules.update(
                schedules.create(
                    successRoot,
                    ScheduleTriggerSpec.At(base + 7.hours),
                    "paused-success",
                    "success paused",
                ).scheduleId,
                enabled = false,
            )

            val entries = catalog.managedSchedules()
            assertEquals(10, entries.size)
            assertEquals(5, entries.map { it.rootAgentId }.toSet().size)

            val expectedOrder = listOf(
                deadLetterEarly.scheduleId,
                tiedFirst.scheduleId,
                tiedSecond.scheduleId,
                laterSuccess.scheduleId,
                laterEmpty.scheduleId,
                pausedEarlyId.scheduleId,
                pausedFailCron.scheduleId,
                pausedNonAwait.scheduleId,
                pausedMixed.scheduleId,
                pausedSuccess.scheduleId,
            )
            assertEquals(expectedOrder, entries.map { it.record.scheduleId })

            val byScheduleId: Map<Long, ManagedScheduleEntry> = entries.associateBy { it.record.scheduleId }

            val deadLetterEntry = assertNotNull(byScheduleId[deadLetterEarly.scheduleId])
            assertEquals("dead-letter-boom", deadLetterEntry.record.deadLetterError)
            assertTrue(deadLetterEntry.record.enabled)
            assertTrue(deadLetterEntry.sessionHasError)
            assertFalse(deadLetterEntry.sessionAwaitingEvent)
            assertFalse(deadLetterEntry.sessionHasPendingAsk)
            assertFalse(deadLetterEntry.environmentOnline)
            assertEquals("failure-root", deadLetterEntry.sessionName)

            val pausedFailEntry = assertNotNull(byScheduleId[pausedFailCron.scheduleId])
            assertFalse(pausedFailEntry.record.enabled)
            assertNull(pausedFailEntry.record.triggerAt)
            assertEquals("CRON_TZ=UTC 0 8 * * *", pausedFailEntry.record.cron)
            assertNull(pausedFailEntry.record.deadLetterError)
            assertTrue(pausedFailEntry.sessionHasError)
            assertFalse(pausedFailEntry.sessionAwaitingEvent)

            for (id in listOf(tiedFirst.scheduleId, pausedNonAwait.scheduleId)) {
                val entry = assertNotNull(byScheduleId[id])
                assertEquals(nonAwaitingPendingRoot, entry.rootAgentId)
                assertFalse(entry.sessionAwaitingEvent)
                assertFalse(entry.sessionHasError)
                assertFalse(entry.sessionHasPendingAsk)
                assertTrue(entry.environmentOnline)
                assertEquals("non-await-root", entry.sessionName)
            }

            for (id in listOf(tiedSecond.scheduleId, pausedMixed.scheduleId)) {
                val entry = assertNotNull(byScheduleId[id])
                assertEquals(mixedPendingRoot, entry.rootAgentId)
                assertFalse(entry.sessionAwaitingEvent)
                assertFalse(entry.sessionHasError)
                assertFalse(entry.sessionHasPendingAsk)
                assertTrue(entry.environmentOnline)
                assertEquals("mixed-root", entry.sessionName)
            }

            for (id in listOf(laterSuccess.scheduleId, pausedSuccess.scheduleId)) {
                val entry = assertNotNull(byScheduleId[id])
                assertEquals(successRoot, entry.rootAgentId)
                assertFalse(entry.sessionAwaitingEvent)
                assertFalse(entry.sessionHasError)
                assertFalse(entry.sessionHasPendingAsk)
                assertTrue(entry.environmentOnline)
                assertEquals("success-root", entry.sessionName)
            }

            for (id in listOf(laterEmpty.scheduleId, pausedEarlyId.scheduleId)) {
                val entry = assertNotNull(byScheduleId[id])
                assertEquals(emptyHistoryRoot, entry.rootAgentId)
                assertFalse(entry.sessionAwaitingEvent)
                assertFalse(entry.sessionHasError)
                assertFalse(entry.sessionHasPendingAsk)
                assertFalse(entry.environmentOnline)
                assertNull(entry.sessionName)
                assertNull(entry.createdAt)
                assertNull(entry.updatedAt)
            }
        }
    }

    test("materializes root_states CTE after distinct root_agent_id and invokes agent_history_frontier U times (0 on empty)") {
        withManagedSchedulesFixture {
            analyzeTables()
            assertMaterializedRootStatesPlan(
                plan = explain(managedSchedulesSql, verbose = false),
                verbosePlan = explain(managedSchedulesSql, verbose = true),
            )

            val t = Instant.parse("2026-03-01T00:00:00Z")
            val rootAwait = createRoot(OnlineEnvId, "/plan/await", "await", t, t)
            insertCommit(
                rootAwait,
                1L,
                "Snapshot.PendingTools",
                """{"type":"Snapshot.PendingTools","items":[{"type":"await_event"}]}""",
                t,
            )
            val rootError = createRoot(OnlineEnvId, "/plan/error", "error", t, t)
            insertCommit(rootError, 1L, "Completed.Failure", """{"type":"Completed.Failure","message":"boom"}""", t)

            val rootPausedOnly = createRoot(OnlineEnvId, "/plan/paused-only", "paused-only", t, t)
            insertCommit(
                rootPausedOnly,
                1L,
                "Snapshot.PendingTools",
                """{"type":"Snapshot.PendingTools","items":[{"type":"spawn_terminal_await"}]}""",
                t,
            )
            insertCommit(
                rootPausedOnly,
                2L,
                "Snapshot.AskUser",
                """{"type":"Snapshot.AskUser","entries":[{"ask_id":1,"answer":null}]}""",
                t,
            )

            val rootUnscheduled = createRoot(OnlineEnvId, "/plan/unscheduled", "unscheduled", t, t)
            insertCommit(rootUnscheduled, 1L, "Completed.Failure", """{"type":"Completed.Failure","message":"unused"}""", t)

            val base = now()
            val allScheduleIds = mutableListOf<Long>()
            allScheduleIds += schedules.create(rootAwait, ScheduleTriggerSpec.At(base + 1.hours), "a1", "m").scheduleId
            allScheduleIds += schedules.create(rootAwait, ScheduleTriggerSpec.At(base + 2.hours), "a2", "m").scheduleId
            allScheduleIds += schedules.update(
                schedules.create(rootAwait, ScheduleTriggerSpec.At(base + 3.hours), "a3", "m").scheduleId,
                enabled = false,
            ).scheduleId

            allScheduleIds += schedules.create(rootError, ScheduleTriggerSpec.At(base + 4.hours), "e1", "m").scheduleId
            allScheduleIds += schedules.update(
                schedules.create(rootError, ScheduleTriggerSpec.At(base + 5.hours), "e2", "m").scheduleId,
                enabled = false,
            ).scheduleId

            allScheduleIds += schedules.update(
                schedules.create(rootPausedOnly, ScheduleTriggerSpec.At(base + 6.hours), "p1", "m").scheduleId,
                enabled = false,
            ).scheduleId
            allScheduleIds += schedules.update(
                schedules.create(rootPausedOnly, ScheduleTriggerSpec.Cron("CRON_TZ=UTC 0 7 * * *"), "p2", "m").scheduleId,
                enabled = false,
            ).scheduleId

            val expectedN = 7
            val expectedRoots = setOf(rootAwait, rootError, rootPausedOnly)
            assertEquals(expectedN, allScheduleIds.size)

            analyzeTables()
            assertMaterializedRootStatesPlan(
                plan = explain(managedSchedulesSql, verbose = false),
                verbosePlan = explain(managedSchedulesSql, verbose = true),
            )

            installFrontierCallCounter()

            resetFrontierCalls()
            val entries = catalog.managedSchedules()
            val calls = readFrontierCalls()
            assertEquals(expectedN, entries.size)
            assertEquals(expectedRoots.size, calls.size, "Expected U=${expectedRoots.size} frontier calls, got $calls")
            assertEquals(expectedRoots, calls.toSet())
            assertFalse(rootUnscheduled in calls)

            val pausedOnlyEntries = entries.filter { it.rootAgentId == rootPausedOnly }
            assertEquals(2, pausedOnlyEntries.size)
            assertTrue(pausedOnlyEntries.all { !it.record.enabled && it.sessionAwaitingEvent && it.sessionHasPendingAsk && !it.sessionHasError })

            // Control check: without deduplication, PostgreSQL evaluates the function once per schedule row (N times).
            resetFrontierCalls()
            val perRowCount = db.transaction {
                val jdbc = connection.connection as Connection
                jdbc.createStatement().use { stmt ->
                    stmt.executeQuery(
                        """
                        SELECT agent_history_frontier(a.agent_id)
                        FROM schedules s
                        JOIN agents a ON a.agent_id = s.root_agent_id
                        """.trimIndent(),
                    ).use { rows ->
                        var count = 0
                        while (rows.next()) count++
                        count
                    }
                }
            }
            assertEquals(expectedN, perRowCount)
            assertEquals(expectedN, readFrontierCalls().size)

            for (id in allScheduleIds) assertTrue(schedules.delete(id))

            resetFrontierCalls()
            assertTrue(catalog.managedSchedules().isEmpty())
            assertEquals(emptyList(), readFrontierCalls())
        }
    }
}
