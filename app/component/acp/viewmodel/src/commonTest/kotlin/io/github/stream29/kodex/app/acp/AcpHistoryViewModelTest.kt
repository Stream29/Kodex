@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.acp

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpCommitType.Companion.IndexTypes
import io.github.stream29.kodex.acp.contract.AcpCommitType.Companion.WorkTypes
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal fun AcpHistoryWindow.rows(): List<AcpHistoryItem> = (0 until size).map { checkNotNull(peek(it)) }
private fun AcpHistoryWindow.keys(): List<Int> = rows().map(AcpHistoryItem::commitIndex)

internal fun FakeAcpBusiness.seedHistory(records: List<AcpCommitRecord>) {
    commits += records
    sessions[testSessionId] = sessions.getValue(testSessionId).copy(latestSeq = records.lastOrNull()?.commitIndex ?: -1)
}

private fun FakeAcpBusiness.seedMessages(end: Int) = seedHistory((0..end).map {
    acpCommit(it, if (it % 2 == 0) AcpCommitType.UserMessage else AcpCommitType.AssistantMessage)
})

internal suspend fun FakeAcpBusiness.signal(index: Int) {
    val current = sessions.getValue(testSessionId)
    sessions[testSessionId] = current.copy(latestSeq = index)
    events.emit(AcpSessionStreamEvent.StateChanged(current.state, current.online, index, current.pendingInputCount))
}

val acpHistoryViewModelTest by testSuite {
    test("Stopped closes the live work tail and is directly navigable from the index") {
        runTest {
            val business = FakeAcpBusiness()
            business.seedHistory(listOf(acpCommit(0, AcpCommitType.UserMessage), acpCommit(1, AcpCommitType.Reasoning)))
            business.sessions[testSessionId] = business.sessions.getValue(testSessionId).copy(state = testRunning)
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                assertIs<AcpReasoningItem>(vm.history.window.value.peek(0))
                business.commits += acpCommit(2, AcpCommitType.Stopped, """{"reason":"user_stop"}""")
                business.events.emit(AcpSessionStreamEvent.StateChanged(AcpSessionStateValue.Stopped, false, 2, 0))
                runCurrent()
                val rows = vm.history.window.value.rows()
                val stopped = assertIs<AcpHistoryItem.Stopped>(rows.first())
                assertEquals("user_stop", stopped.reason)
                val work = assertIs<AcpWorkGroupItem>(rows[1])
                work.toggleExpanded()
                runCurrent()
                assertEquals(1, assertIs<AcpWorkGroupState.Expanded>(work.state.value).children.single().commitIndex)
                val index = vm.historyIndex.window.value.entries.last()
                assertEquals(AcpCommitType.Stopped, index.type)
                assertEquals("Stopped", index.summary)
                vm.historyIndex.checkOut(index.commitIndex)
                runCurrent()
                assertEquals(2, assertIs<AcpHistoryScrollTarget.Item>(vm.history.pendingScrollEffect.value?.target).item.commitIndex)
            }
        }
    }
    test("loads 192 rows, pages both ways, and reaches commit zero through more than 400 commits") {
        runTest {
            val business = FakeAcpBusiness().apply { seedMessages(420) }
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val history = vm.history
                val latest = history.window.value
                assertEquals((420 downTo 229).toList(), latest.keys())
                assertTrue(latest.hasOlder)
                assertFalse(latest.hasNewer)
                val reads = business.queries.size
                assertEquals(229, latest.peek(191)?.commitIndex)
                assertNull(latest.peek(192))
                runCurrent()
                assertEquals(reads, business.queries.size, "peek must not trigger a read")

                history.setFollowsLatest(latest, false)
                val encountered = latest.keys().toMutableSet()
                repeat(5) {
                    val page = history.window.value
                    if (!page.hasOlder) return@repeat
                    val last = assertNotNull(page.peek(page.size - 1))
                    history.reportViewport(page, listOf(last))
                    runCurrent()
                    val updated = history.window.value
                    assertTrue(updated.size <= AcpMaxSize)
                    assertSame(last, updated.rows().first { item -> item.commitIndex == last.commitIndex })
                    encountered += updated.keys()
                    assertEquals(updated.keys().distinct().sortedDescending(), updated.keys())
                }
                assertEquals((0..420).toSet(), encountered)
                assertEquals(0, history.window.value.keys().last())
                assertFalse(history.window.value.hasOlder)
                assertTrue(history.window.value.hasNewer)
                assertIs<AcpHistoryItem.User>(history.window.value.peek(history.window.value.size - 1))

                repeat(5) {
                    val page = history.window.value
                    if (!page.hasNewer) return@repeat
                    val first = assertNotNull(page.peek(0))
                    history.reportViewport(page, listOf(first))
                    runCurrent()
                    assertSame(first, history.window.value.rows().first { it.commitIndex == first.commitIndex })
                }
                assertEquals(420, history.window.value.keys().first())
                assertFalse(history.window.value.hasNewer)
                history.setFollowsLatest(history.window.value, true)
                assertTrue(history.followsLatest.value)
                assertTrue(business.queries.any { it.direction == AcpCommitDirection.Asc && it.limit == AcpPageSize })
                assertTrue(business.reads.isEmpty())
            }
        }
    }

    test("whole-page eviction respects the viewport and both 64-row buffers") {
        runTest {
            val business = FakeAcpBusiness().apply { seedMessages(600) }
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val history = vm.history
                val initial = history.window.value
                history.reportViewport(initial, listOf(assertNotNull(initial.peek(initial.size - 1))))
                runCurrent()
                val loaded = history.window.value
                assertEquals(256, loaded.size)

                // The new page would evict 600..537; the newer viewport's 64-row guard
                // overlaps that page even though the visible row is on the next page.
                val protected = assertNotNull(loaded.peek(70))
                history.reportViewport(loaded, listOf(protected))
                loaded[loaded.size - 1]
                runCurrent()
                val wide = history.window.value
                assertEquals(320, wide.size)
                assertEquals(600, wide.peek(0)?.commitIndex)

                history.reportViewport(initial, emptyList()) // stale renderer disposal
                wide[wide.size - 1]
                runCurrent()
                assertSame(wide, history.window.value)

                history.reportViewport(wide, emptyList())
                runCurrent()
                assertEquals(256, history.window.value.size)
                assertEquals(536, history.window.value.peek(0)?.commitIndex)
                assertSame(protected, history.window.value.rows().first { it.commitIndex == protected.commitIndex })
                assertTrue(history.window.value.hasNewer)
            }
        }
    }

    test("stream append leaves older readers in place and explicit latest loads and acknowledges the new tail") {
        runTest {
            val business = FakeAcpBusiness().apply { seedMessages(380) }
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val history = vm.history
                val before = history.window.value
                history.setFollowsLatest(before, false)
                business.commits += listOf(acpCommit(383, AcpCommitType.AssistantMessage), acpCommit(390, AcpCommitType.UserMessage))
                business.signal(390)
                runCurrent()
                assertEquals(before.keys(), history.window.value.keys())
                assertSame(before.peek(0), history.window.value.peek(0))
                assertTrue(history.window.value.hasNewer)
                assertFalse(history.followsLatest.value)
                history.setFollowsLatest(history.window.value, true)
                assertFalse(history.followsLatest.value)

                val unread = history.window.value
                unread[0]
                runCurrent()
                assertEquals(listOf(390, 383, 380), history.window.value.keys().take(3))
                assertFalse(history.window.value.hasNewer)
                assertFalse(history.followsLatest.value)
                history.requestScrollToLatest()
                runCurrent()
                val first = assertNotNull(history.pendingScrollEffect.value)
                assertEquals(AcpHistoryScrollTarget.Latest, first.target)
                assertTrue(history.followsLatest.value)
                history.requestScrollToLatest()
                runCurrent()
                val second = assertNotNull(history.pendingScrollEffect.value)
                assertNotSame(first, second)
                history.acknowledgeScrollEffect(first)
                assertSame(second, history.pendingScrollEffect.value)
                history.acknowledgeScrollEffect(second)
                assertNull(history.pendingScrollEffect.value)
            }
        }
    }

    test("sparse index prefetches to zero and navigates cross-page to the exact row") {
        runTest {
            val business = FakeAcpBusiness().apply { seedMessages(340) }
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val index = vm.historyIndex
                assertEquals(64, index.window.value.entries.size)
                assertEquals(277, index.window.value.entries.first().commitIndex)
                repeat(5) {
                    index.onRowVisible(index.window.value.entries.first().commitIndex)
                    runCurrent()
                }
                assertEquals((0..340).toList(), index.window.value.entries.map { it.commitIndex })
                business.queries.clear()
                index.checkOut(0)
                runCurrent()
                val effect = assertNotNull(vm.history.pendingScrollEffect.value)
                val row = assertIs<AcpHistoryScrollTarget.Item>(effect.target).item
                assertEquals(0, row.commitIndex)
                assertTrue(vm.history.window.value.rows().any { it === row })
                assertTrue(vm.history.window.value.hasNewer)
                assertFalse(vm.history.window.value.hasOlder)
                assertFalse(vm.history.followsLatest.value)
                assertEquals("message 0", assertIs<AcpHistoryItem.User>(row).text)
                assertTrue(business.queries.any { it.from == 0 && it.to == 0 })
                vm.history.acknowledgeScrollEffect(effect)
                vm.history.requestScrollToCommitIndex(341)
                runCurrent()
                assertIs<AcpHistoryLoadState.Failed>(vm.history.loadState.value)
                assertNull(vm.history.pendingScrollEffect.value)
            }
        }
    }

    test("new navigation supersedes an in-flight seek, not just its scroll effect") {
        runTest {
            val business = FakeAcpBusiness().apply { seedMessages(420) }
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val gate = CompletableDeferred<Unit>()
                var blocked = false
                business.onQuery = { request ->
                    if (request.from == 0 && request.to == 0) {
                        blocked = true
                        gate.await()
                    }
                }
                vm.history.requestScrollToCommitIndex(0)
                runCurrent()
                assertTrue(blocked)
                assertNull(vm.history.pendingScrollEffect.value)
                vm.history.requestScrollToCommitIndex(1)
                runCurrent()
                val effect = assertNotNull(vm.history.pendingScrollEffect.value)
                assertEquals(1, assertIs<AcpHistoryScrollTarget.Item>(effect.target).item.commitIndex)
                gate.complete(Unit)
                runCurrent()
                assertSame(effect, vm.history.pendingScrollEffect.value)
            }
        }
    }

    test("closed work is one lazy bounded row while final duration and cancellation remain visible") {
        runTest {
            val business = FakeAcpBusiness().apply {
                seedHistory(listOf(
                    acpCommit(0, AcpCommitType.UserMessage),
                    acpCommit(1, AcpCommitType.Reasoning, """{"text":"Check the sources"}"""),
                    acpCommit(2, AcpCommitType.ToolCall, """{
                        "title":"Read source","name":"read_file","kind":"read","status":"completed",
                        "locations":[{"path":"src/Main.kt","line":8}],"rawInput":{"limit":12},
                        "content":[{"type":"content","content":{"type":"text","text":"Source excerpt"}}]
                    }"""),
                    acpCommit(4, AcpCommitType.Reasoning, "{}"),
                    acpCommit(5, AcpCommitType.ToolCall, """{"name":"terminal","args":{"command":"gradle check"},"rawOutput":{"exitCode":1}}"""),
                    acpCommit(6, AcpCommitType.Plan, """{"entries":[{"content":"Run checks","status":"in_progress"}]}"""),
                    acpCommit(7, AcpCommitType.AssistantMessage),
                    acpCommit(8, AcpCommitType.TurnFinished, """{"stopReason":"end_turn"}"""),
                    acpCommit(9, AcpCommitType.UserMessage),
                    acpCommit(10, AcpCommitType.Error, """{"message":"Stopped"}"""),
                    acpCommit(11, AcpCommitType.TurnFinished, """{"stopReason":"cancelled"}"""),
                ))
            }
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val history = vm.history
                assertEquals(listOf(11, 10, 9, 7, 6, 1, 0), history.window.value.keys())
                assertEquals(2.seconds, assertIs<AcpHistoryItem.TurnDivider>(history.window.value.peek(0)).turnDuration)
                assertEquals(8.seconds, assertIs<AcpHistoryItem.Assistant>(history.window.value.peek(3)).turnDuration)
                val group = assertIs<AcpWorkGroupItem>(history.window.value.peek(5))
                assertEquals(4, group.itemCount)
                assertEquals(AcpWorkGroupState.Collapsed(4.seconds), group.state.value)
                assertTrue(business.queries.filter { it.types == WorkTypes }.all { it.limit == 1 })
                assertTrue(Triple(1, 5, WorkTypes) in business.counts)

                val gate = CompletableDeferred<Unit>()
                business.onQuery = { query -> if (query.types == WorkTypes && query.limit > 1) gate.await() }
                group.toggleExpanded()
                runCurrent()
                val expanding = assertIs<AcpWorkGroupState.Expanding>(group.state.value)
                group.toggleExpanded()
                runCurrent()
                assertTrue(expanding.job.isCancelled)
                assertIs<AcpWorkGroupState.Collapsed>(group.state.value)
                gate.complete(Unit)

                business.onQuery = { query -> if (query.types == WorkTypes && query.limit > 1) error("work unavailable") }
                group.toggleExpanded()
                runCurrent()
                assertEquals(AcpWorkGroupState.Failed(4.seconds, "work unavailable"), group.state.value)
                business.onQuery = {}
                group.toggleExpanded()
                runCurrent()
                val children = assertIs<AcpWorkGroupState.Expanded>(group.state.value).children
                assertEquals(listOf(5, 4, 2, 1), children.map { it.commitIndex })
                val read = assertIs<AcpToolItem>(children[2]).action
                assertEquals("src/Main.kt:8", read.inputSummary)
                assertTrue("Source excerpt" in checkNotNull(read.detailJson))
                assertEquals("gradle check", assertIs<AcpToolItem>(children[0]).action.inputSummary)
                val blank = assertIs<AcpReasoningItem>(children[1])
                blank.toggleExpanded()
                assertFalse(blank.expanded.value)
                val reasoning = assertIs<AcpReasoningItem>(children.last())
                reasoning.toggleExpanded()
                assertEquals("Check the sources", reasoning.text)
                assertTrue(reasoning.expanded.value)
                group.toggleExpanded()
                assertFalse(reasoning.expanded.value)
                assertIs<AcpWorkGroupState.Collapsed>(group.state.value)

                history.requestScrollToCommitIndex(4)
                runCurrent()
                assertSame(group, assertIs<AcpHistoryScrollTarget.Item>(history.pendingScrollEffect.value?.target).item)
            }
        }
    }

    test("over 300 live open work rows collapse on the next index without losing the preceding user") {
        runTest {
            val business = FakeAcpBusiness().apply {
                seedHistory(listOf(acpCommit(0, AcpCommitType.UserMessage)) +
                    (1..320).map { acpCommit(it, if (it % 2 == 0) AcpCommitType.Reasoning else AcpCommitType.ToolCall) })
            }
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val history = vm.history
                assertEquals((320 downTo 129).toList(), history.window.value.keys())
                assertTrue(history.window.value.rows().all { it is AcpWorkItem })
                business.commits += acpCommit(321, AcpCommitType.AssistantMessage)
                business.signal(321)
                runCurrent()
                assertEquals(listOf(321, 1), history.window.value.keys())
                val group = assertIs<AcpWorkGroupItem>(history.window.value.peek(1))
                assertEquals(320, group.itemCount)
                val closed = history.window.value
                closed[closed.size - 1]
                runCurrent()
                assertEquals(listOf(321, 1, 0), history.window.value.keys())
                assertSame(group, history.window.value.peek(1))
                assertFalse(history.window.value.hasOlder)
            }
        }
    }

    test("a large unread burst catches up at latest for an unmounted following tab") {
        runTest {
            val business = FakeAcpBusiness().apply { seedMessages(200) }
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                assertEquals(200, vm.history.window.value.peek(0)?.commitIndex)
                business.commits += (201..580).map { acpCommit(it, AcpCommitType.UserMessage) }
                business.signal(580)
                runCurrent()
                assertEquals((580 downTo 389).toList(), vm.history.window.value.keys())
                assertTrue(vm.history.window.value.hasOlder)
                assertFalse(vm.history.window.value.hasNewer)
                assertTrue(vm.history.followsLatest.value)
            }
        }
    }
}
