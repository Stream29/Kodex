@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.settings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Instant

val sessionSettingsComponentViewModelTest by testSuite {
    test("only a writable Responses revision can change the compaction limit") {
        runTest {
            val source = SessionManagementSource()
            val vm = createSessionSettingsViewModel(SessionSettingsDependencies(source, MutableStateFlow(emptyList())), this)
            try {
                vm.updateAutoCompactionTokenLimit(6, 100)
                vm.updateAutoCompactionTokenLimit(7, 0)
                vm.updateAutoCompactionTokenLimit(7, null)
                runCurrent()
                assertTrue(source.writes.isEmpty())
                vm.updateAutoCompactionTokenLimit(7, 100)
                runCurrent()
                assertEquals(listOf<Pair<Long, Long?>>(7L to 100L), source.writes)
                source.publish(source.snapshot.copy(revision = 8, editable = false))
                vm.updateAutoCompactionTokenLimit(8, 120)
                source.publish(source.snapshot.copy(
                    revision = 9, editable = true,
                    settings = source.snapshot.settings.copy(runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("agy"))),
                ))
                vm.updateAutoCompactionTokenLimit(9, 140)
                runCurrent()
                assertEquals(1, source.writes.size)
            } finally {
                vm.close()
            }
        }
    }

    test("rename stays bound to the exact session across unrelated revisions and reconnect") {
        runTest {
            val source = SessionManagementSource()
            source.publish(source.snapshot.copy(editable = false))
            val vm = createSessionSettingsViewModel(SessionSettingsDependencies(source, MutableStateFlow(emptyList())), this)
            try {
                vm.requestRename(7)
                val old = assertNotNull(vm.rename.value)
                vm.requestRename(7)
                val active = assertNotNull(vm.rename.value)
                assertFalse(old.viewModel.isActive)
                assertFalse(vm.dismissRename(old))
                assertSame(active, vm.rename.value)
                source.publish(source.snapshot.copy(revision = 8))
                active.viewModel.updateDraftName("  Renamed  ")
                active.viewModel.rename()
                vm.hidePage()
                runCurrent()
                assertEquals(listOf(8L to "Renamed"), source.renames)
                assertFalse(source.closed)
                assertNull(vm.rename.value)
            } finally {
                vm.close()
            }
        }
    }

    test("a rejected write preserves its exception; closing cancels a local wait without reporting cancellation") {
        runTest {
            val source = SessionManagementSource()
            val error = IllegalStateException("backend details")
            val failures = mutableListOf<Pair<Throwable, String>>()
            val vm = createSessionSettingsViewModel(SessionSettingsDependencies(
                source, MutableStateFlow(emptyList()), reportUnhandledError = { failure, cwd -> failures += failure to cwd },
            ), this)
            try {
                source.update = { throw error }
                vm.updateAutoCompactionTokenLimit(7, 200)
                runCurrent()
                assertEquals(listOf<Pair<Throwable, String>>(error to "/current"), failures)
                var cancelled = false
                source.update = { try { awaitCancellation() } finally { cancelled = true } }
                vm.updateAutoCompactionTokenLimit(7, 200)
                runCurrent()
                vm.close()
                runCurrent()
                assertTrue(cancelled)
                assertTrue(source.closed)
                assertEquals(1, failures.size)
                assertEquals(SessionSettingsDataState.Unavailable, vm.state.value)
            } finally {
                vm.close()
            }
        }
    }
}

internal fun settingsEnvironment(id: String, status: EnvironmentStatus = EnvironmentStatus.Online) =
    EnvironmentDescriptor(EnvironmentId(id), id, OsPlatform.Linux, id, EnvironmentCapabilities(), status)

internal fun settingsAcpClient(id: String, host: String, online: Boolean = true) =
    AcpClientConfig(id, id, host, command = id, defaults = mapOf("mode" to "default"),
        online = online, updatedAt = Instant.fromEpochMilliseconds(0))

private class SessionManagementSource : SessionSettingsDataSource {
    override val state = MutableStateFlow<SessionSettingsDataState>(SessionSettingsDataState.Available(
        SessionSettingsSnapshot(7, "Target", KodexAgentSettings(
            cwd = AgentCwd("local", "/current"),
            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("provider", OpenAiModelId("model"))),
        ), editable = true),
    ))
    val snapshot get() = (state.value as SessionSettingsDataState.Available).snapshot
    val writes = mutableListOf<Pair<Long, Long?>>()
    val renames = mutableListOf<Pair<Long, String>>()
    var update: suspend () -> Unit = {}
    var closed = false

    fun publish(snapshot: SessionSettingsSnapshot) { state.value = SessionSettingsDataState.Available(snapshot) }
    override suspend fun tryUpdateSettings(expectedRevision: Long, settings: KodexAgentSettings): Boolean {
        if (expectedRevision != snapshot.revision) return false
        update()
        writes += expectedRevision to settings.autoCompactionTokenLimit
        return true
    }
    override suspend fun tryRenameSession(expectedRevision: Long, sessionName: String): Boolean {
        if (expectedRevision != snapshot.revision) return false
        renames += expectedRevision to sessionName
        return true
    }
    override fun close() { closed = true }
}
