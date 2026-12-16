package io.github.stream29.kodex.cli.settings

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
val unifiedSettingsStoreTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val initial = BackendSettings(
        contextSources = AgentContextSourceSettings(),
        newSession = KodexNewSessionSettings(),
        sessionTitle = SessionTitleSettings(),
        mcpServers = emptyMap(),
    )
    val changed = initial.copy(newSession = initial.newSession.copy(defaultEnvironmentId = "test-env"))

    test("stale concrete proposals fail and adopt the winning revision, including ABA") {
        val persistence = MemorySettings(UnifiedSettings(initial, CliFrontendSettings()))
        val first = UnifiedSettingsStore.open(persistence, initial)
        val second = UnifiedSettingsStore.open(persistence, initial)
        assertTrue(first.backendStore.compareAndSet(initial, changed))
        assertTrue(first.backendStore.compareAndSet(changed, initial))
        assertFalse(second.backendStore.compareAndSet(initial, changed))
        assertEquals(first.current, second.current)
        assertEquals(2L, second.current.revision)
        assertFailsWith<IllegalArgumentException> {
            second.backendStore.compareAndSet(initial, changed) { _, _ -> throw IllegalArgumentException() }
        }
        assertEquals(2L, persistence.value.revision)
    }

    test("a failed read recovers on the same wakeup and keeps observing later revisions") {
        runTest {
            val persistence = MemorySettings(UnifiedSettings(initial, CliFrontendSettings()))
            val store = UnifiedSettingsStore.open(persistence, initial)
            val reads = mutableListOf<Long>()
            var failures = 7
            persistence.beforeLoad = {
                reads += testScheduler.currentTime
                if (failures > 0) {
                    failures--
                    error("Database unavailable")
                }
            }
            var subscriptions = 0
            persistence.revisions = flow {
                assertEquals(1, ++subscriptions)
                persistence.value = persistence.value.copy(backend = changed, revision = 1)
                emit(1L)
                assertEquals(changed, store.backendSettings.value)
                assertEquals(persistence.value, store.current)

                failures = 1
                persistence.value = persistence.value.copy(
                    frontend = persistence.value.frontend.copy(newLineKey = NewLineKey.Enter),
                    revision = 2,
                )
                emit(null)
            }
            store.observeRevisions()
            assertEquals(persistence.value, store.current)
            assertEquals(NewLineKey.Enter, store.frontendSettings.value.newLineKey)
            assertEquals(
                listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L, 0L, 1_000L),
                reads.zipWithNext { previous, next -> next - previous },
            )
        }
    }

    test("revision read cancellation propagates without retry") {
        runTest {
            val persistence = MemorySettings(UnifiedSettings(initial, CliFrontendSettings()))
            val store = UnifiedSettingsStore.open(persistence, initial)
            val cancellation = CancellationException("Read cancelled")
            persistence.revisions = flowOf(1L)
            persistence.beforeLoad = {
                persistence.beforeLoad = {}
                throw cancellation
            }
            assertSame(cancellation, assertFailsWith<CancellationException> { store.observeRevisions() })
        }
    }

    test("pure merges retain concurrent frontend changes and stop after three conflicting writes") {
        val persistence = MemorySettings(UnifiedSettings(initial, CliFrontendSettings()))
        val store = UnifiedSettingsStore.open(persistence, initial)
        persistence.conflicts = 2
        assertEquals(changed, store.backendStore.update { changed })
        assertEquals(NewLineKey.Enter, store.current.frontend.newLineKey)
        assertEquals(3L, store.current.revision)
        persistence.conflicts = 4
        assertFailsWith<IllegalStateException> { store.backendStore.update { initial } }
        assertEquals(1, persistence.conflicts)
        assertEquals(persistence.value, store.current)
        assertEquals(changed, store.current.backend)
    }
}

private class MemorySettings(var value: UnifiedSettings) : UnifiedSettingsPersistence {
    var conflicts = 0
    override var revisions: Flow<Long?> = emptyFlow()
    var beforeLoad: () -> Unit = {}
    override suspend fun load(defaults: UnifiedSettings): UnifiedSettings {
        beforeLoad()
        return value
    }
    override suspend fun save(value: UnifiedSettings): Long? {
        if (conflicts > 0) {
            conflicts--
            this.value = this.value.copy(
                frontend = this.value.frontend.copy(newLineKey = NewLineKey.Enter),
                revision = this.value.revision + 1,
            )
        }
        if (this.value.revision != value.revision) return null
        this.value = value.copy(revision = value.revision + 1)
        return this.value.revision
    }
}
