package io.github.stream29.kodex.utils.shellclient

import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlin.time.ComparableTimeMark

/** Fixed default output retention budget (`1 MiB`) for one [StdoutBuffer]. */
public const val StdoutBufferDefaultQuotaByteCount: Int = 1_024 * 1_024

/** Retained percentage of [StdoutBufferDefaultQuotaByteCount] for each of head and tail (`10%` head + `10%` tail). */
public const val StdoutBufferHeadTailRetentionPercent: Int = 10

/**
 * Non-destructively reads from a bounded byte stream produced by one process output channel.
 *
 * Logical stream offsets start at `0` and grow monotonically to [StdoutSlice.totalByteCount].
 * Implementations retain a bounded leading head `[0, headEnd)` and trailing tail
 * `[tailStart, totalByteCount)` when output exceeds the retention budget, omitting the middle
 * `[headEnd, tailStart)`. Multiple readers hold their own cursors independently without clearing
 * buffered bytes.
 */
public interface StdoutBuffer {
    /** Monotonic total number of source bytes appended to this stream so far. */
    public val totalByteCount: StateFlow<ULong>

    /**
     * Non-destructively reads at most [limit] retained source bytes starting at logical stream byte
     * [offset] from one coherent buffer snapshot, without waiting for future output or consuming bytes.
     *
     * Range semantics on the captured snapshot (`totalByteCount`):
     * - When `offset >= totalByteCount`, returns an empty slice anchored at
     *   `offset = totalByteCount, nextOffset = totalByteCount`.
     * - When `limit == 0u`, returns an empty slice anchored at `nextOffset = offset`.
     * - For every returned slice, `nextOffset - offset == head.size.toULong() + omittedByteCount + tail.size.toULong()`.
     * - When `offset` falls inside the omitted middle `[headEnd, tailStart)`, `head` is empty,
     *   `omittedByteCount = tailStart - offset`, and up to [limit] bytes are read from `tail`.
     * - Raw source bytes are sliced without splitting or decoding UTF-8 sequences.
     *
     * @throws kotlinx.coroutines.CancellationException when the caller or nonterminal owner is cancelled.
     */
    public suspend fun read(
        offset: ULong = 0uL,
        limit: UInt = UInt.MAX_VALUE,
    ): StdoutSlice

    /**
     * Monotonically advances the acknowledged output cursor to [offset] so output writers
     * blocked by acknowledgement backpressure can continue appending without evicting
     * unacknowledged bytes.
     *
     * Returns `false` without mutating state if [offset] exceeds the current total byte count.
     * When acknowledgement backpressure is disabled or has been released, returns `true` as a
     * no-op for any `offset <= currentTotalByteCount`.
     *
     * @throws kotlinx.coroutines.CancellationException when the caller or nonterminal owner is cancelled,
     * or when the buffer has been aborted.
     */
    public suspend fun acknowledgeOutput(offset: ULong): Boolean

    /**
     * Atomically checks whether `[offset, currentTotalByteCount)` is contiguously readable
     * without any omitted middle bytes, and if acknowledgement backpressure is still active,
     * rewinds the acknowledged cursor to [offset] so subsequent appends will not evict bytes
     * at or after [offset].
     *
     * Returns `false` without mutating state if [offset] falls in an omitted gap, falls in the
     * leading `head` after middle bytes have already been omitted, or exceeds the current total
     * byte count.
     *
     * @throws kotlinx.coroutines.CancellationException when the caller or nonterminal owner is cancelled,
     * or when the buffer has been aborted.
     */
    public suspend fun tryRewindAcknowledgedOutput(offset: ULong): Boolean

    /**
     * Permanently disables acknowledgement backpressure for this buffer and immediately wakes
     * all blocked output writers so the buffer falls back to bounded head/tail retention.
     *
     * Non-suspending and idempotent.
     */
    public fun releaseOutputBackpressure()
}

/**
 * Pull-only retention. May outlive the process, including after an I/O failure.
 * [read] remains a raw byte read; use [snapshot] for UTF-8 and terminal cursor semantics.
 */
public interface InteractiveStdout : StdoutBuffer {
    /** Frozen before exit publication. The first seal wins even when termination races exit. */
    public val seal: StateFlow<Seal?>

    /**
     * Attach one retention owner. The first finisher notifies it outside the byte lock before
     * publishing [seal]. A late attachment receives the frozen result immediately. The handler
     * must be non-blocking and non-throwing.
     */
    public fun onSeal(handler: (Seal) -> Unit)

    /** Detach only this exact handler. A notification already claimed by the finisher may still run. */
    public fun removeSealHandler(handler: (Seal) -> Unit)

    /** Captures bytes, logical length and seal under one lock. A null slice means offset > total. */
    public suspend fun snapshot(offset: ULong, limit: UInt): Snapshot

    /** Freeze before an explicit local kill. Does not itself close the process or claim an exit. */
    public fun freezeForTermination(): Seal

    public class Seal(
        public val totalByteCount: ULong,
        public val retainedByteCount: Int,
        public val incomplete: Boolean,
        public val sealedAt: ComparableTimeMark,
    )

    public class Snapshot(
        public val totalByteCount: ULong,
        public val slice: StdoutSlice?,
        public val seal: Seal?,
    )
}

/**
 * Pure transport DTO representing a non-destructive slice read from a [StdoutBuffer] over `[offset, nextOffset)`.
 *
 * [head] and [tail] contain only source bytes; when [omittedByteCount] is positive, that many
 * stream bytes were omitted between [head] and [tail] within `[offset, nextOffset)`.
 */
@Serializable
public data class StdoutSlice(
    public val head: ByteArray,
    public val tail: ByteArray,
    public val omittedByteCount: ULong,
    public val offset: ULong,
    public val nextOffset: ULong,
    public val totalByteCount: ULong,
) {
    override fun equals(other: Any?): Boolean =
        this === other ||
            other is StdoutSlice &&
            head.contentEquals(other.head) &&
            tail.contentEquals(other.tail) &&
            omittedByteCount == other.omittedByteCount &&
            offset == other.offset &&
            nextOffset == other.nextOffset &&
            totalByteCount == other.totalByteCount

    override fun hashCode(): Int {
        var result = head.contentHashCode()
        result = 31 * result + tail.contentHashCode()
        result = 31 * result + omittedByteCount.hashCode()
        result = 31 * result + offset.hashCode()
        result = 31 * result + nextOffset.hashCode()
        result = 31 * result + totalByteCount.hashCode()
        return result
    }
}

/** Source bytes retained in this slice, excluding any omission marker. */
public val StdoutSlice.retainedByteCount: ULong
    get() = head.size.toULong() + tail.size.toULong()

public val StdoutSlice.isEmpty: Boolean
    get() = retainedByteCount == 0uL && omittedByteCount == 0uL

/** Formats the retention-gap marker for a positive [omittedByteCount], or `null` when no bytes were omitted. */
public fun formatStdoutOmissionMarker(omittedByteCount: ULong): String? =
    if (omittedByteCount > 0uL) "\n... $omittedByteCount bytes omitted ...\n" else null

/** Renders the slice bytes, placing a textual omission marker between [StdoutSlice.head] and [StdoutSlice.tail] when needed. */
public fun StdoutSlice.renderedBytes(): ByteArray {
    val output = Buffer()
    output.write(head)
    formatStdoutOmissionMarker(omittedByteCount)?.let { marker ->
        output.write(marker.encodeToByteArray())
    }
    output.write(tail)
    return output.readByteArray()
}

/** Renders the slice text, decoding [StdoutSlice.head] directly when there is no omission gap or [StdoutSlice.tail]. */
public fun StdoutSlice.renderedText(): String =
    if (omittedByteCount == 0uL && tail.isEmpty()) {
        head.decodeToString()
    } else {
        renderedBytes().decodeToString()
    }
