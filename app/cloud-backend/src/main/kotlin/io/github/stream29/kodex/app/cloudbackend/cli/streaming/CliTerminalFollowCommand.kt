@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.EnvironmentTerminalStore
import io.github.stream29.kodex.app.cloudbackend.ReadTerminalResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCommandRegistry
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliJson
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliOption
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.cliUsage
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.rpc.models.ActiveTextMaxChunkBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalFollowChunk
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal val DefaultCliTerminalFollowSegmentLimit: Duration = 90.seconds

/**
 * Decoupled server-side port for `POST /cli` `terminal read --follow`.
 *
 * Streams logical byte offsets from a bounded head/tail terminal buffer, respecting UTF-8 code-point
 * boundaries and emitting [CliStreamFrame.Reconnect] with the latest committed `nextOffset` on
 * segment cut or graceful shutdown.
 */
internal interface CliTerminalFollowBackend {
    val segmentLimit: Duration get() = DefaultCliTerminalFollowSegmentLimit
    val draining: Deferred<Unit>? get() = null
    val timeSource: TimeSource get() = TimeSource.Monotonic

    /** Validates terminal existence and offset bounds before the HTTP SSE stream commits. */
    suspend fun validateFollow(ref: EnvironmentTerminalRef, offset: ULong)

    /** Produces incremental UTF-8-safe chunks starting from logical byte [offset] until terminal exit. */
    fun follow(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalFollowChunk>
}

internal fun terminalFollowResumeArgs(ref: EnvironmentTerminalRef, nextOffset: ULong): List<String> =
    listOf("terminal", "read", "--follow", "--offset", nextOffset.toString(), ref.value)

/** Registers the `--follow` / `-f` streaming variant onto `kodex terminal read`. */
internal fun CliCommandRegistry.registerCliTerminalFollowCommand(backend: CliTerminalFollowBackend) {
    require(backend.segmentLimit.isFinite() && backend.segmentLimit.isPositive()) {
        "Terminal follow segmentLimit must be finite and positive."
    }

    streaming(
        "terminal", "read",
        summary = "Non-destructively read or follow buffered output from an environment terminal.",
        usage = "<terminal-id>",
        options = listOf(
            CliOption(
                "--follow",
                description = "Stream incremental UTF-8 chunks via SSE until the terminal exits or disconnects.",
                aliases = listOf("-f"),
            ),
        ),
        whenFlag = "--follow",
    ) { args ->
        args.operands(1)
        val ref = parseStreamingTerminalRef(args.operand(0, "terminal-id"))
        if (args.option("--limit") != null) {
            cliUsage("--limit cannot be used with --follow.")
        }
        val startOffset = args.option("--offset")?.let {
            it.toULongOrNull() ?: cliUsage("Invalid --offset value.")
        } ?: 0uL

        if (backend.draining?.isCompleted == true) {
            rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        }
        backend.validateFollow(ref, startOffset)

        CliResult.Stream(
            flow {
                streamTerminalFollowSegment(backend, ref, startOffset) { frame -> emit(frame) }
            },
        )
    }
}

private sealed interface TerminalFollowStep {
    data class Chunk(val chunk: EnvironmentTerminalFollowChunk) : TerminalFollowStep
    data object Completed : TerminalFollowStep
    data object Reconnect : TerminalFollowStep
    data class Failed(val cause: Throwable) : TerminalFollowStep
}

private suspend fun streamTerminalFollowSegment(
    backend: CliTerminalFollowBackend,
    ref: EnvironmentTerminalRef,
    startOffset: ULong,
    emit: suspend (CliStreamFrame) -> Unit,
) {
    coroutineScope {
        // Rendezvous capacity ensures the producer never runs ahead of emitted SSE frames,
        // keeping `cursor` exact if a segment cut or drain triggers Reconnect.
        val chunks = produce(capacity = Channel.RENDEZVOUS) {
            backend.follow(ref, startOffset).collect { send(it) }
        }
        val started = backend.timeSource.markNow()
        var cursor = startOffset
        var terminated = false
        try {
            while (true) {
                val remaining = backend.segmentLimit - started.elapsedNow()
                val step = select<TerminalFollowStep> {
                    chunks.onReceiveCatching { result ->
                        when {
                            result.isSuccess -> TerminalFollowStep.Chunk(result.getOrThrow())
                            result.exceptionOrNull() != null -> TerminalFollowStep.Failed(result.exceptionOrNull()!!)
                            else -> TerminalFollowStep.Completed
                        }
                    }
                    backend.draining?.onAwait { TerminalFollowStep.Reconnect }
                    onTimeout(remaining.coerceAtLeast(Duration.ZERO)) { TerminalFollowStep.Reconnect }
                }
                when (step) {
                    is TerminalFollowStep.Chunk -> {
                        val chunk = step.chunk
                        val isTerminal = chunk.status != EnvironmentTerminalStatus.Running &&
                            chunk.nextOffset >= chunk.totalByteCount
                        cursor = maxOf(cursor, chunk.nextOffset)
                        if (chunk.text.isNotEmpty() || isTerminal) {
                            emit(
                                CliStreamFrame.Stdout(
                                    CliJson.encodeToString(EnvironmentTerminalFollowChunk.serializer(), chunk) + "\n",
                                ),
                            )
                        }
                        if (isTerminal) {
                            terminated = true
                            emit(CliStreamFrame.Exit(0))
                            break
                        }
                    }
                    TerminalFollowStep.Completed -> {
                        if (!terminated) emit(CliStreamFrame.Exit(0))
                        break
                    }
                    TerminalFollowStep.Reconnect -> {
                        emit(
                            CliStreamFrame.Reconnect(
                                resumeArgs = terminalFollowResumeArgs(ref, cursor),
                                remainingMs = null,
                            ),
                        )
                        break
                    }
                    is TerminalFollowStep.Failed -> {
                        when (val cause = step.cause) {
                            is CancellationException -> throw cause
                            is BusinessRejected -> {
                                emit(CliStreamFrame.Stderr("${cause.code.name}\n"))
                                emit(CliStreamFrame.Exit(1))
                            }
                            else -> {
                                emit(CliStreamFrame.Stderr("${BusinessErrorCode.INTERNAL.name}\n"))
                                emit(CliStreamFrame.Exit(1))
                            }
                        }
                        break
                    }
                }
            }
        } finally {
            chunks.cancel()
        }
    }
}

internal data class RenderedTerminalSlice(
    val offset: ULong,
    val nextOffset: ULong,
    val omittedByteCount: ULong,
    val text: String,
)

/**
 * Renders a [StdoutSlice] into valid UTF-8 text while preserving T08 head/tail omission gaps
 * and holding back incomplete trailing UTF-8 code points while the terminal is still running.
 *
 * Byte conservation invariant:
 * `nextOffset - offset == emittedHeadBytes + omittedByteCount + emittedTailBytes`.
 */
internal fun renderUtf8SafeTerminalSlice(
    slice: StdoutSlice,
    terminalRunning: Boolean,
): RenderedTerminalSlice {
    val canHoldIncompleteTail = terminalRunning && slice.nextOffset == slice.totalByteCount
    if (slice.omittedByteCount == 0uL) {
        val bytes = if (slice.tail.isEmpty()) slice.head else slice.head + slice.tail
        if (bytes.isEmpty()) {
            return RenderedTerminalSlice(
                offset = slice.offset,
                nextOffset = slice.nextOffset,
                omittedByteCount = 0uL,
                text = "",
            )
        }
        val leadSkip = skipLeadingContinuationBytes(bytes)
        val tailHold = if (canHoldIncompleteTail) incompleteTrailingUtf8Length(bytes, leadSkip) else 0
        val validEnd = (bytes.size - tailHold).coerceAtLeast(leadSkip)
        val text = if (validEnd > leadSkip) {
            bytes.decodeToString(startIndex = leadSkip, endIndex = validEnd, throwOnInvalidSequence = false)
        } else {
            ""
        }
        return RenderedTerminalSlice(
            offset = slice.offset + leadSkip.toULong(),
            nextOffset = slice.nextOffset - tailHold.toULong(),
            omittedByteCount = 0uL,
            text = text,
        )
    }

    val headLeadSkip = skipLeadingContinuationBytes(slice.head)
    val headTrailTrim = incompleteTrailingUtf8Length(slice.head, headLeadSkip)
    val headEnd = (slice.head.size - headTrailTrim).coerceAtLeast(headLeadSkip)
    val headText = if (headEnd > headLeadSkip) {
        slice.head.decodeToString(startIndex = headLeadSkip, endIndex = headEnd, throwOnInvalidSequence = false)
    } else {
        ""
    }

    val tailLeadSkip = skipLeadingContinuationBytes(slice.tail)
    val tailHold = if (canHoldIncompleteTail) incompleteTrailingUtf8Length(slice.tail, tailLeadSkip) else 0
    val tailEnd = (slice.tail.size - tailHold).coerceAtLeast(tailLeadSkip)
    val tailText = if (tailEnd > tailLeadSkip) {
        slice.tail.decodeToString(startIndex = tailLeadSkip, endIndex = tailEnd, throwOnInvalidSequence = false)
    } else {
        ""
    }

    val effectiveOmitted = slice.omittedByteCount + headTrailTrim.toULong() + tailLeadSkip.toULong()
    val rendered = buildString {
        append(headText)
        append("\n... ").append(effectiveOmitted).append(" bytes omitted ...\n")
        append(tailText)
    }
    return RenderedTerminalSlice(
        offset = slice.offset + headLeadSkip.toULong(),
        nextOffset = slice.nextOffset - tailHold.toULong(),
        omittedByteCount = effectiveOmitted,
        text = rendered,
    )
}

/**
 * Slice-driven terminal follower for any [StdoutSlice] source (such as in-memory or custom stores),
 * applying UTF-8 boundary holding, T08 omission markers, and clean exit draining.
 */
internal fun followTerminalSlices(
    ref: EnvironmentTerminalRef,
    startOffset: ULong,
    readSummary: suspend () -> EnvironmentTerminalSummary?,
    readSlice: suspend (offset: ULong, limit: UInt) -> ReadTerminalResult,
    withWakeups: suspend (suspend (ReceiveChannel<Unit>) -> Unit) -> Unit,
    chunkLimit: UInt = ActiveTextMaxChunkBytes.toUInt(),
): Flow<EnvironmentTerminalFollowChunk> = flow {
    withWakeups { wakeups ->
        var cursor = startOffset
        while (true) {
            val summary = readSummary() ?: rejectBusiness(BusinessErrorCode.SHELL_NOT_REGISTERED)
            val slice = when (val result = readSlice(cursor, chunkLimit)) {
                ReadTerminalResult.NotFound -> rejectBusiness(BusinessErrorCode.SHELL_NOT_REGISTERED)
                ReadTerminalResult.NotRetained -> rejectBusiness(BusinessErrorCode.OUTPUT_NOT_RETAINED)
                is ReadTerminalResult.OffsetOutOfRange -> rejectBusiness(BusinessErrorCode.OFFSET_OUT_OF_RANGE)
                is ReadTerminalResult.Chunk -> result.slice
            }
            val running = summary.status == EnvironmentTerminalStatus.Running
            val rendered = renderUtf8SafeTerminalSlice(slice, terminalRunning = running)
            val advanced = rendered.nextOffset > cursor
            val done = !running && rendered.nextOffset >= slice.totalByteCount
            if (advanced || rendered.text.isNotEmpty() || done) {
                emit(
                    EnvironmentTerminalFollowChunk(
                        ref = ref,
                        status = summary.status,
                        exitCode = summary.exitCode,
                        offset = rendered.offset,
                        nextOffset = rendered.nextOffset,
                        totalByteCount = slice.totalByteCount,
                        text = rendered.text,
                    ),
                )
                cursor = maxOf(cursor, rendered.nextOffset)
            }
            if (done) return@withWakeups
            // If bytes remain beyond an incomplete trailing UTF-8 sequence while running,
            // wait for the next push instead of spinning.
            if (advanced && cursor < slice.totalByteCount) continue
            val received = wakeups.receiveCatching()
            if (received.isClosed) {
                received.exceptionOrNull()?.let { throw it }
                return@withWakeups
            }
            while (wakeups.tryReceive().isSuccess) { /* coalesce bursts */ }
        }
    }
}

/** Production adapter bridging [EnvironmentTerminalStore] to [CliTerminalFollowBackend] for T20 wiring. */
internal fun EnvironmentTerminalStore.asCliTerminalFollowBackend(
    segmentLimit: Duration = DefaultCliTerminalFollowSegmentLimit,
    draining: Deferred<Unit>? = null,
    timeSource: TimeSource = TimeSource.Monotonic,
): CliTerminalFollowBackend = StoreCliTerminalFollowBackend(this, segmentLimit, draining, timeSource)

private class StoreCliTerminalFollowBackend(
    private val store: EnvironmentTerminalStore,
    override val segmentLimit: Duration,
    override val draining: Deferred<Unit>?,
    override val timeSource: TimeSource,
) : CliTerminalFollowBackend {
    override suspend fun validateFollow(ref: EnvironmentTerminalRef, offset: ULong) {
        when (store.readOutput(ref, offset, 0u)) {
            ReadTerminalResult.NotFound -> rejectBusiness(BusinessErrorCode.SHELL_NOT_REGISTERED)
            ReadTerminalResult.NotRetained -> rejectBusiness(BusinessErrorCode.OUTPUT_NOT_RETAINED)
            is ReadTerminalResult.OffsetOutOfRange -> rejectBusiness(BusinessErrorCode.OFFSET_OUT_OF_RANGE)
            is ReadTerminalResult.Chunk -> Unit
        }
    }

    override fun follow(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalFollowChunk> =
        store.followOutput(ref, offset)
}

private fun parseStreamingTerminalRef(raw: String): EnvironmentTerminalRef =
    runCatching { EnvironmentTerminalRef(raw) }
        .getOrElse { cliUsage("Invalid terminal-id '$raw': expected 128-bit base64url reference.") }

private fun isUtf8Continuation(byte: Byte): Boolean = (byte.toInt() and 0xC0) == 0x80

private fun skipLeadingContinuationBytes(bytes: ByteArray): Int {
    var index = 0
    val limit = minOf(bytes.size, 3)
    while (index < limit && isUtf8Continuation(bytes[index])) {
        index++
    }
    return index
}

/**
 * Returns the number of bytes (`0..3`) belonging to a valid-so-far incomplete UTF-8 code point
 * at the end of `bytes[startIndex until bytes.size]`. Invalid sequences return `0` so they are
 * decoded with replacement instead of stalling the stream.
 */
private fun incompleteTrailingUtf8Length(bytes: ByteArray, startIndex: Int): Int {
    if (bytes.size <= startIndex) return 0
    var index = bytes.size - 1
    val earliest = maxOf(startIndex, bytes.size - 4)
    while (index > earliest && isUtf8Continuation(bytes[index])) {
        index--
    }
    val lead = bytes[index].toInt() and 0xFF
    val expectedWidth = when (lead) {
        in 0xC2..0xDF -> 2
        in 0xE0..0xEF -> 3
        in 0xF0..0xF4 -> 4
        else -> return 0
    }
    val available = bytes.size - index
    if (available >= expectedWidth) return 0
    for (pos in (index + 1) until bytes.size) {
        if (!isUtf8Continuation(bytes[pos])) return 0
    }
    if (available >= 2) {
        val second = bytes[index + 1].toInt() and 0xFF
        val validSecond = when (lead) {
            0xE0 -> second in 0xA0..0xBF
            0xED -> second in 0x80..0x9F
            0xF0 -> second in 0x90..0xBF
            0xF4 -> second in 0x80..0x8F
            else -> true
        }
        if (!validSecond) return 0
    }
    return available
}
