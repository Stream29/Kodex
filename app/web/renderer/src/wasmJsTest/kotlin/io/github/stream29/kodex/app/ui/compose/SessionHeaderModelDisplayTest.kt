@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationModelOption
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationProviderOption
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.projectRuntimeMenuControls
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.cli.app.AgentPageMeasureInputs
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.jetbrains.skiko.wasm.onWasmReady
import kotlin.coroutines.resume
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val sessionHeaderModelDisplayTest by testSuite {
    val modelA = RuntimeConfigurationModelOption(OpenAiModelId("gpt-5.4"), listOf(ReasoningEffort.Medium), listOf(ServiceTier.Default))
    val modelG = RuntimeConfigurationModelOption(OpenAiModelId("gemini-2.5-pro"), emptyList(), emptyList())
    val responsesProvider = RuntimeConfigurationProviderOption("p1", "OpenAI Main", ProviderProtocol.CodexApi, listOf(modelA))
    val secondProvider = RuntimeConfigurationProviderOption("p2", "OpenAI Backup", ProviderProtocol.CodexApi, listOf(modelA))
    val geminiStored = RuntimeConfigurationProviderOption("g1", "Gemini", ProviderProtocol.GeminiInteractions, listOf(modelG), geminiStore = true)
    val geminiUnstored = RuntimeConfigurationProviderOption("g2", "Gemini NoStore", ProviderProtocol.GeminiInteractions, listOf(modelG), geminiStore = false)

    fun expectedTrigger(state: RuntimeConfigurationState): String? =
        projectRuntimeMenuControls(state)
            .firstOrNull { it.id == RuntimeMenuControl.ProviderModelId }
            ?.triggerLabel

    test("header model label matches projectRuntimeMenuControls verbatim across Responses, ACP, Gemini, and Unselected") {
        val singleResponses = RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Responses("p1", OpenAiModelId("gpt-5.4"), ReasoningEffort.Medium, ServiceTier.Default),
            providerOptions = listOf(responsesProvider),
            modelOptions = listOf(modelA),
        )
        val multiResponses = singleResponses.copy(providerOptions = listOf(responsesProvider, secondProvider))
        val unavailableResponses = singleResponses.copy(
            runner = (singleResponses.runner as RuntimeRunnerConfiguration.Responses).copy(
                unavailableReason = ExecutionUnavailableReason.ProviderUnavailable("p1"),
            ),
        )

        val acpOptionsInitial = listOf(
            AcpConfigOption("model", "Model", category = "model", currentValue = "m1", options = listOf(AcpConfigChoice("m1", "Claude Sonnet"))),
            AcpConfigOption("thought", "Thinking", category = "thought_level", currentValue = "high", options = listOf(AcpConfigChoice("high", "High"), AcpConfigChoice("low", "Low"))),
        )
        val acpOptionsUpdated = listOf(
            acpOptionsInitial[0],
            acpOptionsInitial[1].copy(currentValue = "low"),
        )
        val acpLive = RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Acp("acp-1", clientName = "agy-macbook", configOptions = acpOptionsInitial, online = true),
        )
        val acpUpdated = RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Acp("acp-1", clientName = "agy-macbook", configOptions = acpOptionsUpdated, online = true),
        )
        val acpOffline = RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Acp("acp-1", clientName = "agy-macbook", configOptions = acpOptionsInitial, online = false),
        )
        val acpUnavailable = RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Acp(
                "acp-1", clientName = "agy-macbook", configOptions = acpOptionsInitial,
                unavailableReason = ExecutionUnavailableReason.AcpClientUnavailable("acp-1"),
            ),
        )

        val geminiOn = RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Gemini("g1", OpenAiModelId("gemini-2.5-pro")),
            providerOptions = listOf(geminiStored, geminiUnstored),
            modelOptions = listOf(modelG),
        )
        val geminiOff = RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Gemini("g2", OpenAiModelId("gemini-2.5-pro")),
            providerOptions = listOf(geminiStored, geminiUnstored),
            modelOptions = listOf(modelG),
        )
        val geminiUnavailable = geminiOn.copy(
            runner = (geminiOn.runner as RuntimeRunnerConfiguration.Gemini).copy(
                unavailableReason = ExecutionUnavailableReason.ProviderUnavailable("g1"),
            ),
        )
        val unselected = RuntimeConfigurationState(runner = RuntimeRunnerConfiguration.Unselected("env-2"))

        val cases = listOf(
            singleResponses, multiResponses, unavailableResponses,
            acpLive, acpUpdated, acpOffline, acpUnavailable,
            geminiOn, geminiOff, geminiUnavailable, unselected,
        )
        for (state in cases) {
            val controls = projectRuntimeMenuControls(state)
            val expected = expectedTrigger(state)
            assertNotNull(expected, "Expected non-null triggerLabel for $state")
            assertEquals(expected, sessionHeaderModelLabel(controls, providerSelectionRequired = false, warningDetail = null))
        }
        assertTrue(expectedTrigger(multiResponses)!!.contains("OpenAI Main"))
        assertTrue(expectedTrigger(acpLive)!!.contains("agy-macbook"))
        assertTrue(expectedTrigger(acpLive)!!.contains("High"))
        assertTrue(expectedTrigger(acpUpdated)!!.contains("Low"))
        assertEquals("Select provider", sessionHeaderModelLabel(projectRuntimeMenuControls(unselected), providerSelectionRequired = true, warningDetail = null))
        assertNull(sessionHeaderModelLabel(emptyList(), providerSelectionRequired = false, warningDetail = null))
        assertEquals("Select provider", sessionHeaderModelLabel(emptyList(), providerSelectionRequired = true, warningDetail = null))
        assertEquals("Provider", sessionHeaderModelLabel(emptyList(), providerSelectionRequired = false, warningDetail = "unavailable"))
    }

    test("wide viewport renders long header model label beyond 220dp and narrow viewport stays within bounds") {
        withContext(Dispatchers.Default) {
            suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
            val longAcpState = RuntimeConfigurationState(
                runner = RuntimeRunnerConfiguration.Acp(
                    clientConfigId = "acp-long",
                    clientName = "agy-macbook-pro-ultra-workstation",
                    configOptions = listOf(
                        AcpConfigOption("model", "Model", category = "model", currentValue = "m1", options = listOf(AcpConfigChoice("m1", "Gemini-2.5-Pro-Experimental-Ultra"))),
                        AcpConfigOption("thought", "Thinking", category = "thought_level", currentValue = "xhigh", options = listOf(AcpConfigChoice("xhigh", "ExtraHigh"))),
                    ),
                    online = true,
                ),
            )
            val settings = KodexAgentSettings(
                cwd = AgentCwd("macbook", "/repo"),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("p1", OpenAiModelId("gpt-5.4"))),
            )
            val inputs = AgentPageMeasureInputs(
                composer = ComposerState(ComposerOwnerId("a1")),
                pendingSteer = emptyList(),
                settings = settings,
                statusMetrics = null,
            )

            fun measureHeaderModelBounds(viewportWidth: Int): Rect {
                var measured: Rect? = null
                val scene = ImageComposeScene(width = viewportWidth, height = 200, density = Density(1f)) {
                    MaterialTheme {
                        Box(Modifier.width(viewportWidth.dp)) {
                            ComposeBuiltInSessionHeader(
                                sessionTitle = "Session",
                                inputs = inputs,
                                runtimeConfiguration = longAcpState,
                                modelSummaryModifier = Modifier.onGloballyPositioned { measured = it.boundsInRoot() },
                            )
                        }
                    }
                }
                try {
                    scene.render(0L)
                    scene.render(16_000_000L)
                    return assertNotNull(measured, "Missing model summary layout measurement")
                } finally {
                    scene.close()
                }
            }

            val wideBounds = measureHeaderModelBounds(760)
            assertTrue(wideBounds.width > 220f, "Expected wide viewport model label > 220px without 220dp cap, got ${wideBounds.width}")
            assertTrue(wideBounds.right <= 760f, "Wide viewport label overflowed right bound: ${wideBounds.right}")

            val narrowBounds = measureHeaderModelBounds(260)
            assertTrue(narrowBounds.right <= 260f, "Narrow viewport label overflowed right bound: ${narrowBounds.right}")
            assertTrue(narrowBounds.width > 0f)
        }
    }
}
