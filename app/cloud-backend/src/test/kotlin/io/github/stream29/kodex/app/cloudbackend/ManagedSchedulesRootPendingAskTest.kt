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
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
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
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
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

private val pendingAskTestDatabase = System.getenv("KODEX_TEST_PG_DATABASE")

private const val PendingAskOnlineEnvId = "env-ask-online"
private const val PendingAskOfflineEnvId = "env-ask-offline"
private const val CapturedSqlSetting = "kodex_test.sched_ask_sql"
private const val CapturedStmtTsSetting = "kodex_test.sched_ask_stmt_ts"
private const val CapturedCallsSetting = "kodex_test.sched_ask_calls"
private const val CapturedReadOnlySetting = "kodex_test.sched_ask_ro"

private val pendingAskTestEnvironments = listOf(
    EnvironmentDescriptor(
        environmentId = EnvironmentId(PendingAskOnlineEnvId),
        displayName = "Online Ask Host",
        osPlatform = OsPlatform.Linux,
        hostname = "ask-online.local",
        status = EnvironmentStatus.Online,
    ),
    EnvironmentDescriptor(
        environmentId = EnvironmentId(PendingAskOfflineEnvId),
        displayName = "Offline Ask Host",
        osPlatform = OsPlatform.Macos,
        hostname = "ask-offline.local",
        status = EnvironmentStatus.Offline,
    ),
)

private data class CapturedManagedSchedulesQuery(
    val sql: String,
    val statementTimestamp: String,
    val readOnly: String,
    val frontierCalls: List<AgentId>,
)

private class PendingAskSchedulesFixture(
    val db: PostgresDatabase,
    val turnStore: InMemoryTurnStore,
    val sessions: PostgresKodexSessionRepository,
    val schedules: ScheduleService,
    val catalog: PostgresUnifiedSessionCatalog,
) {
    private val provider = AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test"))

    fun now(): Instant = db.transaction { pgClockTimestamp() }

    suspend fun createRoot(
        environmentId: String = PendingAskOnlineEnvId,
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

    fun updateJobScheduledAt(scheduleId: Long, scheduledAt: Instant) {
        db.transaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                """
                UPDATE scheduled_jobs
                SET scheduled_at = ?::timestamptz
                WHERE kind = 'schedule.fire' AND job_key = ?
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, scheduledAt.toString())
                stmt.setString(2, scheduleId.toString())
                assertEquals(1, stmt.executeUpdate())
            }
        }
    }

    fun analyzeTables() {
        db.transaction {
            exec("ANALYZE schedules")
            exec("ANALYZE agents")
            exec("ANALYZE agent_commits")
            exec("ANALYZE scheduled_jobs")
        }
    }

    /** Wraps `agent_history_frontier` in this isolated schema to capture live SQL, read-only state and call count. */
    fun installLiveQueryInspector() {
        db.transaction {
            exec("ALTER FUNCTION agent_history_frontier(integer, bigint) RENAME TO original_agent_history_frontier")
            exec(
                """
                CREATE FUNCTION agent_history_frontier(
                    target INTEGER, through_index BIGINT DEFAULT 9223372036854775807
                ) RETURNS TEXT LANGUAGE plpgsql STABLE SET search_path FROM CURRENT AS ${'$'}fn${'$'}
                DECLARE
                    ro TEXT := current_setting('transaction_read_only');
                    q TEXT := current_query();
                    ts TEXT := statement_timestamp()::text;
                    prev_q TEXT := COALESCE(current_setting('$CapturedSqlSetting', true), '');
                    prev_ts TEXT := COALESCE(current_setting('$CapturedStmtTsSetting', true), '');
                    prev_calls TEXT := COALESCE(current_setting('$CapturedCallsSetting', true), '');
                BEGIN
                    IF ro <> 'on' THEN
                        RAISE EXCEPTION 'Expected read-only transaction, got transaction_read_only=%', ro;
                    END IF;
                    IF prev_q <> '' AND prev_q <> q THEN
                        RAISE EXCEPTION 'Expected a single SQL statement, observed multiple queries';
                    END IF;
                    IF prev_ts <> '' AND prev_ts <> ts THEN
                        RAISE EXCEPTION 'Expected a single SQL statement timestamp, observed % then %', prev_ts, ts;
                    END IF;
                    PERFORM set_config('$CapturedReadOnlySetting', ro, false);
                    PERFORM set_config('$CapturedSqlSetting', q, false);
                    PERFORM set_config('$CapturedStmtTsSetting', ts, false);
                    PERFORM set_config(
                        '$CapturedCallsSetting',
                        CASE WHEN prev_calls = '' THEN target::text ELSE prev_calls || ',' || target::text END,
                        false
                    );
                    RETURN original_agent_history_frontier(target, through_index);
                END;
                ${'$'}fn${'$'}
                """.trimIndent(),
            )
        }
    }

    fun resetLiveQueryInspector() {
        db.transaction {
            val jdbc = connection.connection as Connection
            for (setting in listOf(
                CapturedSqlSetting,
                CapturedStmtTsSetting,
                CapturedCallsSetting,
                CapturedReadOnlySetting,
            )) {
                jdbc.prepareStatement("SELECT set_config(?, '', false)").use { stmt ->
                    stmt.setString(1, setting)
                    stmt.executeQuery().close()
                }
            }
        }
    }

    fun readCapturedQuery(): CapturedManagedSchedulesQuery = db.transaction {
        val jdbc = connection.connection as Connection
        fun getSetting(name: String): String =
            jdbc.prepareStatement("SELECT COALESCE(current_setting(?, true), '')").use { stmt ->
                stmt.setString(1, name)
                stmt.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    rows.getString(1)
                }
            }
        val callsRaw = getSetting(CapturedCallsSetting)
        val calls = if (callsRaw.isEmpty()) emptyList() else callsRaw.split(',').map { AgentId(it.toInt()) }
        CapturedManagedSchedulesQuery(
            sql = getSetting(CapturedSqlSetting),
            statementTimestamp = getSetting(CapturedStmtTsSetting),
            readOnly = getSetting(CapturedReadOnlySetting),
            frontierCalls = calls,
        )
    }

    fun explain(sql: String, options: String = "COSTS OFF", readOnly: Boolean = true): List<String> = db.transaction {
        val jdbc = connection.connection as Connection
        jdbc.isReadOnly = readOnly
        jdbc.createStatement().use { stmt ->
            stmt.executeQuery("EXPLAIN ($options) $sql").use { rows ->
                buildList {
                    while (rows.next()) add(rows.getString(1))
                }
            }
        }
    }
}

private suspend fun withPendingAskSchedulesFixture(
    environments: List<EnvironmentDescriptor> = pendingAskTestEnvironments,
    block: suspend PendingAskSchedulesFixture.() -> Unit,
) = withContext(Dispatchers.Default) {
    val schema = "sched_pending_ask_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = "127.0.0.1",
        port = System.getenv("KODEX_TEST_PG_PORT")?.toInt() ?: 5432,
        database = checkNotNull(pendingAskTestDatabase),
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
                                PendingAskSchedulesFixture(db, turnStore, sessions, schedules, catalog).block()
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

private fun extractSubtreeRange(planLines: List<String>, headerPrefix: String): IntRange {
    val start = planLines.indexOfFirst { it.trimStart().startsWith(headerPrefix) }
    assertTrue(start >= 0, "Expected '$headerPrefix' in plan:\n${planLines.joinToString("\n")}")
    val baseIndent = planLines[start].takeWhile { it == ' ' }.length
    var end = start
    for (i in (start + 1) until planLines.size) {
        if (planLines[i].takeWhile { it == ' ' }.length <= baseIndent) break
        end = i
    }
    return start..end
}

private fun assertPendingAskMaterializedInRootStatesPlan(
    plan: List<String>,
    verbosePlan: List<String>,
) {
    val renderedPlan = plan.joinToString("\n")
    val renderedVerbose = verbosePlan.joinToString("\n")

    val cteRange = extractSubtreeRange(plan, "CTE root_states")
    val cteLines = plan.slice(cteRange)
    val outsideCteLines = plan.filterIndexed { idx, _ -> idx !in cteRange }

    assertTrue(
        cteLines.any { "HashAggregate" in it || "Unique" in it },
        "Expected DISTINCT deduplication inside CTE root_states:\n$renderedPlan",
    )
    assertTrue(
        cteLines.any { "schedules" in it },
        "Expected CTE root_states to scan schedules:\n$renderedPlan",
    )
    assertTrue(
        cteLines.any { "Snapshot.AskUser" in it },
        "Expected Snapshot.AskUser predicate inside materialized CTE root_states:\n$renderedPlan",
    )
    assertTrue(
        cteLines.any { "jsonb_array_elements" in it },
        "Expected jsonb_array_elements scan inside materialized CTE root_states:\n$renderedPlan",
    )
    assertTrue(
        outsideCteLines.none { "Snapshot.AskUser" in it || "jsonb_array_elements" in it || "agent_commits" in it || "SubPlan" in it },
        "Expected pending-ask scan completely absent outside CTE root_states:\n$renderedPlan",
    )
    assertTrue(
        outsideCteLines.any { "CTE Scan on root_states" in it },
        "Expected outer query to read materialized CTE root_states:\n$renderedPlan",
    )
    assertTrue(
        outsideCteLines.any { "schedules s" in it },
        "Expected outer query to join back to schedules s:\n$renderedPlan",
    )

    val verboseCteRange = extractSubtreeRange(verbosePlan, "CTE root_states")
    val verboseCteLines = verbosePlan.slice(verboseCteRange)
    val verboseOutsideCteLines = verbosePlan.filterIndexed { idx, _ -> idx !in verboseCteRange }

    assertTrue(
        verboseCteLines.any { "SubPlan" in it },
        "Expected pending-ask SubPlan inside CTE root_states in verbose plan:\n$renderedVerbose",
    )
    assertTrue(
        verboseCteLines.any { "Snapshot.AskUser" in it } && verboseCteLines.any { "jsonb_array_elements" in it },
        "Expected Snapshot.AskUser and jsonb_array_elements inside CTE root_states in verbose plan:\n$renderedVerbose",
    )
    assertTrue(
        verboseOutsideCteLines.none { "SubPlan" in it || "Snapshot.AskUser" in it || "jsonb_array_elements" in it || "agent_commits" in it },
        "Expected no pending-ask SubPlan or scan outside CTE root_states in verbose plan:\n$renderedVerbose",
    )
    assertTrue(
        verboseOutsideCteLines.any { "rs.has_pending_ask" in it || "has_pending_ask" in it },
        "Expected outer query to project materialized has_pending_ask column:\n$renderedVerbose",
    )
}

val postgresManagedSchedulesRootPendingAskTest by testSuite(
    testConfig = if (pendingAskTestDatabase == null) TestConfig.disable() else TestConfig.testScope(isEnabled = false),
) {
    test("empty schedules table returns empty list even when roots have pending asks") {
        withPendingAskSchedulesFixture {
            val t = Instant.parse("2026-04-01T00:00:00Z")
            val unscheduledRoot = createRoot(PendingAskOnlineEnvId, "/empty/pending", "unscheduled", t, t)
            insertCommit(
                agentId = unscheduledRoot,
                commitIndex = 1L,
                commitType = "Snapshot.AskUser",
                payloadJson = """{"type":"Snapshot.AskUser","entries":[{"ask_id":1,"answer":null}]}""",
                createdAt = t,
            )

            assertTrue(catalog.managedSchedules().isEmpty())
            assertTrue(schedules.listAll().isEmpty())
        }
    }

    test("same root multiple enabled and paused schedules follow latest visible Snapshot.AskUser semantics across missing, null, commit_index, part_index and revert") {
        withPendingAskSchedulesFixture {
            val t0 = Instant.parse("2026-04-02T00:00:00Z")
            val r1 = createRoot(PendingAskOnlineEnvId, "/ask/r1", "root-r1", t0, t0)
            val r2 = createRoot(PendingAskOnlineEnvId, "/ask/r2", "root-r2", t0, t0)

            val base = now()
            val r1EnabledOneShot = schedules.create(r1, ScheduleTriggerSpec.At(base + 1.hours), "r1-en-1", "m1")
            val r1EnabledCron = schedules.create(r1, ScheduleTriggerSpec.Cron("CRON_TZ=UTC 0 9 * * *"), "r1-en-2", "m2")
            val r1PausedOneShot = schedules.update(
                schedules.create(r1, ScheduleTriggerSpec.At(base + 2.hours), "r1-p-1", "m3").scheduleId,
                enabled = false,
            )
            val r1PausedCron = schedules.update(
                schedules.create(r1, ScheduleTriggerSpec.Cron("CRON_TZ=Asia/Shanghai 30 8 * * *"), "r1-p-2", "m4").scheduleId,
                enabled = false,
            )
            val r2Enabled = schedules.create(r2, ScheduleTriggerSpec.At(base + 3.hours), "r2-en", "m5")
            val r2Paused = schedules.update(
                schedules.create(r2, ScheduleTriggerSpec.At(base + 4.hours), "r2-p", "m6").scheduleId,
                enabled = false,
            )

            val r1Ids = setOf(
                r1EnabledOneShot.scheduleId,
                r1EnabledCron.scheduleId,
                r1PausedOneShot.scheduleId,
                r1PausedCron.scheduleId,
            )
            val r2Ids = setOf(r2Enabled.scheduleId, r2Paused.scheduleId)

            suspend fun assertFlags(r1Expected: Boolean, r2Expected: Boolean, phase: String) {
                val entries = catalog.managedSchedules()
                assertEquals(6, entries.size, "Unexpected schedule count at phase=$phase")
                val r1Entries = entries.filter { it.record.scheduleId in r1Ids }
                val r2Entries = entries.filter { it.record.scheduleId in r2Ids }
                assertEquals(4, r1Entries.size, "Missing R1 entries at phase=$phase")
                assertEquals(2, r2Entries.size, "Missing R2 entries at phase=$phase")
                assertTrue(
                    r1Entries.all { it.sessionHasPendingAsk == r1Expected },
                    "Expected all R1 enabled+paused schedules sessionHasPendingAsk=$r1Expected at phase=$phase, got ${r1Entries.map { it.record.description to it.sessionHasPendingAsk }}",
                )
                assertTrue(
                    r2Entries.all { it.sessionHasPendingAsk == r2Expected },
                    "Expected all R2 enabled+paused schedules sessionHasPendingAsk=$r2Expected at phase=$phase, got ${r2Entries.map { it.record.description to it.sessionHasPendingAsk }}",
                )
            }

            // 1. No Snapshot.AskUser on either root -> false.
            assertFlags(r1Expected = false, r2Expected = false, phase = "no-snapshot")

            // 2. Latest Snapshot.AskUser with empty entries array -> false.
            insertCommit(
                agentId = r1,
                commitIndex = 1L,
                commitType = "Snapshot.AskUser",
                payloadJson = """{"type":"Snapshot.AskUser","entries":[]}""",
                createdAt = t0,
            )
            assertFlags(r1Expected = false, r2Expected = false, phase = "empty-entries")

            // 3. Latest Snapshot.AskUser has entry with missing `answer` property -> R1 all true, R2 false.
            insertCommit(
                agentId = r1,
                commitIndex = 2L,
                commitType = "Snapshot.AskUser",
                payloadJson = """{"type":"Snapshot.AskUser","entries":[{"ask_id":1}]}""",
                createdAt = t0,
            )
            assertFlags(r1Expected = true, r2Expected = false, phase = "missing-answer-key")

            // 4. Newer Snapshot.AskUser (higher commit_index) is all-answered -> R1 all false even though older snapshot was pending.
            insertCommit(
                agentId = r1,
                commitIndex = 3L,
                commitType = "Snapshot.AskUser",
                payloadJson = """{"type":"Snapshot.AskUser","entries":[{"ask_id":1,"answer":{"response":{"answers":{}}}}]}""",
                createdAt = t0,
            )
            assertFlags(r1Expected = false, r2Expected = false, phase = "newer-commit-index-answered")

            // 5. Latest Snapshot.AskUser has mixed answered + explicit JSON null `answer` -> R1 all true, R2 false.
            insertCommit(
                agentId = r1,
                commitIndex = 4L,
                partIndex = 0,
                commitType = "Snapshot.AskUser",
                payloadJson = """{"type":"Snapshot.AskUser","entries":[{"ask_id":1,"answer":{"response":{"answers":{}}}},{"ask_id":2,"answer":null}]}""",
                createdAt = t0,
            )
            assertFlags(r1Expected = true, r2Expected = false, phase = "json-null-answer")

            // 6. Same commit_index with higher part_index all-answered -> R1 all false.
            insertCommit(
                agentId = r1,
                commitIndex = 4L,
                partIndex = 1,
                commitType = "Snapshot.AskUser",
                payloadJson = """{"type":"Snapshot.AskUser","entries":[{"ask_id":1,"answer":{"response":{"answers":{}}}},{"ask_id":2,"answer":{"response":{"answers":{}}}}]}""",
                createdAt = t0,
            )
            assertFlags(r1Expected = false, r2Expected = false, phase = "same-commit-higher-part-answered")

            // 7. Same commit_index with even higher part_index missing answer -> R1 all true.
            insertCommit(
                agentId = r1,
                commitIndex = 4L,
                partIndex = 2,
                commitType = "Snapshot.AskUser",
                payloadJson = """{"type":"Snapshot.AskUser","entries":[{"ask_id":3}]}""",
                createdAt = t0,
            )
            assertFlags(r1Expected = true, r2Expected = false, phase = "same-commit-higher-part-pending")
        }
    }

    test("revert and subsequent new Snapshot.AskUser consistently update all schedules on the same root") {
        withPendingAskSchedulesFixture {
            val t0 = Instant.parse("2026-04-03T00:00:00Z")
            val r1 = createRoot(PendingAskOnlineEnvId, "/revert/r1", "revert-r1", t0, t0)
            val r2 = createRoot(PendingAskOnlineEnvId, "/revert/r2", "revert-r2", t0, t0)

            val base = now()
            schedules.create(r1, ScheduleTriggerSpec.At(base + 1.hours), "r1-enabled-1", "m1")
            schedules.create(r1, ScheduleTriggerSpec.Cron("CRON_TZ=UTC 0 10 * * *"), "r1-enabled-2", "m2")
            schedules.update(
                schedules.create(r1, ScheduleTriggerSpec.At(base + 2.hours), "r1-paused", "m3").scheduleId,
                enabled = false,
            )
            schedules.create(r2, ScheduleTriggerSpec.At(base + 3.hours), "r2-enabled", "m4")

            val storage = PostgresAgentStorage.open(db, r1)
            val questions = RequestUserInputArgs(
                listOf(RequestUserInputQuestion("confirm", "Confirm", "Proceed?")),
            )
            val answerResponse = RequestUserInputResponse(
                mapOf("confirm" to RequestUserInputAnswer(listOf("yes"))),
            )

            suspend fun assertRoots(r1Pending: Boolean, r2Pending: Boolean, label: String) {
                val byRoot = catalog.managedSchedules().groupBy { it.rootAgentId }
                val r1Rows = assertNotNull(byRoot[r1], "Missing R1 rows at $label")
                val r2Rows = assertNotNull(byRoot[r2], "Missing R2 rows at $label")
                assertEquals(3, r1Rows.size)
                assertEquals(1, r2Rows.size)
                assertTrue(r1Rows.all { it.sessionHasPendingAsk == r1Pending }, "R1 mismatch at $label")
                assertTrue(r2Rows.all { it.sessionHasPendingAsk == r2Pending }, "R2 mismatch at $label")
            }

            // Create SteerTurn pending ask -> all R1 schedules true, R2 false.
            val createdAsk = storage.createAskUser(
                questions = questions,
                timestamp = t0,
                deliveryMode = AskUserDeliveryMode.SteerTurn,
            )
            val indexWithPendingAsk = storage.currentHead().headIndex
            assertRoots(r1Pending = true, r2Pending = false, label = "after-create-ask")

            // Answer ask -> newer Snapshot.AskUser is all answered -> all R1 schedules false.
            storage.answerAskUser(
                askId = createdAsk.askId,
                response = answerResponse,
                timestamp = t0 + 1.minutes,
                expectedRevertClock = storage.currentHead().revertClock,
            )
            assertRoots(r1Pending = false, r2Pending = false, label = "after-answer-ask")

            // Revert back to the commit where the SteerTurn ask was still pending -> all R1 schedules flip back to true.
            storage.revertTo(
                expectedRevertClock = storage.currentHead().revertClock,
                expectedTurnClock = TurnClock(0),
                commitIndex = indexWithPendingAsk,
                expectedLeaseId = null,
                resume = false,
            )
            assertRoots(r1Pending = true, r2Pending = false, label = "after-revert-to-pending")

            // Revert to commit 0 (before the ask existed) -> all R1 schedules flip back to false.
            storage.revertTo(
                expectedRevertClock = storage.currentHead().revertClock,
                expectedTurnClock = TurnClock(0),
                commitIndex = 0L,
                expectedLeaseId = null,
                resume = false,
            )
            assertRoots(r1Pending = false, r2Pending = false, label = "after-revert-to-zero")

            // Append a new Snapshot.AskUser after revert -> all R1 schedules reflect true again, R2 stays false.
            storage.createAskUser(
                questions = questions,
                timestamp = t0 + 2.minutes,
                deliveryMode = AskUserDeliveryMode.SteerTurn,
            )
            assertRoots(r1Pending = true, r2Pending = false, label = "after-new-ask-post-revert")
        }
    }

    test("sessionHasPendingAsk is orthogonal to await_pending, error, running, idle and completed states") {
        withPendingAskSchedulesFixture {
            val t = Instant.parse("2026-04-04T00:00:00Z")

            val awaitingNoAsk = createRoot(PendingAskOnlineEnvId, "/ortho/await", "await-no-ask", t, t)
            insertCommit(
                awaitingNoAsk,
                1L,
                "Snapshot.PendingTools",
                """{"type":"Snapshot.PendingTools","items":[{"type":"await_event"}]}""",
                t,
            )

            val errorNoAsk = createRoot(PendingAskOnlineEnvId, "/ortho/error", "error-no-ask", t, t)
            insertCommit(
                errorNoAsk,
                1L,
                "Completed.Failure",
                """{"type":"Completed.Failure","message":"boom"}""",
                t,
            )

            val runningNoAsk = createRoot(PendingAskOnlineEnvId, "/ortho/running", "running-no-ask", t, t)
            insertCommit(
                runningNoAsk,
                1L,
                "Snapshot.AskUser",
                """{"type":"Snapshot.AskUser","entries":[{"ask_id":1,"answer":{"response":{"answers":{}}}}]}""",
                t,
            )

            val idleWithAsk = createRoot(PendingAskOnlineEnvId, "/ortho/idle-ask", "idle-with-ask", t, t)
            insertCommit(
                idleWithAsk,
                1L,
                "Snapshot.AskUser",
                """{"type":"Snapshot.AskUser","entries":[{"ask_id":1}]}""",
                t,
            )

            val completedWithAsk = createRoot(PendingAskOnlineEnvId, "/ortho/completed-ask", "completed-with-ask", t, t)
            insertCommit(
                completedWithAsk,
                1L,
                "Completed.Success",
                """{"type":"Completed.Success"}""",
                t,
            )
            insertCommit(
                completedWithAsk,
                2L,
                "Snapshot.AskUser",
                """{"type":"Snapshot.AskUser","entries":[{"ask_id":2,"answer":null}]}""",
                t,
            )

            val base = now()
            for ((idx, root) in listOf(
                awaitingNoAsk,
                errorNoAsk,
                runningNoAsk,
                idleWithAsk,
                completedWithAsk,
            ).withIndex()) {
                schedules.create(root, ScheduleTriggerSpec.At(base + (idx + 1).hours), "en-$idx", "m")
                schedules.update(
                    schedules.create(root, ScheduleTriggerSpec.At(base + (idx + 10).hours), "p-$idx", "m").scheduleId,
                    enabled = false,
                )
            }

            val lease = turnStore.startTurn(runningNoAsk, TurnLeaseId("ortho-running")).leaseId
            try {
                val byRoot = catalog.managedSchedules().groupBy { it.rootAgentId }
                assertEquals(5, byRoot.size)

                val awaitRows = assertNotNull(byRoot[awaitingNoAsk])
                assertEquals(2, awaitRows.size)
                assertTrue(awaitRows.all { it.sessionAwaitingEvent && !it.sessionHasError && !it.sessionRunning && !it.sessionHasPendingAsk })

                val errorRows = assertNotNull(byRoot[errorNoAsk])
                assertEquals(2, errorRows.size)
                assertTrue(errorRows.all { !it.sessionAwaitingEvent && it.sessionHasError && !it.sessionRunning && !it.sessionHasPendingAsk })

                val runningRows = assertNotNull(byRoot[runningNoAsk])
                assertEquals(2, runningRows.size)
                assertTrue(runningRows.all { !it.sessionAwaitingEvent && !it.sessionHasError && it.sessionRunning && !it.sessionHasPendingAsk })

                val idleAskRows = assertNotNull(byRoot[idleWithAsk])
                assertEquals(2, idleAskRows.size)
                assertTrue(idleAskRows.all { !it.sessionAwaitingEvent && !it.sessionHasError && !it.sessionRunning && it.sessionHasPendingAsk })

                val completedAskRows = assertNotNull(byRoot[completedWithAsk])
                assertEquals(2, completedAskRows.size)
                assertTrue(completedAskRows.all { !it.sessionAwaitingEvent && !it.sessionHasError && !it.sessionRunning && it.sessionHasPendingAsk })
            } finally {
                turnStore.releaseAndWake(runningNoAsk, lease)
            }
        }
    }

    test("executes single read-only SQL with pendingAskSql materialized in root_states and preserves full schedule details and ordering") {
        withPendingAskSchedulesFixture {
            val sessionCreatedA = Instant.parse("2025-11-01T01:02:03Z")
            val sessionUpdatedA = Instant.parse("2025-11-02T04:05:06Z")
            val sessionCreatedB = Instant.parse("2025-12-01T07:08:09Z")
            val sessionUpdatedB = Instant.parse("2025-12-02T10:11:12Z")

            val rootOnlinePending = createRoot(
                environmentId = PendingAskOnlineEnvId,
                cwdPath = "/detail/online",
                name = "Online Root",
                createdAt = sessionCreatedA,
                updatedAt = sessionUpdatedA,
            )
            insertCommit(
                rootOnlinePending,
                1L,
                "Snapshot.PendingTools",
                """{"type":"Snapshot.PendingTools","items":[{"type":"await_event"}]}""",
                sessionUpdatedA,
            )
            insertCommit(
                rootOnlinePending,
                2L,
                "Snapshot.AskUser",
                """{"type":"Snapshot.AskUser","entries":[{"ask_id":1,"answer":null}]}""",
                sessionUpdatedA,
            )

            val rootOfflineError = createRoot(
                environmentId = PendingAskOfflineEnvId,
                cwdPath = "/detail/offline",
                name = "  \t\n ",
                createdAt = sessionCreatedB,
                updatedAt = sessionUpdatedB,
            )
            insertCommit(
                rootOfflineError,
                1L,
                "Completed.Failure",
                """{"type":"Completed.Failure","message":"root failure"}""",
                sessionUpdatedB,
            )
            insertCommit(
                rootOfflineError,
                2L,
                "Snapshot.AskUser",
                """{"type":"Snapshot.AskUser","entries":[{"ask_id":1,"answer":{"response":{"answers":{}}}}]}""",
                sessionUpdatedB,
            )

            val rootPausedOnly = createRoot(
                environmentId = PendingAskOnlineEnvId,
                cwdPath = "/detail/paused-only",
                name = "Paused Only",
                createdAt = sessionCreatedA,
                updatedAt = sessionUpdatedA,
            )
            insertCommit(
                rootPausedOnly,
                1L,
                "Snapshot.AskUser",
                """{"type":"Snapshot.AskUser","entries":[{"ask_id":9}]}""",
                sessionUpdatedA,
            )

            // Unscheduled root must not be scanned by root_states.
            val rootUnscheduled = createRoot(
                environmentId = PendingAskOnlineEnvId,
                cwdPath = "/detail/unscheduled",
                name = "Unscheduled",
                createdAt = sessionCreatedA,
                updatedAt = sessionUpdatedA,
            )
            insertCommit(
                rootUnscheduled,
                1L,
                "Snapshot.AskUser",
                """{"type":"Snapshot.AskUser","entries":[{"ask_id":99,"answer":null}]}""",
                sessionUpdatedA,
            )

            val base = now()
            val storedTriggerAt1 = base + 5.hours
            val overriddenJobScheduledAt1 = base + 1.hours
            val sEnabledOverriddenJob = schedules.create(
                rootOnlinePending,
                ScheduleTriggerSpec.At(storedTriggerAt1),
                "enabled-overridden-job-time",
                "msg-1",
            )
            updateJobScheduledAt(sEnabledOverriddenJob.scheduleId, overriddenJobScheduledAt1)

            val sPausedFirst = schedules.update(
                schedules.create(
                    rootOnlinePending,
                    ScheduleTriggerSpec.At(base + 30.minutes),
                    "paused-one-shot",
                    "msg-2",
                ).scheduleId,
                enabled = false,
            )

            val sEnabledDeadLetter = schedules.create(
                rootOfflineError,
                ScheduleTriggerSpec.At(base + 2.hours),
                "enabled-dead-letter",
                "msg-3",
            )
            markDeadLetter(sEnabledDeadLetter.scheduleId, "scheduler dead-letter failure")

            val sEnabledTiedSecond = schedules.create(
                rootOnlinePending,
                ScheduleTriggerSpec.At(base + 2.hours),
                "enabled-tied-second",
                "msg-4",
            )

            val sEnabledCron = schedules.create(
                rootOfflineError,
                ScheduleTriggerSpec.Cron("CRON_TZ=Asia/Shanghai 15 9 * * *"),
                "enabled-cron",
                "msg-5",
            )
            val cronJobAt = base + 3.hours
            updateJobScheduledAt(sEnabledCron.scheduleId, cronJobAt)

            val sPausedCron = schedules.update(
                schedules.create(
                    rootPausedOnly,
                    ScheduleTriggerSpec.Cron("CRON_TZ=UTC 0 7 * * 1-5"),
                    "paused-cron",
                    "msg-6",
                ).scheduleId,
                enabled = false,
            )

            val sPausedSecondOnPausedRoot = schedules.update(
                schedules.create(
                    rootPausedOnly,
                    ScheduleTriggerSpec.At(base + 6.hours),
                    "paused-second",
                    "msg-7",
                ).scheduleId,
                enabled = false,
            )

            val expectedScheduleIds = listOf(
                sEnabledOverriddenJob.scheduleId,
                sEnabledDeadLetter.scheduleId,
                sEnabledTiedSecond.scheduleId,
                sEnabledCron.scheduleId,
                sPausedFirst.scheduleId,
                sPausedCron.scheduleId,
                sPausedSecondOnPausedRoot.scheduleId,
            )
            val expectedRoots = setOf(rootOnlinePending, rootOfflineError, rootPausedOnly)

            analyzeTables()
            installLiveQueryInspector()

            val lease = turnStore.startTurn(rootOnlinePending, TurnLeaseId("detail-live")).leaseId
            val captured: CapturedManagedSchedulesQuery
            val entries: List<ManagedScheduleEntry>
            try {
                resetLiveQueryInspector()
                entries = catalog.managedSchedules()
                captured = readCapturedQuery()
                resetLiveQueryInspector()
                assertEquals(entries, schedules.listAll())
            } finally {
                turnStore.releaseAndWake(rootOnlinePending, lease)
            }

            // 1. Live single read-only SQL verification.
            assertEquals("on", captured.readOnly)
            assertTrue(captured.sql.isNotBlank(), "Expected live SQL captured from managedSchedules()")
            assertEquals(expectedRoots.size, captured.frontierCalls.size, "Expected U=${expectedRoots.size} root evaluations, got ${captured.frontierCalls}")
            assertEquals(expectedRoots, captured.frontierCalls.toSet())
            assertFalse(rootUnscheduled in captured.frontierCalls)

            // 2. EXPLAIN (COSTS OFF), EXPLAIN (COSTS OFF, VERBOSE) and EXPLAIN (ANALYZE, COSTS OFF) on the exact live SQL.
            val plan = explain(captured.sql, options = "COSTS OFF", readOnly = true)
            val verbosePlan = explain(captured.sql, options = "COSTS OFF, VERBOSE", readOnly = true)
            assertPendingAskMaterializedInRootStatesPlan(plan, verbosePlan)

            resetLiveQueryInspector()
            val analyzePlan = explain(captured.sql, options = "ANALYZE, COSTS OFF", readOnly = true)
            val renderedAnalyze = analyzePlan.joinToString("\n")
            val analyzeCteRange = extractSubtreeRange(analyzePlan, "CTE root_states")
            val analyzeCteLines = analyzePlan.slice(analyzeCteRange)
            assertTrue(
                analyzeCteLines.any { "Limit" in it && "loops=${expectedRoots.size}" in it },
                "Expected pending-ask Limit inside CTE root_states to loop U=${expectedRoots.size} times (not N=${expectedScheduleIds.size}):\n$renderedAnalyze",
            )

            // 3. Detail and ordering regression checks.
            assertEquals(expectedScheduleIds, entries.map { it.record.scheduleId })
            val byId = entries.associateBy { it.record.scheduleId }

            val entry1 = assertNotNull(byId[sEnabledOverriddenJob.scheduleId])
            assertEquals(rootOnlinePending, entry1.rootAgentId)
            assertEquals("Online Root", entry1.sessionName)
            assertEquals("/detail/online", entry1.cwd)
            assertEquals(PendingAskOnlineEnvId, entry1.environmentId)
            assertTrue(entry1.environmentOnline)
            assertTrue(entry1.sessionRunning)
            assertTrue(entry1.sessionHasPendingAsk)
            assertTrue(entry1.sessionAwaitingEvent)
            assertFalse(entry1.sessionHasError)
            assertEquals(overriddenJobScheduledAt1, entry1.record.triggerAt)
            assertNotEquals(storedTriggerAt1, entry1.record.triggerAt)
            assertNull(entry1.record.cron)
            assertNull(entry1.record.deadLetterError)
            assertEquals(sessionCreatedA, entry1.createdAt)
            assertEquals(sessionUpdatedA, entry1.updatedAt)
            assertEquals(sEnabledOverriddenJob.createdAt, entry1.record.createdAt)
            assertNotEquals(entry1.createdAt, entry1.record.createdAt)

            val entryPaused1 = assertNotNull(byId[sPausedFirst.scheduleId])
            assertEquals(rootOnlinePending, entryPaused1.rootAgentId)
            assertFalse(entryPaused1.record.enabled)
            assertEquals(sPausedFirst.triggerAt, entryPaused1.record.triggerAt)
            assertTrue(entryPaused1.sessionRunning)
            assertTrue(entryPaused1.sessionHasPendingAsk)
            assertTrue(entryPaused1.sessionAwaitingEvent)
            assertFalse(entryPaused1.sessionHasError)
            assertEquals(sessionCreatedA, entryPaused1.createdAt)
            assertNotEquals(entryPaused1.createdAt, entryPaused1.record.createdAt)

            val entryDeadLetter = assertNotNull(byId[sEnabledDeadLetter.scheduleId])
            assertEquals(rootOfflineError, entryDeadLetter.rootAgentId)
            assertNull(entryDeadLetter.sessionName)
            assertEquals("/detail/offline", entryDeadLetter.cwd)
            assertEquals(PendingAskOfflineEnvId, entryDeadLetter.environmentId)
            assertFalse(entryDeadLetter.environmentOnline)
            assertFalse(entryDeadLetter.sessionRunning)
            assertFalse(entryDeadLetter.sessionHasPendingAsk)
            assertFalse(entryDeadLetter.sessionAwaitingEvent)
            assertTrue(entryDeadLetter.sessionHasError)
            assertEquals("scheduler dead-letter failure", entryDeadLetter.record.deadLetterError)
            assertEquals(sessionCreatedB, entryDeadLetter.createdAt)
            assertEquals(sessionUpdatedB, entryDeadLetter.updatedAt)
            assertEquals(sEnabledDeadLetter.createdAt, entryDeadLetter.record.createdAt)
            assertNotEquals(entryDeadLetter.createdAt, entryDeadLetter.record.createdAt)

            val entryTiedSecond = assertNotNull(byId[sEnabledTiedSecond.scheduleId])
            assertEquals(rootOnlinePending, entryTiedSecond.rootAgentId)
            assertTrue(entryTiedSecond.record.enabled)
            assertEquals(base + 2.hours, entryTiedSecond.record.triggerAt)
            assertTrue(entryTiedSecond.sessionRunning)
            assertTrue(entryTiedSecond.sessionHasPendingAsk)
            assertTrue(entryTiedSecond.sessionAwaitingEvent)
            assertFalse(entryTiedSecond.sessionHasError)
            assertTrue(entryTiedSecond.environmentOnline)
            assertEquals("Online Root", entryTiedSecond.sessionName)
            assertEquals(sessionCreatedA, entryTiedSecond.createdAt)
            assertEquals(sessionUpdatedA, entryTiedSecond.updatedAt)
            assertEquals(sEnabledTiedSecond.createdAt, entryTiedSecond.record.createdAt)
            assertNotEquals(entryTiedSecond.createdAt, entryTiedSecond.record.createdAt)

            val entryCron = assertNotNull(byId[sEnabledCron.scheduleId])
            assertEquals(rootOfflineError, entryCron.rootAgentId)
            assertEquals("CRON_TZ=Asia/Shanghai 15 9 * * *", entryCron.record.cron)
            assertEquals(cronJobAt, entryCron.record.triggerAt)
            assertNull(entryCron.record.deadLetterError)
            assertNull(entryCron.sessionName)
            assertFalse(entryCron.environmentOnline)
            assertFalse(entryCron.sessionHasPendingAsk)
            assertTrue(entryCron.sessionHasError)

            val entryPausedCron = assertNotNull(byId[sPausedCron.scheduleId])
            assertEquals(rootPausedOnly, entryPausedCron.rootAgentId)
            assertFalse(entryPausedCron.record.enabled)
            assertEquals("CRON_TZ=UTC 0 7 * * 1-5", entryPausedCron.record.cron)
            assertNull(entryPausedCron.record.triggerAt)
            assertEquals("Paused Only", entryPausedCron.sessionName)
            assertTrue(entryPausedCron.environmentOnline)
            assertFalse(entryPausedCron.sessionRunning)
            assertTrue(entryPausedCron.sessionHasPendingAsk)
            assertFalse(entryPausedCron.sessionAwaitingEvent)
            assertFalse(entryPausedCron.sessionHasError)

            val entryPausedSecond = assertNotNull(byId[sPausedSecondOnPausedRoot.scheduleId])
            assertEquals(rootPausedOnly, entryPausedSecond.rootAgentId)
            assertFalse(entryPausedSecond.record.enabled)
            assertEquals(sPausedSecondOnPausedRoot.triggerAt, entryPausedSecond.record.triggerAt)
            assertTrue(entryPausedSecond.sessionHasPendingAsk)

            // 4. Deleting all schedules makes EXPLAIN ANALYZE execute 0 pending-ask scans.
            for (id in expectedScheduleIds) assertTrue(schedules.delete(id))
            resetLiveQueryInspector()
            assertTrue(catalog.managedSchedules().isEmpty())
            assertEquals(emptyList(), readCapturedQuery().frontierCalls)

            resetLiveQueryInspector()
            val emptyAnalyze = explain(captured.sql, options = "ANALYZE, COSTS OFF", readOnly = true)
            val emptyCteRange = extractSubtreeRange(emptyAnalyze, "CTE root_states")
            val emptyCteLines = emptyAnalyze.slice(emptyCteRange)
            assertTrue(
                emptyCteLines.any { "Limit" in it && "never executed" in it },
                "Expected pending-ask Limit never executed on empty schedules:\n${emptyAnalyze.joinToString("\n")}",
            )
        }
    }
}
