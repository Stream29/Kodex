package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalDefaultMaxOutputTokens
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val DrillTerminalRef = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")

private fun PostgresDatabase.scalarLong(sql: String): Long =
    jdbcDataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rows -> check(rows.next()); rows.getLong(1) }
        }
    }

val v7ToV8MigrationTest by testSuite {
    test("v7 cutover flattens spawn_terminal, converts exec_command, archives write_stdin, and guards \\u0000 snapshots") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.transaction {
                exec("DROP VIEW session_catalog_view")
                exec("DROP INDEX idx_agents_roots_completion")
                exec("ALTER TABLE agents DROP COLUMN completion_status, ADD COLUMN completed BOOLEAN NOT NULL DEFAULT FALSE")
                exec("ALTER TABLE agents ADD CONSTRAINT agents_root_not_completed_check CHECK (parent_agent_id IS NOT NULL OR NOT completed)")
                exec("ALTER TABLE sessions ADD COLUMN archived BOOLEAN NOT NULL DEFAULT FALSE")
                exec("CREATE INDEX idx_sessions_archived_updated ON sessions(archived, updated_at DESC NULLS LAST, root_agent_id DESC)")
                exec("""
                    CREATE VIEW session_catalog_view AS
                    SELECT s.root_agent_id, s.cwd_environment, s.cwd_path, a.provider_config,
                           s.name, s.archived, s.created_at, s.updated_at
                    FROM sessions s JOIN agents a ON a.agent_id = s.root_agent_id
                """.trimIndent())
                exec("UPDATE schema_version SET version = 7")
                insertTestAgent(1)
                insertTestSession(1)
                val rows = listOf(
                    0 to ("tool_command_execution" to """{"type":"command_execution_tool_event","call_id":"call_spawn_1","item_id":"fc_spawn_1","action":{"type":"spawn_terminal","arguments":{"cmd":"echo hi","name":"Say hello","timeout":5,"notify_on_exit":false,"max_output_tokens":4096}},"result":{"type":"output","value":{"chunk_id":"c1","wall_time_seconds":0.25,"exit_code":0,"original_token_count":1,"output":"hi","terminal_id":"${DrillTerminalRef.value}","status":"exited"}}}"""),
                    1 to ("tool_command_execution" to """{"type":"command_execution_tool_event","call_id":"call_exec_full","item_id":"fc_exec_full","action":{"type":"exec_command","arguments":{"cmd":"./gradlew check","name":"Run project checks","workdir":"/repo/sub","shell":"/bin/zsh","yield_time_ms":10000,"max_output_tokens":20000}},"result":{"type":"output","value":{"chunk_id":"c2","wall_time_seconds":1.5,"exit_code":0,"original_token_count":12,"output":"BUILD SUCCESSFUL"}}}"""),
                    2 to ("tool_command_execution" to """{"type":"command_execution_tool_event","call_id":"call_exec_edge","action":{"type":"exec_command","arguments":{"cmd":"echo fast","name":"Check fast edge","yield_time_ms":250,"max_output_tokens":0}},"result":{"type":"output","value":{"chunk_id":"c3","wall_time_seconds":0.1,"exit_code":0,"original_token_count":1,"output":"fast"}}}"""),
                    3 to ("tool_command_execution" to """{"type":"command_execution_tool_event","call_id":"call_exec_zero_nul","action":{"type":"exec_command","arguments":{"cmd":"printf zero","name":"Check zero yield and NUL","yield_time_ms":0,"max_output_tokens":10000}},"result":{"type":"output","value":{"chunk_id":"c4","wall_time_seconds":0.05,"exit_code":0,"original_token_count":1,"output":"before\u0000after"}}}"""),
                    4 to ("tool_command_execution" to """{"type":"command_execution_tool_event","call_id":"call_exec_blank","item_id":"fc_exec_blank","action":{"type":"exec_command","arguments":{"cmd":"   ","name":"Blank command","yield_time_ms":1000,"max_output_tokens":10000}},"result":{"type":"failure","message":"`cmd` must not be blank."}}"""),
                    5 to ("tool_command_execution" to """{"type":"command_execution_tool_event","call_id":"call_exec_multiline","action":{"type":"exec_command","arguments":{"cmd":"echo bad","name":"Line1\nLine2","yield_time_ms":1000,"max_output_tokens":10000}},"result":{"type":"output","value":{"chunk_id":"c5","wall_time_seconds":0.01,"exit_code":0,"original_token_count":1,"output":"bad"}}}"""),
                    6 to ("tool_command_execution" to """{"type":"command_execution_tool_event","call_id":"call_write_ok","item_id":"fc_write_ok","action":{"type":"write_stdin","arguments":{"session_id":7,"chars":"y\n","yield_time_ms":250,"max_output_tokens":10000}},"result":{"type":"output","value":{"chunk_id":"c6","wall_time_seconds":0.2,"exit_code":0,"original_token_count":2,"output":"confirmed"}}}"""),
                    7 to ("tool_command_execution" to """{"type":"command_execution_tool_event","call_id":"call_write_fail","action":{"type":"write_stdin","arguments":{"session_id":7,"chars":"","yield_time_ms":250,"max_output_tokens":10000}},"result":{"type":"failure","message":"Session 7 is not running."}}"""),
                    8 to ("unstable_snapshot" to """[{"type":"read_media","call_id":"call_media","arguments":{"path":"chart.png"}},{"type":"command_execution","call_id":"pending_spawn","item_id":"fc_pending_spawn","action":{"type":"spawn_terminal","arguments":{"cmd":"echo pending","name":"Pending spawn","timeout":3,"notify_on_exit":true,"max_output_tokens":10000}}},{"type":"command_execution","call_id":"pending_exec","item_id":"fc_pending_exec","action":{"type":"exec_command","arguments":{"cmd":"pwd","name":"Legacy exec","yield_time_ms":1000}}},{"type":"command_execution","call_id":"pending_write","action":{"type":"write_stdin","arguments":{"session_id":9,"chars":"hi","yield_time_ms":250}}},{"type":"await_event","call_id":"call_await","arguments":{"message":"Wait briefly","timeout":5},"timeout_at":"2026-12-12T00:00:05Z"}]"""),
                    9 to ("unstable_snapshot" to """[{"type":"invalid_tool_call","call_id":"call_nul","invocation":{"type":"function","name":"other_tool","arguments":"{\"raw\":\"a\\u0000b\"}"},"message":"contains NUL"}]"""),
                )
                for ((idx, entry) in rows) {
                    val (type, payload) = entry
                    exec(
                        "INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES (1, $idx, 0, '$type', now(), \$json\$$payload\$json\$)",
                    )
                }
            }

            assertEquals(7L, db.scalarLong("SELECT version FROM schema_version"))
            assertEquals(8L, db.scalarLong("SELECT count(*) FROM agent_commits WHERE type = 'tool_command_execution'"))

            db.migrate(v7ToV8Migration)
            requireKodexPostgresSchema(db)
            assertEquals(8L, db.scalarLong("SELECT version FROM schema_version"))
            assertEquals(0L, db.scalarLong("SELECT count(*) FROM agent_commits WHERE type = 'tool_command_execution'"))

            val (retryExit, retryOutput) = db.psqlMigration(v7ToV8Migration)
            assertNotEquals(0, retryExit, retryOutput)
            assertTrue("Expected PostgreSQL schema_version = 7, found 8" in retryOutput, retryOutput)

            val storage = PostgresAgentStorage(db, AgentId(1))
            val commits = storage.getCommitsIn(0..9)
            assertEquals(10, commits.size)

            // 0: spawn_terminal flattened
            val spawnCommit = assertIs<StableSpawnTerminal>(commits[0].commit)
            assertEquals(AgentCommitType.ToolSpawnTerminal, spawnCommit.commitType)
            assertEquals("call_spawn_1", spawnCommit.callId)
            assertEquals(ResponseItemId("fc_spawn_1"), spawnCommit.itemId)
            assertEquals(
                SpawnTerminalArguments(cmd = "echo hi", name = "Say hello", timeout = 5L, notifyOnExit = false, maxOutputTokens = 4096L),
                spawnCommit.arguments,
            )
            assertEquals(
                StableSpawnTerminalResult.Output(
                    SpawnTerminalOutput(
                        chunkId = "c1",
                        wallTimeSeconds = 0.25,
                        exitCode = 0,
                        originalTokenCount = 1L,
                        output = "hi",
                        terminalId = DrillTerminalRef,
                        status = TerminalExecutionStatus.Exited,
                    ),
                ),
                spawnCommit.result,
            )

            // 1: exec_command full fields converted
            val execFull = assertIs<StableSpawnTerminal>(commits[1].commit)
            assertEquals("call_exec_full", execFull.callId)
            assertEquals(ResponseItemId("fc_exec_full"), execFull.itemId)
            assertEquals(
                SpawnTerminalArguments(
                    cmd = "./gradlew check",
                    name = "Run project checks",
                    timeout = 10L,
                    notifyOnExit = true,
                    workdir = "/repo/sub",
                    shell = "/bin/zsh",
                    maxOutputTokens = 20_000L,
                ),
                execFull.arguments,
            )

            // 2: exec_command yield_time_ms=250 -> timeout=1, max_output_tokens=0 -> 10000
            val execEdge = assertIs<StableSpawnTerminal>(commits[2].commit)
            assertNull(execEdge.itemId)
            assertEquals(
                SpawnTerminalArguments(
                    cmd = "echo fast",
                    name = "Check fast edge",
                    timeout = 1L,
                    notifyOnExit = true,
                    maxOutputTokens = SpawnTerminalDefaultMaxOutputTokens,
                ),
                execEdge.arguments,
            )

            // 3: exec_command yield_time_ms=0 -> timeout=0 and \u0000 in output preserved
            val execZero = assertIs<StableSpawnTerminal>(commits[3].commit)
            assertEquals(0L, execZero.arguments.timeout)
            assertEquals(true, execZero.arguments.notifyOnExit)
            val execZeroOutput = assertIs<StableSpawnTerminalResult.Output>(execZero.result).value
            assertEquals("before\u0000after", execZeroOutput.output)

            // 4 & 5: malformed exec_command archived as fallback_json_tool
            val execBlank = assertIs<StableFallbackJsonTool>(commits[4].commit)
            assertEquals("exec_command", execBlank.name)
            assertEquals(ResponseItemId("fc_exec_blank"), execBlank.itemId)
            assertEquals(false, execBlank.success)

            val execMultiline = assertIs<StableFallbackJsonTool>(commits[5].commit)
            assertEquals("exec_command", execMultiline.name)
            assertNull(execMultiline.itemId)
            assertEquals(true, execMultiline.success)

            // 6 & 7: write_stdin archived as fallback_json_tool
            val writeOk = assertIs<StableFallbackJsonTool>(commits[6].commit)
            assertEquals("write_stdin", writeOk.name)
            assertEquals(ResponseItemId("fc_write_ok"), writeOk.itemId)
            assertEquals(true, writeOk.success)

            val writeFail = assertIs<StableFallbackJsonTool>(commits[7].commit)
            assertEquals("write_stdin", writeFail.name)
            assertNull(writeFail.itemId)
            assertEquals(false, writeFail.success)

            // 8: unstable_snapshot order preserved and 3 command_execution entries rewritten
            val pending = assertIs<UnstableSnapshot>(commits[8].commit).events
            assertEquals(5, pending.size)
            assertEquals("call_media", assertIs<PendingReadMedia>(pending[0]).callId)
            val pendingSpawn = assertIs<PendingSpawnTerminal>(pending[1])
            assertEquals("pending_spawn", pendingSpawn.callId)
            assertEquals(ResponseItemId("fc_pending_spawn"), pendingSpawn.itemId)
            assertEquals("echo pending", pendingSpawn.arguments.cmd)

            val pendingExec = assertIs<PendingInvalidToolCall>(pending[2])
            assertEquals("pending_exec", pendingExec.callId)
            assertEquals(ResponseItemId("fc_pending_exec"), pendingExec.itemId)
            val pendingExecFn = assertIs<PendingInvalidToolInvocation.Function>(pendingExec.invocation)
            assertEquals("exec_command", pendingExecFn.name)
            assertEquals(
                Json.parseToJsonElement("""{"cmd":"pwd","name":"Legacy exec","yield_time_ms":1000}"""),
                Json.parseToJsonElement(pendingExecFn.arguments),
            )
            assertEquals("The built-in exec_command tool has been retired.", pendingExec.message)

            val pendingWrite = assertIs<PendingInvalidToolCall>(pending[3])
            assertEquals("pending_write", pendingWrite.callId)
            assertNull(pendingWrite.itemId)
            val pendingWriteFn = assertIs<PendingInvalidToolInvocation.Function>(pendingWrite.invocation)
            assertEquals("write_stdin", pendingWriteFn.name)
            assertEquals(
                Json.parseToJsonElement("""{"session_id":9,"chars":"hi","yield_time_ms":250}"""),
                Json.parseToJsonElement(pendingWriteFn.arguments),
            )
            assertEquals("The built-in write_stdin tool has been retired.", pendingWrite.message)

            assertEquals("call_await", assertIs<PendingAwait>(pending[4]).callId)

            // 9: unrelated snapshot containing escaped \u0000 stayed intact
            val nulSnapshot = assertIs<UnstableSnapshot>(commits[9].commit).events.single()
            val nulCall = assertIs<PendingInvalidToolCall>(nulSnapshot)
            assertEquals("call_nul", nulCall.callId)
            val nulInvocation = assertIs<PendingInvalidToolInvocation.Function>(nulCall.invocation)
            assertTrue("\\u0000" in nulInvocation.arguments || "\u0000" in nulInvocation.arguments)
        }
    }
}
