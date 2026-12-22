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
            assertEquals("abcde\n... 2 bytes omitted ...\nhijkl", full.renderedBytes().decodeToString())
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
}
