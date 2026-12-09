package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.validateCommitBatch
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
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.between
import org.jetbrains.exposed.v1.core.coalesce
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.wrapAsExpression
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Clock
import kotlin.time.Instant

private data class TimelineState(val latestIndex: Int, val nonce: Long)
private data class WriteOutcome(val state: TimelineState, val timelineChanged: Boolean, val catalogChanged: Boolean)
private data class LockedAgentRow(val cacheNonce: Long, val rootAgentId: AgentId, val isRoot: Boolean)

/** Directory of one Agent and the execution environment of its root Session. */
public data class PostgresAgentWorkspace(public val environmentId: String, public val cwd: String)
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
    private val onSessionGroupsChanged: ((Set<SessionCatalogGroup>) -> Unit)?,
    initialState: TimelineState,
) : MutableObservableKodexAgentStorage {
    public constructor(
        database: PostgresDatabase,
        agentId: AgentId,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
        requireAccess: () -> Unit = {},
        onHistoryChanged: ((Set<AgentCommitType>?) -> Unit)? = null,
        onSessionGroupsChanged: ((Set<SessionCatalogGroup>) -> Unit)? = null,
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
            onSessionGroupsChanged: ((Set<SessionCatalogGroup>) -> Unit)? = null,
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
            .select(AgentsTable.cacheNonce, AgentsTable.rootAgentId, AgentsTable.parentAgentId)
            .where { AgentsTable.agentId eq sqlAgentId }
            .forUpdate()
            .single()
        return LockedAgentRow(
            cacheNonce = row[AgentsTable.cacheNonce],
            rootAgentId = AgentId(row[AgentsTable.rootAgentId]),
            isRoot = row[AgentsTable.parentAgentId] == null,
        )
    }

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
        block: JdbcTransaction.(LockedAgentRow) -> WriteOutcome,
    ): TimelineState {
        currentCoroutineContext().ensureActive()
        return publishMutex.withLock {
            withContext(NonCancellable) {
                withContext(dispatcher) {
                    requireAccess()
                    val (timeline, groups, changed) = database.suspendTransaction(dispatcher) {
                        val locked = lockAgentRow()
                        val before = if (locked.isRoot) sessionCatalogGroup(agentId) else null
                        val outcome = block(locked)
                        val groups = if (outcome.catalogChanged && locked.isRoot) {
                            val after = sessionCatalogGroup(agentId)
                            setOfNotNull(before, after).also { affected ->
                                for (group in affected) {
                                    require(group.cwd == null || group.cwd.isNotEmpty()) {
                                        "An empty cwd is reserved for the unset-directory key."
                                    }
                                }
                            }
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
    public suspend fun getWorkspace(): PostgresAgentWorkspace = read {
        checkNotNull(readAgentWorkspaceUnsafe(sqlAgentId)) { "Agent has no workspace." }
    }

    private fun JdbcTransaction.latestSettings(): KodexAgentSettings? = latestSettingsFor(sqlAgentId)

    /**
     * Compare the workspace used for daemon validation, and patch only cwd in the latest settings.
     * For roots, the settings snapshot and catalog environment change in the same transaction.
     * Call through the live AgentState's write boundary when an owner is resident.
     */
    public suspend fun compareAndSetWorkspace(
        expected: PostgresAgentWorkspace,
        updated: PostgresAgentWorkspace,
        timestamp: Instant,
    ): Boolean {
        require(updated.environmentId.isNotBlank() && updated.cwd.isNotBlank())
        var matched = false
        writeTimeline(setOf(AgentCommitType.SettingsSnapshot)) { locked ->
            require(locked.isRoot || expected.environmentId == updated.environmentId) {
                "Only a root Agent can change its Session environment."
            }
            val group = SessionsTable
                .select(SessionsTable.environmentId)
                .where { SessionsTable.rootAgentId eq locked.rootAgentId.value }
                .forUpdate()
                .single()
            val tail = tailUnsafe()
            val settings = checkNotNull(latestSettings()) { "Agent has no settings." }
            val currentEnv = settings.environmentId.ifBlank { group[SessionsTable.environmentId] }
            matched = currentEnv == expected.environmentId && settings.cwd == expected.cwd
            if (!matched || updated == expected) {
                return@writeTimeline WriteOutcome(TimelineState(tail, locked.cacheNonce), false, false)
            }
            check(tail < Int.MAX_VALUE) { "Agent storage index is exhausted." }
            val index = tail + 1
            val nextSettings = settings.copy(environmentId = updated.environmentId, cwd = updated.cwd)
            insertEncodedCommits(
                index,
                timestamp,
                listOf(nextSettings.commitType.wireName to nextSettings.encodePayloadJson(OpenAiJsonCodec)),
            )
            if (locked.isRoot) appendSessionCatalog(sqlAgentId, index, timestamp, nextSettings, updated.environmentId)
            WriteOutcome(TimelineState(index, locked.cacheNonce), true, locked.isRoot)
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
        validateCommitBatch(commits)
        val sorted = commits.sortedBy { it.commitType.ordinal }
        val encoded = sorted.map { commit ->
            commit.commitType.wireName to commit.encodePayloadJson(OpenAiJsonCodec)
        }
        val settings = sorted.filterIsInstance<KodexAgentSettings>().singleOrNull()
        val unstableSnapshot = sorted.filterIsInstance<UnstableSnapshot>().singleOrNull()
        return writeTimeline(onHistoryChanged?.let { sorted.mapTo(mutableSetOf()) { it.commitType } }) { locked ->
            val actualLatestIndex = tailUnsafe()
            check(actualLatestIndex < Int.MAX_VALUE) { "Agent storage index is exhausted." }
            val nextIndex = actualLatestIndex + 1
            insertEncodedCommits(nextIndex, timestamp, encoded)
            if (unstableSnapshot != null) {
                syncAwaitDeadlineFromSnapshot(agentId, nextIndex, unstableSnapshot)
            }
            if (locked.isRoot) {
                appendSessionCatalog(sqlAgentId, nextIndex, timestamp, settings)
            }
            WriteOutcome(
                state = TimelineState(latestIndex = nextIndex, nonce = locked.cacheNonce),
                timelineChanged = true,
                catalogChanged = locked.isRoot,
            )
        }.latestIndex
    }

    public override suspend fun commitIfAt(expected: StorageFrontier, commits: List<AgentCommit>): Int =
        commitIfAt(expected, commits, Clock.System.now())

    public override suspend fun commitIfAt(
        expected: StorageFrontier,
        commits: List<AgentCommit>,
        timestamp: Instant,
    ): Int {
        validateCommitBatch(commits)
        val sorted = commits.sortedBy { it.commitType.ordinal }
        val encoded = sorted.map { commit ->
            commit.commitType.wireName to commit.encodePayloadJson(OpenAiJsonCodec)
        }
        val settings = sorted.filterIsInstance<KodexAgentSettings>().singleOrNull()
        val unstableSnapshot = sorted.filterIsInstance<UnstableSnapshot>().singleOrNull()
        return writeTimeline(onHistoryChanged?.let { sorted.mapTo(mutableSetOf()) { it.commitType } }) { locked ->
            val actualLatestIndex = tailUnsafe()
            val actual = StorageFrontier(epoch = locked.cacheNonce, latestIndex = actualLatestIndex)
            if (actual != expected) {
                throw StorageFrontierMismatchException(expected, actual)
            }
            check(actualLatestIndex < Int.MAX_VALUE) { "Agent storage index is exhausted." }
            val nextIndex = actualLatestIndex + 1
            insertEncodedCommits(nextIndex, timestamp, encoded)
            if (unstableSnapshot != null) {
                syncAwaitDeadlineFromSnapshot(agentId, nextIndex, unstableSnapshot)
            }
            if (locked.isRoot) {
                appendSessionCatalog(sqlAgentId, nextIndex, timestamp, settings)
            }
            WriteOutcome(
                state = TimelineState(latestIndex = nextIndex, nonce = locked.cacheNonce),
                timelineChanged = true,
                catalogChanged = locked.isRoot,
            )
        }.latestIndex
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
            if (locked.isRoot) {
                recomputeSessionCatalog(agentId)
            }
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
            val deleted = if (actualLatestIndex >= untilExclusive) {
                AgentCommitsTable.deleteWhere {
                    (agentId eq sqlAgentId) and (commitIndex greaterEq untilExclusive)
                }
            } else {
                0
            }
            val changed = deleted != 0
            AgentsTable.update({ AgentsTable.agentId eq sqlAgentId }) {
                it[cacheNonce] = cacheNonce + 1L
            }
            if (changed) {
                recomputeAwaitDeadline(agentId)
                if (locked.isRoot) {
                    recomputeSessionCatalog(agentId)
                }
            }
            val nextLatestIndex = if (!changed) {
                actualLatestIndex
            } else if (untilExclusive == 0) {
                -1
            } else {
                untilExclusive - 1
            }
            WriteOutcome(
                state = TimelineState(latestIndex = nextLatestIndex, nonce = locked.cacheNonce + 1L),
                timelineChanged = true,
                catalogChanged = changed && locked.isRoot,
            )
        }.nonce
    }
}

private fun JdbcTransaction.readAgentWorkspaceUnsafe(sqlAgentId: Int): PostgresAgentWorkspace? {
    val latest = latestSettingsFor(sqlAgentId)
    if (latest != null && latest.environmentId.isNotBlank()) {
        return PostgresAgentWorkspace(latest.environmentId, latest.cwd)
    }
    val row = AgentsTable
        .innerJoin(SessionsTable, { rootAgentId }, { rootAgentId })
        .select(AgentsTable.parentAgentId, SessionsTable.environmentId, SessionsTable.cwd)
        .where { AgentsTable.agentId eq sqlAgentId }
        .singleOrNull() ?: return null
    val cwd = latest?.cwd ?: row[SessionsTable.cwd]
    return cwd?.let { PostgresAgentWorkspace(row[SessionsTable.environmentId], it) }
}

private fun JdbcTransaction.latestSettingsFor(sqlAgentId: Int): KodexAgentSettings? =
    AgentCommitsTable
        .select(AgentCommitsTable.payloadJson)
        .where {
            (AgentCommitsTable.agentId eq sqlAgentId) and
                (AgentCommitsTable.type eq AgentCommitType.SettingsSnapshot.wireName)
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.let { AgentCommitType.SettingsSnapshot.decodePayloadJson(it[AgentCommitsTable.payloadJson]) as KodexAgentSettings }

public suspend fun readPostgresAgentWorkspace(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    agentId: AgentId,
): PostgresAgentWorkspace? = withContext(dispatcher) {
    database.transaction { readAgentWorkspaceUnsafe(agentId.value) }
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
