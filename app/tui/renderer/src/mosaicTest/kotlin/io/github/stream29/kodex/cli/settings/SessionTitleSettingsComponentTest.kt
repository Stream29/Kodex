package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.sessiontitlesettings.*
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

val sessionTitleSettingsComponentTest by testSuite {
    test("full renderer preserves section order injected default and custom reasoning display") {
        val deps = TitleRenderPorts()
        deps.settings.value = deps.settings.value.copy(reasoningEffort = ReasoningEffort.Custom("provider-effort"))
        withTitleRenderer(deps) { vm ->
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(30)) { RenderTitleSettings(vm) }
                    }
                }
                var previous = -1
                for (label in listOf("Title generation", "[x] Automatic session title", "Title model", "Title reasoning")) {
                    val next = snapshot.indexOf(label)
                    assertTrue(next > previous, snapshot)
                    previous = next
                }
                assertTrue("injected-render-default" in snapshot, snapshot)
                assertTrue("provider-effort" in snapshot, snapshot)
                assertTrue("Reasoning effort used to generate automatic session titles." in snapshot, snapshot)
            }
        }
    }
    test("checkbox routes enabled command and disabled triggers do not open or write") {
        val deps = TitleRenderPorts()
        deps.settings.value = deps.settings.value.copy(enabled = false)
        withTitleRenderer(deps) { vm ->
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(30)) { RenderTitleSettings(vm) }
                    }
                }
                assertTrue("Available when automatic session titles are enabled." in snapshot, snapshot)
                clickTitleText(snapshot, "injected-render-default")
                clickTitleText(titleSnapshot("Title reasoning"), "[low]")
                val disabled = titleSnapshot("Title model")
                assertFalse("[first" in disabled, disabled)
                assertFalse("[max" in disabled, disabled)
                assertTrue(deps.modelWrites.isEmpty())
                assertTrue(deps.reasoningWrites.isEmpty())
                clickTitleText(disabled, "Automatic session title")
                assertEquals(listOf(true), deps.enabledWrites)
            }
        }
    }
    test("full model menu keeps unavailable current option and keyboard selects catalog model") {
        val deps = TitleRenderPorts()
        deps.settings.value = deps.settings.value.copy(model = OpenAiModelId("unavailable"))
        withTitleRenderer(deps) { vm ->
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(30)) { RenderTitleSettings(vm) }
                    }
                }
                clickTitleText(snapshot, "unavailable")
                val menu = titleSnapshot("[first")
                assertTrue("unavailable" in menu, menu)
                assertTrue("[second" in menu, menu)
                // Focus starts at selected unavailable (last); Up selects second.
                sendKeyEvent(KeyboardEvent(codepoint = 57352))
                titleSnapshot("[second")
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                titleSnapshot("Title generation")
                assertEquals<List<OpenAiModelId?>>(listOf(OpenAiModelId("second")), deps.modelWrites)
            }
        }
    }
    test("full reasoning menu renders fixed options keyboard choice and Escape without acceptance") {
        val deps = TitleRenderPorts()
        withTitleRenderer(deps) { vm ->
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(30)) { RenderTitleSettings(vm) }
                    }
                }
                clickTitleText(snapshot, "[low]")
                val menu = titleSnapshot("[max")
                for (option in listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")) {
                    assertTrue("[$option" in menu, menu)
                }
                sendKeyEvent(KeyboardEvent(codepoint = 57353))
                titleSnapshot("[medium")
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                titleSnapshot("Title generation")
                assertEquals<List<ReasoningEffort>>(listOf(ReasoningEffort.Medium), deps.reasoningWrites)
                clickTitleText(titleSnapshot("Title reasoning"), "[low]")
                titleSnapshot("[max")
                sendKeyEvent(KeyboardEvent(codepoint = 27))
                val closed = titleSnapshot("Title generation")
                assertFalse("[max" in closed, closed)
                assertEquals(1, deps.reasoningWrites.size)
            }
        }
    }
    test("application failure acknowledgement in host and closed rendering have no second authority") {
        val deps = TitleRenderPorts()
        deps.operationFailure.value = true
        withTitleRenderer(deps) { vm ->
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(30)) {
                            val state by vm.state.collectAsState()
                            val menus = rememberTwoChoiceDropdowns(TitleChoiceField.Model.name, TitleChoiceField.Reasoning.name)
                            Column {
                                SettingsOperationFailureBanner(state.operationFailure, vm::dismissFailure)
                                SessionTitleSettingsContent(vm, menus.renderer)
                            }
                            with(menus.renderer) { Menus() }
                        }
                    }
                }
                assertTrue("Could not confirm a Settings operation" in snapshot, snapshot)
                clickTitleText(snapshot, "[Dismiss]")
                assertFalse("Could not confirm a Settings operation" in titleSnapshot("Title generation"))
                vm.close()
                assertFalse("Title generation" in titleSnapshot(""))
            }
        }
        deps.operationFailure.value = true
        withTitleRenderer(deps) { vm ->
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(30)) { RenderTitleSettings(vm) }
                    }
                }
                assertFalse("Could not confirm a Settings operation" in snapshot, snapshot)
                assertTrue(vm.state.value.operationFailure)
            }
        }
    }
}

@Composable
private fun BoxScope.RenderTitleSettings(vm: SessionTitleSettingsViewModel) {
    val menus = rememberTwoChoiceDropdowns(TitleChoiceField.Model.name, TitleChoiceField.Reasoning.name)
    Column { SessionTitleSettingsContent(vm, menus.renderer) }
    with(menus.renderer) { Menus() }
}

private suspend fun withTitleRenderer(deps: TitleRenderPorts, action: suspend (SessionTitleSettingsViewModel) -> Unit) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val vm = createSessionTitleSettingsViewModel(deps, scope)
    try { action(vm) } finally { vm.close(); scope.cancel() }
}

private suspend fun TestMosaic<String>.titleSnapshot(expected: String): String {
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

private suspend fun TestMosaic<String>.clickTitleText(snapshot: String, text: String) {
    val lines = snapshot.lines()
    val row = lines.indexOfFirst { text in it }
    assertTrue(row >= 0, snapshot)
    val column = lines[row].indexOf(text) + 1
    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
    titleSnapshot("")
    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Release))
    titleSnapshot("")
}

private class TitleRenderPorts : SessionTitleSettingsDependencies {
    override val settings = MutableStateFlow(SessionTitleSettings())
    override val defaultModel = OpenAiModelId("injected-render-default")
    val models = MutableStateFlow(
        listOf(ModelInfo(OpenAiModelId("first"), "first"), ModelInfo(OpenAiModelId("second"), "second")),
    )
    override val providerCatalogs = MutableStateFlow(
        listOf(
            io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry(
                provider = io.github.stream29.kodex.app.settings.contract.ProviderSummary(
                    id = "provider-1",
                    label = "Default",
                    protocol = io.github.stream29.kodex.app.settings.contract.ProviderProtocol.ChatGptOAuth,
                    capabilities = setOf(io.github.stream29.kodex.app.settings.contract.ProviderCapability.Llm),
                    compactionStrategy = io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy.RemoteV2,
                    updatedAt = kotlin.time.Instant.fromEpochSeconds(0),
                ),
                models = models.value,
                catalogStatus = io.github.stream29.kodex.openai.ModelCatalogStatus(
                    source = io.github.stream29.kodex.openai.ModelCatalogSource.BuiltIn,
                    modelCount = models.value.size,
                ),
            ),
        ),
    )
    override val operationFailure = MutableStateFlow(false)
    val enabledWrites = mutableListOf<Boolean>()
    val providerWrites = mutableListOf<String?>()
    val modelWrites = mutableListOf<OpenAiModelId?>()
    val reasoningWrites = mutableListOf<ReasoningEffort>()
    override fun setEnabled(expected: Boolean, enabled: Boolean): Boolean {
        enabledWrites += enabled
        return true
    }
    override fun setProviderId(expected: String?, providerId: String?): Boolean {
        providerWrites += providerId
        return true
    }
    override fun setModel(expected: OpenAiModelId?, model: OpenAiModelId?): Boolean {
        modelWrites += model
        return true
    }
    override fun setReasoningEffort(expected: ReasoningEffort, reasoningEffort: ReasoningEffort): Boolean {
        reasoningWrites += reasoningEffort
        return true
    }
    override fun reportFailure(failure: Throwable) { operationFailure.value = true }
    override fun dismissFailure() { operationFailure.value = false }
}
