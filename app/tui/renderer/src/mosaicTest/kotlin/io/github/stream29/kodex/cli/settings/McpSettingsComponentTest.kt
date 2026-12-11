package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsStatus
import io.github.stream29.kodex.app.settings.contract.SettingsWriteAdmission
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.mcp.contract.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.*

val mcpSettingsComponentTest by testSuite {
    test("burst Server name and URL renderer callbacks preserve both fields before recomposition") {
        val deps = McpRenderPorts()
        withMcpVm(deps) { vm ->
            vm.add()
            val updates = mutableListOf<Pair<Int, McpEditorDraft>>()
            val received = CompletableDeferred<Unit>()
            var compositions = 0
            val observed = object : McpSettingsViewModel by vm {
                override fun updateDraft(token: McpDialogToken, update: (McpEditorDraft) -> McpEditorDraft) {
                    val frame = compositions
                    vm.updateDraft(token, update)
                    updates += frame to assertIs<McpSettingsDialog.Editing>(vm.state.value.dialog).draft
                    if (updates.size == 2) received.complete(Unit)
                }
            }
            runMosaicTest {
                try {
                    setContentAndSnapshot {
                        WithMosaicComponentRenderers {
                            val state by vm.state.collectAsState()
                            assertIs<McpSettingsDialog.Editing>(state.dialog)
                            SideEffect { compositions++ }
                            TuiPopupHost(Modifier.width(100).height(36)) { RenderMcpSettings(observed) }
                        }
                    }
                    val initialComposition = compositions
                    sendKeyEvent(KeyboardEvent(codepoint = 'N'.code))
                    repeat(2) { sendKeyEvent(KeyboardEvent(codepoint = 9)) }
                    sendKeyEvent(KeyboardEvent(codepoint = 'U'.code))
                    // Mosaic drains the entire queued burst before applying this frame.
                    awaitSnapshot()
                    withTimeout(1_000) { received.await() }
                    assertEquals(listOf(initialComposition, initialComposition), updates.map { it.first })
                    val draft = assertIs<McpSettingsDialog.Editing>(vm.state.value.dialog).draft
                    assertEquals("N", draft.name)
                    assertEquals("U", draft.httpUrl)
                } finally {
                    cancel()
                }
            }
        }
    }
    test("full renderer empty list and failure use actual component state") {
        val deps = McpRenderPorts()
        deps.servers.value = emptyList()
        deps.operationFailure.value = true
        withMcpVm(deps) { vm ->
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(36)) {
                            val state by vm.state.collectAsState()
                            val renderer = remember { MosaicSettingsRenderer() }
                            Column {
                                SettingsOperationFailureBanner(state.operationFailure, vm::dismissFailure)
                                McpSettingsPage(vm, renderer)
                            }
                            McpSettingsDialogHost(vm, MosaicMcpDialogs(this), deps.environments)
                        }
                    }
                }
                assertTrue("MCP servers [Add]" in snapshot, snapshot)
                assertTrue("None configured" in snapshot, snapshot)
                assertTrue("Could not confirm a Settings operation" in snapshot, snapshot)
            }
        }
    }
    for ((status, label) in listOf(
        McpServerSettingsStatus.Disabled to "Disabled",
        McpServerSettingsStatus.AuthenticationBlocked(McpAuthenticationState.LoginRequired) to "Authentication: Login required",
        McpServerSettingsStatus.Initializing to "Initializing / syncing",
        McpServerSettingsStatus.Connecting to "Connecting",
        McpServerSettingsStatus.Healthy(1) to "Healthy (1 tool)",
        McpServerSettingsStatus.Failed(McpClientFailureReason.Transport) to "Failed: Transport",
        McpServerSettingsStatus.Failed(McpClientFailureReason.EnvironmentOffline) to "Environment offline",
        McpServerSettingsStatus.Failed(McpClientFailureReason.EnvironmentUnsupported) to "Environment unsupported",
        McpServerSettingsStatus.Closed to "Closed",
    )) {
        test("full renderer runtime row $label is a read only projection") {
            val deps = McpRenderPorts()
            deps.servers.value = listOf(deps.servers.value.single().copy(status = status))
            withMcpVm(deps) { vm ->
                runMosaicTest {
                    val snapshot = setContentAndSnapshot {
                        WithMosaicComponentRenderers {
                            TuiPopupHost(Modifier.width(100).height(36)) { RenderMcpSettings(vm) }
                        }
                    }
                    assertTrue(label in snapshot, snapshot)
                    assertFalse("Headers:" in snapshot, snapshot)
                    assertTrue(deps.saved.isEmpty())
                }
            }
        }
    }
    for ((authentication, action) in listOf(
        McpAuthenticationState.NotConfigured to null,
        McpAuthenticationState.LoginRequired to "[Log in]",
        McpAuthenticationState.ReauthorizationRequired to "[Log in]",
        McpAuthenticationState.Failed("safe failure") to "[Log in]",
        McpAuthenticationState.Authorizing to "[Cancel login]",
        McpAuthenticationState.Authorized to "[Log out]",
        McpAuthenticationState.Refreshing to "[Log out]",
    )) {
        test("full renderer details authentication $authentication offers bounded actions") {
            val deps = McpRenderPorts()
            deps.servers.value = listOf(
                deps.servers.value.single().copy(
                    authentication = authentication,
                    status = McpServerSettingsStatus.Failed(McpClientFailureReason.ConnectionLost),
                ),
            )
            withMcpVm(deps) { vm ->
                vm.details("server")
                runMosaicTest {
                    val snapshot = setContentAndSnapshot {
                        WithMosaicComponentRenderers {
                            TuiPopupHost(Modifier.width(100).height(36)) { RenderMcpSettings(vm) }
                        }
                    }
                    assertTrue("Headers: Authorization (values hidden)" in snapshot, snapshot)
                    assertTrue("[Reconnect]" in snapshot, snapshot)
                    if (action == null) {
                        assertFalse("[Log in]" in snapshot, snapshot)
                        assertFalse("[Log out]" in snapshot, snapshot)
                        assertFalse("[Cancel login]" in snapshot, snapshot)
                    } else assertTrue(action in snapshot, snapshot)
                }
            }
        }
    }
    test("full editor consumes VM validation and transport selection updates its business draft") {
        val deps = McpRenderPorts()
        val offline = EnvironmentDescriptor(
            EnvironmentId("offline-dev"), "offline-dev", OsPlatform.Windows, "dev",
            EnvironmentCapabilities(), EnvironmentStatus.Offline,
        )
        deps.environments.value = listOf(
            offline,
            offline.copy(environmentId = EnvironmentId("revoked-dev"), displayName = "revoked-dev", status = EnvironmentStatus.Revoked),
        )
        withMcpVm(deps) { vm ->
            vm.add()
            val token = vm.editorToken()
            vm.save(token)
            runMosaicTest {
                val initial = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(36)) { RenderMcpSettings(vm, deps.environments) }
                    }
                }
                assertTrue("Server name is required." in initial, initial)
                sendKeyEvent(KeyboardEvent(codepoint = 'N'.code))
                awaitMcpSnapshot("Transport [HTTP]")
                assertEquals("N", (vm.state.value.dialog as McpSettingsDialog.Editing).draft.name)
                assertNull((vm.state.value.dialog as McpSettingsDialog.Editing).error)
                sendKeyEvent(KeyboardEvent(codepoint = 9))
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                awaitMcpSnapshot("[stdio]")
                sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Down))
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                val stdio = awaitMcpSnapshot("Transport [stdio]")
                assertTrue("Command (shell)" in stdio, stdio)
                assertFalse("Arguments (space separated)" in stdio, stdio)
                assertFalse("Working directory" in stdio, stdio)
                assertFalse("Environment (KEY=value" in stdio, stdio)
                assertTrue("Description" in stdio, stdio)
                assertTrue("Target environment [Select an environment]" in stdio, stdio)
                assertEquals(
                    McpTransportKind.Stdio,
                    (vm.state.value.dialog as McpSettingsDialog.Editing).draft.transport,
                )
                sendKeyEvent(KeyboardEvent(codepoint = 9))
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                val menu = awaitMcpSnapshot("[offline-dev")
                assertTrue(menu.lines().any { "offline-dev" in it && "(offline)" in it }, menu)
                assertFalse("revoked-dev" in menu, menu)
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                awaitMcpSnapshot("Target environment [offline-dev")
                assertEquals("offline-dev", (vm.state.value.dialog as McpSettingsDialog.Editing).draft.stdioEnvironmentId)
                sendKeyEvent(KeyboardEvent(codepoint = 9))
                val command = "mcp-server --stdio"
                for (char in command) sendKeyEvent(KeyboardEvent(codepoint = char.code))
                awaitMcpSnapshot(command)
                assertEquals(command, (vm.state.value.dialog as McpSettingsDialog.Editing).draft.command)
                sendKeyEvent(KeyboardEvent(codepoint = 27))
                awaitMcpSnapshot("MCP servers [Add]")
                assertTrue(deps.saved.isEmpty())
            }
        }
    }
    test("edit displays sanitized Keep draft OAuth fields and VM validation") {
        val deps = McpRenderPorts()
        deps.initial = McpServerDraft.StreamableHttp(
            "server",
            configuration = McpStreamableHttpDraft(
                "https://server/mcp", mapOf("Authorization" to McpSecretDraft.Keep),
                McpOAuthDraft(clientId = "client", clientSecret = McpSecretDraft.Keep),
            ),
        )
        withMcpVm(deps) { vm ->
            vm.details("server")
            vm.edit((vm.state.value.dialog as McpSettingsDialog.Details).token)
            val editor = vm.state.value.dialog as McpSettingsDialog.Editing
            vm.updateDraft(editor.token) { it.copy(oauthRedirect = "") }
            vm.save(editor.token)
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(45)) { RenderMcpSettings(vm) }
                    }
                }
                assertTrue("Edit MCP server" in snapshot, snapshot)
                assertTrue("Authorization=<keep>" in snapshot, snapshot)
                assertTrue("[x] OAuth" in snapshot, snapshot)
                assertTrue("OAuth redirect URI is required." in snapshot, snapshot)
                assertTrue("Scopes (comma separated)" in snapshot, snapshot)
            }
        }
    }
    test("delete confirmation cancel default does not admit delete") {
        val deps = McpRenderPorts()
        withMcpVm(deps) { vm ->
            vm.details("server")
            vm.requestDelete((vm.state.value.dialog as McpSettingsDialog.Details).token)
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(36)) { RenderMcpSettings(vm) }
                    }
                }
                assertTrue("Delete 'server'?" in snapshot, snapshot)
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                awaitMcpSnapshot("MCP servers [Add]")
                assertEquals(0, deps.deletions)
            }
        }
    }
    test("late browser opening failure uses exact effect callback even after new login") {
        val deps = McpRenderPorts()
        val opening = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var calls = 0
        withMcpVm(deps) { vm ->
            vm.details("server")
            runMosaicTest {
                setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(36)) { RenderMcpSettings(vm) }
                        McpSettingsEffects(vm) {
                            calls++
                            if (calls == 1) {
                                started.complete(Unit)
                                opening.await()
                                false
                            } else true
                        }
                    }
                }
                val token = (vm.state.value.dialog as McpSettingsDialog.Details).token
                vm.login(token)
                withTimeout(1_000) { started.await() }
                deps.logins.first().completion.complete(Unit)
                yield()
                vm.login(token)
                assertEquals(2, deps.logins.size)
                vm.hidePage() // effect consumer must stay installed while MCP is hidden
                opening.complete(Unit)
                yield()
                awaitMcpSnapshot("MCP servers [Add]")
                assertEquals(1, deps.logins.first().releases)
                assertEquals(0, deps.logins.first().cancellations)
                assertEquals(0, deps.logins.last().cancellations)
            }
        }
    }
}

@Composable
private fun BoxScope.RenderMcpSettings(
    vm: McpSettingsViewModel,
    environments: StateFlow<List<EnvironmentDescriptor>> = remember { MutableStateFlow(emptyList()) },
) {
    val renderer = remember { MosaicSettingsRenderer() }
    Column { McpSettingsPage(vm, renderer) }
    McpSettingsDialogHost(vm, MosaicMcpDialogs(this), environments)
}

private fun McpSettingsViewModel.editorToken(): McpDialogToken =
    (state.value.dialog as McpSettingsDialog.Editing).token

private suspend fun withMcpVm(deps: McpRenderPorts, action: suspend (McpSettingsViewModel) -> Unit) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val vm = createMcpSettingsViewModel(deps, scope)
    try { action(vm) } finally { vm.close(); scope.cancel() }
}

private suspend fun TestMosaic<String>.awaitMcpSnapshot(expected: String): String {
    var latest = ""
    repeat(5) {
        latest = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
            draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        }
        if (expected in latest) return latest
    }
    assertTrue(expected in latest, latest)
    return latest
}

private class McpRenderPorts : McpSettingsDependencies {
    val environments = MutableStateFlow<List<EnvironmentDescriptor>>(emptyList())
    override val servers = MutableStateFlow(
        listOf(
            McpServerSettingsState(
                "server", McpTransportKind.StreamableHttp, true, McpAuthenticationState.LoginRequired,
                McpServerSettingsStatus.Connecting, headerNames = listOf("Authorization"),
                streamableHttpUrl = "https://server/mcp",
            ),
        ),
    )
    override val operationFailure = MutableStateFlow(false)
    var initial: McpServerDraft = McpServerDraft.StreamableHttp(
        "server",
        configuration = McpStreamableHttpDraft("https://server/mcp"),
    )
    var admission: SettingsWriteAdmission = SettingsWriteAdmission.Accepted
    var deletions = 0
    val saved = mutableListOf<McpServerDraft>()
    val logins = mutableListOf<Login>()
    override fun captureEditor(serverName: String?): McpEditHandle = object : McpEditHandle {
        override val originalName = serverName
        override val initialDraft = if (serverName == null) null else initial
        override fun save(draft: McpServerDraft): SettingsWriteAdmission {
            if (admission == SettingsWriteAdmission.Accepted) saved += draft
            return admission
        }
        override fun release() = Unit
    }
    override fun captureServer(serverName: String): McpServerHandle = object : McpServerHandle {
        override val serverName = serverName
        override fun delete(): SettingsWriteAdmission { deletions++; return admission }
        override fun setEnabled(enabled: Boolean): SettingsWriteAdmission = admission
        override fun release() = Unit
    }
    override suspend fun startLogin(serverName: String, interactionScope: CoroutineScope): McpSettingsLogin =
        Login(serverName).also(logins::add)
    class Login(override val serverName: String) : McpSettingsLogin {
        override val authorizationUrl = "https://login/authorize"
        val completion = CompletableDeferred<Unit>()
        var cancellations = 0
        var releases = 0
        override suspend fun awaitCompletion() { completion.await() }
        override fun cancel() { cancellations++ }
        override fun release() { releases++ }
    }
    override suspend fun reconnect(serverName: String) = Unit
    override suspend fun logout(serverName: String) = Unit
    override fun reportFailure(failure: Throwable) { operationFailure.value = true }
    override fun dismissFailure() { operationFailure.value = false }
}
