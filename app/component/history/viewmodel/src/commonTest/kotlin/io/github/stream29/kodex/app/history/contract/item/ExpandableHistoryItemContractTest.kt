package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.utils.applypatch.Patch
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

val expandableHistoryItemContractTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("reasoningDisclosesReadableSummaryOnly") {
        val readable = ReasoningHistoryItemViewModel(1, Duration.ZERO, "Summary\n\nMore detail")
        assertFalse(readable.expanded.value)
        readable.toggleExpanded()
        assertTrue(readable.expanded.value)
        assertEquals("Summary\n\nMore detail", readable.summary)
        readable.toggleExpanded()
        assertFalse(readable.expanded.value)

        val encryptedOnly = ReasoningHistoryItemViewModel(1, Duration.ZERO, " \n")
        encryptedOnly.toggleExpanded()
        assertFalse(encryptedOnly.expanded.value)
    }

    test("loadedHeadersRetainOnlyValidatedOneLinePresentation") {
        val tool = ToolHistoryItemHeader.Summary(
            summary = "Run tests",
            status = "completed",
            elapsed = 12.milliseconds,
        )
        val patch = PatchHistoryItemHeader(
            target = PatchHistoryItemTarget.FileCount(2),
            status = PatchHistoryItemStatus.Completed,
            elapsed = 4.milliseconds,
        )

        assertEquals("Run tests", tool.summary)
        assertEquals(PatchHistoryItemTarget.FileCount(2), patch.target)
        assertFailsWith<IllegalArgumentException> {
            tool.copy(summary = " ")
        }
        assertFailsWith<IllegalArgumentException> {
            patch.copy(elapsed = Duration.INFINITE)
        }
    }

    test("ordinaryToolStateRejectsSpecializedBreakerEvents") {
        val header = ToolHistoryItemHeader.Summary(
            summary = "Apply patch",
            status = "completed",
            elapsed = Duration.ZERO,
        )

        assertFailsWith<IllegalArgumentException> {
            ToolHistoryItemState.Expanded(
                header = header,
                event = StablePatch(
                    callId = "call",
                    diff = Patch(patch = "", hunks = emptyList()),
                    result = StablePatchToolExecutionResult.Failure("not applied"),
                ),
            )
        }
    }

    test("immutableItemsAndReadyStatesRejectInvalidDurations") {
        assertFailsWith<IllegalArgumentException> {
            ReasoningHistoryItemViewModel(
                index = 1,
                elapsed = (-1).milliseconds,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ContextCompactionHistoryItemViewModel(
                index = 1,
                elapsed = Duration.INFINITE,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            TurnStatusHistoryItemViewModel(
                index = 1,
                event = IndexEvent.Steer.TurnAborted(abortReason = TurnAbortReason.Cancelled),
                elapsed = Duration.INFINITE,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            WorkGroupHistoryItemState.Collapsed(Duration.INFINITE)
        }
    }
}
