package io.github.stream29.kodex.cli.agent

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.tool.requestuserinput.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Instant

val requestUserInputIdentityTest by testSuite {
    val args = RequestUserInputArgs(listOf(RequestUserInputQuestion(
        "q", "Choice", "Which?", isMultiSelect = true, options = listOf(RequestUserInputQuestionOption("A", "")),
    )))
    test("same ask and epoch retain the draft only for the same creation time") {
        val entry = AskUserEntry(AskId(1), args, createdAt = Instant.fromEpochMilliseconds(1))
        val deps = object : RequestUserInputDependencies {
            override val askUserUpdates = MutableStateFlow(AskUserTrackSnapshot(RevertClock(1), null))
            override suspend fun submitAnswer(askId: AskId, expectedEpoch: RevertClock, response: RequestUserInputResponse): AskUserEntry =
                error("unexpected submission")
        }
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val vm = createRequestUserInputViewModel(deps, scope)
        fun project(item: AskUserEntry, epoch: Long): RequestUserInputState.Pending {
            deps.askUserUpdates.value = AskUserTrackSnapshot(RevertClock(epoch), AskUserSnapshot(listOf(item)))
            return vm.state.value as RequestUserInputState.Pending
        }
        val initial = project(entry, 1)
        assertTrue(vm.selectOption(entry.askId, "q", "A"))
        val edited = project(entry, 1)
        assertEquals(initial.instanceId, edited.instanceId)
        assertTrue(edited.revision > initial.revision && edited.canSubmit)
        val replacement = entry.copy(createdAt = Instant.fromEpochMilliseconds(2))
        val replaced = project(replacement, 1)
        assertTrue(replaced.instanceId > edited.revision)
        assertTrue(replaced.answers.isEmpty())
        assertTrue(project(replacement, 2).instanceId > replaced.instanceId)
        vm.close()
        scope.cancel()
    }
    test("question validity rejects undeclared labels, blank Other and out of bounds indices") {
        val pending = RequestUserInputState.Pending(AskId(1), args)
        assertFailsWith<IllegalArgumentException> { pending.copy(instanceId = -1) }
        assertFalse(pending.hasValidAnswer(-1))
        assertFalse(pending.hasValidAnswer(1))
        val selected = RequestUserInputDraftAnswer.MultiSelect(setOf("A"))
        for (answer in listOf(
            RequestUserInputDraftAnswer.MultiSelect(),
            selected.copy(selectedLabels = setOf("X")),
            selected.copy(otherSelected = true, otherText = "  "),
        )) {
            val draft = pending.copy(answers = mapOf("q" to answer))
            assertFalse(draft.hasValidAnswer(0))
            assertFalse(draft.canSubmit)
        }
        val frozen = pending.copy(answers = mapOf("q" to selected), submission = RequestUserInputSubmissionState.Accepted)
        assertTrue(frozen.hasValidAnswer(0))
        assertFalse(frozen.canSubmit)
    }
}
