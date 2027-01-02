package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresTransactionIsolation
import io.github.stream29.kodex.agentstorage.postgres.PostgresRunnerKind
import io.github.stream29.kodex.agentstorage.postgres.parsePostgresTurnStatus
import io.github.stream29.kodex.agentturn.contract.CommittedPgTurn
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjectionLane
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkRange
import io.github.stream29.kodex.app.sessioncatalog.contract.CommittedPersonalChangeEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedAgentChange
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedPersonalChangeBatch
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionJournalLimits
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.RunnerRef
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import kotlin.time.Instant

/** Maximum bounded batch size per SQL query when reading aligned owner-scoped Agent snapshots (§3.3). */
public const val PersonalAlignedAgentReadBatchSize: Int = 128

/**
 * One owner-scoped PostgreSQL candidate with `turn_status <> 'parked'` or `cancelling_handoff_pending = true`
 * captured inside the exact same primary `REPEATABLE READ READ ONLY` snapshot as `H_0` (§3.3 step 2).
 *
 * Carries immutable [identity] and independent PG turn/handoff proof ([committedTurn], [revertClock])
 * without fabricating live `Active`/`Idle` facts or exposing cross-owner rows.
 */
public data class PersonalActiveTurnCandidate(
    public val identity: AgentIdentity,
    public val revertClock: RevertClock,
    public val committedTurn: CommittedPgTurn,
) {
    init {
        require(committedTurn.turnOpen || committedTurn.cancellingHandoffPending) {
            "PersonalActiveTurnCandidate requires turnOpen or cancellingHandoffPending for ${identity.agentId}."
        }
    }

    public val agentId: AgentId
        get() = identity.agentId

    public val committedTurnClock: TurnClock
        get() = committedTurn.turnClock

    public val turnOpen: Boolean
        get() = committedTurn.turnOpen

    public val cancellingHandoffPending: Boolean
        get() = committedTurn.cancellingHandoffPending
}

/**
 * Authoritative owner-scoped durable Agent snapshot (`D`), independent `committedTurnClock`, and
 * PG turn/handoff proof read inside the same primary `REPEATABLE READ READ ONLY` snapshot as `H`
 * for ActiveSet entry, termination exit, and pending-confirmation barriers (§2.6 step 5, §3.3).
 *
 * Keeps [committedTurn] (`turnOpen`, `cancellingHandoffPending`) strictly separate from [durable]
 * (plane `D`) so internal recovery flags never leak into public `D` (§1.3).
 */
public data class PersonalAlignedAgentSnapshot(
    public val read: AgentRead,
    public val committedTurn: CommittedPgTurn,
) {
    init {
        require(read.committedTurnClock == committedTurn.turnClock) {
            "PersonalAlignedAgentSnapshot turnClock mismatch: read=${read.committedTurnClock}, committedTurn=${committedTurn.turnClock}."
        }
    }

    public val identity: AgentIdentity
        get() = read.identity

    public val durable: DurableAgentState
        get() = read.durable

    public val committedTurnClock: TurnClock
        get() = read.committedTurnClock

    public val turnOpen: Boolean
        get() = committedTurn.turnOpen

    public val cancellingHandoffPending: Boolean
        get() = committedTurn.cancellingHandoffPending
}

/**
 * Result of capturing an owner's initial personal cut `H_0` and `WHERE turn_status <> 'parked' OR
 * cancelling_handoff_pending` candidates inside one primary `REPEATABLE READ READ ONLY` snapshot
 * (§3.3 step 2).
 */
public sealed interface PersonalInitialCutResult {
    public data class Captured(
        public val owner: ProjectionOwner,
        public val bounds: AgentWatermarkBounds,
        public val openOrHandoffCandidates: List<PersonalActiveTurnCandidate>,
    ) : PersonalInitialCutResult {
        public val watermark: AgentWatermark
            get() = bounds.tailWatermark

        public val candidateAgentIds: Set<AgentId>
            get() = openOrHandoffCandidates.mapTo(LinkedHashSet(openOrHandoffCandidates.size)) { it.agentId }
    }

    /** Owner or tenant is missing, deleting (`deleting_at IS NOT NULL`), or caller role drifted. */
    public data class PrincipalUnavailable(
        public val owner: ProjectionOwner,
    ) : PersonalInitialCutResult

    /** Active owner's lanes or open/handoff candidate rows failed structural/integrity validation. */
    public data class ResyncRequired(
        public val scope: ProjectionScope.Personal,
        public val reason: ProjectionResyncReason,
        public val currentBounds: AgentWatermarkBounds? = null,
    ) : PersonalInitialCutResult
}

/**
 * Outcome of U13 same-connection durable aggregate absolute replacement and group-header reads
 * inside the personal consumption `REPEATABLE READ READ ONLY` transaction (§2.6 step 5, §3.3, §5.2).
 */
public sealed interface PersonalDurableAggregateReadResult<out A> {
    /** Complete, H-aligned durable aggregate absolute replacements and necessary group headers. */
    public data class Ready<out A>(
        public val replacements: A,
    ) : PersonalDurableAggregateReadResult<A>

    /** Gap, corruption, or budget overflow without truncation: abort consumption and emit Resync. */
    public data class ResyncRequired(
        public val reason: ProjectionResyncReason,
    ) : PersonalDurableAggregateReadResult<Nothing>
}

/**
 * Mandatory non-null same-connection read port delegated to U13 for authoritative durable aggregate
 * absolute replacements and necessary group headers aligned to [range.newWatermark] (§2.6 step 5,
 * §3.3, §5.2).
 *
 * Implementations must execute strictly on the supplied primary `REPEATABLE READ READ ONLY`
 * [connection] without opening a new transaction, committing, rolling back, locking, or issuing
 * Redis I/O. Every pre-fold intermediate affected key in [folded.affectedScopes] (including
 * multi-hop transitions and hot-path exits) must be resolved authoritatively or fail closed with
 * [PersonalDurableAggregateReadResult.ResyncRequired].
 */
public fun interface PersonalDurableAggregateReader<out A> {
    public fun readAffectedAggregates(
        connection: Connection,
        owner: ProjectionOwner,
        range: AgentWatermarkRange,
        bounds: AgentWatermarkBounds,
        folded: FoldedPersonalChangeBatch,
    ): PersonalDurableAggregateReadResult<A>
}

/**
 * Result of consuming one owner's personal durable changes `(H_old, H_new]`, aligned ActiveSet
 * entry/exit `D + committedTurnClock` snapshots (even when `H_old == H_new`), and same-connection
 * U13 durable aggregate absolute replacements inside a single primary `REPEATABLE READ READ ONLY`
 * transaction (§2.6, §3.3, §4.2).
 *
 * Never advances any stored consumer cursor: callers must persist or advance their cursor to
 * [Consumed.newWatermark] only after atomic incorporation into canonical broadcast or completing an
 * explicit resync.
 */
public sealed interface PersonalProjectionConsumeResult<out A> {
    public data class Consumed<out A>(
        public val owner: ProjectionOwner,
        public val range: AgentWatermarkRange,
        public val bounds: AgentWatermarkBounds,
        public val entries: List<CommittedPersonalChangeEntry>,
        public val folded: FoldedPersonalChangeBatch,
        public val alignedAgents: Map<AgentId, PersonalAlignedAgentSnapshot>,
        public val missingAlignedAgentIds: Set<AgentId>,
        public val durableAggregates: A,
    ) : PersonalProjectionConsumeResult<A> {
        public val previousWatermark: AgentWatermark
            get() = range.oldWatermark

        public val newWatermark: AgentWatermark
            get() = range.newWatermark

        public val hasDurableChanges: Boolean
            get() = range.hasDurableChanges
    }

    /** Owner or tenant is missing, deleting (`deleting_at IS NOT NULL`), or caller role drifted. */
    public data class PrincipalUnavailable(
        public val owner: ProjectionOwner,
    ) : PersonalProjectionConsumeResult<Nothing>

    /**
     * Explicit resync signal for lane discontinuity (`H_old < retained_from` or `H_old > tail`),
     * journal/row corruption, journal-vs-table snapshot mismatch, oversized payload,
     * `ScopeResyncRequired`, budget overflow, or U13 aggregate resync without advancing `H_old`.
     */
    public data class ResyncRequired(
        public val scope: ProjectionScope.Personal,
        public val reason: ProjectionResyncReason,
        public val currentBounds: AgentWatermarkBounds? = null,
        public val trimmedGapLanes: Set<AgentProjectionLane> = emptySet(),
        public val aheadOfTailLanes: Set<AgentProjectionLane> = emptySet(),
    ) : PersonalProjectionConsumeResult<Nothing>
}

/**
 * Personal-scope primary `REPEATABLE READ READ ONLY` projection reader composing U05
 * [ProjectionJournalReader], initial-cut PG active/handoff candidate discovery (`turn_status <> 'parked' OR
 * cancelling_handoff_pending`), ActiveSet entry/exit durable alignment (`D + committedTurnClock`,
 * even when `H_old == H_new`), and the mandatory same-connection U13 aggregate read port (§2.6,
 * §3.3, §3.5, §4.2).
 *
 * Invariants:
 * - Every read executes on one primary PostgreSQL `REPEATABLE READ READ ONLY` connection; never
 *   opens a secondary transaction for aligned agents or U13 aggregates and never reads replicas.
 * - Reuses U05 [ProjectionJournalReader] directly so owner liveness/role, 8-lane bounds,
 *   continuity, pre-fold intermediate keys (`FoldedAffectedScopes`), deletions (including same-batch
 *   create-then-delete), and `lastPosition` obey one single source of truth.
 * - Strictly isolates `(tenantId, ownerUserId)`; absent or out-of-owner IDs are never fabricated into
 *   `Idle` or cross-owner rows, and pending `turnOpen` / `cancellingHandoffPending` facts are
 *   preserved verbatim.
 * - Never advances an unconfirmed consumer cursor; gaps, corruption, or snapshot mismatches fail
 *   closed with explicit `ResyncRequired`.
 */
public object PersonalProjectionReader {
    /**
     * Verifies primary RR RO transaction state and authenticated [caller], then reads the caller's
     * 8 personal lane bounds without scanning catalog or history (§2.6 lightweight check).
     */
    public fun readPersonalWatermark(
        connection: Connection,
        caller: UserContext,
    ): PersonalWatermarkReadResult {
        requirePrimaryRepeatableReadOnly(connection)
        return ProjectionJournalReader.readPersonalWatermark(connection, caller)
    }

    /**
     * Verifies primary RR RO transaction state and active [owner], then reads the owner's 8
     * personal lane bounds without scanning catalog or history (§2.6 lightweight check).
     */
    public fun readPersonalWatermarkForOwner(
        connection: Connection,
        owner: ProjectionOwner,
    ): PersonalWatermarkReadResult {
        requirePrimaryRepeatableReadOnly(connection)
        return ProjectionJournalReader.readPersonalWatermarkForOwner(connection, owner)
    }

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction to run [readPersonalWatermark]. */
    public suspend fun readPersonalWatermark(
        database: PostgresDatabase,
        caller: UserContext,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalWatermarkReadResult = withPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
        readPersonalWatermark(connection, caller)
    }

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction to run [readPersonalWatermarkForOwner]. */
    public suspend fun readPersonalWatermarkForOwner(
        database: PostgresDatabase,
        owner: ProjectionOwner,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalWatermarkReadResult = withPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
        readPersonalWatermarkForOwner(connection, owner)
    }

    /**
     * Captures authenticated [caller]'s initial cut `H_0` and all owner-scoped `WHERE turn_status <> 'parked' OR
     * cancelling_handoff_pending` candidates on the same primary RR RO [connection] (§3.3 step 2).
     */
    public fun captureInitialPersonalCut(
        connection: Connection,
        caller: UserContext,
    ): PersonalInitialCutResult {
        requirePrimaryRepeatableReadOnly(connection)
        val watermarkRead = ProjectionJournalReader.readPersonalWatermark(connection, caller)
        return captureInitialCandidatesOnSameConnection(connection, watermarkRead)
    }

    /**
     * Captures active [owner]'s initial cut `H_0` and all owner-scoped `WHERE turn_status <> 'parked' OR
     * cancelling_handoff_pending` candidates on the same primary RR RO [connection] (§3.3 step 2).
     */
    public fun captureInitialPersonalCutForOwner(
        connection: Connection,
        owner: ProjectionOwner,
    ): PersonalInitialCutResult {
        requirePrimaryRepeatableReadOnly(connection)
        val watermarkRead = ProjectionJournalReader.readPersonalWatermarkForOwner(connection, owner)
        return captureInitialCandidatesOnSameConnection(connection, watermarkRead)
    }

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction to run [captureInitialPersonalCut]. */
    public suspend fun captureInitialPersonalCut(
        database: PostgresDatabase,
        caller: UserContext,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalInitialCutResult = withPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
        captureInitialPersonalCut(connection, caller)
    }

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction to run [captureInitialPersonalCutForOwner]. */
    public suspend fun captureInitialPersonalCutForOwner(
        database: PostgresDatabase,
        owner: ProjectionOwner,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalInitialCutResult = withPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
        captureInitialPersonalCutForOwner(connection, owner)
    }

    /**
     * Consumes authenticated [caller]'s `(fromWatermark, H_new]` durable changes, reads exact
     * owner-scoped `D + committedTurnClock` snapshots for [alignedAgentIds] (even when `H_old ==
     * H_new`), and invokes the mandatory same-connection U13 [aggregateReader] inside the caller's
     * single primary RR RO [connection] (§2.6, §3.3).
     */
    public fun <A> consumePersonalProjection(
        connection: Connection,
        caller: UserContext,
        fromWatermark: AgentWatermark,
        aggregateReader: PersonalDurableAggregateReader<A>,
        alignedAgentIds: Set<AgentId> = emptySet(),
        maxEntriesPerLane: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
        maxTotalEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_OWNER,
    ): PersonalProjectionConsumeResult<A> {
        requirePrimaryRepeatableReadOnly(connection)
        val journal = ProjectionJournalReader.consumePersonalChanges(
            connection = connection,
            caller = caller,
            fromWatermark = fromWatermark,
            maxEntriesPerLane = maxEntriesPerLane,
            maxTotalEntries = maxTotalEntries,
        )
        return finishPersonalConsumeOnSameConnection(
            connection = connection,
            journal = journal,
            alignedAgentIds = alignedAgentIds,
            aggregateReader = aggregateReader,
        )
    }

    /**
     * Consumes active [owner]'s `(fromWatermark, H_new]` durable changes, reads exact owner-scoped
     * `D + committedTurnClock` snapshots for [alignedAgentIds] (even when `H_old == H_new`), and
     * invokes the mandatory same-connection U13 [aggregateReader] inside the caller's single primary
     * RR RO [connection] (§2.6, §3.3).
     */
    public fun <A> consumePersonalProjectionForOwner(
        connection: Connection,
        owner: ProjectionOwner,
        fromWatermark: AgentWatermark,
        aggregateReader: PersonalDurableAggregateReader<A>,
        alignedAgentIds: Set<AgentId> = emptySet(),
        maxEntriesPerLane: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
        maxTotalEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_OWNER,
    ): PersonalProjectionConsumeResult<A> {
        requirePrimaryRepeatableReadOnly(connection)
        val journal = ProjectionJournalReader.consumePersonalChangesForOwner(
            connection = connection,
            owner = owner,
            fromWatermark = fromWatermark,
            maxEntriesPerLane = maxEntriesPerLane,
            maxTotalEntries = maxTotalEntries,
        )
        return finishPersonalConsumeOnSameConnection(
            connection = connection,
            journal = journal,
            alignedAgentIds = alignedAgentIds,
            aggregateReader = aggregateReader,
        )
    }

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction to run [consumePersonalProjection]. */
    public suspend fun <A> consumePersonalProjection(
        database: PostgresDatabase,
        caller: UserContext,
        fromWatermark: AgentWatermark,
        aggregateReader: PersonalDurableAggregateReader<A>,
        alignedAgentIds: Set<AgentId> = emptySet(),
        maxEntriesPerLane: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
        maxTotalEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_OWNER,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalProjectionConsumeResult<A> = withPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
        consumePersonalProjection(
            connection = connection,
            caller = caller,
            fromWatermark = fromWatermark,
            aggregateReader = aggregateReader,
            alignedAgentIds = alignedAgentIds,
            maxEntriesPerLane = maxEntriesPerLane,
            maxTotalEntries = maxTotalEntries,
        )
    }

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction to run [consumePersonalProjectionForOwner]. */
    public suspend fun <A> consumePersonalProjectionForOwner(
        database: PostgresDatabase,
        owner: ProjectionOwner,
        fromWatermark: AgentWatermark,
        aggregateReader: PersonalDurableAggregateReader<A>,
        alignedAgentIds: Set<AgentId> = emptySet(),
        maxEntriesPerLane: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
        maxTotalEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_OWNER,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalProjectionConsumeResult<A> = withPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
        consumePersonalProjectionForOwner(
            connection = connection,
            owner = owner,
            fromWatermark = fromWatermark,
            aggregateReader = aggregateReader,
            alignedAgentIds = alignedAgentIds,
            maxEntriesPerLane = maxEntriesPerLane,
            maxTotalEntries = maxTotalEntries,
        )
    }
}

internal suspend fun <T> withPrimaryRepeatableReadOnly(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    block: (Connection) -> T,
): T {
    currentCoroutineContext().ensureActive()
    return database.suspendTransaction(
        isolation = PostgresTransactionIsolation.RepeatableReadReadOnly,
        dispatcher = dispatcher,
    ) {
        val jdbc = connection.connection as Connection
        block(jdbc)
    }
}

internal fun requirePrimaryRepeatableReadOnly(connection: Connection) {
    check(!connection.isClosed) {
        "Personal projection read requires an open JDBC connection."
    }
    check(!connection.autoCommit) {
        "Personal projection read requires an active primary REPEATABLE READ READ ONLY transaction (autoCommit is true)."
    }
    connection.prepareStatement(VerifyPrimaryRepeatableReadOnlySql).use { stmt ->
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Expected primary REPEATABLE READ READ ONLY verification row." }
            val isolation = rows.getString(1)
            val readOnly = rows.getString(2)
            val inRecovery = rows.getBoolean(3)
            val recoveryWasNull = rows.wasNull()
            check(isolation == "repeatable read" && readOnly == "on") {
                "Personal projection read requires a REPEATABLE READ READ ONLY transaction " +
                    "(got transaction_isolation='$isolation', transaction_read_only='$readOnly')."
            }
            check(!recoveryWasNull && !inRecovery) {
                "Personal projection read requires a primary PostgreSQL connection (pg_is_in_recovery=$inRecovery)."
            }
        }
    }
}

private fun captureInitialCandidatesOnSameConnection(
    connection: Connection,
    watermarkRead: PersonalWatermarkReadResult,
): PersonalInitialCutResult = when (watermarkRead) {
    is PersonalWatermarkReadResult.PrincipalUnavailable ->
        PersonalInitialCutResult.PrincipalUnavailable(watermarkRead.owner)
    is PersonalWatermarkReadResult.ResyncRequired ->
        PersonalInitialCutResult.ResyncRequired(
            scope = watermarkRead.scope,
            reason = watermarkRead.reason,
        )
    is PersonalWatermarkReadResult.Ready -> {
        val owner = watermarkRead.owner
        val scope = ProjectionScope.Personal(owner)
        val candidates = readOwnerOpenOrHandoffCandidatesOrNull(connection, owner)
            ?: return PersonalInitialCutResult.ResyncRequired(
                scope = scope,
                reason = ProjectionResyncReason.JournalCorruption,
                currentBounds = watermarkRead.bounds,
            )
        PersonalInitialCutResult.Captured(
            owner = owner,
            bounds = watermarkRead.bounds,
            openOrHandoffCandidates = candidates,
        )
    }
}

private fun <A> finishPersonalConsumeOnSameConnection(
    connection: Connection,
    journal: PersonalJournalConsumeResult,
    alignedAgentIds: Set<AgentId>,
    aggregateReader: PersonalDurableAggregateReader<A>,
): PersonalProjectionConsumeResult<A> {
    val consumed = when (journal) {
        is PersonalJournalConsumeResult.PrincipalUnavailable ->
            return PersonalProjectionConsumeResult.PrincipalUnavailable(journal.owner)
        is PersonalJournalConsumeResult.ResyncRequired ->
            return PersonalProjectionConsumeResult.ResyncRequired(
                scope = journal.scope,
                reason = journal.reason,
                currentBounds = journal.currentBounds,
                trimmedGapLanes = journal.trimmedGapLanes,
                aheadOfTailLanes = journal.aheadOfTailLanes,
            )
        is PersonalJournalConsumeResult.Consumed -> journal
    }

    val owner = consumed.owner
    val scope = ProjectionScope.Personal(owner)
    val alignedAgents = if (alignedAgentIds.isEmpty()) {
        emptyMap()
    } else {
        readOwnerAlignedAgentsOrNull(connection, owner, alignedAgentIds)
            ?: return PersonalProjectionConsumeResult.ResyncRequired(
                scope = scope,
                reason = ProjectionResyncReason.JournalCorruption,
                currentBounds = consumed.bounds,
            )
    }
    if (!verifyAlignedAgentsConsistentWithFolded(alignedAgentIds, alignedAgents, consumed.folded)) {
        return PersonalProjectionConsumeResult.ResyncRequired(
            scope = scope,
            reason = ProjectionResyncReason.JournalCorruption,
            currentBounds = consumed.bounds,
        )
    }
    val missingAlignedAgentIds = if (alignedAgentIds.isEmpty()) {
        emptySet()
    } else {
        alignedAgentIds.filterTo(LinkedHashSet()) { it !in alignedAgents }
    }

    val aggregateResult = aggregateReader.readAffectedAggregates(
        connection = connection,
        owner = owner,
        range = consumed.range,
        bounds = consumed.bounds,
        folded = consumed.folded,
    )
    check(!connection.isClosed && !connection.autoCommit) {
        "PersonalDurableAggregateReader must keep the caller's REPEATABLE READ READ ONLY transaction active."
    }
    val durableAggregates = when (aggregateResult) {
        is PersonalDurableAggregateReadResult.Ready -> aggregateResult.replacements
        is PersonalDurableAggregateReadResult.ResyncRequired ->
            return PersonalProjectionConsumeResult.ResyncRequired(
                scope = scope,
                reason = aggregateResult.reason,
                currentBounds = consumed.bounds,
            )
    }
    return PersonalProjectionConsumeResult.Consumed(
        owner = owner,
        range = consumed.range,
        bounds = consumed.bounds,
        entries = consumed.entries,
        folded = consumed.folded,
        alignedAgents = alignedAgents,
        missingAlignedAgentIds = missingAlignedAgentIds,
        durableAggregates = durableAggregates,
    )
}

private fun verifyAlignedAgentsConsistentWithFolded(
    requestedAgentIds: Set<AgentId>,
    alignedAgents: Map<AgentId, PersonalAlignedAgentSnapshot>,
    folded: FoldedPersonalChangeBatch,
): Boolean {
    if (requestedAgentIds.isEmpty()) return true
    for (snapshot in alignedAgents.values) {
        if (snapshot.identity.rootAgentId in folded.treeRemovals) {
            return false
        }
    }
    for (agentId in requestedAgentIds) {
        val change = folded.agentChanges[agentId] ?: continue
        val snapshot = alignedAgents[agentId]
        when (change) {
            is FoldedAgentChange.Upsert -> {
                if (snapshot == null ||
                    snapshot.identity != change.identity ||
                    snapshot.durable.durableVersion != change.durable.durableVersion ||
                    !snapshot.durable.hasSameDurableFacts(change.durable) ||
                    snapshot.committedTurnClock != change.committedTurnClock
                ) {
                    return false
                }
            }
            is FoldedAgentChange.Removed -> {
                if (snapshot != null) {
                    return false
                }
            }
            is FoldedAgentChange.TurnBindingOnly -> {
                if (snapshot == null ||
                    snapshot.identity != change.identity ||
                    snapshot.committedTurnClock != change.committedTurnClock
                ) {
                    return false
                }
            }
        }
    }
    return true
}

private fun readOwnerOpenOrHandoffCandidatesOrNull(
    connection: Connection,
    owner: ProjectionOwner,
): List<PersonalActiveTurnCandidate>? {
    val candidates = ArrayList<PersonalActiveTurnCandidate>()
    val seenIds = HashSet<AgentId>()
    connection.prepareStatement(SelectOwnerOpenOrHandoffCandidatesSql).use { stmt ->
        stmt.setString(1, owner.tenantId.value)
        stmt.setString(2, owner.ownerUserId.value)
        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                val candidate = rows.decodeActiveTurnCandidateOrNull(owner) ?: return null
                if (!seenIds.add(candidate.agentId)) return null
                candidates.add(candidate)
            }
        }
    }
    return candidates
}

internal fun readOwnerAlignedAgentsOrNull(
    connection: Connection,
    owner: ProjectionOwner,
    agentIds: Set<AgentId>,
): Map<AgentId, PersonalAlignedAgentSnapshot>? {
    val results = LinkedHashMap<AgentId, PersonalAlignedAgentSnapshot>(agentIds.size)
    val sortedIds = agentIds.sortedBy { it.value }
    for (chunk in sortedIds.chunked(PersonalAlignedAgentReadBatchSize)) {
        val idArray = connection.createArrayOf("integer", chunk.map { it.value }.toTypedArray())
        try {
            connection.prepareStatement(SelectOwnerAlignedAgentsSql).use { stmt ->
                stmt.setString(1, owner.tenantId.value)
                stmt.setString(2, owner.ownerUserId.value)
                stmt.setArray(3, idArray)
                stmt.executeQuery().use { rows ->
                    while (rows.next()) {
                        val snapshot = rows.decodeAlignedAgentSnapshotOrNull(owner) ?: return null
                        val agentId = snapshot.identity.agentId
                        if (agentId !in agentIds) return null
                        if (results.put(agentId, snapshot) != null) return null
                    }
                }
            }
        } finally {
            runCatching { idArray.free() }
        }
    }
    return results
}

private fun ResultSet.decodeActiveTurnCandidateOrNull(
    expectedOwner: ProjectionOwner,
): PersonalActiveTurnCandidate? = try {
    val rawTenantId = getString(1) ?: return null
    val rawOwnerUserId = getString(2) ?: return null
    if (rawTenantId != expectedOwner.tenantId.value || rawOwnerUserId != expectedOwner.ownerUserId.value) {
        return null
    }
    val rawAgentId = getInt(3)
    if (wasNull()) return null
    val rawRootAgentId = getInt(4)
    if (wasNull()) return null
    val rawParentAgentId = getInt(5).let { if (wasNull()) null else AgentId(it) }
    val rawRevertClock = getLong(6)
    if (wasNull()) return null
    val rawTurnClock = getLong(7)
    if (wasNull()) return null
    val turnStatus = parsePostgresTurnStatus(getString(8), TurnClock(rawTurnClock), AgentId(rawAgentId))
    val turnOpen = turnStatus != TurnStatus.Parked
    val cancellingHandoffPending = getBoolean(9)
    if (wasNull()) return null

    val identity = AgentIdentity(
        tenantId = TenantId(rawTenantId),
        ownerUserId = UserId(rawOwnerUserId),
        agentId = AgentId(rawAgentId),
        rootAgentId = AgentId(rawRootAgentId),
        parentAgentId = rawParentAgentId,
    )
    PersonalActiveTurnCandidate(
        identity = identity,
        revertClock = RevertClock(rawRevertClock),
        committedTurn = CommittedPgTurn(
            turnClock = TurnClock(rawTurnClock),
            turnOpen = turnOpen,
            cancellingHandoffPending = cancellingHandoffPending,
        ),
    )
} catch (_: IllegalArgumentException) {
    null
} catch (_: IllegalStateException) {
    null
}

private fun ResultSet.decodeAlignedAgentSnapshotOrNull(
    expectedOwner: ProjectionOwner,
): PersonalAlignedAgentSnapshot? = try {
    val rawTenantId = getString(1) ?: return null
    val rawOwnerUserId = getString(2) ?: return null
    if (rawTenantId != expectedOwner.tenantId.value || rawOwnerUserId != expectedOwner.ownerUserId.value) {
        return null
    }
    val rawAgentId = getInt(3)
    if (wasNull()) return null
    val rawRootAgentId = getInt(4)
    if (wasNull()) return null
    val rawParentAgentId = getInt(5).let { if (wasNull()) null else AgentId(it) }
    val durableVersion = getLong(6)
    if (wasNull()) return null
    val rawRevertClock = getLong(7)
    if (wasNull()) return null
    val headCommitIndex = getLong(8)
    if (wasNull() || headCommitIndex < 0L) return null
    val rawDurablePhase = getString(9) ?: return null
    val hasPendingAsk = getBoolean(10)
    if (wasNull()) return null
    val name = getString(11)
    val rawCwdEnvironment = getString(12) ?: return null
    val rawCwdPath = getString(13) ?: return null
    val rawRunnerKind = getString(14) ?: return null
    val acpClientConfigId = getString(15)
    val createdAt = readInstantOrNull(16)
    val updatedAt = readInstantOrNull(17)
    val activityAt = readInstantOrNull(18)
    val rawSessionType = getString(19) ?: return null
    val archivedAt = readInstantOrNull(20)
    val childCount = getLong(21)
    if (wasNull()) return null
    val rawTurnClock = getLong(22)
    if (wasNull()) return null
    val turnStatus = parsePostgresTurnStatus(getString(23), TurnClock(rawTurnClock), AgentId(rawAgentId))
    val turnOpen = turnStatus != TurnStatus.Parked
    val cancellingHandoffPending = getBoolean(24)
    if (wasNull()) return null

    if (headCommitIndex > 0L && activityAt == null) return null
    val identity = AgentIdentity(
        tenantId = TenantId(rawTenantId),
        ownerUserId = UserId(rawOwnerUserId),
        agentId = AgentId(rawAgentId),
        rootAgentId = AgentId(rawRootAgentId),
        parentAgentId = rawParentAgentId,
    )
    val sessionType = AgentSessionType.entries.firstOrNull { it.wireName == rawSessionType } ?: return null
    val lifecycle = if (identity.isRoot) {
        if (sessionType == AgentSessionType.Subagent) return null
        if (sessionType != AgentSessionType.Archived && archivedAt != null) return null
        sessionType.rootLifecycle(archivedAt)
    } else {
        if (sessionType != AgentSessionType.Subagent || archivedAt != null) return null
        null
    }
    val runnerKind = when (PostgresRunnerKind.fromWireName(rawRunnerKind)) {
        PostgresRunnerKind.Responses -> SessionRunnerKind.Responses
        PostgresRunnerKind.Gemini -> SessionRunnerKind.Gemini
        PostgresRunnerKind.Acp -> SessionRunnerKind.Acp
    }
    val committedTurnClock = TurnClock(rawTurnClock)
    val durable = DurableAgentState(
        identity = identity,
        durableVersion = durableVersion,
        head = TimelineHead(revertClock = RevertClock(rawRevertClock), headIndex = headCommitIndex),
        durablePhase = DurablePhase.fromWireName(rawDurablePhase),
        hasPendingAsk = hasPendingAsk,
        name = name,
        cwd = AgentCwd(environmentId = rawCwdEnvironment, path = rawCwdPath),
        runnerRef = RunnerRef(kind = runnerKind, clientConfigId = acpClientConfigId),
        createdAt = createdAt,
        updatedAt = updatedAt,
        activityAt = activityAt,
        lifecycle = lifecycle,
        childCount = childCount,
    )
    PersonalAlignedAgentSnapshot(
        read = AgentRead(
            durable = durable,
            committedTurnClock = committedTurnClock,
        ),
        committedTurn = CommittedPgTurn(
            turnClock = committedTurnClock,
            turnOpen = turnOpen,
            cancellingHandoffPending = cancellingHandoffPending,
        ),
    )
} catch (_: IllegalArgumentException) {
    null
} catch (_: IllegalStateException) {
    null
} catch (_: NoSuchElementException) {
    null
}

private fun ResultSet.readInstantOrNull(columnIndex: Int): Instant? {
    val javaInstant = getObject(columnIndex, OffsetDateTime::class.java)?.toInstant() ?: return null
    return Instant.fromEpochSeconds(javaInstant.epochSecond, javaInstant.nano)
}

private const val SetRepeatableReadOnlySql: String =
    "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY"

private const val VerifyPrimaryRepeatableReadOnlySql: String = """
    SELECT
        pg_catalog.current_setting('transaction_isolation'),
        pg_catalog.current_setting('transaction_read_only'),
        pg_catalog.pg_is_in_recovery()
"""

private const val SelectOwnerOpenOrHandoffCandidatesSql: String = """
    SELECT
        a.tenant_id,
        a.owner_user_id,
        a.agent_id,
        a.root_agent_id,
        a.parent_agent_id,
        a.revert_clock,
        a.turn_clock,
        a.turn_status,
        a.cancelling_handoff_pending
    FROM agents AS a
    WHERE a.tenant_id = ?
      AND a.owner_user_id = ?
      AND (a.turn_status <> 'parked' OR a.cancelling_handoff_pending)
    ORDER BY a.agent_id ASC
"""

private const val SelectOwnerAlignedAgentsSql: String = """
    SELECT
        a.tenant_id,
        a.owner_user_id,
        a.agent_id,
        a.root_agent_id,
        a.parent_agent_id,
        a.durable_version,
        a.revert_clock,
        a.head_commit_index,
        a.durable_phase,
        a.has_pending_ask,
        a.name,
        a.cwd_environment,
        a.cwd_path,
        a.provider_config->>'type',
        CASE WHEN a.provider_config->>'type' = 'acp' THEN a.provider_config->>'clientConfigId' ELSE NULL END,
        a.created_at,
        a.updated_at,
        a.activity_at,
        a.session_type,
        a.archived_at,
        a.child_count,
        a.turn_clock,
        a.turn_status,
        a.cancelling_handoff_pending
    FROM agents AS a
    WHERE a.tenant_id = ?
      AND a.owner_user_id = ?
      AND a.agent_id = ANY(?)
    ORDER BY a.agent_id ASC
"""
