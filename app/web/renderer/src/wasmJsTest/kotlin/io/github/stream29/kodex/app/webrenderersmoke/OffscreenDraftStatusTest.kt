package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Column
import de.infix.testBalloon.framework.core.testSuite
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
        val settings = KodexAgentSettings(OpenAiModelId("not-the-runtime-child"), cwd = "/exact/root-draft")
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

    test("draft starts without a selection and only offers online daemons") { runtimeScene { _, child, _ ->
        val settings = KodexAgentSettings(OpenAiModelId("test-model"), cwd = "/Users/stream/proj")
        val remoteMac = EnvironmentDescriptor(
            environmentId = EnvironmentId("macbook"),
            displayName = "MacBook Pro",
            osPlatform = OsPlatform.Macos,
            hostname = "macbook.local",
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
        var selectedEnvId by mutableStateOf("")
        val selectedCalls = mutableListOf<String>()
        val scene = OffscreenScene.create(width = 960, height = 360) {
            ApplicationDraftStatusContent(
                settings = settings,
                runtimeConfiguration = child,
                renderer = rememberComposeAgentStatusRenderer(),
                onBrowseWorkingDirectory = {},
                onOpenSettings = {},
                selectedEnvironmentId = selectedEnvId,
                environments = listOf(remoteMac, remoteOffline, revoked),
                onSelectEnvironment = { envId ->
                    selectedCalls += envId
                    selectedEnvId = envId
                },
            )
        }
        try {
            scene.settle {
                scene.hasText("No daemon selected") && scene.hasDescription("No daemon selected")
            }
            scene.clickDescription("No daemon selected")
            scene.settle {
                scene.hasText("MacBook Pro") &&
                    scene.hasText("macOS · macbook.local · Online")
            }
            assertFalse(scene.hasText("Xiaoxin Ubuntu"))
            assertFalse(scene.hasText("Retired daemon"))
            scene.click("MacBook Pro")
            scene.settle {
                selectedCalls == listOf("macbook") &&
                    scene.hasText("MacBook Pro · Online") &&
                    !scene.hasText("macOS · macbook.local · Online")
            }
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
