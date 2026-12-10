package io.github.stream29.kodex.tool.plan

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val updatePlanToolTest by testSuite {
    test("returns a plan completion with the original call identity and arguments") {
        val plan = UpdatePlanArgs(
            explanation = "Start implementation.",
            plan = listOf(PlanItemArg("Implement runtime", StepStatus.InProgress)),
        )
        val pending = PendingPlanUpdate("call_plan", ResponseItemId("item_plan"), plan)

        val completed = updatePlanTool().use { it.handle(pending) }

        assertEquals(StablePlanUpdate(pending.callId, pending.itemId, plan), completed)
    }

    test("an empty replacement plan is a valid completion") {
        val plan = UpdatePlanArgs(plan = emptyList())
        val pending = PendingPlanUpdate("clear_plan", arguments = plan)

        assertEquals(StablePlanUpdate(pending.callId, arguments = plan), updatePlanTool().use { it.handle(pending) })
    }

    test("rejects a pending call of the wrong type") {
        val pending = PendingInvalidToolCall(
            callId = "not_a_plan",
            invocation = PendingInvalidToolInvocation.Custom(name = PlanTools.Name, input = ""),
            message = "wrong type",
        )

        assertFailsWith<IllegalArgumentException> { updatePlanTool().use { it.handle(pending) } }
    }
}
