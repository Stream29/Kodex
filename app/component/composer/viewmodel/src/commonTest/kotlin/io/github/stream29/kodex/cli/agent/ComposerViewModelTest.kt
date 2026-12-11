package io.github.stream29.kodex.cli.agent

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.agent.contract.ComposerDependencies
import io.github.stream29.kodex.app.agent.contract.ComposerFailure
import io.github.stream29.kodex.app.agent.contract.ComposerFailureReporter
import io.github.stream29.kodex.app.agent.contract.ComposerMode
import io.github.stream29.kodex.app.agent.contract.ComposerOperation
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerQueueStatus
import io.github.stream29.kodex.app.agent.contract.ComposerRequestInputPort
import io.github.stream29.kodex.app.agent.contract.ComposerRequestInputPresentation
import io.github.stream29.kodex.app.agent.contract.ComposerRuntimePort
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.app.agent.contract.ComposerSubmitPort
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
val composerViewModelTest by testSuite {
    test("draft edits are revisioned and failed edits clear the failure") {
        runTest {
            val ports = ComposerPorts()
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)

            assertEquals(0, model.state.value.revision)
            assertEquals(1, model.update("draft"))
            assertEquals(1, model.update("draft"))
            assertEquals(
                ComposerState(ComposerOwnerId("agent-a"), "draft", revision = 1),
                model.state.value.copy(running = false),
            )

            val cause = IllegalArgumentException("rejected write")
            val failure = IllegalStateException("append failed", cause)
            ports.submitAction = { _, _ -> throw failure }
            model.submit(1)
            val failed = model.state.value
            assertEquals("draft", failed.text)
            assertEquals(2, failed.revision)
            assertEquals("append failed", assertIs<ComposerSubmissionState.Failed>(failed.submission).failure.message)
            assertSame(failure, assertIs<ComposerSubmissionState.Failed>(failed.submission).failure.cause)
            assertSame(cause, ports.reportedFailures.single().second.cause?.cause)
            assertEquals(
                "append failed",
                ports.reportedFailures.single().second.message,
            )

            assertEquals(3, model.update("draft"))
            assertIs<ComposerSubmissionState.Editing>(model.state.value.submission)
            model.close()
        }
    }

    test("revision admission rejects stale callbacks before any port command") {
        runTest {
            val ports = ComposerPorts()
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            val revision = model.update("draft")

            model.submit(revision - 1)
            assertTrue(ports.order.isEmpty())
            val nextRevision = model.update("new draft")
            model.submit(revision)
            assertTrue(ports.order.isEmpty())
            assertEquals("new draft", model.state.value.text)
            assertEquals(nextRevision, model.state.value.revision)
            model.close()
        }
    }

    test("idle submit clears on a matching 202 without claiming durable success") {
        runTest {
            val ports = ComposerPorts()
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            val revision = model.update("  hello  ")

            model.submit(revision)
            assertEquals(listOf("submit:agent-a:hello"), ports.order)
            assertEquals("", model.state.value.text)
            assertEquals(2, model.state.value.revision)
            assertEquals(
                ComposerSubmissionState.Accepted(ports.requests.single().commandId, ComposerQueueStatus.Unobserved),
                model.state.value.submission,
            )
            assertTrue(model.state.value.pendingSteer.isEmpty())
            model.close()
        }
    }

    test("running submit projects only Steer contents in FIFO order from the full snapshot") {
        runTest {
            val ports = ComposerPorts().apply { running.value = true }
            val earlier = StableUserMessage(listOf(ContentItem.InputText("earlier")))
            val last = StableUserMessage(listOf(ContentItem.InputText("last")))
            ports.submitAction = { _, request ->
                ports.controlsSnapshot.value = ControlsSnapshot(1, listOf(
                    TurnControl.Steer("earlier", events = listOf(earlier)),
                    TurnControl.Compact("compact", null),
                    TurnControl.Steer(request.commandId, events = listOf(StableUserMessage(request.content), last)),
                    TurnControl.Resume("resume"),
                ))
                TurnControlAccepted(request.commandId)
            }
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            val revision = model.update("steer this")

            model.submit(revision)
            runCurrent()
            assertEquals(listOf("submit:agent-a:steer this"), ports.order)
            assertTrue(model.state.value.text.isEmpty())
            assertEquals(ComposerMode.Steer, model.state.value.mode)
            assertEquals(
                listOf(earlier, StableUserMessage(ports.requests.single().content), last),
                model.state.value.pendingSteer,
            )
            assertEquals(ComposerQueueStatus.Queued, assertIs<ComposerSubmissionState.Accepted>(model.state.value.submission).queue)

            ports.controlsSnapshot.value = ControlsSnapshot(2, listOf(TurnControl.Resume("resume")))
            runCurrent()
            assertTrue(model.state.value.pendingSteer.isEmpty())
            assertEquals(
                ComposerQueueStatus.OutcomeUnknown,
                assertIs<ComposerSubmissionState.Accepted>(model.state.value.submission).queue,
            )
            model.close()
        }
    }

    test("a receipt for a different command cannot clear the draft") {
        runTest {
            val ports = ComposerPorts().apply { submitAction = { _, _ -> TurnControlAccepted("other") } }
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            model.submit(model.update("keep this"))

            assertEquals("keep this", model.state.value.text)
            assertIs<ComposerSubmissionState.Failed>(model.state.value.submission)
            assertEquals(1, ports.requests.size)
            model.close()
        }
    }

    test("a live rejection before its 202 retains the draft and is not overwritten by the receipt") {
        runTest {
            val ports = ComposerPorts().apply {
                submitAction = { _, request ->
                    turnErrors.emit(TurnError(request.commandId, "steer", "INVALID_STATE", "rejected"))
                    runCurrent()
                    TurnControlAccepted(request.commandId)
                }
            }
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            model.submit(model.update("rejected input"))
            runCurrent()

            assertEquals("rejected input", model.state.value.text)
            val failure = assertIs<ComposerSubmissionState.Failed>(model.state.value.submission).failure
            assertEquals("INVALID_STATE", failure.turnError?.code)
            assertEquals(failure, ports.reportedFailures.single().second)
            model.close()
        }
    }

    test("only owner commands correlate and an earlier rejection does not replace newer feedback") {
        runTest {
            val ports = ComposerPorts()
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            model.submit(model.update("first"))
            model.submit(model.update("second"))
            val (first, second) = ports.requests
            val latest = model.state.value.submission
            ports.turnErrors.emit(TurnError("unrelated", "steer", "REJECTED", "not ours"))
            ports.turnErrors.emit(TurnError(first.commandId, "steer", "REJECTED", "first rejected"))
            runCurrent()
            assertEquals(latest, model.state.value.submission)
            assertEquals(listOf("first rejected"), ports.reportedFailures.map { it.second.message })

            val newRevision = model.update("new draft", cursorOffset = 3)
            val rejection = TurnError(second.commandId, "steer", "REJECTED", "second rejected")
            ports.turnErrors.emit(rejection)
            runCurrent()
            assertEquals("new draft", model.state.value.text)
            assertEquals(3, model.state.value.cursorOffset)
            assertEquals(newRevision, model.state.value.revision)
            assertEquals(rejection, assertIs<ComposerSubmissionState.Failed>(model.state.value.submission).failure.turnError)
            model.close()
        }
    }

    test("submit uses current runtime even before its renderer projection catches up") {
        runTest {
            val ports = ComposerPorts().apply {
                submitAction = { _, _ -> error("steer failed") }
            }
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            val revision = model.update("steer now")
            ports.running.value = true
            assertFalse(model.state.value.running)
            model.submit(revision)
            assertEquals(listOf("submit:agent-a:steer now"), ports.order)
            assertEquals(ComposerOperation.Steer, ports.reportedFailures.single().second.operation)
            model.close()
        }
    }

    test("caller cancellation propagates and keeps the draft") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val ports = ComposerPorts().apply {
                submitAction = { _, request ->
                    gate.await()
                    TurnControlAccepted(request.commandId)
                }
            }
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            val revision = model.update("keep me")
            val waiting = async { model.submit(revision) }
            runCurrent()
            assertIs<ComposerSubmissionState.Submitting>(model.state.value.submission)

            waiting.cancel()
            assertFailsWith<CancellationException> { waiting.await() }
            assertEquals("keep me", model.state.value.text)
            assertIs<ComposerSubmissionState.Editing>(model.state.value.submission)
            model.close()
        }
    }

    test("close does not cancel accepted work and stale completion cannot reopen the child") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val ports = ComposerPorts().apply {
                submitAction = { _, request ->
                    gate.await()
                    TurnControlAccepted(request.commandId)
                }
            }
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            val revision = model.update("accepted")
            val waiting = async { model.submit(revision) }
            runCurrent()
            model.close()
            gate.complete(Unit)

            waiting.await()
            assertEquals(listOf("submit:agent-a:accepted"), ports.order)
            assertEquals(ComposerMode.Closed, model.state.value.mode)
            assertEquals("accepted", model.state.value.text)
        }
    }

    test("replacement protects the new owner from a late old-owner callback") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val ports = ComposerPorts().apply {
                submitAction = { _, request ->
                    gate.await()
                    TurnControlAccepted(request.commandId)
                }
            }
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            val oldRevision = model.update("old")
            val waiting = async { model.submit(oldRevision) }
            runCurrent()

            model.close()
            val replacementPorts = ComposerPorts()
            val replacement = createComposerViewModel(
                ComposerOwnerId("agent-b"), replacementPorts, backgroundScope,
            )
            assertEquals(ComposerOwnerId("agent-b"), replacement.state.value.ownerId)
            val replacementRevision = replacement.update("new owner draft")
            gate.complete(Unit)

            waiting.await()
            assertEquals(listOf("submit:agent-a:old"), ports.order)
            assertEquals(ComposerOwnerId("agent-b"), replacement.state.value.ownerId)
            assertEquals(replacementRevision, replacement.state.value.revision)
            assertEquals("new owner draft", replacement.state.value.text)
            assertEquals(emptyList(), replacementPorts.order)
            replacement.close()
        }
    }

    test("request-input projection exposes presentation only and follows its sibling port") {
        runTest {
            val ports = ComposerPorts()
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            ports.requestInputState.value = ComposerRequestInputPresentation.Pending(
                title = "Answer the question",
                questionCount = 2,
            )
            runCurrent()

            val state = model.state.value
            val pending = assertIs<ComposerRequestInputPresentation.Pending>(state.requestInput)
            assertEquals(ComposerMode.RequestInput, state.mode)
            assertEquals("Answer the question", pending.title)
            assertEquals(2, pending.questionCount)
            model.close()
        }
    }

    test("invalid owner identities and blank failure summaries remain explicit") {
        assertFailsWith<IllegalArgumentException> { ComposerOwnerId("") }
        assertFailsWith<IllegalArgumentException> {
            ComposerFailure(ComposerOperation.Submit, "")
        }
    }
}

private fun createComposerViewModel(
    ownerId: ComposerOwnerId,
    ports: ComposerPorts,
    scope: kotlinx.coroutines.CoroutineScope,
): ComposerViewModel = io.github.stream29.kodex.cli.agent.createComposerViewModel(
    ownerId = ownerId,
    dependencies = ports,
    ownerScope = scope,
)

private class ComposerPorts : ComposerDependencies {
    val running = MutableStateFlow(false)
    val controlsSnapshot = MutableStateFlow(ControlsSnapshot(0, emptyList()))
    val turnErrors = MutableSharedFlow<TurnError>()
    val requestInputState = MutableStateFlow<ComposerRequestInputPresentation>(
        ComposerRequestInputPresentation.None,
    )
    val order = mutableListOf<String>()
    val requests = mutableListOf<TurnControlRequests.Submit>()
    val reportedFailures = mutableListOf<Pair<ComposerOwnerId, ComposerFailure>>()
    var submitAction: suspend (ComposerOwnerId, TurnControlRequests.Submit) -> TurnControlAccepted =
        { _, request -> TurnControlAccepted(request.commandId) }

    override val runtime: ComposerRuntimePort = object : ComposerRuntimePort {
        override val running = this@ComposerPorts.running
        override val controlsSnapshot = this@ComposerPorts.controlsSnapshot
        override val turnErrors = this@ComposerPorts.turnErrors
    }
    override val submit: ComposerSubmitPort = ComposerSubmitPort { owner, request ->
        order += "submit:${owner.value}:${request.content.singleText()}"
        requests += request
        submitAction(owner, request)
    }
    override val requestInput: ComposerRequestInputPort = object : ComposerRequestInputPort {
        override val presentation = this@ComposerPorts.requestInputState
    }
    override val failures: ComposerFailureReporter = ComposerFailureReporter { owner, failure ->
        reportedFailures += owner to failure
    }
}

private fun List<ContentItem>.singleText(): String =
    (single() as ContentItem.InputText).text
