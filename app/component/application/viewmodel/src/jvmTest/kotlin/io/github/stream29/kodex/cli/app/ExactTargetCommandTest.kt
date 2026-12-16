package io.github.stream29.kodex.cli.app

import kotlinx.coroutines.flow.first
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelFactory
import io.github.stream29.kodex.app.test.RpcFrontendFixture
import io.github.stream29.kodex.app.test.readFixtureSessions
import io.github.stream29.kodex.app.test.withRpcFrontend
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem as Fs
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

/** Gates Application admission; the child, registry, JSON transport and backend are real. */
val exactTargetCommandTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("empty startup and repeated plus selection never allocate or reconstruct the singleton") {
        withCommandApplication {
            assertTrue(application.navigation.value.tabs.isEmpty())
            assertEquals(ApplicationTabSelection.NewSession, application.navigation.value.selection)
            repeat(3) { application.openNewSession() }
            assertSame(first, application.newSession)
            assertEquals(1, drafts.size)
            assertTrue(backend.services.global.readFixtureSessions().isEmpty())
            assertNull(application.submitNewSession(first.composer.state.value.revision))
            assertEquals(0, first.submissions)
        }
    }
    test("duplicate admission rejects while the draft still has to revalidate the accepted revision") {
        withCommandApplication {
            val gate = commandGate()
            first.beforeSubmit = gate::wait
            val old = input("old")
            val accepted = async(start = CoroutineStart.UNDISPATCHED) { application.submitNewSession(old) }
            gate.entered.await()
            application.openNewSession()
            val next = input("newer draft")
            assertNull(application.submitNewSession(next), "A new revision cannot queue behind an accepted submission.")
            assertEquals(1, first.submissions)
            gate.proceed.complete(Unit)
            assertNull(accepted.await(), "Mutation must reject the now-stale revision.")
            assertTrue(backend.services.global.readFixtureSessions().isEmpty())
            assertTrue(application.navigation.value.tabs.isEmpty())
            assertEquals("newer draft", first.composer.state.value.text)
            assertNotNull(application.submitNewSession(next))
            assertEquals(2, first.submissions)
        }
    }
    test("in-flight duplicates create once then a second valid draft creates another Session") {
        withCommandApplication {
            val gate = commandGate()
            first.beforeSubmit = gate::wait
            val revision = input(" \n first message \n ")
            val accepted = async(start = CoroutineStart.UNDISPATCHED) { application.submitNewSession(revision) }
            gate.entered.await()
            assertNull(application.submitNewSession(revision))
            assertEquals(1, first.submissions)
            gate.proceed.complete(Unit)
            val persisted = assertNotNull(accepted.await()).builtInSession()
            assertSame(persisted, application.navigation.value.selectedTab)
            assertEquals(listOf(persisted), application.navigation.value.builtInTabs)
            assertEquals("", first.composer.state.value.text)
            assertEquals(0, first.closes)
            val next = input("second")
            assertNull(application.submitNewSession(revision), "A delayed renderer callback cannot consume the next input.")
            assertEquals("second", first.composer.state.value.text)
            val second = assertNotNull(application.submitNewSession(next)).builtInSession()
            assertNotSame(persisted, second)
            assertEquals(listOf(persisted, second), application.navigation.value.builtInTabs)
            assertSame(second, application.navigation.value.selectedTab)
            assertEquals(2, backend.services.global.readFixtureSessions().size)
            assertSame(first, application.newSession)
            assertEquals(1, drafts.size)
        }
    }
    test("blank input never allocates and first submit trims like the Agent Composer") {
        withCommandApplication {
            assertNull(application.submitNewSession(input(" \n\t ")))
            assertEquals(0, first.submissions)
            assertTrue(backend.services.global.readFixtureSessions().isEmpty())
            val persisted = assertNotNull(application.submitNewSession(input(" \n original \t\n"))).builtInSession()
            assertEquals(listOf(ContentItem.InputText("original")), readFirstUserMessage(persisted.agentId).content)
            assertEquals("", first.composer.state.value.text)
            assertSame(persisted, application.navigation.value.selectedTab)
        }
    }
    test("late success submits the captured text but preserves the newer draft and its cwd") {
        withCommandApplication {
            val gate = commandGate()
            first.beforeAdmission = gate::wait
            val tmpDir = Fs.resolve(SystemTemporaryDirectory).toString()
            first.updateWorkingDirectory(tmpDir)
            val original = input("captured text")
            val renderer = async(start = CoroutineStart.UNDISPATCHED) { application.submitNewSession(original) }
            gate.entered.await()
            val later = input("later text")
            val persisted = assertNotNull(application.navigation.value.selectedTab)
            application.openNewSession()
            assertNull(application.submitNewSession(later))
            renderer.cancelAndJoin()
            gate.proceed.complete(Unit)
            application.newSessionSubmitting.first { !it }
            assertNull(application.navigation.value.selectedTab)
            assertEquals(tmpDir, persisted.agent.filterNotNull().first().settings.value.cwd.path)
            assertEquals("later text", first.composer.state.value.text)
            assertEquals(later, first.composer.state.value.revision)
            first.settings.first { it.cwd?.path == tmpDir }
            val message = readFirstUserMessage(persisted.agentId)
            assertEquals(listOf(ContentItem.InputText("captured text")), message.content)
            assertNull(application.submitNewSession(original))
            assertNotNull(application.submitNewSession(later))
            assertEquals("", first.composer.state.value.text)
            first.settings.first { it.cwd?.path == backend.root.toString() }
            assertEquals(2, application.navigation.value.tabs.size)
        }
    }
    test("renderer wait cancellation during accepted work still resets and publishes navigation") {
        withCommandApplication {
            val gate = commandGate()
            first.beforeSubmit = gate::wait
            val revision = input("owned by frontend")
            val chosenPath = Path(backend.root, "chosen")
            Fs.createDirectories(chosenPath)
            val chosen = Fs.resolve(chosenPath).toString()
            first.updateWorkingDirectory(chosen)
            first.settings.first { it.cwd?.path == chosen }
            assertFalse(application.newSessionSubmitting.value)
            val renderer = async(start = CoroutineStart.UNDISPATCHED) { application.submitNewSession(revision) }
            gate.entered.await()
            assertTrue(application.newSessionSubmitting.value)
            renderer.cancelAndJoin()
            assertFailsWith<CancellationException> { renderer.await() }
            assertTrue(application.newSessionSubmitting.value, "The owner's pending state outlives the renderer wait.")
            assertTrue(application.navigation.value.tabs.isEmpty())
            gate.proceed.complete(Unit)
            application.newSessionSubmitting.first { !it }
            val navigation = application.navigation.first { it.tabs.size == 1 }
            assertSame(navigation.builtInTabs.single(), navigation.selectedTab)
            assertEquals("", first.composer.state.value.text)
            first.settings.first { it.cwd?.path == backend.root.toString() }
            assertEquals(1, backend.services.global.readFixtureSessions().size)
            assertEquals(0, first.closes)
            assertTrue(reports.value.isEmpty())
        }
    }
    test("accepted submission survives renderer cancellation during local tab opening") {
        withCommandApplication {
            val gate = commandGate()
            beforeOpen = gate::wait
            val revision = input("accepted input")
            val renderer = async(start = CoroutineStart.UNDISPATCHED) { application.submitNewSession(revision) }
            gate.entered.await()
            renderer.cancelAndJoin()
            gate.proceed.complete(Unit)
            application.navigation.first { it.tabs.size == 1 }
            application.newSessionSubmitting.first { !it }
            assertEquals(1, first.submissions)
            assertEquals("", first.composer.state.value.text)
            assertTrue(reports.value.isEmpty())
        }
    }
    test("cancelled caller before admission does not submit") {
        withCommandApplication {
            val revision = input("untouched")
            val caller = launch(start = CoroutineStart.LAZY) { application.submitNewSession(revision) }
            caller.cancelAndJoin()
            assertEquals(0, first.submissions)
            assertTrue(backend.services.global.readFixtureSessions().isEmpty())
            assertEquals("untouched", first.composer.state.value.text)
        }
    }
    test("opening failure after allocation propagates unchanged without retry reset or navigation") {
        withCommandApplication {
            val popup = assertNotNull(application.openDeleteSessionPopup(AgentId(999)))
            val snapshot = application.navigation.value
            val failure = ChildOpeningFailure()
            failOpening = failure
            val revision = input("do not replay")
            val chosenPath = Path(backend.root, "failed-cwd")
            Fs.createDirectories(chosenPath)
            val chosen = Fs.resolve(chosenPath).toString()
            first.updateWorkingDirectory(chosen)
            assertSame(failure, runCatching { application.submitNewSession(revision) }.exceptionOrNull())
            assertSame(snapshot, application.navigation.value)
            assertSame(popup, application.popup.value)
            assertEquals("do not replay", first.composer.state.value.text)
            first.settings.first { it.cwd?.path == chosen }
            assertEquals(1, backend.services.global.readFixtureSessions().size)
            assertEquals(1, first.submissions)
            assertEquals(0, first.closes)
            assertTrue(reports.value.isEmpty(), "A live waiter owns propagation, not a second owner notification.")
            // Model the renderer's existing onOperationFailure outlet.
            report(failure)
            yield()
            assertEquals(listOf(failure), reports.value)
            assertEquals(1, first.submissions)
            assertEquals(1, backend.services.global.readFixtureSessions().size)
            failOpening = null
            val retried = assertNotNull(application.submitNewSession(revision)).builtInSession()
            assertEquals(retried.agentId, backend.services.global.readFixtureSessions().single().rootAgentId)
        }
    }
    test("first admission failure retains the selected root and draft until retry or tab close") {
        withCommandApplication {
            val failure = IllegalStateException("first admission unavailable")
            first.beforeAdmission = { throw failure }
            suspend fun assertAdmissionFailure(revision: Long) {
                val thrown = assertFailsWith<IllegalStateException> { application.submitNewSession(revision) }
                assertEquals(failure.message, thrown.message)
                // Deferred.await may recover the stack in a copy with the original as its cause.
                assertSame(failure, thrown.cause ?: thrown)
            }
            val revision = input("retry me")
            assertAdmissionFailure(revision)
            val created = assertNotNull(application.navigation.value.selectedTab)
            assertEquals("retry me", first.composer.state.value.text)
            application.openNewSession()
            val edited = input("edited retry")
            assertNull(application.submitNewSession(revision))
            assertAdmissionFailure(edited)
            assertSame(created, application.navigation.value.selectedTab)
            assertEquals(created.agentId, backend.services.global.readFixtureSessions().single().rootAgentId)
            first.updateWorkingDirectory(Fs.resolve(SystemTemporaryDirectory).toString())
            first.updateWorkingDirectory(backend.root.toString())
            assertAdmissionFailure(edited)
            val moved = assertNotNull(application.navigation.value.selectedTab)
            assertNotEquals(created.agentId, moved.agentId, "Changing cwd and back must detach the old root.")
            assertTrue(application.closeTab(moved))
            first.beforeAdmission = {}
            val replacement = assertNotNull(application.submitNewSession(edited)).builtInSession()
            assertNotEquals(moved.agentId, replacement.agentId)
            assertEquals(3, backend.services.global.readFixtureSessions().size)
            assertEquals(listOf(ContentItem.InputText("edited retry")), readFirstUserMessage(replacement.agentId).content)
        }
    }
    test("completion and reopen keep the exact subagent binding mounted and reject root sessions") {
        withCommandApplication {
            val root = openPersisted()
            root.agent.first { it != null }
            val child = addChild(root)
            assertSame(child, application.openAgent(child.agentId))
            val binding = assertNotNull(child.agent.value)
            val failure = IllegalStateException("command was unconfirmed")
            letChildMutation = { _, _ -> throw failure }
            assertSame(failure, assertFailsWith<IllegalStateException> {
                application.completeAgent(child, AgentCompletionOutcome.Failure)
            })
            assertSame(failure, assertFailsWith<IllegalStateException> { application.reopenAgent(child) })
            assertSame(child, application.navigation.value.selectedTab)
            assertSame(binding, child.agent.value)
            assertTrue(releasedChildren.isEmpty())

            val mutations = mutableListOf<Pair<AgentId, AgentCompletionOutcome?>>()
            letChildMutation = { id, outcome -> mutations += id to outcome }
            assertFalse(application.completeAgent(root, AgentCompletionOutcome.Success))
            assertFalse(application.reopenAgent(root))
            assertTrue(application.reopenAgent(child))
            assertSame(binding, child.agent.value)
            assertTrue(application.completeAgent(child, AgentCompletionOutcome.Failure))
            assertEquals(listOf(child.agentId to null, child.agentId to AgentCompletionOutcome.Failure), mutations)
            assertTrue(releasedChildren.isEmpty(), "Completing a subagent tab must not close its tab.")
            assertSame(child, application.navigation.value.selectedTab)
            assertSame(binding, child.agent.value)
            assertTrue(application.closeTab(child))
            assertEquals(listOf(child), releasedChildren)
            assertSame(root, application.navigation.value.selectedTab)
            assertFalse(application.reopenAgent(child))
        }
    }
    test("orphan async opening failure uses the unique owner error outlet exactly once") {
        withCommandApplication {
            val gate = commandGate()
            beforeOpen = gate::wait
            val failure = ChildOpeningFailure()
            failOpening = failure
            val revision = input("failure after caller leaves")
            val renderer = async(start = CoroutineStart.UNDISPATCHED) { application.submitNewSession(revision) }
            gate.entered.await() // backend has allocated, registry opening has not succeeded
            renderer.cancelAndJoin()
            assertTrue(reports.value.isEmpty())
            gate.proceed.complete(Unit)
            reports.first { it.isNotEmpty() }
            yield()
            assertEquals(1, reports.value.size)
            assertSame(failure, reports.value.single())
            assertTrue(application.navigation.value.tabs.isEmpty())
            assertEquals("failure after caller leaves", first.composer.state.value.text)
            assertEquals(1, backend.services.global.readFixtureSessions().size)
            assertEquals(1, first.submissions)
            // A failed command must not cancel the frontend command owner.
            application.openNewSession()
        }
    }
    test("queued select and close find a persisted target moved by removal") {
        withCommandApplication {
            val preceding = openPersisted()
            val target = openPersisted()
            val following = openPersisted()
            val blocker = blockCommands()
            val closing = async(start = CoroutineStart.UNDISPATCHED) { application.closeTab(preceding) }
            val selecting = async(start = CoroutineStart.UNDISPATCHED) { application.selectTab(target) }
            blocker.proceed()
            assertTrue(closing.await())
            assertTrue(selecting.await())
            assertEquals(listOf(target, following), application.navigation.value.builtInTabs)
            assertSame(target, application.navigation.value.selectedSession)
            assertEquals(ApplicationTabSelection.SelectedTab(0), application.navigation.value.selection)
        }
    }
    test("stale exact target never selects closes or renames the same-slot survivor") {
        withCommandApplication {
            val target = openPersisted()
            val survivor = openPersisted()
            val popup = application.openRenameSessionPopup(target)
            val blocker = blockCommands()
            val closing = async(start = CoroutineStart.UNDISPATCHED) { application.closeTab(target) }
            val selecting = async(start = CoroutineStart.UNDISPATCHED) { application.selectTab(target) }
            val closingAgain = async(start = CoroutineStart.UNDISPATCHED) { application.closeTab(target) }
            blocker.proceed()
            assertTrue(closing.await())
            assertFalse(selecting.await())
            assertFalse(closingAgain.await())
            assertSame(survivor, application.navigation.value.selectedSession)
            assertFailsWith<IllegalArgumentException> { application.openRenameSessionPopup(target) }
            assertFalse(popup.viewModel.isActive)
            assertEquals(ApplicationPopupState.Closed, application.popup.value)
        }
    }
    test("same name and index cannot admit an equality-equal foreign persisted handle") {
        withCommandApplication {
            val target = openPersisted()
            val other = openPersisted()
            target.rename("same-name")
            other.rename("same-name")
            val foreign = object : AgentTabViewModel by target {
                override fun equals(other: Any?): Boolean = other is AgentTabViewModel
                override fun hashCode(): Int = 0
            }
            assertTrue(foreign == target)
            assertFalse(application.selectTab(foreign))
            assertFalse(application.closeTab(foreign))
            assertFailsWith<IllegalArgumentException> { application.openRenameSessionPopup(foreign) }
            assertFailsWith<IllegalArgumentException> { application.openWorkingDirectoryPopup(foreign) }
            assertSame(other, application.navigation.value.selectedSession)
        }
    }
    test("ordinary queued selection still belongs to its caller and cancels without selecting") {
        withCommandApplication {
            val target = openPersisted()
            val selected = openPersisted()
            val blocker = blockCommands()
            val selecting = async(start = CoroutineStart.UNDISPATCHED) { application.selectTab(target) }
            assertFalse(selecting.isCompleted)
            selecting.cancelAndJoin()
            blocker.proceed()
            assertSame(selected, application.navigation.value.selectedSession)
        }
    }
    test("removed Session and its captured Agent cannot open cwd pickers") {
        withCommandApplication {
            val target = openPersisted()
            val agent = assertNotNull(target.agent.value)
            application.closeTab(target)
            assertFailsWith<IllegalArgumentException> { application.openWorkingDirectoryPopup(target) }
            assertFailsWith<IllegalArgumentException> { application.openWorkingDirectoryPopup(agent) }
        }
    }
    test("shutdown cancels and joins accepted work closes singleton and popup without Stop or notification") {
        withCommandApplication {
            val tab = openPersisted()
            val popup = application.openRenameSessionPopup(tab)
            val gate = commandGate()
            first.beforeSubmit = gate::wait
            val revision = input("cancel local orchestration on shutdown")
            val renderer = async(start = CoroutineStart.UNDISPATCHED) { application.submitNewSession(revision) }
            gate.entered.await()
            application.shutdown() // Must not wait for gate.proceed or deadlock on commandMutex.
            assertFailsWith<CancellationException> { renderer.await() }
            assertEquals(1, first.closes)
            assertEquals(ComposerLifecycle.Closed, first.composer.state.value.lifecycle)
            assertFalse(popup.viewModel.isActive)
            assertEquals(ApplicationPopupState.Closed, application.popup.value)
            assertEquals(PersistedSessionLifecycleState.Closed, tab.lifecycle.value)
            assertNull(tab.agent.value)
            assertEquals(tab.agentId, backend.services.global.readFixtureSessions().single().rootAgentId)
            assertTrue(reports.value.isEmpty())
            assertFailsWith<IllegalStateException> { application.submitNewSession(revision) }
            assertFailsWith<IllegalStateException> { application.openNewSession() }
            application.shutdown()
            assertEquals(1, first.closes)
        }
    }
    test("shutdown releases a created registry handle even when submission never published its tab") {
        withCommandApplication {
            val gate = commandGate()
            var opened: AgentTabViewModel? = null
            afterOpen = {
                opened = it
                gate.wait()
            }
            val revision = input("allocated but not appended")
            val renderer = async(start = CoroutineStart.UNDISPATCHED) { application.submitNewSession(revision) }
            gate.entered.await()
            renderer.cancelAndJoin()
            assertTrue(application.navigation.value.tabs.isEmpty())
            val handle = assertNotNull(opened)
            application.shutdown()
            assertNull(handle.agent.value)
            assertEquals(PersistedSessionLifecycleState.Closed, handle.lifecycle.value)
            assertEquals(ComposerLifecycle.Closed, first.composer.state.value.lifecycle)
            assertEquals(1, first.closes)
            assertTrue(application.navigation.value.tabs.isEmpty())
            assertEquals(1, backend.services.global.readFixtureSessions().size)
            assertTrue(reports.value.isEmpty())
            assertFalse(gate.proceed.isCompleted, "Cleanup cannot require the renderer's business gate.")
        }
    }
    test("frontend owner termination cancels orphan work and closes popup and singleton") {
        withCommandApplication {
            val tab = openPersisted()
            val popup = application.openRenameSessionPopup(tab)
            val gate = commandGate()
            first.beforeSubmit = gate::wait
            val revision = input("owner shutdown")
            val renderer = async(start = CoroutineStart.UNDISPATCHED) { application.submitNewSession(revision) }
            gate.entered.await()
            renderer.cancelAndJoin()
            frontendOwner.cancelAndJoin()
            assertEquals(1, first.closes)
            assertEquals(ComposerLifecycle.Closed, first.composer.state.value.lifecycle)
            assertFalse(popup.viewModel.isActive)
            assertEquals(listOf(tab), application.navigation.value.builtInTabs)
            assertTrue(reports.value.isEmpty())
            assertFailsWith<IllegalStateException> { application.openNewSession() }
        }
    }
}

private class CommandGate {
    val entered = CompletableDeferred<Unit>()
    val proceed = CompletableDeferred<Unit>()
    suspend fun wait() { entered.complete(Unit); proceed.await() }
}

/** Observation only: every successful submission still executes the real child/RPC path. */
private class ObservedDraft(private val delegate: NewSessionViewModel) : NewSessionViewModel by delegate {
    var submissions = 0
    var closes = 0
    var beforeSubmit: suspend () -> Unit = {}
    var beforeAdmission: suspend () -> Unit = {}
    override suspend fun submit(
        expectedRevision: Long,
        open: suspend (AgentId) -> AgentTabViewModel,
    ): AgentTabViewModel? {
        submissions++
        beforeSubmit()
        return delegate.submit(expectedRevision) { id -> open(id).also { beforeAdmission() } }
    }
    override fun close() { closes++; delegate.close() }
}

private class ChildOpeningFailure : IllegalStateException("persisted child opening failed")

private class CommandApplicationFixture(
    val backend: RpcFrontendFixture,
    scope: CoroutineScope,
) : CoroutineScope by scope {
    val frontendOwner = SupervisorJob(scope.coroutineContext[Job])
    val reports = MutableStateFlow<List<Throwable>>(emptyList())
    fun report(error: Throwable) { reports.update { it + error } }
    private val frontendScope = CoroutineScope(scope.coroutineContext + frontendOwner +
        CoroutineExceptionHandler { _, failure -> report(failure) })
    val drafts = mutableListOf<ObservedDraft>()
    private val gates = mutableListOf<CommandGate>()
    fun commandGate(): CommandGate = CommandGate().also { gates += it }
    fun unblockCleanup() { gates.forEach { it.proceed.complete(Unit) } }
    var failOpening: Throwable? = null
    var beforeOpen: suspend () -> Unit = {}
    var afterOpen: suspend (AgentTabViewModel) -> Unit = {}
    private val children = mutableMapOf<AgentId, ApplicationFixtureChild>()
    val releasedChildren = mutableListOf<ApplicationFixtureChild>()
    var letChildMutation: (AgentId, AgentCompletionOutcome?) -> Unit = { _, _ -> }
    fun addChild(root: AgentTabViewModel, parentId: AgentId = root.agentId): ApplicationFixtureChild {
        val id = AgentId(Int.MAX_VALUE - 1 - children.size)
        return ApplicationFixtureChild(root, id, parentId).also { children[id] = it }
    }
    private var releaseGate: CommandGate? = null
    private val registry = object : AgentTabRegistry by backend.sessions {
        override suspend fun openImmediate(agentId: AgentId): AgentTabViewModel {
            beforeOpen()
            failOpening?.let { throw it }
            return backend.sessions.openImmediate(agentId).also { afterOpen(it) }
        }
        override suspend fun openAgent(agentId: AgentId): AgentTabViewModel =
            children[agentId] ?: backend.sessions.openAgent(agentId)

        override suspend fun releaseAgent(target: AgentTabViewModel) {
            if (target !is ApplicationFixtureChild) return backend.sessions.releaseAgent(target)
            releaseGate?.wait()
            releasedChildren += target
        }

        override suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome) {
            if (agentId in children) letChildMutation(agentId, outcome) else backend.sessions.completeAgent(agentId, outcome)
        }

        override suspend fun reopenAgent(agentId: AgentId) {
            if (agentId in children) letChildMutation(agentId, null) else backend.sessions.reopenAgent(agentId)
        }
    }
    private val actualDrafts = DefaultNewSessionViewModelFactory(
        backend.views, registry, backend.global, frontendScope,
    )
    val application = ApplicationViewModelImpl(
        sessions = registry,
        newSessionFactory = NewSessionViewModelFactory { arguments ->
            ObservedDraft(actualDrafts.create(arguments)).also { drafts += it }
        },
        settingsFactory = SettingsViewModelFactory { error("These command gates do not open Settings.") },
        loginFactory = OpenAiLoginViewModelFactory { error("These command gates do not open Login.") },
        createDirectoryPicker = { error("These command gates do not open a directory picker.") },
        newSessionArguments = NewSessionViewModelArguments(backend.root.toString()),
        ownerScope = frontendScope,
    )
    val first: ObservedDraft get() = drafts.single()
    suspend fun input(text: String): Long {
        first.composer.update(text, text.length)
        return first.composer.state.value.revision
    }
    suspend fun openPersisted(): AgentTabViewModel =
        application.openSession(backend.services.global.spawnSession(SessionSpawnRequest(cwd = AgentCwd("test-daemon", backend.root.toString()))).let { (it as SessionSpawnResult.Created).rootAgentId })

    suspend fun readFirstUserMessage(agentId: AgentId): StableUserMessage = withTimeout(5.seconds) {
        val agent = backend.services.agent
        agent.observeHead(agentId).mapNotNull { head ->
            val query = AgentHistoryQuery.IndexPage(head, Span(0, head.headIndex), null)
            assertIs<AgentHistoryResult.IndexPage>(agent.history(agentId, query))
                .commits.firstNotNullOfOrNull { it.commit as? StableUserMessage }
        }.first()
    }

    suspend fun blockCommands(): CommandBlocker {
        // Opening a tab no longer holds the command mutex. Pause local disposal instead.
        val child = addChild(checkNotNull(application.navigation.value.selectedSession))
        application.openAgent(child.agentId)
        val gate = commandGate().also { releaseGate = it }
        val operation = async(start = CoroutineStart.UNDISPATCHED) { assertTrue(application.closeTab(child)) }
        gate.entered.await()
        return CommandBlocker(gate, operation) { releaseGate = null }
    }
}

internal suspend fun withOpenedFixtureGrandchild(
    block: suspend (ApplicationViewModel, AgentTabViewModel, ApplicationFixtureChild) -> Unit,
) = withCommandApplication {
    val root = openPersisted()
    root.agent.first { it != null }
    val parent = addChild(root)
    val grandchild = addChild(root, parent.agentId)
    application.openAgent(grandchild.agentId)
    block(application, root, grandchild)
}

private class CommandBlocker(
    private val gate: CommandGate,
    private val operation: Deferred<*>,
    private val finished: () -> Unit,
) {
    suspend fun proceed() { gate.proceed.complete(Unit); operation.await(); finished() }
}

private suspend fun withCommandApplication(block: suspend CommandApplicationFixture.() -> Unit) {
    withRpcFrontend {
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            val fixture = CommandApplicationFixture(this@withRpcFrontend, this)
            try { fixture.block() }
            finally {
                fixture.unblockCleanup()
                withContext(NonCancellable) {
                    fixture.application.shutdown()
                    fixture.frontendOwner.cancelAndJoin()
                }
            }
        }
    }
}
