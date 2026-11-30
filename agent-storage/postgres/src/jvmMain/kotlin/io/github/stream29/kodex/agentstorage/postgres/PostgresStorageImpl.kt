@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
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
import kotlin.time.Clock
import kotlin.time.Instant

private data class TimelineState(val latestIndex: Int, val nonce: Long)
private data class HistoryChange(val timeline: Boolean, val catalog: Boolean)
private data class LockedAgentRow(val cacheNonce: Long, val isRoot: Boolean)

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
    private val initialState = database.withConnection { readTimelineState(it) }
    private val observableTail = MutableStateFlow(initialState.latestIndex)
    private val observableNonce = MutableStateFlow(initialState.nonce)
    public actual override val latestIndexFlow: StateFlow<Int> = observableTail.asStateFlow()
    public actual override val cacheNonce: StateFlow<Long> = observableNonce.asStateFlow()

    private fun readTimelineState(session: PostgresSqlSession): TimelineState {
        val row = session.query(
            """
            SELECT (SELECT coalesce(max(commit_index), -1) FROM agent_commits WHERE agent_id = agents.agent_id), cache_nonce
            FROM agents
            WHERE agent_id = ?
            """.trimIndent(),
            listOf(sqlAgentId),
        ).single()
        return TimelineState((row[0] as Number).toInt(), (row[1] as Number).toLong())
    }

    private fun lockAgentRow(session: PostgresSqlSession): LockedAgentRow {
        val row = session.query(
            "SELECT cache_nonce, parent_agent_id FROM agents WHERE agent_id = ? FOR UPDATE",
            listOf(sqlAgentId),
        ).single()
        return LockedAgentRow(
            cacheNonce = (row[0] as Number).toLong(),
            isRoot = row[1] == null,
        )
    }

    private fun publishTimelineState(state: TimelineState) {
        observableNonce.value = state.nonce
        observableTail.value = state.latestIndex
    }

    public actual suspend fun refreshObservableState() {
        val state = read { readTimelineState(it) }
        publishMutex.withLock { publishTimelineState(state) }
    }

    private suspend fun <T> read(block: (PostgresSqlSession) -> T): T {
        currentCoroutineContext().ensureActive()
        return withContext(dispatcher) {
            requireAccess()
            database.withConnection(block)
        }
    }

    private suspend fun writeTimeline(
        changedTypes: Set<AgentCommitType>?,
        block: (PostgresSqlSession, LockedAgentRow) -> HistoryChange,
    ): TimelineState {
        currentCoroutineContext().ensureActive()
        return publishMutex.withLock {
            withContext(NonCancellable) {
                withContext(dispatcher) {
                    requireAccess()
                    val (timeline, groups, changed) = database.transaction { tx ->
                        val locked = lockAgentRow(tx)
                        val before = if (locked.isRoot) tx.sessionCatalogGroup(agentId) else null
                        val (timelineChanged, catalogChanged) = block(tx, locked)
                        val groups = if (catalogChanged && before != null) {
                            tx.recordSessionGroupMutation(before, tx.sessionCatalogGroup(agentId))
                        } else {
                            emptyMap()
                        }
                        Triple(readTimelineState(tx), groups, timelineChanged)
                    }
                    publishTimelineState(timeline)
                    if (groups.isNotEmpty()) onSessionGroupsChanged?.invoke(groups)
                    if (changed) onHistoryChanged?.invoke(changedTypes)
                    timeline
                }
            }
        }
    }

    private fun tailUnsafe(session: PostgresSqlSession): Int =
        session.query(
            "SELECT coalesce(max(commit_index), -1) FROM agent_commits WHERE agent_id = ?",
            listOf(sqlAgentId),
        ).firstOrNull()?.let { (it[0] as Number).toInt() } ?: -1

    public actual override suspend fun latestIndex(): Int = read { tailUnsafe(it) }

    public actual override suspend fun cacheNonce(): Long = read { session ->
        (session.query("SELECT cache_nonce FROM agents WHERE agent_id = ?", listOf(sqlAgentId)).single()[0] as Number).toLong()
    }

    public actual override suspend fun currentFrontier(): StorageFrontier = read { session ->
        val state = readTimelineState(session)
        StorageFrontier(epoch = state.nonce, latestIndex = state.latestIndex)
    }

    public actual override suspend fun listUndeliveredAskUserAnswers(): List<UndeliveredAskUserAnswer> = read { session ->
        val rows = session.query(
            """
            WITH latest_snapshot AS (
                SELECT payload_json
                FROM agent_commits
                WHERE agent_id = ? AND type = ?
                ORDER BY commit_index DESC
                LIMIT 1
            ),
            answered_entries AS (
                SELECT
                    t.ord,
                    (t.elem->>'ask_id')::integer AS ask_id,
                    t.elem::text AS entry_json
                FROM latest_snapshot,
                LATERAL json_array_elements(payload_json::json) WITH ORDINALITY AS t(elem, ord)
                WHERE t.elem->'answer' IS NOT NULL
                  AND json_typeof(t.elem->'answer') <> 'null'
            )
            SELECT ae.entry_json
            FROM answered_entries AS ae
            WHERE NOT EXISTS (
                SELECT 1
                FROM agent_commits AS ev
                WHERE ev.agent_id = ?
                  AND ev.type = ?
                  AND (ev.payload_json::json->>'ask_id')::integer = ae.ask_id
            )
            ORDER BY ae.ord ASC
            """.trimIndent(),
            listOf(
                sqlAgentId,
                AgentCommitType.AskUserSnapshot.wireName,
                sqlAgentId,
                AgentCommitType.EventAskUser.wireName,
            ),
        )
        rows.map { row ->
            val entry = OpenAiJsonCodec.decodeFromString(AskUserEntry.serializer(), row[0] as String)
            UndeliveredAskUserAnswer(agentId = agentId, entry = entry)
        }
    }

    public actual override suspend fun countCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
    ): Int = read { session ->
        if (range.isEmpty() || types.isEmpty()) return@read 0
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        val (clause, params) = typeFilterClause(types)
        val rows = session.query(
            "SELECT count(*) FROM agent_commits WHERE agent_id = ? AND commit_index BETWEEN ? AND ?$clause",
            listOf(sqlAgentId, range.first, range.last) + params,
        )
        rows.firstOrNull()?.let { (it[0] as Number).toInt() } ?: 0
    }

    public actual override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> = read { session ->
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (limit == 0 || range.isEmpty() || types.isEmpty()) return@read emptyList()
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        val (clause, params) = typeFilterClause(types)
        val sqlLimit = boundedIndexScanLimit(limit, types)
        val rows = session.query(
            """
            SELECT commit_index, type, payload_json, created_at
            FROM agent_commits
            WHERE agent_id = ? AND commit_index BETWEEN ? AND ?$clause
            ORDER BY commit_index ASC, type ASC
            LIMIT ?
            """.trimIndent(),
            listOf(sqlAgentId, range.first, range.last) + params + listOf(sqlLimit),
        )
        decodeIndexedRows(rows).take(limit)
    }

    public actual override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> = read { session ->
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (limit == 0 || range.isEmpty() || types.isEmpty()) return@read emptyList()
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        val (clause, params) = typeFilterClause(types)
        val sqlLimit = boundedIndexScanLimit(limit, types)
        val rows = session.query(
            """
            SELECT commit_index, type, payload_json, created_at
            FROM agent_commits
            WHERE agent_id = ? AND commit_index BETWEEN ? AND ?$clause
            ORDER BY commit_index DESC, type DESC
            LIMIT ?
            """.trimIndent(),
            listOf(sqlAgentId, range.first, range.last) + params + listOf(sqlLimit),
        )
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
        return writeTimeline(onHistoryChanged?.let { sorted.mapTo(mutableSetOf()) { it.commitType } }) { tx, locked ->
            val nextIndex = tailUnsafe(tx) + 1
            for ((wireType, payloadJson) in encoded) {
                tx.execute(
                    """
                    INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json)
                    VALUES (?, ?, ?, ?, ?)
                    """.trimIndent(),
                    listOf(sqlAgentId, nextIndex, wireType, timestamp, payloadJson),
                )
            }
            if (locked.isRoot) {
                tx.appendSessionCatalog(sqlAgentId, nextIndex, timestamp, settings)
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
        return writeTimeline(onHistoryChanged?.let { sorted.mapTo(mutableSetOf()) { it.commitType } }) { tx, locked ->
            val actualLatestIndex = tailUnsafe(tx)
            val actual = StorageFrontier(epoch = locked.cacheNonce, latestIndex = actualLatestIndex)
            if (actual != expected) {
                throw StorageFrontierMismatchException(expected, actual)
            }
            check(actualLatestIndex < Int.MAX_VALUE) { "Agent storage index is exhausted." }
            val nextIndex = actualLatestIndex + 1
            for ((wireType, payloadJson) in encoded) {
                tx.execute(
                    """
                    INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json)
                    VALUES (?, ?, ?, ?, ?)
                    """.trimIndent(),
                    listOf(sqlAgentId, nextIndex, wireType, timestamp, payloadJson),
                )
            }
            if (locked.isRoot) {
                tx.appendSessionCatalog(sqlAgentId, nextIndex, timestamp, settings)
            }
            HistoryChange(timeline = true, catalog = locked.isRoot)
        }.latestIndex
    }

    public actual override suspend fun revert(untilExclusive: Int) {
        require(untilExclusive >= 0) { "Revert boundary $untilExclusive must be non-negative." }
        writeTimeline(changedTypes = null) { tx, locked ->
            val deleted = tx.execute(
                "DELETE FROM agent_commits WHERE agent_id = ? AND commit_index >= ?",
                listOf(sqlAgentId, untilExclusive),
            )
            val changed = deleted != 0
            if (changed) {
                tx.execute(
                    "UPDATE agents SET cache_nonce = cache_nonce + 1 WHERE agent_id = ?",
                    listOf(sqlAgentId),
                )
            }
            if (changed && locked.isRoot) {
                tx.recomputeSessionCatalog(agentId)
            }
            HistoryChange(timeline = changed, catalog = changed && locked.isRoot)
        }
    }

    public actual override suspend fun revertIfAt(expectedEpoch: Long, untilExclusive: Int): Long {
        require(untilExclusive >= 0) { "Revert boundary $untilExclusive must be non-negative." }
        return writeTimeline(changedTypes = null) { tx, locked ->
            val actualLatestIndex = tailUnsafe(tx)
            if (locked.cacheNonce != expectedEpoch) {
                throw StorageFrontierMismatchException(
                    expected = StorageFrontier(epoch = expectedEpoch, latestIndex = actualLatestIndex),
                    actual = StorageFrontier(epoch = locked.cacheNonce, latestIndex = actualLatestIndex),
                )
            }
            val deleted = tx.execute(
                "DELETE FROM agent_commits WHERE agent_id = ? AND commit_index >= ?",
                listOf(sqlAgentId, untilExclusive),
            )
            val changed = deleted != 0
            tx.execute(
                "UPDATE agents SET cache_nonce = cache_nonce + 1 WHERE agent_id = ?",
                listOf(sqlAgentId),
            )
            if (changed && locked.isRoot) {
                tx.recomputeSessionCatalog(agentId)
            }
            HistoryChange(timeline = true, catalog = changed && locked.isRoot)
        }.nonce
    }
}

private fun typeFilterClause(types: Set<AgentCommitType>): Pair<String, List<String>> {
    if (types.size == AgentCommitType.All.size) return "" to emptyList()
    val wireNames = types.map { it.wireName }
    return if (wireNames.size == 1) {
        " AND type = ?" to wireNames
    } else {
        " AND type IN (${wireNames.joinToString(",") { "?" }})" to wireNames
    }
}

private fun boundedIndexScanLimit(limit: Int, types: Set<AgentCommitType>): Int {
    val categoryCount = types.mapTo(mutableSetOf()) { it.family }.size.coerceAtLeast(1)
    return (limit.toLong() + (categoryCount - 1).toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

private fun decodeIndexedRows(rows: List<List<Any?>>): List<IndexedAgentCommit> {
    if (rows.isEmpty()) return emptyList()
    val decoded = rows.map { row ->
        val index = (row[0] as Number).toInt()
        val type = AgentCommitType.fromWireName(row[1] as String)
        val createdAt = (row.getOrNull(3) as? Instant) ?: Instant.DISTANT_PAST
        IndexedAgentCommit(index, type.decodePayloadJson(row[2] as String, OpenAiJsonCodec), createdAt)
    }
    return decoded.sortedWith(compareBy<IndexedAgentCommit> { it.index }.thenBy { it.commit.commitType.ordinal })
}
