package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsStatus
import io.github.stream29.kodex.app.settings.contract.asMcpServerSettingsState
import io.github.stream29.kodex.app.ui.compose.rememberComposeMcpDialogRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeSettingsRenderer
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.mcp.contract.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

val offscreenMcpSettingsTest by testSuite {
    test("server delete initially focuses Cancel and Escape only dismisses confirmation") { mcpScene { ports, child ->
        var dismissals = 0
        var deletes = 0
        val visible = mutableStateOf(true)
        val scene = OffscreenScene.create {
            if (visible.value) rememberComposeMcpDialogRenderer().Deleting(mcpServer(), null, false,
                { dismissals++; visible.value = false }, { deletes++ })
        }
        try {
            scene.awaitMcp { scene.overlayTextFocused("Cancel") }
            scene.key(Key.Tab)
            scene.awaitMcp { scene.overlayTextFocused("Delete") }
            scene.key(Key.Tab, shift = true)
            scene.awaitMcp { scene.overlayTextFocused("Cancel") }
            scene.escape()
            scene.awaitMcp { dismissals == 1 && !scene.hasText("Cancel") }
            assertEquals(0, deletes)
        } finally { scene.close() }
    } }

    test("a long MCP name stays complete in pane semantics while short details keep Close reachable") { offscreenTest {
        val name = "完整 MCP server name ".repeat(25)
        var closes = 0
        val scene = OffscreenScene.create(width = 320, height = 240) {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                rememberComposeMcpDialogRenderer().Details(mcpServer().copy(serverName = name), emptyList(), null, false,
                    { closes++ }, {}, {}, {}, {}, {}, {}, {}, null)
            }
        }
        try {
            scene.awaitMcp { scene.hasText(name) }
            assertTrue(scene.mcpPaneHeight(name) <= 240)
            scene.showMcpText("Close")
            assertTrue(scene.text("Close").boundsInWindow.bottom <= 240)
            scene.click("Close")
            assertEquals(1, closes)
            scene.frame()
        } finally { scene.close() }
    } }

    test("MCP editor frame is strictly shorter than the original at identical content and font") { mcpScene { ports, child ->
        child.add()
        val editor = assertIs<McpSettingsDialog.Editing>(child.state.value.dialog)
        val compact = OffscreenScene.create(width = 1024, height = 900) {
            McpSettingsDialogHost(child, rememberComposeMcpDialogRenderer(), ports.environments)
        }
        val compactHeight = try {
            compact.awaitMcp { compact.hasText("Server name") }
            compact.mcpPaneHeight("Add MCP server")
        } finally { compact.close() }
        val baseline = OffscreenScene.create(width = 1024, height = 900) {
            McpEditorContent(editor, rememberComposeSettingsRenderer(), emptyList(), {}, {}, {}) { title, dismiss, body ->
                Dialog(dismiss) {
                    Surface(
                        Modifier.semantics { paneTitle = "Original MCP frame" },
                        shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Column(Modifier.widthIn(max = 760.dp).heightIn(max = 640.dp).padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            UiText(title, UiTextRole.Title)
                            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(8.dp)) { body() }
                        }
                    }
                }
            }
        }
        try {
            baseline.awaitMcp { baseline.hasText("Server name") }
            assertTrue(compactHeight < baseline.mcpPaneHeight("Original MCP frame"))
        } finally { baseline.close() }
        assertSame(editor.token, assertIs<McpSettingsDialog.Editing>(child.state.value.dialog).token)
    } }

    for ((width, height) in listOf(1024 to 768, 360 to 640, 320 to 240)) {
        for (fontScale in listOf(1f, 1.5f)) {
            test("MCP long forms and rejection remain reachable ${width}x$height font=$fontScale") { mcpScene { ports, child ->
                child.add()
                val token = assertIs<McpSettingsDialog.Editing>(child.state.value.dialog).token
                child.updateDraft(token) { it.copy(oauthEnabled = true) }
                val rejection = "Synthetic queue rejection with complete explanation. ".repeat(12)
                ports.failure = IllegalStateException(rejection)
                val scene = OffscreenScene.create(width = width, height = height) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                        McpSettingsDialogHost(child, rememberComposeMcpDialogRenderer(), ports.environments)
                    }
                }
                try {
                    scene.awaitMcp { scene.hasText("Server name") && scene.hasText("Scopes (comma separated)") }
                    assertTrue(scene.nodes().any {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Server name") == true &&
                            it.config.getOrNull(SemanticsProperties.Focused) == true
                    }, "The original editor focus remains on Server name.")
                    scene.editMcpField("Server name", "synthetic-server")
                    scene.editMcpField("URL", "https://example.invalid/mcp")
                    scene.focusMcpAction("Save")
                    scene.key(Key.Enter)
                    scene.awaitMcp("MCP editor rejected Save") { scene.hasText("Save MCP server: $rejection") }
                    assertSame(token, assertIs<McpSettingsDialog.Editing>(child.state.value.dialog).token)
                    assertTrue(ports.saved.isEmpty())
                    scene.focusMcpAction("Cancel")
                    assertTrue(scene.text("Cancel").boundsInWindow.height > 0 &&
                        scene.text("Cancel").boundsInWindow.bottom <= height)
                    scene.key(Key.Enter)
                    scene.awaitMcp("keyboard Cancel dismisses MCP editor") { child.state.value.dialog == McpSettingsDialog.Hidden }
                    assertEquals(1, ports.editReleases)
                    scene.frame()
                } finally { scene.close() }
            } }
        }
    }

    test("unavailable provider sign-in disables login without disabling MCP details") { offscreenTest {
        var logins = 0
        var edits = 0
        val scene = OffscreenScene.create {
            McpDetailsContent(
                mcpServer().copy(authentication = McpAuthenticationState.LoginRequired),
                onDismiss = {}, onEdit = { edits++ }, onDelete = {}, onSetEnabled = {},
                onLogin = { logins++ }, onCancelLogin = {}, onLogout = {}, onReconnect = {},
                loginAvailable = false,
            ) { _, _, content -> io.github.stream29.kodex.app.ui.UiColumn(content) }
        }
        try {
            scene.awaitMcp { scene.hasText("Log in") }
            scene.click("Log in")
            assertEquals(0, logins)
            scene.click("Edit")
            assertEquals(1, edits)
            assertTrue(scene.hasText("Provider sign-in is unavailable in this host. Use the Native client."))
        } finally { scene.close() }
    } }
    for ((auth, action) in listOf(
        McpAuthenticationState.LoginRequired to "Log in",
        McpAuthenticationState.Authorized to "Log out",
        McpAuthenticationState.Authorizing to "Cancel login",
    )) {
        test("shared MCP details $action expose only sanitized fields and bounded runtime actions") { offscreenTest {
            var calls = 0
            val server = mcpServer().copy(
                authentication = auth, status = McpServerSettingsStatus.Failed(McpClientFailureReason.Transport),
                oauth = McpOAuthSummary(null, true, "https://example.invalid/callback", null, null, null, emptyList()),
            )
            val scene = OffscreenScene.create {
                rememberComposeMcpDialogRenderer().Details(server, emptyList(), null, false,
                    {}, {}, {}, {}, { calls++ }, { calls++ }, { calls++ }, { calls++ }, null)
            }
            try {
                scene.awaitMcp { scene.hasText("Headers: Authorization (values hidden)") }
                assertTrue(scene.hasText("OAuth client secret: Configured"))
                assertTrue(scene.hasText("OAuth client: Dynamic registration pending"))
                assertTrue(scene.hasText("Reconnect"))
                for (other in listOf("Log in", "Log out", "Cancel login").filter { it != action }) assertFalse(scene.hasText(other))
                scene.showMcpText(action)
                scene.click(action)
                assertEquals(1, calls)
                scene.showMcpText("Reconnect")
                scene.click("Reconnect")
                assertEquals(2, calls)
                scene.frame()
            } finally { scene.close() }
        } }
    }
    test("MCP editor transport changes preserve inactive fields and same-frame edits retain Keep markers") { mcpScene { ports, child ->
        child.details("server")
        child.edit((child.state.value.dialog as McpSettingsDialog.Details).token)
        val scene = OffscreenScene.create { McpSettingsDialogHost(child, rememberComposeMcpDialogRenderer(), ports.environments) }
        try {
            scene.awaitMcp { scene.hasDescription("Transport: HTTP") }
            scene.editMcpField("Server name", " renamed-server ")
            scene.editMcpField("URL", "https://new.invalid/mcp")
            scene.editMcpField("Description", "Search docs")
            scene.clickDescription("Transport: HTTP")
            scene.awaitMcp { scene.hasDescription("Transport: stdio") }
            scene.clickDescription("Transport: stdio")
            scene.awaitMcp { scene.hasText("Command (shell)") }
            scene.editMcpField("Command (shell)", "cd '/fixture' && mcp-offline --flag 'two words'")
            val draft = (child.state.value.dialog as McpSettingsDialog.Editing).draft
            assertEquals(" renamed-server ", draft.name)
            assertEquals("https://new.invalid/mcp", draft.httpUrl)
            assertEquals("cd '/fixture' && mcp-offline --flag 'two words'", draft.command)
            assertEquals("Search docs", draft.description)
            scene.scrollMcpDialog(-10_000f)
            scene.clickDescription("Transport: stdio")
            scene.awaitMcp { scene.hasDescription("Transport: HTTP") }
            scene.clickDescription("Transport: HTTP")
            scene.awaitMcp { scene.hasText("URL") }
            scene.showMcpText("Save")
            scene.click("Save")
            scene.awaitMcp { child.state.value.dialog == McpSettingsDialog.Hidden }
            val saved = assertIs<McpServerDraft.StreamableHttp>(ports.saved.single())
            assertEquals("renamed-server", saved.serverName)
            assertEquals("https://new.invalid/mcp", saved.configuration.url)
            assertEquals("Search docs", saved.description)
            assertEquals<Map<String, McpSecretDraft>>(mapOf("Authorization" to McpSecretDraft.Keep), saved.configuration.headers)
            assertEquals("server", ports.servers.value.single().serverName)
            assertEquals(1, ports.editReleases)
        } finally { scene.close() }
        assertFalse(child.state.value.closed)
    } }
    test("stdio editor follows the live inventory and saves a shell command for an offline target") { mcpScene { ports, child ->
        val offline = EnvironmentDescriptor(
            EnvironmentId("windows-dev"), "Windows workstation", OsPlatform.Windows, "dev",
            EnvironmentCapabilities(), EnvironmentStatus.Offline,
        )
        val revoked = offline.copy(environmentId = EnvironmentId("revoked"), displayName = "Revoked target", status = EnvironmentStatus.Revoked)
        val online = offline.copy(environmentId = EnvironmentId("online"), displayName = "Online target", status = EnvironmentStatus.Online)
        ports.environments.value = listOf(revoked, online)
        child.add()
        val token = assertIs<McpSettingsDialog.Editing>(child.state.value.dialog).token
        child.updateDraft(token) { it.copy(name = "docs", transport = McpTransportKind.Stdio, command = "doc-server") }
        val scene = OffscreenScene.create(width = 1024, height = 768) {
            McpSettingsDialogHost(child, rememberComposeMcpDialogRenderer(), ports.environments)
        }
        val targetPrompt = "Target environment: Select an environment"
        val offlineLabel = "Target environment: Windows workstation (offline)"
        val command = """Set-Location -LiteralPath 'D:\docs\..\workspace'; doc-server --stdio"""
        try {
            scene.awaitMcp { scene.hasDescription(targetPrompt) }
            scene.clickDescription(targetPrompt)
            scene.awaitMcp { scene.hasDescription("Target environment: Online target") }
            assertFalse(scene.hasDescription("Target environment: Revoked target (revoked)"))
            ports.environments.value = listOf(offline, revoked, online)
            scene.awaitMcp { scene.hasDescription(offlineLabel) }
            scene.clickDescription(offlineLabel)
            scene.awaitMcp { assertIs<McpSettingsDialog.Editing>(child.state.value.dialog).draft.stdioEnvironmentId == "windows-dev" }
            scene.editMcpField("Description", "Local docs")
            scene.editMcpField("Command (shell)", command)
            assertFalse(scene.hasText("Working directory"))
            assertFalse(scene.hasText("Arguments (space separated)"))
            assertFalse(scene.hasText("Environment (KEY=value; use <keep> for stored values)"))
            scene.showMcpText("Save")
            scene.click("Save")
            scene.awaitMcp { child.state.value.dialog == McpSettingsDialog.Hidden }
            val saved = assertIs<McpServerDraft.Stdio>(ports.saved.single())
            assertEquals("windows-dev", saved.configuration.environmentId)
            assertEquals(command, saved.configuration.command)
            assertEquals("Local docs", saved.description)
        } finally { scene.close() }
    } }
    test("MCP summary and detail display description and distinct environment runtime states") { mcpScene { ports, child ->
        val initializing = McpManagedServerState(
            "docs", McpTransportKind.Stdio, true, McpAuthenticationState.NotConfigured,
            McpClientState.Initializing, 0, description = "Search docs", stdioEnvironmentId = "windows-dev",
        )
        ports.servers.value = listOf(initializing.asMcpServerSettingsState())
        val scene = OffscreenScene.create(width = 1024, height = 768) {
            McpSettingsPage(child, rememberComposeSettingsRenderer())
            McpSettingsDialogHost(child, rememberComposeMcpDialogRenderer(), ports.environments)
        }
        try {
            scene.awaitMcp {
                scene.hasText("docs") && scene.hasText("Initializing / syncing") && scene.hasText("Search docs")
            }
            scene.click("docs")
            scene.awaitMcp { scene.hasText("Description: Search docs") && scene.hasText("Status: Initializing / syncing") }
            assertTrue(scene.hasText("Target environment: windows-dev"))
            ports.environments.value = listOf(EnvironmentDescriptor(
                EnvironmentId("windows-dev"), "Windows workstation", OsPlatform.Windows, "dev",
                EnvironmentCapabilities(), EnvironmentStatus.Offline,
            ))
            scene.awaitMcp { scene.hasText("Target environment: Windows workstation (offline)") }
            for ((reason, label) in listOf(
                McpClientFailureReason.EnvironmentOffline to "Environment offline",
                McpClientFailureReason.EnvironmentUnsupported to "Environment unsupported",
            )) {
                ports.servers.value = listOf(initializing.copy(connection = McpClientState.Failed(reason)).asMcpServerSettingsState())
                scene.awaitMcp { scene.hasText("Status: $label") }
                assertFalse(scene.hasText("Status: Failed: Transport"))
            }
        } finally { scene.close() }
    } }
    test("MCP effect consumer survives page hiding and a late opening failure cannot cancel a newer login") { mcpScene { ports, child ->
        child.details("server")
        val token = (child.state.value.dialog as McpSettingsDialog.Details).token
        val visible = MutableStateFlow(true)
        val opening = CompletableDeferred<Unit>()
        var calls = 0
        val scene = OffscreenScene.create {
            McpSettingsEffects(child) {
                calls++
                if (calls == 1) { opening.await(); false } else true
            }
            if (visible.collectAsState().value) McpSettingsPage(child, rememberComposeSettingsRenderer())
        }
        try {
            scene.awaitMcp { scene.hasText("MCP servers") }
            child.login(token)
            scene.awaitMcp { calls == 1 }
            ports.logins.first().completion.complete(Unit)
            scene.awaitMcp { ports.logins.first().releases == 1 }
            child.login(token)
            scene.awaitMcp { ports.logins.size == 2 }
            child.hidePage()
            visible.value = false
            opening.complete(Unit)
            scene.awaitMcp { calls == 2 && !scene.hasText("MCP servers") }
            assertEquals(1, ports.logins.first().releases)
            assertEquals(0, ports.logins.first().cancellations)
            assertEquals(0, ports.logins.last().cancellations)
            assertEquals(McpAuthenticationState.LoginRequired, ports.servers.value.single().authentication)
            assertFalse(scene.hasText("https://example.invalid/authorize"))
        } finally { scene.close() }
    } }

    test("failed MCP launcher exposes only the active ephemeral URL for manual use") { mcpScene { ports, child ->
        child.details("server")
        val token = (child.state.value.dialog as McpSettingsDialog.Details).token
        val scene = OffscreenScene.create {
            McpSettingsEffects(child) { url -> error("Browser blocked the navigation to $url") }
            McpSettingsPage(child, rememberComposeSettingsRenderer())
            McpSettingsDialogHost(child, rememberComposeMcpDialogRenderer(), ports.environments)
        }
        try {
            scene.awaitMcp { scene.hasText("MCP servers") }
            child.login(token)
            scene.awaitMcp {
                scene.hasText("https://example.invalid/authorize") &&
                    scene.hasText("Could not open the browser: IllegalStateException: Browser blocked the navigation to <redacted>")
            }
            assertTrue(scene.hasText("Open"))
            assertTrue(scene.hasText("Copy"))
            assertTrue(scene.hasText("Cancel login"))
            assertFalse(scene.hasText("Cancel manual authorization"))
            assertEquals(0, ports.logins.single().releases)
            ports.logins.single().completion.complete(Unit)
            scene.awaitMcp { ports.logins.single().releases == 1 && !scene.hasText("https://example.invalid/authorize") }
        } finally { scene.close() }
    } }

    test("MCP list omits the healthy badge, shows the first description line, and opens details") { offscreenTest {
        var opened: String? = null
        val server = mcpServer().copy(
            serverName = "docs-mcp",
            status = McpServerSettingsStatus.Healthy(toolCount = 3),
            description = "Search project docs\nSecond line should stay hidden",
        )
        val scene = OffscreenScene.create(width = 640, height = 360) {
            McpSettingsContent(
                servers = listOf(server),
                renderer = rememberComposeSettingsRenderer(),
                onAdd = {},
                onOpenDetails = { opened = it.serverName },
            )
        }
        try {
            scene.awaitMcp { scene.hasText("docs-mcp") }
            val nameBounds = scene.text("docs-mcp").boundsInWindow
            assertFalse(scene.hasText("Healthy (3 tools)"))
            val descriptionBounds = scene.text("Search project docs").boundsInWindow
            assertFalse(scene.hasText("Second line should stay hidden"))
            assertTrue(descriptionBounds.top >= nameBounds.bottom, "Description should sit below the name")
            scene.click("docs-mcp")
            assertEquals("docs-mcp", opened)
        } finally { scene.close() }
    } }
}

private fun OffscreenScene.editMcpField(label: String, text: String) {
    val root = nodes().first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
    fun action(node: SemanticsNode): ((AnnotatedString) -> Boolean)? =
        node.config.getOrNull(SemanticsActions.SetText)?.action ?: node.children.firstNotNullOfOrNull(::action)
    assertTrue(assertNotNull(action(root))(AnnotatedString(text)))
}

private suspend fun OffscreenScene.awaitMcp(label: String = "MCP state", until: () -> Boolean) {
    // Focused text inputs keep their caret animation running after the asserted state is ready.
    settle(label, waitForIdle = false, until = until)
}

private suspend fun OffscreenScene.scrollMcpDialog(delta: Float) {
    val scroller = nodes().first {
        it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null &&
            it.config.getOrNull(SemanticsActions.ScrollBy) != null
    }
    val range = assertNotNull(scroller.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
    val target = (range.value() + delta).coerceIn(0f, range.maxValue())
    assertNotNull(scroller.config.getOrNull(SemanticsActions.ScrollBy)?.action)(0f, delta)
    awaitMcp("MCP scroll reaches $target") { kotlin.math.abs(range.value() - target) < 1f }
}

private suspend fun OffscreenScene.focusMcpAction(label: String) {
    var tabs = 0
    while (!overlayTextFocused(label) && tabs++ < 30) {
        key(Key.Tab, shift = true)
        awaitMcp("MCP keyboard traversal to $label at tab $tabs") { true }
    }
    awaitMcp("Focused $label is revealed") {
        overlayTextFocused(label) && hasText(label) && text(label).boundsInWindow.height > 0
    }
    assertTrue(overlayTextFocused(label), "Keyboard focus reaches $label")
    assertTrue(text(label).boundsInWindow.height > 0, "Focused $label remains visible")
}

private suspend fun OffscreenScene.showMcpText(label: String) {
    fun visible() = hasText(label) && text(label).boundsInWindow.height > 0 && text(label).boundsInWindow.width > 0
    if (visible()) return
    val scrollers = nodes().filter {
        it.config.getOrNull(SemanticsActions.ScrollBy) != null &&
            it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null
    }
    for (scroller in scrollers) {
        val scroll = assertNotNull(scroller.config.getOrNull(SemanticsActions.ScrollBy)?.action)
        val range = assertNotNull(scroller.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
        for (delta in listOf(-10_000f, 10_000f)) {
            val target = (range.value() + delta).coerceIn(0f, range.maxValue())
            scroll(0f, delta)
            awaitMcp("MCP scroll reveals $label") { kotlin.math.abs(range.value() - target) < 1f }
            if (visible()) return
        }
    }
    error("MCP dialog control is not visible: $label")
}

private fun OffscreenScene.mcpPaneHeight(title: String): Float = nodes().single {
    it.config.getOrNull(SemanticsProperties.PaneTitle) == title
}.boundsInRoot.height

private suspend fun mcpScene(block: suspend (McpPorts, McpSettingsViewModel) -> Unit) = offscreenTest {
    val ports = McpPorts()
    val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
    val child = createMcpSettingsViewModel(ports, owner)
    try { block(ports, child) } finally { child.close(); owner.coroutineContext.job.cancelAndJoin() }
}

private fun mcpServer(): McpServerSettingsState = McpServerSettingsState(
    "server", McpTransportKind.StreamableHttp, true, McpAuthenticationState.LoginRequired,
    McpServerSettingsStatus.Connecting, headerNames = listOf("Authorization"), streamableHttpUrl = "https://example.invalid/mcp",
)

internal class McpPorts : McpSettingsDependencies {
    val environments = MutableStateFlow<List<EnvironmentDescriptor>>(emptyList())
    override val servers = MutableStateFlow(listOf(mcpServer()))
    var failure: Exception? = null
    val saved = mutableListOf<McpServerDraft>()
    val logins = mutableListOf<Login>()
    var editReleases = 0
    override fun captureEditor(serverName: String?): McpEditHandle = object : McpEditHandle {
        override val originalName = serverName
        override val initialDraft = if (serverName == null) null else McpServerDraft.StreamableHttp(
            serverName, configuration = McpStreamableHttpDraft("https://example.invalid/mcp", mapOf("Authorization" to McpSecretDraft.Keep)),
        )
        override suspend fun save(draft: McpServerDraft) {
            failure?.let { throw it }
            saved += draft
        }
        private var released = false
        override fun release() { if (!released) { released = true; editReleases++ } }
    }
    override fun captureServer(serverName: String): McpServerHandle? = null
    override suspend fun startLogin(serverName: String, interactionScope: CoroutineScope): McpSettingsLogin =
        Login(serverName).also(logins::add)
    override suspend fun reconnect(serverName: String) = Unit
    override suspend fun logout(serverName: String) = Unit
    override fun reportFailure(failure: Throwable) { throw AssertionError("Unexpected global MCP failure", failure) }
    class Login(override val serverName: String) : McpSettingsLogin {
        override val authorizationUrl = "https://example.invalid/authorize"
        val completion = CompletableDeferred<Unit>()
        var cancellations = 0
        var releases = 0
        override suspend fun awaitCompletion() { completion.await() }
        override fun cancel() { if (cancellations == 0) cancellations++ }
        override fun release() { if (releases == 0) releases++ }
    }
}
