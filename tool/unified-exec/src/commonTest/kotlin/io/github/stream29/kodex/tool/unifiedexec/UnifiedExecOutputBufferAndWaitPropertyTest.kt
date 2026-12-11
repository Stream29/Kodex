@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.tool.unifiedexec

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.TestSuiteScope
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.shellclient.ProcessException
import io.github.stream29.kodex.utils.shellclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.ShellProcessCommand
import io.github.stream29.kodex.utils.shellclient.ShellSettings
import io.github.stream29.kodex.utils.shellclient.ShellType
import io.github.stream29.kodex.utils.shellclient.StdoutBuffer
import io.github.stream29.kodex.utils.shellclient.StdoutBufferDefaultQuotaByteCount
import io.github.stream29.kodex.utils.shellclient.StdoutBufferHeadTailRetentionPercent
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.isEmpty
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import io.github.stream29.kodex.utils.shellclient.retainedByteCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.Instant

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

private val RealBufferPropertySeeds: List<Long> = listOf(
    0L,
    42L,
    20261211L,
    0x5eedL,
)

private fun <Input> TestSuiteScope.registerPropertySuite(
    name: String,
    edgeCases: Map<String, Input> = emptyMap(),
    seeds: List<Long> = PropertySeeds,
    shrinkLimit: Int = 256,
    generate: (Random) -> Input,
    shrink: (Input) -> Sequence<Input>,
    render: (Input) -> String = { it.toString() },
    check: suspend (Input) -> Unit,
) {
    testSuite(name) {
        for ((label, input) in edgeCases) {
            test("edge $label") {
                runShrinkingProperty(
                    reproduction = "edge case: $label",
                    original = input,
                    shrinkLimit = shrinkLimit,
                    shrink = shrink,
                    render = render,
                    check = check,
                )
            }
        }
        for (seed in seeds.distinct()) {
            test("seed $seed") {
                runShrinkingProperty(
                    reproduction = "seed=$seed",
                    original = generate(Random(seed)),
                    shrinkLimit = shrinkLimit,
                    shrink = shrink,
                    render = render,
                    check = check,
                )
            }
        }
    }
}

private suspend fun <Input> runShrinkingProperty(
    reproduction: String,
    original: Input,
    shrinkLimit: Int,
    shrink: (Input) -> Sequence<Input>,
    render: (Input) -> String,
    check: suspend (Input) -> Unit,
) {
    val originalFailure = capturePropertyFailure { check(original) } ?: return
    var current = original
    var failure = originalFailure
    var remaining = shrinkLimit
    var exhausted = false
    search@ while (true) {
        for (candidate in shrink(current)) {
            if (remaining == 0) {
                exhausted = true
                break@search
            }
            remaining -= 1
            if (candidate == current) continue
            val candidateFailure = capturePropertyFailure { check(candidate) }
            if (candidateFailure != null && candidateFailure::class == originalFailure::class) {
                current = candidate
                failure = candidateFailure
                continue@search
            }
        }
        break
    }
    throw AssertionError(
        buildString {
            appendLine("Property failed ($reproduction)")
            appendLine("Original input: ${render(original)}")
            val label = if (exhausted) "Best shrunk counterexample (shrink limit reached)" else "Minimal shrunk counterexample"
            appendLine("$label: ${render(current)}")
            append("Failure: $failure")
        },
        originalFailure,
    )
}

private suspend inline fun capturePropertyFailure(block: () -> Unit): Throwable? =
    try {
        block()
        null
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: AssertionError) {
        error
    } catch (error: Exception) {
        error
    }

// --- Independent Unicode scalar / UTF-8 truncation oracle ---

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
    val cappedTokens = maxOutputTokens.coerceAtMost(UnifiedExecMaximumOutputByteCount.toLong() / 4L)
    val byteBudget = minOf(cappedTokens * 4L, UnifiedExecMaximumOutputByteCount.toLong()).toInt()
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
    val actual = full.truncateUnifiedExecOutputToTokenBudget(case.maxOutputTokens)

    assertEquals(expected.originalTokenCount, actual.originalTokenCount, "originalTokenCount mismatch")
    assertEquals(expected.text, actual.text, "truncated text mismatch")

    // Chunk-concatenation invariance: rebuilding from different chunks must give identical output.
    val singleString = buildString {
        for (chunk in case.chunks) append(chunk)
    }
    assertEquals(actual, singleString.truncateUnifiedExecOutputToTokenBudget(case.maxOutputTokens))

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

// --- Controllable virtual-clock harness for UnifiedExecToolClient timeout & slicing properties ---

private class BoundedReferenceStdoutBuffer(
    quotaByteCount: Int,
    headTailRetentionPercent: Int = StdoutBufferHeadTailRetentionPercent,
) : StdoutBuffer {
    private val headBudget: Int = ((quotaByteCount.toLong() * headTailRetentionPercent) / 100L).toInt()
    private val tailBudget: Int = ((quotaByteCount.toLong() * headTailRetentionPercent) / 100L).toInt()
    private val rawStream = mutableListOf<Byte>()
    private val mutableTotalByteCount = MutableStateFlow(0uL)
    override val totalByteCount: StateFlow<ULong> = mutableTotalByteCount.asStateFlow()
    var readCount: Int = 0
        private set

    fun append(bytes: ByteArray) {
        for (byte in bytes) rawStream += byte
        mutableTotalByteCount.value = rawStream.size.toULong()
    }

    override suspend fun read(offset: ULong, limit: UInt): StdoutSlice {
        readCount += 1
        return referenceReadBoundedSlice(
            stream = rawStream.toByteArray(),
            headBudget = headBudget,
            tailBudget = tailBudget,
            offset = offset,
            limit = limit,
        )
    }
}

internal fun referenceReadBoundedSlice(
    stream: ByteArray,
    headBudget: Int,
    tailBudget: Int,
    offset: ULong,
    limit: UInt,
): StdoutSlice {
    val total = stream.size.toULong()
    if (offset >= total) {
        return StdoutSlice(
            head = ByteArray(0),
            tail = ByteArray(0),
            omittedByteCount = 0uL,
            offset = total,
            nextOffset = total,
            totalByteCount = total,
        )
    }
    if (limit == 0u) {
        return StdoutSlice(
            head = ByteArray(0),
            tail = ByteArray(0),
            omittedByteCount = 0uL,
            offset = offset,
            nextOffset = offset,
            totalByteCount = total,
        )
    }

    val headEnd = minOf(stream.size, headBudget).toULong()
    val retainedTailCount = minOf((stream.size - headEnd.toInt()).coerceAtLeast(0), tailBudget).toULong()
    val tailStart = total - retainedTailCount

    var cursor = offset
    var remaining = limit.toULong()

    val headPart = if (cursor < headEnd) {
        val take = minOf(headEnd - cursor, remaining)
        val start = cursor.toInt()
        val end = (cursor + take).toInt()
        cursor += take
        remaining -= take
        stream.copyOfRange(start, end)
    } else {
        ByteArray(0)
    }

    if (remaining == 0uL) {
        return StdoutSlice(
            head = headPart,
            tail = ByteArray(0),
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

    val tailTake = minOf(total - cursor, remaining)
    val tailPart = if (tailTake > 0uL) {
        stream.copyOfRange(cursor.toInt(), (cursor + tailTake).toInt())
    } else {
        ByteArray(0)
    }
    val nextOffset = cursor + tailTake

    return if (omitted == 0uL) {
        StdoutSlice(
            head = headPart + tailPart,
            tail = ByteArray(0),
            omittedByteCount = 0uL,
            offset = offset,
            nextOffset = nextOffset,
            totalByteCount = total,
        )
    } else {
        StdoutSlice(
            head = headPart,
            tail = tailPart,
            omittedByteCount = omitted,
            offset = offset,
            nextOffset = nextOffset,
            totalByteCount = total,
        )
    }
}

private class PropertyProcessSession(
    parentScope: CoroutineScope,
    quotaByteCount: Int,
) : ProcessSession {
    private val sessionJob: CompletableJob = SupervisorJob(parentScope.coroutineContext[Job])
    override val scope: CoroutineScope = CoroutineScope(parentScope.coroutineContext + sessionJob)
    private val stdinChannel: Channel<String> = Channel(Channel.UNLIMITED)
    private val stdoutBuffer = BoundedReferenceStdoutBuffer(quotaByteCount = quotaByteCount)
    private val stderrBuffer = BoundedReferenceStdoutBuffer(quotaByteCount = quotaByteCount)
    private val exitCodeDeferred = CompletableDeferred<Int>()

    override val stdin: SendChannel<String> get() = stdinChannel
    override val stdout: StdoutBuffer get() = stdoutBuffer
    override val standardOutput: StdoutBuffer get() = stdoutBuffer
    override val standardError: StdoutBuffer get() = stderrBuffer
    override val exitCode: Deferred<Int> get() = exitCodeDeferred
    val stdoutReadCount: Int get() = stdoutBuffer.readCount

    var closeCount: Int = 0
        private set

    fun appendStdout(bytes: ByteArray) {
        stdoutBuffer.append(bytes)
    }

    fun drainStdin(): List<String> = buildList {
        while (true) {
            add(stdinChannel.tryReceive().getOrNull() ?: break)
        }
    }

    fun completeExit(code: Int) {
        stdinChannel.close()
        exitCodeDeferred.complete(code)
    }

    override fun close() {
        closeCount += 1
        stdinChannel.close()
        sessionJob.cancel()
    }

    suspend fun joinScope() {
        sessionJob.join()
    }
}

private class PropertyShellClient(
    parentScope: CoroutineScope,
    private val quotaByteCount: Int = StdoutBufferDefaultQuotaByteCount,
    private val onStart: PropertyProcessSession.() -> Unit = {},
) : ShellClient {
    private val clientJob: CompletableJob = SupervisorJob(parentScope.coroutineContext[Job])
    override val coroutineContext: CoroutineContext = parentScope.coroutineContext + clientJob
    val sessions: MutableList<PropertyProcessSession> = mutableListOf()

    override suspend fun start(command: ShellProcessCommand): ProcessSession {
        if (!isActive) throw ProcessException("Shell client is closed.")
        return PropertyProcessSession(this, quotaByteCount).also {
            sessions += it
            it.onStart()
        }
    }

    override fun close() {
        for (session in sessions) session.close()
        clientJob.cancel()
    }

    suspend fun closeAndJoin() {
        close()
        for (session in sessions) session.joinScope()
        clientJob.cancelAndJoin()
    }
}

private data class PropertyShellSettings(
    override val shell: Shell = Shell(type = ShellType.Sh, path = Path("/bin/sh")),
) : ShellSettings

private data class TimedChunk(
    val offsetFractionNumerator: Int,
    val offsetFractionDenominator: Int,
    val text: String,
)

private data class YieldTimeoutCase(
    val requestedYieldMillis: Long,
    val maxOutputTokens: Long,
    val preYieldChunks: List<TimedChunk>,
    val postYieldStdin: String,
    val postYieldStdout: String,
    val exitCode: Int,
    val earlyExit: Boolean,
)

private fun randomYieldTimeoutCase(random: Random): YieldTimeoutCase {
    val requestedYield = when (random.nextInt(6)) {
        0 -> 0L
        1 -> random.nextLong(1L, 250L)
        2 -> random.nextLong(250L, 12_000L)
        3 -> random.nextLong(12_000L, UnifiedExecMaximumYieldTimeMillis)
        4 -> UnifiedExecMaximumYieldTimeMillis
        else -> UnifiedExecMaximumYieldTimeMillis + random.nextLong(1L, 300_000L)
    }
    val scalarCount = random.nextInt(1, 48)
    val scalars = List(scalarCount) { MixedUtf8Scalars[random.nextInt(MixedUtf8Scalars.size)].text }
    val chunkCount = random.nextInt(1, minOf(6, scalarCount) + 1)
    val parts = splitListIntoRandomChunks(scalars, chunkCount, random).map { it.joinToString("") }
    val denominator = parts.size + 1
    val chunks = parts.mapIndexed { idx, part ->
        TimedChunk(
            offsetFractionNumerator = idx + 1,
            offsetFractionDenominator = denominator,
            text = part,
        )
    }
    val maxTokens = when (random.nextInt(4)) {
        0 -> 0L
        1 -> random.nextLong(1L, 12L)
        2 -> 10_000L
        else -> Long.MAX_VALUE
    }
    val postStdout = List(random.nextInt(1, 16)) { MixedUtf8Scalars[random.nextInt(MixedUtf8Scalars.size)].text }.joinToString("")
    return YieldTimeoutCase(
        requestedYieldMillis = requestedYield,
        maxOutputTokens = maxTokens,
        preYieldChunks = chunks,
        postYieldStdin = "input-${random.nextInt(100)}\n",
        postYieldStdout = postStdout,
        exitCode = random.nextInt(0, 128),
        earlyExit = random.nextInt(4) == 0,
    )
}

private fun shrinkYieldTimeoutCase(case: YieldTimeoutCase): Sequence<YieldTimeoutCase> = sequence {
    if (case.earlyExit) yield(case.copy(earlyExit = false))
    if (case.preYieldChunks.size > 1) {
        val merged = case.preYieldChunks.joinToString("") { it.text }
        yield(case.copy(preYieldChunks = listOf(TimedChunk(1, 2, merged))))
    }
    if (case.requestedYieldMillis > UnifiedExecMinimumYieldTimeMillis) {
        yield(case.copy(requestedYieldMillis = UnifiedExecMinimumYieldTimeMillis))
    }
    if (case.maxOutputTokens > 4L) {
        yield(case.copy(maxOutputTokens = 4L))
    }
}

private suspend fun TestScope.verifyYieldTimeoutCase(case: YieldTimeoutCase) {
    val effectiveYield = normalizedExecYieldTimeMillis(case.requestedYieldMillis, execCommandHostPlatform)
    val expectedPreOutput = case.preYieldChunks.joinToString("") { it.text }

    // Run 1: phased chunked delivery.
    val chunkedOutput = executeVirtualYieldScenario(case, effectiveYield, singleChunk = false)
    // Run 2: single-chunk delivery of identical bytes before timeout/exit.
    val singleChunkOutput = executeVirtualYieldScenario(case, effectiveYield, singleChunk = true)

    assertEquals(singleChunkOutput.exitCode, chunkedOutput.exitCode)
    assertEquals(singleChunkOutput.originalTokenCount, chunkedOutput.originalTokenCount)
    assertEquals(singleChunkOutput.output, chunkedOutput.output)

    val expectedTruncated = expectedPreOutput.truncateUnifiedExecOutputToTokenBudget(case.maxOutputTokens)
    assertEquals(expectedTruncated.text, chunkedOutput.output)
    assertEquals(expectedTruncated.originalTokenCount, chunkedOutput.originalTokenCount)
    assertFalse('\uFFFD' in chunkedOutput.output)
}

private suspend fun TestScope.executeVirtualYieldScenario(
    case: YieldTimeoutCase,
    effectiveYield: Long,
    singleChunk: Boolean,
): UnifiedExecOutput {
    val shellClient = PropertyShellClient(this)
    val client = UnifiedExecToolClient(
        workingDirectoryProvider = { Path(".") },
        settingsProvider = { PropertyShellSettings() },
        shellClient = shellClient,
    )
    try {
        val startedAt = currentTime
        val execDeferred = async(start = CoroutineStart.UNDISPATCHED) {
            client.execCommand(
                ExecCommandArguments(
                    command = "property-cmd",
                    name = "Check yield timeout semantics",
                    yieldTimeMillis = case.requestedYieldMillis,
                    maxOutputTokens = case.maxOutputTokens,
                ),
            )
        }
        runCurrent()
        val session = shellClient.sessions.single()

        if (singleChunk) {
            session.appendStdout(case.preYieldChunks.joinToString("") { it.text }.encodeToByteArray())
            runCurrent()
        } else {
            var elapsed = 0L
            for (chunk in case.preYieldChunks) {
                val target = ((effectiveYield - 1L) * chunk.offsetFractionNumerator) / chunk.offsetFractionDenominator
                val delta = (target - elapsed).coerceAtLeast(0L)
                if (delta > 0L) {
                    advanceTimeBy(delta)
                    elapsed += delta
                }
                session.appendStdout(chunk.text.encodeToByteArray())
                runCurrent()
                assertFalse(
                    execDeferred.isCompleted,
                    "Stdout arrival at +$elapsed ms must not end exec_command wait before $effectiveYield ms.",
                )
            }
        }

        if (case.earlyExit) {
            val remainingBeforeExit = (effectiveYield - 1L - (currentTime - startedAt)).coerceAtLeast(0L)
            if (remainingBeforeExit > 0L) {
                advanceTimeBy(remainingBeforeExit)
                runCurrent()
            }
            assertFalse(execDeferred.isCompleted, "Process has not exited and yield timeout has not elapsed.")
            session.completeExit(case.exitCode)
            runCurrent()
            assertTrue(execDeferred.isCompleted)
            val result = execDeferred.await()
            assertEquals(case.exitCode, result.exitCode)
            assertNull(result.terminalId)
            assertTrue(session.closeCount > 0, "Early-exited session must be closed after returning.")
            assertTrue(client.activeSessions.value.isEmpty())
            assertFalse(client.hasActiveResidencyClaim)
            return result
        }

        // Advance to exact yield boundary - 1 ms: must still be waiting and process alive.
        val untilBoundaryMinusOne = (effectiveYield - 1L - (currentTime - startedAt)).coerceAtLeast(0L)
        if (untilBoundaryMinusOne > 0L) {
            advanceTimeBy(untilBoundaryMinusOne)
            runCurrent()
        }
        assertFalse(execDeferred.isCompleted, "Wait must stay open at ${effectiveYield - 1L} ms.")
        assertEquals(0, session.closeCount, "Process must remain alive before yield timeout.")
        assertTrue(session.scope.isActive)

        // Advance final 1 ms: timeout closes wait WITHOUT killing process!
        advanceTimeBy(1L)
        runCurrent()
        assertTrue(execDeferred.isCompleted, "Wait must close at exact $effectiveYield ms.")
        val result = execDeferred.await()
        val terminalId = assertNotNull(result.terminalId, "Timed-out exec_command must expose terminalId.")
        assertNull(result.exitCode, "Timed-out exec_command must report null exitCode.")
        assertEquals(0, session.closeCount, "Timeout must close wait without killing the process.")
        assertTrue(session.scope.isActive, "Process scope must remain active after yield timeout.")
        assertTrue(client.hasActiveResidencyClaim, "Active yielded process must retain residency claim.")

        val managed = assertNotNull(client.activeSessions.value[terminalId])
        val snapshot = managed.readOutput(offset = 0uL, limit = UInt.MAX_VALUE)
        assertEquals(
            snapshot.nextOffset - snapshot.offset,
            snapshot.retainedByteCount + snapshot.omittedByteCount,
        )

        // Process remains interactive after yield timeout.
        managed.writeStdin(case.postYieldStdin)
        assertEquals(listOf(case.postYieldStdin), session.drainStdin())
        session.appendStdout(case.postYieldStdout.encodeToByteArray())
        val deltaSlice = managed.readOutput(offset = snapshot.nextOffset, limit = UInt.MAX_VALUE)
        assertEquals(case.postYieldStdout, deltaSlice.renderedBytes().decodeToString())
        assertEquals(
            deltaSlice.nextOffset - deltaSlice.offset,
            deltaSlice.retainedByteCount + deltaSlice.omittedByteCount,
        )

        // Post-yield exit retains session for 10 minutes then evicts.
        session.completeExit(case.exitCode)
        runCurrent()
        assertEquals(case.exitCode, managed.exitCode.value)
        assertFalse(client.hasActiveResidencyClaim)
        assertTrue(terminalId in client.activeSessions.value)

        advanceTimeBy(UnifiedExecCompletedSessionRetentionMillis - 1L)
        runCurrent()
        assertTrue(terminalId in client.activeSessions.value)

        advanceTimeBy(1L)
        runCurrent()
        assertFalse(terminalId in client.activeSessions.value)
        return result
    } finally {
        client.close()
        shellClient.closeAndJoin()
    }
}

// --- Real production 1 MiB StdoutBuffer verification (shared between jvmTest and posixTest) ---

internal fun TestSuiteScope.registerReal1MiBStdoutBufferProperties(shell: Shell) {
    val headBudget = (StdoutBufferDefaultQuotaByteCount.toLong() * StdoutBufferHeadTailRetentionPercent / 100L).toInt()
    val tailBudget = headBudget
    val fullRetainedThreshold = headBudget + tailBudget // 209,714 bytes for 1 MiB @ 10%+10%

    test("1 MiB production StdoutBuffer constants match 10% head and 10% tail") {
        assertEquals(1_048_576, StdoutBufferDefaultQuotaByteCount)
        assertEquals(10, StdoutBufferHeadTailRetentionPercent)
        assertEquals(104_857, headBudget)
        assertEquals(209_714, fullRetainedThreshold)
    }

    test("exact 209714-byte retention boundary omits zero bytes and 209715 omits exactly 1 non-overlapping byte") {
        val exactPayload = deterministicAsciiBytes(fullRetainedThreshold, seed = 1001L)
        val overflowPayload = deterministicAsciiBytes(fullRetainedThreshold + 1, seed = 1002L)

        withRealPipeSession(shell, listOf(exactPayload)) { buffer ->
            val slice = buffer.read(offset = 0uL, limit = UInt.MAX_VALUE)
            assertEquals(fullRetainedThreshold.toULong(), slice.totalByteCount)
            assertEquals(0uL, slice.omittedByteCount)
            assertContentEquals(exactPayload, slice.head)
            assertTrue(slice.tail.isEmpty())
            assertEquals(slice.nextOffset - slice.offset, slice.retainedByteCount + slice.omittedByteCount)
        }

        withRealPipeSession(shell, listOf(overflowPayload)) { buffer ->
            val slice = buffer.read(offset = 0uL, limit = UInt.MAX_VALUE)
            assertEquals((fullRetainedThreshold + 1).toULong(), slice.totalByteCount)
            assertEquals(1uL, slice.omittedByteCount)
            assertEquals(headBudget, slice.head.size)
            assertEquals(tailBudget, slice.tail.size)
            assertContentEquals(overflowPayload.copyOfRange(0, headBudget), slice.head)
            assertContentEquals(
                overflowPayload.copyOfRange(overflowPayload.size - tailBudget, overflowPayload.size),
                slice.tail,
            )
            assertEquals(slice.nextOffset - slice.offset, slice.retainedByteCount + slice.omittedByteCount)
        }
    }

    registerPropertySuite(
        name = "real 1 MiB StdoutBuffer chunking equivalence, 10% head/tail retention, and omitted-byte conservation",
        edgeCases = mapOf(
            "above 1 MiB boundary (1048576 + 137 bytes)" to RealBufferChunkingCase(
                payloadSize = StdoutBufferDefaultQuotaByteCount + 137,
                payloadSeed = 777L,
                chunkSizes = listOf(1, 3, 17, 104_836, 5, 104_852, 4_096, 65_536, 131_072),
                walkLimitSeed = 888L,
            ),
        ),
        seeds = RealBufferPropertySeeds,
        shrinkLimit = 16,
        generate = { random ->
            val size = fullRetainedThreshold + random.nextInt(1, 180_000)
            val chunkSizes = List(random.nextInt(4, 18)) {
                when (random.nextInt(4)) {
                    0 -> random.nextInt(1, 32)
                    1 -> random.nextInt(32, 4_096)
                    2 -> random.nextInt(4_096, 32_768)
                    else -> random.nextInt(32_768, 96_000)
                }
            }
            RealBufferChunkingCase(
                payloadSize = size,
                payloadSeed = random.nextLong(),
                chunkSizes = chunkSizes,
                walkLimitSeed = random.nextLong(),
            )
        },
        shrink = { case ->
            sequence {
                if (case.chunkSizes.size > 2) {
                    yield(case.copy(chunkSizes = case.chunkSizes.dropLast(1)))
                }
                if (case.payloadSize > fullRetainedThreshold + 16) {
                    yield(case.copy(payloadSize = fullRetainedThreshold + 16))
                }
            }
        },
        render = { "size=${it.payloadSize}, chunks=${it.chunkSizes.size}, payloadSeed=${it.payloadSeed}" },
    ) { case ->
        val payload = deterministicAsciiBytes(case.payloadSize, case.payloadSeed)
        val multiChunks = partitionBytesByPattern(payload, case.chunkSizes)
        val probePoints = buildProbeGrid(payload.size.toULong(), headBudget.toULong(), tailBudget.toULong())

        val singleSlices = withRealPipeSession(shell, listOf(payload)) { buffer ->
            probePoints.map { (offset, limit) -> buffer.read(offset = offset, limit = limit) }
        }
        withRealPipeSession(shell, multiChunks) { buffer ->
            val chunkedSlices = probePoints.map { (offset, limit) -> buffer.read(offset = offset, limit = limit) }

            // 1. Different write chunkings produce bit-for-bit identical slices for every (offset, limit).
            for (i in probePoints.indices) {
                val (offset, limit) = probePoints[i]
                val oracle = referenceReadBoundedSlice(payload, headBudget, tailBudget, offset, limit)
                assertEquals(oracle, singleSlices[i], "Single-write slice diverged from oracle at ($offset, $limit)")
                assertEquals(singleSlices[i], chunkedSlices[i], "Chunked-write slice diverged at ($offset, $limit)")
                assertEquals(
                    chunkedSlices[i].nextOffset - chunkedSlices[i].offset,
                    chunkedSlices[i].retainedByteCount + chunkedSlices[i].omittedByteCount,
                    "Per-slice byte conservation failed at ($offset, $limit)",
                )
            }

            // 2. Non-overlapping 10% head + 10% tail and exact omitted-byte conservation.
            val full = buffer.read(offset = 0uL, limit = UInt.MAX_VALUE)
            val expectedOmitted = (payload.size - fullRetainedThreshold).toULong()
            assertEquals(payload.size.toULong(), full.totalByteCount)
            assertEquals(headBudget, full.head.size)
            assertEquals(tailBudget, full.tail.size)
            assertEquals(expectedOmitted, full.omittedByteCount)
            assertContentEquals(payload.copyOfRange(0, headBudget), full.head)
            assertContentEquals(payload.copyOfRange(payload.size - tailBudget, payload.size), full.tail)

            // 3. Full sequential cursor walk with random limits conserves total bytes and drops/duplicates nothing.
            val walkRandom = Random(case.walkLimitSeed)
            var cursor = 0uL
            var walkedOmitted = 0uL
            val collectedRetained = mutableListOf<Byte>()
            while (cursor < full.totalByteCount) {
                val limit = walkRandom.nextInt(1, 32_768).toUInt()
                val step = buffer.read(offset = cursor, limit = limit)
                assertEquals(cursor, step.offset)
                assertTrue(step.nextOffset > cursor, "Cursor must advance monotonically.")
                assertTrue(step.retainedByteCount <= limit.toULong())
                assertEquals(
                    step.nextOffset - step.offset,
                    step.retainedByteCount + step.omittedByteCount,
                )
                for (b in step.head) collectedRetained += b
                for (b in step.tail) collectedRetained += b
                walkedOmitted += step.omittedByteCount
                cursor = step.nextOffset
            }
            assertEquals(full.totalByteCount, collectedRetained.size.toULong() + walkedOmitted)
            assertEquals(expectedOmitted, walkedOmitted)
            assertContentEquals(full.head + full.tail, collectedRetained.toByteArray())

            // 4. Non-destructive: re-reading from offset 0 returns the exact same slice.
            assertEquals(full, buffer.read(offset = 0uL, limit = UInt.MAX_VALUE))
        }
    }

    test("real StdoutBuffer preserves raw multibyte UTF-8 across arbitrary read slices and safe token truncation") {
        val utf8Text = buildString {
            repeat(500) { idx ->
                append("line-$idx: \u00e9\u0416\u4f60\u20ac\uD83D\uDE80\uD834\uDD1E\n")
            }
        }
        val rawBytes = utf8Text.encodeToByteArray()
        assertTrue(rawBytes.size < fullRetainedThreshold)
        // Send valid UTF-8 text chunks (the process echoes raw bytes; we split reads at mid-codepoint offsets).
        val textChunks = splitListIntoRandomChunks(splitUnicodeScalars(utf8Text), 9, Random(55L))
            .map { scalars -> scalars.joinToString("") { it.text }.encodeToByteArray() }

        withRealPipeSession(shell, textChunks) { buffer ->
            val reassembled = mutableListOf<Byte>()
            var cursor = 0uL
            val stepLimits = listOf(1u, 2u, 3u, 5u, 7u, 13u, 29u, 512u)
            var stepIndex = 0
            while (cursor < rawBytes.size.toULong()) {
                val slice = buffer.read(offset = cursor, limit = stepLimits[stepIndex % stepLimits.size])
                assertEquals(0uL, slice.omittedByteCount)
                assertEquals(slice.nextOffset - slice.offset, slice.retainedByteCount)
                for (b in slice.head) reassembled += b
                cursor = slice.nextOffset
                stepIndex += 1
            }
            assertContentEquals(rawBytes, reassembled.toByteArray())

            val fullRendered = buffer.read(offset = 0uL, limit = UInt.MAX_VALUE).renderedBytes().decodeToString()
            assertEquals(utf8Text, fullRendered)
            for (budget in listOf(0L, 1L, 3L, 17L, 100L)) {
                val truncated = fullRendered.truncateUnifiedExecOutputToTokenBudget(budget)
                val oracle = referenceTruncateUtf8(fullRendered, budget)
                assertEquals(oracle.text, truncated.text)
                assertEquals(oracle.originalTokenCount, truncated.originalTokenCount)
                assertFalse('\uFFFD' in truncated.text)
            }
        }
    }
}

private data class RealBufferChunkingCase(
    val payloadSize: Int,
    val payloadSeed: Long,
    val chunkSizes: List<Int>,
    val walkLimitSeed: Long,
)

private fun deterministicAsciiBytes(size: Int, seed: Long): ByteArray {
    val random = Random(seed)
    val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_."
    return ByteArray(size) { alphabet[random.nextInt(alphabet.length)].code.toByte() }
}

private fun partitionBytesByPattern(bytes: ByteArray, pattern: List<Int>): List<ByteArray> = buildList {
    var index = 0
    var p = 0
    while (index < bytes.size) {
        val len = pattern[p % pattern.size].coerceAtLeast(1)
        val end = minOf(bytes.size, index + len)
        add(bytes.copyOfRange(index, end))
        index = end
        p += 1
    }
}

private fun buildProbeGrid(total: ULong, headBudget: ULong, tailBudget: ULong): List<Pair<ULong, UInt>> {
    val tailStart = if (total > headBudget + tailBudget) total - tailBudget else headBudget
    val offsets = listOf(
        0uL,
        1uL,
        headBudget / 2uL,
        (headBudget - 1uL).coerceAtLeast(0uL),
        headBudget,
        headBudget + 1uL,
        (headBudget + tailStart) / 2uL,
        (tailStart - 1uL).coerceAtLeast(0uL),
        tailStart,
        tailStart + 1uL,
        (total - 1uL).coerceAtLeast(0uL),
        total,
        total + 64uL,
    ).distinct()
    val limits = listOf(0u, 1u, 17u, 1_024u, UInt.MAX_VALUE)
    return buildList {
        for (offset in offsets) {
            for (limit in limits) {
                add(offset to limit)
            }
        }
    }
}

private suspend fun <R> withRealPipeSession(
    shell: Shell,
    utf8Chunks: List<ByteArray>,
    block: suspend (StdoutBuffer) -> R,
): R {
    val clientJob = SupervisorJob(currentCoroutineContext()[Job])
    val shellClient = CoroutineScope(currentCoroutineContext() + clientJob).defaultSystemShellClient()
    var session: ProcessSession? = null
    try {
        val commandText = if (shell.type == ShellType.PowerShell) {
            "[Console]::OpenStandardInput().CopyTo([Console]::OpenStandardOutput())"
        } else {
            "cat"
        }
        val started = withTimeout(30.seconds) {
            shellClient.start(
                ShellProcessCommand(
                    command = commandText,
                    workingDirectory = Path("."),
                    shell = shell,
                    login = false,
                    tty = false,
                ),
            )
        }
        session = started
        withTimeout(30.seconds) {
            for (chunk in utf8Chunks) {
                started.stdin.send(chunk.decodeToString())
            }
            started.stdin.close()
            assertEquals(0, started.exitCode.await(), "Pipe echo process must exit cleanly.")
        }
        return block(started.stdout)
    } finally {
        withContext(NonCancellable) {
            session?.close()
            shellClient.close()
            clientJob.cancelAndJoin()
        }
    }
}

// --- Registered commonTest suites (run on BOTH jvmTest and macosArm64Test) ---

val unifiedExecOutputBufferPropertyTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    registerPropertySuite(
        name = "truncateUnifiedExecOutputToTokenBudget preserves valid UTF-8 boundaries, non-overlapping head/tail, and 1 MiB ceiling",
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

    registerPropertySuite(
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

val unifiedExecTimeoutAndChunkingPropertyTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    registerPropertySuite(
        name = "exec_command timeout closes wait without killing process and is chunking-invariant",
        edgeCases = mapOf(
            "below minimum yield clamps to host minimum" to YieldTimeoutCase(
                requestedYieldMillis = 0L,
                maxOutputTokens = 10_000L,
                preYieldChunks = listOf(TimedChunk(1, 3, "boot-"), TimedChunk(2, 3, "\u4f60\u597d\uD83D\uDE80")),
                postYieldStdin = "next\n",
                postYieldStdout = "after-yield\n",
                exitCode = 0,
                earlyExit = false,
            ),
            "above 10-minute ceiling clamps to 600000 ms" to YieldTimeoutCase(
                requestedYieldMillis = 1_200_000L,
                maxOutputTokens = 4L,
                preYieldChunks = listOf(TimedChunk(1, 2, "0123456789\u4f60\u597d\uD83D\uDE80abcdef")),
                postYieldStdin = "go\n",
                postYieldStdout = "done\n",
                exitCode = 7,
                earlyExit = false,
            ),
            "early exit closes session before timeout" to YieldTimeoutCase(
                requestedYieldMillis = 60_000L,
                maxOutputTokens = 10_000L,
                preYieldChunks = listOf(TimedChunk(1, 3, "step1\n"), TimedChunk(2, 3, "step2\n")),
                postYieldStdin = "",
                postYieldStdout = "",
                exitCode = 3,
                earlyExit = true,
            ),
        ),
        generate = ::randomYieldTimeoutCase,
        shrink = ::shrinkYieldTimeoutCase,
        render = {
            "yield=${it.requestedYieldMillis}, maxTokens=${it.maxOutputTokens}, " +
                "chunks=${it.preYieldChunks.size}, earlyExit=${it.earlyExit}"
        },
    ) { case ->
        runTest {
            verifyYieldTimeoutCase(case)
        }
    }

    test("timeout keeps process alive whereas cancelling exec_command closes the process") {
        runTest {
            val shellClient = PropertyShellClient(this)
            val client = UnifiedExecToolClient(
                workingDirectoryProvider = { Path(".") },
                settingsProvider = { PropertyShellSettings() },
                shellClient = shellClient,
            )
            try {
                val effectiveYield = normalizedExecYieldTimeMillis(1_000L, execCommandHostPlatform)
                val timedOut = async(start = CoroutineStart.UNDISPATCHED) {
                    client.execCommand(
                        ExecCommandArguments(
                            command = "keep-running",
                            name = "Check timeout survival",
                            yieldTimeMillis = effectiveYield,
                        ),
                    )
                }
                val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
                    client.execCommand(
                        ExecCommandArguments(
                            command = "cancel-me",
                            name = "Check cancellation cleanup",
                            yieldTimeMillis = effectiveYield,
                        ),
                    )
                }
                runCurrent()
                val timedOutSession = shellClient.sessions[0]
                val cancelledSession = shellClient.sessions[1]

                advanceTimeBy(effectiveYield / 2L)
                runCurrent()
                cancelled.cancelAndJoin()
                runCurrent()
                assertTrue(cancelledSession.closeCount > 0, "Cancelled wait must close its session.")
                assertFalse(cancelledSession.scope.isActive)
                assertEquals(0, timedOutSession.closeCount, "Sibling session must be unaffected.")

                advanceTimeBy(effectiveYield - effectiveYield / 2L)
                runCurrent()
                val output = timedOut.await()
                val terminalId = assertNotNull(output.terminalId)
                assertNull(output.exitCode)
                assertEquals(0, timedOutSession.closeCount, "Timeout must not kill the process.")
                assertTrue(timedOutSession.scope.isActive)
                assertEquals(setOf(terminalId), client.activeSessions.value.keys)
            } finally {
                client.close()
                shellClient.closeAndJoin()
            }
        }
    }
}

private suspend fun TestScope.withLocalSpawnClient(
    onStart: PropertyProcessSession.() -> Unit = {},
    block: suspend (UnifiedExecToolClient, PropertyShellClient) -> Unit,
) {
    val shellClient = PropertyShellClient(this, onStart = onStart)
    val client = UnifiedExecToolClient(
        workingDirectoryProvider = { Path(".") },
        settingsProvider = { PropertyShellSettings() },
        shellClient = shellClient,
    )
    try {
        block(client, shellClient)
    } finally {
        client.close()
        shellClient.closeAndJoin()
    }
}

private fun spawnTestArguments(
    timeout: Long,
    maxOutputTokens: Long = UnifiedExecDefaultMaxOutputTokens,
): SpawnTerminalArguments = SpawnTerminalArguments(
    cmd = "property-cmd",
    name = "Check local terminal start",
    timeout = timeout,
    maxOutputTokens = maxOutputTokens,
)

private suspend fun UnifiedExecClient.snapshotAfterElapsed(
    terminalId: EnvironmentTerminalRef,
    maxOutputTokens: Long,
    elapsed: Duration,
    timedOut: Boolean,
): UnifiedExecOutput {
    // Snapshot uses the system clock, not the test scheduler. Bracket the read instead of sleeping.
    val before = Clock.System.now()
    val startedAt = before - elapsed
    val snapshot = assertNotNull(snapshotTerminal(terminalId, maxOutputTokens, startedAt, timedOut))
    val after = (Clock.System.now() - startedAt).coerceAtLeast(Duration.ZERO)
    val bounds = minOf(elapsed, after).toDouble(DurationUnit.SECONDS)..maxOf(elapsed, after).toDouble(DurationUnit.SECONDS)
    assertTrue(snapshot.wallTimeSeconds in bounds, "Expected wall time in $bounds; got ${snapshot.wallTimeSeconds}.")
    return snapshot
}

val unifiedExecLocalSpawnAndSnapshotTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("positive timeout registers a running terminal without waiting or reading output") {
        runTest {
            withLocalSpawnClient(onStart = { appendStdout("ready".encodeToByteArray()) }) { client, shellClient ->
                val spawn = async(start = CoroutineStart.UNDISPATCHED) {
                    client.spawnTerminal(spawnTestArguments(timeout = 30L))
                }
                runCurrent()
                assertTrue(spawn.isCompleted, "Local spawn must not wait for the caller's timeout.")

                val started = spawn.await()
                val process = shellClient.sessions.single()
                assertNull(started.immediateResult)
                assertEquals(0, process.stdoutReadCount)
                assertFalse(process.exitCode.isCompleted)
                assertTrue(assertNotNull(client.activeSessions.value[started.terminalId]).isAlive)
            }
        }
    }

    for (timeout in listOf(30L, 0L)) {
        test("timeout=$timeout returns a completed start immediately with its registered terminal ID") {
            runTest {
                withLocalSpawnClient(
                    onStart = {
                        appendStdout("abcdefghijkl".encodeToByteArray())
                        completeExit(7)
                    },
                ) { client, _ ->
                    val before = currentTime
                    val started = client.spawnTerminal(spawnTestArguments(timeout, maxOutputTokens = 1L))
                    val result = assertNotNull(started.immediateResult)

                    assertEquals(before, currentTime)
                    assertEquals(started.terminalId, assertNotNull(result.terminalId))
                    assertEquals(TerminalExecutionStatus.Exited, result.status)
                    assertEquals(7, result.exitCode)
                    assertFalse(result.timedOut)
                    assertEquals("ab...2 tokens truncated...kl", result.output)
                    assertEquals(3L, result.originalTokenCount)
                    assertEquals(7, assertNotNull(client.activeSessions.value[started.terminalId]).exitCode.value)
                }
            }
        }
    }

    test("zero timeout returns running output without marking the terminal timed out") {
        runTest {
            withLocalSpawnClient(onStart = { appendStdout("live".encodeToByteArray()) }) { client, shellClient ->
                val before = currentTime
                val started = client.spawnTerminal(spawnTestArguments(timeout = 0L))
                val result = assertNotNull(started.immediateResult)

                assertEquals(before, currentTime)
                assertEquals(started.terminalId, result.terminalId)
                assertEquals(TerminalExecutionStatus.Running, result.status)
                assertNull(result.exitCode)
                assertFalse(result.timedOut)
                assertEquals("live", result.output)
                assertEquals(0, shellClient.sessions.single().closeCount)
            }
        }
    }

    test("snapshots preserve running and exited output, report elapsed time, and never kill on timeout") {
        runTest {
            withLocalSpawnClient { client, shellClient ->
                val started = client.spawnTerminal(spawnTestArguments(timeout = 30L))
                val process = shellClient.sessions.single()
                process.appendStdout("abcdefghijkl".encodeToByteArray())

                val running = client.snapshotAfterElapsed(
                    started.terminalId, maxOutputTokens = 1L, elapsed = 1_250L.milliseconds, timedOut = true,
                )
                assertEquals(started.terminalId, running.terminalId)
                assertEquals(TerminalExecutionStatus.Running, running.status)
                assertNull(running.exitCode)
                assertTrue(running.timedOut)
                assertEquals("ab...2 tokens truncated...kl", running.output)
                assertEquals(3L, running.originalTokenCount)
                assertEquals(0, process.closeCount)
                assertTrue(process.scope.isActive)

                val runningAgain = client.snapshotAfterElapsed(
                    started.terminalId, maxOutputTokens = 3L, elapsed = 1_500L.milliseconds, timedOut = false,
                )
                assertEquals("abcdefghijkl", runningAgain.output)
                assertFalse(runningAgain.timedOut)

                process.appendStdout("mnop".encodeToByteArray())
                process.completeExit(9)
                runCurrent()

                val exited = client.snapshotAfterElapsed(
                    started.terminalId, maxOutputTokens = 2L, elapsed = 2.seconds, timedOut = true,
                )
                assertEquals(started.terminalId, exited.terminalId)
                assertEquals(TerminalExecutionStatus.Exited, exited.status)
                assertEquals(9, exited.exitCode)
                assertTrue(exited.timedOut)
                assertEquals("abcd...2 tokens truncated...mnop", exited.output)
                assertEquals(4L, exited.originalTokenCount)

                val exitedAgain = client.snapshotAfterElapsed(
                    started.terminalId, maxOutputTokens = 4L, elapsed = 3.seconds, timedOut = false,
                )
                assertEquals("abcdefghijklmnop", exitedAgain.output)
                assertFalse(exitedAgain.timedOut)
            }
        }
    }

    test("snapshot returns null for an unknown terminal and for a terminal whose retention expired") {
        runTest {
            withLocalSpawnClient(onStart = { completeExit(0) }) { client, _ ->
                val startedAt = Instant.fromEpochMilliseconds(currentTime)
                val unknown = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
                assertNull(client.snapshotTerminal(unknown, 1L, startedAt, timedOut = false))

                val started = client.spawnTerminal(spawnTestArguments(timeout = 30L))
                advanceTimeBy(UnifiedExecCompletedSessionRetentionMillis - 1L)
                runCurrent()
                assertNotNull(client.snapshotTerminal(started.terminalId, 1L, startedAt, timedOut = false))

                advanceTimeBy(1L)
                runCurrent()
                assertNull(client.snapshotTerminal(started.terminalId, 1L, startedAt, timedOut = false))
            }
        }
    }
}
