package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.PendingRecordMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.postgres.LockOrderDriftException
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.StorageTestDaemonId
import io.github.stream29.kodex.agentstorage.postgres.StorageTestProvider
import io.github.stream29.kodex.agentstorage.postgres.insertTestAgent
import io.github.stream29.kodex.agentstorage.postgres.insertTestSession
import io.github.stream29.kodex.agentstorage.postgres.lockSingleAgentInTree
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentstorage.postgres.transactionRetryingDrift
import io.github.stream29.kodex.agentstorage.postgres.withIsolatedPostgresDatabaseSuspend
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private fun ledgerSettings(): KodexAgentSettings = KodexAgentSettings(
    cwd = AgentCwd(StorageTestDaemonId, "."),
    runner = AgentRunnerSettings.Responses(StorageTestProvider),
)

private fun buildAwaitResult(record: PendingAwait, outcome: EventOutcome?, now: Instant): StableAwait =
    StableAwait(
        callId = record.callId,
        itemId = record.itemId,
        arguments = record.arguments,
        result = StableAwaitEventResult.Output(
            AwaitEventOutput(timestamp = now, timedOut = outcome is EventOutcome.TimedOut),
        ),
    )

val dynamicEventLedgerAndWaitConsumerTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("retireEventsInStrictOrder handles cross-tree recipient FK, terminal preparing tickets, GC separation, and drift retry") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val schema = db.config.schema
            val rootA = AgentId(100)
            val childA = AgentId(101)
            val rootB = AgentId(200)
            db.transaction {
                insertTestAgent(100)
                insertTestSession(100)
                insertTestAgent(101, root = 100, parent = 100)
                insertTestAgent(200)
                insertTestSession(200)
            }

            val completedAEventId = DynamicEventId.Completed(childA, 0L).encode()
            val now = Clock.System.now()

            // Register Tree A's pending Completed event + Tree B's cross-tree managed built-in wait watching it (with expiry).
            val crossTreeAwaitId = db.transaction {
                ensurePendingDynamicEventInTx(completedAEventId)
                registerOwnerInterestInTx(completedAEventId, ownerAgentId = rootA)
                lockSingleAgentInTree(rootB)
                val (wId, immediate) = registerBuiltinWaitLockedInTx(
                    schema = schema,
                    agentId = rootB,
                    epoch = RevertClock(1),
                    callId = "cross-tree-wait",
                    targetEventIds = listOf(completedAEventId),
                    expiresAt = now + 120.seconds,
                    now = now,
                )
                assertNull(immediate)
                wId
            }

            // Simulate concurrent drift on attempt 1 -> transactionRetryingDrift rolls back and retries cleanly on attempt 2.
            val attempts = AtomicInteger(0)
            val retired = db.transactionRetryingDrift {
                retireEventsInStrictOrder(
                    schema = schema,
                    retiringEventIds = setOf(completedAEventId),
                    reason = "SESSION_DELETED",
                    now = pgClockTimestamp(),
                    deletingRootAgentId = rootA,
                    deletingAgentIds = setOf(rootA, childA),
                    verifyAfterLevel4 = { _, _ ->
                        if (attempts.incrementAndGet() == 1) {
                            throw LockOrderDriftException("simulated concurrent participant drift")
                        }
                        true
                    },
                )
            }
            assertTrue(retired)
            assertEquals(2, attempts.get())

            // Verify cross-tree wait W_B froze Retired outcome, enqueued wait:<W_B> with event_id=NULL,
            // deleted its interests & unoccurred private timeout shell, deleted retired plain shell, and cancelled ExpireAwait job.
            db.transaction {
                val (resultJson, consumedAt) = exec("SELECT result_json, consumed_at FROM event_awaits WHERE await_id = ${crossTreeAwaitId.value}") { rs ->
                    check(rs.next()); rs.getString(1) to rs.getObject(2)
                }!!
                assertEquals(
                    EventOutcome.Retired(completedAEventId, "SESSION_DELETED"),
                    DynamicEventJson.decodeFromString(EventOutcome.serializer(), resultJson),
                )
                assertNull(consumedAt)

                val (cmdId, outboxEventId, outboxPayload) = exec(
                    "SELECT command_id, event_id, payload_json FROM pg_wakeup_outbox WHERE agent_id = 200",
                ) { rs ->
                    check(rs.next()); Triple(rs.getString(1), rs.getString(2), rs.getString(3))
                }!!
                assertEquals(waitDeliveryCommandId(crossTreeAwaitId), cmdId)
                assertNull(outboxEventId, "Managed wait outbox must not hold an FK to the retired event")
                val decodedCtrl = assertIs<TurnControl.BuiltinAwaitEvent>(
                    TurnControlJson.decodeFromString(TurnControl.serializer(), outboxPayload),
                )
                assertEquals(EventOutcome.Retired(completedAEventId, "SESSION_DELETED"), decodedCtrl.outcome)

                assertEquals(0, exec("SELECT count(*) FROM event_interests") { it.next(); it.getInt(1) })
                assertEquals(0, exec("SELECT count(*) FROM dynamic_events WHERE event_id = '$completedAEventId'") { it.next(); it.getInt(1) })
                assertEquals(0, exec("SELECT count(*) FROM dynamic_events WHERE event_id = '${DynamicEventId.Timeout(crossTreeAwaitId).encode()}'") { it.next(); it.getInt(1) })
                assertEquals(0, exec("SELECT count(*) FROM scheduled_jobs WHERE kind = 'await.expire' AND job_key = '${crossTreeAwaitId.value}'") { it.next(); it.getInt(1) })
            }

            // Terminal preparing ticket: ordinary CollectEvents GC must NEVER delete it; expired scan + retire cleans it safely.
            val prepRef = db.transaction { allocateTerminalRef(schema) }
            val prepEventId = DynamicEventId.Exited(prepRef).encode()
            val expiredDeadline = now - 5.seconds
            db.transaction {
                insertTerminalPreparingEventInTx(
                    ref = prepRef,
                    payload = TerminalPreparingPayload(
                        dispatchTicket = "prep-ticket-1",
                        environmentId = StorageTestDaemonId,
                        ownerAgentId = rootB,
                        rootAgentId = rootB,
                        notifyOnExit = true,
                    ),
                    deadline = expiredDeadline,
                )
                registerOwnerInterestInTx(prepEventId, ownerAgentId = rootB)
            }
            val (gcEvents, gcAwaits) = db.transaction { collectExpiredEventsAndAwaitsInTx(now) }
            assertEquals(0, gcEvents)
            assertEquals(0, gcAwaits)
            val scannedTickets = db.transaction { scanExpiredTerminalPreparingTickets(now) }
            assertEquals(listOf(prepEventId), scannedTickets.map { it.eventId })

            // Without allowDeleteTerminalPreparing=true, preparing row stays protected; with true, it is retired & deleted.
            db.transactionRetryingDrift {
                retireEventsInStrictOrder(
                    schema = schema,
                    retiringEventIds = setOf(prepEventId),
                    reason = "TERMINAL_PREPARE_EXPIRED",
                    now = now,
                    allowDeleteTerminalPreparing = true,
                )
            }
            db.transaction {
                assertEquals(0, exec("SELECT count(*) FROM dynamic_events WHERE event_id = '$prepEventId'") { it.next(); it.getInt(1) })
            }
        }
    }

    test("expired tickets page through deadline ties and running tickets fence exit") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val now = Clock.System.now()
            val refs = db.transaction {
                List(2) {
                    allocateTerminalRef(db.config.schema).also { ref ->
                        insertTerminalPreparingEventInTx(ref, TerminalPreparingPayload("ticket", StorageTestDaemonId), now)
                    }
                }
            }
            val first = db.transaction { scanExpiredTerminalPreparingTickets(now, 1).single() }
            val second = db.transaction { scanExpiredTerminalPreparingTickets(now, 1, first.deadline, first.eventId).single() }
            assertEquals(refs.map { DynamicEventId.Exited(it).encode() }.sorted(), listOf(first.eventId, second.eventId))
            val ref = refs.first()
            assertIs<DynamicTerminalEventState.Preparing>(db.readDynamicTerminalState(ref))
            assertTrue(confirmTerminalStartedInPg(db, ref, "ticket"))
            assertFalse(confirmTerminalStartedInPg(db, ref, "old"))
            assertEquals("ticket", assertIs<DynamicTerminalEventState.Running>(db.readDynamicTerminalState(ref)).payload.dispatchTicket)
            db.transaction {
                val payload = DynamicEventRecordPayload(
                    ownerAgentId = null,
                    authScope = DynamicEventAuthScope(environmentId = StorageTestDaemonId),
                    body = DynamicEventBody.TerminalExited(
                        terminalId = ref, name = "test", command = "true",
                        status = io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent.Status.Exited,
                        exitCode = 0,
                    ),
                )
                fun emit(ticket: String?) = emitDynamicEventInTx(
                    db.config.schema, DynamicEventId.Exited(ref).encode(), payload, now, expectedDispatchTicket = ticket,
                )
                assertIs<EmitDynamicEventResult.TicketMismatch>(emit(null))
                assertIs<EmitDynamicEventResult.TicketMismatch>(emit("old"))
                assertIs<EmitDynamicEventResult.Transitioned>(emit("ticket"))
            }
            assertIs<DynamicTerminalEventState.Occurred>(db.readDynamicTerminalState(ref))
        }
    }

    test("dead expiry jobs freeze delivery failure and repeated paged audits only diagnose missing deliveries") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val agent = AgentId(301)
            val schema = db.config.schema
            val now = Clock.System.now()
            val ids = db.transaction {
                insertTestAgent(301)
                insertTestSession(301)
                lockSingleAgentInTree(agent)
                val target = DynamicEventId.Stopped(agent, TurnClock(1)).encode()
                ensurePendingDynamicEventInTx(target)
                List(4) { i ->
                    registerBuiltinWaitLockedInTx(
                        schema = schema, agentId = agent, epoch = RevertClock(1), callId = "dead-$i",
                        targetEventIds = listOf(target), expiresAt = now + 30.seconds, now = now,
                    ).first
                }.also {
                    exec("UPDATE scheduled_jobs SET status = 'dead_letter', attempt = max_attempts, last_error = 'failed' WHERE kind = 'await.expire'")
                }
            }
            val alerts = mutableListOf<UnconsumedResolvedWait>()
            val consumer = DynamicEventWaitConsumer(
                db, CoroutineScope(Job().apply { cancel() }), batchLimit = 1,
                onUnconsumedResolvedWait = { alerts += it },
                inspectOrphanWait = {
                    if (it.awaitId == ids.last()) OrphanWaitEvidence.Uncertain else OrphanWaitEvidence.ProvablyOrphaned
                },
            )
            try {
                assertEquals(4, consumer.sweepDeadLetteredJobs())
                assertEquals(0, consumer.sweepDeadLetteredJobs())
                db.transaction {
                    exec("UPDATE pg_wakeup_outbox SET dead_letter_error = 'WAIT_DELIVERY_UNRESOLVED' WHERE command_id = 'wait:${ids[1].value}'")
                    exec("UPDATE pg_wakeup_outbox SET dead_letter_error = 'WAIT_RETRY_ISSUED' WHERE command_id = 'wait:${ids[2].value}'")
                    exec("DELETE FROM pg_wakeup_outbox WHERE command_id = 'wait:${ids[3].value}'")
                }
                fun snapshot() = db.transaction {
                    exec("SELECT id, command_id, dead_letter_error FROM pg_wakeup_outbox ORDER BY id") { rs ->
                        buildList { while (rs.next()) add(Triple(rs.getLong(1), rs.getString(2), rs.getString(3))) }
                    }!!
                }
                val before = snapshot()
                repeat(2) {
                    alerts.clear()
                    val audit = consumer.auditUnconsumedResolvedWaits()
                    assertEquals(ids, audit.map { it.awaitId })
                    assertEquals(audit.drop(1), alerts)
                    assertEquals(listOf(false, true, false), alerts.map { it.hasRetryIssued })
                    assertEquals(
                        listOf("OUTBOX_DEAD_LETTER: WAIT_DELIVERY_UNRESOLVED", "ORPHAN_MISSING_FROM_QUEUE", "UNCERTAIN_QUEUE_EVIDENCE"),
                        alerts.map { it.diagnosticReason },
                    )
                    assertEquals(before, snapshot())
                }
                db.transaction {
                    assertTrue(lockEventAwaitsAscending(ids).values.all {
                        it.decodedOutcomeOrNull() == EventOutcome.DeliveryFailed("failed")
                    })
                }
            } finally {
                consumer.closeAndJoin()
            }
        }
    }

    test("dead and exhausted schedule generations settle only pending subscribers and preserve competing facts") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val schema = db.config.schema
            val now = Clock.System.now()
            val agent = AgentId(301)
            val dead = DynamicEventId.Fired(42, 2).encode()
            val otherGeneration = DynamicEventId.Fired(42, 3).encode()
            val exhausted = DynamicEventId.Fired(43, 1).encode()
            val occurred = DynamicEventId.Fired(44, 1).encode()
            val ids = db.transaction {
                insertTestAgent(301)
                insertTestSession(301)
                lockSingleAgentInTree(agent)
                listOf(dead, otherGeneration, exhausted, occurred).forEach { ensurePendingDynamicEventInTx(it) }
                fun builtin(call: String, vararg targets: String) = registerBuiltinWaitLockedInTx(
                    schema = schema, agentId = agent, epoch = RevertClock(1), callId = call,
                    targetEventIds = targets.toList(), expiresAt = now + 60.seconds, now = now,
                ).first
                val failed = builtin("dead", dead)
                val winner = builtin("competing", dead, occurred)
                val pending = builtin("next", otherGeneration)
                val external = allocateAwaitId(schema)
                exec(
                    """
                    INSERT INTO event_awaits (await_id, mode, principal, attach_version, attach_seq, attach_claimed, attached_until)
                    VALUES (${external.value}, 'external', 'cli-user', 0, 1, FALSE, now() + interval '60 seconds')
                    """.trimIndent(),
                )
                exec("INSERT INTO event_interests (event_id, await_id, position) VALUES ('$exhausted', ${external.value}, 1)")
                exec(
                    """
                    INSERT INTO scheduled_jobs (kind, job_key, payload_json, revision, fire_seq, spec_type, scheduled_at,
                        ready_at, status, attempt, max_attempts, last_error, lease_owner, lease_until)
                    VALUES ('schedule.fire','42','42',1,2,'one_shot',now(),now(),'dead_letter',6,6,'failed',NULL,NULL),
                           ('schedule.fire','43','43',2,1,'one_shot',now(),now(),'claimed',6,6,NULL,1,now() - interval '1 second')
                    """.trimIndent(),
                )
                listOf(failed, winner, pending, external)
            }
            db.transaction {
                emitDynamicEventInTx(
                    schema, occurred, DynamicEventRecordPayload(
                        ownerAgentId = null, authScope = DynamicEventAuthScope(rootAgentId = agent),
                        body = DynamicEventBody.ScheduleFired(44, agent, 1, "fact", now),
                    ), now,
                )
            }
            val consumer = DynamicEventWaitConsumer(db, CoroutineScope(Job().apply { cancel() }), batchLimit = 1)
            try {
                assertEquals(3, consumer.sweepDeadLetteredJobs())
                assertEquals(0, consumer.sweepDeadLetteredJobs())
                db.transaction {
                    val outcomes = lockEventAwaitsAscending(ids).mapValues { it.value.decodedOutcomeOrNull() }
                    assertEquals(EventOutcome.DeliveryFailed("SCHEDULE_FIRE_DEAD_LETTER: failed"), outcomes.getValue(ids[0]))
                    assertEquals(occurred, assertIs<EventOutcome.Occurred>(outcomes.getValue(ids[1])).eventId)
                    assertNull(outcomes.getValue(ids[2]))
                    assertIs<EventOutcome.DeliveryFailed>(outcomes.getValue(ids[3]))
                }
            } finally {
                consumer.closeAndJoin()
            }
        }
    }

    test("DynamicEventWaitConsumer resolves builtin waits, ExpireAwait emits GC-able timeout, and external waits stay untouched") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val schema = db.config.schema
            val root = AgentId(300)
            val child = AgentId(301)
            db.transaction {
                insertTestAgent(300)
                insertTestSession(300)
                insertTestAgent(301, root = 300, parent = 300)
            }
            val now = Clock.System.now()
            val eventId = DynamicEventId.Completed(child, 0L).encode()

            val (builtinAwaitId, expiringAwaitId, externalAwaitId) = db.transaction {
                ensurePendingDynamicEventInTx(eventId)
                lockSingleAgentInTree(root)
                val (wBuiltin, _) = registerBuiltinWaitLockedInTx(
                    schema = schema,
                    agentId = root,
                    epoch = RevertClock(1),
                    callId = "wait-builtin",
                    targetEventIds = listOf(eventId),
                    expiresAt = now + 60.seconds,
                    now = now,
                )
                val (wExpiring, _) = registerBuiltinWaitLockedInTx(
                    schema = schema,
                    agentId = root,
                    epoch = RevertClock(1),
                    callId = "wait-expiring",
                    targetEventIds = emptyList(),
                    expiresAt = now + 1.seconds,
                    now = now,
                )
                // External wait watching the same eventId (must NOT be processed by DynamicEventWaitConsumer).
                val wExt = allocateAwaitId(schema)
                exec(
                    """
                    INSERT INTO event_awaits (await_id, mode, principal, attach_version, attach_seq, attach_claimed, attached_until)
                    VALUES (${wExt.value}, 'external', 'cli-user', 0, 1, FALSE, now() + interval '60 seconds')
                    """.trimIndent(),
                )
                exec("INSERT INTO event_interests (event_id, owner_agent_id, await_id, owner_epoch, position) VALUES ('$eventId', NULL, ${wExt.value}, NULL, 1)")
                Triple(wBuiltin, wExpiring, wExt)
            }

            // Emit eventId (Wait-only, ownerAgentId = null).
            db.transaction {
                emitDynamicEventInTx(
                    schema = schema,
                    eventId = eventId,
                    payload = DynamicEventRecordPayload(
                        ownerAgentId = null,
                        authScope = DynamicEventAuthScope(rootAgentId = root, agentId = child, parentAgentId = root),
                        body = DynamicEventBody.SubagentCompleted(child, root, 0L, AgentCompletionOutcome.Success, null),
                    ),
                    now = now,
                )
            }

            coroutineScope {
                val wakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
                val consumer = DynamicEventWaitConsumer(
                    database = db,
                    scope = this,
                    wakeups = wakeups,
                    sweepInterval = 30.seconds,
                )
                try {
                    wakeups.tryEmit(Unit)
                    withTimeout(5.seconds) {
                        while (db.transaction {
                                exec("SELECT result_json FROM event_awaits WHERE await_id = ${builtinAwaitId.value}") {
                                    it.next(); it.getString(1)
                                }
                            } == null
                        ) {
                            wakeups.tryEmit(Unit)
                            delay(20.milliseconds)
                        }
                    }
                    val unconsumed = consumer.auditUnconsumedResolvedWaits()
                    assertEquals(listOf(builtinAwaitId), unconsumed.map { it.awaitId })
                    assertTrue(unconsumed.single().hasLiveOutboxRow)
                } finally {
                    consumer.closeAndJoin()
                }
            }

            // Builtin wait is resolved & its unoccurred private timeout shell + ExpireAwait job were removed; external wait still pending.
            db.transaction {
                assertNotNull(exec("SELECT result_json FROM event_awaits WHERE await_id = ${builtinAwaitId.value}") { it.next(); it.getString(1) })
                assertNull(exec("SELECT result_json FROM event_awaits WHERE await_id = ${externalAwaitId.value}") { it.next(); it.getString(1) })
                assertEquals(0, exec("SELECT count(*) FROM dynamic_events WHERE event_id = '${DynamicEventId.Timeout(builtinAwaitId).encode()}'") { it.next(); it.getInt(1) })
                assertEquals(0, exec("SELECT count(*) FROM scheduled_jobs WHERE kind = 'await.expire' AND job_key = '${builtinAwaitId.value}'") { it.next(); it.getInt(1) })
            }

            // ExpireAwait effect resolves wExpiring with TimedOut, keeps its own scheduled_jobs row (L0 deletes OneShot),
            // and leaves an occurred private timeout event that normal GC collects once expired!
            val timeoutTime = now + 2.seconds
            db.transaction {
                expireAwaitInTx(
                    schema = schema,
                    awaitId = expiringAwaitId,
                    now = timeoutTime,
                    eventRetention = 5.seconds,
                    awaitRetention = 5.seconds,
                )
            }
            val timeoutEventId = DynamicEventId.Timeout(expiringAwaitId).encode()
            db.transaction {
                val rawOutcome = exec("SELECT result_json FROM event_awaits WHERE await_id = ${expiringAwaitId.value}") { it.next(); it.getString(1) }!!
                val timedOut = assertIs<EventOutcome.TimedOut>(DynamicEventJson.decodeFromString(EventOutcome.serializer(), rawOutcome))
                assertEquals(timeoutEventId, timedOut.eventId)
                // ExpireAwait MUST NOT self-delete its own scheduled_jobs row.
                assertEquals(1, exec("SELECT count(*) FROM scheduled_jobs WHERE kind = 'await.expire' AND job_key = '${expiringAwaitId.value}'") { it.next(); it.getInt(1) })
                // Private timeout event transitioned to Occurred (NOT deleted by closeWaitsBatchInTx).
                assertEquals(1, exec("SELECT count(*) FROM dynamic_events WHERE event_id = '$timeoutEventId' AND occurred_at IS NOT NULL") { it.next(); it.getInt(1) })
            }

            // After event retention passes, CollectEvents GC reclaims the occurred private timeout event cleanly.
            val (collectedEvents, _) = db.transaction {
                collectExpiredEventsAndAwaitsInTx(timeoutTime + 10.seconds)
            }
            assertTrue(collectedEvents >= 1)
            db.transaction {
                assertEquals(0, exec("SELECT count(*) FROM dynamic_events WHERE event_id = '$timeoutEventId'") { it.next(); it.getInt(1) })
            }
        }
    }

    test("settleBuiltinAwaitsBatchIfAt covers multi-W batch, Owner-first vs Wait-first, dual-W single-body dedup, and Wait-only") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val schema = db.config.schema
            val root = AgentId(400)
            val child1 = AgentId(401)
            val child2 = AgentId(402)
            val foreignRoot = AgentId(450)
            val foreignChild = AgentId(451)
            db.transaction {
                insertTestAgent(400)
                insertTestSession(400)
                insertTestAgent(401, root = 400, parent = 400)
                insertTestAgent(402, root = 400, parent = 400)
                insertTestAgent(450)
                insertTestSession(450)
                insertTestAgent(451, root = 450, parent = 450)
            }
            val storage = PostgresAgentStorage.open(db, root)
            storage.initialize(ledgerSettings())
            val (_, turn1) = storage.beginTurn(leaseId = "settle-lease-1", expectedTurnClock = TurnClock(0))
            val now = Clock.System.now()

            // Scenario 1: Wait-first + TWO Ws hitting the SAME Owner-owned event (child1 completed)
            // + a THIRD W hitting a Wait-only foreign event (ownerAgentId = foreignRoot != root).
            // Expected: ALL 3 Ws resolve & consume; child1 Owner body written EXACTLY ONCE (source_event_id set);
            // foreign event writes ZERO Owner body on root; late Owner Steer for child1 is deduplicated!
            val evChild1 = DynamicEventId.Completed(child1, 0L).encode()
            val evForeign = DynamicEventId.Completed(foreignChild, 0L).encode()
            val (w1a, w1b, wForeign) = db.transaction {
                ensurePendingDynamicEventInTx(evChild1)
                registerOwnerInterestInTx(evChild1, ownerAgentId = root)
                ensurePendingDynamicEventInTx(evForeign)
                registerOwnerInterestInTx(evForeign, ownerAgentId = foreignRoot)

                lockSingleAgentInTree(root)
                val (a, _) = registerBuiltinWaitLockedInTx(schema, root, turn1.revertClock, "call-1a", listOf(evChild1), now + 60.seconds, now)
                val (b, _) = registerBuiltinWaitLockedInTx(schema, root, turn1.revertClock, "call-1b", listOf(evChild1), now + 60.seconds, now)
                val (f, _) = registerBuiltinWaitLockedInTx(schema, root, turn1.revertClock, "call-foreign", listOf(evForeign), now + 60.seconds, now)
                Triple(a, b, f)
            }
            val p1a = PendingAwait("call-1a", arguments = AwaitEventArguments("w1a", timeoutSeconds = 60), timeoutAt = now + 60.seconds, awaitId = w1a)
            val p1b = PendingAwait("call-1b", arguments = AwaitEventArguments("w1b", timeoutSeconds = 60), timeoutAt = now + 60.seconds, awaitId = w1b)
            val pForeign = PendingAwait("call-foreign", arguments = AwaitEventArguments("wf", timeoutSeconds = 60), timeoutAt = now + 60.seconds, awaitId = wForeign)
            storage.commitIfAt(turn1.revertClock, turn1.turnClock, null, listOf(UnstableSnapshot(listOf(p1a, p1b, pForeign))), expectedLeaseId = "settle-lease-1")

            // Emit both events; let Wait consumer freeze w1a ahead of time while w1b & wForeign resolve directly in settleBuiltinAwaitsBatchIfAt.
            db.transaction {
                emitDynamicEventInTx(
                    schema = schema,
                    eventId = evChild1,
                    payload = DynamicEventRecordPayload(
                        ownerAgentId = root,
                        authScope = DynamicEventAuthScope(rootAgentId = root, agentId = child1, parentAgentId = root),
                        body = DynamicEventBody.SubagentCompleted(child1, root, 0L, AgentCompletionOutcome.Success, null),
                    ),
                    now = now,
                )
                emitDynamicEventInTx(
                    schema = schema,
                    eventId = evForeign,
                    payload = DynamicEventRecordPayload(
                        ownerAgentId = foreignRoot,
                        authScope = DynamicEventAuthScope(rootAgentId = foreignRoot, agentId = foreignChild, parentAgentId = foreignRoot),
                        body = DynamicEventBody.SubagentCompleted(foreignChild, foreignRoot, 0L, AgentCompletionOutcome.Success, null),
                    ),
                    now = now,
                )
            }
            val manualScope = CoroutineScope(Job().apply { cancel() })
            val consumer = DynamicEventWaitConsumer(database = db, scope = manualScope)
            try {
                assertTrue(consumer.resolveManagedWaitById(w1a))
            } finally {
                consumer.closeAndJoin()
            }

            // Settle all 3 Ws in one batch (w1a already frozen, w1b & wForeign resolved directly in-place).
            val res1 = storage.settleBuiltinAwaitsBatchIfAt(
                revertClock = turn1.revertClock,
                turnClock = turn1.turnClock,
                expectedLeaseId = "settle-lease-1",
                targets = listOf(p1a, p1b, pForeign),
                buildCompletedCommit = { rec, outcome, ts -> buildAwaitResult(rec as PendingAwait, outcome, ts) },
                timestamp = now,
            )
            assertEquals(setOf(w1a, w1b, wForeign), res1.consumedAwaitIds)
            assertEquals(evChild1, assertIs<EventOutcome.Occurred>(res1.resolvedOutcomes[w1a]).eventId)
            assertEquals(evChild1, assertIs<EventOutcome.Occurred>(res1.resolvedOutcomes[w1b]).eventId)
            assertEquals(evForeign, assertIs<EventOutcome.Occurred>(res1.resolvedOutcomes[wForeign]).eventId)

            val batch1Commits = storage.getCommitExact(res1.commitIndex).map { it.commit }
            val completedEvents1 = batch1Commits.filterIsInstance<StableSubagentCompletedEvent>()
            assertEquals(
                listOf(StableSubagentCompletedEvent(child1, AgentCompletionOutcome.Success, null, completionEventId = evChild1)),
                completedEvents1,
                "Dual-W on Owner event must write Owner body ONCE; Wait-only foreign event must NOT write Owner body",
            )
            assertEquals(setOf(evChild1), storage.findCommittedSourceEventIds(setOf(evChild1, evForeign)))
            // Directly-consumed waits (w1b, wForeign) did NOT leave wait outbox rows; w1a's outbox obligation was cleaned up.
            assertEquals(
                0,
                db.transaction {
                    exec("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = 400 AND command_id LIKE 'wait:%'") { it.next(); it.getInt(1) }
                },
            )

            // Scenario 2: Owner-first arrival order (Owner Steer for child2 arrives BEFORE Wait settles):
            // Owner commit lands with source_event_id = evChild2 -> settling W later must NOT write a second body!
            val evChild2 = DynamicEventId.Completed(child2, 0L).encode()
            val stop = DynamicEventId.Stopped(root, turn1.turnClock).encode()
            val (w2, wStop, wTimeout) = db.transaction {
                lockSingleAgentInTree(root)
                ensurePendingDynamicEventInTx(evChild2)
                ensurePendingDynamicEventInTx(stop)
                registerOwnerInterestInTx(evChild2, ownerAgentId = root)
                fun waitFor(call: String, ids: List<String>) = registerBuiltinWaitLockedInTx(
                    schema, root, turn1.revertClock, call, ids, now + 60.seconds, now,
                ).first
                Triple(waitFor("call-2", listOf(evChild2)), waitFor("stop", listOf(stop)), waitFor("timeout", emptyList()))
            }
            fun pending(call: String, id: AwaitId, events: List<String>? = null) = PendingAwait(
                call, arguments = AwaitEventArguments(call, timeoutSeconds = 60, eventIds = events),
                timeoutAt = now + 60.seconds, awaitId = id,
            )
            val batch = listOf(pending("stop", wStop, listOf(stop)), pending("call-2", w2, listOf(evChild2)), pending("timeout", wTimeout))
            storage.commitIfAt(turn1.revertClock, turn1.turnClock, null, listOf(UnstableSnapshot(batch)), expectedLeaseId = "settle-lease-1")
            db.transaction {
                emitDynamicEventInTx(
                    schema = schema,
                    eventId = evChild2,
                    payload = DynamicEventRecordPayload(
                        ownerAgentId = root,
                        authScope = DynamicEventAuthScope(rootAgentId = root, agentId = child2, parentAgentId = root),
                        body = DynamicEventBody.SubagentCompleted(child2, root, 0L, AgentCompletionOutcome.Success, null),
                    ),
                    now = now,
                )
            }
            // Owner-first Steer resolves only the middle tool; both other waits yield.
            val ownerBody2 = StableSubagentCompletedEvent(child2, AgentCompletionOutcome.Success, null, completionEventId = evChild2)
            val delivered = mutableListOf<Pair<String, EventOutcome?>>()
            suspend fun settle() = storage.settleBuiltinAwaitsBatchIfAt(
                revertClock = turn1.revertClock,
                turnClock = turn1.turnClock,
                expectedLeaseId = "settle-lease-1",
                targets = batch,
                trailingCommits = listOf(ownerBody2),
                trailingSourceEventIds = mapOf(0 to evChild2),
                buildCompletedCommit = { rec, outcome, ts ->
                    val pending = assertIs<PendingAwait>(rec)
                    delivered += pending.callId to outcome
                    buildAwaitResult(pending, outcome, ts)
                },
                timestamp = now,
            )
            val res2 = settle()
            assertEquals(setOf(w2, wStop, wTimeout), res2.consumedAwaitIds)
            assertEquals(setOf(w2), res2.resolvedOutcomes.keys)
            val occurred = assertIs<EventOutcome.Occurred>(res2.resolvedOutcomes[w2])
            assertEquals(evChild2, occurred.eventId)
            // Runtime maps null to interrupted; PG's internal termination marker must not escape as a delivery failure.
            assertEquals(listOf<Pair<String, EventOutcome?>>("stop" to null, "call-2" to occurred, "timeout" to null), delivered)
            val batch2Commits = storage.getCommitExact(res2.commitIndex).map { it.commit }
            assertEquals(batch.map { it.callId }, batch2Commits.filterIsInstance<StableAwait>().map { it.callId })
            val batch2Events = batch2Commits.filterIsInstance<StableSubagentCompletedEvent>()
            assertEquals(listOf(ownerBody2), batch2Events, "Owner-first trailing Steer + resolved Wait must emit body exactly once")
            assertEquals(setOf(evChild1, evChild2), storage.findCommittedSourceEventIds(setOf(evChild1, evChild2)))
            val settled = storage.inspectManagedWaits(res2.consumedAwaitIds)
            assertEquals(res2.consumedAwaitIds, settled.keys)
            assertTrue(settled.values.all { it.consumed })
            assertEquals(occurred, settled.getValue(w2).outcome)
            for (id in listOf(wStop, wTimeout)) {
                assertEquals(EventOutcome.DeliveryFailed("INTERRUPTED"), settled.getValue(id).outcome)
            }
            assertFailsWith<PendingRecordMismatchException> { settle() }
            assertEquals(res2.commitIndex, storage.latestIndex())
            assertEquals(settled, storage.inspectManagedWaits(res2.consumedAwaitIds))
            db.transaction {
                for (rows in listOf("event_interests WHERE await_id IS NOT NULL", "scheduled_jobs WHERE kind = 'await.expire'",
                    "dynamic_events WHERE event_id LIKE 'await:%'", "pg_wakeup_outbox WHERE command_id LIKE 'wait:%'")) {
                    assertEquals(0, exec("SELECT count(*) FROM $rows") { it.next(); it.getInt(1) }, rows)
                }
            }
        }
    }

    test("validateAndLockDynamicEventTargetsInTx enforces syntax, privacy, auth, stopped/completed/resolved decision table") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val root = AgentId(500)
            val child = AgentId(501)
            db.transaction {
                insertTestAgent(500)
                insertTestSession(500)
                insertTestAgent(501, root = 500, parent = 500)
            }
            val storage = PostgresAgentStorage.open(db, root)
            storage.initialize(ledgerSettings())
            val allowAll = DynamicEventAuthorizer { _, _, _, _ -> true }
            val denyAll = DynamicEventAuthorizer { _, _, _, _ -> false }

            // Syntax & duplicate & private timeout & authorization checks.
            assertEquals(
                DynamicEventErrorCode.InvalidEventId,
                assertFailsWith<DynamicEventException> {
                    db.transaction { validateAndLockDynamicEventTargetsInTx(listOf("not-valid"), allowAll) }
                }.code,
            )
            assertEquals(
                DynamicEventErrorCode.InvalidEventId,
                assertFailsWith<DynamicEventException> {
                    db.transaction { validateAndLockDynamicEventTargetsInTx(listOf("agent:500:stopped:1", "agent:500:stopped:1"), allowAll) }
                }.code,
            )
            assertEquals(
                DynamicEventErrorCode.Forbidden,
                assertFailsWith<DynamicEventException> {
                    db.transaction { validateAndLockDynamicEventTargetsInTx(listOf("await:1:timeout"), allowAll) }
                }.code,
            )
            assertEquals(
                DynamicEventErrorCode.Forbidden,
                assertFailsWith<DynamicEventException> {
                    db.transaction { validateAndLockDynamicEventTargetsInTx(listOf("agent:500:stopped:1"), denyAll) }
                }.code,
            )

            // Idle agent (t=0, s=0): stopped:1 is Pending (idle reservation), stopped:2 is UNISSUED_GENERATION.
            val idleRes = db.transaction {
                validateAndLockDynamicEventTargetsInTx(listOf("agent:500:stopped:1", "agent:501:completed:0"), allowAll).second
            }
            assertEquals(
                listOf(
                    ValidatedEventRegistration.Pending("agent:500:stopped:1"),
                    ValidatedEventRegistration.Pending("agent:501:completed:0"),
                ),
                idleRes,
            )
            assertEquals(
                DynamicEventErrorCode.UnissuedGeneration,
                assertFailsWith<DynamicEventException> {
                    db.transaction { validateAndLockDynamicEventTargetsInTx(listOf("agent:500:stopped:2"), allowAll) }
                }.code,
            )
            // Root agent NEVER issues Completed events.
            assertEquals(
                DynamicEventErrorCode.UnissuedGeneration,
                assertFailsWith<DynamicEventException> {
                    db.transaction { validateAndLockDynamicEventTargetsInTx(listOf("agent:500:completed:0"), allowAll) }
                }.code,
            )

            // Active turn (t=1, s=0): stopped:1 is Pending, stopped:2 is UNISSUED_GENERATION.
            storage.beginTurn(leaseId = "val-lease-1", expectedTurnClock = TurnClock(0))
            assertEquals(
                listOf(ValidatedEventRegistration.Pending("agent:500:stopped:1")),
                db.transaction { validateAndLockDynamicEventTargetsInTx(listOf("agent:500:stopped:1"), allowAll).second },
            )
            assertEquals(
                DynamicEventErrorCode.UnissuedGeneration,
                assertFailsWith<DynamicEventException> {
                    db.transaction { validateAndLockDynamicEventTargetsInTx(listOf("agent:500:stopped:2"), allowAll) }
                }.code,
            )

            // Sealed turn (t=1, s=1): stopped:1 is Ready, stopped:2 is Pending!
            storage.stopTurn(TurnClock(1), "val-lease-1")
            val sealedRes = db.transaction {
                validateAndLockDynamicEventTargetsInTx(listOf("agent:500:stopped:1", "agent:500:stopped:2"), allowAll).second
            }
            assertIs<ValidatedEventRegistration.Ready>(sealedRes[0])
            assertEquals(ValidatedEventRegistration.Pending("agent:500:stopped:2"), sealedRes[1])
            val restored = db.transaction {
                collectExpiredEventsAndAwaitsInTx(pgClockTimestamp() + DefaultOccurredEventRetention + 1.seconds)
                validateAndLockDynamicEventTargetsInTx(listOf("agent:500:stopped:1"), allowAll).second.single()
            }
            assertNull(assertIs<ValidatedEventRegistration.Ready>(restored).outcome.occurredAt)
        }
    }
}
