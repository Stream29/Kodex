package io.github.stream29.kodex.history.testing

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Instant

/** In-process history read fixture, with atomically appended index groups and fenced reads. */
internal class HistoryTestStorage(initial: KodexAgentSettings? = null) : KodexAgentStorage {
    private val mutex = Mutex()
    private val groups = mutableListOf<List<IndexedAgentCommit>>()
    val head = MutableStateFlow(TimelineHead(RevertClock(0), -1))
    val publishedCore = MutableStateFlow<AgentSnapshotResult?>(null)
    val projection = InMemoryHistoryProjectionPort(this, head, publishedCore = publishedCore)

    init {
        if (initial != null) append(listOf(initial), Clock.System.now())
    }

    private fun append(commits: List<AgentCommit>, timestamp: Instant): Int {
        val index = groups.size
        groups += commits.mapIndexed { ordinal, commit -> IndexedAgentCommit(index, commit, timestamp, ordinal) }
        publishHead()
        return index
    }

    private fun publishHead(clock: RevertClock = head.value.revertClock) {
        head.value = TimelineHead(clock, groups.lastIndex)
    }

    suspend fun initialize(settings: KodexAgentSettings) {
        mutex.withLock {
            if (groups.isEmpty()) append(listOf(settings), Clock.System.now())
        }
    }

    suspend fun commit(commit: AgentCommit, timestamp: Instant = Clock.System.now()): Int =
        commit(listOf(commit), timestamp)

    suspend fun commit(commits: List<AgentCommit>, timestamp: Instant = Clock.System.now()): Int =
        mutex.withLock { append(commits, timestamp) }

    suspend fun appendMessageCommit(
        message: String,
        timestamp: Instant = Clock.System.now(),
        expectedRevertClock: RevertClock? = null,
    ): IndexedAgentCommit = mutex.withLock {
        verify(expectedRevertClock)
        groups[append(listOf(StableMessageCommit(message)), timestamp)].single()
    }

    suspend fun revert(untilExclusive: Int) {
        mutex.withLock {
            if (untilExclusive <= groups.lastIndex) groups.subList(untilExclusive, groups.size).clear()
            publishHead(RevertClock(head.value.revertClock.value + 1))
        }
    }

    override suspend fun currentHead(): TimelineHead = mutex.withLock { head.value }

    override suspend fun currentMainTrackFrontier(): MainTrackFrontier =
        mutex.withLock {
            MainTrackFrontier(head.value.revertClock, TurnClock(0), groups.indexOfLast { group ->
                group.any { it.commit.commitType in AgentCommitType.MainTrackTypes }
            })
        }

    private fun verify(clock: RevertClock?) {
        if (clock != null && clock != head.value.revertClock) throw RevertClockMismatchException(clock, head.value.revertClock)
    }

    private fun bounded(range: IntRange): IntRange = maxOf(0, range.first)..minOf(groups.lastIndex, range.last)

    private fun read(range: IntRange, types: Set<AgentCommitType>, limit: Int, reverse: Boolean): List<IndexedAgentCommit> {
        val bounded = bounded(range)
        val indexes = if (reverse) bounded.reversed() else bounded
        val selected = indexes.asSequence().map { index -> groups[index].filter { it.commit.commitType in types } }
            .filter { it.isNotEmpty() }.take(limit).toList()
        return (if (reverse) selected.asReversed() else selected).flatten()
    }

    override suspend fun countCommitsIn(
        range: IntRange, types: Set<AgentCommitType>, expectedRevertClock: RevertClock?,
    ): Int = mutex.withLock { verify(expectedRevertClock); read(range, types, Int.MAX_VALUE, false).size }

    override suspend fun getFirstCommitsIn(
        range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = mutex.withLock { verify(expectedRevertClock); read(range, types, limit, false) }

    override suspend fun getLastCommitsIn(
        range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = mutex.withLock { verify(expectedRevertClock); read(range, types, limit, true) }

    override suspend fun summarizeWorkIntervals(ranges: List<WorkIntervalRange>): List<WorkIntervalSummary> =
        mutex.withLock {
            ranges.map { range ->
                val span = read(range.toIntRange(), AgentCommitType.WorkSpanTypes, Int.MAX_VALUE, false)
                WorkIntervalSummary(
                    firstIndex = span.firstOrNull()?.index,
                    lastIndex = span.lastOrNull()?.index,
                    itemCount = span.count { it.commit.commitType in AgentCommitType.WorkTypes },
                    lastCreatedAt = span.maxOfOrNull { it.createdAt },
                    messageCommitCount = span.count { it.commit.commitType in AgentCommitType.MessageCommitTypes },
                )
            }
        }
}
