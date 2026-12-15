package io.github.stream29.kodex.cli.settings

import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.NotificationHookType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public interface UnifiedSettingsPersistence {
    public suspend fun load(defaults: UnifiedSettings): UnifiedSettings

    /** Compare against value.revision. Return the committed revision, or null on conflict. */
    public suspend fun save(value: UnifiedSettings): Long?

    /** Null requests an authoritative read, including after subscribe and reconnect. */
    public val revisions: Flow<Long?> get() = emptyFlow()
}

public class UnifiedSettingsStore private constructor(
    private val defaults: UnifiedSettings,
    initial: UnifiedSettings,
    private val persistence: UnifiedSettingsPersistence,
) {
    private val mutex = Mutex()
    @Volatile
    private var snapshot = initial
    public val current: UnifiedSettings get() = snapshot
    private val backendProjection = MutableStateFlow(initial.backend)
    private val frontendProjection = MutableStateFlow(initial.frontend)
    public val backendSettings: StateFlow<BackendSettings> = backendProjection.asStateFlow()
    public val frontendSettings: StateFlow<CliFrontendSettings> = frontendProjection.asStateFlow()

    public suspend fun observeRevisions() {
        persistence.revisions.collect { revision ->
            mutex.withLock {
                if (revision == null || revision > snapshot.revision) synchronize()
            }
        }
    }

    private fun publish(value: UnifiedSettings) {
        validateFrontend(value.frontend)
        snapshot = value
        backendProjection.value = value.backend
        frontendProjection.value = value.frontend
    }

    private suspend fun synchronize() {
        val latest = persistence.load(defaults)
        check(latest.revision >= snapshot.revision) { "Settings revision regressed." }
        if (latest.revision > snapshot.revision) publish(latest)
    }

    public val backendStore: BackendSettingsStore = object : BackendSettingsStore {
        override val settings: StateFlow<BackendSettings> get() = backendSettings
        override suspend fun update(transform: (BackendSettings) -> BackendSettings): BackendSettings = mutex.withLock {
            // A merge can reject an identity or return unchanged before it ever reaches CAS.
            synchronize()
            repeat(3) {
                val next = transform(snapshot.backend)
                if (next == snapshot.backend || persist(snapshot.copy(backend = next))) return@withLock next
            }
            error("Settings changed during all three merge attempts.")
        }

        override suspend fun compareAndSet(
            expect: BackendSettings,
            update: BackendSettings,
            validate: (BackendSettings, BackendSettings) -> Unit,
        ): Boolean = mutex.withLock {
            val old = snapshot
            if (old.backend != expect) return@withLock false
            if (expect == update) return@withLock unchanged(old)
            validate(old.backend, update)
            persist(old.copy(backend = update))
        }
    }

    public suspend fun compareAndSetFrontend(
        expect: CliFrontendSettings,
        update: CliFrontendSettings,
        validate: (CliFrontendSettings, CliFrontendSettings) -> Unit = { _, _ -> },
    ): Boolean = mutex.withLock {
        val old = snapshot
        if (old.frontend != expect) return@withLock false
        if (expect == update) return@withLock unchanged(old)
        validateFrontend(update)
        validate(old.frontend, update)
        persist(old.copy(frontend = update))
    }

    private suspend fun unchanged(expected: UnifiedSettings): Boolean {
        synchronize()
        return snapshot.revision == expected.revision
    }

    private suspend fun persist(value: UnifiedSettings): Boolean {
        val revision = persistence.save(value)
        if (revision == null) {
            synchronize()
            return false
        }
        publish(value.copy(revision = revision))
        return true
    }

    public companion object {
        public suspend fun open(
            persistence: UnifiedSettingsPersistence,
            defaults: BackendSettings,
        ): UnifiedSettingsStore {
            val initialDefaults = UnifiedSettings(defaults, CliFrontendSettings())
            val loaded = persistence.load(initialDefaults)
            validateFrontend(loaded.frontend)
            return UnifiedSettingsStore(initialDefaults, loaded, persistence)
        }
    }
}

private fun validateFrontend(value: CliFrontendSettings) {
    if (value.hooks.any { it.types != setOf(NotificationHookType.StopUnhandledError) }) {
        throw IllegalArgumentException("Frontend Hooks may only select local errors.", InvalidFrontendSettings())
    }
}

public class InvalidFrontendSettings internal constructor() : Exception()
