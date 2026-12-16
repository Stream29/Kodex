@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.EnvironmentTerminalStore
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliHandlers
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliJson
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.cliUsage
import io.github.stream29.kodex.app.cloudbackend.requireChunk
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable

/** Server-side port for `POST /cli` `terminal read --follow`. */
internal interface CliTerminalFollowBackend {
    /** Validates terminal existence and offset bounds before the HTTP SSE stream commits. */
    suspend fun validateFollow(ref: EnvironmentTerminalRef, offset: ULong)

    /** Produces incremental byte slices starting at logical [offset] until terminal exit. */
    fun follow(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame>
}

internal fun CliHandlers.registerCliTerminalFollowCommand(backend: CliTerminalFollowBackend) {
    suspend fun open(ref: EnvironmentTerminalRef, offset: ULong): CliResult.Stream {
        backend.validateFollow(ref, offset)
        return CliResult.Stream(backend.streamTerminalFollow(ref, offset))
    }
    resumeTerminal = { cursor -> open(parseStreamingTerminalRef(cursor.terminalId), cursor.offset) }
    followTerminal = { args ->
        args.operands(1)
        val ref = parseStreamingTerminalRef(args.operand(0, "terminal-id"))
        if (args.option("--limit") != null) {
            cliUsage("--limit cannot be used with --follow.")
        }
        val startOffset = args.option("--offset")?.let {
            it.toULongOrNull() ?: cliUsage("Invalid --offset value.")
        } ?: 0uL

        open(ref, startOffset)
    }
}

/** Text projection for the existing CLI JSON-lines output (not the G67 wire model). */
@Serializable
internal data class CliTerminalFollowLine(
    val ref: EnvironmentTerminalRef,
    val status: String,
    val exitCode: Int? = null,
    val offset: ULong,
    val nextOffset: ULong,
    val totalByteCount: ULong,
    val text: String,
)

private fun CliTerminalFollowBackend.streamTerminalFollow(
    ref: EnvironmentTerminalRef,
    startOffset: ULong,
): Flow<CliStreamFrame> = flow<CliStreamFrame> {
    emit(CliStreamFrame.Cursor(CliResumeCursor.TerminalFollow(ref.value, startOffset)))
    // The store advances by raw bytes; the CLI cursor advances only through rendered code points.
    var pending: ByteArray? = null
    var checkpoint = startOffset
    follow(ref, startOffset).collect { frame ->
        val slice = pending?.let { prefix ->
            frame.slice.copy(head = prefix + frame.slice.head, offset = frame.slice.offset - prefix.size.toULong())
        } ?: frame.slice
        val running = frame.lifecycle == TerminalLifecycle.Running
        val rendered = renderUtf8SafeTerminalSlice(slice, running)
        pending = rendered.pending
        val done = !running && rendered.nextOffset >= slice.totalByteCount
        if (rendered.text.isNotEmpty() || done) {
            val line = CliTerminalFollowLine(
                ref = frame.ref,
                status = when (frame.lifecycle) {
                    TerminalLifecycle.Running -> "running"
                    is TerminalLifecycle.Exited -> "exited"
                    TerminalLifecycle.Killed -> "killed"
                },
                exitCode = (frame.lifecycle as? TerminalLifecycle.Exited)?.exitCode,
                offset = rendered.offset,
                nextOffset = rendered.nextOffset,
                totalByteCount = slice.totalByteCount,
                text = rendered.text,
            )
            val text = CliJson.encodeToString(CliTerminalFollowLine.serializer(), line) + "\n"
            if (done) {
                emit(CliStreamFrame.TerminalResult(text, "", 0))
            } else {
                emit(CliStreamFrame.TerminalOutput(text, rendered.nextOffset))
            }
        } else if (rendered.nextOffset > checkpoint) {
            emit(CliStreamFrame.TerminalOutput("", rendered.nextOffset))
        }
        checkpoint = rendered.nextOffset
    }
}.catch { failure ->
    if (failure is CancellationException || failure !is Exception) throw failure
    val code = (failure as? BusinessRejected)?.code ?: BusinessErrorCode.INTERNAL
    emit(CliStreamFrame.TerminalResult("", "${code.name}\n", 1))
}

internal data class RenderedTerminalSlice(
    val offset: ULong,
    val nextOffset: ULong,
    val omittedByteCount: ULong,
    val text: String,
    val pending: ByteArray? = null,
)

/**
 * Renders a [StdoutSlice] into valid UTF-8 text while preserving T08 head/tail omission gaps
 * and holding back incomplete trailing UTF-8 code points while more bytes can arrive.
 *
 * Byte conservation invariant:
 * `nextOffset - offset == emittedHeadBytes + omittedByteCount + emittedTailBytes`.
 */
internal fun renderUtf8SafeTerminalSlice(
    slice: StdoutSlice,
    terminalRunning: Boolean,
): RenderedTerminalSlice {
    val canHoldIncompleteTail = terminalRunning || slice.nextOffset < slice.totalByteCount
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
            pending = if (tailHold > 0) bytes.copyOfRange(validEnd, bytes.size) else null,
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
        pending = if (tailHold > 0) slice.tail.copyOfRange(tailEnd, slice.tail.size) else null,
    )
}

/** Production adapter bridging [EnvironmentTerminalStore] to [CliTerminalFollowBackend] for T20 wiring. */
internal fun EnvironmentTerminalStore.asCliTerminalFollowBackend(): CliTerminalFollowBackend = object : CliTerminalFollowBackend {
    override suspend fun validateFollow(ref: EnvironmentTerminalRef, offset: ULong) {
        readOutput(ref, offset, 0u).requireChunk()
    }

    override fun follow(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame> =
        followOutput(ref, offset)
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
