package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.applypatch.Patch
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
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
        val planUpdate = IndexEvent.NoSteer.PlanUpdate(UpdatePlanArgs(plan = emptyList()))
        assertEquals(planUpdate, PlanUpdateHistoryItemViewModel(1L, planUpdate, Duration.ZERO).event)
        assertFailsWith<IllegalArgumentException> {
            PlanUpdateHistoryItemViewModel(0L, planUpdate, Duration.ZERO)
        }
        assertFailsWith<IllegalArgumentException> {
            PlanUpdateHistoryItemViewModel(1L, planUpdate, (-1).milliseconds)
        }
        val ask = StableAskUserEvent(
            AskId(1),
            RequestUserInputArgs(emptyList()),
            RequestUserInputResponse(emptyMap()),
        )
        val askItem = RequestUserInputHistoryItemViewModel(2L, ask, Duration.ZERO, AgentId(7))
        assertEquals(AgentId(7), askItem.agentId)
        assertFailsWith<IllegalArgumentException> {
            RequestUserInputHistoryItemViewModel(0L, ask, Duration.ZERO, AgentId(7))
        }
        assertFailsWith<IllegalArgumentException> {
            RequestUserInputHistoryItemViewModel(2L, ask, Duration.INFINITE, AgentId(7))
        }
    }

    test("historyMessageEventClosesOverConversationMessagesOnly") {
        assertIs<HistoryMessageEvent.User>(
            HistoryMessageEvent.fromOrNull(StableUserMessage(listOf(ContentItem.InputText("hi")))),
        )
        assertIs<HistoryMessageEvent.Assistant>(
            HistoryMessageEvent.fromOrNull(AssistantMessage.Final(listOf(ContentItem.OutputText("ok")))),
        )
        assertIs<HistoryMessageEvent.Developer>(
            HistoryMessageEvent.fromOrNull(IndexEvent.NoSteer.LegacyDeveloperMessage(emptyList())),
        )
        assertIs<HistoryMessageEvent.Agent>(
            HistoryMessageEvent.fromOrNull(
                StableAgentMessage("a", "b", listOf(AgentMessageInputContent.InputText("ping"))),
            ),
        )
        assertIs<HistoryMessageEvent.Schedule>(
            HistoryMessageEvent.fromOrNull(StableScheduleEvent(1L, "desc")),
        )
        assertIs<HistoryMessageEvent.SubagentCreated>(
            HistoryMessageEvent.fromOrNull(IndexEvent.NoSteer.SubagentCreated(AgentId(2))),
        )
        assertIs<HistoryMessageEvent.SubagentCompleted>(
            HistoryMessageEvent.fromOrNull(StableSubagentCompletedEvent(AgentId(2))),
        )
        assertIs<HistoryMessageEvent.SubagentAsk>(
            HistoryMessageEvent.fromOrNull(StableSubagentAskEvent(AgentId(2), AskId(1), RevertClock(0))),
        )

        assertNull(HistoryMessageEvent.fromOrNull(IndexEvent.NoSteer.ProgressNote("step")))
        assertNull(HistoryMessageEvent.fromOrNull(IndexEvent.NoSteer.PlanUpdate(UpdatePlanArgs(plan = emptyList()))))
        assertNull(HistoryMessageEvent.fromOrNull(IndexEvent.NoSteer.FailureNotice("boom")))
        assertNull(HistoryMessageEvent.fromOrNull(IndexEvent.Steer.TurnAborted(TurnAbortReason.Cancelled)))
        assertNull(
            HistoryMessageEvent.fromOrNull(
                StableAskUserEvent(AskId(1), RequestUserInputArgs(emptyList()), RequestUserInputResponse(emptyMap())),
            ),
        )
    }
}
