package io.github.stream29.kodex.cli.agent

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.agent.contract.RequestUserInputDependencies
import io.github.stream29.kodex.app.agent.contract.RequestUserInputDraftAnswer
import io.github.stream29.kodex.app.agent.contract.RequestUserInputState
import io.github.stream29.kodex.app.agent.contract.RequestUserInputSubmissionState
import io.github.stream29.kodex.app.agent.contract.RequestUserInputViewModel
import io.github.stream29.kodex.app.agent.contract.freeFormText
import io.github.stream29.kodex.app.agent.contract.isOptionSelected
import io.github.stream29.kodex.app.agent.contract.isOtherSelected
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestionOption
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
val requestUserInputViewModelTest by testSuite {
    test("declared selection is revision bound and invalid edits are inert") {
        runTest {
            val ports = RequestPorts()
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()
            val initial = model.pending()
            assertFalse(initial.canSubmit)
            assertFalse(model.selectOption(AskId(999), "scope", "Current module"))
            assertFalse(model.selectOption(initial.askId, "missing", "Current module"))
            assertFalse(model.selectOption(initial.askId, "scope", "Undeclared"))
            assertFalse(model.updateFreeForm(initial.askId, "scope", "not Other"))
            assertEquals(initial, model.state.value)
            assertTrue(model.selectOption(initial.askId, "scope", "Current module"))
            val selected = model.pending()
            assertEquals(RequestUserInputDraftAnswer.Option("Current module"), selected.answers["scope"])
            assertTrue(selected.canSubmit)
            model.submit(initial.askId, initial.revision)
            model.submit(AskId(999), 0)
            assertTrue(ports.submitted.isEmpty())
            assertEquals(selected, model.state.value)
            model.close()
        }
    }

    test("incomplete and Other drafts preserve validation and repeated-edit rules") {
        runTest {
            val ports = RequestPorts()
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()
            model.submit(AskId(1), 0)
            assertTrue(ports.submitted.isEmpty())
            assertTrue(model.selectOther(AskId(1), "scope"))
            assertFalse(model.pending().canSubmit)
            assertTrue(model.updateFreeForm(AskId(1), "scope", "   "))
            assertFalse(model.pending().canSubmit)
            assertTrue(model.updateFreeForm(AskId(1), "scope", " Whole workspace "))
            val valid = model.pending()
            assertTrue(valid.canSubmit)
            assertTrue(model.updateFreeForm(AskId(1), "scope", " Whole workspace "))
            assertEquals(valid.revision, model.pending().revision)
            assertTrue(model.selectOther(AskId(1), "scope"))
            assertEquals(valid, model.pending())
            model.close()
        }
    }

    test("option-less questions accept direct text and completion keeps question order") {
        runTest {
            val request = requestEntry().copy(
                questions = RequestUserInputArgs(
                    listOf(
                        RequestUserInputQuestion("text", "Text", "Explain"),
                        requestEntry().questions.questions.single(),
                    ),
                ),
            )
            val ports = RequestPorts(request)
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()
            assertFalse(model.selectOther(request.askId, "text"))
            assertTrue(model.updateFreeForm(request.askId, "text", "  free form  "))
            model.selectOption(request.askId, "scope", "Current module")
            model.submit(request.askId, model.pending().revision)
            val (submittedAskId, response) = ports.submitted.single()
            assertEquals(request.askId, submittedAskId)
            assertEquals(listOf("text", "scope"), response.answers.keys.toList())
            assertEquals(listOf("user_note: free form"), response.answers.getValue("text").answers)
            assertEquals(listOf("Current module"), response.answers.getValue("scope").answers)
            assertEquals(listOf("submit"), ports.order)
            assertIs<RequestUserInputSubmissionState.Accepted>(model.pending().submission)
            ports.recordAnswer(request)
            runCurrent()
            assertIs<RequestUserInputState.Idle>(model.state.value)
            model.close()
        }
    }

    test("unrelated AskUser updates retain drafts and a replacement discards them") {
        runTest {
            val ports = RequestPorts()
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()
            model.selectOther(AskId(1), "scope")
            model.updateFreeForm(AskId(1), "scope", "Whole workspace")
            val edited = model.pending()
            ports.publish(requestEntry(), requestEntry(AskId(2)))
            runCurrent()
            assertEquals(edited, model.state.value)
            ports.publish(requestEntry(AskId(2)))
            runCurrent()
            assertEquals(AskId(2), model.pending().askId)
            assertTrue(model.pending().answers.isEmpty())
            assertFalse(model.updateFreeForm(AskId(1), "scope", "late"))
            model.close()
        }
    }

    AskUserCancellationReason.entries.forEach { reason ->
        test("cancellation by $reason dismisses the card before an in-flight answer returns") {
            runTest {
                val request = requestEntry()
                val receipt = CompletableDeferred<Unit>()
                val ports = RequestPorts(request).apply { submissionHook = { receipt.await() } }
                val model = createRequestUserInputViewModel(ports, backgroundScope)
                runCurrent()
                assertTrue(model.selectOption(request.askId, "scope", "Current module"))
                val edited = model.pending()
                val submission = async { model.submit(edited.askId, edited.revision) }
                runCurrent()
                assertIs<RequestUserInputSubmissionState.Submitting>(model.pending().submission)

                ports.publish(request.copy(cancelled = AskUserCancellation(reason, Instant.fromEpochMilliseconds(2000))))
                runCurrent()
                assertEquals(RequestUserInputState.Idle, model.state.value)
                assertFalse(model.selectOption(request.askId, "scope", "Whole workspace"))

                receipt.complete(Unit)
                submission.await()
                assertEquals(RequestUserInputState.Idle, model.state.value)
                model.close()
            }
        }
    }

    test("an in-flight or accepted admission freezes editing until the A track records the answer") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val ports = RequestPorts().apply { submissionHook = { gate.await() } }
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()
            model.selectOption(AskId(1), "scope", "Current module")
            val editing = model.pending()
            val submission = async { model.submit(editing.askId, editing.revision) }
            runCurrent()
            val frozen = model.pending()
            assertIs<RequestUserInputSubmissionState.Submitting>(frozen.submission)
            assertFalse(model.selectOther(frozen.askId, "scope"))
            model.submit(frozen.askId, editing.revision)
            model.submit(frozen.askId, frozen.revision)
            assertEquals(1, ports.submitted.size)
            gate.complete(Unit)
            submission.await()
            val accepted = model.pending()
            assertEquals(
                ports.commandIds.single(),
                assertIs<RequestUserInputSubmissionState.Accepted>(accepted.submission).commandId,
            )
            assertFalse(accepted.canEdit)
            assertFalse(accepted.canSubmit)
            assertFalse(model.selectOther(accepted.askId, "scope"))
            assertFalse(model.selectOption(accepted.askId, "scope", "Whole workspace"))
            assertFalse(model.updateFreeForm(accepted.askId, "scope", "late edit"))
            ports.publish(requestEntry(), requestEntry(AskId(2)))
            runCurrent()
            assertEquals(accepted, model.pending())
            model.submit(accepted.askId, accepted.revision)
            assertEquals(1, ports.submitted.size)
            ports.recordAnswer(requestEntry())
            runCurrent()
            assertIs<RequestUserInputState.Idle>(model.state.value)
            model.close()
        }
    }

    test("failure retains drafts and edit clears failure before explicit retry") {
        runTest {
            val ports = RequestPorts().apply { submissionHook = { error("submission failed") } }
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()
            model.selectOther(AskId(1), "scope")
            model.updateFreeForm(AskId(1), "scope", "answer")
            val editing = model.pending()
            model.submit(editing.askId, editing.revision)
            val failed = model.pending()
            assertEquals(editing.answers, failed.answers)
            assertEquals(editing.revision + 2, failed.revision)
            assertEquals("submission failed", assertIs<RequestUserInputSubmissionState.Failed>(failed.submission).message)
            assertTrue(failed.canSubmit)
            assertEquals(listOf("submit"), ports.order)
            model.updateFreeForm(failed.askId, "scope", "answer")
            assertIs<RequestUserInputSubmissionState.Editing>(model.pending().submission)
            ports.submissionHook = {}
            model.submit(failed.askId, model.pending().revision)
            assertIs<RequestUserInputSubmissionState.Accepted>(model.pending().submission)
            assertEquals(listOf("submit", "submit"), ports.order)
            model.close()
        }
    }

    test("dependency cancellation while suspended releases Submitting and allows an unchanged explicit retry") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val ports = RequestPorts().apply { submissionHook = { gate.await() } }
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()
            model.selectOption(AskId(1), "scope", "Current module")
            val editing = model.pending()
            val submit = async { model.submit(editing.askId, editing.revision) }
            runCurrent()
            assertIs<RequestUserInputSubmissionState.Submitting>(model.pending().submission)
            gate.cancel(CancellationException("socket interrupted before receipt"))
            assertFailsWith<CancellationException> { submit.await() }
            val recovered = model.pending()
            val failed = assertIs<RequestUserInputSubmissionState.Failed>(recovered.submission)
            val command = ports.commandIds.single()
            assertContains(failed.message, "socket interrupted before receipt")
            assertContains(failed.message, command)
            assertEquals(command, failed.retryCommandId)
            assertEquals(editing.answers, recovered.answers)
            assertTrue(recovered.canSubmit)
            assertEquals(listOf("submit"), ports.order)
            ports.submissionHook = {}
            model.submit(recovered.askId, recovered.revision)
            assertEquals(listOf(command, command), ports.commandIds)
            assertIs<RequestUserInputSubmissionState.Accepted>(model.pending().submission)
            model.close()
        }
    }

    test("caller cancellation and close release observation but accepted submission drains") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val ports = RequestPorts().apply { submissionHook = { gate.await() } }
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()
            assertEquals(1, ports.askUserUpdates.subscriptionCount.value)
            assertEquals(1, ports.turnErrors.subscriptionCount.value)
            model.selectOption(AskId(1), "scope", "Current module")
            val waiting = async { model.submit(AskId(1), model.pending().revision) }
            runCurrent()
            waiting.cancel()
            model.close()
            model.close()
            runCurrent()
            assertEquals(0, ports.askUserUpdates.subscriptionCount.value)
            assertEquals(0, ports.turnErrors.subscriptionCount.value)
            assertFalse(model.selectOther(AskId(1), "scope"))
            assertIs<RequestUserInputState.Idle>(model.state.value)
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf("submit"), ports.order)
            assertIs<RequestUserInputState.Idle>(model.state.value)
        }
    }

    listOf(true, false).forEach { succeeds ->
        test("replacement before late completion succeeds=$succeeds keeps new snapshot and remains submittable") {
            runTest {
                val gate = CompletableDeferred<Unit>()
                val ports = RequestPorts().apply {
                    submissionHook = {
                        gate.await()
                        if (!succeeds) error("late")
                    }
                }
                val model = createRequestUserInputViewModel(ports, backgroundScope)
                runCurrent()
                model.selectOption(AskId(1), "scope", "Current module")
                val waiting = async { model.submit(AskId(1), model.pending().revision) }
                runCurrent()
                ports.publish(requestEntry(AskId(2)))
                runCurrent()
                val replacement = model.pending()
                gate.complete(Unit)
                waiting.await()
                assertEquals(replacement, model.state.value)
                assertEquals(listOf("submit"), ports.order)
                if (succeeds) {
                    ports.submissionHook = {}
                    model.selectOption(AskId(2), "scope", "Current module")
                    model.submit(AskId(2), model.pending().revision)
                    assertIs<RequestUserInputSubmissionState.Accepted>(model.pending().submission)
                }
                model.close()
            }
        }
    }

    test("owner cancellation closes observation and cancels accepted wait") {
        runTest {
            val ownerJob = SupervisorJob(backgroundScope.coroutineContext[Job])
            val owner = CoroutineScope(backgroundScope.coroutineContext + ownerJob)
            val ports = RequestPorts().apply { submissionHook = { CompletableDeferred<Unit>().await() } }
            val model = createRequestUserInputViewModel(ports, owner)
            runCurrent()
            model.selectOption(AskId(1), "scope", "Current module")
            val waiting = async { model.submit(AskId(1), model.pending().revision) }
            runCurrent()
            ownerJob.cancel()
            runCurrent()
            assertFailsWith<CancellationException> { waiting.await() }
            assertIs<RequestUserInputState.Idle>(model.state.value)
            assertEquals(0, ports.askUserUpdates.subscriptionCount.value)
            assertEquals(0, ports.turnErrors.subscriptionCount.value)
            assertEquals(listOf("submit"), ports.order)
        }
    }

    test("revision exhaustion remains explicit rather than wrapping") {
        val state = RequestUserInputState.Pending(
            askId = AskId(1),
            arguments = requestEntry().questions,
            revision = Long.MAX_VALUE,
        )
        assertFailsWith<IllegalStateException> { state.nextRevision() }
    }

    test("a blank admission failure retains a retryable draft and reuses its command ID") {
        runTest {
            val ports = RequestPorts().apply { submissionHook = { throw IllegalStateException("") } }
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()
            model.selectOption(AskId(1), "scope", "Current module")
            model.submit(AskId(1), model.pending().revision)
            val failed = assertIs<RequestUserInputSubmissionState.Failed>(model.pending().submission)
            assertTrue(failed.message.isNotBlank())
            ports.submissionHook = {}
            model.submit(AskId(1), model.pending().revision)
            assertEquals(2, ports.commandIds.size)
            assertEquals(ports.commandIds.first(), ports.commandIds.last())
            assertIs<RequestUserInputSubmissionState.Accepted>(model.pending().submission)
            model.close()
        }
    }

    test("removing pending publishes Idle without hidden submission") {
        runTest {
            val ports = RequestPorts()
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()
            ports.askUserUpdates.value = null
            runCurrent()
            assertIs<RequestUserInputState.Idle>(model.state.value)
            model.submit(AskId(1), 0)
            assertTrue(ports.order.isEmpty())
            model.close()
        }
    }

    test("multi-select toggles declared options and Other and submits in option order") {
        runTest {
            val request = AskUserEntry(
                askId = AskId(7),
                questions = RequestUserInputArgs(
                    listOf(
                        RequestUserInputQuestion(
                            id = "targets",
                            header = "Targets",
                            question = "Which targets should be built?",
                            isMultiSelect = true,
                            options = listOf(
                                RequestUserInputQuestionOption("JVM", "Build JVM target"),
                                RequestUserInputQuestionOption("Wasm", "Build WasmJs target"),
                                RequestUserInputQuestionOption("Native", "Build Native target"),
                            ),
                        ),
                    ),
                ),
                createdAt = Instant.fromEpochMilliseconds(1000),
            )
            val ports = RequestPorts(request)
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()

            assertFalse(model.pending().canSubmit)
            assertFalse(model.updateFreeForm(request.askId, "targets", "cannot write before selecting Other"))

            // Select Native then JVM (reverse order), then toggle Native off and back on.
            assertTrue(model.selectOption(request.askId, "targets", "Native"))
            assertTrue(model.selectOption(request.askId, "targets", "JVM"))
            val twoSelected = model.pending()
            assertTrue(twoSelected.canSubmit)
            val draft = twoSelected.answers["targets"]
            assertTrue(draft.isOptionSelected("JVM"))
            assertTrue(draft.isOptionSelected("Native"))
            assertFalse(draft.isOptionSelected("Wasm"))
            assertFalse(draft.isOtherSelected)

            // Toggle Other on: blank Other text blocks submit until filled or toggled off.
            assertTrue(model.selectOther(request.askId, "targets"))
            assertTrue(model.pending().answers["targets"].isOtherSelected)
            assertFalse(model.pending().canSubmit)
            assertTrue(model.updateFreeForm(request.askId, "targets", "  Custom target  "))
            assertEquals("  Custom target  ", model.pending().answers["targets"].freeFormText)
            assertTrue(model.pending().canSubmit)
            assertTrue(model.selectOther(request.askId, "targets"))
            assertFalse(model.pending().answers["targets"].isOtherSelected)
            assertTrue(model.selectOther(request.askId, "targets"))
            assertEquals("  Custom target  ", model.pending().answers["targets"].freeFormText)

            // Submit preserves declaration order (JVM, Native) followed by trimmed user_note.
            model.submit(request.askId, model.pending().revision)
            val (submittedAskId, response) = ports.submitted.single()
            assertEquals(request.askId, submittedAskId)
            assertEquals(
                listOf("JVM", "Native", "user_note: Custom target"),
                response.answers.getValue("targets").answers,
            )
            assertIs<RequestUserInputSubmissionState.Accepted>(model.pending().submission)
            model.close()
        }
    }

    test("multi-select deselecting all options and Other disables submit") {
        runTest {
            val request = AskUserEntry(
                askId = AskId(8),
                questions = RequestUserInputArgs(
                    listOf(
                        RequestUserInputQuestion(
                            id = "checks",
                            header = "Checks",
                            question = "Pick checks",
                            isMultiSelect = true,
                            options = listOf(
                                RequestUserInputQuestionOption("Lint", "Run linter"),
                                RequestUserInputQuestionOption("Test", "Run tests"),
                            ),
                        ),
                    ),
                ),
                createdAt = Instant.fromEpochMilliseconds(1000),
            )
            val ports = RequestPorts(request)
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()

            assertTrue(model.selectOption(request.askId, "checks", "Lint"))
            assertTrue(model.pending().canSubmit)
            assertTrue(model.selectOther(request.askId, "checks"))
            assertFalse(model.pending().canSubmit)
            // Toggle Other back off while Lint is still selected -> submittable again.
            assertTrue(model.selectOther(request.askId, "checks"))
            assertTrue(model.pending().canSubmit)
            // Toggle Lint off -> nothing selected -> not submittable.
            assertTrue(model.selectOption(request.askId, "checks", "Lint"))
            assertFalse(model.pending().canSubmit)
            assertTrue(model.pending().answers.isEmpty())
            model.close()
        }
    }

    test("a synchronous waiter is confirmed by the A-track answer even before the receipt") {
        runTest {
            val waiting = requestEntry().copy(deliveryMode = AskUserDeliveryMode.SynchronousCli)
            val next = requestEntry(AskId(2))
            val receipt = CompletableDeferred<Unit>()
            val ports = RequestPorts(waiting).apply {
                publish(next, waiting)
                submissionHook = { receipt.await() }
            }
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()
            assertEquals(waiting.askId, model.pending().askId)
            model.selectOption(waiting.askId, "scope", "Current module")
            val submission = async { model.submit(waiting.askId, model.pending().revision) }
            runCurrent()
            ports.recordAnswer(waiting, next)
            runCurrent()
            assertEquals(waiting.askId, ports.submitted.single().first)
            val replacement = model.pending()
            assertEquals(next.askId, replacement.askId)
            assertIs<RequestUserInputSubmissionState.Editing>(replacement.submission)
            receipt.complete(Unit)
            submission.await()
            assertEquals(replacement, model.state.value)
            model.close()
        }
    }

    test("a restored ask with the same ID rejects an action captured for its previous draft") {
        runTest {
            val request = requestEntry()
            val ports = RequestPorts(request)
            val model = createRequestUserInputViewModel(ports, backgroundScope)
            runCurrent()
            model.selectOption(request.askId, "scope", "Current module")
            val previous = model.pending()
            ports.askUserUpdates.value = null
            runCurrent()
            ports.publish(request)
            runCurrent()
            model.selectOption(request.askId, "scope", "Whole workspace")
            val current = model.pending()
            assertTrue(current.revision > previous.revision)
            model.submit(previous.askId, previous.revision)
            assertEquals(current, model.state.value)
            assertTrue(ports.submitted.isEmpty())
            model.close()
        }
    }

    listOf(true, false).forEach { beforeReceipt ->
        test("an offline-capable answer handles a correlated live error beforeReceipt=$beforeReceipt") {
            runTest {
                val gate = CompletableDeferred<Unit>()
                val ports = RequestPorts().apply {
                    if (beforeReceipt) submissionHook = { gate.await() }
                }
                val model = createRequestUserInputViewModel(ports, backgroundScope)
                runCurrent()
                model.selectOption(AskId(1), "scope", "Current module")
                val editing = model.pending()
                val submit = async { model.submit(editing.askId, editing.revision) }
                runCurrent()
                val admitted = model.pending().submission
                val command = ports.commandIds.single()
                if (beforeReceipt) {
                    assertIs<RequestUserInputSubmissionState.Submitting>(admitted)
                } else {
                    assertIs<RequestUserInputSubmissionState.Accepted>(admitted)
                }
                ports.turnErrors.emit(TurnError("unrelated", "steer", "REJECTED", "Other command failed"))
                runCurrent()
                assertEquals(admitted, model.pending().submission)
                ports.turnErrors.emit(TurnError(command, "submit_ask_user_answer", "REJECTED", "Answer rejected"))
                runCurrent()
                gate.complete(Unit)
                submit.await()
                val failed = model.pending()
                assertEquals(editing.answers, failed.answers)
                assertTrue(failed.canSubmit)
                assertEquals(
                    "Ask #1, command $command (submit_ask_user_answer, REJECTED): Answer rejected",
                    assertIs<RequestUserInputSubmissionState.Failed>(failed.submission).message,
                )
                ports.submissionHook = {}
                model.submit(failed.askId, failed.revision)
                assertEquals(2, ports.commandIds.distinct().size)
                assertIs<RequestUserInputSubmissionState.Accepted>(model.pending().submission)
                model.close()
            }
        }
    }
}

private class RequestPorts(initial: AskUserEntry = requestEntry()) :
    RequestUserInputDependencies {
    override val askUserUpdates = MutableStateFlow<AskUserSnapshot?>(AskUserSnapshot(listOf(initial)))
    override val turnErrors = MutableSharedFlow<TurnError>()
    val submitted = mutableListOf<Pair<AskId, RequestUserInputResponse>>()
    val commandIds = mutableListOf<String>()
    val order = mutableListOf<String>()
    var submissionHook: suspend () -> Unit = {}

    override suspend fun submitAnswer(
        askId: AskId,
        request: TurnControlRequests.SubmitAskUserAnswer,
    ): TurnControlAccepted {
        order += "submit"
        submitted += askId to request.response
        commandIds += request.commandId
        submissionHook()
        return TurnControlAccepted(request.commandId)
    }

    fun publish(vararg entries: AskUserEntry) {
        askUserUpdates.value = AskUserSnapshot(entries.toList())
    }

    fun recordAnswer(entry: AskUserEntry, vararg remaining: AskUserEntry) {
        val answer = AskUserAnswer(submitted.last().second, Instant.fromEpochMilliseconds(3000))
        publish(entry.copy(answer = answer), *remaining)
    }
}

private fun RequestUserInputViewModel.pending(): RequestUserInputState.Pending =
    assertIs<RequestUserInputState.Pending>(state.value)

private fun requestEntry(askId: AskId = AskId(1)): AskUserEntry =
    AskUserEntry(
        askId = askId,
        questions = RequestUserInputArgs(
            listOf(
                RequestUserInputQuestion(
                    id = "scope",
                    header = "Scope",
                    question = "Which scope should be changed?",
                    options = listOf(
                        RequestUserInputQuestionOption("Current module", "Change only the active module."),
                        RequestUserInputQuestionOption("Whole workspace", "Change every affected module."),
                    ),
                ),
            ),
        ),
        createdAt = Instant.fromEpochMilliseconds(1000),
    )
