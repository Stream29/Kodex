@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.mcpsettings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsStatus
import io.github.stream29.kodex.app.settings.contract.asMcpServerSettingsState
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.mcp.contract.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

val mcpSettingsViewModelTest by testSuite {
    test("draft updates use current fields once and a failing update leaves validation intact") {
        runTest {
            val vm = createMcpSettingsViewModel(McpPorts(), backgroundScope)
            try {
                vm.add()
                val token = vm.editor().token
                vm.save(token)
                val invalid = vm.state.value
                val failure = IllegalArgumentException("injected draft update failure")
                assertSame(failure, assertFailsWith<IllegalArgumentException> {
                    vm.updateDraft(token) { throw failure }
                })
                assertSame(invalid, vm.state.value)
                var updates = 0
                vm.updateDraft(token) { updates++; it.copy(name = "latest") }
                vm.updateDraft(token) { updates++; it.copy(httpUrl = "https://latest.invalid/mcp") }
                assertEquals(2, updates)
                assertEquals("latest", vm.editor().draft.name)
                assertEquals("https://latest.invalid/mcp", vm.editor().draft.httpUrl)
                assertNull(vm.editor().error)
                vm.close()
                vm.updateDraft(token) { error("Closed owner must not invoke update") }
            } finally { vm.close() }
        }
    }
    test("construction observes sanitized rows without implicit commands") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            runCurrent()
            assertEquals(deps.servers.value, vm.state.value.servers)
            assertTrue(deps.saved.isEmpty())
            deps.servers.value = emptyList()
            runCurrent()
            assertTrue(vm.state.value.servers.isEmpty())
            vm.close()
        }
    }
    test("draft validation remains VM owned and a valid save only admits once") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            vm.add()
            val token = vm.editor().token
            vm.save(token)
            assertEquals("Server name is required.", vm.editor().error)
            vm.updateDraft(token) { it.copy(name = "  added  ") }
            vm.save(token)
            assertEquals("A URL or command is required.", vm.editor().error)
            vm.updateDraft(token) { it.copy(httpUrl = "  https://new.example/mcp  ", description = "  Search docs  ") }
            assertNull(vm.editor().error)
            vm.save(token)
            vm.save(token)
            val saved = deps.saved.single().second as McpServerDraft.StreamableHttp
            assertEquals("added", saved.serverName)
            assertEquals("https://new.example/mcp", saved.configuration.url)
            assertEquals("  Search docs  ", saved.description)
            assertEquals(1, deps.editors.single().releases)
            assertEquals(McpSettingsDialog.Hidden, vm.state.value.dialog)
            assertEquals("existing", vm.state.value.servers.single().serverName)
            vm.close()
        }
    }
    test("stdio edit can save a shell command for an offline but not a revoked target") {
        runTest {
            val deps = McpPorts()
            val previous = McpServerDraft.Stdio(
                "existing", configuration = McpStdioDraft("example", "previous"),
                description = "Previous description",
            )
            deps.initial = previous
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            vm.details("existing")
            vm.edit(vm.detailsToken())
            val token = vm.editor().token
            assertEquals("previous", vm.editor().draft.stdioEnvironmentId)
            assertEquals("Previous description", vm.editor().draft.description)
            assertEquals("example", vm.editor().draft.command)

            val offline = EnvironmentDescriptor(
                EnvironmentId("offline"), "Offline target", OsPlatform.Windows, "example", EnvironmentCapabilities(),
                EnvironmentStatus.Offline,
            )
            val command = """ Set-Location -LiteralPath 'C:\Workspace\..\docs'; example --stdio """
            vm.updateDraft(token) { it.copy(stdioEnvironmentId = null, description = "New description", command = command) }
            vm.save(token, listOf(offline))
            assertEquals("A stdio environment is required.", vm.editor().error)
            vm.updateDraft(token) { it.copy(stdioEnvironmentId = "offline") }
            vm.save(token, listOf(offline.copy(status = EnvironmentStatus.Revoked)))
            assertEquals("Select an available stdio environment.", vm.editor().error)
            assertTrue(deps.saved.isEmpty())
            vm.save(token, listOf(offline))
            val saved = assertIs<McpServerDraft.Stdio>(deps.saved.single().second)
            assertEquals("offline", saved.configuration.environmentId)
            assertEquals(command, saved.configuration.command)
            assertEquals("New description", saved.description)
            vm.close()
        }
    }
    test("bound editor keeps baseline Keep markers and rename does not rebase") {
        runTest {
            val deps = McpPorts()
            deps.initial = McpServerDraft.StreamableHttp(
                "existing", false, McpStreamableHttpDraft(
                    "https://old.example/mcp",
                    mapOf("Authorization" to McpSecretDraft.Keep),
                    McpOAuthDraft(clientSecret = McpSecretDraft.Keep),
                ),
            )
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            runCurrent()
            vm.details("existing")
            vm.edit(vm.detailsToken())
            val editor = vm.editor()
            assertEquals("Authorization=<keep>", editor.draft.headers)
            assertEquals("<keep>", editor.draft.oauthClientSecret)
            assertFalse(editor.draft.enabled)
            val captured = deps.editors.single().baseline
            deps.baseline = "newer baseline"
            deps.servers.value = listOf(deps.servers.value.single().copy(streamableHttpUrl = "https://latest/mcp"))
            runCurrent()
            vm.updateDraft(editor.token) { it.copy(name = "renamed") }
            vm.save(editor.token)
            assertEquals(captured, deps.saved.single().first)
            val saved = deps.saved.single().second as McpServerDraft.StreamableHttp
            assertEquals(McpSecretDraft.Keep, saved.configuration.headers["Authorization"])
            assertEquals(McpSecretDraft.Keep, saved.configuration.oauth?.clientSecret)
            assertEquals("renamed", saved.serverName)
            assertEquals("https://old.example/mcp", saved.configuration.url)
            vm.close()
        }
    }
    test("a duplicate name is rejected before writing and retains text and baseline") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            vm.add()
            val editor = vm.editor()
            vm.updateDraft(editor.token) { it.copy(name = "existing", httpUrl = "https://a/mcp") }
            vm.save(editor.token)
            assertSame(editor.token, vm.editor().token)
            assertEquals("existing", vm.editor().draft.name)
            assertEquals("An MCP server named 'existing' already exists.", vm.editor().error)
            assertTrue(deps.saved.isEmpty())
            assertTrue(deps.failures.isEmpty())
            assertEquals(0, deps.editors.single().releases)
            vm.close()
        }
    }
    test("details use latest named row and disappearing target invalidates callbacks") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            runCurrent()
            vm.details("existing")
            val token = vm.detailsToken()
            deps.servers.value = listOf(deps.servers.value.single().copy(
                status = McpServerSettingsStatus.Healthy(7),
            ))
            runCurrent()
            assertEquals(McpServerSettingsStatus.Healthy(7),
                (vm.state.value.dialog as McpSettingsDialog.Details).server.status)
            deps.servers.value = emptyList()
            runCurrent()
            vm.edit(token)
            vm.requestDelete(token)
            vm.setEnabled(token, false)
            vm.reconnect(token)
            assertEquals(McpSettingsDialog.Hidden, vm.state.value.dialog)
            assertTrue(deps.editors.isEmpty())
            assertTrue(deps.targets.isEmpty())
            assertTrue(deps.reconnections.isEmpty())
            vm.close()
        }
    }
    test("delete capture is exact confirmation baseline while enable captures click baseline") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            vm.details("existing")
            vm.setEnabled(vm.detailsToken(), false)
            assertEquals("opening baseline" to false, deps.enabled.single())
            assertEquals(1, deps.targets.single().releases)
            deps.baseline = "delete baseline"
            vm.requestDelete(vm.detailsToken())
            val deletion = vm.state.value.dialog as McpSettingsDialog.Deleting
            deps.baseline = "later baseline"
            vm.confirmDelete(deletion.token)
            vm.confirmDelete(deletion.token)
            assertEquals(listOf("delete baseline"), deps.deleted)
            assertEquals(1, deps.targets.last().releases)
            vm.close()
        }
    }
    test("reconnect logout invoke exact names and do not synthesize runtime health") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            vm.details("existing")
            val token = vm.detailsToken()
            vm.reconnect(token)
            vm.logout(token)
            runCurrent()
            assertEquals(listOf("existing"), deps.reconnections)
            assertEquals(listOf("existing"), deps.logouts)
            assertEquals(McpServerSettingsStatus.Connecting, vm.state.value.servers.single().status)
            vm.close()
        }
    }
    test("replacement hide and close release handles and reject every late editor callback") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            vm.add()
            val old = vm.editor()
            vm.add()
            val next = vm.editor()
            vm.updateDraft(old.token) { error("A stale callback must not execute its update") }
            vm.save(old.token)
            vm.dismiss(old.token)
            assertSame(next.token, vm.editor().token)
            assertEquals("", vm.editor().draft.name)
            vm.hidePage()
            vm.save(next.token)
            assertEquals(1, deps.editors.first().releases)
            assertEquals(1, deps.editors.last().releases)
            vm.close()
            vm.add()
            vm.details("existing")
            assertTrue(vm.state.value.closed)
            assertEquals(McpSettingsDialog.Hidden, vm.state.value.dialog)
            assertTrue(deps.saved.isEmpty())
        }
    }
    test("OAuth effect failure releases exact old attempt not newer same name") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            val effects = mutableListOf<McpSettingsEffect.OpenAuthorizationUrl>()
            backgroundScope.launch { vm.effects.collect { effects += it as McpSettingsEffect.OpenAuthorizationUrl } }
            vm.details("existing")
            vm.login(vm.detailsToken())
            vm.login(vm.detailsToken()) // duplicate ignored
            runCurrent()
            assertEquals(1, deps.logins.size)
            assertEquals(1, effects.size)
            deps.logins.first().finished.complete(Unit)
            runCurrent()
            vm.login(vm.detailsToken())
            runCurrent()
            assertEquals(2, deps.logins.size)
            effects.first().cancel()
            runCurrent()
            assertEquals(1, deps.logins.first().releases)
            assertEquals(0, deps.logins.last().cancellations)
            effects.last().cancel()
            runCurrent()
            assertEquals(1, deps.logins.last().releases)
            assertTrue(deps.logins.all { it.cancellations == 0 })
            assertTrue(deps.failures.isEmpty())
            vm.close()
        }
    }

    test("failed launcher exposes only live exact attempts and clears after completion") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            val effects = mutableListOf<McpSettingsEffect.OpenAuthorizationUrl>()
            backgroundScope.launch { vm.effects.collect { effects += it as McpSettingsEffect.OpenAuthorizationUrl } }
            try {
                vm.details("existing")
                vm.login(vm.detailsToken())
                runCurrent()
                val first = effects.single()
                first.onLaunchFailed("Could not start xdg-open")
                assertEquals(listOf(first.url), vm.manualAuthorizations().map { it.url })
                val oldManual = vm.manualAuthorizations().single()
                assertEquals("Could not start xdg-open", oldManual.launchDiagnostic)
                assertFalse(oldManual.toString().contains(first.url))
                deps.logins.single().finished.complete(Unit)
                runCurrent()
                assertTrue(vm.manualAuthorizations().isEmpty())
                vm.login(vm.detailsToken())
                runCurrent()
                val second = effects.last()
                first.onLaunchFailed("Late launch failure")
                assertTrue(vm.manualAuthorizations().isEmpty())
                second.onLaunchFailed("Browser blocked the request")
                assertEquals(1, vm.manualAuthorizations().size)
                oldManual.cancel()
                assertEquals(0, deps.logins.last().cancellations)
                vm.manualAuthorizations().single().cancel()
                runCurrent()
                assertTrue(vm.manualAuthorizations().isEmpty())
                assertEquals(1, deps.logins.last().cancellations)
                assertEquals(1, deps.logins.last().releases)
            } finally { vm.close() }
        }
    }
    test("page hide keeps OAuth and Settings close cleans only owned exact attempt") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            backgroundScope.launch { vm.effects.collect {} }
            vm.details("existing")
            vm.login(vm.detailsToken())
            runCurrent()
            vm.hidePage()
            runCurrent()
            assertEquals(0, deps.logins.single().cancellations)
            vm.close()
            runCurrent()
            assertEquals(1, deps.logins.single().releases)
            assertEquals(0, deps.logins.single().cancellations)
            assertTrue(deps.failures.isEmpty())
        }
    }
    test("late OAuth preparation after close cleans exact handle without emitting a URL") {
        runTest {
            val deps = McpPorts()
            val prepared = CompletableDeferred<Unit>()
            deps.loginGate = prepared
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            var effects = 0
            backgroundScope.launch { vm.effects.collect { effects++ } }
            vm.details("existing")
            vm.login(vm.detailsToken())
            runCurrent()
            vm.close()
            prepared.complete(Unit)
            runCurrent()
            assertEquals(0, effects)
            assertEquals(1, deps.logins.single().releases)
            assertEquals(0, deps.logins.single().cancellations)
            assertTrue(deps.failures.isEmpty())
        }
    }
    test("explicit OAuth cancel still cancels the exact active attempt then releases local ownership") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            backgroundScope.launch { vm.effects.collect {} }
            vm.details("existing")
            vm.login(vm.detailsToken())
            runCurrent()
            vm.cancelLogin(vm.detailsToken())
            vm.cancelLogin(vm.detailsToken())
            runCurrent()
            assertEquals(1, deps.logins.single().cancellations)
            assertEquals(1, deps.logins.single().releases)
            assertTrue(deps.failures.isEmpty())
            vm.close()
        }
    }
    test("a second settings instance cancels the exact application-owned OAuth attempt") {
        runTest {
            val deps = McpPorts()
            val first = createMcpSettingsViewModel(deps, backgroundScope)
            val second = createMcpSettingsViewModel(object : McpSettingsDependencies by deps {}, backgroundScope)
            val unrelated = createMcpSettingsViewModel(McpPorts(), backgroundScope)
            backgroundScope.launch { first.effects.collect {} }
            try {
                first.details("existing")
                second.details("existing")
                unrelated.details("existing")
                first.login(first.detailsToken())
                runCurrent()
                unrelated.cancelLogin(unrelated.detailsToken())
                assertEquals(0, deps.logins.single().cancellations)
                second.cancelLogin(second.detailsToken())
                runCurrent()
                assertEquals(1, deps.logins.single().cancellations)
                assertEquals(1, deps.logins.single().releases)
            } finally {
                first.close()
                second.close()
                unrelated.close()
            }
        }
    }
    test("explicit OAuth cancel during preparation cancels the exact late handle not just pending release") {
        runTest {
            val deps = McpPorts()
            val prepared = CompletableDeferred<Unit>()
            deps.loginGate = prepared
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            var effects = 0
            backgroundScope.launch { vm.effects.collect { effects++ } }
            vm.details("existing")
            vm.login(vm.detailsToken())
            runCurrent()
            vm.cancelLogin(vm.detailsToken())
            prepared.complete(Unit)
            runCurrent()
            assertEquals(0, effects)
            assertEquals(1, deps.logins.single().cancellations)
            assertEquals(1, deps.logins.single().releases)
            assertTrue(deps.failures.isEmpty())
            vm.close()
        }
    }
    test("OAuth preparation failure stays in the originating Details popup; cancellation is not a failure") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            vm.details("existing")
            deps.loginFailure = IllegalStateException("private authorization details")
            vm.login(vm.detailsToken())
            runCurrent()
            assertEquals("Log in to MCP server: private authorization details",
                assertIs<McpSettingsDialog.Details>(vm.state.value.dialog).error)
            deps.loginFailure = CancellationException("cancel")
            vm.login(vm.detailsToken())
            runCurrent()
            assertNull(assertIs<McpSettingsDialog.Details>(vm.state.value.dialog).error)
            assertTrue(deps.failures.isEmpty())
            vm.close()
        }
    }
    test("dependency closing during admission cannot reopen editor on rejection") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            vm.add()
            val token = vm.editor().token
            vm.updateDraft(token) { McpEditorDraft(name = "valid", httpUrl = "https://valid/mcp") }
            deps.onWrite = { vm.close() }
            deps.writeFailure = IllegalStateException("No longer accepting.")
            vm.save(token)
            assertTrue(vm.state.value.closed)
            assertEquals(McpSettingsDialog.Hidden, vm.state.value.dialog)
            assertEquals(1, deps.editors.single().releases)
        }
    }
    test("pending save reports actual failure locally and cancellation restores the draft") {
        runTest {
            val deps = McpPorts()
            val vm = createMcpSettingsViewModel(deps, backgroundScope)
            vm.add()
            val token = vm.editor().token
            vm.updateDraft(token) { McpEditorDraft(name = "valid", httpUrl = "https://valid/mcp") }
            val reply = CompletableDeferred<Unit>()
            deps.onWrite = { reply.await() }
            vm.save(token)
            assertTrue(vm.editor().saving)
            vm.save(token)
            reply.completeExceptionally(IllegalStateException("private configuration"))
            runCurrent()
            assertTrue(deps.failures.isEmpty())
            assertFalse(vm.editor().saving)
            assertTrue(vm.editor().error.orEmpty().startsWith("Save MCP server: private configuration"))
            assertEquals("valid", vm.editor().draft.name)
            val cancellation = CancellationException("cancel")
            deps.onWrite = null
            deps.writeFailure = cancellation
            vm.save(token)
            assertFalse(vm.editor().saving)
            assertNull(vm.editor().error)
            vm.close()
        }
    }
    test("owner termination cleans observation and captured unaccepted resources") {
        runTest {
            val deps = McpPorts()
            val owner = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            val vm = createMcpSettingsViewModel(deps, owner)
            vm.add()
            runCurrent()
            owner.cancel()
            runCurrent()
            assertTrue(vm.state.value.closed)
            assertEquals(1, deps.editors.single().releases)
            vm.close()
        }
    }
}

private fun McpSettingsViewModel.editor(): McpSettingsDialog.Editing = state.value.dialog as McpSettingsDialog.Editing
private fun McpSettingsViewModel.detailsToken(): McpDialogToken = (state.value.dialog as McpSettingsDialog.Details).token

private class McpPorts : McpSettingsDependencies {
    override val servers = MutableStateFlow(listOf(McpServerSettingsState(
        "existing", McpTransportKind.StreamableHttp, true, McpAuthenticationState.LoginRequired,
        McpServerSettingsStatus.Connecting, streamableHttpUrl = "https://existing/mcp",
    )))
    var baseline = "opening baseline"
    var initial: McpServerDraft = McpServerDraft.StreamableHttp(
        "existing", configuration = McpStreamableHttpDraft("https://existing/mcp"),
    )
    var writeFailure: Throwable? = null
    var loginGate: CompletableDeferred<Unit>? = null
    var loginFailure: Throwable? = null
    var onWrite: (suspend () -> Unit)? = null
    val editors = mutableListOf<Editor>()
    val targets = mutableListOf<Target>()
    val logins = mutableListOf<Login>()
    val saved = mutableListOf<Pair<String, McpServerDraft>>()
    val deleted = mutableListOf<String>()
    val enabled = mutableListOf<Pair<String, Boolean>>()
    val failures = mutableListOf<Throwable>()
    val reconnections = mutableListOf<String>()
    val logouts = mutableListOf<String>()
    override fun captureEditor(serverName: String?): McpEditHandle? {
        if (serverName != null && servers.value.none { it.serverName == serverName }) return null
        return Editor(serverName, baseline, if (serverName == null) null else initial).also(editors::add)
    }
    inner class Editor(
        override val originalName: String?, val baseline: String,
        override val initialDraft: McpServerDraft?,
    ) : McpEditHandle {
        var releases = 0
        override suspend fun save(draft: McpServerDraft) {
            onWrite?.invoke()
            writeFailure?.let { throw it }
            saved += baseline to draft
        }
        override fun release() { releases++ }
    }
    override fun captureServer(serverName: String): McpServerHandle? =
        if (servers.value.none { it.serverName == serverName }) null
        else Target(serverName, baseline).also(targets::add)
    inner class Target(override val serverName: String, val baseline: String) : McpServerHandle {
        var releases = 0
        override suspend fun delete() {
            writeFailure?.let { throw it }
            deleted += baseline
        }
        override suspend fun setEnabled(enabled: Boolean) {
            writeFailure?.let { throw it }
            this@McpPorts.enabled += baseline to enabled
        }
        override fun release() { releases++ }
    }
    override suspend fun startLogin(serverName: String, interactionScope: CoroutineScope): McpSettingsLogin {
        loginFailure?.let { throw it }
        val login = Login(serverName).also(logins::add)
        loginGate?.let { withContext(NonCancellable) { it.await() } }
        return login
    }
    class Login(override val serverName: String) : McpSettingsLogin {
        override val authorizationUrl = "https://login.example/authorize"
        val finished = CompletableDeferred<Unit>()
        var cancellations = 0
        var releases = 0
        override suspend fun awaitCompletion() { finished.await() }
        override fun cancel() { cancellations++ }
        override fun release() { releases++ }
    }
    override suspend fun reconnect(serverName: String) { reconnections += serverName }
    override suspend fun logout(serverName: String) { logouts += serverName }
    override fun reportFailure(failure: Throwable) { failures += failure }
}

val mcpEditorParserTest by testSuite {
    test("stdio round trips the shell command without parsing, trimming or treating <keep> as a marker") {
        val command = """ cd '../my docs' && TOKEN='fixture-secret' server "two words" '' '<keep>' """
        val original = McpServerDraft.Stdio("stdio", false, McpStdioDraft(
            command = command, environmentId = "dev",
        ))
        val fields = original.editorFields()
        assertEquals(command, fields.command)
        assertFalse("fixture-secret" in fields.toString())
        assertEquals(original, fields.validatedDraft())
        assertEquals(command, assertIs<McpServerConfiguration.Stdio>(original.toConfiguration(null, false)).command)
    }
    test("secret Keep Replace Remove and OAuth options preserve baseline parser semantics") {
        val fields = McpEditorDraft(
            name = "http", httpUrl = "https://http/mcp", headers = "A=<keep>;B= new value ",
            oauthEnabled = true, oauthClientId = " client ", oauthClientSecret = "<keep>",
            oauthAuthorizationEndpoint = " ", oauthTokenEndpoint = " https://token ",
            oauthResource = " resource ", oauthScopes = " one, ,two,one ",
        )
        val draft = fields.validatedDraft() as McpServerDraft.StreamableHttp
        assertEquals(mapOf("A" to McpSecretDraft.Keep, "B" to McpSecretDraft.Replace(" new value")),
            draft.configuration.headers)
        assertEquals("client", draft.configuration.oauth?.clientId)
        assertEquals(McpSecretDraft.Keep, draft.configuration.oauth?.clientSecret)
        assertEquals(listOf("one", "two", "one"), draft.configuration.oauth?.scopes)
        val removed = fields.copy(headers = "", oauthClientSecret = "").validatedDraft() as McpServerDraft.StreamableHttp
        assertTrue(removed.configuration.headers.isEmpty())
        assertNull(removed.configuration.oauth?.clientSecret)
        val disabled = fields.copy(oauthEnabled = false).validatedDraft() as McpServerDraft.StreamableHttp
        assertNull(disabled.configuration.oauth)
    }
    for ((fields, message) in listOf(
        McpEditorDraft(name = "a", httpUrl = "url", headers = "bad") to "Each secret entry must use KEY=value.",
        McpEditorDraft(name = "a", httpUrl = "url", headers = "A=x;A=y") to "Secret entry names must be unique.",
        McpEditorDraft(name = "a", transport = McpTransportKind.Stdio, command = "cmd", stdioEnvironmentId = " ") to "A stdio environment is required.",
        McpEditorDraft(name = "a", transport = McpTransportKind.Stdio, command = " ", stdioEnvironmentId = "dev") to "A URL or command is required.",
        McpEditorDraft(name = "a", httpUrl = "url", oauthEnabled = true, oauthRedirect = " ") to "OAuth redirect URI is required.",
    )) {
        test("validation displays $message") {
            assertEquals(message, assertFailsWith<IllegalArgumentException> { fields.validatedDraft() }.message)
        }
    }
}

val mcpServerSettingsProjectionTest by testSuite {
    test("stdio summaries retain description and target while status follows the runtime") {
        val initializing = McpManagedServerState(
            "stdio", McpTransportKind.Stdio, true, McpAuthenticationState.NotConfigured, McpClientState.Initializing, 0,
            description = "Search workspace", stdioEnvironmentId = "dev",
        )
        val row = initializing.asMcpServerSettingsState()
        assertEquals("Search workspace", row.description)
        assertEquals("dev", row.stdioEnvironmentId)
        assertEquals(McpServerSettingsStatus.Initializing, row.status)
        assertEquals(McpServerSettingsStatus.Disabled, initializing.copy(enabled = false).asMcpServerSettingsState().status)
        for (reason in listOf(McpClientFailureReason.EnvironmentOffline, McpClientFailureReason.EnvironmentUnsupported)) {
            val failed = initializing.copy(connection = McpClientState.Failed(reason)).asMcpServerSettingsState()
            assertEquals(McpServerSettingsStatus.Failed(reason), failed.status)
        }
    }

    test("the current connection failure preserves the backend diagnostic") {
        val reason = McpClientFailureReason.Transport
        val diagnostic = "Process exited with code 127\nExecutable not found"
        val failed = McpManagedServerState(
            "stdio", McpTransportKind.Stdio, true, McpAuthenticationState.NotConfigured,
            McpClientState.Failed(reason, diagnostic), 0, stdioEnvironmentId = "dev",
        )
        assertEquals(McpServerSettingsStatus.Failed(reason, diagnostic), failed.asMcpServerSettingsState().status)
        assertEquals(
            McpServerSettingsStatus.Healthy(0),
            failed.copy(connection = McpClientState.Healthy).asMcpServerSettingsState().status,
        )
    }
}
