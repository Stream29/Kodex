package io.github.stream29.kodex.integrationtest

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val BackendConcurrencyAndCrashE2eTest by testSuite {
    test("ToolPending shell ask --wait receives an answer without waiting for its own turn") {
        T21bBackendFixture().use { f ->
            val env = f.environment("sync-env")
            env.running {
                ResponsesPeer().use { peer ->
                    val agent = f.responses(env, peer)
                    val answerFile = f.scratch.resolve("shell-answer.json")
                    peer.script("shell-sync", tool("exec_command", "shell-ask", buildJsonObject {
                        put("cmd", "printf '%s' '$Question' | KODEX_BACKEND_URL=${f.baseUrl}/api '${f.cliBin}' ask create --stdin --wait > '${answerFile}' && cat '${answerFile}'")
                        put("name", "Wait for the test operator")
                        put("yield_time_ms", 60_000)
                    }), final("shell-finished"))
                    f.submit(agent, "shell-sync")
                    val ask = eventually("unanswered shell question") {
                        f.asks(agent).singleOrNull()?.takeIf { it.text("delivery_mode") == "synchronous_cli" }
                    }
                    assertEquals("tool_pending", f.state(agent))
                    assertTrue(f.hasLease(agent))
                    assertTrue(!Files.exists(answerFile) || Files.size(answerFile) == 0L)
                    f.answer(agent, ask)
                    f.finished(agent, "shell-finished")
                    assertEquals(json(Answer), json(Files.readString(answerFile)))
                    assertEquals(1, f.commits(agent, "tool_command_execution", "blue"))
                    assertEquals(0, f.commits(agent, "turn_aborted"))
                }
            }
        }
    }

    test("ACP ask --wait does not send session/cancel; offline async answer is delivered after reconnect") {
        T21bBackendFixture().use { f ->
            val env = f.environment("acp-env")
            env.running {
                val acp = AcpPeer(f.scratch, f.cliBin, "${f.baseUrl}/api")
                val profile = json(f.cli(
                    "acp", "client", "add", "--name", "T21b ACP", "--env", env.id,
                    "--command", acp.executable.toString(),
                ).ok()).text("id")
                val agent = f.session(env, "--acp-client", profile)
                f.submit(agent, "acp-sync")
                val sync = eventually("ACP CLI question") {
                    f.asks(agent).singleOrNull()?.takeIf { it.text("delivery_mode") == "synchronous_cli" }
                }
                assertTrue(f.hasLease(agent), "The ACP prompt must still be running")
                f.answer(agent, sync)
                eventually("ACP child receives the answer") { acp.answer.takeIf(Files::exists) }
                assertEquals(json(Answer), json(Files.readString(acp.answer)))
                acp.releaseSync()
                f.finished(agent, "acp-finished")
                assertEquals(0, acp.cancels(), "session/cancel is an observable wire message")
                assertEquals(0, f.commits(agent, "turn_aborted"))

                f.submit(agent, "acp-async")
                f.finished(agent, "acp-asked")
                val async = f.asks(agent).single { it.text("delivery_mode") == "steer_turn" }
                val promptsBeforeAnswer = acp.prompts()
                env.stop()
                eventually("ACP environment offline") { true.takeUnless { f.online(env.id) } }
                f.answer(agent, async)
                eventually("answer committed while environment is offline") {
                    f.asks(agent).single { it.int("ask_id") == async.int("ask_id") }
                        .takeIf { it["answer"] is JsonObject }
                }
                assertEquals(promptsBeforeAnswer, acp.prompts())
                env.start()
                f.finished(agent, "acp-resumed")
                assertEquals(1, f.commits(agent, "event_ask_user", "blue"))
                assertTrue(acp.wire().any { "User answered ask" in it && "blue" in it })
            }
        }
    }

    test("parallel createAskUser preserves the active stream and main-track writes") {
        T21bBackendFixture().use { f ->
            f.environment("parallel-env").running { env ->
                ResponsesPeer().use { peer ->
                    val id = f.responses(env, peer)
                    val gate = StreamGate("prefix-before-asks ", "suffix-after-asks")
                    peer.script("ask-parallel", final("prefix-before-asks suffix-after-asks", gate))
                    f.submit(id, "ask-parallel")
                    try {
                        assertTrue(gate.started.await(20, TimeUnit.SECONDS), "Responses stream did not start")
                        val liveTurn = eventually("published Redis display flow") {
                            f.turn(id).takeIf { "flowId" in it }
                        }
                        val workers = Executors.newFixedThreadPool(6)
                        try {
                            val calls = (1..6).map { Callable {
                                val body = buildJsonObject {
                                    put("arguments", json(Question))
                                    put("deliveryMode", "steer_turn")
                                }
                                val response = f.request("POST", "/api/agents/$id/asks", body.toString(),
                                    headers = mapOf("X-Kodex-Command-Nonce" to "${System.currentTimeMillis()}.${UUID.randomUUID()}"))
                                assertEquals(200, response.statusCode(), response.body())
                                json(response.body()).int("ask_id")
                            } }
                            val ids = workers.invokeAll(calls, 20, TimeUnit.SECONDS).map { it.get() }
                            assertEquals(6, ids.toSet().size)
                            assertEquals(ids.toSet(), f.asks(id).map { it.int("ask_id") }.toSet())
                        } finally {
                            workers.shutdownNow()
                        }
                        assertEquals(liveTurn, f.turn(id), "AskUser writes must not replace the lease or display flow")
                        val stream = json(liveTurn).getValue("phase").jsonObject.getValue("stream").jsonObject
                        assertTrue(f.liveOutput(id, stream, gate.prefix), "The original cursor lost the pre-ask fragment")
                    } finally {
                        gate.release.countDown()
                    }
                    f.finished(id, "prefix-before-asks suffix-after-asks")
                    assertEquals(1, peer.calls("ask-parallel"), "The original provider stream must not be retried")
                    assertEquals(1, f.commits(id, "user_message", "ask-parallel"))
                    assertEquals(0, f.commits(id, "turn_aborted"))
                }
            }
        }
    }

    test("hard restart preserves parked waits for terminal, child completion, answer, schedule, and timeout") {
        T21bBackendFixture().use { f ->
            f.environment("durable-env").running { env ->
                ResponsesPeer().use { peer ->
                    val provider = f.provider(peer)
                    fun newAgent() = f.responses(env, peer, provider)
                    val askAgent = newAgent()
                    val ask = json(f.cli("ask", "create", "--agent", "$askAgent", "--stdin", stdin = Question).ok())
                    val answer = f.park(peer, askAgent, "durable-ask", """{"type":"ask_user_answered"}""")
                    val schedule = f.park(peer, newAgent(), "durable-schedule", """{"type":"schedule_triggered"}""")
                    val parent = newAgent()
                    peer.script("parent-spawn-child", tool("exec_command", "spawn-child", buildJsonObject {
                        put("cmd", "KODEX_BACKEND_URL=${f.baseUrl}/api '${f.cliBin}' agent spawn --name durable-child --message durable-child-input")
                        put("name", "Spawn a real child")
                    }), final("parent-spawned-child"))
                    peer.script("durable-child-input", final("child-waiting-for-completion"))
                    f.submit(parent, "parent-spawn-child")
                    f.finished(parent, "parent-spawned-child")
                    val child = f.sql("SELECT agent_id FROM agents WHERE parent_agent_id = $parent").toInt()
                    f.finished(child, "child-waiting-for-completion")
                    val childWait = f.park(peer, parent, "durable-child", """{"type":"user_message"}""")

                    f.environment("terminal-env").running { terminalEnv ->
                        val release = f.scratch.resolve("terminal-exit")
                        val exitRef = f.terminal(env, "while [ ! -e '$release' ]; do sleep 0.1; done; exit 17")
                        val exited = f.park(peer, newAgent(), "durable-terminal-exit", terminalEvent(exitRef))
                        val disconnectRef = f.terminal(terminalEnv, "exec sleep 180")
                        val disconnected = f.park(peer, newAgent(), "durable-disconnect", terminalEvent(disconnectRef))
                        // The daemon tears down its children on socket loss. Let the real terminal
                        // producers commit their winners, but deny only the dispatcher's row-lock claim.
                        f.holdOutbox(exited, disconnected)
                        val deadline: Parked
                        try {
                            Files.createFile(release)
                            terminalEnv.stop()
                            eventually("both terminal winners committed before the crash") {
                                true.takeIf { f.outbox(exited) == 1 && f.outbox(disconnected) == 1 }
                            }
                            f.assertAwaiting(exited)
                            f.assertAwaiting(disconnected)
                            deadline = f.park(peer, newAgent(), "durable-deadline", timeoutEvent(25_000))
                            f.stopBackend()
                            assertEquals(1, f.outbox(exited))
                            assertEquals(1, f.outbox(disconnected))
                        } finally {
                            f.releaseOutbox()
                        }
                        f.startBackend()
                        eventually("environment reconnected after backend SIGKILL") { true.takeIf { f.online(env.id) } }
                        for (parked in listOf(answer, schedule, childWait)) f.assertParked(parked)

                        f.answer(askAgent, ask)
                        f.cli("schedule", "create", "--agent", "${schedule.agent}", "--delay-seconds", "1",
                            "--description", "durable-schedule-fired").ok()
                        f.cli("agent", "complete", "--agent", "$child").ok()
                        f.woke(exited) { out ->
                            val trigger = out.getValue("triggered").jsonArray.single().jsonObject
                            assertEquals(exitRef, trigger.text("terminal_id"))
                            assertEquals("exited", trigger.text("status"))
                            assertEquals(17, trigger.int("exit_code"))
                        }
                        f.woke(disconnected) { out ->
                            val trigger = out.getValue("triggered").jsonArray.single().jsonObject
                            assertEquals(disconnectRef, trigger.text("terminal_id"))
                            assertEquals("disconnected", trigger.text("status"))
                        }
                        f.woke(answer)
                        f.woke(schedule)
                        f.woke(childWait)
                        assertEquals(1, f.commits(askAgent, "event_ask_user", "blue"))
                        assertEquals(1, f.commits(schedule.agent, "event_schedule", "durable-schedule-fired"))
                        assertEquals(1, f.commits(parent, "event_subagent_completed"))
                        f.woke(deadline) { assertTrue(it.getValue("timed_out").jsonPrimitive.boolean) }
                    }
                }
            }
        }
    }

    test("startup drains a PG outbox row committed before the killed backend could write Redis") {
        T21bBackendFixture().use { f ->
            f.environment("outbox-env").running { env ->
                ResponsesPeer().use { peer ->
                    val id = f.responses(env, peer)
                    val wait = f.park(peer, id, "outbox-deadline", timeoutEvent(12_000))
                    val admission = "${f.turnKeyPrefix}:{$id}:admission:${wait.group}"
                    f.redis("CLIENT", "PAUSE", "60000", "WRITE")
                    try {
                        eventually("deadline winner with committed PG wakeup, before Redis admission") {
                            true.takeIf { f.outbox(wait) == 1 }
                        }
                        assertEquals("0", f.redis("EXISTS", admission))
                        f.stopBackend()
                        assertEquals(1, f.outbox(wait), "SIGKILL must leave the committed row for the replacement")
                    } finally {
                        f.redis("CLIENT", "UNPAUSE")
                    }
                    f.startBackend()
                    f.woke(wait) { assertTrue(it.getValue("timed_out").jsonPrimitive.boolean) }
                    eventually("outbox acknowledged after restart") { true.takeIf { f.outbox(wait) == 0 } }
                    assertEquals("1", f.redis("EXISTS", admission))
                    assertEquals(2, peer.calls("outbox-deadline"))
                }
            }
        }
    }

    test("agent_stopped does not consume the previous turn's resolved promise at the same cache nonce") {
        T21bBackendFixture().use { f ->
            f.environment("clock-env").running { env ->
                ResponsesPeer().use { peer ->
                    val provider = f.provider(peer)
                    val target = f.responses(env, peer, provider)
                    val listener = f.responses(env, peer, provider)
                    peer.script("stopped-turn-one", final("turn-one-finished"))
                    f.submit(target, "stopped-turn-one")
                    f.finished(target, "turn-one-finished")
                    val firstClock = f.agentValue(target, "turn_clock")
                    val nonce = f.agentValue(target, "cache_nonce")
                    val oldKey = "agent:$target:turn:$firstClock:stopped"
                    eventually("Turn 1 stop promise") {
                        true.takeIf { f.sql("SELECT status FROM event_promises WHERE event_key = '$oldKey'") == "RESOLVED" }
                    }
                    val gate = StreamGate("turn-two-in-flight", "")
                    peer.script("stopped-turn-two", final("turn-two-finished", gate))
                    f.submit(target, "stopped-turn-two")
                    try {
                        assertTrue(gate.started.await(20, TimeUnit.SECONDS))
                        val secondClock = f.agentValue(target, "turn_clock")
                        assertTrue(secondClock > firstClock)
                        assertEquals(nonce, f.agentValue(target, "cache_nonce"))
                        val waiting = f.park(peer, listener, "observe-turn-two", """{"type":"agent_stopped","agent_id":$target}""")
                        assertEquals("agent:$target:turn:$secondClock:stopped", f.sql(
                            "SELECT event_key FROM pending_event_waiters WHERE select_group_id = '${waiting.group}'",
                        ))
                        assertTrue(f.hasLease(target))
                        f.assertParked(waiting)
                        assertEquals(1, peer.calls("observe-turn-two"))
                        gate.release.countDown()
                        f.finished(target, "turn-two-finished")
                        f.woke(waiting) { out ->
                            val trigger = out.getValue("triggered").jsonArray.single().jsonObject
                            assertEquals("agent_stopped", trigger.text("type"))
                            assertEquals(target, trigger.int("agent_id"))
                            assertEquals(nonce.toString(), trigger.text("cache_nonce"))
                        }
                        assertEquals(nonce, f.agentValue(target, "cache_nonce"))
                    } finally {
                        gate.release.countDown()
                    }
                }
            }
        }
    }
}

private const val Question = """{"questions":[{"id":"color","header":"Fixture","question":"Pick a color"}]}"""
private const val Answer = """{"answers":{"color":{"answers":["blue"]}}}"""
private const val Model = "gpt-5.2"

private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
private fun JsonObject.int(key: String) = getValue(key).jsonPrimitive.int

private fun <T : Any> eventually(label: String, seconds: Long = 50, probe: () -> T?): T {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
    do {
        probe()?.let { return it }
        Thread.sleep(100)
    } while (System.nanoTime() < deadline)
    error("Timed out waiting for $label")
}

private class FixtureEnvironment(private val fixture: T21bBackendFixture, val id: String) {
    private val token = fixture.issueToken("agent", id)
    private var process: Process? = null

    fun start() {
        check(process == null)
        process = fixture.startCli(
            "daemon", "run", "--backend-url", fixture.baseUrl, "--env-id", id, "--name", id,
            "--token", token, "--allow-insecure-local", "--reconnect-delay-ms", "200",
            pathPrefix = fixture.kodexPath(),
        )
        eventually("environment $id to connect") {
            check(process?.isAlive == true) { "Environment daemon $id exited early" }
            true.takeIf { fixture.online(id) }
        }
    }

    fun stop() {
        val child = process ?: return
        process = null
        child.destroy()
        if (!child.waitFor(8, TimeUnit.SECONDS)) {
            child.destroyForcibly()
            check(child.waitFor(5, TimeUnit.SECONDS)) { "Could not reap environment daemon $id" }
        }
    }

    fun <T> running(block: (FixtureEnvironment) -> T): T = try {
        start()
        block(this)
    } finally {
        stop()
    }
}

private fun T21bBackendFixture.environment(id: String) = FixtureEnvironment(this, id)

private fun T21bBackendFixture.kodexPath(): Path {
    val bin = scratch.resolve("fixture-bin")
    val link = bin.resolve("kodex")
    if (Files.isExecutable(link)) return bin
    val cli = System.getenv("KODEX_T21B_CLI")?.let { Path.of(it).toAbsolutePath() }
        ?: generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.exists(it.resolve("settings.gradle.kts")) }
            .resolve("app/cli/build/bin/macosArm64/releaseExecutable/kodex-cli.kexe")
    check(Files.isExecutable(cli)) { "Cannot find the fixture CLI at $cli" }
    Files.createDirectories(bin)
    Files.createSymbolicLink(link, cli)
    return bin
}

private fun T21bBackendFixture.online(id: String): Boolean =
    Json.parseToJsonElement(cli("environment", "list", timeoutSeconds = 8).ok()).jsonArray.any {
        val row = it.jsonObject
        row["env_name"] == JsonPrimitive(id) && row.text("status").equals("online", ignoreCase = true)
    }

private fun T21bBackendFixture.provider(peer: ResponsesPeer) =
    json(cli("provider", "add-codex-api", "--label", "T21b Responses", "--base-url", peer.url,
        "--api-key", "test-loopback", "--compaction", "disabled", "--custom-model", "$Model:128000").ok()).text("id")

private fun T21bBackendFixture.responses(env: FixtureEnvironment, peer: ResponsesPeer, provider: String = provider(peer)) =
    session(env, "--provider", provider, "--model", Model)

private fun T21bBackendFixture.session(env: FixtureEnvironment, vararg runner: String): Int =
    json(cli("session", "spawn", "--cwd", "${env.id}:$scratch",
        "--request-user-input-mode", "ask_user", *runner).ok()).getValue("result").jsonObject.int("root_agent_id")

private fun T21bBackendFixture.submit(id: Int, text: String) {
    cli("agent", "submit", "--agent", "$id", "--message", text).ok()
}

private fun T21bBackendFixture.asks(id: Int): List<JsonObject> =
    Json.parseToJsonElement(cli("ask", "list", "--agent", "$id", timeoutSeconds = 8).ok()).jsonArray.map { it.jsonObject }

private fun T21bBackendFixture.answer(id: Int, ask: JsonObject) {
    cli("ask", "answer", "--agent", "$id", ask.int("ask_id").toString(), "--stdin", stdin = Answer).ok()
}

private fun T21bBackendFixture.state(id: Int): String {
    val head = request("GET", "/api/agents/$id/history/head")
    assertEquals(200, head.statusCode(), head.body())
    val value = json(head.body())
    val snapshot = request("GET",
        "/api/agents/$id/history/state?revertClock=${value.text("revertClock")}&commitIndex=${value.int("headIndex")}")
    assertEquals(200, snapshot.statusCode(), snapshot.body())
    return json(snapshot.body()).text("type")
}

private fun T21bBackendFixture.turn(id: Int) = redis("GET", "$turnKeyPrefix:{$id}:turn")
private fun T21bBackendFixture.hasLease(id: Int) = redis("EXISTS", "$turnKeyPrefix:{$id}:turn") == "1"

private fun T21bBackendFixture.liveOutput(id: Int, stream: JsonObject, fragment: String): Boolean {
    val cursor = buildJsonObject {
        put("epoch", stream.getValue("revertClock"))
        put("turnClock", stream.getValue("turnClock"))
        put("flowId", stream.getValue("flowId"))
        put("offset", "0")
    }
    val req = requestBuilder("/api/agents/$id/streaming-content")
        .timeout(java.time.Duration.ofSeconds(8))
        .header("Accept", "text/event-stream").header("Content-Type", "application/json")
        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(cursor.toString())).build()
    val response = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofLines())
    response.body().use { lines ->
        assertEquals(200, response.statusCode())
        val worker = Executors.newSingleThreadExecutor()
        try {
            return worker.submit(Callable { lines.anyMatch { fragment.trimEnd() in it } }).get(8, TimeUnit.SECONDS)
        } finally {
            worker.shutdownNow()
        }
    }
}

private fun T21bBackendFixture.commits(id: Int, type: String, marker: String = ""): Int =
    sql("SELECT count(*) FROM agent_commits WHERE agent_id = $id AND type = '$type' " +
        "AND strpos(payload_json, '${marker.replace("'", "''")}') > 0").toInt()

private fun T21bBackendFixture.finished(id: Int, marker: String) {
    eventually("agent $id to commit '$marker' and release its Redis lease") {
        true.takeIf { commits(id, "assistant_message_final", marker) > 0 && !hasLease(id) }
    }
    assertEquals(1, commits(id, "assistant_message_final", marker))
}

private fun T21bBackendFixture.agentValue(id: Int, field: String) =
    sql("SELECT $field FROM agents WHERE agent_id = $id").toLong()

private data class Parked(val agent: Int, val call: String, val group: UUID, val final: String)

private fun terminalEvent(ref: String) = """{"type":"terminal_exited","terminal_id":${JsonPrimitive(ref)}}"""
private fun timeoutEvent(ms: Long) = """{"type":"timeout","duration_ms":$ms}"""
private fun T21bBackendFixture.terminal(env: FixtureEnvironment, command: String): String =
    json(cli("terminal", "spawn", "--env", env.id, "--cwd", scratch.toString(), "--yield-ms", "50",
        "--no-tty", "--no-login", "--ttl", "180", command).ok()).also {
        assertEquals("running", it.text("status"))
    }.text("ref")

private fun T21bBackendFixture.park(peer: ResponsesPeer, id: Int, prompt: String, event: String): Parked {
    val call = "$prompt-call"
    val marker = "$prompt-woke"
    peer.script(prompt, tool("await_event", call, json("""{"name":"Fixture wait","events":[$event]}""")), final(marker))
    submit(id, prompt)
    val group = eventually("agent $id select $call and park without a Redis lease") {
        sql("SELECT select_group_id FROM await_select_groups WHERE agent_id = $id " +
            "AND pending_call_id = '$call' AND status = 'PENDING'").takeIf { it.isNotBlank() && !hasLease(id) }
    }
    return Parked(id, call, UUID.fromString(group), marker).also { assertParked(it) }
}

private fun T21bBackendFixture.assertParked(wait: Parked) {
    assertEquals("PENDING", sql("SELECT status FROM await_select_groups WHERE select_group_id = '${wait.group}'"))
    assertAwaiting(wait)
}

private fun T21bBackendFixture.assertAwaiting(wait: Parked) {
    assertEquals("await_pending", state(wait.agent))
    assertTrue(!hasLease(wait.agent))
    assertEquals(0, commits(wait.agent, "tool_await_event", wait.call))
}

private fun T21bBackendFixture.holdOutbox(vararg waits: Parked) {
    val held = waits.joinToString(", ") { "'${it.group}'" }
    sql("""
        BEGIN;
        ALTER TABLE pg_wakeup_outbox ENABLE ROW LEVEL SECURITY;
        ALTER TABLE pg_wakeup_outbox FORCE ROW LEVEL SECURITY;
        CREATE POLICY t21b_read ON pg_wakeup_outbox FOR SELECT USING (true);
        CREATE POLICY t21b_insert ON pg_wakeup_outbox FOR INSERT WITH CHECK (true);
        CREATE POLICY t21b_delete ON pg_wakeup_outbox FOR DELETE USING (true);
        CREATE POLICY t21b_claim ON pg_wakeup_outbox FOR UPDATE USING (command_id NOT IN ($held));
        COMMIT;
    """.trimIndent())
}

private fun T21bBackendFixture.releaseOutbox() {
    sql("""
        BEGIN;
        ALTER TABLE pg_wakeup_outbox DISABLE ROW LEVEL SECURITY;
        ALTER TABLE pg_wakeup_outbox NO FORCE ROW LEVEL SECURITY;
        DROP POLICY t21b_read ON pg_wakeup_outbox;
        DROP POLICY t21b_insert ON pg_wakeup_outbox;
        DROP POLICY t21b_delete ON pg_wakeup_outbox;
        DROP POLICY t21b_claim ON pg_wakeup_outbox;
        COMMIT;
    """.trimIndent())
}

private fun T21bBackendFixture.outbox(wait: Parked) =
    sql("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = ${wait.agent} AND command_id = '${wait.group}'").toInt()

private fun T21bBackendFixture.woke(wait: Parked, checkResult: (JsonObject) -> Unit = {}) {
    finished(wait.agent, wait.final)
    assertEquals(1, commits(wait.agent, "tool_await_event", wait.call))
    val result = json(sql("SELECT payload_json FROM agent_commits WHERE agent_id = ${wait.agent} " +
        "AND type = 'tool_await_event' AND payload_json::jsonb->>'call_id' = '${wait.call}'"))
        .getValue("result").jsonObject
    assertEquals("output", result.text("type"))
    checkResult(result.getValue("value").jsonObject)
}

private class StreamGate(val prefix: String, val suffix: String) {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
}

private data class Reply(val item: JsonObject, val endTurn: Boolean, val gate: StreamGate? = null)

private fun tool(name: String, id: String, args: JsonObject) = Reply(buildJsonObject {
    put("type", "function_call")
    put("name", name)
    put("id", "item-$id")
    put("call_id", id)
    put("arguments", args.toString())
}, endTurn = false)

private fun final(text: String, gate: StreamGate? = null) = Reply(json("""
    {"type":"message","id":"item-${UUID.randomUUID()}","role":"assistant","phase":"final_answer",
     "content":[{"type":"output_text","text":${JsonPrimitive(text)}}]}
""".trimIndent()), endTurn = true, gate)

/** Wire peer only: the backend still initiates every Responses request and decodes the real SSE protocol. */
private class ResponsesPeer : AutoCloseable {
    private class Script(val replies: List<Reply>) {
        var called = 0
        @Synchronized fun next(): Reply = replies[called++]
        @Synchronized fun count() = called
    }

    private val scripts = ConcurrentHashMap<String, Script>()
    private val pool = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = pool
        createContext("/") { exchange -> serve(exchange) }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"

    fun script(prompt: String, vararg replies: Reply) {
        check(scripts.putIfAbsent(prompt, Script(replies.toList())) == null)
    }

    fun calls(prompt: String) = scripts.getValue(prompt).count()

    private fun serve(exchange: HttpExchange) {
        exchange.use {
            if (exchange.requestURI.path.endsWith("/models")) {
                val bytes = """{"models":[],"data":[]}""".toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.write(bytes)
                return
            }
            if (!exchange.requestURI.path.endsWith("/responses")) {
                exchange.sendResponseHeaders(404, -1)
                return
            }
            val req = json(exchange.requestBody.bufferedReader().readText())
            val inputs = req["input"]?.jsonArray.orEmpty().mapNotNull { it as? JsonObject }
            val key = inputs.asReversed().filter { it["role"] == JsonPrimitive("user") }
                .flatMap { (it["content"] as? kotlinx.serialization.json.JsonArray).orEmpty() }
                .mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.content }
                .firstOrNull { it in scripts.keys }
            val reply = key?.let { scripts.getValue(it).next() } ?: final("Fixture title")
            exchange.responseHeaders.set("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.bufferedWriter().use { out ->
                fun emit(type: String, body: JsonObject) {
                    val data = JsonObject(body + ("type" to JsonPrimitive(type)))
                    out.write("event: $type\ndata: $data\n\n")
                    out.flush()
                }
                fun delta(text: String) = emit("response.output_text.delta", buildJsonObject {
                    put("item_id", reply.item.text("id"))
                    put("output_index", 0)
                    put("content_index", 0)
                    put("delta", text)
                })
                reply.gate?.let { gate ->
                    emit("response.output_item.added", buildJsonObject {
                        put("output_index", 0)
                        put("item", JsonObject(reply.item + ("content" to Json.parseToJsonElement("[]"))))
                    })
                    delta(gate.prefix)
                    gate.started.countDown()
                    check(gate.release.await(40, TimeUnit.SECONDS)) { "Test did not release Responses stream" }
                    if (gate.suffix.isNotEmpty()) delta(gate.suffix)
                }
                emit("response.output_item.done", buildJsonObject {
                    put("output_index", 0)
                    put("item", reply.item)
                })
                emit("response.completed", buildJsonObject {
                    put("response", buildJsonObject {
                        put("id", "resp-${UUID.randomUUID()}")
                        put("end_turn", reply.endTurn)
                        put("status", "completed")
                    })
                })
            }
        }
    }

    override fun close() {
        server.stop(0)
        pool.shutdownNow()
    }
}

/** A controlled ACP stdio process; record inbound cancel notifications before any response. */
private class AcpPeer(private val dir: Path, cli: Path, cliUrl: String) {
    val answer = dir.resolve("acp-answer")
    private val release = dir.resolve("acp-release")
    private val transcript = dir.resolve("acp-wire")
    val executable: Path = dir.resolve("acp-peer").also { path ->
        Files.writeString(path, """
            #!/bin/sh
            exec /usr/bin/env python3 -u '${dir.resolve("acp-peer.py")}'
        """.trimIndent() + "\n")
        check(path.toFile().setExecutable(true))
        Files.writeString(dir.resolve("acp-peer.py"), """
            import json, pathlib, subprocess, sys, threading, time

            root = pathlib.Path(${JsonPrimitive(dir.toString())})
            question = ${JsonPrimitive(Question)}
            cli = ${JsonPrimitive(cli.toString())}
            cli_env = dict(os.environ, KODEX_BACKEND_URL=${JsonPrimitive(cliUrl)})
            lock = threading.Lock()

            def emit(value):
                with lock:
                    print(json.dumps(value), flush=True)

            def reply(request, result):
                emit({"jsonrpc": "2.0", "id": request["id"], "result": result})

            def prompt(request):
                params = request["params"]
                content = " ".join(p.get("text", "") for p in params["prompt"])
                if "acp-sync" in content:
                    result = subprocess.run([cli, "ask", "create", "--stdin", "--wait"],
                                            env=cli_env, input=question, capture_output=True, text=True, timeout=60, check=True)
                    tmp = root / "acp-answer.tmp"
                    tmp.write_text(result.stdout)
                    tmp.replace(root / "acp-answer")
                    deadline = time.monotonic() + 25
                    while not (root / "acp-release").exists() and time.monotonic() < deadline:
                        time.sleep(0.05)
                    if not (root / "acp-release").exists():
                        raise RuntimeError("Test did not release ACP sync prompt")
                    text = "acp-finished"
                elif "User answered ask" in content and "blue" in content:
                    text = "acp-resumed"
                elif "acp-async" in content:
                    subprocess.run([cli, "ask", "create", "--stdin"], env=cli_env, input=question,
                                   capture_output=True, text=True, timeout=20, check=True)
                    text = "acp-asked"
                else:
                    raise RuntimeError("Unexpected ACP prompt: " + content)
                emit({"jsonrpc": "2.0", "method": "session/update",
                      "params": {"sessionId": params["sessionId"], "update": {
                          "sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": text}}}})
                reply(request, {"stopReason": "end_turn"})

            for line in sys.stdin:
                request = json.loads(line)
                with (root / "acp-wire").open("a") as log:
                    log.write(json.dumps(request, ensure_ascii=False) + "\n")
                method = request.get("method")
                if method == "initialize":
                    reply(request, {"protocolVersion": 1, "agentCapabilities": {"loadSession": True}})
                elif method in ("session/new", "session/load", "session/resume"):
                    reply(request, {"sessionId": request["params"].get("sessionId", "t21b-acp-session")})
                elif method == "session/prompt":
                    threading.Thread(target=prompt, args=(request,), daemon=True).start()
                elif method != "session/cancel" and "id" in request:
                    emit({"jsonrpc": "2.0", "id": request["id"], "error": {"code": -32601, "message": "Unsupported fixture method"}})
        """.trimIndent() + "\n")
    }

    fun releaseSync() { Files.createFile(release) }
    fun wire(): List<String> = if (Files.exists(transcript)) Files.readAllLines(transcript) else emptyList()
    fun cancels() = count("session/cancel")
    fun prompts() = count("session/prompt")
    private fun count(method: String) = wire().count { json(it)["method"] == JsonPrimitive(method) }
}
