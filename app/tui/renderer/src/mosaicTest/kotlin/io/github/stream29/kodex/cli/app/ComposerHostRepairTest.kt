package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.ui.unit.IntOffset
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Text
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.faketest.FakeRpcFrontendFixture
import io.github.stream29.kodex.app.faketest.fakeTestAnswer as testAnswer
import io.github.stream29.kodex.app.faketest.startFakeRpcFrontendFixture
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.cli.components.TuiPopupAnchor
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.rpc.RpcAgentTab
import io.github.stream29.kodex.cli.rpc.SessionViewStatus
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// Real IO, subscriptions, keyboard handling and drawing must not race frontend state mutation.
private val composerHostDispatcher = Dispatchers.Default.limitedParallelism(1)

val composerHostRepairTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("real host Enter reports submit failure once and retains exact draft and cursor") {
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var submits = 0
        composerHost(beforeCommand = { route ->
            if (route.id == StatelessAgentRoutes.submit.id) {
                submits++
                entered.complete(Unit)
                proceed.await()
                error("injected submit failure")
            }
        }) {
            val agent = requireNotNull(view.agent.value)
            val binding = view.current()
            val revision = agent.composer.update("  keep this draft  ", 5)
            runComposerHostMosaicTest {
                val focus = FocusRequester()
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { RepairHost(agent, focus) }
                }
                assertTrue(focus.requestFocus())
                sendKeyEvent(KeyboardEvent(13))
                awaitSnapshot()
                entered.await()
                assertIs<ComposerSubmissionState.Submitting>(agent.composer.state.value.submission)
                proceed.complete(Unit)
                failures.first { it.size == 1 }
                val snapshot = snapshotContaining("injected submit failure")
                assertContains(snapshot, "injected submit failure")
                assertFalse("Session operation failed." in snapshot, snapshot)
                assertFalse("Unable to submit:" in snapshot, snapshot)
                assertEquals("  keep this draft  ", agent.composer.state.value.text)
                assertEquals(5, agent.composer.state.value.cursorOffset)
                // Existing failure transition advances revision; it does not edit the failed draft.
                assertEquals(revision + 1, agent.composer.state.value.revision)
                assertIs<ComposerSubmissionState.Failed>(agent.composer.state.value.submission)
                assertEquals("injected submit failure", failures.value.single().message)
                assertEquals(1, submits)
                assertEquals(SessionViewStatus.Ready, view.status.value)
                assertSame(binding, view.current())
                assertSame(agent, view.agent.value)
                assertEquals(AgentStateSnapshot.Empty, storedState())
            }
        }
    }

    test("real host resume reports failure without an inline error and keeps Session Ready") {
        var resumes = 0
        composerHost(seedUserMessage = "persist once", beforeCommand = { route ->
            if (route.id == StatelessAgentRoutes.resume.id) {
                resumes++
                error("injected resume failure")
            }
        }) {
            val agent = requireNotNull(view.agent.value)
            val binding = view.current()
            runComposerHostMosaicTest {
                val focus = FocusRequester()
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { RepairHost(agent, focus) }
                }
                agent.resume()
                awaitSnapshot()
                failures.first { it.size == 1 }
                assertEquals("injected resume failure", failures.value.single().message)
                val snapshot = snapshotMatching { "Submitting…" !in it }
                assertFalse("injected resume failure" in snapshot, snapshot)
                assertFalse("Session operation failed." in snapshot, snapshot)
                assertFalse("Unable to submit:" in snapshot, snapshot)
                assertEquals(AgentStateSnapshot.UserMessage, storedState())
                assertEquals(1, resumes)
                assertEquals(SessionViewStatus.Ready, view.status.value)
                assertSame(binding, view.current())
                assertSame(agent, view.agent.value)
                assertIs<AgentLifecycleState.Open>(agent.lifecycle.value)
                assertEquals(1, fixture.backend.agent.observeHead(view.agentId).first().headIndex) // No retry or compensating append.
                // The binding is still usable, not merely a transient Ready snapshot.
                view.rename("usable after failure")
                view.name.first { it == "usable after failure" }
                assertEquals(1, fixture.backend.agent.observeHead(view.agentId).first().headIndex)
            }
        }
    }

    test("real running host renders no steer hint and Enter never duplicates pending preview") {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val preempted = CompletableDeferred<Unit>()
        val allowCancellation = CompletableDeferred<Unit>()
        var requests = 0
        composerHost(response = {
            val request = ++requests
            entered.complete(Unit)
            try {
                finish.await()
                testAnswer()
            } finally {
                if (request == 1 && !currentCoroutineContext().isActive) {
                    // Pin the pending-preview window while the real response is preempted.
                    // Waiting in the response body alone cannot prevent its cancellation.
                    withContext(NonCancellable) {
                        preempted.complete(Unit)
                        allowCancellation.await()
                    }
                }
            }
        }) {
            val agent = requireNotNull(view.agent.value)
            val binding = view.current()
            try {
                binding.submit(listOf(ContentItem.InputText("start")))
                entered.await()
                fixture.agentBusiness.submit(
                    view.agentId,
                    TurnControlRequests.Submit("earlier-steer", listOf(ContentItem.InputText("earlier"))),
                )
                agent.pendingSteer.first { it.size == 1 }
                agent.composer.update("next steer")
                withTimeout(5.seconds) { preempted.await() }
                runComposerHostMosaicTest {
                    val focus = FocusRequester()
                    val before = setContentAndSnapshot {
                        io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { RepairHost(agent, focus) }
                    }
                    assertFalse("Submit to steer" in before, before)
                    assertEquals(1, Regex.escape("Pending steer (1)").toRegex().findAll(before).count(), before)
                    assertTrue(focus.requestFocus())
                    sendKeyEvent(KeyboardEvent(13))
                    awaitSnapshot()
                    agent.composer.state.first { it.text.isEmpty() }
                    agent.pendingSteer.first { it.size == 2 }
                    val after = snapshotContaining("Pending steer (2)")
                    assertEquals(1, Regex.escape("Pending steer (2)").toRegex().findAll(after).count(), after)
                    assertFalse("Submit to steer" in after, after)
                }
            } finally {
                allowCancellation.complete(Unit)
                finish.complete(Unit)
            }
            withTimeout(5.seconds) { agent.turnState.first { it == TurnState.NotActive } }
            val agentId = view.agentId
            val head = fixture.backend.agent.observeHead(agentId).first()
            val page = assertIs<AgentHistoryResult.IndexPage>(fixture.backend.agent.history(
                agentId, AgentHistoryQuery.IndexPage(head, Span(1, head.headIndex), limit = null),
            ))
            assertEquals(head, page.head)
            val messages = page.commits.map { it.commit }
                .filterIsInstance<StableUserMessage>()
                .map { it.content }
            val expected: List<List<ContentItem>> =
                listOf("start", "earlier", "next steer").map { listOf(ContentItem.InputText(it)) }
            assertEquals(expected, messages)
            // The stateless FIFO runs each admitted steer separately after preempting the first response.
            assertEquals(3, requests)
            assertTrue(view.current().pendingSteer.value.isEmpty())
        }
    }

    test("real host does not replay an unconfirmed submit after Head reconnects in the same binding") {
        var submits = 0
        var headSubscriptions = 0
        val disconnect = CompletableDeferred<Unit>()
        val reconnect = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        composerHost(
            response = {
                entered.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            },
            decorate = { delegate ->
                object : BusinessHttpClient by delegate {
                    override suspend fun <P, B, R> unary(
                        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
                    ): R {
                        val result = delegate.unary(route, parameters, body, mayRetry)
                        if (route.id == StatelessAgentRoutes.submit.id && ++submits == 1) {
                            // Drop the real receipt only after the submitted message is persisted.
                            entered.await()
                            disconnect.complete(Unit)
                            throw BusinessCallException(BusinessCallFailure.Unconfirmed)
                        }
                        return result
                    }

                    override fun <P, B, R> snapshots(
                        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B,
                    ): Flow<R> {
                        val upstream = delegate.snapshots(route, parameters, body)
                        if (route.id != StatelessAgentRoutes.headChanges.id) return upstream
                        return flow {
                            if (++headSubscriptions == 1) {
                                emit(upstream.first())
                                disconnect.await()
                                throw BusinessCallException(BusinessCallFailure.Transient)
                            }
                            reconnect.await()
                            emitAll(upstream)
                        }
                    }
                }
            },
        ) {
            val agent = requireNotNull(view.agent.value)
            val oldBinding = view.current()
            view.setActive(true)
            suspend fun awaitSync(expected: AgentCoreSyncState) {
                check(kotlinx.coroutines.withTimeoutOrNull(8.seconds) {
                    agent.coreSync.first { it == expected }
                } != null) {
                    "Expected $expected, got ${agent.coreSync.value}; submits=$submits, heads=$headSubscriptions"
                }
            }
            awaitSync(AgentCoreSyncState.Ready)
            agent.composer.update("not replayed")
            runComposerHostMosaicTest {
                val focus = FocusRequester()
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { RepairHost(agent, focus) }
                }
                assertTrue(focus.requestFocus())
                sendKeyEvent(KeyboardEvent(13))
                awaitSnapshot()
                awaitSync(AgentCoreSyncState.Reconnecting)
                reconnect.complete(Unit)
                awaitSync(AgentCoreSyncState.Ready)
                assertEquals(1, submits)
                assertEquals(2, headSubscriptions)
                assertEquals(AgentStateSnapshot.UserMessage, storedState())
                assertEquals(1, fixture.backend.agent.observeHead(view.agentId).first().headIndex)
                assertSame(oldBinding, view.current())
                assertSame(agent, view.agent.value)
                assertEquals(SessionViewStatus.Ready, view.status.value)
                assertEquals(ComposerLifecycle.Open, agent.composer.state.value.lifecycle)
                assertEquals("not replayed", agent.composer.state.value.text)
                view.rename("usable after reconnect")
                check(kotlinx.coroutines.withTimeoutOrNull(8.seconds) {
                    view.name.first { it == "usable after reconnect" }
                } != null) { "Rename after reconnect did not arrive: ${view.name.value}" }
                assertEquals(1, submits)
            }
        }
    }

    test("real host Enter cancelled submit is not reported as ordinary failure") {
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        composerHost(beforeCommand = { route ->
            if (route.id == StatelessAgentRoutes.submit.id) {
                entered.complete(Unit)
                proceed.await()
                throw CancellationException("injected command cancellation")
            }
        }) {
            val agent = requireNotNull(view.agent.value)
            val binding = view.current()
            agent.composer.update("retained on cancellation")
            runComposerHostMosaicTest {
                val focus = FocusRequester()
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { RepairHost(agent, focus) }
                }
                assertTrue(focus.requestFocus())
                sendKeyEvent(KeyboardEvent(13))
                awaitSnapshot()
                entered.await()
                assertIs<ComposerSubmissionState.Submitting>(agent.composer.state.value.submission)
                proceed.complete(Unit)
                agent.composer.state.first { it.submission is ComposerSubmissionState.Editing }
                val snapshot = awaitSnapshot()
                assertFalse("Session operation failed." in snapshot, snapshot)
                assertTrue(failures.value.isEmpty(), "Cancellation must not enter the error outlet.")
                assertSame(agent, view.agent.value)
                assertEquals("retained on cancellation", agent.composer.state.value.text)
                assertEquals(SessionViewStatus.Ready, view.status.value)
                assertSame(binding, view.current())
                assertEquals(AgentStateSnapshot.Empty, storedState())
            }
        }
    }

    test("unmounting real host cancels renderer waiting only and accepted submit still completes") {
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var submits = 0
        composerHost(
            beforeCommand = { route -> if (route.id == StatelessAgentRoutes.submit.id) submits++ },
            response = {
                entered.complete(Unit)
                proceed.await()
                testAnswer()
            },
        ) {
            val agent = requireNotNull(view.agent.value)
            agent.composer.update("accepted work")
            var visible by mutableStateOf(true)
            runComposerHostMosaicTest {
                val focus = FocusRequester()
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        if (visible) RepairHost(agent, focus) else Text("renderer removed")
                    }
                }
                assertTrue(focus.requestFocus())
                sendKeyEvent(KeyboardEvent(13))
                awaitSnapshot()
                entered.await()
                agent.composer.state.first { it.text.isEmpty() }
                assertEquals("", agent.composer.state.value.text)
                visible = false
                snapshotContaining("renderer removed")
                proceed.complete(Unit)
                agent.state.first { it == AgentStateSnapshot.AssistantFinal }
                assertEquals(1, submits)
                assertSame(agent, view.agent.value)
                assertEquals(SessionViewStatus.Ready, view.status.value)
                assertEquals(ComposerLifecycle.Open, agent.composer.state.value.lifecycle)
            }
        }
    }

    test("Agent screen forwards the displayed history generation index and actual child") {
        val text = "exact displayed history target"
        composerHost(seedUserMessage = text) {
            val agent = requireNotNull(view.agent.value)
            val index = 1
            agent.history.historyItems.first { it.size > 0 && agent.history.contains(it.generation, index) }
            agent.coreSync.first { canEditHistory(it, agent.turnState.value) }
            val callbacks = mutableListOf<Triple<Long, Int, HistoryItemViewModel>>()
            runComposerHostMosaicTest {
                val focus = FocusRequester()
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    RepairHost(agent, focus) { generation, storageIndex, item, _, _ ->
                        callbacks += Triple(generation, storageIndex, item)
                    }
                }
                }
                val snapshot = snapshotContaining(text)
                val row = snapshot.lines().indexOfFirst { it.startsWith("User") }
                assertTrue(row >= 0, snapshot)
                val column = 1
                val window = agent.history.historyItems.value
                sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, MouseEvent.Button.Right))
                sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Release))
                // Mosaic drains input on a frame, not on delay. Pump its frame clock even
                // though this captured callback does not require a new rendered snapshot.
                try { awaitSnapshot(100.milliseconds) } catch (_: TimeoutCancellationException) { }
                assertTrue(callbacks.isNotEmpty(),
                    "No history action at ($column,$row), state=${agent.state.value}, " +
                        "turn=${agent.turnState.value}:\n$snapshot")
                assertEquals(1, callbacks.size)
                val (generation, storageIndex, item) = callbacks.single()
                assertEquals(window.generation, generation)
                assertEquals(index, storageIndex)
                assertTrue((0 until window.size).any { window.peek(it) === item })
                assertTrue(agent.history.contains(generation, storageIndex))
            }
        }
    }

    test("Agent screen drops the reverted row and rejects an action with the old RevertClock") {
        composerHost(seedUserMessage = "discarded history row") {
            val agent = requireNotNull(view.agent.value)
            val previous = agent.head.value
            runComposerHostMosaicTest {
                val focus = FocusRequester()
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { RepairHost(agent, focus) }
                }
                snapshotContaining("discarded history row")
                assertTrue(agent.history.contains(previous.revertClock.value, 1))
                agent.coreSync.first { it == AgentCoreSyncState.Ready }
                agent.revertHistory(1, previous.revertClock.value)
                agent.history.historyItems.first { it.generation != previous.revertClock.value }
                agent.turnState.first { it == TurnState.NotActive }
                snapshotMatching { "discarded history row" !in it }
                assertFalse(agent.history.contains(previous.revertClock.value, 1))
                agent.coreSync.first { it == AgentCoreSyncState.Ready }
                assertFailsWith<RevertClockMismatchException> {
                    agent.revertHistory(1, previous.revertClock.value)
                }
                assertEquals(previous.revertClock.value + 1, agent.head.value.revertClock.value)
            }
        }
    }
}

@Composable
private fun RepairHost(
    agent: AgentViewModel,
    focus: FocusRequester,
    onOpenHistoryEntryContextMenu: (Long, Int, HistoryItemViewModel, TuiPopupAnchor, IntOffset?) -> Unit =
        { _, _, _, _, _ -> },
) {
    TuiPopupHost(Modifier.width(100).height(24)) {
        AgentRuntimeScreen(
            viewModel = agent,
            columns = 100,
            rows = 24,
            newLineKey = NewLineKey.ShiftEnter,
            dropdowns = RuntimeConfigurationDropdowns.remember(agent),
            onOpenHistoryEntryContextMenu = onOpenHistoryEntryContextMenu,
            onBrowseWorkingDirectory = {},
            onOpenSettings = {},
            composerFocusRequester = focus,
        )
    }
}

private suspend fun runComposerHostMosaicTest(block: suspend TestMosaic<String>.() -> Unit) = runMosaicTest {
    try { block() } finally { cancel() }
}

private suspend fun TestMosaic<String>.snapshotContaining(text: String): String =
    snapshotMatching { text in it }

private suspend fun TestMosaic<String>.snapshotMatching(predicate: (String) -> Boolean): String =
    withTimeout(5.seconds) {
        var snapshot = draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        while (!predicate(snapshot)) {
            snapshot = try {
                awaitSnapshot()
            } catch (_: TimeoutCancellationException) {
                draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
            }
            if (!predicate(snapshot)) delay(10)
        }
        snapshot
    }

private class ComposerHostFixture(
    val fixture: FakeRpcFrontendFixture,
    val view: RpcAgentTab,
) {
    val failures get() = fixture.failures

    suspend fun storedState(): AgentStateSnapshot {
        val agent = fixture.backend.agent
        val head = agent.observeHead(view.agentId).first()
        return agent.snapshot(view.agentId, AgentSnapshotQuery.Core(head)).core.state
    }
}

/**
 * Focused host fixture: real backend, transport, binding and persisted root Agent.
 * Only RPC command failures and external model responses are injected. No isolated Composer VM
 * or replacement frontend state model stands in for the production assembly.
 */
private suspend fun composerHost(
    seedUserMessage: String? = null,
    decorate: (BusinessHttpClient) -> BusinessHttpClient = { it },
    beforeCommand: suspend (BusinessHttpRoute<*, *, *>) -> Unit = {},
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit = { testAnswer() },
    block: suspend ComposerHostFixture.() -> Unit,
) = withContext(composerHostDispatcher) {
    withTimeout(40.seconds) {
        var seededIndex: AgentId? = null
        val fixture = startFakeRpcFrontendFixture(
            scope = this,
            frontendDispatcher = composerHostDispatcher,
            response = response,
            seed = { backend, root ->
                seededIndex = seedUserMessage?.let { message ->
                    backend.seedHistory(root, "Test Session", mapOf(1 to StableUserMessage(listOf(ContentItem.InputText(message)))))
                }
            },
            decorate = { raw ->
                val delegate = decorate(raw)
                object : BusinessHttpClient by delegate {
                    override suspend fun <P, B, R> unary(
                        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
                    ): R {
                        beforeCommand(route)
                        return delegate.unary(route, parameters, body, mayRetry)
                    }
                }
            },
        )
        try {
            val view = seededIndex?.let { fixture.views.open(it) } ?: fixture.create() as RpcAgentTab
            ComposerHostFixture(fixture, view).block()
        } finally {
            fixture.closeAndJoin()
        }
    }
}
