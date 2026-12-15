package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.postgres.*
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.time.toJavaInstant

private val attachmentLogger = KotlinLogging.logger {}

public fun defaultAcpControlEncoder(wait: EventAwaitRecord, outcome: EventOutcome): TurnControl.AcpAwaitEvent =
    TurnControl.AcpAwaitEvent(
        commandId = waitDeliveryCommandId(wait.awaitId), targetEpoch = checkNotNull(wait.epoch), awaitId = wait.awaitId,
        leaseId = TurnLeaseId(checkNotNull(wait.leaseId)), turnClock = checkNotNull(wait.turnClock),
        promptSeq = checkNotNull(wait.promptSeq), outcome = outcome,
    )

@Serializable
public data class AcpHostBinding(
    @SerialName("invocationId") public val invocationId: String,
    @SerialName("attachmentGeneration") public val attachmentGeneration: Long,
)

@Serializable
public data class AskCreatorHostBinding(
    @SerialName("invocationId") public val invocationId: String,
)

public fun encodeAcpHostBindingJson(binding: AcpHostBinding): String =
    Json.encodeToString(AcpHostBinding.serializer(), binding.also { require(it.invocationId.isNotBlank() && it.attachmentGeneration > 0) })
public fun decodeAcpHostBindingOrNull(json: String?): AcpHostBinding? =
    json?.let { raw ->
        try {
            Json.decodeFromString(AcpHostBinding.serializer(), raw).takeIf { it.invocationId.isNotBlank() && it.attachmentGeneration > 0 }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
public fun encodeAskCreatorHostBindingJson(binding: AskCreatorHostBinding): String =
    Json.encodeToString(AskCreatorHostBinding.serializer(), binding.also { require(it.invocationId.isNotBlank()) })
public fun decodeAskCreatorHostBindingOrNull(json: String?): AskCreatorHostBinding? =
    json?.let { raw ->
        try {
            Json.decodeFromString(AskCreatorHostBinding.serializer(), raw).takeIf { it.invocationId.isNotBlank() }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

public data class WaitAttachmentPolicy(
    public val heartbeatLease: Duration = 30.seconds,
    public val reconnectGrace: Duration = 15.seconds,
    public val awaitRetention: Duration = DefaultAwaitResultRetention,
    public val eventRetention: Duration = DefaultOccurredEventRetention,
)

public sealed interface RegisterExternalWaitResult {
    public data class ImmediateResult(public val awaitId: AwaitId, public val outcome: EventOutcome) : RegisterExternalWaitResult
    public data class Attached(
        public val record: EventAwaitRecord,
        public val ticket: AcpWaitTicket,
        public val remainingActiveMs: Long,
    ) : RegisterExternalWaitResult
}

public sealed interface RegisterAcpWaitResult {
    public data class Attached(
        public val record: EventAwaitRecord,
        public val ticket: AcpWaitTicket,
        public val remainingActiveMs: Long,
        public val immediateOutcome: EventOutcome?,
    ) : RegisterAcpWaitResult
}

public data class CreatedAskWithCreatorWait(
    public val entry: AskUserEntry,
    public val revertClock: RevertClock,
    public val awaitRecord: EventAwaitRecord,
    public val ticket: AcpWaitTicket,
    public val remainingActiveMs: Long,
)

public sealed interface ResumeEventAwaitResult {
    public data class ReadOnlyResolved(
        public val awaitId: AwaitId,
        public val mode: EventWaitMode,
        public val outcome: EventOutcome,
    ) : ResumeEventAwaitResult

    /** 仅当前版尚未认领、空 handle 且宽限内，前一版 cursor 纯取回，不写不续期。 */
    public data class PureReconnect(
        public val awaitId: AwaitId,
        public val nextAttachVersion: Long,
        public val remainingMs: Long?,
    ) : ResumeEventAwaitResult

    public data class Claimed(
        public val record: EventAwaitRecord,
        public val ticket: AcpWaitTicket,
        public val remainingActiveMs: Long,
        public val previousVersion: Long,
        public val previousSeq: Long,
    ) : ResumeEventAwaitResult

    public data object ActiveConflict : ResumeEventAwaitResult
}

public sealed interface SegmentHandoffResult {
    public data class HandedOff(
        public val awaitId: AwaitId,
        public val nextAttachVersion: Long,
        public val remainingMs: Long?,
    ) : SegmentHandoffResult

    public data class AlreadyResolved(
        public val awaitId: AwaitId,
        public val outcome: EventOutcome,
    ) : SegmentHandoffResult

    public data object TicketMismatch : SegmentHandoffResult
}

public data class WaitHeartbeatPgResult(
    public val renewed: Boolean,
    public val remainingActiveMs: Long = 0L,
    public val resolvedOutcome: EventOutcome? = null,
)

internal fun EventAwaitRecord.scopeKey(): AcpWaitScopeKey {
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
internal val JdbcTransaction.waitConnection: Connection get() = connection.connection as Connection
internal fun JdbcTransaction.readWaitRow(id: AwaitId): EventAwaitRecord? =
    waitConnection.prepareStatement("SELECT $WaitColumns FROM event_awaits WHERE await_id = ?").use { stmt ->
        stmt.setLong(1, id.value)
        stmt.executeQuery().use { if (it.next()) it.readEventAwaitRecord() else null }
    }

public class EventAwaitAttachmentStore(
    private val database: PostgresDatabase,
    private val policy: WaitAttachmentPolicy = WaitAttachmentPolicy(),
) {
    private val schema = database.config.schema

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
            stmt.setString(12, handle)
            stmt.setObject(13, active.utc())
            stmt.setObject(14, (active + policy.reconnectGrace).utc())
            stmt.setString(15, ready?.let { DynamicEventJson.encodeToString(EventOutcome.serializer(), it) })
            stmt.setObject(16, if (ready != null && mode.isExternalFamily) (now + policy.awaitRetention).utc() else null)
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

    public suspend fun registerExternalWait(
        principal: String,
        rawEventIds: List<String>,
        timeoutDuration: Duration?,
        authorizer: DynamicEventAuthorizer,
        attachHandle: String,
    ): RegisterExternalWaitResult = database.suspendTransactionRetryingDrift {
        if (rawEventIds.isEmpty() || timeoutDuration != null && (!timeoutDuration.isFinite() || !timeoutDuration.isPositive())) {
            throw DynamicEventException(DynamicEventErrorCode.InvalidEventId, "Expected targets and an optional positive timeout.")
        }
        val (events, registrations) = validateAndLockDynamicEventTargetsInTx(rawEventIds, authorizer)
        val ready = registrations.firstReadyOrThrow()
        val row = insertAttached(EventWaitMode.External, principal, attachHandle, rawEventIds, events.keys, timeoutDuration, ready)
        if (ready != null) RegisterExternalWaitResult.ImmediateResult(row.awaitId, ready)
        else RegisterExternalWaitResult.Attached(row, row.ticket(), remainingActive(row))
    }

    public suspend fun registerAcpWait(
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
        val root = lookupRootAgentId(agentId) ?: throw DynamicEventException(DynamicEventErrorCode.NotFound, "Missing agent $agentId")
        val (events, registrations) = validateAndLockDynamicEventTargetsInTx(
            rawEventIds, authorizer, mapOf(root to TreeLockMode.Shared), mapOf(agentId to RowLockMode.NoKeyUpdate),
        )
        val ready = registrations.firstReadyOrThrow()
        waitConnection.prepareStatement(
            "SELECT 1 FROM agents WHERE agent_id = ? AND cache_nonce = ? AND turn_clock = ? AND active_lease_id = ?",
        ).use {
            it.setInt(1, agentId.value)
            it.setLong(2, epoch.value)
            it.setLong(3, turnClock.value)
            it.setString(4, leaseId)
            if (!it.executeQuery().use { rs -> rs.next() }) {
                throw DynamicEventException(DynamicEventErrorCode.StaleGeneration, "ACP host no longer owns this turn.")
            }
        }
        val row = insertAttached(EventWaitMode.Acp, principal, attachHandle, rawEventIds, events.keys, timeoutDuration,
            ready, agentId, epoch, encodeAcpHostBindingJson(AcpHostBinding(invocationId, attachmentGeneration)),
            turn = turnClock, lease = leaseId, prompt = promptSeq)
        RegisterAcpWaitResult.Attached(row, row.ticket(), remainingActive(row), ready)
    }

    public suspend fun createAskUserWithCreatorWait(
        storage: PostgresAgentStorage,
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
    ): RegisterExternalWaitResult = registerExternalWait(
        principal, listOf(DynamicEventId.Resolved(agentId, expectedEpoch, askId).encode()), null, authorizer, attachHandle,
    )

    private fun expired(id: AwaitId): Nothing = throw DynamicEventException(
        DynamicEventErrorCode.CursorExpired, "Wait $id is no longer resumable.",
    )

    public suspend fun resumeOrClaimWait(
        awaitId: AwaitId,
        cursorAttachVersion: Long,
        principal: String,
        newAttachHandle: String,
        verifyAcpHost: (suspend (EventAwaitRecord, AcpHostBinding) -> Boolean)? = null,
    ): ResumeEventAwaitResult {
        require(newAttachHandle.isNotBlank())
        val before = readWaitRecord(awaitId) ?: expired(awaitId)
        if (before.principal != principal) throw DynamicEventException(DynamicEventErrorCode.Forbidden, "Wrong wait principal.")
        if (before.consumedAt != null) expired(awaitId)
        if (before.mode == EventWaitMode.Acp) {
            val binding = decodeAcpHostBindingOrNull(before.hostBindingJson) ?: expired(awaitId)
            if (verifyAcpHost?.invoke(before, binding) != true) expired(awaitId)
        }
        return database.suspendTransaction {
            val row = lockEventAwaitsAscending(listOf(awaitId))[awaitId] ?: expired(awaitId)
            val now = pgClockTimestamp()
            if (!row.sameOwner(before) || row.consumedAt != null || cursorAttachVersion !in 0L..row.attachVersion) expired(awaitId)
            if (row.mode.isExternalFamily && row.resultJson != null) {
                if (row.retainUntil == null || now >= row.retainUntil) expired(awaitId)
                return@suspendTransaction ResumeEventAwaitResult.ReadOnlyResolved(
                    awaitId, row.mode, checkNotNull(row.decodedOutcomeOrNull()),
                )
            }
            if (row.attachedUntil == null || now >= row.attachedUntil) expired(awaitId)
            if (!row.attachClaimed && row.attachHandle == null && cursorAttachVersion == row.attachVersion - 1) {
                return@suspendTransaction ResumeEventAwaitResult.PureReconnect(awaitId, row.attachVersion, row.remaining(now))
            }
            if (cursorAttachVersion != row.attachVersion) expired(awaitId)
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
            ResumeEventAwaitResult.Claimed(claimed, claimed.ticket(), remainingActive(claimed), row.attachVersion, row.attachSeq)
        }
    }

    private fun EventAwaitRecord.sameOwner(other: EventAwaitRecord): Boolean =
        mode == other.mode && principal == other.principal && hostBindingJson == other.hostBindingJson &&
            agentId == other.agentId && epoch == other.epoch && askId == other.askId && leaseId == other.leaseId &&
            turnClock == other.turnClock && promptSeq == other.promptSeq

    private fun EventAwaitRecord.remaining(now: Instant): Long? = expiresAt?.let { (it - now).inWholeMilliseconds.coerceAtLeast(0) }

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

    public suspend fun heartbeatWait(awaitId: AwaitId, ticket: AcpWaitTicket): WaitHeartbeatPgResult = database.suspendTransaction {
        val row = lockEventAwaitsAscending(listOf(awaitId))[awaitId] ?: return@suspendTransaction WaitHeartbeatPgResult(false)
        if (row.mode.isExternalFamily && row.resultJson != null) {
            return@suspendTransaction WaitHeartbeatPgResult(false, resolvedOutcome = row.decodedOutcomeOrNull())
        }
        val now = pgClockTimestamp()
        if (row.activeUntil == null || row.activeUntil <= now) return@suspendTransaction WaitHeartbeatPgResult(false)
        val active = now + policy.heartbeatLease
        if (!updateTicket(awaitId, ticket, "", active, active + policy.reconnectGrace)) return@suspendTransaction WaitHeartbeatPgResult(false)
        WaitHeartbeatPgResult(true, (active - pgClockTimestamp()).inWholeMilliseconds.coerceAtLeast(0))
    }

    public suspend fun handoffSegment(awaitId: AwaitId, ticket: AcpWaitTicket): SegmentHandoffResult = database.suspendTransaction {
        val row = lockEventAwaitsAscending(listOf(awaitId))[awaitId] ?: return@suspendTransaction SegmentHandoffResult.TicketMismatch
        if (row.mode.isExternalFamily && row.resultJson != null) {
            return@suspendTransaction SegmentHandoffResult.AlreadyResolved(awaitId, checkNotNull(row.decodedOutcomeOrNull()))
        }
        val now = pgClockTimestamp()
        if (row.attachedUntil == null || row.attachedUntil <= now || !updateTicket(
                awaitId, ticket, "attach_version = attach_version + 1, attach_claimed = FALSE, attach_handle = NULL,",
                null, now + policy.reconnectGrace,
            )) return@suspendTransaction SegmentHandoffResult.TicketMismatch
        SegmentHandoffResult.HandedOff(awaitId, row.attachVersion + 1, row.remaining(now))
    }

    public suspend fun disconnectAttachment(awaitId: AwaitId, ticket: AcpWaitTicket): Boolean = database.suspendTransaction {
        val row = lockEventAwaitsAscending(listOf(awaitId))[awaitId] ?: return@suspendTransaction false
        val now = pgClockTimestamp()
        if (row.mode.isExternalFamily && row.resultJson != null || row.attachedUntil == null || row.attachedUntil <= now) {
            return@suspendTransaction false
        }
        updateTicket(awaitId, ticket, "attach_handle = NULL,", null, now + policy.reconnectGrace)
    }

    public suspend fun inspectAndResolveExternalOrAskWait(awaitId: AwaitId): EventOutcome? = database.suspendTransaction {
        val row = lockEventAwaitsAscending(listOf(awaitId))[awaitId] ?: return@suspendTransaction null
        if (!row.mode.isExternalFamily) return@suspendTransaction null
        if (row.resultJson != null) return@suspendTransaction row.decodedOutcomeOrNull()
        resolveExternal(row)
    }

    private fun JdbcTransaction.resolveExternal(row: EventAwaitRecord, failure: String? = null): EventOutcome? {
        val events = lockDynamicEventsAscending(findEventsByWaitsUnlocked(waitConnection, listOf(row.awaitId)))
        return when (val result = resolveWaitInTx(schema, row, events, pgClockTimestamp(), deliveryFailedReason = failure,
            eventRetention = policy.eventRetention, awaitRetention = policy.awaitRetention)) {
            is WaitResolutionResult.Resolved -> result.outcome
            is WaitResolutionResult.AlreadyResolved -> result.outcome
            WaitResolutionResult.StillPending -> null
        }
    }

    public suspend fun readWaitRecord(awaitId: AwaitId): EventAwaitRecord? = database.suspendTransaction { readWaitRow(awaitId) }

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
            val agent = row.agentId?.let { lockSingleAgentInTree(it) }
            val current = expiredRow(row) ?: return@suspendTransactionRetryingDrift false
            if (current.mode == EventWaitMode.AskCreator && agent?.revertClock == current.epoch && agent != null &&
                decodeAskCreatorHostBindingOrNull(current.hostBindingJson) != null) {
                val ask = checkNotNull(current.askId)
                val target = DynamicEventId.Resolved(agent.agentId, agent.revertClock, ask).encode()
                if (findOrderedWaitTargets(waitConnection, row.awaitId) != listOf(1 to target)) return@suspendTransactionRetryingDrift false
                changed = cancelDisconnectedAsk(schema, agent, ask)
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
            it.attachedUntil != null && it.attachedUntil <= pgClockTimestamp()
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
                if (current.activeUntil == null || current.activeUntil > pgNow ||
                    current.attachedUntil == null || current.attachedUntil <= pgNow) return@suspendTransaction false
                updateTicket(id, ticket, "attach_seq = attach_seq + 1, attach_handle = NULL,", null, current.attachedUntil)
            }
            if (!repaired) {
                val (current, remaining) = database.suspendTransaction {
                    val current = readWaitRow(id) ?: return@suspendTransaction null
                    current to (current.activeUntil?.let { remainingActive(current) } ?: 0L)
                } ?: return false
                if (current.sameOwner(row) && current.consumedAt == null && (current.attachSeq > row.attachSeq || current.attachVersion > row.attachVersion)) {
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
            lockSingleAgentInTree(agent) ?: return@suspendTransactionRetryingDrift false
            val current = (if (requireExpired) expiredRow(row) else lockMatchingRow(row))
                ?: return@suspendTransactionRetryingDrift false
            finishAcpWaits(listOf(current), "WAITER_DISCONNECTED", policy.awaitRetention)
            true
        }
        if (closed) turns.pruneClosedAcpWaits(agent, listOf(key))
        return closed
    }
}

internal fun JdbcTransaction.finishAcpWaits(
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
