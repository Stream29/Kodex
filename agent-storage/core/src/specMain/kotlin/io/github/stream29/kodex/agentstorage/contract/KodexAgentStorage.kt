package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitFamily
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Instant

/** Inclusive commit-index interval passed to [KodexAgentStorage.summarizeWorkIntervals]. */
@Serializable
public data class WorkIntervalRange(
    @SerialName("start_index")
    public val startIndex: Int,
    @SerialName("end_index")
    public val endIndex: Int,
) {
    init {
        require(startIndex >= 0 && endIndex >= startIndex) {
            "Invalid WorkIntervalRange: $startIndex..$endIndex."
        }
    }

    public fun toIntRange(): IntRange = startIndex..endIndex
}

/** Aggregated work-commit metadata for one [WorkIntervalRange] without decoding payloads. */
@Serializable
public data class WorkIntervalSummary(
    @SerialName("first_index")
    public val firstIndex: Int? = null,
    @SerialName("last_index")
    public val lastIndex: Int? = null,
    @SerialName("item_count")
    public val itemCount: Int = 0,
    @SerialName("last_created_at")
    public val lastCreatedAt: Instant? = null,
)

/**
 * Optimistic concurrency frontier for one agent's persisted commit log.
 *
 * [epoch] maps to the storage's monotonic `cacheNonce` (incremented on destructive reverts),
 * and [latestIndex] is the greatest persisted commit index (`-1` when empty).
 */
public data class StorageFrontier(
    public val epoch: Long,
    public val latestIndex: Int,
)

/**
 * Thrown when a conditional storage mutation (`commitIfAt` or `revertIfAt`) observes a durable
 * frontier different from [expected].
 */
public class StorageFrontierMismatchException(
    public val expected: StorageFrontier,
    public val actual: StorageFrontier,
    message: String = "Storage frontier mismatch: expected $expected, actual $actual.",
) : IllegalStateException(message)

/**
 * Persisted commit history for one agent thread.
 *
 * Exposes atomic index-level and type-filtered query primitives directly over
 * the unified commit history. Higher-level domain projections live in
 * `io.github.stream29.kodex.agentstorage.contract.ext`.
 */
public interface KodexAgentStorage {
    /**
     * Owning session/agent identifier when backed by a session repository, or `null`
     * for standalone storage instances not registered in a session repository.
     */
    public val agentId: AgentId?
        get() = null

    /** Returns the greatest state index stored in this storage, or `-1` when empty. */
    public suspend fun latestIndex(): Int

    /** Returns the current cache identity; appends preserve it and destructive reverts change it. */
    public suspend fun cacheNonce(): Long

    /**
     * Returns the current optimistic concurrency frontier `(cacheNonce, latestIndex)`.
     */
    public suspend fun currentFrontier(): StorageFrontier =
        StorageFrontier(epoch = cacheNonce(), latestIndex = latestIndex())

    /**
     * Returns the number of commits stored in [range] whose type is in [types],
     * without decoding commit payloads.
     */
    public suspend fun countCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType> = AgentCommitType.All,
    ): Int

    /**
     * Returns the earliest [limit] commits in [range] whose type is in [types],
     * ordered ascending by index and [AgentCommitType] ordinal.
     */
    public suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType> = AgentCommitType.All,
        limit: Int = Int.MAX_VALUE,
    ): List<IndexedAgentCommit>

    /**
     * Returns the latest [limit] commits in [range] whose type is in [types],
     * ordered ascending by index and [AgentCommitType] ordinal.
     */
    public suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType> = AgentCommitType.All,
        limit: Int = Int.MAX_VALUE,
    ): List<IndexedAgentCommit>

    /**
     * Summarizes [AgentCommitType.WorkTypes] commits across multiple [ranges] in one batch
     * without decoding work payloads, returning one [WorkIntervalSummary] per input range.
     */
    public suspend fun summarizeWorkIntervals(
        ranges: List<WorkIntervalRange>,
    ): List<WorkIntervalSummary> =
        ranges.map { range ->
            val intRange = range.toIntRange()
            val count = countCommitsIn(intRange, AgentCommitType.WorkTypes)
            if (count <= 0) {
                WorkIntervalSummary()
            } else {
                val firstWork = getFirstCommitsIn(intRange, AgentCommitType.WorkTypes, limit = 1).firstOrNull()
                val lastWork = if (count == 1) {
                    firstWork
                } else {
                    getLastCommitsIn(intRange, AgentCommitType.WorkTypes, limit = 1).lastOrNull()
                }
                if (firstWork == null || lastWork == null) {
                    WorkIntervalSummary()
                } else {
                    WorkIntervalSummary(
                        firstIndex = firstWork.index,
                        lastIndex = lastWork.index,
                        itemCount = count,
                        lastCreatedAt = lastWork.createdAt,
                    )
                }
            }
        }
}

/** Mutable form of [KodexAgentStorage]. */
public interface MutableKodexAgentStorage : KodexAgentStorage {
    /** Allocates the next state index (`latestIndex() + 1`) and atomically persists [commit]. */
    public suspend fun commit(commit: AgentCommit): Int =
        commit(listOf(commit), Clock.System.now())

    /** Allocates the next state index (`latestIndex() + 1`) and atomically persists [commit] with creation [timestamp]. */
    public suspend fun commit(
        commit: AgentCommit,
        timestamp: Instant,
    ): Int = commit(listOf(commit), timestamp)

    /**
     * Allocates the next state index (`latestIndex() + 1`) and atomically persists
     * all [commits] at that shared index with the current clock timestamp.
     */
    public suspend fun commit(commits: List<AgentCommit>): Int =
        commit(commits, Clock.System.now())

    /**
     * Allocates the next state index (`latestIndex() + 1`) and atomically persists
     * all [commits] at that shared index with creation [timestamp].
     */
    public suspend fun commit(
        commits: List<AgentCommit>,
        timestamp: Instant,
    ): Int

    /**
     * Removes every commit across all types at or after [untilExclusive].
     */
    public suspend fun revert(untilExclusive: Int)

    /**
     * Atomically persists [commits] at `expected.latestIndex + 1` with the current clock timestamp
     * only if the current durable frontier equals [expected].
     *
     * @throws StorageFrontierMismatchException if the current frontier does not match [expected].
     */
    public suspend fun commitIfAt(
        expected: StorageFrontier,
        commits: List<AgentCommit>,
    ): Int = commitIfAt(expected, commits, Clock.System.now())

    /**
     * Atomically persists [commits] at `expected.latestIndex + 1` with creation [timestamp]
     * only if the current durable frontier equals [expected].
     *
     * @throws StorageFrontierMismatchException if the current frontier does not match [expected].
     */
    public suspend fun commitIfAt(
        expected: StorageFrontier,
        commits: List<AgentCommit>,
        timestamp: Instant,
    ): Int {
        val actual = currentFrontier()
        if (actual != expected) {
            throw StorageFrontierMismatchException(expected, actual)
        }
        return commit(commits, timestamp)
    }

    /**
     * Atomically reverts every commit at or after [untilExclusive] only if the current durable
     * `cacheNonce` equals [expectedEpoch], returning the new incremented epoch (`expectedEpoch + 1`).
     *
     * @throws StorageFrontierMismatchException if the current epoch does not equal [expectedEpoch].
     */
    public suspend fun revertIfAt(expectedEpoch: Long, untilExclusive: Int): Long {
        val actual = currentFrontier()
        if (actual.epoch != expectedEpoch) {
            throw StorageFrontierMismatchException(
                expected = StorageFrontier(epoch = expectedEpoch, latestIndex = actual.latestIndex),
                actual = actual,
            )
        }
        revert(untilExclusive)
        return cacheNonce()
    }
}

/** Validates that [commits] is non-empty and contains at most one commit per timeline family. */
public fun validateCommitBatch(commits: List<AgentCommit>) {
    require(commits.isNotEmpty()) { "Commit batch must not be empty." }
    val seenFamilies = HashSet<AgentCommitFamily>(commits.size)
    for (commit in commits) {
        val family = commit.commitType.family
        require(seenFamilies.add(family)) {
            "Duplicate commit family '$family' in single commit batch: ${commits.map { it.commitType.wireName }}"
        }
    }
}

/**
 * Returns all commits stored in [range] whose type is in [types],
 * ordered ascending by index and [AgentCommitType] ordinal.
 */
public suspend fun KodexAgentStorage.getCommitsIn(
    range: IntRange,
    types: Set<AgentCommitType> = AgentCommitType.All,
): List<IndexedAgentCommit> = getFirstCommitsIn(range, types, limit = Int.MAX_VALUE)

/**
 * Returns the first [IndexedAgentCommit] stored at exact [index] whose type is in [types], or `null`.
 */
public suspend fun KodexAgentStorage.getCommitExact(
    index: Int,
    types: Set<AgentCommitType> = AgentCommitType.All,
): IndexedAgentCommit? {
    require(index >= 0) { "Index $index must be non-negative." }
    if (types.isEmpty()) return null
    return getFirstCommitsIn(index..index, types, limit = 1).firstOrNull()
}

/**
 * Returns the latest [IndexedAgentCommit] with index `<= [index]` matching [types], or `null`.
 */
public suspend fun KodexAgentStorage.getCommitAtOrBefore(
    index: Int,
    types: Set<AgentCommitType> = AgentCommitType.All,
): IndexedAgentCommit? {
    if (index < 0 || types.isEmpty()) return null
    return getLastCommitsIn(0..index, types, limit = 1).lastOrNull()
}

/**
 * Returns the earliest [IndexedAgentCommit] with index `>= [index]` matching [types], or `null`.
 */
public suspend fun KodexAgentStorage.getCommitAtOrAfter(
    index: Int,
    types: Set<AgentCommitType> = AgentCommitType.All,
): IndexedAgentCommit? {
    if (types.isEmpty()) return null
    val start = index.coerceAtLeast(0)
    return getFirstCommitsIn(start..Int.MAX_VALUE, types, limit = 1).firstOrNull()
}

public suspend fun KodexAgentStorage.getSettingsAtOrNull(index: Int): KodexAgentSettings? {
    require(index >= 0) { "Index $index must be non-negative." }
    return getCommitAtOrBefore(index, AgentCommitType.SettingsTypes)?.commit as? KodexAgentSettings
}

public suspend fun KodexAgentStorage.getSettingsAt(index: Int): KodexAgentSettings =
    requireNotNull(getSettingsAtOrNull(index)) { "No settings are visible at index $index." }

public suspend fun KodexAgentStorage.getLlmRequestMetaAtOrNull(index: Int): LlmRequestMeta? {
    require(index >= 0) { "Index $index must be non-negative." }
    return getCommitAtOrBefore(index, AgentCommitType.LlmRequestMetaTypes)?.commit as? LlmRequestMeta
}

public suspend fun KodexAgentStorage.getUnstableAtOrNull(index: Int): List<PendingRecord>? {
    require(index >= 0) { "Index $index must be non-negative." }
    return (getCommitAtOrBefore(index, AgentCommitType.UnstableTypes)?.commit as? UnstableSnapshot)?.events
}

public suspend fun KodexAgentStorage.getAskUsersAt(index: Int): List<AskUserEntry> {
    require(index >= 0) { "Index $index must be non-negative." }
    return (getCommitAtOrBefore(index, AgentCommitType.AskUserTypes)?.commit as? AskUserSnapshot)?.entries ?: emptyList()
}
