package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.mutableStateOf
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.settings.createSessionSettingsViewModel
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.compose.rememberComposeSettingsRenderer
import io.github.stream29.kodex.cli.sessionsettings.SessionSettingsChildren
import io.github.stream29.kodex.cli.sessionsettings.SessionSettingsContent
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

val offscreenSessionSettingsTest by testSuite {
    test("Current Session owns only name and compaction limit, with no workspace or runtime controls") { offscreenTest {
        val source = SessionSettingsSource()
        val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
        val child = createSessionSettingsViewModel(SessionSettingsDependencies(source, MutableStateFlow(emptyList())), owner)
        val show = mutableStateOf(true)
        val scene = OffscreenScene.create {
            if (show.value) {
                SessionSettingsContent(child, rememberComposeSettingsRenderer())
                SessionSettingsChildren(child, rename = { _, _ -> UiText("Exact rename") }, directory = { _, _ ->
                    error("This surface must not open a workspace picker")
                })
            }
        }
        try {
            scene.settle { scene.hasText("Rename") && scene.hasText("Clear limit") }
            assertFalse(scene.hasText("Browse"))
            assertFalse(scene.hasText("Provider configuration"))
            assertFalse(scene.hasText("Questions"))
            assertTrue(source.writes.isEmpty())
            scene.click("Clear limit")
            scene.settle { source.writes.size == 1 }
            assertEquals(listOf<Pair<Long, Long?>>(0L to null), source.writes)
            scene.click("Rename")
            scene.settle { scene.hasText("Exact rename") }
            val handle = assertNotNull(child.rename.value)
            show.value = false
            scene.settle { child.rename.value == null }
            assertFalse(handle.viewModel.isActive)
            assertEquals(0, source.closes)
        } finally {
            scene.close()
            child.close()
            owner.coroutineContext.job.cancelAndJoin()
        }
    } }
}

internal class SessionSettingsSource : SessionSettingsDataSource {
    override val state = MutableStateFlow<SessionSettingsDataState>(SessionSettingsDataState.Available(
        SessionSettingsSnapshot(
            revision = 0,
            sessionName = "Target",
            settings = KodexAgentSettings(
                cwd = AgentCwd("local", "/fixture"),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("default-provider", OpenAiModelId("orphan"))),
                autoCompactionTokenLimit = 80_000,
            ),
            editable = true,
        ),
    ))
    val writes = mutableListOf<Pair<Long, Long?>>()
    var closes = 0
    override suspend fun tryUpdateSettings(expectedRevision: Long, settings: KodexAgentSettings): Boolean {
        writes += expectedRevision to settings.autoCompactionTokenLimit
        return true
    }
    override suspend fun tryRenameSession(expectedRevision: Long, sessionName: String) = true
    override fun close() { closes++ }
}
