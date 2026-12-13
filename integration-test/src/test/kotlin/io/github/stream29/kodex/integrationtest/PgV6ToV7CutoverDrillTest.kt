package io.github.stream29.kodex.integrationtest

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Opt in with KODEX_CUTOVER_BACKEND_JAR pointing to this checkout's cloudBackendDevFatJar.
 * Requires bash, Docker (local engine, postgres:17-alpine and redis:7-alpine), and the v0.13.1 Git tag.
 * Run :integration-test:test --tests '*PgV6ToV7CutoverDrillTest*' --no-configuration-cache.
 */
val PgV6ToV7CutoverDrillTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = System.getenv("KODEX_CUTOVER_BACKEND_JAR") != null),
) {
    test("stopped-writer v6 cutover preserves strict history and isolates fork continuations") {
        val backendJar = System.getenv("KODEX_CUTOVER_BACKEND_JAR")
            ?: error("Build :app-cloud-backend:cloudBackendDevFatJar and set KODEX_CUTOVER_BACKEND_JAR to its path.")
        val jar = File(backendJar).absoluteFile
        require(jar.isFile) { "Backend developer JAR not found: $jar" }
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { it.resolve("scripts/maintenance/v6-to-v7.sql").isFile }
        CutoverDrill(root, jar).run()
    }
}

private const val Database = "cutover"
private const val Schema = "kodex"
private const val Admin = "drill_admin"
private const val Owner = "kodex_app"
private const val Reader = "kodex_sql_ro"
private const val LegacyPrefix = "kodex:turn"
private const val NewPrefix = "kodex:v7:turn"
private const val WorkerGroup = "kodex-turn-workers"
private const val ClearControl = """{"type":"clear_pending","commandId":"clear-legacy-await","targetEpoch":1}"""
private const val Cwd = """{"environmentId":"drill-env","path":"/workspace/drill"}"""
private const val Responses = """{"type":"responses","providerId":"drill-responses","model":"gpt-5.2"}"""
private const val Acp = """{"type":"acp","clientConfigId":"drill-acp"}"""
private const val AskQuestions = """{"questions":[{"id":"mode","header":"Mode","question":"Use the saved plan?"}]}"""
private const val AskResponse = """{"answers":{"mode":{"answers":["yes"]}}}"""
private const val Stamp = "2026-11-17T00:00:00Z"
private const val LegacyAwait = """{"type":"await_event","call_id":"drill-await","arguments":{"name":"Wait for deadline","events":[{"type":"timeout","duration_ms":1000}]},"timeout_at":"2026-11-17T00:00:01Z","armed_for_agent_id":1}"""
private const val LegacyCwdTarget = """{"environment_id":"drill-env","path":"/workspace/drill"}"""
private const val LegacyCwdResult = """{"type":"success","previous":{"environment_id":"drill-env","path":"/workspace"},"updated":$LegacyCwdTarget}"""
private const val LegacyPendingCwd = """{"type":"set_cwd","call_id":"cwd-pending","item_id":"fc_cwd_pending","raw_cwd":"drill-env:../notes"}"""
private val StrictJson = Json(OpenAiJsonCodec) { ignoreUnknownKeys = false; isLenient = false }

private class CutoverDrill(private val root: File, private val jar: File) {
    private val id = "kodex-t21a-${UUID.randomUUID()}"
    private val pg = "$id-pg"
    private val redis = "$id-redis"
    private val adminPassword = UUID.randomUUID().toString()
    private val ownerPassword = UUID.randomUUID().toString()
    private val readerPassword = UUID.randomUUID().toString()
    private val redisPassword = UUID.randomUUID().toString()
    private val java = File(System.getProperty("java.home"), "bin/java").absolutePath
    private val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    private val migration = root.resolve("scripts/maintenance/v6-to-v7.sql").readText()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
        .version(HttpClient.Version.HTTP_1_1).build()

    fun run() {
        val scratch = Files.createTempDirectory("kodex-t21a-").toFile()
        val log = scratch.resolve("supervisor.log")
        var failure: Throwable? = null
        val supervisor = startSupervisor(scratch, log)
        try {
            await("isolated services", supervisor, log) { scratch.resolve("services-ready").exists() }
            verifyAndMigrate()
            supervisor.outputStream.write("serve\n".toByteArray())
            supervisor.outputStream.flush()
            await("cloud-backend /readyz", supervisor, log) {
                try {
                    request("/readyz").statusCode() == 200
                } catch (_: IOException) {
                    false
                }
            }
            verifyBackend(scratch)
        } catch (problem: Throwable) {
            failure = problem
            if (log.exists()) problem.addSuppressed(IllegalStateException("Supervisor:\n${log.readText()}"))
            val backendLog = scratch.resolve("backend.log")
            if (backendLog.exists()) problem.addSuppressed(IllegalStateException("Backend:\n${backendLog.readText().takeLast(12_000)}"))
            throw problem
        } finally {
            try {
                supervisor.outputStream.close()
                if (!supervisor.waitFor(45, TimeUnit.SECONDS)) {
                    supervisor.destroy()
                    check(supervisor.waitFor(45, TimeUnit.SECONDS)) { "EXIT cleanup timed out: $id" }
                }
                assertEquals(0, supervisor.exitValue(), log.readText())
                assertTrue(log.readText().contains("cleanup complete"), log.readText())
                println("T21a cleanup: backend stopped; $pg and $redis removed")
            } catch (cleanup: Throwable) {
                failure?.addSuppressed(cleanup) ?: throw cleanup
            } finally {
                scratch.deleteRecursively()
            }
        }
    }

    private fun verifyAndMigrate() {
        val pgVersion = sql("SHOW server_version_num", Admin).ok().toInt()
        val redisVersion = redis("INFO", "server").lineSequence().first { it.startsWith("redis_version:") }.substringAfter(':')
        assertEquals(17, pgVersion / 10_000)
        assertTrue(redisVersion.startsWith("7."), redisVersion)
        val seedRoles = V6Seed.replace("OWNER_PASSWORD", ownerPassword).replace("READER_PASSWORD", readerPassword)
        sql(seedRoles + "\n" + legacySchema() + "\n" + fixtureRows(), Admin).ok()
        assertEquals("6", sql("SELECT version FROM kodex.schema_version").ok())
        assertEquals("1", sql("SELECT count(*) FROM kodex.agent_control_settlements").ok())

        val agentKey = "$LegacyPrefix:{1}"
        val stream = "$LegacyPrefix:wakeups"
        redis("HSET", "$agentKey:turn", "turn_id", "drill-lease", "cancelling", "0")
        assertEquals("1", redis("RPUSH", "$agentKey:controls", ClearControl))
        assertEquals("OK", redis("XGROUP", "CREATE", stream, WorkerGroup, "0", "MKSTREAM"))
        val wakeup = redis("XADD", stream, "*", "agent_id", "1")
        assertTrue(redis("XREADGROUP", "GROUP", WorkerGroup, "drill-v6-worker", "STREAMS", stream, ">").contains(wakeup))

        // Admission is closed: the fixture is the only v6 writer. Probe both SQL drain fences.
        migrate().rejected("Drain v6 owner fences before migrating")
        sql("UPDATE kodex.agents SET owner_lease_id = NULL WHERE agent_id = 1 AND owner_lease_id = 'drill-lease'").ok()
        assertEquals("1", redis("EVAL", ReleaseFixtureLease, "1", "$agentKey:turn", "drill-lease"))
        migrate().rejected("Drain v6 armed awaits before migrating")
        assertEquals("6", sql("SELECT version FROM kodex.schema_version").ok())

        // Simulate the v6 ClearPending settlement, not a queue purge. Acknowledge only after the P
        // snapshot, its deadline projection and the command receipt have been committed together.
        sql(DrainFixture).ok()
        assertEquals("clear-legacy-await", sql("""
            SELECT command_id FROM kodex.agent_control_settlements WHERE command_id = 'clear-legacy-await'
        """).ok())
        assertEquals("1", redis("EVAL", legacyAckScript(), "1", "$agentKey:controls", ClearControl, "$agentKey:controls_events"))
        assertEquals("1", redis("XACK", stream, WorkerGroup, wakeup))
        for ((suffix, operation) in listOf("turn" to "EXISTS", "controls" to "LLEN", "stopped_inputs" to "LLEN")) {
            for (key in redis("--scan", "--pattern", "$LegacyPrefix:{*}:$suffix").lineSequence().filter(String::isNotEmpty)) {
                assertEquals("0", redis(operation, key), "Undrained v6 key: $key")
            }
        }
        val wakeupGroup = redis("XINFO", "GROUPS", stream)
        assertEquals("0", wakeupGroup.lineSequence().dropWhile { it != "pending" }.drop(1).first())
        assertEquals("0", wakeupGroup.lineSequence().dropWhile { it != "lag" }.drop(1).first())
        assertEquals("", sql("SELECT agent_id FROM kodex.agents WHERE owner_lease_id IS NOT NULL").ok())
        assertEquals("", sql("SELECT agent_id, snapshot_commit_index, call_id, deadline FROM kodex.agent_await_deadlines").ok())

        // Retain the quiescent data and acknowledged Redis history until verification completes.
        val pgBackup = command(listOf(
            "docker", "exec", "-e", "PGPASSWORD=$adminPassword", pg, "pg_dump",
            "-h", "127.0.0.1", "-U", Admin, "-d", Database, "-Fc", "-f", "/tmp/v6.dump",
        ))
        pgBackup.ok()
        command(listOf("docker", "exec", pg, "pg_restore", "-l", "/tmp/v6.dump")).ok().also {
            assertTrue(it.contains("agent_await_deadlines") && it.contains("agent_control_settlements"), it)
        }
        assertEquals("OK", redis("SAVE"))
        val expectedHistory = sql(HistoryBeforeMigration).ok().lines()
        migrate().ok()
        assertEquals("7", sql("SELECT version FROM kodex.schema_version").ok())
        assertEquals("t", sql("""
            SELECT to_regclass('kodex.agent_control_settlements') IS NULL
               AND to_regclass('kodex.agent_await_deadlines') IS NULL
               AND NOT EXISTS (SELECT 1 FROM information_schema.columns
                   WHERE table_schema = 'kodex' AND table_name = 'agents'
                     AND column_name IN ('owner_lease_id', 'owner_revision'))
        """).ok())
        assertEquals(expectedHistory, sql(HistoryAfterMigration).ok().lines(), "Legacy contents or ordinals changed")
        val migrated = rows()
        verifySetCwdMigration(migrated)
        val v7Rows = migrated.size
        migrate().rejected("Expected PostgreSQL schema_version = 6, found 7")
        assertEquals("7", sql("SELECT version FROM kodex.schema_version").ok())
        assertEquals(v7Rows, rows().size)
        verifySqlRole(v7Rows)
        println("T21a: PG $pgVersion / Redis $redisVersion, v6 fences and drain verified, v7 has $v7Rows commits; rerun rejected")
    }

    private fun verifyBackend(scratch: File) {
        val tokenOutput = command(
            backendCommand("token", "create", "--role", "frontend", "--label", "T21a cutover drill") +
                listOf("--pg-port", scratch.resolve("pg-port").readText().trim()),
            directory = scratch,
            env = mapOf("HOME" to scratch.absolutePath, "KODEX_PG_PASSWORD" to ownerPassword),
        ).ok()
        val tokenJson = requireNotNull(Regex("""(?ms)^\{.*?^\}""").find(tokenOutput)?.value) {
            "The token CLI did not print its JSON response"
        }
        val token = runCatching {
            StrictJson.parseToJsonElement(tokenJson).jsonObject.getValue("token").jsonPrimitive.content
        }.getOrElse { error("The token CLI printed an invalid JSON response") }
        val original = rows()
        val byAgent = original.groupBy { it.agent }
        assertEquals(setOf(1, 2, 3), byAgent.keys)
        val roots = business("/api/session-catalog/groups/query", token, """{"environmentId":"drill-env","cwd":"/workspace/drill"}""")
            .jsonObject.getValue("entries").jsonArray
        assertEquals(setOf(1, 3), roots.map { it.jsonObject.getValue("rootAgentId").jsonPrimitive.int }.toSet())
        assertEquals("1|2|1", sql("SELECT root_agent_id, agent_id, parent_agent_id FROM kodex.agents WHERE parent_agent_id IS NOT NULL").ok())
        val providers = sql("SELECT provider_config::text FROM kodex.session_catalog_view ORDER BY root_agent_id", Reader)
            .ok().lines().map { StrictJson.decodeFromString(AgentProviderConfig.serializer(), it) }
        assertEquals(listOf(AgentProviderConfig.Responses("drill-responses", OpenAiModelId("gpt-5.2")),
            AgentProviderConfig.Acp("drill-acp")), providers)
        for ((agent, timeline) in byAgent) {
            val nonce = if (agent == 2) 2 else 1
            val body = """{"cacheNonce":"$nonce","fromInclusive":0,"toInclusive":${timeline.last().index},"limit":100}"""
            val history = business("/api/agents/$agent/history/first", token, body).jsonArray
            assertEquals(timeline.map { it.index to it.ordinal }, history.map {
                val row = it.jsonObject
                row.getValue("index").jsonPrimitive.int to (row["ordinal"]?.jsonPrimitive?.int ?: 0)
            }, "Backend history for Agent $agent")
        }
        val asks = original.mapNotNull { it.commit as? AskUserSnapshot }.single().entries
        assertEquals(listOf(10 to false, 11 to true), asks.map { it.askId.value to it.isPending })
        assertTrue(asks.all { it.cancelled == null }, "Legacy entries must not gain a cancellation")
        val cwd = AgentCwd("drill-env", "/workspace/drill")
        val responses = StableContinuation(
            ContinuationCursor.Responses("drill-responses", OpenAiModelId("gpt-5.2"), cwd, "turn-v6", "resp_v6"), 1,
        )
        val acp = StableContinuation(ContinuationCursor.Acp("drill-acp", cwd, "external-v6"), 1)
        assertEquals(responses, byAgent.getValue(1).last().commit)
        assertEquals(acp, byAgent.getValue(3).last().commit)
        assertTrue(byAgent.getValue(2).none { it.commit is StableContinuation }, "Reverted child reused a v6 cursor")
        assertEquals(listOf(1 to 6, 3 to 5), original.filter { it.commit is StableContinuation }.map { it.agent to it.index })

        val forkNonce = "${System.currentTimeMillis()}.${UUID.randomUUID()}"
        val forkBoundary = byAgent.getValue(3).last().index + 1
        val forkId = business(
            "/api/agents/3/history/fork", token,
            """{"untilExclusive":$forkBoundary,"expectedCacheNonce":"1"}""", forkNonce,
        ).jsonPrimitive.int
        assertTrue(forkId !in byAgent)
        val after = rows()
        assertEquals(original, after.filter { it.agent != forkId }, "Fork modified source history")
        val fork = after.filter { it.agent == forkId }
        assertEquals(StableContinuationInvalid("fork"), fork.mapNotNull { it.commit as? StableContinuationInvalid }.single())
        assertTrue(fork.none { it.commit is StableContinuation || it.payload.contains("external-v6") })
        assertTrue(fork.any { it.type == AgentCommitType.AcpToolCall }, "Fork did not copy ACP history")
        verifySqlRole(after.size)
        assertEquals("1", redis("XLEN", "$LegacyPrefix:wakeups"), "v7 changed the retained v6 wakeup stream")
        assertEquals("", redis("--scan", "--pattern", "$NewPrefix:{*}:controls"))
        println("T21a: /readyz=200; ${roots.size} legacy sessions and ${original.size} rows strictly decoded; ACP 3 → $forkId writes Continuation.Invalid; SQL role denied all three internals")
    }

    private fun verifySetCwdMigration(rows: List<CommitRow>) {
        val history = rows.single { it.type == AgentCommitType.FallbackJsonTool }
        assertEquals(Triple(1, 4, 0), Triple(history.agent, history.index, history.ordinal))
        assertEquals(
            StableFallbackJsonTool(
                callId = "cwd-completed",
                itemId = ResponseItemId("fc_cwd_completed"),
                name = "set_cwd",
                arguments = StrictJson.parseToJsonElement("""{"target":$LegacyCwdTarget,"legacy":true}"""),
                result = StrictJson.parseToJsonElement(LegacyCwdResult),
                success = true,
            ),
            history.commit,
        )
        val snapshotRow = rows.single { it.agent == 1 && it.index == 4 && it.type == AgentCommitType.UnstableSnapshot }
        assertEquals(1, snapshotRow.ordinal)
        val snapshot = assertIs<UnstableSnapshot>(snapshotRow.commit)
        val (await, rejected) = snapshot.events.also { assertEquals(2, it.size) }
        assertEquals("drill-await", assertIs<PendingAwait>(await).callId)
        assertEquals(StrictJson.parseToJsonElement(LegacyAwait), StrictJson.parseToJsonElement(snapshotRow.payload).jsonArray.first())
        val invalid = assertIs<PendingInvalidToolCall>(rejected)
        assertEquals("cwd-pending", invalid.callId)
        assertEquals(ResponseItemId("fc_cwd_pending"), invalid.itemId)
        val invocation = assertIs<PendingInvalidToolInvocation.Function>(invalid.invocation)
        assertEquals("set_cwd", invocation.name)
        assertEquals(
            StrictJson.parseToJsonElement("""{"cwd":"drill-env:../notes"}"""),
            StrictJson.parseToJsonElement(invocation.arguments),
        )
        assertEquals("The built-in set_cwd tool has been retired.", invalid.message)
    }

    private fun verifySqlRole(commitCount: Int) {
        assertEquals("on", sql("SHOW transaction_read_only", Reader).ok())
        assertEquals(commitCount.toString(), sql("SELECT count(*) FROM kodex.agent_timeline_preview_view", Reader).ok())
        for (table in listOf("event_promises", "await_select_groups", "pending_event_waiters")) {
            assertEquals("t", sql("SELECT to_regclass('kodex.$table') IS NULL").ok(), "$table survived the v7 cutover")
        }
        assertEquals("timestamp with time zone|NO", sql("""
            SELECT data_type, is_nullable FROM information_schema.columns
            WHERE table_schema = 'kodex' AND table_name = 'pg_wakeup_outbox' AND column_name = 'deliver_after'
        """).ok())
        for (table in listOf("pg_wakeup_outbox", "sessions", "schedules")) {
            val result = sql("SELECT * FROM kodex.$table LIMIT 1", Reader)
            result.rejected("42501")
            assertTrue(result.output.contains("permission denied for table $table"), result.output)
        }
    }

    private fun rows(): List<CommitRow> = sql("""
        SELECT agent_id, commit_index, ordinal, type, payload_json::jsonb::text
        FROM kodex.agent_commits ORDER BY agent_id, commit_index, ordinal
    """).ok().lines().map { line ->
        val (agent, index, ordinal, wireType, payload) = line.split('|', limit = 5)
        val type = AgentCommitType.fromWireName(wireType)
        val decoded = try {
            if (type in AgentCommitType.ContinuationTypes) {
                StrictJson.decodeFromString(ContinuationCommit.serializer(), payload).also { assertEquals(type, it.commitType) }
            } else {
                type.decodePayloadJson(payload, StrictJson)
            }
        } catch (problem: Exception) {
            throw IllegalStateException("Strict decode failed: Agent $agent, index $index/$ordinal, $wireType", problem)
        }
        CommitRow(agent.toInt(), index.toInt(), ordinal.toInt(), type, payload, decoded)
    }

    private fun migrate() = sql(migration)

    private fun sql(input: String, role: String = Owner): CommandResult {
        val password = when (role) {
            Admin -> adminPassword
            Reader -> readerPassword
            Owner -> ownerPassword
            else -> error("Not a drill role: $role")
        }
        return command(
            listOf("docker", "exec", "-i", "-e", "PGPASSWORD=$password", pg, "psql", "-XqAt",
                "-h", "127.0.0.1", "-U", role, "-d", Database,
                "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=verbose", "-v", "target_schema=$Schema", "-v", "read_only_role=$Reader"),
            input.trimIndent(),
        )
    }

    private fun redis(vararg args: String): String =
        command(listOf("docker", "exec", "-e", "REDISCLI_AUTH=$redisPassword", redis, "redis-cli", "--raw", "-e", *args)).ok()

    private fun business(path: String, token: String, body: String?, nonce: String? = null) =
        request(path, token, body, nonce).let {
            assertEquals(200, it.statusCode(), "$path: ${it.body()}")
            StrictJson.parseToJsonElement(it.body())
        }

    private fun request(path: String, token: String? = null, body: String? = null, nonce: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(5))
        if (token != null) {
            request.header("Authorization", "Bearer $token").header("X-Kodex-Protocol", root.resolve("version.txt").readText().trim())
                .header("Accept", "application/json")
            if (nonce != null) request.header("X-Kodex-Command-Nonce", nonce)
            request.POST(if (body == null) HttpRequest.BodyPublishers.noBody() else {
                request.header("Content-Type", "application/json")
                HttpRequest.BodyPublishers.ofString(body)
            })
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun backendCommand(vararg args: String) = listOf(
        java, "-Xmx384m", "-XX:ActiveProcessorCount=4", "-jar", jar.absolutePath, *args,
        "--pg-host", "127.0.0.1", "--pg-database", Database, "--pg-schema", Schema, "--pg-user", Owner,
    )

    private fun startSupervisor(scratch: File, log: File): Process =
        ProcessBuilder(listOf("bash", "-c", Supervisor, "t21a-supervisor") + backendCommand(
            "serve", "--host", "127.0.0.1", "--port", "$port", "--insecure-http",
            "--pg-ro-user", Reader,
            "--turn-key-prefix", NewPrefix, "--command-admission-namespace", id,
        )).directory(scratch).redirectErrorStream(true).redirectOutput(log).apply {
            environment().putAll(mapOf("DRILL_PG" to pg, "DRILL_REDIS" to redis,
                "DRILL_ADMIN_PASSWORD" to adminPassword, "DRILL_PG_PASSWORD" to ownerPassword,
                "DRILL_RO_PASSWORD" to readerPassword, "DRILL_REDIS_PASSWORD" to redisPassword))
        }.start()

    private fun legacySource(path: String): String =
        command(listOf("git", "show", "v0.13.1:$path"), directory = root).ok()

    private fun legacySchema(): String {
        // Read only the pinned release's DDL literals; never initialize v6 with current models.
        val schemaSource = legacySource("agent-storage/postgres/src/main/kotlin/io/github/stream29/kodex/agentstorage/postgres/PostgresSchema.kt")
        val commitSource = legacySource("agent-storage/clean-models/src/specMain/kotlin/io/github/stream29/kodex/agentstorage/cleanmodels/stable/AgentCommit.kt")
        val types = Regex("""\b\w+\("(\w+)", AgentCommitFamily\.\w+\)""").findAll(commitSource)
            .joinToString(", ") { "'${it.groupValues[1]}'" }
        check(types.contains("'ask_user_snapshot'") && !types.contains("'continuation'"))
        val literal = Regex("""(?ms)^    (?:""" + "\"\"\"\\n(.*?)^    \"\"\"\\.trimIndent\\(\\)|\"([^\"\\n]+)\"),")
        val ddl = literal.findAll(schemaSource.substringAfter("private val CoreDdl = listOf(\n").substringBefore("\n)"))
            .map { it.groupValues[1].ifBlank { it.groupValues[2] } }.toList()
        check(ddl.any { it.contains("CREATE TABLE agent_await_deadlines") } && ddl.any { it.contains("CREATE TABLE sessions") })
        return ddl.joinToString(";\n", postfix = ";\n") {
            it.replace("\$PostgresSchemaVersion", "6").replace("\$CommitTypes", types)
        }
    }

    private fun legacyAckScript(): String =
        legacySource("agent-turn/redis/src/main/kotlin/io/github/stream29/kodex/agentturn/redis/RedisTurnLuaScripts.kt")
            .substringAfter("internal val LUA_ACK_CONTROL_HEAD = RedisLuaScript(")
            .substringAfter("\"\"\"").substringBefore("\"\"\"").trimIndent().also { check(it.contains("LPOP")) }
}

private data class CommitRow(
    val agent: Int, val index: Int, val ordinal: Int, val type: AgentCommitType, val payload: String, val commit: AgentCommit,
)

private data class CommandResult(val label: String, val status: Int, val output: String) {
    fun ok(): String {
        assertEquals(0, status, "$label:\n$output")
        return output
    }

    fun rejected(message: String) {
        assertNotEquals(0, status, "$label unexpectedly succeeded")
        assertTrue(output.contains(message), "$label did not reject with '$message':\n$output")
    }
}

private fun command(
    args: List<String>, input: String = "", directory: File? = null, env: Map<String, String>? = null,
): CommandResult {
    val output = Files.createTempFile("kodex-t21a-command-", ".log").toFile()
    val label = if (args.first() == "docker") args.take(2).joinToString(" ") else File(args.first()).name
    try {
        val process = ProcessBuilder(args).directory(directory).redirectErrorStream(true).redirectOutput(output).apply {
            if (env != null) { environment().clear(); environment().putAll(env) }
        }.start()
        try {
            process.outputStream.bufferedWriter().use { it.write(input); it.newLine() }
            check(process.waitFor(30, TimeUnit.SECONDS)) { "$label timed out:\n${output.readText()}" }
            return CommandResult(label, process.exitValue(), output.readText().trim())
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                check(process.waitFor(5, TimeUnit.SECONDS)) { "Unable to stop $label" }
            }
        }
    } finally {
        output.delete()
    }
}

private fun await(stage: String, supervisor: Process, log: File, probe: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
    do {
        check(supervisor.isAlive) { "$stage: supervisor exited:\n${log.readText()}" }
        if (probe()) return
        Thread.sleep(200)
    } while (System.nanoTime() < deadline)
    error("Timed out waiting for $stage")
}

// The shell owns exactly two UUID-named containers and one Java child. EOF unblocks it even
// when the test worker dies; EXIT waits for the server before removing its storage.
private val Supervisor = """
    set -euo pipefail
    backend=
    cleanup() {
        status=${'$'}?
        trap - EXIT
        trap '' HUP INT TERM
        if [ -n "${'$'}backend" ]; then
            kill -TERM "${'$'}backend" 2>/dev/null || true
            for attempt in {1..60}; do
                kill -0 "${'$'}backend" 2>/dev/null || break
                sleep 0.25
            done
            kill -KILL "${'$'}backend" 2>/dev/null || true
            wait "${'$'}backend" || true
        fi
        for container in "${'$'}DRILL_REDIS" "${'$'}DRILL_PG"; do
            if docker container inspect "${'$'}container" >/dev/null 2>&1; then
                docker rm -fv "${'$'}container" || status=1
            fi
        done
        remaining=${'$'}(docker ps -a --format '{{.Names}}') || status=1
        if printf '%s\n' "${'$'}remaining" | grep -Fx -e "${'$'}DRILL_PG" -e "${'$'}DRILL_REDIS"; then
            status=1
        fi
        if [ "${'$'}status" -eq 0 ]; then echo 'cleanup complete'; fi
        exit "${'$'}status"
    }
    trap cleanup EXIT
    trap 'exit 129' HUP
    trap 'exit 130' INT
    trap 'exit 143' TERM

    docker run -d --pull=never --name "${'$'}DRILL_PG" -p 127.0.0.1::5432 \
        -e POSTGRES_DB=$Database -e POSTGRES_USER=$Admin -e POSTGRES_PASSWORD="${'$'}DRILL_ADMIN_PASSWORD" postgres:17-alpine
    docker run -d --pull=never --name "${'$'}DRILL_REDIS" -p 127.0.0.1::6379 redis:7-alpine \
        redis-server --appendonly yes --maxmemory-policy noeviction --requirepass "${'$'}DRILL_REDIS_PASSWORD"
    pg_address=${'$'}(docker port "${'$'}DRILL_PG" 5432/tcp)
    redis_address=${'$'}(docker port "${'$'}DRILL_REDIS" 6379/tcp)
    printf '%s\n' "${'$'}{pg_address##*:}" >pg-port

    for attempt in {1..60}; do
        if docker exec -e PGPASSWORD="${'$'}DRILL_ADMIN_PASSWORD" "${'$'}DRILL_PG" \
              psql -XqAt -h 127.0.0.1 -U $Admin -d $Database -c 'SELECT 1' >/dev/null 2>&1 &&
           docker exec -e REDISCLI_AUTH="${'$'}DRILL_REDIS_PASSWORD" "${'$'}DRILL_REDIS" \
              redis-cli -e PING >/dev/null 2>&1; then
            touch services-ready
            break
        fi
        sleep 0.25
    done
    test -f services-ready
    if read -r action && [ "${'$'}action" = serve ]; then
        env -i HOME="${'$'}PWD" KODEX_PG_PASSWORD="${'$'}DRILL_PG_PASSWORD" \
            KODEX_PG_RO_PASSWORD="${'$'}DRILL_RO_PASSWORD" KODEX_REDIS_PASSWORD="${'$'}DRILL_REDIS_PASSWORD" \
            "${'$'}@" --pg-port "${'$'}{pg_address##*:}" --redis-uri "redis://${'$'}redis_address/0" </dev/null >backend.log 2>&1 &
        backend=${'$'}!
        read -r _ || true
    fi
""".trimIndent()

private val ReleaseFixtureLease = """
    if redis.call('HGET', KEYS[1], 'turn_id') == ARGV[1] then
        return redis.call('DEL', KEYS[1])
    end
    return 0
""".trimIndent()

private const val V6Seed = """
    BEGIN;
    CREATE ROLE kodex_app LOGIN PASSWORD 'OWNER_PASSWORD';
    CREATE ROLE kodex_sql_ro LOGIN PASSWORD 'READER_PASSWORD';
    ALTER ROLE kodex_sql_ro SET default_transaction_read_only = on;
    CREATE SCHEMA kodex AUTHORIZATION kodex_app;
    SET LOCAL ROLE kodex_app;
    SET LOCAL search_path = kodex, pg_temp;
"""

private fun fixtureRows(): String {
    fun settings(name: String, runner: String) =
        """{"cwd":$Cwd,"name":"$name","threadId":"thread-$name","runner":$runner}"""
    // Inside the legacy runner the provider type is concrete; the agents projection is polymorphic.
    val responsesConfig = Responses.replace(""""type":"responses",""", "")
    val acpConfig = Acp.replace(""""type":"acp",""", "")
    val responsesRunner = """{"type":"responses","providerConfig":$responsesConfig,"turnState":"turn-v6","previousResponseId":"resp_v6"}"""
    fun acpRunner(cursor: String) = """{"type":"acp","providerConfig":$acpConfig,"externalSessionId":"$cursor"}"""
    val asks = """[{"ask_id":10,"questions":$AskQuestions,"created_at":"$Stamp","answer":{"response":$AskResponse,"answered_at":"$Stamp"}},{"ask_id":11,"questions":$AskQuestions,"created_at":"$Stamp"}]"""
    return """
        ALTER TABLE agents ALTER COLUMN agent_id RESTART WITH 4;
        INSERT INTO agents (agent_id, root_agent_id, parent_agent_id, cache_nonce, owner_revision,
            owner_lease_id, cwd_environment, cwd_path, provider_config) VALUES
            (1, 1, NULL, 1, 1, 'drill-lease', 'drill-env', '/workspace/drill', '$Responses'),
            (2, 1, 1, 2, 0, NULL, 'drill-env', '/workspace/drill', '$Acp'),
            (3, 3, NULL, 1, 0, NULL, 'drill-env', '/workspace/drill', '$Acp');
        INSERT INTO sessions (root_agent_id, cwd_environment, cwd_path, name, created_at, updated_at) VALUES
            (1, 'drill-env', '/workspace/drill', 'Responses root', '$Stamp', '$Stamp'),
            (3, 'drill-env', '/workspace/drill', 'ACP root', '$Stamp', '$Stamp');
        INSERT INTO acp_client_configs (config_id, name, environment_id, command, updated_at)
            VALUES ('drill-acp', 'Drill ACP profile', 'drill-env', 'unused-acp', '$Stamp');
        INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json) VALUES
            (1, 0, 'settings_snapshot', '$Stamp', '${settings("Responses root", responsesRunner)}'),
            (1, 1, 'user_message', '$Stamp', '{"type":"user_message","content":[{"type":"input_text","text":"Draft a plan"}]}'),
            (1, 2, 'settings_snapshot', '$Stamp', '${settings("Responses root", responsesRunner)}'),
            (1, 2, 'assistant_message_final', '$Stamp', '{"type":"assistant_message","phase":"final_answer","content":[{"type":"output_text","text":"Plan ready"}]}'),
            (1, 3, 'ask_user_snapshot', '$Stamp', '$asks'),
            (1, 3, 'event_ask_user', '$Stamp', '{"type":"event_ask_user","ask_id":10,"arguments":$AskQuestions,"response":$AskResponse}'),
            (1, 4, 'tool_set_cwd', '$Stamp', '{"type":"set_cwd_tool_event","call_id":"cwd-completed","item_id":"fc_cwd_completed","target":$LegacyCwdTarget,"result":$LegacyCwdResult,"legacy":true}'),
            (1, 4, 'unstable_snapshot', '$Stamp', '[$LegacyAwait,$LegacyPendingCwd]'),
            (2, 0, 'settings_snapshot', '$Stamp', '${settings("ACP child", acpRunner("reverted-external"))}'),
            (2, 1, 'user_message', '$Stamp', '{"type":"user_message","content":[{"type":"input_text","text":"Check the plan"}]}'),
            (3, 0, 'settings_snapshot', '$Stamp', '${settings("ACP root", responsesRunner)}'),
            (3, 1, 'assistant_message_final', '$Stamp', '{"type":"assistant_message","phase":"final_answer","content":[{"type":"output_text","text":"Responses history"}]}'),
            (3, 2, 'settings_snapshot', '$Stamp', '${settings("ACP root", acpRunner("old-external"))}'),
            (3, 3, 'acp_tool_call', '$Stamp', '{"type":"acp_tool_call","tool_call_id":"legacy-tool","title":"Inspect plan","status":"completed"}'),
            (3, 4, 'settings_snapshot', '$Stamp', '${settings("ACP root", acpRunner("external-v6"))}');
        INSERT INTO agent_await_deadlines VALUES (1, 4, 'drill-await', '2026-11-17T00:00:01Z');
        INSERT INTO agent_control_settlements VALUES (3, 'previous-control', 'legacy-fingerprint', '{"type":"applied"}', '$Stamp');
        GRANT USAGE ON SCHEMA kodex TO kodex_sql_ro;
        GRANT SELECT ON agents, agent_commits, session_catalog_view, acp_client_configs TO kodex_sql_ro;
        COMMIT;
    """.trimIndent()
}

private val DrainFixture = """
    BEGIN;
    INSERT INTO kodex.agent_commits (agent_id, commit_index, type, created_at, payload_json)
        VALUES (1, 5, 'unstable_snapshot', '$Stamp', '[]');
    DELETE FROM kodex.agent_await_deadlines WHERE agent_id = 1 AND snapshot_commit_index = 4 AND call_id = 'drill-await';
    INSERT INTO kodex.agent_control_settlements VALUES
        (1, 'clear-legacy-await', md5('$ClearControl'), '{"type":"applied"}', '$Stamp');
    COMMIT;
""".trimIndent()

private val HistoryBeforeMigration = """
    SELECT agent_id, commit_index, row_number() OVER (PARTITION BY agent_id, commit_index ORDER BY type) - 1, type,
           created_at, CASE WHEN type = 'settings_snapshot' THEN payload_json::jsonb
             #- '{runner,turnState}' #- '{runner,previousResponseId}' #- '{runner,externalSessionId}'
           ELSE payload_json::jsonb END
    FROM kodex.agent_commits WHERE (agent_id, commit_index) <> (1, 4)
    ORDER BY agent_id, commit_index, type
""".trimIndent()

private val HistoryAfterMigration = """
    SELECT agent_id, commit_index, ordinal, type, created_at, payload_json::jsonb
    FROM kodex.agent_commits WHERE type <> 'continuation' AND (agent_id, commit_index) <> (1, 4)
    ORDER BY agent_id, commit_index, ordinal
""".trimIndent()
