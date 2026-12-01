@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleRepository
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.UndeliveredAskUserAnswer
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlError
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.SessionGroupsTable
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.use
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import org.sqlite.JDBC as SqliteJdbcDriver
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import java.util.Properties
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private data class ImporterTestPgEnv(
    val host: String,
    val port: Int,
    val db: String,
    val user: String,
    val password: String,
    val roUser: String,
    val roPassword: String,
)

private fun loadImporterTestPgEnvOrNull(): ImporterTestPgEnv? {
    val cloudHost = System.getenv("KODEX_TEST_CLOUD_PG_HOST")?.takeIf { it.isNotBlank() }
    val pgHost = System.getenv("KODEX_TEST_PG_HOST")?.takeIf { it.isNotBlank() }
    val host = cloudHost ?: pgHost ?: return null
    val useCloud = cloudHost != null
    fun env(cloudName: String, pgName: String, default: String): String {
        val primary = if (useCloud) System.getenv(cloudName) else System.getenv(pgName)
        val fallback = if (useCloud) System.getenv(pgName) else System.getenv(cloudName)
        return primary?.takeIf { it.isNotBlank() }
            ?: fallback?.takeIf { it.isNotBlank() }
            ?: default
    }
    val port = env("KODEX_TEST_CLOUD_PG_PORT", "KODEX_TEST_PG_PORT", "5432").toInt()
    return ImporterTestPgEnv(
        host = host,
        port = port,
        db = env("KODEX_TEST_CLOUD_PG_DB", "KODEX_TEST_PG_DB", "kodex_test"),
        user = env("KODEX_TEST_CLOUD_PG_USER", "KODEX_TEST_PG_USER", "postgres"),
        password = env("KODEX_TEST_CLOUD_PG_PASSWORD", "KODEX_TEST_PG_PASSWORD", "postgres"),
        roUser = env("KODEX_TEST_CLOUD_PG_RO_USER", "KODEX_TEST_PG_RO_USER", "kodex_sql_ro"),
        roPassword = env("KODEX_TEST_CLOUD_PG_RO_PASSWORD", "KODEX_TEST_PG_RO_PASSWORD", "kodex_ro_pass"),
    )
}

private suspend fun withIsolatedImporterSchema(
    env: ImporterTestPgEnv,
    block: suspend (PostgresDatabase, String) -> Unit,
) {
    val schemaName = "import_test_${Random.nextLong().toULong().toString(16)}"
    val adminConfig = PostgresConfig(
        host = env.host,
        port = env.port,
        database = env.db,
        schema = "public",
        sslMode = PostgresSslMode.Disable,
    )
    val appCreds = PostgresCredentials(env.user, env.password)
    val roCreds = PostgresCredentials(env.roUser, env.roPassword)
    PostgresDatabase.open(adminConfig, appCreds).use { adminDb ->
        adminDb.transaction {
            exec("""CREATE SCHEMA "$schemaName"""")
        }
    }
    try {
        val isolatedConfig = adminConfig.copy(schema = schemaName)
        PostgresDatabase.open(isolatedConfig, appCreds, roCreds).use { database ->
            block(database, schemaName)
        }
    } finally {
        runCatching {
            PostgresDatabase.open(adminConfig, appCreds).use { adminDb ->
                adminDb.transaction {
                    exec("""DROP SCHEMA IF EXISTS "$schemaName" CASCADE""")
                }
            }
        }
    }
}

private fun fileSha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
    return HexFormat.of().formatHex(digest)
}

private fun createSqliteV5Database(
    file: File,
    includeSessionGroups: Boolean = true,
    userVersion: Int = 5,
    applicationId: Int = 0x4B445830,
    populate: (Connection) -> Unit = {},
) {
    val url = "jdbc:sqlite:${file.absolutePath}"
    SqliteJdbcDriver().connect(url, Properties())!!.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.execute("CREATE TABLE sessions (session_id INTEGER PRIMARY KEY)")
            stmt.execute(
                """
                CREATE TABLE agents (
                    agent_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id INTEGER NOT NULL,
                    parent_agent_id INTEGER,
                    completed INTEGER NOT NULL DEFAULT 0,
                    cache_nonce INTEGER NOT NULL DEFAULT 1
                )
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE agent_commits (
                    agent_id INTEGER NOT NULL,
                    type TEXT NOT NULL,
                    "index" INTEGER NOT NULL,
                    payload_json TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    PRIMARY KEY (agent_id, type, "index")
                )
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE session_catalog_view (
                    root_agent_id INTEGER PRIMARY KEY,
                    name TEXT,
                    cwd TEXT,
                    created_at TEXT,
                    updated_at TEXT
                )
                """.trimIndent(),
            )
            if (includeSessionGroups) {
                stmt.execute(
                    """
                    CREATE TABLE session_groups (
                        cwd_key TEXT PRIMARY KEY,
                        cwd TEXT UNIQUE,
                        group_nonce INTEGER NOT NULL DEFAULT 1
                    )
                    """.trimIndent(),
                )
            }
            stmt.execute(
                """
                CREATE TABLE schedules (
                    schedule_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    agent_id INTEGER NOT NULL,
                    trigger_at_epoch_seconds INTEGER NOT NULL,
                    trigger_at_nanoseconds INTEGER NOT NULL,
                    cron TEXT,
                    description TEXT NOT NULL,
                    created_at TEXT NOT NULL
                )
                """.trimIndent(),
            )
            stmt.execute("PRAGMA main.application_id = $applicationId")
            stmt.execute("PRAGMA main.user_version = $userVersion")
        }
        populate(conn)
    }
}

private fun insertSqliteCommit(
    conn: Connection,
    agentId: Int,
    type: String,
    index: Int,
    payloadJson: String,
    createdAt: String,
) {
    conn.prepareStatement(
        """INSERT INTO agent_commits (agent_id, type, "index", payload_json, created_at) VALUES (?, ?, ?, ?, ?)""",
    ).use { ps ->
        ps.setInt(1, agentId)
        ps.setString(2, type)
        ps.setInt(3, index)
        ps.setString(4, payloadJson)
        ps.setString(5, createdAt)
        ps.executeUpdate()
    }
}

val sqliteToPostgresImporterTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("32->31 legacy commit type mapping, skipped steer handling, report JSON serialization, and CLI import-sqlite registration") {
        assertEquals(32, LegacyV5CommitTypeMapping.size)
        assertEquals(AgentCommitType.All, LegacyV5CommitTypeMapping.values.toSet())
        assertEquals(AgentCommitType.AssistantMessageFinal, LegacyV5CommitTypeMapping["assistant_message"])
        assertEquals(AgentCommitType.AssistantMessageFinal, LegacyV5CommitTypeMapping["assistant_message_final"])
        assertEquals(AgentCommitType.ToolCommandExecution, LegacyV5CommitTypeMapping["command_execution_tool_event"])
        assertEquals(AgentCommitType.ToolInvalidCall, LegacyV5CommitTypeMapping["invalid_tool_call"])
        assertEquals(AgentCommitType.ToolServerSearch, LegacyV5CommitTypeMapping["server_tool_search"])
        assertEquals(AgentCommitType.ToolHostedWebSearch, LegacyV5CommitTypeMapping["hosted_web_search"])
        assertEquals(AgentCommitType.ToolHostedImageGeneration, LegacyV5CommitTypeMapping["hosted_image_generation"])
        assertEquals(AgentCommitType.CompactionReplay, LegacyV5CommitTypeMapping["context_compaction"])
        assertEquals(AgentCommitType.SettingsSnapshot, LegacyV5CommitTypeMapping["settings"])
        assertEquals(AgentCommitType.UnstableSnapshot, LegacyV5CommitTypeMapping["unstable"])
        assertNull(LegacyV5CommitTypeMapping["steer"])
        assertEquals(AgentCommitType.AskUserSnapshot, LegacyV5CommitTypeMapping["ask_user"])

        val json = Json { encodeDefaults = true }
        val reportWithNulls = SqliteImportReport(
            agentsImported = 0,
            rootSessionsImported = 0,
            commitsImported = 0,
            catalogEntriesImported = 0,
            sessionGroupsImported = 0,
            schedulesImported = 0,
            assistantMessagesMerged = 0,
            skippedSteerRows = 2,
            agentIdSequenceWatermark = null,
            scheduleIdSequenceWatermark = null,
            environmentId = "local",
        )
        val encoded = json.encodeToString(SqliteImportReport.serializer(), reportWithNulls)
        val decoded = json.decodeFromString(SqliteImportReport.serializer(), encoded)
        assertEquals(reportWithNulls, decoded)

        val cli = buildCloudBackendCli()
        assertTrue(cli.registeredSubcommands().any { it.commandName == "import-sqlite" })
    }

    test("Source validator fails closed on missing file, bad signature, unsupported version, and commit collision without PG") {
        val tempDir = Files.createTempDirectory("kodex-import-unit-").toFile()
        try {
            // 1. Missing file
            val missingErr = assertFailsWith<SqliteImportException> {
                validateSqliteV5Source(File(tempDir, "does-not-exist.db").absolutePath)
            }
            assertEquals(SqliteImportErrorCode.INVALID_SOURCE, missingErr.code)

            // 2. Non-SQLite file
            val notSqlite = File(tempDir, "plain.txt").apply { writeText("not a sqlite file ".repeat(20)) }
            val notSqliteErr = assertFailsWith<SqliteImportException> {
                validateSqliteV5Source(notSqlite.absolutePath)
            }
            assertEquals(SqliteImportErrorCode.INVALID_SOURCE, notSqliteErr.code)

            // 3. Wrong application_id
            val wrongAppId = File(tempDir, "wrong-appid.db")
            createSqliteV5Database(wrongAppId, applicationId = 0x12345678)
            val wrongAppIdErr = assertFailsWith<SqliteImportException> {
                validateSqliteV5Source(wrongAppId.absolutePath)
            }
            assertEquals(SqliteImportErrorCode.INVALID_SOURCE, wrongAppIdErr.code)

            // 4. Unsupported user_version (v4 and v6)
            val v4Db = File(tempDir, "v4.db")
            createSqliteV5Database(v4Db, userVersion = 4)
            assertEquals(
                SqliteImportErrorCode.UNSUPPORTED_SOURCE_VERSION,
                assertFailsWith<SqliteImportException> { validateSqliteV5Source(v4Db.absolutePath) }.code,
            )

            val v6Db = File(tempDir, "v6.db")
            createSqliteV5Database(v6Db, userVersion = 6)
            assertEquals(
                SqliteImportErrorCode.UNSUPPORTED_SOURCE_VERSION,
                assertFailsWith<SqliteImportException> { validateSqliteV5Source(v6Db.absolutePath) }.code,
            )

            // 5. Commit type collision (assistant_message + assistant_message_final at same agent_id & index)
            val collisionDb = File(tempDir, "collision.db")
            createSqliteV5Database(collisionDb) { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("INSERT INTO sessions (session_id) VALUES (1)")
                    stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (1, 1, NULL, 0, 1)")
                }
                insertSqliteCommit(conn, 1, "assistant_message", 5, """{"v":1}""", "2026-11-10T10:00:00Z")
                insertSqliteCommit(conn, 1, "assistant_message_final", 5, """{"v":2}""", "2026-11-10T10:00:01Z")
            }
            val collisionErr = assertFailsWith<SqliteImportException> {
                validateSqliteV5Source(collisionDb.absolutePath)
            }
            assertEquals(SqliteImportErrorCode.COMMIT_TYPE_COLLISION, collisionErr.code)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    test("Fixture 1 (3-01): All 32 mapped legacy AgentCommitType values migrate cleanly, legacy steer rows are skipped, and illegal type fails closed") {
        val env = loadImporterTestPgEnvOrNull() ?: return@test
        withTimeout(60.seconds) {
            val tempDir = Files.createTempDirectory("kodex-import-fixture1-").toFile()
            try {
                // 1a. All 32 mapped legacy types + 2 legacy "steer" rows (shared index + standalone index)
                val validDb = File(tempDir, "fixture1-33-types.db")
                val largePadding = "kodex-lz4-compressible-payload-".repeat(700) // ~21 KB -> triggers PG TOAST LZ4!
                val expectedRows = LinkedHashMap<Pair<Int, String>, String>() // (commit_index, targetWireName) -> verbatim payload

                val all32MappedLegacyTypes = LegacyV5CommitTypeMapping.keys.toList()
                assertEquals(32, all32MappedLegacyTypes.size)
                val sharedIndexTypes = setOf(
                    "settings",
                    "unstable",
                    "ask_user",
                    "llm_request_meta_response",
                    "command_execution_tool_event",
                    "reasoning",
                )

                createSqliteV5Database(validDb, includeSessionGroups = false) { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (1)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (1, 1, NULL, 0, 1)")
                        stmt.execute(
                            """
                            INSERT INTO session_catalog_view (root_agent_id, name, cwd, created_at, updated_at)
                            VALUES (1, 'All 33 Commit Types', '/workspace/fixture1', '2026-11-10T01:00:00Z', '2026-11-10T02:00:00Z')
                            """.trimIndent(),
                        )
                    }
                    var nextIndex = 10
                    for ((ord, legacyType) in all32MappedLegacyTypes.withIndex()) {
                        val commitIndex = when (legacyType) {
                            "assistant_message" -> 0
                            "assistant_message_final" -> 1
                            in sharedIndexTypes -> 2 // 6 distinct commit types sharing the exact same commit_index!
                            else -> nextIndex++
                        }
                        val payload = if (legacyType == "user_message") {
                            """{"kind":"$legacyType","ord":$ord,"blob":"$largePadding"}"""
                        } else {
                            """{"kind":"$legacyType","ord":$ord,"preserve":"verbatim-exact-$commitIndex"}"""
                        }
                        val ts = "2026-11-10T01:00:${(ord % 60).toString().padStart(2, '0')}.123456Z"
                        insertSqliteCommit(conn, 1, legacyType, commitIndex, payload, ts)
                        val targetWireName = LegacyV5CommitTypeMapping.getValue(legacyType).wireName
                        assertNull(expectedRows.put(commitIndex to targetWireName, payload))
                    }
                    // Also insert two legacy "steer" rows (one sharing commit_index 2, one standalone) that MUST be skipped.
                    insertSqliteCommit(conn, 1, "steer", 2, """[]""", "2026-11-10T01:00:50.123456Z")
                    insertSqliteCommit(conn, 1, "steer", nextIndex++, """[{"type":"user_message","content":[]}]""", "2026-11-10T01:00:51.123456Z")
                }

                val shaBefore = fileSha256(validDb)
                withIsolatedImporterSchema(env) { database, schemaName ->
                    val report = importSqliteV5ToPostgres(
                        SqliteImportConfig(sqliteDbPath = validDb.absolutePath, environmentId = "eu-west-1"),
                        database,
                    )
                    assertEquals(shaBefore, fileSha256(validDb), "Source SQLite file must remain byte-for-byte unchanged")
                    assertEquals(1, report.agentsImported)
                    assertEquals(1, report.rootSessionsImported)
                    assertEquals(32, report.commitsImported)
                    assertEquals(1, report.catalogEntriesImported)
                    assertEquals(1, report.sessionGroupsImported)
                    assertEquals(0, report.schedulesImported)
                    assertEquals(1, report.assistantMessagesMerged)
                    assertEquals(2, report.skippedSteerRows)
                    assertEquals(1L, report.agentIdSequenceWatermark)
                    assertNull(report.scheduleIdSequenceWatermark)
                    assertEquals("eu-west-1", report.environmentId)

                    database.transaction {
                        val compressionExpr = CustomFunction(
                            "pg_column_compression",
                            VarCharColumnType(),
                            AgentCommitsTable.payloadJson,
                        )
                        val rows = AgentCommitsTable
                            .select(
                                AgentCommitsTable.commitIndex,
                                AgentCommitsTable.type,
                                AgentCommitsTable.payloadJson,
                                compressionExpr,
                            )
                            .where { AgentCommitsTable.agentId eq 1 }
                            .orderBy(
                                AgentCommitsTable.commitIndex to SortOrder.ASC,
                                AgentCommitsTable.type to SortOrder.ASC,
                            )
                            .toList()
                        assertEquals(32, rows.size)
                        val actualMap = LinkedHashMap<Pair<Int, String>, String>()
                        var largeRowCompression: String? = null
                        for (row in rows) {
                            val idx = row[AgentCommitsTable.commitIndex]
                            val type = row[AgentCommitsTable.type]
                            val payload = row[AgentCommitsTable.payloadJson]
                            val compression = row.getOrNull(compressionExpr)
                            assertTrue(type != "steer_snapshot" && type != "steer")
                            actualMap[idx to type] = payload
                            if (type == AgentCommitType.UserMessage.wireName) {
                                largeRowCompression = compression
                            }
                        }
                        assertEquals(expectedRows, actualMap)
                        assertEquals(31, actualMap.keys.map { it.second }.toSet().size)
                        assertEquals(
                            2,
                            actualMap.keys.count { it.second == AgentCommitType.AssistantMessageFinal.wireName },
                        )
                        assertEquals(
                            sharedIndexTypes.size,
                            actualMap.keys.count { it.first == 2 },
                        )
                        assertEquals("lz4", largeRowCompression, "Expected TOAST LZ4 compression on large payload_json")

                        // Derived session_groups when SQLite v5 omitted session_groups
                        val groups = SessionGroupsTable.selectAll().map { row ->
                            listOf(
                                row[SessionGroupsTable.environmentId],
                                row[SessionGroupsTable.cwdKey],
                                row[SessionGroupsTable.cwd],
                                row[SessionGroupsTable.groupNonce],
                            )
                        }
                        assertEquals(listOf(listOf("eu-west-1", "p:/workspace/fixture1", "/workspace/fixture1", 1L)), groups)
                    }
                }

                // 1b. Illegal old type fails closed leaving PG schema completely empty
                val illegalDb = File(tempDir, "fixture1-illegal-type.db")
                createSqliteV5Database(illegalDb) { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (1)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (1, 1, NULL, 0, 1)")
                    }
                    insertSqliteCommit(conn, 1, "user_message", 0, """{"ok":true}""", "2026-11-10T01:00:00Z")
                    insertSqliteCommit(conn, 1, "totally_illegal_legacy_type", 1, """{"bad":true}""", "2026-11-10T01:00:01Z")
                }
                withIsolatedImporterSchema(env) { database, schemaName ->
                    val err = assertFailsWith<SqliteImportException> {
                        importSqliteV5ToPostgres(SqliteImportConfig(illegalDb.absolutePath), database)
                    }
                    assertEquals(SqliteImportErrorCode.UNKNOWN_COMMIT_TYPE, err.code)
                    val remainingTables = database.transaction {
                        exec(
                            """
                            SELECT c.relname FROM pg_catalog.pg_class AS c
                            JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                            WHERE n.nspname = ? AND c.relkind IN ('r', 'p')
                            """.trimIndent(),
                            listOf(VarCharColumnType() to schemaName),
                        ) { rs ->
                            buildList {
                                while (rs.next()) add(rs.getString(1))
                            }
                        }.orEmpty()
                    }
                    assertTrue(remainingTables.isEmpty(), "Expected PG schema to remain untouched/empty on illegal commit type")
                }
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    test("Fixture 2 (3-02): Crossed old IDs (Session 12<->Root 90, Session 90<->Root 12, Agent 0, watermark 300/50) work end-to-end with PG repositories and kodex_sql_ro") {
        val env = loadImporterTestPgEnvOrNull() ?: return@test
        withTimeout(60.seconds) {
            val tempDir = Files.createTempDirectory("kodex-import-fixture2-").toFile()
            try {
                val crossedDb = File(tempDir, "fixture2-crossed-ids.db")
                val t0 = Instant.parse("2026-11-16T08:00:00Z")
                val t1 = Instant.parse("2026-11-16T08:01:00Z")
                val t2 = Instant.parse("2026-11-16T08:02:00Z")
                val trigger10 = Instant.parse("2026-12-01T10:00:00.123000Z")
                val trigger20 = Instant.parse("2026-12-01T12:00:00.456000Z")

                val root90Settings = KodexAgentSettings(
                    model = OpenAiModelId("gpt-5"),
                    name = "Old Session 12 -> Root 90",
                    cwd = Path("/repo/alpha"),
                )
                val root90User = StableUserMessage(listOf(ContentItem.InputText("Prompt exclusively for Root 90")))
                val root90Assistant = StableAssistantMessage(
                    content = listOf(ContentItem.OutputText("Merged legacy assistant answer for Root 90")),
                    phase = null,
                )
                val root90Ask = AskUserSnapshot(
                    entries = listOf(
                        AskUserEntry(
                            askId = AskId(1),
                            questions = RequestUserInputArgs(
                                listOf(RequestUserInputQuestion(id = "q90_1", header = "Root 90 Ask 1", question = "Approve alpha step 1?")),
                            ),
                            createdAt = t1,
                        ),
                        AskUserEntry(
                            askId = AskId(2),
                            questions = RequestUserInputArgs(
                                listOf(RequestUserInputQuestion(id = "q90_2", header = "Root 90 Ask 2", question = "Approve alpha step 2?")),
                            ),
                            createdAt = t2,
                        ),
                    ),
                )

                val root12Settings = KodexAgentSettings(
                    model = OpenAiModelId("gpt-5"),
                    name = "Old Session 90 -> Root 12",
                    cwd = Path("/repo/beta"),
                )
                val root12User = StableUserMessage(listOf(ContentItem.InputText("Prompt exclusively for Root 12")))
                val root12Assistant = StableAssistantMessage(
                    content = listOf(ContentItem.OutputText("Final assistant answer for Root 12")),
                    phase = MessagePhase.FinalAnswer,
                )
                val root12Ask = AskUserSnapshot(
                    entries = listOf(
                        AskUserEntry(
                            askId = AskId(1),
                            questions = RequestUserInputArgs(
                                listOf(RequestUserInputQuestion(id = "q12_1", header = "Root 12 Ask 1", question = "Approve beta step 1?")),
                            ),
                            createdAt = t1,
                        ),
                    ),
                )

                val root0Settings = KodexAgentSettings(
                    model = OpenAiModelId("gpt-5"),
                    name = "Zero Root Agent",
                )
                val root0User = StableUserMessage(listOf(ContentItem.InputText("Boundary test for AgentId(0)")))

                createSqliteV5Database(crossedDb, includeSessionGroups = true) { conn ->
                    conn.createStatement().use { stmt ->
                        // Old Session 12 -> Root 90 (archived), child 91, grandchild 92
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (12)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (90, 12, NULL, 1, 7)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (91, 12, 90, 0, 3)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (92, 12, 91, 1, 2)")

                        // Old Session 90 -> Root 12 (unarchived), child 13
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (90)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (12, 90, NULL, 0, 4)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (13, 90, 12, 0, 5)")

                        // Old Session 0 -> Root 0 (boundary AgentId(0))
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (0)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (0, 0, NULL, 0, 1)")

                        // Simulate deleted highest-numbered agent 300 and schedule 50 in sqlite_sequence!
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (300)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (300, 300, NULL, 0, 1)")
                        stmt.execute("DELETE FROM agents WHERE agent_id = 300")
                        stmt.execute("DELETE FROM sessions WHERE session_id = 300")

                        // Catalog entries
                        stmt.execute(
                            """
                            INSERT INTO session_catalog_view (root_agent_id, name, cwd, created_at, updated_at) VALUES
                            (90, 'Old Session 12 -> Root 90', '/repo/alpha', '2026-11-16T08:00:00Z', '2026-11-16T08:02:00Z'),
                            (12, 'Old Session 90 -> Root 12', '/repo/beta', '2026-11-16T08:00:00Z', '2026-11-16T08:03:00Z'),
                            (0, 'Zero Root Agent', NULL, '2026-11-16T07:00:00Z', '2026-11-16T07:01:00Z')
                            """.trimIndent(),
                        )

                        // Session groups with custom nonces
                        stmt.execute(
                            """
                            INSERT INTO session_groups (cwd_key, cwd, group_nonce) VALUES
                            ('/repo/alpha', '/repo/alpha', 11),
                            ('/repo/beta', '/repo/beta', 22),
                            ('', NULL, 5)
                            """.trimIndent(),
                        )

                        // Schedules on both trees + deleted schedule 50 watermark
                        stmt.execute(
                            """
                            INSERT INTO schedules (schedule_id, agent_id, trigger_at_epoch_seconds, trigger_at_nanoseconds, cron, description, created_at) VALUES
                            (10, 90, ${trigger10.epochSeconds}, ${trigger10.nanosecondsOfSecond}, NULL, 'Root 90 reminder', '2026-11-16T08:00:00Z'),
                            (11, 91, ${trigger10.epochSeconds + 60}, 0, NULL, 'Child 91 reminder', '2026-11-16T08:00:10Z'),
                            (12, 92, ${trigger10.epochSeconds + 120}, 0, NULL, 'Grandchild 92 reminder', '2026-11-16T08:00:20Z'),
                            (20, 12, ${trigger20.epochSeconds}, ${trigger20.nanosecondsOfSecond}, '0 * * * *', 'Root 12 hourly', '2026-11-16T08:01:00Z'),
                            (21, 13, ${trigger20.epochSeconds + 60}, 0, NULL, 'Child 13 reminder', '2026-11-16T08:01:10Z'),
                            (50, 12, ${trigger20.epochSeconds + 300}, 0, NULL, 'Deleted watermark schedule', '2026-11-16T08:01:20Z')
                            """.trimIndent(),
                        )
                        stmt.execute("DELETE FROM schedules WHERE schedule_id = 50")
                    }

                    // Commits for Root 90 (uses legacy "assistant_message", "settings", "ask_user")
                    insertSqliteCommit(conn, 90, "settings", 0, root90Settings.encodePayloadJson(), t0.toString())
                    insertSqliteCommit(conn, 90, "user_message", 1, root90User.encodePayloadJson(), t1.toString())
                    insertSqliteCommit(conn, 90, "assistant_message", 2, root90Assistant.encodePayloadJson(), t2.toString())
                    insertSqliteCommit(conn, 90, "ask_user", 2, root90Ask.encodePayloadJson(), t2.toString())

                    // Commits for Child 91 & Grandchild 92
                    insertSqliteCommit(
                        conn,
                        91,
                        "settings",
                        0,
                        KodexAgentSettings(model = OpenAiModelId("gpt-5"), name = "Child 91").encodePayloadJson(),
                        t0.toString(),
                    )
                    insertSqliteCommit(
                        conn,
                        92,
                        "settings",
                        0,
                        KodexAgentSettings(model = OpenAiModelId("gpt-5"), name = "Grandchild 92").encodePayloadJson(),
                        t0.toString(),
                    )

                    // Commits for Root 12 (uses "assistant_message_final", "settings", "ask_user" with same AskId(1))
                    insertSqliteCommit(conn, 12, "settings", 0, root12Settings.encodePayloadJson(), t0.toString())
                    insertSqliteCommit(conn, 12, "user_message", 1, root12User.encodePayloadJson(), t1.toString())
                    insertSqliteCommit(conn, 12, "assistant_message_final", 2, root12Assistant.encodePayloadJson(), t2.toString())
                    insertSqliteCommit(conn, 12, "ask_user", 2, root12Ask.encodePayloadJson(), t2.toString())

                    // Commits for Child 13
                    insertSqliteCommit(
                        conn,
                        13,
                        "settings",
                        0,
                        KodexAgentSettings(model = OpenAiModelId("gpt-5"), name = "Child 13").encodePayloadJson(),
                        t0.toString(),
                    )

                    // Commits for Agent 0
                    insertSqliteCommit(conn, 0, "settings", 0, root0Settings.encodePayloadJson(), t0.toString())
                    insertSqliteCommit(conn, 0, "user_message", 1, root0User.encodePayloadJson(), t1.toString())
                }

                val shaBefore = fileSha256(crossedDb)
                withIsolatedImporterSchema(env) { database, _ ->
                    val report = importSqliteV5ToPostgres(
                        SqliteImportConfig(sqliteDbPath = crossedDb.absolutePath, environmentId = "cloud-us-east"),
                        database,
                    )
                    assertEquals(shaBefore, fileSha256(crossedDb), "Source SQLite file SHA-256 must be unchanged")
                    assertEquals(6, report.agentsImported)
                    assertEquals(3, report.rootSessionsImported)
                    assertEquals(13, report.commitsImported)
                    assertEquals(3, report.catalogEntriesImported)
                    assertEquals(3, report.sessionGroupsImported)
                    assertEquals(5, report.schedulesImported)
                    assertEquals(1, report.assistantMessagesMerged)
                    assertEquals(300L, report.agentIdSequenceWatermark)
                    assertEquals(50L, report.scheduleIdSequenceWatermark)
                    assertEquals("cloud-us-east", report.environmentId)

                    grantReadOnlySqlRole(database, env.roUser, enforceReadOnlyRole = false)

                    val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
                    try {
                        testKodexAgentDependencies().use { deps ->
                            val broker = InMemoryMqBroker()
                            lateinit var scheduleRepo: PostgresScheduleRepository
                            val sessionRepo = scope.PostgresKodexSessionRepository(
                                database = database,
                                dependencies = deps,
                                broker = broker,
                                environmentId = "cloud-us-east",
                                onDeleteInTransaction = { tx, rootId ->
                                    scheduleRepo.deleteForSessionInTransaction(tx, rootId)
                                },
                            )
                            scheduleRepo = scope.PostgresScheduleRepository(
                                database = database,
                                broker = broker,
                            )
                            sessionRepo.use { repo ->
                                // 1. Verify crossed IDs did NOT cross archives, parents, cache_nonce, or histories
                                val rec90 = assertNotNull(repo.getAgentRecord(AgentId(90)))
                                assertEquals(AgentId(90), rec90.rootAgentId)
                                assertNull(rec90.parentAgentId)
                                assertTrue(rec90.completed)

                                val rec91 = assertNotNull(repo.getAgentRecord(AgentId(91)))
                                assertEquals(AgentId(90), rec91.rootAgentId)
                                assertEquals(AgentId(90), rec91.parentAgentId)
                                assertFalse(rec91.completed)

                                val rec92 = assertNotNull(repo.getAgentRecord(AgentId(92)))
                                assertEquals(AgentId(90), rec92.rootAgentId)
                                assertEquals(AgentId(91), rec92.parentAgentId)
                                assertTrue(rec92.completed)

                                val rec12 = assertNotNull(repo.getAgentRecord(AgentId(12)))
                                assertEquals(AgentId(12), rec12.rootAgentId)
                                assertNull(rec12.parentAgentId)
                                assertFalse(rec12.completed)

                                val rec13 = assertNotNull(repo.getAgentRecord(AgentId(13)))
                                assertEquals(AgentId(12), rec13.rootAgentId)
                                assertEquals(AgentId(12), rec13.parentAgentId)
                                assertFalse(rec13.completed)

                                // Verify AgentId(0) boundary!
                                val rec0 = assertNotNull(repo.getAgentRecord(AgentId(0)))
                                assertEquals(AgentId(0), rec0.rootAgentId)
                                assertNull(rec0.parentAgentId)
                                assertFalse(rec0.completed)

                                // Verify session histories, cache_nonce, & AskUserSnapshots are isolated per root
                                val storage90 = repo.open(AgentId(90)).storage
                                assertEquals(7L, storage90.cacheNonce())
                                assertFailsWith<IllegalArgumentException> { repo.open(AgentId(91)) }
                                assertEquals(3L, assertNotNull(repo.openAgent(AgentId(91))).storage.cacheNonce())
                                assertEquals(2L, assertNotNull(repo.openAgent(AgentId(92))).storage.cacheNonce())
                                assertEquals("Old Session 12 -> Root 90", storage90.getSettingsAt(2).name)
                                val msg90 = storage90.getCommitAtOrBefore(2, setOf(AgentCommitType.AssistantMessageFinal))?.commit as? StableAssistantMessage
                                assertEquals("Merged legacy assistant answer for Root 90", msg90?.text)
                                val ask90 = storage90.getCommitAtOrBefore(2, setOf(AgentCommitType.AskUserSnapshot))?.commit as? AskUserSnapshot
                                assertEquals(listOf(AskId(1), AskId(2)), ask90?.entries?.map { it.askId })
                                assertEquals("q90_1", ask90?.entries?.first()?.questions?.questions?.single()?.id)

                                val storage12 = repo.open(AgentId(12)).storage
                                assertEquals(4L, storage12.cacheNonce())
                                assertEquals(5L, assertNotNull(repo.openAgent(AgentId(13))).storage.cacheNonce())
                                assertEquals("Old Session 90 -> Root 12", storage12.getSettingsAt(2).name)
                                val msg12 = storage12.getCommitAtOrBefore(2, setOf(AgentCommitType.AssistantMessageFinal))?.commit as? StableAssistantMessage
                                assertEquals("Final assistant answer for Root 12", msg12?.text)
                                val ask12 = storage12.getCommitAtOrBefore(2, setOf(AgentCommitType.AskUserSnapshot))?.commit as? AskUserSnapshot
                                assertEquals(listOf(AskId(1)), ask12?.entries?.map { it.askId })
                                assertEquals("q12_1", ask12?.entries?.first()?.questions?.questions?.single()?.id)

                                val storage0 = repo.open(AgentId(0)).storage
                                assertEquals(1L, storage0.cacheNonce())
                                assertEquals("Zero Root Agent", storage0.getSettingsAt(1).name)
                                val user0 = storage0.getCommitAtOrBefore(1, setOf(AgentCommitType.UserMessage))?.commit as? StableUserMessage
                                assertEquals("Boundary test for AgentId(0)", (user0?.content?.single() as? ContentItem.InputText)?.text)

                                // Verify session groups preserved custom group_nonce & archive filtering
                                val groupsByCwd = repo.listSessionGroups().associateBy { it.cwd }
                                assertEquals(11L, groupsByCwd["/repo/alpha"]?.groupNonce)
                                assertEquals("cloud-us-east", groupsByCwd["/repo/alpha"]?.environmentId)
                                assertEquals(22L, groupsByCwd["/repo/beta"]?.groupNonce)
                                assertEquals("cloud-us-east", groupsByCwd["/repo/beta"]?.environmentId)
                                assertEquals(5L, groupsByCwd[null]?.groupNonce)
                                assertEquals("cloud-us-east", groupsByCwd[null]?.environmentId)
                                assertTrue(
                                    repo.listSessionsInGroup(
                                        cwd = "/repo/alpha",
                                        includeArchived = false,
                                        limit = 10,
                                        environmentId = "cloud-us-east",
                                    ).entries.isEmpty(),
                                )
                                assertEquals(
                                    listOf(AgentId(90)),
                                    repo.listSessionsInGroup(
                                        cwd = "/repo/alpha",
                                        includeArchived = true,
                                        limit = 10,
                                        environmentId = "cloud-us-east",
                                    ).entries.map { it.rootAgentId },
                                )
                                assertEquals(
                                    listOf(AgentId(12)),
                                    repo.listSessionsInGroup(
                                        cwd = "/repo/beta",
                                        includeArchived = false,
                                        limit = 10,
                                        environmentId = "cloud-us-east",
                                    ).entries.map { it.rootAgentId },
                                )

                                // 2. Verify sequence watermarks: next root is AgentId(301), next schedule is 51!
                                val createdRoot = repo.create()
                                assertEquals(AgentId(301), createdRoot)

                                val createdSchedule = scheduleRepo.create(
                                    agentId = AgentId(12),
                                    triggerAt = Instant.parse("2026-12-05T00:00:00Z"),
                                    cron = null,
                                    description = "Post-import schedule 51",
                                    createdAt = Instant.parse("2026-11-16T09:00:00Z"),
                                )
                                assertEquals(51L, createdSchedule.scheduleId)

                                // 3. Verify cascading delete of Root 90 removes 90/91/92 + schedules 10/11/12 without touching 12/13/0/301!
                                repo.delete(AgentId(90))
                                assertNull(repo.getAgentRecord(AgentId(90)))
                                assertNull(repo.getAgentRecord(AgentId(91)))
                                assertNull(repo.getAgentRecord(AgentId(92)))
                                assertTrue(scheduleRepo.list(AgentId(90)).isEmpty())
                                assertTrue(scheduleRepo.list(AgentId(91)).isEmpty())
                                assertTrue(scheduleRepo.list(AgentId(92)).isEmpty())

                                // Verify Agent 12 subtree, Agent 0, Agent 301, and their schedules remain untouched
                                assertNotNull(repo.getAgentRecord(AgentId(12)))
                                assertNotNull(repo.getAgentRecord(AgentId(13)))
                                assertNotNull(repo.getAgentRecord(AgentId(0)))
                                assertNotNull(repo.getAgentRecord(AgentId(301)))
                                assertEquals(listOf(20L, 51L), scheduleRepo.list(AgentId(12)).map { it.scheduleId })
                                assertEquals(listOf(21L), scheduleRepo.list(AgentId(13)).map { it.scheduleId })

                                // 4. Verify PostgresAgentSql (kodex_sql_ro) against imported PG database
                                val agentSql = PostgresAgentSql(database = database)
                                val agentsRes = agentSql.query(
                                    "SELECT agent_id, root_agent_id, parent_agent_id, completed, cache_nonce FROM agents ORDER BY agent_id ASC",
                                )
                                assertNull(agentsRes.error, "Expected kodex_sql_ro query on agents to succeed: $agentsRes")
                                assertEquals("postgresql", agentsRes.engine)
                                assertEquals(4, agentsRes.rows?.size) // 0, 12, 13, 301

                                val catalogRes = agentSql.query(
                                    "SELECT root_agent_id, environment_id, name FROM session_catalog_view ORDER BY root_agent_id ASC",
                                )
                                assertNull(catalogRes.error, "Expected kodex_sql_ro query on session_catalog_view to succeed: $catalogRes")
                                assertEquals(3, catalogRes.rows?.size) // 0, 12, 301

                                val commitsRes = agentSql.query(
                                    "SELECT commit_index, type FROM agent_commits WHERE agent_id = 12 ORDER BY commit_index ASC, type ASC",
                                )
                                assertNull(commitsRes.error, "Expected kodex_sql_ro query on agent_commits to succeed: $commitsRes")
                                assertEquals(4, commitsRes.rows?.size)

                                // Old sessions table & agents.session_id must fail; schedules must be DENIED
                                val sessionsRes = agentSql.query("SELECT * FROM sessions")
                                assertEquals(PostgresAgentSqlError.QUERY_FAILED, sessionsRes.error?.code)

                                val sessionIdColRes = agentSql.query("SELECT session_id FROM agents")
                                assertEquals(PostgresAgentSqlError.QUERY_FAILED, sessionIdColRes.error?.code)

                                val schedulesRes = agentSql.query("SELECT * FROM schedules")
                                assertEquals(PostgresAgentSqlError.DENIED, schedulesRes.error?.code)

                                val askProjRes = agentSql.query("SELECT * FROM pending_ask_user_deliveries")
                                assertEquals(PostgresAgentSqlError.DENIED, askProjRes.error?.code)

                                val awaitProjRes = agentSql.query("SELECT * FROM agent_await_deadlines")
                                assertEquals(PostgresAgentSqlError.DENIED, awaitProjRes.error?.code)
                            }
                        }
                    } finally {
                        scope.coroutineContext[Job]?.cancelAndJoin()
                    }
                }
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    test("Fixture 3 (G2/T10): Empty-target rejection, incompatible target rejection, bad graph rollback, and clean re-entry") {
        val env = loadImporterTestPgEnvOrNull() ?: return@test
        withTimeout(60.seconds) {
            val tempDir = Files.createTempDirectory("kodex-import-fixture3-").toFile()
            try {
                val validDb = File(tempDir, "valid-small.db")
                createSqliteV5Database(validDb) { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (5)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (7, 5, NULL, 0, 2)")
                        stmt.execute(
                            """
                            INSERT INTO session_catalog_view (root_agent_id, name, cwd, created_at, updated_at)
                            VALUES (7, 'Valid Session', '/repo/clean', '2026-11-20T00:00:00Z', '2026-11-20T00:01:00Z')
                            """.trimIndent(),
                        )
                        stmt.execute("INSERT INTO session_groups (cwd_key, cwd, group_nonce) VALUES ('/repo/clean', '/repo/clean', 3)")
                    }
                    insertSqliteCommit(conn, 7, "user_message", 0, """{"type":"user_message","content":[]}""", "2026-11-20T00:00:00Z")
                }

                // 3a. Non-empty target rejection preserves existing rows without touching them
                withIsolatedImporterSchema(env) { database, schemaName ->
                    val firstReport = importSqliteV5ToPostgres(SqliteImportConfig(validDb.absolutePath), database)
                    assertEquals(1, firstReport.agentsImported)

                    val secondErr = assertFailsWith<SqliteImportException> {
                        importSqliteV5ToPostgres(SqliteImportConfig(validDb.absolutePath), database)
                    }
                    assertEquals(SqliteImportErrorCode.TARGET_NOT_EMPTY, secondErr.code)

                    val existingAgents = database.transaction {
                        AgentsTable.select(AgentsTable.agentId, AgentsTable.cacheNonce)
                            .map { it[AgentsTable.agentId] to it[AgentsTable.cacheNonce] }
                    }
                    assertEquals(listOf(7 to 2L), existingAgents)
                }

                // 3b. Incompatible targets: unknown table and partial Kodex schema
                withIsolatedImporterSchema(env) { database, schemaName ->
                    database.transaction {
                        exec("""CREATE TABLE "$schemaName"."unrelated_app_table" (id INTEGER PRIMARY KEY)""")
                    }
                    val err = assertFailsWith<SqliteImportException> {
                        importSqliteV5ToPostgres(SqliteImportConfig(validDb.absolutePath), database)
                    }
                    assertEquals(SqliteImportErrorCode.INCOMPATIBLE_TARGET, err.code)
                }

                withIsolatedImporterSchema(env) { database, schemaName ->
                    database.transaction {
                        exec("""CREATE TABLE "$schemaName"."agents" (agent_id INTEGER PRIMARY KEY)""")
                    }
                    val err = assertFailsWith<SqliteImportException> {
                        importSqliteV5ToPostgres(SqliteImportConfig(validDb.absolutePath), database)
                    }
                    assertEquals(SqliteImportErrorCode.INCOMPATIBLE_TARGET, err.code)
                }

                // 3c. Bad graphs fail closed leaving PG completely empty, AND clean re-entry succeeds on the exact same PG schema!
                val orphanChildDb = File(tempDir, "bad-orphan-child.db")
                createSqliteV5Database(orphanChildDb) { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (1)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (1, 1, NULL, 0, 1)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (2, 1, 999, 0, 1)")
                    }
                }

                val cycleDb = File(tempDir, "bad-cycle.db")
                createSqliteV5Database(cycleDb) { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (1)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (1, 1, NULL, 0, 1)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (2, 1, 3, 0, 1)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (3, 1, 2, 0, 1)")
                    }
                }

                val missingRootDb = File(tempDir, "bad-missing-root.db")
                createSqliteV5Database(missingRootDb) { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (1)")
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (2)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (1, 1, NULL, 0, 1)")
                    }
                }

                val unknownTypeDb = File(tempDir, "bad-unknown-type.db")
                createSqliteV5Database(unknownTypeDb) { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (1)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (1, 1, NULL, 0, 1)")
                    }
                    insertSqliteCommit(conn, 1, "bad_commit_type", 0, """{}""", "2026-11-20T00:00:00Z")
                }

                withIsolatedImporterSchema(env) { database, schemaName ->
                    assertEquals(
                        SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        assertFailsWith<SqliteImportException> {
                            importSqliteV5ToPostgres(SqliteImportConfig(orphanChildDb.absolutePath), database)
                        }.code,
                    )
                    assertEquals(
                        SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        assertFailsWith<SqliteImportException> {
                            importSqliteV5ToPostgres(SqliteImportConfig(cycleDb.absolutePath), database)
                        }.code,
                    )
                    assertEquals(
                        SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        assertFailsWith<SqliteImportException> {
                            importSqliteV5ToPostgres(SqliteImportConfig(missingRootDb.absolutePath), database)
                        }.code,
                    )
                    assertEquals(
                        SqliteImportErrorCode.UNKNOWN_COMMIT_TYPE,
                        assertFailsWith<SqliteImportException> {
                            importSqliteV5ToPostgres(SqliteImportConfig(unknownTypeDb.absolutePath), database)
                        }.code,
                    )

                    // Confirm PG schema is STILL completely empty after all 4 failed imports!
                    val tablesBeforeReentry = database.transaction {
                        exec(
                            """
                            SELECT c.relname FROM pg_catalog.pg_class AS c
                            JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                            WHERE n.nspname = ? AND c.relkind IN ('r', 'p')
                            """.trimIndent(),
                            listOf(VarCharColumnType() to schemaName),
                        ) { rs ->
                            buildList {
                                while (rs.next()) add(rs.getString(1))
                            }
                        }.orEmpty()
                    }
                    assertTrue(tablesBeforeReentry.isEmpty())

                    // Clean re-entry on the exact same PG schema with a valid SQLite v5 file succeeds!
                    val reentryReport = importSqliteV5ToPostgres(
                        SqliteImportConfig(validDb.absolutePath, environmentId = "reentry-env"),
                        database,
                    )
                    assertEquals(1, reentryReport.agentsImported)
                    assertEquals(1, reentryReport.rootSessionsImported)
                    assertEquals(1, reentryReport.commitsImported)
                    assertEquals(1, reentryReport.catalogEntriesImported)
                    assertEquals(1, reentryReport.sessionGroupsImported)
                    assertEquals(7L, reentryReport.agentIdSequenceWatermark)
                    assertEquals("reentry-env", reentryReport.environmentId)
                }
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    test("Importer populates pending_ask_user_deliveries and agent_await_deadlines projections for imported SQLite v5 histories") {
        val env = loadImporterTestPgEnvOrNull() ?: return@test
        withTimeout(60.seconds) {
            val tempDir = Files.createTempDirectory("kodex-import-projections-").toFile()
            try {
                val sqliteDb = File(tempDir, "projections.db")
                val t0 = Instant.parse("2026-12-01T08:00:00Z")
                val deadlineAt = Instant.parse("2026-12-01T09:00:00Z")
                val q1 = RequestUserInputArgs(listOf(RequestUserInputQuestion(id = "q1", header = "H1", question = "Delivered?")))
                val q2 = RequestUserInputArgs(listOf(RequestUserInputQuestion(id = "q2", header = "H2", question = "Pending?")))
                val resp1 = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
                val resp2 = RequestUserInputResponse(mapOf("q2" to RequestUserInputAnswer(listOf("pending-yes"))))
                val entry1 = AskUserEntry(AskId(1), q1, AskUserAnswer(resp1, t0), t0)
                val entry2 = AskUserEntry(AskId(2), q2, AskUserAnswer(resp2, t0), t0)

                createSqliteV5Database(sqliteDb) { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (1)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (10, 1, NULL, 0, 1)")
                        stmt.execute(
                            "INSERT INTO session_catalog_view (root_agent_id, name, cwd, created_at, updated_at) VALUES (10, 'Proj', '/work', '2026-12-01T08:00:00Z', '2026-12-01T08:00:00Z')",
                        )
                    }
                    insertSqliteCommit(conn, 10, "settings", 0, KodexAgentSettings(model = OpenAiModelId("gpt-5"), name = "Proj").encodePayloadJson(), t0.toString())
                    insertSqliteCommit(conn, 10, "ask_user", 1, AskUserSnapshot(listOf(entry1, entry2)).encodePayloadJson(), t0.toString())
                    insertSqliteCommit(conn, 10, "event_ask_user", 2, StableAskUserEvent(AskId(1), q1, resp1).encodePayloadJson(), t0.toString())
                    insertSqliteCommit(
                        conn,
                        10,
                        "unstable",
                        3,
                        UnstableSnapshot(
                            listOf(
                                PendingAwait(
                                    callId = "imp-await",
                                    arguments = AwaitEventArguments(listOf(AwaitEventInput.Timeout(60_000L)), name = "wait"),
                                    timeoutAt = deadlineAt,
                                    armedForAgentId = AgentId(10),
                                ),
                            ),
                        ).encodePayloadJson(),
                        t0.toString(),
                    )
                }

                withIsolatedImporterSchema(env) { database, _ ->
                    importSqliteV5ToPostgres(SqliteImportConfig(sqliteDb.absolutePath), database)
                    val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
                    try {
                        testKodexAgentDependencies().use { deps ->
                            scope.PostgresKodexSessionRepository(database, deps, InMemoryMqBroker()).use { repo ->
                                assertEquals(
                                    listOf(UndeliveredAskUserAnswer(AgentId(10), entry2)),
                                    repo.listUndeliveredAskUserAnswers(),
                                )
                                assertEquals(deadlineAt, repo.pendingAwaitDeadlines.value[AgentId(10)]?.timeoutAt)
                                assertEquals(3, repo.pendingAwaitDeadlines.value[AgentId(10)]?.snapshotIndex)
                                assertEquals("imp-await", repo.pendingAwaitDeadlines.value[AgentId(10)]?.callId)
                            }
                        }
                    } finally {
                        scope.coroutineContext[Job]?.cancelAndJoin()
                    }
                }
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    test("Streams multi-batch commit histories (> 2x 500-row chunk size) atomically with exact fidelity") {
        val env = loadImporterTestPgEnvOrNull() ?: return@test
        withTimeout(60.seconds) {
            val tempDir = Files.createTempDirectory("kodex-import-multichunk-").toFile()
            try {
                val sqliteDb = File(tempDir, "multichunk.db")
                val totalNonSteer = 1_205
                createSqliteV5Database(sqliteDb) { conn ->
                    conn.autoCommit = false
                    conn.createStatement().use { stmt ->
                        stmt.execute("INSERT INTO sessions (session_id) VALUES (1)")
                        stmt.execute("INSERT INTO agents (agent_id, session_id, parent_agent_id, completed, cache_nonce) VALUES (1, 1, NULL, 0, 1)")
                        stmt.execute("INSERT INTO session_catalog_view (root_agent_id, name, cwd, created_at, updated_at) VALUES (1, 'Streamed', '/repo/stream', '2026-12-01T00:00:00Z', '2026-12-01T00:01:00Z')")
                    }
                    conn.prepareStatement(
                        """INSERT INTO agent_commits (agent_id, type, "index", payload_json, created_at) VALUES (?, ?, ?, ?, ?)""",
                    ).use { ps ->
                        for (idx in 0 until totalNonSteer) {
                            ps.setInt(1, 1)
                            ps.setString(2, if (idx % 2 == 0) "user_message" else "assistant_message")
                            ps.setInt(3, idx)
                            ps.setString(4, """{"seq":$idx}""")
                            ps.setString(5, "2026-12-01T00:00:00Z")
                            ps.addBatch()
                            if (idx % 300 == 0) {
                                ps.setInt(1, 1)
                                ps.setString(2, "steer")
                                ps.setInt(3, idx)
                                ps.setString(4, "[]")
                                ps.setString(5, "2026-12-01T00:00:00Z")
                                ps.addBatch()
                            }
                        }
                        ps.executeBatch()
                    }
                    conn.commit()
                }
                withIsolatedImporterSchema(env) { database, _ ->
                    val report = importSqliteV5ToPostgres(SqliteImportConfig(sqliteDb.absolutePath), database)
                    assertEquals(totalNonSteer, report.commitsImported)
                    assertEquals(5, report.skippedSteerRows)
                    assertEquals(totalNonSteer / 2, report.assistantMessagesMerged)
                    val countInPg = database.transaction { AgentCommitsTable.selectAll().count() }
                    assertEquals(totalNonSteer.toLong(), countInPg)
                }
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }
}
