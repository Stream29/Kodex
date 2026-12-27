package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Pure mathematical model tests for [TerminalOutputPullModels]:
 * retention boundary slicing, UTF-8 continuation/code-point alignment, byte conservation,
 * bounded Base64 codec round-trips, rejection of malformed/mismatched frames, and ticket redaction.
 */
class TerminalOutputPullModelsTest {
    private val quota = MaxTerminalOutputSnapshotBytes.toInt() // 262_144
    private val segmentBudget = quota / 10 // 26_214

    @Test
    fun constantsMatchContractBounds() {
        assertEquals(262_144u, MaxTerminalOutputSnapshotBytes)
        assertEquals(16_384u, TerminalOutputFollowChunkBytes)
        assertEquals(384 * 1024, MaxTerminalOutputPullEncodedBytes)
        assertEquals(5_000L, TerminalOutputPullTimeoutMillis)
        assertEquals(2_000L, TerminalOutputPullWaitMillis)
        assertEquals(32, MaxReplicaTerminalPullCalls)
        assertEquals(32, MaxReplicaTerminalPullExecutions)
        assertEquals(8, MaxConnectionTerminalPulls)
        assertEquals(8, MaxDaemonTerminalPulls)
    }

    @Test
    fun retentionModelSlicesAndRoundTripsAcrossBoundarySizes() {
        // Test contract sizes: 0, 209_715, 262_144, 262_145 bytes.
        for (size in listOf(0, 209_715, 262_144, 262_145)) {
            val stream = ByteArray(size) { i -> ('a'.code + (i % 26)).toByte() }
            val model = retainedModel(stream)
            val slice = sliceModel(model, offset = 0uL, limit = UInt.MAX_VALUE, running = false)
            assertConserved(slice, stream.size.toULong())
            assertEquals(0uL, slice.offset)
            assertEquals(stream.size.toULong(), slice.totalByteCount)
            assertEquals(stream.size.toULong(), slice.nextOffset)
            if (size <= quota) {
                assertEquals(0uL, slice.omittedByteCount)
                assertContentEquals(stream, slice.head + slice.tail)
            } else {
                assertTrue(slice.omittedByteCount > 0uL)
                assertTrue(slice.head.size <= segmentBudget)
                assertTrue(slice.tail.size <= segmentBudget)
                assertEquals(
                    size.toULong(),
                    slice.head.size.toULong() + slice.omittedByteCount + slice.tail.size.toULong(),
                )
            }
            val encoded = encodeTerminalOutputChunk(slice, sealed = true, sealIncomplete = false)
            assertTrue(encoded.headBase64.length + encoded.tailBase64.length <= MaxTerminalOutputPullEncodedBytes)
            val decoded = assertIs<DecodedTerminalOutputChunk.Chunk>(decodeTerminalOutputChunk(encoded))
            assertTrue(decoded.sealed)
            assertFalse(decoded.sealIncomplete)
            assertEquals(slice.offset, decoded.slice.offset)
            assertEquals(slice.nextOffset, decoded.slice.nextOffset)
            assertEquals(slice.omittedByteCount, decoded.slice.omittedByteCount)
            assertEquals(slice.totalByteCount, decoded.slice.totalByteCount)
            assertContentEquals(slice.head, decoded.slice.head)
            assertContentEquals(slice.tail, decoded.slice.tail)
        }
    }

    @Test
    fun utf8BoundariesTrailingIncompleteAndGapNavigationPreserveConservation() {
        // Multi-byte UTF-8: 2-byte ('é'), 3-byte ('中'), 4-byte ('😀'), followed by incomplete 3-byte lead.
        val complete = "é中😀".encodeToByteArray() // 2 + 3 + 4 = 9 bytes
        val incompleteLead = byteArrayOf(0xE4.toByte(), 0xB8.toByte()) // prefix of '中'
        val runningStream = complete + incompleteLead // 11 bytes
        val model = retainedModel(runningStream)

        // Running: holds back incomplete trailing 2 bytes.
        val runningSlice = sliceModel(model, offset = 0uL, limit = UInt.MAX_VALUE, running = true)
        assertConserved(runningSlice, 11uL)
        assertEquals(9uL, runningSlice.nextOffset)
        assertEquals(0uL, runningSlice.omittedByteCount)
        assertContentEquals(complete, runningSlice.head)
        assertRoundTrip(runningSlice, sealed = false, sealIncomplete = false)

        // Sealed: cannot complete trailing 2 bytes; counts them as omitted and drains to total.
        val sealedSlice = sliceModel(model, offset = 9uL, limit = 10u, running = false)
        assertConserved(sealedSlice, 11uL)
        assertEquals(9uL, sealedSlice.offset)
        assertEquals(11uL, sealedSlice.nextOffset)
        assertEquals(2uL, sealedSlice.omittedByteCount)
        assertEquals(0, sealedSlice.head.size)
        assertEquals(0, sealedSlice.tail.size)
        assertRoundTrip(sealedSlice, sealed = true, sealIncomplete = false)

        // Starting inside a 3-byte code point skips at most 2 continuation bytes (not counted as omission).
        val midCodepoint = sliceModel(model, offset = 3uL, limit = 4u, running = true) // inside '中' (bytes 2..4)
        assertConserved(midCodepoint, 11uL)
        assertEquals(5uL, midCodepoint.offset) // skipped bytes 3,4
        assertEquals(9uL, midCodepoint.nextOffset) // read 4-byte '😀'
        assertEquals(0uL, midCodepoint.omittedByteCount)
        assertRoundTrip(midCodepoint, sealed = false, sealIncomplete = false)

        // Short limit smaller than next code point returns empty slice without crossing or omitting.
        val tooShort = sliceModel(model, offset = 5uL, limit = 2u, running = true)
        assertConserved(tooShort, 11uL)
        assertEquals(5uL, tooShort.offset)
        assertEquals(5uL, tooShort.nextOffset)
        assertEquals(0uL, tooShort.omittedByteCount)
        assertRoundTrip(tooShort, sealed = false, sealIncomplete = false)

        // Zero limit and cursor at N yield empty valid slices.
        val zeroLimit = sliceModel(model, offset = 2uL, limit = 0u, running = true)
        assertConserved(zeroLimit, 11uL)
        assertEquals(2uL, zeroLimit.offset)
        assertEquals(2uL, zeroLimit.nextOffset)
        assertRoundTrip(zeroLimit, sealed = false, sealIncomplete = false)

        val atEnd = sliceModel(model, offset = 11uL, limit = 16u, running = true)
        assertConserved(atEnd, 11uL)
        assertEquals(11uL, atEnd.offset)
        assertEquals(11uL, atEnd.nextOffset)
        assertRoundTrip(atEnd, sealed = false, sealIncomplete = false)

        // Overflowed stream: head budget exhausted exactly without crossing gap; starting inside gap reports remainder only.
        val bigStream = ByteArray(quota + 1) { ('0'.code + (it % 10)).toByte() }
        val bigModel = retainedModel(bigStream)
        val exactHead = sliceModel(bigModel, offset = 0uL, limit = bigModel.head.size.toUInt(), running = false)
        assertConserved(exactHead, bigStream.size.toULong())
        assertEquals(0uL, exactHead.omittedByteCount)
        assertEquals(bigModel.head.size.toULong(), exactHead.nextOffset)
        assertRoundTrip(exactHead, sealed = true, sealIncomplete = false)

        val midGapStart = bigModel.head.size.toULong() + 100uL
        val fromGap = sliceModel(bigModel, offset = midGapStart, limit = 10u, running = false)
        assertConserved(fromGap, bigStream.size.toULong())
        assertEquals(midGapStart, fromGap.offset)
        assertEquals(bigModel.tailStart - midGapStart, fromGap.omittedByteCount)
        assertEquals(10, fromGap.tail.size)
        assertEquals(bigModel.tailStart + 10uL, fromGap.nextOffset)
        assertRoundTrip(fromGap, sealed = true, sealIncomplete = false)
    }

    @Test
    fun nonChunkStatusesAndMalformedPayloadsAreStrictlyValidated() {
        val notRetained = EnvironmentOperationResult.TerminalOutputChunk(status = TerminalOutputPullStatus.NotRetained)
        assertEquals(DecodedTerminalOutputChunk.NotRetained, decodeTerminalOutputChunk(notRetained))
        assertIs<DecodedTerminalOutputChunk.Invalid>(
            decodeTerminalOutputChunk(notRetained.copy(headBase64 = "AA==")),
        )
        assertIs<DecodedTerminalOutputChunk.Invalid>(
            decodeTerminalOutputChunk(notRetained.copy(tailBase64 = "AA==")),
        )

        val outOfRange = EnvironmentOperationResult.TerminalOutputChunk(
            status = TerminalOutputPullStatus.OffsetOutOfRange,
            totalByteCount = 123uL,
        )
        assertEquals(DecodedTerminalOutputChunk.OffsetOutOfRange(123uL), decodeTerminalOutputChunk(outOfRange))
        assertIs<DecodedTerminalOutputChunk.Invalid>(
            decodeTerminalOutputChunk(outOfRange.copy(headBase64 = "AA==")),
        )

        val validBase64 = Base64.encode(byteArrayOf(1, 2, 3))
        // Bad Base64
        assertIs<DecodedTerminalOutputChunk.Invalid>(
            decodeTerminalOutputChunk(
                EnvironmentOperationResult.TerminalOutputChunk(
                    status = TerminalOutputPullStatus.Chunk,
                    totalByteCount = 3uL,
                    offset = 0uL,
                    nextOffset = 3uL,
                    headBase64 = "!!!not-base64!!!",
                ),
            ),
        )
        // Violated conservation
        assertIs<DecodedTerminalOutputChunk.Invalid>(
            decodeTerminalOutputChunk(
                EnvironmentOperationResult.TerminalOutputChunk(
                    status = TerminalOutputPullStatus.Chunk,
                    totalByteCount = 10uL,
                    offset = 0uL,
                    nextOffset = 4uL,
                    omittedByteCount = 0uL,
                    headBase64 = validBase64,
                ),
            ),
        )
        // Out-of-bounds offsets
        assertIs<DecodedTerminalOutputChunk.Invalid>(
            decodeTerminalOutputChunk(
                EnvironmentOperationResult.TerminalOutputChunk(
                    status = TerminalOutputPullStatus.Chunk,
                    totalByteCount = 2uL,
                    offset = 0uL,
                    nextOffset = 3uL,
                    headBase64 = validBase64,
                ),
            ),
        )
        assertIs<DecodedTerminalOutputChunk.Invalid>(
            decodeTerminalOutputChunk(
                EnvironmentOperationResult.TerminalOutputChunk(
                    status = TerminalOutputPullStatus.Chunk,
                    totalByteCount = 5uL,
                    offset = 4uL,
                    nextOffset = 1uL,
                    headBase64 = validBase64,
                ),
            ),
        )
        // Raw > 256 KiB rejected on both encode and decode
        val oversizeRaw = ByteArray(quota + 1)
        assertFailsWith<IllegalArgumentException> {
            encodeTerminalOutputChunk(
                StdoutSlice(oversizeRaw, ByteArray(0), 0uL, 0uL, oversizeRaw.size.toULong(), oversizeRaw.size.toULong()),
                sealed = false,
                sealIncomplete = false,
            )
        }
        assertIs<DecodedTerminalOutputChunk.Invalid>(
            decodeTerminalOutputChunk(
                EnvironmentOperationResult.TerminalOutputChunk(
                    status = TerminalOutputPullStatus.Chunk,
                    totalByteCount = oversizeRaw.size.toULong(),
                    offset = 0uL,
                    nextOffset = oversizeRaw.size.toULong(),
                    headBase64 = Base64.encode(oversizeRaw),
                ),
            ),
        )
        // Encoded > 384 KiB rejected directly by TerminalOutputChunk constructor invariant
        assertFailsWith<IllegalArgumentException> {
            EnvironmentOperationResult.TerminalOutputChunk(
                status = TerminalOutputPullStatus.Chunk,
                totalByteCount = 0uL,
                offset = 0uL,
                nextOffset = 0uL,
                headBase64 = "A".repeat(MaxTerminalOutputPullEncodedBytes + 1),
            )
        }
    }

    @Test
    fun readTerminalOutputRoundTripsAndRedactsDispatchTicket() {
        val secret = "super-secret-ticket-9f8e7d"
        val op: EnvironmentOperation = EnvironmentOperation.ReadTerminalOutput(
            terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
            dispatchTicket = secret,
            offset = 42uL,
            limit = TerminalOutputFollowChunkBytes,
            observedTotal = 100uL,
        )
        assertFalse(secret in op.toString())
        val wire = EnvironmentControlJson.encodeToString(op)
        assertEquals(op, EnvironmentControlJson.decodeFromString<EnvironmentOperation>(wire))

        val frame: EnvironmentControlFrame = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("pull-1"),
            generation = ConnectionGeneration(2L),
            agentId = AgentId(1),
            operation = op,
        )
        assertFalse(secret in frame.toString())
        val frameWire = EnvironmentControlJson.encodeToString(frame)
        assertEquals(frame, EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(frameWire))
    }

    // --- Independent reference model of the 256 KiB head/tail UTF-8 retention contract ---

    private data class RetainedModel(val head: ByteArray, val tail: ByteArray, val total: ULong) {
        val tailStart: ULong get() = total - tail.size.toULong()
    }

    private fun retainedModel(full: ByteArray): RetainedModel {
        if (full.size <= quota) return RetainedModel(full.copyOf(), ByteArray(0), full.size.toULong())
        val head = full.copyOfRange(0, completeUtf8PrefixLen(full, segmentBudget))
        val rawTailStart = full.size - segmentBudget
        val tailSkip = leadingContinuationCount(full, rawTailStart, full.size)
        val tail = full.copyOfRange(rawTailStart + tailSkip, full.size)
        return RetainedModel(head, tail, full.size.toULong())
    }

    private fun sliceModel(model: RetainedModel, offset: ULong, limit: UInt, running: Boolean): StdoutSlice {
        require(offset <= model.total)
        if (limit == 0u || offset == model.total) {
            return StdoutSlice(ByteArray(0), ByteArray(0), 0uL, offset, offset, model.total)
        }
        var start = offset
        var cursor = offset
        var remaining = minOf(limit.toULong(), model.total).toInt()
        var head = ByteArray(0)
        var tail = ByteArray(0)
        var omitted = 0uL
        val headEnd = model.head.size.toULong()
        if (cursor < headEnd) {
            val skip = leadingContinuationCount(model.head, cursor.toInt(), model.head.size)
            val take = minOf(model.head.size - cursor.toInt() - skip, remaining)
            val len = if (take > 0) completeUtf8PrefixLen(model.head.copyOfRange(cursor.toInt() + skip, cursor.toInt() + skip + take), take) else 0
            head = if (len > 0) model.head.copyOfRange(cursor.toInt() + skip, cursor.toInt() + skip + len) else ByteArray(0)
            start += skip.toULong()
            cursor += (skip + len).toULong()
            remaining -= len
            if (cursor < headEnd && !running && headEnd == model.total && remaining >= (model.total - cursor).toInt()) {
                return StdoutSlice(head, ByteArray(0), model.total - cursor, start, model.total, model.total)
            }
        }
        if (cursor >= headEnd && remaining > 0) {
            if (cursor < model.tailStart) {
                omitted = model.tailStart - cursor
                cursor = model.tailStart
            }
            if (cursor < model.total) {
                val rel = (cursor - model.tailStart).toInt()
                val skip = leadingContinuationCount(model.tail, rel, model.tail.size)
                val take = minOf(model.tail.size - rel - skip, remaining)
                val len = if (take > 0) completeUtf8PrefixLen(model.tail.copyOfRange(rel + skip, rel + skip + take), take) else 0
                tail = if (len > 0) model.tail.copyOfRange(rel + skip, rel + skip + len) else ByteArray(0)
                if (omitted > 0uL) omitted += skip.toULong() else start += skip.toULong()
                cursor += (skip + len).toULong()
                if (cursor < model.total && !running && len == 0 && remaining >= (model.total - cursor).toInt()) {
                    omitted += model.total - cursor
                    cursor = model.total
                }
            }
        }
        if (omitted == 0uL) {
            head += tail
            tail = ByteArray(0)
        }
        return StdoutSlice(head, tail, omitted, start, cursor, model.total)
    }

    private fun isContinuation(b: Byte): Boolean = (b.toInt() and 0xC0) == 0x80

    private fun leadingContinuationCount(bytes: ByteArray, start: Int, end: Int): Int {
        var i = start
        val stop = minOf(end, start + 3)
        while (i < stop && isContinuation(bytes[i])) i++
        return i - start
    }

    private fun completeUtf8PrefixLen(bytes: ByteArray, maxLen: Int): Int {
        var i = maxLen
        while (i > maxOf(0, maxLen - 4) && isContinuation(bytes[i - 1])) i--
        if (i <= 0) return maxLen
        val lead = bytes[i - 1].toInt() and 0xFF
        val width = when (lead) {
            in 0xC2..0xDF -> 2
            in 0xE0..0xEF -> 3
            in 0xF0..0xF4 -> 4
            else -> 1
        }
        return if (maxLen - (i - 1) < width) i - 1 else maxLen
    }

    private fun assertConserved(slice: StdoutSlice, total: ULong) {
        assertEquals(total, slice.totalByteCount)
        assertTrue(slice.offset <= slice.nextOffset && slice.nextOffset <= slice.totalByteCount)
        assertEquals(
            slice.nextOffset - slice.offset,
            slice.head.size.toULong() + slice.omittedByteCount + slice.tail.size.toULong(),
        )
    }

    private fun assertRoundTrip(slice: StdoutSlice, sealed: Boolean, sealIncomplete: Boolean) {
        val wire = encodeTerminalOutputChunk(slice, sealed, sealIncomplete)
        val decoded = assertIs<DecodedTerminalOutputChunk.Chunk>(decodeTerminalOutputChunk(wire))
        assertEquals(sealed, decoded.sealed)
        assertEquals(sealIncomplete, decoded.sealIncomplete)
        assertEquals(slice.offset, decoded.slice.offset)
        assertEquals(slice.nextOffset, decoded.slice.nextOffset)
        assertEquals(slice.omittedByteCount, decoded.slice.omittedByteCount)
        assertEquals(slice.totalByteCount, decoded.slice.totalByteCount)
        assertContentEquals(slice.head, decoded.slice.head)
        assertContentEquals(slice.tail, decoded.slice.tail)
    }
}
