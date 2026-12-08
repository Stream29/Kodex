@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.acp

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpActiveToolCall
import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionOption
import io.github.stream29.kodex.acp.contract.AcpAskUserSnapshot
import io.github.stream29.kodex.acp.contract.AcpAskUserSource
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val colors = listOf(
    AcpAskUserQuestionOption("Blue", "Cool"),
    AcpAskUserQuestionOption("Red", "Warm"),
)

private val survey = AcpAskUserArgs(listOf(
    AcpAskUserQuestion("colors", "Colors", "Which colors?", isOther = false, options = colors, isMultiSelect = true),
    AcpAskUserQuestion("single", "Single", "Which primary?", options = colors),
    AcpAskUserQuestion("secret", "Secret", "Access code?", isSecret = true),
))

private fun pendingAsk(id: Int = 1, source: AcpAskUserSource = AcpAskUserSource.KodexAsk) =
    AcpAskUserEntry(id, survey, null, source, testTime)

private fun askPayload(vararg entries: AcpAskUserEntry): String =
    AcpContractJson.encodeToString(AcpAskUserSnapshot.serializer(), AcpAskUserSnapshot(entries.toList()))

val acpSessionTabViewModelTest by testSuite {
    test("coalesces text at 50 ms, swaps independent keys, and clears transient state on stop and close") {
        runTest {
            val business = FakeAcpBusiness()
            val message = MutableSharedFlow<String>()
            val thought = MutableSharedFlow<String>()
            val replacement = MutableSharedFlow<String>()
            val calls = listOf(
                AcpActiveToolCall("read", "Read project", "in_progress", "read", "src/Main.kt"),
                AcpActiveToolCall("check", "Run checks", "pending"),
            )
            val running = testRunning.copy(activeTextKey = "message", activeThoughtKey = "thought", activeToolCalls = calls)
            business.sessions[testSessionId] = acpSession().copy(state = running)
            business.textStream = mapOf("message" to message, "thought" to thought, "replacement" to replacement)::getValue
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val history = vm.history
                assertEquals(calls, history.activeToolCalls.value)
                assertNotNull(history.activeTurnDuration.value)
                message.emit("Hello")
                thought.emit("Let me")
                message.emit(" world")
                thought.emit(" check")
                runCurrent()
                assertEquals("", history.liveMessageText.value)
                assertEquals("", history.liveThoughtText.value)
                advanceTimeBy(50)
                runCurrent()
                assertEquals("Hello world", history.liveMessageText.value)
                assertEquals("Let me check", history.liveThoughtText.value)

                val rotated = running.copy(activeTextKey = "replacement", activeThoughtKey = null)
                message.emit(" must not leak")
                business.events.emit(AcpSessionStreamEvent.StateChanged(rotated, true, -1, 0))
                runCurrent()
                assertEquals("", history.liveMessageText.value)
                assertEquals("", history.liveThoughtText.value)
                assertEquals(0, message.subscriptionCount.value)
                assertEquals(0, thought.subscriptionCount.value)
                replacement.emit("New message")
                business.commits += listOf(
                    acpCommit(0, AcpCommitType.AssistantMessage, """{"text":"Hello world"}"""),
                    acpCommit(2, AcpCommitType.Reasoning, """{"text":"Let me check"}"""),
                )
                business.events.emit(AcpSessionStreamEvent.StateChanged(rotated, true, 2, 0))
                advanceTimeBy(50)
                runCurrent()
                assertEquals(listOf(2, 0), history.window.value.rows().map { it.commitIndex })
                assertEquals("Let me check", assertIs<AcpReasoningItem>(history.window.value.peek(0)).text)
                assertEquals("New message", history.liveMessageText.value)
                assertEquals("", history.liveThoughtText.value)

                business.events.emit(AcpSessionStreamEvent.StateChanged(AcpSessionStateValue.Stopped, true, 2, 0))
                runCurrent()
                assertEquals("", history.liveMessageText.value)
                assertEquals(emptyList(), history.activeToolCalls.value)
                assertNull(history.activeTurnDuration.value)
            }
            runCurrent()
            assertEquals(0, replacement.subscriptionCount.value)
            assertEquals(0, business.events.subscriptionCount.value)
            assertTrue(business.stopped.isEmpty())
        }
    }

    test("catches up from the reconnect snapshot and ignores older state frames") {
        runTest {
            val business = FakeAcpBusiness()
            val firstStream = Channel<AcpSessionStreamEvent>(Channel.UNLIMITED)
            firstStream.send(AcpSessionStreamEvent.Snapshot(acpSession()))
            val originalStream = business.stream
            business.stream = { id -> if (business.subscriptions.size == 1) firstStream.receiveAsFlow() else originalStream(id) }
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                assertEquals(AcpHistoryLoadState.Ready, vm.history.loadState.value)
                assertEquals(AcpHistoryLoadState.Ready, vm.historyIndex.loadState.value)
                val composer = vm.composer
                business.commits += acpCommit(0, AcpCommitType.UserMessage)
                firstStream.send(AcpSessionStreamEvent.StateChanged(AcpSessionStateValue.Idle, true, 0, 0))
                runCurrent()
                assertEquals(listOf(0), vm.history.window.value.rows().map { it.commitIndex })
                vm.history.setFollowsLatest(vm.history.window.value, false)
                composer.update("Stay on the tab", 4)
                firstStream.close(IllegalStateException("connection lost"))
                runCurrent()
                assertEquals(AcpStreamStatus.Reconnecting, vm.state.value.streamStatus)
                assertEquals("connection lost", vm.state.value.streamError)

                business.commits += listOf(
                    acpCommit(3, AcpCommitType.AssistantMessage),
                    acpCommit(7, AcpCommitType.Plan, """{"entries":[{"content":"Run checks","status":"pending"}]}"""),
                )
                val snapshot = acpSession().copy(title = "Live title", latestSeq = 7)
                business.sessions[testSessionId] = snapshot
                advanceTimeBy(1_000)
                runCurrent()
                assertEquals(listOf(testSessionId, testSessionId), business.subscriptions)
                assertEquals(7, vm.state.value.session?.latestSeq)
                val retained = vm.history.window.value
                assertTrue(retained.hasNewer)
                assertEquals(listOf(0), retained.rows().map { it.commitIndex })
                vm.history.reportViewport(retained, retained.rows())
                runCurrent()
                assertEquals(listOf(7, 3, 0), vm.history.window.value.rows().map { it.commitIndex })
                assertFalse(vm.history.window.value.hasNewer)
                assertFalse(vm.history.followsLatest.value)
                val config = snapshot.configOptions.map { it.copy(currentValue = "other") }
                val usage = AcpContextUsage(25, 100)
                business.events.emit(AcpSessionStreamEvent.StateChanged(testRunning, true, 7, 0, config, usage))
                business.events.emit(AcpSessionStreamEvent.StateChanged(AcpSessionStateValue.Idle, true, 3, 0))
                runCurrent()
                assertEquals(listOf(7, 3, 0), vm.history.window.value.rows().map { it.commitIndex })
                assertEquals(snapshot.copy(state = testRunning, configOptions = config, usage = usage), vm.state.value.session)
                assertEquals("Stay on the tab", composer.state.value.text)
                assertEquals(4, composer.state.value.cursorOffset)
                assertSame(composer, vm.composer)
                assertEquals(AcpStreamStatus.Live, vm.state.value.streamStatus)
                assertNull(vm.state.value.streamError)
                assertTrue(business.submitted.isEmpty())
            }
        }
    }

    test("validated auth expiry halts ACP lease and stream without clearing the draft") {
        runTest {
            val business = FakeAcpBusiness()
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                assertEquals(AcpStreamStatus.Live, vm.state.value.streamStatus)
                vm.composer.update("Keep this draft", 4)
                business.keepAliveFailure = BusinessCallException(
                    BusinessCallFailure.Reported(BusinessError(BusinessErrorCode.UNAUTHENTICATED, "acp-expired")),
                    "keepSessionAlive",
                )
                advanceTimeBy(21_000)
                assertEquals(AcpStreamStatus.AuthenticationExpired, vm.state.value.streamStatus)
                assertContains(assertNotNull(vm.state.value.streamError), "HTTP 401 UNAUTHENTICATED")
                assertEquals(0, business.events.subscriptionCount.value)
                assertEquals("Keep this draft", vm.composer.state.value.text)
                assertEquals(4, vm.composer.state.value.cursorOffset)
                advanceTimeBy(90_000)
                assertEquals(2, business.keepAlives.size)
                assertEquals(listOf(testSessionId), business.subscriptions)
                assertTrue(business.stopped.isEmpty())
            }
        }
    }

    test("a live turn finish attaches duration to the final assistant without duplicating divider or rows") {
        runTest {
            val business = FakeAcpBusiness().apply {
                seedHistory(listOf(acpCommit(0, AcpCommitType.UserMessage), acpCommit(1, AcpCommitType.AssistantMessage)))
            }
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                vm.history.requestScrollToCommitIndex(1)
                runCurrent()
                val effect = assertNotNull(vm.history.pendingScrollEffect.value)
                assertNull(assertIs<AcpHistoryItem.Assistant>(vm.history.window.value.peek(0)).turnDuration)
                business.commits += acpCommit(2, AcpCommitType.TurnFinished, """{"stopReason":"end_turn"}""")
                business.signal(2)
                runCurrent()
                val rows = vm.history.window.value.rows()
                assertEquals(listOf(1, 0), rows.map { it.commitIndex })
                assertEquals(2.seconds, assertIs<AcpHistoryItem.Assistant>(rows[0]).turnDuration)
                val replacement = assertNotNull(vm.history.pendingScrollEffect.value)
                assertSame(rows[0], assertIs<AcpHistoryScrollTarget.Item>(replacement.target).item)
                vm.history.acknowledgeScrollEffect(effect)
                assertSame(replacement, vm.history.pendingScrollEffect.value)
            }
        }
    }

    test("structured asks guard id and revision, preserve failures, and leave the composer draft alone") {
        runTest {
            val business = FakeAcpBusiness()
            val ask = AcpContractJson.decodeFromString(
                AcpAskUserSnapshot.serializer(), askPayload(pendingAsk(source = AcpAskUserSource.AcpNative)),
            ).entries.single()
            assertTrue(ask.arguments.questions.none { it.isOther })
            val detached = AcpSessionStateValue.Detached()
            business.sessions[testSessionId] = acpSession().copy(online = false, state = detached, pendingAsk = ask)
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val composer = vm.composer
                composer.update("Next prompt", 3)
                val child = vm.askUser
                val initial = assertIs<AcpAskUserState.Pending>(child.state.value)
                assertTrue(composer.state.value.awaitingAnswer)
                assertFalse(initial.canSubmit)
                child.selectOption(999, "colors", "Blue")
                child.selectOption(ask.askId, "colors", "Undefined")
                child.setOtherText(ask.askId, "colors", "before selecting Other")
                assertSame(initial, child.state.value)

                fun draft(id: String) = assertIs<AcpAskUserState.Pending>(child.state.value).answers.getValue(id)
                child.selectOption(ask.askId, "colors", "Red")
                child.selectOption(ask.askId, "colors", "Blue")
                child.selectOther(ask.askId, "colors")
                assertEquals(AcpAskUserDraftAnswer(setOf("Red", "Blue"), ""), draft("colors"))
                child.setOtherText(ask.askId, "colors", "Discard this")
                child.selectOther(ask.askId, "colors")
                assertEquals(AcpAskUserDraftAnswer(setOf("Red", "Blue")), draft("colors"))
                child.selectOther(ask.askId, "colors")

                child.selectOption(ask.askId, "single", "Red")
                child.selectOther(ask.askId, "single")
                assertEquals(AcpAskUserDraftAnswer(otherText = ""), draft("single"))
                child.setOtherText(ask.askId, "single", "Discard this")
                child.selectOption(ask.askId, "single", "Blue")
                assertEquals(AcpAskUserDraftAnswer(setOf("Blue")), draft("single"))
                child.selectOther(ask.askId, "single")
                child.setOtherText(ask.askId, "single", "  Purple  ")
                child.setOtherText(ask.askId, "secret", "private")
                assertFalse(assertIs<AcpAskUserState.Pending>(child.state.value).canSubmit)
                child.setOtherText(ask.askId, "colors", "Green")
                val filled = assertIs<AcpAskUserState.Pending>(child.state.value)
                assertTrue(filled.canSubmit)
                child.submit(ask.askId, initial.revision)
                child.submit(999, filled.revision)
                runCurrent()
                assertTrue(business.answers.isEmpty())
                assertTrue(business.submitted.isEmpty())

                business.answerFailure = IllegalStateException("try again")
                child.submit(ask.askId, filled.revision)
                child.submit(ask.askId, filled.revision)
                runCurrent()
                val failed = assertIs<AcpAskUserState.Pending>(child.state.value)
                assertEquals(AcpAskUserSubmission.Failed("try again"), failed.submission)
                assertEquals(filled.answers, failed.answers)
                assertEquals(filled.revision, failed.revision)
                assertTrue(failed.canSubmit)
                assertEquals(1, business.answers.size)

                business.answerFailure = null
                child.submit(ask.askId, failed.revision)
                runCurrent()
                val expected = AcpAskUserAnswer(mapOf(
                    "colors" to AcpAskUserQuestionAnswer(listOf("Blue", "Red", "Green")),
                    "single" to AcpAskUserQuestionAnswer(listOf("  Purple  ")),
                    "secret" to AcpAskUserQuestionAnswer(listOf("private")),
                ))
                assertEquals(listOf(1 to expected, 1 to expected), business.answers)
                business.events.emit(AcpSessionStreamEvent.Snapshot(business.sessions.getValue(testSessionId)))
                runCurrent()
                assertEquals(AcpAskUserState.Idle, child.state.value, "an old snapshot cannot resurrect the answered form")
                assertFalse(composer.state.value.awaitingAnswer)
                assertEquals("Next prompt", composer.state.value.text)
                assertEquals(3, composer.state.value.cursorOffset)
                assertTrue(business.submitted.isEmpty())
            }
        }
    }

    test("new pending ask is not cleared by a previous ask receipt and old callbacks cannot submit it") {
        runTest {
            val business = FakeAcpBusiness()
            val first = pendingAsk()
            val second = pendingAsk(2, AcpAskUserSource.AcpNative)
            business.sessions[testSessionId] = acpSession().copy(pendingAsk = first)
            business.answerGate = CompletableDeferred()
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val ask = vm.askUser
                ask.selectOption(1, "colors", "Blue")
                ask.selectOption(1, "single", "Red")
                ask.setOtherText(1, "secret", "first")
                val filled = assertIs<AcpAskUserState.Pending>(ask.state.value)
                ask.submit(1, filled.revision)
                runCurrent()
                assertEquals(AcpAskUserSubmission.Submitting, assertIs<AcpAskUserState.Pending>(ask.state.value).submission)
                business.events.emit(AcpSessionStreamEvent.StateChanged(testRunning, true, -1, 0, pendingAsk = second))
                runCurrent()
                val pending = assertIs<AcpAskUserState.Pending>(ask.state.value)
                assertEquals(2, pending.askId)
                business.answerGate?.complete(Unit)
                ask.submit(1, filled.revision)
                runCurrent()
                assertSame(pending, ask.state.value)
                assertTrue(vm.composer.state.value.awaitingAnswer)
                assertEquals(listOf(1), business.answers.map { it.first })
            }
        }
    }

    test("ordinary prompt goes to the queue, never the structured answer endpoint, even while asking") {
        runTest {
            val business = FakeAcpBusiness()
            business.sessions[testSessionId] = acpSession().copy(state = testRunning, pendingAsk = pendingAsk())
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val composer = vm.composer
                composer.update("Please continue")
                val oldRevision = composer.state.value.revision
                val image = AcpPromptPart.Image("base64 payload", "image/png")
                composer.setImages(listOf(image))
                assertTrue(composer.state.value.canSubmit)
                composer.submit(oldRevision)
                assertTrue(business.submitted.isEmpty())
                composer.submit(composer.state.value.revision)
                runCurrent()
                val submission = business.submitted.single()
                assertEquals(listOf(AcpPromptPart.Text("Please continue"), image), submission.parts)
                assertEquals(testSessionId, submission.receipt.sessionId)
                assertTrue(submission.receipt.accepted)
                assertEquals("Please continue\n[image]", acpQueuedPromptPreview(composer.pendingInputs.value.single()))
                assertEquals("", composer.state.value.text)
                assertTrue(composer.state.value.images.isEmpty())
                assertTrue(composer.state.value.awaitingAnswer)
                assertIs<AcpAskUserState.Pending>(vm.askUser.state.value)
                assertTrue(business.answers.isEmpty())
            }
        }
    }

    test("cumulative answered forms are emitted once per transition and redacted in index presentation") {
        runTest {
            val business = FakeAcpBusiness()
            val first = pendingAsk()
            val second = pendingAsk(2, AcpAskUserSource.AcpNative)
            val firstAnswer = first.copy(answer = AcpAskUserAnswer(mapOf(
                "colors" to AcpAskUserQuestionAnswer(listOf("Blue", "Cyan")),
                "secret" to AcpAskUserQuestionAnswer(listOf("private secret")),
            )))
            val secondAnswer = second.copy(answer = AcpAskUserAnswer(mapOf("single" to AcpAskUserQuestionAnswer(listOf("Red")))))
            business.seedHistory(listOf(
                acpCommit(0, AcpCommitType.AskUserSnapshot, askPayload(first)),
                acpCommit(1, AcpCommitType.AskUserSnapshot, askPayload(firstAnswer)),
                acpCommit(3, AcpCommitType.AskUserSnapshot, askPayload(firstAnswer, second)),
                acpCommit(4, AcpCommitType.AskUserSnapshot, askPayload(firstAnswer, secondAnswer)),
            ))
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                assertEquals(listOf(4, 1), vm.history.window.value.rows().map { it.commitIndex })
                val historical = assertIs<AcpHistoryItem.AskUser>(vm.history.window.value.peek(1))
                val answered = acpAnsweredQuestions(historical.entry)
                assertEquals(AcpAnsweredValuePresentation("Blue", "Cool", isOther = false, isSecret = false), answered[0].answers[0])
                assertEquals(AcpAnsweredValuePresentation("Cyan", null, isOther = true, isSecret = false), answered[0].answers[1])
                assertEquals(AcpAnsweredValuePresentation("[hidden]", null, isOther = false, isSecret = true), answered[2].answers.single())
                val index = vm.historyIndex.window.value.entries
                assertEquals(listOf(1, 4), index.map { it.commitIndex })
                assertFalse(index.any { "private secret" in it.summary || "private secret" in it.detail })
                assertTrue("Other: Cyan" in index[0].detail)
                assertTrue("[hidden]" in index[0].detail)
            }
        }
    }

    test("prompt receipt cannot replace newer state or draft, and a failed send preserves the draft") {
        runTest {
            val business = FakeAcpBusiness()
            val gate = CompletableDeferred<Unit>()
            business.submitGate = gate
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val composer = vm.composer
                composer.update("Send me")
                composer.submit(composer.state.value.revision)
                runCurrent()
                assertEquals(AcpComposerSubmission.Submitting, composer.state.value.submission)
                composer.update("New local edit", 7)
                business.events.emit(AcpSessionStreamEvent.StateChanged(testRunning, true, -1, 0))
                business.events.emit(AcpSessionStreamEvent.StateChanged(AcpSessionStateValue.Idle, true, -1, 0))
                runCurrent()
                gate.complete(Unit)
                runCurrent()
                assertEquals(AcpSessionStateValue.Idle, vm.state.value.session?.state)
                assertEquals("New local edit", composer.state.value.text)
                assertEquals(AcpComposerSubmission.Editing, composer.state.value.submission)
                business.submitFailure = IllegalStateException("submit failed")
                composer.submit(composer.state.value.revision)
                runCurrent()
                assertEquals(AcpComposerSubmission.Failed("submit failed"), composer.state.value.submission)
                assertEquals("New local edit", composer.state.value.text)
                assertEquals(7, composer.state.value.cursorOffset)
            }
        }
    }

    test("running submissions use pending inputs and a rejected prompt keeps its draft") {
        runTest {
            val business = FakeAcpBusiness()
            business.sessions[testSessionId] = acpSession().copy(state = testRunning)
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val composer = vm.composer
                val image = AcpPromptPart.Image("eA==", "image/png")
                composer.update("Change approach")
                composer.setImages(listOf(image))
                composer.submit(composer.state.value.revision)
                runCurrent()
                val submitted = business.submitted.single()
                assertTrue(submitted.receipt.accepted)
                assertEquals(submitted.receipt.commandId, composer.pendingInputs.value.single().messageId)
                assertEquals(submitted.parts, composer.pendingInputs.value.single().parts)
                assertEquals("", composer.state.value.text)
                assertTrue(composer.state.value.images.isEmpty())
                composer.update("New draft")
                business.submitAccepted = false
                composer.submit(composer.state.value.revision)
                runCurrent()
                assertIs<AcpComposerSubmission.Failed>(composer.state.value.submission)
                assertEquals("New draft", composer.state.value.text)
                assertEquals(1, composer.pendingInputs.value.size)
            }
        }
    }

    test("an offline submit uses the same command ID on explicit retry after an unconfirmed reply") {
        runTest {
            val business = FakeAcpBusiness()
            business.sessions[testSessionId] = acpSession().copy(online = false, state = AcpSessionStateValue.Detached())
            business.submitFailure = BusinessCallException(BusinessCallFailure.Unconfirmed, "submitPromptCommand")
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val composer = vm.composer
                composer.update("Queue this while offline")
                assertTrue(composer.state.value.canSubmit)
                composer.submit(composer.state.value.revision)
                runCurrent()
                val commandId = business.attemptedCommandIds.single()
                assertIs<AcpComposerSubmission.Failed>(composer.state.value.submission)
                advanceTimeBy(1_001)
                runCurrent()
                assertEquals(listOf(commandId), business.attemptedCommandIds)
                business.submitFailure = null
                composer.submit(composer.state.value.revision)
                runCurrent()
                assertEquals(listOf(commandId, commandId), business.attemptedCommandIds)
                assertEquals(commandId, composer.pendingInputs.value.single().messageId)
                assertTrue(vm.state.value.awaitingRecovery)
                assertTrue(vm.state.value.canStop)
            }
        }
    }

    test("stop is available offline for recovery or queued inputs, and clears on Stopped") {
        runTest {
            val detached = AcpSessionStateValue.Detached()
            for (recovery in listOf(true, false)) {
                val business = FakeAcpBusiness()
                business.sessions[testSessionId] = acpSession().copy(state = detached, online = false)
                createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                    runCurrent()
                    assertFalse(vm.state.value.canStop)
                    val pending = if (recovery) emptyList() else listOf(QueuedAcpPrompt("q", listOf(AcpPromptPart.Text("next")), 0))
                    business.events.emit(AcpSessionStreamEvent.StateChanged(
                        detached, false, -1, pending.size, pendingInputs = pending, awaitingRecovery = recovery,
                    ))
                    runCurrent()
                    assertEquals(recovery, vm.state.value.awaitingRecovery)
                    assertTrue(vm.state.value.canStop)
                    vm.stopSession()
                    runCurrent()
                    assertEquals(listOf(testSessionId), business.stopped)
                    assertEquals(AcpSessionStateValue.Stopped, vm.state.value.session?.state)
                    assertFalse(vm.state.value.awaitingRecovery)
                    assertFalse(vm.state.value.canStop)
                    assertTrue(vm.composer.pendingInputs.value.isEmpty())
                }
            }
        }
    }

    test("retains schema configuration, stop, metadata operations, and keep-alive until close") {
        runTest {
            val business = FakeAcpBusiness()
            business.keepAliveFailure = IllegalStateException("temporary")
            business.sessions[testSessionId] = acpSession().copy(state = testRunning.copy(phase = AcpRunningPhase.Cancelling))
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                assertEquals(listOf(testSessionId), business.keepAlives)
                assertNull(vm.state.value.actionError)
                assertNull(vm.state.value.streamError)
                vm.stopSession()
                vm.stopSession()
                runCurrent()
                assertEquals(listOf(testSessionId), business.stopped)
                vm.stopSession()
                runCurrent()
                assertEquals(listOf(testSessionId), business.stopped)

                for (id in listOf("model", "mode", "thought_level")) {
                    vm.setSessionConfig(id, "unknown")
                    runCurrent()
                    vm.setSessionConfig(id, "other")
                    runCurrent()
                }
                assertEquals(
                    listOf("model", "mode", "thought_level").map { Triple(testSessionId, it, "other") },
                    business.configChanges,
                )
                vm.renameSession("Renamed")
                vm.setArchived(true)
                runCurrent()
                val updated = assertNotNull(vm.state.value.session)
                assertTrue(updated.configOptions.all { it.currentValue == "other" })
                assertEquals("Renamed", updated.title)
                assertTrue(updated.archived)
                assertEquals(AcpSessionStateValue.Stopped, updated.state)
                business.keepAliveFailure = null
                advanceTimeBy(20_000)
                runCurrent()
                assertEquals(listOf(testSessionId, testSessionId), business.keepAlives)
            }
            advanceTimeBy(40_000)
            runCurrent()
            assertEquals(2, business.keepAlives.size)
            assertEquals(listOf(testSessionId), business.stopped)
        }
    }
}
