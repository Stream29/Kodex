package io.github.stream29.kodex.cli.agent

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.PasteEvent
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.app.agent.contract.RequestUserInputDraftAnswer
import io.github.stream29.kodex.app.agent.contract.RequestUserInputState
import io.github.stream29.kodex.app.agent.contract.RequestUserInputSubmissionState
import io.github.stream29.kodex.app.agent.contract.RequestUserInputViewModel
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestionOption
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
val requestUserInputOptionsTest by testSuite {
    test("failedSubmissionRendersRetainedDraftAndFailureWithoutAutomaticRetry") {
        val question = requestQuestion("scope", "Scope", "Alpha")
        val state = pendingState(listOf(question)).copy(
            answers = mapOf("scope" to RequestUserInputDraftAnswer.Option("Alpha")),
            submission = RequestUserInputSubmissionState.Failed("Unable to submit: completion failed for question.scope"),
        )
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                RequestUserInputPanel(FakeRequestUserInputViewModel(state), state, 64, 8)
            }
            }
            assertTrue("[● Alpha]" in snapshot, snapshot)
            assertTrue("Unable to submit: completion failed for question.scope" in snapshot, snapshot)
            assertFalse("Unable to submit: Unable to submit:" in snapshot, snapshot)
            assertTrue("[Submit]" in snapshot, snapshot)
        }
    }

    for ((submission, label) in listOf(
        RequestUserInputSubmissionState.Submitting("answer") to "Submitting…",
        RequestUserInputSubmissionState.Accepted("answer") to "Submitted",
    )) {
        test("$label renders frozen answers and disables Submit") {
            val state = pendingState(listOf(requestQuestion("scope", "Scope", "Alpha"))).copy(
                answers = mapOf("scope" to RequestUserInputDraftAnswer.Option("Alpha")),
                submission = submission,
            )
            val viewModel = MutableRequestUserInputViewModel(state)
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        RequestUserInputPanel(viewModel, state, 64, 8)
                    }
                }
                assertTrue("[● Alpha]" in snapshot, snapshot)
                assertTrue("[$label]" in snapshot, snapshot)
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                testScope.advanceUntilIdle()
                assertFalse(viewModel.submitted)
                assertEquals(state, viewModel.state.value)
            }
        }
    }

    test("panelStartsWithTheQuestionWithoutARedundantTitle") {
        val state = RequestUserInputState.Pending(
            askId = AskId(1),
            arguments = RequestUserInputArgs(
                questions = listOf(
                    RequestUserInputQuestion(
                        id = "scope",
                        header = "Scope",
                        question = "Which scope should be changed?",
                        options = listOf(
                            RequestUserInputQuestionOption(
                                label = "Alpha",
                                description = "First option",
                            ),
                        ),
                    ),
                ),
            ),
        )

        runMosaicTest {
            val rendered = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                RequestUserInputPanel(
                    viewModel = FakeRequestUserInputViewModel(state),
                    state = state,
                    columns = 64,
                    rows = 6,
                )
            }
            }

            assertEquals(
                "Scope: Which scope should be changed?",
                rendered.lineSequence().first(String::isNotBlank).trimEnd(),
            )
            assertFalse("Input requested" in rendered)
        }
    }

    test("multi-select uses checkboxes, keeps focus on a toggle and masks an Other answer") {
        val question = requestQuestion("scope", "Scope", "Alpha").copy(
            isMultiSelect = true,
            isSecret = true,
            options = listOf(
                RequestUserInputQuestionOption("Alpha", "First option"),
                RequestUserInputQuestionOption("Beta", "Second option"),
            ),
        )
        val viewModel = MutableRequestUserInputViewModel(pendingState(listOf(question)))

        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    val state by viewModel.state.collectAsState()
                    RequestUserInputPanel(viewModel, state as RequestUserInputState.Pending, 64, 10)
                }
            }

            assertTrue("[☐ Alpha]" in initial, initial)
            assertTrue("[☐ Beta]" in initial, initial)
            assertTrue("[☐ Other]" in initial, initial)
            assertTrue("First option" in initial, initial)
            assertFalse("Choose an option" in initial, initial)

            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshotContaining("[☑ Alpha]")
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshotContaining("[☐ Alpha]")
            assertFalse(viewModel.submitted)

            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Down))
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Down))
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshotContaining("[☑ Other]")
            // The first draw mounts Other's editor; its deferred focus changes the terminal
            // cursor on the next draw. Only awaitSnapshot drives Mosaic's test frame clock.
            awaitSnapshotContaining(">")

            sendPasteEvent(PasteEvent("custom"))
            val masked = awaitSnapshotContaining("******")
            assertFalse("custom" in masked, masked)
            assertEquals("custom", assertIs<RequestUserInputDraftAnswer.MultiSelect>(viewModel.pendingAnswer("scope")).otherText)
        }
    }

    test("selectingAnOptionMovesFocusToTheNextQuestion") {
        val questions = listOf(
            requestQuestion(id = "first", header = "First", option = "Alpha"),
            requestQuestion(id = "second", header = "Second", option = "Beta"),
        )
        val viewModel = MutableRequestUserInputViewModel(pendingState(questions))

        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                val state by viewModel.state.collectAsState()
                RequestUserInputPanel(
                    viewModel = viewModel,
                    state = state as RequestUserInputState.Pending,
                    columns = 64,
                    rows = 8,
                )
            }
            }

            sendKeyEvent(KeyboardEvent(codepoint = 13))
            testScope.advanceUntilIdle()
            awaitSnapshotContaining("[● Alpha]")
            assertFalse(viewModel.submitted)

            sendKeyEvent(KeyboardEvent(codepoint = 13))
            testScope.advanceUntilIdle()
            awaitSnapshotContaining("[● Beta]")
            awaitSnapshotContaining("[● Beta]")
            assertTrue((viewModel.state.value as RequestUserInputState.Pending).canSubmit)
            assertFalse(viewModel.submitted)

            sendKeyEvent(KeyboardEvent(codepoint = 13))
            testScope.advanceUntilIdle()
            awaitSnapshotContaining("[● Beta]")
            assertTrue(viewModel.submitted)
        }
    }

    test("otherGetsFocusAndEnterMovesToTheNextQuestionOnlyWithText") {
        val questions = listOf(
            RequestUserInputQuestion(
                id = "first",
                header = "First",
                question = "What is the first value?",
                options = listOf(
                    RequestUserInputQuestionOption(label = "Alpha", description = ""),
                ),
            ),
            requestQuestion(id = "second", header = "Second", option = "Beta"),
        )
        val viewModel = MutableRequestUserInputViewModel(pendingState(questions))

        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                val state by viewModel.state.collectAsState()
                RequestUserInputPanel(
                    viewModel = viewModel,
                    state = state as RequestUserInputState.Pending,
                    columns = 64,
                    rows = 8,
                )
            }
            }

            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Down))
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            testScope.advanceUntilIdle()
            awaitSnapshotContaining("[● Other]")

            sendKeyEvent(KeyboardEvent(codepoint = 13))
            testScope.advanceUntilIdle()
            assertEquals(null, (viewModel.pendingAnswer("second")))

            "custom".forEach { character ->
                sendKeyEvent(KeyboardEvent(codepoint = character.code))
            }
            awaitSnapshotContaining("custom")

            sendKeyEvent(KeyboardEvent(codepoint = 13))
            testScope.advanceUntilIdle()
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshotContaining("[● Beta]")
            assertEquals(
                RequestUserInputDraftAnswer.FreeForm("custom"),
                viewModel.pendingAnswer("first"),
            )
        }
    }
}

private fun pendingState(
    questions: List<RequestUserInputQuestion>,
): RequestUserInputState.Pending = RequestUserInputState.Pending(
    askId = AskId(1),
    arguments = RequestUserInputArgs(questions),
)

private fun requestQuestion(
    id: String,
    header: String,
    option: String,
): RequestUserInputQuestion = RequestUserInputQuestion(
    id = id,
    header = header,
    question = "What is the $id value?",
    options = listOf(RequestUserInputQuestionOption(label = option, description = "")),
)

private suspend fun TestMosaic<String>.awaitSnapshotContaining(expected: String): String {
    var latest = ""
    repeat(5) {
        latest = try {
            awaitSnapshot()
        } catch (_: TimeoutCancellationException) {
            draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        }
        if (expected in latest) return latest
    }
    assertTrue(expected in latest, latest)
    return latest
}

private class MutableRequestUserInputViewModel(
    initialState: RequestUserInputState.Pending,
) : RequestUserInputViewModel {
    private val mutableState = MutableStateFlow<RequestUserInputState>(initialState)
    override val state: StateFlow<RequestUserInputState> = mutableState
    var submitted: Boolean = false
        private set

    override fun selectOption(
        askId: AskId,
        questionId: String,
        label: String,
    ): Boolean = edit { current ->
        val old = current.answers[questionId]
        val answer = if (current.arguments.questions.single { it.id == questionId }.isMultiSelect) {
            val multi = old as? RequestUserInputDraftAnswer.MultiSelect ?: RequestUserInputDraftAnswer.MultiSelect()
            multi.copy(selectedLabels = if (label in multi.selectedLabels) multi.selectedLabels - label else multi.selectedLabels + label)
        } else RequestUserInputDraftAnswer.Option(label)
        current.copy(
            answers = current.answers + (questionId to answer),
            revision = current.revision + 1,
            submission = RequestUserInputSubmissionState.Editing,
        )
    }

    override fun selectOther(
        askId: AskId,
        questionId: String,
    ): Boolean = edit { current ->
        val old = current.answers[questionId]
        val answer = if (current.arguments.questions.single { it.id == questionId }.isMultiSelect) {
            val multi = old as? RequestUserInputDraftAnswer.MultiSelect ?: RequestUserInputDraftAnswer.MultiSelect()
            multi.copy(otherSelected = !multi.otherSelected)
        } else old as? RequestUserInputDraftAnswer.FreeForm ?: RequestUserInputDraftAnswer.FreeForm("")
        current.copy(
            answers = current.answers + (questionId to answer),
            revision = current.revision + 1,
            submission = RequestUserInputSubmissionState.Editing,
        )
    }

    override fun updateFreeForm(
        askId: AskId,
        questionId: String,
        text: String,
    ): Boolean = edit { current ->
        val old = current.answers[questionId]
        current.copy(
            answers = current.answers + (questionId to if (old is RequestUserInputDraftAnswer.MultiSelect) {
                old.copy(otherText = text)
            } else RequestUserInputDraftAnswer.FreeForm(text)),
            revision = current.revision + 1,
            submission = RequestUserInputSubmissionState.Editing,
        )
    }

    override suspend fun submit(
        askId: AskId,
        expectedRevision: Long,
    ) {
        submitted = true
    }

    override fun close() = Unit

    fun pendingAnswer(questionId: String): RequestUserInputDraftAnswer? =
        (mutableState.value as RequestUserInputState.Pending).answers[questionId]

    private fun edit(transform: (RequestUserInputState.Pending) -> RequestUserInputState.Pending): Boolean {
        val current = mutableState.value as? RequestUserInputState.Pending ?: return false
        mutableState.value = transform(current)
        return true
    }
}

private class FakeRequestUserInputViewModel(
    state: RequestUserInputState,
) : RequestUserInputViewModel {
    override val state: StateFlow<RequestUserInputState> = MutableStateFlow(state)

    override fun selectOption(
        askId: AskId,
        questionId: String,
        label: String,
    ): Boolean = false

    override fun selectOther(
        askId: AskId,
        questionId: String,
    ): Boolean = false

    override fun updateFreeForm(
        askId: AskId,
        questionId: String,
        text: String,
    ): Boolean = false

    override suspend fun submit(
        askId: AskId,
        expectedRevision: Long,
    ) = Unit

    override fun close() = Unit
}
