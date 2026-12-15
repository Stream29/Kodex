package io.github.stream29.kodex.integrationtest

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

val BackendConcurrencyAndCrashE2eTest by testSuite {
    test("A shell AskUser waiter receives its answer while its spawn_terminal is parked") {
        T21bBackendFixture().use { f ->
            val env = f.environment("sync-env")
            env.running {
                ResponsesPeer().use { peer ->
                    val agent = f.responses(env, peer)
                    val answerFile = f.scratch.resolve("shell-answer.json")
                    peer.script("shell-sync", spawnTool("shell-ask",
                        "printf '%s' '$Question' | KODEX_BACKEND_URL=${f.baseUrl} '${f.cliBin}' ask create --stdin --wait > '$answerFile' && cat '$answerFile'",
                        90), final("shell-finished"))
                    f.submit(agent, "shell-sync")
                    val ask = eventually("unanswered shell question") {
                        f.asks(agent).singleOrNull()?.takeIf { it.text("delivery_mode") == "synchronous_cli" }
                    }
                    f.pending(agent, "shell-ask", "spawn_terminal_await", parked = true)
                    assertTrue(!Files.exists(answerFile) || Files.size(answerFile) == 0L)
                    f.answer(agent, ask)
                    f.finished(agent, "shell-finished")
                    assertEquals(json(Answer), json(Files.readString(answerFile)))
                    assertEquals(1, f.commits(agent, "tool_spawn_terminal", "blue"))
                    f.assertCreatorResolved(agent, ask)
                    assertEquals(0, f.commits(agent, "turn_aborted"))
                }
            }
        }
    }

    test("ACP ask --wait does not send session/cancel; offline async answer is delivered after reconnect") {
        T21bBackendFixture().use { f ->
            val env = f.environment("acp-env")
            env.running {
                val acp = AcpPeer(f.scratch, f.cliBin, f.baseUrl)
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
                f.assertCreatorResolved(agent, sync)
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
                f.assertOwnerCommit(agent, async.text("resolved_event_id"), "event_ask_user")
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
                            f.turn(id)?.takeIf { it.stream() != null }
                        }
                        val stream = checkNotNull(liveTurn.stream())
                        val workers = Executors.newFixedThreadPool(6)
                        try {
                            val calls = (1..6).map { Callable {
                                val response = f.client.send(
                                    f.cliRequest("ask", "create", "--agent", "$id", "--json", Question).build(),
                                    HttpResponse.BodyHandlers.ofString(),
                                )
                                assertEquals(200, response.statusCode(), response.body())
                                json(response.body()).int("ask_id")
                            } }
                            val ids = workers.invokeAll(calls, 20, TimeUnit.SECONDS).map { it.get() }
                            assertEquals(6, ids.toSet().size)
                            assertEquals(ids.toSet(), f.asks(id).map { it.int("ask_id") }.toSet())
                        } finally {
                            workers.shutdownNow()
                        }
                        f.cli("agent", "commit", "--agent", "$id", "-m", "observation-during-stream").ok()
                        assertEquals(1, f.commits(id, "message_commit", "observation-during-stream"))
                        assertEquals(liveTurn, f.turn(id), "AskUser writes must not replace the lease or display flow")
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

    test("hard restart preserves mailbox waits for answer, schedule, child completion, and deadline") {
        T21bBackendFixture().use { f ->
            f.environment("durable-env").running { env ->
                ResponsesPeer().use { peer ->
                    val provider = f.provider(peer)
                    fun newAgent() = f.responses(env, peer, provider)
                    val askAgent = newAgent()
                    val ask = json(f.cli("ask", "create", "--agent", "$askAgent", "--stdin", stdin = Question).ok())
                    val resolvedId = ask.text("resolved_event_id")
                    val answer = f.park(peer, askAgent, "durable-ask", eventId = resolvedId)
                    val observer = f.park(peer, newAgent(), "durable-observer", eventId = resolvedId)
                    val schedule = f.park(peer, newAgent(), "durable-schedule")
                    val parent = newAgent()
                    val child = f.spawnChild(peer, parent, "durable-child")
                    val childWait = f.park(peer, parent, "durable-parent")
                    val deadline = f.park(peer, newAgent(), "durable-deadline", 12)
                    f.restart()
                    eventually("environment reconnected after backend SIGKILL") { true.takeIf { f.online(env.id) } }
                    for (parked in listOf(answer, observer, schedule, childWait)) f.assertParked(parked)

                    f.answer(askAgent, ask)
                    val fireId = json(f.cli("schedule", "create", "--agent", "${schedule.agent}", "--delay-seconds", "1",
                        "--description", "durable-schedule-fired").ok()).text("next_fire_event_id")
                    val completionId = json(f.cli("agent", "complete", "--success", "--agent", "$child").ok())
                        .getValue("result").jsonObject.text("completion_event_id")
                    f.woke(answer)
                    f.woke(observer)
                    f.woke(schedule)
                    f.woke(childWait)
                    assertEquals(1, f.commits(askAgent, "event_ask_user", "blue"))
                    f.assertOwnerCommit(askAgent, resolvedId, "event_ask_user")
                    assertEquals(0, f.commits(observer.agent, "event_ask_user"))
                    assertTrue(f.admitted(observer.agent, observer.command))
                    assertEquals(1, f.commits(schedule.agent, "event_schedule", "durable-schedule-fired"))
                    f.assertOwnerCommit(schedule.agent, fireId, "event_schedule")
                    assertEquals(1, f.commits(parent, "event_subagent_completed"))
                    f.assertOwnerCommit(parent, completionId, "event_subagent_completed")
                    f.woke(deadline, timedOut = true)
                }
            }
        }
    }

    test("startup drains a PG outbox row committed before the killed backend could write Redis") {
        T21bBackendFixture().use { f ->
            f.environment("outbox-env").running { env ->
                ResponsesPeer().use { peer ->
                    val id = f.responses(env, peer)
                    val wait = f.park(peer, id, "outbox-deadline", 8)
                    // The row first exists at expiry. Block the Relay's UPDATE, not the scheduler's INSERT.
                    f.gateRelayClaim(wait)
                    f.withPgLock("SELECT pg_advisory_xact_lock($RelayGate)") {
                        eventually("Relay reached the committed deadline control") { true.takeIf { f.blockedOn(RelayGate) } }
                        f.assertTimeoutOutbox(wait)
                        assertFalse(f.admitted(id, wait.command))
                        f.stopBackend()
                        f.assertTimeoutOutbox(wait)
                    }
                    f.startBackend()
                    f.woke(wait, timedOut = true)
                    assertTrue(f.admitted(id, wait.command))
                    assertEquals(2, peer.calls("outbox-deadline"))
                }
            }
        }
    }

    test("external agent_stopped observes the active TurnState at an unchanged cache nonce") {
        T21bBackendFixture().use { f ->
            f.environment("clock-env").running { env ->
                ResponsesPeer().use { peer ->
                    val provider = f.provider(peer)
                    val target = f.responses(env, peer, provider)
                    peer.script("stopped-turn-one", final("turn-one-finished"))
                    f.submit(target, "stopped-turn-one")
                    f.finished(target, "turn-one-finished")
                    val firstClock = f.agentValue(target, "turn_clock")
                    val nonce = f.agentValue(target, "cache_nonce")
                    val gate = StreamGate("turn-two-in-flight", "")
                    peer.script("stopped-turn-two", final("turn-two-finished", gate))
                    f.submit(target, "stopped-turn-two")
                    try {
                        assertTrue(gate.started.await(20, TimeUnit.SECONDS))
                        val secondClock = f.agentValue(target, "turn_clock")
                        assertTrue(secondClock > firstClock)
                        assertEquals(nonce, f.agentValue(target, "cache_nonce"))
                        val status = json(f.cli("agent", "status", "--agent", "$target").ok()).getValue("result").jsonObject
                        assertTrue(status.getValue("active").jsonPrimitive.boolean)
                        assertEquals(secondClock.toString(), status.text("turn_clock"))
                        val eventId = status.text("current_stop_event_id")
                        assertEquals("agent:$target:stopped:$secondClock", eventId)
                        f.cliStream("event", "await", "--event", eventId).use { stream ->
                            eventually("external wait registered for the active turn") {
                                true.takeIf { f.sql("""
                                    SELECT count(*) FROM event_awaits w JOIN event_interests i USING (await_id)
                                    WHERE w.mode = 'external' AND w.result_json IS NULL AND i.event_id = '$eventId'
                                """.trimIndent()) == "1" }
                            }
                            assertTrue(f.hasLease(target))
                            assertTrue(f.agentValue(target, "stopped_through") < secondClock)
                            gate.release.countDown()
                            f.finished(target, "turn-two-finished")
                            val outcome = stream.result()
                            assertEquals("occurred", outcome.text("type"))
                            assertEquals(eventId, outcome.text("event_id"))
                            val trigger = outcome.getValue("payload").jsonObject.getValue("body").jsonObject
                            assertEquals("agent_stopped", trigger.text("type"))
                            assertEquals(target, trigger.int("agent_id"))
                            assertEquals(secondClock.toString(), trigger.text("turn_clock"))
                            assertEquals(secondClock, f.agentValue(target, "stopped_through"))
                        }
                        assertEquals(nonce, f.agentValue(target, "cache_nonce"))
                    } finally {
                        gate.release.countDown()
                    }
                }
            }
        }
    }

    test("two-stage spawn_terminal settles instant exit, offline kill tombstone, timeout and Steer") {
        T21bBackendFixture().use { f ->
            f.environment("terminal-env").running { env ->
                ResponsesPeer().use { peer ->
                    val provider = f.provider(peer)
                    val agent = f.responses(env, peer, provider)
                    peer.script("instant", spawnTool("instant-call", "printf instant; exit 17", 20), final("instant-done"))
                    f.submit(agent, "instant")
                    f.finished(agent, "instant-done")
                    val instant = f.toolOutput(agent, CommandCommit, "instant-call")
                    assertEquals("exited", instant.text("status"))
                    assertEquals(17, instant.int("exit_code"))
                    assertTrue("instant" in instant.text("output"))
                    assertEquals(0, f.commits(agent, TerminalEvent, instant.text("terminal_id")))
                    f.assertTerminalExit(agent, instant, notify = true)
                    assertEquals(2, peer.calls("instant"))

                    val early = f.responses(env, peer, provider)
                    val startedEarly = f.scratch.resolve("early-terminal-started")
                    val releaseEarly = f.scratch.resolve("release-early-terminal")
                    peer.script("early", spawnTool("early-call",
                        "touch '$startedEarly'; ${waitForFile(releaseEarly, "exit 23")}", 30), final("early-done"))
                    f.gateSpawnReplacement(early, "early-call")
                    val earlyRef = f.withPgLock("SELECT pg_advisory_xact_lock($SpawnGate)") {
                        f.submit(early, "early")
                        f.awaitReplacementBlocked(startedEarly)
                        val ref = json(f.cli("terminal", "list", "--env", env.id).ok().let { """{"items":$it}""" })
                            .getValue("items").jsonArray.map { it.jsonObject }
                            .single { it["agentId"]?.jsonPrimitive?.content == early.toString() }.text("ref")
                        Files.createFile(releaseEarly)
                        f.awaitTerminal(ref, "exited")
                        // Replacement holds the event row. Redis has the exit; the PG bridge cannot yet publish it.
                        assertEquals("1", f.redis("HEXISTS", "${f.turnKeyPrefix}:env-terminal:terminal-event-outbox", ref))
                        assertEquals("1", f.sql("SELECT count(*) FROM dynamic_events WHERE event_id = 'terminal:$ref:exited' AND occurred_at IS NULL"))
                        assertEquals("execute_tool", f.turn(early)?.phase()?.text("type"))
                        ref
                    }
                    f.finished(early, "early-done")
                    val earlyOutput = f.toolOutput(early, CommandCommit, "early-call")
                    assertEquals(earlyRef, earlyOutput.text("terminal_id"))
                    assertEquals(23, earlyOutput.int("exit_code"))
                    assertEquals(0, f.commits(early, TerminalEvent, earlyRef))
                    f.assertTerminalExit(early, earlyOutput, notify = true)
                    assertEquals(2, peer.calls("early"))

                    val release = f.scratch.resolve("release-timeout")
                    peer.script("terminal-timeout", spawnTool("timeout-call", waitForFile(release), 3, notify = false),
                        final("terminal-timeout-done"))
                    f.submit(agent, "terminal-timeout")
                    val timed = f.pending(agent, "timeout-call", "spawn_terminal_await", parked = true)
                    f.finished(agent, "terminal-timeout-done")
                    val timeout = f.toolOutput(agent, CommandCommit, "timeout-call")
                    assertEquals(timed.text("terminal_id"), timeout.text("terminal_id"))
                    assertTrue(timeout.getValue("timed_out").jsonPrimitive.boolean)
                    assertEquals("running", timeout.text("status"))
                    assertEquals("running", f.terminalStatus(timeout.text("terminal_id")))
                    Files.createFile(release)
                    f.awaitTerminal(timeout.text("terminal_id"), "exited")
                    f.assertTerminalExit(agent, timeout, notify = false)

                    val serviceRelease = f.scratch.resolve("release-service")
                    peer.script("service", spawnTool("service-call", waitForFile(serviceRelease), 0, notify = false), final("service-ready"))
                    f.submit(agent, "service")
                    f.finished(agent, "service-ready")
                    val service = f.toolOutput(agent, CommandCommit, "service-call")
                    assertEquals("running", service.text("status"))
                    assertEquals("running", f.terminalStatus(service.text("terminal_id")))
                    assertEquals(0, f.outboxCount(agent))
                    Files.createFile(serviceRelease)
                    f.awaitTerminal(service.text("terminal_id"), "exited")
                    f.assertTerminalExit(agent, service, notify = false)

                    val steerRelease = f.scratch.resolve("release-steered")
                    peer.script("steered-terminal", spawnTool("steered-call", waitForFile(steerRelease), 90, notify = false))
                    peer.script("user-steer", final("after-user-steer"))
                    f.submit(agent, "steered-terminal")
                    val steered = f.pending(agent, "steered-call", "spawn_terminal_await", parked = true)
                    f.submit(agent, "user-steer")
                    f.finished(agent, "after-user-steer")
                    val interrupted = f.toolOutput(agent, CommandCommit, "steered-call")
                    assertEquals(steered.text("terminal_id"), interrupted.text("terminal_id"))
                    assertEquals("running", interrupted.text("status"))
                    assertFalse(interrupted["timed_out"]?.jsonPrimitive?.boolean ?: false)
                    assertEquals(0, f.outboxCount(agent))
                    Files.createFile(steerRelease)
                    f.awaitTerminal(interrupted.text("terminal_id"), "exited")
                    f.assertTerminalExit(agent, interrupted, notify = false)

                    peer.script("disconnect-terminal", spawnTool("disconnect-call", "exec sleep 30", 90), final("disconnect-done"))
                    f.submit(agent, "disconnect-terminal")
                    val disconnected = f.pending(agent, "disconnect-call", "spawn_terminal_await", parked = true)
                    env.stop(force = true)
                    val ref = disconnected.text("terminal_id")
                    f.cli("terminal", "kill", "--", ref).ok()
                    f.finished(agent, "disconnect-done")
                    val killed = f.toolOutput(agent, CommandCommit, "disconnect-call")
                    assertEquals("killed", killed.text("status"))
                    f.assertTerminalExit(agent, killed, notify = true)
                    assertEquals(0, f.commits(agent, TerminalEvent, ref), "The result must consume its own terminal Steer")
                    assertEquals(0, f.outboxCount(agent))
                }
            }
        }
    }

    test("same response batches two spawn calls and batches a slow tool with an expiring mailbox wait") {
        T21bBackendFixture().use { f ->
            f.environment("batch-env").running { env ->
                ResponsesPeer().use { peer ->
                    val provider = f.provider(peer)
                    val agent = f.responses(env, peer, provider)
                    val release = f.scratch.resolve("release-pair")
                    val releaseB = f.scratch.resolve("release-pair-b")
                    peer.script("terminal-pair", batch(
                        spawnTool("pair-a", waitForFile(release, "exit 4"), 90),
                        spawnTool("pair-b", waitForFile(releaseB, "exit 7"), 90, notify = false)),
                        final("pair-done"))
                    f.submit(agent, "terminal-pair")
                    val a = f.pending(agent, "pair-a", "spawn_terminal_await", parked = true).text("terminal_id")
                    val b = f.pending(agent, "pair-b", "spawn_terminal_await", parked = true).text("terminal_id")
                    assertNotEquals(a, b)
                    // One terminal's Steer settles the whole batch without killing its peer.
                    Files.createFile(release)
                    f.finished(agent, "pair-done")
                    val outputA = f.toolOutput(agent, CommandCommit, "pair-a")
                    val outputB = f.toolOutput(agent, CommandCommit, "pair-b")
                    assertEquals(a, outputA.text("terminal_id"))
                    assertEquals(4, outputA.int("exit_code"))
                    assertEquals(b, outputB.text("terminal_id"))
                    assertEquals("running", outputB.text("status"))
                    Files.createFile(releaseB)
                    f.awaitTerminal(a, "exited")
                    f.awaitTerminal(b, "exited")
                    f.assertTerminalExit(agent, outputA, notify = true)
                    f.assertTerminalExit(agent, outputB, notify = false)
                    assertEquals(0, f.outboxCount(agent))

                    val slowAgent = f.responses(env, peer, provider)
                    val gate = StreamGate("", "")
                    peer.script("mixed-timeout", batch(readTool("slow-call"), awaitTool("mixed-call", 2)).copy(gate = gate),
                        final("mixed-done"))
                    f.submit(slowAgent, "mixed-timeout")
                    val mixed = env.withPausedTool(gate) {
                        val pending = f.pending(slowAgent, "mixed-call", "await_event", parked = false)
                        val wait = f.builtinWait(slowAgent, pending, "mixed-done")
                        eventually("deadline admitted while ordinary tool is executing") {
                            true.takeIf { f.admitted(slowAgent, wait.command) }
                        }
                        val queued = json(f.redis("LINDEX", "${f.turnKeyPrefix}:{$slowAgent}:controls", "0"))
                        wait.assertTimeoutControl(queued)
                        assertTrue(queued.getValue("await_id").jsonPrimitive.isString)
                        assertTrue(queued.getValue("targetEpoch").jsonPrimitive.isString)
                        f.assertTimeoutFrozen(wait)
                        assertEquals("execute_tool", f.turn(slowAgent)?.phase()?.text("type"))
                        assertEquals("tool_pending", f.state(slowAgent))
                        assertEquals(0, f.toolCommits(slowAgent, "tool_await_event", wait.call).size)
                        wait
                    }
                    f.woke(mixed, timedOut = true)
                    assertEquals(1, f.toolCommits(slowAgent, "tool_read_media", "slow-call").size)
                }
            }
        }
    }

    test("SIGKILL before spawn replacement clears the call without re-executing its command") {
        T21bBackendFixture().use { f ->
            f.environment("before-replace").running { env ->
                ResponsesPeer().use { peer ->
                    val agent = f.responses(env, peer)
                    val marker = f.scratch.resolve("before-spawn-count")
                    peer.script("before-replace", spawnTool("before-call", "echo run >> '$marker'; exec sleep 180", 90, notify = false),
                        final("recovered-without-spawn"))
                    f.gateSpawnReplacement(agent, "before-call")
                    f.withPgLock("SELECT pg_advisory_xact_lock($SpawnGate)") {
                        f.submit(agent, "before-replace")
                        f.awaitReplacementBlocked(marker)
                        assertEquals("tool_pending", f.state(agent))
                        assertEquals("execute_tool", f.turn(agent)?.phase()?.text("type"))
                        assertEquals(0, f.outboxCount(agent))
                        f.stopBackend()
                    }
                    f.startBackend()
                    f.finished(agent, "recovered-without-spawn")
                    assertEquals(listOf("run"), Files.readAllLines(marker))
                    assertFalse(f.snapshot(agent).records().any { it.text("call_id") == "before-call" })
                    assertEquals(2, peer.calls("before-replace"))
                }
            }
        }
    }

    test("SIGKILL after spawn replacement but before lease release recovers the parked timeout") {
        T21bBackendFixture().use { f ->
            f.environment("after-replace").running { env ->
                ResponsesPeer().use { peer ->
                    val agent = f.responses(env, peer)
                    val marker = f.scratch.resolve("after-spawn-count")
                    peer.script("after-replace", spawnTool("after-call", "echo run >> '$marker'; exec sleep 180", 10, notify = false),
                        final("replacement-timeout-done"))
                    f.gateSpawnReplacement(agent, "after-call")
                    try {
                        f.withPgLock("SELECT pg_advisory_xact_lock($SpawnGate)") {
                            f.submit(agent, "after-replace")
                            f.awaitReplacementBlocked(marker)
                            // Registration already finished. Freeze Redis writes so commit can win
                            // without publishHead or releaseAndWake crossing the crash boundary.
                            f.redis("CLIENT", "PAUSE", "25000", "WRITE")
                        }
                        val spawn = f.pending(agent, "after-call", "spawn_terminal_await", parked = false)
                        assertTrue(f.hasLease(agent))
                        assertEquals("await_pending", f.state(agent))
                        val wait = f.builtinWait(agent, spawn)
                        f.assertRegistered(wait)
                        f.stopBackend()
                        f.redis("CLIENT", "UNPAUSE")
                        f.startBackend()
                        f.finished(agent, "replacement-timeout-done")
                        val out = f.toolOutput(agent, CommandCommit, "after-call")
                        assertEquals(spawn.text("terminal_id"), out.text("terminal_id"))
                        assertTrue(out.getValue("timed_out").jsonPrimitive.boolean)
                        f.assertConsumed(wait, "timed_out", wait.timeoutId)
                        assertEquals(listOf("run"), Files.readAllLines(marker))
                        assertEquals(2, peer.calls("after-replace"))
                        assertEquals(0, f.outboxCount(agent))
                    } finally {
                        f.redis("CLIENT", "UNPAUSE")
                    }
                }
            }
        }
    }

    test("Stop and cancelling-worker crash settle all pending work into Error without inference") {
        T21bBackendFixture().use { f ->
            f.environment("stopping-env").running { env ->
                ResponsesPeer().use { peer ->
                    val provider = f.provider(peer)
                    for (crash in listOf(false, true)) {
                        val agent = f.responses(env, peer, provider)
                        val prompt = "mixed-stop-$crash"
                        val gate = StreamGate("", "")
                        peer.script(prompt, batch(readTool("$prompt-tool"), awaitTool("$prompt-await", 120)).copy(gate = gate))
                        f.submit(agent, prompt)
                        val wait = env.withPausedTool(gate) {
                            eventually("ordinary tool running before Stop") {
                                true.takeIf { f.turn(agent)?.phase()?.text("type") == "execute_tool" }
                            }
                            val pending = f.pending(agent, "$prompt-await", "await_event", parked = false)
                            val registered = f.builtinWait(agent, pending)
                            f.assertRegistered(registered)
                            assertEquals("tool_pending", f.state(agent))
                            if (crash) {
                                f.withPgLock("SELECT agent_id FROM agents WHERE agent_id = $agent FOR UPDATE") {
                                    f.cli("agent", "stop", "--agent", "$agent").ok()
                                    eventually("Cancelling with unsettled ordinary tool") {
                                        true.takeIf { f.turn(agent)?.phase()?.text("type") == "cancelling" }
                                    }
                                    assertEquals("tool_pending", f.state(agent))
                                    f.stopBackend()
                                }
                            } else {
                                f.cli("agent", "stop", "--agent", "$agent").ok()
                                eventually("first observation of NotActive after Stop") { true.takeUnless { f.hasLease(agent) } }
                                assertEquals("error", f.state(agent), "Stop must settle all pending work into Error before becoming idle")
                            }
                            registered
                        }
                        if (crash) {
                            f.startBackend()
                            eventually("stop daemon reconnected") { true.takeIf { f.online(env.id) } }
                            eventually("Cancelling recovery settled all pending work into Error") {
                                true.takeIf { f.state(agent) == "error" && !f.hasLease(agent) }
                            }
                        }
                        assertEquals("error", f.state(agent))
                        assertTrue(f.snapshot(agent).records().isEmpty())
                        assertFalse(f.completed(agent))
                        f.assertConsumed(wait, "delivery_failed")
                        assertEquals(0, f.outboxCount(agent))
                        assertEquals(1, peer.calls(prompt), "Stop or Cancelling recovery must not infer")
                    }
                }
            }
        }
    }

    test("late expiry cannot wake a wait closed by an early Steer or Revert") {
        T21bBackendFixture().use { f ->
            f.environment("late-timeout-env").running { env ->
                ResponsesPeer().use { peer ->
                    val provider = f.provider(peer)
                    for (revert in listOf(false, true)) {
                        val agent = f.responses(env, peer, provider)
                        val before = f.head(agent).int("headIndex")
                        val prompt = "stale-timeout-$revert"
                        val wait = f.park(peer, agent, prompt)
                        val expiry = f.expiryJob(wait)
                        if (revert) {
                            f.revert(agent, before + 1)
                            eventually("revert removed the parked call and its deadline") {
                                true.takeIf { f.agentValue(agent, "cache_nonce") > wait.epoch &&
                                    !f.hasLease(agent) }
                            }
                        } else {
                            peer.script("wake-early", final("early-wake-done"))
                            f.submit(agent, "wake-early")
                            f.finished(agent, "early-wake-done")
                            val result = f.toolOutput(agent, "tool_await_event", wait.call)
                            assertFalse(result["timed_out"]?.jsonPrimitive?.boolean ?: false)
                            assertTrue(result.getValue("interrupted").jsonPrimitive.boolean)
                        }
                        val reason = if (revert) "REVERTED" else "INTERRUPTED"
                        f.assertConsumed(wait, "delivery_failed", reason = reason)
                        val clock = f.agentValue(agent, "turn_clock")
                        f.replayExpiry(wait, expiry)
                        f.assertConsumed(wait, "delivery_failed", reason = reason)
                        assertFalse(f.admitted(agent, wait.command))
                        assertEquals(clock, f.agentValue(agent, "turn_clock"))
                        assertEquals(1, peer.calls(prompt))
                    }
                }
            }
        }
    }

    test("Route B rejects root completion and keeps completed subagent pending work, AskUser, and background events open") {
        T21bBackendFixture().use { f ->
            f.environment("route-b-env").running { env ->
                ResponsesPeer().use { peer ->
                    val parent = f.responses(env, peer)
                    val rootComplete = f.cli("agent", "complete", "--success", "--agent", "$parent")
                    assertNotEquals(0, rootComplete.exitCode)
                    assertTrue(
                        "kodex session archive" in "${rootComplete.stdout}\n${rootComplete.stderr}",
                        "${rootComplete.stdout}\n${rootComplete.stderr}",
                    )
                    val rootReopen = f.cli("agent", "reopen", "--agent", "$parent")
                    assertNotEquals(0, rootReopen.exitCode)
                    assertTrue(
                        "kodex session unarchive" in "${rootReopen.stdout}\n${rootReopen.stderr}",
                        "${rootReopen.stdout}\n${rootReopen.stderr}",
                    )
                    assertFalse(f.completed(parent))

                    val child = f.spawnChild(peer, parent, "route-b")
                    val release = f.scratch.resolve("release-completed-child-terminal")
                    val call = "route-b-terminal"
                    val prompt = "park-route-b"
                    peer.script(
                        prompt,
                        spawnTool(call, waitForFile(release), 120),
                        final("route-b-terminal-woke"),
                        final("route-b-ask-woke"),
                        awaitTool("route-b-ask-park", 120),
                    )
                    f.submit(child, prompt)
                    val spawn = f.pending(child, call, "spawn_terminal_await", parked = true)
                    val terminal = spawn.text("terminal_id")
                    val parked = f.builtinWait(child, spawn)
                    val expiry = f.expiryJob(parked)
                    val ask = json(f.cli("ask", "create", "--agent", "$child", "--stdin", stdin = Question).ok())
                    val pendingAsk = f.askSnapshot(child).single()
                    assertEquals(ask.int("ask_id"), pendingAsk.int("ask_id"))
                    assertEquals(ask.text("delivery_mode"), pendingAsk.text("delivery_mode"))
                    assertTrue(pendingAsk["answer"].isAbsent())
                    assertTrue(pendingAsk["cancelled"] == null, "The legacy-compatible pending snapshot omits cancelled")
                    assertTrue(ask["cancelled"] == null, "The legacy-compatible pending CLI output omits cancelled")
                    f.cli("agent", "complete", "--success", "--agent", "$child").ok()
                    f.finished(parent, "route-b-first-notice")
                    assertTrue(f.completed(child))
                    assertFalse(f.hasLease(child))
                    assertEquals("await_pending", f.state(child))
                    assertTrue(
                        f.snapshot(child).records().any {
                            it.text("call_id") == call && it.text("type") == "spawn_terminal_await"
                        },
                    )
                    f.assertRegistered(parked)
                    val stillPending = f.askSnapshot(child).single()
                    assertTrue(stillPending["cancelled"] == null, "Completing a subagent must not cancel pending AskUser")
                    assertTrue(stillPending["answer"].isAbsent())
                    assertEquals(1, peer.calls(prompt))

                    Files.createFile(release)
                    f.awaitTerminal(terminal, "exited")
                    f.finished(child, "route-b-terminal-woke")
                    val result = f.toolOutput(child, CommandCommit, call)
                    assertEquals(terminal, result.text("terminal_id"))
                    f.assertTerminalExit(child, result, notify = true)
                    assertTrue(f.completed(child))
                    f.assertConsumed(parked, "occurred", result.text("exited_event_id"))
                    val clock = f.agentValue(child, "turn_clock")
                    f.replayExpiry(parked, expiry)
                    f.assertConsumed(parked, "occurred", result.text("exited_event_id"))
                    assertEquals(clock, f.agentValue(child, "turn_clock"))
                    assertEquals(2, peer.calls(prompt))

                    f.answer(child, ask)
                    f.finished(child, "route-b-ask-woke")
                    val askPark = f.builtinWait(child, f.pending(child, "route-b-ask-park", "await_event", parked = true))
                    assertFalse(f.completed(child))
                    assertEquals(1, f.commits(child, "event_ask_user", "blue"))
                    val answered = f.askSnapshot(child).single()
                    assertTrue(answered["cancelled"] == null)
                    assertFalse(answered["answer"].isAbsent())
                    assertEquals(4, peer.calls(prompt))

                    f.cli("agent", "complete", "--success", "--agent", "$child").ok()
                    f.finished(parent, "route-b-second-notice")
                    assertTrue(f.completed(child))
                    assertTrue(f.snapshot(child).records().any { it.text("call_id") == "route-b-ask-park" })
                    f.assertRegistered(askPark)

                    val beforeRevertEpoch = f.agentValue(child, "cache_nonce")
                    f.cli("agent", "clear-pending", "--agent", "$child").ok()
                    eventually("explicit clear-pending clears parked await without reopening") {
                        true.takeIf { f.snapshot(child).records().isEmpty() && !f.hasLease(child) }
                    }
                    f.assertConsumed(askPark, "delivery_failed")
                    assertTrue(f.completed(child))
                    f.revert(child, f.head(child).int("headIndex") + 1)
                    eventually("completed child processed revert without reopening") {
                        true.takeIf { f.agentValue(child, "cache_nonce") > beforeRevertEpoch && !f.hasLease(child) }
                    }
                    assertTrue(f.completed(child))
                    val nextCwd = Files.createDirectory(f.scratch.resolve("new-route-b-cwd")).toRealPath()
                    f.cli("agent", "config", "set", "--agent", "$child", "--cwd", "${env.id}:$nextCwd").ok()
                    eventually("completed child applied unified execution config") {
                        val config = json(f.cli("agent", "config", "get", "--agent", "$child").ok())
                        true.takeIf { config.text("cwd") == "${env.id}:$nextCwd" && !f.hasLease(child) }
                    }
                    assertTrue(f.completed(child))
                    assertEquals(4, peer.calls(prompt))

                    peer.script(
                        "route-b-submit",
                        final("route-b-submitted"),
                        awaitTool("route-b-submit-park", 120),
                        final("route-b-resumed"),
                        awaitTool("route-b-resume-park", 120),
                    )
                    f.submit(child, "route-b-submit")
                    f.finished(child, "route-b-submitted")
                    assertFalse(f.completed(child))
                    f.cli("agent", "complete", "--success", "--agent", "$child").ok()
                    f.finished(parent, "route-b-third-notice")
                    assertTrue(f.completed(child))
                    val finalIndex = f.sql(
                        "SELECT min(commit_index) FROM agent_commits WHERE agent_id = $child " +
                            "AND type = 'assistant_message_final' AND strpos(payload_json, 'route-b-submitted') > 0",
                    ).toInt()
                    f.revert(child, finalIndex)
                    eventually("reverted completed child back to resumable UserMessage without reopening") {
                        true.takeIf { f.state(child) == "user_message" && !f.hasLease(child) }
                    }
                    assertTrue(f.completed(child))
                    f.cli("agent", "resume", "--agent", "$child").ok()
                    f.finished(child, "route-b-resumed")
                    assertFalse(f.completed(child))
                    f.cli("agent", "complete", "--success", "--agent", "$child").ok()
                    f.finished(parent, "route-b-fourth-notice")
                    assertTrue(f.completed(child))
                    assertEquals(4, f.commits(parent, "event_subagent_completed"))
                    f.cli("agent", "reopen", "--agent", "$child").ok()
                    assertFalse(f.completed(child))
                }
            }
        }
    }
}

private const val Question = """{"questions":[{"id":"color","header":"Fixture","question":"Pick a color"}]}"""
private const val Answer = """{"answers":{"color":{"answers":["blue"]}}}"""
private const val Model = "gpt-5.2"
private const val CommandCommit = "tool_spawn_terminal"
private const val TerminalEvent = "event_terminal_exited"
private const val SpawnGate = 210021L
private const val RelayGate = 210022L

private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
private fun JsonObject.int(key: String) = getValue(key).jsonPrimitive.int
private fun kotlinx.serialization.json.JsonElement?.isAbsent() = this == null || this == JsonNull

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

    fun stop(force: Boolean = false) {
        val child = process ?: return
        process = null
        if (force) child.destroyForcibly() else child.destroy()
        if (!child.waitFor(8, TimeUnit.SECONDS)) {
            child.destroyForcibly()
            check(child.waitFor(5, TimeUnit.SECONDS)) { "Could not reap environment daemon $id" }
        }
    }

    fun <T> withPausedTool(gate: StreamGate, block: () -> T): T {
        check(gate.started.await(20, TimeUnit.SECONDS)) { "Provider never reached ordinary-tool gate" }
        val child = checkNotNull(process)
        signal(child, "STOP")
        try {
            gate.release.countDown()
            return block()
        } finally {
            signal(child, "CONT")
        }
    }

    private fun signal(child: Process, name: String) {
        val signal = ProcessBuilder("/bin/kill", "-$name", child.pid().toString()).start()
        check(signal.waitFor(5, TimeUnit.SECONDS) && signal.exitValue() == 0) { "Failed to SIG$name fixture daemon" }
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
        "--api-key", "test-loopback", "--compaction", "disabled",
        "--extra-model", Model, "--model-override", "$Model:ctx=128000").ok()).text("id")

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

private fun T21bBackendFixture.askSnapshot(id: Int): List<JsonObject> =
    Json.parseToJsonElement(sql("SELECT payload_json FROM agent_commits WHERE agent_id = $id AND type = 'ask_user_snapshot' " +
        "ORDER BY commit_index DESC, ordinal DESC LIMIT 1"))
        .jsonArray.map { it.jsonObject }

private fun T21bBackendFixture.completed(id: Int) = sql("SELECT completion_status IS NOT NULL FROM agents WHERE agent_id = $id") == "t"
private fun T21bBackendFixture.answer(id: Int, ask: JsonObject) {
    val receipt = json(cli("ask", "answer", "--agent", "$id", ask.int("ask_id").toString(),
        "--expected-epoch", ask.text("expected_epoch"), "--stdin", stdin = Answer).ok()).getValue("result").jsonObject
    assertEquals(ask.text("resolved_event_id"), receipt.text("resolved_event_id"))
}

private fun T21bBackendFixture.snapshot(id: Int): JsonObject {
    val value = head(id)
    val snapshot = request("GET",
        "/api/agents/$id/history/state?revertClock=${value.text("revertClock")}&commitIndex=${value.int("headIndex")}")
    assertEquals(200, snapshot.statusCode(), snapshot.body())
    return json(snapshot.body())
}

private fun T21bBackendFixture.head(id: Int): JsonObject {
    val response = request("GET", "/api/agents/$id/history/head")
    assertEquals(200, response.statusCode(), response.body())
    return json(response.body())
}

private fun T21bBackendFixture.revert(id: Int, until: Int) {
    val response = request("POST", "/api/agents/$id/history/revert", buildJsonObject {
        put("commandId", UUID.randomUUID().toString())
        put("targetEpoch", head(id).text("revertClock"))
        put("untilExclusive", until)
    }.toString())
    assertEquals(202, response.statusCode(), response.body())
}

private fun T21bBackendFixture.state(id: Int): String = snapshot(id).text("type")

private fun T21bBackendFixture.turn(id: Int) =
    redis("GET", "$turnKeyPrefix:{$id}:turn").takeIf(String::isNotBlank)?.let(::json)
private fun T21bBackendFixture.hasLease(id: Int) = turn(id) != null
private fun T21bBackendFixture.admitted(id: Int, command: String, scope: String = "system") =
    redis("EXISTS", "$turnKeyPrefix:{$id}:admission:$scope:$command") == "1"
private fun JsonObject.phase() = this["phase"] as? JsonObject
private fun JsonObject.stream() = phase()?.get("stream") as? JsonObject

private fun T21bBackendFixture.liveOutput(id: Int, stream: JsonObject, fragment: String): Boolean {
    val cursor = buildJsonObject {
        put("epoch", stream.text("revertClock"))
        put("turnClock", stream.text("turnClock"))
        put("flowId", stream.getValue("flowId"))
        put("offset", "0")
    }
    val req = requestBuilder("/api/agents/$id/streaming-content")
        .timeout(Duration.ofSeconds(8))
        .header("Accept", "text/event-stream").header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(cursor.toString())).build()
    val response = client.send(req, HttpResponse.BodyHandlers.ofLines())
    response.body().use { lines ->
        if (response.statusCode() != 200) {
            error("A53 rejected cursor $cursor: HTTP ${response.statusCode()} ${lines.toList()}")
        }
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

private fun T21bBackendFixture.outboxCount(id: Int) =
    sql("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = $id").toInt()

private fun T21bBackendFixture.assertCreatorResolved(id: Int, ask: JsonObject) {
    val event = ask.text("resolved_event_id")
    assertEquals("1", sql("""
        SELECT count(*) FROM event_awaits
        WHERE mode = 'ask_creator' AND agent_id = $id AND epoch = ${ask.text("expected_epoch")}
          AND ask_id = ${ask.int("ask_id")} AND result_json::jsonb->>'type' = 'occurred'
          AND result_json::jsonb->>'event_id' = '$event' AND consumed_at IS NULL AND retain_until IS NOT NULL
    """.trimIndent()))
    assertFalse(admitted(id, "event:$event:$id"))
    assertEquals(0, commits(id, "event_ask_user"))
}

private fun T21bBackendFixture.assertOwnerCommit(id: Int, event: String, type: String) {
    assertEquals(type, sql("SELECT type FROM agent_commits WHERE agent_id = $id AND source_event_id = '$event'"))
    eventually("Owner delivery for $event") { true.takeIf { admitted(id, "event:$event:$id") } }
}

private fun T21bBackendFixture.assertTerminalExit(id: Int, output: JsonObject, notify: Boolean) {
    val ref = output.text("terminal_id")
    val event = output.text("exited_event_id")
    assertEquals("terminal:$ref:exited", event)
    eventually("terminal exit $ref acknowledged by PG bridge") {
        true.takeIf { redis("HEXISTS", "$turnKeyPrefix:env-terminal:terminal-event-outbox", ref) == "0" &&
            sql("SELECT count(*) FROM dynamic_events WHERE event_id = '$event' AND occurred_at IS NOT NULL") == "1" }
    }
    val payload = json(sql("SELECT payload_json FROM dynamic_events WHERE event_id = '$event'"))
    if (notify) {
        assertEquals(id, payload.int("owner_agent_id"))
        assertOwnerCommit(id, event, CommandCommit)
    } else {
        assertTrue(payload["owner_agent_id"].isAbsent())
        assertFalse(admitted(id, "event:$event:$id"))
    }
    eventually("terminal outbox drained") { true.takeIf { outboxCount(id) == 0 } }
}

private fun T21bBackendFixture.terminalStatus(ref: String) =
    json(cli("terminal", "details", "--", ref, timeoutSeconds = 8).ok()).getValue("lifecycle").jsonObject.text("type")

private fun T21bBackendFixture.awaitTerminal(ref: String, status: String) {
    eventually("terminal $ref becomes $status") { true.takeIf { terminalStatus(ref) == status } }
}

private fun waitForFile(path: Path, onRelease: String = "exit 0") =
    "while [ ! -e '$path' ]; do sleep 0.1; done; $onRelease"

private fun T21bBackendFixture.gateSpawnReplacement(id: Int, call: String) {
    sql("""
        CREATE FUNCTION t21b_gate_replace() RETURNS trigger LANGUAGE plpgsql AS ${'$'}gate${'$'}
        BEGIN
            IF NEW.agent_id = $id AND NEW.type = 'unstable_snapshot' AND EXISTS (
                SELECT 1 FROM jsonb_array_elements(NEW.payload_json::jsonb) AS pending
                WHERE pending->>'type' = 'spawn_terminal_await' AND pending->>'call_id' = '$call'
            ) THEN
                PERFORM pg_advisory_xact_lock($SpawnGate);
            END IF;
            RETURN NEW;
        END;
        ${'$'}gate${'$'};
        CREATE TRIGGER t21b_gate_replace BEFORE INSERT ON agent_commits
            FOR EACH ROW EXECUTE FUNCTION t21b_gate_replace();
    """.trimIndent())
}

private fun T21bBackendFixture.awaitReplacementBlocked(marker: Path) {
    eventually("spawn executed and replacement blocked on the fixture's advisory lock") {
        true.takeIf { Files.exists(marker) && blockedOn(SpawnGate) }
    }
}

private fun T21bBackendFixture.blockedOn(gate: Long) =
    sql("SELECT EXISTS (SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND classid = 0 AND objid = $gate AND objsubid = 1 AND NOT granted)") == "t"

private fun T21bBackendFixture.gateRelayClaim(wait: Parked) {
    sql("""
        CREATE FUNCTION t21b_gate_claim() RETURNS trigger LANGUAGE plpgsql AS ${'$'}gate${'$'}
        BEGIN
            PERFORM pg_advisory_xact_lock($RelayGate);
            RETURN NEW;
        END;
        ${'$'}gate${'$'};
        CREATE TRIGGER t21b_gate_claim BEFORE UPDATE OF claim_token ON pg_wakeup_outbox
            FOR EACH ROW WHEN (NEW.agent_id = ${wait.agent} AND NEW.command_id = '${wait.command}' AND NEW.claim_token IS NOT NULL)
            EXECUTE FUNCTION t21b_gate_claim();
    """.trimIndent())
}

private data class Parked(
    val agent: Int, val call: String, val epoch: Long, val awaitId: Long, val deadline: String,
    val final: String, val eventId: String?,
) {
    val command get() = "wait:$awaitId"
    val timeoutId get() = "await:$awaitId:timeout"
    val expiryKey get() = "kind = 'await.expire' AND job_key = '$awaitId'"

    fun assertTimeoutControl(control: JsonObject) {
        assertEquals("builtin_await_event", control.text("type"))
        assertEquals(command, control.text("commandId"))
        assertEquals(epoch.toString(), control.text("targetEpoch"))
        assertEquals(call, control.text("call_id"))
        assertEquals(awaitId.toString(), control.text("await_id"))
        val outcome = control.getValue("outcome").jsonObject
        assertEquals("timed_out", outcome.text("type"))
        assertEquals(timeoutId, outcome.text("event_id"))
    }
}

private fun T21bBackendFixture.builtinWait(
    id: Int, record: JsonObject, final: String = "", eventId: String? = null,
) = Parked(
    id, record.text("call_id"), agentValue(id, "cache_nonce"), record.text("await_id").toLong(),
    record.text("timeout_at"), final, record["terminal_id"]?.let { "terminal:${it.jsonPrimitive.content}:exited" } ?: eventId,
)

private fun T21bBackendFixture.park(
    peer: ResponsesPeer, id: Int, prompt: String, timeout: Long = 120, eventId: String? = null,
): Parked {
    val call = "$prompt-call"
    val marker = "$prompt-woke"
    peer.script(prompt, awaitTool(call, timeout, eventId), final(marker))
    submit(id, prompt)
    val record = pending(id, call, "await_event", parked = true)
    return builtinWait(id, record, marker, eventId).also { assertParked(it) }
}

private fun T21bBackendFixture.assertParked(wait: Parked) {
    assertFalse(hasLease(wait.agent))
    val state = snapshot(wait.agent)
    assertEquals("await_pending", state.text("type"))
    assertEquals(wait.awaitId.toString(), state.records().single { it.text("call_id") == wait.call }.text("await_id"))
    assertEquals(0, toolCommits(wait.agent, "tool_await_event", wait.call).size)
    assertRegistered(wait)
}

private fun T21bBackendFixture.assertRegistered(wait: Parked) {
    assertEquals("1", sql("""
        SELECT count(*) FROM event_awaits w JOIN scheduled_jobs j ON j.job_key = w.await_id::text
        WHERE w.await_id = ${wait.awaitId} AND w.mode = 'builtin' AND w.agent_id = ${wait.agent}
          AND w.call_id = '${wait.call}' AND w.epoch = ${wait.epoch} AND w.result_json IS NULL AND w.consumed_at IS NULL
          AND w.expires_at = '${wait.deadline}'::timestamptz AND w.expires_at = j.scheduled_at
          AND j.kind = 'await.expire' AND j.spec_type = 'one_shot' AND j.status = 'scheduled'
    """.trimIndent()), "missing PG deadline for $wait")
    val interests = sql("""
        SELECT i.position || ':' || i.event_id FROM event_interests i JOIN dynamic_events d USING (event_id)
        WHERE i.await_id = ${wait.awaitId} AND d.occurred_at IS NULL ORDER BY i.position
    """.trimIndent())
    assertEquals(listOfNotNull("0:${wait.timeoutId}", wait.eventId?.let { "1:$it" }), interests.lines())
    assertEquals(0, outboxCount(wait.agent))
}

private fun T21bBackendFixture.assertTimeoutFrozen(wait: Parked) {
    assertEquals("1", sql("""
        SELECT count(*) FROM event_awaits w JOIN dynamic_events e ON e.event_id = w.result_json::jsonb->>'event_id'
        WHERE w.await_id = ${wait.awaitId} AND w.result_json::jsonb->>'type' = 'timed_out'
          AND e.event_id = '${wait.timeoutId}' AND e.occurred_at >= w.expires_at
          AND w.consumed_at IS NULL AND w.retain_until IS NULL
    """.trimIndent()))
}

private fun T21bBackendFixture.assertTimeoutOutbox(wait: Parked) {
    assertTimeoutFrozen(wait)
    val payload = sql("""
        SELECT payload_json FROM pg_wakeup_outbox WHERE agent_id = ${wait.agent} AND command_id = '${wait.command}'
          AND event_id IS NULL AND claim_token IS NULL AND attempts = 0 AND not_after_ms IS NULL
          AND next_attempt_at <= statement_timestamp() AND dead_letter_error IS NULL
    """.trimIndent())
    wait.assertTimeoutControl(json(payload))
}

private fun T21bBackendFixture.expiryJob(wait: Parked) =
    sql("SELECT to_jsonb(j) FROM scheduled_jobs j WHERE ${wait.expiryKey}").also { check(it.isNotBlank()) }

private fun T21bBackendFixture.replayExpiry(wait: Parked, expiry: String) {
    // Recreate the cancelled firing at PG time; only the scheduler can decide whether to mint a timeout.
    sql("""
        INSERT INTO scheduled_jobs SELECT * FROM jsonb_populate_record(NULL::scheduled_jobs,
            '${expiry.replace("'", "''")}'::jsonb ||
            jsonb_build_object('scheduled_at', statement_timestamp(), 'ready_at', statement_timestamp()))
    """.trimIndent())
    eventually("scheduler retired the late firing for ${wait.awaitId}") {
        true.takeIf { sql("SELECT count(*) FROM scheduled_jobs WHERE ${wait.expiryKey}") == "0" }
    }
}

private fun T21bBackendFixture.assertConsumed(wait: Parked, type: String, eventId: String? = null, reason: String? = null) {
    val result = json(sql("""
        SELECT result_json FROM event_awaits w
        WHERE await_id = ${wait.awaitId} AND w.consumed_at IS NOT NULL AND w.retain_until > w.consumed_at
          AND NOT EXISTS (SELECT FROM event_interests i WHERE i.await_id = w.await_id)
          AND NOT EXISTS (SELECT FROM scheduled_jobs WHERE ${wait.expiryKey})
          AND NOT EXISTS (SELECT FROM pg_wakeup_outbox WHERE agent_id = w.agent_id
                          AND (command_id = '${wait.command}' OR command_id LIKE 'wait-retry:${wait.awaitId}:%'))
    """.trimIndent()))
    assertEquals(type, result.text("type"))
    if (eventId != null) assertEquals(eventId, result.text("event_id"))
    if (reason != null) assertEquals(reason, result.text("reason"))
    val timeout = sql("SELECT occurred_at IS NOT NULL FROM dynamic_events WHERE event_id = '${wait.timeoutId}'")
    assertEquals(if (type == "timed_out") "t" else "", timeout)
}

private fun T21bBackendFixture.woke(wait: Parked, timedOut: Boolean = false) {
    finished(wait.agent, wait.final)
    val out = toolOutput(wait.agent, "tool_await_event", wait.call)
    assertEquals(timedOut, out["timed_out"]?.jsonPrimitive?.boolean ?: false)
    val event = if (timedOut) wait.timeoutId else wait.eventId
    if (event != null) {
        assertEquals(event, out.text("event_id"))
        assertFalse(out["occurred_at"].isAbsent())
        if (!timedOut) {
            val payload = json(sql("SELECT payload_json FROM dynamic_events WHERE event_id = '$event'"))
            assertEquals(payload, out.getValue("payload"))
        }
        assertConsumed(wait, if (timedOut) "timed_out" else "occurred", event)
    } else {
        assertTrue(out.getValue("interrupted").jsonPrimitive.boolean)
        assertTrue(out["event_id"].isAbsent())
        assertConsumed(wait, "delivery_failed", reason = "INTERRUPTED")
    }
}

private fun T21bBackendFixture.toolCommits(id: Int, type: String, call: String) =
    sql("SELECT payload_json FROM agent_commits WHERE agent_id = $id AND type = '$type' " +
        "AND payload_json::jsonb->>'call_id' = '$call'").lineSequence().filter(String::isNotBlank).map(::json).toList()

private fun T21bBackendFixture.toolOutput(id: Int, type: String, call: String): JsonObject {
    val result = toolCommits(id, type, call).single().getValue("result").jsonObject
    assertEquals("output", result.text("type"))
    return result.getValue("value").jsonObject
}

private fun JsonObject.records() = this["events"]?.jsonArray.orEmpty().map { it.jsonObject }

private fun T21bBackendFixture.pending(id: Int, call: String, type: String, parked: Boolean): JsonObject =
    eventually("agent $id to have $type/$call (parked=$parked)") {
        val state = snapshot(id)
        state.records().singleOrNull { it.text("call_id") == call && it.text("type") == type }
            ?.takeIf { !parked || state.text("type") == "await_pending" && !hasLease(id) }
    }

private fun T21bBackendFixture.spawnChild(peer: ResponsesPeer, parent: Int, label: String): Int {
    peer.script("$label-parent-input", spawnTool("spawn-$label",
        "KODEX_BACKEND_URL=$baseUrl '$cliBin' agent spawn --name '$label' --message '$label-child-input'", 60),
        final("$label-parent-ready"), final("$label-first-notice"), final("$label-second-notice"),
        final("$label-third-notice"), final("$label-fourth-notice"))
    peer.script("$label-child-input", final("$label-child-ready"), awaitTool("park-$label-child", 120))
    submit(parent, "$label-parent-input")
    finished(parent, "$label-parent-ready")
    val child = sql("SELECT agent_id FROM agents WHERE parent_agent_id = $parent").toInt()
    finished(child, "$label-child-ready")
    return child
}

private fun T21bBackendFixture.cliStream(vararg args: String): T21bCliStream {
    val response = client.send(cliRequest(*args).header("Accept", "text/event-stream").build(),
        HttpResponse.BodyHandlers.ofInputStream())
    if (response.statusCode() != 200) response.body().use {
        error("CLI SSE HTTP ${response.statusCode()}: ${it.readAllBytes().decodeToString()}")
    }
    return T21bCliStream(response)
}

private class T21bCliStream(response: HttpResponse<java.io.InputStream>) : AutoCloseable {
    private val body = response.body()
    private val lines = body.bufferedReader()
    private val reader = Executors.newSingleThreadExecutor()

    fun result(): JsonObject = json(exit(expectedCode = 0))

    fun exit(expectedCode: Int): String = reader.submit(Callable {
        val text = StringBuilder()
        var event = ""
        for (line in lines.lineSequence()) {
            when {
                line.startsWith("event: ") -> event = line.removePrefix("event: ")
                line.startsWith("data: ") -> {
                    val data = json(line.removePrefix("data: "))
                    when (event) {
                        "stdout" -> text.append(data.text("text"))
                        "stderr" -> if (expectedCode != 0) text.append(data.text("text"))
                        "exit" -> {
                            assertEquals(expectedCode, data.int("code"), text.toString())
                            return@Callable text.toString()
                        }
                    }
                }
            }
        }
        error("CLI SSE ended without exit: $text")
    }).get(35, TimeUnit.SECONDS)

    override fun close() {
        body.close()
        reader.shutdownNow()
    }
}

private fun awaitTool(call: String, seconds: Long, eventId: String? = null) =
    tool("await_event", call, buildJsonObject {
        put("message", "Fixture mailbox wait")
        put("timeout", seconds)
        if (eventId != null) put("event_ids", buildJsonArray { add(JsonPrimitive(eventId)) })
    })

private fun readTool(call: String) = tool("read_media", call, buildJsonObject { put("path", "fixture-missing.png") })

private fun spawnTool(call: String, command: String, seconds: Long, notify: Boolean = true) =
    tool("spawn_terminal", call, buildJsonObject {
        put("cmd", command)
        put("name", "Run fixture terminal")
        put("timeout", seconds)
        put("notify_on_exit", notify)
    })

private class StreamGate(val prefix: String, val suffix: String) {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
}

private data class Reply(val items: List<JsonObject>, val endTurn: Boolean, val gate: StreamGate? = null)

private fun tool(name: String, id: String, args: JsonObject) = Reply(listOf(buildJsonObject {
    put("type", "function_call")
    put("name", name)
    put("id", "item-$id")
    put("call_id", id)
    put("arguments", args.toString())
}), endTurn = false)

private fun batch(vararg replies: Reply) = Reply(replies.flatMap { it.items }, endTurn = false)

private fun final(text: String, gate: StreamGate? = null) = Reply(listOf(json("""
    {"type":"message","id":"item-${UUID.randomUUID()}","role":"assistant","phase":"final_answer",
     "content":[{"type":"output_text","text":${JsonPrimitive(text)}}]}
""".trimIndent())), endTurn = true, gate)

/** Wire peer only: the backend still initiates every Responses request and decodes the real SSE protocol. */
private class ResponsesPeer : AutoCloseable {
    private class Script(val replies: List<Reply>) {
        var called = 0
        @Synchronized fun next(): Reply = replies[called++]
        @Synchronized fun count() = called
    }

    private val scripts = ConcurrentHashMap<String, Script>()
    private val continuations = ConcurrentHashMap<String, String>()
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
                ?: req["previous_response_id"]?.jsonPrimitive?.content?.let(continuations::get)
            val reply = key?.let { scripts.getValue(it).next() } ?: final("Fixture title")
            val responseId = "resp-${UUID.randomUUID()}"
            if (key != null) continuations[responseId] = key
            exchange.responseHeaders.set("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.bufferedWriter().use { out ->
                fun emit(type: String, body: JsonObject) {
                    val data = JsonObject(body + ("type" to JsonPrimitive(type)))
                    out.write("event: $type\ndata: $data\n\n")
                    out.flush()
                }
                fun delta(text: String) = emit("response.output_text.delta", buildJsonObject {
                    put("item_id", reply.items.single().text("id"))
                    put("output_index", 0)
                    put("content_index", 0)
                    put("delta", text)
                })
                reply.gate?.let { gate ->
                    if (gate.prefix.isNotEmpty()) {
                        val item = reply.items.single()
                        emit("response.output_item.added", buildJsonObject {
                            put("output_index", 0)
                            put("item", JsonObject(item + ("content" to Json.parseToJsonElement("[]"))))
                        })
                        delta(gate.prefix)
                    }
                    gate.started.countDown()
                    check(gate.release.await(40, TimeUnit.SECONDS)) { "Test did not release Responses stream" }
                    if (gate.suffix.isNotEmpty()) delta(gate.suffix)
                }
                reply.items.forEachIndexed { index, item ->
                    emit("response.output_item.done", buildJsonObject {
                        put("output_index", index)
                        put("item", item)
                    })
                }
                emit("response.completed", buildJsonObject {
                    put("response", buildJsonObject {
                        put("id", responseId)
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
            import json, os, pathlib, subprocess, sys, threading, time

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
