@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.UndeliveredAskUserAnswer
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
import org.jetbrains.exposed.v1.core.leftJoin
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Clock
import kotlin.time.Instant

private data class TimelineState(val latestIndex: Int, val nonce: Long)
private data class HistoryChange(val timeline: Boolean, val catalog: Boolean)
private data class LockedAgentRow(val cacheNonce: Long, val isRoot: Boolean)

private val MaxCommitIndexExpr = AgentCommitsTable.commitIndex.max()
private val CoalescedLatestIndexExpr = coalesce(MaxCommitIndexExpr, intLiteral(-1))
private val CountCommitIndexExpr = AgentCommitsTable.commitIndex.count()

public actual class PostgresAgentStorage actual constructor(
    private val database: PostgresDatabase,
    public actual override val agentId: AgentId,
    private val dispatcher: CoroutineDispatcher,
    private val requireAccess: () -> Unit,
    private val onHistoryChanged: ((Set<AgentCommitType>?) -> Unit)?,
    private val onSessionGroupsChanged: ((Map<SessionCatalogGroup, Boolean>) -> Unit)?,
) : MutableObservableKodexAgentStorage {
    init {
        require(agentId.value >= 0) { "Agent ID must be non-negative: $agentId" }
    }

    private val sqlAgentId: Int = agentId.value
    private val publishMutex = Mutex()
    private val initialState = database.transaction { readTimelineState() }
    private val observableTail = MutableStateFlow(initialState.latestIndex)
    private val observableNonce = MutableStateFlow(initialState.nonce)
    public actual override val latestIndexFlow: StateFlow<Int> = observableTail.asStateFlow()
    public actual override val cacheNonce: StateFlow<Long> = observableNonce.asStateFlow()

    private fun JdbcTransaction.readTimelineState(): TimelineState {
        val row = AgentsTable
            .leftJoin(AgentCommitsTable, { agentId }, { agentId })
            .select(CoalescedLatestIndexExpr, AgentsTable.cacheNonce)
            .where { AgentsTable.agentId eq sqlAgentId }
            .groupBy(AgentsTable.agentId, AgentsTable.cacheNonce)
            .single()
        return TimelineState(
            latestIndex = row[CoalescedLatestIndexExpr],
            nonce = row[AgentsTable.cacheNonce],
        )
    }

    private fun JdbcTransaction.lockAgentRow(): LockedAgentRow {
        val row = AgentsTable
            .select(AgentsTable.cacheNonce, AgentsTable.parentAgentId)
            .where { AgentsTable.agentId eq sqlAgentId }
            .forUpdate()
            .single()
        return LockedAgentRow(
            cacheNonce = row[AgentsTable.cacheNonce],
            isRoot = row[AgentsTable.parentAgentId] == null,
        )
    }

    private fun publishTimelineState(state: TimelineState) {
        observableNonce.value = state.nonce
        observableTail.value = state.latestIndex
    }

    public actual suspend fun refreshObservableState() {
        val state = read { readTimelineState() }
        publishMutex.withLock { publishTimelineState(state) }
    }

    private suspend fun <T> read(block: JdbcTransaction.() -> T): T {
        currentCoroutineContext().ensureActive()
        return withContext(dispatcher) {
            requireAccess()
            database.transaction(block)
        }
    }

    private suspend fun writeTimeline(
        changedTypes: Set<AgentCommitType>?,
        block: JdbcTransaction.(LockedAgentRow) -> HistoryChange,
    ): TimelineState {
        currentCoroutineContext().ensureActive()
        return publishMutex.withLock {
            withContext(NonCancellable) {
                withContext(dispatcher) {
                    requireAccess()
                    val (timeline, groups, changed) = database.transaction {
                        val locked = lockAgentRow()
                        val before = if (locked.isRoot) sessionCatalogGroup(agentId) else null
                        val (timelineChanged, catalogChanged) = block(locked)
                        val groups = if (catalogChanged && before != null) {
                            recordSessionGroupMutation(before, sessionCatalogGroup(agentId))
                        } else {
                            emptyMap()
                        }
                        Triple(readTimelineState(), groups, timelineChanged)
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

    public actual override suspend fun latestIndex(): Int = read { tailUnsafe() }

    public actual override suspend fun cacheNonce(): Long = read {
        AgentsTable
            .select(AgentsTable.cacheNonce)
            .where { AgentsTable.agentId eq sqlAgentId }
            .single()[AgentsTable.cacheNonce]
    }

    public actual override suspend fun currentFrontier(): StorageFrontier = read {
        val state = readTimelineState()
        StorageFrontier(epoch = state.nonce, latestIndex = state.latestIndex)
    }

    public actual override suspend fun listUndeliveredAskUserAnswers(): List<UndeliveredAskUserAnswer> = read {
        val snapshotJson = AgentCommitsTable
            .select(AgentCommitsTable.payloadJson)
            .where {
                (AgentCommitsTable.agentId eq sqlAgentId) and
                    (AgentCommitsTable.type eq AgentCommitType.AskUserSnapshot.wireName)
            }
            .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
            .limit(1)
            .singleOrNull()
            ?.get(AgentCommitsTable.payloadJson)
            ?: return@read emptyList()

        val snapshot = AgentCommitType.AskUserSnapshot.decodePayloadJson(snapshotJson, OpenAiJsonCodec) as AskUserSnapshot
        val answered = snapshot.entries.filter { it.answer != null }
        if (answered.isEmpty()) return@read emptyList()

        val deliveredAskIds = AgentCommitsTable
            .select(AgentCommitsTable.payloadJson)
            .where {
                (AgentCommitsTable.agentId eq sqlAgentId) and
                    (AgentCommitsTable.type eq AgentCommitType.EventAskUser.wireName)
            }
            .mapTo(HashSet()) { row ->
                val event = AgentCommitType.EventAskUser.decodePayloadJson(
                    row[AgentCommitsTable.payloadJson],
                    OpenAiJsonCodec,
                ) as StableAskUserEvent
                event.askId
            }

        answered
            .filter { it.askId !in deliveredAskIds }
            .map { UndeliveredAskUserAnswer(agentId = agentId, entry = it) }
    }

    public actual override suspend fun countCommitsIn(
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

    public actual override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> = read {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (limit == 0 || range.isEmpty() || types.isEmpty()) return@read emptyList()
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        val sqlLimit = boundedIndexScanLimit(limit, types)
        val rows = AgentCommitsTable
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
            .toList()
        decodeIndexedRows(rows).take(limit)
    }

    public actual override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> = read {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (limit == 0 || range.isEmpty() || types.isEmpty()) return@read emptyList()
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        val sqlLimit = boundedIndexScanLimit(limit, types)
        val rows = AgentCommitsTable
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
            .toList()
        decodeIndexedRows(rows).takeLast(limit)
    }

    public actual override suspend fun commit(commits: List<AgentCommit>): Int =
        commit(commits, Clock.System.now())

    public actual override suspend fun commit(commits: List<AgentCommit>, timestamp: Instant): Int {
        validateCommitBatch(commits)
        val sorted = commits.sortedBy { it.commitType.ordinal }
        val encoded = sorted.map { commit ->
            commit.commitType.wireName to commit.encodePayloadJson(OpenAiJsonCodec)
        }
        val settings = sorted.filterIsInstance<KodexAgentSettings>().singleOrNull()
        return writeTimeline(onHistoryChanged?.let { sorted.mapTo(mutableSetOf()) { it.commitType } }) { locked ->
            val nextIndex = tailUnsafe() + 1
            insertEncodedCommits(nextIndex, timestamp, encoded)
            if (locked.isRoot) {
                appendSessionCatalog(sqlAgentId, nextIndex, timestamp, settings)
            }
            HistoryChange(timeline = true, catalog = locked.isRoot)
        }.latestIndex
    }

    public actual override suspend fun commitIfAt(expected: StorageFrontier, commits: List<AgentCommit>): Int =
        commitIfAt(expected, commits, Clock.System.now())

    public actual override suspend fun commitIfAt(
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
        return writeTimeline(onHistoryChanged?.let { sorted.mapTo(mutableSetOf()) { it.commitType } }) { locked ->
            val actualLatestIndex = tailUnsafe()
            val actual = StorageFrontier(epoch = locked.cacheNonce, latestIndex = actualLatestIndex)
            if (actual != expected) {
                throw StorageFrontierMismatchException(expected, actual)
            }
            check(actualLatestIndex < Int.MAX_VALUE) { "Agent storage index is exhausted." }
            val nextIndex = actualLatestIndex + 1
            insertEncodedCommits(nextIndex, timestamp, encoded)
            if (locked.isRoot) {
                appendSessionCatalog(sqlAgentId, nextIndex, timestamp, settings)
            }
            HistoryChange(timeline = true, catalog = locked.isRoot)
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

    public actual override suspend fun revert(untilExclusive: Int) {
        require(untilExclusive >= 0) { "Revert boundary $untilExclusive must be non-negative." }
        writeTimeline(changedTypes = null) { locked ->
            val deleted = AgentCommitsTable.deleteWhere {
                (agentId eq sqlAgentId) and (commitIndex greaterEq untilExclusive)
            }
            val changed = deleted != 0
            if (changed) {
                AgentsTable.update({ AgentsTable.agentId eq sqlAgentId }) {
                    it[cacheNonce] = cacheNonce + 1L
                }
            }
            if (changed && locked.isRoot) {
                recomputeSessionCatalog(agentId)
            }
            HistoryChange(timeline = changed, catalog = changed && locked.isRoot)
        }
    }

    public actual override suspend fun revertIfAt(expectedEpoch: Long, untilExclusive: Int): Long {
        require(untilExclusive >= 0) { "Revert boundary $untilExclusive must be non-negative." }
        return writeTimeline(changedTypes = null) { locked ->
            val actualLatestIndex = tailUnsafe()
            if (locked.cacheNonce != expectedEpoch) {
                throw StorageFrontierMismatchException(
                    expected = StorageFrontier(epoch = expectedEpoch, latestIndex = actualLatestIndex),
                    actual = StorageFrontier(epoch = locked.cacheNonce, latestIndex = actualLatestIndex),
                )
            }
            val deleted = AgentCommitsTable.deleteWhere {
                (agentId eq sqlAgentId) and (commitIndex greaterEq untilExclusive)
            }
            val changed = deleted != 0
            AgentsTable.update({ AgentsTable.agentId eq sqlAgentId }) {
                it[cacheNonce] = cacheNonce + 1L
            }
            if (changed && locked.isRoot) {
                recomputeSessionCatalog(agentId)
            }
            HistoryChange(timeline = true, catalog = changed && locked.isRoot)
        }.nonce
    }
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

private fun decodeIndexedRows(rows: List<ResultRow>): List<IndexedAgentCommit> {
    if (rows.isEmpty()) return emptyList()
    return rows.map { row ->
        val index = row[AgentCommitsTable.commitIndex]
        val type = AgentCommitType.fromWireName(row[AgentCommitsTable.type])
        val createdAt = row[AgentCommitsTable.createdAt]
        IndexedAgentCommit(index, type.decodePayloadJson(row[AgentCommitsTable.payloadJson], OpenAiJsonCodec), createdAt)
    }.sortedWith(compareBy<IndexedAgentCommit> { it.index }.thenBy { it.commit.commitType.ordinal })
}
