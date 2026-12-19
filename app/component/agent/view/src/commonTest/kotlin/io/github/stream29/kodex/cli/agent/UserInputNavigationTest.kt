package io.github.stream29.kodex.cli.agent

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.tool.requestuserinput.*
import kotlin.test.assertEquals
import kotlin.test.assertNull

val userInputNavigationTest by testSuite {
    test("out of order answers skip valid drafts, wrap and end at Submit") {
        val questions = List(3) { RequestUserInputQuestion("$it", "Q", "Choose",
            options = listOf(RequestUserInputQuestionOption("A", ""))) }
        val pending = RequestUserInputState.Pending(AskId(1), RequestUserInputArgs(questions))
        fun answered(vararg indices: Int) = pending.copy(
            answers = indices.associate { "$it" to RequestUserInputDraftAnswer.Option("A") },
        )
        assertEquals(UserInputFocusTarget.Option(0), answered(2).nextFocus(2))
        assertEquals(UserInputFocusTarget.Option(1), answered(2, 0).nextFocus(0))
        assertEquals(UserInputFocusTarget.Submit, answered(2, 0, 1).nextFocus(1))
        assertEquals(UserInputFocusTarget.Option(2), answered(1).nextFocus(1))
        assertEquals(UserInputFocusTarget.Option(0), answered(1, 2).nextFocus(2))
        val other = answered(1, 2).copy(answers = answered(1, 2).answers + ("0" to RequestUserInputDraftAnswer.FreeForm(" ")))
        assertEquals(UserInputFocusTarget.FreeForm(0), other.nextFocus(2))
        assertNull(other.nextFocus(0))
        assertNull(answered(1).copy(submission = RequestUserInputSubmissionState.Submitting).nextFocus(1))
    }
}
