package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import java.lang.reflect.Proxy
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.test.*

val sessionTabRegistryStateTest by testSuite {
    test("empty navigation selects New Session and rejects invalid indexes") {
        val empty = ApplicationNavigationState(emptyList(), ApplicationTabSelection.NewSession)
        assertNull(empty.selectedTab)
        for (index in listOf(-1, 0, 1)) {
            assertFailsWith<IllegalArgumentException> {
                ApplicationNavigationState(emptyList(), ApplicationTabSelection.SelectedTab(index))
            }
        }
    }

    test("a root-only rejection shares the child open and cannot dispose the other waiter") {
        fixture {
            val root = app.openSession(one)
            val source = root.page()
            gate = CompletableDeferred()
            val rejected = async { runCatching { app.openSession(two) }.exceptionOrNull() }
            val child = async { app.enterChild(source, two, origin) }
            bothWaiting.await()
            gate.complete(Unit)
            assertIs<IllegalArgumentException>(rejected.await())
            child.await()
            assertSame(handles[two], app.navigation.value.selectedTab)
            assertTrue(released.isEmpty())
            assertEquals(2, handles.size)
        }
    }

    test("a failed first open releases the unpublished handle without changing selection") {
        fixture {
            val before = app.navigation.value
            failure = IllegalStateException("disconnected")
            assertFailsWith<IllegalStateException> { app.openSession(one) }
            assertSame(before, app.navigation.value)
            assertEquals(listOf(one), released)
            assertTrue(handles.isEmpty())
        }
    }

    test("first missing restored selection closes silently and a stale event cannot close a replacement") {
        fixture {
            app.restoreTabs(app.navigation.value, listOf(one, two), one)
            val old = handles.getValue(one)
            assertTrue(old.activated)
            assertFalse(handles.getValue(two).activated)
            errors.emit(AgentTurnError(two, TurnError("2", "submit", "test", "inactive")))
            missing.emit(old)
            app.navigation.first { it.tabs.size == 1 }
            assertTrue(app.toastHost.toasts.value.isEmpty())
            val replacement = app.openSession(one)
            missing.emit(old)
            yield()
            assertSame(replacement, app.navigation.value.selectedTab)
        }
    }

    test("submission is nonqueueing, reports the first live error and survives an unmounted waiter") {
        fixture {
            val first = async { app.submitNewSession(0) }
            admitted.await()
            assertNull(app.submitNewSession(0))
            assertTrue(app.toastHost.toasts.first { it.isNotEmpty() }.single().message.contains("first failure"))
            first.cancelAndJoin()
            assertTrue(app.newSessionSubmitting.value)
            app.openNewSession()
            receipt.complete(Unit)
            app.newSessionSubmitting.first { !it }
            assertNull(app.navigation.value.selectedTab)
            assertEquals(1, app.navigation.value.tabs.size)
        }
    }

    test("dismiss login restores settings, while tab close, replacement and shutdown dispose both children") {
        fixture {
            val root = app.openSession(one)
            fun target() = SettingsPopupTarget.Session(root)
            val settings = checkNotNull(app.openSettings(target(), SettingsPage.CurrentSession))
            val login = app.openLogin(settings, OpenAiOAuthTarget.CreateNew())
            assertSame(root, login.owner)
            assertTrue(app.dismissPopup(login))
            assertSame(settings, app.popup.value)
            assertEquals(listOf("login"), closed)
            app.openLogin(settings, OpenAiOAuthTarget.CreateNew())
            val global = checkNotNull(app.openSettings(initialPage = SettingsPage.General))
            assertEquals(listOf("login", "login", "settings"), closed)
            assertTrue(app.dismissPopup(global))
            val owned = checkNotNull(app.openSettings(target(), SettingsPage.CurrentSession))
            app.openLogin(owned, OpenAiOAuthTarget.CreateNew())
            app.closeTab(root)
            assertEquals(ApplicationPopupState.Closed, app.popup.value)
            assertEquals(listOf("login", "settings"), closed.takeLast(2))
            val last = checkNotNull(app.openSettings(initialPage = SettingsPage.General))
            app.openLogin(last, OpenAiOAuthTarget.CreateNew())
            app.shutdown()
            assertEquals(8, closed.size)
            assertEquals(listOf("login", "settings"), closed.takeLast(2))
        }
    }

    test("return links survive a closed middle parent and prevent navigation into an ancestor") {
        fixture {
            val root = app.openSession(one)
            app.enterChild(root.page(), two, origin)
            val parent = handles.getValue(two)
            app.enterChild(parent.page(), three, origin)
            val child = handles.getValue(three)
            app.closeTab(parent)
            assertEquals(one, app.navigation.value.returnLinks[two])
            app.enterChild(child.page(), one, origin)
            assertSame(child, app.navigation.value.selectedTab)
            app.returnToParent(child.page())
            assertEquals(two, app.navigation.value.selectedTab?.agentId)
            app.returnToParent(handles.getValue(two).page())
            assertSame(root, app.navigation.value.selectedTab)
        }
    }

    test("resolving cannot manage a root; unknown or running children veto deletion without spinning the root") {
        fixture {
            val root = app.openSession(one)
            app.enterChild(root.page(), two, origin)
            val child = handles.getValue(two)
            assertFalse(app.canDeleteOpenRoot(one))
            publish(child, true)
            assertFalse(app.canDeleteOpenRoot(one))
            assertEquals(false, app.summaries.value[one]?.running)
            publish(child, false)
            assertTrue(app.canDeleteOpenRoot(one))
            app.closeTab(child)
            store.closeTab(root)
            store.openTab(root, AgentSummary(one))
            assertEquals(AgentTabRole.Resolving, app.summaries.value[one]?.role)
            assertNull(app.openDelete(one, root))
            assertFalse(app.archiveSession(root))
            assertFailsWith<IllegalArgumentException> { app.openRename(one, root) }
        }
    }

    test("closeOtherTabs closes non-anchor tabs, updates or preserves selection, and rejects missing or replaced anchors") {
        fixture {
            app.restoreTabs(app.navigation.value, listOf(one, two, three), one)
            val first = handles.getValue(one)
            val second = handles.getValue(two)
            val third = handles.getValue(three)

            assertTrue(app.closeOtherTabs(second))
            assertEquals(listOf(second), app.navigation.value.tabs)
            assertSame(second, app.navigation.value.selectedTab)
            assertEquals(listOf(one, three), released)
            assertEquals(listOf(first, third), shutdownHandles)
            assertEquals(0, second.shutdownCalls)

            val singleSnapshot = app.navigation.value
            assertFalse(app.closeOtherTabs(second))
            assertSame(singleSnapshot, app.navigation.value)

            assertFalse(app.closeOtherTabs(first))
            assertSame(singleSnapshot, app.navigation.value)

            val freshFirst = app.openSession(one)
            assertNotSame(first, freshFirst)
            assertEquals(listOf(second, freshFirst), app.navigation.value.tabs)
            val replacedSnapshot = app.navigation.value
            assertFalse(app.closeOtherTabs(first))
            assertSame(replacedSnapshot, app.navigation.value)

            app.openNewSession()
            assertEquals(ApplicationTabSelection.NewSession, app.navigation.value.selection)
            assertTrue(app.closeOtherTabs(freshFirst))
            assertEquals(listOf(freshFirst), app.navigation.value.tabs)
            assertEquals(ApplicationTabSelection.NewSession, app.navigation.value.selection)
        }
    }

    test("closeTabsToRight closes only strictly right tabs, preserves left or anchor selection, and rejects rightmost or stale anchors") {
        fixture {
            app.restoreTabs(app.navigation.value, listOf(one, two, three, four), four)
            val first = handles.getValue(one)
            val second = handles.getValue(two)
            val third = handles.getValue(three)
            val fourth = handles.getValue(four)

            assertTrue(app.closeTabsToRight(second))
            assertEquals(listOf(first, second), app.navigation.value.tabs)
            assertSame(second, app.navigation.value.selectedTab)
            assertEquals(listOf(three, four), released)
            assertEquals(listOf(third, fourth), shutdownHandles)
            assertEquals(0, first.shutdownCalls)
            assertEquals(0, second.shutdownCalls)

            val rightmostSnapshot = app.navigation.value
            assertFalse(app.closeTabsToRight(second))
            assertSame(rightmostSnapshot, app.navigation.value)

            assertFalse(app.closeTabsToRight(third))
            assertSame(rightmostSnapshot, app.navigation.value)

            assertTrue(app.selectTab(first))
            assertTrue(app.closeTabsToRight(first))
            assertEquals(listOf(first), app.navigation.value.tabs)
            assertSame(first, app.navigation.value.selectedTab)

            assertTrue(app.closeTab(first))
            app.restoreTabs(app.navigation.value, listOf(one, two), one)
            val freshFirst = handles.getValue(one)
            val freshSecond = handles.getValue(two)
            assertNotSame(first, freshFirst)
            val beforeStale = app.navigation.value
            assertFalse(app.closeTabsToRight(first))
            assertSame(beforeStale, app.navigation.value)

            app.openNewSession()
            assertTrue(app.closeTabsToRight(freshFirst))
            assertEquals(listOf(freshFirst), app.navigation.value.tabs)
            assertEquals(ApplicationTabSelection.NewSession, app.navigation.value.selection)
            assertEquals(1, freshSecond.shutdownCalls)
        }
    }

    test("closeAllTabs removes all tabs, returns to New Session, clears return links, and returns false when empty") {
        fixture {
            val emptyBefore = app.navigation.value
            assertFalse(app.closeAllTabs())
            assertSame(emptyBefore, app.navigation.value)

            val root = app.openSession(one)
            app.enterChild(root.page(), two, origin)
            val child = handles.getValue(two)
            app.enterChild(child.page(), three, origin)
            val grandChild = handles.getValue(three)
            assertEquals(mapOf(two to one, three to two), app.navigation.value.returnLinks)

            assertTrue(app.closeAllTabs())
            assertTrue(app.navigation.value.tabs.isEmpty())
            assertEquals(ApplicationTabSelection.NewSession, app.navigation.value.selection)
            assertTrue(app.navigation.value.returnLinks.isEmpty())
            assertEquals(listOf(one, two, three), released)
            assertEquals(listOf(root, child, grandChild), shutdownHandles)

            val emptyAfter = app.navigation.value
            assertFalse(app.closeAllTabs())
            assertSame(emptyAfter, app.navigation.value)
        }
    }

    test("batch close disposes popups owned by removed tabs while preserving surviving-tab and global popups") {
        fixture {
            app.restoreTabs(app.navigation.value, listOf(one, two, three), one)
            val root = handles.getValue(one)

            val survivingSettings = checkNotNull(app.openSettings(SettingsPopupTarget.Session(root), SettingsPage.CurrentSession))
            assertTrue(app.closeTabsToRight(root))
            assertSame(survivingSettings, app.popup.value)
            assertTrue(closed.isEmpty())

            app.enterChild(root.page(), two, origin)
            val reopenedSecond = handles.getValue(two)
            val loginOverSession = app.openLogin(survivingSettings, OpenAiOAuthTarget.CreateNew())
            assertSame(root, loginOverSession.owner)
            assertTrue(app.closeOtherTabs(reopenedSecond))
            assertEquals(ApplicationPopupState.Closed, app.popup.value)
            assertEquals(listOf("login", "settings"), closed)

            val globalSettings = checkNotNull(app.openSettings(initialPage = SettingsPage.General))
            val globalLogin = app.openLogin(globalSettings, OpenAiOAuthTarget.CreateNew())
            assertNull(globalLogin.owner)
            assertTrue(app.closeAllTabs())
            assertSame(globalLogin, app.popup.value)
            assertEquals(listOf("login", "settings"), closed)

            app.close()
            assertFailsWith<IllegalStateException> { app.closeOtherTabs(reopenedSecond) }
            assertFailsWith<IllegalStateException> { app.closeTabsToRight(reopenedSecond) }
            assertFailsWith<IllegalStateException> { app.closeAllTabs() }
        }
    }

    test("batch close finishes shutting down all removed handles and aggregates shutdown failures as suppressed") {
        fixture {
            app.restoreTabs(app.navigation.value, listOf(one, two, three, four), one)
            val first = handles.getValue(one)
            val second = handles.getValue(two)
            val third = handles.getValue(three)
            val fourth = handles.getValue(four)
            val firstFailure = IllegalStateException("shutdown two failed")
            val secondFailure = IllegalArgumentException("shutdown four failed")
            shutdownFailure = { handle ->
                when (handle) {
                    second -> firstFailure
                    fourth -> secondFailure
                    else -> null
                }
            }

            val thrown = assertFailsWith<IllegalStateException> {
                app.closeOtherTabs(first)
            }
            assertSame(firstFailure, thrown)
            assertEquals(listOf<Throwable>(secondFailure), thrown.suppressedExceptions)
            assertEquals(listOf(first), app.navigation.value.tabs)
            assertSame(first, app.navigation.value.selectedTab)
            assertEquals(listOf(second, third, fourth), shutdownHandles)
            assertEquals(0, first.shutdownCalls)
            assertEquals(1, second.shutdownCalls)
            assertEquals(1, third.shutdownCalls)
            assertEquals(1, fourth.shutdownCalls)
        }
    }
}

private val one = AgentId(1)
private val two = AgentId(2)
private val three = AgentId(3)
private val four = AgentId(4)
private val origin = ChildNavigationOrigin.MainHistory(0, HistoryRowKey(0, 0))

private fun AgentTabViewModel.page() = AgentPageActionTarget(this, checkNotNull(agent.value)) { true }

private inline fun <reified T : Any> stub(crossinline call: (String) -> Any?): T =
    T::class.java.cast(Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, args ->
        when (method.name) {
            "equals" -> proxy === args?.first()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> T::class.java.simpleName
            else -> call(method.name.substringBefore('-'))
        }
    })

private class Handle(
    override val agentId: AgentId,
    private val onShutdown: (Handle) -> Unit = {},
) : AgentTabViewModel {
    private val history = stub<AgentHistoryViewModel> { method ->
        check(method == "containsSubagent")
        true
    }
    override val agent = MutableStateFlow<AgentViewModel?>(stub<AgentViewModel> { method ->
        when (method) {
            "getLifecycle" -> MutableStateFlow(AgentLifecycleState.Open)
            "getHistory" -> history
            "getTurnState" -> MutableStateFlow(io.github.stream29.kodex.agentturn.contract.TurnState.NotActive)
            else -> error(method)
        }
    })
    override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
    override var activated = false
    var shutdownCalls = 0
    override fun activate() { activated = true }
    override fun close() { lifecycle.value = PersistedSessionLifecycleState.Closed }
    override suspend fun shutdown() {
        shutdownCalls++
        close()
        onShutdown(this)
    }
}

private suspend fun fixture(block: suspend Fixture.() -> Unit) = coroutineScope {
    val fixture = Fixture(this)
    try { withTimeout(5_000) { fixture.block() } } finally { fixture.app.shutdown() }
}

private class Fixture(scope: CoroutineScope) : AgentTabRegistry, CoroutineScope by scope {
    val store = createAgentSummaryStore()
    val handles = mutableMapOf<AgentId, Handle>()
    val released = mutableListOf<AgentId>()
    val shutdownHandles = mutableListOf<Handle>()
    var shutdownFailure: (Handle) -> Throwable? = { null }
    val missing = MutableSharedFlow<AgentTabViewModel>()
    override val initialNotFound = missing
    val errors = MutableSharedFlow<AgentTurnError>()
    val closed = mutableListOf<String>()
    var gate = CompletableDeferred(Unit)
    val bothWaiting = CompletableDeferred<Unit>()
    private var waiting = 0
    var failure: Exception? = null
    val admitted = CompletableDeferred<Unit>()
    val receipt = CompletableDeferred<Unit>()
    private val composer = stub<ComposerViewModel> { method ->
        check(method == "getState")
        MutableStateFlow(ComposerState(ComposerOwnerId("new"), "first"))
    }
    private val unusedDraftMethods = stub<NewSessionViewModel> { method ->
        when (method) {
            "getComposer" -> composer
            "refreshAcpClients", "detachFirstSubmit", "close" -> Unit
            else -> error(method)
        }
    }
    private val draft = object : NewSessionViewModel by unusedDraftMethods {
        override suspend fun submit(expectedRevision: Long, open: suspend (AgentId) -> AgentTabViewModel): AgentTabViewModel {
            val tab = open(one)
            errors.emit(AgentTurnError(one, TurnError("1", "submit", "test", "first failure")))
            admitted.complete(Unit)
            receipt.await()
            return tab
        }
    }
    val app = ApplicationViewModelImpl(
        this, NewSessionViewModelFactory { draft },
        SettingsViewModelFactory { stub<SettingsViewModel> { method -> check(method == "close"); closed.add("settings") } },
        OpenAiLoginViewModelFactory { stub<OpenAiLoginViewModel> { method -> check(method == "close"); closed.add("login") } },
        { _, _ -> error("unexpected picker") }, NewSessionViewModelArguments(), scope, store, turnErrors = errors,
    )

    fun publish(tab: Handle, running: Boolean?) {
        val parent = when (tab.agentId) { one -> null; two -> one; three -> two; else -> three }
        val row = AgentSummary(tab.agentId, one, Known(parent), running = running)
        store.beginRead().use { it.commit(listOf(row)) }
    }

    override suspend fun acquire(agentId: AgentId, activate: Boolean, retainOnInitialFailure: Boolean): Handle {
        val tab = handles.getOrPut(agentId) {
            Handle(agentId) { handle ->
                shutdownHandles += handle
                shutdownFailure(handle)?.let { throw it }
            }.also {
                store.openTab(it, AgentSummary(agentId))
                publish(it, if (agentId == one) false else null)
            }
        }
        if (activate) tab.activate()
        return tab
    }

    override suspend fun awaitReady(target: AgentTabViewModel, rootOnly: Boolean) {
        if (++waiting == 2) bothWaiting.complete(Unit)
        try { gate.await() } finally { waiting-- }
        failure?.let { throw it }
        require(!rootOnly || target.agentId == one)
    }

    override suspend fun release(target: AgentTabViewModel) {
        if (handles[target.agentId] !== target) return
        handles.remove(target.agentId)
        released += target.agentId
        store.closeTab(target)
        target.close()
    }
    override suspend fun shutdown() { handles.values.toList().forEach { release(it) } }
    override suspend fun renameAgent(agentId: AgentId, name: String) = error("unexpected rename")
    override suspend fun archiveSession(rootAgentId: AgentId) = error("unexpected archive")
    override suspend fun unarchiveSession(rootAgentId: AgentId) = error("unexpected unarchive")
    override suspend fun resumeAgent(agentId: AgentId) = error("unexpected resume")
    override suspend fun delete(rootAgentId: AgentId) = error("unexpected delete")
}
