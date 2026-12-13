package io.github.stream29.kodex.cli.rpc


import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.app.agent.contract.RequestUserInputState
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.cli.app.createApplicationViewModel
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.client.test.withFixtureResponseReadTiming
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.HttpAgentPreview
import io.github.stream29.kodex.rpc.client.http.OAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.update
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as Kernel
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.app.test.withInMemoryBackendServices
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionNotActive
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.github.stream29.kodex.utils.rpcexception.ShellSessionNotRegistered
import kotlin.time.Instant
import io.ktor.http.URLBuilder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.rpc.RpcCall
import kotlinx.rpc.RpcClient
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

val rpcSessionViewsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    for (closeWhileDisconnected in listOf(false, true)) {
        test("transport-lost read binding ${if (closeWhileDisconnected) "closes without resurrection" else "rebuilds without write replay"}") {
            val fail = CompletableDeferred<Unit>()
            val available = MutableStateFlow(true)
            var subscribed = false
            var submits = 0
            frontend(connectionAvailable = { available.value }, decorate = { delegate ->
                object : RpcClient by delegate {
                    override suspend fun <T> call(call: RpcCall): T {
                        if (call.callableName == "submit") submits++
                        return delegate.call(call)
                    }
                    override fun <T> callServerStreaming(call: RpcCall): Flow<T> {
                        val upstream = delegate.callServerStreaming<T>(call)
                        if (call.callableName != "getStateFlow" || subscribed) return upstream
                        subscribed = true
                        return flow {
                            coroutineScope {
                                val breaker = launch {
                                    fail.await()
                                    throw BusinessTransportUnavailable("exact fixture transport closed")
                                }
                                try { upstream.collect { emit(it) } } finally { breaker.cancel() }
                            }
                        }
                    }
                }
            }) {
                val view = views.open(services.global.spawnFixtureSession(home.toString()))
                val old = view.current()
                val oldAgent = requireNotNull(view.rootAgent.value)
                old.submit(listOf(ContentItem.InputText("accepted once")))
                old.running.first { !it }
                available.value = false
                fail.complete(Unit)
                view.rootAgent.first { it == null }
                view.status.first { it == SessionViewStatus.Loading }
                assertEquals(1, submits)
                if (closeWhileDisconnected) {
                    views.release(view)
                    available.value = true
                    view.join()
                    assertEquals(SessionViewStatus.Closed, view.status.value)
                    assertNull(view.rootAgent.value)
                } else {
                    available.value = true
                    val rebound = view.binding.filterNotNull().first { it !== old }
                    view.status.first { it == SessionViewStatus.Ready }
                    assertNotSame(oldAgent, view.rootAgent.value)
                    assertEquals(ComposerLifecycle.Closed, oldAgent.composer.state.value.lifecycle)
                    assertSame(view, views.open(view.rootAgentId))
                    assertEquals(AgentStateSnapshot.AssistantFinal, rebound.snapshot.value)
                }
                assertEquals(1, submits)
            }
        }
    }
    test("root binding addresses each Session directly by its unique root AgentId") {
        frontend {
            val first = services.global.spawnFixtureSession(home.toString())
            val second = services.global.spawnFixtureSession(home.toString())
            assertNotEquals(first, second)
            val firstView = views.open(first)
            val secondView = views.open(second)
            assertEquals(first, firstView.current().storage.agentId)
            assertEquals(second, secondView.current().storage.agentId)
            assertEquals("Session $first", firstView.name.value)
            assertEquals("Session $second", secondView.name.value)
        }
    }

    test("blank drafts allocate nothing") {
        frontend {
            val draft = RpcSessionDraft(home.toString(), views, global, this)
            draft.composer.update("draft")
            draft.updateWorkingDirectory(Path(home, "local").toString())
            try {
                assertTrue(services.global.getSessionCatalog(true).isEmpty())
            } finally { draft.close() }
        }
    }

    test("concurrent opens share a view and local release leaves backend and connection alive") {
        frontend {
            val index = services.global.spawnFixtureSession(home.toString())
            val first = async { views.open(index) }
            val second = async { views.open(index) }
            val view = first.await()
            assertSame(view, second.await())
            assertEquals(SessionViewStatus.Ready, view.status.value)
            val originalNonce = view.current().storage.cacheNonce.value
            views.release(view)
            assertEquals(SessionViewStatus.Closed, view.status.value)
            assertEquals(index, services.global.getSessionCatalog(false).single().rootAgentId)
            val reopened = views.open(index)
            assertNotSame(view, reopened)
            assertEquals(originalNonce, reopened.current().storage.cacheNonce.value)
            assertTrue(services.global.getSettings().mcpServers.isEmpty())
        }
    }

    test("missing open reports SessionNotFound and never creates a replacement") {
        frontend {
            assertFailsWith<SessionNotFound> { views.open(AgentId(999)) }
            assertTrue(services.global.getSessionCatalog(true).isEmpty())
        }
    }

    test("a first subscription setup failure is evicted and a later open can succeed") {
        var attempts = 0
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "getState" && ++attempts == 1) {
                        error("initial state read failed")
                    }
                    return delegate.call(call)
                }
            }
        }) {
            val index = services.global.spawnFixtureSession(home.toString())
            assertFailsWith<IllegalStateException> { views.open(index) }
            val view = views.open(index)
            assertEquals(SessionViewStatus.Ready, view.status.value)
            assertEquals(2, attempts)
            views.release(view)
        }
    }

    test("a terminal initial SessionNotFound does not poison manual retry") {
        var attempts = 0
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "getState" && ++attempts == 1) {
                        throw SessionNotFound()
                    }
                    return delegate.call(call)
                }
            }
        }) {
            val index = services.global.spawnFixtureSession(home.toString())
            assertFailsWith<SessionNotFound> { views.open(index) }
            val view = views.open(index)
            assertEquals(SessionViewStatus.Ready, view.status.value)
            assertEquals(2, attempts)
            views.release(view)
        }
    }

    test("concurrent callers of a failed initial view do not poison the next open") {
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var attempts = 0
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "getState" && ++attempts == 1) {
                        entered.complete(Unit)
                        proceed.await()
                        error("initial state read failed")
                    }
                    return delegate.call(call)
                }
            }
        }) {
            val index = services.global.spawnFixtureSession(home.toString())
            val first = async { runCatching { views.open(index) } }
            entered.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) { runCatching { views.open(index) } }
            proceed.complete(Unit)
            assertIs<IllegalStateException>(first.await().exceptionOrNull())
            assertIs<IllegalStateException>(second.await().exceptionOrNull())
            val view = views.open(index)
            assertEquals(SessionViewStatus.Ready, view.status.value)
            assertEquals(2, attempts)
            views.release(view)
        }
    }

    test("cancelled first waiter does not evict a still-initializing shared view") {
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var attempts = 0
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "getState") {
                        attempts++
                        entered.complete(Unit)
                        proceed.await()
                    }
                    return delegate.call(call)
                }
            }
        }) {
            val index = services.global.spawnFixtureSession(home.toString())
            val waiter = launch { views.open(index) }
            entered.await()
            waiter.cancelAndJoin()
            proceed.complete(Unit)
            val view = views.open(index)
            assertEquals(SessionViewStatus.Ready, view.status.value)
            assertEquals(1, attempts)
            views.release(view)
        }
    }

    test("delete invalidates all old bindings and terminates automatic recovery") {
        frontend {
            val index = services.global.spawnFixtureSession(home.toString())
            val view = views.open(index)
            val binding = view.current()
            services.global.deleteSession(index)
            view.status.first { it == SessionViewStatus.Missing }
            assertNull(view.binding.value)
            assertFailsWith<CancellationException> { binding.storage.getSettingsAt(0) }
            assertTrue(services.global.getSessionCatalog(true).isEmpty())
            views.release(view)
        }
    }

    test("settings and token projection observe real values and successful CAS never fabricates a reply value") {
        frontend {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            val binding = view.current()
            val initial = binding.settings.value
            assertEquals(0, binding.latestIndex.value)
            assertEquals(0L, binding.tokenCount.value?.totalTokens)
            assertTrue(binding.settings.compareAndSet(initial, initial.copy(instructions = "edited")))
            binding.settings.first { it.instructions == "edited" }
            assertFalse(binding.settings.compareAndSet(initial, initial.copy(name = "stale")))
            assertEquals(
                "",
                checkNotNull(binding.storage.getSettingsAt(binding.latestIndex.value)).name,
            )
        }
    }

    test("submit and rollback refresh the original history using RevertClock") {
        frontend {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            val binding = view.current()
            val agent = requireNotNull(view.rootAgent.value)
            binding.submit(listOf(ContentItem.InputText("history")))
            binding.snapshot.first { it == AgentStateSnapshot.AssistantFinal }
            binding.running.first { !it }
            val nonce = binding.storage.cacheNonce.value
            val committed = services.runtime.getFirstCommitsIn(
                binding.agentId,
                nonce,
                0,
                binding.latestIndex.value,
                setOf(io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType.UserMessage),
            ).single().index
            val old = agent.historyIndex.window.first { it.generation == nonce && committed in it.indexes }
            assertTrue(assertNotNull(old.entryAtOrNull(committed)).summary.contains("history"))
            agent.history.historyItems.first { it.size > 0 }
            val latestBeforeCheckout = binding.latestIndex.value
            assertTrue(agent.historyIndex.checkOut(old.generation, committed))
            assertEquals(latestBeforeCheckout, binding.latestIndex.value) // Check out did not revert history.
            agent.revertHistory(committed, old.generation)
            val changed = agent.historyIndex.window.first { it.generation != old.generation }
            assertEquals(binding.storage.cacheNonce.value, changed.generation)
            assertFalse(agent.historyIndex.contains(old.generation, committed))
            assertFalse(agent.historyIndex.checkOut(old.generation, committed))
            assertFailsWith<CacheNonceMismatch> { binding.forkHistory(committed, old.generation) }
            assertEquals("Session ${view.rootAgentId}", view.name.value)
        }
    }

    test("catalog dates use the snapshot while archive and completion are independent backend commands") {
        frontend {
            val index = services.global.spawnFixtureSession(home.toString())
            val entry = services.global.getSessionCatalog(false).single()
            assertNotNull(entry.createdAt)
            assertNotNull(entry.updatedAt)
            assertEquals(SessionLifecycle.Active, entry.lifecycle)
            assertNull(entry.completionStatus)
            services.agent.completeAgent(index, io.github.stream29.kodex.rpc.contract.http.BusinessRequests.CompleteAgent())
            val completed = services.global.getSessionCatalog(false).single()
            assertEquals(AgentCompletionOutcome.Success, completed.completionStatus)
            assertEquals(SessionLifecycle.Active, completed.lifecycle)
            services.global.archiveSession(index)
            assertTrue(services.global.getSessionCatalog(false).isEmpty())
            val archived = services.global.getSessionCatalog(true).single()
            assertTrue(archived.lifecycle.isArchived)
            assertEquals(AgentCompletionOutcome.Success, archived.completionStatus)
            services.global.unarchiveSession(index)
            val unarchived = services.global.getSessionCatalog(false).single()
            assertEquals(SessionLifecycle.Active, unarchived.lifecycle)
            assertEquals(AgentCompletionOutcome.Success, unarchived.completionStatus)
            services.agent.reopenAgent(index)
            assertNull(services.global.getSessionCatalog(false).single().completionStatus)
            val otherIndex = services.global.spawnFixtureSession(home.toString())
            assertTrue(services.global.deleteSession(otherIndex))
            assertEquals(index, services.global.getSessionCatalog(false).single().rootAgentId)
        }
    }

    test("runtime component binds exact Agent and atomically preserves unrelated fields") {
        frontend {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            val initial = view.current().settings
            initial.update { it.copy(instructions = "keep") }
            initial.first { it.instructions == "keep" }
            val other = views.open(services.global.spawnFixtureSession(home.toString()))
            other.rename("other")
            other.name.first { it == "other" }
            val agent = requireNotNull(view.rootAgent.value)
            try {
                val child = agent.runtimeConfiguration
                val before = agent.settings.value
                assertSame(child, agent.runtimeConfiguration)
                child.updateModelConfiguration(null, OpenAiModelId("edited"), ReasoningEffort.Max, ServiceTier.Fast)
                agent.settings.first { (it.runner as AgentRunnerSettings.Responses).providerConfig.model == OpenAiModelId("edited") }
                val editedRunner = assertIs<AgentRunnerSettings.Responses>(agent.settings.value.runner)
                assertEquals(ReasoningEffort.Max, editedRunner.reasoning.effort)
                assertEquals(ServiceTier.Fast, editedRunner.providerConfig.serviceTier)
                assertEquals(before.name, agent.settings.value.name)
                assertEquals(before.instructions, agent.settings.value.instructions)
                assertEquals(OpenAiModelId("test-model"), (other.current().settings.value.runner as AgentRunnerSettings.Responses).providerConfig.model)
                child.updateRequestUserInputMode(RequestUserInputMode.NoQuestion)
                agent.settings.first { it.requestUserInputMode == RequestUserInputMode.NoQuestion }
                agent.close()
                assertTrue(child.state.value.closed)
                child.updateModelConfiguration(null, OpenAiModelId("late"), ReasoningEffort.Low, ServiceTier.Default)
                assertEquals(OpenAiModelId("edited"), (view.current().settings.value.runner as AgentRunnerSettings.Responses).providerConfig.model)
                assertEquals(OpenAiModelId("test-model"), (other.current().settings.value.runner as AgentRunnerSettings.Responses).providerConfig.model)
            } finally { agent.close() }
        }
    }

    test("bound Composer stale and closed submissions never issue an RPC command") {
        var submits = 0
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "submit") submits++
                    return delegate.call(call)
                }
            }
        }) {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            val composer = requireNotNull(view.rootAgent.value).composer
            val original = composer.update("original")
            val current = composer.update("current")
            composer.submit(original)
            assertEquals("current", composer.state.value.text)
            assertEquals(current, composer.state.value.revision)
            views.release(view)
            assertEquals(ComposerLifecycle.Closed, composer.state.value.lifecycle)
            composer.submit(current)
            assertEquals(SessionViewStatus.Closed, view.status.value)
            assertEquals(0, submits)
        }
    }

    test("cancelled caller of bound Composer submit stops waiting without cancelling admission") {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var submits = 0
        var stops = 0
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    when (call.callableName) {
                        "submit" -> {
                            submits++
                            entered.complete(Unit)
                            release.await()
                        }
                        "cancelRunningTurn" -> stops++
                    }
                    return delegate.call(call)
                }
            }
        }) {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            val binding = view.current()
            val agent = requireNotNull(view.rootAgent.value)
            val revision = agent.composer.update("  retained cancellation draft  ", 4)
            val waiting = async { agent.composer.submit(revision) }
            entered.await()
            waiting.cancelAndJoin()
            assertFailsWith<CancellationException> { waiting.await() }
            assertEquals("  retained cancellation draft  ", agent.composer.state.value.text)
            assertEquals(4, agent.composer.state.value.cursorOffset)
            assertEquals(revision, agent.composer.state.value.revision)
            assertIs<ComposerSubmissionState.Submitting>(agent.composer.state.value.submission)
            release.complete(Unit)
            agent.composer.state.first { it.submission is ComposerSubmissionState.Editing }
            assertEquals("", agent.composer.state.value.text)
            assertEquals(SessionViewStatus.Ready, view.status.value)
            assertSame(binding, view.current())
            assertEquals(1, submits)
            assertEquals(0, stops)
        }
    }

    test("bound Composer lost submit reply reports once without rollback retry or draft loss") {
        var submits = 0
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    val result = delegate.call<T>(call)
                    if (call.callableName == "submit") {
                        submits++
                        error("accepted submit reply lost")
                    }
                    return result
                }
            }
        }) {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            val agent = requireNotNull(view.rootAgent.value)
            try {
                val revision = agent.composer.update("  persisted but retained  ", 6)
                agent.composer.submit(revision)
                assertEquals(
                    "accepted submit reply lost",
                    assertIs<ComposerSubmissionState.Failed>(agent.composer.state.value.submission).failure.message,
                )
                assertEquals("accepted submit reply lost", failures.first { it.size == 1 }.single().message)
                assertEquals("  persisted but retained  ", agent.composer.state.value.text)
                assertEquals(6, agent.composer.state.value.cursorOffset)
                assertEquals(revision + 1, agent.composer.state.value.revision)
                services.runtime.getRunningTurnFlow(view.current().agentId).first { !it }
                assertEquals(AgentStateValue.AssistantMessage, services.runtime.getState(view.current().agentId))
                assertEquals(SessionViewStatus.Ready, view.status.value)
                assertEquals(1, submits)
            } finally { agent.close() }
        }
    }

    test("root Stop uses the caught ordinary-failure boundary") {
        val stopFailure = IllegalStateException("ordinary stop failure")
        var stops = 0
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "cancelRunningTurn") { stops++; throw stopFailure }
                    return delegate.call(call)
                }
            }
        }) {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            val binding = view.current()
            val agent = requireNotNull(view.rootAgent.value)
            try {
                agent.cancel()
                assertEquals("ordinary stop failure", failures.first { it.size == 1 }.single().message)
                assertEquals(1, stops)
                assertEquals(SessionViewStatus.Ready, view.status.value)
                assertSame(binding, view.current())
            } finally { agent.close() }
        }
    }

    test("composer queues while running and closing the tab does not stop the accepted turn") {
        val entered = CompletableDeferred<Unit>()
        val preempted = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var requests = 0
        frontend(response = {
            val request = ++requests
            entered.complete(Unit)
            try {
                finish.await()
                answer()
            } finally {
                if (request == 1 && !currentCoroutineContext().isActive) {
                    withContext(NonCancellable) {
                        preempted.complete(Unit)
                        finish.await()
                    }
                }
            }
        }) {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            val binding = view.current()
            binding.submit(listOf(ContentItem.InputText("start")))
            entered.await()
            binding.running.first { it }
            val agent = requireNotNull(view.rootAgent.value)
            val revision = agent.composer.update("steer")
            agent.composer.submit(revision)
            assertEquals("", agent.composer.state.value.text)
            preempted.await()
            binding.pendingSteer.first { it.isNotEmpty() }
            views.release(view)
            assertTrue(services.runtime.getRunningTurn(binding.agentId))
            finish.complete(Unit)
            services.runtime.getRunningTurnFlow(binding.agentId).first { !it }
            assertEquals(AgentStateValue.AssistantMessage, services.runtime.getState(binding.agentId))
            assertEquals(2, requests)
        }
    }

    test("reusable draft rejects a consumed revision and creates a second Session for a new revision") {
        frontend {
            val draft = RpcSessionDraft(home.toString(), views, global, this)
            try {
                val revision = draft.composer.update("first")
                val view = assertNotNull(draft.submit(revision, views::open))
                assertEquals("", draft.composer.state.value.text)
                view.current().snapshot.first { it == AgentStateSnapshot.AssistantFinal }
                assertNull(draft.submit(revision, views::open))
                val next = draft.composer.update("second")
                assertNull(draft.submit(revision, views::open))
                assertEquals("second", draft.composer.state.value.text)
                val second = assertNotNull(draft.submit(next, views::open))
                assertNotEquals(view.rootAgentId, second.rootAgentId)
                assertEquals(2, services.global.getSessionCatalog(true).size)
            } finally { draft.close() }
        }
    }

    test("an inactive upstream fails the exact binding without reopening it or replaying submit") {
        val fail = CompletableDeferred<Unit>()
        var subscribed = false
        var keepalives = 0
        var submits = 0
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "keepAgentAlive") keepalives++
                    if (call.callableName == "submit") submits++
                    return delegate.call(call)
                }
                override fun <T> callServerStreaming(call: RpcCall): Flow<T> {
                    val upstream = delegate.callServerStreaming<T>(call)
                    if (call.callableName != "getStateFlow" || subscribed) return upstream
                    subscribed = true
                    return flow {
                        coroutineScope {
                            val breaker = launch { fail.await(); throw SessionNotActive() }
                            try { upstream.collect { emit(it) } } finally { breaker.cancel() }
                        }
                    }
                }
            }
        }) {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            val old = view.current()
            val oldAgent = requireNotNull(view.rootAgent.value)
            old.submit(listOf(ContentItem.InputText("once")))
            old.snapshot.first { it == AgentStateSnapshot.AssistantFinal }
            old.running.first { !it }
            fail.complete(Unit)
            assertIs<SessionNotActive>(view.status.filterIsInstance<SessionViewStatus.Failed>().first().cause)
            assertNull(view.binding.value)
            assertNull(view.rootAgent.value)
            oldAgent.lifecycle.first { it == io.github.stream29.kodex.app.agent.contract.AgentLifecycleState.Closed }
            assertEquals(ComposerLifecycle.Closed, oldAgent.composer.state.value.lifecycle)
            assertFailsWith<CancellationException> { old.renameSession("expired binding") }
            assertEquals(0, keepalives)
            assertEquals(1, submits)
            assertFailsWith<CancellationException> { old.storage.getSettingsAt(0) }
        }
    }

    test("an unknown observer failure is visible and does not start an automatic recovery loop") {
        val fail = CompletableDeferred<Unit>()
        var keepalives = 0
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "keepAgentAlive") keepalives++
                    return delegate.call(call)
                }
                override fun <T> callServerStreaming(call: RpcCall): Flow<T> {
                    val upstream = delegate.callServerStreaming<T>(call)
                    if (call.callableName != "getStateFlow") return upstream
                    return flow {
                        coroutineScope {
                            val breaker = launch { fail.await(); error("observer failure") }
                            try { upstream.collect { emit(it) } } finally { breaker.cancel() }
                        }
                    }
                }
            }
        }) {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            fail.complete(Unit)
            val failure = view.status.filterIsInstance<SessionViewStatus.Failed>().first()
            assertEquals("observer failure", failure.cause.message)
            assertNull(view.binding.value)
            assertEquals(0, keepalives)
            assertFailsWith<IllegalStateException> { view.current() }
        }
    }

    test("a lost submit reply keeps the created entity and draft without automatic retries") {
        var submits = 0
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    val result = delegate.call<T>(call)
                    if (call.callableName == "submit") {
                        submits++
                        error("lost reply")
                    }
                    return result
                }
            }
        }) {
            val draft = RpcSessionDraft(home.toString(), views, global, this)
            try {
                val revision = draft.composer.update("keep me")
                assertFailsWith<IllegalStateException> { draft.submit(revision, views::open) }
                val index = services.global.getSessionCatalog(true).single().rootAgentId
                assertEquals("keep me", draft.composer.state.value.text)
                services.runtime.getRunningTurnFlow(index).first { !it }
                assertEquals(AgentStateValue.AssistantMessage, services.runtime.getState(index))
                assertEquals(1, submits)
            } finally { draft.close() }
        }
    }

    test("history confirmation retains its selected RevertClock rather than upgrading a stale target") {
        frontend {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            val binding = view.current()
            val agent = requireNotNull(view.rootAgent.value)
            binding.submit(listOf(ContentItem.InputText("one")))
            binding.snapshot.first { it == AgentStateSnapshot.AssistantFinal }
            binding.running.first { !it }
            val index = 1
            val clock = binding.head.value.revertClock
            val request = agent.requestHistoryRevert(index, clock.value)
            agent.revertHistory(index, clock.value)
            binding.head.first { it.revertClock != clock }
            binding.snapshot.first { it == AgentStateSnapshot.Empty }
            agent.confirmHistoryRevert(request)
            failures.first { it.size == 1 }
            assertEquals(AgentStateSnapshot.Empty, binding.snapshot.value)
            assertEquals(request, assertIs<io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState.ConfirmRevert>(
                agent.historyAction.value,
            ).requestId)
            agent.dismissHistoryRevert(request)
            assertEquals(io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState.None, agent.historyAction.value)
        }
    }

    test("Session 2693: newest Running and older Exited and Killed entries keep their global refs alongside concurrent terminals") {
        val ts = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000L)
        val firstRef = EnvironmentTerminalRef("pbX0_5PpQi2IpdZ_8GVMug")
        val initial = EnvironmentTerminalSummary(
            ref = firstRef, environmentId = "env-1", environmentName = "thinkpad-ubuntu", agentId = AgentId(2693),
            name = "Inspect terminal fixture", command = "not executed", cwd = "/work",
            shell = "conda-ml",
            lifecycle = TerminalLifecycle.Running, createdAt = ts,
        )
        val exited = initial.copy(
            ref = EnvironmentTerminalRef("AQAAAAAAAAAAAAAAAAAAAA"),
            lifecycle = TerminalLifecycle.Exited(17), createdAt = Instant.fromEpochMilliseconds(ts.toEpochMilliseconds() - 1),
        )
        val killed = initial.copy(
            ref = EnvironmentTerminalRef("AgAAAAAAAAAAAAAAAAAAAA"),
            lifecycle = TerminalLifecycle.Killed, createdAt = Instant.fromEpochMilliseconds(ts.toEpochMilliseconds() - 2),
        )
        val concurrent = initial.copy(ref = EnvironmentTerminalRef("AwAAAAAAAAAAAAAAAAAAAA"))
        val snapshot = MutableStateFlow(listOf(initial, exited, killed))
        val directory = MutableStateFlow(emptyList<EnvironmentDescriptor>())
        val closed = CompletableDeferred<Unit>()
        coroutineScope {
            val views = openHttpTerminalTestViews(
                scope = this,
                terminals = snapshot,
                environments = directory,
                onKill = { ref ->
                    assertEquals(firstRef, ref)
                    closed.complete(Unit)
                },
            )
            try {
                val view = views.open(AgentId(2693))
                val registry = requireNotNull(view.rootAgent.value).terminals
                val first = registry.terminals.first { it.size == 3 }
                assertEquals(setOf(initial.ref, exited.ref, killed.ref), first.keys)
                assertEquals(TerminalLifecycle.Exited(17), first.getValue(exited.ref).lifecycle.value)
                assertEquals(TerminalLifecycle.Killed, first.getValue(killed.ref).lifecycle.value)
                val shell = first.getValue(firstRef)
                assertEquals("conda-ml", shell.shell)
                assertEquals("thinkpad-ubuntu", shell.environmentName)
                snapshot.value = listOf(concurrent, initial, exited, killed)
                val mixed = registry.terminals.first { it.size == 4 }
                assertEquals(setOf(firstRef, concurrent.ref), mixed.filterValues { it.lifecycle.value == TerminalLifecycle.Running }.keys)
                shell.kill()
                closed.await()
                snapshot.value = listOf(initial.copy(lifecycle = TerminalLifecycle.Exited(7)), concurrent, exited, killed)
                shell.lifecycle.first { it == TerminalLifecycle.Exited(7) }
                assertSame(shell, registry.terminals.value[firstRef])
                directory.value = listOf(EnvironmentDescriptor(
                    EnvironmentId("env-1"), "Renamed ThinkPad", OsPlatform.Linux, "thinkpad",
                    EnvironmentCapabilities(), EnvironmentStatus.Online,
                ))
                val renamed = registry.terminals.first { it[firstRef]?.environmentName == "Renamed ThinkPad" }.getValue(firstRef)
                assertSame(shell.lifecycle, renamed.lifecycle)
                snapshot.value = emptyList()
                registry.terminals.first { it.isEmpty() }
                views.release(view)
            } finally {
                views.close()
            }
        }
    }

    test("G67 uses the exact ref and offset, and cancellation stays in its collector's scope") {
        val ts = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000L)
        val firstRef = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val secondRef = EnvironmentTerminalRef("AQAAAAAAAAAAAAAAAAAAAA")
        val firstSummary = EnvironmentTerminalSummary(
            ref = firstRef, environmentId = "env-1", environmentName = "local", agentId = AgentId(1),
            name = "Inspect identical registrations", command = "identical command", cwd = "/work",
            lifecycle = TerminalLifecycle.Running, createdAt = ts,
        )
        val snapshot = MutableStateFlow(listOf(firstSummary))
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val secondReleased = CompletableDeferred<Unit>()
        var closeCalls = 0
        coroutineScope {
            val views = openHttpTerminalTestViews(
                scope = this,
                terminals = snapshot,
                onFollow = { request -> flow {
                    assertEquals(3uL, request.offset)
                    when (request.ref) {
                        firstRef -> {
                            started.complete(Unit)
                            resume.await()
                            throw ShellSessionNotRegistered()
                        }
                        secondRef -> {
                            secondStarted.complete(Unit)
                            try { awaitCancellation() } finally { secondReleased.complete(Unit) }
                        }
                        else -> error("Read did not pass a captured ref")
                    }
                } },
                onKill = { closeCalls++ },
            )
            try {
                val view = views.open(AgentId(1))
                val registry = requireNotNull(view.rootAgent.value).terminals
                val old = registry.terminals.first { firstRef in it }.getValue(firstRef)
                coroutineScope {
                    val read = async {
                        assertFailsWith<ShellSessionNotRegistered> { old.followOutput(3uL).collect {} }
                    }
                    started.await()
                    snapshot.value = listOf(firstSummary.copy(ref = secondRef))
                    val replacement = registry.terminals.first { secondRef in it }.getValue(secondRef)
                    assertEquals(TerminalLifecycle.Running, replacement.lifecycle.value)
                    old.kill()
                    resume.complete(Unit)
                    read.await()
                    assertFailsWith<ShellSessionNotRegistered> { old.followOutput(3uL).collect {} }
                    val next = launch { replacement.followOutput(3uL).collect {} }
                    secondStarted.await()
                    next.cancelAndJoin()
                    secondReleased.await()
                    assertEquals(0, closeCalls)
                }
                views.release(view)
            } finally {
                views.close()
            }
        }
    }

    test("closing a tab during its initial state read releases the pending local binding") {
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "getState") {
                        entered.complete(Unit)
                        try { awaitCancellation() } finally { released.complete(Unit) }
                    }
                    return delegate.call(call)
                }
            }
        }) {
            val index = services.global.spawnFixtureSession(home.toString())
            val opening = async { views.open(index) }
            entered.await()
            views.release(index)
            released.await()
            assertFailsWith<CancellationException> { opening.await() }
            assertEquals(index, services.global.getSessionCatalog(true).single().rootAgentId)
        }
    }

    test("revision-bound secret answer drafts submit through AskUserSnapshot and steer the Agent") {
        frontend {
            val sessionIndex = services.global.spawnFixtureSession(home.toString())
            val view = views.open(sessionIndex)
            val created = services.runtime.createAskUser(
                view.current().agentId,
                RequestUserInputArgs(
                    listOf(RequestUserInputQuestion("secret", "Secret", "Value?", isSecret = true)),
                ),
            )
            val questions = requireNotNull(view.rootAgent.value).requestUserInput
            val observed = questions.state.filterIsInstance<RequestUserInputState.Pending>().first()
            assertEquals(created.askId, observed.askId)
            assertTrue(observed.arguments.questions.single().isSecret)
            assertTrue(questions.updateFreeForm(observed.askId, "secret", "private answer"))
            val edited = assertIs<RequestUserInputState.Pending>(questions.state.value)
            questions.submit(observed.askId, observed.revision)
            assertEquals(edited, questions.state.value)
            questions.submit(edited.askId, edited.revision)
            view.current().snapshot.first { it == AgentStateSnapshot.AssistantFinal }
            view.current().running.first { !it }
            questions.state.first { it == RequestUserInputState.Idle }
            val answered = view.current().storage.getAskUsersAt(view.current().latestIndex.value).single()
            assertEquals(created.askId, answered.askId)
            assertEquals(listOf("user_note: private answer"), answered.answer?.response?.answers?.get("secret")?.answers)
        }
    }
}

internal class FrontendFixture(
    override val coroutineContext: kotlin.coroutines.CoroutineContext,
    val services: RpcServices,
    val views: RpcSessionViews,
    val global: RpcGlobalSettings,
    val home: Path,
    val failures: StateFlow<List<Throwable>>,
) : CoroutineScope {
    private val catalogScope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
    private val navigationApp = lazy {
        createApplicationViewModel(
            views, DefaultNewSessionViewModelFactory(views, views, global, this),
            { error("Fixture did not install a Settings editor.") },
            { error("Fixture did not install Login.") },
            { error("Fixture did not install a directory picker.") },
            NewSessionViewModelArguments(home.toString()),
            this,
            sessionGroups = io.github.stream29.kodex.cli.app.rpcApplicationSessionCatalog(
                services.global, RpcCatalogReads(catalogScope, services.global, global.environments),
                { id, name, environment, outcome -> views.openImmediate(id, name, environment, outcome) },
                services.agent::renameSession,
            ),
        )
    }
    val application: ApplicationViewModel get() = navigationApp.value
    fun releaseApplication() {
        if (navigationApp.isInitialized()) application.close()
        catalogScope.cancel()
    }

    suspend fun create(name: String = "Test Session"): RpcSessionView {
        val session = views.open(services.global.spawnFixtureSession(home.toString()))
        session.rename(name)
        session.name.first { it == name }
        return session
    }
}

internal suspend fun frontend(
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit = { answer() },
    decorate: (RpcClient) -> RpcClient = { it },
    login: OpenAiLoginClient = FixtureLoginClient(),
    onRequest: (ResponsesApiRequest) -> Unit = {},
    connectionAvailable: () -> Boolean = { true },
    responseReadElapsed: kotlin.time.Duration? = null,
    fixtureModels: List<ModelInfo> = listOf(ModelInfo(
        OpenAiModelId("test-model"), "Test Model", contextWindow = 100_000, maxContextWindow = 100_000,
    )),
    block: suspend FrontendFixture.() -> Unit,
) = withContext(Dispatchers.Default.limitedParallelism(1)) { withTimeout(40.seconds) {
    // Interaction commands and child observations share a serialized owner dispatcher,
    // matching the component contracts rather than racing initial emissions on Default.
    val root = Path(SystemTemporaryDirectory, "kodex-rpc-frontend-${Random.nextLong()}")
    SystemCoroutineFileSystem.createDirectories(root)
    val client = mockOpenAiClient {
        listModels { OpenAiResult.Success(ModelsResponse(fixtureModels)) }
        createResponse { request ->
            onRequest(request)
            val events = flow<ResponsesStreamEvent> { response() }
            responseReadElapsed?.let(events::withFixtureResponseReadTiming) ?: events
        }
    }
    try {
        withInMemoryBackendServices(
            root, Path(root, "codex"), Path(root, "agents"),
            defaults = defaultBackendSettings().let {
                it.copy(
                    sessionTitle = SessionTitleSettings(),
                    newSession = it.newSession.copy(providerConfig = (it.newSession.providerConfig as AgentProviderSelection.Responses).copy(model = OpenAiModelId("test-model"))),
                )
            },
            createClient = { client },
            createLoginClient = { login },
        ) { backend ->
            withInMemoryRpc(backend::register) { raw ->
                val services = RpcServices(decorate(RestoringRpcClient(raw)))
                val global = RpcGlobalSettings.open(services.global, this, 80)
                val failures = MutableStateFlow<List<Throwable>>(emptyList())
                val views = RpcSessionViews(this, services, MutableStateFlow(services.global.getModels()),
                    connectionAvailable = connectionAvailable,
                    reportUnhandledError = { error -> failures.update { it + error } })
                val fixture = FrontendFixture(coroutineContext, services, views, global, root, failures)
                try { fixture.block() }
                finally {
                    fixture.releaseApplication()
                    views.close()
                    global.close()
                    withContext(NonCancellable) { try { views.join() } finally { global.join() } }
                }
            }
        }
    } finally {
        removeTestDirectory(root)
    }
} }

internal suspend fun removeTestDirectory(path: Path) {
    val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) SystemCoroutineFileSystem.list(path).forEach { removeTestDirectory(it) }
    SystemCoroutineFileSystem.delete(path)
}

private class FixtureLoginClient : OpenAiLoginClient {
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String =
        URLBuilder("https://login.example.invalid/authorize").apply {
            parameters.append("state", request.state)
        }.buildString()
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> =
        OpenAiResult.Success(
            OpenAiSubscriptionTokens("opaque-test-id", "test-access", "test-refresh", "test-account"),
        )
    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> =
        error("Fresh test credentials should not refresh.")
}

internal suspend fun FlowCollector<ResponsesStreamEvent>.answer() {
    emit(ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Message(
        id = ResponseItemId("answer"), role = MessageRole.Assistant,
        content = listOf(ContentItem.OutputText("answer")),
    )))
    emit(ResponsesStreamEvent.Completed(Response(id = "response", endTurn = true)))
}

private fun openHttpTerminalTestViews(
    scope: CoroutineScope,
    terminals: StateFlow<List<EnvironmentTerminalSummary>>,
    onFollow: (BusinessParameters.TerminalFollow) -> Flow<EnvironmentTerminalOutputFrame> = { error("Unused follow") },
    onKill: suspend (EnvironmentTerminalRef) -> Unit = {},
    environments: StateFlow<List<EnvironmentDescriptor>> = MutableStateFlow(emptyList()),
): RpcSessionViews {
    val state = MutableStateFlow(AgentStateSnapshot.Empty)
    val head = MutableStateFlow(TimelineHead(RevertClock(1), 0))
    val initCommit = io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit(
        index = 0,
        commit = io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings(
            cwd = AgentCwd("env-1", "/work"),
            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("m"))),
        ),
    )
    val http = object : BusinessHttpClient {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <P, B, R> unary(
            route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
        ): R = when (route) {
            Kernel.reopenAgent -> io.github.stream29.kodex.rpc.models.AgentReopenReceipt(
                (parameters as io.github.stream29.kodex.rpc.contract.http.BusinessParameters.Agent).agentId, true,
            )
            Kernel.head -> head.value
            Kernel.stateAt -> state.value
            A.countCommitsIn -> {
                val query = body as io.github.stream29.kodex.rpc.contract.http.BusinessRequests.HistoryCount
                if (initCommit.commit.commitType in query.types && 0 in query.fromInclusive..query.toInclusive) 1 else 0
            }
            A.getFirstCommitsIn, A.getLastCommitsIn -> {
                val page = body as io.github.stream29.kodex.rpc.contract.http.BusinessRequests.HistoryPage
                if (initCommit.commit.commitType in page.types && 0 in page.fromInclusive..page.toInclusive) {
                    listOf(initCommit)
                } else {
                    emptyList()
                }
            }
            A.getWorkspace -> io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd("env-1", "/work")
            A.getSessionName -> io.github.stream29.kodex.rpc.contract.http.BusinessRequests.SessionName(null)
            G.isRootAgent -> true
            G.killEnvironmentTerminal -> onKill((parameters as BusinessParameters.Terminal).ref)
            else -> error("Unexpected unary ${route.id}")
        } as R

        @Suppress("UNCHECKED_CAST")
        override fun <P, B, R> snapshots(
            route: BusinessHttpRoute<P, B, R>, parameters: P, body: B,
        ): Flow<R> = when (route) {
            G.listEnvironmentTerminalsFlow -> terminals
            G.followEnvironmentTerminalOutput -> onFollow(parameters as BusinessParameters.TerminalFollow)
            Kernel.headChanges -> head
            Kernel.turnState -> flow<Any?> { emit(TurnState.NotActive); awaitCancellation() }
            Kernel.controlsSnapshot -> flow<Any?> { emit(ControlsSnapshot(0, emptyList())); awaitCancellation() }
            else -> flow<Any?> { awaitCancellation() }
        } as Flow<R>

        override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
        override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) = Unit
    }
    val preview = object : HttpAgentPreview {
        override suspend fun getState(agentId: AgentId) = state.value
        override fun getStateFlow(agentId: AgentId) = flow { emit(state.value); awaitCancellation() }
        override fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt): Flow<String> = emptyFlow()
    }
    val oauth = object : OAuthAttemptBusiness {
        override suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted = error("Unused")
        override suspend fun getOAuthAttempt(ref: AttemptRef): OAuthAttemptState = error("Unused")
        override fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
        override suspend fun releasePendingOAuthAttempt(ref: AttemptRef) = Unit
        override suspend fun cancelOAuthAttempt(ref: AttemptRef) = Unit
    }
    return openHttpSessionViews(
        scope,
        httpGlobalBusiness(http, oauth),
        httpAgentBusiness(http, preview),
        http,
        TurnErrorSubscription { _, onReady ->
            flow { onReady(); awaitCancellation() }
        },
        MutableStateFlow(emptyList()),
        { throw it },
        environments,
    )
}
