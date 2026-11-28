@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.inmemory

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.UndeliveredAskUserAnswer
import io.github.stream29.kodex.agentstorage.contract.validateCommitBatch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private data class InMemoryRow(
    val index: Int,
    val commits: List<AgentCommit>,
    val createdAt: Instant,
)

private class InMemoryTimeline(val rows: MutableList<InMemoryRow>) {
    val mutex = Mutex()
    val nonce = MutableStateFlow(1L)
    val tail = MutableStateFlow(rows.lastOrNull()?.index ?: -1)
}

/**
 * Process-local mutable storage for tests and transient agent sessions.
 */
@OptIn(ExperimentalUuidApi::class)
public actual class InMemoryKodexAgentStorage private constructor(
    private val timeline: InMemoryTimeline,
    public actual override val agentId: AgentId?,
    private val requireAccess: () -> Unit,
    private val onUnstableChanged: (IndexedAgentCommit?) -> Unit,
) : MutableObservableKodexAgentStorage {
    private val rowsByIndex = timeline.rows
    public actual override val cacheNonce: StateFlow<Long> = timeline.nonce.asStateFlow()
    public actual override val latestIndexFlow: StateFlow<Int> = timeline.tail.asStateFlow()

    public actual constructor(
        initialSettings: KodexAgentSettings,
        agentId: AgentId?,
    ) : this(
        InMemoryTimeline(initialRows(initialSettings)),
        agentId,
        requireAccess = {},
        onUnstableChanged = {},
    )

    public actual fun withAccess(
        requireAccess: () -> Unit,
        onUnstableChanged: (IndexedAgentCommit?) -> Unit,
    ): InMemoryKodexAgentStorage = InMemoryKodexAgentStorage(
        timeline,
        agentId,
        requireAccess = { this.requireAccess(); requireAccess() },
        onUnstableChanged = { snapshot -> this.onUnstableChanged(snapshot); onUnstableChanged(snapshot) },
    )

    private suspend inline fun <T> access(block: () -> T): T {
        currentCoroutineContext().ensureActive()
        return timeline.mutex.withLock {
            requireAccess()
            block()
        }
    }

    public actual override suspend fun latestIndex(): Int = access { tailIndex() }

    public actual override suspend fun cacheNonce(): Long = access { timeline.nonce.value }

    public actual override suspend fun currentFrontier(): StorageFrontier = access {
        StorageFrontier(epoch = timeline.nonce.value, latestIndex = tailIndex())
    }

    public actual override suspend fun listUndeliveredAskUserAnswers(): List<UndeliveredAskUserAnswer> = access {
        val latestAskSnapshot = rowsByIndex.asReversed().firstNotNullOfOrNull { row ->
            row.commits.filterIsInstance<AskUserSnapshot>().singleOrNull()
        } ?: return@access emptyList()
        val answered = latestAskSnapshot.entries.filter { it.answer != null }
        if (answered.isEmpty()) return@access emptyList()
        val deliveredAskIds = HashSet<AskId>()
        for (row in rowsByIndex) {
            for (commit in row.commits) {
                if (commit is StableAskUserEvent) {
                    deliveredAskIds.add(commit.askId)
                }
            }
        }
        val ownerAgentId = agentId ?: AgentId(0)
        answered
            .filter { it.askId !in deliveredAskIds }
            .map { UndeliveredAskUserAnswer(agentId = ownerAgentId, entry = it) }
    }

    private fun tailIndex(): Int = rowsByIndex.lastOrNull()?.index ?: -1

    private fun rowPositionAtOrAfter(index: Int): Int = rowsByIndex.binarySearchBy(index) { it.index }.let {
        if (it < 0) -it - 1 else it
    }

    public actual override suspend fun countCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
    ): Int = access {
        if (range.isEmpty() || types.isEmpty()) return@access 0
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        var count = 0
        for (position in rowPositionAtOrAfter(range.first)..rowsByIndex.lastIndex) {
            val row = rowsByIndex[position]
            if (row.index > range.last) break
            for (commit in row.commits) {
                if (commit.commitType in types) {
                    count++
                }
            }
        }
        count
    }

    public actual override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> = access {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (limit == 0 || range.isEmpty() || types.isEmpty()) return@access emptyList()
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        buildList(minOf(limit, 64)) {
            for (position in rowPositionAtOrAfter(range.first)..rowsByIndex.lastIndex) {
                val row = rowsByIndex[position]
                if (row.index > range.last) break
                for (commit in row.commits) {
                    if (commit.commitType in types) {
                        add(IndexedAgentCommit(row.index, commit, row.createdAt))
                        if (size == limit) return@buildList
                    }
                }
            }
        }
    }

    public actual override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> = access {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (limit == 0 || range.isEmpty() || types.isEmpty()) return@access emptyList()
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        val afterLast = if (range.last == Int.MAX_VALUE) rowsByIndex.size else rowPositionAtOrAfter(range.last + 1)
        val reversed = ArrayList<IndexedAgentCommit>(minOf(limit, 64))
        outer@ for (position in (afterLast - 1) downTo 0) {
            val row = rowsByIndex[position]
            if (row.index < range.first) break
            val commitsAtIdx = row.commits
            for (i in commitsAtIdx.indices.reversed()) {
                val commit = commitsAtIdx[i]
                if (commit.commitType in types) {
                    reversed.add(IndexedAgentCommit(row.index, commit, row.createdAt))
                    if (reversed.size == limit) break@outer
                }
            }
        }
        reversed.asReversed()
    }

    public actual override suspend fun commit(commits: List<AgentCommit>): Int =
        commit(commits, Clock.System.now())

    public actual override suspend fun commit(commits: List<AgentCommit>, timestamp: Instant): Int {
        validateCommitBatch(commits)
        val sorted = commits.sortedBy { it.commitType.ordinal }
        return access {
            check(tailIndex() < Int.MAX_VALUE) { "Agent storage index is exhausted." }
            val nextIndex = tailIndex() + 1
            rowsByIndex.add(InMemoryRow(nextIndex, sorted, timestamp))
            timeline.tail.value = nextIndex
            sorted.filterIsInstance<UnstableSnapshot>().singleOrNull()?.let {
                onUnstableChanged(IndexedAgentCommit(nextIndex, it, timestamp))
            }
            nextIndex
        }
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
        return access {
            val actual = StorageFrontier(epoch = timeline.nonce.value, latestIndex = tailIndex())
            if (actual != expected) {
                throw StorageFrontierMismatchException(expected, actual)
            }
            check(tailIndex() < Int.MAX_VALUE) { "Agent storage index is exhausted." }
            val nextIndex = tailIndex() + 1
            rowsByIndex.add(InMemoryRow(nextIndex, sorted, timestamp))
            timeline.tail.value = nextIndex
            sorted.filterIsInstance<UnstableSnapshot>().singleOrNull()?.let {
                onUnstableChanged(IndexedAgentCommit(nextIndex, it, timestamp))
            }
            nextIndex
        }
    }

    public actual override suspend fun revert(untilExclusive: Int) {
        require(untilExclusive >= 0) { "Revert boundary $untilExclusive must be non-negative." }
        access {
            val start = rowPositionAtOrAfter(untilExclusive)
            val deleted = start < rowsByIndex.size
            if (!deleted) return@access
            check(timeline.nonce.value < Long.MAX_VALUE) { "Agent storage cache nonce is exhausted." }
            rowsByIndex.subList(start, rowsByIndex.size).clear()
            timeline.nonce.value++
            timeline.tail.value = tailIndex()
            val latest = rowsByIndex.asReversed().firstNotNullOfOrNull { row ->
                row.commits.filterIsInstance<UnstableSnapshot>().singleOrNull()
                    ?.let { IndexedAgentCommit(row.index, it, row.createdAt) }
            }
            onUnstableChanged(latest)
        }
    }

    public actual override suspend fun revertIfAt(expectedEpoch: Long, untilExclusive: Int): Long {
        require(untilExclusive >= 0) { "Revert boundary $untilExclusive must be non-negative." }
        return access {
            val currentEpoch = timeline.nonce.value
            val currentLatest = tailIndex()
            if (currentEpoch != expectedEpoch) {
                throw StorageFrontierMismatchException(
                    expected = StorageFrontier(epoch = expectedEpoch, latestIndex = currentLatest),
                    actual = StorageFrontier(epoch = currentEpoch, latestIndex = currentLatest),
                )
            }
            check(currentEpoch < Long.MAX_VALUE) { "Agent storage cache nonce is exhausted." }
            val start = rowPositionAtOrAfter(untilExclusive)
            val deleted = start < rowsByIndex.size
            if (deleted) {
                rowsByIndex.subList(start, rowsByIndex.size).clear()
            }
            val nextEpoch = currentEpoch + 1
            timeline.nonce.value = nextEpoch
            timeline.tail.value = tailIndex()
            if (deleted) {
                val latest = rowsByIndex.asReversed().firstNotNullOfOrNull { row ->
                    row.commits.filterIsInstance<UnstableSnapshot>().singleOrNull()
                        ?.let { IndexedAgentCommit(row.index, it, row.createdAt) }
                }
                onUnstableChanged(latest)
            }
            nextEpoch
        }
    }

    public actual companion object {
        /** Creates the uninitialized storage backing a freshly spawned AgentSession. */
        public actual fun empty(agentId: AgentId?): InMemoryKodexAgentStorage =
            InMemoryKodexAgentStorage(InMemoryTimeline(mutableListOf()), agentId, {}, {})

        public actual fun importCommits(agentId: AgentId?, commits: List<IndexedAgentCommit>): InMemoryKodexAgentStorage {
            val rows = commits.groupBy { it.index }.entries.sortedBy { it.key }.mapTo(mutableListOf()) { (index, group) ->
                require(index >= 0 && group.all { it.createdAt == group.first().createdAt })
                val values = group.map { it.commit }.sortedBy { it.commitType.ordinal }
                validateCommitBatch(values)
                InMemoryRow(index, values, group.first().createdAt)
            }
            return InMemoryKodexAgentStorage(InMemoryTimeline(rows), agentId, {}, {})
        }
    }
}

@OptIn(ExperimentalUuidApi::class)
private fun initialRows(initialSettings: KodexAgentSettings): MutableList<InMemoryRow> {
    val threadId = initialSettings.threadId.ifEmpty { Uuid.generateV7().toString() }
    val windowId = Uuid.generateV7().toString()
    val turnId = initialSettings.turnId.ifEmpty { Uuid.generateV7().toString() }
    val timestamp = Clock.System.now()
    val settings = initialSettings.copy(
        threadId = threadId,
        turnId = turnId,
        windowNumber = 0,
        firstWindowId = windowId,
        previousWindowId = null,
        windowId = windowId,
    )
    val commits = listOf<AgentCommit>(
        settings,
        LlmRequestMeta.Initialization(0L),
    ).sortedBy { it.commitType.ordinal }
    return mutableListOf(InMemoryRow(0, commits, timestamp))
}
