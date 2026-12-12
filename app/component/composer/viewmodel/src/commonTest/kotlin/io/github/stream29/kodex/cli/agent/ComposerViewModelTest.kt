package io.github.stream29.kodex.cli.agent

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
val composerViewModelTest by testSuite {
    test("matching 202 clears exact draft and returns directly to Editing") {
        runTest {
            val ports = ComposerPorts()
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            val revision = model.update("  hello  ")
            assertEquals(revision, model.update("  hello  "))
            model.submit(revision - 1)
            assertTrue(ports.requests.isEmpty())
            model.submit(revision)
            assertEquals(ComposerOwnerId("agent-a"), ports.requests.single().first)
            assertEquals(listOf(ContentItem.InputText("hello")), ports.requests.single().second.content)
            assertEquals(ComposerState(ComposerOwnerId("agent-a"), revision = revision + 1), model.state.value)
        }
    }

    test("transport gate, blank draft, duplicate submit and clear respect exact revision") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val ports = ComposerPorts().apply {
                submitEnabled.value = false
                action = { request -> gate.await(); TurnControlAccepted(request.commandId) }
            }
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            val offline = model.update("offline draft", 4)
            model.submit(offline)
            assertTrue(ports.requests.isEmpty())
            assertTrue(model.clear(offline))
            assertFalse(model.clear(offline))
            val empty = model.state.value.revision
            assertTrue(model.clear(empty))
            assertEquals(empty, model.state.value.revision)
            ports.submitEnabled.value = true
            model.submit(model.update("  \t\n"))
            assertTrue(ports.requests.isEmpty())
            val revision = model.update("send this")
            val waiting = async { model.submit(revision) }
            runCurrent()
            assertIs<ComposerSubmissionState.Submitting>(model.state.value.submission)
            assertEquals(revision, model.update("ignored"))
            assertFalse(model.clear(revision))
            model.submit(revision)
            assertEquals(1, ports.requests.size)
            gate.complete(Unit)
            waiting.await()
            assertEquals("", model.state.value.text)
        }
    }

    for (reject in listOf(false, true)) {
        test("renderer cancellation only ends its wait; owner still handles admission (rejected=$reject)") {
            runTest {
                val gate = CompletableDeferred<Unit>()
                val problem = IllegalStateException("requestId=raw-id\nraw failure", IllegalArgumentException("cause"))
                val ports = ComposerPorts().apply {
                    action = { request ->
                        gate.await()
                        if (reject) throw problem
                        TurnControlAccepted(request.commandId)
                    }
                }
                val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
                val revision = model.update("keep on failure", 4)
                val waiting = async { model.submit(revision) }
                runCurrent()
                waiting.cancelAndJoin()
                assertIs<ComposerSubmissionState.Submitting>(model.state.value.submission)
                gate.complete(Unit)
                runCurrent()
                if (reject) {
                    val failed = assertIs<ComposerSubmissionState.Failed>(model.state.value.submission)
                    assertEquals("keep on failure", model.state.value.text)
                    assertEquals(4, model.state.value.cursorOffset)
                    assertEquals(problem.message, failed.failure.message)
                    assertSame(problem, ports.reported.single().cause)
                    assertEquals(revision + 2, model.update("keep on failure", 4))
                } else {
                    assertEquals("", model.state.value.text)
                    assertIs<ComposerSubmissionState.Editing>(model.state.value.submission)
                    assertTrue(ports.reported.isEmpty())
                }
            }
        }
    }

    test("dependency cancellation resets Editing without reporting an ordinary failure") {
        runTest {
            val ports = ComposerPorts().apply { action = { throw CancellationException("cancelled") } }
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            val revision = model.update("draft")
            assertFailsWith<CancellationException> { model.submit(revision) }
            assertEquals(revision, model.state.value.revision)
            assertEquals("draft", model.state.value.text)
            assertIs<ComposerSubmissionState.Editing>(model.state.value.submission)
            assertTrue(ports.reported.isEmpty())
        }
    }

    test("wrong receipt retains draft and reports both command IDs") {
        runTest {
            val ports = ComposerPorts().apply { action = { TurnControlAccepted("different") } }
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            model.submit(model.update("retain"))
            assertEquals("retain", model.state.value.text)
            assertContains(ports.reported.single().message, ports.requests.single().second.commandId)
            assertContains(ports.reported.single().message, "different")
        }
    }

    test("close prevents late state updates without retargeting accepted work") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val ports = ComposerPorts().apply {
                action = { request -> gate.await(); TurnControlAccepted(request.commandId) }
            }
            val model = createComposerViewModel(ComposerOwnerId("agent-a"), ports, backgroundScope)
            assertFailsWith<IllegalArgumentException> { model.update("one", 4) }
            val revision = model.update("first")
            val waiting = async { model.submit(revision) }
            runCurrent()
            model.close()
            val replacement = createComposerViewModel(ComposerOwnerId("agent-b"), ports, backgroundScope)
            replacement.update("second")
            gate.complete(Unit)
            waiting.await()
            assertEquals(ComposerLifecycle.Closed, model.state.value.lifecycle)
            assertEquals("first", model.state.value.text)
            assertEquals("second", replacement.state.value.text)
            assertEquals(ComposerOwnerId("agent-a"), ports.requests.single().first)
            assertFailsWith<IllegalStateException> { model.update("late") }
        }
    }
}

private class ComposerPorts : ComposerDependencies {
    override val submitEnabled = MutableStateFlow(true)
    val requests = mutableListOf<Pair<ComposerOwnerId, TurnControlRequests.Submit>>()
    val reported = mutableListOf<ComposerFailure>()
    var action: suspend (TurnControlRequests.Submit) -> TurnControlAccepted = { TurnControlAccepted(it.commandId) }
    override val submit = ComposerSubmitPort { owner, request ->
        requests += owner to request
        action(request)
    }
    override val failures = ComposerFailureReporter { _, failure -> reported += failure }
}
