package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.provider.ToolRoutingConfigPort
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val settingsLogger = System.getLogger(PostgresUnifiedSettingsStore::class.java.name)

internal interface UnifiedSettingsPersistence {
    public suspend fun load(defaults: UnifiedSettings): UnifiedSettings

    /** Compare against value.revision. Return the committed revision, or null on conflict. */
    public suspend fun save(value: UnifiedSettings): Long?

    /** Null requests an authoritative read, including after subscribe and reconnect. */
    public val revisions: Flow<Long?> get() = emptyFlow()
    public val mcpRefresh: PostgresMcpRefresh get() = error("MCP refresh requires durable settings.")
}

public class PostgresUnifiedSettingsStore private constructor(
    private val defaults: UnifiedSettings,
    initial: UnifiedSettings,
    private val persistence: UnifiedSettingsPersistence,
) : ToolRoutingConfigPort {
    public val mcpRefresh: PostgresMcpRefresh get() = persistence.mcpRefresh
    private val mutex = Mutex()
    @Volatile
    private var snapshot = initial
    public val current: UnifiedSettings get() = snapshot
    private val backendProjection = MutableStateFlow(initial.backend)
    override val settings: StateFlow<BackendSettings> = backendProjection.asStateFlow()

    public suspend fun observeRevisions() {
        persistence.revisions.collect { revision ->
            // The subscription retries upstream failures only. Keep this wakeup until the read succeeds.
            var backoff = 1.seconds
            while (true) {
                try {
                    mutex.withLock {
                        if (revision == null || revision > snapshot.revision) synchronize()
                    }
                    break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    settingsLogger.log(
                        System.Logger.Level.WARNING,
                        "Settings refresh failed (${failure.javaClass.simpleName}); retrying in $backoff.",
                    )
                    delay(backoff)
                    backoff = minOf(backoff * 2, 30.seconds)
                }
            }
        }
    }

    private fun publish(value: UnifiedSettings) {
        validateFrontendErrorHooks(value.backend)
        snapshot = value
        backendProjection.value = value.backend
    }

    private suspend fun synchronize() {
        val latest = persistence.load(defaults)
        check(latest.revision >= snapshot.revision) { "Settings revision regressed." }
        if (latest.revision > snapshot.revision) publish(latest)
    }

    override suspend fun update(transform: (BackendSettings) -> BackendSettings): BackendSettings = mutex.withLock {
        // A merge can reject an identity or return unchanged before it ever reaches CAS.
        synchronize()
        repeat(3) {
            val next = transform(snapshot.backend)
            validateFrontendErrorHooks(next)
            if (next == snapshot.backend || persist(snapshot.copy(backend = next))) return@withLock next
        }
        error("Settings changed during all three merge attempts.")
    }

    public suspend fun compareAndSet(
        expect: BackendSettings,
        update: BackendSettings,
        validate: (BackendSettings, BackendSettings) -> Unit = { _, _ -> },
    ): Boolean {
        val old = snapshot
        if (old.backend != expect) return false
        return compareAndSetBackend(old, update, validate)
    }

    /** Keep the revision captured before any suspending admission checks. */
    public suspend fun compareAndSetBackend(
        expect: UnifiedSettings,
        update: BackendSettings,
        validate: (BackendSettings, BackendSettings) -> Unit = { _, _ -> },
    ): Boolean = compareAndSet(expect, expect.copy(backend = update)) {
        validateFrontendErrorHooks(update)
        validate(expect.backend, update)
    }

    private suspend fun compareAndSet(
        expect: UnifiedSettings,
        update: UnifiedSettings,
        validate: () -> Unit,
    ): Boolean = mutex.withLock {
        if (snapshot != expect) return@withLock false
        if (expect == update) {
            synchronize()
            return@withLock snapshot.revision == expect.revision
        }
        validate()
        persist(update)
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
            database: PostgresDatabase,
            redis: SharedRedisClient,
            namespace: String,
            defaults: BackendSettings,
        ): PostgresUnifiedSettingsStore = open(database, defaults, redis, namespace)

        internal suspend fun open(
            database: PostgresDatabase,
            defaults: BackendSettings,
            redis: SharedRedisClient? = null,
            namespace: String = "",
        ): PostgresUnifiedSettingsStore {
            val rows = SettingsRows(database, redis, namespace)
            rows.migrateLegacyFrontendColumnIfNeeded()
            return open(rows, defaults)
        }

        internal suspend fun open(
            persistence: UnifiedSettingsPersistence,
            defaults: BackendSettings,
        ): PostgresUnifiedSettingsStore {
            validateFrontendErrorHooks(defaults)
            val initialDefaults = UnifiedSettings(defaults)
            val loaded = persistence.load(initialDefaults)
            validateFrontendErrorHooks(loaded.backend)
            return PostgresUnifiedSettingsStore(initialDefaults, loaded, persistence)
        }
    }
}

private fun validateFrontendErrorHooks(value: BackendSettings) {
    if (value.frontendErrorHooks.any { it.types != setOf(NotificationHookType.StopUnhandledError) }) {
        throw IllegalArgumentException(
            "Frontend Hooks may only select local errors.",
            InvalidFrontendErrorHooks(),
        )
    }
}

public class InvalidFrontendErrorHooks internal constructor() : Exception()

/** Revision zero is reserved for defaults before the first durable write. */
public data class UnifiedSettings(
    public val backend: BackendSettings,
    public val revision: Long = 0L,
)
