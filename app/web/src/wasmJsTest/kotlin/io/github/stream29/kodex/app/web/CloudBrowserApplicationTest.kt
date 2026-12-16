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
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval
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
        "direct SSE interruptions preserve the Web workspace and draft through quiet periods and automatic recovery",
        testConfig = TestConfig.testScope(isEnabled = false),
    ) {
        val host = SubscriptionHost()
        val wire = installSubscriptionFixture()
        try {
            subscriptionViewport(host) { surface ->
                awaitFixture("mount HTTP workspace") { host.app != null || host.failure != null }
                host.failure?.let { throw it }
                val app = assertNotNull(host.app)
                val startup = listOf("G12", "G15", "G89", "G95", "G30", "G36")
                for (route in startup) assertEquals(1, subscriptionFixtureCount(wire, route), route)
                awaitFixture("subscribe to global turn errors before opening an agent") {
                    subscriptionFixtureCount(wire, "A54") == 1
                }
                val tab = withTimeout(10_000) { app.viewModel.openSession(AgentId(37)) }
                awaitFixture("attach the selected agent") { tab.agent.value != null }
                val agent = assertNotNull(tab.agent.value)
                val composer = agent.composer
                val draft = "Unsent draft during a direct SSE outage"
                val revision = composer.update(draft)
                val observed = startup + listOf("A54", "G87", "A50", "A51", "A52")
                awaitFixture("render the opened session with independent catalog and agent streams") {
                    fixtureEditor(surface)?.value == draft && agent.coreSync.value == AgentCoreSyncState.Ready &&
                        observed.all { subscriptionFixtureCount(wire, it) == 1 }
                }
                assertEquals(1, subscriptionFixtureCount(wire, "A67.open"))
                assertEquals(0, subscriptionFixtureCount(wire, "A67.core"))

                fun assertWorkspaceMounted() {
                    assertSame(app, host.app)
                    assertEquals(1, host.mounts)
                    assertEquals(0, host.unmounts)
                    assertSame(tab, app.viewModel.navigation.value.selectedTab)
                }
                fun assertDraftPreserved() {
                    assertSame(composer, tab.agent.value?.composer, "Active agent composer was detached")
                    assertEquals(draft, fixtureEditor(surface)?.value)
                    assertEquals(draft, composer.state.value.text)
                    assertEquals(revision, composer.state.value.revision)
                }

                // Each real-clock window exceeds the 45s idle deadline. Quiet streams get
                // only transport keepalives while the catalog and timeline deliver snapshots.
                val initialOpens = subscriptionFixtureCount(wire, "opens")
                repeat(2) {
                    observeFixtureFor(46_000) {
                        assertWorkspaceMounted()
                        assertDraftPreserved()
                        assertEquals(CliFixtureInitialKey, app.newLineKey.value)
                    }
                    assertEquals(initialOpens, subscriptionFixtureCount(wire, "opens"))
                    for (route in observed) assertEquals(1, subscriptionFixtureCount(wire, route), route)
                }

                // Lose every response body and reject at least four new requests. Agent
                // and global observers retry independently after the network change.
                disconnectSubscriptionFixture(wire)
                awaitFixture("enter Reconnecting without showing a reconnect toast after disconnect", 25_000) {
                    assertWorkspaceMounted()
                    assertDraftPreserved()
                    agent.coreSync.value == AgentCoreSyncState.Reconnecting
                }
                assertTrue(app.toasts.value.isEmpty(), "Recoverable stream disconnects must not show a toast: ${app.toasts.value}")
                awaitFixture("receive recovered preferences and resubscribe to turn errors", 35_000) {
                    assertWorkspaceMounted()
                    assertDraftPreserved()
                    app.newLineKey.value != CliFixtureInitialKey &&
                        app.toasts.value.isEmpty() &&
                        agent.coreSync.value == AgentCoreSyncState.Ready &&
                        observed.all { subscriptionFixtureCount(wire, it) > 1 }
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
                scene.await { scene.count("Refreshed child") == 2 && subscriptionFixtureCount(wire, "G121") > 0 }
                assertTrue(scene.has("Copy agent ID") && scene.has("Agent #38") && scene.has("Status: Open"))
                assertFalse(scene.has("Archive") || scene.has("Rename"))
                assertEquals(0, subscriptionFixtureCount(wire, "reopens"))
                assertEquals(1, subscriptionFixtureCount(wire, "G120.groups_only"))
                assertEquals(1, subscriptionFixtureCount(wire, "A67.open"))
                assertEquals(0, subscriptionFixtureCount(wire, "A67.core"))
                assertEquals(1, subscriptionFixtureCount(wire, "G87"))
                assertEquals(0, subscriptionFixtureCount(wire, "unexpected"), "No legacy catalog or other unexpected requests")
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

    test("incompatible backend business protocol requires a page reload even on resume") {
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
            assertNotNull(host.kotlinResumeHook).invoke()
            scene.await { scene.has("Reload Kodex Web") }
            assertFalse(scene.has("Retry"))
            assertEquals(1, host.probeCalls)
            assertTrue(host.lifecycle.isEmpty())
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
                assertNotNull(host.kotlinResumeHook).invoke()
                assertEquals(1, scene.count("Reload Kodex Web"))
                assertFalse(scene.has("Retry"))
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

private fun installSubscriptionFixture(): JsAny = installSubscriptionFixture(
    BusinessSseContentType, BusinessSseKeepalive, BusinessSseKeepaliveInterval.inWholeMilliseconds.toInt(),
)

@JsFun("""(contentType, keepalive, interval) => {
    const original = globalThis.fetch;
    const active = new Set();
    const state = {
        opens: 0, rejected: 0, unexpected: 0, faultUntil: 0,
        nonce: 1, reopens: 0, childName: null, newLineKey: 'enter'
    };
    const bytes = new TextEncoder();
    const cwd = { environmentId: 'fixture', path: '/fixture' };
    const settings = { contextSources: {}, newSession: {}, sessionTitle: {}, mcpServers: {} };
    const environments = [{
        environmentId: 'fixture', displayName: 'Fixture environment', osPlatform: 'Linux',
        hostname: 'fixture', capabilities: {}, status: 'Online', connectionGeneration: '1',
    }];
    const head = { revertClock: '0', headIndex: 0 };
    const lifecycle = { type: 'active' };
    const providerConfig = { providerId: 'fixture', model: 'fixture-model' };
    const selected = {
        agentId: 37, parentAgentId: null, rootAgentId: 37, name: 'Disconnect fixture session',
        cwd, providerConfig: { type: 'responses', ...providerConfig },
        running: false, completionStatus: null, updatedAt: null, online: true,
        hasPendingAsk: false, awaitingEvent: false, hasError: false,
    };
    const core = {
        state: { type: 'empty' },
        settings: { cwd, name: selected.name, runner: { type: 'responses', providerConfig } },
        settingsCommitIndex: 0, previousSettingsCwd: null, ask: null, pending: [],
        llmRequestMeta: null, latestResponseTpsSample: null, lastStreamInvalidatingIndex: null,
        lastCompactionIndex: null, activeTurnStart: null, updatedAt: null,
    };
    const initialWindow = {
        items: [], scannedRange: { firstInclusive: 0, lastInclusive: 0 },
        older: { type: 'exhausted' }, newer: { type: 'exhausted' },
        openBoundary: { openMessageIndex: null, sealedThrough: 0, openMessageSummary: null },
        targetResolution: null, subagentCreations: [], expandedGroups: [],
    };
    const routes = {
        'GET /api/settings/frontend/changes': ['G12', () => ({ newLineKey: state.newLineKey })],
        'GET /api/settings/backend/changes': ['G15', () => settings],
        'GET /api/providers/changes': ['G89', () => []],
        'GET /api/providers/catalogs/changes': ['G95', () => []],
        'GET /api/mcp/servers/changes': ['G30', () => []],
        'GET /api/environments/changes': ['G36', () => environments],
        'POST /api/environments/terminals/list/changes': ['G71', () => []],
        'GET /api/schedules/changes': ['G73', () => []],
        'GET /api/session-catalog/changes': ['G87', () => String(state.nonce)],
        'GET /api/agents/37/history/head/changes': ['A50', () => head],
        'GET /api/agents/37/turn/state/changes': ['A51', () => ({ type: 'not_active' })],
        'GET /api/agents/37/controls/changes': ['A52', () => ({ version: '0', commands: [] })],
        'GET /api/turn/errors': ['A54'], // Global live tap, no initial snapshot.
    };
    const publish = route => {
        for (const stream of active) if (stream.route === route) stream.snapshot();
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
        const subscription = routes[init.method + ' ' + target];
        if (subscription) {
            const [route, value] = subscription;
            state.opens++;
            if (state.faultUntil && (state.rejected < 4 || Date.now() < state.faultUntil)) {
                state.rejected++;
                throw new TypeError('Failed to fetch (net::ERR_NETWORK_CHANGED)');
            }
            state[route] = (state[route] ?? 0) + 1;
            const stream = { route };
            const abort = () => stream.close();
            const release = () => {
                if (!active.delete(stream)) return false;
                clearInterval(stream.timer);
                init.signal.removeEventListener('abort', abort);
                return true;
            };
            const body = new ReadableStream({
                start(controller) {
                    stream.close = error => {
                        if (!release()) return;
                        if (error) controller.error(error);
                        else controller.close();
                    };
                    active.add(stream);
                    init.signal.addEventListener('abort', abort, { once: true });
                    const send = text => controller.enqueue(bytes.encode(text));
                    stream.snapshot = () => send('event: snapshot\ndata: ' + JSON.stringify(value()) + '\n\n');
                    if (value) stream.snapshot();
                    if (route === 'G87' || route === 'A50') {
                        stream.timer = setInterval(() => {
                            if (route === 'G87') state.nonce++;
                            stream.snapshot();
                        }, 2000);
                    } else {
                        stream.timer = setInterval(() => send(keepalive), interval);
                    }
                },
                cancel() { release(); },
            });
            return new Response(body, { headers: { ...headers, 'Content-Type': contentType } });
        }
        const count = key => { state[key] = (state[key] ?? 0) + 1; };
        const query = () => {
            if (init.method !== 'POST') throw new Error('Expected POST ' + target);
            return JSON.parse(init.body);
        };
        switch (target) {
            case '/api/directories/validate': return json({ type: 'directory', path: '/fixture' });
            case '/api/providers':
            case '/api/acp/clients':
            case '/api/schedules':
            case '/api/environments/terminals/list': return json([]);
            case '/api/agents/37/snapshot': {
                const { type, window, atHead } = query();
                count('A67.' + type);
                if (type === 'open' && window.type === 'latest') return json({
                    type, head, core, window: initialWindow,
                    metadata: { selected, parent: null, selectedSessionLifecycle: lifecycle },
                });
                if (type === 'core' && atHead.revertClock === head.revertClock && atHead.headIndex === head.headIndex) {
                    return json({ type, head, core });
                }
                break;
            }
            case '/api/session-catalog/read': {
                const request = query();
                const type = request.type;
                count('G120.' + type);
                if (type === 'groups_only') return json({ type, groups: [] });
                if (type === 'view') return json({ type, groups: [], pages: [] });
                if (type === 'group_page') return json({
                    type, page: { environmentId: request.query.environmentId, entries: [], hiddenCount: 0 },
                });
                break;
            }
            case '/api/session-catalog/tabs': {
                const { agentIds } = query();
                if (agentIds.length !== 1 || agentIds[0] !== selected.agentId) break;
                count('G121');
                const { agentId, rootAgentId, parentAgentId, name, completionStatus, running, hasError } = selected;
                return json({ entries: [{
                    type: 'found', agentId, rootAgentId, parentAgentId, name, cwd, lifecycle,
                    completionStatus, running, hasError,
                }] });
            }
            case '/api/session-catalog/agents/37/subagents': {
                const request = query();
                if (Object.keys(request).some(key => key !== 'includeCompleted' && key !== 'idleLimit')) break;
                count('G106');
                const children = state.childName == null ? [] : [{
                    ...selected, agentId: 38, parentAgentId: 37, name: state.childName,
                    cwd: { environmentId: 'fixture-internal-child', path: '/fixture-child' },
                }];
                return json({ children, parent: null });
            }
            case '/api/frontend-errors': return json('admitted');
            case '/api/sessions/37/unarchive': state.reopens++; return json({ rootAgentId: 37, lifecycle: { type: 'active' }, changed: false });
            case '/api/agents/37/reopen': state.reopens++; return json({ agentId: 37, reopened: true });
        }
        state.unexpected++;
        throw new Error('Unexpected test request ' + target);
    };
    globalThis.fetch = fetch;
    state.restore = () => {
        for (const stream of active) stream.close();
        if (globalThis.fetch !== fetch) throw new Error('Fetch ownership changed');
        globalThis.fetch = original;
    };
    state.disconnect = () => {
        state.newLineKey = 'shift_enter';
        state.faultUntil = Date.now() + 6000;
        for (const stream of active) stream.close(new TypeError('Failed to fetch (net::ERR_NETWORK_CHANGED)'));
    };
    state.publish = () => {
        state.newLineKey = 'enter';
        publish('G12');
    };
    state.publishChild = name => {
        state.childName = name;
        state.nonce++;
        publish('G87');
    };
    return state;
}""")
private external fun installSubscriptionFixture(contentType: String, keepalive: String, interval: Int): JsAny

@JsFun("(state, counter) => state[counter] ?? 0")
private external fun subscriptionFixtureCount(state: JsAny, counter: String): Int

@JsFun("(state) => state.disconnect()")
private external fun disconnectSubscriptionFixture(state: JsAny)

@JsFun("(state) => state.publish()")
private external fun publishFixturePreferences(state: JsAny)

@JsFun("(state, name) => state.publishChild(name)")
private external fun publishFixtureChild(state: JsAny, name: String)

@JsFun("(state) => state.restore()")
private external fun restoreSubscriptionFixture(state: JsAny)
