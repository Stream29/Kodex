package io.github.stream29.kodex.cli.sessionsettings

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Column
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.settings.createSessionSettingsViewModel
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.settings.rememberChoiceDropdowns
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

val sessionSettingsComponentTest by testSuite {
    test("Current Session renders name and compaction management without redundant runtime controls") {
        val source = SessionRenderSource()
        withRenderer(source) { vm ->
            runMosaicTest {
                val rendered = setContentAndSnapshot { RenderSessionSettings(vm) }
                assertContains(rendered, "Session name")
                assertContains(rendered, "[Rename]")
                assertContains(rendered, "Auto-compaction token limit")
                assertContains(rendered, "[Clear limit]")
                assertFalse("Working directory" in rendered, rendered)
                assertFalse("Provider configuration" in rendered, rendered)
                assertFalse("Model behavior" in rendered, rendered)
                assertFalse("Questions" in rendered, rendered)
                assertTrue(source.writes.isEmpty())
            }
        }
    }

    test("an unavailable target renders no management controls") {
        val source = SessionRenderSource()
        source.state.value = SessionSettingsDataState.Unavailable
        withRenderer(source) { vm ->
            runMosaicTest {
                val rendered = setContentAndSnapshot { RenderSessionSettings(vm) }
                assertContains(rendered, "No selected session")
                assertFalse("Rename" in rendered, rendered)
                assertFalse("Auto-compaction" in rendered, rendered)
                assertTrue(source.writes.isEmpty())
            }
        }
    }
}

@Composable
private fun RenderSessionSettings(vm: SessionSettingsViewModel) {
    WithMosaicComponentRenderers {
        TuiPopupHost(Modifier.width(100).height(32)) {
            val menus = rememberChoiceDropdowns(emptyList())
            Column { SessionSettingsContent(vm, menus.renderer) }
        }
    }
}

private suspend fun withRenderer(source: SessionRenderSource, action: suspend (SessionSettingsViewModel) -> Unit) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val vm = createSessionSettingsViewModel(SessionSettingsDependencies(source, MutableStateFlow(emptyList())), scope)
    try { action(vm) } finally { vm.close(); scope.cancel() }
}

private class SessionRenderSource : SessionSettingsDataSource {
    override val state = MutableStateFlow<SessionSettingsDataState>(SessionSettingsDataState.Available(
        SessionSettingsSnapshot(0, "Target", KodexAgentSettings(
            cwd = AgentCwd("local", "/original"),
            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("provider", OpenAiModelId("model"))),
            autoCompactionTokenLimit = 80_000,
        ), editable = true),
    ))
    val writes = mutableListOf<Long?>()
    override suspend fun tryUpdateSettings(expectedRevision: Long, settings: KodexAgentSettings): Boolean {
        writes += settings.autoCompactionTokenLimit
        return true
    }
    override suspend fun tryRenameSession(expectedRevision: Long, sessionName: String) = true
    override fun close() = Unit
}
