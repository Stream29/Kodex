package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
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
    test("full renderer preserves section order and displays the stored model and custom reasoning") {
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
                for (label in listOf("Title generation", "Title provider", "Title model", "Title reasoning")) {
                    val next = snapshot.indexOf(label)
                    assertTrue(next > previous, snapshot)
                    previous = next
                }
                assertTrue("gpt-6-luna" in snapshot, snapshot)
                assertTrue("provider-effort" in snapshot, snapshot)
            }
        }
    }
    test("disabled model and reasoning do not open or write; provider remains selectable") {
        val deps = TitleRenderPorts()
        deps.settings.value = deps.settings.value.copy(providerId = null)
        withTitleRenderer(deps) { vm ->
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(30)) { RenderTitleSettings(vm) }
                    }
                }
                assertTrue("Disabled" in snapshot, snapshot)
                clickTitleText(snapshot, "gpt-6-luna")
                clickTitleText(titleSnapshot("Title reasoning"), "[low]")
                val disabled = titleSnapshot("Title model")
                assertFalse("[first" in disabled, disabled)
                assertFalse("[max" in disabled, disabled)
                assertTrue(deps.modelWrites.isEmpty())
                assertTrue(deps.reasoningWrites.isEmpty())
                clickTitleText(disabled, "[Disabled")
                clickTitleText(titleSnapshot("[Default"), "[Default")
                assertEquals(listOf<String?>("provider-1"), deps.providerWrites)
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
                assertEquals(listOf(OpenAiModelId("second")), deps.modelWrites)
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
    test("closed title settings unmount the controls") {
        val deps = TitleRenderPorts()
        withTitleRenderer(deps) { vm ->
            runMosaicTest {
                setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(30)) { RenderTitleSettings(vm) }
                    }
                }
                vm.close()
                assertFalse("Title generation" in titleSnapshot(""))
            }
        }
    }
}

@Composable
private fun BoxScope.RenderTitleSettings(vm: SessionTitleSettingsViewModel) {
    val menus = rememberChoiceDropdowns(TitleChoiceField.entries.map { it.name })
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
    override val settings = MutableStateFlow(SessionTitleSettings(providerId = "provider-1"))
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
                baseModels = models.value,
                catalogStatus = io.github.stream29.kodex.openai.ModelCatalogStatus(
                    source = io.github.stream29.kodex.openai.ModelCatalogSource.BuiltIn,
                    modelCount = models.value.size,
                ),
            ),
        ),
    )
    val providerWrites = mutableListOf<String?>()
    val modelWrites = mutableListOf<OpenAiModelId>()
    val reasoningWrites = mutableListOf<ReasoningEffort>()
    override fun setProviderId(expected: String?, providerId: String?) {
        providerWrites += providerId
    }
    override fun setModel(expected: OpenAiModelId, model: OpenAiModelId) {
        modelWrites += model
    }
    override fun setReasoningEffort(expected: ReasoningEffort, reasoningEffort: ReasoningEffort) {
        reasoningWrites += reasoningEffort
    }
    override fun reportFailure(failure: Throwable) { throw AssertionError("Unexpected title settings failure", failure) }
    override fun dismissFailure() = Unit
}
