package io.github.stream29.kodex.utils.applypatch

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.testmodeldsl.propertySuite
import kotlin.random.Random
import kotlin.test.assertEquals

val findLineSequenceRustTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("exact match finds sequence") {
        assertEquals(1, findLineSequence(listOf("foo", "bar", "baz"), listOf("bar", "baz"), startIndex = 0, anchorAtEnd = false))
    }

    test("rstrip match ignores trailing whitespace") {
        assertEquals(0, findLineSequence(listOf("foo   ", "bar\t\t"), listOf("foo", "bar"), startIndex = 0, anchorAtEnd = false))
    }

    test("trim match ignores leading and trailing whitespace") {
        assertEquals(0, findLineSequence(listOf("    foo   ", "   bar\t"), listOf("foo", "bar"), startIndex = 0, anchorAtEnd = false))
    }

    test("target lines longer than input returns null") {
        assertEquals(null, findLineSequence(listOf("just one line"), listOf("too", "many", "lines"), startIndex = 0, anchorAtEnd = false))
    }

    test("start index skips earlier matches") {
        assertEquals(
            3,
            findLineSequence(
                listOf("a", "target", "x", "target", "x"),
                listOf("target", "x"),
                startIndex = 2,
                anchorAtEnd = false,
            ),
        )
    }

    test("anchor at end only matches tail position") {
        val lines = listOf("target", "x", "other", "target", "x")
        assertEquals(3, findLineSequence(lines, listOf("target", "x"), startIndex = 0, anchorAtEnd = true))
        assertEquals(null, findLineSequence(lines, listOf("other", "target"), startIndex = 0, anchorAtEnd = true))
    }

    test("repeated prefixes do not confuse matcher") {
        assertEquals(
            2,
            findLineSequence(
                listOf("a", "b", "a", "b", "a", "c"),
                listOf("a", "b", "a", "c"),
                startIndex = 0,
                anchorAtEnd = false,
            ),
        )
    }

    test("unicode punctuation match normalizes common dash characters") {
        assertEquals(
            0,
            findLineSequence(
                lines = listOf("import asyncio  # local import \u2013 avoids top\u2011level dep"),
                targetLines = listOf("import asyncio  # local import - avoids top-level dep"),
                startIndex = 0,
                anchorAtEnd = false,
            ),
        )
    }

    propertySuite(
        name = "whole search prefers the strongest matching tier before the earliest position",
        edgeCases = buildMap {
            for (weak in MatchTier.entries) for (strong in MatchTier.entries.take(weak.ordinal)) {
                val target = listOf("'left'-\"right\"", "'second'-\"line\"")
                put("$weak before $strong", competingWindows(target, weak, strong, gap = 0))
            }
            val window = competingWindows(listOf("'a'-\"b\""), MatchTier.Exact, MatchTier.Exact, gap = 1)
            put("equal tiers choose earliest", window)
            put("start excludes stronger candidate", competingWindows(listOf("'a'-\"b\""), MatchTier.Exact, MatchTier.Punctuation, 0).copy(start = 1))
            put("tail anchor excludes earlier exact", competingWindows(listOf("'a'-\"b\""), MatchTier.Exact, MatchTier.Surrounding, 2).copy(atEnd = true))
            put("empty target returns requested start", window.copy(target = emptyList(), start = 1, atEnd = true))
            put("target exceeds file", window.copy(lines = emptyList()))
        },
        generate = ::randomMatchCase,
        shrink = { case ->
            sequence {
                if (case.atEnd) yield(case.copy(atEnd = false))
                if (case.start != 0) yield(case.copy(start = 0))
                if (case.target.isNotEmpty()) yield(case.copy(target = case.target.dropLast(1)))
                for (index in case.lines.indices) {
                    yield(case.copy(lines = case.lines.take(index) + case.lines.drop(index + 1)))
                }
            }
        },
    ) { case ->
        assertEquals(
            referenceMatch(case),
            findLineSequence(case.lines, case.target, startIndex = case.start, anchorAtEnd = case.atEnd),
        )
    }
}

private data class MatchCase(val lines: List<String>, val target: List<String>, val start: Int = 0, val atEnd: Boolean = false)
private enum class MatchTier {
    Exact, Trailing, Surrounding, Punctuation;
    // Deliberately constructs windows of known relative strength; this is not the oracle.
    fun example(line: String): String = when (this) {
        Exact -> line
        Trailing -> "$line \t"
        Surrounding -> " \t$line "
        Punctuation -> line.replace("-", "—").replace("'", "’").replace("\"", "“")
    }
}

private fun competingWindows(target: List<String>, first: MatchTier, second: MatchTier, gap: Int): MatchCase =
    MatchCase(target.map(first::example) + List(gap) { "unrelated $it" } + target.map(second::example), target)

private fun randomMatchCase(random: Random): MatchCase {
    val target = List(random.nextInt(1, 5)) { "'${random.nextInt(3)}'-\"line\"" }
    val windows = List(random.nextInt(2, 6)) {
        target.map { line -> MatchTier.entries.random(random).example(line) } +
            List(random.nextInt(0, 3)) { "unrelated $it" }
    }
    val lines = windows.flatten() + if (random.nextBoolean()) target else emptyList()
    return MatchCase(lines, target, random.nextInt(0, lines.size + 1), random.nextBoolean())
}

// Enumerate every window and rank it by the weakest line pair; no substring search or prefix
// table. Compare the rank/index pair lexicographically so a weak early window cannot win.
private fun referenceMatch(case: MatchCase): Int? {
    if (case.target.isEmpty()) return case.start
    val last = case.lines.size - case.target.size
    if (last < 0) return null
    val starts = if (case.atEnd) last..last else case.start..last
    return starts.mapNotNull { start ->
        val window = case.lines.subList(start, start + case.target.size)
        val tier = window.zip(case.target, ::referenceLineTier).max()
        if (tier == NoMatch) null else tier to start
    }.minWithOrNull(compareBy({ it.first }, { it.second }))?.second
}

private const val NoMatch = 4
private val punctuationGroups = listOf("-‐‑‒–—―−", "'‘’‚‛", "\"“”„‟")
private fun plainPunctuation(text: String): String = text.trim().map { ch ->
    punctuationGroups.firstOrNull { ch in it }?.first() ?: ch
}.joinToString("")

private fun referenceLineTier(left: String, right: String): Int = when {
    left == right -> 0
    left.trimEnd() == right.trimEnd() -> 1
    left.trim() == right.trim() -> 2
    plainPunctuation(left) == plainPunctuation(right) -> 3
    else -> NoMatch
}
