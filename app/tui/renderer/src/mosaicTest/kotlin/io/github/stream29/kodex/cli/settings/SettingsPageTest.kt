package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDependencies
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog
import io.github.stream29.kodex.app.environmentsettings.EnvironmentShellFormMode
import io.github.stream29.kodex.app.environmentsettings.createEnvironmentSettingsViewModel
import io.github.stream29.kodex.app.providerssettings.ProvidersDialog
import io.github.stream29.kodex.app.providerssettings.ProvidersRoute
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsDataSource
import io.github.stream29.kodex.app.providerssettings.createProvidersSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.app.ui.UiChoiceOption
import io.github.stream29.kodex.cli.components.TuiDialog
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSource
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

val settingsPageTest by testSuite {
    test("navigationOrderAndLabelsAreStable") {
        assertEquals(
            listOf(
                "General",
                "Environments",
                "Context sources",
                "Providers",
                "Access / Security",
                "MCP",
                "Hooks",
                "Current session",
                "New session",
            ),
            SettingsPage.entries.map { page -> page.settingsLabel() },
        )
    }

    test("EnvironmentSettingsPage lists only name and status, hides ID, and supports details, edit, and remove") {
        runMosaicTest {
            state.size.value = Terminal.Size(100, 28)
            val scope = CoroutineScope(currentCoroutineContext())
            val environments = MutableStateFlow(
                listOf(
                    EnvironmentDescriptor(
                        EnvironmentId("env-uuid-1"), "Workshop", OsPlatform.Linux, "workshop-box",
                        EnvironmentCapabilities(mcpStdio = true), EnvironmentStatus.Offline,
                    ),
                    EnvironmentDescriptor(
                        environmentId = EnvironmentId("env-uuid-2"),
                        displayName = "MacBook Pro",
                        osPlatform = OsPlatform.Macos,
                        hostname = "mac.local",
                        capabilities = EnvironmentCapabilities(),
                        status = EnvironmentStatus.Revoked,
                        lastHeartbeatEpochMillis = 10_000L,
                    ),
                ),
            )
            val revokedIds = mutableListOf<EnvironmentId>()
            val renamed = mutableListOf<Pair<EnvironmentId, String>>()
            val viewModel = createEnvironmentSettingsViewModel(
                object : EnvironmentSettingsDependencies {
                    override val environments = environments
                    override suspend fun revoke(environmentId: EnvironmentId): Boolean {
                        revokedIds += environmentId
                        environments.value = environments.value.map {
                            if (it.environmentId == environmentId) it.copy(status = EnvironmentStatus.Revoked) else it
                        }
                        return true
                    }
                    override suspend fun rename(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor {
                        renamed += environmentId to displayName
                        lateinit var updated: EnvironmentDescriptor
                        environments.value = environments.value.map {
                            if (it.environmentId == environmentId) it.copy(displayName = displayName).also { d -> updated = d } else it
                        }
                        return updated
                    }
                    override suspend fun createConnectCommand(
                        displayName: String?,
                        foreground: Boolean,
                    ): io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand =
                        io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand(
                            unixCommand = "curl -fsSL https://kodex.example/connect.sh | sh -s -- --token tui_tok",
                            windowsCommand = "& ([scriptblock]::Create((irm 'https://kodex.example/connect.ps1'))) -Token 'tui_tok'",
                            expiresAt = kotlin.time.Instant.fromEpochSeconds(1_800_000_000),
                            displayName = displayName,
                            foreground = foreground,
                        )
                },
                scope,
            )
            try {
                var snapshot = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(24)) {
                            Box(Modifier.width(100).height(24)) {
                                EnvironmentSettingsPage(viewModel, MosaicSettingsRenderer())
                                EnvironmentSettingsDialogHost(viewModel, MosaicEnvironmentDialogs(this))
                            }
                        }
                    }
                }
                assertTrue("Execution environments" in snapshot, snapshot)
                assertTrue("Workshop (offline)" in snapshot, snapshot)
                assertFalse("env-uuid-1" in snapshot, snapshot)
                assertFalse("workshop-box" in snapshot, snapshot)
                assertFalse("MacBook Pro" in snapshot, snapshot)

                // Open details dialog by clicking the Workshop entry
                val lines = snapshot.lines()
                val entryRow = lines.indexOfFirst { "Workshop" in it }
                assertTrue(entryRow >= 0, snapshot)
                val entryCol = lines[entryRow].indexOf("Workshop") + 1
                sendMouseEvent(MouseEvent(entryCol, entryRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                try { awaitSnapshot() } catch (_: TimeoutCancellationException) { }
                sendMouseEvent(MouseEvent(entryCol, entryRow, MouseEvent.Type.Release))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Hostname: workshop-box" in snapshot) return@repeat
                }
                assertTrue("Hostname: workshop-box" in snapshot, snapshot)
                assertTrue("MCP stdio: Supported" in snapshot, snapshot)
                assertFalse("env-uuid-1" in snapshot, snapshot)
                assertTrue("[Remove]" in snapshot, snapshot)

                // Click [Remove] -> opens confirmation dialog -> click [Remove] to confirm
                val detailLines = snapshot.lines()
                val removeRow = detailLines.indexOfFirst { "[Remove]" in it }
                assertTrue(removeRow >= 0, snapshot)
                val removeCol = detailLines[removeRow].indexOf("[Remove]") + 1
                sendMouseEvent(MouseEvent(removeCol, removeRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                try { awaitSnapshot() } catch (_: TimeoutCancellationException) { }
                sendMouseEvent(MouseEvent(removeCol, removeRow, MouseEvent.Type.Release))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Remove 'Workshop'?" in snapshot) return@repeat
                }
                assertTrue("Remove 'Workshop'?" in snapshot, snapshot)

                val confirmLines = snapshot.lines()
                val confirmRow = confirmLines.indexOfFirst { "[Remove]" in it }
                assertTrue(confirmRow >= 0, snapshot)
                val confirmCol = confirmLines[confirmRow].indexOf("[Remove]") + 1
                sendMouseEvent(MouseEvent(confirmCol, confirmRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                try { awaitSnapshot() } catch (_: TimeoutCancellationException) { }
                sendMouseEvent(MouseEvent(confirmCol, confirmRow, MouseEvent.Type.Release))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("No execution environments available" in snapshot) return@repeat
                }
                assertEquals(listOf(EnvironmentId("env-uuid-1")), revokedIds)
                assertTrue("No execution environments available" in snapshot, snapshot)
                assertTrue("[Connect]" in snapshot, snapshot)

                // Click [Connect] -> opens Connect remote environment modal -> click [Generate command]
                val connectLines = snapshot.lines()
                val connectRow = connectLines.indexOfFirst { "[Connect]" in it }
                assertTrue(connectRow >= 0, snapshot)
                val connectCol = connectLines[connectRow].indexOf("[Connect]") + 1
                sendMouseEvent(MouseEvent(connectCol, connectRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                try { awaitSnapshot() } catch (_: TimeoutCancellationException) { }
                sendMouseEvent(MouseEvent(connectCol, connectRow, MouseEvent.Type.Release))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Connect remote environment" in snapshot) return@repeat
                }
                assertTrue("Connect remote environment" in snapshot, snapshot)
                val genLines = snapshot.lines()
                val genRow = genLines.indexOfFirst { "[Generate command]" in it }
                assertTrue(genRow >= 0, snapshot)
                val genCol = genLines[genRow].indexOf("[Generate command]") + 1
                sendMouseEvent(MouseEvent(genCol, genRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                try { awaitSnapshot() } catch (_: TimeoutCancellationException) { }
                sendMouseEvent(MouseEvent(genCol, genRow, MouseEvent.Type.Release))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("tui_tok" in snapshot) return@repeat
                }
                assertTrue("tui_tok" in snapshot, snapshot)
                assertTrue("[Copy Unix command]" in snapshot, snapshot)
                assertTrue("[Copy PowerShell command]" in snapshot, snapshot)
            } finally {
                viewModel.close()
            }
        }
    }

    test("ProvidersSettingsPage U2 renders L1 overview, drills into L2 detail, shows live rule preview, and handles Escape layers on 84-column TUI") {
        runMosaicTest {
            state.size.value = Terminal.Size(84, 52)
            val scope = CoroutineScope(currentCoroutineContext())
            val relay = ProviderSummary(
                id = "relay-tui",
                label = "Relay TUI",
                protocol = ProviderProtocol.CodexApi,
                capabilities = setOf(ProviderCapability.Llm),
                compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
                baseUrl = "https://code4ai.top/v1",
                apiKeyMasked = "sk-...9999",
                generation = 1L,
                updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
            )
            val catalogs = MutableStateFlow(
                listOf(
                    ProviderCatalogEntry(
                        provider = relay,
                        baseModels = listOf(
                            ModelInfo(OpenAiModelId("gpt-5.4"), "GPT 5.4", contextWindow = 272_000L),
                        ),
                        catalogStatus = ModelCatalogStatus(ModelCatalogSource.Remote, 1),
                    ),
                ),
            )
            val routing = MutableStateFlow(ToolRoutingSettings())
            val envs = MutableStateFlow<List<EnvironmentDescriptor>>(emptyList())
            val viewModel = createProvidersSettingsViewModel(
                object : ProvidersSettingsDataSource {
                    override val providerCatalogs = catalogs
                    override val toolRouting = routing
                    override val environments = envs
                    override fun openChatGptOAuthLogin(target: OpenAiOAuthTarget) = Unit
                    override suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary = error("unused")
                    override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary = error("unused")
                    override suspend fun deleteProvider(providerId: String): Boolean = true
                    override suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult =
                        TestProviderConnectionResult(ok = true, modelCount = 1, latencyMs = 12L)
                    override suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult =
                        ModelCatalogRefreshResult(ModelCatalogRefreshOutcome.Succeeded, ModelCatalogStatus(ModelCatalogSource.Remote, 1))
                    override fun observeProviderAccountUsage(providerId: String): Flow<SettingsAccountUsageState> = emptyFlow()
                    override suspend fun refreshProviderAccountUsage(providerId: String) = Unit
                    override suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome =
                        error("unused")
                    override suspend fun listAcpClientConfigs(): List<AcpClientConfig> = emptyList()
                    override fun observeAcpClientAccountUsage(clientId: String) =
                        emptyFlow<io.github.stream29.kodex.acp.contract.AcpAccountUsageState>()
                    override suspend fun refreshAcpClientAccountUsage(clientId: String, maxAgeSeconds: Long?) = Unit
                    override suspend fun upsertAcpClientConfig(
                        id: String?, name: String, environmentId: String, command: String,
                        args: List<String>, defaults: Map<String, String>,
                    ): AcpClientConfig = error("unused")
                    override suspend fun deleteAcpClientConfig(id: String): Boolean = true
                    override suspend fun probeAcpClientConfigOptions(id: String): AcpClientConfig = error("unused")
                    override fun admitToolRouting(expected: ToolRoutingSettings, requested: ToolRoutingSettings) = Unit
                    override fun reportFailure(failure: Throwable) { throw AssertionError(failure) }
                },
                scope,
            )
            var dismissed = 0
            try {
                var snapshot = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(84).height(52)) {
                            Box(Modifier.width(84).height(52)) {
                                val renderer = androidx.compose.runtime.remember { MosaicSettingsRenderer() }
                                TuiDialog(
                                    onDismissRequest = { dismissed++ },
                                    onEscapeRequest = { if (!viewModel.handleEscape()) dismissed++ },
                                    modifier = Modifier.width(80).height(48),
                                ) {
                                    ProvidersSettingsPage(viewModel, renderer)
                                }
                                ProvidersSettingsDialogHost(
                                    viewModel = viewModel,
                                    renderer = renderer,
                                    frame = { title, dismiss, content ->
                                        SettingsModalDialogFrame(title, 72, dismiss, content, scrollContent = true)
                                    },
                                    usageResetFrame = { title, dismiss, content ->
                                        SettingsModalDialogFrame(title, 72, dismiss, content)
                                    },
                                )
                            }
                        }
                    }
                }
                assertTrue("Relay TUI" in snapshot, snapshot)
                assertTrue("code4ai.top" in snapshot, snapshot)
                assertTrue("ACP clients" in snapshot, snapshot)
                assertTrue("Tool routing" in snapshot, snapshot)
                assertFalse(0x00B7.toChar() in snapshot, snapshot)

                // Click provider entry to drill into L2 ProviderDetail
                val overviewLines = snapshot.lines()
                val providerRow = overviewLines.indexOfFirst { "Relay TUI" in it }
                assertTrue(providerRow >= 0, snapshot)
                val providerCol = overviewLines[providerRow].indexOf("Relay TUI") + 1
                sendMouseEvent(MouseEvent(providerCol, providerRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                try { awaitSnapshot() } catch (_: TimeoutCancellationException) { }
                sendMouseEvent(MouseEvent(providerCol, providerRow, MouseEvent.Type.Release))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("← Providers" in snapshot) return@repeat
                }
                assertTrue("← Providers" in snapshot, snapshot)
                assertTrue("Connection" in snapshot, snapshot)
                assertTrue("Capabilities" in snapshot, snapshot)
                assertTrue("Compaction" in snapshot, snapshot)
                assertTrue("Models" in snapshot, snapshot)
                assertTrue("Danger zone" in snapshot, snapshot)
                assertFalse(0x00B7.toChar() in snapshot, snapshot)

                // Open Rule modal and verify live preview
                viewModel.openAddRule(relay.id)
                val ruleDlg = assertIs<ProvidersDialog.EditRule>(viewModel.state.value.dialog)
                viewModel.updateRuleDraft(ruleDlg.token) { it.copy(pattern = "gpt-5*", contextWindowText = "256k") }
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("256,000" in snapshot && "1/1 matched" in snapshot) return@repeat
                }
                assertTrue("256,000" in snapshot, snapshot)
                assertTrue("Live preview (1/1 matched)" in snapshot, snapshot)

                // Escape layer 1: closes modal -> stays on ProviderDetail
                sendKeyEvent(KeyboardEvent(codepoint = 27))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if (viewModel.state.value.dialog == ProvidersDialog.Hidden) return@repeat
                }
                assertEquals(ProvidersDialog.Hidden, viewModel.state.value.dialog)
                assertEquals(ProvidersRoute.ProviderDetail(relay.id), viewModel.state.value.route)
                assertEquals(0, dismissed)

                // Focus back button and press Escape layer 2: returns from ProviderDetail -> Overview
                assertTrue(viewModel.handleEscape())
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Tool routing" in snapshot) return@repeat
                }
                assertEquals(ProvidersRoute.Overview, viewModel.state.value.route)
                assertEquals(relay.id, viewModel.state.value.returnFocusProviderId)
                assertEquals(0, dismissed)

                // Escape layer 3: originating row auto-focused on Overview, Escape dismisses popup
                sendKeyEvent(KeyboardEvent(codepoint = 27))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if (dismissed == 1) return@repeat
                }
                assertEquals(1, dismissed)
            } finally {
                viewModel.close()
            }
        }
    }

    test("EnvironmentSettingsPage Details manages shells with Refresh, default override, minimal Derived Python lock, and Remove") {
        runMosaicTest {
            state.size.value = Terminal.Size(100, 42)
            val scope = CoroutineScope(currentCoroutineContext())
            val envId = EnvironmentId("env-tui-shells")
            val environments = MutableStateFlow(
                listOf(
                    EnvironmentDescriptor(
                        environmentId = envId,
                        displayName = "Dev Box",
                        osPlatform = OsPlatform.Linux,
                        hostname = "dev.local",
                        capabilities = EnvironmentCapabilities(),
                        status = EnvironmentStatus.Online,
                    ),
                ),
            )
            var catalog = EnvironmentShellCatalog(
                environmentId = envId,
                osPlatform = OsPlatform.Linux,
                defaultShell = "bash",
                hostDefaultShell = "bash",
                shells = listOf(
                    EnvironmentShellDescriptor(
                        name = "bash",
                        kind = ShellKind.Bash,
                        source = EnvironmentShellSource.AutoDetected,
                        spec = ShellLaunchSpec.Direct("/bin/bash"),
                        version = "5.2",
                        isDefault = true,
                    ),
                    EnvironmentShellDescriptor(
                        name = "python",
                        kind = ShellKind.Python,
                        source = EnvironmentShellSource.AutoDetected,
                        spec = ShellLaunchSpec.Direct("/usr/bin/python3"),
                        version = "3.12",
                    ),
                    EnvironmentShellDescriptor(
                        name = "ml-py",
                        kind = ShellKind.Python,
                        source = EnvironmentShellSource.Registered,
                        spec = ShellLaunchSpec.Derived("python", "import math"),
                        description = "ML python",
                    ),
                ),
            )
            val viewModel = createEnvironmentSettingsViewModel(
                object : EnvironmentSettingsDependencies {
                    override val environments = environments
                    override suspend fun revoke(environmentId: EnvironmentId): Boolean = true
                    override suspend fun rename(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor =
                        environments.value.single()
                    override suspend fun createConnectCommand(
                        displayName: String?,
                        foreground: Boolean,
                    ): io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand = error("unused")
                    override suspend fun listShells(environmentId: EnvironmentId): EnvironmentShellCatalog = catalog
                    override suspend fun refreshShells(environmentId: EnvironmentId): EnvironmentShellCatalog {
                        catalog = catalog.copy(
                            shells = catalog.shells + EnvironmentShellDescriptor(
                                name = "zsh",
                                kind = ShellKind.Zsh,
                                source = EnvironmentShellSource.AutoDetected,
                                spec = ShellLaunchSpec.Direct("/bin/zsh"),
                                version = "5.9",
                            ),
                        )
                        return catalog
                    }
                    override suspend fun setDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog {
                        val nextDefault = request.name ?: catalog.hostDefaultShell
                        catalog = catalog.copy(
                            defaultShellOverride = request.name,
                            defaultShell = nextDefault,
                            shells = catalog.shells.map { it.copy(isDefault = it.name == nextDefault) },
                        )
                        return catalog
                    }
                    override suspend fun upsertShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog {
                        val desc = EnvironmentShellDescriptor(
                            name = request.name,
                            kind = request.kind,
                            source = EnvironmentShellSource.Registered,
                            spec = request.spec,
                            description = request.description,
                            isDefault = catalog.defaultShell == request.name,
                        )
                        catalog = catalog.copy(shells = catalog.shells.filterNot { it.name == request.name } + desc)
                        return catalog
                    }
                    override suspend fun deleteShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog {
                        val nextOverride = catalog.defaultShellOverride?.takeUnless { it == request.name }
                        val nextDefault = nextOverride ?: catalog.hostDefaultShell
                        catalog = catalog.copy(
                            defaultShellOverride = nextOverride,
                            defaultShell = nextDefault,
                            shells = catalog.shells.filterNot { it.name == request.name }.map { it.copy(isDefault = it.name == nextDefault) },
                        )
                        return catalog
                    }
                },
                scope,
            )
            try {
                var snapshot = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(38)) {
                            Box(Modifier.width(100).height(38)) {
                                EnvironmentSettingsPage(viewModel, MosaicSettingsRenderer())
                                EnvironmentSettingsDialogHost(viewModel, MosaicEnvironmentDialogs(this))
                            }
                        }
                    }
                }
                assertTrue("Dev Box" in snapshot, snapshot)
                assertFalse(0x00B7.toChar() in snapshot, snapshot)

                viewModel.details(envId)
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("ml-py (python, Registered)" in snapshot) return@repeat
                }
                assertTrue("Shells" in snapshot, snapshot)
                assertTrue("[Refresh]" in snapshot, snapshot)
                assertTrue("[Add shell]" in snapshot, snapshot)
                assertTrue("Default shell: bash (host default)" in snapshot, snapshot)
                assertTrue("bash (bash, Auto-detected, default)" in snapshot, snapshot)
                assertTrue("python (python, Auto-detected)" in snapshot, snapshot)
                assertTrue("ml-py (python, Registered)" in snapshot, snapshot)
                assertFalse(0x00B7.toChar() in snapshot, snapshot)

                // Refresh discovers zsh
                val details = assertIs<EnvironmentSettingsDialog.Details>(viewModel.state.value.dialog)
                viewModel.refreshShells(details.token)
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("zsh (zsh, Auto-detected)" in snapshot) return@repeat
                }
                assertTrue("zsh (zsh, Auto-detected)" in snapshot, snapshot)

                // Set default override + reset to host default
                viewModel.setDefaultShell(details.token, "python")
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("[Reset to host default]" in snapshot) return@repeat
                }
                assertTrue("[Reset to host default]" in snapshot, snapshot)
                viewModel.setDefaultShell(details.token, null)
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Default shell: bash (host default)" in snapshot) return@repeat
                }
                assertFalse("[Reset to host default]" in snapshot, snapshot)

                // Add shell -> Direct shows env/login -> Derived with python base locks Kind and omits env/login
                viewModel.addShell(details.token)
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Add shell" in snapshot && "Login mode" in snapshot) return@repeat
                }
                assertTrue("Environment variables (KEY=VALUE, one per line)" in snapshot, snapshot)
                assertTrue("Login mode" in snapshot, snapshot)

                val editor = assertIs<EnvironmentSettingsDialog.EditingShell>(viewModel.state.value.dialog)
                viewModel.updateShellDraft(editor.token) {
                    it.copy(name = "py-tui", mode = EnvironmentShellFormMode.Derived, base = "python", script = "import sys")
                }
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Init script" in snapshot && "Locked to Python" in snapshot) return@repeat
                }
                assertTrue("Locked to Python because base shell 'python' is Python." in snapshot, snapshot)
                assertFalse("Environment variables (KEY=VALUE, one per line)" in snapshot, snapshot)
                assertFalse("Login mode" in snapshot, snapshot)
                assertFalse(0x00B7.toChar() in snapshot, snapshot)

                viewModel.saveShell(editor.token)
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("py-tui (python, Registered)" in snapshot) return@repeat
                }
                assertTrue("py-tui (python, Registered)" in snapshot, snapshot)

                // Delete registered shell
                val afterSave = assertIs<EnvironmentSettingsDialog.Details>(viewModel.state.value.dialog)
                viewModel.requestDeleteShell(afterSave.token, "ml-py")
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Remove shell 'ml-py' from 'Dev Box'?" in snapshot) return@repeat
                }
                val deleting = assertIs<EnvironmentSettingsDialog.DeletingShell>(viewModel.state.value.dialog)
                viewModel.confirmDeleteShell(deleting.token)
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("ml-py (python, Registered)" !in snapshot && "py-tui (python, Registered)" in snapshot) return@repeat
                }
                assertFalse("ml-py (python, Registered)" in snapshot, snapshot)
                assertFalse(0x00B7.toChar() in snapshot, snapshot)
            } finally {
                viewModel.close()
            }
        }
    }

    test("ProvidersSettingsPage EditAcpClient locks Environment Choice on edit, enables it on add, edits launch fields, and shows save feedback") {
        runMosaicTest {
            state.size.value = Terminal.Size(96, 56)
            val scope = CoroutineScope(currentCoroutineContext())
            val envs = MutableStateFlow(
                listOf(
                    EnvironmentDescriptor(
                        EnvironmentId("env-1"), "MacBook", OsPlatform.Macos, "mac.local",
                        EnvironmentCapabilities(), EnvironmentStatus.Online,
                    ),
                    EnvironmentDescriptor(
                        EnvironmentId("env-2"), "Linux Box", OsPlatform.Linux, "linux.local",
                        EnvironmentCapabilities(), EnvironmentStatus.Online,
                    ),
                ),
            )
            val cachedOption = AcpConfigOption(
                id = "model",
                name = "Model",
                currentValue = "m1",
                options = listOf(AcpConfigChoice("m1", "M1")),
            )
            val clients = mutableListOf(
                AcpClientConfig(
                    id = "acp-1",
                    name = "Local AGY",
                    environmentId = "env-1",
                    environmentName = "MacBook",
                    command = "agy",
                    args = listOf("acp"),
                    defaults = mapOf("model" to "m1"),
                    cachedConfigOptions = listOf(cachedOption),
                    online = true,
                    updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
                ),
            )
            val viewModel = createProvidersSettingsViewModel(
                object : ProvidersSettingsDataSource {
                    override val providerCatalogs = MutableStateFlow<List<ProviderCatalogEntry>>(emptyList())
                    override val toolRouting = MutableStateFlow(ToolRoutingSettings())
                    override val environments = envs
                    override fun openChatGptOAuthLogin(target: OpenAiOAuthTarget) = Unit
                    override suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary = error("unused")
                    override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary = error("unused")
                    override suspend fun deleteProvider(providerId: String): Boolean = true
                    override suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult = error("unused")
                    override suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult = error("unused")
                    override fun observeProviderAccountUsage(providerId: String): Flow<SettingsAccountUsageState> = emptyFlow()
                    override suspend fun refreshProviderAccountUsage(providerId: String) = Unit
                    override suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome = error("unused")
                    override suspend fun listAcpClientConfigs(): List<AcpClientConfig> = clients.toList()
                    override fun observeAcpClientAccountUsage(clientId: String) =
                        emptyFlow<io.github.stream29.kodex.acp.contract.AcpAccountUsageState>()
                    override suspend fun refreshAcpClientAccountUsage(clientId: String, maxAgeSeconds: Long?) = Unit
                    override suspend fun upsertAcpClientConfig(
                        id: String?, name: String, environmentId: String, command: String,
                        args: List<String>, defaults: Map<String, String>,
                    ): AcpClientConfig {
                        val existing = id?.let { target -> clients.firstOrNull { it.id == target } }
                        val sameLaunch = existing != null &&
                            existing.environmentId == environmentId &&
                            existing.command == command &&
                            existing.args == args
                        val envName = envs.value.firstOrNull { it.environmentId.value == environmentId }?.displayName ?: environmentId
                        val saved = AcpClientConfig(
                            id = id ?: "acp-new",
                            name = name,
                            environmentId = environmentId,
                            environmentName = envName,
                            command = command,
                            args = args,
                            defaults = defaults,
                            cachedConfigOptions = if (sameLaunch) existing.cachedConfigOptions else emptyList(),
                            online = true,
                            updatedAt = kotlin.time.Instant.fromEpochMilliseconds(1),
                        )
                        clients.removeAll { it.id == saved.id }
                        clients += saved
                        return saved
                    }
                    override suspend fun deleteAcpClientConfig(id: String): Boolean = true
                    override suspend fun probeAcpClientConfigOptions(id: String): AcpClientConfig = clients.first { it.id == id }
                    override fun admitToolRouting(expected: ToolRoutingSettings, requested: ToolRoutingSettings) = Unit
                    override fun reportFailure(failure: Throwable) { throw AssertionError(failure) }
                },
                scope,
            )
            var lastEnvChoiceEnabled: Boolean? = null
            try {
                var snapshot = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(96).height(56)) {
                            Box(Modifier.width(96).height(56)) {
                                val mosaic = androidx.compose.runtime.remember { MosaicSettingsRenderer() }
                                val renderer = androidx.compose.runtime.remember(mosaic) {
                                    object : PasswordSettingsRenderer by mosaic {
                                        @Composable
                                        override fun Choice(
                                            fieldKey: String,
                                            label: String,
                                            options: List<UiChoiceOption>,
                                            selectedKey: String,
                                            onSelect: (String) -> Unit,
                                            enabled: Boolean,
                                            supportingText: String?,
                                        ) {
                                            if (label == "Environment") lastEnvChoiceEnabled = enabled
                                            mosaic.Choice(fieldKey, label, options, selectedKey, onSelect, enabled, supportingText)
                                        }
                                    }
                                }
                                TuiDialog(
                                    onDismissRequest = {},
                                    onEscapeRequest = { viewModel.handleEscape() },
                                    modifier = Modifier.width(92).height(52),
                                ) {
                                    ProvidersSettingsPage(viewModel, renderer)
                                }
                                ProvidersSettingsDialogHost(
                                    viewModel = viewModel,
                                    renderer = renderer,
                                    frame = { title, dismiss, content ->
                                        SettingsModalDialogFrame(title, 82, dismiss, content, scrollContent = true)
                                    },
                                    usageResetFrame = { title, dismiss, content ->
                                        SettingsModalDialogFrame(title, 82, dismiss, content)
                                    },
                                )
                                with(mosaic) { Menus() }
                            }
                        }
                    }
                }
                viewModel.showPage()
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Local AGY" in snapshot) return@repeat
                }
                assertTrue("Local AGY" in snapshot, snapshot)
                assertFalse(0x00B7.toChar() in snapshot, snapshot)

                // 1) Add mode enables the real Environment Choice.
                viewModel.openAddAcpClient()
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Add ACP client" in snapshot && lastEnvChoiceEnabled == true) return@repeat
                }
                assertEquals(true, lastEnvChoiceEnabled)
                assertFalse("To change the environment, add a new ACP client." in snapshot, snapshot)
                assertTrue(viewModel.handleEscape())

                // 2) Edit mode disables Environment Choice, renders clear notes, allows editing Name/Command/Arguments/Defaults & saving.
                viewModel.openEditAcpClient("acp-1")
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Edit ACP client" in snapshot && lastEnvChoiceEnabled == false) return@repeat
                }
                assertEquals(false, lastEnvChoiceEnabled)
                assertTrue("To change the environment, add a new ACP client." in snapshot, snapshot)
                assertTrue("Command and argument changes apply on the next connection." in snapshot, snapshot)
                assertFalse(0x00B7.toChar() in snapshot, snapshot)

                // Keyboard traversal does not trap focus on disabled Environment control.
                sendKeyEvent(KeyboardEvent(codepoint = 9))
                try { awaitSnapshot() } catch (_: TimeoutCancellationException) { }
                val editing = assertIs<ProvidersDialog.EditAcpClient>(viewModel.state.value.dialog)
                assertEquals("env-1", editing.draft.environmentId)

                viewModel.updateAcpClientDraft(editing.token) {
                    it.copy(
                        name = "Local AGY v2",
                        command = "/usr/local/bin/agy",
                        argsText = "acp --v2",
                        defaults = mapOf("model" to "m2"),
                    )
                }
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Save command and argument changes before probing options." in snapshot) return@repeat
                }
                assertTrue("Save command and argument changes before probing options." in snapshot, snapshot)

                viewModel.saveAcpClientDraft(editing.token)
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Local AGY v2" in snapshot && viewModel.state.value.dialog == ProvidersDialog.Hidden) return@repeat
                }
                assertEquals(ProvidersDialog.Hidden, viewModel.state.value.dialog)
                assertTrue("Local AGY v2" in snapshot, snapshot)
                assertEquals(listOf("acp", "--v2"), clients.single().args)
                assertEquals("/usr/local/bin/agy", clients.single().command)
                assertEquals(mapOf("model" to "m2"), clients.single().defaults)
                assertFalse(0x00B7.toChar() in snapshot, snapshot)
            } finally {
                viewModel.close()
            }
        }
    }
}
