package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.ui.compose.rememberComposeAgentStatusRenderer
import io.github.stream29.kodex.cli.app.ApplicationDraftStatusContent
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.createBuiltInLocalEnvironmentDescriptor
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.io.files.Path
import kotlin.test.*

val offscreenDraftStatusTest by testSuite {
    test("draft status borrows the runtime child and preserves exact directory and settings intents") { runtimeScene { _, child, _ ->
        val settings = KodexAgentSettings(OpenAiModelId("not-the-runtime-child"), cwd = Path("/exact/root-draft"))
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

    test("draft environment selector lists local and remote environments and invokes selectEnvironment") { runtimeScene { _, child, _ ->
        val settings = KodexAgentSettings(OpenAiModelId("test-model"), cwd = Path("/Users/stream/proj"))
        val localEnv = createBuiltInLocalEnvironmentDescriptor(OsPlatform.Linux, "cloud-host")
        val remoteMac = EnvironmentDescriptor(
            environmentId = EnvironmentId("macbook"),
            displayName = "MacBook Pro",
            osPlatform = OsPlatform.Macos,
            hostname = "macbook.local",
            capabilities = EnvironmentCapabilities(emptySet()),
            status = EnvironmentStatus.Online,
        )
        val remoteOffline = EnvironmentDescriptor(
            environmentId = EnvironmentId("xiaoxin"),
            displayName = "Xiaoxin Ubuntu",
            osPlatform = OsPlatform.Linux,
            hostname = "xiaoxin.lan",
            capabilities = EnvironmentCapabilities(emptySet()),
            status = EnvironmentStatus.Offline,
        )
        var selectedEnvId by mutableStateOf("local")
        val selectedCalls = mutableListOf<String>()
        val scene = OffscreenScene.create(width = 960, height = 360) {
            ApplicationDraftStatusContent(
                settings = settings,
                runtimeConfiguration = child,
                renderer = rememberComposeAgentStatusRenderer(),
                onBrowseWorkingDirectory = {},
                onOpenSettings = {},
                selectedEnvironmentId = selectedEnvId,
                environments = listOf(localEnv, remoteMac, remoteOffline),
                onSelectEnvironment = { envId ->
                    selectedCalls += envId
                    selectedEnvId = envId
                },
            )
        }
        try {
            scene.settle {
                scene.hasText("local (cloud-host) · Online") &&
                    scene.hasDescription("Environment: local (cloud-host) (Online)")
            }
            scene.clickDescription("Environment: local (cloud-host) (Online)")
            scene.settle {
                scene.hasText("MacBook Pro") &&
                    scene.hasText("macOS · macbook.local · Online") &&
                    scene.hasText("Xiaoxin Ubuntu") &&
                    scene.hasText("Linux · xiaoxin.lan · Offline")
            }
            scene.click("MacBook Pro")
            scene.settle {
                selectedCalls == listOf("macbook") &&
                    scene.hasText("MacBook Pro · Online") &&
                    !scene.hasText("macOS · macbook.local · Online")
            }
            // Keyboard navigation can also switch to an offline environment to inspect or pre-stage
            scene.key(Key.Enter)
            scene.settle { scene.hasText("Xiaoxin Ubuntu") }
            scene.clickDescription("Select environment xiaoxin: Xiaoxin Ubuntu (Linux · xiaoxin.lan · Offline)")
            scene.settle {
                selectedCalls == listOf("macbook", "xiaoxin") &&
                    scene.hasText("Xiaoxin Ubuntu · Offline") &&
                    scene.hasDescription("Environment: Xiaoxin Ubuntu (Offline)")
            }
        } finally { scene.close() }
    } }
}
