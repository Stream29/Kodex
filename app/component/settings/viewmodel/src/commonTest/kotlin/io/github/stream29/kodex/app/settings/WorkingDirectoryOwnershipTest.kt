@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

val workingDirectoryOwnershipTest by testSuite {
    test("replacement closes the old selection and stale handles cannot consume the new one") {
        runTest {
            val source = DirectorySettingsSource()
            val browsers = mutableListOf<OwnershipSettingsBrowser>()
            val editor = createSessionSettingsViewModel(
                SessionSettingsDependencies(
                    source,
                    MutableStateFlow(emptyList()),
                    createDirectoryPicker = { _, path -> OwnershipSettingsBrowser(path).also(browsers::add) },
                ),
                this,
            )
            try {
                editor.requestWorkingDirectory(7)
                val old = assertNotNull(editor.directoryPicker.value)
                editor.requestWorkingDirectory(7)
                val current = assertNotNull(editor.directoryPicker.value)
                assertNotSame(old, current)
                assertSame(browsers[1], current.selection.picker)
                assertEquals(7L, current.expectedRevision)
                assertFalse(old.selection.isActive)
                assertEquals(1, browsers[0].closes)
                assertFailsWith<IllegalStateException> { old.selection.select("/late") }
                assertFalse(editor.dismissWorkingDirectoryPicker(old))
                assertSame(current, editor.directoryPicker.value)
                assertTrue(current.selection.isActive)
                assertTrue(source.reconfigures.isEmpty())
            } finally {
                editor.close()
            }
        }
    }

    test("selection consumes its exact handle and browser before queued reconfigure write") {
        runTest {
            val source = DirectorySettingsSource()
            val browser = OwnershipSettingsBrowser("/initial")
            val editor = createSessionSettingsViewModel(
                SessionSettingsDependencies(
                    source,
                    MutableStateFlow(emptyList()),
                    createDirectoryPicker = { _, _ -> browser },
                ),
                this,
            )
            try {
                editor.requestWorkingDirectory(7)
                val handle = assertNotNull(editor.directoryPicker.value)
                source.onWrite = {
                    assertNull(editor.directoryPicker.value)
                    assertFalse(handle.selection.isActive)
                    assertEquals(1, browser.closes)
                }
                handle.selection.select("/selected")
                assertNull(editor.directoryPicker.value)
                assertEquals(1, browser.closes)
                runCurrent()
                assertEquals(
                    listOf(7L to "/selected"),
                    source.reconfigures.map { it.first to assertIs<ExecutionConfigurationIntent.Patch.WorkingDirectory>(it.second).value },
                )
            } finally {
                editor.close()
            }
        }
    }

    test("a revision changed after opening is consumed without a stale reconfigure write") {
        runTest {
            val source = DirectorySettingsSource()
            val editor = createSessionSettingsViewModel(
                SessionSettingsDependencies(
                    source,
                    MutableStateFlow(emptyList()),
                    createDirectoryPicker = { _, path -> OwnershipSettingsBrowser(path) },
                ),
                this,
            )
            try {
                editor.requestWorkingDirectory(7)
                val handle = assertNotNull(editor.directoryPicker.value)
                source.publish(revision = 8)
                runCurrent()
                handle.selection.select("/stale")
                runCurrent()
                assertNull(editor.directoryPicker.value)
                assertFalse(handle.selection.isActive)
                assertTrue(source.reconfigures.isEmpty())
            } finally {
                editor.close()
            }
        }
    }

    test("target loss after opening closes the selected child without retargeting") {
        runTest {
            val source = DirectorySettingsSource()
            val editor = createSessionSettingsViewModel(
                SessionSettingsDependencies(
                    source,
                    MutableStateFlow(emptyList()),
                    createDirectoryPicker = { _, path -> OwnershipSettingsBrowser(path) },
                ),
                this,
            )
            try {
                editor.requestWorkingDirectory(7)
                val handle = assertNotNull(editor.directoryPicker.value)
                source.state.value = SessionSettingsDataState.Unavailable
                runCurrent()
                handle.selection.select("/lost")
                runCurrent()
                assertNull(editor.directoryPicker.value)
                assertFalse(handle.selection.isActive)
                assertTrue(source.reconfigures.isEmpty())
            } finally {
                editor.close()
            }
        }
    }

    test("stale noneditable and unavailable requests never construct a child") {
        runTest {
            val source = DirectorySettingsSource()
            var creations = 0
            val editor = createSessionSettingsViewModel(
                SessionSettingsDependencies(
                    source,
                    MutableStateFlow(emptyList()),
                    createDirectoryPicker = { _, path -> creations++; OwnershipSettingsBrowser(path) },
                ),
                this,
            )
            try {
                editor.requestWorkingDirectory(6)
                source.publish(editable = false)
                runCurrent()
                editor.requestWorkingDirectory(7)
                source.state.value = SessionSettingsDataState.Unavailable
                runCurrent()
                editor.requestWorkingDirectory(7)
                assertNull(editor.directoryPicker.value)
                assertEquals(0, creations)
            } finally {
                editor.close()
            }
        }
    }

    test("dismiss and owner close release children without reconfigure writes") {
        runTest {
            val source = DirectorySettingsSource()
            val browsers = mutableListOf<OwnershipSettingsBrowser>()
            val editor = createSessionSettingsViewModel(
                SessionSettingsDependencies(
                    source,
                    MutableStateFlow(emptyList()),
                    createDirectoryPicker = { _, path -> OwnershipSettingsBrowser(path).also(browsers::add) },
                ),
                this,
            )
            editor.requestWorkingDirectory(7)
            val first = assertNotNull(editor.directoryPicker.value)
            assertTrue(editor.dismissWorkingDirectoryPicker(first))
            assertFalse(editor.dismissWorkingDirectoryPicker(first))
            editor.requestWorkingDirectory(7)
            val last = assertNotNull(editor.directoryPicker.value)
            editor.close()
            editor.close()
            runCurrent()
            assertFalse(last.selection.isActive)
            assertEquals(listOf(1, 1), browsers.map { it.closes })
            assertTrue(source.reconfigures.isEmpty())
            assertTrue(source.closed)
        }
    }
}

private class DirectorySettingsSource : SessionSettingsDataSource {
    val settings = KodexAgentSettings(
        cwd = AgentCwd("env-1", "/initial"),
        name = "captured",
        runner = AgentRunnerSettings.Responses(
            AgentProviderConfig.Responses(
                providerId = "test-provider",
                model = OpenAiModelId("test"),
                reasoningEffort = ReasoningEffort.High,
                serviceTier = ServiceTier.Default,
            ),
        ),
        requestUserInputMode = RequestUserInputMode.AskUser,
    )
    override val state = MutableStateFlow<SessionSettingsDataState>(snapshot())
    override val controlsSnapshot = MutableStateFlow<ControlsSnapshot?>(ControlsSnapshot(0, emptyList()))
    override val turnErrors = emptyFlow<TurnError>()
    val reconfigures = mutableListOf<Pair<Long, ExecutionConfigurationIntent>>()
    var onWrite: () -> Unit = {}
    var closed = false

    fun publish(revision: Long = 7, editable: Boolean = true) {
        state.value = snapshot(revision, editable)
    }

    private fun snapshot(revision: Long = 7, editable: Boolean = true) = SessionSettingsDataState.Available(
        SessionSettingsSnapshot(revision, "captured", settings, editable),
    )

    override suspend fun tryUpdateSettings(expectedRevision: Long, settings: KodexAgentSettings): Boolean = false

    override suspend fun submitExecutionConfiguration(
        expectedRevision: Long,
        commandId: String,
        intent: ExecutionConfigurationIntent,
    ): TurnControlAccepted {
        onWrite()
        reconfigures += expectedRevision to intent
        return TurnControlAccepted(commandId)
    }

    override suspend fun tryRenameSession(expectedRevision: Long, sessionName: String) = false

    override fun close() {
        closed = true
    }
}

private class OwnershipSettingsBrowser(directory: String) : DirectoryPickerViewModel {
    override val state = MutableStateFlow(DirectoryPickerState(loadState = DirectoryPickerLoadState.Loading(1, directory)))
    override val effects = emptyFlow<DirectoryPickerEffect>()
    var closes = 0
    override fun navigateTo(directory: String) = Unit
    override fun navigateUp() = Unit
    override fun updateFilter(query: String) = Unit
    override fun clearFilter() = Unit
    override fun retry() = Unit
    override fun confirm() = Unit
    override fun close() {
        closes++
    }
}
