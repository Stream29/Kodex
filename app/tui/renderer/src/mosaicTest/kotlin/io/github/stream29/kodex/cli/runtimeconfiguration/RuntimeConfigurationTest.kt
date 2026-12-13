@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.runtimeconfiguration

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.clipToBounds
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Arrangement
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Layout
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.unit.Constraints
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationModelOption
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationProviderOption
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.projectRuntimeMenuControls
import io.github.stream29.kodex.cli.components.TuiButton
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.components.TuiPopupMenu
import io.github.stream29.kodex.cli.components.rememberTuiPopupAnchor
import io.github.stream29.kodex.cli.components.tuiPopupAnchor
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

val runtimeConfigurationRendererTest by testSuite {
    test("TUI menu wires keyboard navigation, Escape cancel, failure retry, questions mode, and close") {
        val busy = ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy, "Backend busy")
        val failures = mutableListOf<Throwable>()
        val vm = RuntimeFakeViewModel(this, { failures += it }).apply {
            modelResult = RuntimeConfigurationResult.Rejected(busy, "Backend busy")
        }
        val unexpected = IllegalArgumentException("Unexpected reconfiguration failure")
        lateinit var dropdowns: RuntimeConfigurationDropdowns
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    dropdowns = RuntimeConfigurationDropdowns.remember(vm)
                    TuiPopupHost(modifier = Modifier.width(60).height(12)) {
                        SpacedTriggers(vm, dropdowns)
                        RuntimeConfigurationMenus(vm, dropdowns, onOperationFailure = { throw it })
                    }
                }
            }
            assertTrue("[test-model max] [ask user]" in initial, initial)
            suspend fun openTierLevel() {
                val snapshot = awaitSnapshotContaining("[test-model max]")
                click(snapshot.lines().first().indexOf("[test-model max]") + 1)
                awaitSnapshotContaining("[Default >]")
                sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
                awaitSnapshotContaining("[test-model >]")
                sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
                awaitSnapshotContaining("[max >]")
                sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
                awaitSnapshotContaining("[default]")
            }
            suspend fun chooseFast() {
                openTierLevel()
                sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
                sendKeyEvent(KeyboardEvent(codepoint = 13))
            }

            // Escape closes open descendants without invoking any write port.
            openTierLevel()
            assertTrue(vm.tuples.isEmpty())
            for (dismissedLabel in listOf("[default]", "[max >]", "[test-model >]", "[Default >]")) {
                sendKeyEvent(KeyboardEvent(codepoint = 27))
                awaitRuntimeCondition {
                    dismissedLabel !in draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                }
            }
            awaitRuntimeCondition { !dropdowns.model.expanded }
            assertFalse(dropdowns.model.expanded)
            assertTrue(vm.tuples.isEmpty())

            chooseFast()
            awaitRuntimeCondition { failures.size == 1 }
            assertEquals("Backend busy", failures.single().message)
            assertEquals(ServiceTier.Default, vm.responsesRunner.tier)

            vm.modelFailure = unexpected
            chooseFast()
            awaitRuntimeCondition { failures.size == 2 }
            assertSame(unexpected, failures.last())

            vm.modelFailure = null
            vm.modelResult = RuntimeConfigurationResult.Applied
            chooseFast()
            val updated = awaitSnapshotContaining("[test-model max fast]")
            assertEquals(
                List(3) { MenuTuple(OpenAiModelId("test-model"), ReasoningEffort.Max, ServiceTier.Fast) },
                vm.tuples,
            )
            assertEquals(listOf("Backend busy", unexpected.message), failures.map { it.message })

            click(updated.lines().first().indexOf("[ask user]") + 1)
            awaitSnapshotContaining("no question")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitRuntimeCondition { vm.modes == listOf(RequestUserInputMode.NoQuestion) }
            awaitSnapshotContaining("[no question]")
            assertEquals(0, vm.closeCount)
        }
        assertEquals(0, vm.closeCount)
    }

    test("no spacing emits two direct host measurables alongside other status controls") {
        val vm = RuntimeFakeViewModel(this)
        var measuredChildren = 0
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    val dropdowns = RuntimeConfigurationDropdowns.remember(vm)
                    Layout(content = {
                        Text("12t")
                        TuiButton(label = "Stop", onClick = {})
                        RuntimeConfigurationStatusItemsWithoutSpacing(vm, dropdowns)
                        TuiButton(label = "cwd", onClick = {})
                        TuiButton(label = "Settings", onClick = {})
                    }, modifier = Modifier.width(80).clipToBounds()) { measurables, _ ->
                        measuredChildren = measurables.size
                        val children = measurables.map {
                            it.measure(Constraints(maxWidth = Constraints.Infinity, maxHeight = 1))
                        }
                        layout(80, 1) {
                            var x = 0
                            children.forEach { child ->
                                child.place(x, 0)
                                x += child.width + 1
                            }
                        }
                    }
                }
            }
            assertEquals(6, measuredChildren)
            assertTrue("12t [Stop] [test-model max] [ask user] [cwd] [Settings]" in snapshot, snapshot)
        }
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Row {
                        RuntimeConfigurationStatusItemsWithoutSpacing(
                            vm.state.value, RuntimeConfigurationDropdowns.remember(vm),
                        )
                    }
                }
            }
            assertEquals("[test-model max][ask user]", snapshot)
        }
    }

    test("owner switch discards open menus and closed state removes both triggers and menus") {
        val old = RuntimeFakeViewModel(this)
        val next = RuntimeFakeViewModel(this)
        next.updateState(
            runner = next.responsesRunner.copy(model = OpenAiModelId("next-model")),
            modelOptions = listOf(RuntimeConfigurationModelOption(
                OpenAiModelId("next-model"), listOf(ReasoningEffort.Max), listOf(ServiceTier.Default),
            )),
        )
        var current by mutableStateOf<RuntimeConfigurationViewModel>(old)
        lateinit var handles: RuntimeConfigurationDropdowns
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    handles = RuntimeConfigurationDropdowns.remember(current)
                    TuiPopupHost(modifier = Modifier.width(60).height(12)) {
                        SpacedTriggers(current, handles)
                        RuntimeConfigurationMenus(current, handles, onOperationFailure = { throw it })
                    }
                }
            }
            val oldHandles = handles
            click(initial.indexOf("[test-model max]") + 1)
            awaitSnapshotContaining("[Default >]")
            assertTrue(oldHandles.model.expanded)
            current = next
            val switched = awaitSnapshotContaining("[next-model max]")
            assertFalse("Default >" in switched, switched)
            assertFalse(oldHandles.model.expanded)
            assertFalse(handles.model.expanded)
            try { awaitSnapshot(50.milliseconds) } catch (_: TimeoutCancellationException) { }
            click(switched.indexOf("[next-model max]") + 1)
            assertTrue(handles.model.expanded)
            awaitSnapshotContaining("[Default >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[next-model >]")
            next.close()
            awaitRuntimeCondition { !handles.model.expanded }
            val closed = draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
            assertFalse("next-model" in closed, closed)
            assertFalse("ask user" in closed, closed)
            assertFalse(handles.model.expanded)
        }
        assertEquals(0, old.closeCount)
        assertEquals(1, next.closeCount)
        assertTrue(old.tuples.isEmpty())
        assertTrue(next.tuples.isEmpty())
    }

    test("narrow trigger rows retain both controls and disabling dismisses menus without writing") {
        val vm = RuntimeFakeViewModel(this)
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    TuiPopupHost(modifier = Modifier.width(30).height(8)) {
                        SpacedTriggers(vm.state.value, RuntimeConfigurationDropdowns.remember(vm))
                    }
                }
            }
            assertTrue("[test-model max] [ask user]" in snapshot, snapshot)
            assertTrue(snapshot.lines().all { it.length <= 30 }, snapshot)
        }
        var enabled by mutableStateOf(true)
        lateinit var dropdowns: RuntimeConfigurationDropdowns
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    dropdowns = RuntimeConfigurationDropdowns.remember(vm)
                    TuiPopupHost(modifier = Modifier.width(60).height(12)) {
                        SpacedTriggers(vm, dropdowns, enabled)
                        RuntimeConfigurationMenus(vm, dropdowns, onOperationFailure = { throw it })
                    }
                }
            }
            click(initial.indexOf("[test-model max]") + 1)
            awaitSnapshotContaining("[Default >]")
            enabled = false
            awaitRuntimeCondition { !dropdowns.model.expanded }
            assertFalse(dropdowns.model.expanded)
            assertFalse(dropdowns.requestUserInputMode.expanded)
        }
        assertTrue(vm.tuples.isEmpty())
        assertTrue(vm.modes.isEmpty())
    }

    test("empty roots disable trigger and clear expanded state so loading options later does not auto-pop") {
        val vm = RuntimeFakeViewModel(this)
        val initialProviders = vm.state.value.providerOptions
        vm.state.value = vm.state.value.copy(providerOptions = emptyList(), modelOptions = emptyList())
        vm.controls.value = projectRuntimeMenuControls(vm.state.value)
        lateinit var dropdowns: RuntimeConfigurationDropdowns
        runMosaicTest {
            val emptySnapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    dropdowns = RuntimeConfigurationDropdowns.remember(vm)
                    TuiPopupHost(modifier = Modifier.width(60).height(12)) {
                        SpacedTriggers(vm, dropdowns)
                        RuntimeConfigurationMenus(vm, dropdowns, onOperationFailure = { throw it })
                    }
                }
            }
            val triggerCol = emptySnapshot.indexOf("[test-model max]") + 1
            sendMouseEvent(MouseEvent(triggerCol, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(triggerCol, 0, MouseEvent.Type.Release))
            assertFalse(dropdowns.model.expanded)

            dropdowns.model.expand()
            awaitRuntimeCondition { !dropdowns.model.expanded }

            vm.state.value = vm.state.value.copy(providerOptions = initialProviders, modelOptions = initialProviders.first().models)
            vm.controls.value = projectRuntimeMenuControls(vm.state.value)
            try { awaitSnapshot(100.milliseconds) } catch (_: TimeoutCancellationException) { }
            assertFalse(dropdowns.model.expanded)
            val afterLoad = draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
            assertFalse("[Default >]" in afterLoad, afterLoad)
        }
    }

    test("runtimeConfigurationButtonWidths computes positive width for ACP settings") {
        val settings = KodexAgentSettings(
            cwd = AgentCwd("local", "/workspace"),
            runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp-client-1")),
        )
        val widths = runtimeConfigurationButtonWidths(settings)
        assertTrue(widths.isNotEmpty(), "ACP settings must contribute status bar button widths")
        assertTrue(widths.all { it > 0 }, widths.toString())
    }

    test("multiline runtime supporting text stays on a single bracketed popup menu row") {
        val entries = listOf(
            RuntimeMenuEntry.Command(
                key = "retry",
                label = "Retry loading options",
                selected = false,
                supportingText = "first line\nsecond line",
                onSelect = {},
            ),
        )
        runMosaicTest {
            setContentAndSnapshot {
                TuiPopupHost(Modifier.width(70).height(6)) {
                    val anchor = rememberTuiPopupAnchor()
                    Text("[trigger]", Modifier.tuiPopupAnchor(anchor))
                    TuiPopupMenu(expanded = true, onDismissRequest = {}, anchor = anchor) {
                        RuntimeNodes(entries, background = Color.Unspecified)
                    }
                }
            }
            val snapshot = awaitSnapshotContaining("Retry loading options")
            val itemLines = snapshot.lines().filter { "Retry loading options" in it }
            assertEquals(1, itemLines.size, snapshot)
            val row = itemLines.single()
            assertTrue("[" in row && "]" in row, row)
            assertTrue("first line second line" in row, row)
        }
    }
}

@Composable
private fun SpacedTriggers(
    viewModel: RuntimeConfigurationViewModel,
    dropdowns: RuntimeConfigurationDropdowns,
    enabled: Boolean = true,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(1)) {
        RuntimeConfigurationStatusItemsWithoutSpacing(viewModel, dropdowns, enabled)
    }
}

@Composable
private fun SpacedTriggers(
    state: RuntimeConfigurationState,
    dropdowns: RuntimeConfigurationDropdowns,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(1)) {
        RuntimeConfigurationStatusItemsWithoutSpacing(state, dropdowns)
    }
}

private data class MenuTuple(val model: OpenAiModelId, val effort: ReasoningEffort, val tier: ServiceTier)

private class RuntimeFakeViewModel(
    private val owner: CoroutineScope,
    private val reportFailure: (Throwable) -> Unit = { throw it },
) : RuntimeConfigurationViewModel {
    private val initialModels = listOf(
        RuntimeConfigurationModelOption(
            OpenAiModelId("test-model"), listOf(ReasoningEffort.Max), listOf(ServiceTier.Default, ServiceTier.Fast),
        ),
    )
    override val state = MutableStateFlow(
        RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Responses(
                providerId = "default",
                model = OpenAiModelId("test-model"),
                reasoning = ReasoningEffort.Max,
                tier = ServiceTier.Default,
                requestUserInputMode = RequestUserInputMode.AskUser,
            ),
            providerOptions = listOf(RuntimeConfigurationProviderOption(
                providerId = "default",
                label = "Default",
                protocol = io.github.stream29.kodex.app.settings.contract.ProviderProtocol.CodexApi,
                models = initialModels,
            )),
            modelOptions = initialModels,
        ),
    )
    override val controls = MutableStateFlow(projectRuntimeMenuControls(state.value))
    fun updateState(
        runner: RuntimeRunnerConfiguration = state.value.runner,
        modelOptions: List<RuntimeConfigurationModelOption> = state.value.modelOptions,
    ) {
        val providerId = (runner as? RuntimeRunnerConfiguration.Responses)?.providerId ?: "default"
        state.value = state.value.copy(
            runner = runner,
            providerOptions = listOf(RuntimeConfigurationProviderOption(
                providerId = providerId,
                label = "Default",
                protocol = io.github.stream29.kodex.app.settings.contract.ProviderProtocol.CodexApi,
                models = modelOptions,
            )),
            modelOptions = modelOptions,
        )
        controls.value = projectRuntimeMenuControls(state.value)
    }
    val responsesRunner: RuntimeRunnerConfiguration.Responses
        get() = state.value.runner as RuntimeRunnerConfiguration.Responses
    val tuples = mutableListOf<MenuTuple>()
    val modes = mutableListOf<RequestUserInputMode>()
    var closeCount = 0
    var modelResult: RuntimeConfigurationResult = RuntimeConfigurationResult.Applied
    var modelFailure: Throwable? = null
    override fun submit(selection: RuntimeMenuSelection) {
        owner.launch {
            try {
                val result = select(selection)
                if (result is RuntimeConfigurationResult.Rejected) reportFailure(IllegalStateException(result.message))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                reportFailure(failure)
            }
        }
    }
    override suspend fun select(selection: RuntimeMenuSelection): RuntimeConfigurationResult =
        when (selection) {
            is RuntimeMenuSelection.ResponsesModel ->
                updateModelConfiguration(selection.providerId, selection.model, selection.effort, selection.tier)
            is RuntimeMenuSelection.QuestionsMode -> {
                updateRequestUserInputMode(selection.mode)
                RuntimeConfigurationResult.Applied
            }
            is RuntimeMenuSelection.AcpOption -> {
                updateAcpConfigOption(selection.configId, selection.value)
                RuntimeConfigurationResult.Applied
            }
            is RuntimeMenuSelection.AcpConfiguration, RuntimeMenuSelection.RetryAcpProbe -> error("Unexpected ACP selection")
        }
    override suspend fun updateModelConfiguration(
        providerId: String?, model: OpenAiModelId, effort: ReasoningEffort, tier: ServiceTier,
    ): RuntimeConfigurationResult {
        tuples += MenuTuple(model, effort, tier)
        modelFailure?.let { throw it }
        if (modelResult == RuntimeConfigurationResult.Applied) {
            state.value = state.value.copy(runner = responsesRunner.copy(providerId = providerId, model = model, reasoning = effort, tier = tier))
            controls.value = projectRuntimeMenuControls(state.value)
        }
        return modelResult
    }
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) {
        modes += mode
        state.value = state.value.copy(runner = responsesRunner.copy(requestUserInputMode = mode))
        controls.value = projectRuntimeMenuControls(state.value)
    }
    override suspend fun updateAcpConfigOption(configId: String, value: String) = Unit
    override fun close() {
        closeCount++
        state.value = state.value.copy(closed = true)
        controls.value = emptyList()
    }
}

private suspend fun TestMosaic<String>.click(column: Int) {
    sendMouseEvent(MouseEvent(column, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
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
        latest = latest.replace(Regex(" +]"), "]")
        if (expected.replace(Regex(" +"), " ") in latest.replace(Regex(" +"), " ")) return latest
    }
    assertTrue(expected in latest, latest)
    return latest
}

private suspend fun TestMosaic<String>.awaitRuntimeCondition(condition: () -> Boolean) {
    repeat(100) {
        if (condition()) return
        try { awaitSnapshot(50.milliseconds) } catch (_: TimeoutCancellationException) { }
    }
    assertTrue(condition(), draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false))
}
