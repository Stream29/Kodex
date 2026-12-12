package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.app.runtimeconfiguration.*
import io.github.stream29.kodex.cli.runtimeconfiguration.*

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelServiceTier
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.availableServiceTiers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.io.files.Path
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds

private fun configurationState(
    configuration: RuntimeConfiguration,
    models: List<ModelInfo> = emptyList(),
): RuntimeConfigurationState {
    val providerId = configuration.providerId ?: "default"
    val modelOptions = (models.map { it.slug } + configuration.model).distinct().map { model ->
        val info = models.firstOrNull { it.slug == model }
        RuntimeConfigurationModelOption(
            model,
            info?.supportedReasoningLevels?.map { it.effort }.orEmpty().ifEmpty { listOf(configuration.reasoning) },
            info?.availableServiceTiers().orEmpty().ifEmpty { listOf(ServiceTier.Default) },
        )
    }
    return RuntimeConfigurationState(
        runner = RuntimeRunnerConfiguration.Responses(
            providerId = providerId,
            model = configuration.model,
            reasoning = configuration.reasoning,
            tier = configuration.tier,
            requestUserInputMode = configuration.requestUserInputMode,
        ),
        providerOptions = listOf(RuntimeConfigurationProviderOption(
            providerId = providerId,
            label = "Default",
            protocol = io.github.stream29.kodex.app.settings.contract.ProviderProtocol.CodexApi,
            models = modelOptions,
        )),
        modelOptions = modelOptions,
    )
}

private fun configurationViewModel(settings: io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings): RuntimeConfigurationViewModel =
    object : RuntimeConfigurationViewModel {
        private val responses = settings.providerConfig as io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection.Responses
        override val state = MutableStateFlow(configurationState(RuntimeConfiguration(
            responses.model, responses.reasoningEffort, responses.serviceTier, settings.requestUserInputMode, responses.providerId,
        )))
        override val controls = MutableStateFlow(projectRuntimeMenuControls(state.value))
        override fun submit(selection: RuntimeMenuSelection) = Unit
        override suspend fun select(selection: RuntimeMenuSelection) = RuntimeConfigurationResult.Applied
        override suspend fun updateModelConfiguration(providerId: String?, model: OpenAiModelId, effort: ReasoningEffort, tier: ServiceTier) =
            RuntimeConfigurationResult.Applied
        override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = Unit
        override suspend fun updateAcpConfigOption(configId: String, value: String) = Unit
        override fun close() = Unit
    }

val newSessionStatusBarTest by testSuite {
    test("the onboarding copy action sends the full UTF-8 command in OSC 52") {
        val command = "kodex daemon register --env-id café"
        var writes by mutableStateOf(emptyList<String>())
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                Column {
                    NewSessionDaemonOnboarding(command, columns = 75, onOpenSettings = null) {
                        writes += terminalClipboardControlSequence(it)
                    }
                    if (writes.isNotEmpty()) Text("Copy callback delivered")
                }
            }
            assertTrue(command in snapshot, snapshot)
            val label = "[Copy registration command]"
            val row = snapshot.lines().indexOfFirst { label in it }
            assertTrue(row >= 0, snapshot)
            val column = snapshot.lines()[row].indexOf(label) + 1
            sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Release))
            awaitSnapshotContaining("Copy callback delivered")
        }
        assertEquals(listOf("\u001B]52;c;a29kZXggZGFlbW9uIHJlZ2lzdGVyIC0tZW52LWlkIGNhZsOp\u0007"), writes)
    }

    test("requestUserInputModesUseExplicitLabels") {
        assertEquals("ask user", runtimeRequestUserInputModeLabel(RequestUserInputMode.AskUser))
        assertEquals("no question", runtimeRequestUserInputModeLabel(RequestUserInputMode.NoQuestion))
    }

    test("combinedConfigurationLabelOmitsOnlyTheDefaultTier") {
        val model = OpenAiModelId("gpt-5.6-sol")

        assertEquals(
            "gpt-5.6-sol max",
            runtimeConfigurationLabel(model, ReasoningEffort.Max, ServiceTier.Default),
        )
        assertEquals(
            "gpt-5.6-sol max fast",
            runtimeConfigurationLabel(model, ReasoningEffort.Max, ServiceTier.Fast),
        )
    }

    test("modelMenuSelectsModelReasoningAndTierAcrossThreeLevels") {
        val model = OpenAiModelId("gpt-5.6-sol")
        val modelInfo = ModelInfo(
            slug = model,
            displayName = "GPT-5.6-Sol",
            supportedReasoningLevels = listOf(
                ReasoningEffortPreset(ReasoningEffort.Max, "Maximum"),
            ),
            serviceTiers = listOf(
                ModelServiceTier(
                    id = ServiceTier.Fast.requestValue,
                    name = "Fast",
                    description = "Priority processing",
                ),
            ),
        )
        var configuration by mutableStateOf(
            RuntimeConfiguration(
                model = model,
                reasoning = ReasoningEffort.Max,
                tier = ServiceTier.Default,
                requestUserInputMode = RequestUserInputMode.AskUser,
            ),
        )
        lateinit var dropdowns: RuntimeConfigurationDropdowns

        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                dropdowns = RuntimeConfigurationDropdowns.remember(owner = Unit)
                TuiPopupHost(modifier = Modifier.width(60).height(12)) {
                    Row {
                        RuntimeConfigurationStatusItemsWithoutSpacing(
                            configurationState(configuration, listOf(modelInfo)),
                            dropdowns,
                        )
                    }
                    RuntimeConfigurationMenus(
                        state = configurationState(configuration, listOf(modelInfo)),
                        dropdowns = dropdowns,
                        onSelect = { selection ->
                            when (selection) {
                                is RuntimeMenuSelection.ResponsesModel -> configuration = configuration.copy(
                                    providerId = selection.providerId,
                                    model = selection.model,
                                    reasoning = selection.effort,
                                    tier = selection.tier,
                                )
                                is RuntimeMenuSelection.QuestionsMode -> configuration = configuration.copy(
                                    requestUserInputMode = selection.mode,
                                )
                                else -> error("Unexpected ACP selection: $selection")
                            }
                        },
                    )
                }
            }
            }
            assertTrue("[gpt-5.6-sol max]" in initial, initial)

            val modelButtonStart = initial.indexOf("[gpt-5.6-sol max]")
            assertTrue(modelButtonStart >= 0, initial)
            click(modelButtonStart + 1)
            awaitSnapshotContaining("[Default >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("gpt-5.6-sol")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[max >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            val tierMenu = awaitSnapshotContaining("[default]")
            assertTrue("fast" in tierMenu, tierMenu)

            sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshotContaining("[gpt-5.6-sol max fast]")
        }

        assertEquals(ServiceTier.Fast, configuration.tier)
    }

    test("questionModeTriggerOpensAndSelectsNoQuestion") {
        val model = OpenAiModelId("test-model")
        var configuration by mutableStateOf(
            RuntimeConfiguration(
                model = model,
                reasoning = ReasoningEffort.High,
                tier = ServiceTier.Default,
                requestUserInputMode = RequestUserInputMode.AskUser,
            ),
        )

        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                val dropdowns = RuntimeConfigurationDropdowns.remember(owner = Unit)
                TuiPopupHost(modifier = Modifier.width(60).height(8)) {
                    Row {
                        RuntimeConfigurationStatusItemsWithoutSpacing(configurationState(configuration), dropdowns)
                    }
                    RuntimeConfigurationMenus(
                        state = configurationState(configuration),
                        dropdowns = dropdowns,
                        onSelect = { selection ->
                            when (selection) {
                                is RuntimeMenuSelection.ResponsesModel -> configuration = configuration.copy(
                                    providerId = selection.providerId,
                                    model = selection.model,
                                    reasoning = selection.effort,
                                    tier = selection.tier,
                                )
                                is RuntimeMenuSelection.QuestionsMode -> configuration = configuration.copy(
                                    requestUserInputMode = selection.mode,
                                )
                                else -> error("Unexpected ACP selection: $selection")
                            }
                        },
                    )
                }
            }
            }
            val modeButtonStart = initial.indexOf("[ask user]")
            assertTrue(modeButtonStart >= 0, initial)

            click(modeButtonStart + 1)
            val menu = awaitSnapshotContaining("no question")
            assertTrue("[ask user]" in menu, menu)
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshotContaining("[no question]")
        }

        assertEquals(RequestUserInputMode.NoQuestion, configuration.requestUserInputMode)
    }

    test("newSessionSettingsButtonIsSeparatedAtRightEdge") {
        val columns = 80

        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                NewSessionStatusBar(
                    columns = columns,
                    settings = testSettings(Path(".")),
                    runtimeConfiguration = configurationViewModel(testSettings(Path("."))),
                    dropdowns = RuntimeConfigurationDropdowns.remember(owner = Unit),
                    onBrowseWorkingDirectory = {},
                    onOpenSettings = {},
                )
            }
            }

            assertEquals(columns - 1, snapshot.length, snapshot)
            assertTrue(snapshot.endsWith("[Settings]"), snapshot)
            assertTrue(snapshot.dropLast("[Settings]".length).endsWith("  "), snapshot)
        }
    }

    test("newSessionControlsStayCompleteAcrossSupportedWidths") {
        listOf(40, 60, 80, 120).forEach { columns ->
            runMosaicTest {
                val settings = testSettings(Path("."))
                val snapshot = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    NewSessionStatusBar(
                        columns = columns,
                        settings = settings,
                        runtimeConfiguration = configurationViewModel(settings),
                        dropdowns = RuntimeConfigurationDropdowns.remember(owner = columns),
                        onBrowseWorkingDirectory = {},
                        onOpenSettings = {},
                    )
                }
                }
                val lines = snapshot.lines()

                assertTrue(lines.first().endsWith("[Settings]"), snapshot)
                assertTrue("[test-model high]" in snapshot, snapshot)
                assertTrue("[ask user]" in snapshot, snapshot)
                assertTrue("[Unknown:.]" in snapshot, snapshot)
                assertEquals(newSessionStatusBarRows(columns, settings), lines.size, snapshot)
            }
        }
    }

    test("newSessionWorkingDirectoryButtonUsesTheDraft") {
        val columns = 80
        val workingDirectory = Path("workspace")
        var browseCount = 0

        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                NewSessionStatusBar(
                    columns = columns,
                    settings = testSettings(workingDirectory),
                    runtimeConfiguration = configurationViewModel(testSettings(workingDirectory)),
                    dropdowns = RuntimeConfigurationDropdowns.remember(owner = Unit),
                    onBrowseWorkingDirectory = { browseCount += 1 },
                    onOpenSettings = {},
                )
            }
            }
            val buttonStart = initial.indexOf("[Unknown:workspace]")
            assertTrue(buttonStart >= 0, initial)

            click(buttonStart + 1)
            assertEquals(1, browseCount)
        }
    }

    test("draft statusbar drawing and button capture are clipped on tiny surfaces") {
        listOf(1, 8, 16, 32).forEach { columns ->
            var settingsClicks = 0
            runMosaicTest {
                val settings = testSettings(Path("."))
                val snapshot = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    NewSessionStatusBar(
                        columns, settings, configurationViewModel(settings),
                        RuntimeConfigurationDropdowns.remember(columns),
                        {}, { settingsClicks++ },
                    )
                }
                }
                assertEquals(newSessionStatusBarRows(columns, settings), snapshot.lines().size)
                assertTrue(snapshot.lines().all { it.length <= (columns - 1).coerceAtLeast(1) }, snapshot)
                // A natural-width Settings control must not capture outside its clipped parent.
                sendMouseEvent(MouseEvent(columns + 2, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
                sendMouseEvent(MouseEvent(columns + 2, 0, MouseEvent.Type.Release))
                // Drain actual input through Mosaic's frame clock. A correctly ignored click
                // need not invalidate the drawing, so absence of a frame is not a failure.
                try { awaitSnapshot(100.milliseconds) } catch (_: TimeoutCancellationException) { }
                assertEquals(0, settingsClicks)
                assertFalse(snapshot.lines().any { it.length > columns }, snapshot)
            }
        }
    }

    test("one workspace button uses the environment name and preserves row measurement parity") {
        val linuxDaemon = EnvironmentDescriptor(
            EnvironmentId("workstation"), "Workstation", OsPlatform.Linux, "workstation.lan",
            EnvironmentCapabilities(), EnvironmentStatus.Online,
        )
        val remoteMac = EnvironmentDescriptor(
            environmentId = EnvironmentId("macbook"),
            displayName = "MacBook Pro",
            osPlatform = OsPlatform.Macos,
            hostname = "mac.local",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
        )
        val remoteOffline = EnvironmentDescriptor(
            environmentId = EnvironmentId("xiaoxin"),
            displayName = "Xiaoxin Ubuntu",
            osPlatform = OsPlatform.Linux,
            hostname = "xiaoxin.lan",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Offline,
        )
        val revoked = remoteOffline.copy(environmentId = EnvironmentId("retired"), displayName = "Retired daemon", status = EnvironmentStatus.Revoked)
        val environments = listOf(linuxDaemon, remoteMac, remoteOffline, revoked)
        runMosaicTest {
            val settings = testSettings(Path("/workspace"))
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    val dropdowns = RuntimeConfigurationDropdowns.remember(owner = Unit)
                    TuiPopupHost(modifier = Modifier.width(100).height(12)) {
                        NewSessionStatusBar(
                            columns = 100,
                            settings = settings,
                            runtimeConfiguration = configurationViewModel(settings),
                            dropdowns = dropdowns,
                            onBrowseWorkingDirectory = {},
                            onOpenSettings = {},
                            selectedEnvironmentId = "workstation",
                            environments = environments,
                        )
                    }
                }
            }
            assertTrue("[Workstation:/workspace]" in initial, initial)
            assertFalse("[env:" in initial, initial)
            assertFalse("[/workspace]" in initial, initial)
        }

        // Verify newSessionStatusBarRows measurement parity across narrow and wide viewports & statuses
        for (envId in listOf("", "workstation", "macbook", "xiaoxin", "retired")) {
            for (columns in listOf(40, 60, 80, 120)) {
                runMosaicTest {
                    val settings = testSettings(Path("/Users/stream/proj"))
                    val snapshot = setContentAndSnapshot {
                        io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                            NewSessionStatusBar(
                                columns = columns,
                                settings = settings,
                                runtimeConfiguration = configurationViewModel(settings),
                                dropdowns = RuntimeConfigurationDropdowns.remember(owner = columns),
                                onBrowseWorkingDirectory = {},
                                onOpenSettings = {},
                                selectedEnvironmentId = envId,
                                environments = environments,
                            )
                        }
                    }
                    assertEquals(
                        newSessionStatusBarRows(columns, settings, envId, environments),
                        snapshot.lines().size,
                        "Row count parity failed for columns=$columns env=$envId:\n$snapshot",
                    )
                }
            }
        }
    }

    test("MosaicNewSessionPage mounts runtime dropdown menus in the top-level popup host without center-pane clipping") {
        val settings = testSettings(Path("/workspace"))
        val longProviderName = "Very Long Enterprise Provider Name"
        val responses = settings.providerConfig as io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection.Responses
        val modelOption = RuntimeConfigurationModelOption(
            responses.model, listOf(responses.reasoningEffort), listOf(ServiceTier.Default),
        )
        val runtimeVm = object : RuntimeConfigurationViewModel {
            override val state = MutableStateFlow(
                RuntimeConfigurationState(
                    runner = RuntimeRunnerConfiguration.Responses(
                        providerId = responses.providerId,
                        model = responses.model,
                        reasoning = responses.reasoningEffort,
                        tier = responses.serviceTier,
                        requestUserInputMode = settings.requestUserInputMode,
                    ),
                    providerOptions = listOf(
                        RuntimeConfigurationProviderOption(
                            providerId = responses.providerId ?: "default",
                            label = longProviderName,
                            protocol = io.github.stream29.kodex.app.settings.contract.ProviderProtocol.CodexApi,
                            models = listOf(modelOption),
                        ),
                    ),
                    modelOptions = listOf(modelOption),
                ),
            )
            override val controls = MutableStateFlow(projectRuntimeMenuControls(state.value))
            override fun submit(selection: RuntimeMenuSelection) = Unit
            override suspend fun select(selection: RuntimeMenuSelection) = RuntimeConfigurationResult.Applied
            override suspend fun updateModelConfiguration(providerId: String?, model: OpenAiModelId, effort: ReasoningEffort, tier: ServiceTier) =
                RuntimeConfigurationResult.Applied
            override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = Unit
            override suspend fun updateAcpConfigOption(configId: String, value: String) = Unit
            override fun close() = Unit
        }
        val composerVm = object : ComposerViewModel {
            override val state = MutableStateFlow(ComposerState(ComposerOwnerId("new-session")))
            override fun update(text: String, cursorOffset: Int): Long = 0L
            override fun clear(expectedRevision: Long): Boolean = false
            override suspend fun submit(expectedRevision: Long) = Unit
            override fun close() = Unit
        }
        val onlineEnvironment = EnvironmentDescriptor(
            environmentId = EnvironmentId("fixture"),
            displayName = "Fixture",
            osPlatform = OsPlatform.Linux,
            hostname = "fixture.local",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
        )
        val draftVm = object : NewSessionViewModel {
            override val settings = MutableStateFlow(settings)
            override val composer = composerVm
            override val runtimeConfiguration = runtimeVm
            override val environmentId = MutableStateFlow("fixture")
            override val environments = MutableStateFlow(listOf(onlineEnvironment))
            override val submissionBlock = MutableStateFlow<String?>(null)
            override val models = MutableStateFlow(emptyList<ModelInfo>())
            override suspend fun updateModel(model: OpenAiModelId) = Unit
            override suspend fun updateWorkingDirectory(workingDirectory: String) = Unit
            override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = Unit
            override suspend fun updateServiceTier(serviceTier: ServiceTier) = Unit
            override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = Unit
            override suspend fun updateModelConfiguration(model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier) = Unit
            override suspend fun submit(expectedRevision: Long): PersistedSessionViewModel? = null
            override fun close() = Unit
        }
        lateinit var dropdowns: RuntimeConfigurationDropdowns
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    dropdowns = RuntimeConfigurationDropdowns.remember(draftVm.runtimeConfiguration)
                    TuiPopupHost(Modifier.width(80).height(14)) {
                        Row(Modifier.width(80).height(14)) {
                            Box(Modifier.width(20).height(14)) { Text("Left sidebar") }
                            Box(Modifier.width(34).height(14)) {
                                MosaicNewSessionPage(
                                    columns = 34,
                                    rows = 14,
                                    viewModel = draftVm,
                                    newLineKey = NewLineKey.ShiftEnter,
                                    dropdowns = dropdowns,
                                    onSubmit = {},
                                    onBrowseWorkingDirectory = {},
                                    onOpenSettings = {},
                                )
                            }
                        }
                        RuntimeConfigurationMenus(draftVm.runtimeConfiguration, dropdowns, onOperationFailure = { throw it })
                    }
                }
            }
            val triggerRow = initial.lines().indexOfFirst { "[test-model high]" in it }
            assertTrue(triggerRow >= 0, initial)
            val triggerCol = initial.lines()[triggerRow].indexOf("[test-model high]") + 1
            sendMouseEvent(MouseEvent(triggerCol, triggerRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(triggerCol, triggerRow, MouseEvent.Type.Release))
            val opened = awaitSnapshotContaining("[$longProviderName >]")
            assertTrue("[$longProviderName >]" in opened, opened)
            assertTrue(dropdowns.model.expanded)

            // Clicking outside the center pane (on the left sidebar) dismisses via the top-level backdrop.
            sendMouseEvent(MouseEvent(2, 2, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(2, 2, MouseEvent.Type.Release))
            awaitSnapshot()
            assertFalse(dropdowns.model.expanded)
        }
    }
}

private fun testSettings(workingDirectory: Path) = io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings(
    cwd = AgentCwd("fixture", workingDirectory.toString()),
    providerSelection = io.github.stream29.kodex.app.session.contract.DraftProviderSelection.Selected(
        io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection.Responses(
            providerId = "test-provider",
            model = OpenAiModelId("test-model"),
            reasoningEffort = ReasoningEffort.High,
        ),
    ),
)

private suspend fun TestMosaic<String>.click(column: Int) {
    sendMouseEvent(
        MouseEvent(column, 0, MouseEvent.Type.Press, MouseEvent.Button.Left),
    )
    awaitSnapshot()
    sendMouseEvent(MouseEvent(column, 0, MouseEvent.Type.Release))
    awaitSnapshot()
}

private suspend fun TestMosaic<String>.awaitSnapshotContaining(expected: String): String {
    var latest = ""
    repeat(5) {
        latest = try {
            awaitSnapshot()
        } catch (_: TimeoutCancellationException) {
            draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        }
        if (expected in latest) return latest
    }
    assertTrue(expected in latest, latest)
    return latest
}
