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

private data class MarkerCutCase(
    val headLength: Int,
    val tailLength: Int,
    val markerLength: Int,
    val cutStart: Int,
    val cutEnd: Int,
    val spoofInBody: Boolean = false,
)

private fun buildSyntheticBody(length: Int, base: Char): String =
    CharArray(length) { index -> base + (index % 12) }.concatToString()

private fun buildSpoofedBody(length: Int, marker: String, base: Char): String {
    val body = buildSyntheticBody(length, base)
    return if (length >= marker.length + 2) {
        body.substring(0, 1) + marker + body.substring(1 + marker.length)
    } else {
        body
    }
}

private fun countOccurrences(text: String, target: String): Int {
    var count = 0
    var index = 0
    while (true) {
        val found = text.indexOf(target, startIndex = index)
        if (found < 0) return count
        count += 1
        index = found + target.length
    }
}

private fun generateMarkerCut(random: Random): MarkerCutCase {
    val headLength = if (random.nextInt(5) == 0) 0 else random.nextInt(1, 24)
    val tailLength = if (random.nextInt(5) == 0) 0 else random.nextInt(1, 24)
    val markerLength = random.nextInt(1, 12)
    val total = headLength + markerLength + tailLength
    val cutStart = random.nextInt(0, total)
    val cutEnd = random.nextInt(cutStart + 1, total + 1)
    return MarkerCutCase(headLength, tailLength, markerLength, cutStart, cutEnd)
}

private fun shrinkMarkerCut(case: MarkerCutCase): Sequence<MarkerCutCase> = sequence {
    if (case.cutStart == case.cutEnd) return@sequence
    val total = case.headLength + case.markerLength + case.tailLength
    if (case.cutEnd - case.cutStart > 1) {
        yield(case.copy(cutEnd = case.cutEnd - 1))
        yield(case.copy(cutStart = case.cutStart + 1))
    }
    if (case.headLength > 0 && case.cutStart < case.headLength) {
        val nextHead = case.headLength - 1
        val nextEnd = (case.cutEnd - 1).coerceAtLeast(case.cutStart + 1)
        if (nextEnd <= nextHead + case.markerLength + case.tailLength) {
            yield(case.copy(headLength = nextHead, cutEnd = nextEnd))
        }
    }
    if (case.tailLength > 0 && case.cutEnd < total) {
        yield(case.copy(tailLength = case.tailLength - 1))
    }
    if (case.markerLength > 1 && case.cutEnd < total) {
        yield(case.copy(markerLength = case.markerLength - 1))
    }
}

private fun verifyMarkerAssembly(case: MarkerCutCase) {
    val marker = if (case.markerLength == 1) {
        "#"
    } else {
        "<" + "M".repeat(case.markerLength - 2) + ">"
    }
    val head = if (case.spoofInBody) {
        buildSpoofedBody(case.headLength, marker, 'a')
    } else {
        buildSyntheticBody(case.headLength, 'a')
    }
    val tail = if (case.spoofInBody) {
        buildSpoofedBody(case.tailLength, marker, 'n')
    } else {
        buildSyntheticBody(case.tailLength, 'n')
    }
    val rendered = head + marker + tail
    val markerStart = head.length
    val markerEnd = markerStart + marker.length
    val disjointNotice = "{D}"
    val bodyOmittedNotice = "{B}"
    val markerOnlyNotice = "{K}"

    if (case.cutStart == case.cutEnd) {
        val split = SpawnTerminalOutputSplit(rendered, "", 0L, null)
        val actual = assembleSpawnTerminalOutputWithMarker(
            split = split,
            renderedLength = rendered.length,
            markerStart = markerStart,
            marker = marker,
            disjointNotice = disjointNotice,
            bodyOmittedNotice = bodyOmittedNotice,
            markerOnlyNotice = markerOnlyNotice,
        )
        assertEquals(rendered, actual)
        return
    }

    val p = case.cutStart
    val q = case.cutEnd
    val split = SpawnTerminalOutputSplit(
        prefix = rendered.substring(0, p),
        suffix = rendered.substring(q),
        originalTokenCount = 0L,
        omittedTokens = 1L,
    )
    val actual = assembleSpawnTerminalOutputWithMarker(
        split = split,
        renderedLength = rendered.length,
        markerStart = markerStart,
        marker = marker,
        disjointNotice = disjointNotice,
        bodyOmittedNotice = bodyOmittedNotice,
        markerOnlyNotice = markerOnlyNotice,
    )

    // Independent reference model: retain body chars outside [p, q) and keep [markerStart, markerEnd) intact once.
    val expectedHead = buildString {
        for (i in 0 until markerStart) {
            if (i < p || i >= q) append(rendered[i])
        }
    }
    val expectedTail = buildString {
        for (i in markerEnd until rendered.length) {
            if (i < p || i >= q) append(rendered[i])
        }
    }
    val disjoint = q <= markerStart || p >= markerEnd
    val headTruncated = p < markerStart
    val tailTruncated = q > markerEnd
    val expectedNotice = when {
        disjoint -> disjointNotice
        headTruncated || tailTruncated -> bodyOmittedNotice
        else -> markerOnlyNotice
    }
    val expected = if (disjoint) {
        if (q <= markerStart) {
            head.substring(0, p) + expectedNotice + head.substring(q) + marker + tail
        } else {
            head + marker + tail.substring(0, p - markerEnd) + expectedNotice + tail.substring(q - markerEnd)
        }
    } else if (headTruncated && !tailTruncated) {
        expectedHead + expectedNotice + marker + expectedTail
    } else {
        expectedHead + marker + expectedNotice + expectedTail
    }
    assertEquals(expected, actual)

    assertEquals(1, countOccurrences(actual, expectedNotice))
    for (other in listOf(disjointNotice, bodyOmittedNotice, markerOnlyNotice)) {
        if (other != expectedNotice) assertEquals(0, countOccurrences(actual, other))
    }
    if (!case.spoofInBody) {
        assertEquals(1, countOccurrences(actual, marker))
        val noticeIndex = actual.indexOf(expectedNotice)
        val markerIndex = actual.indexOf(marker)
        if (headTruncated && !tailTruncated) {
            assertTrue(noticeIndex < markerIndex)
        } else {
            assertTrue(noticeIndex > markerIndex)
        }
        val withoutMarkerAndNotice = actual.replace(marker, "").replace(expectedNotice, "")
        assertEquals(expectedHead + expectedTail, withoutMarkerAndNotice)
    }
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
    propertySuite(
        seeds = listOf(0L, 1L, 7L, 42L, 101L, 256L, 1337L, 4099L, 31337L, 20261228L, 0x5eedL, -20261228L),
        name = "retention marker interval stays unique, intact, and ordered relative to cut region",
        edgeCases = mapOf(
            "no cut" to MarkerCutCase(headLength = 6, tailLength = 6, markerLength = 4, cutStart = 3, cutEnd = 3),
            "disjoint left in head" to MarkerCutCase(headLength = 10, tailLength = 6, markerLength = 4, cutStart = 2, cutEnd = 6),
            "touching left edge" to MarkerCutCase(headLength = 10, tailLength = 6, markerLength = 4, cutStart = 0, cutEnd = 10),
            "partial overlap left" to MarkerCutCase(headLength = 10, tailLength = 6, markerLength = 4, cutStart = 4, cutEnd = 12),
            "strictly inside marker" to MarkerCutCase(headLength = 10, tailLength = 10, markerLength = 6, cutStart = 12, cutEnd = 14),
            "partial overlap right" to MarkerCutCase(headLength = 6, tailLength = 10, markerLength = 4, cutStart = 8, cutEnd = 14),
            "touching right edge" to MarkerCutCase(headLength = 6, tailLength = 10, markerLength = 4, cutStart = 10, cutEnd = 20),
            "disjoint right in tail" to MarkerCutCase(headLength = 6, tailLength = 10, markerLength = 4, cutStart = 12, cutEnd = 16),
            "marker completely cut" to MarkerCutCase(headLength = 10, tailLength = 10, markerLength = 4, cutStart = 4, cutEnd = 20),
            "pure marker zero budget" to MarkerCutCase(headLength = 0, tailLength = 0, markerLength = 5, cutStart = 0, cutEnd = 5),
            "empty tail cut into marker" to MarkerCutCase(headLength = 10, tailLength = 0, markerLength = 5, cutStart = 2, cutEnd = 13),
            "empty head cut into tail" to MarkerCutCase(headLength = 0, tailLength = 10, markerLength = 5, cutStart = 2, cutEnd = 12),
            "empty head full cut" to MarkerCutCase(headLength = 0, tailLength = 8, markerLength = 5, cutStart = 0, cutEnd = 13),
            "empty tail full cut" to MarkerCutCase(headLength = 8, tailLength = 0, markerLength = 5, cutStart = 0, cutEnd = 13),
            "single-char marker cut" to MarkerCutCase(headLength = 4, tailLength = 4, markerLength = 1, cutStart = 4, cutEnd = 5),
            "spoofed marker swallowed with real" to MarkerCutCase(
                headLength = 10,
                tailLength = 10,
                markerLength = 4,
                cutStart = 2,
                cutEnd = 20,
                spoofInBody = true,
            ),
            "spoofed marker kept when cut inside real" to MarkerCutCase(
                headLength = 8,
                tailLength = 8,
                markerLength = 4,
                cutStart = 9,
                cutEnd = 11,
                spoofInBody = true,
            ),
        ),
        generate = ::generateMarkerCut,
        shrink = ::shrinkMarkerCut,
        render = { "h=${it.headLength}, m=${it.markerLength}, t=${it.tailLength}, cut=[${it.cutStart},${it.cutEnd}), spoof=${it.spoofInBody}" },
        check = ::verifyMarkerAssembly,
    )
}
