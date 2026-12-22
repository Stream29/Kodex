package io.github.stream29.kodex.utils.shellclient

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Writable side of a [StdoutBuffer].
 *
 * Platform readers append owned byte arrays directly under the state mutex.
 * This type is internal so callers only depend on [StdoutBuffer].
 */
internal interface MutableStdoutBuffer : StdoutBuffer {
    suspend fun append(bytes: ByteArray)

    fun signalTerminal()

    fun abort(cause: Throwable)
}

/** Creates the internal writable side while exposing [StdoutBuffer] to readers. */
internal fun MutableStdoutBuffer(
    scope: CoroutineScope,
    quotaByteCount: Int = StdoutBufferDefaultQuotaByteCount,
    headTailRetentionPercent: Int = StdoutBufferHeadTailRetentionPercent,
    requireOutputAck: Boolean = false,
): MutableStdoutBuffer = MutableStdoutBufferImpl(
    scope = scope,
    quotaByteCount = quotaByteCount,
    headTailRetentionPercent = headTailRetentionPercent,
    requireOutputAck = requireOutputAck,
)

private class MutableStdoutBufferImpl(
    scope: CoroutineScope,
    quotaByteCount: Int,
    headTailRetentionPercent: Int,
    requireOutputAck: Boolean,
) : MutableStdoutBuffer {
    private val ownerJob: Job? = scope.coroutineContext[Job]
    private val stateMutex: Mutex = Mutex()
    private val retainedOutput: RetainedStdoutBytes = RetainedStdoutBytes(
        quotaByteCount = quotaByteCount,
        headTailRetentionPercent = headTailRetentionPercent,
    )
    private val terminal: MutableStateFlow<Boolean> = MutableStateFlow(false)
    private val abortCause: MutableStateFlow<CancellationException?> = MutableStateFlow(null)
    private val mutableTotalByteCount: MutableStateFlow<ULong> = MutableStateFlow(0uL)
    private val backpressureReleased: MutableStateFlow<Boolean> = MutableStateFlow(!requireOutputAck)
    private val backpressureEpoch: MutableStateFlow<Long> = MutableStateFlow(0L)
    private var ackedOffset: ULong = 0uL

    init {
        if (requireOutputAck) {
            require(retainedOutput.tailByteBudget > 0) {
                "requireOutputAck requires a positive tail byte budget."
            }
        }
        ownerJob?.invokeOnCompletion {
            backpressureEpoch.update { it + 1L }
        }
    }

    override val totalByteCount: StateFlow<ULong> = mutableTotalByteCount.asStateFlow()

    private suspend fun ensureAccessibleLocked() {
        abortCause.value?.let { throw it }
        if (ownerJob?.isActive == false && !terminal.value) {
            ownerJob.ensureActive()
        }
        currentCoroutineContext().ensureActive()
    }

    override suspend fun append(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        var cursor = 0
        while (cursor < bytes.size) {
            var epochSnapshot = 0L
            val publishedTotal: ULong? = stateMutex.withLock {
                ensureAccessibleLocked()
                epochSnapshot = backpressureEpoch.value
                val remaining = bytes.size - cursor
                val take = if (backpressureReleased.value) {
                    remaining
                } else {
                    val currentTotal = retainedOutput.currentTotalByteCount()
                    val ceiling = maxOf(retainedOutput.headByteBudget.toULong(), ackedOffset)
                        .saturatingPlus(retainedOutput.tailByteBudget.toULong())
                    if (currentTotal < ceiling) {
                        minOf(remaining.toULong(), ceiling - currentTotal).toInt()
                    } else {
                        0
                    }
                }
                if (take > 0) {
                    retainedOutput.append(bytes, offset = cursor, length = take)
                    cursor += take
                    retainedOutput.currentTotalByteCount()
                } else {
                    null
                }
            }
            if (publishedTotal != null) {
                mutableTotalByteCount.update { current -> maxOf(current, publishedTotal) }
            } else {
                backpressureEpoch.first {
                    it != epochSnapshot ||
                        backpressureReleased.value ||
                        abortCause.value != null ||
                        (ownerJob?.isActive == false && !terminal.value)
                }
            }
        }
    }

    override suspend fun read(offset: ULong, limit: UInt): StdoutSlice = stateMutex.withLock {
        ensureAccessibleLocked()
        retainedOutput.read(offset = offset, limit = limit)
    }

    override suspend fun acknowledgeOutput(offset: ULong): Boolean = stateMutex.withLock {
        ensureAccessibleLocked()
        if (offset > retainedOutput.currentTotalByteCount()) return@withLock false
        if (!backpressureReleased.value && offset > ackedOffset) {
            ackedOffset = offset
            backpressureEpoch.update { it + 1L }
        }
        true
    }

    override suspend fun tryRewindAcknowledgedOutput(offset: ULong): Boolean = stateMutex.withLock {
        ensureAccessibleLocked()
        val total = retainedOutput.currentTotalByteCount()
        val contiguousStart = retainedOutput.contiguousTailStart()
        if (offset < contiguousStart || offset > total) return@withLock false
        if (!backpressureReleased.value) {
            val previous = ackedOffset
            ackedOffset = offset
            if (offset > previous) {
                backpressureEpoch.update { it + 1L }
            }
        }
        true
    }

    override fun releaseOutputBackpressure() {
        if (backpressureReleased.compareAndSet(false, true)) {
            backpressureEpoch.update { it + 1L }
        }
    }

    override fun signalTerminal() {
        terminal.value = true
    }

    override fun abort(cause: Throwable) {
        val cancellation: CancellationException = cause.asStdoutBufferCancellation()
        if (!abortCause.compareAndSet(null, cancellation)) return
        signalTerminal()
        backpressureEpoch.update { it + 1L }
    }
}

private val EmptyByteArray: ByteArray = ByteArray(0)

/**
 * Non-destructive bounded stream retaining leading `head` (`headTailRetentionPercent` of [quotaByteCount])
 * and trailing `tail` (`headTailRetentionPercent` of [quotaByteCount]).
 */
internal class RetainedStdoutBytes(
    quotaByteCount: Int,
    headTailRetentionPercent: Int,
) {
    val headByteBudget: Int
    val tailByteBudget: Int
    private val tailRing: RingBytes
    private var headBuffer: ByteArray = EmptyByteArray
    private var headSize: Int = 0
    private var totalByteCount: ULong = 0uL

    init {
        require(quotaByteCount >= 0) { "quotaByteCount must not be negative." }
        require(headTailRetentionPercent in 0..50) {
            "headTailRetentionPercent must be in 0..50."
        }
        headByteBudget = ((quotaByteCount.toLong() * headTailRetentionPercent) / 100L).toInt()
        tailByteBudget = ((quotaByteCount.toLong() * headTailRetentionPercent) / 100L).toInt()
        tailRing = RingBytes(tailByteBudget)
    }

    fun currentTotalByteCount(): ULong = totalByteCount

    fun contiguousTailStart(): ULong {
        val headEnd = headSize.toULong()
        val tailStart = totalByteCount - tailRing.size.toULong()
        return if (headEnd < tailStart) tailStart else 0uL
    }

    fun append(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length) {
            "Invalid byte range: offset=$offset, length=$length, size=${bytes.size}."
        }
        if (length == 0) return

        val remainingHead = headByteBudget - headSize
        val headLength = minOf(remainingHead, length).coerceAtLeast(0)
        if (headLength > 0) {
            headBuffer = headBuffer.growIfNeeded(headSize + headLength, headByteBudget)
            bytes.copyInto(
                destination = headBuffer,
                destinationOffset = headSize,
                startIndex = offset,
                endIndex = offset + headLength,
            )
        }
        val tailLength = length - headLength
        if (tailLength > 0) {
            tailRing.append(bytes, offset = offset + headLength, length = tailLength)
        }
        // A failed tail allocation must leave the new head bytes outside the readable range.
        headSize += headLength
        totalByteCount = totalByteCount.saturatingPlus(length.toULong())
    }

    fun read(offset: ULong, limit: UInt): StdoutSlice {
        val total = totalByteCount
        if (offset >= total) {
            return StdoutSlice(
                head = EmptyByteArray,
                tail = EmptyByteArray,
                omittedByteCount = 0uL,
                offset = total,
                nextOffset = total,
                totalByteCount = total,
            )
        }
        if (limit == 0u) {
            return StdoutSlice(
                head = EmptyByteArray,
                tail = EmptyByteArray,
                omittedByteCount = 0uL,
                offset = offset,
                nextOffset = offset,
                totalByteCount = total,
            )
        }

        val headEnd = headSize.toULong()
        val tailSize = tailRing.size.toULong()
        val tailStart = total - tailSize

        var remaining = limit.toULong()
        var cursor = offset

        val headPart = if (cursor < headEnd) {
            val headTake = minOf(headEnd - cursor, remaining)
            val startIdx = cursor.toInt()
            val endIdx = (cursor + headTake).toInt()
            cursor += headTake
            remaining -= headTake
            headBuffer.copyOfRange(startIdx, endIdx)
        } else {
            EmptyByteArray
        }

        if (remaining == 0uL) {
            return StdoutSlice(
                head = headPart,
                tail = EmptyByteArray,
                omittedByteCount = 0uL,
                offset = offset,
                nextOffset = cursor,
                totalByteCount = total,
            )
        }

        val omitted = if (cursor < tailStart) {
            (tailStart - cursor).also { cursor = tailStart }
        } else {
            0uL
        }

        val tailAvailable = total - cursor
        val tailTake = minOf(tailAvailable, remaining)
        val tailPart = tailRing.slice(
            tailOffset = (cursor - tailStart).toInt(),
            length = tailTake.toInt(),
        )
        val nextOffset = cursor + tailTake

        if (omitted == 0uL) {
            val contiguous = when {
                headPart.isEmpty() -> tailPart
                tailPart.isEmpty() -> headPart
                else -> headPart + tailPart
            }
            return StdoutSlice(
                head = contiguous,
                tail = EmptyByteArray,
                omittedByteCount = 0uL,
                offset = offset,
                nextOffset = nextOffset,
                totalByteCount = total,
            )
        }

        return StdoutSlice(
            head = headPart,
            tail = tailPart,
            omittedByteCount = omitted,
            offset = offset,
            nextOffset = nextOffset,
            totalByteCount = total,
        )
    }
}

private fun ByteArray.growIfNeeded(required: Int, budget: Int): ByteArray {
    if (size >= required) return this
    return copyOf(maxOf(required, minOf(budget, maxOf(256, size * 2))))
}

private class RingBytes(
    private val capacity: Int,
) {
    private var buffer: ByteArray = EmptyByteArray
    private var start: Int = 0
    var size: Int = 0
        private set

    fun append(bytes: ByteArray, offset: Int, length: Int) {
        if (length <= 0 || capacity == 0) return
        val end = offset + length

        if (length >= capacity) {
            if (buffer.size < capacity) buffer = ByteArray(capacity)
            bytes.copyInto(
                destination = buffer,
                destinationOffset = 0,
                startIndex = end - capacity,
                endIndex = end,
            )
            start = 0
            size = capacity
            return
        }

        // Until the first eviction the retained bytes are contiguous at index zero.
        val combined = size + length
        buffer = buffer.growIfNeeded(minOf(capacity, combined), capacity)
        if (combined > capacity) {
            val dropped = combined - capacity
            start = (start + dropped) % capacity
            size -= dropped
        }

        val writePos = (start + size) % capacity
        val firstPart = minOf(length, capacity - writePos)
        bytes.copyInto(
            destination = buffer,
            destinationOffset = writePos,
            startIndex = offset,
            endIndex = offset + firstPart,
        )
        if (firstPart < length) {
            bytes.copyInto(
                destination = buffer,
                destinationOffset = 0,
                startIndex = offset + firstPart,
                endIndex = end,
            )
        }
        size += length
    }

    fun slice(tailOffset: Int, length: Int): ByteArray {
        if (length <= 0 || capacity == 0) return EmptyByteArray
        val out = ByteArray(length)
        val readPos = (start + tailOffset) % capacity
        val firstPart = minOf(length, capacity - readPos)
        buffer.copyInto(
            destination = out,
            destinationOffset = 0,
            startIndex = readPos,
            endIndex = readPos + firstPart,
        )
        if (firstPart < length) {
            buffer.copyInto(
                destination = out,
                destinationOffset = firstPart,
                startIndex = 0,
                endIndex = length - firstPart,
            )
        }
        return out
    }
}

private fun Throwable.asStdoutBufferCancellation(): CancellationException =
    this as? CancellationException
        ?: CancellationException(message ?: "Process output buffer was aborted.")

private fun ULong.saturatingPlus(other: ULong): ULong =
    if (this > ULong.MAX_VALUE - other) ULong.MAX_VALUE else this + other
