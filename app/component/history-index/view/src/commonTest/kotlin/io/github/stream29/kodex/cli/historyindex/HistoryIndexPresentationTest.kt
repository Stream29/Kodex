package io.github.stream29.kodex.cli.historyindex

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.requestuserinput.*
import kotlin.test.*

val historyIndexPresentationTest by testSuite {
    test("plan details retain typed steps alongside the safe terminal fallback") {
        val event = StablePlanUpdate("plan", arguments = UpdatePlanArgs("  Note  ", listOf(
            PlanItemArg("first", StepStatus.Completed),
            PlanItemArg("   ", StepStatus.Pending),
            PlanItemArg("last  ", StepStatus.InProgress),
        )))
        val presentation = historyIndexDetailPresentation(
            HistoryIndexEntryDetail(HistoryIndexEntryKind.PlanUpdate, "terminal fallback", plan = event),
        )
        val plan = assertNotNull(presentation.plan)
        assertEquals("terminal fallback", presentation.content)
        assertEquals("Note  ", plan.explanation)
        assertEquals(listOf("first", "[empty]", "last"), plan.steps.map { it.step })
        assertEquals(listOf(StepStatus.Completed, StepStatus.Pending, StepStatus.InProgress), plan.steps.map { it.status })
        assertFalse(plan.pending)
        assertNull(presentation.questionRows)
    }

    test("empty plan detail preserves index empty and explanation-only branches") {
        fun presentation(explanation: String?) = historyIndexDetailPresentation(
            HistoryIndexEntryDetail(
                HistoryIndexEntryKind.PlanUpdate, "fallback",
                plan = StablePlanUpdate("plan", arguments = UpdatePlanArgs(explanation, emptyList())),
            ),
        ).plan
        assertEquals("[empty]", assertNotNull(presentation(null)).emptyLabel)
        val explanationOnly = assertNotNull(presentation("  Note  "))
        assertEquals("Note", explanationOnly.explanation)
        assertNull(explanationOnly.emptyLabel)
    }

    test("row values and linear positions stay separate from platform decoration") {
        assertEquals(
            HistoryIndexRowPresentation("┌● Original", HistoryIndexRowPosition.Single),
            historyIndexRowPresentation(
                HistoryIndexEntry(7, HistoryIndexEntryKind.UserMessage, "┌● Original"),
                HistoryIndexRowPosition.Single,
            ),
        )
        assertEquals(listOf(HistoryIndexRowPosition.First, HistoryIndexRowPosition.Middle, HistoryIndexRowPosition.Last),
            (0..2).map { historyIndexRowPosition(it, 3) })
        assertEquals(HistoryIndexRowPosition.Single, historyIndexRowPosition(0, 1))
    }

    test("detail presentation preserves display title and full content") {
        assertEquals(
            HistoryIndexDetailPresentation("Assistant final", "Full content", null),
            historyIndexDetailPresentation(
                HistoryIndexEntryDetail(HistoryIndexEntryKind.AssistantFinal, "Full content"),
            ),
        )
    }

    test("read-only question projection redacts before any popup renderer and drops the raw fallback") {
        val event = StableAskUserEvent(
            askId = io.github.stream29.kodex.agentstorage.cleanmodels.AskId(1),
            arguments = RequestUserInputArgs(listOf(
                RequestUserInputQuestion("secret", "Password", "Enter password", isSecret = true),
            )),
            response = RequestUserInputResponse(mapOf(
                "secret" to RequestUserInputAnswer(listOf("SECRET")),
            )),
        )
        val presentation = historyIndexDetailPresentation(
            HistoryIndexEntryDetail(HistoryIndexEntryKind.RequestUserInput, "SECRET raw fallback", event),
        )
        assertEquals("", presentation.content)
        assertEquals(listOf("Password: Enter password", "[hidden]"), assertNotNull(presentation.questionRows).map { it.value })
        assertFalse(presentation.questionRows.orEmpty().any { "SECRET" in it.value })
    }

    test("ACP plan commit and TurnAborted entries present cleanly") {
        val acpPlan = StableAcpPlanUpdate(UpdatePlanArgs("ACP note", listOf(PlanItemArg("step", StepStatus.InProgress))))
        val planPresentation = historyIndexDetailPresentation(
            HistoryIndexEntryDetail(HistoryIndexEntryKind.PlanUpdate, "fallback", plan = acpPlan),
        )
        assertEquals("Plan update", planPresentation.title)
        assertEquals("ACP note", assertNotNull(planPresentation.plan).explanation)
        assertEquals(listOf("step"), assertNotNull(planPresentation.plan).steps.map { it.step })

        val aborted = historyIndexDetailPresentation(
            HistoryIndexEntryDetail(HistoryIndexEntryKind.TurnAborted, "Turn failed\n\nNetwork error"),
        )
        assertEquals(HistoryIndexDetailPresentation("Turn aborted", "Turn failed\n\nNetwork error", null), aborted)

        val overridden = historyIndexDetailPresentation(
            HistoryIndexEntryDetail(
                HistoryIndexEntryKind.TurnAborted,
                "Turn cancelled",
                titleOverride = "Turn cancelled",
            ),
        )
        assertEquals("Turn cancelled", overridden.title)

        val scheduled = historyIndexDetailPresentation(
            HistoryIndexEntryDetail(HistoryIndexEntryKind.ScheduleEvent, "Schedule #7\n\nCheck build"),
        )
        assertEquals(HistoryIndexDetailPresentation("Schedule", "Schedule #7\n\nCheck build", null), scheduled)
    }
}
