package io.github.stream29.kodex.integrationtest

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliOAuthResumeTarget
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.HexFormat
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
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

val PostCliControlAndStreamingE2eTest by testSuite {
    test(
        "native daemon workspace file reads stream original bytes and expose their full-file digest",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 4.minutes),
    ) {
        T21bBackendFixture().use { f ->
            val id = UUID.randomUUID().toString()
            f.withGroup3Daemon(environmentId = id) { cwd, _ ->
                val directory = Files.createDirectory(Path.of(cwd, "documents"))
                val content = "# Native VFS\n\nRead over HTTP.\n"
                Files.writeString(directory.resolve("readme.md"), content)
                Files.createFile(directory.resolve("empty.txt"))

                val listing = f.request(
                    "POST", "/api/workspace/entries/list",
                    """{"environmentId":${JsonPrimitive(id)},"workingDirectory":${JsonPrimitive(cwd)},"directory":"documents"}""",
                ).expect(200).objectJson()
                assertEquals(Path.of(cwd).toRealPath().toString(), listing.field("parentPath"))
                assertEquals(listOf("empty.txt", "readme.md"), listing.getValue("entries").jsonArray.map { it.jsonObject.field("name") })

                fun read(path: String, maxBytes: Long) = f.request(
                    "POST", "/api/workspace/files/read",
                    """{"environmentId":${JsonPrimitive(id)},"workingDirectory":${JsonPrimitive(cwd)},"path":${JsonPrimitive(path)},"maxBytes":"$maxBytes"}""",
                ).expect(200).objectJson()
                fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

                val text = read("documents/readme.md", 1024)
                assertEquals("Markdown", text.field("kind"))
                assertEquals(content, text.field("textContent"))
                assertEquals(sha256(content.encodeToByteArray()), text.field("contentSha256"))
                val empty = read("documents/empty.txt", 1024)
                assertEquals("", empty.field("textContent"))
                assertEquals(sha256(byteArrayOf()), empty.field("contentSha256"))
                assertEquals("TooLarge", read("documents/readme.md", 1).field("kind"))
            }
        }
    }

    test("durable controls deduplicate, settle mailbox waits, issue entity receipts, and reject stale generations") {
        T21bBackendFixture().use { f ->
            Group3Peer().use { peer ->
                f.withGroup3Daemon { cwd, binary ->
                    val provider = f.addGroup3Provider(peer)
                    f.checkControlAdmissionAndEntities(peer, cwd, provider, binary)
                    f.checkMailboxWaits(peer, cwd, provider)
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
                        f.checkMcpImage(peer)
                        f.checkOAuthReconnect(peer, oauth)
                    } finally {
                        oauth.cancel(true)
                    }
                }
            }
        }
    }

    test(
        "ask client disconnect cancels; backend SIGTERM flushes reconnect for active event and ask streams",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 4.minutes),
    ) {
        val f = T21bBackendFixture()
        var event: CompletableFuture<List<Group3Frame>>? = null
        var ask: CompletableFuture<List<Group3Frame>>? = null
        var eventId = -1L
        var creatorId = -1L
        try {
            Group3Peer().use { peer ->
                f.withGroup3Daemon { cwd, _ ->
                    val provider = f.addGroup3Provider(peer)
                    f.checkAskDisconnect(f.spawnGroup3Root(cwd, provider))
                    val agent = f.spawnGroup3Root(cwd, provider)
                    val next = f.nextStopEventId(agent)
                    f.openLiveCli("event", "await", "--event", next, "--timeout", "120").also { stream ->
                        event = CompletableFuture.supplyAsync { stream.use { it.readSegment() } }
                    }
                    f.openLiveCli("ask", "create", "--wait", "--agent", "$agent", "--json", Group3Question).also { stream ->
                        ask = CompletableFuture.supplyAsync { stream.use { it.readSegment() } }
                    }
                    val question = f.group3Asks(agent).single()
                    assertTrue(question.isPendingAsk())
                    eventId = f.attachedWaitId("external", next)
                    creatorId = f.attachedWaitId("ask_creator", question.resolvedEventId(agent))
                }
            }
        } finally {
            // The fixture supervisor sends SIGTERM to its own JVM and reaps it before removing PG and Redis.
            f.close()
        }
        val eventCut = checkNotNull(event).get(10, TimeUnit.SECONDS)
        assertEquals(CliResumeCursor.EventAwait(eventId, 1L), eventCut.resumeCursor())
        assertTrue(eventCut.last().data.field("remaining_ms").toLong() in 45_000L until 120_000L, eventCut.toString())
        assertEquals(CliResumeCursor.EventAwait(creatorId, 1L), checkNotNull(ask).get(10, TimeUnit.SECONDS).resumeCursor())
    }
}

private const val Group3Environment = "t21b-control"
private const val Group3Model = "gpt-5.2"
private const val Group3Question = """{"questions":[{"id":"group3","header":"Continue","question":"Continue the stream?"}]}"""
private const val Group3Answer = """{"answers":{"group3":{"answers":["yes"]}}}"""
private const val Group3LongWaitSeconds = 180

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
    val receiptCommand = "KODEX_BACKEND_URL=$baseUrl ${shellArgument(binary)} agent spawn --name t21b-child " +
        "--message t21b-child-input > ${shellArgument(receiptPath.toString())}"
    val gate = peer.hold(prompt) {
        group3ToolReply("spawn_terminal", """{"cmd":${JsonPrimitive(receiptCommand)},"name":"Spawn child","timeout":30}""")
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
        eventuallyGroup3("real spawn_terminal agent spawn receipt") {
            Files.isRegularFile(receiptPath) && receiptPath.readText().trimEnd().endsWith("}")
        }
        val childReceipt = receiptPath.readText().objectJson().receipt()
        val child = childReceipt.field("agent_id").toInt()
        assertEquals(parent, childReceipt.field("parent_agent_id").toInt())
        assertEquals(parent, childReceipt.field("root_agent_id").toInt())
        assertEquals("true", childReceipt.field("submitted"))
        eventuallyGroup3("child initial message is committed and parent turn settles") {
            commitCount(child, "t21b-child-input") == 1 && turnIdle(parent)
        }
        assertEquals(first, submit(parent, id, epoch, prompt), "A retired lease must not reset command deduplication")
        assertEquals("1", sql("SELECT count(*) FROM agents WHERE parent_agent_id=$parent"))
        assertEquals("1", sql("SELECT count(*) FROM agents WHERE agent_id=$child AND root_agent_id=$parent"))
        assertEquals(1, commitCount(parent, prompt, "user_message"))
        assertEquals(0, commitCount(parent, "t21b-conflicting-steer", "user_message"))
        assertEquals("1", sql("SELECT count(*) FROM agent_commits WHERE agent_id=$parent AND type='event_subagent_created'"))

        val completionId = childReceipt.field("completion_event_id")
        assertEquals("agent:$child:completed:0", completionId)
        val wait = parkMailboxWait(peer, parent, epoch, "t21b-wait-for-child", Group3LongWaitSeconds, completionId)
        val complete = postCliText("agent", "complete", "--success", "--agent", "$child").receipt()
        assertEquals("$child", complete.field("agent_id"))
        assertEquals("success", complete.field("outcome"))
        assertEquals(completionId, complete.field("completion_event_id"))
        // The receipt is synchronous: the completion row must already be visible.
        assertEquals("success", sql("SELECT completion_status FROM agents WHERE agent_id=$child"))
        eventuallyGroup3("exactly one child-completion notice reaches the parent and both turns settle") {
            sql("SELECT count(*) FROM agent_commits WHERE agent_id=$parent AND type='event_subagent_completed'") == "1" &&
                commitCount(parent, wait.callId, "tool_await_event") == 1 && turnIdle(parent) && turnIdle(child)
        }
        assertEquals(completionId, sql(
            "SELECT source_event_id FROM agent_commits WHERE agent_id=$parent AND type='event_subagent_completed'",
        ))
        assertMailboxSettled(parent, wait, completionId)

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

private fun T21bBackendFixture.checkMailboxWaits(peer: Group3Peer, cwd: String, provider: String) {
    val agent = spawnGroup3Root(cwd, provider)
    val epoch = head(agent).field("revertClock")
    val messageWait = parkMailboxWait(peer, agent, epoch, "t21b-wait-for-message", Group3LongWaitSeconds)
    val message = "t21b-mailbox-message"
    submit(agent, UUID.randomUUID().toString(), epoch, message)
    eventuallyGroup3("message settles AwaitPending and deletes its still-future timeout") {
        commitCount(agent, message, "user_message") == 1 &&
            commitCount(agent, messageWait.callId, "tool_await_event") == 1 && turnIdle(agent)
    }
    assertMailboxSettled(agent, messageWait, null)

    val timeoutWait = parkMailboxWait(peer, agent, epoch, "t21b-wait-for-timeout", 12)
    eventuallyGroup3("the expiry job wakes the parked actor and settles exactly once") {
        commitCount(agent, timeoutWait.callId, "tool_await_event") == 1 && turnIdle(agent)
    }
    assertMailboxSettled(agent, timeoutWait, timeoutWait.timeoutId)
}

private data class Group3Wait(val callId: String, val id: Long) {
    val timeoutId = "await:$id:timeout"
}

private fun T21bBackendFixture.parkMailboxWait(
    peer: Group3Peer,
    agent: Int,
    epoch: String,
    prompt: String,
    timeoutSeconds: Int,
    eventId: String? = null,
): Group3Wait {
    val callId = "call-$prompt"
    peer.replyOnce(prompt) {
        val targets = eventId?.let { ""","event_ids":[${JsonPrimitive(it)}]""" }.orEmpty()
        group3ToolReply("await_event", """{"message":"Wait for mailbox","timeout":$timeoutSeconds$targets}""", callId)
    }
    submit(agent, UUID.randomUUID().toString(), epoch, prompt)
    eventuallyGroup3("durable builtin wait and released turn for $callId") {
        sql("SELECT count(*) FROM event_awaits WHERE mode='builtin' AND agent_id=$agent AND epoch=$epoch " +
            "AND call_id='$callId' AND result_json IS NULL") == "1" && turnIdle(agent)
    }
    val parked = actorState(agent)
    assertEquals("await_pending", parked.field("type"))
    val pending = parked.getValue("events").jsonArray.single().jsonObject
    assertEquals(callId, pending.field("call_id"))
    val wait = Group3Wait(callId, pending.field("await_id").toLong())
    assertEquals("1", sql(
        """
        SELECT count(*) FROM event_awaits w
        JOIN scheduled_jobs j ON j.kind='await.expire' AND j.job_key=w.await_id::text
        WHERE w.await_id=${wait.id} AND w.mode='builtin' AND w.agent_id=$agent AND w.epoch=$epoch
          AND w.call_id='$callId' AND w.result_json IS NULL AND w.consumed_at IS NULL
          AND w.expires_at='${pending.field("timeout_at")}'::timestamptz AND w.expires_at > clock_timestamp()
          AND j.scheduled_at=w.expires_at AND j.payload_json=w.await_id::text
          AND j.spec_type='one_shot' AND j.status='scheduled'
        """.trimIndent(),
    ))
    assertEquals(listOfNotNull("0|${wait.timeoutId}", eventId?.let { "1|$it" }), sql(
        "SELECT i.position,i.event_id FROM event_interests i JOIN dynamic_events e USING(event_id) " +
            "WHERE i.await_id=${wait.id} AND e.occurred_at IS NULL ORDER BY i.position",
    ).lines())
    assertEquals(0, commitCount(agent, callId, "tool_await_event"))
    return wait
}

private fun T21bBackendFixture.assertMailboxSettled(agent: Int, wait: Group3Wait, eventId: String?) {
    val result = sql(
        "SELECT payload_json FROM agent_commits WHERE agent_id=$agent AND type='tool_await_event' " +
            "AND payload_json::jsonb->>'call_id'='${wait.callId}' AND source_event_id IS NULL",
    ).objectJson().getValue("result").jsonObject
    assertEquals("output", result.field("type"))
    val output = result.getValue("value").jsonObject
    val timedOut = eventId == wait.timeoutId
    val outcome = closedMailboxWait(agent, wait, timedOut)
    assertEquals(timedOut, output["timed_out"]?.jsonPrimitive?.boolean ?: false)
    assertEquals(eventId == null, output["interrupted"]?.jsonPrimitive?.boolean ?: false)
    assertFalse("triggered" in output, output.toString())
    if (eventId == null) {
        assertTrue(output["event_id"].isAbsent())
        assertEquals("delivery_failed", outcome.field("type"))
        assertEquals("INTERRUPTED", outcome.field("reason"))
    } else {
        assertEquals(if (timedOut) "timed_out" else "occurred", outcome.field("type"))
        assertEquals(eventId, outcome.field("event_id"))
        assertEquals(eventId, output.field("event_id"))
        assertEquals(outcome.field("occurred_at"), output.field("occurred_at"))
        if (!timedOut) assertEquals(outcome.field("payload_json").objectJson(), output.getValue("payload"))
    }
    assertNotEquals("await_pending", actorState(agent).field("type"))
}

private fun T21bBackendFixture.closedMailboxWait(agent: Int, wait: Group3Wait, timedOut: Boolean): JsonObject {
    eventuallyGroup3("no outstanding delivery for ${wait.id}") {
        redis("LLEN", "$turnKeyPrefix:{$agent}:controls") == "0" &&
            sql("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id=$agent " +
                "AND (command_id='wait:${wait.id}' OR starts_with(command_id,'wait-retry:${wait.id}:'))") == "0"
    }
    val timeout = if (timedOut) {
        "EXISTS (SELECT FROM dynamic_events WHERE event_id='${wait.timeoutId}' " +
            "AND occurred_at=(w.result_json::jsonb->>'occurred_at')::timestamptz AND occurred_at >= w.expires_at)"
    } else {
        "NOT EXISTS (SELECT FROM dynamic_events WHERE event_id='${wait.timeoutId}')"
    }
    return sql(
        """
        SELECT w.result_json FROM event_awaits w
        WHERE w.await_id=${wait.id} AND w.agent_id=$agent AND w.call_id='${wait.callId}'
          AND w.consumed_at IS NOT NULL AND w.retain_until > w.consumed_at
          AND NOT EXISTS (SELECT FROM event_interests WHERE await_id=w.await_id)
          AND NOT EXISTS (SELECT FROM scheduled_jobs WHERE kind='await.expire' AND job_key=w.await_id::text)
          AND $timeout
        """.trimIndent(),
    ).objectJson()
}

private fun T21bBackendFixture.actorState(agent: Int): JsonObject {
    val current = head(agent)
    return request(
        "GET", "/api/agents/$agent/history/state?revertClock=${current.field("revertClock")}&commitIndex=${current.field("headIndex")}",
    ).expect(200).objectJson()
}

private fun T21bBackendFixture.checkRevert(peer: Group3Peer, cwd: String, provider: String) {
    val agent = spawnGroup3Root(cwd, provider)
    val initial = head(agent)
    val epoch = initial.field("revertClock")
    val wait = parkMailboxWait(peer, agent, epoch, "t21b-park-for-revert", Group3LongWaitSeconds)
    val revertId = UUID.randomUUID().toString()
    val oldId = UUID.randomUUID().toString()
    // SHARE blocks beginTurn's NO KEY UPDATE but admits the root Steer's KEY SHARE.
    withPgLock("SELECT agent_id FROM agents WHERE agent_id=$agent FOR SHARE") {
        val revert = """{"commandId":"$revertId","targetEpoch":"$epoch","untilExclusive":${initial.field("headIndex").toInt() + 1}}"""
        assertEquals(revertId, control(agent, "/history/revert", revert).field("commandId"))
        assertEquals(oldId, submit(agent, oldId, epoch, "t21b-obsolete-steer").field("commandId"))
        val queued = redis("LRANGE", "$turnKeyPrefix:{$agent}:controls", "0", "-1").lineSequence()
            .filter(String::isNotBlank).map(String::objectJson).toList()
        assertEquals(listOf(revertId, oldId), queued.map { it.field("commandId") })
        queued.forEach { assertEquals(JsonPrimitive(epoch), it.getValue("targetEpoch")) }
    }
    eventuallyGroup3("Revert advances the clock and prunes the old Redis queue") {
        head(agent).field("revertClock").toLong() == epoch.toLong() + 1 &&
            redis("LLEN", "$turnKeyPrefix:{$agent}:controls") == "0" && turnIdle(agent)
    }
    val outcome = closedMailboxWait(agent, wait, timedOut = false)
    assertEquals("delivery_failed", outcome.field("type"))
    assertEquals("REVERTED", outcome.field("reason"))
    assertEquals(initial.field("headIndex"), head(agent).field("headIndex"))
    assertNotEquals("await_pending", actorState(agent).field("type"))
    assertEquals(0, commitCount(agent, wait.callId, "tool_await_event"))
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
        val live = redis("GET", "$turnKeyPrefix:{$agent}:turn").objectJson()
        val oldTurn = live.field("turnClock").toLong()
        assertEquals(JsonPrimitive(oldTurn.toString()), live.getValue("turnClock"))
        val preFenceLease = live.field("leaseId")
        // Fault injection: publish a newer *PG* clock while keeping the original process, lease,
        // revert generation, history and provider HTTP connection live. No fake writer is used.
        assertEquals((oldTurn + 1).toString(), sql(
            "UPDATE agents SET stopped_through=turn_clock, turn_clock=turn_clock+1 " +
                "WHERE agent_id=$agent AND turn_clock=$oldTurn AND active_lease_id='$preFenceLease' RETURNING turn_clock",
        ))
        val stillLive = redis("GET", "$turnKeyPrefix:{$agent}:turn").objectJson()
        assertEquals(preFenceLease, stillLive.field("leaseId"))
        assertEquals(oldTurn.toString(), stillLive.field("turnClock"))
        assertEquals(epoch, head(agent).field("revertClock"))
        gate.release.complete(Unit)
        eventuallyGroup3("old provider writer observes the production PG frontier mismatch") {
            scratch.resolve("backend.log").readText().contains("Main-track frontier mismatch: expected turn $oldTurn,") &&
                turnIdle(agent)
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

private fun T21bBackendFixture.nextStopEventId(agent: Int): String {
    val status = postCliText("agent", "status", "--agent", "$agent").receipt()
    assertFalse(status.getValue("active").jsonPrimitive.boolean)
    val next = status.field("next_stop_event_id")
    assertEquals("agent:$agent:stopped:${status.field("turn_clock").toLong() + 1}", next)
    return next
}

private fun T21bBackendFixture.attachedWaitId(mode: String, target: String): Long {
    val query = """
        SELECT w.await_id FROM event_awaits w JOIN event_interests i USING(await_id)
        WHERE w.mode='$mode' AND i.position=1 AND i.event_id='$target' AND w.result_json IS NULL
          AND w.attach_version=0 AND w.attach_seq=1 AND w.attach_claimed AND w.attach_handle IS NOT NULL
          AND w.active_until > clock_timestamp() AND w.attached_until > w.active_until
    """.trimIndent()
    var id: Long? = null
    eventuallyGroup3("$mode attached to $target") {
        id = sql(query).takeIf(String::isNotEmpty)?.toLong()
        id != null
    }
    return checkNotNull(id)
}

private fun T21bBackendFixture.checkWaitAndTerminalReconnect(agent: Int, cwd: String) {
    val spawn = postCliText(
        "terminal", "spawn", "--env", Group3Environment, "--cwd", cwd, "--no-tty", "--no-login",
        "--timeout", "1", "--ttl", "240", "printf 'pre-\\303\\251\\n'; read -r line; printf 'post-%s\\n' \"\$line\"",
    )
    val terminal = spawn.field("ref")
    val terminalEventId = spawn.field("exited_event_id")
    assertEquals("terminal:$terminal:exited", terminalEventId)
    val next = nextStopEventId(agent)
    val timeoutMs = 108_000L
    val started = System.nanoTime()
    val event = beginCliSegment("event", "await", "--event", next, "--timeout", "108")
    val terminalEvent = beginCliSegment("event", "await", "--event", terminalEventId)
    val ask = beginCliSegment("ask", "create", "--wait", "--agent", "$agent", "--json", Group3Question)
    val follow = beginCliSegment("terminal", "read", "--follow", terminal)
    try {
        val eventId = attachedWaitId("external", next)
        val terminalWaitId = attachedWaitId("external", terminalEventId)
        eventuallyGroup3("the synchronous ask is pending") { group3Asks(agent).singleOrNull()?.isPendingAsk() == true }
        val question = group3Asks(agent).single()
        val creatorId = attachedWaitId("ask_creator", question.resolvedEventId(agent))
        val eventCut = event.awaitSegment()
        assertEquals(CliResumeCursor.EventAwait(eventId, 1L), eventCut.resumeCursor())
        val remaining = eventCut.last().data.field("remaining_ms").toLong()
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue(remaining in 1L until timeoutMs, eventCut.toString())
        assertTrue(kotlin.math.abs(elapsed + remaining - timeoutMs) < 10_000L, "elapsed=$elapsed remaining=$remaining")
        // Recover a lost handoff twice. Neither read may claim the new ticket or extend its grace.
        fun handoff() = sql(
            "SELECT attached_until FROM event_awaits WHERE await_id=$eventId AND attach_version=1 AND attach_seq=1 " +
                "AND NOT attach_claimed AND attach_handle IS NULL AND active_until IS NULL AND attached_until > clock_timestamp()",
        )
        val grace = handoff()
        assertTrue(grace.isNotEmpty())
        repeat(2) {
            val prior = CliResumeCursor.EventAwait(eventId, 0L)
            val recovered = openLiveInvocation(CliInvocation.Resume(prior)).use { it.readSegment(5) }
            assertEquals(eventCut.resumeCursor(), recovered.resumeCursor())
            assertTrue(recovered.last().data.field("remaining_ms").toLong() in 1L..remaining)
        }
        assertEquals(grace, handoff())
        val resumedAt = System.nanoTime()
        val eventResume = beginCliInvocation(CliInvocation.Resume(eventCut.resumeCursor()))
        val eventCompletionTime = eventResume.thenApply { System.nanoTime() }
        try {
            val askCut = ask.awaitSegment()
            val askId = question.field("ask_id")
            assertEquals(CliResumeCursor.EventAwait(creatorId, 1L), askCut.resumeCursor())
            assertEquals(question, group3Asks(agent).single(), "A reconnect must leave the original ask pending")
            answerGroup3Ask(agent, question)
            val askEnd = openLiveInvocation(CliInvocation.Resume(askCut.resumeCursor())).use { it.readSegment(5) }
            assertEquals(Group3Answer.objectJson(), askEnd.stdout().objectJson())
            val answered = group3Asks(agent).single()
            assertEquals(askId, answered.field("ask_id"))
            assertEquals(question.resolvedEventId(agent), answered.field("resolved_event_id"))
            assertEquals(Group3Answer.objectJson(), answered.getValue("answer").jsonObject.getValue("response"))
            assertTrue(answered["cancelled"].isAbsent())

            val terminalCut = follow.awaitSegment()
            val eventLevelCut = terminalEvent.awaitSegment()
            assertEquals(CliResumeCursor.EventAwait(terminalWaitId, 1L), eventLevelCut.resumeCursor())
            val prefix = "pre-é\n"
            val cursor = prefix.toByteArray().size
            assertEquals(prefix, terminalCut.terminalText(terminal))
            assertEquals(CliResumeCursor.TerminalFollow(terminal, cursor.toULong()), terminalCut.resumeCursor())
            postCliText("terminal", "write", terminal, "tail\n", "--eof")
            val terminalEnd = openLiveInvocation(CliInvocation.Resume(terminalCut.resumeCursor())).use { it.readSegment(5) }.stdout()
                .lineSequence().filter(String::isNotBlank).map(String::objectJson).toList()
            assertEquals("post-tail\n", terminalEnd.joinToString("") { it["text"]?.jsonPrimitive?.content.orEmpty() })
            assertEquals("$cursor", terminalEnd.first().field("offset"))
            assertEquals(terminal, terminalEnd.last().field("ref"))
            assertEquals("exited", terminalEnd.last().field("status"))
            assertEquals("0", terminalEnd.last().field("exitCode"))
            assertEquals(terminal, postCliJson("terminal", "list", "--env", Group3Environment).jsonArray.single().jsonObject.field("ref"))

            // The terminal exited while neither event segment was connected.
            val leveled = openLiveInvocation(CliInvocation.Resume(eventLevelCut.resumeCursor())).use { it.readSegment(5) }.stdout().objectJson()
            assertEquals("occurred", leveled.field("type"))
            assertEquals(terminalEventId, leveled.field("event_id"))
            val trigger = leveled.getValue("payload").jsonObject.getValue("body").jsonObject
            assertEquals("terminal_exited", trigger.field("type"))
            assertEquals(terminal, trigger.field("terminal_id"))
            assertEquals("exited", trigger.field("status"))
            assertEquals("0", trigger.field("exit_code"))

            val eventReceipt = eventResume.awaitSegment(remaining / 1_000L + 10).stdout().objectJson()
            assertEquals("timed_out", eventReceipt.field("type"))
            assertEquals("await:$eventId:timeout", eventReceipt.field("event_id"))
            assertEquals(eventReceipt, sql(
                "SELECT result_json FROM event_awaits WHERE await_id=$eventId AND attach_version=1 AND attach_seq=2 " +
                    "AND mode='external' AND consumed_at IS NULL AND retain_until > clock_timestamp()",
            ).objectJson())
            val resumedElapsed = TimeUnit.NANOSECONDS.toMillis(eventCompletionTime.get(5, TimeUnit.SECONDS) - resumedAt)
            val expected = timeoutMs - TimeUnit.NANOSECONDS.toMillis(resumedAt - started)
            assertTrue(resumedElapsed in (expected - 1_000L)..(expected + 10_000L), "elapsed=$resumedElapsed expected=$expected")
        } finally {
            eventResume.cancel(true)
        }
    } finally {
        listOf(event, terminalEvent, ask, follow).forEach { it.cancel(true) }
        runCatching { postCliText("terminal", "kill", terminal) }
    }
}

private fun T21bBackendFixture.group3Asks(agent: Int): List<JsonObject> =
    postCliJson("ask", "list", "--agent", "$agent").jsonArray.map { it.jsonObject }

private fun JsonElement?.isAbsent(): Boolean = this == null || this == JsonNull

private fun JsonObject.isPendingAsk(): Boolean = this["answer"].isAbsent() && this["cancelled"].isAbsent()

private fun JsonObject.resolvedEventId(agent: Int): String {
    val eventId = field("resolved_event_id")
    assertEquals("agent:$agent:ask:${field("expected_epoch")}:${field("ask_id")}:resolved", eventId)
    return eventId
}

private fun T21bBackendFixture.answerGroup3Ask(agent: Int, question: JsonObject) {
    val answer = postCliText(
        "ask", "answer", "--agent", "$agent", question.field("ask_id"),
        "--expected-epoch", question.field("expected_epoch"), "--json", Group3Answer,
    ).receipt()
    assertEquals(question.resolvedEventId(agent), answer.resolvedEventId(agent))
    assertEquals(Group3Answer.objectJson(), answer.getValue("entry").jsonObject.getValue("answer").jsonObject.getValue("response"))
}

private fun T21bBackendFixture.checkAskDisconnect(agent: Int) {
    val turnClock = sql("SELECT turn_clock FROM agents WHERE agent_id=$agent")
    val create = openLiveCli("ask", "create", "--wait", "--agent", "$agent", "--json", Group3Question)
    val (question, creatorId) = create.use {
        val question = group3Asks(agent).single()
        assertTrue(question.isPendingAsk())
        question to attachedWaitId("ask_creator", question.resolvedEventId(agent))
    }
    val askId = question.field("ask_id")
    eventuallyGroup3("creator detaches with the original ask still pending during grace") {
        sql("SELECT count(*) FROM event_awaits WHERE await_id=$creatorId AND attach_handle IS NULL " +
            "AND active_until IS NULL AND attached_until > clock_timestamp() AND result_json IS NULL") == "1"
    }
    assertEquals(question, group3Asks(agent).single())
    eventuallyGroup3("creator grace expiry cancels its original ask") {
        group3Asks(agent).single()["cancelled"]?.takeUnless { it == JsonNull }
            ?.jsonObject?.field("reason") == "waiter_disconnected"
    }
    val cancelled = group3Asks(agent).single()
    assertEquals(askId, cancelled.field("ask_id"))
    assertEquals(question.resolvedEventId(agent), cancelled.field("resolved_event_id"))
    assertTrue(cancelled["answer"].isAbsent())
    assertTrue(group3Asks(agent).none { it.isPendingAsk() })

    val late = request("POST", "/api/cli", cliBody(arrayOf(
        "ask", "answer", "--agent", "$agent", askId, "--expected-epoch", question.field("expected_epoch"), "--json", Group3Answer,
    )))
    val failure = late.expect(409).objectJson()
    assertEquals("1", late.headers().firstValue("X-Kodex-Cli-Exit-Code").orElse(null), late.body())
    assertFalse(failure.getValue("ok").jsonPrimitive.boolean, late.body())
    assertEquals("already_cancelled", failure.getValue("error").jsonObject.field("code"))
    assertCancelledAskExit(openLiveCli("ask", "wait", "--agent", "$agent", askId).use { it.readSegment(5) })
    assertEquals(cancelled, group3Asks(agent).single())

    openLiveCli("ask", "create", "--wait", "--agent", "$agent", "--json", Group3Question).use { original ->
        val pending = group3Asks(agent).single { it.isPendingAsk() }
        val target = pending.resolvedEventId(agent)
        val pendingId = pending.field("ask_id")
        val owner = attachedWaitId("ask_creator", target)
        val departed = openLiveCli("ask", "wait", "--agent", "$agent", pendingId).use {
            attachedWaitId("external", target)
        }
        eventuallyGroup3("disconnected observer releases its ticket") {
            sql("SELECT count(*) FROM event_awaits WHERE await_id=$departed AND attach_handle IS NULL") == "1"
        }
        openLiveCli("ask", "wait", "--agent", "$agent", pendingId).use { observer ->
            val observing = attachedWaitId("external", target)
            assertNotEquals(departed, observing)
            assertEquals(owner, attachedWaitId("ask_creator", target))
            assertEquals(pending, group3Asks(agent).single { it.isPendingAsk() })
            answerGroup3Ask(agent, pending)
            assertEquals(Group3Answer.objectJson(), original.readSegment(5).stdout().objectJson())
            assertEquals(Group3Answer.objectJson(), observer.readSegment(5).stdout().objectJson())
            assertEquals("2", sql(
                "SELECT count(*) FROM event_awaits WHERE await_id IN ($owner,$observing) AND consumed_at IS NULL " +
                    "AND result_json::jsonb->>'type'='occurred' AND result_json::jsonb->>'event_id'='$target'",
            ))
        }
    }
    assertTrue(group3Asks(agent).none { it.isPendingAsk() })
    assertEquals(turnClock, sql("SELECT turn_clock FROM agents WHERE agent_id=$agent"))
    assertEquals("0", sql("SELECT count(*) FROM agent_commits WHERE agent_id=$agent AND type='event_ask_user'"))
    assertEquals("0", redis("LLEN", "$turnKeyPrefix:{$agent}:controls"))
    assertTrue(turnIdle(agent))
}

private fun assertCancelledAskExit(ended: List<Group3Frame>) {
    assertEquals("exit", ended.last().event)
    assertEquals("1", ended.last().data.field("code"))
    assertEquals("ASK_ALREADY_CANCELLED", ended.single { it.event == "stderr" }.data.field("text").trim())
}

private fun T21bBackendFixture.checkOAuthReconnect(
    peer: Group3Peer,
    initial: CompletableFuture<HttpResponse<String>>,
) {
    val cut = initial.awaitSegment()
    val cursor = assertIs<CliResumeCursor.OAuthAttempt>(cut.resumeCursor())
    val attempt = cursor.attemptRef
    assertEquals(CliOAuthResumeTarget.McpAdd("t21b-oauth"), cursor.target)
    val entries = redis("--scan", "--pattern", "kodex:oauth-attempt:v1:*:attempt:*").lines().filter(String::isNotBlank)
    assertEquals(1, entries.size)
    assertTrue(entries.single().endsWith(":$attempt"))
    val challenge = cut.single { it.event == "stderr" }.data.field("text")
    val authorization = URI.create(challenge.substringAfter("Open ").substringBefore(" in your browser"))
    assertEquals("${peer.url}/authorize", authorization.toString().substringBefore('?'))
    val parameters = authorization.rawQuery.split('&').associate { param ->
        param.substringBefore('=') to URLDecoder.decode(param.substringAfter('='), StandardCharsets.UTF_8)
    }
    assertEquals(200, request(
        "GET", "/oauth/mcp/callback?code=t21b-code&state=${URLEncoder.encode(parameters.getValue("state"), StandardCharsets.UTF_8)}",
        token = null,
    ).statusCode())
    // Commit the callback while no observing connection exists; no wakeup can be replayed to the next segment.
    eventuallyGroup3("the original OAuth attempt is terminal before reconnect") {
        redis("HGET", entries.single(), "terminal") == "1"
    }
    val wrongTarget = CliInvocation.Resume(cursor.copy(target = CliOAuthResumeTarget.McpAdd("different-server")))
    assertContains(request("POST", "/api/cli", CliWireProtocol.encodeRequest(wrongTarget).decodeToString()).expect(400), "INVALID_REQUEST")
    val end = openLiveInvocation(CliInvocation.Resume(cursor)).use { it.readSegment(5) }
    val result = end.stdout().objectJson()
    assertEquals("t21b-oauth", result.field("name"))
    assertEquals("true", result.field("oauth_enabled"))
    assertEquals(1, peer.oauthChallenges.get(), "A reconnect must not prepare authorization again")
    assertEquals(1, peer.tokenExchanges.get(), "The original callback must exchange its code exactly once")
    assertEquals(entries, redis("--scan", "--pattern", "kodex:oauth-attempt:v1:*:attempt:*").lines().filter(String::isNotBlank))
}

private fun T21bBackendFixture.checkImage(peer: Group3Peer, provider: String) {
    postCliText("provider", "routing", "--image", provider)
    val file = Files.write(scratch.resolve("t21b-reference.png"), peer.inputPng)
    val output = nativeGroup3Cli("image", "-p", "t21b edit reference", "-i", "$Group3Environment:$file").ok().trim()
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

private fun T21bBackendFixture.checkMcpImage(peer: Group3Peer) {
    val server = "t21b-media"
    postCliText("mcp", "add", server, "--url", "${peer.url}/mcp-media")
    eventuallyGroup3("the real MCP connection publishes the image tool") {
        postCliText("mcp", "status", server).getValue("tools").jsonArray.isNotEmpty()
    }
    val response = nativeGroup3Cli(server, "image", "--env", Group3Environment).ok()
    val encoded = Base64.getEncoder().encodeToString(peer.outputPng)
    assertFalse(encoded in response)
    val image = response.objectJson().getValue("content").jsonArray.single().jsonObject
    assertEquals(setOf("type", "mimeType", "path"), image.keys)
    assertEquals("image_file", image.field("type"))
    assertEquals("image/png", image.field("mimeType"))
    val saved = Path.of(image.field("path")).toRealPath()
    assertTrue(saved.startsWith(scratch.toRealPath().resolve("media/mcp/$server")))
    assertContentEquals(peer.outputPng, Files.readAllBytes(saved))
}

private fun T21bBackendFixture.withGroup3Daemon(
    environmentId: String = UUID.randomUUID().toString(),
    block: (cwd: String, binary: String) -> Unit,
) {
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
    "--api-key", "t21b-test-key", "--capability", "llm", "--capability", "image", "--extra-model", Group3Model,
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
    redis("EXISTS", "$turnKeyPrefix:{$agent}:turn") == "0" &&
        sql("SELECT count(*) FROM agents WHERE agent_id=$agent AND stopped_through=turn_clock AND active_lease_id IS NULL") == "1"

private fun T21bBackendFixture.nativeGroup3Cli(vararg args: String): T21bCliResult =
    cli(*args, env = mapOf("KODEX_BACKEND_URL" to baseUrl))

private fun T21bBackendFixture.postCliJson(vararg args: String) = request(
    "POST", "/api/cli", cliBody(args),
).let {
    assertEquals("0", it.headers().firstValue("X-Kodex-Cli-Exit-Code").orElse(null), it.body())
    Json.parseToJsonElement(it.expect(200))
}

private fun T21bBackendFixture.postCliText(vararg args: String): JsonObject = postCliJson(*args).jsonObject

private fun commandInvocation(args: Array<out String>) = CliInvocation.Command(args.toList(), tty = false)

private fun T21bBackendFixture.beginCliSegment(vararg args: String): CompletableFuture<HttpResponse<String>> =
    beginCliInvocation(commandInvocation(args))

private fun T21bBackendFixture.beginCliInvocation(invocation: CliInvocation): CompletableFuture<HttpResponse<String>> =
    client.sendAsync(cliSegmentRequest(invocation), HttpResponse.BodyHandlers.ofString())

private fun T21bBackendFixture.cliSegmentRequest(invocation: CliInvocation): HttpRequest =
    requestBuilder("/api/cli").timeout(Duration.ofMinutes(6)).header("Content-Type", "application/json")
        .header("Accept", "text/event-stream")
        .POST(HttpRequest.BodyPublishers.ofByteArray(CliWireProtocol.encodeRequest(invocation))).build()

private fun T21bBackendFixture.openLiveCli(vararg args: String): Group3LiveStream =
    openLiveInvocation(commandInvocation(args))

private fun T21bBackendFixture.openLiveInvocation(invocation: CliInvocation): Group3LiveStream {
    val pending = client.sendAsync(cliSegmentRequest(invocation), HttpResponse.BodyHandlers.ofInputStream())
    return try {
        Group3LiveStream(pending.get(25, TimeUnit.SECONDS))
    } finally {
        pending.cancel(true)
    }
}

private fun cliBody(args: Array<out String>) = CliWireProtocol.encodeRequest(commandInvocation(args)).decodeToString()

private fun String.objectJson(): JsonObject = Json.parseToJsonElement(this).jsonObject
private fun JsonObject.field(name: String): String = getValue(name).jsonPrimitive.content

private fun JsonObject.receipt(): JsonObject {
    assertTrue(getValue("ok").jsonPrimitive.boolean, toString())
    return getValue("result").jsonObject
}

private data class Group3Frame(val event: String, val data: JsonObject)

private class Group3LiveStream(private val response: HttpResponse<InputStream>) : AutoCloseable {
    private val body = response.body()

    init {
        try {
            assertSse(response, "live CLI response")
        } catch (failure: Throwable) {
            body.close()
            throw failure
        }
    }

    fun readSegment(): List<Group3Frame> = decodeSegment(body.readAllBytes().decodeToString())

    fun readSegment(timeoutSeconds: Long): List<Group3Frame> =
        CompletableFuture.supplyAsync { readSegment() }.get(timeoutSeconds, TimeUnit.SECONDS)

    override fun close() = body.close()
}

private fun CompletableFuture<HttpResponse<String>>.awaitSegment(timeoutSeconds: Long = 360): List<Group3Frame> {
    val response = get(timeoutSeconds, TimeUnit.SECONDS)
    val body = response.expect(200)
    assertSse(response, body)
    return decodeSegment(body)
}

private fun assertSse(response: HttpResponse<*>, body: String) {
    assertEquals(200, response.statusCode(), body)
    assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"), body)
}

private fun decodeSegment(body: String): List<Group3Frame> {
    val frames = body.replace("\r\n", "\n").split("\n\n").mapNotNull { frame ->
        val lines = frame.lines().filterNot { it.isBlank() || it.startsWith(':') }
        if (lines.isEmpty()) return@mapNotNull null
        Group3Frame(
            lines.single { it.startsWith("event: ") }.removePrefix("event: "),
            lines.single { it.startsWith("data: ") }.removePrefix("data: ").objectJson(),
        )
    }
    assertTrue(frames.isNotEmpty(), "SSE closed without an authoritative terminal frame")
    assertEquals(listOf(frames.last()), frames.filter { it.event == "reconnect" || it.event == "exit" }, body)
    return frames
}

private fun List<Group3Frame>.resumeCursor(): CliResumeCursor {
    val frame = last()
    assertEquals("reconnect", frame.event, toString())
    return assertIs<CliStreamFrame.Reconnect>(CliWireProtocol.decodeSseEvent(frame.event, frame.data.toString())).cursor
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
                            val model = runCatching { request.objectJson()["model"]?.jsonPrimitive?.content }.getOrNull()
                            val pending = plan.get()
                            val response = if (model == Group3Model && pending != null && pending.marker in request &&
                                plan.compareAndSet(pending, null)
                            ) pending.response() else group3AssistantReply("t21b-fixture-finished")
                            call.reply(200, response, "text/event-stream")
                        }
                        "/v1/images/edits" -> {
                            imageUploads.add(Group3Upload(call.requestHeaders.getFirst("Content-Type").orEmpty(), body))
                            call.reply(200, """{"created":1,"data":[{"b64_json":"${Base64.getEncoder().encodeToString(outputPng)}"}]}""")
                        }
                        "/mcp-media" -> {
                            val request = body.decodeToString().objectJson()
                            val id = request["id"]
                            val result = when (request.field("method")) {
                                "initialize" -> """{"protocolVersion":"2025-03-26","capabilities":{"tools":{}},"serverInfo":{"name":"t21b-media","version":"1"}}"""
                                "tools/list" -> """{"tools":[{"name":"image","description":"Return a PNG","inputSchema":{"type":"object","properties":{}}}]}"""
                                "tools/call" -> """{"content":[{"type":"image","mimeType":"image/png","data":"${Base64.getEncoder().encodeToString(outputPng)}"}]}"""
                                else -> "{}"
                            }
                            if (id == null) call.sendResponseHeaders(202, -1)
                            else call.reply(200, """{"jsonrpc":"2.0","id":$id,"result":$result}""")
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

private fun group3ToolReply(name: String, args: String, callId: String = "call-${UUID.randomUUID()}"): String = group3ModelReply(
    """{"type":"function_call","id":"fc-${UUID.randomUUID()}","call_id":${JsonPrimitive(callId)},"name":${JsonPrimitive(name)},"arguments":${JsonPrimitive(args)}}""",
    endTurn = false,
)

private fun group3ModelReply(item: String, endTurn: Boolean): String {
    val responseId = "resp-${UUID.randomUUID()}"
    return "event: response.output_item.done\n" +
        """data: {"type":"response.output_item.done","output_index":0,"item":$item}""" + "\n\n" +
        "event: response.completed\n" +
        """data: {"type":"response.completed","response":{"id":"$responseId","end_turn":$endTurn,"status":"completed"}}""" + "\n\n"
}
