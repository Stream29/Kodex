@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private object TestUnavailableSessionSettingsDataSource : SessionSettingsDataSource {
    override val state = MutableStateFlow<SessionSettingsDataState>(SessionSettingsDataState.Unavailable)
    override suspend fun tryUpdateSettings(expectedRevision: Long, settings: KodexAgentSettings): Boolean = false
    override suspend fun tryReconfigureExecution(
        expectedRevision: Long,
        request: ReconfigureAgentExecutionRequest,
    ): ReconfigureAgentExecutionResult =
        ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.Unsupported)
    override suspend fun tryRenameSession(expectedRevision: Long, sessionName: String): Boolean = false
    override fun close() = Unit
}

val unavailableSessionSettingsTest by testSuite {
    test("no-target source always rejects writes and repeated close has no effect") {
        runTest {
            val source = TestUnavailableSessionSettingsDataSource
            val state = source.state
            val settings = KodexAgentSettings(
                cwd = AgentCwd("env-unused", "/unused"),
                runner = AgentRunnerSettings.Responses(
                    AgentProviderConfig.Responses(
                        providerId = "test-provider",
                        model = OpenAiModelId("unused"),
                        reasoningEffort = ReasoningEffort.High,
                        serviceTier = ServiceTier.Fast,
                    ),
                ),
                requestUserInputMode = RequestUserInputMode.NoQuestion,
            )
            val request = ReconfigureAgentExecutionRequest(
                targetCwd = AgentCwd("env-unused", "/unused"),
                targetProviderConfig = settings.runner.providerConfig,
            )
            repeat(3) {
                assertSame(state, source.state)
                assertEquals(SessionSettingsDataState.Unavailable, state.value)
                for (revision in listOf(-1L, 0L, Long.MAX_VALUE)) {
                    assertFalse(source.tryUpdateSettings(revision, settings))
                    assertIs<ReconfigureAgentExecutionResult.Rejected>(source.tryReconfigureExecution(revision, request))
                    assertFalse(source.tryRenameSession(revision, "unused"))
                    assertFalse(source.tryRenameSession(revision, ""))
                }
                source.close()
            }
            assertEquals(SessionSettingsDataState.Unavailable, state.value)
        }
    }

    test("no-target components never admit editors and share the source without shared disposal") {
        runTest {
            val catalogs = MutableStateFlow<List<ProviderCatalogEntry>>(emptyList())
            val dependencies = SessionSettingsDependencies(
                TestUnavailableSessionSettingsDataSource,
                catalogs,
                createDirectoryPicker = { _, _ -> error("An unavailable editor cannot browse.") },
                reportUnhandledError = { _, _ -> error("Rejection is not an operation failure.") },
            )
            val first = createSessionSettingsViewModel(dependencies, this)
            val second = createSessionSettingsViewModel(dependencies, this)
            try {
                first.updateProvider(0, "prov-1")
                first.updateModel(0, OpenAiModelId("ignored"))
                first.updateReasoningEffort(0, ReasoningEffort.Max)
                first.updateServiceTier(0, ServiceTier.Flex)
                first.updateRequestUserInputMode(0, RequestUserInputMode.NoQuestion)
                first.updateAutoCompactionTokenLimit(0, 100_000L)
                first.selectAcpClient(0, "acp-1")
                first.updateAcpConfigOption(0, "model", "gemini")
                first.requestWorkingDirectory(0)
                first.requestRename(0)
                runCurrent()
                assertEquals(SessionSettingsState.Unavailable, first.state.value)
                assertNull(first.directoryPicker.value)
                assertNull(first.rename.value)
                first.close()
                first.close()
                second.requestRename(0)
                second.requestWorkingDirectory(0)
                runCurrent()
                assertEquals(SessionSettingsState.Unavailable, second.state.value)
                assertNull(second.rename.value)
                assertNull(second.directoryPicker.value)
                assertEquals(SessionSettingsDataState.Unavailable, dependencies.source.state.value)
            } finally {
                first.close()
                second.close()
            }
        }
    }
}
