@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.inmemory

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.ControlCommandStorage
import io.github.stream29.kodex.agentstorage.contract.ControlSettlementWrite
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.StorageOwnerFence
import io.github.stream29.kodex.agentstorage.contract.requireExpectedEpoch
import io.github.stream29.kodex.agentstorage.contract.requireOwner
import io.github.stream29.kodex.agentstorage.contract.scopedOwnerFence
import io.github.stream29.kodex.agentstorage.contract.validateCommitBatch
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.canonicalIdentity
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

private class InMemoryTimeline(
    val rows: MutableList<InMemoryRow>,
    initialExecution: Pair<AgentCwd, AgentProviderConfig>? = null,
) {
    val mutex = Mutex()
    val nonce = MutableStateFlow(1L)
    val tail = MutableStateFlow(rows.lastOrNull()?.index ?: -1)
    var owner = StorageOwnerFence(0, null)
    val settlements = mutableMapOf<String, InMemorySettlement>()
    var execution = latestSettings()?.let { it.cwd to it.runner.providerConfig } ?: initialExecution

    fun latestSettings(): KodexAgentSettings? = rows.asReversed().firstNotNullOfOrNull {
        it.commits.filterIsInstance<KodexAgentSettings>().singleOrNull()
    }

    fun syncExecution(settings: KodexAgentSettings?) {
        if (settings != null) execution = settings.cwd to settings.runner.providerConfig
    }

    fun append(row: InMemoryRow) {
        rows.add(row)
        syncExecution(row.commits.filterIsInstance<KodexAgentSettings>().singleOrNull())
    }
}

private data class InMemorySettlement(val identity: String, val result: ControlResult, val createdAt: Instant)

/**
 * Process-local mutable storage for tests and transient agent sessions.
 */
@OptIn(ExperimentalUuidApi::class)
public actual class InMemoryKodexAgentStorage private constructor(
    private val timeline: InMemoryTimeline,
    public actual override val agentId: AgentId?,
    private val requireAccess: () -> Unit,
    private val onUnstableChanged: (IndexedAgentCommit?) -> Unit,
) : MutableObservableKodexAgentStorage, ControlCommandStorage {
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

    private suspend inline fun <T> write(block: () -> T): T {
        val owner = scopedOwnerFence()
        return access {
            owner?.let { timeline.owner.requireOwner(it) }
            block()
        }
    }

    public actual override suspend fun latestIndex(): Int = access { tailIndex() }

    public actual override suspend fun cacheNonce(): Long = access { timeline.nonce.value }

    public actual override suspend fun currentFrontier(): StorageFrontier = access {
        StorageFrontier(epoch = timeline.nonce.value, latestIndex = tailIndex())
    }

    private fun tailIndex(): Int = rowsByIndex.lastOrNull()?.index ?: -1

    public actual suspend fun getWorkspace(): AgentCwd = access { checkNotNull(timeline.execution).first }
    public actual suspend fun getExecutionBinding(): Pair<AgentCwd, AgentProviderConfig> =
        access { checkNotNull(timeline.execution) }

    public actual suspend fun compareAndSetWorkspace(expected: AgentCwd, updated: AgentCwd, timestamp: Instant): Boolean =
        write {
            val settings = checkNotNull(timeline.latestSettings()) { "Agent has no settings." }
            if (settings.cwd != expected) return@write false
            if (updated != expected) {
                check(tailIndex() < Int.MAX_VALUE) { "Agent storage index is exhausted." }
                val index = tailIndex() + 1
                timeline.append(InMemoryRow(index, listOf(settings.copy(cwd = updated)), timestamp))
                timeline.tail.value = index
            }
            true
        }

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
        return write {
            check(tailIndex() < Int.MAX_VALUE) { "Agent storage index is exhausted." }
            val nextIndex = tailIndex() + 1
            timeline.append(InMemoryRow(nextIndex, sorted, timestamp))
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
        return write {
            val actual = StorageFrontier(epoch = timeline.nonce.value, latestIndex = tailIndex())
            if (actual != expected) {
                throw StorageFrontierMismatchException(expected, actual)
            }
            check(tailIndex() < Int.MAX_VALUE) { "Agent storage index is exhausted." }
            val nextIndex = tailIndex() + 1
            timeline.append(InMemoryRow(nextIndex, sorted, timestamp))
            timeline.tail.value = nextIndex
            sorted.filterIsInstance<UnstableSnapshot>().singleOrNull()?.let {
                onUnstableChanged(IndexedAgentCommit(nextIndex, it, timestamp))
            }
            nextIndex
        }
    }

    public actual override suspend fun revert(untilExclusive: Int) {
        require(untilExclusive >= 0) { "Revert boundary $untilExclusive must be non-negative." }
        write {
            val start = rowPositionAtOrAfter(untilExclusive)
            val deleted = start < rowsByIndex.size
            if (!deleted) return@write
            check(timeline.nonce.value < Long.MAX_VALUE) { "Agent storage cache nonce is exhausted." }
            rowsByIndex.subList(start, rowsByIndex.size).clear()
            timeline.syncExecution(timeline.latestSettings())
            timeline.tail.value = tailIndex()
            timeline.nonce.value++
            val latest = rowsByIndex.asReversed().firstNotNullOfOrNull { row ->
                row.commits.filterIsInstance<UnstableSnapshot>().singleOrNull()
                    ?.let { IndexedAgentCommit(row.index, it, row.createdAt) }
            }
            onUnstableChanged(latest)
        }
    }

    public actual override suspend fun revertIfAt(expectedEpoch: Long, untilExclusive: Int): Long {
        require(untilExclusive >= 0) { "Revert boundary $untilExclusive must be non-negative." }
        return write {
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
                timeline.syncExecution(timeline.latestSettings())
            }
            val nextEpoch = currentEpoch + 1
            timeline.tail.value = tailIndex()
            timeline.nonce.value = nextEpoch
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

    public actual override suspend fun currentOwnerFence(): StorageOwnerFence = access { timeline.owner }

    public actual override suspend fun compareAndSetOwnerFence(
        expected: StorageOwnerFence,
        leaseId: TurnLeaseId?,
    ): StorageOwnerFence? = access {
        if (timeline.owner != expected) return@access null
        check(expected.revision < Long.MAX_VALUE) { "Storage owner revision is exhausted." }
        StorageOwnerFence(expected.revision + 1, leaseId).also { timeline.owner = it }
    }

    public actual override suspend fun getControlResult(commandId: String): ControlResult? =
        access { timeline.settlements[commandId]?.result }

    public actual override suspend fun getControlAdmission(command: TurnControl): ControlAdmission? {
        val identity = command.canonicalIdentity()
        return access {
            timeline.settlements[command.commandId]?.let {
                if (it.identity == identity) ControlAdmission.AlreadySettled(it.result) else ControlAdmission.PayloadConflict
            }
        }
    }

    public actual override suspend fun commitIfAt(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl,
        batches: List<List<AgentCommit>>,
        timestamp: Instant,
    ): ControlSettlementWrite = settle(expected, owner, command) { record ->
        command.requireExpectedEpoch(expected)
        require(command !is TurnControl.Revert)
        val sorted = batches.map { batch ->
            validateCommitBatch(batch)
            batch.sortedBy { it.commitType.ordinal }
        }
        check(expected.latestIndex.toLong() + sorted.size <= Int.MAX_VALUE) { "Agent storage index is exhausted." }
        var nextIndex = expected.latestIndex
        var lastUnstable: IndexedAgentCommit? = null
        for (batch in sorted) {
            nextIndex++
            timeline.append(InMemoryRow(nextIndex, batch, timestamp))
            batch.filterIsInstance<UnstableSnapshot>().singleOrNull()?.let {
                lastUnstable = IndexedAgentCommit(nextIndex, it, timestamp)
            }
        }
        val compacted = if (command is TurnControl.ReconfigureExecution) {
            batches.flatten().any { it.commitType in AgentCommitType.CompactionCheckpointTypes }
        } else null
        val result = record(ControlResult.Applied(expected.epoch, nextIndex, compacted))
        timeline.tail.value = nextIndex
        lastUnstable?.let(onUnstableChanged)
        result
    }

    public actual override suspend fun revertIfAt(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl.Revert,
    ): ControlSettlementWrite = settle(expected, owner, command) { record ->
        command.requireExpectedEpoch(expected)
        require(command.untilExclusive >= 0) { "Revert boundary must be non-negative." }
        check(expected.epoch < Long.MAX_VALUE) { "Agent storage cache nonce is exhausted." }
        val start = rowPositionAtOrAfter(command.untilExclusive)
        val deleted = start < rowsByIndex.size
        if (deleted) {
            rowsByIndex.subList(start, rowsByIndex.size).clear()
            timeline.syncExecution(timeline.latestSettings())
        }
        val index = tailIndex()
        val epoch = expected.epoch + 1
        val result = record(ControlResult.Applied(epoch, index))
        timeline.tail.value = index
        timeline.nonce.value = epoch
        if (deleted) {
            val latest = rowsByIndex.asReversed().firstNotNullOfOrNull { row ->
                row.commits.filterIsInstance<UnstableSnapshot>().singleOrNull()
                    ?.let { IndexedAgentCommit(row.index, it, row.createdAt) }
            }
            onUnstableChanged(latest)
        }
        result
    }

    public actual override suspend fun settleControl(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl,
        result: ControlResult,
    ): ControlSettlementWrite = settle(expected, owner, command) { record ->
        require(result !is ControlResult.Applied)
        record(result)
    }

    private suspend fun settle(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl,
        effect: ((ControlResult) -> ControlSettlementWrite.Recorded) -> ControlSettlementWrite.Recorded,
    ): ControlSettlementWrite {
        require(command.commandId.isNotBlank())
        val identity = command.canonicalIdentity()
        return access {
            timeline.settlements[command.commandId]?.let {
                return@access if (it.identity == identity) {
                    ControlSettlementWrite.Existing(it.result)
                } else {
                    ControlSettlementWrite.PayloadConflict
                }
            }
            timeline.owner.requireOwner(owner)
            val actual = StorageFrontier(timeline.nonce.value, tailIndex())
            if (expected != actual) throw StorageFrontierMismatchException(expected, actual)
            val createdAt = Clock.System.now()
            effect {
                timeline.settlements[command.commandId] = InMemorySettlement(identity, it, createdAt)
                ControlSettlementWrite.Recorded(it)
            }
        }
    }

    public actual companion object {
        /** Creates the uninitialized storage backing a freshly spawned AgentSession. */
        public actual fun empty(agentId: AgentId?): InMemoryKodexAgentStorage =
            InMemoryKodexAgentStorage(InMemoryTimeline(mutableListOf()), agentId, {}, {})

        public actual fun empty(agentId: AgentId?, cwd: AgentCwd, providerConfig: AgentProviderConfig): InMemoryKodexAgentStorage =
            InMemoryKodexAgentStorage(InMemoryTimeline(mutableListOf(), cwd to providerConfig), agentId, {}, {})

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
