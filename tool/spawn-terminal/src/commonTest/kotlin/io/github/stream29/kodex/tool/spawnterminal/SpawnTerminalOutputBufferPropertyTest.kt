package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.utils.testmodeldsl.propertySuite
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.isEmpty
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import io.github.stream29.kodex.utils.shellclient.retainedByteCount
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val PropertySeeds: List<Long> = listOf(
    0L,
    1L,
    -1L,
    42L,
    101L,
    256L,
    1337L,
    31337L,
    20261211L,
    0x5eedL,
    999_983L,
    -20261211L,
)

private data class UnicodeScalar(
    val text: String,
    val utf8ByteLength: Int,
)

private val MixedUtf8Scalars: List<UnicodeScalar> = listOf(
    UnicodeScalar("a", 1),
    UnicodeScalar("Z", 1),
    UnicodeScalar("0", 1),
    UnicodeScalar("\n", 1),
    UnicodeScalar("\u00e9", 2), // é (2-byte UTF-8)
    UnicodeScalar("\u0416", 2), // Ж (2-byte UTF-8)
    UnicodeScalar("\u4f60", 3), // 你 (3-byte UTF-8)
    UnicodeScalar("\u20ac", 3), // € (3-byte UTF-8)
    UnicodeScalar("\uD83D\uDE80", 4), // 🚀 (4-byte UTF-8)
    UnicodeScalar("\uD834\uDD1E", 4), // 𝄞 (4-byte UTF-8)
)

private fun splitUnicodeScalars(text: String): List<UnicodeScalar> = buildList {
    var index = 0
    while (index < text.length) {
        val ch = text[index]
        if (ch.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) {
            add(UnicodeScalar(text.substring(index, index + 2), 4))
            index += 2
        } else {
            val code = ch.code
            val byteLength = when {
                code <= 0x7F -> 1
                code <= 0x7FF -> 2
                else -> 3
            }
            add(UnicodeScalar(ch.toString(), byteLength))
            index += 1
        }
    }
}

private data class ReferenceTruncation(
    val text: String,
    val originalTokenCount: Long,
    val truncated: Boolean,
    val prefix: String,
    val suffix: String,
    val effectiveByteBudget: Int,
    val headBudget: Int,
    val tailBudget: Int,
    val prefixScalarCount: Int,
    val suffixScalarCount: Int,
)

private fun referenceTruncateUtf8(
    text: String,
    maxOutputTokens: Long,
): ReferenceTruncation {
    val scalars = splitUnicodeScalars(text)
    val originalBytes = scalars.sumOf { it.utf8ByteLength }
    val originalTokens = (originalBytes.toLong() + 3L) / 4L
    val cappedTokens = maxOutputTokens.coerceAtMost(SpawnTerminalMaximumOutputByteCount.toLong() / 4L)
    val byteBudget = minOf(cappedTokens * 4L, SpawnTerminalMaximumOutputByteCount.toLong()).toInt()
    if (originalBytes <= byteBudget) {
        return ReferenceTruncation(
            text = text,
            originalTokenCount = originalTokens,
            truncated = false,
            prefix = text,
            suffix = "",
            effectiveByteBudget = byteBudget,
            headBudget = byteBudget / 2,
            tailBudget = byteBudget - byteBudget / 2,
            prefixScalarCount = scalars.size,
            suffixScalarCount = 0,
        )
    }
    if (byteBudget <= 0) {
        return ReferenceTruncation(
            text = "...$originalTokens tokens truncated...",
            originalTokenCount = originalTokens,
            truncated = true,
            prefix = "",
            suffix = "",
            effectiveByteBudget = 0,
            headBudget = 0,
            tailBudget = 0,
            prefixScalarCount = 0,
            suffixScalarCount = 0,
        )
    }
    val headBudget = byteBudget / 2
    val tailBudget = byteBudget - headBudget
    var prefixBytes = 0
    var prefixCount = 0
    val prefixBuilder = StringBuilder()
    for (scalar in scalars) {
        if (prefixBytes + scalar.utf8ByteLength > headBudget) break
        prefixBytes += scalar.utf8ByteLength
        prefixBuilder.append(scalar.text)
        prefixCount += 1
    }
    var suffixBytes = 0
    var suffixCount = 0
    val suffixReversed = mutableListOf<String>()
    for (i in scalars.lastIndex downTo 0) {
        val scalar = scalars[i]
        if (suffixBytes + scalar.utf8ByteLength > tailBudget) break
        suffixBytes += scalar.utf8ByteLength
        suffixReversed += scalar.text
        suffixCount += 1
    }
    val suffixBuilder = StringBuilder()
    for (i in suffixReversed.lastIndex downTo 0) {
        suffixBuilder.append(suffixReversed[i])
    }
    val omittedTokens = ((originalBytes - byteBudget).toLong() + 3L) / 4L
    val prefix = prefixBuilder.toString()
    val suffix = suffixBuilder.toString()
    return ReferenceTruncation(
        text = "$prefix...$omittedTokens tokens truncated...$suffix",
        originalTokenCount = originalTokens,
        truncated = true,
        prefix = prefix,
        suffix = suffix,
        effectiveByteBudget = byteBudget,
        headBudget = headBudget,
        tailBudget = tailBudget,
        prefixScalarCount = prefixCount,
        suffixScalarCount = suffixCount,
    )
}

private data class Utf8TruncationCase(
    val chunks: List<String>,
    val maxOutputTokens: Long,
) {
    val combined: String get() = chunks.joinToString("")
}

private fun randomUtf8TruncationCase(random: Random): Utf8TruncationCase {
    val scalarCount = random.nextInt(1, 96)
    val scalars = List(scalarCount) { MixedUtf8Scalars[random.nextInt(MixedUtf8Scalars.size)].text }
    val chunkCount = random.nextInt(1, minOf(12, scalarCount) + 1)
    val chunks = splitListIntoRandomChunks(scalars, chunkCount, random).map { it.joinToString("") }
    val totalBytes = chunks.sumOf { it.encodeToByteArray().size }
    val budget = when (random.nextInt(6)) {
        0 -> 0L
        1 -> random.nextLong(1L, 6L)
        2 -> ((totalBytes / 4) - 1).coerceAtLeast(0).toLong()
        3 -> (totalBytes / 4).toLong()
        4 -> ((totalBytes + 3) / 4).toLong()
        else -> random.nextLong(1L, (totalBytes / 2 + 4).toLong())
    }
    return Utf8TruncationCase(chunks = chunks, maxOutputTokens = budget)
}

private fun <T> splitListIntoRandomChunks(items: List<T>, chunkCount: Int, random: Random): List<List<T>> {
    if (items.isEmpty() || chunkCount <= 1) return listOf(items)
    val cuts = mutableSetOf<Int>()
    while (cuts.size < chunkCount - 1 && cuts.size < items.size - 1) {
        cuts += random.nextInt(1, items.size)
    }
    val boundaries = listOf(0) + cuts.sorted() + listOf(items.size)
    return boundaries.zipWithNext { start, end -> items.subList(start, end) }
}

private fun shrinkUtf8TruncationCase(case: Utf8TruncationCase): Sequence<Utf8TruncationCase> = sequence {
    if (case.chunks.size > 1) {
        yield(case.copy(chunks = listOf(case.combined)))
    }
    if (case.maxOutputTokens > 0L) {
        yield(case.copy(maxOutputTokens = case.maxOutputTokens / 2L))
    }
    val scalars = splitUnicodeScalars(case.combined)
    if (scalars.size > 1) {
        val half = scalars.size / 2
        yield(case.copy(chunks = listOf(scalars.take(half).joinToString("") { it.text })))
        yield(case.copy(chunks = listOf(scalars.drop(half).joinToString("") { it.text })))
        yield(case.copy(chunks = listOf(scalars.dropLast(1).joinToString("") { it.text })))
    }
}

private fun verifyUtf8TruncationCase(case: Utf8TruncationCase) {
    val full = case.combined
    val expected = referenceTruncateUtf8(full, case.maxOutputTokens)
    val actual = full.truncateSpawnTerminalOutputToTokenBudget(case.maxOutputTokens)

    assertEquals(expected.originalTokenCount, actual.originalTokenCount, "originalTokenCount mismatch")
    assertEquals(expected.text, actual.text, "truncated text mismatch")

    // Chunk-concatenation invariance: rebuilding from different chunks must give identical output.
    val singleString = buildString {
        for (chunk in case.chunks) append(chunk)
    }
    assertEquals(actual, singleString.truncateSpawnTerminalOutputToTokenBudget(case.maxOutputTokens))

    // Valid UTF-8 boundary slicing: never introduce U+FFFD replacement characters.
    assertFalse('\uFFFD' in actual.text, "Truncation must never split a multibyte UTF-8 sequence.")
    assertTrue(full.startsWith(expected.prefix), "Prefix must be an exact codepoint prefix of input.")
    assertTrue(full.endsWith(expected.suffix), "Suffix must be an exact codepoint suffix of input.")

    if (expected.truncated) {
        val prefixBytes = expected.prefix.encodeToByteArray().size
        val suffixBytes = expected.suffix.encodeToByteArray().size
        assertTrue(prefixBytes <= expected.headBudget, "Prefix byte length must not exceed head budget.")
        assertTrue(suffixBytes <= expected.tailBudget, "Suffix byte length must not exceed tail budget.")
        assertTrue(
            prefixBytes + suffixBytes <= expected.effectiveByteBudget,
            "Head and tail retained bytes must stay within effective byte budget.",
        )
        val scalars = splitUnicodeScalars(full)
        assertTrue(
            expected.prefixScalarCount + expected.suffixScalarCount < scalars.size,
            "Head and tail must be strictly non-overlapping when output is truncated.",
        )
        if (expected.effectiveByteBudget > 0) {
            if (expected.prefixScalarCount < scalars.size) {
                assertTrue(
                    prefixBytes + scalars[expected.prefixScalarCount].utf8ByteLength > expected.headBudget,
                    "Prefix must be maximal up to the head UTF-8 boundary.",
                )
            }
            if (expected.suffixScalarCount < scalars.size) {
                val nextBack = scalars[scalars.size - 1 - expected.suffixScalarCount]
                assertTrue(
                    suffixBytes + nextBack.utf8ByteLength > expected.tailBudget,
                    "Suffix must be maximal up to the tail UTF-8 boundary.",
                )
            }
        }
    }
}

// --- StdoutSlice conservation & renderedBytes() property cases ---

private data class StdoutSliceCase(
    val head: List<Byte>,
    val tail: List<Byte>,
    val omittedByteCount: ULong,
    val offset: ULong,
    val extraTrailingBytes: ULong,
)

private fun randomStdoutSliceCase(random: Random): StdoutSliceCase {
    val headSize = random.nextInt(0, 64)
    val omitted = if (random.nextBoolean()) 0uL else random.nextLong(1L, 1_000_000L).toULong()
    val tailSize = if (omitted > 0uL) random.nextInt(0, 64) else if (random.nextInt(4) == 0) random.nextInt(0, 16) else 0
    val head = List(headSize) { random.nextInt(32, 127).toByte() }
    val tail = List(tailSize) { random.nextInt(32, 127).toByte() }
    val offset = random.nextLong(0L, 1_000_000L).toULong()
    val extraTrailing = random.nextLong(0L, 10_000L).toULong()
    return StdoutSliceCase(head, tail, omitted, offset, extraTrailing)
}

private fun shrinkStdoutSliceCase(case: StdoutSliceCase): Sequence<StdoutSliceCase> = sequence {
    if (case.offset > 0uL) yield(case.copy(offset = 0uL))
    if (case.extraTrailingBytes > 0uL) yield(case.copy(extraTrailingBytes = 0uL))
    if (case.omittedByteCount > 1uL) yield(case.copy(omittedByteCount = 1uL))
    if (case.omittedByteCount > 0uL) yield(case.copy(omittedByteCount = 0uL))
    if (case.head.isNotEmpty()) yield(case.copy(head = case.head.dropLast(1)))
    if (case.tail.isNotEmpty()) yield(case.copy(tail = case.tail.dropLast(1)))
}

private fun verifyStdoutSliceCase(case: StdoutSliceCase) {
    val headBytes = case.head.toByteArray()
    val tailBytes = case.tail.toByteArray()
    val span = headBytes.size.toULong() + case.omittedByteCount + tailBytes.size.toULong()
    val nextOffset = case.offset + span
    val totalByteCount = nextOffset + case.extraTrailingBytes
    val slice = StdoutSlice(
        head = headBytes,
        tail = tailBytes,
        omittedByteCount = case.omittedByteCount,
        offset = case.offset,
        nextOffset = nextOffset,
        totalByteCount = totalByteCount,
    )

    assertEquals(headBytes.size.toULong() + tailBytes.size.toULong(), slice.retainedByteCount)
    assertEquals(headBytes.isEmpty() && tailBytes.isEmpty() && case.omittedByteCount == 0uL, slice.isEmpty)
    assertEquals(
        expected = slice.nextOffset - slice.offset,
        actual = slice.retainedByteCount + slice.omittedByteCount,
    )

    val expectedRendered = if (case.omittedByteCount > 0uL) {
        headBytes + "\n... ${case.omittedByteCount} bytes omitted ...\n".encodeToByteArray() + tailBytes
    } else {
        headBytes + tailBytes
    }
    assertContentEquals(expectedRendered, slice.renderedBytes())

    val cloned = StdoutSlice(
        head = headBytes.copyOf(),
        tail = tailBytes.copyOf(),
        omittedByteCount = case.omittedByteCount,
        offset = case.offset,
        nextOffset = nextOffset,
        totalByteCount = totalByteCount,
    )
    assertEquals(slice, cloned)
    assertEquals(slice.hashCode(), cloned.hashCode())
}

val spawnTerminalOutputBufferPropertyTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    propertySuite(
        seeds = PropertySeeds,
        name = "truncateSpawnTerminalOutputToTokenBudget preserves valid UTF-8 boundaries, non-overlapping head/tail, and 1 MiB ceiling",
        edgeCases = mapOf(
            "empty string" to Utf8TruncationCase(listOf(""), 10L),
            "zero token budget" to Utf8TruncationCase(listOf("hello \u4f60\u597d \uD83D\uDE80"), 0L),
            "1-token budget with 4-byte emoji at both ends" to Utf8TruncationCase(
                listOf("\uD83D\uDE80middle\uD834\uDD1E"),
                1L,
            ),
            "2-token budget straddling 3-byte CJK" to Utf8TruncationCase(
                listOf("\u4f60\u597d\u4e16\u754c"),
                2L,
            ),
            "exact byte budget B-1/B/B+1" to Utf8TruncationCase(
                listOf("abcd", "\u00e9\u00e9", "\u4f60\u20ac", "\uD83D\uDE80"),
                3L,
            ),
            "multi-chunk split inside mixed UTF-8" to Utf8TruncationCase(
                listOf("a\u00e9", "\u4f60", "\uD83D\uDE80", "b\u0416\u20ac\uD834\uDD1E", "tail"),
                4L,
            ),
            "exceeds 1 MiB ceiling with Long.MAX_VALUE token budget" to Utf8TruncationCase(
                listOf(
                    "H".repeat(600_000),
                    "\u4f60".repeat(100_000),
                    "\uD83D\uDE80".repeat(50_000),
                    "T".repeat(100_000),
                ),
                Long.MAX_VALUE,
            ),
        ),
        generate = ::randomUtf8TruncationCase,
        shrink = ::shrinkUtf8TruncationCase,
        render = { "maxOutputTokens=${it.maxOutputTokens}, bytes=${it.combined.encodeToByteArray().size}, chunks=${it.chunks.size}" },
        check = ::verifyUtf8TruncationCase,
    )

    propertySuite(
        seeds = PropertySeeds,
        name = "StdoutSlice conserves offsets and renders omission markers faithfully",
        edgeCases = mapOf(
            "empty slice" to StdoutSliceCase(emptyList(), emptyList(), 0uL, 0uL, 0uL),
            "head only" to StdoutSliceCase("hello".encodeToByteArray().toList(), emptyList(), 0uL, 10uL, 5uL),
            "omitted middle with head and tail" to StdoutSliceCase(
                "head".encodeToByteArray().toList(),
                "tail".encodeToByteArray().toList(),
                838_862uL,
                0uL,
                0uL,
            ),
            "omitted middle with empty head" to StdoutSliceCase(
                emptyList(),
                "tail".encodeToByteArray().toList(),
                42uL,
                104_858uL,
                100uL,
            ),
        ),
        generate = ::randomStdoutSliceCase,
        shrink = ::shrinkStdoutSliceCase,
        render = { "head=${it.head.size}, omitted=${it.omittedByteCount}, tail=${it.tail.size}, offset=${it.offset}" },
        check = ::verifyStdoutSliceCase,
    )
}
