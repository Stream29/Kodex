package io.github.stream29.kodex.tool.spawnterminal

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.testmodeldsl.propertySuite
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private data class OutputCase(val text: String, val tokens: Long)

private val alphabet = listOf("a", "Z", "0", "\n", "é", "Ж", "你", "€", "🚀", "𝄞")

private fun generateOutput(random: Random): OutputCase {
    val text = buildString {
        repeat(random.nextInt(1, 96)) { append(alphabet.random(random)) }
    }
    val bytes = text.encodeToByteArray().size
    val tokens = when (random.nextInt(6)) {
        0 -> 0L
        1 -> random.nextLong(1L, 6L)
        2 -> (bytes / 4 - 1).coerceAtLeast(0).toLong()
        3 -> bytes / 4L
        4 -> (bytes + 3L) / 4L
        else -> random.nextLong(1L, bytes / 2L + 4L)
    }
    return OutputCase(text, tokens)
}

private fun shrinkOutput(case: OutputCase): Sequence<OutputCase> = sequence {
    if (case.tokens > 0) yield(case.copy(tokens = case.tokens / 2))
    val text = case.text
    var middle = text.length / 2
    if (middle > 0 && text[middle].isLowSurrogate()) middle++
    if (middle in 1 until text.length) {
        yield(case.copy(text = text.take(middle)))
        yield(case.copy(text = text.drop(middle)))
    }
}

private fun verifyOutput(case: OutputCase) {
    val (text, tokens) = case
    val bytes = text.encodeToByteArray().size
    val budget = tokens.coerceAtMost(262_144L).toInt() * 4
    val split = text.splitSpawnTerminalOutput(tokens)
    assertEquals((bytes + 3L) / 4L, split.originalTokenCount)
    val overflow = bytes - budget
    assertEquals(if (overflow > 0) (overflow + 3L) / 4L else null, split.omittedTokens)
    if (bytes <= budget) {
        assertEquals(text, text.truncateSpawnTerminalOutputToTokenBudget(tokens).text)
        return
    }

    val head = split.prefix
    val tail = split.suffix
    assertTrue(text.startsWith(head) && text.endsWith(tail))
    assertTrue(head.length + tail.length < text.length)
    val headBytes = head.encodeToByteArray(throwOnInvalidSequence = true).size
    val tailBytes = tail.encodeToByteArray(throwOnInvalidSequence = true).size
    val half = budget / 2
    assertTrue(headBytes <= half && tailBytes <= half)

    // Extending either retained part by one scalar must exceed its half.
    val start = head.length
    val end = text.length - tail.length
    val next = start + if (text[start].isHighSurrogate()) 2 else 1
    val previous = end - if (text[end - 1].isLowSurrogate()) 2 else 1
    assertTrue(headBytes + text.encodeToByteArray(start, next).size > half)
    assertTrue(tailBytes + text.encodeToByteArray(previous, end).size > half)
}

val spawnTerminalOutputBufferPropertyTest by testSuite {
    propertySuite(
        seeds = listOf(0L, 1L, -1L, 42L, 101L, 256L, 1337L, 31337L, 20261211L, 0x5eedL, 999_983L, -20261211L),
        name = "UTF-8 halves are maximal and disjoint under the 1 MiB ceiling",
        edgeCases = mapOf(
            "empty" to OutputCase("", 0L),
            "zero budget" to OutputCase("hello 你好 🚀", 0L),
            "neither end fits" to OutputCase("🚀middle𝄞", 1L),
            "alignment loss is not budget overflow" to OutputCase("你abcd好", 1L),
            "three-byte scalars" to OutputCase("你好世界", 2L),
            "exact fit" to OutputCase("aé你🚀Ж", 3L),
            "ceiling before multiplication" to OutputCase(
                "H".repeat(600_000) + "你".repeat(100_000) + "🚀".repeat(50_000) + "T".repeat(100_000),
                Long.MAX_VALUE,
            ),
        ),
        generate = ::generateOutput,
        shrink = ::shrinkOutput,
        render = { "tokens=${it.tokens}, bytes=${it.text.encodeToByteArray().size}" },
        check = ::verifyOutput,
    )
}
