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
    test("work group children use both coordinates of a one-based commit") {
        val index = Int.MAX_VALUE + 1L
        val children = List(2) { ReasoningHistoryItemViewModel(index, Duration.ZERO) }
        val keys = listOf(HistoryRowKey(index, 1), HistoryRowKey(index, 0))
        assertEquals(keys, WorkGroupHistoryItemState.Expanded(children, Duration.ZERO, keys).childKeys)
        assertFailsWith<IllegalArgumentException> { WorkGroupHistoryItemState.Expanded(children, Duration.ZERO, keys.reversed()) }
        assertFailsWith<IllegalArgumentException> { WorkGroupHistoryItemState.Expanded(children, Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { ReasoningHistoryItemViewModel(0L, Duration.ZERO) }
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
    override val index: Long,
) : ToolHistoryItemViewModel {
    override val state: StateFlow<ToolHistoryItemState> =
        MutableStateFlow(ToolHistoryItemState.Failed(
            io.github.stream29.kodex.app.history.contract.HistoryReadFailure(IllegalStateException("Tool unavailable")),
        ))

    override fun expand() = Unit

    override fun collapse() = Unit
}

private class TestPatchHistoryItemViewModel(
    override val index: Long,
) : PatchHistoryItemViewModel {
    override val state: StateFlow<PatchHistoryItemState> =
        MutableStateFlow(PatchHistoryItemState.Failed(
            io.github.stream29.kodex.app.history.contract.HistoryReadFailure(IllegalStateException("Patch unavailable")),
        ))

    override fun expand() = Unit

    override fun collapse() = Unit
}
