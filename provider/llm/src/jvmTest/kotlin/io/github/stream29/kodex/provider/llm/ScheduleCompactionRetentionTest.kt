package io.github.stream29.kodex.provider.llm

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.ContentItem
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

// Enumerate feasible prefix pairs and rank by guaranteed fresh count, old count,
// then total fresh count. Cap individual costs above the entire budget before summing.
private fun optimalCounts(fresh: List<Long>, old: List<Long>, anchor: Long, isNew: Boolean): RetentionCounts {
    fun price(items: List<Long>, end: Int) = items.take(end).sumOf { minOf(it, 64_001L) }
    val available = maxOf(0L, 64_000L - anchor)
    val newAnchor = if (isNew) anchor else 0L
    var best = RetentionCounts(0, 0, 0)
    for (n in 0..fresh.size) for (o in 0..old.size) {
        if (price(fresh, n) + price(old, o) > available) continue
        val guaranteed = (0..n).last { g ->
            g == 0 || price(fresh, g) <= 48_000L - newAnchor ||
                (g == 1 && !isNew && fresh.first() > 48_000L)
        }
        val candidate = RetentionCounts(guaranteed, o, n)
        if (compareValuesBy(candidate, best, { it.guaranteed }, { it.old }, { it.fresh }) > 0) best = candidate
    }
    return best
}

val scheduleCompactionRetentionTest by testSuite {
    test("short two-generation allocations maximize the three objectives in order") {
        val prices = listOf(1L, 16_000L, 20_000L, 30_000L, 48_000L, 52_000L, 64_000L, 64_001L, Long.MAX_VALUE)
        val sequences = buildList<List<Long>> {
            add(emptyList())
            for (a in prices) {
                add(listOf(a))
                for (b in prices) add(listOf(a, b))
            }
        }
        for (anchor in listOf(0L, 1L, 16_000L, 40_000L, 48_000L, 64_000L, Long.MAX_VALUE)) {
            for (isNew in listOf(false, true)) {
                if (anchor == 0L && isNew) continue
                for (fresh in sequences) for (old in sequences) {
                    assertEquals(
                        optimalCounts(fresh, old, anchor, isNew),
                        allocateRetention(fresh, old, anchor, isNew),
                        "N=$fresh O=$old K=$anchor freshAnchor=$isNew",
                    )
                }
            }
        }
    }

    test("the cut is the latest safe boundary for intersecting spans and unresolved groups") {
        val work = List(6) { testUserMessage("$it") }
        val spans = work.indices.flatMap { first -> (first..work.lastIndex).map { first..it } }
        for (a in spans) for (b in spans) for (first in 0..work.size) {
            val cut = (0..first).last { it !in (a.first + 1)..a.last && it !in (b.first + 1)..b.last }
            val split = splitCompaction(work, first, spans = listOf(a, b))
            assertEquals(work.take(cut), split.closed)
            assertEquals(work.drop(cut), split.active)
        }
        val covered = CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Covered)
        val pair = CompactionGroup(2, 4, CompactionRole.Generation, CompactionDelivery.Covered,
            callIds = listOf("a", "b"), providerId = "p", requestedModel = "m")
        for (status in listOf(CompactionDelivery.Unknown, CompactionDelivery.Pending)) {
            val pending = CompactionGroup(5, 6, CompactionRole.Result, status)
            val split = splitCompaction(work, work.size, listOf(covered, pair, pending), listOf(3..5, 1..2))
            assertEquals(work.take(1), split.closed)
            assertEquals(work.drop(1), split.active)
            assertEquals(listOf(pair.copy(first = 1, end = 3), pending.copy(first = 4, end = 5)), split.groups)
        }
        assertFailsWith<IllegalArgumentException> { splitCompaction(work, 0, listOf(pair, pair)) }
    }

    test("each tier evicts oldest first without reordering the surviving slots") {
        val user = testUserMessage("u")
        val commentary = AssistantMessage.Commentary(listOf(ContentItem.OutputText("a")))
        val final = AssistantMessage.Final(listOf(ContentItem.OutputText("b")))
        val progress = IndexEvent.NoSteer.ProgressNote("written")
        val notice = IndexEvent.NoSteer.ProgressNote("reverted", systemNotice = true)
        val title = ToolIntentTitle("read_media")
        val completion = StableSubagentCompletedEvent(AgentId(4))
        val history = listOf(user, commentary, title, progress, final, completion)
        var prefix = selectCompactionPrefix(history + notice, null, listOf(notice), null)
        val kept = history.toMutableList()
        for (item in listOf(title, completion, progress, commentary, final, user)) {
            assertEquals(kept, prefix.retainedItems)
            kept.remove(item)
            prefix = checkNotNull(prefix.retreat())
        }
        assertEquals(emptyList(), prefix.retainedItems)
        assertNull(prefix.retreat())
    }

    test("equal inbound and generated User slots stay distinct across cuts and exclusions") {
        val u = testUserMessage("same")
        val notice = IndexEvent.NoSteer.ProgressNote("n", systemNotice = true)
        val first = selectCompactionPrefix(listOf(u), 0, listOf(notice, u, u), 1)
        assertEquals(listOf(u, u, u), first.retainedItems)
        assertEquals(1, first.anchor)
        assertEquals(0, first.excluding(setOf(0)).anchor)
        assertNull(first.excluding(setOf(1)).anchor)
        assertEquals(1, first.excluding(setOf(2)).anchor)
        var prefix = first
        repeat(5) {
            prefix = selectCompactionPrefix(prefix.retainedItems, prefix.anchor, emptyList(), null)
            assertEquals(first.retainedItems, prefix.retainedItems)
            assertEquals(1, prefix.anchor)
        }
        val pending = selectCompactionPrefix(prefix.retainedItems, prefix.anchor, listOf(u), 1)
        assertNull(pending.anchor)
        assertEquals(List(4) { u }, pending.retainedItems)
        assertFailsWith<IllegalArgumentException> { selectCompactionPrefix(listOf(notice), 0, emptyList(), null) }
    }

    test("borrowed fresh slots retreat before old slots and guaranteed fresh slots; media K is last") {
        // One ASCII message costs 8 + ceil(3 * bytes / 10).
        fun user(tokens: Int) = testUserMessage("x".repeat((tokens - 8) * 10 / 3))
        val borrowed = user(30_000)
        val guaranteed = user(20_000)
        val old = user(10_000)
        val image = StableUserMessage(
            listOf(ContentItem.InputText("x"), ContentItem.InputImage("data:image/png;base64,AA==")),
            authorAgentId = AgentId(1), authorName = "author",
        )
        val prefix = selectCompactionPrefix(listOf(image, old), 0, listOf(borrowed, guaranteed), null)
        assertEquals(listOf(image, old, borrowed, guaranteed), prefix.retainedItems)
        val one = checkNotNull(prefix.retreat())
        assertEquals(listOf(image, old, guaranteed), one.retainedItems)
        val two = checkNotNull(one.retreat())
        assertEquals(listOf(image, guaranteed), two.retainedItems)
        val last = checkNotNull(prefix.retreat(Long.MAX_VALUE))
        assertEquals(listOf(image), last.retainedItems)
        assertEquals(0, last.anchor)
        assertNull(checkNotNull(last.retreat()).anchor)
        val oversized = user(64_001).copy(authorName = "oversized")
        val anchored = selectCompactionPrefix(listOf(image, old), 0, listOf(oversized, guaranteed), 0)
        assertEquals(listOf(oversized), anchored.retainedItems)
        assertEquals(0, anchored.anchor)
        assertEquals(emptyList(), anchored.excluding(setOf(0)).retainedItems)
    }
}
