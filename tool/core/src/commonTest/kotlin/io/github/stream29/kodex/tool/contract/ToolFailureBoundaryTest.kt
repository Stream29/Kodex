package io.github.stream29.kodex.tool.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.schema.json.PropertyBuilder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

private val testSpec = ResponsesApiTool(
    name = "test",
    description = "Test tool.",
    parameters = PropertyBuilder().obj { additionalProperties = false },
)

private fun pendingPlan(callId: String, itemId: ResponseItemId? = null) =
    PendingPlanUpdate(callId = callId, itemId = itemId, arguments = UpdatePlanArgs(plan = emptyList()))

val toolFailureBoundaryTest by testSuite {
    test("handler exception propagates to runtime caller") {
        val tool = typedTool(
            spec = testSpec,
            select = { it as? PendingPlanUpdate },
        ) { error("private-marker") }
        val pending = pendingPlan("call-one", ResponseItemId("item-one"))

        val failure = assertFailsWith<IllegalStateException> { tool.handle(pending) }
        assertEquals("private-marker", failure.message)
    }

    test("selector mismatch propagates IllegalArgumentException to runtime caller") {
        val tool = typedTool(
            spec = testSpec,
            select = { it as? PendingPlanUpdate },
        ) { error("must not run") }
        val pending = PendingAwait(
            callId = "call-two",
            itemId = ResponseItemId("item-two"),
            arguments = AwaitEventArguments(message = "wait", timeoutSeconds = 10L),
            timeoutAt = Instant.fromEpochSeconds(10),
        )

        assertFailsWith<IllegalArgumentException> { tool.handle(pending) }
    }

    test("cancellation is propagated instead of converted") {
        val cancellation = CancellationException("cancel test")
        val tool = typedTool(
            spec = testSpec,
            select = { it as? PendingPlanUpdate },
        ) { throw cancellation }
        val pending = pendingPlan("call-three")

        assertEquals(cancellation, assertFailsWith<CancellationException> { tool.handle(pending) })
    }

    test("concurrent cancellation is not hidden by a different handler exception") {
        val tool = typedTool(
            spec = testSpec,
            select = { it as? PendingPlanUpdate },
        ) {
            currentCoroutineContext().cancel()
            error("exception after cancellation")
        }
        val pending = pendingPlan("call-four")
        coroutineScope {
            val call = async { tool.handle(pending) }
            assertFailsWith<CancellationException> { call.await() }
        }
    }

    test("a normal handler return cannot hide an already cancelled invocation") {
        val tool = typedTool(
            spec = testSpec,
            select = { it as? PendingPlanUpdate },
        ) { pending ->
            currentCoroutineContext().cancel()
            StablePlanUpdate(
                callId = pending.callId,
                itemId = pending.itemId,
                arguments = pending.arguments,
            )
        }
        val pending = pendingPlan("call-five")
        coroutineScope {
            val call = async { tool.handle(pending) }
            assertFailsWith<CancellationException> { call.await() }
        }
    }
}
