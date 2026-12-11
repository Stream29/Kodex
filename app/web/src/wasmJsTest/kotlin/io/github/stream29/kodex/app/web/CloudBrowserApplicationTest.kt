@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.web

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.application.contract.FrontendToast
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.ui.WithBrowserComponentRenderers
import io.github.stream29.kodex.app.ui.compose.BrowserSessionDisplay
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.rpc.browser.CloudSessionStatus
import io.github.stream29.kodex.rpc.local.BackendConnectionState
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.wasm.onWasmReady
import kotlin.test.*

private val sceneLock = Mutex()

internal val cloudBrowserApplicationTest by testSuite {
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

    for (desktop in listOf(false, true)) {
        test("runtime warnings keep the workspace, and auth expiry closes it, desktop=$desktop") {
            val host = HostFixture(desktop)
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
                if (desktop) {
                    scene.await { scene.has("Desktop Host Connection Unavailable") }
                    assertTrue(scene.has("Authentication expired. Sign in again.\n[settings] HTTP 401 UNAUTHENTICATED requestId=fixture"))
                    assertEquals(listOf("open", "close"), host.lifecycle)
                } else {
                    scene.await { host.lifecycle.lastOrNull() == "login gate" }
                    assertEquals(listOf("open", "close", "login gate"), host.lifecycle)
                    assertContains(assertNotNull(host.signInReason), "401 UNAUTHENTICATED")
                }
                scene.assertNoWorkspace()
            }
        }

        test("connected and failed workspaces keep host-specific recovery and no Connected chrome, desktop=$desktop") {
            val host = HostFixture(desktop)
            hostScene(host) { scene ->
                scene.await { scene.has("Checking cloud session…") }
                scene.assertNoWorkspace()
                host.probe.complete(Unit)
                scene.await { scene.has("Connecting to the cloud backend…") }
                scene.assertNoWorkspace()
                host.connect.complete(Unit)
                scene.await { scene.has("Test workspace") && host.visibleSession != null }
                assertFalse(scene.has("Connected") || scene.has("Sign out") || scene.has("Kodex"))
                assertEquals(!desktop, host.visibleSession?.signOut != null)
                assertEquals(if (desktop) "Fixture host label" else "Fixture browser label", host.visibleSession?.label)

                host.reason.value = "Simulated disconnection"
                host.connection.value = BackendConnectionState.Failed
                scene.await { scene.has("Simulated disconnection") && scene.has("网络已断开，点击刷新") }
                assertTrue(scene.has("Test workspace"))
                assertFalse(scene.has("Cloud Connection Unavailable") || scene.has("Desktop Host Connection Unavailable"))
                if (desktop) {
                    assertFalse(scene.has("刷新页面"))
                    scene.click("Reconnect")
                    scene.await { host.lifecycle == listOf("open", "close", "open") }
                    host.connection.value = BackendConnectionState.Connected
                    scene.await { scene.has("Test workspace") && !scene.has("Reconnect") }
                } else {
                    assertFalse(scene.has("Reconnect"))
                    scene.click("刷新页面")
                    assertEquals(1, host.reloads)
                    assertEquals(listOf("open"), host.lifecycle)
                }
            }
        }

        test("failure before workspace mounting keeps the separate unavailable page, desktop=$desktop") {
            val host = HostFixture(desktop)
            hostScene(host) { scene ->
                host.probe.complete(Unit)
                scene.await { scene.has("Connecting to the cloud backend…") }
                host.connect.completeExceptionally(
                    IllegalStateException("Fixture connection failure", IllegalArgumentException("Transport unavailable")),
                )
                val title = if (desktop) "Desktop Host Connection Unavailable" else "Cloud Connection Unavailable"
                val diagnostic = "IllegalStateException: Fixture connection failure\nCaused by: IllegalArgumentException: Transport unavailable"
                scene.await { scene.has(title) && scene.has(diagnostic) }
                scene.assertNoWorkspace()
                assertTrue(scene.has("Retry"))
                assertEquals(!desktop, scene.has("刷新页面"))
                assertFalse(scene.has("Reconnect"))
                assertTrue(host.lifecycle.isEmpty())
                host.connect = CompletableDeferred(Unit)
                scene.click("Retry")
                scene.await { scene.has("Test workspace") }
                assertEquals(listOf("open"), host.lifecycle)
            }
        }

        test("turn error toasts and local client store remain active inside the workspace, desktop=$desktop") {
            val host = HostFixture(desktop)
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

        test("incompatible backend business protocol blocks workspace mount until retry matches v0.15, desktop=$desktop") {
            val host = HostFixture(desktop)
            host.protocol = "0.14.0"
            host.probe.complete(Unit)
            host.connect.complete(Unit)
            hostScene(host) { scene ->
                val title = if (desktop) "Desktop Host Connection Unavailable" else "Cloud Connection Unavailable"
                val expected = "Cloud backend business protocol (0.14.0) is incompatible with this Web client ($BackendBusinessProtocol)."
                scene.await { scene.has(title) && scene.has(expected) }
                scene.assertNoWorkspace()
                assertTrue(host.lifecycle.isEmpty())

                host.protocol = BackendBusinessProtocol
                scene.click("Retry")
                scene.await { scene.has("Test workspace") }
                assertEquals(listOf("open"), host.lifecycle)
            }
        }
    }
}

private class HostFixture(private val desktop: Boolean = false) : CloudBrowserHost {
    val probe = CompletableDeferred<Unit>()
    var connect = CompletableDeferred<Unit>()
    val signIn = CompletableDeferred<Unit>()
    val connection = MutableStateFlow(BackendConnectionState.Connected)
    val reason = MutableStateFlow<String?>(null)
    val authenticationExpired = MutableStateFlow<String?>(null)
    val toasts = MutableStateFlow<List<FrontendToast>>(emptyList())
    var signInReason: String? = null
    var authenticated = true
    var protocol: String = BackendBusinessProtocol
    val lifecycle = mutableListOf<String>()
    val logoutRequests = mutableListOf<CompletableDeferred<Unit>>()
    var reloads = 0
    var visibleSession: BrowserSessionDisplay? = null
    var workspaceContent: @Composable (BrowserSessionDisplay) -> Unit = { display ->
        UiText("Test workspace")
        SideEffect { visibleSession = display }
    }

    override fun isHostManaged() = desktop
    override suspend fun fetchSession(): CloudSessionStatus {
        probe.await()
        return CloudSessionStatus(authenticated, protocol,
            tokenLabel = if (desktop) "Fixture host label" else "Fixture browser label", hostManagedAuth = desktop)
    }
    override suspend fun withWorkspace(status: CloudSessionStatus, show: suspend (CloudWorkspace) -> Unit) {
        connect.await()
        lifecycle += "open"
        try {
            show(CloudWorkspace(connection, reason, authenticationExpired, toasts, { id ->
                toasts.value = toasts.value.filterNot { it.id == id }
            }) { _, session -> workspaceContent(session) })
        }
        finally { lifecycle += "close" }
    }
    override suspend fun signOut() {
        check(!desktop)
        val pending = CompletableDeferred<Unit>()
        logoutRequests += pending
        pending.await()
        authenticated = false
    }
    override suspend fun waitForSignIn(reason: String?) {
        check(!desktop)
        signInReason = reason
        lifecycle += "login gate"
        signIn.await()
    }
    override fun reloadPage() { reloads++ }
}

private suspend fun hostScene(host: HostFixture, test: suspend (HostScene) -> Unit) = withContext(Dispatchers.Default) {
    sceneLock.withLock {
        val ready = CompletableDeferred<Unit>()
        onWasmReady { ready.complete(Unit) }
        withTimeout(10_000) { ready.await() }
        val scene = ImageComposeScene(800, 600, coroutineContext = Dispatchers.Unconfined)
        try {
            scene.setContent { WithBrowserComponentRenderers { MaterialTheme { CloudBrowserApplication(host) } } }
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
    fun bounds(label: String) = textNodes(label).single().boundsInWindow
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
