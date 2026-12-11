package io.github.stream29.kodex.cli.agent

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.agent.contract.ComposerDependencies
import io.github.stream29.kodex.app.agent.contract.ComposerFailure
import io.github.stream29.kodex.app.agent.contract.ComposerFailureReporter
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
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
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
val composerTruthTableTest by testSuite {
    test("ComposerMode precedence truth table across Closed > Error > RequestInput > Steer > Running > Empty > Ready") {
        val owner = ComposerOwnerId("agent-mode")
        val steer = listOf(StableUserMessage(listOf(ContentItem.InputText("queued steer"))))
        val pendingInput = ComposerRequestInputPresentation.Pending("Need answer", 1)
        val failed = ComposerSubmissionState.Failed(ComposerFailure(ComposerOperation.Submit, "boom"))

        val cases: List<Pair<ComposerState, ComposerMode>> = listOf(
            // Closed dominates everything.
            ComposerState(owner, text = "hi", running = true, pendingSteer = steer, requestInput = pendingInput, submission = failed, lifecycle = ComposerLifecycle.Closed) to ComposerMode.Closed,
            // Failed dominates RequestInput, Steer, Running, Ready, Empty.
            ComposerState(owner, text = "hi", running = true, pendingSteer = steer, requestInput = pendingInput, submission = failed) to ComposerMode.Error,
            ComposerState(owner, text = "", running = false, submission = failed) to ComposerMode.Error,
            // RequestInput dominates Steer, Running, Ready, Empty.
            ComposerState(owner, text = "hi", running = true, pendingSteer = steer, requestInput = pendingInput) to ComposerMode.RequestInput,
            ComposerState(owner, text = "", running = false, requestInput = pendingInput) to ComposerMode.RequestInput,
            // Steer dominates Running, Ready, Empty.
            ComposerState(owner, text = "hi", running = true, pendingSteer = steer) to ComposerMode.Steer,
            ComposerState(owner, text = "", running = false, pendingSteer = steer) to ComposerMode.Steer,
            // Running dominates Ready and Empty.
            ComposerState(owner, text = "hi", running = true) to ComposerMode.Running,
            ComposerState(owner, text = "   ", running = true) to ComposerMode.Running,
            // Blank/whitespace draft -> Empty; non-blank -> Ready.
            ComposerState(owner, text = "") to ComposerMode.Empty,
            ComposerState(owner, text = "  \t\n ") to ComposerMode.Empty,
            ComposerState(owner, text = "hello") to ComposerMode.Ready,
            ComposerState(owner, text = "  hello  ") to ComposerMode.Ready,
        )
        for ((state, expectedMode) in cases) {
            assertEquals(expectedMode, state.mode, "Mode mismatch for $state")
        }
    }

    test("ControlsSnapshot projects only Steer events in FIFO order across all 6 TurnControl kinds and initial snapshot") {
        runTest {
            val s1 = StableUserMessage(listOf(ContentItem.InputText("steer-1")))
            val s2a = StableUserMessage(listOf(ContentItem.InputText("steer-2a")))
            val s2b = StableUserMessage(listOf(ContentItem.InputText("steer-2b")))
            val s3 = StableUserMessage(listOf(ContentItem.InputText("steer-3")))

            val ports = TruthTableComposerPorts().apply {
                controlsSnapshot.value = ControlsSnapshot(
                    version = 10L,
                    commands = listOf(
                        TurnControl.Resume("c-resume"),
                        TurnControl.Steer("c-steer-1", events = listOf(s1)),
                        TurnControl.ReconfigureExecution("c-reconfig", null, ExecutionConfigurationIntent.Patch.Model(OpenAiModelId("m"))),
                        TurnControl.Compact("c-compact", RevertClock(0)),
                        TurnControl.Steer("c-steer-empty", events = emptyList()),
                        TurnControl.Revert("c-revert", RevertClock(0), untilExclusive = 2),
                        TurnControl.Steer("c-steer-2", events = listOf(s2a, s2b)),
                        TurnControl.ClearPending("c-clear", RevertClock(0)),
                    ),
                )
            }
            val vm = createComposerViewModel(ComposerOwnerId("agent-fifo"), ports, backgroundScope)
            // Projected synchronously on creation without waiting for another flow emission.
            assertEquals(listOf<AgentCommit.Steerable>(s1, s2a, s2b), vm.state.value.pendingSteer)
            assertEquals(ComposerMode.Steer, vm.state.value.mode)

            // 202 receipt never optimistically appends to pendingSteer.
            vm.submit(vm.update("not yet in snapshot"))
            runCurrent()
            assertEquals(listOf<AgentCommit.Steerable>(s1, s2a, s2b), vm.state.value.pendingSteer)

            // Snapshot replacement updates FIFO order immediately.
            ports.controlsSnapshot.value = ControlsSnapshot(
                version = 11L,
                commands = listOf(
                    TurnControl.Steer("c-steer-3", events = listOf(s3)),
                    TurnControl.Compact("c-compact-2", null),
                ),
            )
            runCurrent()
            assertEquals(listOf<AgentCommit.Steerable>(s3), vm.state.value.pendingSteer)

            ports.controlsSnapshot.value = ControlsSnapshot(version = 12L, commands = emptyList())
            runCurrent()
            assertTrue(vm.state.value.pendingSteer.isEmpty())
            assertEquals(ComposerMode.Empty, vm.state.value.mode)
            vm.close()
        }
    }

    test("ComposerQueueStatus transition truth table across Submitting, Accepted, dequeue before 202, and unrelated controls") {
        runTest {
            // Case A: Queued while Submitting -> removed BEFORE 202 arrives -> stays OutcomeUnknown after 202.
            val gateA = CompletableDeferred<Unit>()
            val portsA = TruthTableComposerPorts().apply {
                running.value = true
                submitAction = { _, request ->
                    controlsSnapshot.value = ControlsSnapshot(1, listOf(TurnControl.Steer(request.commandId, events = emptyList())))
                    runCurrent()
                    gateA.await()
                    TurnControlAccepted(request.commandId)
                }
            }
            val vmA = createComposerViewModel(ComposerOwnerId("agent-qa"), portsA, backgroundScope)
            val jobA = async { vmA.submit(vmA.update("draft-a")) }
            runCurrent()
            val cmdA = portsA.requests.single().commandId
            assertEquals(ComposerSubmissionState.Submitting(cmdA, ComposerQueueStatus.Queued), vmA.state.value.submission)

            // Claimed/removed before HTTP 202 returns.
            portsA.controlsSnapshot.value = ControlsSnapshot(2, emptyList())
            runCurrent()
            assertEquals(ComposerSubmissionState.Submitting(cmdA, ComposerQueueStatus.OutcomeUnknown), vmA.state.value.submission)

            gateA.complete(Unit)
            jobA.await()
            assertEquals(ComposerSubmissionState.Accepted(cmdA, ComposerQueueStatus.OutcomeUnknown), vmA.state.value.submission)
            vmA.close()

            // Case B: 202 arrives first (Unobserved) -> unrelated controls never flip to OutcomeUnknown ->
            // later observed -> Queued -> removed -> OutcomeUnknown -> re-observed -> Queued.
            val portsB = TruthTableComposerPorts()
            val vmB = createComposerViewModel(ComposerOwnerId("agent-qb"), portsB, backgroundScope)
            vmB.submit(vmB.update("draft-b"))
            runCurrent()
            val cmdB = portsB.requests.single().commandId
            assertEquals(ComposerSubmissionState.Accepted(cmdB, ComposerQueueStatus.Unobserved), vmB.state.value.submission)

            portsB.controlsSnapshot.value = ControlsSnapshot(1, listOf(TurnControl.Resume("other-1")))
            runCurrent()
            assertEquals(ComposerSubmissionState.Accepted(cmdB, ComposerQueueStatus.Unobserved), vmB.state.value.submission)

            portsB.controlsSnapshot.value = ControlsSnapshot(2, emptyList())
            runCurrent()
            assertEquals(ComposerSubmissionState.Accepted(cmdB, ComposerQueueStatus.Unobserved), vmB.state.value.submission)

            portsB.controlsSnapshot.value = ControlsSnapshot(3, listOf(TurnControl.Steer(cmdB, events = emptyList())))
            runCurrent()
            assertEquals(ComposerSubmissionState.Accepted(cmdB, ComposerQueueStatus.Queued), vmB.state.value.submission)

            portsB.controlsSnapshot.value = ControlsSnapshot(4, emptyList())
            runCurrent()
            assertEquals(ComposerSubmissionState.Accepted(cmdB, ComposerQueueStatus.OutcomeUnknown), vmB.state.value.submission)

            portsB.controlsSnapshot.value = ControlsSnapshot(5, listOf(TurnControl.Steer(cmdB, events = emptyList())))
            runCurrent()
            assertEquals(ComposerSubmissionState.Accepted(cmdB, ComposerQueueStatus.Queued), vmB.state.value.submission)
            vmB.close()
        }
    }

    test("202 and TurnError attribution preserves Submit vs Steer operation across runtime flips, blank messages, and superseded commands") {
        runTest {
            val ports = TruthTableComposerPorts()
            val vm = createComposerViewModel(ComposerOwnerId("agent-err"), ports, backgroundScope)
            val siblingPorts = TruthTableComposerPorts()
            val siblingVm = createComposerViewModel(ComposerOwnerId("agent-sibling"), siblingPorts, backgroundScope)

            // 1. Submit while idle -> runtime flips to running BEFORE TurnError arrives -> still attributed to Submit!
            ports.running.value = false
            vm.submit(vm.update("first-submit"))
            runCurrent()
            val firstCmd = ports.requests[0].commandId
            ports.running.value = true
            runCurrent()
            // 2. Steer while running -> runtime flips back to idle BEFORE TurnError arrives -> still attributed to Steer!
            vm.submit(vm.update("second-steer"))
            runCurrent()
            val secondCmd = ports.requests[1].commandId
            ports.running.value = false
            runCurrent()

            // Foreign TurnError (from sibling Composer or unrelated ID) is completely ignored.
            siblingVm.submit(siblingVm.update("sibling-msg"))
            runCurrent()
            val siblingCmd = siblingPorts.requests.single().commandId
            ports.turnErrors.emit(TurnError(siblingCmd, "submit", "DENIED", "sibling error"))
            ports.turnErrors.emit(TurnError("unknown-prefix:Submit:123", "submit", "DENIED", "foreign"))
            runCurrent()
            assertTrue(ports.reportedFailures.isEmpty())
            assertEquals(ComposerSubmissionState.Accepted(secondCmd, ComposerQueueStatus.Unobserved), vm.state.value.submission)

            // Earlier command's TurnError with BLANK message: uses code fallback, preserves Submit op,
            // reports failure, and does NOT overwrite newer Accepted(secondCmd) feedback.
            val firstErr = TurnError(firstCmd, "submit", "STALE_EPOCH", "")
            ports.turnErrors.emit(firstErr)
            runCurrent()
            assertEquals(ComposerSubmissionState.Accepted(secondCmd, ComposerQueueStatus.Unobserved), vm.state.value.submission)
            assertEquals(1, ports.reportedFailures.size)
            assertEquals(ComposerOwnerId("agent-err"), ports.reportedFailures[0].first)
            assertEquals(ComposerOperation.Submit, ports.reportedFailures[0].second.operation)
            assertEquals("Input rejected (STALE_EPOCH).", ports.reportedFailures[0].second.message)
            assertEquals(firstErr, ports.reportedFailures[0].second.turnError)

            // Current command's TurnError arrives while user has typed a new draft: keeps new draft/cursor/revision,
            // attributes to Steer, sets Failed, and reports failure.
            val newDraftRev = vm.update("fresh draft", cursorOffset = 5)
            val secondErr = TurnError(secondCmd, "steer", "QUEUE_FULL", "Too many pending steers")
            ports.turnErrors.emit(secondErr)
            runCurrent()
            assertEquals("fresh draft", vm.state.value.text)
            assertEquals(5, vm.state.value.cursorOffset)
            assertEquals(newDraftRev, vm.state.value.revision)
            val failed = assertIs<ComposerSubmissionState.Failed>(vm.state.value.submission).failure
            assertEquals(ComposerOperation.Steer, failed.operation)
            assertEquals("Too many pending steers", failed.message)
            assertEquals(secondErr, failed.turnError)
            assertEquals(2, ports.reportedFailures.size)

            // After clearing failure back to Editing, a late TurnError for an owned command still reports without mutating Editing.
            vm.update("fresh draft", cursorOffset = 5)
            assertIs<ComposerSubmissionState.Editing>(vm.state.value.submission)
            val lateErr = TurnError(firstCmd, "submit", "LATE", "late notice")
            ports.turnErrors.emit(lateErr)
            runCurrent()
            assertIs<ComposerSubmissionState.Editing>(vm.state.value.submission)
            assertEquals(3, ports.reportedFailures.size)
            assertEquals("late notice", ports.reportedFailures[2].second.message)

            // Post-close TurnError is ignored completely.
            vm.close()
            ports.turnErrors.emit(TurnError(secondCmd, "steer", "AFTER_CLOSE", "ignored"))
            runCurrent()
            assertEquals(3, ports.reportedFailures.size)
            siblingVm.close()
        }
    }

    test("submitEnabled gate, blank draft admission, concurrent submit lock, and clear/update boundaries") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val ports = TruthTableComposerPorts().apply {
                submitEnabledFlow.value = false
            }
            val vm = createComposerViewModel(ComposerOwnerId("agent-gate"), ports, backgroundScope)
            runCurrent()

            // Transport not ready: local edits and clears work, submit is gated off.
            assertFalse(vm.state.value.submitEnabled)
            val r1 = vm.update("offline draft", cursorOffset = 7)
            assertEquals("offline draft", vm.state.value.text)
            assertEquals(7, vm.state.value.cursorOffset)
            vm.submit(r1)
            assertTrue(ports.requests.isEmpty())
            assertTrue(vm.clear(r1))
            assertEquals("", vm.state.value.text)
            // Clearing an already-empty draft at exact revision is a true no-op (no revision bump).
            val emptyRev = vm.state.value.revision
            assertTrue(vm.clear(emptyRev))
            assertEquals(emptyRev, vm.state.value.revision)
            assertFalse(vm.clear(emptyRev - 1))

            // Enable submit: blank/whitespace drafts are still ignored without calling port.
            ports.submitEnabledFlow.value = true
            runCurrent()
            assertTrue(vm.state.value.submitEnabled)
            val blankRev = vm.update("   \n\t  ")
            vm.submit(blankRev)
            assertTrue(ports.requests.isEmpty())

            // Concurrent submit, update, and clear while Submitting are rejected/no-oped cleanly.
            ports.submitAction = { _, req ->
                gate.await()
                TurnControlAccepted(req.commandId)
            }
            val liveRev = vm.update("in-flight")
            val firstCall = async { vm.submit(liveRev) }
            runCurrent()
            assertIs<ComposerSubmissionState.Submitting>(vm.state.value.submission)
            assertEquals(liveRev, vm.update("blocked edit"))
            assertEquals("in-flight", vm.state.value.text)
            assertFalse(vm.clear(liveRev))
            vm.submit(liveRev) // concurrent submit ignored by mutex tryLock
            assertEquals(1, ports.requests.size)

            gate.complete(Unit)
            firstCall.await()
            assertEquals("", vm.state.value.text)

            // Transport exception with blank message produces nonblank summary and retains draft.
            ports.submitAction = { _, _ -> throw RuntimeException("   ") }
            val failRev = vm.update("keep-on-blank-error")
            vm.submit(failRev)
            assertEquals("keep-on-blank-error", vm.state.value.text)
            val failState = assertIs<ComposerSubmissionState.Failed>(vm.state.value.submission).failure
            assertTrue(failState.message.isNotBlank())
            assertNull(failState.turnError)
            // Non-empty clear clears Failed back to Editing.
            assertTrue(vm.clear(vm.state.value.revision))
            assertIs<ComposerSubmissionState.Editing>(vm.state.value.submission)

            // Out-of-range cursor throws IllegalArgumentException; update after close throws IllegalStateException.
            assertFailsWith<IllegalArgumentException> { vm.update("abc", cursorOffset = -1) }
            assertFailsWith<IllegalArgumentException> { vm.update("abc", cursorOffset = 4) }
            vm.close()
            assertFalse(vm.clear(vm.state.value.revision))
            assertFailsWith<IllegalStateException> { vm.update("after close") }
        }
    }
}

private class TruthTableComposerPorts : ComposerDependencies {
    val running = MutableStateFlow(false)
    val controlsSnapshot = MutableStateFlow(ControlsSnapshot(0, emptyList()))
    val turnErrors = MutableSharedFlow<TurnError>()
    val submitEnabledFlow = MutableStateFlow(true)
    val requestInputState = MutableStateFlow<ComposerRequestInputPresentation>(ComposerRequestInputPresentation.None)
    val requests = mutableListOf<TurnControlRequests.Submit>()
    val reportedFailures = mutableListOf<Pair<ComposerOwnerId, ComposerFailure>>()
    var submitAction: suspend (ComposerOwnerId, TurnControlRequests.Submit) -> TurnControlAccepted =
        { _, req -> TurnControlAccepted(req.commandId) }

    override val runtime: ComposerRuntimePort = object : ComposerRuntimePort {
        override val running = this@TruthTableComposerPorts.running
        override val controlsSnapshot = this@TruthTableComposerPorts.controlsSnapshot
        override val turnErrors = this@TruthTableComposerPorts.turnErrors
        override val submitEnabled = this@TruthTableComposerPorts.submitEnabledFlow
    }
    override val submit: ComposerSubmitPort = ComposerSubmitPort { owner, request ->
        requests += request
        submitAction(owner, request)
    }
    override val requestInput: ComposerRequestInputPort = object : ComposerRequestInputPort {
        override val presentation = this@TruthTableComposerPorts.requestInputState
    }
    override val failures: ComposerFailureReporter = ComposerFailureReporter { owner, failure ->
        reportedFailures += owner to failure
    }
}
