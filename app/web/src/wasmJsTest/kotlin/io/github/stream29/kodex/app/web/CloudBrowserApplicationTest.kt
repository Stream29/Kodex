@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.window.ComposeViewport
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.application.contract.FrontendToast
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.ui.WithBrowserComponentRenderers
import io.github.stream29.kodex.cli.settings.SubmitKey
import io.github.stream29.kodex.app.ui.compose.BrowserSessionDisplay
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.cli.app.KodexApplication
import io.github.stream29.kodex.cli.app.httpFrontendServices
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.rpc.browser.CloudSessionStatus
import io.github.stream29.kodex.rpc.browser.withCloudBrowserBusinessClient
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.inMemoryClientLocalStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.Promise
import kotlinx.browser.document
import org.jetbrains.skiko.wasm.onWasmReady
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTextAreaElement
import kotlin.test.*

private val sceneLock = Mutex()

private const val TestBusinessProtocolVersion = "9.8.7"

internal val cloudBrowserApplicationTest by testSuite {
    test("online wakes a temporary startup failure without pressing Retry") {
        val host = HostFixture()
        host.probe.complete(Unit)
        host.connect.complete(Unit)
        host.nextProbeFailure = TemporaryBrowserSessionFailure(
            "GET /api/v1/auth/session: HTTP 503; requestId=proxy-1\nGateway unavailable",
        )
        hostScene(host) { scene ->
            scene.await { scene.has("Cloud Connection Unavailable") && host.onlineWakeups.subscriptionCount.value > 0 }
            assertTrue(scene.has("Retry"))
            assertEquals(1, host.probeCalls)
            host.onlineWakeups.emit(Unit)
            scene.await { scene.has("Test workspace") }
            assertEquals(2, host.probeCalls)
            assertEquals(0, host.onlineWakeups.subscriptionCount.value)
        }
    }

    test(
        "shared SSE interruptions preserve the Web workspace and draft through quiet periods and automatic recovery",
        testConfig = TestConfig.testScope(isEnabled = false),
    ) {
        val host = SubscriptionHost()
        val wire = installSubscriptionFixture()
        try {
            subscriptionViewport(host) { surface ->
                awaitFixture("mount HTTP workspace") { host.app != null || host.failure != null }
                host.failure?.let { throw it }
                val app = assertNotNull(host.app)
                val tab = withTimeout(10_000) { app.viewModel.openSession(AgentId(37)) }
                val agent = assertNotNull(tab.rootAgent.value)
                val composer = agent.composer
                val draft = "Unsent draft during a shared SSE outage"
                val revision = composer.update(draft)
                awaitFixture("render the opened session and register G12 and A54") {
                    fixtureEditor(surface)?.value == draft && subscriptionFixtureCount(wire, "quiet") == 1 &&
                        subscriptionFixtureCount(wire, "turnErrors") == 1
                }

                fun assertWorkspaceMounted() {
                    assertSame(app, host.app)
                    assertEquals(1, host.mounts)
                    assertEquals(0, host.unmounts)
                    assertSame(tab, app.viewModel.navigation.value.selectedSession)
                }
                fun assertDraftPreserved() {
                    assertSame(composer, tab.rootAgent.value?.composer, "Active agent composer was detached")
                    assertEquals(draft, fixtureEditor(surface)?.value)
                    assertEquals(draft, composer.state.value.text)
                    assertEquals(revision, composer.state.value.revision)
                }

                // Two real-clock windows exceed the old 45s per-subscription timeout.
                // The fixture sends sibling catalog frames but no heartbeat or preferences frame.
                repeat(2) {
                    observeFixtureFor(46_000) {
                        assertWorkspaceMounted()
                        assertDraftPreserved()
                    }
                    assertEquals(1, subscriptionFixtureCount(wire, "opens"))
                    assertEquals(1, subscriptionFixtureCount(wire, "quiet"))
                }

                // Lose the established body, then reject four consecutive physical G82 opens.
                // Agent and global observers can retry at different speeds after the tear.
                disconnectSubscriptionFixture(wire)
                awaitFixture("show the A54 reconnect warning after the shared G82 tear", 25_000) {
                    assertWorkspaceMounted()
                    assertDraftPreserved()
                    agent.coreSync.value == AgentCoreSyncState.Reconnecting &&
                        app.toasts.value.any {
                            "Reconnecting automatically" in it.message && "A54" in it.message &&
                                "G82" in it.message && "ERR_NETWORK_CHANGED" in it.message
                        }
                }
                assertFalse(app.toasts.value.any { it.message.contains("Business call failed", ignoreCase = true) })
                awaitFixture("receive recovered preferences and resubscribe to turn errors", 35_000) {
                    assertWorkspaceMounted()
                    assertDraftPreserved()
                    app.newLineKey.value != CliFixtureInitialKey &&
                        app.toasts.value.none { "Reconnecting automatically" in it.message } &&
                        agent.coreSync.value == AgentCoreSyncState.Ready &&
                        subscriptionFixtureCount(wire, "turnErrors") > 1
                }
                val recoveredKey = app.newLineKey.value
                assertTrue(app.toasts.value.none { it.message == "Backend updates resumed." })
                // The reconnect snapshot is not the only evidence: deliver a distinct live
                // frame after recovery through the newly registered quiet subscription.
                publishFixturePreferences(wire)
                awaitFixture("apply a live post-reconnect preferences frame") {
                    assertWorkspaceMounted()
                    app.newLineKey.value == CliFixtureInitialKey
                }
                assertNotEquals(CliFixtureInitialKey, recoveredKey)
                assertTrue(subscriptionFixtureCount(wire, "rejected") >= 4)
                assertEquals(0, subscriptionFixtureCount(wire, "unexpected"))
                assertDraftPreserved()
            }
        } finally {
            restoreSubscriptionFixture(wire)
        }
    }

    test("live G87 refresh updates the open Subagents menu without replaying a write") {
        val host = SubscriptionHost()
        val wire = installSubscriptionFixture()
        try {
            hostScene(host, width = 1100, height = 800, offscreenEditor = true) { scene ->
                scene.await { host.app != null || host.failure != null }
                host.failure?.let { throw it }
                val app = assertNotNull(host.app)
                app.viewModel.openSession(AgentId(37))
                if (app.sidebarSettings.state.value.activeRight != ToolWindowId.Subagents) {
                    app.sidebarSettings.toggle(ToolWindowId.Subagents)
                }
                publishFixtureChild(wire, "First child")
                scene.await { scene.has("First child") }
                scene.context("First child")
                scene.await { scene.has("Copy agent ID") && scene.has("Environment: Unknown") }
                assertFalse(scene.has("Actions") || scene.has("fixture-internal-child"))
                publishFixtureChild(wire, "Refreshed child")
                scene.await { scene.count("Refreshed child") == 2 }
                assertTrue(scene.has("Copy agent ID") && scene.has("Agent #38") && scene.has("Status: Open"))
                assertFalse(scene.has("Archive") || scene.has("Rename"))
                assertEquals(0, subscriptionFixtureCount(wire, "reopens"))
                assertEquals(0, subscriptionFixtureCount(wire, "legacyCatalogSubscriptions"))
            }
        } finally {
            restoreSubscriptionFixture(wire)
        }
    }

    test("browser host deduplicates sign-out, keeps it beyond Settings, and closes RPC before login handoff") {
        val host = HostFixture()
        var renderAccess by mutableStateOf(true)
        host.workspaceContent = { display ->
            UiText("Test workspace")
            val accessSession = display.takeIf { renderAccess }
            SideEffect { host.visibleSession = accessSession }
        }
        host.probe.complete(Unit)
        host.connect.complete(Unit)
        hostScene(host) { scene ->
            scene.await { host.visibleSession?.signOut != null }
            val first = assertNotNull(host.visibleSession?.signOut)
            assertEquals("Fixture browser label", host.visibleSession?.label)
            first.request()
            first.request() // Same callback before recomposition.
            scene.await { host.visibleSession?.signOut?.pending == true && host.logoutRequests.size == 1 }
            renderAccess = false
            scene.await { host.visibleSession == null }
            assertFalse(host.logoutRequests.single().isCancelled)
            host.logoutRequests.single().completeExceptionally(
                IllegalStateException("sign-out transport failed", IllegalArgumentException("simulated transport error")),
            )
            renderAccess = true
            scene.await { host.visibleSession?.signOut?.failure != null }
            val signOutDiagnostic = "IllegalStateException: sign-out transport failed\nCaused by: IllegalArgumentException: simulated transport error"
            assertEquals(signOutDiagnostic, host.visibleSession?.signOut?.failure)
            assertFalse(assertNotNull(host.visibleSession?.signOut).pending)
            assertEquals(listOf("open"), host.lifecycle)
            assertFalse(scene.has(signOutDiagnostic)) // Only the actual Settings Access renderer may show it.

            assertNotNull(host.visibleSession?.signOut).request()
            scene.await { host.visibleSession?.signOut?.pending == true && host.logoutRequests.size == 2 }
            assertNull(host.visibleSession?.signOut?.failure)
            renderAccess = false
            scene.await { host.visibleSession == null }
            host.logoutRequests.last().complete(Unit)
            scene.await { host.lifecycle.lastOrNull() == "login gate" && !scene.has("Test workspace") }
            assertEquals(listOf("open", "close", "login gate"), host.lifecycle)
            assertFalse(scene.has("Settings") || scene.has("Sign out") || scene.has("Connected"))

            host.authenticated = true
            renderAccess = true
            host.signIn.complete(Unit)
            scene.await { host.visibleSession?.signOut != null && scene.has("Test workspace") }
            assertFalse(assertNotNull(host.visibleSession?.signOut).pending)
            assertNull(host.visibleSession?.signOut?.failure)
        }
    }

    test("runtime warnings keep the workspace, and auth expiry closes it") {
        val host = HostFixture()
        host.probe.complete(Unit)
        host.connect.complete(Unit)
        hostScene(host) { scene ->
            scene.await { scene.has("Test workspace") }
            host.toasts.value = listOf(FrontendToast(7, "HTTP 429 BUSY; reconnecting", FrontendToastSeverity.Warning, false))
            scene.await { scene.has("HTTP 429 BUSY; reconnecting") && scene.has("Test workspace") }
            val toastBounds = scene.bounds("HTTP 429 BUSY; reconnecting")
            assertTrue(toastBounds.top >= 48f, "Toast must clear top workspace bar: $toastBounds")
            assertTrue(toastBounds.right <= 752f, "Toast must clear right tool rail and settings button: $toastBounds")
            scene.click("Dismiss")
            scene.await { !scene.has("HTTP 429 BUSY; reconnecting") }
            assertEquals(listOf("open"), host.lifecycle)
            // Even if session probing still says authenticated, a rejected workspace must not remount on its own.
            host.authenticationExpired.value = "[settings] HTTP 401 UNAUTHENTICATED requestId=fixture"
            scene.await { host.lifecycle.lastOrNull() == "login gate" }
            assertEquals(listOf("open", "close", "login gate"), host.lifecycle)
            assertContains(assertNotNull(host.signInReason), "401 UNAUTHENTICATED")
            scene.assertNoWorkspace()
        }
    }

    test("authenticated workspaces have browser sign-out and no connection chrome") {
        val host = HostFixture()
        hostScene(host) { scene ->
            scene.await { scene.has("Checking cloud session…") }
            scene.assertNoWorkspace()
            host.probe.complete(Unit)
            scene.await { scene.has("Connecting to the cloud backend…") }
            scene.assertNoWorkspace()
            host.connect.complete(Unit)
            scene.await { scene.has("Test workspace") && host.visibleSession != null }
            assertFalse(scene.has("Connected") || scene.has("Sign out") || scene.has("Kodex"))
            assertTrue(host.visibleSession?.signOut != null)
            assertEquals("Fixture browser label", host.visibleSession?.label)

            assertFalse(scene.has("Retry") || scene.has("Reconnect"))
        }
    }

    test("failure before workspace mounting keeps the separate unavailable page") {
        val host = HostFixture()
        hostScene(host) { scene ->
            host.probe.complete(Unit)
            scene.await { scene.has("Connecting to the cloud backend…") }
            host.connect.completeExceptionally(
                IllegalStateException("Fixture connection failure", IllegalArgumentException("Transport unavailable")),
            )
            val title = "Cloud Connection Unavailable"
            val diagnostic = "IllegalStateException: Fixture connection failure\nCaused by: IllegalArgumentException: Transport unavailable"
            scene.await { scene.has(title) && scene.has(diagnostic) }
            scene.assertNoWorkspace()
            assertTrue(scene.has("Retry"))
            assertFalse(scene.has("Dismiss"))
            assertFalse(scene.has("Reconnect"))
            assertTrue(host.lifecycle.isEmpty())
            host.connect = CompletableDeferred(Unit)
            scene.click("Retry")
            scene.await { scene.has("Test workspace") }
            assertEquals(listOf("open"), host.lifecycle)
        }
    }

    test("turn error toasts and local client store remain active inside the workspace") {
        val host = HostFixture()
        var capturedStore: ClientLocalStore? = null
        host.workspaceContent = { display ->
            val store = LocalClientLocalStore.current
            UiText("Test workspace")
            SideEffect {
                host.visibleSession = display
                capturedStore = store
            }
        }
        host.probe.complete(Unit)
        host.connect.complete(Unit)
        hostScene(host) { scene ->
            scene.await { scene.has("Test workspace") && capturedStore != null }
            assertNotNull(capturedStore)
            host.toasts.value = listOf(
                FrontendToast(11, "Agent #7: Turn execution failed", FrontendToastSeverity.Error, false),
            )
            scene.await { scene.has("Agent #7: Turn execution failed") && scene.has("Test workspace") }
            val toastBounds = scene.bounds("Agent #7: Turn execution failed")
            assertTrue(toastBounds.top >= 48f, "Error toast must clear top workspace bar: $toastBounds")
            assertTrue(toastBounds.right <= 752f, "Error toast must clear right tool rail: $toastBounds")
            scene.click("Dismiss")
            scene.await { !scene.has("Agent #7: Turn execution failed") }
            assertTrue(scene.has("Test workspace"))
            assertEquals(listOf("open"), host.lifecycle)
        }
    }

    test("incompatible backend business protocol blocks workspace mount until retry matches v0.15") {
        val host = HostFixture()
        host.protocol = "0.14.0"
        host.probe.complete(Unit)
        host.connect.complete(Unit)
        hostScene(host) { scene ->
            val title = "Cloud Connection Unavailable"
            val expected = "Cloud backend business protocol (0.14.0) is incompatible with this Web client ($TestBusinessProtocolVersion)."
            scene.await { scene.has(title) && scene.has(expected) }
            scene.assertNoWorkspace()
            assertTrue(host.lifecycle.isEmpty())

            host.protocol = TestBusinessProtocolVersion
            scene.click("Retry")
            scene.await { scene.has("Test workspace") }
            assertEquals(listOf("open"), host.lifecycle)
            assertTrue(host.sessionRevokedCalls >= 1)
        }
    }

    test("sign-out revokes display label immediately and completes persistence shutdown barrier before login gate") {
        val parentContext = currentCoroutineContext()
        val vmJob = SupervisorJob(parentContext[Job])
        val vmScope = CoroutineScope(parentContext + vmJob)
        val backing = inMemoryClientLocalStore()
        try {
            val readEntered = CompletableDeferred<Unit>()
            val readGate = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val store = InterceptingClientLocalStore(backing).apply {
                onGet = { _, namespace, key ->
                    if (namespace == DraftsStorageNamespace && key == NewSessionDraftKey) {
                        readEntered.complete(Unit)
                        withContext(NonCancellable) {
                            try {
                                readGate.await()
                            } finally {
                                events += "persistence-io-finished"
                            }
                        }
                    }
                }
                onClose = { events += "store-closed" }
            }
            val vm = FakeApplicationViewModel(vmScope)
            val host = HostFixture().apply {
                workspaceViewModel = vm
                onLifecycleEvent = { events += it }
                probe.complete(Unit)
                connect.complete(Unit)
            }
            try {
                hostScene(
                    host = host,
                    openLocalStore = { store },
                    registerPageFlush = { AutoCloseable { events += "listeners-removed" } },
                ) { scene ->
                    scene.await { host.visibleSession?.signOut != null }
                    readEntered.await()
                    assertEquals("Fixture browser label", host.visibleSession?.label)

                    assertNotNull(host.visibleSession?.signOut).request()
                    scene.await { host.logoutRequests.size == 1 && host.visibleSession?.label == null }
                    assertEquals(1, host.signOutStartedCalls)
                    assertNull(host.visibleSession?.label)

                    host.logoutRequests.single().complete(Unit)
                    scene.await { "listeners-removed" in events }
                    assertFalse("store-closed" in events)
                    assertFalse("login gate" in events)

                    readGate.complete(Unit)
                    scene.await { events.lastOrNull() == "login gate" }
                    assertEquals(
                        listOf("open", "listeners-removed", "persistence-io-finished", "store-closed", "close", "login gate"),
                        events,
                    )
                    assertEquals(1, store.closeCount)
                    assertTrue(host.sessionRevokedCalls >= 1)
                }
            } finally {
                vm.close()
            }
        } finally {
            backing.close()
            vmJob.cancelAndJoin()
        }
    }

    test("late logout receipt from a superseded workspace generation never closes or mutates the new workspace") {
        val host = HostFixture()
        host.probe.complete(Unit)
        host.connect.complete(Unit)
        hostScene(host) { scene ->
            scene.await { host.visibleSession?.signOut != null && scene.has("Test workspace") }
            assertNotNull(host.visibleSession?.signOut).request()
            scene.await { host.logoutRequests.size == 1 && host.visibleSession?.signOut?.pending == true }

            // Expire workspace #1 while logout request #1 is still in flight, then sign into workspace #2.
            host.authenticationExpired.value = "HTTP 401 expired before logout returned"
            scene.await { host.lifecycle.lastOrNull() == "login gate" }
            host.authenticationExpired.value = null
            host.authenticated = true
            host.signIn.complete(Unit)
            scene.await { host.lifecycle == listOf("open", "close", "login gate", "open") && scene.has("Test workspace") }
            assertEquals("Fixture browser label", host.visibleSession?.label)
            assertFalse(assertNotNull(host.visibleSession?.signOut).pending)

            // Resolve the stale logout request from workspace #1; workspace #2 must stay mounted and unaffected.
            host.logoutRequests.single().complete(Unit)
            repeat(5) {
                scene.await { true }
            }
            assertEquals(listOf("open", "close", "login gate", "open"), host.lifecycle)
            assertTrue(scene.has("Test workspace"))
            assertFalse(assertNotNull(host.visibleSession?.signOut).pending)
            assertNull(host.visibleSession?.signOut?.failure)
            assertEquals("Fixture browser label", host.visibleSession?.label)
        }
    }

    test("structured release mismatch and 426 protocol conflicts revoke session UI and block workspace mount") {
        for ((failure, expectedDiagnostic) in listOf(
            ReleaseMismatchSessionFailure("Newer release active on server") to
                "ReleaseMismatchSessionFailure: Newer release active on server",
            ProtocolConflictSessionFailure("HTTP 426 Upgrade Required") to
                "ProtocolConflictSessionFailure: HTTP 426 Upgrade Required",
        )) {
            val host = HostFixture()
            host.probe.complete(Unit)
            host.connect.complete(Unit)
            host.nextProbeFailure = failure
            hostScene(host) { scene ->
                scene.await { scene.has("Cloud Connection Unavailable") && scene.has(expectedDiagnostic) }
                scene.assertNoWorkspace()
                assertTrue(host.lifecycle.isEmpty())
                assertTrue(host.sessionRevokedCalls >= 1)
                assertNotNull(host.kotlinResumeHook)
            }
        }
    }

    test("BFCache workspace expiration runs persistence shutdown barrier before entering login gate") {
        val backing = inMemoryClientLocalStore()
        try {
            val events = mutableListOf<String>()
            val store = InterceptingClientLocalStore(backing).apply {
                onClose = { events += "store-closed" }
            }
            val host = HostFixture().apply {
                onLifecycleEvent = { events += it }
                probe.complete(Unit)
                connect.complete(Unit)
            }
            hostScene(host, openLocalStore = { store }) { scene ->
                scene.await { scene.has("Test workspace") && host.activeBfCacheExpire != null }
                assertNotNull(host.activeBfCacheExpire).invoke("BFCache 401 session revoked")
                scene.await { events.lastOrNull() == "login gate" }
                assertEquals(listOf("open", "store-closed", "close", "login gate"), events)
                assertContains(assertNotNull(host.signInReason), "BFCache 401 session revoked")
                assertEquals(1, store.closeCount)
            }
        } finally {
            backing.close()
        }
    }

    test("frameless 401 expiration runs full persistence shutdown barrier without any subsequent Compose frame") {
        val parentContext = currentCoroutineContext()
        val vmJob = SupervisorJob(parentContext[Job])
        val vmScope = CoroutineScope(parentContext + vmJob)
        val backing = inMemoryClientLocalStore()
        try {
            val events = mutableListOf<String>()
            val store = InterceptingClientLocalStore(backing).apply {
                onClose = { events += "store-closed" }
            }
            val vm = FakeApplicationViewModel(vmScope)
            val host = HostFixture().apply {
                workspaceViewModel = vm
                onLifecycleEvent = { events += it }
                probe.complete(Unit)
                connect.complete(Unit)
            }
            try {
                hostScene(
                    host = host,
                    openLocalStore = { store },
                    registerPageFlush = { AutoCloseable { events += "listeners-removed" } },
                ) { scene ->
                    scene.await { scene.has("Test workspace") && host.activeFlushPersistence != null }
                    // STOP rendering any Compose frames completely (simulating dead Unrecoverable GPU surface!).
                    host.authenticationExpired.value = "HTTP 401 UNAUTHENTICATED (frameless)"
                    withTimeout(10_000) {
                        while (events.lastOrNull() != "login gate") {
                            delay(10) // Zero scene.render() calls!
                        }
                    }
                    assertEquals(
                        listOf("open", "listeners-removed", "store-closed", "close", "login gate"),
                        events,
                    )
                    assertEquals(1, store.closeCount)
                    assertNull(host.activeFlushPersistence)
                }
            } finally {
                vm.close()
            }
        } finally {
            backing.close()
            vmJob.cancelAndJoin()
        }
    }

    test("terminal Unrecoverable during session handoff blocks late session receipt from mounting a zombie workspace") {
        val host = HostFixture()
        hostScene(host) { scene ->
            scene.await { scene.has("Checking cloud session…") }
            // Renderer turns Unrecoverable while async fetchSession() is still suspended.
            host.rendererUnrecoverable = true
            host.probe.complete(Unit)
            host.connect.complete(Unit)
            repeat(5) {
                scene.await { true }
            }
            assertTrue(host.lifecycle.isEmpty(), "Late session receipt after Unrecoverable must never open a zombie workspace.")
            scene.assertNoWorkspace()
        }
    }
}

private class HostFixture : CloudBrowserHost {
    override val onlineWakeups = MutableSharedFlow<Unit>()
    var nextProbeFailure: Throwable? = null
    var probeCalls = 0
    var signOutStartedCalls = 0
    var sessionRevokedCalls = 0
    var activeBfCacheExpire: ((String) -> Unit)? = null
    var activeFlushPersistence: ((Boolean) -> Promise<JsString>)? = null
    var rendererUnrecoverable: Boolean = false
    var kotlinResumeHook: (() -> Unit)? = null
    var workspaceViewModel: ApplicationViewModel? = null
    var onLifecycleEvent: ((String) -> Unit)? = null
    val probe = CompletableDeferred<Unit>()
    var connect = CompletableDeferred<Unit>()
    val signIn = CompletableDeferred<Unit>()
    val authenticationExpired = MutableStateFlow<String?>(null)
    val toasts = MutableStateFlow<List<FrontendToast>>(emptyList())
    var signInReason: String? = null
    var authenticated = true
    var protocol: String = TestBusinessProtocolVersion
    val lifecycle = mutableListOf<String>()
    val logoutRequests = mutableListOf<CompletableDeferred<Unit>>()
    var visibleSession: BrowserSessionDisplay? = null
    var workspaceContent: @Composable (BrowserSessionDisplay) -> Unit = { display ->
        UiText("Test workspace")
        SideEffect { visibleSession = display }
    }

    private fun record(event: String) {
        lifecycle += event
        onLifecycleEvent?.invoke(event)
    }

    override suspend fun fetchSession(): CloudSessionStatus {
        probe.await()
        probeCalls++
        nextProbeFailure?.let { nextProbeFailure = null; throw it }
        return CloudSessionStatus(authenticated, protocol, tokenLabel = "Fixture browser label")
    }
    override suspend fun withWorkspace(show: suspend (CloudWorkspace) -> Unit) {
        connect.await()
        record("open")
        try {
            show(CloudWorkspace(authenticationExpired, toasts, { id ->
                toasts.value = toasts.value.filterNot { it.id == id }
            }, viewModel = workspaceViewModel) { _, session -> workspaceContent(session) })
        }
        finally { record("close") }
    }
    override suspend fun signOut() {
        val pending = CompletableDeferred<Unit>()
        logoutRequests += pending
        pending.await()
        authenticated = false
    }
    override suspend fun waitForSignIn(reason: String?) {
        signInReason = reason
        record("login gate")
        signIn.await()
    }
    override fun onSignOutStarted() {
        signOutStartedCalls++
    }
    override fun onSessionRevoked() {
        sessionRevokedCalls++
    }
    override fun onWorkspaceActive(
        active: Boolean,
        onBfCacheExpire: ((String) -> Unit)?,
        onFlushPersistence: ((Boolean) -> Promise<JsString>)?,
    ) {
        activeBfCacheExpire = if (active) onBfCacheExpire else null
        activeFlushPersistence = if (active) onFlushPersistence else null
    }
    override fun isRendererUnrecoverable(): Boolean = rendererUnrecoverable
    override fun setKotlinResumeHook(onResume: (() -> Unit)?) {
        kotlinResumeHook = onResume
    }
}

private object OffscreenHostUiRenderer : UiRenderer {
    @Composable override fun UiTheme(content: @Composable () -> Unit) = content()
    @Composable override fun UiColumn(content: @Composable () -> Unit) { Column { content() } }
    @Composable override fun UiActions(content: @Composable () -> Unit) { Row { content() } }
    @Composable override fun UiText(text: String, role: UiTextRole, maximumLines: Int) { Text(text, maxLines = maximumLines) }
    @Composable override fun UiProse(text: String, role: UiTextRole) { Text(text) }
    @Composable override fun UiAction(
        label: String, onClick: () -> Unit, enabled: Boolean, autoFocus: Boolean, role: UiActionRole,
    ) { Button(onClick, enabled = enabled) { Text(label) } }
    @Composable override fun UiEditor(
        text: String, cursorOffset: Int, onChange: (String, Int) -> Long?,
        onSubmit: (String, Int) -> Unit, label: String, enabled: Boolean, readOnly: Boolean,
        autoFocus: Boolean, multiline: Boolean, maximumLines: Int, submitKey: SubmitKey, revision: Long?,
    ) { Text("Editor: $text") }
}

private suspend fun hostScene(
    host: CloudBrowserHost,
    width: Int = 800,
    height: Int = 600,
    offscreenEditor: Boolean = false,
    openLocalStore: () -> ClientLocalStore = ::openWebClientLocalStore,
    registerPageFlush: ((() -> Unit) -> AutoCloseable)? = ::registerBrowserPageFlush,
    test: suspend (HostScene) -> Unit,
) = withContext(Dispatchers.Default) {
    sceneLock.withLock {
        val ready = CompletableDeferred<Unit>()
        onWasmReady { ready.complete(Unit) }
        withTimeout(10_000) { ready.await() }
        val scene = ImageComposeScene(width, height, coroutineContext = Dispatchers.Unconfined)
        try {
            scene.setContent {
                WithBrowserComponentRenderers {
                    if (offscreenEditor) {
                        WithUiRenderer(OffscreenHostUiRenderer) {
                            MaterialTheme {
                                CloudBrowserApplication(
                                    host = host,
                                    protocolVersion = TestBusinessProtocolVersion,
                                    openLocalStore = openLocalStore,
                                    registerPageFlush = registerPageFlush,
                                )
                            }
                        }
                    } else {
                        MaterialTheme {
                            CloudBrowserApplication(
                                host = host,
                                protocolVersion = TestBusinessProtocolVersion,
                                openLocalStore = openLocalStore,
                                registerPageFlush = registerPageFlush,
                            )
                        }
                    }
                }
            }
            test(HostScene(scene))
        } finally { scene.close() }
    }
}

private class HostScene(private val scene: ImageComposeScene) {
    private var frame = 0L
    private fun nodes() = buildList {
        fun visit(node: androidx.compose.ui.semantics.SemanticsNode) {
            add(node)
            node.children.forEach(::visit)
        }
        scene.semanticsOwners.forEach { visit(it.unmergedRootSemanticsNode) }
    }
    private fun textNodes(label: String) = nodes().filter {
        it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
    }
    fun has(label: String) = textNodes(label).isNotEmpty()
    fun count(label: String) = textNodes(label).size
    fun bounds(label: String) = textNodes(label).single().boundsInWindow
    fun context(label: String) {
        val point = bounds(label).center
        scene.sendPointerEvent(PointerEventType.Press, point,
            buttons = PointerButtons(isSecondaryPressed = true), button = PointerButton.Secondary)
        scene.sendPointerEvent(PointerEventType.Release, point,
            buttons = PointerButtons(), button = PointerButton.Secondary)
    }
    fun click(label: String) {
        val action = textNodes(label).single().let { node ->
            generateSequence(node) { it.parent }.firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.action }
        }
        assertTrue(assertNotNull(action)())
    }
    fun assertNoWorkspace() {
        assertFalse(has("Test workspace") || has("Settings") || has("Sign out"))
    }
    suspend fun await(predicate: () -> Boolean) {
        withTimeout(10_000) {
            do {
                scene.render(++frame * 16_666_667L).close()
                delay(1)
            } while (!predicate())
        }
    }
}

private suspend fun awaitFixture(stage: String, timeoutMillis: Long = 10_000, predicate: () -> Boolean) {
    val completed = withTimeoutOrNull(timeoutMillis) {
        while (!predicate()) delay(20)
        true
    }
    assertEquals(true, completed, "Timed out: $stage")
}

private suspend fun observeFixtureFor(milliseconds: Long, check: () -> Unit) {
    val start = kotlin.time.TimeSource.Monotonic.markNow()
    do {
        check()
        delay(250)
    } while (start.elapsedNow().inWholeMilliseconds < milliseconds)
}

private suspend fun subscriptionViewport(host: SubscriptionHost, test: suspend (HTMLElement) -> Unit) =
    withContext(Dispatchers.Default) {
        sceneLock.withLock {
            val ready = CompletableDeferred<Unit>()
            onWasmReady { ready.complete(Unit) }
            withTimeout(10_000) { ready.await() }
            val surface = document.createElement("div") as HTMLElement
            surface.style.cssText = "position:fixed;left:0;top:0;width:1100px;height:800px"
            document.body!!.appendChild(surface)
            var mounted by mutableStateOf(true)
            try {
                ComposeViewport(surface) {
                    WithBrowserComponentRenderers {
                        MaterialTheme { if (mounted) CloudBrowserApplication(host, TestBusinessProtocolVersion) }
                    }
                }
                test(surface)
            } finally {
                withContext(NonCancellable) {
                    mounted = false
                    try {
                        awaitFixture("dispose the fixture workspace") { host.app == null && fixtureEditor(surface) == null }
                    } finally {
                        surface.remove()
                    }
                }
            }
        }
    }

private fun fixtureEditor(host: HTMLElement): HTMLTextAreaElement? = js("""{
    const find = root => {
        const editor = root.querySelector('textarea.kodex-browser-editor');
        if (editor) return editor;
        for (const element of root.querySelectorAll('*')) {
            if (element.shadowRoot) {
                const nested = find(element.shadowRoot);
                if (nested) return nested;
            }
        }
        return null;
    };
    return find(host);
}""")

private val CliFixtureInitialKey = NewLineKey.Enter

private class SubscriptionHost : CloudBrowserHost {
    var app: KodexApplication? = null
    var failure: Throwable? = null
    var mounts = 0
    var unmounts = 0

    override suspend fun fetchSession() = CloudSessionStatus(authenticated = true, businessProtocol = TestBusinessProtocolVersion)
    override suspend fun withWorkspace(show: suspend (CloudWorkspace) -> Unit) {
        try {
            withCloudBrowserBusinessClient(TestBusinessProtocolVersion) { http ->
                withFrontendApplication(httpFrontendServices(http)) { application ->
                    mounts++
                    app = application
                    try {
                        show(CloudWorkspace(
                            application.authenticationExpired,
                            application.toasts, application::dismissToast,
                    ) { capabilities, session ->
                        DisposableEffect(Unit) { onDispose { unmounts++ } }
                        ComposeApplicationScreen(
                                application.viewModel, application.newLineKey, application.sidebarSettings,
                                application.reportUnhandledError, openExternalUrl = { false },
                                capabilities = capabilities, browserSession = session,
                            )
                        })
                    } finally {
                        app = null
                    }
                }
            }
        } catch (error: Throwable) {
            failure = error
            throw error
        }
    }
    override suspend fun signOut(): Unit = error("Unexpected sign-out")
    override suspend fun waitForSignIn(reason: String?): Unit = error("Unexpected login handoff: $reason")
}

@JsFun("""() => {
    const original = globalThis.fetch;
    const path = '/api/subscriptions/streams';
    const ref = 'AAAAAAAAAAAAAAAAAAAAAA';
    const state = {
        opens: 0, quiet: 0, turnErrors: 0, rejected: 0, unexpected: 0, fault: false, faultUntil: 0,
        generation: null, nonce: 1, reopens: 0, legacyCatalogSubscriptions: 0, childName: null
    };
    const bytes = new TextEncoder();
    const cwd = { environmentId: 'fixture', path: '/fixture' };
    const settings = { contextSources: {}, newSession: {}, sessionTitle: {}, mcpServers: {} };
    const environments = [{
        environmentId: 'fixture', displayName: 'Fixture environment', osPlatform: 'Linux',
        hostname: 'fixture', capabilities: {}, status: 'Online', connectionGeneration: '1',
    }];
    const commit = {
        index: 0, commit: {
            type: 'settings', cwd, name: 'Disconnect fixture session',
            runner: { type: 'responses', providerConfig: { providerId: 'fixture', model: 'fixture-model' } },
        },
    };
    const preferences = () => ({ newLineKey: state.fault ? 'shift_enter' : 'enter' });
    const snapshots = {
        G12: preferences, G15: () => settings, G87: () => String(state.nonce),
        G30: () => [], G36: () => environments, G39: () => '0', G71: () => [], G73: () => [], G89: () => [], G95: () => [],
        A50: () => ({ revertClock: '0', headIndex: 0 }),
        A51: () => ({ type: 'not_active' }), A52: () => ({ version: '0', commands: [] }),
    };
    const packet = (g, value) => g.controller.enqueue(bytes.encode('event: snapshot\ndata: ' + JSON.stringify(value) + '\n\n'));
    const emit = (g, subId, value) => packet(g, { type: 'snapshot', subId, value });
    const register = (g, items) => {
        for (const { subId, target } of items) {
            const route = target.routeId;
            g.subs.set(subId, route);
            if (route === 'A54') {
                state.turnErrors++;
                continue; // Live error tap: deliberately no initial value.
            }
            if (route === 'G12') state.quiet++;
            if (route === 'G39') state.legacyCatalogSubscriptions++;
            if (!Object.hasOwn(snapshots, route)) {
                state.unexpected++;
                throw new Error('Unexpected subscription ' + route);
            }
            emit(g, subId, snapshots[route]());
        }
    };
    const close = (g, error) => {
        if (g.closed) return;
        g.closed = true;
        clearInterval(g.timer);
        if (error) g.controller.error(error);
        else g.controller.close();
    };
    const fetch = async (input, init) => {
        const url = new URL(input instanceof Request ? input.url : input, location.origin);
        if (url.origin !== location.origin) throw new Error('Unexpected external fixture request');
        if (!url.pathname.startsWith('/api/')) return original.call(globalThis, input, init);
        const target = url.pathname;
        const headers = { 'X-Request-ID': new Headers(init.headers).get('x-request-id') };
        const json = value => new Response(JSON.stringify(value), {
            headers: { ...headers, 'Content-Type': 'application/json' },
        });
        const empty = () => new Response(null, { status: 204, headers });
        if (target === path) {
            state.opens++;
            if (state.fault && (state.rejected < 4 || Date.now() < state.faultUntil)) {
                state.rejected++;
                throw new TypeError('Failed to fetch (net::ERR_NETWORK_CHANGED)');
            }
            const g = { subs: new Map(), closed: false };
            state.generation = g;
            const stream = new ReadableStream({
                start(controller) {
                    g.controller = controller;
                    packet(g, { type: 'opened', streamRef: ref });
                    register(g, JSON.parse(init.body).subscriptions);
                },
            });
            g.timer = setInterval(() => {
                for (const [id, route] of g.subs) {
                    if (route === 'G87') emit(g, id, String(++state.nonce));
                    if (route === 'A50') emit(g, id, snapshots.A50());
                }
            }, 2000);
            init.signal.addEventListener('abort', () => close(g), { once: true });
            return new Response(stream, { headers: { ...headers, 'Content-Type': 'text/event-stream' } });
        }
        if (target === path + '/' + ref + '/update') {
            const g = state.generation;
            const { subscribe, unsubscribe } = JSON.parse(init.body);
            if (!g.closed) {
                for (const id of unsubscribe ?? []) g.subs.delete(id);
                register(g, subscribe ?? []);
            }
            return empty();
        }
        switch (target) {
            case '/api/settings/backend': return json(settings);
            case '/api/settings/frontend': return json({ newLineKey: 'enter' });
            case '/api/directories/validate': return json({ type: 'directory', path: '/fixture' });
            case '/api/environments': return json(environments);
            case '/api/providers':
            case '/api/providers/catalogs':
            case '/api/mcp/servers':
            case '/api/acp/clients':
            case '/api/schedules':
            case '/api/session-catalog/groups':
            case '/api/environments/terminals/list':
            case '/api/agents/37/history/first': return json([]);
            case '/api/agents/37/is-root': return json(true);
            case '/api/agents/37/session-name': return json({ name: 'Disconnect fixture session' });
            case '/api/session-catalog/agents/37/subagents': {
                const query = JSON.parse(init.body ?? '{}');
                const children = query.metadataOnly || state.childName == null ? [] : [{
                    agentId: 38, parentAgentId: 37, rootAgentId: 37, name: state.childName,
                    cwd: { environmentId: 'fixture-internal-child', path: '/fixture-child' },
                    providerConfig: { type: 'responses', providerId: 'fixture', model: 'fixture-model' },
                    running: false, completionStatus: null, updatedAt: null, online: true,
                    hasPendingAsk: false, awaitingEvent: false, hasError: false,
                }];
                return json({ children, parent: null, selectedSessionLifecycle: { type: 'active' } });
            }
            case '/api/frontend-errors': return json('admitted');
            case '/api/sessions/37/unarchive': state.reopens++; return json({ rootAgentId: 37, lifecycle: { type: 'active' }, changed: false });
            case '/api/agents/37/reopen': state.reopens++; return json({ agentId: 37, reopened: true });
            case '/api/agents/37/workspace': return json(cwd);
            case '/api/agents/37/history/state': return json({ type: 'empty' });
            case '/api/agents/37/history/count': return json(0);
            case '/api/agents/37/history/last': return json(JSON.parse(init.body).types.includes('settings_snapshot') ? [commit] : []);
            default:
                state.unexpected++;
                throw new Error('Unexpected test request ' + target);
        }
    };
    globalThis.fetch = fetch;
    state.restore = () => {
        if (state.generation) close(state.generation);
        if (globalThis.fetch !== fetch) throw new Error('Fetch ownership changed');
        globalThis.fetch = original;
    };
    state.disconnect = () => {
        state.fault = true;
        state.faultUntil = Date.now() + 6000;
        close(state.generation, new TypeError('Failed to fetch (net::ERR_NETWORK_CHANGED)'));
    };
    state.publish = () => {
        const g = state.generation;
        for (const [id, route] of g.subs) if (route === 'G12') emit(g, id, { newLineKey: 'enter' });
    };
    state.publishChild = name => {
        state.childName = name;
        const g = state.generation;
        if (g && !g.closed) {
            const nonce = String(++state.nonce);
            for (const [id, route] of g.subs) if (route === 'G87') emit(g, id, nonce);
        }
    };
    return state;
}""")
private external fun installSubscriptionFixture(): JsAny

@JsFun("(state, counter) => state[counter]")
private external fun subscriptionFixtureCount(state: JsAny, counter: String): Int

@JsFun("(state) => state.disconnect()")
private external fun disconnectSubscriptionFixture(state: JsAny)

@JsFun("(state) => state.publish()")
private external fun publishFixturePreferences(state: JsAny)

@JsFun("(state, name) => state.publishChild(name)")
private external fun publishFixtureChild(state: JsAny, name: String)

@JsFun("(state) => state.restore()")
private external fun restoreSubscriptionFixture(state: JsAny)
