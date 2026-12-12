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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

val runtimeConfigurationRendererTest by testSuite {
    test("runtime failures report once and the same TUI menu can retry") {
        val busy = ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy, "Backend busy")
        val failures = mutableListOf<Throwable>()
        val vm = RuntimeFakeViewModel(this, { failures += it }).apply {
            modelResult = RuntimeConfigurationResult.Rejected(busy, "Backend busy")
        }
        val unexpected = IllegalArgumentException("Unexpected reconfiguration failure")
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    val dropdowns = RuntimeConfigurationDropdowns.remember(vm)
                    TuiPopupHost(modifier = Modifier.width(60).height(12)) {
                        SpacedTriggers(vm, dropdowns)
                        RuntimeConfigurationMenus(vm, dropdowns, onOperationFailure = { throw it })
                    }
                }
            }
            suspend fun chooseFast() {
                val snapshot = awaitSnapshotContaining("[test-model max]")
                click(snapshot.indexOf("[test-model max]") + 1)
                awaitSnapshotContaining("[Default >]")
                sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
                awaitSnapshotContaining("[test-model >]")
                sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
                awaitSnapshotContaining("[max >]")
                sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
                awaitSnapshotContaining("[default]")
                sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
                sendKeyEvent(KeyboardEvent(codepoint = 13))
            }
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
            awaitSnapshotContaining("[test-model max fast]")
            assertEquals(3, vm.tuples.size)
            assertEquals(listOf("Backend busy", unexpected.message), failures.map { it.message })
        }
    }

    test("labels preserve custom effort and omit only default tier") {
        val model = OpenAiModelId("gpt-5.6-sol")
        assertEquals("gpt-5.6-sol max", runtimeConfigurationLabel(model, ReasoningEffort.Max, ServiceTier.Default))
        assertEquals("gpt-5.6-sol max fast", runtimeConfigurationLabel(model, ReasoningEffort.Max, ServiceTier.Fast))
        assertEquals("gpt-5.6-sol custom flex",
            runtimeConfigurationLabel(model, ReasoningEffort.Custom("custom"), ServiceTier.Flex))
        assertEquals("gpt-5.6-sol max ultrafast",
            runtimeConfigurationLabel(model, ReasoningEffort.Max, ServiceTier.Ultrafast))
        assertEquals("ask user", runtimeRequestUserInputModeLabel(RequestUserInputMode.AskUser))
        assertEquals("no question", runtimeRequestUserInputModeLabel(RequestUserInputMode.NoQuestion))
    }
    test("real three-level menu submits atomic tuple once and model effort navigation writes nothing") {
        val vm = RuntimeFakeViewModel(this)
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                val dropdowns = RuntimeConfigurationDropdowns.remember(vm)
                TuiPopupHost(modifier = Modifier.width(60).height(12)) {
                    SpacedTriggers(vm, dropdowns)
                    RuntimeConfigurationMenus(vm, dropdowns, onOperationFailure = { throw it })
                }
            }
            }
            assertTrue("[test-model max] [ask user]" in initial, initial)
            click(initial.indexOf("[test-model max]") + 1)
            awaitSnapshotContaining("[Default >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[test-model >]")
            assertTrue(vm.tuples.isEmpty())
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[max >]")
            assertTrue(vm.tuples.isEmpty())
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            val tiers = awaitSnapshotContaining("[default]")
            assertTrue("fast" in tiers, tiers)
            assertTrue(vm.tuples.isEmpty())
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshotContaining("[test-model max fast]")
            assertEquals(listOf(MenuTuple(OpenAiModelId("test-model"), ReasoningEffort.Max, ServiceTier.Fast)), vm.tuples)
            assertTrue(vm.modes.isEmpty())
            assertEquals(0, vm.closeCount)
        }
        assertEquals(0, vm.closeCount)
    }
    test("questions menu writes only mode once") {
        val vm = RuntimeFakeViewModel(this)
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                val dropdowns = RuntimeConfigurationDropdowns.remember(vm)
                TuiPopupHost(modifier = Modifier.width(60).height(8)) {
                    SpacedTriggers(vm, dropdowns)
                    RuntimeConfigurationMenus(vm, dropdowns, onOperationFailure = { throw it })
                }
            }
            }
            click(initial.indexOf("[ask user]") + 1)
            val menu = awaitSnapshotContaining("no question")
            assertTrue("[ask user]" in menu, menu)
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitRuntimeCondition { vm.modes == listOf(RequestUserInputMode.NoQuestion) }
            awaitSnapshotContaining("[no question]")
        }
        assertEquals(listOf(RequestUserInputMode.NoQuestion), vm.modes)
        assertTrue(vm.tuples.isEmpty())
    }
    test("Ultrafast uses a name-only leaf and submits its tuple on a narrow menu") {
        val vm = RuntimeFakeViewModel(this)
        vm.setModelOptions(listOf(
            RuntimeConfigurationModelOption(
                OpenAiModelId("test-model"), listOf(ReasoningEffort.Max), ServiceTier.entries.toList(),
            ),
        ))
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                val dropdowns = RuntimeConfigurationDropdowns.remember(vm)
                TuiPopupHost(modifier = Modifier.width(32).height(14)) {
                    SpacedTriggers(vm, dropdowns)
                    RuntimeConfigurationMenus(vm, dropdowns, onOperationFailure = { throw it })
                }
            }
            }
            click(initial.indexOf("[test-model max]") + 1)
            awaitSnapshotContaining("[Default >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[test-model >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[max >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            val menu = awaitSnapshotContaining("[ultrafast")
            assertTrue(Regex("""\[ultrafast *]""").containsMatchIn(menu), menu)
            assertFalse("higher usage" in menu, menu)
            assertFalse("access/model" in menu, menu)
            assertFalse("required" in menu, menu)
            assertTrue(vm.tuples.isEmpty())
            repeat(3) { sendKeyEvent(KeyboardEvent(KeyboardEvent.Down)) }
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshotContaining("[test-model max ultrafast]")
            assertEquals(listOf(MenuTuple(OpenAiModelId("test-model"), ReasoningEffort.Max, ServiceTier.Ultrafast)), vm.tuples)
        }
    }
    test("selected model effort and tier focus bypass first descendant options and Escape never writes") {
        val vm = RuntimeFakeViewModel(this)
        vm.updateState(
            runner = vm.responsesRunner.copy(tier = ServiceTier.Fast),
            modelOptions = listOf(
                RuntimeConfigurationModelOption(
                    OpenAiModelId("first-model"), listOf(ReasoningEffort.Low), listOf(ServiceTier.Default),
                ),
                RuntimeConfigurationModelOption(
                    OpenAiModelId("test-model"), listOf(ReasoningEffort.Low, ReasoningEffort.Max),
                    listOf(ServiceTier.Default, ServiceTier.Fast),
                ),
            ),
        )
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                val dropdowns = RuntimeConfigurationDropdowns.remember(vm)
                TuiPopupHost(modifier = Modifier.width(75).height(12)) {
                    SpacedTriggers(vm, dropdowns)
                    RuntimeConfigurationMenus(vm, dropdowns, onOperationFailure = { throw it })
                }
            }
            }
            click(initial.indexOf("[test-model max fast]") + 1)
            awaitSnapshotContaining("[Default >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[test-model >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[max >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[fast]")
            // Escape/left close descendants. No tuple has been selected.
            sendKeyEvent(KeyboardEvent(codepoint = 27))
            awaitSnapshot()
            sendKeyEvent(KeyboardEvent(codepoint = 27))
            awaitSnapshot()
            sendKeyEvent(KeyboardEvent(codepoint = 27))
            awaitSnapshot()
            sendKeyEvent(KeyboardEvent(codepoint = 27))
            awaitSnapshot()
        }
        assertTrue(vm.tuples.isEmpty())
        assertTrue(vm.modes.isEmpty())
    }
    test("missing catalog custom effort fallback renders default tier without correcting saved tier") {
        val vm = RuntimeFakeViewModel(this)
        val custom = ReasoningEffort.Custom("unknown")
        vm.updateState(
            runner = RuntimeRunnerConfiguration.Responses(
                providerId = "default",
                model = OpenAiModelId("missing"),
                reasoning = custom,
                tier = ServiceTier.Flex,
                requestUserInputMode = RequestUserInputMode.AskUser,
            ),
            modelOptions = listOf(
                RuntimeConfigurationModelOption(OpenAiModelId("missing"), listOf(custom), listOf(ServiceTier.Default)),
            ),
        )
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                val dropdowns = RuntimeConfigurationDropdowns.remember(vm)
                TuiPopupHost(modifier = Modifier.width(65).height(12)) {
                    SpacedTriggers(vm, dropdowns)
                    RuntimeConfigurationMenus(vm, dropdowns, onOperationFailure = { throw it })
                }
            }
            }
            assertTrue("[missing unknown flex]" in initial, initial)
            click(initial.indexOf("[missing unknown flex]") + 1)
            awaitSnapshotContaining("[Default >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[missing >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[unknown >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[default]")
            assertEquals(ServiceTier.Flex, vm.responsesRunner.tier)
            assertTrue(vm.tuples.isEmpty())
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshotContaining("[missing unknown]")
        }
        assertEquals(listOf(MenuTuple(OpenAiModelId("missing"), custom, ServiceTier.Default)), vm.tuples)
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
        // State-only no-spacing overload does not create a spacer or wrapper Row either.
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
            // Let removal of the old popup finish restoring focus/hit targets.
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
        assertEquals(0, old.closeCount) // Renderer borrows, never owns either child.
        assertEquals(1, next.closeCount)
        assertTrue(old.tuples.isEmpty())
        assertTrue(next.tuples.isEmpty())
    }
    test("narrow trigger rows retain both controls and disabling dismisses menus without writing") {
        val vm = RuntimeFakeViewModel(this)
        listOf(30, 40, 60).forEach { columns ->
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    TuiPopupHost(modifier = Modifier.width(columns).height(8)) {
                        SpacedTriggers(vm.state.value, RuntimeConfigurationDropdowns.remember(vm))
                    }
                }
                }
                assertTrue("[test-model max] [ask user]" in snapshot, snapshot)
                assertTrue(snapshot.lines().all { it.length <= columns }, snapshot)
            }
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
    test("catalog capability updates refresh real open menus without a write") {
        val vm = RuntimeFakeViewModel(this)
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                val dropdowns = RuntimeConfigurationDropdowns.remember(vm)
                TuiPopupHost(modifier = Modifier.width(70).height(12)) {
                    SpacedTriggers(vm, dropdowns)
                    RuntimeConfigurationMenus(vm, dropdowns, onOperationFailure = { throw it })
                }
            }
            }
            click(initial.indexOf("[test-model max]") + 1)
            awaitSnapshotContaining("[Default >]")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[test-model >]")
            vm.setModelOptions(listOf(
                RuntimeConfigurationModelOption(
                    OpenAiModelId("test-model"), listOf(ReasoningEffort.Custom("fresh")),
                    listOf(ServiceTier.Default),
                ),
            ))
            awaitSnapshot()
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Right))
            awaitSnapshotContaining("[fresh >]")
        }
        assertTrue(vm.tuples.isEmpty())
        assertEquals(ReasoningEffort.Max, vm.responsesRunner.reasoning)
    }
    for (replaceOwner in listOf(false, true)) {
    test("owner command finishes after renderer disposal or replacement replaceOwner=$replaceOwner") {
        val vm = RuntimeFakeViewModel(this)
        val replacement = RuntimeFakeViewModel(this).apply {
            updateState(runner = responsesRunner.copy(model = OpenAiModelId("replacement")))
        }
        vm.gate = CompletableDeferred()
        var shown by mutableStateOf(true)
        var current by mutableStateOf<RuntimeConfigurationViewModel>(vm)
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                if (shown) {
                    val dropdowns = RuntimeConfigurationDropdowns.remember(current)
                    TuiPopupHost(modifier = Modifier.width(60).height(12)) {
                        SpacedTriggers(current, dropdowns)
                        RuntimeConfigurationMenus(current, dropdowns, onOperationFailure = { throw it })
                    }
                } else {
                    Text("unmounted")
                }
            }
            }
            click(initial.indexOf("[ask user]") + 1)
            awaitSnapshotContaining("no question")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitRuntimeCondition { vm.modes == listOf(RequestUserInputMode.NoQuestion) }
            assertEquals(listOf(RequestUserInputMode.NoQuestion), vm.modes)
            if (replaceOwner) {
                current = replacement
                awaitSnapshotContaining("[replacement max]")
            } else {
                shown = false
                awaitSnapshotContaining("unmounted")
            }
            vm.gate?.complete(Unit)
            awaitRuntimeCondition { vm.completed == 1 }
            assertEquals(0, vm.cancelled)
            assertEquals(1, vm.completed)
            assertEquals(0, vm.closeCount)
            assertTrue(replacement.modes.isEmpty())
            assertTrue(replacement.tuples.isEmpty())
            assertEquals(0, replacement.closeCount)
        }
    }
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

            // Even if expanded is set externally while roots are empty, RuntimeConfigurationMenus dismisses it.
            dropdowns.model.expand()
            awaitRuntimeCondition { !dropdowns.model.expanded }

            // Loading options afterwards must NOT auto-open the menu or steal focus.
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
    fun setModelOptions(models: List<RuntimeConfigurationModelOption>) = updateState(modelOptions = models)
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
    var cancelled = 0
    var completed = 0
    var gate: CompletableDeferred<Unit>? = null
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
        waitForReceipt()
        modelFailure?.let { throw it }
        if (modelResult == RuntimeConfigurationResult.Applied) {
            state.value = state.value.copy(runner = responsesRunner.copy(providerId = providerId, model = model, reasoning = effort, tier = tier))
            controls.value = projectRuntimeMenuControls(state.value)
        }
        return modelResult
    }
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) {
        modes += mode
        waitForReceipt()
        state.value = state.value.copy(runner = responsesRunner.copy(requestUserInputMode = mode))
        controls.value = projectRuntimeMenuControls(state.value)
    }
    override suspend fun updateAcpConfigOption(configId: String, value: String) = Unit
    private suspend fun waitForReceipt() {
        try {
            gate?.await()
            completed++
        } catch (cancel: CancellationException) {
            cancelled++
            throw cancel
        }
    }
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
