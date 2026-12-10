package io.github.stream29.kodex.app.webrenderersmoke

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Column
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.ui.compose.ComposeDaemonOnboarding
import io.github.stream29.kodex.app.ui.compose.rememberComposeAgentStatusRenderer
import io.github.stream29.kodex.cli.app.ApplicationDraftStatusContent
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.io.files.Path
import kotlin.test.*

val offscreenDraftStatusTest by testSuite {
    test("draft status borrows the runtime child and preserves exact directory and settings intents") { runtimeScene { _, child, _ ->
        val settings = io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings(
            cwd = AgentCwd("local", "/exact/root-draft"),
            providerConfig = io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection.Responses(model = OpenAiModelId("not-the-runtime-child")),
        )
        var directories = 0
        var openedSettings = 0
        val scene = OffscreenScene.create {
            ApplicationDraftStatusContent(
                settings, child, rememberComposeAgentStatusRenderer(),
                { directories++ }, { openedSettings++ },
            )
        }
        try {
            scene.settle { scene.hasText("test-model max fast") && scene.hasDescription("Working directory: /exact/root-draft") }
            assertFalse(scene.hasText("not-the-runtime-child"))
            scene.clickDescription("Working directory: /exact/root-draft")
            scene.click("Settings")
            scene.settle { directories == 1 && openedSettings == 1 }
            assertFalse(child.state.value.closed)
            scene.frame()
        } finally { scene.close() }
        assertFalse(child.state.value.closed)
    } }

    test("draft uses one chooser entry before and after a location is committed") { runtimeScene { _, child, _ ->
        val remoteMac = EnvironmentDescriptor(
            environmentId = EnvironmentId("macbook"),
            displayName = "MacBook Pro",
            osPlatform = OsPlatform.Macos,
            hostname = "macbook.local",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
        )
        var selectedEnvId by mutableStateOf("")
        var openedPicker = 0
        val scene = OffscreenScene.create(width = 960, height = 360) {
            ApplicationDraftStatusContent(
                settings = io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings(
                    cwd = AgentCwd(selectedEnvId.ifEmpty { "fixture" }, "/Users/stream/proj"),
                    providerConfig = io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection.Responses(model = OpenAiModelId("test-model")),
                ),
                runtimeConfiguration = child,
                renderer = rememberComposeAgentStatusRenderer(),
                onBrowseWorkingDirectory = { openedPicker++ },
                onOpenSettings = {},
                selectedEnvironmentId = selectedEnvId,
                environments = listOf(remoteMac),
            )
        }
        try {
            scene.settle { scene.hasDescription("Working directory: Select directory") }
            scene.clickDescription("Working directory: Select directory")
            assertEquals(1, openedPicker)
            selectedEnvId = "macbook"
            scene.settle { scene.hasDescription("Working directory: MacBook Pro:/Users/stream/proj") }
            assertFalse(scene.hasText("MacBook Pro · Online"))
            assertFalse(scene.hasText("/Users/stream/proj"))
            scene.clickDescription("Working directory: MacBook Pro:/Users/stream/proj")
            assertEquals(2, openedPicker)
        } finally { scene.close() }
    } }

    test("onboarding copies the exact registration command and preserves access to Settings") { offscreenTest {
        val command = "kodex daemon register --backend-url https://kodex.example --env-id <name>"
        val copied = mutableListOf<String>()
        var openedSettings = 0
        val scene = OffscreenScene.create {
            Column {
                ComposeDaemonOnboarding(command, { openedSettings++ }) { text, done ->
                    copied += text
                    done(true)
                }
            }
        }
        try {
            scene.settle { scene.hasText(command) && scene.hasText("No execution daemons are online") }
            scene.click("Copy registration command")
            scene.settle { scene.hasText("Command copied.") }
            assertEquals(listOf(command), copied)
            scene.click("Settings")
            assertEquals(1, openedSettings)
        } finally { scene.close() }
    } }
}
