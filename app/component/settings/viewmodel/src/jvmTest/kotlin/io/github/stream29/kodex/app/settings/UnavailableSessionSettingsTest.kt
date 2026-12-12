@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private object TestUnavailableSessionSettingsDataSource : SessionSettingsDataSource {
    override val state = MutableStateFlow<SessionSettingsDataState>(SessionSettingsDataState.Unavailable)
    override suspend fun tryUpdateSettings(expectedRevision: Long, settings: KodexAgentSettings): Boolean = false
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
            repeat(3) {
                assertSame(state, source.state)
                assertEquals(SessionSettingsDataState.Unavailable, state.value)
                for (revision in listOf(-1L, 0L, Long.MAX_VALUE)) {
                    assertFalse(source.tryUpdateSettings(revision, settings))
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
                first.updateAutoCompactionTokenLimit(0, 100_000L)
                first.requestRename(0)
                runCurrent()
                assertEquals(SessionSettingsDataState.Unavailable, first.state.value)
                assertNull(first.rename.value)
                first.close()
                first.close()
                second.requestRename(0)
                runCurrent()
                assertEquals(SessionSettingsDataState.Unavailable, second.state.value)
                assertNull(second.rename.value)
                assertEquals(SessionSettingsDataState.Unavailable, dependencies.source.state.value)
            } finally {
                first.close()
                second.close()
            }
        }
    }
}
