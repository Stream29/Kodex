package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.LockOrderDriftException
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.RowLockMode
import io.github.stream29.kodex.agentstorage.postgres.TreeLockMode
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeLocks
import io.github.stream29.kodex.agentstorage.postgres.isPendingSubagentAsk
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.agentstorage.postgres.suspendTransactionRetryingDrift
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentturn.contract.AcpControlAdmission
import io.github.stream29.kodex.agentturn.contract.AcpNotLiveReason
import io.github.stream29.kodex.agentturn.contract.AcpWaitArmResult
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.sql.Connection
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

public const val WAIT_RETRY_ISSUED_DEAD_LETTER: String = "WAIT_RETRY_ISSUED"
public const val WAIT_DELIVERY_UNRESOLVED_DEAD_LETTER: String = "WAIT_DELIVERY_UNRESOLVED"
public const val ADMISSION_WINDOW_EXPIRED_DEAD_LETTER: String = "ADMISSION_WINDOW_EXPIRED"

/** Legacy v9 timeout command ID helper, retained ONLY for v9 -> v10 migration verification. */
public fun awaitTimeoutCommandId(revertClock: RevertClock, callId: String): String =
    "await-timeout:${revertClock.value}:$callId"

public data class WakeupOutboxEntry(
    public val id: Long,
    public val agentId: AgentId,
    public val commandId: String,
    public val payloadJson: String,
    public val eventId: String?,
    public val claimToken: String,
    public val attempts: Int,
    public val notAfterMs: Long,
    public val dedupEvidenceValidUntilMs: Long? = null,
)

/**
 * Outcome of attempting to deliver a single claimed [WakeupOutboxEntry] to Redis `:controls`.
 */
public sealed interface WakeupDeliveryOutcome {
    /** Admitted (`Accepted` or `AlreadyAccepted`) in Redis; relay may ACK-delete the outbox row. */
    public data object Admitted : WakeupDeliveryOutcome

    /** Redis `TIME > not_after_ms` and command was unseen in System dedup (Lua `WindowExpired`). */
    public data object WindowExpired : WakeupDeliveryOutcome

    /** Permanent payload conflict in Redis (`ControlAdmission.Conflict`). */
    public data object Conflict : WakeupDeliveryOutcome
    public data object DeferredAttachment : WakeupDeliveryOutcome
}

/**
 * Pure immediate PG-to-Redis wakeup outbox relay (§四.3 & §五.1 item 3).
 *
 * Design invariants:
 * - Zero `deliver_after` / delayed-timer responsibilities (all delays live in L0 `scheduled_jobs`).
 * - Samples target Redis `TIME` ONCE per claim batch before the short `SKIP LOCKED` claim tx,
 *   stamping `not_after_ms = COALESCE(not_after_ms, sampledRedisMs + admissionWindowMs)` without
 *   ever extending the window across retries (`0 < admissionWindowMs < deduplicationTtlMs`).
 * - Releases the PG connection before any Redis I/O, then executes ONE confirmation PG transaction
 *   keyed by `(id, claim_token)`.
 * - Enforces §五.1 item 3 single derived retry for initial `wait:<awaitId>` rows:
 *   - Requires positive proof that the original packet can no longer be admitted AND was never
 *     admitted (Redis `TIME > not_after_ms`, `TIME < dedup_evidence_valid_until_ms`
 *     proving System dedup still covers the initial attempt, `!hasAdmissionRecord`, absent from
 *     `:controls`, and PG `W.consumed_at IS NULL`).
 *   - Atomically marks the original row `dead_letter_error = 'WAIT_RETRY_ISSUED'` and inserts a
 *     single derived `wait-retry:<awaitId>:<originalRowId>` row carrying the same frozen outcome with a
 *     fresh admission window.
 *   - Derived retry ACK does NOT reset the original `WAIT_RETRY_ISSUED` row; a second window expiry
 *     or ambiguous evidence marks `WAIT_DELIVERY_UNRESOLVED` and alerts without chaining retries.
 * - Permanently corrupted payloads or conflicts are isolated in dead-letter so one bad row never
 *   blocks subsequent rows for the same or other agents.
 */
@OptIn(ExperimentalUuidApi::class)
public class WakeupOutboxWorker(
    private val database: PostgresDatabase,
    scope: CoroutineScope,
    private val turnStore: TurnStore,
    wakeups: Flow<Unit>? = null,
    private val admissionWindowMs: Long = 30_000L,
    private val claimTtlMs: Long = 10_000L,
    private val batchSize: Int = 32,
    private val maxAttempts: Int = 10,
    private val outboxSweepInterval: Duration = 2.seconds,
    private val deliveryTimeout: Duration = 3.seconds,
    private val onDeadLetterAlert: ((AgentId, String, String) -> Unit)? = null,
    private val deliverOverride: (suspend (WakeupOutboxEntry, TurnControl) -> WakeupDeliveryOutcome)? = null,
) : AutoCloseable {
    private val deduplicationTtlMs: Long = turnStore.deduplicationTtlMs

    init {
        require(admissionWindowMs > 0L) { "admissionWindowMs must be positive: $admissionWindowMs" }
        require(admissionWindowMs < deduplicationTtlMs) {
            "admissionWindowMs ($admissionWindowMs) must be strictly less than System deduplicationTtlMs ($deduplicationTtlMs)."
        }
        require(claimTtlMs > 0L) { "claimTtlMs must be positive: $claimTtlMs" }
        require(batchSize > 0) { "batchSize must be positive: $batchSize" }
        require(maxAttempts > 0) { "maxAttempts must be positive: $maxAttempts" }
        require(outboxSweepInterval.isFinite() && outboxSweepInterval.isPositive())
        require(deliveryTimeout.isFinite() && deliveryTimeout.isPositive())
    }

    private val schema = database.config.schema
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    private val forwarderJob: Job? = wakeups?.let { flow ->
        scope.launch {
            flow.collect { wakeSignal.trySend(Unit) }
        }
    }

    private val job: Job = scope.launch(database.ioDispatcher) {
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                val processed = drainOnce()
                if (processed >= batchSize) continue
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.warn(error) { "WakeupOutboxWorker sweep failed; retrying." }
                delay(minOf(outboxSweepInterval, 500.milliseconds))
                continue
            }
            withTimeoutOrNull(outboxSweepInterval) {
                wakeSignal.receive()
            }
        }
    }

    /** Executes one batch claim-deliver-confirm cycle; returns the number of claimed rows processed. */
    public suspend fun drainOnce(): Int {
        // 1. Sample target Redis TIME ONCE per batch before claiming PG rows.
        val sampledRedisMs = turnStore.currentTimeMs()
        val defaultNotAfterMs = Math.addExact(sampledRedisMs, admissionWindowMs)
        val evidenceUntilMs = Math.addExact(sampledRedisMs, deduplicationTtlMs)
        val claimToken = Uuid.random().toString()

        // 2. Short PG claim transaction (per-agent minimum non-dead-letter id, SKIP LOCKED).
        val claimed = database.suspendTransaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                """
                WITH per_agent_head AS (
                    SELECT DISTINCT ON (agent_id) id
                    FROM pg_wakeup_outbox
                    WHERE dead_letter_error IS NULL
                      AND (next_attempt_at <= statement_timestamp()
                           OR (command_id NOT LIKE 'wait:%' AND command_id NOT LIKE 'wait-retry:%'))
                    ORDER BY agent_id ASC, id ASC
                ),
                picked AS (
                    SELECT o.id
                    FROM pg_wakeup_outbox o
                    JOIN per_agent_head h ON h.id = o.id
                    WHERE o.dead_letter_error IS NULL
                      AND (o.claim_until IS NULL OR o.claim_until <= statement_timestamp())
                      AND o.next_attempt_at <= statement_timestamp()
                    ORDER BY o.agent_id ASC, o.id ASC
                    LIMIT ?
                    FOR UPDATE OF o SKIP LOCKED
                )
                UPDATE pg_wakeup_outbox o
                SET claim_token = ?,
                    claim_until = statement_timestamp() + (? * interval '1 millisecond'),
                    attempts = o.attempts + 1,
                    not_after_ms = COALESCE(o.not_after_ms, ?),
                    -- Never manufacture evidence for an already stamped row missing its first TTL.
                    dedup_evidence_valid_until_ms = COALESCE(o.dedup_evidence_valid_until_ms,
                        CASE WHEN o.not_after_ms IS NULL THEN ? END)
                FROM picked p
                WHERE o.id = p.id
                RETURNING o.id, o.agent_id, o.command_id, o.payload_json, o.event_id,
                          o.claim_token, o.attempts, o.not_after_ms, o.dedup_evidence_valid_until_ms
                """.trimIndent(),
            ).use { stmt ->
                stmt.setInt(1, batchSize)
                stmt.setString(2, claimToken)
                stmt.setLong(3, claimTtlMs)
                stmt.setLong(4, defaultNotAfterMs)
                stmt.setLong(5, evidenceUntilMs)
                stmt.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                WakeupOutboxEntry(
                                    id = rs.getLong(1),
                                    agentId = AgentId(rs.getInt(2)),
                                    commandId = rs.getString(3),
                                    payloadJson = rs.getString(4),
                                    eventId = rs.getString(5),
                                    claimToken = rs.getString(6),
                                    attempts = rs.getInt(7),
                                    notAfterMs = rs.getLong(8),
                                    dedupEvidenceValidUntilMs = rs.getLong(9).takeUnless { rs.wasNull() },
                                ),
                            )
                        }
                    }
                }
            }
        }

        if (claimed.isEmpty()) return 0

        // 3. Deliver OUTSIDE PG transaction; confirm each entry in one short PG transaction.
        for (entry in claimed) {
            currentCoroutineContext().ensureActive()
            processClaimedEntry(entry)
        }
        return claimed.size
    }

    private suspend fun processClaimedEntry(entry: WakeupOutboxEntry) {
        val decoded = try {
            TurnControlJson.decodeFromString(TurnControl.serializer(), entry.payloadJson)
        } catch (error: Exception) {
            val reason = "CORRUPT_PAYLOAD: ${error.message ?: error::class.simpleName}"
            markDeadLetter(entry, reason)
            return
        }

        val outcome = try {
            withTimeoutOrNull(deliveryTimeout) {
                val ask = (decoded as? TurnControl.Steer)?.events?.singleOrNull() as? StableSubagentAskEvent
                if (ask != null && !database.suspendTransaction { waitConnection.isPendingSubagentAsk(entry.agentId, ask) }) {
                    // An answer, cancellation or revert won before admission. Discard the obsolete notice.
                    WakeupDeliveryOutcome.Admitted
                } else {
                    deliverOverride?.invoke(entry, decoded) ?: deliverToTurnStore(entry, decoded)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logger.warn(error) { "Wakeup ${entry.commandId} delivery error for agent ${entry.agentId}; scheduling retry." }
            null
        }

        when (outcome) {
            WakeupDeliveryOutcome.DeferredAttachment -> deferAttachment(entry)
            WakeupDeliveryOutcome.Admitted -> ackOutboxRow(entry)
            WakeupDeliveryOutcome.Conflict -> markDeadLetter(entry, "CONTROL_CONFLICT")
            WakeupDeliveryOutcome.WindowExpired -> handleWindowExpired(entry, decoded)
            null -> handleTransientDeliveryFailure(entry)
        }
    }

    private suspend fun deliverToTurnStore(entry: WakeupOutboxEntry, command: TurnControl): WakeupDeliveryOutcome =
        if (command is TurnControl.AcpAwaitEvent) deliverAcp(entry, command) else when (
            turnStore.enqueueControl(
                agentId = entry.agentId,
                control = command,
                deduplicationScope = ControlDeduplicationScope.System,
                notAfterMs = entry.notAfterMs,
            )
        ) {
            ControlAdmission.Accepted, ControlAdmission.AlreadyAccepted -> WakeupDeliveryOutcome.Admitted
            ControlAdmission.WindowExpired -> WakeupDeliveryOutcome.WindowExpired
            ControlAdmission.PayloadConflict -> WakeupDeliveryOutcome.Conflict
        }

    private suspend fun deliverAcp(entry: WakeupOutboxEntry, command: TurnControl.AcpAwaitEvent): WakeupDeliveryOutcome {
        suspend fun enqueue(): AcpControlAdmission = turnStore.enqueueAcpAwaitControl(
            entry.agentId, command, ControlDeduplicationScope.System, entry.notAfterMs,
        )
        var admission = enqueue()
        if (admission is AcpControlAdmission.NotLiveAwait && admission.reason != AcpNotLiveReason.RevokedOrScopeClosed) {
            val live = database.suspendTransaction {
                val row = readWaitRow(command.awaitId) ?: return@suspendTransaction null
                if (row.mode != EventWaitMode.Acp || row.agentId != entry.agentId || row.epoch != command.targetEpoch ||
                    row.leaseId != command.leaseId.value || row.turnClock != command.turnClock || row.promptSeq != command.promptSeq ||
                    row.consumedAt != null || row.attachHandle == null || row.activeUntil == null) return@suspendTransaction null
                val remaining = (row.activeUntil - pgClockTimestamp()).inWholeMilliseconds
                if (remaining > 0) row to remaining else null
            }
            if (live != null) {
                val (row, remaining) = live
                // Redis rejects a paused ticket; only a higher PG ticket can replace it.
                val result = turnStore.armOrResumeAcpWait(entry.agentId, row.promptScope(), row.awaitId, row.ticket(), remaining)
                if (result == AcpWaitArmResult.Armed || result == AcpWaitArmResult.AlreadyLiveSameTicket) admission = enqueue()
            }
        }
        return when (admission) {
            AcpControlAdmission.Accepted, AcpControlAdmission.AlreadyAccepted -> WakeupDeliveryOutcome.Admitted
            AcpControlAdmission.PayloadConflict -> WakeupDeliveryOutcome.Conflict
            AcpControlAdmission.WindowExpired -> WakeupDeliveryOutcome.WindowExpired
            is AcpControlAdmission.NotLiveAwait -> WakeupDeliveryOutcome.DeferredAttachment
        }
    }

    private suspend fun deferAttachment(entry: WakeupOutboxEntry) {
        database.suspendTransaction {
            waitConnection.prepareStatement(
                """UPDATE pg_wakeup_outbox SET claim_token = NULL, claim_until = NULL, attempts = attempts - 1,
                   next_attempt_at = statement_timestamp() + interval '500 milliseconds'
                   WHERE id = ? AND claim_token = ?""",
            ).use {
                it.setLong(1, entry.id)
                it.setString(2, entry.claimToken)
                it.executeUpdate()
            }
        }
    }

    private suspend fun ackOutboxRow(entry: WakeupOutboxEntry) {
        database.suspendTransaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                "DELETE FROM pg_wakeup_outbox WHERE id = ? AND claim_token = ?",
            ).use { stmt ->
                stmt.setLong(1, entry.id)
                stmt.setString(2, entry.claimToken)
                stmt.executeUpdate()
            }
        }
    }

    private suspend fun handleWindowExpired(entry: WakeupOutboxEntry, command: TurnControl) {
        val initialAwaitId = parseInitialWaitCommandIdOrNull(entry.commandId)
        val retryAwait = parseWaitRetryCommandIdOrNull(entry.commandId)

        if (initialAwaitId != null) {
            // §五.1 item 3: Initial `wait:<awaitId>` may derive ONCE iff we hold complete proof that
            // the original command can no longer be admitted AND was never admitted (within System dedup TTL).
            val proofHolds = verifyInitialWaitNeverAdmitted(entry)
            if (proofHolds) {
                val derived = tryDeriveSingleWaitRetry(entry, initialAwaitId, command)
                if (derived) return
            }
            markDeadLetter(entry, WAIT_DELIVERY_UNRESOLVED_DEAD_LETTER)
            return
        }

        if (retryAwait != null) {
            // Second expiry on derived wait-retry row: NEVER chain another retry!
            markDeadLetter(entry, WAIT_DELIVERY_UNRESOLVED_DEAD_LETTER)
            return
        }

        // Ordinary (non-wait) command expired: NEVER silently mint a new commandId!
        markDeadLetter(entry, ADMISSION_WINDOW_EXPIRED_DEAD_LETTER)
    }

    /**
     * Proves outside PG that the original `wait:<awaitId>` packet cannot be admitted anymore AND
     * was never admitted:
     * 1. `redisNowMs > entry.notAfterMs` (admission window closed),
     * 2. `redisNowMs < entry.dedupEvidenceValidUntilMs` (System dedup
     *    TTL still covers the very first attempt, so absence of a dedup record is positive proof!),
     * 3. `!turnStore.hasAdmissionRecord(agentId, commandId, System)`,
     * 4. `commandId` is not present in `:controls`.
     */
    private suspend fun verifyInitialWaitNeverAdmitted(entry: WakeupOutboxEntry): Boolean = try {
        checkAdmissionEvidence(entry)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        logger.warn(error) { "Could not prove non-admission for expired wait ${entry.commandId}; treating as unresolved." }
        false
    }

    private suspend fun checkAdmissionEvidence(entry: WakeupOutboxEntry): Boolean {
        val redisNowMs = turnStore.currentTimeMs()
        val dedupEvidenceValidUntilMs = entry.dedupEvidenceValidUntilMs ?: return false
        if (redisNowMs <= entry.notAfterMs) return false
        if (redisNowMs >= dedupEvidenceValidUntilMs) return false
        if (turnStore.hasAdmissionRecord(entry.agentId, ControlDeduplicationScope.System, entry.commandId)) return false
        val rawControls = turnStore.listRawControlsWithVersion(entry.agentId)
        val absent = rawControls.entries.none { queued ->
            when (queued) {
                is QueuedControlEntry.Valid -> queued.control.commandId == entry.commandId
                is QueuedControlEntry.Corrupted -> queued.commandId == null || queued.commandId == entry.commandId
            }
        }
        // Check the far edge too: a missing key read at or beyond its TTL is not evidence.
        return absent && turnStore.currentTimeMs() in redisNowMs until dedupEvidenceValidUntilMs
    }

    private suspend fun tryDeriveSingleWaitRetry(
        entry: WakeupOutboxEntry,
        awaitId: AwaitId,
        originalCommand: TurnControl,
    ): Boolean {
        val retryId = waitRetryCommandId(awaitId, entry.id)
        val retryCommand: TurnControl = when (originalCommand) {
            is TurnControl.BuiltinAwaitEvent -> originalCommand.copy(commandId = retryId)
            is TurnControl.AcpAwaitEvent -> originalCommand.copy(commandId = retryId)
            else -> return false
        }
        val encodedRetry = TurnControlJson.encodeToString(TurnControl.serializer(), retryCommand)
        return database.suspendTransactionRetryingDrift {
            val jdbc = connection.connection as Connection
            val preRoot = lookupRootAgentId(entry.agentId) ?: return@suspendTransactionRetryingDrift false
            // §四.1 lock order: Receiver Tree Shared -> Receiver Agent KEY SHARE -> W FOR UPDATE -> outbox row FOR UPDATE.
            acquireSessionTreeLocks(mapOf(preRoot to TreeLockMode.Shared))
            val lockedAgent = lockAgentsAscending(mapOf(entry.agentId to RowLockMode.KeyShare))[entry.agentId]
                ?: return@suspendTransactionRetryingDrift false
            if (lockedAgent.rootAgentId != preRoot) {
                throw LockOrderDriftException("Agent ${entry.agentId} root drifted during wait retry derivation.")
            }

            val wait = lockEventAwaitsAscending(listOf(awaitId))[awaitId]
            if (wait == null || wait.consumedAt != null || wait.resultJson == null) {
                // Wait already consumed or gone: delete expired outbox row cleanly!
                jdbc.prepareStatement("DELETE FROM pg_wakeup_outbox WHERE id = ? AND claim_token = ?").use { stmt ->
                    stmt.setLong(1, entry.id)
                    stmt.setString(2, entry.claimToken)
                    stmt.executeUpdate()
                }
                return@suspendTransactionRetryingDrift true
            }

            // Conditionally transition original row to WAIT_RETRY_ISSUED iff still owned & live.
            val updatedOriginal = jdbc.prepareStatement(
                """
                UPDATE pg_wakeup_outbox
                SET dead_letter_error = ?, claim_token = NULL, claim_until = NULL
                WHERE id = ? AND claim_token = ? AND dead_letter_error IS NULL
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, WAIT_RETRY_ISSUED_DEAD_LETTER)
                stmt.setLong(2, entry.id)
                stmt.setString(3, entry.claimToken)
                stmt.executeUpdate()
            }
            if (updatedOriginal != 1) return@suspendTransactionRetryingDrift true

            // Insert SINGLE derived retry row with fresh not_after_ms=NULL (stamped on first claim).
            jdbc.prepareStatement(
                """
                INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, event_id, created_at)
                VALUES (?, ?, ?, NULL, statement_timestamp())
                ON CONFLICT (agent_id, command_id) DO NOTHING
                """.trimIndent(),
            ).use { stmt ->
                stmt.setInt(1, entry.agentId.value)
                stmt.setString(2, retryId)
                stmt.setString(3, encodedRetry)
                stmt.executeUpdate()
            }
            jdbc.pgNotifyChannel(outboxReadyChannel(schema))
            true
        }
    }

    private suspend fun handleTransientDeliveryFailure(entry: WakeupOutboxEntry) {
        if (entry.attempts >= maxAttempts) {
            val isWait = parseInitialWaitCommandIdOrNull(entry.commandId) != null ||
                parseWaitRetryCommandIdOrNull(entry.commandId) != null
            val reason = if (isWait) WAIT_DELIVERY_UNRESOLVED_DEAD_LETTER else "DELIVERY_ATTEMPTS_EXHAUSTED"
            markDeadLetter(entry, reason)
            return
        }
        val backoffMs = (100L shl (entry.attempts - 1).coerceAtMost(8)).coerceAtMost(5_000L)
        database.suspendTransaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                """
                UPDATE pg_wakeup_outbox
                SET claim_token = NULL,
                    claim_until = NULL,
                    next_attempt_at = statement_timestamp() + (? * interval '1 millisecond')
                WHERE id = ? AND claim_token = ? AND dead_letter_error IS NULL
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, backoffMs)
                stmt.setLong(2, entry.id)
                stmt.setString(3, entry.claimToken)
                stmt.executeUpdate()
            }
        }
    }

    private suspend fun markDeadLetter(entry: WakeupOutboxEntry, reason: String) {
        val updated = database.suspendTransaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                """
                UPDATE pg_wakeup_outbox
                SET dead_letter_error = ?, claim_token = NULL, claim_until = NULL
                WHERE id = ? AND claim_token = ? AND dead_letter_error IS NULL
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, reason)
                stmt.setLong(2, entry.id)
                stmt.setString(3, entry.claimToken)
                stmt.executeUpdate()
            }
        }
        if (updated > 0) {
            logger.error { "Wakeup outbox row ${entry.id} (${entry.commandId}) for agent ${entry.agentId} dead-lettered: $reason" }
            onDeadLetterAlert?.invoke(entry.agentId, entry.commandId, reason)
        }
    }

    public fun triggerWake() {
        wakeSignal.trySend(Unit)
    }

    public suspend fun closeAndJoin() {
        withContext(NonCancellable) {
            forwarderJob?.cancelAndJoin()
            job.cancelAndJoin()
        }
    }

    public override fun close() {
        forwarderJob?.cancel()
        job.cancel()
    }
}

public data class OutboxDeadLetterRecord(
    public val id: Long,
    public val agentId: AgentId,
    public val commandId: String,
    public val eventId: String?,
    public val attempts: Int,
    public val error: String,
)

/**
 * Scans actionable dead-lettered `pg_wakeup_outbox` rows, strictly excluding superseded original
 * rows marked `WAIT_RETRY_ISSUED` (§五.1 item 3).
 */
public fun Connection.scanActionableOutboxDeadLetters(limit: Int = 100): List<OutboxDeadLetterRecord> =
    prepareStatement(
        """
        SELECT id, agent_id, command_id, event_id, attempts, dead_letter_error
        FROM pg_wakeup_outbox
        WHERE dead_letter_error IS NOT NULL
          AND dead_letter_error <> ?
        ORDER BY id ASC
        LIMIT ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setString(1, WAIT_RETRY_ISSUED_DEAD_LETTER)
        stmt.setInt(2, limit)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        OutboxDeadLetterRecord(
                            id = rs.getLong(1),
                            agentId = AgentId(rs.getInt(2)),
                            commandId = rs.getString(3),
                            eventId = rs.getString(4),
                            attempts = rs.getInt(5),
                            error = rs.getString(6),
                        ),
                    )
                }
            }
        }
    }

/**
 * Redrives one actionable dead-lettered outbox row, strictly refusing rows marked `WAIT_RETRY_ISSUED`
 * (§五.1 item 3) and preserving `not_after_ms` so expired admission windows are never extended.
 */
public fun Connection.redriveOutboxDeadLetter(schema: String, outboxRowId: Long): Boolean {
    val updated = prepareStatement(
        """
        UPDATE pg_wakeup_outbox
        SET dead_letter_error = NULL,
            claim_token = NULL,
            claim_until = NULL,
            attempts = 0,
            next_attempt_at = statement_timestamp()
        WHERE id = ?
          AND dead_letter_error IS NOT NULL
          AND dead_letter_error <> ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, outboxRowId)
        stmt.setString(2, WAIT_RETRY_ISSUED_DEAD_LETTER)
        stmt.executeUpdate()
    }
    if (updated == 1) pgNotifyChannel(outboxReadyChannel(schema))
    return updated == 1
}
