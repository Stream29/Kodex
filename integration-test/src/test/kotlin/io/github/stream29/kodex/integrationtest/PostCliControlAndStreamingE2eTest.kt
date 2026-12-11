package io.github.stream29.kodex.integrationtest

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.readText
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

val PostCliControlAndStreamingE2eTest by testSuite {
    test("durable controls deduplicate, issue entity receipts, and reject stale generations") {
        T21bBackendFixture().use { f ->
            Group3Peer().use { peer ->
                f.withGroup3Daemon { cwd, binary ->
                    val provider = f.addGroup3Provider(peer)
                    f.checkControlAdmissionAndEntities(peer, cwd, provider, binary)
                    f.checkRevert(peer, cwd, provider)
                    f.checkStaleWriter(peer, cwd, provider)
                }
            }
        }
    }

    test(
        "all four production CLI streams reconnect without recreating their operations; image bytes round-trip",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 8.minutes),
    ) {
        T21bBackendFixture().use { f ->
            Group3Peer().use { peer ->
                f.withGroup3Daemon { cwd, _ ->
                    val provider = f.addGroup3Provider(peer)
                    val agent = f.spawnGroup3Root(cwd, provider)
                    // OAuth has a five-minute production segment. Start it before the three shorter cases.
                    val oauth = f.beginCliSegment(
                        "mcp", "add", "t21b-oauth", "--oauth", "--url", "${peer.url}/mcp",
                        "--client-id", "t21b-client", "--authorization-endpoint", "${peer.url}/authorize",
                        "--token-endpoint", "${peer.url}/oauth-token",
                        "--redirect-uri", "${f.baseUrl}/oauth/mcp/callback",
                    )
                    try {
                        f.checkWaitAndTerminalReconnect(agent, cwd)
                        f.checkImage(peer, provider)
                        f.checkOAuthReconnect(peer, oauth)
                    } finally {
                        oauth.cancel(true)
                    }
                }
            }
        }
    }
}

private const val Group3Environment = "t21b-control"
private const val Group3Model = "gpt-5.2"
private const val Group3Question = """{"questions":[{"id":"group3","header":"Continue","question":"Continue the stream?"}]}"""
private const val Group3Answer = """{"answers":{"group3":{"answers":["yes"]}}}"""

private fun T21bBackendFixture.checkControlAdmissionAndEntities(
    peer: Group3Peer,
    cwd: String,
    provider: String,
    binary: String,
) {
    val parent = spawnGroup3Root(cwd, provider)
    val epoch = head(parent).field("revertClock")
    val prompt = "t21b-one-steer"
    val id = UUID.randomUUID().toString()
    val receiptPath = scratch.resolve("child-receipt.json")
    val receiptCommand = "KODEX_BACKEND_URL=${baseUrl}/api ${shellArgument(binary)} agent spawn --name t21b-child " +
        "--message t21b-child-input > ${shellArgument(receiptPath.toString())}"
    val gate = peer.hold(prompt) {
        group3ToolReply("exec_command", """{"cmd":${JsonPrimitive(receiptCommand)},"name":"Spawn child","yield_time_ms":10000}""")
    }
    try {
        val first = submit(parent, id, epoch, prompt)
        assertEquals(id, first.field("commandId"))
        gate.entered.get(30, TimeUnit.SECONDS)
        assertEquals(first, submit(parent, id, epoch, prompt))
        val conflict = request("POST", "/api/agents/$parent/messages", steerBody(id, epoch, "t21b-conflicting-steer"))
        assertEquals(409, conflict.statusCode(), conflict.body())
        assertEquals("CONTROL_PAYLOAD_CONFLICT", conflict.body().objectJson().field("code"))
        gate.release.complete(Unit)
        eventuallyGroup3("real exec_command agent spawn receipt") {
            Files.isRegularFile(receiptPath) && receiptPath.readText().trimEnd().endsWith("}")
        }
        val childReceipt = receiptPath.readText().objectJson().receipt()
        val child = childReceipt.field("agent_id").toInt()
        assertEquals(parent, childReceipt.field("parent_agent_id").toInt())
        assertEquals(parent, childReceipt.field("root_agent_id").toInt())
        assertEquals("true", childReceipt.field("submitted"))
        eventuallyGroup3("child initial message and both turns settle") {
            commitCount(child, "t21b-child-input") == 1 && turnIdle(child) && turnIdle(parent)
        }
        assertEquals(first, submit(parent, id, epoch, prompt), "A retired lease must not reset command deduplication")
        assertEquals("1", sql("SELECT count(*) FROM agents WHERE parent_agent_id=$parent"))
        assertEquals("1", sql("SELECT count(*) FROM agents WHERE agent_id=$child AND root_agent_id=$parent"))
        assertEquals(1, commitCount(parent, prompt, "user_message"))
        assertEquals(0, commitCount(parent, "t21b-conflicting-steer", "user_message"))
        assertEquals("1", sql("SELECT count(*) FROM agent_commits WHERE agent_id=$parent AND type='event_subagent_created'"))

        val complete = postCliText("agent", "complete", "--agent", "$child").receipt()
        assertEquals("$child", complete.field("agent_id"))
        assertEquals("true", complete.field("completed"))
        // The receipt is synchronous: the completion row must already be visible.
        assertEquals("true", sql("SELECT completed::text FROM agents WHERE agent_id=$child"))
        eventuallyGroup3("exactly one child-completion notice reaches the parent") {
            sql("SELECT count(*) FROM agent_commits WHERE agent_id=$parent AND type='event_subagent_completed'") == "1" &&
                turnIdle(parent)
        }

        val rootCount = sql("SELECT count(*) FROM sessions").toInt()
        val fork = postCliText("agent", "fork", "--agent", "$parent").receipt().field("root_agent_id").toInt()
        assertNotEquals(parent, fork)
        assertEquals(rootCount + 1, sql("SELECT count(*) FROM sessions").toInt())
        assertEquals("1", sql("SELECT count(*) FROM agents WHERE agent_id=$fork AND root_agent_id=$fork AND parent_agent_id IS NULL"))
        assertEquals(1, commitCount(fork, prompt, "user_message"))
    } finally {
        gate.release.complete(Unit)
    }
}

private fun T21bBackendFixture.checkRevert(peer: Group3Peer, cwd: String, provider: String) {
    val agent = spawnGroup3Root(cwd, provider)
    val initial = head(agent)
    val epoch = initial.field("revertClock")
    val awaitPrompt = "t21b-park-for-revert"
    peer.replyOnce(awaitPrompt) {
        group3ToolReply("await_event", """{"name":"Park for revert","events":[{"type":"user_message"}]}""")
    }
    submit(agent, UUID.randomUUID().toString(), epoch, awaitPrompt)
    eventuallyGroup3("AwaitPending has a durable waiter and releases the turn") {
        sql("SELECT count(*) FROM await_select_groups WHERE agent_id=$agent AND status='PENDING'") == "1" && turnIdle(agent)
    }
    val group = sql("SELECT select_group_id FROM await_select_groups WHERE agent_id=$agent AND status='PENDING'")
    assertEquals("1", sql("SELECT count(*) FROM pending_event_waiters WHERE select_group_id='$group'"))

    // Hold the real worker in beginTurn's PostgreSQL UPDATE. Ordinary MVCC reads still let both
    // HTTP requests admit controls normally, but the not-yet-started turn cannot dequeue either.
    val barrier = "t21b-revert-$agent"
    val lock = CompletableFuture.supplyAsync {
        sqlResult(
            "SET application_name='$barrier'; BEGIN; " +
                "SELECT agent_id FROM agents WHERE agent_id=$agent FOR NO KEY UPDATE; SELECT pg_sleep(60);",
        )
    }
    val revertId = UUID.randomUUID().toString()
    val oldId = UUID.randomUUID().toString()
    try {
        eventuallyGroup3("PostgreSQL lock barrier is held") {
            sql("SELECT count(*) FROM pg_stat_activity WHERE application_name='$barrier' AND wait_event='PgSleep'") == "1"
        }
        val revert = """{"commandId":"$revertId","targetEpoch":"$epoch","untilExclusive":${initial.field("headIndex").toInt() + 1}}"""
        assertEquals(revertId, control(agent, "/history/revert", revert).field("commandId"))
        assertEquals(oldId, submit(agent, oldId, epoch, "t21b-obsolete-steer").field("commandId"))
        val queued = redis("LRANGE", "$turnKeyPrefix:{$agent}:controls", "0", "-1").lineSequence()
            .filter(String::isNotBlank).map { it.objectJson().field("commandId") }.toList()
        assertEquals(listOf(revertId, oldId), queued)
    } finally {
        sql("SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE application_name='$barrier'")
        assertNotEquals(0, lock.get(40, TimeUnit.SECONDS).exitCode, "The lock barrier must release by cancellation")
    }
    eventuallyGroup3("Revert advances the clock, prunes the old Redis queue and cancels the PG group") {
        head(agent).field("revertClock").toLong() == epoch.toLong() + 1 &&
            sql("SELECT status FROM await_select_groups WHERE select_group_id='$group'") == "CANCELLED" &&
            redis("LLEN", "$turnKeyPrefix:{$agent}:controls") == "0" && turnIdle(agent)
    }
    assertEquals(initial.field("headIndex"), head(agent).field("headIndex"))
    assertEquals("0", sql("SELECT count(*) FROM pending_event_waiters WHERE select_group_id='$group'"))
    assertEquals(0, commitCount(agent, "t21b-obsolete-steer", "user_message"))
}

private fun T21bBackendFixture.checkStaleWriter(peer: Group3Peer, cwd: String, provider: String) {
    val agent = spawnGroup3Root(cwd, provider)
    val epoch = head(agent).field("revertClock")
    val staleOutput = "t21b-stale-writer-must-not-commit"
    val gate = peer.hold("t21b-stale-writer-input") { group3AssistantReply(staleOutput) }
    try {
        submit(agent, UUID.randomUUID().toString(), epoch, "t21b-stale-writer-input")
        gate.entered.get(30, TimeUnit.SECONDS)
        val oldTurn = sql("SELECT turn_clock FROM agents WHERE agent_id=$agent").toLong()
        val preFenceLease = redis("GET", "$turnKeyPrefix:{$agent}:turn").objectJson().field("leaseId")
        // Fault injection: publish a newer *PG* clock while keeping the original process, lease,
        // revert generation, history and provider HTTP connection live. No fake writer is used.
        assertEquals((oldTurn + 1).toString(), sql(
            "UPDATE agents SET turn_clock=turn_clock+1 WHERE agent_id=$agent RETURNING turn_clock",
        ))
        assertEquals(preFenceLease, redis("GET", "$turnKeyPrefix:{$agent}:turn").objectJson().field("leaseId"))
        assertEquals(epoch, head(agent).field("revertClock"))
        gate.release.complete(Unit)
        eventuallyGroup3("old provider writer observes the production PG frontier mismatch") {
            scratch.resolve("backend.log").readText().contains("Main-track frontier mismatch: expected turn $oldTurn,")
        }
        assertEquals(0, commitCount(agent, staleOutput))
        submit(agent, UUID.randomUUID().toString(), epoch, "t21b-fresh-writer-input")
        eventuallyGroup3("a new turn commits on the newer clock") {
            sql("SELECT turn_clock FROM agents WHERE agent_id=$agent").toLong() > oldTurn + 1 &&
                commitCount(agent, "t21b-fresh-writer-input", "user_message") == 1 && turnIdle(agent)
        }
        assertEquals(0, commitCount(agent, staleOutput))
    } finally {
        gate.release.complete(Unit)
    }
}

private fun T21bBackendFixture.checkWaitAndTerminalReconnect(agent: Int, cwd: String) {
    val terminal = postCliText(
        "terminal", "spawn", "--env", Group3Environment, "--cwd", cwd, "--no-tty", "--no-login",
        "--yield-ms", "1000", "--ttl", "240", "printf 'pre-\\303\\251\\n'; read -r line; printf 'post-%s\\n' \"\$line\"",
    ).field("ref")
    val event = beginCliSegment("event", "await", "--json", """{"events":[{"type":"timeout","duration_ms":108000}]}""")
    val ask = beginCliSegment("ask", "create", "--wait", "--agent", "$agent", "--json", Group3Question)
    val follow = beginCliSegment("terminal", "read", "--follow", terminal)
    try {
        eventuallyGroup3("event wait registers one deadline") {
            sql("SELECT count(*) FROM await_select_groups WHERE agent_id IS NULL AND timeout_at IS NOT NULL") == "1"
        }
        val group = sql("SELECT select_group_id FROM await_select_groups WHERE agent_id IS NULL AND timeout_at IS NOT NULL")
        val deadline = sql("SELECT timeout_at FROM await_select_groups WHERE select_group_id='$group'")
        val eventCut = event.awaitSegment()
        assertEquals(listOf("event", "await", "--resume-group", group), eventCut.resumeArgs())
        assertTrue(eventCut.last().data.field("remaining_ms").toLong() in 1L until 108_000L)
        val eventEnd = beginCliSegment(*eventCut.resumeArgs().toTypedArray()).awaitSegment()
        val eventReceipt = eventEnd.stdout().objectJson()
        assertEquals("true", eventReceipt.field("timed_out"))
        assertTrue(eventReceipt.getValue("triggered").jsonArray.isEmpty())
        assertEquals("1", sql("SELECT count(*) FROM await_select_groups WHERE agent_id IS NULL AND timeout_at IS NOT NULL"))
        assertEquals(deadline, sql("SELECT timeout_at FROM await_select_groups WHERE select_group_id='$group'"))
        assertEquals("WON", sql("SELECT status FROM await_select_groups WHERE select_group_id='$group'"))

        val askCut = ask.awaitSegment()
        val question = postCliJson("ask", "list", "--agent", "$agent").jsonArray.single().jsonObject
        val askId = question.field("ask_id")
        assertEquals(listOf("ask", "wait", "--agent", "$agent", "--ask", askId), askCut.resumeArgs())
        val pendingWaiter = sql("SELECT select_group_id FROM pending_event_waiters WHERE event_key='ask_user:$agent:$askId:answered'")
        assertEquals(1, pendingWaiter.lineSequence().count { it.isNotBlank() })
        val answer = postCliText("ask", "answer", "--agent", "$agent", askId, "--json", Group3Answer).receipt()
        assertEquals("true", answer.field("accepted"))
        eventuallyGroup3("the original ask is answered and its production waiter resolves") {
            sql("SELECT status FROM await_select_groups WHERE select_group_id='$pendingWaiter'") == "WON"
        }
        val askEnd = beginCliSegment(*askCut.resumeArgs().toTypedArray()).awaitSegment()
        assertEquals(Group3Answer.objectJson(), askEnd.stdout().objectJson())
        assertEquals(askId, postCliJson("ask", "list", "--agent", "$agent").jsonArray.single().jsonObject.field("ask_id"))

        val terminalCut = follow.awaitSegment()
        val prefix = "pre-é\n"
        val cursor = prefix.toByteArray().size
        assertEquals(prefix, terminalCut.terminalText(terminal))
        assertEquals(listOf("terminal", "read", "--follow", "--offset", "$cursor", terminal), terminalCut.resumeArgs())
        postCliText("terminal", "write", terminal, "tail\n", "--eof")
        val terminalEnd = nativeGroup3Cli(*terminalCut.resumeArgs().toTypedArray()).ok()
            .lineSequence().filter(String::isNotBlank).map(String::objectJson).toList()
        assertEquals("post-tail\n", terminalEnd.joinToString("") { it["text"]?.jsonPrimitive?.content.orEmpty() })
        assertEquals("$cursor", terminalEnd.first().field("offset"))
        assertEquals(terminal, terminalEnd.last().field("ref"))
        assertEquals("exited", terminalEnd.last().field("status"))
        assertEquals("0", terminalEnd.last().field("exitCode"))
        assertEquals(terminal, postCliJson("terminal", "list", "--env", Group3Environment).jsonArray.single().jsonObject.field("ref"))
    } finally {
        listOf(event, ask, follow).forEach { it.cancel(true) }
        runCatching { postCliText("terminal", "kill", terminal) }
    }
}

private fun T21bBackendFixture.checkOAuthReconnect(
    peer: Group3Peer,
    initial: CompletableFuture<HttpResponse<String>>,
) {
    val cut = initial.awaitSegment()
    val args = cut.resumeArgs()
    val attempt = args.last()
    assertEquals(listOf("mcp", "add", "t21b-oauth", "--oauth", "--resume-attempt", attempt), args)
    val entries = redis("--scan", "--pattern", "kodex:oauth-attempt:v1:*:attempt:*").lines().filter(String::isNotBlank)
    assertEquals(1, entries.size)
    assertTrue(entries.single().endsWith(":$attempt"))
    val challenge = cut.single { it.event == "stderr" }.data.field("text")
    val authorization = URI.create(challenge.substringAfter("Open ").substringBefore(" to complete"))
    assertEquals("${peer.url}/authorize", authorization.toString().substringBefore('?'))
    val parameters = authorization.rawQuery.split('&').associate { param ->
        param.substringBefore('=') to URLDecoder.decode(param.substringAfter('='), StandardCharsets.UTF_8)
    }
    val resume = beginCliSegment(*args.toTypedArray())
    try {
        assertEquals(200, request(
            "GET", "/oauth/mcp/callback?code=t21b-code&state=${URLEncoder.encode(parameters.getValue("state"), StandardCharsets.UTF_8)}",
            token = null,
        ).statusCode())
        val end = resume.awaitSegment()
        val result = end.stdout().objectJson()
        assertEquals("t21b-oauth", result.field("name"))
        assertEquals("true", result.field("oauth_enabled"))
        assertEquals(1, peer.oauthChallenges.get(), "A reconnect must not prepare authorization again")
        assertEquals(1, peer.tokenExchanges.get(), "The original callback must exchange its code exactly once")
        assertEquals(entries, redis("--scan", "--pattern", "kodex:oauth-attempt:v1:*:attempt:*").lines().filter(String::isNotBlank))
    } finally {
        resume.cancel(true)
    }
}

private fun T21bBackendFixture.checkImage(peer: Group3Peer, provider: String) {
    postCliText("provider", "routing", "--image", provider)
    val file = Files.write(scratch.resolve("t21b-reference.png"), peer.inputPng)
    val output = nativeGroup3Cli("image", "-p", "t21b edit reference", "-i", file.toString()).ok().trim()
    val saved = Path.of(output).toRealPath()
    assertTrue(saved.startsWith(scratch.toRealPath().resolve("media/generated/global")), output)
    assertNotEquals(file.toRealPath(), saved)
    assertTrue(saved.fileName.toString().endsWith("-image.png"), output)
    assertContentEquals(peer.outputPng, Files.readAllBytes(saved))
    val upload = assertNotNull(peer.imageUploads.poll(10, TimeUnit.SECONDS), "No production image edit request received")
    assertEquals("application/json", upload.contentType.substringBefore(';'))
    val body = upload.body.decodeToString()
    val edit = body.objectJson()
    val attachment = edit.getValue("images").jsonArray.single().jsonObject.field("image_url")
    assertTrue(attachment.startsWith("data:image/png;base64,"))
    assertContentEquals(peer.inputPng, Base64.getDecoder().decode(attachment.substringAfter(',')))
    assertEquals("t21b edit reference", edit.field("prompt"))
    assertFalse(file.toString() in body, "The upstream must not see the client's source path")
    assertTrue(peer.imageUploads.isEmpty(), "Image edit must not be replayed")
}

private fun T21bBackendFixture.withGroup3Daemon(block: (cwd: String, binary: String) -> Unit) {
    val environmentId = UUID.randomUUID().toString()
    val token = issueToken("agent", environmentId)
    val cwd = Files.createDirectory(scratch.resolve("group3-workspace")).toString()
    val daemon = startCli(
        "daemon", "run", "--backend-url", baseUrl, "--token", token, "--env-id", environmentId,
        "--name", Group3Environment, "--allow-insecure-local",
    )
    try {
        eventuallyGroup3("the real fixture execution environment registers") {
            assertTrue(daemon.isAlive, "Environment daemon exited before registering")
            postCliJson("environment", "list").jsonArray.any {
                it.jsonObject["env_name"]?.jsonPrimitive?.content == Group3Environment &&
                    it.jsonObject.field("status") == "online"
            }
        }
        block(cwd, daemon.toHandle().info().command().orElseThrow())
    } finally {
        daemon.destroy()
        if (!daemon.waitFor(5, TimeUnit.SECONDS)) {
            daemon.destroyForcibly()
            assertTrue(daemon.waitFor(5, TimeUnit.SECONDS), "Fixture daemon could not be reaped")
        }
    }
}

private fun shellArgument(value: String): String = "'" + value.replace("'", "'\\''") + "'"

private fun T21bBackendFixture.addGroup3Provider(peer: Group3Peer): String = postCliText(
    "provider", "add-codex-api", "--label", "T21b fixture", "--base-url", "${peer.url}/v1",
    "--api-key", "t21b-test-key", "--capability", "llm", "--capability", "image", "--custom-model", Group3Model,
).field("id")

private fun T21bBackendFixture.spawnGroup3Root(cwd: String, provider: String): Int = postCliText(
    "session", "spawn", "--cwd", "$Group3Environment:$cwd", "--provider", provider, "--model", Group3Model,
    "--request-user-input-mode", "ask_user",
).receipt().field("root_agent_id").toInt()

private fun T21bBackendFixture.head(agent: Int): JsonObject =
    request("GET", "/api/agents/$agent/history/head").expect(200).objectJson()

private fun T21bBackendFixture.submit(agent: Int, id: String, epoch: String, input: String): JsonObject =
    control(agent, "/messages", steerBody(id, epoch, input))

private fun steerBody(id: String, epoch: String, input: String): String =
    """{"commandId":"$id","targetEpoch":"$epoch","content":[{"type":"input_text","text":${JsonPrimitive(input)}}]}"""

private fun T21bBackendFixture.control(agent: Int, path: String, body: String): JsonObject =
    request("POST", "/api/agents/$agent$path", body).expect(202).objectJson()

private fun HttpResponse<String>.expect(status: Int): String {
    assertEquals(status, statusCode(), body())
    return body()
}

private fun T21bBackendFixture.commitCount(agent: Int, marker: String, type: String? = null): Int {
    val kind = if (type == null) "" else " AND type='$type'"
    return sql("SELECT count(*) FROM agent_commits WHERE agent_id=$agent$kind AND strpos(payload_json, '$marker') > 0").toInt()
}

private fun T21bBackendFixture.turnIdle(agent: Int): Boolean =
    redis("EXISTS", "$turnKeyPrefix:{$agent}:turn") == "0"

private fun T21bBackendFixture.nativeGroup3Cli(vararg args: String): T21bCliResult =
    cli(*args, env = mapOf("KODEX_BACKEND_URL" to "$baseUrl/api"))

private fun T21bBackendFixture.postCliJson(vararg args: String) = request(
    "POST", "/api/cli", cliBody(args),
).let {
    assertEquals("0", it.headers().firstValue("X-Kodex-Cli-Exit-Code").orElse(null), it.body())
    Json.parseToJsonElement(it.expect(200))
}

private fun T21bBackendFixture.postCliText(vararg args: String): JsonObject = postCliJson(*args).jsonObject

private fun T21bBackendFixture.beginCliSegment(vararg args: String): CompletableFuture<HttpResponse<String>> =
    client.sendAsync(
        requestBuilder("/api/cli").timeout(Duration.ofMinutes(6)).header("Content-Type", "application/json")
            .header("Accept", "text/event-stream").POST(HttpRequest.BodyPublishers.ofString(cliBody(args))).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

private fun cliBody(args: Array<out String>) = buildJsonObject {
    put("args", JsonArray(args.map(::JsonPrimitive)))
    put("tty", false)
}.toString()

private fun String.objectJson(): JsonObject = Json.parseToJsonElement(this).jsonObject
private fun JsonObject.field(name: String): String = getValue(name).jsonPrimitive.content

private fun JsonObject.receipt(): JsonObject {
    assertTrue(getValue("ok").jsonPrimitive.boolean, toString())
    return getValue("result").jsonObject
}

private data class Group3Frame(val event: String, val data: JsonObject)

private fun CompletableFuture<HttpResponse<String>>.awaitSegment(): List<Group3Frame> {
    val response = get(6, TimeUnit.MINUTES)
    val body = response.expect(200)
    assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"), body)
    val frames = body.replace("\r\n", "\n").split("\n\n").filter(String::isNotBlank).map { frame ->
        val lines = frame.lines().filterNot { it.startsWith(':') }
        Group3Frame(
            lines.single { it.startsWith("event: ") }.removePrefix("event: "),
            lines.single { it.startsWith("data: ") }.removePrefix("data: ").objectJson(),
        )
    }
    assertTrue(frames.isNotEmpty(), "SSE closed without an authoritative terminal frame")
    assertEquals(listOf(frames.last()), frames.filter { it.event == "reconnect" || it.event == "exit" }, body)
    return frames
}

private fun List<Group3Frame>.resumeArgs(): List<String> {
    assertEquals("reconnect", last().event, toString())
    return last().data.getValue("resume_args").jsonArray.map { it.jsonPrimitive.content }
}

private fun List<Group3Frame>.stdout(): String {
    assertEquals("exit", last().event, toString())
    assertEquals(0, last().data.getValue("code").jsonPrimitive.int, toString())
    return filter { it.event == "stdout" }.joinToString("") { it.data.field("text") }
}

private fun List<Group3Frame>.terminalText(ref: String): String = filter { it.event == "stdout" }
    .joinToString("") {
        val chunk = it.data.field("text").objectJson()
        assertEquals(ref, chunk.field("ref"))
        chunk["text"]?.jsonPrimitive?.content.orEmpty()
    }

private fun eventuallyGroup3(description: String, predicate: () -> Boolean) {
    val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(35)
    do {
        if (predicate()) return
        Thread.sleep(100)
    } while (System.nanoTime() < limit)
    error("Timed out waiting for $description")
}

private data class Group3Upload(val contentType: String, val body: ByteArray)

private class Group3ProviderGate {
    val entered = CompletableFuture<Unit>()
    val release = CompletableFuture<Unit>()
}

/** Only the external HTTP peers are scripted; Kodex, the CLI, the daemon, PG and Redis are real. */
private class Group3Peer : AutoCloseable {
    private data class Plan(val marker: String, val response: () -> String)

    private val plan = AtomicReference<Plan?>()
    private val executor = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val url = "http://127.0.0.1:${server.address.port}"
    val oauthChallenges = AtomicInteger()
    val tokenExchanges = AtomicInteger()
    val imageUploads = LinkedBlockingQueue<Group3Upload>()
    val inputPng = onePixelPng(0xff33_66cc.toInt())
    val outputPng = onePixelPng(0xffcc_6633.toInt())

    init {
        server.executor = executor
        server.createContext("/") { call ->
            call.use {
                try {
                    val body = call.requestBody.readBytes()
                    when (call.requestURI.path) {
                        "/v1/models" -> call.reply(200, """{"object":"list","data":[{"id":"$Group3Model"}]}""")
                        "/v1/responses" -> {
                            val request = body.decodeToString()
                            val pending = plan.get()
                            val response = if (pending != null && pending.marker in request &&
                                plan.compareAndSet(pending, null)
                            ) pending.response() else group3AssistantReply("t21b-fixture-finished")
                            call.reply(200, response, "text/event-stream")
                        }
                        "/v1/images/edits" -> {
                            imageUploads.add(Group3Upload(call.requestHeaders.getFirst("Content-Type").orEmpty(), body))
                            call.reply(200, """{"created":1,"data":[{"b64_json":"${Base64.getEncoder().encodeToString(outputPng)}"}]}""")
                        }
                        "/mcp" -> if (call.requestHeaders.getFirst("Authorization") == null) {
                            oauthChallenges.incrementAndGet()
                            call.responseHeaders.set("WWW-Authenticate", "Bearer realm=\"t21b\"")
                            call.reply(401, "{}")
                        } else {
                            call.reply(200, """{"jsonrpc":"2.0","id":0,"result":{"protocolVersion":"2025-03-26","capabilities":{},"serverInfo":{"name":"t21b","version":"1"}}}""")
                        }
                        "/oauth-token" -> {
                            if ("code=t21b-code" !in body.decodeToString()) {
                                call.reply(400, """{"error":"invalid_grant"}""")
                            } else {
                                tokenExchanges.incrementAndGet()
                                call.reply(200, """{"access_token":"t21b-access","token_type":"Bearer","expires_in":3600}""")
                            }
                        }
                        else -> call.reply(404, "{}")
                    }
                } catch (failure: Exception) {
                    runCatching { call.reply(500, JsonPrimitive(failure.javaClass.simpleName).toString()) }
                }
            }
        }
        server.start()
    }

    fun replyOnce(marker: String, response: () -> String) {
        check(plan.compareAndSet(null, Plan(marker, response))) { "Previous provider response was not consumed" }
    }

    fun hold(marker: String, response: () -> String): Group3ProviderGate = Group3ProviderGate().also { gate ->
        replyOnce(marker) {
            gate.entered.complete(Unit)
            gate.release.get(60, TimeUnit.SECONDS)
            response()
        }
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
        check(executor.awaitTermination(5, TimeUnit.SECONDS)) { "Fixture upstream connections did not exit" }
    }
}

private fun HttpExchange.reply(status: Int, body: String, type: String = "application/json") {
    val bytes = body.toByteArray()
    responseHeaders.set("Content-Type", type)
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

private fun onePixelPng(color: Int): ByteArray {
    val image = java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB)
    image.setRGB(0, 0, color)
    val output = java.io.ByteArrayOutputStream()
    check(javax.imageio.ImageIO.write(image, "png", output))
    return output.toByteArray()
}

private fun group3AssistantReply(text: String): String = group3ModelReply(
    """{"type":"message","id":"msg-${UUID.randomUUID()}","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":${JsonPrimitive(text)}}]}""",
    endTurn = true,
)

private fun group3ToolReply(name: String, args: String): String = group3ModelReply(
    """{"type":"function_call","id":"fc-${UUID.randomUUID()}","call_id":"call-${UUID.randomUUID()}","name":${JsonPrimitive(name)},"arguments":${JsonPrimitive(args)}}""",
    endTurn = false,
)

private fun group3ModelReply(item: String, endTurn: Boolean): String {
    val responseId = "resp-${UUID.randomUUID()}"
    return "event: response.output_item.done\n" +
        """data: {"type":"response.output_item.done","output_index":0,"item":$item}""" + "\n\n" +
        "event: response.completed\n" +
        """data: {"type":"response.completed","response":{"id":"$responseId","end_turn":$endTurn,"status":"completed"}}""" + "\n\n"
}
