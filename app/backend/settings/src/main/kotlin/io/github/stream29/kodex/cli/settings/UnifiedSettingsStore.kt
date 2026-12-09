package io.github.stream29.kodex.cli.settings

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.writePrivateStringAtomically
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path

/**
 * Pluggable durable storage seam for [UnifiedSettingsStore].
 *
 * Implementations persist the complete [UnifiedSettings] snapshot (including embedded MCP
 * credentials) without logging raw values.
 */
public interface UnifiedSettingsPersistence {
    /** Reads the current durable snapshot, returning [defaults] when none is stored yet. */
    public suspend fun load(defaults: UnifiedSettings): UnifiedSettings

    /** Atomically persists [value] as the new durable snapshot. */
    public suspend fun save(value: UnifiedSettings)
}

/**
 * One runtime authority and one atomic settings publication boundary.
 * Normal saves use runtime state, deliberately overwriting un-reloaded external edits.
 * Reload is staged then CAS-accepted with the backend's business validation/manager boundary.
 */
public class UnifiedSettingsStore private constructor(
    public val path: Path,
    private val defaults: UnifiedSettings,
    initial: UnifiedSettings,
    private val persistence: UnifiedSettingsPersistence,
) {
    private val mutex = Mutex()
    @kotlin.concurrent.Volatile
    private var snapshot = initial
    /** The only whole-file authority. CAS/updates read it under mutex, never from projections. */
    public val current: UnifiedSettings get() = snapshot
    private val backendProjection = MutableStateFlow(initial.backend)
    private val frontendProjection = MutableStateFlow(initial.frontend)
    public val backendSettings: StateFlow<BackendSettings> = backendProjection.asStateFlow()
    public val frontendSettings: StateFlow<CliFrontendSettings> = frontendProjection.asStateFlow()

    /** Called only under the store mutex; projections have no separate write path or Job. */
    private fun publish(value: UnifiedSettings) {
        snapshot = value
        backendProjection.value = value.backend
        frontendProjection.value = value.frontend
    }

    public val backendStore: BackendSettingsStore = object : BackendSettingsStore {
        override val settings: StateFlow<BackendSettings> get() = backendSettings
        override suspend fun update(transform: (BackendSettings) -> BackendSettings): BackendSettings = mutex.withLock {
            val nextBackend = transform(snapshot.backend)
            if (nextBackend == snapshot.backend) return@withLock snapshot.backend
            val proposed = snapshot.copy(backend = nextBackend)
            persist(proposed)
            proposed.backend
        }
        override suspend fun compareAndSet(
            expect: BackendSettings, update: BackendSettings,
            validate: (BackendSettings, BackendSettings) -> Unit,
        ): Boolean = mutex.withLock {
            val old = snapshot
            if (old.backend != expect) return@withLock false
            if (old.backend == update) return@withLock true
            validate(old.backend, update)
            persist(old.copy(backend = update))
            true
        }
    }

    public suspend fun compareAndSetFrontend(
        expect: CliFrontendSettings,
        update: CliFrontendSettings,
        validate: (CliFrontendSettings, CliFrontendSettings) -> Unit = { _, _ -> },
    ): Boolean =
        mutex.withLock {
            val old = snapshot
            if (old.frontend != expect) return@withLock false
            if (expect == update) return@withLock true
            validateFrontend(update)
            validate(old.frontend, update)
            persist(old.copy(frontend = update))
            true
        }

    /** Parsing never publishes, writes, normalizes or resets the running snapshot. */
    public suspend fun readCandidate(): UnifiedSettings = persistence.load(defaults).also {
        validateFrontend(it.frontend)
    }

    /** Invoke through the backend MCP configuration coordination boundary. Does not rewrite disk. */
    public suspend fun acceptReload(
        expected: UnifiedSettings,
        candidate: UnifiedSettings,
        validate: (BackendSettings, BackendSettings) -> Unit,
    ): Boolean = acceptReload(
        expected = expected,
        candidate = candidate,
        validate = validate,
        validateFrontendUpdate = { _, _ -> },
    )

    /** Invoke through the backend MCP configuration coordination boundary. Does not rewrite disk. */
    public suspend fun acceptReload(
        expected: UnifiedSettings,
        candidate: UnifiedSettings,
        validate: (BackendSettings, BackendSettings) -> Unit,
        validateFrontendUpdate: (CliFrontendSettings, CliFrontendSettings) -> Unit,
    ): Boolean = mutex.withLock {
        if (snapshot != expected) return@withLock false
        validate(expected.backend, candidate.backend)
        validateFrontend(candidate.frontend)
        validateFrontendUpdate(expected.frontend, candidate.frontend)
        publish(candidate)
        true
    }

    private suspend fun persist(value: UnifiedSettings) {
        validateFrontend(value.frontend)
        persistence.save(value)
        publish(value)
    }

    public companion object {
        public suspend fun open(
            home: Path,
            defaults: BackendSettings,
            fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
        ): UnifiedSettingsStore {
            val path = Path(home, "settings.yml")
            val persistence = FileUnifiedSettingsPersistence(path, fileSystem)
            val initialDefaults = UnifiedSettings(defaults, CliFrontendSettings())
            return UnifiedSettingsStore(path, initialDefaults, persistence.load(initialDefaults), persistence)
        }

        public suspend fun open(
            persistence: UnifiedSettingsPersistence,
            defaults: BackendSettings,
            logicalPath: Path = Path("/.kodex/settings.yml"),
        ): UnifiedSettingsStore {
            val initialDefaults = UnifiedSettings(defaults, CliFrontendSettings())
            val loaded = persistence.load(initialDefaults)
            validateFrontend(loaded.frontend)
            return UnifiedSettingsStore(logicalPath, initialDefaults, loaded, persistence)
        }
    }
}

private class FileUnifiedSettingsPersistence(
    private val path: Path,
    private val fileSystem: CoroutineFileSystem,
) : UnifiedSettingsPersistence {
    override suspend fun load(defaults: UnifiedSettings): UnifiedSettings =
        readUnified(path, defaults, fileSystem)

    override suspend fun save(value: UnifiedSettings) {
        val text = "backend:\n" + encodeBackendSettingsFile(value.backend).prependIndent("  ") +
            "\nfrontend:\n" + encodeCliFrontendSettingsFile(value.frontend).prependIndent("  ")
        val directory = requireNotNull(path.parent)
        fileSystem.createDirectories(directory)
        fileSystem.writePrivateStringAtomically(path, "$text\n")
    }
}

private suspend fun readUnified(
    path: Path, defaults: UnifiedSettings, fileSystem: CoroutineFileSystem,
): UnifiedSettings {
    if (!fileSystem.exists(path)) return defaults
    try {
        val root = Yaml.default.parseToYamlNode(fileSystem.readString(path)) as? YamlMap
            ?: error("Settings root is not a mapping.")
        fun section(name: String): YamlMap? {
            val node = root.get<YamlNode>(name) ?: return null
            require(node is YamlMap) { "Settings section must be a mapping." }
            return node
        }
        val value = UnifiedSettings(
            section("backend")?.let { decodeBackendSettingsFile(it, defaults.backend) } ?: defaults.backend,
            section("frontend")?.let { decodeCliFrontendSettingsFile(it, defaults.frontend) } ?: defaults.frontend,
        )
        validateFrontend(value.frontend)
        return value
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Never propagate Kaml diagnostics containing command or MCP credential contents.
        throw IllegalArgumentException("Invalid unified settings YAML at $path.")
    }
}

private fun validateFrontend(value: CliFrontendSettings) {
    if (value.hooks.any { it.types != setOf(NotificationHookType.StopUnhandledError) }) {
        throw IllegalArgumentException("Frontend Hooks may only select local errors.", InvalidFrontendSettings())
    }
}

public class InvalidFrontendSettings internal constructor() : Exception()
