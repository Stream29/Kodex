package io.github.stream29.kodex.app.history.contract.item

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

val workGroupHistoryItemContractTest by testSuite {
    test("work groups accept notes while note expansions contain only actual actions") {
        val note = object : MessageCommitHistoryItemViewModel {
            override val commitIndex = 9
            override val message = "progress\nnote"
            override val workItemCount = 1
            override val elapsed = 8.milliseconds
            override val state = MutableStateFlow<MessageCommitHistoryItemState>(MessageCommitHistoryItemState.Collapsed)
            override fun toggle() = Unit
        }
        val bare = ReasoningHistoryItemViewModel(index = 8, elapsed = Duration.ZERO)
        val action = ReasoningHistoryItemViewModel(index = 10, elapsed = Duration.ZERO)
        assertEquals(9, note.index)
        assertEquals(listOf(note, bare), WorkGroupHistoryItemState.Expanded(listOf(note, bare), Duration.ZERO).children)
        val expanded = MessageCommitHistoryItemState.Expanded(listOf(action))
        assertEquals(listOf(HistoryRowKey(10, 0)), expanded.childKeys)
        assertFailsWith<IllegalArgumentException> { MessageCommitHistoryItemState.Expanded(listOf(note)) }
        assertFailsWith<IllegalArgumentException> { MessageCommitHistoryItemState.Expanded(listOf(bare, action)) }
        assertFailsWith<IllegalArgumentException> {
            MessageCommitHistoryItemState.Expanded(listOf(action), listOf(HistoryRowKey(9, 0)))
        }
    }

    test("expandedStateAcceptsAnyNonEmptyNewestFirstChildren") {
        val children = listOf<WorkGroupChildHistoryItemViewModel>(
            ReasoningHistoryItemViewModel(index = 10, elapsed = Duration.ZERO),
            TestToolHistoryItemViewModel(index = 7),
            TestPatchHistoryItemViewModel(index = 4),
        )

        val expanded = WorkGroupHistoryItemState.Expanded(
            children = children,
            elapsed = 5.milliseconds,
        )

        assertEquals(children, expanded.children)
        assertEquals(
            children.take(1),
            WorkGroupHistoryItemState.Expanded(
                children = children.take(1),
                elapsed = Duration.ZERO,
            ).children,
        )
        assertFailsWith<IllegalArgumentException> {
            WorkGroupHistoryItemState.Expanded(
                children = emptyList(),
                elapsed = Duration.ZERO,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            WorkGroupHistoryItemState.Expanded(
                children = children.reversed(),
                elapsed = Duration.ZERO,
            )
        }
    }
}

private class TestToolHistoryItemViewModel(
    override val index: Int,
) : ToolHistoryItemViewModel {
    override val state: StateFlow<ToolHistoryItemState> =
        MutableStateFlow(ToolHistoryItemState.Failed(
            io.github.stream29.kodex.app.history.contract.HistoryReadFailure(IllegalStateException("Tool unavailable")),
        ))

    override fun expand() = Unit

    override fun collapse() = Unit
}

private class TestPatchHistoryItemViewModel(
    override val index: Int,
) : PatchHistoryItemViewModel {
    override val state: StateFlow<PatchHistoryItemState> =
        MutableStateFlow(PatchHistoryItemState.Failed(
            io.github.stream29.kodex.app.history.contract.HistoryReadFailure(IllegalStateException("Patch unavailable")),
        ))

    override fun expand() = Unit

    override fun collapse() = Unit
}
