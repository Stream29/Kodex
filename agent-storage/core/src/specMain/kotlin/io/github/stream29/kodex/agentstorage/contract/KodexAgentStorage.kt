package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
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

/** Counts and bounds for the work and message commits in one [WorkIntervalRange]. */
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
    @SerialName("message_commit_count")
    public val messageCommitCount: Int = 0,
)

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

    /** Reads the revert clock and greatest commit index from the same storage snapshot. */
    public suspend fun currentHead(): TimelineHead

    /** Reads both durable clocks and the main-track position without acquiring or advancing a turn. */
    public suspend fun currentMainTrackFrontier(): MainTrackFrontier

    /**
     * Returns the durable turn clock that committed the current `Error` execution frontier,
     * or `null` when the frontier is not `Error` or when the error was backfilled, reverted,
     * forked, or re-exposed by orphan pending cleanup.
     */
    public suspend fun lastErrorTurnClock(): TurnClock? = null

    /** Reads the durable turn barrier (`turn_clock`, `stopped_through`, `active_lease_id`). */
    public suspend fun currentTurnBarrier(): TurnBarrierSnapshot {
        val turn = currentMainTrackFrontier().turnClock
        return TurnBarrierSnapshot(turnClock = turn, stoppedThrough = turn, activeLeaseId = null)
    }

    /** Returns the subset of [sourceEventIds] already persisted on the current retained timeline. */
    public suspend fun findCommittedSourceEventIds(
        sourceEventIds: Set<String>,
        expectedRevertClock: RevertClock? = null,
    ): Set<String> = emptySet()

    /** Whether the current retained timeline already records a [StableError] with [stopCommandId]. */
    public suspend fun hasStopErrorCommand(
        stopCommandId: String,
        expectedRevertClock: RevertClock? = null,
    ): Boolean = false

    /** Returns the greatest commit index, or `-1` when empty. */
    public suspend fun latestIndex(): Int = currentHead().headIndex

    /** Returns the cache identity. Use [currentHead] if the index is also needed. */
    public suspend fun cacheNonce(): Long = currentHead().revertClock.value

    /**
     * Returns the number of commits stored in [range] whose type is in [types],
     * without decoding commit payloads.
     *
     * If provided, [expectedRevertClock] must match in the same storage snapshot as the count,
     * including when no records match; otherwise throws [RevertClockMismatchException].
     */
    public suspend fun countCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType> = AgentCommitType.All,
        expectedRevertClock: RevertClock? = null,
    ): Int

    /**
     * Returns all matching records from the earliest [limit] distinct matching index groups
     * in [range]. Filters by [types] before choosing groups and orders results by `(index, ordinal)`.
     * The limit never truncates the matching records within a group.
     *
     * If provided, [expectedRevertClock] must match in the same storage snapshot as the read,
     * including when no records match; otherwise throws [RevertClockMismatchException].
     */
    public suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType> = AgentCommitType.All,
        limit: Int = Int.MAX_VALUE,
        expectedRevertClock: RevertClock? = null,
    ): List<IndexedAgentCommit>

    /**
     * Like [getFirstCommitsIn], but selects the latest [limit] matching index groups.
     * Records are still returned in ascending `(index, ordinal)` order.
     */
    public suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType> = AgentCommitType.All,
        limit: Int = Int.MAX_VALUE,
        expectedRevertClock: RevertClock? = null,
    ): List<IndexedAgentCommit>

    /**
     * Returns one summary per input range, in input order. The bounds and latest timestamp
     * cover all [AgentCommitType.WorkSpanTypes] records. [WorkIntervalSummary.itemCount] and
     * [WorkIntervalSummary.messageCommitCount] count records, not index groups.
     * Storage backends can override the default payload reads with a metadata-only batch query.
     */
    public suspend fun summarizeWorkIntervals(
        ranges: List<WorkIntervalRange>,
    ): List<WorkIntervalSummary> =
        ranges.map { range ->
            val span = getFirstCommitsIn(range.toIntRange(), AgentCommitType.WorkSpanTypes)
            WorkIntervalSummary(
                firstIndex = span.firstOrNull()?.index,
                lastIndex = span.lastOrNull()?.index,
                itemCount = span.count { it.commit.commitType in AgentCommitType.WorkTypes },
                lastCreatedAt = span.maxOfOrNull { it.createdAt },
                messageCommitCount = span.count { it.commit.commitType in AgentCommitType.MessageCommitTypes },
            )
        }
}

/** Mutable form of [KodexAgentStorage]. */
public interface MutableKodexAgentStorage : KodexAgentStorage {
    /**
     * Activates or idempotently re-reads the durable turn barrier and advances `turn_clock` when starting
     * a new turn.
     *
     * When [leaseId] is supplied:
     * - If the barrier is already active for [leaseId], idempotently returns the current head and frontier.
     * - Otherwise [expectedTurnClock] (when supplied) must equal the current `turn_clock`. If the
     *   previous turn is still unclosed, it may be sealed in-transaction only when [confirmedClosedLeaseId]
     *   matches the current `active_lease_id` (proving the prior lease already released cleanly).
     * - Any mismatch throws [TurnBarrierMismatchException].
     *
     * Only the initial state or an open standalone turn accepts a null lease for starting or writing.
     * Managed lease IDs must be nonblank and cannot use the reserved `unmanaged:` prefix.
     */
    public suspend fun beginTurn(
        leaseId: String? = null,
        expectedTurnClock: TurnClock? = null,
        confirmedClosedLeaseId: String? = null,
    ): Pair<TimelineHead, MainTrackFrontier>

    /**
     * Closes the durable turn barrier iff `turn_clock == turnClock && active_lease_id == leaseId && stopped_through < turn_clock`,
     * publishing `DynamicEventId.Stopped(agentId, turnClock)` in the same durable transaction where supported.
     */
    public suspend fun stopTurn(
        turnClock: TurnClock,
        leaseId: String,
    ): TurnStopResult = TurnStopResult(
        turnClock = turnClock,
        stoppedThrough = turnClock,
        transitioned = false,
        matchedLease = false,
    )

    /**
     * Persists [commits] at index `0` iff the timeline is empty, without starting a turn.
     * The supplied [expectedRevertClock] must still be current.
     *
     * @throws IllegalStateException if the timeline is not empty.
     * @throws RevertClockMismatchException if the timeline generation changed.
     */
    public suspend fun commitInitial(
        expectedRevertClock: RevertClock,
        commits: List<AgentCommit>,
        timestamp: Instant,
    )

    /**
     * Managed writes require the exact open [expectedLeaseId], including when [mainTrackIndex] is null.
     * Atomically checks the revert and turn clocks and, when supplied, [mainTrackIndex] and
     * [replayThrough], then appends [commits] at `actual.headIndex + 1`. Assign zero-based ordinals
     * in the supplied order. A batch containing a [AgentCommitType.MainTrackTypes] record advances
     * the main-track index. A write with `null` for [mainTrackIndex] still checks both clocks; use
     * [settlePendingIfAt] for parallel completions that must merge into the current pending snapshot.
     *
     * When [replayThrough] is non-null, [mainTrackIndex] must also be non-null and
     * `replayThrough >= mainTrackIndex`. Under the write lock, the commit is also rejected with
     * [MainTrackFrontierMismatchException] if any record in `(replayThrough, actual.headIndex]`
     * belongs to `AgentCommitType.CleanEventTypes intersect AgentCommitType.NonMainTrackTypes`
     * (such as [AgentCommitType.EventSubagentCreated]), protecting the read model window without
     * rejecting unrelated AskUser or message commits.
     *
     * @throws RevertClockMismatchException if the timeline generation changed.
     * @throws MainTrackFrontierMismatchException if the turn, supplied main-track index, or replay window drifted.
     */
    public suspend fun commitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit>,
        timestamp: Instant = Clock.System.now(),
        replayThrough: Int? = null,
        expectedLeaseId: String? = null,
        pendingDrafts: List<PendingToolDraft>? = null,
        sourceEventIds: Map<Int, String> = emptyMap(),
    ): Int

    /**
     * Checks both clocks and appends [pending] to the latest unstable snapshot under the write
     * lock at `actual.headIndex + 1`. A timed await's wakeup is enqueued atomically where supported.
     *
     * @throws RevertClockMismatchException if the timeline generation changed.
     * @throws MainTrackFrontierMismatchException if the turn changed.
     */
    public suspend fun addPendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String? = null,
    ): Int

    /**
     * Checks both clocks and removes exactly [pending] from the latest unstable snapshot under
     * the write lock. At `actual.headIndex + 1`, appends the updated snapshot, [completed] if
     * supplied, any settings change produced by [patchSettings], then [trailingCommits] in order.
     * Null [completed] is for an orphan record without a replayable tool result. The settings
     * patch follows the same rules as [patchSettingsIfAt].
     *
     * @throws PendingRecordMismatchException if the record no longer matches the snapshot.
     */
    public suspend fun settlePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        timestamp: Instant = Clock.System.now(),
        trailingCommits: List<AgentCommit> = emptyList(),
        expectedLeaseId: String? = null,
        sourceEventIds: Map<Int, String> = emptyMap(),
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)? = null,
    ): Int

    /**
     * Checks both clocks and replaces the exact [oldPending] record in the latest unstable
     * snapshot without changing the position of any pending record. Appends the updated
     * snapshot at `actual.headIndex + 1` and returns that index.
     *
     * @throws RevertClockMismatchException if the timeline generation changed.
     * @throws MainTrackFrontierMismatchException if the turn changed.
     * @throws PendingRecordMismatchException if [oldPending] is absent or no longer matches.
     */
    public suspend fun replacePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        oldPending: PendingRecord,
        newPending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String? = null,
    ): Int

    /**
     * Checks [expectedRevertClock] and, if supplied, [expectedTurnClock], then applies [transform]
     * to the latest settings under the write lock. The transform must not reenter storage or
     * change the execution binding (`cwd` and `runner.providerConfig`). Settings changes go
     * through [transform], not [trailingCommits].
     *
     * Appends the changed settings, if any, followed by [trailingCommits] at one new index.
     * Returns `null` without writing if the transform returns `null` or unchanged settings and
     * there are no trailing commits.
     *
     * @throws IllegalStateException if there is no settings snapshot to patch.
     * @throws IllegalArgumentException if the transform changes the execution binding or a trailing
     * commit is a settings snapshot.
     * @throws RevertClockMismatchException if the timeline generation changed.
     * @throws MainTrackFrontierMismatchException if the expected turn changed.
     */
    public suspend fun patchSettingsIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock? = null,
        trailingCommits: List<AgentCommit> = emptyList(),
        timestamp: Instant,
        expectedLeaseId: String? = null,
        transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Int?

    /**
     * Retains records through [commitIndex] (inclusive; `-1` leaves an empty timeline).
     * Atomically checks both durable clocks, advances the revert clock even when no records
     * are deleted, and returns the new head. Durable waiters invalidated by the revert are
     * cleared in the same transaction where applicable.
     *
     * @throws RevertClockMismatchException if the timeline generation changed.
     * @throws MainTrackFrontierMismatchException if the expected turn is no longer current.
     */
    public suspend fun revertTo(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        commitIndex: Int,
        expectedLeaseId: String? = null,
    ): TimelineHead

    /**
     * Atomically appends a message commit at `actual.headIndex + 1`, with ordinal `0`.
     * Does not advance the turn clock or main-track index.
     *
     * @throws RevertClockMismatchException if [expectedRevertClock] is supplied and no longer current.
     */
    public suspend fun appendMessageCommit(
        message: String,
        timestamp: Instant = Clock.System.now(),
        expectedRevertClock: RevertClock? = null,
    ): IndexedAgentCommit

    /** Atomically allocates an AskId and writes an AskUser snapshot without moving the main track. */
    public suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant = Clock.System.now(),
        deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
        expectedRevertClock: RevertClock? = null,
    ): AskUserEntry = createAskUser(questions, timestamp, deliveryMode, expectedRevertClock, source = null).entry

    /**
     * Atomically creates an ask or returns the current snapshot entry with the same non-null [source].
     * Replays do not allocate an AskId or recreate answer-delivery state. A null source always requests a new ask.
     */
    public suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
        source: AskUserSource?,
    ): AskUserCreation

    /**
     * Records a first answer in the parallel AskUser track, without moving the main track.
     * The snapshot read, answer validation and write are atomic.
     *
     * @throws AskUserEntryNotFound if [askId] does not exist.
     * @throws AskUserAlreadyAnswered if [askId] already has an answer.
     * @throws AskUserAlreadyCancelled if [askId] has been cancelled.
     */
    public suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
        timestamp: Instant = Clock.System.now(),
        expectedRevertClock: RevertClock? = null,
    ): AskUserEntry

    /**
     * Cancels one pending entry without moving the main track.
     * Returns `null` without appending if [askId] is absent or already closed.
     *
     * @throws RevertClockMismatchException if [expectedRevertClock] is supplied and no longer current.
     */
    public suspend fun cancelAskUser(
        askId: AskId,
        reason: AskUserCancellationReason,
        timestamp: Instant = Clock.System.now(),
        expectedRevertClock: RevertClock? = null,
    ): AskUserEntry?

    /**
     * Cancels all pending entries in one AskUser snapshot without moving the main track.
     * Returns the newly cancelled entries in snapshot order, or an empty list without appending.
     */
    public suspend fun cancelPendingAskUsers(
        reason: AskUserCancellationReason,
        timestamp: Instant = Clock.System.now(),
    ): List<AskUserEntry>
}

/** Thrown when answering a question absent from the current AskUser snapshot. */
/** The stored entry and whether this call performed its original creation. */
public data class AskUserCreation(public val entry: AskUserEntry, public val created: Boolean)

public class AskUserEntryNotFound(askId: AskId) : IllegalArgumentException("Unknown ask_user askId: $askId")

/** Thrown when answering a question that already has an answer. */
public class AskUserAlreadyAnswered(askId: AskId) : IllegalStateException("ask_user #$askId has already been answered.")

/** Thrown when answering a question that has been cancelled. */
public class AskUserAlreadyCancelled(askId: AskId) : IllegalStateException("ask_user #$askId has been cancelled.")

/** Thrown when creating an ask_user entry while asking the user is disabled for this agent. */
public class AskUserDisabledException(public val agentId: AgentId? = null) : IllegalStateException(
    agentId?.let { "Asking the user is disabled for agent ${it.value}." }
        ?: "Asking the user is disabled for this agent.",
)

/** An attempted replacement or settlement did not match a record in the latest pending snapshot. */
public class PendingRecordMismatchException : IllegalStateException("The pending record is no longer current.")

/** Validates a non-empty batch with at most one snapshot, checkpoint or continuation per role. */
public fun validateCommitBatch(commits: List<AgentCommit>) {
    require(commits.isNotEmpty()) { "Commit batch must not be empty." }
    val singletons = HashSet<AgentCommitType>()
    for (commit in commits) {
        val key = when (val type = commit.commitType) {
            AgentCommitType.SettingsSnapshot,
            AgentCommitType.SwitchHandoff,
            AgentCommitType.UnstableSnapshot,
            AgentCommitType.AskUserSnapshot,
            -> type

            in AgentCommitType.ContinuationTypes -> AgentCommitType.Continuation
            in AgentCommitType.CompactionCheckpointTypes -> AgentCommitType.CompactionReplay
            else -> continue
        }
        require(singletons.add(key)) {
            "More than one '${key.wireName}' role in the same commit batch."
        }
    }
}

/**
 * Returns all commits stored in [range] whose type is in [types],
 * ordered ascending by `(index, ordinal)`.
 */
public suspend fun KodexAgentStorage.getCommitsIn(
    range: IntRange,
    types: Set<AgentCommitType> = AgentCommitType.All,
    expectedRevertClock: RevertClock? = null,
): List<IndexedAgentCommit> =
    getFirstCommitsIn(range, types, expectedRevertClock = expectedRevertClock)

/**
 * Returns every matching record at [index], in ascending ordinal order.
 */
public suspend fun KodexAgentStorage.getCommitExact(
    index: Int,
    types: Set<AgentCommitType> = AgentCommitType.All,
    expectedRevertClock: RevertClock? = null,
): List<IndexedAgentCommit> {
    require(index >= 0) { "Index $index must be non-negative." }
    return getFirstCommitsIn(index..index, types, limit = 1, expectedRevertClock = expectedRevertClock)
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
