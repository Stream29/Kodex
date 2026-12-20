package io.github.stream29.kodex.app.backend.persistence

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

val unifiedSettingsStoreTest by testSuite {
    val initial = BackendSettings(
        contextSources = AgentContextSourceSettings(),
        newSession = KodexNewSessionSettings(),
        sessionTitle = SessionTitleSettings(),
        mcpServers = emptyMap(),
    )
    val changed = initial.copy(newSession = initial.newSession.copy(defaultEnvironmentId = "test-env"))

    test("stale concrete proposals fail and adopt the winning revision, including ABA") {
        val persistence = MemorySettings(UnifiedSettings(initial))
        val first = PostgresUnifiedSettingsStore.open(persistence, initial)
        val second = PostgresUnifiedSettingsStore.open(persistence, initial)
        assertTrue(first.compareAndSet(initial, changed))
        assertTrue(first.compareAndSet(changed, initial))
        assertFalse(second.compareAndSet(initial, changed))
        assertEquals(first.current, second.current)
        assertEquals(2L, second.current.revision)
        assertFailsWith<IllegalArgumentException> {
            second.compareAndSet(initial, changed) { _, _ -> throw IllegalArgumentException() }
        }
        assertEquals(2L, persistence.value.revision)
    }

    test("pure merges retain concurrent newLineKey changes and stop after three conflicting writes") {
        val persistence = MemorySettings(UnifiedSettings(initial))
        val store = PostgresUnifiedSettingsStore.open(persistence, initial)
        persistence.conflicts = 2
        val merged = store.update { current ->
            current.copy(newSession = current.newSession.copy(defaultEnvironmentId = "test-env"))
        }
        val expected = changed.copy(newLineKey = NewLineKey.Enter)
        assertEquals(expected, merged)
        assertEquals(NewLineKey.Enter, store.current.backend.newLineKey)
        assertEquals(3L, store.current.revision)
        persistence.conflicts = 4
        assertFailsWith<IllegalStateException> { store.update { initial } }
        assertEquals(1, persistence.conflicts)
        assertEquals(persistence.value, store.current)
        assertEquals(expected, store.current.backend)
    }

    test("frontendErrorHooks only permit stop_unhandled_error while backend hooks allow all types") {
        val persistence = MemorySettings(UnifiedSettings(initial))
        val store = PostgresUnifiedSettingsStore.open(persistence, initial)
        val validBackendHook = NotificationHook(
            name = "notify",
            types = NotificationHookType.entries.toSet(),
            command = "echo backend",
            environmentId = "env-1",
        )
        val validFrontendHook = NotificationHook(
            name = "notify",
            types = setOf(NotificationHookType.StopUnhandledError),
            command = "echo frontend",
            environmentId = "env-1",
        )
        val invalidFrontendHook = validFrontendHook.copy(
            types = setOf(NotificationHookType.StopAssistantMessage),
        )
        val updated = initial.copy(
            hooks = listOf(validBackendHook),
            frontendErrorHooks = listOf(validFrontendHook),
        )
        assertTrue(store.compareAndSet(initial, updated))
        assertEquals(listOf(validBackendHook), store.current.backend.hooks)
        assertEquals(listOf(validFrontendHook), store.current.backend.frontendErrorHooks)

        val rejected = assertFailsWith<IllegalArgumentException> {
            store.compareAndSet(updated, updated.copy(frontendErrorHooks = listOf(invalidFrontendHook)))
        }
        assertIs<InvalidFrontendErrorHooks>(rejected.cause)
        assertEquals(updated, store.current.backend)
    }
}

private class MemorySettings(var value: UnifiedSettings) : UnifiedSettingsPersistence {
    var conflicts = 0
    override val revisions: Flow<Long?> = emptyFlow()
    override suspend fun load(defaults: UnifiedSettings): UnifiedSettings = value

    override suspend fun save(value: UnifiedSettings): Long? {
        if (conflicts > 0) {
            conflicts--
            this.value = this.value.copy(
                backend = this.value.backend.copy(newLineKey = NewLineKey.Enter),
                revision = this.value.revision + 1,
            )
        }
        if (this.value.revision != value.revision) return null
        this.value = value.copy(revision = value.revision + 1)
        return this.value.revision
    }
}
