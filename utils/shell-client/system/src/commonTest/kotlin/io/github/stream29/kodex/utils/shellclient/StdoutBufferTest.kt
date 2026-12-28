package io.github.stream29.kodex.utils.shellclient

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private fun assertSliceInvariant(slice: StdoutSlice) {
    assertEquals(
        expected = slice.nextOffset - slice.offset,
        actual = slice.head.size.toULong() + slice.omittedByteCount + slice.tail.size.toULong(),
    )
}

val stdoutBufferTest by testSuite {
    test("reads non-destructively and supports independent reader cursors") {
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner)
        val writable = MutableStdoutBuffer(scope, quotaByteCount = 200)
        val readable: StdoutBuffer = writable
        try {
            writable.append("first".encodeToByteArray())
            writable.append(" second".encodeToByteArray())

            val fullA = readable.read(offset = 0uL)
            val fullB = readable.read(offset = 0uL)
            assertEquals(fullA, fullB)
            assertEquals("first second", fullA.renderedBytes().decodeToString())
            assertEquals(0uL, fullA.offset)
            assertEquals(12uL, fullA.nextOffset)
            assertEquals(12uL, fullA.totalByteCount)
            assertEquals(0uL, fullA.omittedByteCount)
            assertSliceInvariant(fullA)

            val chunk1 = readable.read(offset = 0uL, limit = 5u)
            assertEquals("first", chunk1.head.decodeToString())
            assertEquals(5uL, chunk1.nextOffset)
            assertSliceInvariant(chunk1)

            val chunk2 = readable.read(offset = chunk1.nextOffset, limit = 10u)
            assertEquals(" second", chunk2.head.decodeToString())
            assertEquals(12uL, chunk2.nextOffset)
            assertSliceInvariant(chunk2)

            val atEnd = readable.read(offset = chunk2.nextOffset)
            assertTrue(atEnd.isEmpty)
            assertEquals(12uL, atEnd.offset)
            assertEquals(12uL, atEnd.nextOffset)

            val pastEnd = readable.read(offset = 999uL, limit = 10u)
            assertTrue(pastEnd.isEmpty)
            assertEquals(12uL, pastEnd.offset)
            assertEquals(12uL, pastEnd.nextOffset)

            val zeroLimit = readable.read(offset = 4uL, limit = 0u)
            assertTrue(zeroLimit.isEmpty)
            assertEquals(4uL, zeroLimit.offset)
            assertEquals(4uL, zeroLimit.nextOffset)
            assertEquals(12uL, zeroLimit.totalByteCount)
        } finally {
            owner.cancelAndJoin()
        }
    }

    test("compares slices by content") {
        assertEquals(
            expected = StdoutSlice(
                head = "head".encodeToByteArray(),
                tail = "tail".encodeToByteArray(),
                omittedByteCount = 2uL,
                offset = 0uL,
                nextOffset = 10uL,
                totalByteCount = 10uL,
            ),
            actual = StdoutSlice(
                head = "head".encodeToByteArray(),
                tail = "tail".encodeToByteArray(),
                omittedByteCount = 2uL,
                offset = 0uL,
                nextOffset = 10uL,
                totalByteCount = 10uL,
            ),
        )
    }

    test("retains 10 percent head and 10 percent tail and handles offsets in head, omitted middle, and tail") {
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner)
        // quota = 50, retention = 10% => 5 bytes head + 5 bytes tail
        val buffer = MutableStdoutBuffer(scope, quotaByteCount = 50, headTailRetentionPercent = 10)
        try {
            buffer.append("abcdefghijkl".encodeToByteArray()) // 12 bytes: head="abcde"[0..5), omitted="fg"[5..7), tail="hijkl"[7..12)

            val full = buffer.read(offset = 0uL)
            assertFalse(full.isEmpty)
            assertEquals("abcde", full.head.decodeToString())
            assertEquals("hijkl", full.tail.decodeToString())
            assertEquals(2uL, full.omittedByteCount)
            assertEquals(0uL, full.offset)
            assertEquals(12uL, full.nextOffset)
            assertEquals(12uL, full.totalByteCount)
            assertSliceInvariant(full)

            // Limit stops within head before omitted zone
            val headOnly = buffer.read(offset = 1uL, limit = 4u)
            assertEquals("bcde", headOnly.head.decodeToString())
            assertEquals("", headOnly.tail.decodeToString())
            assertEquals(0uL, headOnly.omittedByteCount)
            assertEquals(5uL, headOnly.nextOffset)
            assertSliceInvariant(headOnly)

            // Offset in omitted middle [5, 7) jumps to tailStart = 7 and accounts omittedByteCount = 7 - offset
            val fromMiddle = buffer.read(offset = 6uL, limit = 3u)
            assertTrue(fromMiddle.head.isEmpty())
            assertEquals(1uL, fromMiddle.omittedByteCount)
            assertEquals("hij", fromMiddle.tail.decodeToString())
            assertEquals(6uL, fromMiddle.offset)
            assertEquals(10uL, fromMiddle.nextOffset)
            assertSliceInvariant(fromMiddle)

            // Continuation inside tail [10, 12) has zero omission
            val tailContinuation = buffer.read(offset = fromMiddle.nextOffset, limit = 10u)
            assertEquals("kl", tailContinuation.head.decodeToString())
            assertTrue(tailContinuation.tail.isEmpty())
            assertEquals(0uL, tailContinuation.omittedByteCount)
            assertEquals(12uL, tailContinuation.nextOffset)
            assertSliceInvariant(tailContinuation)
        } finally {
            owner.cancelAndJoin()
        }
    }

    test("fills bounded head and ring-buffered tail across multiple chunks without splitting raw UTF-8 bytes") {
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner)
        val buffer = MutableStdoutBuffer(scope, quotaByteCount = 50, headTailRetentionPercent = 10)
        try {
            for (chunk in listOf("01", "234", "567", "89", "a", "bc", "def")) {
                buffer.append(chunk.encodeToByteArray())
            }

            // Total 16 bytes "0123456789abcdef": head="01234" (5), omitted="56789a" (6), tail="bcdef" (5)
            val slice = buffer.read()
            assertEquals("01234", slice.head.decodeToString())
            assertEquals("bcdef", slice.tail.decodeToString())
            assertEquals(6uL, slice.omittedByteCount)
            assertEquals(16uL, slice.totalByteCount)
            assertSliceInvariant(slice)
        } finally {
            owner.cancelAndJoin()
        }

        val unicodeOwner = SupervisorJob()
        val unicodeScope = CoroutineScope(unicodeOwner)
        val unicodeBuffer = MutableStdoutBuffer(unicodeScope, quotaByteCount = 200)
        try {
            val rawUtf8 = "你好世界🚀".encodeToByteArray()
            unicodeBuffer.append(rawUtf8)

            val part1 = unicodeBuffer.read(offset = 0uL, limit = 2u) // cuts mid 3-byte UTF-8 sequence as raw bytes
            val part2 = unicodeBuffer.read(offset = part1.nextOffset, limit = 100u)
            assertContentEquals(rawUtf8, part1.head + part2.head)
        } finally {
            unicodeOwner.cancelAndJoin()
        }
    }

    test("nonterminal cancelled owner throws CancellationException while terminal buffer remains readable") {
        val cancelledOwner = SupervisorJob()
        val cancelledBuffer = MutableStdoutBuffer(CoroutineScope(cancelledOwner))
        cancelledOwner.cancel()
        assertFailsWith<CancellationException> {
            cancelledBuffer.read()
        }

        val terminalOwner = SupervisorJob()
        val terminalBuffer = MutableStdoutBuffer(CoroutineScope(terminalOwner))
        try {
            terminalBuffer.append("done".encodeToByteArray())
            terminalBuffer.signalTerminal()
        } finally {
            terminalOwner.cancel()
        }
        val finalSlice = terminalBuffer.read()
        assertEquals("done", finalSlice.head.decodeToString())
    }

    test("requireOutputAck enforces positive tail budget and bounds N <= max(h, A) + t across segmented appends") {
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner)
        try {
            assertFailsWith<IllegalArgumentException> {
                MutableStdoutBuffer(scope, quotaByteCount = 0, headTailRetentionPercent = 10, requireOutputAck = true)
            }
            // h = 5, t = 5 => initial ceiling = max(5, 0) + 5 = 10
            val buffer = MutableStdoutBuffer(scope, quotaByteCount = 50, headTailRetentionPercent = 10, requireOutputAck = true)
            val payload = ByteArray(20) { ('a'.code + it).toByte() } // "abcdefghijklmnopqrst"
            val collected = mutableListOf<Byte>()

            coroutineScope {
                val writer = launch(start = CoroutineStart.UNDISPATCHED) {
                    buffer.append(payload)
                }
                buffer.totalByteCount.first { it == 10uL }
                assertTrue(writer.isActive)

                // Reading non-destructively must NOT release backpressure capacity.
                val firstSlice = buffer.read(offset = 0uL, limit = 100u)
                assertEquals(0uL, firstSlice.omittedByteCount)
                assertEquals(10uL, firstSlice.nextOffset)
                assertEquals("abcdefghij", firstSlice.head.decodeToString())
                assertSliceInvariant(firstSlice)
                assertEquals(10uL, buffer.totalByteCount.value)
                assertTrue(writer.isActive)

                // Acknowledging past total is rejected without mutating state.
                assertFalse(buffer.acknowledgeOutput(11uL))
                assertEquals(10uL, buffer.totalByteCount.value)
                assertTrue(writer.isActive)

                // Acknowledge 7 => new ceiling = max(5, 7) + 5 = 12 (2 more bytes admitted).
                collected.addAll(firstSlice.head.copyOfRange(0, 7).toList())
                assertTrue(buffer.acknowledgeOutput(7uL))
                // Idempotent older ack does not regress window or fail.
                assertTrue(buffer.acknowledgeOutput(3uL))
                buffer.totalByteCount.first { it == 12uL }
                assertTrue(writer.isActive)

                val secondSlice = buffer.read(offset = 7uL, limit = 100u)
                assertEquals(0uL, secondSlice.omittedByteCount)
                assertEquals(7uL, secondSlice.offset)
                assertEquals(12uL, secondSlice.nextOffset)
                assertEquals("hijkl", secondSlice.head.decodeToString())
                assertSliceInvariant(secondSlice)
                collected.addAll(secondSlice.head.toList())

                // Acknowledge 12 => ceiling = 17; acknowledge 17 => ceiling = 22 (remaining 8 bytes complete).
                assertTrue(buffer.acknowledgeOutput(12uL))
                buffer.totalByteCount.first { it == 17uL }
                val thirdSlice = buffer.read(offset = 12uL, limit = 100u)
                assertEquals(0uL, thirdSlice.omittedByteCount)
                assertEquals("mnopq", thirdSlice.head.decodeToString())
                collected.addAll(thirdSlice.head.toList())

                assertTrue(buffer.acknowledgeOutput(17uL))
                writer.join()
                assertEquals(20uL, buffer.totalByteCount.value)
                val fourthSlice = buffer.read(offset = 17uL, limit = 100u)
                assertEquals(0uL, fourthSlice.omittedByteCount)
                assertEquals("rst", fourthSlice.head.decodeToString())
                collected.addAll(fourthSlice.head.toList())
                assertTrue(buffer.acknowledgeOutput(20uL))
            }
            assertContentEquals(payload, collected.toByteArray())
        } finally {
            owner.cancelAndJoin()
        }
    }

    test("concurrent writers under requireOutputAck preserve monotonic totalByteCount and zero unacknowledged loss") {
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner)
        try {
            val buffer = MutableStdoutBuffer(scope, quotaByteCount = 50, headTailRetentionPercent = 10, requireOutputAck = true)
            val streamA = ByteArray(30) { 'A'.code.toByte() }
            val streamB = ByteArray(30) { 'B'.code.toByte() }
            val totalExpected = 60uL
            val observed = mutableListOf<Byte>()
            var lastTotal = 0uL

            coroutineScope {
                val writerA = launch {
                    for (i in 0 until 6) buffer.append(streamA.copyOfRange(i * 5, (i + 1) * 5))
                }
                val writerB = launch {
                    for (i in 0 until 6) buffer.append(streamB.copyOfRange(i * 5, (i + 1) * 5))
                }
                var cursor = 0uL
                while (cursor < totalExpected) {
                    val nowTotal = buffer.totalByteCount.first { it > cursor }
                    assertTrue(nowTotal >= lastTotal)
                    lastTotal = nowTotal
                    val slice = buffer.read(offset = cursor, limit = 7u)
                    assertEquals(0uL, slice.omittedByteCount)
                    assertEquals(cursor, slice.offset)
                    assertSliceInvariant(slice)
                    val chunk = if (slice.tail.isEmpty()) slice.head else slice.head + slice.tail
                    observed.addAll(chunk.toList())
                    cursor = slice.nextOffset
                    assertTrue(buffer.acknowledgeOutput(cursor))
                }
                writerA.join()
                writerB.join()
            }
            assertEquals(totalExpected, buffer.totalByteCount.value)
            assertEquals(30, observed.count { it == 'A'.code.toByte() })
            assertEquals(30, observed.count { it == 'B'.code.toByte() })
        } finally {
            owner.cancelAndJoin()
        }
    }

    test("tryRewindAcknowledgedOutput validates contiguous tail bounds and pins backpressure window") {
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner)
        try {
            // h = 5, t = 5
            val buffer = MutableStdoutBuffer(scope, quotaByteCount = 50, headTailRetentionPercent = 10, requireOutputAck = true)
            // Before overflow: total = 10 <= h + t => contiguousTailStart = 0, [0..10] all rewindable.
            buffer.append("0123456789".encodeToByteArray())
            assertTrue(buffer.acknowledgeOutput(10uL))
            assertTrue(buffer.tryRewindAcknowledgedOutput(0uL))
            assertTrue(buffer.tryRewindAcknowledgedOutput(6uL))
            assertTrue(buffer.tryRewindAcknowledgedOutput(10uL))
            assertFalse(buffer.tryRewindAcknowledgedOutput(11uL))

            // Advance past overflow: ack=10, ceiling=15, append 5 more bytes => total=15,
            // head=[0..5), omitted=[5..10), contiguous tail=[10..15).
            buffer.append("abcde".encodeToByteArray())
            assertTrue(buffer.acknowledgeOutput(15uL))

            // Head (when middle omitted), omitted middle, and past-total MUST be rejected.
            assertFalse(buffer.tryRewindAcknowledgedOutput(0uL))
            assertFalse(buffer.tryRewindAcknowledgedOutput(4uL))
            assertFalse(buffer.tryRewindAcknowledgedOutput(5uL))
            assertFalse(buffer.tryRewindAcknowledgedOutput(9uL))
            assertFalse(buffer.tryRewindAcknowledgedOutput(16uL))

            // Contiguous tail [10..15] succeeds and pins ackedOffset to 10 => ceiling = max(5, 10) + 5 = 15.
            assertTrue(buffer.tryRewindAcknowledgedOutput(12uL))
            assertTrue(buffer.tryRewindAcknowledgedOutput(10uL))

            coroutineScope {
                val blockedWriter = launch(start = CoroutineStart.UNDISPATCHED) {
                    buffer.append("FGHIJ".encodeToByteArray())
                }
                // Ceiling is pinned at 15, so new bytes must NOT evict bytes at offset 10..15.
                assertTrue(blockedWriter.isActive)
                assertEquals(15uL, buffer.totalByteCount.value)
                val replayed = buffer.read(offset = 10uL, limit = 100u)
                assertEquals(0uL, replayed.omittedByteCount)
                assertEquals("abcde", replayed.head.decodeToString())

                // Re-acknowledging 15 lifts ceiling to 20 and unblocks the writer cleanly.
                assertTrue(buffer.acknowledgeOutput(15uL))
                blockedWriter.join()
                assertEquals(20uL, buffer.totalByteCount.value)
                val tailAfter = buffer.read(offset = 15uL, limit = 100u)
                assertEquals(0uL, tailAfter.omittedByteCount)
                assertEquals("FGHIJ", tailAfter.head.decodeToString())
            }
        } finally {
            owner.cancelAndJoin()
        }
    }

    test("releaseOutputBackpressure, abort, and owner cancellation wake blocked writers without deadlock") {
        // 1. releaseOutputBackpressure wakes blocked writer and falls back to bounded head/tail omission.
        run {
            val owner = SupervisorJob()
            val scope = CoroutineScope(owner)
            try {
                val buffer = MutableStdoutBuffer(scope, quotaByteCount = 50, headTailRetentionPercent = 10, requireOutputAck = true)
                coroutineScope {
                    val writer = launch(start = CoroutineStart.UNDISPATCHED) {
                        buffer.append("0123456789abcdef".encodeToByteArray())
                    }
                    buffer.totalByteCount.first { it == 10uL }
                    assertTrue(writer.isActive)
                    buffer.releaseOutputBackpressure()
                    writer.join()
                }
                val slice = buffer.read(offset = 0uL)
                assertEquals("01234", slice.head.decodeToString())
                assertEquals("bcdef", slice.tail.decodeToString())
                assertEquals(6uL, slice.omittedByteCount)
                assertEquals(16uL, slice.totalByteCount)
            } finally {
                owner.cancelAndJoin()
            }
        }

        // 2. abort wakes blocked writer with CancellationException.
        run {
            val owner = SupervisorJob()
            val scope = CoroutineScope(owner)
            try {
                val buffer = MutableStdoutBuffer(scope, quotaByteCount = 50, headTailRetentionPercent = 10, requireOutputAck = true)
                var failure: Throwable? = null
                coroutineScope {
                    val writer = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            buffer.append("0123456789abcdef".encodeToByteArray())
                        } catch (t: Throwable) {
                            failure = t
                        }
                    }
                    buffer.totalByteCount.first { it == 10uL }
                    assertTrue(writer.isActive)
                    buffer.abort(IllegalStateException("aborted"))
                    writer.join()
                }
                assertTrue(failure is CancellationException)
            } finally {
                owner.cancelAndJoin()
            }
        }

        // 3. owner cancellation wakes blocked writer with CancellationException.
        run {
            val owner = SupervisorJob()
            val scope = CoroutineScope(owner)
            val buffer = MutableStdoutBuffer(scope, quotaByteCount = 50, headTailRetentionPercent = 10, requireOutputAck = true)
            var failure: Throwable? = null
            coroutineScope {
                val writer = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        buffer.append("0123456789abcdef".encodeToByteArray())
                    } catch (t: Throwable) {
                        failure = t
                    }
                }
                buffer.totalByteCount.first { it == 10uL }
                assertTrue(writer.isActive)
                owner.cancel()
                writer.join()
            }
            assertTrue(failure is CancellationException)
        }
    }

    test("interactive fixed head drains past trailing malformed byte across gap while preserving utf8 deferral") {
        val quota = 262_144
        val edge = 26_214
        val totalN = quota + 1
        val headLen = edge - 1
        val tailStart = totalN - edge
        val gap = (tailStart - headLen).toULong()
        val empty = ByteArray(0)
        val euro = byteArrayOf(0xE2.toByte(), 0x82.toByte(), 0xAC.toByte())
        val euroPrefix = byteArrayOf(0xE2.toByte(), 0x82.toByte())
        val euroLast = byteArrayOf(0xAC.toByte())

        val payload = ByteArray(totalN) { i -> ('A'.code + (i % 26)).toByte() }
        payload[26_212] = 0xE2.toByte()
        payload[26_213] = 0xE2.toByte()

        fun assertChecked(
            snapshot: InteractiveStdout.Snapshot,
            expectedTotal: ULong,
            expectedOffset: ULong,
            expectedNextOffset: ULong,
            expectedOmitted: ULong,
            expectedHead: ByteArray,
            expectedTail: ByteArray,
            limit: UInt,
            expectSealed: Boolean,
        ): StdoutSlice {
            assertEquals(expectedTotal, snapshot.totalByteCount)
            assertEquals(expectSealed, snapshot.seal != null)
            val slice = assertNotNull(snapshot.slice)
            assertSliceInvariant(slice)
            assertTrue(slice.retainedByteCount <= limit.toULong())
            assertEquals(expectedTotal, slice.totalByteCount)
            assertEquals(expectedOffset, slice.offset)
            assertEquals(expectedNextOffset, slice.nextOffset)
            assertEquals(expectedOmitted, slice.omittedByteCount)
            assertContentEquals(expectedHead, slice.head)
            assertContentEquals(expectedTail, slice.tail)
            return slice
        }

        suspend fun newFilled(bytes: ByteArray, splitAtQuota: Boolean, seal: Boolean): InteractiveStdoutBuffer {
            val buffer = InteractiveStdoutBuffer()
            if (splitAtQuota) {
                buffer.append(bytes.copyOfRange(0, quota))
                buffer.append(bytes.copyOfRange(quota, bytes.size))
            } else {
                buffer.append(bytes)
            }
            if (seal) buffer.freeze(incomplete = false)
            return buffer
        }

        // 1. Full read, idempotent reread, and 16384-byte sequential walk in both running and sealed states.
        for (splitAtQuota in listOf(false, true)) {
            for (sealed in listOf(false, true)) {
                val buffer = newFilled(payload, splitAtQuota = splitAtQuota, seal = sealed)
                val full = assertChecked(
                    snapshot = buffer.snapshot(offset = 0uL, limit = UInt.MAX_VALUE),
                    expectedTotal = totalN.toULong(),
                    expectedOffset = 0uL,
                    expectedNextOffset = totalN.toULong(),
                    expectedOmitted = gap,
                    expectedHead = payload.copyOfRange(0, headLen),
                    expectedTail = payload.copyOfRange(tailStart, totalN),
                    limit = UInt.MAX_VALUE,
                    expectSealed = sealed,
                )
                assertEquals(0xE2.toByte(), full.head.last())

                val reread = buffer.snapshot(offset = 0uL, limit = UInt.MAX_VALUE)
                assertEquals(totalN.toULong(), reread.totalByteCount)
                assertEquals(sealed, reread.seal != null)
                assertEquals(full, assertNotNull(reread.slice))

                val chunkLimit = 16_384u
                val c1 = assertChecked(
                    snapshot = buffer.snapshot(offset = 0uL, limit = chunkLimit),
                    expectedTotal = totalN.toULong(),
                    expectedOffset = 0uL,
                    expectedNextOffset = 16_384uL,
                    expectedOmitted = 0uL,
                    expectedHead = payload.copyOfRange(0, 16_384),
                    expectedTail = empty,
                    limit = chunkLimit,
                    expectSealed = sealed,
                )
                val c2 = assertChecked(
                    snapshot = buffer.snapshot(offset = c1.nextOffset, limit = chunkLimit),
                    expectedTotal = totalN.toULong(),
                    expectedOffset = 16_384uL,
                    expectedNextOffset = 242_486uL,
                    expectedOmitted = gap,
                    expectedHead = payload.copyOfRange(16_384, headLen),
                    expectedTail = payload.copyOfRange(tailStart, 242_486),
                    limit = chunkLimit,
                    expectSealed = sealed,
                )
                val c3 = assertChecked(
                    snapshot = buffer.snapshot(offset = c2.nextOffset, limit = chunkLimit),
                    expectedTotal = totalN.toULong(),
                    expectedOffset = 242_486uL,
                    expectedNextOffset = 258_870uL,
                    expectedOmitted = 0uL,
                    expectedHead = payload.copyOfRange(242_486, 258_870),
                    expectedTail = empty,
                    limit = chunkLimit,
                    expectSealed = sealed,
                )
                val c4 = assertChecked(
                    snapshot = buffer.snapshot(offset = c3.nextOffset, limit = chunkLimit),
                    expectedTotal = totalN.toULong(),
                    expectedOffset = 258_870uL,
                    expectedNextOffset = totalN.toULong(),
                    expectedOmitted = 0uL,
                    expectedHead = payload.copyOfRange(258_870, totalN),
                    expectedTail = empty,
                    limit = chunkLimit,
                    expectSealed = sealed,
                )
                val chunks = listOf(c1, c2, c3, c4)
                assertEquals(listOf(16_384uL, 242_486uL, 258_870uL, 262_145uL), chunks.map { it.nextOffset })
                assertEquals(1, chunks.count { it.omittedByteCount > 0uL })
            }
        }

        // 2. Boundary reads at 26212 with limits 1 and 2, and inside the gap at 26214 with limit 1.
        for (sealed in listOf(false, true)) {
            val buffer = newFilled(payload, splitAtQuota = false, seal = sealed)
            val tailFirstByte = payload.copyOfRange(tailStart, tailStart + 1)

            val onlyHeadLast = assertChecked(
                snapshot = buffer.snapshot(offset = 26_212uL, limit = 1u),
                expectedTotal = totalN.toULong(),
                expectedOffset = 26_212uL,
                expectedNextOffset = 26_213uL,
                expectedOmitted = 0uL,
                expectedHead = byteArrayOf(0xE2.toByte()),
                expectedTail = empty,
                limit = 1u,
                expectSealed = sealed,
            )
            assertChecked(
                snapshot = buffer.snapshot(offset = onlyHeadLast.nextOffset, limit = 1u),
                expectedTotal = totalN.toULong(),
                expectedOffset = 26_213uL,
                expectedNextOffset = 235_932uL,
                expectedOmitted = gap,
                expectedHead = empty,
                expectedTail = tailFirstByte,
                limit = 1u,
                expectSealed = sealed,
            )
            assertChecked(
                snapshot = buffer.snapshot(offset = 26_212uL, limit = 2u),
                expectedTotal = totalN.toULong(),
                expectedOffset = 26_212uL,
                expectedNextOffset = 235_932uL,
                expectedOmitted = gap,
                expectedHead = byteArrayOf(0xE2.toByte()),
                expectedTail = tailFirstByte,
                limit = 2u,
                expectSealed = sealed,
            )
            assertChecked(
                snapshot = buffer.snapshot(offset = 26_214uL, limit = 1u),
                expectedTotal = totalN.toULong(),
                expectedOffset = 26_214uL,
                expectedNextOffset = 235_932uL,
                expectedOmitted = 209_717uL,
                expectedHead = empty,
                expectedTail = tailFirstByte,
                limit = 1u,
                expectSealed = sealed,
            )
        }

        // 3. Complete 3-byte UTF-8 code point inside the fixed head: limit 2 neither splits nor crosses; limit 3 reads it; limit 0 is empty.
        val internalOffset = 100
        val internalUtf8 = payload.copyOf()
        euro.copyInto(internalUtf8, destinationOffset = internalOffset)
        for (sealed in listOf(false, true)) {
            val buffer = newFilled(internalUtf8, splitAtQuota = false, seal = sealed)
            assertChecked(
                snapshot = buffer.snapshot(offset = internalOffset.toULong(), limit = 2u),
                expectedTotal = totalN.toULong(),
                expectedOffset = internalOffset.toULong(),
                expectedNextOffset = internalOffset.toULong(),
                expectedOmitted = 0uL,
                expectedHead = empty,
                expectedTail = empty,
                limit = 2u,
                expectSealed = sealed,
            )
            assertChecked(
                snapshot = buffer.snapshot(offset = internalOffset.toULong(), limit = 3u),
                expectedTotal = totalN.toULong(),
                expectedOffset = internalOffset.toULong(),
                expectedNextOffset = (internalOffset + 3).toULong(),
                expectedOmitted = 0uL,
                expectedHead = euro,
                expectedTail = empty,
                limit = 3u,
                expectSealed = sealed,
            )
            assertChecked(
                snapshot = buffer.snapshot(offset = internalOffset.toULong(), limit = 0u),
                expectedTotal = totalN.toULong(),
                expectedOffset = internalOffset.toULong(),
                expectedNextOffset = internalOffset.toULong(),
                expectedOmitted = 0uL,
                expectedHead = empty,
                expectedTail = empty,
                limit = 0u,
                expectSealed = sealed,
            )
        }

        // 4. Incomplete UTF-8 suffix at un-overflowed stream end and overflowed tail end.
        for (basePrefix in listOf("abc".encodeToByteArray(), payload)) {
            val startOffset = basePrefix.size.toULong()
            val pendingTotal = startOffset + euroPrefix.size.toULong()
            val completeTotal = startOffset + euro.size.toULong()

            val running = InteractiveStdoutBuffer()
            running.append(basePrefix)
            running.append(euroPrefix)
            assertChecked(
                snapshot = running.snapshot(offset = startOffset, limit = UInt.MAX_VALUE),
                expectedTotal = pendingTotal,
                expectedOffset = startOffset,
                expectedNextOffset = startOffset,
                expectedOmitted = 0uL,
                expectedHead = empty,
                expectedTail = empty,
                limit = UInt.MAX_VALUE,
                expectSealed = false,
            )
            running.append(euroLast)
            assertChecked(
                snapshot = running.snapshot(offset = startOffset, limit = UInt.MAX_VALUE),
                expectedTotal = completeTotal,
                expectedOffset = startOffset,
                expectedNextOffset = completeTotal,
                expectedOmitted = 0uL,
                expectedHead = euro,
                expectedTail = empty,
                limit = UInt.MAX_VALUE,
                expectSealed = false,
            )

            val sealedIncomplete = InteractiveStdoutBuffer()
            sealedIncomplete.append(basePrefix)
            sealedIncomplete.append(euroPrefix)
            sealedIncomplete.freeze(incomplete = false)
            assertChecked(
                snapshot = sealedIncomplete.snapshot(offset = startOffset, limit = UInt.MAX_VALUE),
                expectedTotal = pendingTotal,
                expectedOffset = startOffset,
                expectedNextOffset = pendingTotal,
                expectedOmitted = 2uL,
                expectedHead = empty,
                expectedTail = empty,
                limit = UInt.MAX_VALUE,
                expectSealed = true,
            )
        }
    }

    test("interactive stdout withholds only valid incomplete UTF-8 prefixes") {
        fun bytesOf(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

        fun assertInteractiveSlice(snapshot: InteractiveStdout.Snapshot, limit: UInt): StdoutSlice {
            val slice = assertNotNull(snapshot.slice)
            assertEquals(snapshot.totalByteCount, slice.totalByteCount)
            assertSliceInvariant(slice)
            assertTrue(slice.offset <= slice.nextOffset)
            assertTrue(slice.nextOffset <= slice.totalByteCount)
            assertTrue(slice.retainedByteCount <= limit.toULong())
            return slice
        }

        // Primary counterexample: 41 E0 80 is already invalid and must be returned verbatim.
        run {
            val input = bytesOf(0x41, 0xE0, 0x80)
            val buffer = InteractiveStdoutBuffer()
            buffer.append(input)

            val first = assertInteractiveSlice(buffer.snapshot(0uL, 4u), 4u)
            val reread = assertInteractiveSlice(buffer.snapshot(0uL, 4u), 4u)
            val continued = assertInteractiveSlice(buffer.snapshot(1uL, 4u), 4u)
            buffer.freezeForTermination()
            val sealed = assertInteractiveSlice(buffer.snapshot(0uL, 4u), 4u)

            for (slice in listOf(first, reread, sealed)) {
                assertContentEquals(input, slice.head)
                assertTrue(slice.tail.isEmpty())
                assertEquals(0uL, slice.offset)
                assertEquals(3uL, slice.nextOffset)
                assertEquals(3uL, slice.totalByteCount)
                assertEquals(0uL, slice.omittedByteCount)
                val rendered = slice.renderedBytes()
                assertContentEquals(input, rendered)
                val text = rendered.decodeToString()
                assertTrue(text.startsWith("A"))
                assertTrue(text.contains('\uFFFD'))
                assertFalse(text.contains("bytes omitted"))
            }
            assertContentEquals(bytesOf(0xE0, 0x80), continued.head)
            assertTrue(continued.tail.isEmpty())
            assertEquals(1uL, continued.offset)
            assertEquals(3uL, continued.nextOffset)
            assertEquals(3uL, continued.totalByteCount)
            assertEquals(0uL, continued.omittedByteCount)
        }

        // Invalid second bytes across all four RFC 3629 narrowed ranges (including 3-byte prefixes of 4-byte leads).
        val invalidInputs = listOf(
            bytesOf(0x41, 0xE0, 0x9F),
            bytesOf(0x41, 0xED, 0xA0),
            bytesOf(0x41, 0xF0, 0x8F),
            bytesOf(0x41, 0xF4, 0x90),
            bytesOf(0x41, 0xF0, 0x8F, 0x80),
            bytesOf(0x41, 0xF4, 0x90, 0x80),
        )
        for (input in invalidInputs) {
            val buffer = InteractiveStdoutBuffer()
            buffer.append(input)
            val limit = (input.size + 1).toUInt()
            val expectedTotal = input.size.toULong()

            val running = assertInteractiveSlice(buffer.snapshot(0uL, limit), limit)
            assertContentEquals(input, running.head)
            assertTrue(running.tail.isEmpty())
            assertEquals(0uL, running.offset)
            assertEquals(expectedTotal, running.nextOffset)
            assertEquals(expectedTotal, running.totalByteCount)
            assertEquals(0uL, running.omittedByteCount)

            buffer.freezeForTermination()
            val sealed = assertInteractiveSlice(buffer.snapshot(0uL, limit), limit)
            assertContentEquals(input, sealed.head)
            assertTrue(sealed.tail.isEmpty())
            assertEquals(0uL, sealed.offset)
            assertEquals(expectedTotal, sealed.nextOffset)
            assertEquals(expectedTotal, sealed.totalByteCount)
            assertEquals(0uL, sealed.omittedByteCount)
        }

        // Valid incomplete prefixes wait while running and omit only the genuine suffix if sealed early.
        val validPrefixes = listOf(
            bytesOf(0xE0, 0xA0) to 1,
            bytesOf(0xED, 0x9F) to 1,
            bytesOf(0xF0, 0x90) to 2,
            bytesOf(0xF4, 0x8F) to 2,
            bytesOf(0xC2) to 1,
            bytesOf(0xE2, 0x82) to 1,
            bytesOf(0xF1, 0x80, 0x80) to 1,
        )
        for ((suffix, missingCount) in validPrefixes) {
            val initial = bytesOf(0x41) + suffix
            val limit = (initial.size + missingCount + 1).toUInt()

            val liveBuffer = InteractiveStdoutBuffer()
            liveBuffer.append(initial)
            val shortRead = assertInteractiveSlice(liveBuffer.snapshot(0uL, limit), limit)
            assertContentEquals(bytesOf(0x41), shortRead.head)
            assertTrue(shortRead.tail.isEmpty())
            assertEquals(0uL, shortRead.offset)
            assertEquals(1uL, shortRead.nextOffset)
            assertEquals(initial.size.toULong(), shortRead.totalByteCount)
            assertEquals(0uL, shortRead.omittedByteCount)

            val padding = ByteArray(missingCount) { 0x80.toByte() }
            liveBuffer.append(padding)
            val completed = assertInteractiveSlice(liveBuffer.snapshot(1uL, limit), limit)
            val fullSuffix = suffix + padding
            val completedTotal = (1 + fullSuffix.size).toULong()
            assertContentEquals(fullSuffix, completed.head)
            assertTrue(completed.tail.isEmpty())
            assertEquals(1uL, completed.offset)
            assertEquals(completedTotal, completed.nextOffset)
            assertEquals(completedTotal, completed.totalByteCount)
            assertEquals(0uL, completed.omittedByteCount)

            val sealedBuffer = InteractiveStdoutBuffer()
            sealedBuffer.append(initial)
            sealedBuffer.freezeForTermination()
            val drained = assertInteractiveSlice(sealedBuffer.snapshot(0uL, limit), limit)
            assertContentEquals(bytesOf(0x41), drained.head)
            assertTrue(drained.tail.isEmpty())
            assertEquals(0uL, drained.offset)
            assertEquals(initial.size.toULong(), drained.nextOffset)
            assertEquals(initial.size.toULong(), drained.totalByteCount)
            assertEquals(suffix.size.toULong(), drained.omittedByteCount)
        }

        // Caller limit hides later bytes: do not infer across limit.
        run {
            val input = bytesOf(0x41, 0xE0, 0xA0, 0x80)
            val buffer = InteractiveStdoutBuffer()
            buffer.append(input)

            val short = assertInteractiveSlice(buffer.snapshot(0uL, 3u), 3u)
            assertContentEquals(bytesOf(0x41), short.head)
            assertTrue(short.tail.isEmpty())
            assertEquals(0uL, short.offset)
            assertEquals(1uL, short.nextOffset)
            assertEquals(4uL, short.totalByteCount)
            assertEquals(0uL, short.omittedByteCount)

            val widened = assertInteractiveSlice(buffer.snapshot(0uL, 4u), 4u)
            assertContentEquals(input, widened.head)
            assertTrue(widened.tail.isEmpty())
            assertEquals(0uL, widened.offset)
            assertEquals(4uL, widened.nextOffset)
            assertEquals(4uL, widened.totalByteCount)
            assertEquals(0uL, widened.omittedByteCount)
        }
        run {
            val input = bytesOf(0x41, 0xE0, 0x80)
            val buffer = InteractiveStdoutBuffer()
            buffer.append(input)

            val short = assertInteractiveSlice(buffer.snapshot(0uL, 2u), 2u)
            assertContentEquals(bytesOf(0x41), short.head)
            assertTrue(short.tail.isEmpty())
            assertEquals(0uL, short.offset)
            assertEquals(1uL, short.nextOffset)
            assertEquals(3uL, short.totalByteCount)
            assertEquals(0uL, short.omittedByteCount)

            val widened = assertInteractiveSlice(buffer.snapshot(0uL, 3u), 3u)
            assertContentEquals(input, widened.head)
            assertTrue(widened.tail.isEmpty())
            assertEquals(0uL, widened.offset)
            assertEquals(3uL, widened.nextOffset)
            assertEquals(3uL, widened.totalByteCount)
            assertEquals(0uL, widened.omittedByteCount)
        }

        // Only the trailing valid prefix E2 is withheld; preceding invalid E0 80 is not recursively trimmed.
        run {
            val buffer = InteractiveStdoutBuffer()
            buffer.append(bytesOf(0x41, 0xE0, 0x80, 0xE2))
            val slice = assertInteractiveSlice(buffer.snapshot(0uL, 5u), 5u)
            assertContentEquals(bytesOf(0x41, 0xE0, 0x80), slice.head)
            assertTrue(slice.tail.isEmpty())
            assertEquals(0uL, slice.offset)
            assertEquals(3uL, slice.nextOffset)
            assertEquals(4uL, slice.totalByteCount)
            assertEquals(0uL, slice.omittedByteCount)
        }

        // First overflow preserves invalid E0 80 at both the fixed head edge and the retained tail edge.
        run {
            val total = 262_145
            val headEdge = 26_214
            val headInput = ByteArray(total) { 'a'.code.toByte() }
            headInput[26_212] = 0xE0.toByte()
            headInput[26_213] = 0x80.toByte()
            val headBuffer = InteractiveStdoutBuffer()
            headBuffer.append(headInput)
            val headSlice = assertInteractiveSlice(headBuffer.snapshot(0uL, headEdge.toUInt()), headEdge.toUInt())
            assertContentEquals(headInput.copyOfRange(0, headEdge), headSlice.head)
            assertTrue(headSlice.tail.isEmpty())
            assertEquals(0uL, headSlice.offset)
            assertEquals(headEdge.toULong(), headSlice.nextOffset)
            assertEquals(total.toULong(), headSlice.totalByteCount)
            assertEquals(0uL, headSlice.omittedByteCount)

            val tailInput = ByteArray(total) { 'a'.code.toByte() }
            tailInput[total - 2] = 0xE0.toByte()
            tailInput[total - 1] = 0x80.toByte()
            val tailBuffer = InteractiveStdoutBuffer()
            tailBuffer.append(tailInput)
            val tailStart = (total - 2).toULong()
            val tailSlice = assertInteractiveSlice(tailBuffer.snapshot(tailStart, 10u), 10u)
            assertContentEquals(bytesOf(0xE0, 0x80), tailSlice.head)
            assertTrue(tailSlice.tail.isEmpty())
            assertEquals(tailStart, tailSlice.offset)
            assertEquals(total.toULong(), tailSlice.nextOffset)
            assertEquals(total.toULong(), tailSlice.totalByteCount)
            assertEquals(0uL, tailSlice.omittedByteCount)
        }
    }
}
