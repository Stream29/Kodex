@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.server.streaming

import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.cli.server.core.*
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.terminal.ScriptRunService
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable

public fun CliHandlers.registerCliTerminalFollowCommand(terminals: ScriptRunService): Unit {
    suspend fun open(ref: ScriptRunRef, offset: ULong): CliResult.Stream {
        val stream = terminals.follow(ref, offset)
        return CliResult.Stream(stream.projectTerminalFollow(ref, offset))
    }
    resumeTerminal.register { cursor -> open(parseTerminalRef(cursor.terminalId), cursor.offset) }
    followTerminal.register { args ->
        val ref = parseTerminalRef(args.positionals.single())
        val startOffset = args.parseTerminalOffset()

        open(ref, startOffset)
    }
}

/** Text projection for the existing CLI JSON-lines output (not the G67 wire model). */
@Serializable
internal data class CliTerminalFollowLine(
    val ref: ScriptRunRef,
    val status: String,
    val exitCode: Int? = null,
    val offset: ULong,
    val nextOffset: ULong,
    val totalByteCount: ULong,
    val text: String,
)

private fun Flow<EnvironmentTerminalOutputFrame>.projectTerminalFollow(
    ref: ScriptRunRef,
    startOffset: ULong,
): Flow<CliStreamFrame> = flow<CliStreamFrame> {
    emit(CliStreamFrame.Cursor(CliResumeCursor.TerminalFollow(ref.value, startOffset)))
    // The store advances by raw bytes; the CLI cursor advances only through rendered code points.
    var pending: ByteArray? = null
    var checkpoint = startOffset
    var finished = false
    collect { frame ->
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
                finished = true
                emit(CliStreamFrame.TerminalResult(text, "", 0, CliResultKind.Raw))
            } else {
                emit(CliStreamFrame.TerminalOutput(text, rendered.nextOffset))
            }
        } else if (rendered.nextOffset > checkpoint) {
            emit(CliStreamFrame.TerminalOutput("", rendered.nextOffset))
        }
        checkpoint = rendered.nextOffset
    }
    if (!finished) {
        emit(CliStreamFrame.TerminalResult("", "${BusinessErrorCode.UNAVAILABLE.name}\n", 1, CliResultKind.Raw))
    }
}.catch { failure ->
    if (failure is CancellationException || failure !is Exception) throw failure
    val code = (failure.normalizeRejection() as? BusinessRejected)?.code ?: BusinessErrorCode.INTERNAL
    emit(CliStreamFrame.TerminalResult("", "${code.name}\n", 1, CliResultKind.Raw))
}

internal data class RenderedTerminalSlice(
    val offset: ULong,
    val nextOffset: ULong,
    val text: String,
    val pending: ByteArray? = null,
)

/**
 * Renders an already-aligned [StdoutSlice] into valid UTF-8 text while preserving T08 head/tail
 * omission gaps and holding back valid-so-far incomplete trailing UTF-8 code points while more
 * bytes can arrive.
 *
 * Byte conservation invariant:
 * `nextOffset - offset == decodedByteCount + slice.omittedByteCount`.
 */
internal fun renderUtf8SafeTerminalSlice(
    slice: StdoutSlice,
    terminalRunning: Boolean,
): RenderedTerminalSlice {
    val canHoldIncompleteTail = terminalRunning || slice.nextOffset < slice.totalByteCount
    val hasGap = slice.omittedByteCount > 0uL
    val trailingBytes = if (hasGap) {
        slice.tail
    } else if (slice.tail.isEmpty()) {
        slice.head
    } else {
        slice.head + slice.tail
    }
    val tailHold = if (canHoldIncompleteTail) incompleteTrailingUtf8Length(trailingBytes) else 0
    val tailEnd = trailingBytes.size - tailHold
    val trailingText = if (tailEnd > 0) {
        trailingBytes.decodeToString(startIndex = 0, endIndex = tailEnd, throwOnInvalidSequence = false)
    } else {
        ""
    }
    val text = if (hasGap) {
        buildString {
            if (slice.head.isNotEmpty()) {
                append(slice.head.decodeToString(throwOnInvalidSequence = false))
            }
            append("\n... ").append(slice.omittedByteCount).append(" bytes omitted ...\n")
            append(trailingText)
        }
    } else {
        trailingText
    }
    return RenderedTerminalSlice(
        offset = slice.offset,
        nextOffset = slice.nextOffset - tailHold.toULong(),
        text = text,
        pending = if (tailHold > 0) trailingBytes.copyOfRange(tailEnd, trailingBytes.size) else null,
    )
}

private fun isUtf8Continuation(byte: Byte): Boolean = (byte.toInt() and 0xC0) == 0x80

/**
 * Returns the number of bytes (`0..3`) belonging to a valid-so-far incomplete UTF-8 code point
 * at the end of `bytes`. Invalid sequences return `0` so they are decoded with replacement
 * instead of stalling the stream. The backward scan ensures every byte after `index` is a
 * continuation byte.
 */
private fun incompleteTrailingUtf8Length(bytes: ByteArray): Int {
    if (bytes.isEmpty()) return 0
    var index = bytes.size - 1
    val earliest = maxOf(0, bytes.size - 4)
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
