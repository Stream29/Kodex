package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdWorkspace
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwdResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSetCwd
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.PendingRecordMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.StorageTestDaemonId
import io.github.stream29.kodex.agentstorage.postgres.insertTestAgent
import io.github.stream29.kodex.agentstorage.postgres.insertTestSession
import io.github.stream29.kodex.agentstorage.postgres.withIsolatedPostgresDatabaseSuspend
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val dualStorageFaultInjectionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("crash window 1: crash before Redis dequeue retains queue and replacement owner executes once") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 8) { db ->
            val agentId = AgentId(101)
            db.seedAgent(agentId.value)
            val owner1 = PostgresAgentStorage.open(db, agentId)
            val owner2 = PostgresAgentStorage.open(db, agentId)
            owner1.initialize(testSettings("dual-w1"))

            withRedisTurnNamespace { redis, ns ->
                assertEquals("ACCEPTED", ns.enqueue(redis, "cmd-1", "fp-1", "hello-before-dequeue"))
                assertEquals(listOf("hello-before-dequeue"), ns.listQueue(redis))

                // Owner 1 acquires lease and begins PG turn, peeks head, then crashes BEFORE dequeue.
                assertEquals(1L, ns.startLease(redis, "lease-1", ttlMs = 150))
                val (_, frontier1) = owner1.beginTurn()
                assertEquals(MainTrackFrontier(RevertClock(1), TurnClock(1), 0), frontier1)
                assertEquals("hello-before-dequeue", ns.peekHead(redis))
                // Simulated crash before dequeue: no dequeue, no PG commit, lease left to expire.

                assertEquals(0, owner1.latestIndex())
                assertEquals(listOf("hello-before-dequeue"), ns.listQueue(redis))

                // Lease expires; replacement Owner 2 takes over cleanly.
                withTimeout(5.seconds) {
                    while (ns.startLease(redis, "lease-2", ttlMs = 5_000) == 0L) delay(15.milliseconds)
                }
                val (_, frontier2) = owner2.beginTurn()
                assertEquals(MainTrackFrontier(RevertClock(1), TurnClock(2), 0), frontier2)
                assertEquals("hello-before-dequeue", ns.dequeueIfOwner(redis, "lease-2"))
                assertEquals(emptyList(), ns.listQueue(redis))
                val idx = owner2.commitIfAt(
                    frontier2.revertClock,
                    frontier2.turnClock,
                    frontier2.mainTrackIndex,
                    listOf(userMsg("hello-before-dequeue")),
                )
                assertEquals(1, idx)
                assertEquals(1L, ns.releaseIfOwner(redis, "lease-2"))

                // Zombie Owner 1 wakes up late and tries to dequeue or commit with stale turnClock.
                assertNull(ns.dequeueIfOwner(redis, "lease-1"))
                val fenced = assertFailsWith<MainTrackFrontierMismatchException> {
                    owner1.commitIfAt(
                        frontier1.revertClock,
                        frontier1.turnClock,
                        frontier1.mainTrackIndex,
                        listOf(userMsg("zombie-write")),
                    )
                }
                assertEquals(MainTrackFrontier(RevertClock(1), TurnClock(2), 1), fenced.actual)
                val messages = owner2.getCommitsIn(0..10, setOf(AgentCommitType.UserMessage))
                assertEquals(listOf(userMsg("hello-before-dequeue")), messages.map { it.commit })
            }
        }
    }

    test("crash window 2: crash after Redis dequeue before PG commit does not replay or fabricate state") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 8) { db ->
            val agentId = AgentId(102)
            db.seedAgent(agentId.value)
            val owner1 = PostgresAgentStorage.open(db, agentId)
            val owner2 = PostgresAgentStorage.open(db, agentId)
            owner1.initialize(testSettings("dual-w2"))

            withRedisTurnNamespace { redis, ns ->
                assertEquals("ACCEPTED", ns.enqueue(redis, "cmd-once", "fp-once", "deliver-once"))
                assertEquals(1L, ns.startLease(redis, "lease-1", ttlMs = 150))
                val (_, frontier1) = owner1.beginTurn()
                assertEquals(TurnClock(1), frontier1.turnClock)

                // At-Most-Once dequeue succeeds in Redis, then process crashes before PG commit finishes.
                assertEquals("deliver-once", ns.dequeueIfOwner(redis, "lease-1"))
                assertEquals(emptyList(), ns.listQueue(redis))

                // Simulate a mid-transaction crash in PG that rolls back cleanly.
                assertFailsWith<IllegalStateException> {
                    db.suspendTransaction {
                        exec("SELECT 1 FROM agents WHERE agent_id = ${agentId.value} FOR NO KEY UPDATE") { it.next() }
                        error("simulated process crash before PG commit")
                    }
                }

                // Retrying the same commandId is deduplicated (does NOT re-enqueue); conflicting payload is rejected.
                assertEquals("ACCEPTED", ns.enqueue(redis, "cmd-once", "fp-once", "deliver-once"))
                assertEquals("CONFLICT", ns.enqueue(redis, "cmd-once", "fp-other", "mutated"))
                assertEquals(emptyList(), ns.listQueue(redis))
                assertEquals(0, owner1.latestIndex())
                assertTrue(owner1.getCommitsIn(0..10, setOf(AgentCommitType.UserMessage)).isEmpty())

                // Owner 2 takes over after lease expiry: sees durable PG state intact and empty queue.
                withTimeout(5.seconds) {
                    while (ns.startLease(redis, "lease-2", ttlMs = 5_000) == 0L) delay(15.milliseconds)
                }
                val (head2, frontier2) = owner2.beginTurn()
                assertEquals(TimelineHead(RevertClock(1), 0), head2)
                assertEquals(MainTrackFrontier(RevertClock(1), TurnClock(2), 0), frontier2)
                assertNull(ns.peekHead(redis))
                assertEquals(1L, ns.releaseIfOwner(redis, "lease-2"))

                // Zombie Owner 1 cannot retroactively commit the dropped command.
                assertFailsWith<MainTrackFrontierMismatchException> {
                    owner1.commitIfAt(
                        frontier1.revertClock,
                        frontier1.turnClock,
                        frontier1.mainTrackIndex,
                        listOf(userMsg("late-commit")),
                    )
                }
                assertEquals(0, owner2.latestIndex())
                assertTrue(owner2.getCommitsIn(0..10, setOf(AgentCommitType.UserMessage)).isEmpty())
            }
        }
    }

    test("crash window 3: crash after PG commit before lease release lets new owner converge without re-running side effects") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 8) { db ->
            val agentId = AgentId(103)
            db.seedAgent(agentId.value)
            val owner1 = PostgresAgentStorage.open(db, agentId)
            val owner2 = PostgresAgentStorage.open(db, agentId)
            owner1.initialize(testSettings("dual-w3"))

            val pending = PendingSetCwd(callId = "call-side-effect-1", rawCwd = "/work/sub")
            val completed = StableSetCwd(
                callId = pending.callId,
                target = SetCwdWorkspace(StorageTestDaemonId, "/work/sub"),
                result = StableSetCwdResult.Success(
                    previous = SetCwdWorkspace(StorageTestDaemonId, "."),
                    updated = SetCwdWorkspace(StorageTestDaemonId, "/work/sub"),
                ),
            )
            val (_, seedFrontier) = owner1.beginTurn()
            val pendingIdx = owner1.commitIfAt(
                seedFrontier.revertClock,
                seedFrontier.turnClock,
                seedFrontier.mainTrackIndex,
                listOf(UnstableSnapshot(listOf(pending))),
            )
            assertEquals(1, pendingIdx)

            val sideEffectRuns = AtomicInteger(0)
            withRedisTurnNamespace { redis, ns ->
                assertEquals("ACCEPTED", ns.enqueue(redis, "cmd-run", "fp-run", "execute-pending"))
                assertEquals(1L, ns.startLease(redis, "lease-1", ttlMs = 150))
                val (_, frontier1) = owner1.beginTurn()
                assertEquals(TurnClock(2), frontier1.turnClock)
                assertEquals("execute-pending", ns.dequeueIfOwner(redis, "lease-1"))

                // Owner 1 executes the side effect once and commits settlement to PG, then crashes BEFORE releasing Redis lease.
                sideEffectRuns.incrementAndGet()
                val settledIdx = owner1.settlePendingIfAt(frontier1.revertClock, frontier1.turnClock, pending, completed)
                assertEquals(2, settledIdx)
                assertEquals("lease-1", ns.currentLease(redis))

                // Owner 2 takes over after lease expiry and converges from durable PG history.
                withTimeout(5.seconds) {
                    while (ns.startLease(redis, "lease-2", ttlMs = 5_000) == 0L) delay(15.milliseconds)
                }
                val (head2, frontier2) = owner2.beginTurn()
                assertEquals(TimelineHead(RevertClock(1), 2), head2)
                assertEquals(MainTrackFrontier(RevertClock(1), TurnClock(3), 2), frontier2)

                val latestUnstable = owner2.getLastCommitsIn(0..head2.headIndex, AgentCommitType.UnstableTypes, limit = 1)
                    .single().commit as UnstableSnapshot
                assertTrue(latestUnstable.events.isEmpty(), "Pending tool must already be settled in durable PG history")
                // Owner 2 sees zero pending records, so it does not re-execute side effects.
                if (latestUnstable.events.isNotEmpty()) {
                    sideEffectRuns.incrementAndGet()
                }
                assertEquals(1, sideEffectRuns.get())

                // Even an erroneous retry of settlePendingIfAt fails cleanly without mutating PG.
                assertFailsWith<PendingRecordMismatchException> {
                    owner2.settlePendingIfAt(frontier2.revertClock, frontier2.turnClock, pending, completed)
                }
                // Zombie Owner 1 is fenced in both PG and Redis.
                assertFailsWith<MainTrackFrontierMismatchException> {
                    owner1.commitIfAt(frontier1.revertClock, frontier1.turnClock, 2, listOf(userMsg("zombie")))
                }
                assertEquals(0L, ns.releaseIfOwner(redis, "lease-1"))
                assertEquals(1L, ns.releaseIfOwner(redis, "lease-2"))
            }
        }
    }

    test("EventRouter multi-key out-of-order concurrent await and emit has zero deadlocks and ANY produces single winner") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 12) { db ->
            val agentId = AgentId(104)
            db.seedAgent(agentId.value)
            val router = EventRouter(db)
            val sharedKeys = (0 until 8).map { "shared:key:$it" }

            coroutineScope {
                val start = CompletableDeferred<Unit>()
                val groups = List(64) { UUID.randomUUID() }
                // Register overlapping multi-key groups in reversed and rotated orders simultaneously.
                val awaitJobs = groups.mapIndexed { idx, groupId ->
                    async(Dispatchers.IO) {
                        start.await()
                        val rotated = when (idx % 4) {
                            0 -> sharedKeys
                            1 -> sharedKeys.reversed()
                            2 -> sharedKeys.drop(3) + sharedKeys.take(3)
                            else -> sharedKeys.filterIndexed { i, _ -> i % 2 == idx % 2 }.reversed()
                        }
                        router.await(EventAwaitRequest(groupId, rotated, agentId, epoch = 1, pendingCallId = "call-$idx"))
                    }
                }
                val emitJobs = sharedKeys.shuffled().map { key ->
                    async(Dispatchers.IO) {
                        start.await()
                        router.emit(key, JsonPrimitive("payload-$key"))
                    }
                }
                start.complete(Unit)
                withTimeout(15.seconds) {
                    awaitJobs.awaitAll()
                    emitJobs.awaitAll()
                }
                // Every single group must have exactly one deterministic Won outcome and zero leftover waiters.
                for (groupId in groups) {
                    val result = assertIs<EventSelectResult.Won>(router.read(groupId))
                    assertEquals(JsonPrimitive("payload-${result.eventKey}"), result.payload)
                }
                assertEquals(0, db.countRows("pending_event_waiters"))
                assertEquals(groups.size, db.countRows("await_select_groups", "status = 'WON'"))
                assertEquals(groups.size, db.countRows("pg_wakeup_outbox"))
            }

            // Explicit ANY race on a single pre-registered select group: 8 emitters fire simultaneously.
            val anyGroup = UUID.randomUUID()
            val anyKeys = (0 until 8).map { "any:race:$it" }
            assertEquals(
                EventSelectResult.Pending,
                router.await(EventAwaitRequest(anyGroup, anyKeys.reversed(), agentId, epoch = 1, pendingCallId = "any-call")),
            )
            coroutineScope {
                val barrier = CompletableDeferred<Unit>()
                val racers = anyKeys.map { key ->
                    async(Dispatchers.IO) {
                        barrier.await()
                        router.emit(key, JsonPrimitive("win-$key"))
                    }
                }
                barrier.complete(Unit)
                withTimeout(10.seconds) { racers.awaitAll() }
            }
            val winner = assertIs<EventSelectResult.Won>(router.read(anyGroup))
            assertTrue(winner.eventKey in anyKeys)
            assertEquals(JsonPrimitive("win-${winner.eventKey}"), winner.payload)
            assertEquals(0, db.countRows("pending_event_waiters", "select_group_id = '$anyGroup'"))
            assertEquals(1, db.countRows("pg_wakeup_outbox", "command_id = '$anyGroup'"))
        }
    }

    test("EventRouter pre-emitted event resolves await immediately without waiters and ignores later overwrites") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val agentId = AgentId(105)
            db.seedAgent(agentId.value)
            val router = EventRouter(db)

            val preKey = "terminal:term-fast:exited"
            val firstPayload = buildJsonObject { put("exitCode", JsonPrimitive(0)) }
            val secondPayload = buildJsonObject { put("exitCode", JsonPrimitive(99)) }
            router.emit(preKey, firstPayload)
            // Re-emitting an already-resolved promise must keep the first latched payload.
            router.emit(preKey, secondPayload)

            val groupId = UUID.randomUUID()
            val immediate = router.await(
                EventAwaitRequest(
                    selectGroupId = groupId,
                    eventKeys = listOf("unresolved:key", preKey, "another:unresolved"),
                    agentId = agentId,
                    epoch = 1,
                    pendingCallId = "pre-hit-call",
                ),
            )
            assertEquals(EventSelectResult.Won(preKey, firstPayload), immediate)
            assertEquals(immediate, router.read(groupId))
            assertEquals(0, db.countRows("pending_event_waiters", "select_group_id = '$groupId'"))
            assertEquals(1, db.countRows("pg_wakeup_outbox", "command_id = '$groupId'"))
            // Reattaching to the same group replays the same durable winner without adding outbox rows.
            assertEquals(immediate, router.await(EventAwaitRequest(groupId, listOf("other"), agentId, epoch = 1)))
            assertEquals(1, db.countRows("pg_wakeup_outbox", "command_id = '$groupId'"))
        }
    }

    test("EventRouter cold-restart wakes parked agents via pg_wakeup_outbox for terminal, subagent, ask, schedule and timeout") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 10) { db ->
            val agentId = AgentId(106)
            db.seedAgent(agentId.value)
            val storage = PostgresAgentStorage.open(db, agentId)
            storage.initialize(testSettings("cold-restart"))

            val terminalGroup = UUID.randomUUID()
            val subagentGroup = UUID.randomUUID()
            val askGroup = UUID.randomUUID()
            val timeoutGroup = UUID.randomUUID()
            val scheduleCommandId = "schedule-wake-${UUID.randomUUID()}"

            val askQuestions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Restart", "Continue?")))
            val askResponse = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("proceed"))))
            val askEntry = storage.createAskUser(askQuestions, Clock.System.now(), AskUserDeliveryMode.SynchronousCli, RevertClock(1))
            val askKey = EventRouter.askUserAnsweredEventKey(agentId, 1L, askEntry.askId.value.toString())

            // Phase 1: Register parked AwaitPending groups, then shut down all backend workers (cold state).
            val coldRouter = EventRouter(db)
            assertEquals(
                EventSelectResult.Pending,
                coldRouter.await(EventAwaitRequest(terminalGroup, listOf("terminal:t1:exited"), agentId, 1, "call-term")),
            )
            assertEquals(
                EventSelectResult.Pending,
                coldRouter.await(EventAwaitRequest(subagentGroup, listOf("agent:202:completed"), agentId, 1, "call-sub")),
            )
            assertEquals(
                EventSelectResult.Pending,
                coldRouter.await(EventAwaitRequest(askGroup, listOf(askKey), agentId, 1, "call-ask")),
            )
            assertEquals(
                EventSelectResult.Pending,
                coldRouter.await(
                    EventAwaitRequest(
                        timeoutGroup,
                        listOf("never:fires"),
                        agentId,
                        1,
                        "call-timeout",
                        timeoutAt = Clock.System.now() + 80.milliseconds,
                    ),
                ),
            )

            // Phase 2: While backend workers are completely offline, producers commit events and schedule outbox rows.
            coldRouter.emit("terminal:t1:exited", buildJsonObject { put("status", JsonPrimitive("exited")) })
            coldRouter.emit("agent:202:completed", buildJsonObject { put("childAgentId", JsonPrimitive(202)) })
            storage.answerAskUser(askEntry.askId, askResponse, Clock.System.now(), RevertClock(1)) { _, revertClock ->
                coldRouter.emitInTransaction(
                    this,
                    EventRouter.askUserAnsweredEventKey(agentId, revertClock.value, askEntry.askId.value.toString()),
                    JsonPrimitive("proceed"),
                )
            }
            db.suspendTransaction {
                val conn = connection.connection as java.sql.Connection
                conn.prepareStatement(
                    """
                    INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, created_at)
                    VALUES (?, ?, ?, statement_timestamp())
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.setInt(1, agentId.value)
                    stmt.setString(2, scheduleCommandId)
                    stmt.setString(3, """{"type":"schedule","scheduleId":7}""")
                    stmt.executeUpdate()
                }
            }
            // Let the timeout group pass its deadline while offline.
            delay(120.milliseconds)
            assertEquals(4, db.countRows("pg_wakeup_outbox"))

            // Phase 3: Cold restart with a brand-new router, listener, and worker delivering to real Redis 7.
            // Inject a crash-after-Redis-admission on the very first delivery to also prove idempotent redelivery!
            withRedisTurnNamespace { redis, ns ->
                coroutineScope {
                    val freshRouter = EventRouter(db)
                    val firstCrashInjected = CompletableDeferred<Unit>()
                    var injectedFailure = false
                    EventRouterNotifications(db, freshRouter, this).use { notifications ->
                        EventRouterWorkers(
                            db,
                            freshRouter,
                            this,
                            notifications,
                            delivery = { entry ->
                                assertEquals("ACCEPTED", ns.enqueue(redis, entry.commandId, "fp-${entry.commandId}", entry.payload.toString()))
                                if (!injectedFailure) {
                                    injectedFailure = true
                                    firstCrashInjected.complete(Unit)
                                    error("simulated crash after Redis admission before outbox DELETE")
                                }
                            },
                            outboxSweepInterval = 40.milliseconds,
                        ).use {
                            withTimeout(10.seconds) { firstCrashInjected.await() }
                        }

                        // Second cold restart drains all 5 wakeups (including the timeout resolved on restart) cleanly.
                        EventRouterWorkers(
                            db,
                            freshRouter,
                            this,
                            notifications,
                            delivery = { entry ->
                                assertEquals("ACCEPTED", ns.enqueue(redis, entry.commandId, "fp-${entry.commandId}", entry.payload.toString()))
                            },
                            outboxSweepInterval = 30.milliseconds,
                        ).use {
                            withTimeout(10.seconds) {
                                while (
                                    freshRouter.read(timeoutGroup) == EventSelectResult.Pending ||
                                    db.countRows("pg_wakeup_outbox") != 0
                                ) {
                                    delay(20.milliseconds)
                                }
                            }
                        }
                    }

                    assertEquals(EventSelectResult.Won(EventRouter.TIMEOUT_EVENT_KEY, JsonNull), freshRouter.read(timeoutGroup))
                    assertEquals(0, db.countRows("pg_wakeup_outbox"))
                    assertEquals(0, db.countRows("pending_event_waiters"))

                    val delivered = ns.listQueue(redis)
                    assertEquals(5, delivered.size, "All 5 wakeup sources must be delivered exactly once to Redis: $delivered")
                    assertTrue(delivered.any { "call-term" in it })
                    assertTrue(delivered.any { "call-sub" in it })
                    assertTrue(delivered.any { "call-ask" in it })
                    assertTrue(delivered.any { "call-timeout" in it })
                    assertTrue(delivered.any { "\"schedule\"" in it })
                }
            }
        }
    }

    test("EventRouter revertTo atomically cancels agent waiters under concurrent await and emit without affecting other agents") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 10) { db ->
            val agentA = AgentId(107)
            val agentB = AgentId(108)
            db.seedAgent(agentA.value)
            db.seedAgent(agentB.value)
            val storageA = PostgresAgentStorage.open(db, agentA)
            storageA.initialize(testSettings("revert-a"))
            val (_, frontier) = storageA.beginTurn()
            storageA.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(userMsg("to-revert")))

            val router = EventRouter(db)
            val pendingA1 = UUID.randomUUID()
            val pendingA2 = UUID.randomUUID()
            val wonA = UUID.randomUUID()
            val pendingB = UUID.randomUUID()
            val racingA = UUID.randomUUID()

            assertEquals(EventSelectResult.Pending, router.await(EventAwaitRequest(pendingA1, listOf("k-a1", "k-shared"), agentA, 1, "c1")))
            assertEquals(EventSelectResult.Pending, router.await(EventAwaitRequest(pendingA2, listOf("k-a2"), agentA, 1, "c2")))
            router.emit("k-won-a", JsonPrimitive("already-won"))
            assertEquals(
                EventSelectResult.Won("k-won-a", JsonPrimitive("already-won")),
                router.await(EventAwaitRequest(wonA, listOf("k-won-a"), agentA, 1, "c-won")),
            )
            assertEquals(EventSelectResult.Pending, router.await(EventAwaitRequest(pendingB, listOf("k-shared", "k-b"), agentB, 1, "cb")))

            // Race revertTo against a stale-epoch await on agent A and an unrelated emit on another key.
            coroutineScope {
                val start = CompletableDeferred<Unit>()
                val revertJob = async(Dispatchers.IO) {
                    start.await()
                    storageA.revertTo(frontier.revertClock, frontier.turnClock, 0)
                }
                val staleAwaitJob = async(Dispatchers.IO) {
                    start.await()
                    router.await(EventAwaitRequest(racingA, listOf("k-race"), agentA, epoch = 1, pendingCallId = "c-race"))
                }
                val unrelatedEmitJob = async(Dispatchers.IO) {
                    start.await()
                    router.emit("k-unrelated", JsonPrimitive("ok"))
                }
                start.complete(Unit)
                val revertedHead = withTimeout(10.seconds) { revertJob.await() }
                assertEquals(TimelineHead(RevertClock(2), 0), revertedHead)
                staleAwaitJob.await()
                unrelatedEmitJob.await()
            }

            // All pending groups for agent A are cancelled and have zero leftover waiters; previously WON stays WON.
            assertEquals(EventSelectResult.Cancelled, router.read(pendingA1))
            assertEquals(EventSelectResult.Cancelled, router.read(pendingA2))
            assertEquals(EventSelectResult.Won("k-won-a", JsonPrimitive("already-won")), router.read(wonA))
            val racingState = router.read(racingA)
            assertTrue(racingState == null || racingState == EventSelectResult.Cancelled, "Unexpected racingA state: $racingState")
            assertEquals(0, db.countRows("pending_event_waiters", "awake_agent_id = ${agentA.value}"))

            // Agent B's pending group and waiters remain intact and win normally on emit.
            assertEquals(EventSelectResult.Pending, router.read(pendingB))
            router.emit("k-shared", JsonPrimitive("for-b"))
            assertEquals(EventSelectResult.Won("k-shared", JsonPrimitive("for-b")), router.read(pendingB))
            assertEquals(EventSelectResult.Cancelled, router.read(pendingA1))
        }
    }

    test("same cache_nonce multi-turn agent_stopped uses level plus monotonic turnClock edge without latching stale stops") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 10) { db ->
            val agentId = AgentId(109)
            db.seedAgent(agentId.value)
            val storage = PostgresAgentStorage.open(db, agentId)
            storage.initialize(testSettings("stopped-edge"))
            val router = EventRouter(db)

            fun stoppedKey(turnClock: Long) = "agent:${agentId.value}:turn:$turnClock:stopped"

            // Turn 1 starts at cache_nonce = 1, turn_clock = 1.
            val (_, f1) = storage.beginTurn()
            assertEquals(RevertClock(1), f1.revertClock)
            assertEquals(TurnClock(1), f1.turnClock)

            val groupId = UUID.randomUUID()
            assertEquals(EventSelectResult.Pending, router.await(EventAwaitRequest(groupId, listOf(stoppedKey(1)))))

            coroutineScope {
                EventRouterNotifications(db, router, this).use { notifications ->
                    // Turn 1 stops and emits stopped edge, but Turn 2 has ALREADY started at the SAME cache_nonce = 1.
                    router.emit(stoppedKey(1), JsonNull)
                    val (_, f2) = storage.beginTurn()
                    assertEquals(RevertClock(1), f2.revertClock)
                    assertEquals(TurnClock(2), f2.turnClock)

                    // Stopped edge MUST NOT auto-win the select group; group remains Pending.
                    assertEquals(EventSelectResult.Pending, router.read(groupId))
                    assertEquals(0, db.countRows("pg_wakeup_outbox"))

                    // A fresh observer registering after Turn 1 already emitted its stopped edge MUST NOT auto-latch.
                    val lateObserver = UUID.randomUUID()
                    assertEquals(EventSelectResult.Pending, router.await(EventAwaitRequest(lateObserver, listOf(stoppedKey(1)))))

                    // Turn 3 also starts at the same cache_nonce = 1.
                    val (_, f3) = storage.beginTurn()
                    assertEquals(RevertClock(1), f3.revertClock)
                    assertEquals(TurnClock(3), f3.turnClock)

                    // Concurrent observers rearming to Turn 2 and Turn 3 must advance monotonically to Turn 3 (never regress).
                    val start = CompletableDeferred<Unit>()
                    val r2 = async(Dispatchers.IO) {
                        start.await()
                        router.rearm(groupId, stoppedKey(1), stoppedKey(2))
                    }
                    val r3 = async(Dispatchers.IO) {
                        start.await()
                        router.rearm(groupId, stoppedKey(1), stoppedKey(3))
                    }
                    start.complete(Unit)
                    assertEquals(EventSelectResult.Pending, r2.await())
                    assertEquals(EventSelectResult.Pending, r3.await())

                    val armedKey = db.suspendTransaction {
                        exec("SELECT event_key FROM pending_event_waiters WHERE select_group_id = '$groupId'") { rs ->
                            check(rs.next())
                            val key = rs.getString(1)
                            check(!rs.next())
                            key
                        }
                    }
                    assertEquals(stoppedKey(3), armedKey)

                    // Stale edges from Turn 1 and Turn 2 do not resolve the group.
                    router.emit(stoppedKey(1), JsonNull)
                    router.emit(stoppedKey(2), JsonNull)
                    assertEquals(EventSelectResult.Pending, router.read(groupId))

                    // Turn 3 stops -> LISTEN wakes observer, observer confirms idle level and calls resolve().
                    val resolved = notifications.withSubscription(groupId) { signals ->
                        val emitJob = async {
                            delay(25.milliseconds)
                            router.emit(stoppedKey(3), JsonNull)
                        }
                        withTimeout(5.seconds) {
                            signals.receive()
                            // Still pending until observer confirms the level and commits resolve().
                            assertEquals(EventSelectResult.Pending, router.read(groupId))
                            val payload = buildJsonObject {
                                put("cacheNonce", JsonPrimitive(f3.revertClock.value))
                                put("turnClock", JsonPrimitive(f3.turnClock.value))
                            }
                            val won = router.resolve(groupId, stoppedKey(3), payload)
                            emitJob.await()
                            assertIs<EventSelectResult.Won>(won)
                        }
                    }
                    assertEquals(stoppedKey(3), resolved.eventKey)
                    assertEquals(1L, resolved.payload.jsonObject.getValue("cacheNonce").jsonPrimitive.content.toLong())
                    assertEquals(3L, resolved.payload.jsonObject.getValue("turnClock").jsonPrimitive.content.toLong())
                    assertEquals(resolved, router.read(groupId))
                    assertEquals(0, db.countRows("pending_event_waiters", "select_group_id = '$groupId'"))
                    // Rearming a terminal group never reopens it.
                    assertEquals(resolved, router.rearm(groupId, stoppedKey(3), stoppedKey(4)))
                }
            }
        }
    }
}

internal fun PostgresDatabase.seedAgent(id: Int) {
    transaction {
        insertTestAgent(id)
        insertTestSession(id)
    }
}

internal fun testSettings(model: String): KodexAgentSettings = KodexAgentSettings(
    cwd = AgentCwd(StorageTestDaemonId, "."),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId(model))),
)

internal fun userMsg(text: String): StableUserMessage =
    StableUserMessage(listOf(ContentItem.InputText(text)))

internal suspend fun PostgresDatabase.countRows(table: String, where: String = "true"): Int =
    suspendTransaction {
        exec("SELECT count(*) FROM $table WHERE $where") { rows ->
            check(rows.next())
            rows.getInt(1)
        } ?: error("Count query failed for $table")
    }

internal class RedisTurnNamespace(val prefix: String) {
    val queueKey: String = "$prefix:controls"
    val leaseKey: String = "$prefix:turn"
    private val admissionPrefix: String = "$prefix:admission:"
    private val trackedAdmissionKeys = mutableSetOf<String>()

    fun admissionKey(commandId: String): String = "$admissionPrefix$commandId".also {
        synchronized(trackedAdmissionKeys) { trackedAdmissionKeys += it }
    }

    suspend fun enqueue(redis: RealRedisClient, commandId: String, fingerprint: String, payload: String): String {
        val script = """
            local existing = redis.call('GET', KEYS[1])
            if existing then
              if existing == ARGV[1] then return 'ACCEPTED' end
              return 'CONFLICT'
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', 60000)
            redis.call('RPUSH', KEYS[2], ARGV[2])
            return 'ACCEPTED'
        """.trimIndent()
        return redis.command("EVAL", script, "2", admissionKey(commandId), queueKey, fingerprint, payload) as String
    }

    suspend fun startLease(redis: RealRedisClient, leaseId: String, ttlMs: Long): Long {
        val reply = redis.command("SET", leaseKey, leaseId, "NX", "PX", ttlMs.toString())
        return if (reply == "OK") 1L else 0L
    }

    suspend fun currentLease(redis: RealRedisClient): String? =
        redis.command("GET", leaseKey) as String?

    suspend fun peekHead(redis: RealRedisClient): String? =
        redis.command("LINDEX", queueKey, "0") as String?

    suspend fun dequeueIfOwner(redis: RealRedisClient, leaseId: String): String? {
        val script = """
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return nil end
            return redis.call('LPOP', KEYS[2])
        """.trimIndent()
        return redis.command("EVAL", script, "2", leaseKey, queueKey, leaseId) as String?
    }

    suspend fun releaseIfOwner(redis: RealRedisClient, leaseId: String): Long {
        val script = """
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            return redis.call('DEL', KEYS[1])
        """.trimIndent()
        return redis.command("EVAL", script, "1", leaseKey, leaseId) as Long
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun listQueue(redis: RealRedisClient): List<String> =
        (redis.command("LRANGE", queueKey, "0", "-1") as List<String?>).map { checkNotNull(it) }

    suspend fun cleanup(redis: RealRedisClient) {
        val keys = buildList {
            add(queueKey)
            add(leaseKey)
            synchronized(trackedAdmissionKeys) { addAll(trackedAdmissionKeys) }
        }
        if (keys.isNotEmpty()) {
            redis.command("DEL", *keys.toTypedArray())
        }
    }
}

internal suspend inline fun <T> withRedisTurnNamespace(
    block: suspend (RealRedisClient, RedisTurnNamespace) -> T,
): T {
    val redis = RealRedisClient.fromEnv()
    val ns = RedisTurnNamespace("kodex:q05c:dual:${UUID.randomUUID()}")
    return try {
        block(redis, ns)
    } finally {
        ns.cleanup(redis)
    }
}

/** Minimal synchronous RESP2 client for real Redis 7 integration tests in `:agent-storage-postgres`. */
internal class RealRedisClient(
    private val host: String,
    private val port: Int,
    private val password: String?,
) {
    suspend fun command(vararg args: String): Any? = withContext(Dispatchers.IO) {
        Socket(host, port).use { socket ->
            socket.soTimeout = 5_000
            val out = socket.getOutputStream().buffered()
            val input = BufferedInputStream(socket.getInputStream())
            if (!password.isNullOrEmpty()) {
                writeResp(out, arrayOf("AUTH", password))
                readResp(input)
            }
            writeResp(out, args)
            readResp(input)
        }
    }

    private fun writeResp(out: java.io.OutputStream, args: Array<out String>) {
        out.write("*${args.size}\r\n".encodeToByteArray())
        for (arg in args) {
            val bytes = arg.encodeToByteArray()
            out.write("\$${bytes.size}\r\n".encodeToByteArray())
            out.write(bytes)
            out.write("\r\n".encodeToByteArray())
        }
        out.flush()
    }

    private fun readResp(input: BufferedInputStream): Any? {
        val prefix = input.read()
        check(prefix >= 0) { "Unexpected EOF from Redis at $host:$port" }
        return when (prefix.toChar()) {
            '+' -> readLine(input)
            '-' -> error("Redis error from $host:$port: ${readLine(input)}")
            ':' -> readLine(input).toLong()
            '$' -> {
                val len = readLine(input).toInt()
                if (len < 0) null
                else {
                    val buf = ByteArray(len)
                    var read = 0
                    while (read < len) {
                        val n = input.read(buf, read, len - read)
                        check(n >= 0) { "Unexpected EOF reading Redis bulk string" }
                        read += n
                    }
                    check(input.read() == '\r'.code && input.read() == '\n'.code) { "Malformed Redis bulk terminator" }
                    buf.decodeToString()
                }
            }
            '*' -> {
                val count = readLine(input).toInt()
                if (count < 0) null else List(count) { readResp(input) }
            }
            else -> error("Unsupported RESP prefix: ${prefix.toChar()}")
        }
    }

    private fun readLine(input: BufferedInputStream): String {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            check(b >= 0) { "Unexpected EOF reading Redis line" }
            if (b == '\r'.code) {
                check(input.read() == '\n'.code) { "Expected LF after CR in RESP line" }
                return bytes.toByteArray().decodeToString()
            }
            bytes.write(b)
        }
    }

    companion object {
        fun fromEnv(): RealRedisClient {
            val uri = System.getenv("KODEX_TEST_REDIS_URI")?.takeIf(String::isNotBlank)
            val envPassword = System.getenv("KODEX_TEST_REDIS_PASSWORD")?.takeIf(String::isNotBlank)
            if (uri != null) {
                val parsed = URI.create(uri)
                val host = parsed.host?.takeIf(String::isNotBlank) ?: "127.0.0.1"
                val port = if (parsed.port > 0) parsed.port else 6379
                val uriPassword = parsed.userInfo?.substringAfter(':', "")?.takeIf(String::isNotBlank)
                return RealRedisClient(host, port, envPassword ?: uriPassword)
            }
            val port = System.getenv("KODEX_TEST_REDIS_PORT")?.toIntOrNull()
                ?: error("KODEX_TEST_REDIS_URI or KODEX_TEST_REDIS_PORT must be set to run dual-storage tests.")
            return RealRedisClient("127.0.0.1", port, envPassword)
        }
    }
}
