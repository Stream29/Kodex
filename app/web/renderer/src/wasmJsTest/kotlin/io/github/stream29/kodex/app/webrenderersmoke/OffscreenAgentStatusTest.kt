package io.github.stream29.kodex.app.webrenderersmoke

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.ui.compose.*
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.io.files.Path
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.math.abs

val offscreenAgentStatusTest by testSuite {
    test("draft-style status controls flow in render order on narrow widths") { runtimeScene { _, child, _ ->
        val agent = StatusTestAgent(child)
        var width by mutableStateOf(1200.dp)
        val scene = OffscreenScene.create(width = 1300) {
            Box(Modifier.width(width)) {
                AgentRuntimeStatusContent(
                    agent, AgentStateSnapshot.UserMessage, TurnState.NotActive,
                    KodexAgentSettings(
                        cwd = AgentCwd("local", "/cwd"),
                        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = checkNotNull(child.state.value.responsesConfiguration).model)),
                    ),
                    AgentStatusMetrics(123, null, null), rememberComposeAgentStatusRenderer(), {}, {},
                )
            }
        }
        try {
            scene.settle { scene.hasText("Resume") && scene.hasText("Settings") }
            val wideResume = scene.text("Resume").boundsInWindow
            val wideSettings = scene.text("Settings").boundsInWindow
            assertEquals(wideResume.top, wideSettings.top)
            assertTrue(wideSettings.left > wideResume.right)
            width = 170.dp
            scene.settle { scene.text("Settings").boundsInWindow.top > scene.text("Resume").boundsInWindow.top }
            val resume = scene.text("Resume").boundsInWindow
            val compact = scene.text("Compact").boundsInWindow
            val model = scene.text("test-model max fast").boundsInWindow
            val settings = scene.text("Settings").boundsInWindow
            assertTrue(settings.top >= model.top)
            assertTrue(resume.top <= compact.top)
            assertTrue(compact.top <= model.top)
        } finally { scene.close() }
    } }
    test("shared toolbar branches and exact commands retain borrowed runtime child") { runtimeScene { ports, child, _ ->
        val agent = StatusTestAgent(child)
        var tokens: Long? by mutableStateOf(null)
        var browse = 0
        var settings = 0
        val scene = OffscreenScene.create {
            AgentRuntimeStatusContent(
                agent, agent.state.collectAsState().value, agent.turnState.collectAsState().value,
                KodexAgentSettings(
                    cwd = AgentCwd("local", "/opaque/backend/cwd"),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = checkNotNull(child.state.value.responsesConfiguration).model)),
                ),
                tokens?.let { AgentStatusMetrics(it, null, null) },
                rememberComposeAgentStatusRenderer(), { browse++ }, { settings++ },
            )
        }
        try {
            scene.settle { scene.hasText("Resume") && scene.hasDescription("Runtime: test-model max fast") }
            scene.click("Resume")
            scene.click("Compact")
            assertEquals(listOf("resume", "compact"), agent.commands)
            scene.clickDescription("Working directory: Unknown:/opaque/backend/cwd")
            scene.click("Settings")
            assertEquals(1, browse)
            assertEquals(1, settings)
            agent.state.value = AgentStateSnapshot.Empty
            scene.settle { !scene.hasText("Compact") && !scene.hasText("Resume") }
            agent.state.value = AgentStateSnapshot.Error(canResume = false, canCompact = false)
            scene.settle { !scene.hasText("Compact") && !scene.hasText("Resume") }
            agent.state.value = AgentStateSnapshot.Error(canResume = false, canCompact = true)
            scene.settle { scene.hasText("Compact") && !scene.hasText("Resume") }
            agent.state.value = AgentStateSnapshot.Error(canResume = true, canCompact = false)
            scene.settle { !scene.hasText("Compact") && scene.hasText("Resume") }
            agent.state.value = AgentStateSnapshot.Error(canResume = true, canCompact = true)
            scene.settle { scene.hasText("Compact") && scene.hasText("Resume") }
            agent.state.value = AgentStateSnapshot.ToolPending(listOf(PendingReadMedia(
                "media", arguments = ReadMediaToolArguments("sample.png"),
            )))
            tokens = 0L
            scene.settle { scene.hasText("Resume") && scene.hasText("Clear pending") && !scene.hasText("0t") }
            scene.click("Clear pending")
            agent.turnState.value = activeTestTurnState(TurnPhase.Compacting)
            agent.state.value = AgentStateSnapshot.Compacted
            tokens = 123L
            scene.settle { scene.hasText("Stop") && !scene.hasText("Compact") && scene.hasText("123t") }
            scene.click("Stop")
            assertEquals(listOf("resume", "compact", "clear", "cancel"), agent.commands)
            tokens = null
            scene.settle { !scene.hasText("123t") }
            assertTrue(ports.tuples.isEmpty())
            scene.frame()
        } finally { scene.close() }
        assertEquals(0, agent.closeCount)
        assertFalse(child.state.value.closed)
    } }
    test("captured toolbar command never targets a replacement owner") { runtimeScene { _, child, _ ->
        val first = StatusTestAgent(child)
        val second = StatusTestAgent(child)
        var selected by mutableStateOf(first)
        var rendered: StatusTestAgent? = null
        var captured: (() -> Unit)? = null
        val scene = OffscreenScene.create {
            rendered = selected
            val graphical = rememberComposeAgentStatusRenderer()
            val renderer = object : AgentStatusRenderer by graphical {
                @Composable
                override fun Action(label: String, enabled: Boolean, onClick: () -> Unit) {
                    if (label == "Resume" && selected === first) captured = onClick
                    graphical.Action(label, enabled, onClick)
                }
            }
            AgentRuntimeStatusContent(
                selected, AgentStateSnapshot.UserMessage, TurnState.NotActive,
                KodexAgentSettings(
                    cwd = AgentCwd("local", "/opaque"),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = checkNotNull(child.state.value.responsesConfiguration).model)),
                ),
                null,
                renderer, {}, {},
            )
        }
        try {
            scene.settle { captured != null }
            val old = assertNotNull(captured)
            selected = second
            scene.settle { rendered === second }
            old()
            scene.click("Resume")
            assertEquals(listOf("resume"), first.commands)
            assertEquals(listOf("resume"), second.commands)
        } finally { scene.close() }
        assertEquals(0, first.closeCount + second.closeCount)
    } }
    test("metrics badge explains client-observed speed on hover, including true zero") { offscreenTest {
        val scene = OffscreenScene.create(width = 550, height = 180) {
            Box(Modifier.width(400.dp)) {
                rememberComposeAgentStatusRenderer().Metrics(
                    AgentStatusMetrics(64_000, 256_000, ResponseTpsSample(0, 1_000_000_000)),
                )
            }
        }
        try {
            val label = "64000t/256000t(25%) 0tps"
            scene.settle { scene.hasText(label) }
            val tip = "Current context: 64000 of 256000 tokens (25% of the effective context window).\n" +
                "Estimated output speed of the latest completed response: 0 tps " +
                "(based on client-observed response time, not live generation speed)."
            assertFalse(scene.hasText(tip))
            scene.scene.sendPointerEvent(PointerEventType.Move, scene.text(label).boundsInWindow.center)
            scene.settle("usage and TPS hover explanation") { scene.hasText(tip) }
        } finally { scene.close() }
    } }
    test("live separator toggles controlled latest action and rounds shared duration") { offscreenTest {
        var duration by mutableStateOf<kotlin.time.Duration?>(null)
        var showLatest by mutableStateOf(false)
        var latest = 0
        val scene = OffscreenScene.create {
            AgentHistorySeparatorContent(duration, showLatest, { latest++; showLatest = false }, rememberComposeAgentHistorySeparatorRenderer())
        }
        try {
            scene.frame()
            assertFalse(scene.hasDescription("Scroll to latest"))
            duration = 1_500.milliseconds
            showLatest = true
            scene.settle { scene.hasText("Worked for 2s") && scene.hasDescription("Scroll to latest") }
            scene.clickDescription("Scroll to latest")
            scene.settle { latest == 1 && !scene.hasDescription("Scroll to latest") }
            assertTrue(scene.hasText("Worked for 2s"))
            duration = null
            scene.settle { !scene.hasText("Worked for 2s") }
            scene.frame()
        } finally { scene.close() }
    } }
    test("ComposeHistorySeparator keeps long labels single-line on narrow viewports") { offscreenTest {
        val longLabel = "Worked for 1234567890 seconds inside a narrow separator"
        val scene = OffscreenScene.create(width = 140) {
            ComposeHistorySeparator(longLabel, showScrollToLatest = true, "Scroll to latest", {})
        }
        try {
            scene.settle { scene.hasText(longLabel) && scene.hasDescription("Scroll to latest") }
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            assertTrue(
                assertNotNull(scene.text(longLabel).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)
                    .invoke(layouts),
            )
            assertEquals(1, layouts.single().lineCount)
        } finally { scene.close() }
    } }
    for (width in listOf(120, 360)) for (scale in listOf(1f, 1.5f)) {
        test("latest action is centered and separates line width=$width scale=$scale") { offscreenTest {
            var duration by mutableStateOf<kotlin.time.Duration?>(null)
            var showLatest by mutableStateOf(false)
            var clicks = 0
            val scene = OffscreenScene.create(width = width) {
                CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                    AgentHistorySeparatorContent(duration, showLatest, { clicks++ }, rememberComposeAgentHistorySeparatorRenderer())
                }
            }
            fun tagged(tag: String) = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.TestTag) == tag
            }
            fun button() = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Scroll to latest") == true
            }
            try {
                scene.frame()
                assertFalse(scene.hasDescription("Scroll to latest"))
                assertFalse(scene.hasText("Worked for 2s"))
                duration = 1_500.milliseconds
                scene.settle { scene.hasText("Worked for 2s") }
                assertFalse(scene.hasDescription("Scroll to latest"))
                showLatest = true
                scene.settle { scene.hasDescription("Scroll to latest") }
                val action = button().boundsInRoot
                val label = scene.text("Worked for 2s").boundsInRoot
                val left = tagged("history-separator-left").boundsInRoot
                val right = tagged("history-separator-right").boundsInRoot
                assertTrue(abs(action.center.x - width / 2f) <= 1f)
                assertTrue(label.right <= action.left)
                assertTrue(left.right <= action.left && right.left >= action.right)
                assertTrue(left.width > 0f && right.width > 0f)
                scene.key(Key.Tab)
                scene.settle { button().config.getOrNull(SemanticsProperties.Focused) == true }
                scene.key(Key.Enter)
                scene.settle { clicks == 1 }
                scene.clickDescription("Scroll to latest")
                assertEquals(2, clicks)
                duration = null
                scene.settle { !scene.hasText("Worked for 2s") }
                assertTrue(scene.hasDescription("Scroll to latest"))
                showLatest = false
                scene.settle { !scene.hasDescription("Scroll to latest") }
            } finally { scene.close() }
        } }
    }

    for (dark in listOf(false, true)) {
        test("active Agent renders one workspace button with an accessible environment status dark=$dark") { runtimeScene { _, child, _ ->
            val agent = StatusTestAgent(child)
            var status by mutableStateOf(EnvironmentStatus.Online)
            val scene = OffscreenScene.create(width = 900, height = 160) {
                MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                    AgentRuntimeStatusContent(
                        viewModel = agent,
                        state = AgentStateSnapshot.AssistantFinal,
                        turnState = TurnState.NotActive,
                        settings = KodexAgentSettings(
                            cwd = AgentCwd("macbook", "/workspace/app"),
                            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = checkNotNull(child.state.value.responsesConfiguration).model)),
                        ),
                        metrics = AgentStatusMetrics(42L, null, null),
                        renderer = rememberComposeAgentStatusRenderer(),
                        onBrowseWorkingDirectory = {},
                        onOpenSettings = {},
                        environment = EnvironmentDescriptor(
                            environmentId = EnvironmentId("macbook"),
                            displayName = "MacBook Pro",
                            osPlatform = OsPlatform.Macos,
                            hostname = "macbook.local",
                            capabilities = EnvironmentCapabilities(),
                            status = status,
                        ),
                    )
                }
            }
            try {
                val workspace = "MacBook Pro:/workspace/app"
                suspend fun settleStatus(label: String) {
                    scene.settle {
                        scene.hasText(workspace) && scene.nodes().any { node ->
                            node.config.getOrNull(SemanticsProperties.ContentDescription)
                                ?.contains("Working directory: $workspace") == true &&
                                node.config.getOrNull(SemanticsProperties.StateDescription) == label
                        }
                    }
                }
                settleStatus("Online")
                val onlineRaster = scene.frame()
                status = EnvironmentStatus.Offline
                settleStatus("Offline")
                val offlineRaster = scene.frame()
                assertFalse(onlineRaster.contentEquals(offlineRaster), "Offline workspace must change visible rendering")
                status = EnvironmentStatus.Revoked
                settleStatus("Revoked")
            } finally { scene.close() }
        } }
    }
}

private class StatusTestAgent(override val runtimeConfiguration: RuntimeConfigurationViewModel) : SidebarTestAgent() {
    override val state = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.UserMessage)
    override val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
    val commands = mutableListOf<String>()
    override fun resume() { commands += "resume" }
    override fun cancel() { commands += "cancel" }
    override fun clearPending() { commands += "clear" }
    override fun forceCompact() { commands += "compact" }
}
