package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.insertTestAgent
import io.github.stream29.kodex.agentstorage.postgres.insertTestSession
import io.github.stream29.kodex.agentstorage.postgres.lockSingleAgentInTree
import io.github.stream29.kodex.agentstorage.postgres.withIsolatedPostgresDatabaseSuspend
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlClaim
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.AgentTurnError
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.agentturn.contract.canonicalIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Deterministic in-process [TurnStore] fake for testing [WakeupOutboxWorker] admission windows,
 * System deduplication proofs, single derived wait retry, and dead-letter isolation against PG17.
 */
internal class FakeRelayTurnStore(
    val clockMs: AtomicLong = AtomicLong(1_000_000L),
    override val deduplicationTtlMs: Long = 100_000L,
) : TurnStore {
    val admittedLog = CopyOnWriteArrayList<Pair<AgentId, TurnControl>>()
    private val lock = Any()
    private val dedupFingerprints = LinkedHashMap<Triple<AgentId, ControlDeduplicationScope, String>, String>()
    private val queues = LinkedHashMap<AgentId, MutableList<TurnControl>>()
    private val versions = LinkedHashMap<AgentId, Long>()

    override suspend fun currentTimeMs(): Long = clockMs.get()
    var duringAdmissionRead: () -> Unit = {}

    fun seedAdmissionRecord(
        agentId: AgentId,
        scope: ControlDeduplicationScope,
        commandId: String,
        fingerprint: String = "pre-seeded-fp",
    ) = synchronized(lock) {
        dedupFingerprints[Triple(agentId, scope, commandId)] = fingerprint
    }

    fun seedQueuedControl(agentId: AgentId, control: TurnControl) = synchronized(lock) {
        queues.getOrPut(agentId) { mutableListOf() }.add(control)
        versions[agentId] = (versions[agentId] ?: 0L) + 1L
    }

    override suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
        notAfterMs: Long?,
    ): ControlAdmission = synchronized(lock) {
        val key = Triple(agentId, deduplicationScope, control.commandId)
        val fp = control.canonicalIdentity()
        val existing = dedupFingerprints[key]
        if (existing != null) {
            return@synchronized if (existing == fp) ControlAdmission.AlreadyAccepted else ControlAdmission.PayloadConflict
        }
        if (notAfterMs != null && clockMs.get() > notAfterMs) {
            return@synchronized ControlAdmission.WindowExpired
        }
        dedupFingerprints[key] = fp
        queues.getOrPut(agentId) { mutableListOf() }.add(control)
        versions[agentId] = (versions[agentId] ?: 0L) + 1L
        admittedLog += agentId to control
        ControlAdmission.Accepted
    }

    override suspend fun hasAdmissionRecord(
        agentId: AgentId,
        deduplicationScope: ControlDeduplicationScope,
        commandId: String,
    ): Boolean = synchronized(lock) {
        duringAdmissionRead()
        Triple(agentId, deduplicationScope, commandId) in dedupFingerprints
    }

    override suspend fun listControlsWithVersion(agentId: AgentId): ControlsSnapshot = synchronized(lock) {
        ControlsSnapshot(versions[agentId] ?: 0L, queues[agentId]?.toList().orEmpty())
    }

    override suspend fun listRawControlsWithVersion(agentId: AgentId): RawControlsSnapshot = synchronized(lock) {
        val cmds = queues[agentId]?.toList().orEmpty()
        RawControlsSnapshot(
            version = versions[agentId] ?: 0L,
            entries = cmds.mapIndexed { idx, cmd ->
                QueuedControlEntry.Valid(TurnControlJson.encodeToString(TurnControl.serializer(), cmd), idx, cmd)
            },
        )
    }

    override suspend fun startTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease = error("unused")
    override suspend fun heartbeatTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease = error("unused")
    override suspend fun finishTurnIfIdle(agentId: AgentId, leaseId: TurnLeaseId): Boolean = error("unused")
    override suspend fun releaseAndWake(agentId: AgentId, leaseId: TurnLeaseId, stopSettled: Boolean): TurnReleasePhase = error("unused")
    override suspend fun transitionTurnState(agentId: AgentId, expected: TurnState.Active, next: TurnState.Active): Boolean = error("unused")
    override suspend fun getTurnState(agentId: AgentId): TurnState = TurnState.NotActive
    override suspend fun listActiveAgents(agentIds: Collection<AgentId>?): Set<AgentId> = emptySet()
    override fun subscribeTurnState(agentId: AgentId): Flow<TurnState> = emptyFlow()
    override suspend fun signalCancel(agentId: AgentId, expectedLeaseId: TurnLeaseId?): StopResult = StopResult.NoActiveLease
    override suspend fun peekHeadEntry(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        selection: ControlSelection,
        allowCancellingForFailTurn: Boolean,
    ): io.github.stream29.kodex.agentturn.contract.PeekedControlEntry? = null
    override suspend fun dequeueHead(agentId: AgentId, leaseId: TurnLeaseId, claim: ControlClaim): Boolean = false
    override suspend fun dequeueFailTurn(agentId: AgentId, leaseId: TurnLeaseId, claim: ControlClaim): Boolean = false
    override fun subscribeControls(agentId: AgentId): Flow<ControlsSnapshot> = emptyFlow()
    override suspend fun pruneControls(agentId: AgentId, oldRevertClock: RevertClock): List<TurnControl> = emptyList()
    override suspend fun publishTurnError(agentId: AgentId, error: TurnError) = Unit
    override fun subscribeTurnErrors(): Flow<AgentTurnError> = emptyFlow()
    override suspend fun publishHead(agentId: AgentId, head: TimelineHead) = Unit
    override fun subscribeHead(agentId: AgentId): Flow<TimelineHead> = emptyFlow()
    override suspend fun claimExpiredWatchdog(limit: Int): List<WatchdogEntry> = emptyList()
    override suspend fun wakeWatchdogWorkIfClaimed(entry: WatchdogEntry, recovery: TurnControl?): Boolean = false
    override suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean = false
    override suspend fun discardWatchdogWorkIfClaimed(entry: WatchdogEntry): Boolean = false
    override fun close() = Unit
}

private data class OutboxRowSnapshot(
    val id: Long,
    val agentId: AgentId,
    val commandId: String,
    val eventId: String?,
    val notAfterMs: Long?,
    val evidenceUntilMs: Long?,
    val deadLetterError: String?,
    val attempts: Int,
)

private fun PostgresDatabase.readAllOutboxRows(): List<OutboxRowSnapshot> = transaction {
    exec(
        "SELECT id, agent_id, command_id, event_id, not_after_ms, dead_letter_error, attempts, dedup_evidence_valid_until_ms FROM pg_wakeup_outbox ORDER BY id ASC",
    ) { rs ->
        buildList {
            while (rs.next()) {
                add(
                    OutboxRowSnapshot(
                        id = rs.getLong(1),
                        agentId = AgentId(rs.getInt(2)),
                        commandId = rs.getString(3),
                        eventId = rs.getString(4),
                        notAfterMs = rs.getLong(5).let { if (rs.wasNull()) null else it },
                        deadLetterError = rs.getString(6),
                        attempts = rs.getInt(7),
                        evidenceUntilMs = rs.getLong(8).takeUnless { rs.wasNull() },
                    ),
                )
            }
        }
    }.orEmpty()
}

private fun PostgresDatabase.seedOutboxAgents() = transaction {
    insertTestAgent(12)
    insertTestSession(12)
    insertTestAgent(13, root = 12, parent = 12)
}

private fun PostgresDatabase.insertResolvedBuiltinWaitAndOutbox(
    agentId: AgentId,
    callId: String,
    now: Instant,
): Pair<AwaitId, Long> = transaction {
    val schema = config.schema
    lockSingleAgentInTree(agentId)
    val awaitId = allocateAwaitId(schema)
    val outcome = EventOutcome.TimedOut(DynamicEventId.Timeout(awaitId).encode(), now)
    val encodedOutcome = DynamicEventJson.encodeToString(EventOutcome.serializer(), outcome)
    exec(
        """
        INSERT INTO event_awaits (await_id, mode, agent_id, epoch, call_id, expires_at, attach_version, attach_seq, attach_claimed, result_json)
        VALUES (${awaitId.value}, 'builtin', ${agentId.value}, 1, '$callId', now(), 0, 0, FALSE, '$encodedOutcome')
        """.trimIndent(),
    )
    val cmd = TurnControl.BuiltinAwaitEvent(
        commandId = waitDeliveryCommandId(awaitId),
        targetEpoch = RevertClock(1),
        awaitId = awaitId,
        callId = callId,
        outcome = outcome,
    )
    insertWakeupOutboxInTx(schema, agentId, cmd, eventId = null, createdAt = now)
    val rowId = exec("SELECT id FROM pg_wakeup_outbox WHERE agent_id = ${agentId.value} AND command_id = '${cmd.commandId}'") { rs ->
        check(rs.next()); rs.getLong(1)
    }!!
    awaitId to rowId
}

val wakeupOutboxWorkerTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("immediate relay preserves per-agent FIFO head order, SKIP LOCKED across workers, and wakeups Flow") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedOutboxAgents()
            val store = FakeRelayTurnStore()
            val wakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
            val a1 = AgentId(12)
            val a2 = AgentId(13)

            db.transaction {
                insertWakeupOutboxInTx(db.config.schema, a1, TurnControl.Resume("a1-cmd-1", RevertClock(1)))
                insertWakeupOutboxInTx(db.config.schema, a1, TurnControl.Resume("a1-cmd-2", RevertClock(1)))
                insertWakeupOutboxInTx(db.config.schema, a2, TurnControl.Resume("a2-cmd-1", RevertClock(1)))
            }

            // Concurrent SKIP LOCKED check: Worker 1 holds a1-cmd-1 in flight; Worker 2 skips a1 and delivers a2-cmd-1.
            val a1Entered = CompletableDeferred<Unit>()
            val releaseA1 = CompletableDeferred<Unit>()
            val delivered = Channel<String>(Channel.UNLIMITED)

            coroutineScope {
                val worker1 = WakeupOutboxWorker(
                    database = db,
                    scope = this,
                    turnStore = store,
                    wakeups = wakeups,
                    batchSize = 1,
                    outboxSweepInterval = 30.seconds,
                    deliveryTimeout = 10.seconds,
                    deliverOverride = { entry, cmd ->
                        if (entry.commandId == "a1-cmd-1") {
                            a1Entered.complete(Unit)
                            releaseA1.await()
                        }
                        store.enqueueControl(entry.agentId, cmd, ControlDeduplicationScope.System, entry.notAfterMs)
                        delivered.send(entry.commandId)
                        WakeupDeliveryOutcome.Admitted
                    },
                )
                try {
                    withTimeout(5.seconds) { a1Entered.await() }
                    val worker2 = WakeupOutboxWorker(
                        database = db,
                        scope = this,
                        turnStore = store,
                        outboxSweepInterval = 30.seconds,
                        deliverOverride = { entry, cmd ->
                            store.enqueueControl(entry.agentId, cmd, ControlDeduplicationScope.System, entry.notAfterMs)
                            delivered.send(entry.commandId)
                            WakeupDeliveryOutcome.Admitted
                        },
                    )
                    try {
                        // a2-cmd-1 is delivered without blocking on a1-cmd-1; a1-cmd-2 must wait behind a1-cmd-1!
                        assertEquals("a2-cmd-1", withTimeout(5.seconds) { delivered.receive() })
                        assertTrue(delivered.tryReceive().isFailure, "a1-cmd-2 must respect per-agent head ordering behind a1-cmd-1")
                        releaseA1.complete(Unit)
                        assertEquals("a1-cmd-1", withTimeout(5.seconds) { delivered.receive() })
                        wakeups.tryEmit(Unit)
                        assertEquals("a1-cmd-2", withTimeout(5.seconds) { delivered.receive() })
                    } finally {
                        worker2.closeAndJoin()
                    }
                } finally {
                    worker1.closeAndJoin()
                }
            }

            assertTrue(db.readAllOutboxRows().isEmpty())
            assertEquals(listOf("a1-cmd-1", "a1-cmd-2"), store.listControlsWithVersion(a1).commands.map { it.commandId })
            assertEquals(listOf("a2-cmd-1"), store.listControlsWithVersion(a2).commands.map { it.commandId })
        }
    }

    test("reclaim after crash keeps first Redis deadlines and fails closed at TTL or without evidence") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedOutboxAgents()
            val agent = AgentId(12)
            val scope = CoroutineScope(Job().apply { cancel() })
            for ((index, redisNow) in listOf(1_100_000L, 1_010_001L, 1_099_999L).withIndex()) {
                val (id, rowId) = db.insertResolvedBuiltinWaitAndOutbox(agent, "crash-$index", Clock.System.now())
                val first = WakeupOutboxWorker(
                    db, scope, FakeRelayTurnStore(), admissionWindowMs = 10_000L,
                    deliverOverride = { _, _ -> throw CancellationException("crash after claim") },
                )
                try {
                    assertFailsWith<CancellationException> { first.drainOnce() }
                } finally {
                    first.closeAndJoin()
                }
                val claimed = db.readAllOutboxRows().single()
                assertEquals(1_010_000L, claimed.notAfterMs)
                assertEquals(1_100_000L, claimed.evidenceUntilMs)
                val missing = index == 1
                db.transaction {
                    exec("UPDATE pg_wakeup_outbox SET claim_until = now() - interval '1 second' WHERE id = $rowId")
                    if (missing) exec("UPDATE pg_wakeup_outbox SET dedup_evidence_valid_until_ms = NULL WHERE id = $rowId")
                }
                val replacement = WakeupOutboxWorker(
                    db, scope, FakeRelayTurnStore(AtomicLong(redisNow), deduplicationTtlMs = 500_000L),
                    admissionWindowMs = 50_000L,
                )
                try {
                    assertEquals(1, replacement.drainOnce())
                    val rows = db.readAllOutboxRows()
                    val original = rows.single { it.id == rowId }
                    assertEquals(2, original.attempts)
                    assertEquals(claimed.notAfterMs, original.notAfterMs)
                    assertEquals(if (missing) null else claimed.evidenceUntilMs, original.evidenceUntilMs)
                    if (redisNow < 1_100_000L && !missing) {
                        assertEquals(WAIT_RETRY_ISSUED_DEAD_LETTER, original.deadLetterError)
                        assertEquals("wait-retry:${id.value}:$rowId", rows.single { it.id != rowId }.commandId)
                        assertEquals(1, replacement.drainOnce())
                        assertEquals(listOf(original), db.readAllOutboxRows())
                    } else {
                        assertEquals(WAIT_DELIVERY_UNRESOLVED_DEAD_LETTER, rows.single().deadLetterError)
                    }
                    assertEquals(0, replacement.drainOnce())
                } finally {
                    replacement.closeAndJoin()
                }
                db.transaction { cleanupWaitOutboxObligationsInTx(agent, id) }
            }
        }
    }

    test("not_after_ms window expiry derives SINGLE wait-retry on confirmed non-admission, blocks second expiry and ambiguous proof") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedOutboxAgents()
            val agent = AgentId(12)
            val now = Clock.System.now()

            // Case 1: Initial wait:<id> expires window WITH positive non-admission proof ->
            // original row marked WAIT_RETRY_ISSUED, single derived wait-retry:<id>:<originalRowId> created & admitted,
            // and derived ACK does NOT reset WAIT_RETRY_ISSUED (and redrive/scan exclude WAIT_RETRY_ISSUED!).
            val (waitConfirmed, origRow1) = db.insertResolvedBuiltinWaitAndOutbox(agent, "call-confirmed", now)
            val clock1 = AtomicLong(1_000_000L)
            val store1 = FakeRelayTurnStore(clockMs = clock1, deduplicationTtlMs = 100_000L)
            val alerts1 = CopyOnWriteArrayList<Triple<AgentId, String, String>>()
            val manualScope = CoroutineScope(Job().apply { cancel() })

            val worker1 = WakeupOutboxWorker(
                database = db,
                scope = manualScope,
                turnStore = store1,
                admissionWindowMs = 10_000L,
                outboxSweepInterval = 60.seconds,
                onDeadLetterAlert = { a, c, r -> alerts1 += Triple(a, c, r) },
                deliverOverride = { entry, cmd ->
                    // On first claim of initial wait:<id>, advance Redis clock past not_after_ms (still inside dedupTtlMs!).
                    if (entry.commandId == waitDeliveryCommandId(waitConfirmed)) {
                        clock1.set(entry.notAfterMs + 1_000L)
                    }
                    when (store1.enqueueControl(entry.agentId, cmd, ControlDeduplicationScope.System, entry.notAfterMs)) {
                        ControlAdmission.Accepted, ControlAdmission.AlreadyAccepted -> WakeupDeliveryOutcome.Admitted
                        ControlAdmission.WindowExpired -> WakeupDeliveryOutcome.WindowExpired
                        ControlAdmission.PayloadConflict -> WakeupDeliveryOutcome.Conflict
                    }
                },
            )
            try {
                // Drain 1: initial row hits WindowExpired -> verified never admitted -> marks WAIT_RETRY_ISSUED + inserts derived retry.
                assertEquals(1, worker1.drainOnce())
                val retryCmdId = waitRetryCommandId(waitConfirmed, origRow1)
                val rowsAfterDerive = db.readAllOutboxRows()
                assertEquals(2, rowsAfterDerive.size)
                val origAfterDerive = rowsAfterDerive.single { it.id == origRow1 }
                assertEquals(WAIT_RETRY_ISSUED_DEAD_LETTER, origAfterDerive.deadLetterError)
                val derivedRow = rowsAfterDerive.single { it.commandId == retryCmdId }
                assertNull(derivedRow.deadLetterError)
                assertNull(derivedRow.notAfterMs, "Derived retry must get a fresh window stamped on first claim")

                // Scan and redrive MUST exclude WAIT_RETRY_ISSUED.
                db.jdbcDataSource.connection.use { conn ->
                    assertTrue(conn.scanActionableOutboxDeadLetters().isEmpty())
                    assertFalse(conn.redriveOutboxDeadLetter(db.config.schema, origRow1))
                }

                // Drain 2: derived retry delivers cleanly & deletes ONLY the derived row; original WAIT_RETRY_ISSUED stays untouched!
                assertEquals(1, worker1.drainOnce())
                val rowsAfterRetryAck = db.readAllOutboxRows()
                assertEquals(1, rowsAfterRetryAck.size)
                assertEquals(origRow1, rowsAfterRetryAck.single().id)
                assertEquals(WAIT_RETRY_ISSUED_DEAD_LETTER, rowsAfterRetryAck.single().deadLetterError)
                assertEquals(listOf(retryCmdId), store1.listControlsWithVersion(agent).commands.map { it.commandId })
                assertTrue(alerts1.isEmpty())

                // Consuming W cleans up WAIT_RETRY_ISSUED dead-letter row!
                db.transaction { cleanupWaitOutboxObligationsInTx(agent, waitConfirmed) }
                assertTrue(db.readAllOutboxRows().isEmpty())
            } finally {
                worker1.closeAndJoin()
            }

            // Case 2: Second window expiry on derived wait-retry MUST NOT chain another retry -> WAIT_DELIVERY_UNRESOLVED + alert!
            val (waitSecondExpiry, origRow2) = db.insertResolvedBuiltinWaitAndOutbox(agent, "call-double-expire", now)
            val clock2 = AtomicLong(2_000_000L)
            val store2 = FakeRelayTurnStore(clockMs = clock2, deduplicationTtlMs = 100_000L)
            val alerts2 = CopyOnWriteArrayList<Triple<AgentId, String, String>>()
            val worker2 = WakeupOutboxWorker(
                database = db,
                scope = manualScope,
                turnStore = store2,
                admissionWindowMs = 10_000L,
                outboxSweepInterval = 60.seconds,
                onDeadLetterAlert = { a, c, r -> alerts2 += Triple(a, c, r) },
                deliverOverride = { entry, _ ->
                    // Force BOTH initial row AND derived retry row to miss their admission windows.
                    clock2.set(entry.notAfterMs + 500L)
                    WakeupDeliveryOutcome.WindowExpired
                },
            )
            try {
                assertEquals(1, worker2.drainOnce()) // derives wait-retry
                assertEquals(1, worker2.drainOnce()) // derived retry ALSO expires -> dead-letter WAIT_DELIVERY_UNRESOLVED
            } finally {
                worker2.closeAndJoin()
            }
            assertTrue(origRow2 > 1L)
            val retryCmdId2 = waitRetryCommandId(waitSecondExpiry, origRow2)
            assertEquals(waitSecondExpiry to origRow2, parseWaitRetryCommandIdOrNull(retryCmdId2))
            val rows2 = db.readAllOutboxRows()
            assertEquals(2, rows2.size, "Must NEVER chain a third retry row")
            assertEquals(WAIT_RETRY_ISSUED_DEAD_LETTER, rows2.single { it.id == origRow2 }.deadLetterError)
            assertEquals(WAIT_DELIVERY_UNRESOLVED_DEAD_LETTER, rows2.single { it.commandId == retryCmdId2 }.deadLetterError)
            assertEquals(listOf(Triple(agent, retryCmdId2, WAIT_DELIVERY_UNRESOLVED_DEAD_LETTER)), alerts2.toList())
            db.transaction { cleanupWaitOutboxObligationsInTx(agent, waitSecondExpiry) }

            // Case 3: Ambiguous outcome (System dedup TTL elapsed so non-admission CANNOT be proven!) ->
            // MUST NOT derive retry; marks WAIT_DELIVERY_UNRESOLVED directly and fires alert!
            val (waitAmbiguous, origRow3) = db.insertResolvedBuiltinWaitAndOutbox(agent, "call-ambiguous", now)
            val clock3 = AtomicLong(3_000_000L)
            val store3 = FakeRelayTurnStore(clockMs = clock3, deduplicationTtlMs = 50_000L)
            store3.duringAdmissionRead = { clock3.set(3_050_000L) }
            val alerts3 = CopyOnWriteArrayList<Triple<AgentId, String, String>>()
            val worker3 = WakeupOutboxWorker(
                database = db,
                scope = manualScope,
                turnStore = store3,
                admissionWindowMs = 10_000L,
                outboxSweepInterval = 60.seconds,
                onDeadLetterAlert = { a, c, r -> alerts3 += Triple(a, c, r) },
                deliverOverride = { entry, _ ->
                    // Proof starts inside TTL, then crosses the exact boundary during the lookup.
                    clock3.set(entry.notAfterMs + 1L)
                    WakeupDeliveryOutcome.WindowExpired
                },
            )
            try {
                assertEquals(1, worker3.drainOnce())
            } finally {
                worker3.closeAndJoin()
            }
            val rows3 = db.readAllOutboxRows()
            assertEquals(1, rows3.size, "Ambiguous evidence must NOT derive a retry")
            assertEquals(origRow3, rows3.single().id)
            assertEquals(WAIT_DELIVERY_UNRESOLVED_DEAD_LETTER, rows3.single().deadLetterError)
            assertEquals(
                listOf(Triple(agent, waitDeliveryCommandId(waitAmbiguous), WAIT_DELIVERY_UNRESOLVED_DEAD_LETTER)),
                alerts3.toList(),
            )
            db.transaction { cleanupWaitOutboxObligationsInTx(agent, waitAmbiguous) }

            // Case 4: Non-wait ordinary command missing its admission window dead-letters as ADMISSION_WINDOW_EXPIRED without minting a new ID!
            db.transaction {
                insertWakeupOutboxInTx(db.config.schema, agent, TurnControl.Resume("ordinary-expired", RevertClock(1)))
            }
            val worker4 = WakeupOutboxWorker(
                database = db,
                scope = manualScope,
                turnStore = store3,
                admissionWindowMs = 10_000L,
                outboxSweepInterval = 60.seconds,
                deliverOverride = { _, _ -> WakeupDeliveryOutcome.WindowExpired },
            )
            try {
                assertEquals(1, worker4.drainOnce())
            } finally {
                worker4.closeAndJoin()
            }
            val ordinaryRow = db.readAllOutboxRows().single()
            assertEquals("ordinary-expired", ordinaryRow.commandId)
            assertEquals(ADMISSION_WINDOW_EXPIRED_DEAD_LETTER, ordinaryRow.deadLetterError)
        }
    }

    test("dead-letter isolation unblocks subsequent rows, redrive clears dead-letter, and dead letters protect dynamic_events from GC") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedOutboxAgents()
            val schema = db.config.schema
            val root = AgentId(12)
            val child = AgentId(13)
            val now = Clock.System.now()
            val store = FakeRelayTurnStore()
            val alerts = CopyOnWriteArrayList<Triple<AgentId, String, String>>()
            val manualScope = CoroutineScope(Job().apply { cancel() })

            // Create an already-expired occurred event referenced by a dead-lettered outbox row.
            val eventId = DynamicEventId.Completed(child, 0L).encode()
            val expiredTime = now - 60.seconds
            db.transaction {
                emitDynamicEventInTx(
                    schema = schema,
                    eventId = eventId,
                    payload = DynamicEventRecordPayload(
                        ownerAgentId = null,
                        authScope = DynamicEventAuthScope(rootAgentId = root, agentId = child, parentAgentId = root),
                        body = DynamicEventBody.SubagentCompleted(child, root, 0L, AgentCompletionOutcome.Success, null),
                    ),
                    now = expiredTime,
                    eventRetention = 1.seconds,
                )
            }

            // Insert: (1) corrupted JSON outbox row, (2) conflicting command referencing expired eventId, (3) healthy follow-up row!
            val conflictCmd = TurnControl.Resume("conflict-cmd", RevertClock(1))
            val healthyCmd = TurnControl.Resume("healthy-cmd", RevertClock(1))
            store.seedAdmissionRecord(root, ControlDeduplicationScope.System, conflictCmd.commandId, fingerprint = "different-fp")

            db.transaction {
                exec(
                    """
                    INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, event_id, created_at)
                    VALUES (12, 'corrupt-row', '{not-json', NULL, statement_timestamp())
                    """.trimIndent(),
                )
                insertWakeupOutboxInTx(schema, root, conflictCmd, eventId = eventId)
                insertWakeupOutboxInTx(schema, root, healthyCmd, eventId = null)
            }

            val worker = WakeupOutboxWorker(
                database = db,
                scope = manualScope,
                turnStore = store,
                outboxSweepInterval = 60.seconds,
                onDeadLetterAlert = { a, c, r -> alerts += Triple(a, c, r) },
            )
            try {
                // Drain 1 isolates corrupt-row; Drain 2 isolates conflict-cmd; Drain 3 delivers healthy-cmd cleanly!
                assertEquals(1, worker.drainOnce())
                assertEquals(1, worker.drainOnce())
                assertEquals(1, worker.drainOnce())
            } finally {
                worker.closeAndJoin()
            }

            // healthy-cmd was NOT blocked by the two earlier dead-lettered rows!
            assertEquals(listOf("healthy-cmd"), store.listControlsWithVersion(root).commands.map { it.commandId })
            val deadLetters = db.jdbcDataSource.connection.use { it.scanActionableOutboxDeadLetters() }
            assertEquals(listOf("corrupt-row", "conflict-cmd"), deadLetters.map { it.commandId })
            assertTrue(deadLetters[0].error.startsWith("CORRUPT_PAYLOAD"))
            assertEquals("CONTROL_CONFLICT", deadLetters[1].error)
            assertEquals(2, alerts.size)

            // CRITICAL (§六): CollectEvents GC MUST NOT delete expired dynamic_events row while a dead-lettered outbox row still references it!
            val (gcBlocked, _) = db.transaction { collectExpiredEventsAndAwaitsInTx(now) }
            assertEquals(0, gcBlocked)
            assertEquals(
                1,
                db.transaction {
                    exec("SELECT count(*) FROM dynamic_events WHERE event_id = '$eventId'") { it.next(); it.getInt(1) }
                },
            )

            // Redrive conflict-cmd after clearing conflict (simulate manual operator resolution) -> delivers, deletes outbox row,
            // clears dead-letter, and NOW CollectEvents GC reclaims the expired dynamic_events row!
            val conflictRowId = deadLetters.single { it.commandId == "conflict-cmd" }.id
            val freshStore = FakeRelayTurnStore(clockMs = store.clockMs)
            assertTrue(db.jdbcDataSource.connection.use { it.redriveOutboxDeadLetter(schema, conflictRowId) })
            assertEquals(
                listOf("corrupt-row"),
                db.jdbcDataSource.connection.use { it.scanActionableOutboxDeadLetters() }.map { it.commandId },
            )
            val redriveWorker = WakeupOutboxWorker(
                database = db,
                scope = manualScope,
                turnStore = freshStore,
                outboxSweepInterval = 60.seconds,
            )
            try {
                assertEquals(1, redriveWorker.drainOnce())
            } finally {
                redriveWorker.closeAndJoin()
            }
            assertEquals(listOf("conflict-cmd"), freshStore.listControlsWithVersion(root).commands.map { it.commandId })
            val (gcAfterRedrive, _) = db.transaction { collectExpiredEventsAndAwaitsInTx(now) }
            assertEquals(1, gcAfterRedrive)
            assertEquals(
                0,
                db.transaction {
                    exec("SELECT count(*) FROM dynamic_events WHERE event_id = '$eventId'") { it.next(); it.getInt(1) }
                },
            )
        }
    }
}
