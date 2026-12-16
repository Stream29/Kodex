@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventWaitMode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.OrphanWaitEvidence
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.UnconsumedResolvedWait
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.tool.spawnterminal.BoundTerminalRecoveryResult
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventBody
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventJson
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventRecordPayload
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.TerminalPreparingPayload
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.WakeupOutboxWorker
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.insertTerminalPreparingEventInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ownerEventCommandId
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.registerOwnerInterestInTx
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalMaxRetainedBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import java.sql.Connection
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

val environmentTerminalStoreBufferTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val sharedRedis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    test("two stores claim each due terminal once, prune stale deadlines and keep the shared connection open") {
        withIsolatedRedisNamespaces(sharedRedis(), prefix = "term_kill_batch") { redis, ns ->
            val env = EnvironmentId("deadline-env")
            val prefix = ns.terminalKeyPrefix
            val conn = redis.connectBytes()
            EnvironmentTerminalStore(redis, redis.bus, prefix).use { a ->
                suspend fun start(ttl: Long) = a.createPendingRunning(
                    environmentId = env, command = "sleep 60", cwd = "/", ttlSeconds = ttl,
                ).ref
                val due = List(4) { start(10) }
                val later = start(60)
                val now = Clock.System.now() + 20.seconds
                val commands = redis.connectStrings().async()
                val key = "$prefix:meta:${later.value}"
                assertNull(commands.hget(key, "environmentName").awaitRedisCancellable())
                assertEquals(env.value, commands.hget(key, "environmentId").awaitRedisCancellable())
                commands.zadd("$prefix:hard-deadlines", 1.0, EnvironmentTerminalRef.random().value).awaitRedisCancellable()
                EnvironmentTerminalStore(redis, redis.bus, prefix).use { b ->
                    val claims = coroutineScope {
                        val first = async { a.reapHardDeadlines(now) }
                        b.reapHardDeadlines(now) + first.await()
                    }
                    assertEquals(due.size, claims.size)
                    assertEquals(due.map { it to env }.toSet(), claims.toSet())
                    assertEquals(listOf(later.value), commands.zrange("$prefix:hard-deadlines", 0L, -1L).awaitRedisCancellable())
                }
                assertTrue(conn === redis.connectBytes() && conn.isOpen)
                assertEquals(TerminalLifecycle.Running, a.get(later)?.lifecycle)
                for (ref in due) {
                    assertEquals(TerminalLifecycle.Killed, a.get(ref)?.lifecycle)
                    assertFalse(a.markKilled(ref))
                    assertEquals(TerminalHttpReportResult.Gone, a.acceptHttpReport(ref, env, 0uL, byteArrayOf(), null))
                }
            }
        }
    }

    test("Redis fences expired, extended and metadata-less preparing tickets before dispatch") {
        withIsolatedRedisNamespaces(sharedRedis(), prefix = "term_deadline") { redis, ns ->
            EnvironmentTerminalStore(redis, redis.bus, ns.terminalKeyPrefix).use { store ->
                val ref = EnvironmentTerminalRef.random()
                val deadline = (Clock.System.now() + 1.minutes).toEpochMilliseconds()
                suspend fun reserve(at: Long) = store.reserveTerminalTicket(
                    ref, "ticket", EnvironmentId("device"), command = "true", cwd = "/",
                    prepareDeadlineEpochMs = at,
                )
                assertFailsWith<IllegalStateException> { reserve(1L) }
                reserve(deadline)
                assertFalse(store.claimDispatchTicket(ref, "ticket", 1L))
                assertFalse(store.claimDispatchTicket(ref, "ticket", deadline + 1))
                assertFalse(store.claimDispatchTicket(ref, "ticket"))
                redis.connectStrings().let {
                    it.async().del("${ns.terminalKeyPrefix}:meta:${ref.value}").awaitRedisCancellable()
                }
                assertFalse(store.claimDispatchTicket(ref, "ticket", deadline))
            }
        }
    }

    test("bound recovery never dispatches; an external wait uses the PG outcome without Redis metadata") {
        withIsolatedTurnPostgres(adminPool()) { database ->
            withIsolatedRedisNamespacesOnHeldSlot(sharedRedis(), prefix = "term_recover") { redis, ns ->
                EnvironmentTerminalStore(redis, redis.bus, ns.terminalKeyPrefix).use { store ->
                    val env = EnvironmentId("recover-device")
                    val args = SpawnTerminalArguments("true", "recover", 1L)
                    val client = RemoteSpawnTerminalClient(
                        targetProvider = { error("Recovery must never contact the gateway") },
                        terminalStoreProvider = { store }, databaseProvider = { database },
                    )
                    suspend fun prepare(ticket: String): EnvironmentTerminalRef {
                        val ref = EnvironmentTerminalRef.random()
                        database.suspendTransaction {
                            insertTerminalPreparingEventInTx(ref, TerminalPreparingPayload(ticket, env.value), Clock.System.now() + 5.minutes)
                        }
                        store.reserveTerminalTicket(ref, ticket, env, command = args.cmd, cwd = "/")
                        return ref
                    }
                    val frozen = prepare("frozen")
                    assertIs<BoundTerminalRecoveryResult.UnknownOutcome>(client.recoverBoundTerminal(args, frozen, "frozen"))
                    assertFalse(store.claimDispatchTicket(frozen, "frozen"))
                    assertNull(database.readDynamicEventRow(DynamicEventId.Exited(frozen).encode()))
                    val ref = prepare("claimed")
                    assertTrue(store.claimDispatchTicket(ref, "claimed"))
                    assertIs<BoundTerminalRecoveryResult.UnknownOutcome>(client.recoverBoundTerminal(args, ref, "claimed"))
                    assertTrue(confirmTerminalStartedInPg(database, ref, "claimed"))
                    assertIs<BoundTerminalRecoveryResult.UnknownOutcome>(client.recoverBoundTerminal(args, ref, "other"))
                    assertEquals(BoundTerminalRecoveryResult.Running, client.recoverBoundTerminal(args, ref, "claimed"))
                    assertEquals(TerminalLifecycle.Running, database.awaitTerminalExit(ref, 1L))
                    store.acceptHttpReport(ref, env, 0uL, "done".encodeToByteArray(), 7)
                    assertEquals(1, store.drainTerminalExitOutbox(database))
                    redis.connectStrings().let {
                        it.async().del("${ns.terminalKeyPrefix}:meta:${ref.value}").awaitRedisCancellable()
                    }
                    assertEquals(TerminalLifecycle.Exited(7), database.awaitTerminalExit(ref, 5L))
                    val result = assertIs<BoundTerminalRecoveryResult.Exited>(client.recoverBoundTerminal(args, ref, "claimed"))
                    assertEquals(TerminalExecutionStatus.Exited, result.output.status)
                    assertEquals(7, result.output.exitCode)
                    assertEquals("", result.output.output)

                    val stale = prepare("stale")
                    assertTrue(store.claimDispatchTicket(stale, "stale"))
                    store.markKilled(stale)
                    redis.connectStrings().let {
                        val key = "${ns.terminalKeyPrefix}:terminal-event-outbox"
                        val raw = checkNotNull(it.async().hget(key, stale.value).awaitRedisCancellable())
                        val altered = raw.replace("\"version\":2", "\"version\":3")
                        assertTrue(altered != raw)
                        it.async().hset(key, stale.value, altered).awaitRedisCancellable()
                        assertEquals(0, store.drainTerminalExitOutbox(database))
                        assertNull(it.async().hget(key, stale.value).awaitRedisCancellable())
                    }
                    assertNull(assertNotNull(database.readDynamicEventRow(DynamicEventId.Exited(stale).encode())).occurredAt)
                }
            }
        }
    }

    test("a full live first page cannot starve unclosed turns; retry controls count as delivery evidence") {
        withIsolatedTurnPostgres(adminPool()) { database ->
            InMemoryTurnStore().use { turns ->
                val live = AgentId(11)
                val lost = AgentId(12)
                database.seedTurnTestAgent(live).beginTurn(leaseId = "live")
                database.seedTurnTestAgent(lost).beginTurn(leaseId = "lost")
                turns.startTurn(live, TurnLeaseId("live"))
                assertEquals(1, reconcileUnclosedTurnsOnce(database, turns, batchLimit = 1))
                val wait = UnconsumedResolvedWait(AwaitId(7L), lost, EventWaitMode.Builtin, false, null)
                assertEquals(OrphanWaitEvidence.Uncertain, inspectOrphanWait(database, turns, wait))
                turns.enqueueControl(
                    lost,
                    TurnControl.BuiltinAwaitEvent(
                        commandId = "wait-retry:7:42",
                        targetEpoch = io.github.stream29.kodex.agentstorage.contract.RevertClock(1L),
                        awaitId = AwaitId(7L),
                        callId = "call-7",
                        outcome = io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome.TimedOut(
                            eventId = "await:7:timeout",
                            occurredAt = kotlin.time.Instant.fromEpochMilliseconds(1_000L),
                        ),
                    ),
                )
                assertEquals(OrphanWaitEvidence.StillInQueueOrAdmitted, inspectOrphanWait(database, turns, wait))
            }
        }
    }

    test("Redis retains a 256 KiB UTF-8-aligned head and tail, paginates exact omission, and enforces idempotency/409/403/410") {
        withIsolatedRedisNamespaces(sharedRedis(), prefix = "term_buf") { redis, namespaces ->
            EnvironmentTerminalStore(redis, redis.bus, namespace = namespaces.terminalKeyPrefix).use { store ->
                val env = EnvironmentId("buffer-device")
                val wrongEnv = EnvironmentId("other-device")
                val ref = store.createPendingRunning(
                    environmentId = env,
                    command = "build",
                    cwd = "/work",
                    shell = "bash",
                ).ref
                val capacity = EnvironmentTerminalMaxRetainedBytes
                assertEquals(256 * 1024, capacity)
                val budget = capacity / 10
                val source = ByteArray(capacity + 32_000) { 'x'.code.toByte() }
                val rune = "界".encodeToByteArray()
                rune.copyInto(source, budget - 1)
                rune.copyInto(source, source.size - budget - 1)

                // Ownership check: wrong environment is forbidden (403).
                assertEquals(
                    TerminalHttpReportResult.Forbidden,
                    store.acceptHttpReport(ref, wrongEnv, 0uL, byteArrayOf(1), null),
                )

                // Offset ahead of current byte count returns 409 Conflict with expectedOffset.
                assertEquals(
                    TerminalHttpReportResult.Conflict(0uL),
                    store.acceptHttpReport(ref, env, 5uL, byteArrayOf(1), null),
                )

                // Split an HTTP report inside the first rune.
                val firstAcc = assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(ref, env, 0uL, source.copyOfRange(0, budget + 1), null),
                )
                assertEquals((budget + 1).toULong(), firstAcc.acceptedOffset)
                // Idempotent duplicate retry at offset 0 does not double-append.
                val dupAcc = assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(ref, env, 0uL, source.copyOfRange(0, budget + 1), null),
                )
                assertEquals((budget + 1).toULong(), dupAcc.acceptedOffset)

                val before = store.slice(ref)
                assertEquals((budget - 1).toULong(), before.nextOffset)
                assertEquals((budget + 1).toULong(), before.totalByteCount)

                assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(ref, env, (budget + 1).toULong(), source.copyOfRange(budget + 1, capacity), null),
                )
                assertEquals(capacity.toULong(), store.slice(ref).head.size.toULong())
                assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(ref, env, capacity.toULong(), source.copyOfRange(capacity, source.size), null),
                )

                val headEnd = budget - 1
                val tailStart = source.size - budget + 2
                val slice = store.slice(ref)
                assertContentEquals(source.copyOfRange(0, headEnd), slice.head)
                assertContentEquals(source.copyOfRange(tailStart, source.size), slice.tail)
                assertEquals((tailStart - headEnd).toULong(), slice.omittedByteCount)
                assertEquals(source.size.toULong(), slice.nextOffset)
                assertEquals(slice, store.slice(ref))
                assertEquals(0uL, store.slice(ref, 0u, headEnd.toUInt()).omittedByteCount)
                val gapPage = store.slice(ref, (headEnd + 7).toULong(), 4u)
                assertEquals((tailStart - headEnd - 7).toULong(), gapPage.omittedByteCount)
                assertEquals((tailStart + 4).toULong(), gapPage.nextOffset)
                assertEquals("xxxx", gapPage.tail.decodeToString(throwOnInvalidSequence = true))

                // Final exit report seals Exited; retrying with exitCode is idempotent 200; heartbeat without exitCode gets 410.
                assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(ref, env, source.size.toULong(), ByteArray(0), exitCode = 7),
                )
                assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(ref, env, source.size.toULong(), ByteArray(0), exitCode = 7),
                )
                assertEquals(
                    TerminalHttpReportResult.Gone,
                    store.acceptHttpReport(ref, env, source.size.toULong(), ByteArray(0), exitCode = null),
                )

                val followed = withTimeout(5.seconds) { store.followOutput(ref, 0u).toList() }
                assertEquals(source.size.toULong(), followed.last().slice.nextOffset)
                assertEquals(TerminalLifecycle.Exited(7), followed.last().lifecycle)
                val text = followed.joinToString("") { it.slice.renderedBytes().decodeToString() }
                assertTrue("${slice.omittedByteCount} bytes omitted" in text)
                assertFalse('\uFFFD' in text)
            }
        }
    }

    test("terminal exit bridge emits DynamicEventId.Exited for notifyOnExit=false and ownerless terminals, omits their owner steer, and skips rolled-back spawns") {
        withIsolatedTurnPostgres(adminPool()) { database ->
            withIsolatedRedisNamespacesOnHeldSlot(sharedRedis(), prefix = "term_outbox") { redis, namespaces ->
                val keyPrefix = namespaces.terminalKeyPrefix
                val env = EnvironmentId("kill-device")
                val agent = AgentId(7)
                val completedAgent = AgentId(8)
                val missingAgent = AgentId(404)
                database.seedTurnTestAgent(agent)
                database.seedTurnTestAgent(completedAgent, parent = agent, completed = true)

                val killedRefs: List<EnvironmentTerminalRef>
                val asyncExit: EnvironmentTerminalRef
                val silent: EnvironmentTerminalRef
                val ownerless: EnvironmentTerminalRef
                val disabledNotify: EnvironmentTerminalRef
                val rolledBack: EnvironmentTerminalRef
                val missing: EnvironmentTerminalRef
                val completed: EnvironmentTerminalRef
                val expiredAfterKill: EnvironmentTerminalRef

                suspend fun prepareAndClaim(
                    store: EnvironmentTerminalStore,
                    ownerAgentId: AgentId?,
                    rootAgentId: AgentId? = ownerAgentId?.let { if (it == completedAgent) agent else it },
                    command: String,
                    notifyOnExit: Boolean = true,
                    seedOwnerInterest: Boolean = notifyOnExit && ownerAgentId != null && ownerAgentId != missingAgent,
                    claim: Boolean = true,
                ): Pair<EnvironmentTerminalRef, String> {
                    val ref = EnvironmentTerminalRef.random()
                    val ticket = Uuid.generateV7().toString()
                    val deadline = Clock.System.now() + 5.minutes
                    database.suspendTransaction {
                        insertTerminalPreparingEventInTx(
                            ref = ref,
                            payload = TerminalPreparingPayload(
                                dispatchTicket = ticket,
                                environmentId = env.value,
                                ownerAgentId = ownerAgentId.takeIf { notifyOnExit },
                                rootAgentId = rootAgentId,
                                notifyOnExit = notifyOnExit,
                            ),
                            deadline = deadline,
                        )
                        if (seedOwnerInterest && ownerAgentId != null) {
                            registerOwnerInterestInTx(DynamicEventId.Exited(ref).encode(), ownerAgentId, ownerEpoch = null)
                        }
                    }
                    store.reserveTerminalTicket(
                        ref = ref,
                        dispatchTicket = ticket,
                        environmentId = env,
                        agentId = ownerAgentId,
                        rootAgentId = rootAgentId,
                        notifyOnExit = notifyOnExit,
                        command = command,
                        cwd = "/work",
                    )
                    if (claim) {
                        assertTrue(store.claimDispatchTicket(ref, ticket))
                    }
                    return ref to ticket
                }

                EnvironmentTerminalStore(redis, redis.bus, keyPrefix, postTerminalRetention = 1.seconds).use { store ->
                    killedRefs = (1..10).map { prepareAndClaim(store, agent, agent, "job-$it").first }
                    asyncExit = prepareAndClaim(store, agent, agent, "exit-job").first
                    silent = prepareAndClaim(store, agent, agent, "silent", notifyOnExit = false).first
                    ownerless = prepareAndClaim(store, null, null, "ownerless", notifyOnExit = false).first
                    disabledNotify = prepareAndClaim(store, agent, agent, "disabled-later", notifyOnExit = true).first
                    store.disableExitNotification(disabledNotify)

                    val (rbRef, rbTicket) = prepareAndClaim(store, agent, agent, "rollback", claim = false)
                    rolledBack = rbRef
                    store.rollbackSpawn(rolledBack, env, agent, dispatchTicket = rbTicket)
                    assertNull(store.get(rolledBack))

                    missing = prepareAndClaim(
                        store,
                        ownerAgentId = missingAgent,
                        rootAgentId = null,
                        command = "missing-agent",
                        notifyOnExit = true,
                        seedOwnerInterest = false,
                    ).first
                    completed = prepareAndClaim(store, completedAgent, agent, "completed-agent").first

                    assertTrue(store.isTerminalRunning(asyncExit, env, agent))
                    assertFalse(store.isTerminalRunning(asyncExit, env, completedAgent))

                    for (ref in listOf(asyncExit, silent, ownerless, disabledNotify, missing, completed)) {
                        assertIs<TerminalHttpReportResult.Accepted>(
                            store.acceptHttpReport(ref, env, 0uL, ByteArray(0), exitCode = 13),
                        )
                    }
                    assertFalse(store.isTerminalRunning(asyncExit, env, agent))

                    for (ref in killedRefs) {
                        assertTrue(store.markKilled(ref))
                        assertEquals(TerminalLifecycle.Killed, store.get(ref)?.lifecycle)
                        assertEquals(
                            TerminalHttpReportResult.Gone,
                            store.acceptHttpReport(ref, env, 0uL, "stale".encodeToByteArray(), null),
                        )
                    }

                    val listed = store.list(agentId = agent)
                    assertFalse(listed.any { it.ref == rolledBack })
                    assertTrue(listed.all { it.agentId == agent })

                    expiredAfterKill = killedRefs.first()
                    withTimeout(5.seconds) {
                        while (store.get(expiredAfterKill) != null) delay(20.milliseconds)
                    }
                    assertFalse(store.markKilled(expiredAfterKill))
                    assertFalse(store.markStdinClosed(expiredAfterKill))
                }

                EnvironmentTerminalStore(redis, redis.bus, keyPrefix).use { reopened ->
                    // 10 killed + asyncExit + silent + ownerless + disabledNotify + missing + completed = 16 outbox entries.
                    assertEquals(16, reopened.drainTerminalExitOutbox(database))
                    assertEquals(0, reopened.drainTerminalExitOutbox(database))

                    // Verify every non-rolled-back terminal emitted DynamicEventId.Exited into PG dynamic_events.
                    for (ref in listOf(silent, ownerless, disabledNotify, missing)) {
                        val row = assertNotNull(database.readDynamicEventRow(DynamicEventId.Exited(ref).encode()), "Expected Exited row for $ref")
                        assertNotNull(row.occurredAt, "Expected occurred_at for $ref")
                        val payload = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), checkNotNull(row.payloadJson))
                        assertNull(payload.ownerAgentId, "Non-notifying / ownerless / missing terminal $ref must have ownerAgentId = null")
                        val body = assertIs<DynamicEventBody.TerminalExited>(payload.body)
                        assertEquals(ref, body.terminalId)
                        assertEquals(StableTerminalExitedEvent.Status.Exited, body.status)
                        assertEquals(13, body.exitCode)
                    }

                    // Rolled-back terminal must NOT have occurred.
                    val rbRow = assertNotNull(database.readDynamicEventRow(DynamicEventId.Exited(rolledBack).encode()))
                    assertNull(rbRow.occurredAt)

                    // Relay PG wakeup outbox into InMemoryTurnStore and verify exact Owner deliveries.
                    val mailbox = InMemoryTurnStore()
                    val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val worker = WakeupOutboxWorker(database = database, scope = workerScope, turnStore = mailbox)
                    try {
                        withTimeout(5.seconds) {
                            while (database.countPendingWakeupOutbox() > 0L) {
                                worker.triggerWake()
                                delay(20.milliseconds)
                            }
                        }
                    } finally {
                        worker.closeAndJoin()
                        workerScope.cancel()
                    }

                    val commands = mailbox.listControlsWithVersion(agent).commands
                    val received = commands.map { queued ->
                        val control = assertIs<TurnControl.Steer>(queued)
                        val event = assertIs<StableTerminalExitedEvent>(control.events.single())
                        val expectedEventId = DynamicEventId.Exited(assertNotNull(event.terminalId)).encode()
                        assertEquals(ownerEventCommandId(expectedEventId, agent), control.commandId)
                        assertEquals(expectedEventId, control.sourceEventId)
                        assertNull(control.targetEpoch)
                        event
                    }
                    assertEquals(11, received.size)
                    assertEquals((killedRefs + asyncExit).toSet(), received.map { it.terminalId }.toSet())
                    val exit = received.single { it.terminalId == asyncExit }
                    assertEquals(StableTerminalExitedEvent.Status.Exited, exit.status)
                    assertEquals(13, exit.exitCode)
                    assertTrue(received.filter { it.terminalId != asyncExit }.all {
                        it.status == StableTerminalExitedEvent.Status.Killed && it.exitCode == null
                    })

                    // Completed subagent still receives its terminal exit steer; missing owner gets nothing.
                    val completedControl = assertIs<TurnControl.Steer>(mailbox.listControlsWithVersion(completedAgent).commands.single())
                    val completedEventId = DynamicEventId.Exited(completed).encode()
                    assertEquals(ownerEventCommandId(completedEventId, completedAgent), completedControl.commandId)
                    val completedEvent = assertIs<StableTerminalExitedEvent>(completedControl.events.single())
                    assertEquals(completed, completedEvent.terminalId)
                    assertEquals(StableTerminalExitedEvent.Status.Exited, completedEvent.status)
                    assertEquals(13, completedEvent.exitCode)
                    assertTrue(mailbox.listControlsWithVersion(missingAgent).commands.isEmpty())
                }
            }
        }
    }

    test("preparing ticket reserved->dispatching vs reserved->frozen is mutually exclusive and scanExpiredPreparingTickets retires only unfrozen expired tickets") {
        withIsolatedTurnPostgres(adminPool()) { database ->
            withIsolatedRedisNamespacesOnHeldSlot(sharedRedis(), prefix = "term_ticket_race") { redis, namespaces ->
                val env = EnvironmentId("ticket-env")
                EnvironmentTerminalStore(redis, redis.bus, namespace = namespaces.terminalKeyPrefix).use { store ->
                    // 1. Claim wins first -> second claim fails, freeze fails, late reserve fails.
                    val claimedRef = EnvironmentTerminalRef.random()
                    val claimedTicket = Uuid.generateV7().toString()
                    store.reserveTerminalTicket(
                        ref = claimedRef,
                        dispatchTicket = claimedTicket,
                        environmentId = env,
                        notifyOnExit = false,
                        command = "echo claimed",
                        cwd = "/work",
                    )
                    assertTrue(store.claimDispatchTicket(claimedRef, claimedTicket))
                    assertFalse(store.claimDispatchTicket(claimedRef, claimedTicket))
                    assertFalse(store.freezePreparingTicket(claimedRef, claimedTicket))
                    assertFailsWith<IllegalStateException> {
                        store.reserveTerminalTicket(
                            ref = claimedRef,
                            dispatchTicket = claimedTicket,
                            environmentId = env,
                            notifyOnExit = false,
                            command = "echo late",
                            cwd = "/work",
                        )
                    }

                    // 2. Freeze wins on reserved ticket -> claim fails and late reserve is rejected as frozen.
                    val frozenRef = EnvironmentTerminalRef.random()
                    val frozenTicket = Uuid.generateV7().toString()
                    store.reserveTerminalTicket(
                        ref = frozenRef,
                        dispatchTicket = frozenTicket,
                        environmentId = env,
                        notifyOnExit = false,
                        command = "echo frozen",
                        cwd = "/work",
                    )
                    assertTrue(store.freezePreparingTicket(frozenRef, frozenTicket))
                    assertFalse(store.claimDispatchTicket(frozenRef, frozenTicket))
                    assertFailsWith<IllegalStateException> {
                        store.reserveTerminalTicket(
                            ref = frozenRef,
                            dispatchTicket = frozenTicket,
                            environmentId = env,
                            notifyOnExit = false,
                            command = "echo after-freeze",
                            cwd = "/work",
                        )
                    }

                    // 3. Freeze wins on absent ticket before reserve -> late reserve is rejected as frozen.
                    val absentRef = EnvironmentTerminalRef.random()
                    val absentTicket = Uuid.generateV7().toString()
                    assertTrue(store.freezePreparingTicket(absentRef, absentTicket))
                    assertFalse(store.claimDispatchTicket(absentRef, absentTicket))
                    assertFailsWith<IllegalStateException> {
                        store.reserveTerminalTicket(
                            ref = absentRef,
                            dispatchTicket = absentTicket,
                            environmentId = env,
                            notifyOnExit = false,
                            command = "echo after-absent-freeze",
                            cwd = "/work",
                        )
                    }

                    // 4. Concurrent race: claimDispatchTicket vs freezePreparingTicket must satisfy strict XOR.
                    repeat(20) { iteration ->
                        val raceRef = EnvironmentTerminalRef.random()
                        val raceTicket = Uuid.generateV7().toString()
                        store.reserveTerminalTicket(
                            ref = raceRef,
                            dispatchTicket = raceTicket,
                            environmentId = env,
                            notifyOnExit = false,
                            command = "race-$iteration",
                            cwd = "/work",
                        )
                        val (claimed, frozen) = coroutineScope {
                            val claimJob = async(Dispatchers.Default) { store.claimDispatchTicket(raceRef, raceTicket) }
                            val freezeJob = async(Dispatchers.Default) { store.freezePreparingTicket(raceRef, raceTicket) }
                            claimJob.await() to freezeJob.await()
                        }
                        assertTrue(
                            claimed xor frozen,
                            "Iteration $iteration violated reserved->dispatching vs reserved->frozen mutual exclusion: claimed=$claimed frozen=$frozen",
                        )
                    }

                    // 5. scanExpiredPreparingTickets freezes & retires ONLY expired non-dispatching PG preparing rows.
                    val expiredUnclaimedRef = EnvironmentTerminalRef.random()
                    val expiredUnclaimedTicket = Uuid.generateV7().toString()
                    val expiredDispatchedRef = EnvironmentTerminalRef.random()
                    val expiredDispatchedTicket = Uuid.generateV7().toString()
                    val activeFutureRef = EnvironmentTerminalRef.random()
                    val activeFutureTicket = Uuid.generateV7().toString()
                    val now = Clock.System.now()
                    val firstPage = List(64) { EnvironmentTerminalRef.random() }
                    database.suspendTransaction {
                        for (ref in firstPage) {
                            insertTerminalPreparingEventInTx(ref, TerminalPreparingPayload(ref.value, env.value), now - 10.seconds)
                        }
                        insertTerminalPreparingEventInTx(
                            ref = expiredUnclaimedRef,
                            payload = TerminalPreparingPayload(expiredUnclaimedTicket, env.value),
                            deadline = now - 5.seconds,
                        )
                        insertTerminalPreparingEventInTx(
                            ref = expiredDispatchedRef,
                            payload = TerminalPreparingPayload(expiredDispatchedTicket, env.value),
                            deadline = now - 5.seconds,
                        )
                        insertTerminalPreparingEventInTx(
                            ref = activeFutureRef,
                            payload = TerminalPreparingPayload(activeFutureTicket, env.value),
                            deadline = now + 5.minutes,
                        )
                    }
                    store.reserveTerminalTicket(
                        ref = expiredUnclaimedRef,
                        dispatchTicket = expiredUnclaimedTicket,
                        environmentId = env,
                        notifyOnExit = false,
                        command = "expired-unclaimed",
                        cwd = "/work",
                    )
                    store.reserveTerminalTicket(
                        ref = expiredDispatchedRef,
                        dispatchTicket = expiredDispatchedTicket,
                        environmentId = env,
                        notifyOnExit = false,
                        command = "expired-dispatched",
                        cwd = "/work",
                    )
                    assertTrue(store.claimDispatchTicket(expiredDispatchedRef, expiredDispatchedTicket))
                    store.reserveTerminalTicket(
                        ref = activeFutureRef,
                        dispatchTicket = activeFutureTicket,
                        environmentId = env,
                        notifyOnExit = false,
                        command = "active-future",
                        cwd = "/work",
                    )

                    for (ref in firstPage) {
                        store.reserveTerminalTicket(ref, ref.value, env, command = "true", cwd = "/")
                        assertTrue(store.claimDispatchTicket(ref, ref.value))
                    }
                    assertEquals(1, store.scanExpiredPreparingTickets(database))
                    assertNull(database.readDynamicEventRow(DynamicEventId.Exited(expiredUnclaimedRef).encode()))
                    assertFalse(store.claimDispatchTicket(expiredUnclaimedRef, expiredUnclaimedTicket))

                    // Already-dispatched expired ticket and future ticket remain intact in PG.
                    assertNotNull(database.readDynamicEventRow(DynamicEventId.Exited(expiredDispatchedRef).encode()))
                    assertNotNull(database.readDynamicEventRow(DynamicEventId.Exited(activeFutureRef).encode()))
                    assertTrue(store.claimDispatchTicket(activeFutureRef, activeFutureTicket))
                }
            }
        }
    }

    test("reapExpiredTerminals emits Disconnected once per expired lease and is idempotent across repeated sweeps") {
        withIsolatedTurnPostgres(adminPool()) { database ->
            withIsolatedRedisNamespacesOnHeldSlot(sharedRedis(), prefix = "term_reap") { redis, namespaces ->
                val env = EnvironmentId("reap-env")
                val owner = AgentId(19)
                database.seedTurnTestAgent(owner)
                var currentNow = Clock.System.now()
                val mutableClock = object : Clock {
                    override fun now(): Instant = currentNow
                }

                EnvironmentTerminalStore(
                    redis = redis,
                    bus = redis.bus,
                    namespace = namespaces.terminalKeyPrefix,
                    activeLease = 1.seconds,
                    clock = mutableClock,
                ).use { store ->
                    val ownedRef = EnvironmentTerminalRef.random()
                    val ownedTicket = Uuid.generateV7().toString()
                    val silentRef = EnvironmentTerminalRef.random()
                    val silentTicket = Uuid.generateV7().toString()

                    database.suspendTransaction {
                        insertTerminalPreparingEventInTx(
                            ref = ownedRef,
                            payload = TerminalPreparingPayload(
                                dispatchTicket = ownedTicket,
                                environmentId = env.value,
                                ownerAgentId = owner,
                                rootAgentId = owner,
                                notifyOnExit = true,
                            ),
                            deadline = currentNow + 5.minutes,
                        )
                        registerOwnerInterestInTx(DynamicEventId.Exited(ownedRef).encode(), owner, ownerEpoch = null)
                        insertTerminalPreparingEventInTx(
                            ref = silentRef,
                            payload = TerminalPreparingPayload(
                                dispatchTicket = silentTicket,
                                environmentId = env.value,
                                ownerAgentId = null,
                                rootAgentId = owner,
                                notifyOnExit = false,
                            ),
                            deadline = currentNow + 5.minutes,
                        )
                    }
                    store.reserveTerminalTicket(
                        ref = ownedRef,
                        dispatchTicket = ownedTicket,
                        environmentId = env,
                        agentId = owner,
                        rootAgentId = owner,
                        notifyOnExit = true,
                        command = "sleep 60",
                        cwd = "/work",
                    )
                    assertTrue(store.claimDispatchTicket(ownedRef, ownedTicket))
                    store.reserveTerminalTicket(
                        ref = silentRef,
                        dispatchTicket = silentTicket,
                        environmentId = env,
                        agentId = owner,
                        rootAgentId = owner,
                        notifyOnExit = false,
                        command = "sleep 60 silent",
                        cwd = "/work",
                    )
                    assertTrue(store.claimDispatchTicket(silentRef, silentTicket))

                    val kills = mutableListOf<Pair<EnvironmentId, EnvironmentTerminalRef>>()
                    suspend fun reap() = store.reapExpiredTerminals(database) { id, ref -> kills += id to ref }
                    // Not yet expired -> 0 reaped.
                    assertEquals(0, reap())
                    assertNull(database.readDynamicEventRow(DynamicEventId.Exited(ownedRef).encode())?.occurredAt)

                    // Advance past 1s activeLease -> single Disconnected delivery for both.
                    // Once the rolling metadata TTL lapses, the dispatch ticket still identifies the daemon.
                    redis.connectStrings().async().del("${namespaces.terminalKeyPrefix}:meta:${silentRef.value}").awaitRedisCancellable()
                    currentNow += 2.seconds
                    assertEquals(2, reap())
                    assertEquals(0, reap())

                    assertEquals(2, kills.size)
                    assertEquals(setOf(env to ownedRef, env to silentRef), kills.toSet())
                    val ownedRow = assertNotNull(database.readDynamicEventRow(DynamicEventId.Exited(ownedRef).encode()))
                    val ownedOccurredAt = assertNotNull(ownedRow.occurredAt)
                    val ownedPayload = DynamicEventJson.decodeFromString(
                        DynamicEventRecordPayload.serializer(),
                        checkNotNull(ownedRow.payloadJson),
                    )
                    assertEquals(owner, ownedPayload.ownerAgentId)
                    val ownedBody = assertIs<DynamicEventBody.TerminalExited>(ownedPayload.body)
                    assertEquals(StableTerminalExitedEvent.Status.Disconnected, ownedBody.status)
                    assertNull(ownedBody.exitCode)

                    val silentRow = assertNotNull(database.readDynamicEventRow(DynamicEventId.Exited(silentRef).encode()))
                    assertNotNull(silentRow.occurredAt)
                    val silentPayload = DynamicEventJson.decodeFromString(
                        DynamicEventRecordPayload.serializer(),
                        checkNotNull(silentRow.payloadJson),
                    )
                    assertNull(silentPayload.ownerAgentId)
                    val silentBody = assertIs<DynamicEventBody.TerminalExited>(silentPayload.body)
                    assertEquals(StableTerminalExitedEvent.Status.Disconnected, silentBody.status)
                    assertNull(silentBody.exitCode)

                    // Exactly one outbox steer row for owner (ownedRef only; silentRef emits zero steer).
                    assertEquals(1L, database.countPendingWakeupOutbox(owner))
                    // Repeat sweep cannot re-emit or mutate occurred_at.
                    currentNow += 5.seconds
                    assertEquals(0, reap())
                    assertEquals(ownedOccurredAt, database.readDynamicEventRow(DynamicEventId.Exited(ownedRef).encode())?.occurredAt)
                    assertEquals(1L, database.countPendingWakeupOutbox(owner))

                    // Late daemon report after reap receives 410 Gone.
                    assertEquals(
                        TerminalHttpReportResult.Gone,
                        store.acceptHttpReport(ownedRef, env, 0uL, ByteArray(0), exitCode = 0),
                    )
                }
            }
        }
    }
}

private data class StoredDynamicEventRow(
    val payloadJson: String?,
    val occurredAt: Instant?,
)

private suspend fun PostgresDatabase.readDynamicEventRow(eventId: String): StoredDynamicEventRow? =
    suspendTransaction {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement("SELECT payload_json, occurred_at FROM dynamic_events WHERE event_id = ?").use { stmt ->
            stmt.setString(1, eventId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return@suspendTransaction null
                val payload = rs.getString(1)
                val ts = rs.getObject(2, java.time.OffsetDateTime::class.java)
                val occurredAt = ts?.toInstant()?.let { Instant.fromEpochSeconds(it.epochSecond, it.nano) }
                StoredDynamicEventRow(payload, occurredAt)
            }
        }
    }

private suspend fun PostgresDatabase.countPendingWakeupOutbox(agentId: AgentId? = null): Long =
    suspendTransaction {
        val jdbc = connection.connection as Connection
        val sql = if (agentId == null) {
            "SELECT COUNT(*) FROM pg_wakeup_outbox WHERE dead_letter_error IS NULL"
        } else {
            "SELECT COUNT(*) FROM pg_wakeup_outbox WHERE agent_id = ? AND dead_letter_error IS NULL"
        }
        jdbc.prepareStatement(sql).use { stmt ->
            if (agentId != null) stmt.setInt(1, agentId.value)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
    }

private suspend fun EnvironmentTerminalStore.slice(ref: EnvironmentTerminalRef, offset: ULong = 0u, limit: UInt = UInt.MAX_VALUE) =
    assertIs<ReadTerminalResult.Chunk>(readOutput(ref, offset, limit)).slice
