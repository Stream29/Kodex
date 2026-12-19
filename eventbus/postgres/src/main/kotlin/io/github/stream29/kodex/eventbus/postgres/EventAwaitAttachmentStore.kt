package io.github.stream29.kodex.eventbus.postgres

import io.github.stream29.kodex.eventbus.contract.*
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.CancellationException
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.time.toJavaInstant

private val attachmentLogger = KotlinLogging.logger {}

public fun EventAwaitRecord.scopeKey(): AcpWaitScopeKey {
    check(mode == EventWaitMode.Acp)
    val binding = checkNotNull(decodeAcpHostBindingOrNull(hostBindingJson))
    return AcpWaitScopeKey(checkNotNull(leaseId), checkNotNull(turnClock), checkNotNull(promptSeq),
        binding.invocationId, binding.attachmentGeneration, checkNotNull(epoch))
}

internal fun EventAwaitRecord.promptScope(): AcpPromptScope = scopeKey().let {
    AcpPromptScope(TurnLeaseId(it.leaseId), it.turnClock, it.promptSeq, it.invocationId, it.attachmentGeneration, it.epoch)
}

internal fun EventAwaitRecord.ticket(): AcpWaitTicket = AcpWaitTicket(attachVersion, attachSeq, checkNotNull(attachHandle))
internal fun Instant.utc() = toJavaInstant().atOffset(ZoneOffset.UTC)
public val JdbcTransaction.waitConnection: Connection get() = connection.connection as Connection
internal fun JdbcTransaction.readWaitRow(id: AwaitId): EventAwaitRecord? =
    waitConnection.prepareStatement("SELECT $WaitColumns FROM event_awaits WHERE await_id = ?").use { stmt ->
        stmt.setLong(1, id.value)
        stmt.executeQuery().use { if (it.next()) it.readEventAwaitRecord() else null }
    }

public class EventAwaitAttachmentStore(
    private val database: EventDatabase,
    private val policy: WaitAttachmentPolicy = WaitAttachmentPolicy(),
) : EventAwaitService {
    private val schema = database.schema

    init {
        for (duration in listOf(policy.heartbeatLease, policy.reconnectGrace, policy.awaitRetention, policy.eventRetention)) {
            require(duration.isFinite() && duration.inWholeMicroseconds > 0)
        }
    }

    private fun JdbcTransaction.insertAttached(
        mode: EventWaitMode, principal: String, handle: String, targets: List<String>, existing: Set<String>,
        timeout: Duration? = null, ready: EventOutcome? = null, agent: AgentId? = null, epoch: RevertClock? = null,
        binding: String? = null, ask: AskId? = null, turn: TurnClock? = null, lease: String? = null, prompt: Long? = null,
    ): EventAwaitRecord {
        require(principal.isNotBlank() && handle.isNotBlank())
        val id = allocateAwaitId(schema)
        val now = pgClockTimestamp()
        val active = now + policy.heartbeatLease
        val expires = timeout?.let { (now + it).normalizeToPostgresMicros() }
        val row = waitConnection.prepareStatement(
            """
            INSERT INTO event_awaits (await_id, mode, principal, host_binding, agent_id, epoch, ask_id,
                turn_clock, lease_id, prompt_seq, expires_at, attach_version, attach_seq, attach_claimed,
                attach_handle, active_until, attached_until, result_json, retain_until)
            VALUES (?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, 0, 1, TRUE, ?, ?, ?, ?, ?)
            RETURNING $WaitColumns
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, id.value)
            stmt.setString(2, mode.wireName)
            stmt.setString(3, principal)
            stmt.setString(4, binding)
            stmt.setObject(5, agent?.value)
            stmt.setObject(6, epoch?.value)
            stmt.setObject(7, ask?.value)
            stmt.setObject(8, turn?.value)
            stmt.setString(9, lease)
            stmt.setObject(10, prompt)
            stmt.setObject(11, expires?.utc())
            val resolved = ready != null && mode.isExternalFamily
            stmt.setString(12, handle.takeUnless { resolved })
            stmt.setObject(13, if (resolved) null else active.utc())
            stmt.setObject(14, if (resolved) null else (active + policy.reconnectGrace).utc())
            stmt.setString(15, ready?.let { DynamicEventJson.encodeToString(EventOutcome.serializer(), it) })
            stmt.setObject(16, if (resolved) (now + policy.awaitRetention).utc() else null)
            stmt.executeQuery().use { check(it.next()); it.readEventAwaitRecord() }
        }
        if (ready == null) {
            installWaitInterests(id, expires, targets, existing)
        } else if (mode == EventWaitMode.Acp) {
            insertWakeupOutboxInTx(schema, checkNotNull(agent), defaultAcpControlEncoder(row, ready), eventId = null, createdAt = now)
        }
        return row
    }

    private fun JdbcTransaction.remainingActive(row: EventAwaitRecord): Long =
        (checkNotNull(row.activeUntil) - pgClockTimestamp()).inWholeMilliseconds.coerceAtLeast(0L)

    override suspend fun awaitExternal(
        principal: String,
        rawEventIds: List<String>,
        timeoutDuration: Duration?,
        authorizer: DynamicEventAuthorizer,
        attachHandle: String,
    ): RegisterExternalWaitResult = database.suspendTransactionRetryingDrift {
        if (rawEventIds.isEmpty() || timeoutDuration != null && (!timeoutDuration.isFinite() || !timeoutDuration.isPositive())) {
            throw DynamicEventException(DynamicEventErrorCode.InvalidEventId, "Expected targets and an optional positive timeout.")
        }
        val (events, registrations) = validateAndLockDynamicEventTargetsInTx(database.agentLocks, rawEventIds, authorizer)
        val ready = registrations.firstReadyOrNull()
        val row = insertAttached(EventWaitMode.External, principal, attachHandle, rawEventIds, events.keys, timeoutDuration, ready)
        if (ready != null) RegisterExternalWaitResult.ImmediateResult(row, ready)
        else RegisterExternalWaitResult.Attached(row, row.ticket(), remainingActive(row))
    }

    override suspend fun awaitManaged(
        principal: String,
        agentId: AgentId,
        epoch: RevertClock,
        turnClock: TurnClock,
        leaseId: String,
        promptSeq: Long,
        invocationId: String,
        attachmentGeneration: Long,
        rawEventIds: List<String>,
        timeoutDuration: Duration,
        authorizer: DynamicEventAuthorizer,
        attachHandle: String,
    ): RegisterAcpWaitResult = database.suspendTransactionRetryingDrift {
        if (!timeoutDuration.isFinite() || !timeoutDuration.isPositive()) {
            throw DynamicEventException(DynamicEventErrorCode.InvalidEventId, "ACP waits require a positive timeout.")
        }
        require(leaseId.isNotBlank() && promptSeq > 0 && turnClock.value > 0)
        val root = database.agentLocks.lookupRootAgentId(this, agentId) ?: throw DynamicEventException(DynamicEventErrorCode.NotFound, "Missing agent $agentId")
        val (events, registrations) = validateAndLockDynamicEventTargetsInTx(
            database.agentLocks, rawEventIds, authorizer, mapOf(root to TreeLockMode.Shared), mapOf(agentId to RowLockMode.NoKeyUpdate),
        )
        val ready = registrations.firstReadyOrNull()
        database.agentLocks.requireHostTurn(this, agentId, epoch, turnClock)
        val row = insertAttached(EventWaitMode.Acp, principal, attachHandle, rawEventIds, events.keys, timeoutDuration,
            ready, agentId, epoch, encodeAcpHostBindingJson(AcpHostBinding(invocationId, attachmentGeneration)),
            turn = turnClock, lease = leaseId, prompt = promptSeq)
        RegisterAcpWaitResult.Attached(row, row.ticket(), remainingActive(row), ready)
    }

    public suspend fun createAskUserWithCreatorWait(
        storage: AskAttachmentWriter,
        questions: RequestUserInputArgs,
        principal: String,
        creatorInvocationId: String,
        attachHandle: String,
        expectedRevertClock: RevertClock? = null,
    ): CreatedAskWithCreatorWait = storage.createAskWithAttachment(database, questions, expectedRevertClock) { entry, epoch, eventId ->
        val row = insertAttached(EventWaitMode.AskCreator, principal, attachHandle, listOf(eventId), setOf(eventId),
            agent = storage.agentId, epoch = epoch, ask = entry.askId,
            binding = encodeAskCreatorHostBindingJson(AskCreatorHostBinding(creatorInvocationId)))
        CreatedAskWithCreatorWait(entry, epoch, row, row.ticket(), remainingActive(row))
    }

    public suspend fun registerAskObserverWait(
        principal: String,
        agentId: AgentId,
        askId: AskId,
        expectedEpoch: RevertClock,
        authorizer: DynamicEventAuthorizer,
        attachHandle: String,
    ): RegisterExternalWaitResult = awaitExternal(
        principal, listOf(DynamicEventId.Resolved(agentId, expectedEpoch, askId).encode()), null, authorizer, attachHandle,
    )

    private fun expired(id: AwaitId): Nothing = throw DynamicEventException(
        DynamicEventErrorCode.CursorExpired, "Wait $id is no longer resumable.",
    )

    override suspend fun resumeOrClaimWait(
        awaitId: AwaitId,
        cursorAttachVersion: Long,
        principal: String,
        newAttachHandle: String,
        verifyAcpHost: ((EventAwaitRecord, AcpHostBinding) -> Boolean)?,
    ): ResumeEventAwaitResult {
        require(newAttachHandle.isNotBlank())
        return database.suspendTransaction {
            val row = lockEventAwaitsAscending(listOf(awaitId))[awaitId] ?: expired(awaitId)
            if (row.principal != principal) throw DynamicEventException(DynamicEventErrorCode.Forbidden, "Wrong wait principal.")
            if (row.consumedAt != null || cursorAttachVersion != row.attachVersion) expired(awaitId)
            if (row.mode == EventWaitMode.Acp) {
                val binding = decodeAcpHostBindingOrNull(row.hostBindingJson) ?: expired(awaitId)
                if (verifyAcpHost?.invoke(row, binding) != true) expired(awaitId)
            }
            val now = pgClockTimestamp()
            if (row.mode.isExternalFamily && row.resultJson != null) {
                if (now >= (row.retainUntil ?: expired(awaitId))) expired(awaitId)
                return@suspendTransaction ResumeEventAwaitResult.ReadOnlyResolved(checkNotNull(row.decodedOutcomeOrNull()))
            }
            if (now >= (row.attachedUntil ?: expired(awaitId))) expired(awaitId)
            if (row.attachHandle != null && checkNotNull(row.activeUntil) > now) {
                return@suspendTransaction ResumeEventAwaitResult.ActiveConflict
            }
            val active = now + policy.heartbeatLease
            val claimed = waitConnection.prepareStatement(
                """UPDATE event_awaits SET attach_seq = attach_seq + 1, attach_claimed = TRUE, attach_handle = ?,
                   active_until = ?, attached_until = ? WHERE await_id = ? RETURNING $WaitColumns""",
            ).use {
                it.setString(1, newAttachHandle)
                it.setObject(2, active.utc())
                it.setObject(3, (active + policy.reconnectGrace).utc())
                it.setLong(4, awaitId.value)
                it.executeQuery().use { rs -> check(rs.next()); rs.readEventAwaitRecord() }
            }
            ResumeEventAwaitResult.Claimed(claimed, claimed.ticket(), remainingActive(claimed))
        }
    }

    private fun EventAwaitRecord.sameOwner(other: EventAwaitRecord): Boolean =
        mode == other.mode && principal == other.principal && hostBindingJson == other.hostBindingJson &&
            agentId == other.agentId && epoch == other.epoch && askId == other.askId && leaseId == other.leaseId &&
            turnClock == other.turnClock && promptSeq == other.promptSeq

    private fun JdbcTransaction.updateTicket(
        id: AwaitId, ticket: AcpWaitTicket, fields: String, active: Instant?, attached: Instant,
    ): Boolean = waitConnection.prepareStatement(
        """UPDATE event_awaits SET $fields active_until = ?, attached_until = ?
           WHERE await_id = ? AND attach_version = ? AND attach_seq = ? AND attach_handle = ? AND consumed_at IS NULL""",
    ).use {
        it.setObject(1, active?.utc())
        it.setObject(2, attached.utc())
        it.setLong(3, id.value)
        it.setLong(4, ticket.attachVersion)
        it.setLong(5, ticket.attachSeq)
        it.setString(6, ticket.attachHandle)
        it.executeUpdate() == 1
    }

    override suspend fun heartbeatWait(awaitId: AwaitId, ticket: AcpWaitTicket): WaitHeartbeatResult = database.suspendTransaction {
        val row = lockEventAwaitsAscending(listOf(awaitId))[awaitId] ?: return@suspendTransaction WaitHeartbeatResult(false)
        if (!row.matchesTicket(ticket)) return@suspendTransaction WaitHeartbeatResult(false)
        if (row.mode.isExternalFamily && row.resultJson != null) {
            return@suspendTransaction WaitHeartbeatResult(false, resolvedOutcome = row.decodedOutcomeOrNull())
        }
        val now = pgClockTimestamp()
        if (row.activeUntil?.let { it > now } != true) return@suspendTransaction WaitHeartbeatResult(false)
        val active = now + policy.heartbeatLease
        if (!updateTicket(awaitId, ticket, "", active, active + policy.reconnectGrace)) return@suspendTransaction WaitHeartbeatResult(false)
        WaitHeartbeatResult(true, (active - pgClockTimestamp()).inWholeMilliseconds.coerceAtLeast(0))
    }

    override suspend fun cancelAwait(awaitId: AwaitId, ticket: AcpWaitTicket): Boolean = database.suspendTransaction {
        val row = lockEventAwaitsAscending(listOf(awaitId))[awaitId] ?: return@suspendTransaction false
        val now = pgClockTimestamp()
        val until = row.attachedUntil ?: return@suspendTransaction false
        if (row.mode.isExternalFamily && row.resultJson != null || until <= now) {
            return@suspendTransaction false
        }
        updateTicket(awaitId, ticket, "attach_handle = NULL,", null, minOf(until, now + policy.reconnectGrace))
    }

    // Resolution clears the handle but keeps the sequence of the last attachment.
    private fun EventAwaitRecord.matchesTicket(ticket: AcpWaitTicket): Boolean =
        attachVersion == ticket.attachVersion && attachSeq == ticket.attachSeq &&
            (attachHandle == ticket.attachHandle || (mode.isExternalFamily && resultJson != null))

    override suspend fun inspectAndResolveExternalOrAskWait(awaitId: AwaitId, ticket: AcpWaitTicket): EventOutcome? = database.suspendTransaction {
        val row = lockEventAwaitsAscending(listOf(awaitId))[awaitId] ?: expired(awaitId)
        if (!row.mode.isExternalFamily || !row.matchesTicket(ticket)) expired(awaitId)
        if (row.resultJson != null) return@suspendTransaction row.decodedOutcomeOrNull()
        resolveExternal(row)
    }

    private fun JdbcTransaction.resolveExternal(row: EventAwaitRecord, failure: String? = null): EventOutcome? {
        val events = lockDynamicEventsAscending(findEventsByWaitsUnlocked(waitConnection, listOf(row.awaitId)))
        return when (val result = resolveWaitInTx(database.agentLocks, schema, row, events, pgClockTimestamp(), deliveryFailedReason = failure,
            eventRetention = policy.eventRetention, awaitRetention = policy.awaitRetention)) {
            is WaitResolutionResult.Resolved -> result.outcome
            is WaitResolutionResult.AlreadyResolved -> result.outcome
            WaitResolutionResult.StillPending -> null
        }
    }

    override suspend fun readWaitRecord(awaitId: AwaitId): EventAwaitRecord? = database.suspendTransaction { readWaitRow(awaitId) }

    public suspend fun sweepAttachmentsAndRetention(
        turnStore: TurnStore?,
        onAskCancelled: (suspend (AgentId, TimelineHead) -> Unit)? = null,
        batchLimit: Int = 64,
    ): Int {
        require(batchLimit > 0)
        var count = 0
        do {
            val deleted = database.suspendTransaction {
                waitConnection.prepareStatement(
                    """DELETE FROM event_awaits WHERE await_id IN (SELECT await_id FROM event_awaits
                       WHERE retain_until <= statement_timestamp() ORDER BY retain_until, await_id LIMIT ? FOR UPDATE SKIP LOCKED)""",
                ).use { it.setInt(1, batchLimit); it.executeUpdate() }
            }
            count += deleted
        } while (deleted == batchLimit)

        var after: EventAwaitRecord? = null
        do {
            val cursor = after
            val (page, now) = database.suspendTransaction {
                waitConnection.prepareStatement(
                    """SELECT $WaitColumns FROM event_awaits
                       WHERE attached_until IS NOT NULL AND retain_until IS NULL AND consumed_at IS NULL
                         AND (attached_until <= statement_timestamp() OR (mode = 'acp' AND active_until <= statement_timestamp()))
                         AND (attached_until, await_id) > (COALESCE(?::timestamptz, '-infinity'), ?)
                       ORDER BY attached_until, await_id LIMIT ?""",
                ).use {
                    it.setObject(1, cursor?.attachedUntil?.utc())
                    it.setLong(2, cursor?.awaitId?.value ?: 0L)
                    it.setInt(3, batchLimit)
                    it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.readEventAwaitRecord()) } }
                } to pgClockTimestamp()
            }
            for (row in page) {
                if (row.mode == EventWaitMode.Acp) {
                    if (turnStore != null && recoverSafely(row) { recoverAcp(row, now, turnStore) }) count++
                } else if (expireExternal(row, onAskCancelled)) count++
            }
            after = page.lastOrNull()
        } while (page.size == batchLimit)

        if (turnStore == null) return count
        var afterId = 0L
        do {
            val (page, now) = database.suspendTransaction {
                waitConnection.prepareStatement(
                    """SELECT $WaitColumns FROM event_awaits
                       WHERE mode = 'acp' AND consumed_at IS NULL AND attach_handle IS NOT NULL
                         AND active_until > statement_timestamp() AND await_id > ?
                       ORDER BY await_id LIMIT ?""",
                ).use {
                    it.setLong(1, afterId)
                    it.setInt(2, batchLimit)
                    it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.readEventAwaitRecord()) } }
                } to pgClockTimestamp()
            }
            val started = TimeSource.Monotonic.markNow()
            for (row in page) {
                afterId = row.awaitId.value
                val remaining = (checkNotNull(row.activeUntil) - now - started.elapsedNow()).inWholeMilliseconds
                if (remaining <= 0L) continue
                if (recoverSafely(row) {
                    val agent = checkNotNull(row.agentId)
                    val scope = row.promptScope()
                    when (turnStore.armOrResumeAcpWait(agent, scope, row.awaitId, row.ticket(), remaining)) {
                        AcpWaitArmResult.Armed -> true
                        AcpWaitArmResult.RejectedRevoked, AcpWaitArmResult.RejectedScopeInactive -> {
                            val decision = turnStore.arbitrateAcpPromptScope(
                                agent, AcpScopeArbitrationMode.RecoverStaleScope(scope, setOf(row.awaitId)),
                            )
                            AcpClosableWait(scope, row.awaitId) in decision.closableLosers &&
                                closeRecoveredAcp(row, turnStore, requireExpired = false)
                        }
                        AcpWaitArmResult.AlreadyLiveSameTicket, AcpWaitArmResult.RejectedWinner,
                        AcpWaitArmResult.RejectedStaleTicket -> false
                    }
                }) count++
            }
        } while (page.size == batchLimit)
        return count
    }

    private suspend fun recoverSafely(row: EventAwaitRecord, recover: suspend () -> Boolean): Boolean =
        try {
            recover()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            attachmentLogger.warn(error) { "Cannot recover ACP wait ${row.awaitId}; retrying on next sweep." }
            false
        }

    private suspend fun expireExternal(
        row: EventAwaitRecord, onAskCancelled: (suspend (AgentId, TimelineHead) -> Unit)?,
    ): Boolean {
        var changed: TimelineHead? = null
        val resolved = database.suspendTransactionRetryingDrift {
            val agent = row.agentId?.let { database.agentLocks.lockSingleAgentInTree(this, it) }
            val current = expiredRow(row) ?: return@suspendTransactionRetryingDrift false
            if (current.mode == EventWaitMode.AskCreator && agent?.revertClock == current.epoch && agent != null &&
                decodeAskCreatorHostBindingOrNull(current.hostBindingJson) != null) {
                val ask = checkNotNull(current.askId)
                val target = DynamicEventId.Resolved(agent.agentId, agent.revertClock, ask).encode()
                if (findOrderedWaitTargets(waitConnection, row.awaitId) != listOf(1 to target)) return@suspendTransactionRetryingDrift false
                changed = database.agentLocks.cancelDisconnectedAsk(this, schema, agent, ask)
            }
            resolveExternal(current, "WAITER_DISCONNECTED") != null
        }
        changed?.let { onAskCancelled?.invoke(checkNotNull(row.agentId), it) }
        return resolved
    }

    private fun JdbcTransaction.lockMatchingRow(old: EventAwaitRecord): EventAwaitRecord? =
        lockEventAwaitsAscending(listOf(old.awaitId))[old.awaitId]?.takeIf {
            it.sameOwner(old) && it.attachVersion == old.attachVersion && it.attachSeq == old.attachSeq &&
                it.attachHandle == old.attachHandle && it.consumedAt == null && it.retainUntil == null
        }

    private fun JdbcTransaction.expiredRow(old: EventAwaitRecord): EventAwaitRecord? =
        lockMatchingRow(old)?.takeIf {
            it.attachedUntil?.let { until -> until <= pgClockTimestamp() } == true
        }

    private suspend fun recoverAcp(row: EventAwaitRecord, now: Instant, turns: TurnStore): Boolean {
        val agent = checkNotNull(row.agentId)
        val scope = row.promptScope()
        val id = row.awaitId
        if (checkNotNull(row.attachedUntil) > now) {
            val ticket = row.ticket()
            val pause = turns.pauseAcpWait(agent, scope, id, ticket)
            if (pause != AcpWaitPauseResult.Paused && pause != AcpWaitPauseResult.AlreadySealedOrRevoked) {
                return false
            }
            val repaired = database.suspendTransaction {
                val current = lockMatchingRow(row) ?: return@suspendTransaction false
                val pgNow = pgClockTimestamp()
                val active = current.activeUntil ?: return@suspendTransaction false
                val attached = current.attachedUntil ?: return@suspendTransaction false
                if (active > pgNow || attached <= pgNow) return@suspendTransaction false
                updateTicket(id, ticket, "attach_seq = attach_seq + 1, attach_handle = NULL,", null, attached)
            }
            if (!repaired) {
                val (current, remaining) = database.suspendTransaction {
                    val current = readWaitRow(id) ?: return@suspendTransaction null
                    current to (current.activeUntil?.let { remainingActive(current) } ?: 0L)
                } ?: return false
                if (current.sameOwner(row) && current.consumedAt == null &&
                    current.attachVersion == row.attachVersion && current.attachSeq > row.attachSeq) {
                    if (current.attachHandle != null && remaining > 0) {
                        turns.armOrResumeAcpWait(agent, scope, id, current.ticket(), remaining)
                    } else if (current.attachHandle == null) {
                        turns.pauseAcpWait(agent, scope, id, AcpWaitTicket(current.attachVersion, current.attachSeq, ticket.attachHandle))
                    }
                }
            }
            return repaired
        }
        val key = AcpClosableWait(scope, id)
        val revoked = turns.revokeAcpWait(
            agent, scope, id,
            expectedAttachVersion = row.attachVersion,
            expectedAttachSeq = row.attachSeq,
        )
        when (revoked) {
            AcpWaitRevokeResult.ProtectedWinner -> return false
            AcpWaitRevokeResult.NotMatched -> {
                val result = turns.arbitrateAcpPromptScope(agent, AcpScopeArbitrationMode.RecoverStaleScope(scope, setOf(id)))
                if (result is AcpScopeArbitrationResult.StillActive || key !in result.closableLosers) return false
            }
            AcpWaitRevokeResult.Revoked -> Unit
        }
        return closeRecoveredAcp(row, turns, requireExpired = true)
    }

    private suspend fun closeRecoveredAcp(row: EventAwaitRecord, turns: TurnStore, requireExpired: Boolean): Boolean {
        val agent = checkNotNull(row.agentId)
        val key = AcpClosableWait(row.promptScope(), row.awaitId)
        val closed = database.suspendTransactionRetryingDrift {
            database.agentLocks.lockSingleAgentInTree(this, agent) ?: return@suspendTransactionRetryingDrift false
            val current = (if (requireExpired) expiredRow(row) else lockMatchingRow(row))
                ?: return@suspendTransactionRetryingDrift false
            finishAcpWaits(listOf(current), "WAITER_DISCONNECTED", policy.awaitRetention)
            true
        }
        if (closed) turns.pruneClosedAcpWaits(agent, listOf(key))
        return closed
    }
}

public fun JdbcTransaction.finishAcpWaits(
    rows: Collection<EventAwaitRecord>, reason: String, retention: Duration = DefaultAwaitResultRetention,
) {
    if (rows.isEmpty()) return
    val ids = rows.map { it.awaitId }
    lockDynamicEventsAscending(findEventsByWaitsUnlocked(waitConnection, ids) + ids.map { DynamicEventId.Timeout(it).encode() })
    val now = pgClockTimestamp()
    val failure = DynamicEventJson.encodeToString(EventOutcome.serializer(), EventOutcome.DeliveryFailed(reason))
    waitConnection.prepareStatement(
        """UPDATE event_awaits SET result_json = COALESCE(result_json, ?), consumed_at = ?, retain_until = ?,
           attach_handle = NULL, active_until = NULL, attached_until = NULL
           WHERE await_id = ? AND mode = 'acp' AND consumed_at IS NULL""",
    ).use { stmt ->
        for (id in ids) {
            stmt.setString(1, failure)
            stmt.setObject(2, now.utc())
            stmt.setObject(3, (now + retention).utc())
            stmt.setLong(4, id.value)
            check(stmt.executeUpdate() == 1)
        }
    }
    closeWaitsBatchInTx(ids, cancelExpiryJob = false)
    for (row in rows) cleanupWaitOutboxObligationsInTx(checkNotNull(row.agentId), row.awaitId)
    cancelWaitExpiryJobs(ids)
}
