package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.ControlCommandStorage
import io.github.stream29.kodex.agentstorage.contract.ControlSettlementWrite
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.StorageOwnerFence
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.requireExpectedEpoch
import io.github.stream29.kodex.agentstorage.contract.requireOwner
import io.github.stream29.kodex.agentstorage.contract.scopedOwnerFence
import io.github.stream29.kodex.agentstorage.contract.validateCommitBatch
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.canonicalIdentity
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.between
import org.jetbrains.exposed.v1.core.coalesce
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.wrapAsExpression
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import java.security.MessageDigest
import kotlin.time.Clock
import kotlin.time.Instant

private data class TimelineState(val latestIndex: Int, val nonce: Long)
private data class WriteOutcome(val state: TimelineState, val timelineChanged: Boolean, val catalogChanged: Boolean)
private data class LockedAgentRow(
    val cacheNonce: Long,
    val isRoot: Boolean,
    val owner: StorageOwnerFence,
)

private data class EncodedCommitBatch(
    val commits: List<AgentCommit>,
    val encoded: List<Pair<String, String>>,
)

private fun encodeCommitBatch(commits: List<AgentCommit>): EncodedCommitBatch {
    validateCommitBatch(commits)
    val sorted = commits.sortedBy { it.commitType.ordinal }
    return EncodedCommitBatch(sorted, sorted.map { it.commitType.wireName to it.encodePayloadJson(OpenAiJsonCodec) })
}

private fun TurnControl.fingerprint(): String =
    "v1:" + MessageDigest.getInstance("SHA-256").digest(canonicalIdentity().encodeToByteArray()).toHexString()

private data class RawIndexedCommitRow(
    val index: Int,
    val wireType: String,
    val payloadJson: String,
    val createdAt: Instant,
)

private val MaxCommitIndexExpr = AgentCommitsTable.commitIndex.max()
private val CoalescedMaxCommitIndexExpr = coalesce(MaxCommitIndexExpr, intLiteral(-1))
private val CountCommitIndexExpr = AgentCommitsTable.commitIndex.count()

/**
 * Correlated scalar subquery `(SELECT COALESCE(MAX(commit_index), -1) FROM agent_commits WHERE agent_id = agents.agent_id)`
 * so PostgreSQL executes a single O(log N) backward B-tree extremum lookup instead of scanning all commit entries.
 */
public fun correlatedLatestCommitIndexExpression(): org.jetbrains.exposed.v1.core.Expression<Int?> =
    wrapAsExpression<Int>(
        AgentCommitsTable
            .select(CoalescedMaxCommitIndexExpr)
            .where { AgentCommitsTable.agentId eq AgentsTable.agentId },
    )

private fun JdbcTransaction.readTimelineStateFor(sqlAgentId: Int): TimelineState {
    val latestExpr = correlatedLatestCommitIndexExpression()
    val row = AgentsTable
        .select(latestExpr, AgentsTable.cacheNonce)
        .where { AgentsTable.agentId eq sqlAgentId }
        .single()
    return TimelineState(
        latestIndex = row[latestExpr] ?: -1,
        nonce = row[AgentsTable.cacheNonce],
    )
}

/**
 * PostgreSQL-backed [MutableObservableKodexAgentStorage] for one [agentId].
 *
 * Every write transaction (`commit`, `commitIfAt`, `revert`, `revertIfAt`) starts with
 * `SELECT cache_nonce, parent_agent_id FROM agents WHERE agent_id = ? FOR UPDATE`
 * to serialize concurrent writers across connections and backend instances.
 *
 * [onHistoryChanged] runs after commit and after publishing observable state, for appends and
 * reverts that actually changed history. It receives changed types or `null` for a revert.
 * [onSessionGroupsChanged] has the same after-commit boundary and is called only for roots
 * with a catalog change; the set reports affected `(environmentId, cwd)` group keys.
 */
public class PostgresAgentStorage private constructor(
    private val database: PostgresDatabase,
    public override val agentId: AgentId,
    private val dispatcher: CoroutineDispatcher,
    private val requireAccess: () -> Unit,
    private val onHistoryChanged: ((Set<AgentCommitType>?) -> Unit)?,
    private val onSessionGroupsChanged: ((Set<AgentCwd>) -> Unit)?,
    initialState: TimelineState,
) : MutableObservableKodexAgentStorage, ControlCommandStorage {
    public constructor(
        database: PostgresDatabase,
        agentId: AgentId,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
        requireAccess: () -> Unit = {},
        onHistoryChanged: ((Set<AgentCommitType>?) -> Unit)? = null,
        onSessionGroupsChanged: ((Set<AgentCwd>) -> Unit)? = null,
    ) : this(
        database = database,
        agentId = agentId.also { require(it.value >= 0) { "Agent ID must be non-negative: $it" } },
        dispatcher = dispatcher,
        requireAccess = requireAccess,
        onHistoryChanged = onHistoryChanged,
        onSessionGroupsChanged = onSessionGroupsChanged,
        initialState = database.transaction { readTimelineStateFor(agentId.value) },
    )

    public companion object {
        /**
         * Opens a [PostgresAgentStorage] for [agentId] without blocking the caller thread, reading
         * initial timeline metadata via [PostgresDatabase.suspendTransaction].
         */
        public suspend fun open(
            database: PostgresDatabase,
            agentId: AgentId,
            dispatcher: CoroutineDispatcher = database.ioDispatcher,
            requireAccess: () -> Unit = {},
            onHistoryChanged: ((Set<AgentCommitType>?) -> Unit)? = null,
            onSessionGroupsChanged: ((Set<AgentCwd>) -> Unit)? = null,
        ): PostgresAgentStorage {
            require(agentId.value >= 0) { "Agent ID must be non-negative: $agentId" }
            val initialState = database.suspendTransaction(dispatcher) {
                requireAccess()
                readTimelineStateFor(agentId.value)
            }
            return PostgresAgentStorage(
                database = database,
                agentId = agentId,
                dispatcher = dispatcher,
                requireAccess = requireAccess,
                onHistoryChanged = onHistoryChanged,
                onSessionGroupsChanged = onSessionGroupsChanged,
                initialState = initialState,
            )
        }
    }

    private val sqlAgentId: Int = agentId.value
    private val publishMutex = Mutex()
    private val observableTail = MutableStateFlow(initialState.latestIndex)
    private val observableNonce = MutableStateFlow(initialState.nonce)
    public override val latestIndexFlow: StateFlow<Int> = observableTail.asStateFlow()
    public override val cacheNonce: StateFlow<Long> = observableNonce.asStateFlow()

    private fun JdbcTransaction.readTimelineState(): TimelineState = readTimelineStateFor(sqlAgentId)

    private fun JdbcTransaction.lockAgentRow(): LockedAgentRow {
        val row = AgentsTable
            .select(AgentsTable.cacheNonce, AgentsTable.parentAgentId, AgentsTable.ownerRevision, AgentsTable.ownerLeaseId)
            .where { AgentsTable.agentId eq sqlAgentId }
            .forUpdate()
            .single()
        return LockedAgentRow(
            cacheNonce = row[AgentsTable.cacheNonce],
            isRoot = row[AgentsTable.parentAgentId] == null,
            owner = row.ownerFence(),
        )
    }

    private fun ResultRow.ownerFence(): StorageOwnerFence =
        StorageOwnerFence(this[AgentsTable.ownerRevision], this[AgentsTable.ownerLeaseId]?.let(::TurnLeaseId))

    private fun publishTimelineState(state: TimelineState) {
        observableNonce.value = state.nonce
        observableTail.value = state.latestIndex
    }

    /** Refreshes the published tail and nonce from PostgreSQL without emitting a timeline callback. */
    public suspend fun refreshObservableState() {
        val state = read { readTimelineState() }
        publishMutex.withLock { publishTimelineState(state) }
    }

    private suspend fun <T> read(block: JdbcTransaction.() -> T): T =
        database.suspendTransaction(dispatcher) {
            requireAccess()
            block()
        }

    private suspend fun writeTimeline(
        changedTypes: Set<AgentCommitType>?,
        checkScopedOwner: Boolean = true,
        block: JdbcTransaction.(LockedAgentRow) -> WriteOutcome,
    ): TimelineState {
        currentCoroutineContext().ensureActive()
        val scopedOwner = if (checkScopedOwner) scopedOwnerFence() else null
        return publishMutex.withLock {
            withContext(NonCancellable) {
                withContext(dispatcher) {
                    requireAccess()
                    val (timeline, groups, changed) = database.suspendTransaction(dispatcher) {
                        val locked = lockAgentRow()
                        scopedOwner?.let { locked.owner.requireOwner(it) }
                        val before = if (locked.isRoot) sessionCatalogGroup(agentId) else null
                        val outcome = block(locked)
                        val groups = if (outcome.catalogChanged && locked.isRoot) {
                            val after = sessionCatalogGroup(agentId)
                            setOfNotNull(before, after)
                        } else {
                            emptySet()
                        }
                        Triple(outcome.state, groups, outcome.timelineChanged)
                    }
                    publishTimelineState(timeline)
                    if (groups.isNotEmpty()) onSessionGroupsChanged?.invoke(groups)
                    if (changed) onHistoryChanged?.invoke(changedTypes)
                    timeline
                }
            }
        }
    }

    private fun JdbcTransaction.tailUnsafe(): Int =
        AgentCommitsTable
            .select(MaxCommitIndexExpr)
            .where { AgentCommitsTable.agentId eq sqlAgentId }
            .singleOrNull()
            ?.get(MaxCommitIndexExpr) ?: -1

    public override suspend fun latestIndex(): Int = read { tailUnsafe() }

    /** Reads the durable routing binding, rather than capturing an environment at runtime open. */
    public suspend fun getWorkspace(): AgentCwd = read {
        checkNotNull(queryAgentCwd(agentId)) { "Agent has no workspace." }
    }

    /**
     * Compare the workspace used for daemon validation, and patch only cwd in the latest settings.
     * For roots, the settings snapshot and catalog environment change in the same transaction.
     * Call through the live AgentState's write boundary when an owner is resident.
     */
    public suspend fun compareAndSetWorkspace(
        expected: AgentCwd,
        updated: AgentCwd,
        timestamp: Instant,
    ): Boolean {
        var matched = false
        writeTimeline(setOf(AgentCommitType.SettingsSnapshot)) { locked ->
            val tail = tailUnsafe()
            val settings = checkNotNull(latestAgentSettings(sqlAgentId)) { "Agent has no settings." }
            matched = settings.cwd == expected
            if (!matched || updated == expected) {
                return@writeTimeline WriteOutcome(TimelineState(tail, locked.cacheNonce), false, false)
            }
            check(tail < Int.MAX_VALUE) { "Agent storage index is exhausted." }
            val index = tail + 1
            appendBatches(locked, tail, listOf(encodeCommitBatch(listOf(settings.copy(cwd = updated)))), timestamp)
        }
        return matched
    }

    public override suspend fun cacheNonce(): Long = read {
        AgentsTable
            .select(AgentsTable.cacheNonce)
            .where { AgentsTable.agentId eq sqlAgentId }
            .single()[AgentsTable.cacheNonce]
    }

    public override suspend fun currentFrontier(): StorageFrontier = read {
        val state = readTimelineState()
        StorageFrontier(epoch = state.nonce, latestIndex = state.latestIndex)
    }

    public override suspend fun countCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
    ): Int = read {
        if (range.isEmpty() || types.isEmpty()) return@read 0
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        AgentCommitsTable
            .select(CountCommitIndexExpr)
            .where { commitFilter(sqlAgentId, range, types) }
            .single()[CountCommitIndexExpr]
            .toInt()
    }

    public override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (limit == 0 || range.isEmpty()) return emptyList()
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        if (types.isEmpty()) return emptyList()
        val sqlLimit = boundedIndexScanLimit(limit, types)
        val rawRows = read {
            AgentCommitsTable
                .select(
                    AgentCommitsTable.commitIndex,
                    AgentCommitsTable.type,
                    AgentCommitsTable.payloadJson,
                    AgentCommitsTable.createdAt,
                )
                .where { commitFilter(sqlAgentId, range, types) }
                .orderBy(
                    AgentCommitsTable.commitIndex to SortOrder.ASC,
                    AgentCommitsTable.type to SortOrder.ASC,
                )
                .limit(sqlLimit)
                .map { row ->
                    RawIndexedCommitRow(
                        index = row[AgentCommitsTable.commitIndex],
                        wireType = row[AgentCommitsTable.type],
                        payloadJson = row[AgentCommitsTable.payloadJson],
                        createdAt = row[AgentCommitsTable.createdAt],
                    )
                }
        }
        return decodeIndexedRows(rawRows).take(limit)
    }

    public override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (limit == 0 || range.isEmpty()) return emptyList()
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        if (types.isEmpty()) return emptyList()
        val sqlLimit = boundedIndexScanLimit(limit, types)
        val rawRows = read {
            AgentCommitsTable
                .select(
                    AgentCommitsTable.commitIndex,
                    AgentCommitsTable.type,
                    AgentCommitsTable.payloadJson,
                    AgentCommitsTable.createdAt,
                )
                .where { commitFilter(sqlAgentId, range, types) }
                .orderBy(
                    AgentCommitsTable.commitIndex to SortOrder.DESC,
                    AgentCommitsTable.type to SortOrder.DESC,
                )
                .limit(sqlLimit)
                .map { row ->
                    RawIndexedCommitRow(
                        index = row[AgentCommitsTable.commitIndex],
                        wireType = row[AgentCommitsTable.type],
                        payloadJson = row[AgentCommitsTable.payloadJson],
                        createdAt = row[AgentCommitsTable.createdAt],
                    )
                }
        }
        return decodeIndexedRows(rawRows).takeLast(limit)
    }

    public override suspend fun summarizeWorkIntervals(
        ranges: List<WorkIntervalRange>,
    ): List<WorkIntervalSummary> {
        if (ranges.isEmpty()) return emptyList()
        return read {
            val jdbc = connection.connection as java.sql.Connection
            val starts = jdbc.createArrayOf("int4", ranges.map { it.startIndex }.toTypedArray())
            val ends = jdbc.createArrayOf("int4", ranges.map { it.endIndex }.toTypedArray())
            val workTypes = jdbc.createArrayOf("text", AgentCommitType.WorkTypes.map { it.wireName }.toTypedArray())
            val sql = """
                SELECT r.ord, agg.first_idx, agg.last_idx, COALESCE(agg.item_count, 0) AS item_count, agg.last_created_at
                FROM unnest(?::int4[], ?::int4[]) WITH ORDINALITY AS r(start_idx, end_idx, ord)
                LEFT JOIN LATERAL (
                    SELECT
                        MIN(c.commit_index) AS first_idx,
                        MAX(c.commit_index) AS last_idx,
                        COUNT(*) AS item_count,
                        MAX(c.created_at) AS last_created_at
                    FROM agent_commits c
                    WHERE c.agent_id = ?
                      AND c.commit_index BETWEEN r.start_idx AND r.end_idx
                      AND c.type = ANY(?::text[])
                ) agg ON TRUE
                ORDER BY r.ord ASC
            """.trimIndent()
            jdbc.prepareStatement(sql).use { stmt ->
                stmt.setArray(1, starts)
                stmt.setArray(2, ends)
                stmt.setInt(3, sqlAgentId)
                stmt.setArray(4, workTypes)
                stmt.executeQuery().use { rs ->
                    buildList(ranges.size) {
                        while (rs.next()) {
                            val count = rs.getInt("item_count")
                            if (count <= 0) {
                                add(WorkIntervalSummary())
                            } else {
                                val ts = rs.getTimestamp("last_created_at")?.toInstant()
                                add(
                                    WorkIntervalSummary(
                                        firstIndex = rs.getInt("first_idx"),
                                        lastIndex = rs.getInt("last_idx"),
                                        itemCount = count,
                                        lastCreatedAt = ts?.let { Instant.fromEpochSeconds(it.epochSecond, it.nano) },
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    public override suspend fun commit(commits: List<AgentCommit>): Int =
        commit(commits, Clock.System.now())

    public override suspend fun commit(commits: List<AgentCommit>, timestamp: Instant): Int {
        val batch = encodeCommitBatch(commits)
        return writeTimeline(changedTypes(commits)) { locked ->
            appendBatches(locked, tailUnsafe(), listOf(batch), timestamp)
        }.latestIndex
    }

    public override suspend fun commitIfAt(expected: StorageFrontier, commits: List<AgentCommit>): Int =
        commitIfAt(expected, commits, Clock.System.now())

    public override suspend fun commitIfAt(
        expected: StorageFrontier,
        commits: List<AgentCommit>,
        timestamp: Instant,
    ): Int {
        val batch = encodeCommitBatch(commits)
        return writeTimeline(changedTypes(commits)) { locked ->
            val actual = StorageFrontier(epoch = locked.cacheNonce, latestIndex = tailUnsafe())
            if (actual != expected) {
                throw StorageFrontierMismatchException(expected, actual)
            }
            appendBatches(locked, actual.latestIndex, listOf(batch), timestamp)
        }.latestIndex
    }

    private fun changedTypes(commits: List<AgentCommit>): Set<AgentCommitType>? =
        onHistoryChanged?.let { commits.mapTo(mutableSetOf()) { it.commitType } }

    private fun JdbcTransaction.appendBatches(
        locked: LockedAgentRow,
        latestIndex: Int,
        batches: List<EncodedCommitBatch>,
        timestamp: Instant,
    ): WriteOutcome {
        check(latestIndex.toLong() + batches.size <= Int.MAX_VALUE) { "Agent storage index is exhausted." }
        var nextIndex = latestIndex
        for ((commits, encoded) in batches) {
            nextIndex++
            insertEncodedCommits(nextIndex, timestamp, encoded)
            commits.filterIsInstance<UnstableSnapshot>().singleOrNull()?.let {
                syncAwaitDeadlineFromSnapshot(agentId, nextIndex, it)
            }
            val settings = commits.filterIsInstance<KodexAgentSettings>().singleOrNull()
            if (settings != null) syncAgentExecution(sqlAgentId, settings)
            if (locked.isRoot) appendSessionCatalog(sqlAgentId, nextIndex, timestamp, settings)
        }
        return WriteOutcome(TimelineState(nextIndex, locked.cacheNonce), batches.isNotEmpty(), batches.isNotEmpty() && locked.isRoot)
    }

    private fun JdbcTransaction.insertEncodedCommits(
        commitIndex: Int,
        timestamp: Instant,
        encoded: List<Pair<String, String>>,
    ) {
        AgentCommitsTable.batchInsert(encoded, shouldReturnGeneratedValues = false) { (wireType, payloadJson) ->
            this[AgentCommitsTable.agentId] = sqlAgentId
            this[AgentCommitsTable.commitIndex] = commitIndex
            this[AgentCommitsTable.type] = wireType
            this[AgentCommitsTable.createdAt] = timestamp
            this[AgentCommitsTable.payloadJson] = payloadJson
        }
    }

    public override suspend fun revert(untilExclusive: Int) {
        require(untilExclusive >= 0) { "Revert boundary $untilExclusive must be non-negative." }
        writeTimeline(changedTypes = null) { locked ->
            val actualLatestIndex = tailUnsafe()
            if (actualLatestIndex < untilExclusive) {
                return@writeTimeline WriteOutcome(
                    state = TimelineState(latestIndex = actualLatestIndex, nonce = locked.cacheNonce),
                    timelineChanged = false,
                    catalogChanged = false,
                )
            }
            val deleted = AgentCommitsTable.deleteWhere {
                (agentId eq sqlAgentId) and (commitIndex greaterEq untilExclusive)
            }
            val changed = deleted != 0
            if (!changed) {
                return@writeTimeline WriteOutcome(
                    state = TimelineState(latestIndex = actualLatestIndex, nonce = locked.cacheNonce),
                    timelineChanged = false,
                    catalogChanged = false,
                )
            }
            AgentsTable.update({ AgentsTable.agentId eq sqlAgentId }) {
                it[cacheNonce] = cacheNonce + 1L
            }
            recomputeAwaitDeadline(agentId)
            recomputeAgentExecution(agentId, locked.isRoot)
            val nextLatestIndex = if (untilExclusive == 0) -1 else untilExclusive - 1
            WriteOutcome(
                state = TimelineState(latestIndex = nextLatestIndex, nonce = locked.cacheNonce + 1L),
                timelineChanged = true,
                catalogChanged = locked.isRoot,
            )
        }
    }

    public override suspend fun revertIfAt(expectedEpoch: Long, untilExclusive: Int): Long {
        require(untilExclusive >= 0) { "Revert boundary $untilExclusive must be non-negative." }
        return writeTimeline(changedTypes = null) { locked ->
            val actualLatestIndex = tailUnsafe()
            if (locked.cacheNonce != expectedEpoch) {
                throw StorageFrontierMismatchException(
                    expected = StorageFrontier(epoch = expectedEpoch, latestIndex = actualLatestIndex),
                    actual = StorageFrontier(epoch = locked.cacheNonce, latestIndex = actualLatestIndex),
                )
            }
            revertAtBoundary(locked, actualLatestIndex, untilExclusive)
        }.nonce
    }

    private fun JdbcTransaction.revertAtBoundary(
        locked: LockedAgentRow,
        actualLatestIndex: Int,
        untilExclusive: Int,
    ): WriteOutcome {
        require(untilExclusive >= 0) { "Revert boundary must be non-negative." }
        check(locked.cacheNonce < Long.MAX_VALUE) { "Agent storage cache nonce is exhausted." }
        val changed = actualLatestIndex >= untilExclusive && AgentCommitsTable.deleteWhere {
            (agentId eq sqlAgentId) and (commitIndex greaterEq untilExclusive)
        } != 0
        AgentsTable.update({ AgentsTable.agentId eq sqlAgentId }) { it[cacheNonce] = cacheNonce + 1L }
        if (changed) {
            recomputeAwaitDeadline(agentId)
            recomputeAgentExecution(agentId, locked.isRoot)
        }
        val nextLatestIndex = if (changed) tailUnsafe() else actualLatestIndex
        return WriteOutcome(TimelineState(nextLatestIndex, locked.cacheNonce + 1L), true, changed && locked.isRoot)
    }

    public override suspend fun currentOwnerFence(): StorageOwnerFence = read {
        AgentsTable.select(AgentsTable.ownerRevision, AgentsTable.ownerLeaseId)
            .where { AgentsTable.agentId eq sqlAgentId }.single().ownerFence()
    }

    public override suspend fun compareAndSetOwnerFence(
        expected: StorageOwnerFence,
        leaseId: TurnLeaseId?,
    ): StorageOwnerFence? = read {
        if (lockAgentRow().owner != expected) return@read null
        check(expected.revision < Long.MAX_VALUE) { "Storage owner revision is exhausted." }
        val next = StorageOwnerFence(expected.revision + 1L, leaseId)
        AgentsTable.update({ AgentsTable.agentId eq sqlAgentId }) {
            it[ownerRevision] = next.revision
            it[ownerLeaseId] = next.leaseId?.value
        }
        next
    }

    private fun findSettlement(commandId: String): ResultRow? =
        AgentControlSettlementsTable.select(AgentControlSettlementsTable.payloadFingerprint, AgentControlSettlementsTable.resultJson)
            .where { (AgentControlSettlementsTable.agentId eq sqlAgentId) and (AgentControlSettlementsTable.commandId eq commandId) }
            .singleOrNull()

    private fun ResultRow.settledResult(): ControlResult =
        TurnControlJson.decodeFromString(ControlResult.serializer(), this[AgentControlSettlementsTable.resultJson])

    public override suspend fun getControlResult(commandId: String): ControlResult? =
        read { findSettlement(commandId)?.settledResult() }

    public override suspend fun getControlAdmission(command: TurnControl): ControlAdmission? {
        val fingerprint = command.fingerprint()
        return read {
            findSettlement(command.commandId)?.let {
                if (it[AgentControlSettlementsTable.payloadFingerprint] == fingerprint) {
                    ControlAdmission.AlreadySettled(it.settledResult())
                } else {
                    ControlAdmission.PayloadConflict
                }
            }
        }
    }

    public override suspend fun commitIfAt(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl,
        batches: List<List<AgentCommit>>,
        timestamp: Instant,
    ): ControlSettlementWrite = settle(expected, owner, command, changedTypes(batches.flatten())) { locked ->
        command.requireExpectedEpoch(expected)
        require(command !is TurnControl.Revert)
        val outcome = appendBatches(locked, expected.latestIndex, batches.map(::encodeCommitBatch), timestamp)
        val compacted = if (command is TurnControl.ReconfigureExecution) {
            batches.flatten().any { it.commitType in AgentCommitType.CompactionCheckpointTypes }
        } else null
        outcome to ControlResult.Applied(outcome.state.nonce, outcome.state.latestIndex, compacted)
    }

    public override suspend fun revertIfAt(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl.Revert,
    ): ControlSettlementWrite = settle(expected, owner, command, null) { locked ->
        command.requireExpectedEpoch(expected)
        revertAtBoundary(locked, expected.latestIndex, command.untilExclusive) to null
    }

    public override suspend fun settleControl(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl,
        result: ControlResult,
    ): ControlSettlementWrite = settle(expected, owner, command, null) {
        require(result !is ControlResult.Applied)
        WriteOutcome(TimelineState(expected.latestIndex, expected.epoch), false, false) to result
    }

    private suspend fun settle(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl,
        changedTypes: Set<AgentCommitType>?,
        effect: JdbcTransaction.(LockedAgentRow) -> Pair<WriteOutcome, ControlResult?>,
    ): ControlSettlementWrite {
        require(command.commandId.isNotBlank())
        val fingerprint = command.fingerprint()
        var settlement: ControlSettlementWrite? = null
        writeTimeline(changedTypes, checkScopedOwner = false) { locked ->
            val actual = StorageFrontier(locked.cacheNonce, tailUnsafe())
            findSettlement(command.commandId)?.let {
                settlement = if (it[AgentControlSettlementsTable.payloadFingerprint] == fingerprint) {
                    ControlSettlementWrite.Existing(it.settledResult())
                } else {
                    ControlSettlementWrite.PayloadConflict
                }
                return@writeTimeline WriteOutcome(TimelineState(actual.latestIndex, actual.epoch), false, false)
            }
            locked.owner.requireOwner(owner)
            if (actual != expected) throw StorageFrontierMismatchException(expected, actual)
            val (outcome, explicitResult) = effect(locked)
            val result = explicitResult ?: ControlResult.Applied(outcome.state.nonce, outcome.state.latestIndex)
            AgentControlSettlementsTable.insert {
                it[AgentControlSettlementsTable.agentId] = sqlAgentId
                it[AgentControlSettlementsTable.commandId] = command.commandId
                it[AgentControlSettlementsTable.payloadFingerprint] = fingerprint
                it[AgentControlSettlementsTable.resultJson] = TurnControlJson.encodeToString(ControlResult.serializer(), result)
                it[AgentControlSettlementsTable.createdAt] = Clock.System.now()
            }
            settlement = ControlSettlementWrite.Recorded(result)
            outcome
        }
        return checkNotNull(settlement)
    }
}

public suspend fun readPostgresAgentCwd(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    agentId: AgentId,
): AgentCwd? = withContext(dispatcher) {
    database.transaction { queryAgentCwd(agentId) }
}

private fun commitFilter(agentId: Int, range: IntRange, types: Set<AgentCommitType>): Op<Boolean> {
    val base = (AgentCommitsTable.agentId eq agentId) and
        AgentCommitsTable.commitIndex.between(range.first, range.last)
    if (types.size == AgentCommitType.All.size) return base
    val wireNames = types.map { it.wireName }
    return if (wireNames.size == 1) {
        base and (AgentCommitsTable.type eq wireNames.single())
    } else {
        base and (AgentCommitsTable.type inList wireNames)
    }
}

private fun boundedIndexScanLimit(limit: Int, types: Set<AgentCommitType>): Int {
    val categoryCount = types.mapTo(mutableSetOf()) { it.family }.size.coerceAtLeast(1)
    return (limit.toLong() + (categoryCount - 1).toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

private fun decodeIndexedRows(rows: List<RawIndexedCommitRow>): List<IndexedAgentCommit> {
    if (rows.isEmpty()) return emptyList()
    return rows.map { row ->
        val type = AgentCommitType.fromWireName(row.wireType)
        IndexedAgentCommit(
            index = row.index,
            commit = type.decodePayloadJson(row.payloadJson, OpenAiJsonCodec),
            createdAt = row.createdAt,
        )
    }.sortedWith(compareBy<IndexedAgentCommit> { it.index }.thenBy { it.commit.commitType.ordinal })
}
