package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.TestSuiteScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryScrollTarget
import io.github.stream29.kodex.app.history.contract.OpenMessageCommitTailState
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.history.testing.HistoryTestStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val historyHeadDefaultSeeds: List<Long> = listOf(0L, 1L, -1L, 42L, 101L, 31337L, 20261211L, 0x5eedL)

val historyHeadStateMachineTest by testSuite {
    test("refresh consumes a silent final after commentary with no work and keeps each visible row once") {
        withContext(Dispatchers.Default) {
            val storage = HistoryTestStorage()
            val prompt = storage.commit(StableUserMessage(listOf(ContentItem.InputText("Work"))))
            val commentary = storage.commit(StableAssistantMessage(
                listOf(ContentItem.OutputText("Work completed")), phase = MessagePhase.Commentary,
            ))
            val seal = commentary + 1
            val sealRead = CompletableDeferred<Unit>()
            val observed = object : KodexAgentStorage by storage {
                override suspend fun getLastCommitsIn(
                    range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
                ): List<IndexedAgentCommit> {
                    val rows = storage.getLastCommitsIn(range, types, limit, expectedRevertClock)
                    if (range.last == seal && types == AgentCommitType.IndexTypes && rows.any { it.index == seal }) {
                        sealRead.complete(Unit)
                    }
                    return rows
                }
            }
            val model = createAgentHistoryViewModel(
                AgentHistorySource(observed, storage.latestIndexFlow, head = storage.head),
                CoroutineScope(coroutineContext + SupervisorJob()), MutableStateFlow(false),
            )
            fun HistoryItemWindow.keys() = (0 until size).map { keyAt(it) }
            try {
                val initial = withTimeout(5.seconds) { model.historyItems.first { it.size == 2 } }
                val expected = listOf(HistoryRowKey(commentary, 0), HistoryRowKey(prompt, 0))
                assertEquals(expected, initial.keys())
                assertEquals(seal, storage.commit(StableAssistantMessage(emptyList(), phase = MessagePhase.FinalAnswer)))
                withTimeout(5.seconds) { sealRead.await() }
                val next = storage.commit(StableUserMessage(listOf(ContentItem.InputText("Next turn"))))
                val refreshed = withTimeout(5.seconds) {
                    model.historyItems.first { it.size > 0 && it.keyAt(0) == HistoryRowKey(next, 0) }
                }
                assertEquals(listOf(HistoryRowKey(next, 0)) + expected, refreshed.keys())
                assertFalse(refreshed.hasNewer)
                assertEquals(AgentHistoryLoadState.Ready, model.loadState.value)
                assertSame(initial.peek(0), refreshed.peek(1))
            } finally {
                model.close()
            }
        }
    }

    test("a collapsed multi-page open tail retains its storage targets and resets across sealing and revert") {
        withContext(Dispatchers.Default) {
            val storage = HistoryTestStorage()
            fun work(label: String) = StableFallbackJsonTool(
                label, name = "fixture", arguments = JsonObject(emptyMap()), result = JsonPrimitive("ok"), success = true,
            )
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("prompt"))))
            repeat(HistoryPaging.InitialLoadSize - 40) { storage.commit(StableRetry(it + 1, "older observation $it")) }
            val note = storage.appendMessageCommit("long open group", timestamp = Instant.fromEpochSeconds(10)).index
            val start = storage.commit(work("first"), timestamp = Instant.fromEpochSeconds(11))
            repeat(HistoryPaging.PageSize) { i ->
                storage.commit(work("action $i"), timestamp = Instant.fromEpochSeconds(12L + i))
            }
            val retry = storage.commit(StableRetry(1, "retry inside open group"))
            val model = createAgentHistoryViewModel(
                AgentHistorySource(storage, storage.latestIndexFlow, head = storage.head),
                CoroutineScope(coroutineContext + SupervisorJob()), MutableStateFlow(false),
            )
            fun HistoryItemWindow.position(index: Int) = (0 until size).firstOrNull { keyAt(it) == HistoryRowKey(index, 0) }
            fun HistoryItemWindow.noteAt(index: Int) = assertIs<MessageCommitHistoryItemViewModel>(peek(checkNotNull(position(index))))
            suspend fun awaitWindow(predicate: (HistoryItemWindow) -> Boolean) =
                withTimeout(5.seconds) { model.historyItems.first { predicate(it) } }
            try {
                val initial = awaitWindow { it.position(note) != null }
                val open = initial.noteAt(note)
                assertEquals(HistoryPaging.PageSize + 1, assertIs<MessageCommitHistoryItemState.Open>(open.state.value).committedWorkCount)
                assertEquals(1, initial.nestingDepthAt(checkNotNull(initial.position(start))))
                assertEquals(0, initial.nestingDepthAt(checkNotNull(initial.position(retry))))
                open.toggle()
                val collapsed = awaitWindow { it.openMessageCommitTailState == OpenMessageCommitTailState.Collapsed }
                assertSame(open, collapsed.noteAt(note))
                assertNull(collapsed.position(start))
                assertNotNull(collapsed.position(retry))
                assertTrue(model.contains(collapsed.generation, start))
                val additional = storage.commit(work("while collapsed"), timestamp = Instant.fromEpochSeconds(90))
                withTimeout(5.seconds) {
                    open.state.first { it is MessageCommitHistoryItemState.Open && it.committedWorkCount == HistoryPaging.PageSize + 2 }
                }
                val folded = awaitWindow { model.contains(it.generation, additional) }
                assertNull(folded.position(additional))
                assertFalse(model.contains(folded.generation, additional + 1))

                val older = folded.peek(folded.size - 1)
                model.reportViewport(folded, listOf(older))
                val paged = awaitWindow { it !== folded && it.position(note) != null && it.size > folded.size }
                assertEquals(OpenMessageCommitTailState.Collapsed, paged.openMessageCommitTailState)
                open.toggle()
                val expanded = awaitWindow { it.position(additional) != null }
                assertSame(open, expanded.noteAt(note))
                assertEquals(1, expanded.nestingDepthAt(checkNotNull(expanded.position(additional))))

                val next = storage.appendMessageCommit("next", timestamp = Instant.fromEpochSeconds(91)).index
                storage.commit(work("next action"), timestamp = Instant.fromEpochSeconds(93))
                val following = awaitWindow {
                    it.position(next) != null && it.position(note) != null &&
                        (it.noteAt(next).state.value as? MessageCommitHistoryItemState.Open)?.committedWorkCount == 1
                }
                val successor = following.noteAt(next)
                assertTrue(assertIs<MessageCommitHistoryItemState.Open>(successor.state.value).expanded)
                val sealed = following.noteAt(note)
                assertEquals(MessageCommitHistoryItemState.Collapsed, sealed.state.value)
                assertEquals(HistoryPaging.PageSize + 2, sealed.workItemCount)
                assertEquals(80.seconds, sealed.elapsed)
                successor.toggle()
                awaitWindow { it.openMessageCommitTailState == OpenMessageCommitTailState.Collapsed }
                storage.revert(next)
                val reverted = awaitWindow { it.generation > following.generation && it.position(note) != null }
                assertEquals(OpenMessageCommitTailState.Expanded, reverted.openMessageCommitTailState)
                assertTrue(assertIs<MessageCommitHistoryItemState.Open>(reverted.noteAt(note).state.value).expanded)
                assertFalse(model.contains(following.generation, note))
            } finally {
                model.close()
            }
        }
    }

    test("sealing a note older than the loaded window retains access to its older rows") {
        withContext(Dispatchers.Default) {
            val storage = HistoryTestStorage()
            val prompt = storage.commit(StableUserMessage(listOf(ContentItem.InputText("older prompt"))))
            val first = storage.appendMessageCommit("long-running step").index
            repeat(HistoryPaging.InitialLoadSize + 5) {
                storage.commit(StableFallbackJsonTool(
                    "work-$it", name = "fixture", arguments = JsonObject(emptyMap()), result = JsonPrimitive("ok"), success = true,
                ))
            }
            val model = createAgentHistoryViewModel(
                AgentHistorySource(storage, storage.latestIndexFlow, head = storage.head),
                CoroutineScope(coroutineContext + SupervisorJob()), MutableStateFlow(false),
            )
            try {
                val initial = withTimeout(5.seconds) { model.historyItems.first { it.size == HistoryPaging.InitialLoadSize } }
                assertTrue(initial.hasOlder)
                assertFalse((0 until initial.size).any { initial.keyAt(it) == HistoryRowKey(first, 0) })
                val next = storage.appendMessageCommit("next step").index
                val sealed = withTimeout(5.seconds) { model.historyItems.first { it.size == 2 && it.keyAt(0) == HistoryRowKey(next, 0) } }
                assertTrue(sealed.hasOlder)
                val group = assertIs<MessageCommitHistoryItemViewModel>(sealed[1])
                assertEquals(first, group.commitIndex)
                assertEquals(HistoryPaging.InitialLoadSize + 5, group.workItemCount)
                val withOlder = withTimeout(5.seconds) { model.historyItems.first { it.size == 3 } }
                assertEquals(HistoryRowKey(prompt, 0), withOlder.keyAt(2))
            } finally {
                model.close()
            }
        }
    }

    for (follow in listOf(true, false)) {
        test("${if (follow) "refresh" else "loadNewer"} seals both levels and preserves interleaved observations") {
            withContext(Dispatchers.Default) {
                val storage = HistoryTestStorage()
                fun work(label: String) = StableFallbackJsonTool(label, name = "fixture",
                    arguments = JsonObject(emptyMap()), result = JsonPrimitive("ok"), success = true)
                val prompt = storage.commit(StableUserMessage(listOf(ContentItem.InputText("prompt"))))
                val leading = storage.commit(work("leading"))
                val first = storage.appendMessageCommit("first").index
                val action = storage.commit(work("first action"))
                // A rewind can exceed the forward page size without starving newer rows.
                repeat(HistoryPaging.PageSize + 5) { storage.commit(StableRetry(it + 1, "retry")) }
                val error = storage.commit(StableRetry(999, "old observation"))
                val model = createAgentHistoryViewModel(
                    AgentHistorySource(storage, storage.latestIndexFlow, head = storage.head),
                    CoroutineScope(coroutineContext + SupervisorJob()), MutableStateFlow(false),
                )
                fun HistoryItemWindow.keys() = (0 until size).map { keyAt(it) }
                fun HistoryItemWindow.at(index: Int) = peek(keys().indexOf(HistoryRowKey(index, 0)))
                suspend fun settle(newIndex: Int): HistoryItemWindow = withTimeout(5.seconds) {
                    val full = storage.readHistoryPage(newIndex, newIndex).items.map { it.rowKey }
                    model.historyItems.first { it.size > 0 && it.keyAt(0) == HistoryRowKey(newIndex, 0) }.also {
                        assertEquals(follow, model.followsLatest.value)
                        assertEquals(full, it.keys().take(full.size))
                    }
                }
                try {
                    val initial = withTimeout(5.seconds) { model.historyItems.first { it.size > 0 } }
                    val oldError = initial.at(error)
                    val flat = assertIs<MessageCommitHistoryItemViewModel>(initial.at(first))
                    assertEquals(1, assertIs<MessageCommitHistoryItemState.Open>(flat.state.value).committedWorkCount)
                    assertTrue(model.contains(initial.generation, flat.commitIndex))
                    if (!follow) {
                        model.setFollowsLatest(initial, false)
                        // The retained viewport near the newest edge drives paging without following latest.
                        model.reportViewport(initial, listOf(oldError))
                    }
                    val second = storage.appendMessageCommit("second").index
                    val partial = settle(second)
                    val folded = assertIs<MessageCommitHistoryItemViewModel>(partial.at(first))
                    assertNotSame(flat, folded)
                    assertEquals(1, folded.workItemCount)
                    assertEquals(MessageCommitHistoryItemState.Collapsed, folded.state.value)
                    assertEquals(MessageCommitHistoryItemState.Leaf,
                        assertIs<MessageCommitHistoryItemViewModel>(partial.at(second)).state.value)
                    assertTrue(HistoryRowKey(leading, 0) in partial.keys())
                    assertFalse(HistoryRowKey(action, 0) in partial.keys())
                    assertSame(oldError, partial.at(error))
                    assertTrue(model.contains(partial.generation, folded.commitIndex))
                    assertTrue(model.contains(partial.generation, action))

                    val anchor = storage.commit(StableAssistantMessage(listOf(ContentItem.OutputText("done"))))
                    val sealed = settle(anchor)
                    assertEquals(storage.readHistoryPage(anchor, anchor, size = HistoryPaging.InitialLoadSize).items.map { it.rowKey }, sealed.keys())
                    val group = assertIs<WorkGroupHistoryItemViewModel>(sealed.peek(1))
                    assertEquals(2, group.itemCount)
                    assertEquals(2, group.messageCommitCount)
                    assertSame(oldError, sealed.at(error))
                    assertTrue(model.contains(sealed.generation, second))
                    assertEquals(HistoryRowKey(prompt, 0), sealed.keys().last())

                    storage.revert(second)
                    val reverted = withTimeout(5.seconds) { model.historyItems.first { it.generation > sealed.generation && it.size > 0 } }
                    assertFalse(model.contains(sealed.generation, first))
                    assertFalse(model.contains(reverted.generation, second))
                    assertTrue(assertIs<MessageCommitHistoryItemState.Open>(
                        assertIs<MessageCommitHistoryItemViewModel>(reverted.at(first)).state.value,
                    ).expanded)
                } finally {
                    model.close()
                }
            }
        }
    }

    historyHeadStateMachineSuite(
        name = "atomic Head = (RevertClock, CommitIndex) paging, eviction, revert, late-read, and clock-bump invariants",
        modelFactory = ::HistoryHeadReferenceModel,
        sutFactory = ::createHistoryHeadSut,
        actions = ::generateHistoryHeadTrace,
        applyModel = HistoryHeadReferenceModel::apply,
        applySut = HistoryHeadSut::apply,
        observeModel = HistoryHeadReferenceModel::observe,
        observeSut = HistoryHeadSut::observe,
        invariants = listOf(
            ::assertContiguousProjectionAndEdgeFlags,
            ::assertGenerationIdentityAndContainsInvariants,
            ::assertBoundedEvictionBudget,
        ),
        edgeCases = mapOf(
            "same-index-clock-bump-replaces-content-and-instances" to listOf(
                HistoryHeadAction.AppendUser(label = "u0", sparseMetaBefore = 1),
                HistoryHeadAction.AppendMultiOrdinal(count = 2, labelPrefix = "m"),
                HistoryHeadAction.AppendUser(label = "u1", sparseMetaBefore = 0),
                HistoryHeadAction.SeekByFraction(numerator = 1, denominator = 2),
                HistoryHeadAction.SameIndexClockBump(replacementLabel = "rewritten-same-index"),
                HistoryHeadAction.AppendUser(label = "u2", sparseMetaBefore = 0),
                HistoryHeadAction.StaleWindowOperation,
            ),
            "page-eviction-roundtrip-across-320-rows" to listOf(
                HistoryHeadAction.AppendBatch(count = 320, sparseStride = 2, labelPrefix = "ev"),
                HistoryHeadAction.SetFollowsLatest(follow = false),
                HistoryHeadAction.PageOlder,
                HistoryHeadAction.PageOlder,
                HistoryHeadAction.PageOlder,
                HistoryHeadAction.PageOlder,
                HistoryHeadAction.PageNewer,
                HistoryHeadAction.PageNewer,
                HistoryHeadAction.PageNewer,
                HistoryHeadAction.PageNewer,
                HistoryHeadAction.JumpToLatest,
            ),
            "late-read-stale-payload-dropped-after-revert" to listOf(
                HistoryHeadAction.AppendBatch(count = 240, sparseStride = 1, labelPrefix = "lr"),
                HistoryHeadAction.SetFollowsLatest(follow = false),
                HistoryHeadAction.LateReadAcrossClockBump(
                    failWithMismatch = false,
                    sameIndex = false,
                    replacementLabel = "post-revert",
                ),
                HistoryHeadAction.PageOlder,
                HistoryHeadAction.JumpToLatest,
            ),
            "late-read-clock-mismatch-recovers-after-same-index-bump" to listOf(
                HistoryHeadAction.AppendBatch(count = 240, sparseStride = 1, labelPrefix = "mm"),
                HistoryHeadAction.SetFollowsLatest(follow = false),
                HistoryHeadAction.LateReadAcrossClockBump(
                    failWithMismatch = true,
                    sameIndex = true,
                    replacementLabel = "post-same-index-bump",
                ),
                HistoryHeadAction.PageOlder,
            ),
            "open-work-sealed-then-reverted-and-reopened" to listOf(
                HistoryHeadAction.AppendUser(label = "prompt", sparseMetaBefore = 0),
                HistoryHeadAction.AppendWork(count = 3, labelPrefix = "w1"),
                HistoryHeadAction.AppendAssistantFinal(label = "final-1"),
                HistoryHeadAction.AppendWork(count = 2, labelPrefix = "w2"),
                HistoryHeadAction.RevertByFraction(keepNumerator = 1, keepDenominator = 2),
                HistoryHeadAction.AppendWork(count = 2, labelPrefix = "w3"),
                HistoryHeadAction.AppendAssistantFinal(label = "final-2"),
            ),
            "burst-append-over-max-size-evicts-older-while-following" to listOf(
                HistoryHeadAction.AppendBatch(count = 100, sparseStride = 1, labelPrefix = "b1"),
                HistoryHeadAction.AppendBatch(count = 220, sparseStride = 1, labelPrefix = "b2"),
                HistoryHeadAction.SetFollowsLatest(follow = false),
                HistoryHeadAction.PageOlder,
                HistoryHeadAction.JumpToLatest,
            ),
            "detached-append-sets-has-newer-and-load-newer-catches-up" to listOf(
                HistoryHeadAction.AppendBatch(count = 230, sparseStride = 1, labelPrefix = "dt"),
                HistoryHeadAction.SetFollowsLatest(follow = false),
                HistoryHeadAction.PageOlder,
                HistoryHeadAction.AppendUser(label = "new-1", sparseMetaBefore = 1),
                HistoryHeadAction.AppendUser(label = "new-2", sparseMetaBefore = 0),
                HistoryHeadAction.SetFollowsLatest(follow = true),
                HistoryHeadAction.PageNewer,
                HistoryHeadAction.PageNewer,
                HistoryHeadAction.SetFollowsLatest(follow = true),
            ),
            "revert-to-empty-and-regrow-timeline" to listOf(
                HistoryHeadAction.AppendUser(label = "first", sparseMetaBefore = 1),
                HistoryHeadAction.AppendAssistantFinal(label = "reply"),
                HistoryHeadAction.RevertToEmpty,
                HistoryHeadAction.AppendUser(label = "reborn", sparseMetaBefore = 0),
                HistoryHeadAction.SameIndexClockBump(replacementLabel = "reborn-v2"),
            ),
        ),
        seeds = historyHeadDefaultSeeds,
        seedOverride = System.getenv("KODEX_TEST_SEED")?.toLong(),
        closeSut = HistoryHeadSut::close,
    )
}

private sealed interface HistoryHeadAction {
    data class AppendUser(val label: String, val sparseMetaBefore: Int) : HistoryHeadAction
    data class AppendMultiOrdinal(val count: Int, val labelPrefix: String) : HistoryHeadAction
    data class AppendWork(val count: Int, val labelPrefix: String) : HistoryHeadAction
    data class AppendAssistantFinal(val label: String) : HistoryHeadAction
    data class AppendBatch(val count: Int, val sparseStride: Int, val labelPrefix: String) : HistoryHeadAction
    data class SetFollowsLatest(val follow: Boolean) : HistoryHeadAction
    data object PageOlder : HistoryHeadAction
    data object PageNewer : HistoryHeadAction
    data class SeekByFraction(val numerator: Int, val denominator: Int) : HistoryHeadAction
    data object JumpToLatest : HistoryHeadAction
    data class RevertByFraction(val keepNumerator: Int, val keepDenominator: Int) : HistoryHeadAction
    data object RevertToEmpty : HistoryHeadAction
    data class SameIndexClockBump(val replacementLabel: String) : HistoryHeadAction
    data class LateReadAcrossClockBump(
        val failWithMismatch: Boolean,
        val sameIndex: Boolean,
        val replacementLabel: String,
    ) : HistoryHeadAction
    data object StaleWindowOperation : HistoryHeadAction
}

private sealed interface RefCommit {
    data class User(val text: String) : RefCommit
    data class AssistantFinal(val text: String) : RefCommit
    data class WorkTool(val callId: String) : RefCommit
    data object InvisibleMeta : RefCommit
}

private sealed interface RefRow {
    val key: HistoryRowKey

    data class Message(override val key: HistoryRowKey, val isUser: Boolean, val text: String) : RefRow
    data class OpenTool(override val key: HistoryRowKey, val callId: String) : RefRow
    data class WorkGroup(override val key: HistoryRowKey, val itemCount: Int) : RefRow
}

private data class HistoryHeadObservation(
    val revertClock: Long,
    val headIndex: Int,
    val loadReady: Boolean,
    val hasPendingEffect: Boolean,
)

private class HistoryHeadReferenceModel {
    var revertClock: Long = 0L
        private set
    val groups: MutableList<List<RefCommit>> = mutableListOf()
    var followsLatest: Boolean = true
        private set
    var mustBeAtNewest: Boolean = true
        private set
    var allowOptimisticHasNewerOnMeta: Boolean = false
        private set
    var sawEvictionOpportunity: Boolean = false
        private set

    val headIndex: Int get() = groups.lastIndex

    fun observe(): HistoryHeadObservation = HistoryHeadObservation(
        revertClock = revertClock,
        headIndex = headIndex,
        loadReady = true,
        hasPendingEffect = false,
    )

    fun fullVisibleRows(): List<RefRow> {
        val latestAnchorIndex = groups.indexOfLast { group ->
            group.any { it is RefCommit.User || it is RefCommit.AssistantFinal }
        }
        val ascending = mutableListOf<RefRow>()
        var sealedWorkCount = 0
        for ((commitIndex, group) in groups.withIndex()) {
            val hasAnchor = group.any { it is RefCommit.User || it is RefCommit.AssistantFinal }
            if (hasAnchor) {
                sealedWorkCount += group.count { it is RefCommit.WorkTool }
                if (sealedWorkCount > 0) {
                    ascending += RefRow.WorkGroup(HistoryRowKey(commitIndex, -1), sealedWorkCount)
                    sealedWorkCount = 0
                }
                for ((ordinal, commit) in group.withIndex()) {
                    when (commit) {
                        is RefCommit.User -> ascending += RefRow.Message(HistoryRowKey(commitIndex, ordinal), true, commit.text)
                        is RefCommit.AssistantFinal -> ascending += RefRow.Message(HistoryRowKey(commitIndex, ordinal), false, commit.text)
                        is RefCommit.WorkTool, RefCommit.InvisibleMeta -> Unit
                    }
                }
            } else if (commitIndex <= latestAnchorIndex) {
                sealedWorkCount += group.count { it is RefCommit.WorkTool }
            } else {
                for ((ordinal, commit) in group.withIndex()) {
                    if (commit is RefCommit.WorkTool) {
                        ascending += RefRow.OpenTool(HistoryRowKey(commitIndex, ordinal), commit.callId)
                    }
                }
            }
        }
        return ascending.asReversed()
    }

    fun apply(action: HistoryHeadAction) {
        when (action) {
            is HistoryHeadAction.AppendUser -> {
                val hadRows = fullVisibleRows().isNotEmpty()
                repeat(action.sparseMetaBefore) { groups += listOf(RefCommit.InvisibleMeta) }
                groups += listOf(RefCommit.User(action.label))
                if (!followsLatest && hadRows) {
                    mustBeAtNewest = false
                }
            }
            is HistoryHeadAction.AppendMultiOrdinal -> {
                val hadRows = fullVisibleRows().isNotEmpty()
                groups += List(action.count) { ordinal -> RefCommit.User("${action.labelPrefix}-$ordinal") }
                if (!followsLatest && hadRows) {
                    mustBeAtNewest = false
                }
            }
            is HistoryHeadAction.AppendWork -> {
                val hadRows = fullVisibleRows().isNotEmpty()
                repeat(action.count) { i ->
                    groups += listOf(RefCommit.WorkTool("${action.labelPrefix}-$i"))
                }
                if (!followsLatest && hadRows) {
                    mustBeAtNewest = false
                }
            }
            is HistoryHeadAction.AppendAssistantFinal -> {
                val hadRows = fullVisibleRows().isNotEmpty()
                groups += listOf(RefCommit.AssistantFinal(action.label))
                if (!followsLatest && hadRows) {
                    mustBeAtNewest = false
                }
            }
            is HistoryHeadAction.AppendBatch -> {
                val hadRows = fullVisibleRows().isNotEmpty()
                repeat(action.count) { i ->
                    repeat(action.sparseStride - 1) { groups += listOf(RefCommit.InvisibleMeta) }
                    groups += listOf(RefCommit.User("${action.labelPrefix}-$i"))
                }
                if (action.count > HistoryPaging.MaxSize) sawEvictionOpportunity = true
                if (!followsLatest && hadRows) {
                    mustBeAtNewest = false
                }
            }
            is HistoryHeadAction.SetFollowsLatest -> {
                if (!action.follow) {
                    followsLatest = false
                } else if (mustBeAtNewest && !allowOptimisticHasNewerOnMeta) {
                    followsLatest = true
                }
                // Note: if window.hasNewer is true, SUT rejects setFollowsLatest(true); handled by syncing in SUT/invariant.
            }
            HistoryHeadAction.PageOlder -> {
                if (fullVisibleRows().size > HistoryPaging.InitialLoadSize) {
                    mustBeAtNewest = false
                    sawEvictionOpportunity = true
                }
            }
            HistoryHeadAction.PageNewer -> Unit
            is HistoryHeadAction.SeekByFraction -> {
                val visible = fullVisibleRows()
                val seekable = visible.filterIsInstance<RefRow.Message>()
                if (seekable.isNotEmpty()) {
                    val targetIdx = ((seekable.lastIndex * action.numerator) / action.denominator.coerceAtLeast(1))
                        .coerceIn(0, seekable.lastIndex)
                    val target = seekable[targetIdx]
                    val hasNewerVisible = visible.indexOfFirst { it.key == target.key } > 0
                    followsLatest = !hasNewerVisible
                    mustBeAtNewest = !hasNewerVisible
                    allowOptimisticHasNewerOnMeta = false
                }
            }
            HistoryHeadAction.JumpToLatest -> {
                followsLatest = true
                mustBeAtNewest = true
                allowOptimisticHasNewerOnMeta = false
            }
            is HistoryHeadAction.RevertByFraction -> {
                val untilExclusive = if (groups.isEmpty()) {
                    0
                } else {
                    ((groups.size * action.keepNumerator) / action.keepDenominator.coerceAtLeast(1))
                        .coerceIn(0, groups.size)
                }
                if (untilExclusive < groups.size) {
                    groups.subList(untilExclusive, groups.size).clear()
                }
                revertClock++
                mustBeAtNewest = true
                allowOptimisticHasNewerOnMeta = false
            }
            HistoryHeadAction.RevertToEmpty -> {
                groups.clear()
                revertClock++
                mustBeAtNewest = true
                allowOptimisticHasNewerOnMeta = false
            }
            is HistoryHeadAction.SameIndexClockBump -> {
                if (groups.isNotEmpty()) {
                    groups[groups.lastIndex] = listOf(RefCommit.User(action.replacementLabel))
                }
                revertClock++
                mustBeAtNewest = true
                allowOptimisticHasNewerOnMeta = false
            }
            is HistoryHeadAction.LateReadAcrossClockBump -> {
                if (action.sameIndex) {
                    if (groups.isNotEmpty()) {
                        groups[groups.lastIndex] = listOf(RefCommit.User(action.replacementLabel))
                    }
                } else if (groups.size > 2) {
                    val cut = (groups.size / 2).coerceAtLeast(1)
                    groups.subList(cut, groups.size).clear()
                } else {
                    groups.clear()
                }
                revertClock++
                mustBeAtNewest = true
                allowOptimisticHasNewerOnMeta = false
            }
            HistoryHeadAction.StaleWindowOperation -> Unit
        }
    }

    fun syncFollowStateFromWindow(hasNewer: Boolean, requestedFollow: Boolean) {
        if (requestedFollow && !hasNewer) {
            followsLatest = true
            mustBeAtNewest = true
            allowOptimisticHasNewerOnMeta = false
        }
    }
}

private class DelayedReadGate(
    val failWithMismatch: Boolean,
) {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
}

private class HistoryHeadTestStorage : KodexAgentStorage {
    private val mutex = Mutex()
    private val groups = mutableListOf<List<IndexedAgentCommit>>()
    private var clock = RevertClock(0)
    private var tickSeconds = 1L
    private var pendingGate: DelayedReadGate? = null

    val head = MutableStateFlow(TimelineHead(RevertClock(0), -1))
    val latestIndexFlow = MutableStateFlow(-1)

    suspend fun armNextRead(failWithMismatch: Boolean): DelayedReadGate = mutex.withLock {
        DelayedReadGate(failWithMismatch).also { pendingGate = it }
    }

    suspend fun disarmGate() = mutex.withLock {
        pendingGate?.release?.complete(Unit)
        pendingGate = null
    }

    private fun nextTimestamp(): Instant = Instant.fromEpochSeconds(tickSeconds++)

    private fun publishHeadLocked() {
        head.value = TimelineHead(clock, groups.lastIndex)
        latestIndexFlow.value = groups.lastIndex
    }

    suspend fun appendGroups(batches: List<List<AgentCommit>>) {
        mutex.withLock {
            for (commits in batches) {
                val index = groups.size
                val ts = nextTimestamp()
                groups += commits.mapIndexed { ordinal, commit -> IndexedAgentCommit(index, commit, ts, ordinal) }
            }
            publishHeadLocked()
        }
    }

    suspend fun revert(untilExclusive: Int) {
        mutex.withLock {
            if (untilExclusive <= groups.lastIndex) {
                groups.subList(untilExclusive, groups.size).clear()
            }
            clock = RevertClock(clock.value + 1)
            publishHeadLocked()
        }
    }

    suspend fun sameIndexClockBump(replacement: List<AgentCommit>?) {
        mutex.withLock {
            if (groups.isNotEmpty() && replacement != null) {
                val index = groups.lastIndex
                val ts = nextTimestamp()
                groups[index] = replacement.mapIndexed { ordinal, commit -> IndexedAgentCommit(index, commit, ts, ordinal) }
            }
            clock = RevertClock(clock.value + 1)
            publishHeadLocked()
        }
    }

    override suspend fun currentHead(): TimelineHead = mutex.withLock { head.value }

    override suspend fun currentMainTrackFrontier(): MainTrackFrontier = mutex.withLock {
        MainTrackFrontier(clock, TurnClock(0), groups.lastIndex)
    }

    private fun verifyLocked(expected: RevertClock?) {
        if (expected != null && expected != clock) {
            throw RevertClockMismatchException(expected, clock)
        }
    }

    private fun readLocked(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        reverse: Boolean,
    ): List<IndexedAgentCommit> {
        val bounded = maxOf(0, range.first)..minOf(groups.lastIndex, range.last)
        if (bounded.isEmpty()) return emptyList()
        val indexes = if (reverse) bounded.reversed() else bounded
        val selected = indexes.asSequence()
            .map { index -> groups[index].filter { it.commit.commitType in types } }
            .filter { it.isNotEmpty() }
            .take(limit)
            .toList()
        return (if (reverse) selected.asReversed() else selected).flatten()
    }

    private suspend fun <T> guardedRead(
        expectedRevertClock: RevertClock?,
        interceptable: Boolean,
        readNow: () -> T,
    ): T {
        var gate: DelayedReadGate? = null
        var preCaptured: T? = null
        val immediate = mutex.withLock {
            verifyLocked(expectedRevertClock)
            val armed = if (interceptable) pendingGate?.also { pendingGate = null } else null
            if (armed == null) {
                true to readNow()
            } else {
                gate = armed
                if (!armed.failWithMismatch) preCaptured = readNow()
                false to null
            }
        }
        if (immediate.first) {
            @Suppress("UNCHECKED_CAST")
            return immediate.second as T
        }
        val activeGate = checkNotNull(gate)
        activeGate.entered.complete(Unit)
        activeGate.release.await()
        if (activeGate.failWithMismatch) {
            return mutex.withLock {
                verifyLocked(expectedRevertClock)
                readNow()
            }
        }
        @Suppress("UNCHECKED_CAST")
        return preCaptured as T
    }

    override suspend fun countCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        expectedRevertClock: RevertClock?,
    ): Int = mutex.withLock {
        verifyLocked(expectedRevertClock)
        readLocked(range, types, Int.MAX_VALUE, reverse = false).size
    }

    override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = guardedRead(
        expectedRevertClock = expectedRevertClock,
        interceptable = false,
    ) {
        readLocked(range, types, limit, reverse = false)
    }

    override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = guardedRead(
        expectedRevertClock = expectedRevertClock,
        interceptable = AgentCommitType.UserMessage in types,
    ) {
        readLocked(range, types, limit, reverse = true)
    }

    override suspend fun summarizeWorkIntervals(ranges: List<WorkIntervalRange>): List<WorkIntervalSummary> =
        mutex.withLock {
            ranges.map { range ->
                val work = readLocked(range.toIntRange(), AgentCommitType.WorkTypes, Int.MAX_VALUE, reverse = false)
                WorkIntervalSummary(
                    firstIndex = work.firstOrNull()?.index,
                    lastIndex = work.lastOrNull()?.index,
                    itemCount = work.size,
                    lastCreatedAt = work.lastOrNull()?.createdAt,
                )
            }
        }
}

private class HistoryHeadSut(
    val scope: CoroutineScope,
    val storage: HistoryHeadTestStorage,
    val model: AgentHistoryViewModel,
) {
    var justBumpedGeneration: Boolean = false
    var bumpedFromGeneration: Long = -1L
    var previousGenerationItems: Set<HistoryItemViewModel> = emptySet()
    var lastSupersededWindow: HistoryItemWindow? = null
    var lastPagingAnchor: HistoryItemViewModel? = null
    var peakWindowSize: Int = 0
    var lastRequestedFollowsLatest: Boolean? = null

    suspend fun awaitInitialReady() {
        withTimeout(10.seconds) {
            model.loadState.first { it == AgentHistoryLoadState.Ready }
        }
        recordSnapshot()
    }

    private fun recordSnapshot() {
        val window = model.historyItems.value
        peakWindowSize = maxOf(peakWindowSize, window.size)
    }

    private fun captureOldGenerationItems() {
        val window = model.historyItems.value
        lastSupersededWindow = window
        justBumpedGeneration = true
        bumpedFromGeneration = window.generation
        previousGenerationItems = buildSet {
            for (i in 0 until window.size) add(window.peek(i))
        }
    }

    private suspend fun awaitGenerationAndReady(expectedClock: Long, expectedMinVisibleOrEmpty: Int? = null) {
        withTimeout(10.seconds) {
            model.historyItems.first { window ->
                window.generation == expectedClock &&
                    (expectedMinVisibleOrEmpty == null || (expectedMinVisibleOrEmpty == 0 && window.size == 0) || (expectedMinVisibleOrEmpty > 0 && window.size > 0))
            }
            val state = model.loadState.first { it == AgentHistoryLoadState.Ready }
            assertEquals(AgentHistoryLoadState.Ready, state)
        }
        recordSnapshot()
    }

    private suspend fun awaitWindowChange(previous: HistoryItemWindow) {
        withTimeout(10.seconds) {
            model.historyItems.first { it !== previous }
            model.loadState.first { it == AgentHistoryLoadState.Ready }
        }
        recordSnapshot()
    }

    suspend fun apply(action: HistoryHeadAction) {
        justBumpedGeneration = false
        bumpedFromGeneration = -1L
        lastPagingAnchor = null
        lastRequestedFollowsLatest = null
        when (action) {
            is HistoryHeadAction.AppendUser -> {
                val prev = model.historyItems.value
                lastSupersededWindow = prev
                val batches = buildList {
                    repeat(action.sparseMetaBefore) {
                        add(listOf(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0)))
                    }
                    add(listOf(StableUserMessage(listOf(ContentItem.InputText(action.label)))))
                }
                val newIndex = storage.head.value.headIndex + batches.size
                storage.appendGroups(batches)
                awaitRefreshSettled(prev, newIndex)
            }
            is HistoryHeadAction.AppendMultiOrdinal -> {
                val prev = model.historyItems.value
                lastSupersededWindow = prev
                val commits = List(action.count) { ordinal ->
                    StableUserMessage(listOf(ContentItem.InputText("${action.labelPrefix}-$ordinal")))
                }
                val newIndex = storage.head.value.headIndex + 1
                storage.appendGroups(listOf(commits))
                awaitRefreshSettled(prev, newIndex)
            }
            is HistoryHeadAction.AppendWork -> {
                val prev = model.historyItems.value
                lastSupersededWindow = prev
                val batches = List(action.count) { i ->
                    listOf(
                        StableFallbackJsonTool(
                            callId = "${action.labelPrefix}-$i",
                            name = "tool",
                            arguments = JsonObject(emptyMap()),
                            result = JsonPrimitive("ok"),
                            success = true,
                        ),
                    )
                }
                val newIndex = storage.head.value.headIndex + batches.size
                storage.appendGroups(batches)
                awaitRefreshSettled(prev, newIndex)
            }
            is HistoryHeadAction.AppendAssistantFinal -> {
                val prev = model.historyItems.value
                lastSupersededWindow = prev
                val newIndex = storage.head.value.headIndex + 1
                storage.appendGroups(
                    listOf(listOf(StableAssistantMessage(listOf(ContentItem.OutputText(action.label)), phase = MessagePhase.FinalAnswer))),
                )
                awaitRefreshSettled(prev, newIndex)
            }
            is HistoryHeadAction.AppendBatch -> {
                val prev = model.historyItems.value
                lastSupersededWindow = prev
                val batches = buildList {
                    repeat(action.count) { i ->
                        repeat(action.sparseStride - 1) {
                            add(listOf(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0)))
                        }
                        add(listOf(StableUserMessage(listOf(ContentItem.InputText("${action.labelPrefix}-$i")))))
                    }
                }
                val newIndex = storage.head.value.headIndex + batches.size
                storage.appendGroups(batches)
                awaitRefreshSettled(prev, newIndex)
            }
            is HistoryHeadAction.SetFollowsLatest -> {
                lastRequestedFollowsLatest = action.follow
                val window = model.historyItems.value
                model.setFollowsLatest(window, action.follow)
            }
            HistoryHeadAction.PageOlder -> {
                val prev = model.historyItems.value
                if (prev.hasOlder && prev.size > 0) {
                    lastSupersededWindow = prev
                    val pos = (prev.size - HistoryPaging.PrefetchDistance / 2).coerceIn(0, prev.size - 1)
                    val anchor = prev.peek(pos)
                    lastPagingAnchor = anchor
                    model.reportViewport(prev, listOf(anchor))
                    awaitWindowChange(prev)
                }
            }
            HistoryHeadAction.PageNewer -> {
                val prev = model.historyItems.value
                if (prev.hasNewer && prev.size > 0) {
                    lastSupersededWindow = prev
                    val pos = (HistoryPaging.PrefetchDistance / 2).coerceIn(0, prev.size - 1)
                    val anchor = prev.peek(pos)
                    lastPagingAnchor = anchor
                    model.reportViewport(prev, listOf(anchor))
                    awaitWindowChange(prev)
                }
            }
            is HistoryHeadAction.SeekByFraction -> {
                val targetKey = pickSeekableMessageKey(action.numerator, action.denominator)
                if (targetKey != null) {
                    lastSupersededWindow = model.historyItems.value
                    model.requestScrollToRow(targetKey)
                    val effect = withTimeout(10.seconds) {
                        model.pendingScrollEffect.first { it != null }
                    }!!
                    val item = assertIsItemTarget(effect.target)
                    assertEquals(targetKey.commitIndex, (item as MessageHistoryItemViewModel).index)
                    model.acknowledgeScrollEffect(effect)
                    withTimeout(10.seconds) {
                        model.loadState.first { it == AgentHistoryLoadState.Ready }
                    }
                    assertNull(model.pendingScrollEffect.value)
                    recordSnapshot()
                }
            }
            HistoryHeadAction.JumpToLatest -> {
                lastSupersededWindow = model.historyItems.value
                model.requestScrollToLatest()
                val effect = withTimeout(10.seconds) {
                    model.pendingScrollEffect.first { it != null }
                }!!
                assertEquals(HistoryScrollTarget.Latest, effect.target)
                model.acknowledgeScrollEffect(effect)
                withTimeout(10.seconds) {
                    model.loadState.first { it == AgentHistoryLoadState.Ready }
                }
                assertNull(model.pendingScrollEffect.value)
                recordSnapshot()
            }
            is HistoryHeadAction.RevertByFraction -> {
                captureOldGenerationItems()
                val size = storage.head.value.headIndex + 1
                val untilExclusive = if (size <= 0) {
                    0
                } else {
                    ((size * action.keepNumerator) / action.keepDenominator.coerceAtLeast(1)).coerceIn(0, size)
                }
                val expectedClock = storage.head.value.revertClock.value + 1
                storage.revert(untilExclusive)
                awaitGenerationAndReady(expectedClock)
                assertNull(model.pendingScrollEffect.value)
            }
            HistoryHeadAction.RevertToEmpty -> {
                captureOldGenerationItems()
                val expectedClock = storage.head.value.revertClock.value + 1
                storage.revert(0)
                awaitGenerationAndReady(expectedClock, expectedMinVisibleOrEmpty = 0)
                assertNull(model.pendingScrollEffect.value)
            }
            is HistoryHeadAction.SameIndexClockBump -> {
                captureOldGenerationItems()
                val expectedClock = storage.head.value.revertClock.value + 1
                val hasEntries = storage.head.value.headIndex >= 0
                storage.sameIndexClockBump(
                    if (hasEntries) listOf(StableUserMessage(listOf(ContentItem.InputText(action.replacementLabel)))) else null,
                )
                awaitGenerationAndReady(expectedClock)
                assertNull(model.pendingScrollEffect.value)
            }
            is HistoryHeadAction.LateReadAcrossClockBump -> {
                captureOldGenerationItems()
                val current = model.historyItems.value
                val expectedClock = storage.head.value.revertClock.value + 1
                val gate = storage.armNextRead(failWithMismatch = action.failWithMismatch)
                try {
                    val triggered = if (current.hasOlder && current.size > 0) {
                        val pos = (current.size - HistoryPaging.PrefetchDistance / 2).coerceIn(0, current.size - 1)
                        val anchor = current.peek(pos)
                        model.reportViewport(current, listOf(anchor))
                        true
                    } else if (storage.head.value.headIndex >= 0) {
                        model.requestScrollToLatest()
                        true
                    } else {
                        false
                    }
                    if (triggered) {
                        withTimeout(5.seconds) { gate.entered.await() }
                    }
                    if (action.sameIndex) {
                        val hasEntries = storage.head.value.headIndex >= 0
                        storage.sameIndexClockBump(
                            if (hasEntries) listOf(StableUserMessage(listOf(ContentItem.InputText(action.replacementLabel)))) else null,
                        )
                    } else {
                        val size = storage.head.value.headIndex + 1
                        val cut = if (size > 2) (size / 2).coerceAtLeast(1) else 0
                        storage.revert(cut)
                    }
                    gate.release.complete(Unit)
                } finally {
                    storage.disarmGate()
                }
                awaitGenerationAndReady(expectedClock)
                assertNull(model.pendingScrollEffect.value)
            }
            HistoryHeadAction.StaleWindowOperation -> {
                val stale = lastSupersededWindow
                val current = model.historyItems.value
                if (stale != null && stale !== current && stale.size > 0) {
                    val followBefore = model.followsLatest.value
                    stale[stale.size - 1]
                    model.reportViewport(stale, listOf(stale.peek(0)))
                    model.setFollowsLatest(stale, !followBefore)
                    assertEquals(followBefore, model.followsLatest.value, "Stale window must not mutate follow state.")
                    assertSame(current, model.historyItems.value, "Stale window access must not replace current window.")
                }
            }
        }
    }

    private suspend fun awaitRefreshSettled(previous: HistoryItemWindow, newHeadIndex: Int) {
        withTimeout(10.seconds) {
            if ((model.followsLatest.value || previous.size == 0) && !previous.hasNewer) {
                model.historyItems.first { window ->
                    window !== previous && window.size > 0 && window.keyAt(0).let { key ->
                        (key as HistoryRowKey).commitIndex == newHeadIndex
                    }
                }
            } else if (previous.size > 0 && !previous.hasNewer) {
                model.historyItems.first { it !== previous && it.hasNewer }
            }
            model.loadState.first { it == AgentHistoryLoadState.Ready }
        }
        recordSnapshot()
    }

    private suspend fun pickSeekableMessageKey(numerator: Int, denominator: Int): HistoryRowKey? {
        val head = storage.currentHead()
        if (head.headIndex < 0) return null
        val commits = storage.getFirstCommitsIn(
            0..head.headIndex,
            setOf(AgentCommitType.UserMessage, AgentCommitType.AssistantMessageFinal),
            Int.MAX_VALUE,
            head.revertClock,
        )
        if (commits.isEmpty()) return null
        val newestFirst = commits.asReversed()
        val idx = ((newestFirst.lastIndex * numerator) / denominator.coerceAtLeast(1)).coerceIn(0, newestFirst.lastIndex)
        val chosen = newestFirst[idx]
        return HistoryRowKey(chosen.index, chosen.ordinal)
    }

    suspend fun observe(): HistoryHeadObservation {
        val window = model.historyItems.value
        val head = storage.currentHead()
        return HistoryHeadObservation(
            revertClock = window.generation,
            headIndex = head.headIndex,
            loadReady = model.loadState.value == AgentHistoryLoadState.Ready,
            hasPendingEffect = model.pendingScrollEffect.value != null,
        )
    }

    suspend fun close() {
        storage.disarmGate()
        model.close()
        scope.cancel()
    }
}

private suspend fun createHistoryHeadSut(): HistoryHeadSut {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val storage = HistoryHeadTestStorage()
    val vm = createAgentHistoryViewModel(
        AgentHistorySource(
            storage = storage,
            latestIndex = storage.latestIndexFlow,
            head = storage.head,
        ),
        scope,
        MutableStateFlow(false),
    )
    return HistoryHeadSut(scope, storage, vm).also { it.awaitInitialReady() }
}

private fun assertIsItemTarget(target: HistoryScrollTarget): HistoryItemViewModel {
    assertTrue(target is HistoryScrollTarget.Item, "Expected Item scroll target, got $target")
    return target.item
}

private suspend fun assertContiguousProjectionAndEdgeFlags(model: HistoryHeadReferenceModel, sut: HistoryHeadSut) {
    val window = sut.model.historyItems.value
    sut.lastRequestedFollowsLatest?.let { requested ->
        model.syncFollowStateFromWindow(window.hasNewer, requested)
    }
    val expectedFull = model.fullVisibleRows()
    assertEquals(model.revertClock, window.generation, "Window generation must match atomic Head.revertClock.")
    assertEquals(AgentHistoryLoadState.Ready, sut.model.loadState.value)

    val actualKeys = List(window.size) { window.keyAt(it) as HistoryRowKey }
    if (expectedFull.isEmpty()) {
        assertTrue(actualKeys.isEmpty(), "Expected empty window for empty timeline, got $actualKeys")
        assertFalse(window.hasOlder, "Empty timeline cannot have older items.")
        assertFalse(window.hasNewer, "Empty timeline cannot have newer items.")
        return
    }

    assertTrue(actualKeys.isNotEmpty(), "Non-empty timeline must project a non-empty window.")
    val expectedKeys = expectedFull.map(RefRow::key)
    val start = expectedKeys.indexOf(actualKeys.first())
    assertTrue(start >= 0, "Window head key ${actualKeys.first()} not found in reference projection $expectedKeys")
    val end = start + actualKeys.size
    assertTrue(end <= expectedFull.size, "Window slice [$start, $end) exceeds reference size ${expectedFull.size}")
    assertEquals(
        expectedKeys.subList(start, end),
        actualKeys,
        "Window keys must be an exact contiguous slice of the reference projection.",
    )

    for (i in 0 until window.size) {
        val item = window.peek(i)
        when (val ref = expectedFull[start + i]) {
            is RefRow.Message -> {
                val msg = assertNotNull(item as? MessageHistoryItemViewModel, "Expected Message row at $i, got $item")
                assertEquals(ref.key.commitIndex, msg.index)
                val ready = assertNotNull(
                    msg.state.value as? MessageHistoryItemState.Ready,
                    "Expected Ready state for message at ${ref.key}, got ${msg.state.value}",
                )
                val actualText = when (val ev = ready.event) {
                    is StableUserMessage -> (ev.content.single() as ContentItem.InputText).text
                    is StableAssistantMessage -> (ev.content.single() as ContentItem.OutputText).text
                    else -> error("Unexpected message event: $ev")
                }
                assertEquals(ref.text, actualText, "Message content at ${ref.key} must match reference projection.")
            }
            is RefRow.OpenTool -> {
                val tool = assertNotNull(item as? ToolHistoryItemViewModel, "Expected Tool row at $i, got $item")
                assertEquals(ref.key.commitIndex, tool.index)
            }
            is RefRow.WorkGroup -> {
                val group = assertNotNull(item as? WorkGroupHistoryItemViewModel, "Expected WorkGroup row at $i, got $item")
                assertEquals(ref.itemCount, group.itemCount, "WorkGroup itemCount must match reference count.")
            }
        }
    }

    assertEquals(end < expectedFull.size, window.hasOlder, "hasOlder must match whether older visible rows exist.")
    if (start > 0) {
        assertTrue(window.hasNewer, "hasNewer must be true when newer visible rows exist above the window.")
    }
    if (model.followsLatest && model.mustBeAtNewest) {
        assertEquals(0, start, "When following latest at newest edge, window must start at newest visible row.")
        assertFalse(window.hasNewer, "When following latest at newest edge, hasNewer must be false.")
    }
    assertEquals(model.followsLatest, sut.model.followsLatest.value, "followsLatest must match reference intent.")
}

private suspend fun assertGenerationIdentityAndContainsInvariants(model: HistoryHeadReferenceModel, sut: HistoryHeadSut) {
    val window = sut.model.historyItems.value
    if (sut.justBumpedGeneration) {
        val oldGen = sut.bumpedFromGeneration
        assertEquals(oldGen + 1, window.generation, "Clock bump must advance window.generation by 1.")
        for (i in 0 until window.size) {
            val currentItem = window.peek(i)
            for (oldItem in sut.previousGenerationItems) {
                assertNotSame(
                    oldItem,
                    currentItem,
                    "RevertClock bump ($oldGen -> ${window.generation}) must replace cached item instances.",
                )
            }
            val key = window.keyAt(i) as HistoryRowKey
            assertFalse(
                sut.model.contains(oldGen, key.commitIndex),
                "contains() must reject superseded generation $oldGen.",
            )
        }
        val oldMessage = sut.previousGenerationItems.firstOrNull { it is MessageHistoryItemViewModel } as? MessageHistoryItemViewModel
        if (oldMessage != null) {
            val rejected = try {
                oldMessage.readTimestamp()
                false
            } catch (_: IllegalStateException) {
                true
            }
            assertTrue(rejected, "Released item from superseded generation $oldGen must reject readTimestamp().")
        }
    }
    sut.lastPagingAnchor?.let { anchor ->
        assertTrue(
            (0 until window.size).any { window.peek(it) === anchor },
            "Viewport anchor instance must be preserved across same-generation paging.",
        )
    }
    if (window.size > 0) {
        val sampleKey = window.keyAt(0) as HistoryRowKey
        assertTrue(
            sut.model.contains(window.generation, sampleKey.commitIndex),
            "contains() must accept current generation ${window.generation} and visible index ${sampleKey.commitIndex}.",
        )
        assertFalse(
            sut.model.contains(window.generation + 1, sampleKey.commitIndex),
            "contains() must reject future generation.",
        )
    }
}

private suspend fun assertBoundedEvictionBudget(model: HistoryHeadReferenceModel, sut: HistoryHeadSut) {
    val window = sut.model.historyItems.value
    assertTrue(
        window.size <= HistoryPaging.MaxSize,
        "Window size ${window.size} exceeded HistoryPaging.MaxSize (${HistoryPaging.MaxSize}).",
    )
    if (model.sawEvictionOpportunity) {
        assertTrue(
            sut.peakWindowSize <= HistoryPaging.MaxSize,
            "Peak retained window size ${sut.peakWindowSize} exceeded MaxSize (${HistoryPaging.MaxSize}).",
        )
    }
}

private fun generateHistoryHeadTrace(random: Random): List<HistoryHeadAction> {
    val length = random.nextInt(14, 24)
    var seq = 0
    return List(length) { step ->
        if (step == 0 && random.nextBoolean()) {
            return@List HistoryHeadAction.AppendBatch(
                count = random.nextInt(200, 290),
                sparseStride = random.nextInt(1, 3),
                labelPrefix = "init-${seq++}",
            )
        }
        when (random.nextInt(100)) {
            in 0..17 -> HistoryHeadAction.AppendUser("u-${seq++}", sparseMetaBefore = random.nextInt(0, 3))
            in 18..25 -> HistoryHeadAction.AppendMultiOrdinal(random.nextInt(2, 5), "mo-${seq++}")
            in 26..33 -> HistoryHeadAction.AppendWork(random.nextInt(1, 4), "wk-${seq++}")
            in 34..42 -> HistoryHeadAction.AppendAssistantFinal("a-${seq++}")
            in 43..48 -> HistoryHeadAction.AppendBatch(random.nextInt(65, 140), random.nextInt(1, 3), "bg-${seq++}")
            in 49..56 -> HistoryHeadAction.SetFollowsLatest(random.nextBoolean())
            in 57..66 -> HistoryHeadAction.PageOlder
            in 67..74 -> HistoryHeadAction.PageNewer
            in 75..80 -> HistoryHeadAction.SeekByFraction(random.nextInt(0, 5), 4)
            in 81..84 -> HistoryHeadAction.JumpToLatest
            in 85..89 -> HistoryHeadAction.RevertByFraction(random.nextInt(1, 4), 4)
            in 90..93 -> HistoryHeadAction.SameIndexClockBump("bump-${seq++}")
            in 94..97 -> HistoryHeadAction.LateReadAcrossClockBump(
                failWithMismatch = random.nextBoolean(),
                sameIndex = random.nextBoolean(),
                replacementLabel = "late-${seq++}",
            )
            else -> HistoryHeadAction.StaleWindowOperation
        }
    }
}

// Local TestBalloon stateMachineSuite runner matching :utils-test-model-dsl semantics so this suite
// remains strictly inside app/component/history/viewmodel/src/jvmTest/ without editing build.gradle.kts.
private fun <Model, Sut, Action, Observation> TestSuiteScope.historyHeadStateMachineSuite(
    name: String,
    modelFactory: () -> Model,
    sutFactory: suspend () -> Sut,
    actions: (Random) -> List<Action>,
    applyModel: (Model, Action) -> Unit,
    applySut: suspend (Sut, Action) -> Unit,
    observeModel: (Model) -> Observation,
    observeSut: suspend (Sut) -> Observation,
    invariants: List<suspend (Model, Sut) -> Unit>,
    edgeCases: Map<String, List<Action>>,
    seeds: List<Long>,
    seedOverride: Long?,
    closeSut: suspend (Sut) -> Unit,
) {
    val selectedSeeds = seedOverride?.let { listOf(it) } ?: seeds.distinct()
    require(edgeCases.isNotEmpty() || selectedSeeds.isNotEmpty()) { "$name has no cases" }
    testSuite(name) {
        if (seedOverride == null) {
            for ((label, trace) in edgeCases) {
                test("edge $label") {
                    withContext(Dispatchers.Default) {
                        checkHistoryHeadTrace("edge case: $label", trace) { candidate ->
                            replayHistoryHeadTrace(
                                candidate, modelFactory, sutFactory,
                                applyModel, applySut, observeModel, observeSut, invariants, closeSut,
                            )
                        }
                    }
                }
            }
        }
        for (seed in selectedSeeds) {
            test("seed $seed") {
                withContext(Dispatchers.Default) {
                    val trace = actions(Random(seed))
                    checkHistoryHeadTrace("KODEX_TEST_SEED=$seed", trace) { candidate ->
                        replayHistoryHeadTrace(
                            candidate, modelFactory, sutFactory,
                            applyModel, applySut, observeModel, observeSut, invariants, closeSut,
                        )
                    }
                }
            }
        }
    }
}

private data class HistoryHeadDivergence(
    val step: Int,
    val check: String,
    val diff: String,
    val cause: Throwable? = null,
) {
    fun sameKind(other: HistoryHeadDivergence): Boolean =
        check == other.check && cause?.let { it::class } == other.cause?.let { it::class }
}

private suspend inline fun captureHistoryHeadFailure(block: () -> Unit): Throwable? =
    try {
        block()
        null
    } catch (error: CancellationException) {
        throw error
    } catch (error: AssertionError) {
        error
    } catch (error: Exception) {
        error
    }

private suspend fun <Model, Sut, Action, Observation> replayHistoryHeadTrace(
    trace: List<Action>,
    modelFactory: () -> Model,
    sutFactory: suspend () -> Sut,
    applyModel: (Model, Action) -> Unit,
    applySut: suspend (Sut, Action) -> Unit,
    observeModel: (Model) -> Observation,
    observeSut: suspend (Sut) -> Observation,
    invariants: List<suspend (Model, Sut) -> Unit>,
    closeSut: suspend (Sut) -> Unit,
): HistoryHeadDivergence? {
    val model = modelFactory()
    val sut = sutFactory()
    var primary: Throwable? = null
    var divergence: HistoryHeadDivergence? = null
    try {
        for ((step, action) in trace.withIndex()) {
            applyModel(model, action)
            val expected = observeModel(model)
            captureHistoryHeadFailure { applySut(sut, action) }?.let {
                return HistoryHeadDivergence(step, "SUT action", "expected: $expected\nactual: threw $it", it)
                    .also { divergence = it }
            }
            var actual: Observation? = null
            captureHistoryHeadFailure { actual = observeSut(sut) }?.let {
                return HistoryHeadDivergence(step, "SUT observation", "expected: $expected\nactual: threw $it", it)
                    .also { divergence = it }
            }
            if (expected != actual) {
                return HistoryHeadDivergence(step, "observable state", "expected: $expected\nactual:   $actual")
                    .also { divergence = it }
            }
            for ((index, invariant) in invariants.withIndex()) {
                captureHistoryHeadFailure { invariant(model, sut) }?.let {
                    return HistoryHeadDivergence(step, "invariant ${index + 1}", "expected: $expected\nactual:   $actual\n$it", it)
                        .also { divergence = it }
                }
            }
        }
        return null
    } catch (error: Throwable) {
        primary = error
        throw error
    } finally {
        try {
            withContext(NonCancellable) { closeSut(sut) }
        } catch (error: Throwable) {
            if (primary != null) {
                primary.addSuppressed(error)
            } else {
                divergence?.let { error.addSuppressed(AssertionError("${it.check} at step ${it.step + 1}\n${it.diff}", it.cause)) }
                throw error
            }
        }
    }
}

private suspend fun <Action> checkHistoryHeadTrace(
    reproduction: String,
    original: List<Action>,
    replay: suspend (List<Action>) -> HistoryHeadDivergence?,
) {
    val first = replay(original) ?: return
    var minimal = original.take(first.step + 1)
    var failure = first
    var partitions = 2
    while (minimal.isNotEmpty()) {
        val chunkSize = 1 + (minimal.size - 1) / partitions
        var reduced = false
        for (start in minimal.indices step chunkSize) {
            val end = start + minOf(chunkSize, minimal.size - start)
            val candidate = minimal.take(start) + minimal.drop(end)
            val result = replay(candidate)
            if (result != null && result.sameKind(first)) {
                minimal = candidate.take(result.step + 1)
                failure = result
                partitions = maxOf(2, partitions - 1)
                reduced = true
                break
            }
        }
        if (!reduced) {
            if (chunkSize == 1) break
            partitions += minOf(partitions, minimal.size - partitions)
        }
    }
    throw AssertionError(
        buildString {
            appendLine("State machine failed ($reproduction)")
            appendLine("Original action trace: $original")
            appendLine("Minimal failing action trace: $minimal")
            appendLine("First divergent step in original trace: ${first.step + 1} (${original[first.step]}) [${first.check}]")
            appendLine(first.diff)
            appendLine("First divergent step in minimal trace: ${failure.step + 1} (${minimal[failure.step]}) [${failure.check}]")
            append(failure.diff)
        },
        first.cause,
    )
}
