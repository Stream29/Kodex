package io.github.stream29.kodex.integrationtest

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalDefaultMaxOutputTokens
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Isolated PostgreSQL 17 drill for scripts/maintenance/v7-to-v8.sql.
 * Requires Docker with postgres:17-alpine available locally.
 */
val PgV7ToV8SpawnTerminalDrillTest by testSuite {
    test("v7 to v8 spawn_terminal migration rewrites legacy command history losslessly and guards \\u0000 snapshots") {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { it.resolve("scripts/maintenance/v7-to-v8.sql").isFile }
        SpawnTerminalV7ToV8Drill(root).run()
    }
}

private const val V7DrillDatabase = "v7_to_v8_drill"
private const val V7DrillSchema = "kodex"
private const val V7DrillAdmin = "drill_admin"
private const val V7DrillOwner = "kodex_app"
private const val V7DrillReader = "kodex_sql_ro"
private const val V7DrillStamp = "2026-12-12T00:00:00Z"
private val V7DrillStrictJson = Json(OpenAiJsonCodec) { ignoreUnknownKeys = false; isLenient = false }
private val V7DrillTerminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")

private class SpawnTerminalV7ToV8Drill(root: File) {
    private val id = "kodex-v7v8-${UUID.randomUUID()}"
    private val pg = "$id-pg"
    private val adminPassword = UUID.randomUUID().toString()
    private val ownerPassword = UUID.randomUUID().toString()
    private val migrationSql = root.resolve("scripts/maintenance/v7-to-v8.sql").readText()

    fun run() {
        val scratch = Files.createTempDirectory("kodex-v7v8-").toFile()
        val log = scratch.resolve("supervisor.log")
        var failure: Throwable? = null
        val supervisor = ProcessBuilder(listOf("bash", "-c", V7DrillSupervisor, "v7v8-supervisor"))
            .directory(scratch)
            .redirectErrorStream(true)
            .redirectOutput(log)
            .apply {
                environment().putAll(
                    mapOf(
                        "DRILL_PG" to pg,
                        "DRILL_ADMIN_PASSWORD" to adminPassword,
                    ),
                )
            }
            .start()
        try {
            awaitReady(supervisor, log) { scratch.resolve("services-ready").exists() }
            seedAndVerify()
        } catch (problem: Throwable) {
            failure = problem
            if (log.exists()) problem.addSuppressed(IllegalStateException("Supervisor:\n${log.readText()}"))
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
            } catch (cleanup: Throwable) {
                failure?.addSuppressed(cleanup) ?: throw cleanup
            } finally {
                scratch.deleteRecursively()
            }
        }
    }

    private fun seedAndVerify() {
        val pgVersion = sql("SHOW server_version_num", V7DrillAdmin).ok().toInt()
        assertEquals(17, pgVersion / 10_000)

        sql(V7DrillSeedSql.replace("OWNER_PASSWORD", ownerPassword), V7DrillAdmin).ok()
        assertEquals("7", sql("SELECT version FROM kodex.schema_version").ok())
        assertEquals("6", sql("SELECT count(*) FROM kodex.agent_commits WHERE type = 'tool_command_execution'").ok())

        sql(migrationSql).ok()
        assertEquals("8", sql("SELECT version FROM kodex.schema_version").ok())
        assertEquals("0", sql("SELECT count(*) FROM kodex.agent_commits WHERE type = 'tool_command_execution'").ok())

        val rerun = sql(migrationSql)
        assertNotEquals(0, rerun.status, "Second run of v7-to-v8.sql unexpectedly succeeded")
        assertTrue(rerun.output.contains("Expected PostgreSQL schema_version = 7, found 8"), rerun.output)

        val decodedRows = fetchAndStrictlyDecodeRows()
        assertEquals(8, decodedRows.size)

        val spawn = assertIs<StableSpawnTerminal>(decodedRows[0].commit)
        assertEquals("call_spawn", spawn.callId)
        assertEquals(ResponseItemId("fc_spawn"), spawn.itemId)
        assertEquals(
            SpawnTerminalArguments("echo ready", "Check spawn", timeout = 5L, notifyOnExit = false, maxOutputTokens = 4096L),
            spawn.arguments,
        )
        val spawnOut = assertIs<StableSpawnTerminalResult.Output>(spawn.result).value
        assertEquals(V7DrillTerminal, spawnOut.terminalId)
        assertEquals(TerminalExecutionStatus.Exited, spawnOut.status)

        val execFull = assertIs<StableSpawnTerminal>(decodedRows[1].commit)
        assertEquals("call_exec_full", execFull.callId)
        assertEquals(ResponseItemId("fc_exec_full"), execFull.itemId)
        assertEquals(
            SpawnTerminalArguments(
                cmd = "./gradlew check",
                name = "Run build checks",
                timeout = 10L,
                notifyOnExit = true,
                workdir = "/workspace/repo",
                shell = "/bin/bash",
                maxOutputTokens = 20_000L,
            ),
            execFull.arguments,
        )

        val execEdge = assertIs<StableSpawnTerminal>(decodedRows[2].commit)
        assertNull(execEdge.itemId)
        assertEquals(
            SpawnTerminalArguments(
                cmd = "echo edge",
                name = "Check edge conversion",
                timeout = 1L,
                notifyOnExit = true,
                maxOutputTokens = SpawnTerminalDefaultMaxOutputTokens,
            ),
            execEdge.arguments,
        )

        val execMalformed = assertIs<StableFallbackJsonTool>(decodedRows[3].commit)
        assertEquals("exec_command", execMalformed.name)
        assertEquals(false, execMalformed.success)

        val writeOk = assertIs<StableFallbackJsonTool>(decodedRows[4].commit)
        assertEquals("write_stdin", writeOk.name)
        assertEquals(true, writeOk.success)

        val writeFail = assertIs<StableFallbackJsonTool>(decodedRows[5].commit)
        assertEquals("write_stdin", writeFail.name)
        assertEquals(false, writeFail.success)

        val mixedPending = assertIs<UnstableSnapshot>(decodedRows[6].commit).events
        assertEquals(4, mixedPending.size)
        assertEquals("pending_spawn", assertIs<PendingSpawnTerminal>(mixedPending[0]).callId)
        val retiredExec = assertIs<PendingInvalidToolCall>(mixedPending[1])
        assertEquals("exec_command", assertIs<PendingInvalidToolInvocation.Function>(retiredExec.invocation).name)
        assertEquals("The built-in exec_command tool has been retired.", retiredExec.message)
        val retiredWrite = assertIs<PendingInvalidToolCall>(mixedPending[2])
        assertEquals("write_stdin", assertIs<PendingInvalidToolInvocation.Function>(retiredWrite.invocation).name)
        assertEquals("The built-in write_stdin tool has been retired.", retiredWrite.message)
        assertEquals("keep_await", assertIs<PendingAwait>(mixedPending[3]).callId)

        val nulSnapshot = assertIs<UnstableSnapshot>(decodedRows[7].commit).events.single()
        val nulCall = assertIs<PendingInvalidToolCall>(nulSnapshot)
        assertEquals("nul_call", nulCall.callId)
    }

    private fun fetchAndStrictlyDecodeRows(): List<DecodedV8Row> {
        val raw = sql(
            """
            SELECT commit_index, type, payload_json
            FROM kodex.agent_commits
            ORDER BY agent_id, commit_index, ordinal
            """.trimIndent(),
        ).ok()
        return raw.lines().filter(String::isNotBlank).map { line ->
            val (idx, wireType, payload) = line.split('|', limit = 3)
            val type = AgentCommitType.fromWireName(wireType)
            val commit = type.decodePayloadJson(payload, V7DrillStrictJson)
            DecodedV8Row(idx.toInt(), type, commit)
        }
    }

    private fun sql(input: String, role: String = V7DrillOwner): DrillCmdResult {
        val password = if (role == V7DrillAdmin) adminPassword else ownerPassword
        return runProcess(
            listOf(
                "docker", "exec", "-i", "-e", "PGPASSWORD=$password", pg, "psql", "-XqAt",
                "-h", "127.0.0.1", "-U", role, "-d", V7DrillDatabase,
                "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=verbose", "-v", "target_schema=$V7DrillSchema", "-v", "read_only_role=$V7DrillReader",
            ),
            input.trimIndent(),
        )
    }
}

private data class DecodedV8Row(
    val commitIndex: Int,
    val type: AgentCommitType,
    val commit: AgentCommit,
)

private data class DrillCmdResult(val label: String, val status: Int, val output: String) {
    fun ok(): String {
        assertEquals(0, status, "$label:\n$output")
        return output
    }
}

private fun runProcess(args: List<String>, input: String = ""): DrillCmdResult {
    val output = Files.createTempFile("kodex-v7v8-cmd-", ".log").toFile()
    val label = args.take(2).joinToString(" ")
    try {
        val process = ProcessBuilder(args).redirectErrorStream(true).redirectOutput(output).start()
        try {
            process.outputStream.bufferedWriter().use {
                it.write(input)
                it.newLine()
            }
            check(process.waitFor(30, TimeUnit.SECONDS)) { "$label timed out:\n${output.readText()}" }
            return DrillCmdResult(label, process.exitValue(), output.readText().trim())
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

private fun awaitReady(supervisor: Process, log: File, probe: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
    do {
        check(supervisor.isAlive) { "v7->v8 drill supervisor exited:\n${log.readText()}" }
        if (probe()) return
        Thread.sleep(200)
    } while (System.nanoTime() < deadline)
    error("Timed out waiting for isolated PG 17 container")
}

private val V7DrillSupervisor = """
    set -euo pipefail
    cleanup() {
        status=${'$'}?
        trap - EXIT
        trap '' HUP INT TERM
        if docker container inspect "${'$'}DRILL_PG" >/dev/null 2>&1; then
            docker rm -fv "${'$'}DRILL_PG" || status=1
        fi
        if [ "${'$'}status" -eq 0 ]; then echo 'cleanup complete'; fi
        exit "${'$'}status"
    }
    trap cleanup EXIT
    trap 'exit 129' HUP
    trap 'exit 130' INT
    trap 'exit 143' TERM

    docker run -d --pull=never --name "${'$'}DRILL_PG" -p 127.0.0.1::5432 \
        -e POSTGRES_DB=$V7DrillDatabase -e POSTGRES_USER=$V7DrillAdmin -e POSTGRES_PASSWORD="${'$'}DRILL_ADMIN_PASSWORD" postgres:17-alpine
    for attempt in {1..60}; do
        if docker exec -e PGPASSWORD="${'$'}DRILL_ADMIN_PASSWORD" "${'$'}DRILL_PG" \
              psql -XqAt -h 127.0.0.1 -U $V7DrillAdmin -d $V7DrillDatabase -c 'SELECT 1' >/dev/null 2>&1; then
            touch services-ready
            break
        fi
        sleep 0.25
    done
    test -f services-ready
    read -r _ || true
""".trimIndent()

private val V7DrillSeedSql = """
    BEGIN;
    CREATE ROLE $V7DrillOwner LOGIN PASSWORD 'OWNER_PASSWORD';
    CREATE ROLE $V7DrillReader NOLOGIN;
    CREATE SCHEMA $V7DrillSchema AUTHORIZATION $V7DrillOwner;
    SET LOCAL ROLE $V7DrillOwner;
    SET LOCAL search_path = $V7DrillSchema, pg_temp;
    CREATE TABLE schema_version (singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton), version INTEGER NOT NULL);
    INSERT INTO schema_version (version) VALUES (7);
    CREATE TABLE agents (
        agent_id INTEGER GENERATED BY DEFAULT AS IDENTITY (START WITH 1 MINVALUE 0) PRIMARY KEY CHECK (agent_id >= 0),
        root_agent_id INTEGER NOT NULL REFERENCES agents(agent_id) DEFERRABLE INITIALLY DEFERRED,
        parent_agent_id INTEGER REFERENCES agents(agent_id) ON DELETE CASCADE,
        completed BOOLEAN NOT NULL DEFAULT FALSE,
        cache_nonce BIGINT NOT NULL DEFAULT 1 CHECK (cache_nonce >= 1),
        turn_clock BIGINT NOT NULL DEFAULT 0 CHECK (turn_clock >= 0),
        cwd_environment TEXT NOT NULL,
        cwd_path TEXT NOT NULL,
        provider_config JSONB NOT NULL,
        CONSTRAINT agents_root_not_completed_check CHECK (parent_agent_id IS NOT NULL OR NOT completed)
    );
    CREATE TABLE sessions (
        root_agent_id INTEGER PRIMARY KEY REFERENCES agents(agent_id) ON DELETE CASCADE,
        cwd_environment TEXT NOT NULL,
        cwd_path TEXT NOT NULL,
        name TEXT NULL,
        archived BOOLEAN NOT NULL DEFAULT FALSE,
        created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
        updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
    );
    CREATE INDEX idx_sessions_archived_updated ON sessions(archived, updated_at DESC NULLS LAST, root_agent_id DESC);
    CREATE VIEW session_catalog_view AS
    SELECT s.root_agent_id, s.cwd_environment, s.cwd_path, a.provider_config,
           s.name, s.archived, s.created_at, s.updated_at
    FROM sessions s JOIN agents a ON a.agent_id = s.root_agent_id;
    GRANT USAGE ON SCHEMA $V7DrillSchema TO $V7DrillReader;
    GRANT SELECT ON TABLE session_catalog_view TO $V7DrillReader;
    CREATE TABLE agent_commits (
        id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
        agent_id INTEGER NOT NULL REFERENCES agents(agent_id) ON DELETE CASCADE,
        commit_index INTEGER NOT NULL CHECK (commit_index >= 0),
        ordinal INTEGER NOT NULL DEFAULT 0,
        type TEXT NOT NULL,
        created_at TIMESTAMPTZ NOT NULL,
        payload_json TEXT COMPRESSION lz4 NOT NULL,
        CONSTRAINT idx_agent_commits_agent_index_ordinal UNIQUE (agent_id, commit_index, ordinal)
    );
    INSERT INTO agents (agent_id, root_agent_id, parent_agent_id, cwd_environment, cwd_path, provider_config)
    VALUES (1, 1, NULL, 'drill-env', '/workspace/repo', '{"type":"responses","providerId":"drill-provider","model":"gpt-5"}');
    INSERT INTO sessions (root_agent_id, cwd_environment, cwd_path, name, archived)
    VALUES (1, 'drill-env', '/workspace/repo', 'Drill session', FALSE);
    INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES
        (1, 0, 0, 'tool_command_execution', '$V7DrillStamp', ${'$'}j${'$'}{"type":"command_execution_tool_event","call_id":"call_spawn","item_id":"fc_spawn","action":{"type":"spawn_terminal","arguments":{"cmd":"echo ready","name":"Check spawn","timeout":5,"notify_on_exit":false,"max_output_tokens":4096}},"result":{"type":"output","value":{"chunk_id":"c1","wall_time_seconds":0.2,"exit_code":0,"original_token_count":1,"output":"ready","terminal_id":"${V7DrillTerminal.value}","status":"exited"}}}${'$'}j${'$'}),
        (1, 1, 0, 'tool_command_execution', '$V7DrillStamp', ${'$'}j${'$'}{"type":"command_execution_tool_event","call_id":"call_exec_full","item_id":"fc_exec_full","action":{"type":"exec_command","arguments":{"cmd":"./gradlew check","name":"Run build checks","workdir":"/workspace/repo","shell":"/bin/bash","yield_time_ms":10000,"max_output_tokens":20000}},"result":{"type":"output","value":{"chunk_id":"c2","wall_time_seconds":1.0,"exit_code":0,"original_token_count":5,"output":"ok"}}}${'$'}j${'$'}),
        (1, 2, 0, 'tool_command_execution', '$V7DrillStamp', ${'$'}j${'$'}{"type":"command_execution_tool_event","call_id":"call_exec_edge","action":{"type":"exec_command","arguments":{"cmd":"echo edge","name":"Check edge conversion","yield_time_ms":250,"max_output_tokens":0}},"result":{"type":"output","value":{"chunk_id":"c3","wall_time_seconds":0.1,"exit_code":0,"original_token_count":1,"output":"edge"}}}${'$'}j${'$'}),
        (1, 3, 0, 'tool_command_execution', '$V7DrillStamp', ${'$'}j${'$'}{"type":"command_execution_tool_event","call_id":"call_exec_bad","action":{"type":"exec_command","arguments":{"cmd":"  ","name":"Blank command","yield_time_ms":1000,"max_output_tokens":10000}},"result":{"type":"failure","message":"blank"}}}${'$'}j${'$'}),
        (1, 4, 0, 'tool_command_execution', '$V7DrillStamp', ${'$'}j${'$'}{"type":"command_execution_tool_event","call_id":"call_write_ok","action":{"type":"write_stdin","arguments":{"session_id":3,"chars":"ok\n","yield_time_ms":250,"max_output_tokens":10000}},"result":{"type":"output","value":{"chunk_id":"c4","wall_time_seconds":0.1,"exit_code":0,"original_token_count":1,"output":"done"}}}${'$'}j${'$'}),
        (1, 5, 0, 'tool_command_execution', '$V7DrillStamp', ${'$'}j${'$'}{"type":"command_execution_tool_event","call_id":"call_write_fail","action":{"type":"write_stdin","arguments":{"session_id":3,"chars":"","yield_time_ms":250,"max_output_tokens":10000}},"result":{"type":"failure","message":"closed"}}}${'$'}j${'$'}),
        (1, 6, 0, 'unstable_snapshot', '$V7DrillStamp', ${'$'}j${'$'}[{"type":"command_execution","call_id":"pending_spawn","action":{"type":"spawn_terminal","arguments":{"cmd":"echo p","name":"Pending spawn","timeout":2,"notify_on_exit":true,"max_output_tokens":10000}}},{"type":"command_execution","call_id":"pending_exec","action":{"type":"exec_command","arguments":{"cmd":"pwd","name":"Legacy exec","yield_time_ms":1000}}},{"type":"command_execution","call_id":"pending_write","action":{"type":"write_stdin","arguments":{"session_id":4,"chars":"","yield_time_ms":250}}},{"type":"await_event","call_id":"keep_await","arguments":{"message":"Wait","timeout":5}}]${'$'}j${'$'}),
        (1, 7, 0, 'unstable_snapshot', '$V7DrillStamp', ${'$'}j${'$'}[{"type":"invalid_tool_call","call_id":"nul_call","invocation":{"type":"function","name":"other","arguments":"{\"text\":\"a\\u0000b\"}"},"message":"has nul"}]${'$'}j${'$'});
    COMMIT;
""".trimIndent()
