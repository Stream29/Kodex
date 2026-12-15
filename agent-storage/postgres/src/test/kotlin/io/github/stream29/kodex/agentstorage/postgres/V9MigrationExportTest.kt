package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val waitCommand = "await-timeout:1:等待"
private const val timeoutControl =
    """{"type":"await_timeout","commandId":"$waitCommand","targetEpoch":1,"call_id":"等待"}"""

private fun PostgresDatabase.seedV9Wait(deadline: String) {
    val schema = config.schema
    val s = quotePostgresIdentifier(schema)
    transaction {
        createRealV9Schema(schema, readPgTestEnv().roCredentials.username)
        exec(
            """INSERT INTO $s.agents (agent_id, root_agent_id, frontier_kind, cwd_environment, cwd_path, provider_config)
               VALUES (1, 1, 'await_pending', '$StorageTestDaemonId', '.', '{"type":"responses","providerId":"test-provider"}')""",
        )
        exec("INSERT INTO $s.sessions (root_agent_id, cwd_environment, cwd_path) VALUES (1, '$StorageTestDaemonId', '.')")
        exec(
            """INSERT INTO $s.agent_commits (agent_id, commit_index, type, created_at, payload_json)
               VALUES (1, 0, 'unstable_snapshot', '2019-12-31T23:59:00Z',
               '[{"type":"await_event","call_id":"等待","arguments":{"message":"等回复 📬","timeout":60},"timeout_at":"$deadline"}]')""",
        )
        exec(
            """INSERT INTO $s.pg_wakeup_outbox (agent_id, command_id, payload_json, deliver_after, created_at)
               VALUES (1, '$waitCommand', '$timeoutControl', '$deadline', '2019-12-31T23:59:00Z')""",
        )
    }
}

val v9MigrationExportTest by testSuite {
    test("orphan and stale timeout rows cannot cover a missing active timeout; non-finite schedules block the same freeze") {
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false, withReadOnlyPool = true) { db ->
            db.seedV9Wait("2099-01-01T00:00:00Z")
            db.transaction {
                exec("DELETE FROM pg_wakeup_outbox WHERE command_id = '$waitCommand'")
                exec(
                    """INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, deliver_after, created_at) VALUES
                       (1, 'await-timeout:1:orphan', '{"type":"await_timeout","commandId":"await-timeout:1:orphan","targetEpoch":1,"call_id":"orphan"}', '2099-01-01T00:00:00Z', now()),
                       (1, 'await-timeout:2:等待', '{"type":"await_timeout","commandId":"await-timeout:2:等待","targetEpoch":2,"call_id":"等待"}', '2099-01-01T00:00:00Z', now())""",
                )
                exec(
                    """INSERT INTO schedules (root_agent_id, trigger_at, description, created_at) VALUES
                       (1, 'infinity', 'non-finite', now()), (1, NULL, 'missing', now())""",
                )
            }
            db.exportV9Manifest().assertV9Blocked(
                "orphan await_timeout row", "stale-epoch await_timeout row", "targetEpoch=2 != agents.cache_nonce=1",
                "active scheduled wait (1, '等待')", "no matching pg_wakeup_outbox row",
                "schedule_id=1 has NULL or non-finite trigger_at", "schedule_id=2 has NULL or non-finite trigger_at",
            )
        }
    }

    test("clock samples cannot prove non-admission and a durable exception applies only to its audited outbox row") {
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false, withReadOnlyPool = true) { db ->
            db.seedV9Wait("2099-01-01T00:00:00Z")
            db.runV9ManifestExport(auditedMonotonicClock = false).assertV9Blocked(
                "Blocked (claimability)", "no verified future deadline with --audited-monotonic-clock",
            )
            db.transaction { exec("UPDATE pg_wakeup_outbox SET created_at = now() + interval '1 day'") }
            db.exportV9Manifest().assertV9Blocked("PG clock rollback or missing clock evidence")
            db.transaction {
                exec("UPDATE pg_wakeup_outbox SET created_at = '2019-12-31T23:59:00Z', deliver_after = '2020-01-01T00:00:00Z'")
                exec("UPDATE agent_commits SET payload_json = replace(payload_json, '2099-01-01', '2020-01-01')")
            }
            val row = db.scalarLongV10("SELECT id FROM pg_wakeup_outbox WHERE command_id = '$waitCommand'")
            db.exportV9Manifest(auditedUndeliveredOutboxIds = listOf(row + 1)).assertV9Blocked("Blocked (claimability)")
            db.runV9ManifestExport(
                auditedUndeliveredOutboxIds = listOf(row), auditedMonotonicClock = false,
            ).useV9Manifest { (code, output, staging) ->
                assertEquals(0, code, output)
                assertTrue("audited_durable_undelivered" in staging.readText())
                val (result, log) = db.runV9ToV10Psql(staging)
                assertEquals(0, result, log)
            }
            assertEquals(0L, db.scalarLongV10("SELECT count(*) FROM pg_wakeup_outbox"))
            assertEquals(1L, db.scalarLongV10(
                """SELECT count(*) FROM event_awaits w JOIN scheduled_jobs j ON j.job_key = w.await_id::text
                   WHERE w.agent_id = 1 AND w.call_id = '等待' AND w.epoch = 1 AND w.result_json IS NULL
                     AND j.kind = 'await.expire' AND j.scheduled_at = '2020-01-01T00:00:00Z' AND j.ready_at = j.scheduled_at""",
            ))
        }
    }

    if (System.getenv("KODEX_TEST_V9_REDIS") != "1") return@testSuite
    test("live Redis freeze rejects recovery obligations and preserves the original FIFO across cutover") {
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false, withReadOnlyPool = true) { db ->
            db.seedV9Wait("2099-01-01T00:00:00Z")
            withV9Redis { url ->
                val agent = "kodex:turn:{1}"
                val watchdog = "kodex:turn:watchdog"
                val terminal = "kodex:env-terminal:v1"
                val ref = "AAAAAAAAAAAAAAAAAAAAAA"
                val queue = "$agent:controls"
                val fail = """{"type":"fail_turn","commandId":"stop-recovery:old","targetEpoch":1,"message":"stop"}"""
                val before = """{"type":"resume","commandId":"first","targetEpoch":1}"""
                val after = """{"type":"steer","commandId":"last","targetEpoch":1,"events":[{"type":"user_message","content":[{"type":"input_text","text":"继续"}]}]}"""
                val parent = """{"type":"steer","commandId":"parent-notice","events":[{"type":"event_subagent_completed","child_agent_id":2,"outcome":"success"}]}"""
                db.transaction {
                    exec(
                        """INSERT INTO agents (agent_id, root_agent_id, parent_agent_id, completion_status, cwd_environment, cwd_path, provider_config)
                           SELECT 2, 1, 1, 'success', cwd_environment, cwd_path, provider_config FROM agents WHERE agent_id = 1""",
                    )
                    exec(
                        """INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, deliver_after, created_at)
                           VALUES (1, 'parent-notice', '$parent', '2020-01-01T00:00:00Z', '2020-01-01T00:00:00Z')""",
                    )
                }
                command("RPUSH", queue, before, timeoutControl, fail)
                command("SET", "$agent:turn", """{"leaseId":"old"}""")
                command("SET", "$agent:admission:system:$waitCommand", "admitted")
                command("ZADD", "$watchdog:active_turns", "1", "1")
                command("HSET", "$watchdog:turn_states", "1", "{}")
                command("HSET", "$watchdog:claims", "1", "{}")
                command("ZADD", "$terminal:leases", "1", ref)
                command("HSET", "$terminal:meta:$ref", "status", "running")
                command("RPUSH", "$terminal:terminal-event-outbox", ref)
                db.runV9ManifestExport(redisUrl = "$url/0").assertV9Blocked(
                    "live turn lease", "watchdog active_turns", "watchdog turn_states", "watchdog claims",
                    "active terminal leases", "is still running", "undrained entries in terminal-event-outbox",
                    "queued legacy await_timeout", "unsettled fail_turn", "System dedup key",
                    "undrained immediate row", "command_id='parent-notice'",
                )
                assertEquals("$before\n$timeoutControl\n$fail", command("LRANGE", queue, "0", "-1"))
                // Independent snapshots: never remove admission evidence to manufacture a clean export.
                command("SET", "$agent:admission:$waitCommand", "admitted", database = 1)
                db.runV9ManifestExport(redisUrl = "$url/1").assertV9Blocked("legacy unscoped dedup key", "undrained immediate row")
                // Model the post-drain state of a v9 parent notification already admitted exactly once.
                command("RPUSH", queue, before, parent, after, database = 2)
                db.transaction { exec("DELETE FROM pg_wakeup_outbox WHERE command_id = 'parent-notice'") }
                db.runV9ManifestExport(redisUrl = "$url/2").useV9Manifest { (code, output, staging) ->
                    assertEquals(0, code, output)
                    val summary = Json.parseToJsonElement(output).jsonObject
                    assertEquals("3", summary.getValue("preserved_redis_controls").jsonPrimitive.content)
                    val (result, log) = db.runV9ToV10Psql(staging)
                    assertEquals(0, result, log)
                }
                assertEquals("$before\n$parent\n$after", command("LRANGE", queue, "0", "-1", database = 2))
                assertEquals(0L, db.scalarLongV10("SELECT count(*) FROM pg_wakeup_outbox"))
                assertEquals(1L, db.scalarLongV10(
                    "SELECT count(*) FROM dynamic_events WHERE event_id = 'agent:2:completed:0' AND occurred_at IS NOT NULL",
                ))
            }
        }
    }
}

private class V9Redis(private val port: Int, private val secret: String) {
    fun command(vararg args: String, database: Int = 0): String {
        val cli = ProcessBuilder("redis-cli", "--raw", "-e", "-h", "127.0.0.1", "-p", "$port", "-n", "$database", *args)
            .redirectErrorStream(true).apply { environment()["REDISCLI_AUTH"] = secret }.start()
        try {
            check(cli.waitFor(5, TimeUnit.SECONDS)) { "Redis fixture command timed out: ${args.first()}" }
            val output = cli.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            check(cli.exitValue() == 0) { output }
            return output.trimEnd('\n', '\r')
        } finally {
            if (cli.isAlive) cli.destroyForcibly().waitFor()
        }
    }
}

private fun withV9Redis(block: V9Redis.(String) -> Unit) {
    val dir = Files.createTempDirectory("kodex-v9-redis-").toFile()
    try {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val secret = UUID.randomUUID().toString()
        val log = dir.resolve("redis.log")
        val server = ProcessBuilder(
            "redis-server", "--bind", "127.0.0.1", "--port", "$port", "--dir", dir.absolutePath,
            "--save", "", "--appendonly", "no", "--daemonize", "no", "--requirepass", secret,
        ).redirectErrorStream(true).redirectOutput(log).start()
        try {
            // Do not probe a port another process may have acquired before this child bound it.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!log.readText().contains("ready to accept connections", ignoreCase = true)) {
                check(server.isAlive && System.nanoTime() < deadline) { "Redis failed to start: ${log.readText()}" }
                server.waitFor(20, TimeUnit.MILLISECONDS)
            }
            check(server.isAlive)
            V9Redis(port, secret).block("redis://:$secret@127.0.0.1:$port")
        } finally {
            server.destroy()
            if (!server.waitFor(2, TimeUnit.SECONDS)) server.destroyForcibly().waitFor()
        }
    } finally {
        check(dir.deleteRecursively()) { "Could not clean $dir" }
    }
}
