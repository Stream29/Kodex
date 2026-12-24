package io.github.stream29.kodex.openai

import de.infix.testBalloon.framework.core.testSuite

import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlin.test.assertEquals

private val json = OpenAiJsonCodec

val agentModelsSerializationTest by testSuite {
    test("thread goal uses Rust camel case status and fields") {
        val encoded = json.parseToJsonElement(
            json.encodeToString(
                ThreadGoal(
                    objective = "Finish the implementation.",
                    status = ThreadGoalStatus.BudgetLimited,
                    tokenBudget = 100,
                    tokensUsed = 80,
                    timeUsedSeconds = 12,
                ),
            ),
        )

        assertEquals(
            json.parseToJsonElement(
                """{"objective":"Finish the implementation.","status":"budgetLimited","tokenBudget":100,"tokensUsed":80,"timeUsedSeconds":12}""",
            ),
            encoded,
        )
    }
}
