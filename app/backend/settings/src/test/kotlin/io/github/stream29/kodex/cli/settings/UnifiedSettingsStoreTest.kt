package io.github.stream29.kodex.cli.settings

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val unifiedSettingsStoreTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("read missing file has no side effects and writes preserve the other section") {
        withSettingsDirectory { directory ->
            val store = UnifiedSettingsStore.open(directory, backendDefaults())
            assertFalse(SystemCoroutineFileSystem.exists(store.path))
            val original = store.current
            val changed = original.frontend.copy(newLineKey = NewLineKey.Enter)
            assertTrue(store.compareAndSetFrontend(original.frontend, changed))
            assertEquals(original.backend, store.current.backend)
            store.backendStore.update { it.withDefaultEnvironment("test-env") }
            assertEquals(changed, store.current.frontend)
            val reopened = UnifiedSettingsStore.open(directory, backendDefaults())
            assertEquals(store.current, reopened.current)
        }
    }
    test("unreloaded manual disk edits do not enter runtime and may be overwritten") {
        withSettingsDirectory { directory ->
            val store = UnifiedSettingsStore.open(directory, backendDefaults())
            SystemCoroutineFileSystem.createDirectories(directory)
            SystemCoroutineFileSystem.writeString(store.path, "backend:\n  new_session: {default_environment_id: test-env}\n  daemon_ttl_seconds: 9\nfrontend: {}\n")
            assertEquals(null, store.current.backend.newSession.defaultEnvironmentId)
            assertEquals("test-env", store.readCandidate().backend.newSession.defaultEnvironmentId)
            store.backendStore.update { it.copy(sessionTitle = SessionTitleSettings(enabled = !it.sessionTitle.enabled)) }
            assertEquals(null, store.readCandidate().backend.newSession.defaultEnvironmentId)
            assertFalse(store.readCandidate().backend.sessionTitle.enabled)
        }
    }
    test("reload validation and concurrent runtime changes cannot partially publish") {
        withSettingsDirectory { directory ->
            val store = UnifiedSettingsStore.open(directory, backendDefaults())
            SystemCoroutineFileSystem.createDirectories(directory)
            SystemCoroutineFileSystem.writeString(store.path, "backend:\n  new_session: {default_environment_id: test-env}\nfrontend:\n  new_line_key: enter\n")
            val expected = store.current
            val candidate = store.readCandidate()
            assertFailsWith<IllegalArgumentException> {
                store.acceptReload(expected, candidate) { _, _ -> throw IllegalArgumentException("rejected") }
            }
            assertEquals(expected, store.current)
            store.backendStore.update { it.copy(sessionTitle = SessionTitleSettings(enabled = !it.sessionTitle.enabled)) }
            assertFalse(store.acceptReload(expected, candidate) { _, _ -> })
            val latest = store.current
            assertTrue(store.acceptReload(latest, candidate) { _, _ -> })
            assertEquals("test-env", store.current.backend.newSession.defaultEnvironmentId)
            assertEquals(NewLineKey.Enter, store.current.frontend.newLineKey)
        }
    }
    test("invalid file and invalid frontend hook types never reset runtime state") {
        withSettingsDirectory { directory ->
            val store = UnifiedSettingsStore.open(directory, backendDefaults())
            val old = store.current
            val bad = CliFrontendSettings(hooks = listOf(NotificationHook("bad", setOf(NotificationHookType.StopAssistantMessage), "cmd", "env-1")))
            assertFailsWith<IllegalArgumentException> { store.compareAndSetFrontend(old.frontend, bad) }
            SystemCoroutineFileSystem.createDirectories(directory)
            SystemCoroutineFileSystem.writeString(store.path, "backend:\n  new_session:\n    service_tier: invalid_tier\nfrontend: {}\n")
            assertFailsWith<IllegalArgumentException> { store.readCandidate() }
            assertEquals(old, store.current)
        }
    }
    test("custom persistence supports CAS and reload without touching the filesystem") {
        var persisted: UnifiedSettings? = null
        val memoryPersistence = object : UnifiedSettingsPersistence {
            override suspend fun load(defaults: UnifiedSettings): UnifiedSettings = persisted ?: defaults
            override suspend fun save(value: UnifiedSettings) { persisted = value }
        }
        val store = UnifiedSettingsStore.open(memoryPersistence, backendDefaults())
        assertEquals(backendDefaults(), store.current.backend)
        assertTrue(store.backendStore.compareAndSet(store.current.backend, store.current.backend.withDefaultEnvironment("env-db")))
        assertEquals("env-db", persisted?.backend?.newSession?.defaultEnvironmentId)
        assertTrue(store.compareAndSetFrontend(store.current.frontend, store.current.frontend.copy(newLineKey = NewLineKey.Enter)))
        assertEquals(NewLineKey.Enter, persisted?.frontend?.newLineKey)

        // External DB update is observed via readCandidate + acceptReload.
        val currentPersisted = requireNotNull(persisted)
        val external = currentPersisted.copy(backend = currentPersisted.backend.withDefaultEnvironment("env-reloaded"))
        persisted = external
        val candidate = store.readCandidate()
        assertEquals("env-reloaded", candidate.backend.newSession.defaultEnvironmentId)
        assertTrue(store.acceptReload(store.current, candidate) { _, _ -> })
        assertEquals("env-reloaded", store.current.backend.newSession.defaultEnvironmentId)
    }
}

internal class FaultingSettingsFileSystem : CoroutineFileSystem by SystemCoroutineFileSystem {
    var afterWrite: suspend () -> Unit = {}
    var beforeMove: suspend () -> Unit = {}
    var afterMove: suspend () -> Unit = {}
    var afterDelete: suspend () -> Unit = {}

    override suspend fun <T> useSink(
        path: Path,
        append: Boolean,
        mustCreate: Boolean,
        block: suspend (CoroutineRawSink) -> T,
    ): T {
        assertTrue(mustCreate)
        val result = SystemCoroutineFileSystem.useSink(path, append, mustCreate, block)
        afterWrite()
        return result
    }

    override suspend fun atomicMove(source: Path, destination: Path) {
        beforeMove()
        SystemCoroutineFileSystem.atomicMove(source, destination)
        afterMove()
    }

    override suspend fun delete(path: Path, mustExist: Boolean) {
        currentCoroutineContext().ensureActive()
        SystemCoroutineFileSystem.delete(path, mustExist)
        afterDelete()
    }
}

internal fun backendDefaults(): BackendSettings = BackendSettings(
    shell = Shell(ShellType.Sh, Path("/bin/sh")),
    contextSources = AgentContextSourceSettings(),
    newSession = KodexNewSessionSettings(),
    sessionTitle = SessionTitleSettings(),
    mcpServers = emptyMap(),
)

internal fun BackendSettings.withDefaultEnvironment(id: String): BackendSettings =
    copy(newSession = newSession.copy(defaultEnvironmentId = id))

internal suspend fun writeFixture(path: Path, text: String) {
    SystemCoroutineFileSystem.createDirectories(requireNotNull(path.parent))
    SystemCoroutineFileSystem.writeString(path, text)
}

internal suspend fun withSettingsDirectory(block: suspend (Path) -> Unit) {
    val root = Path(SystemTemporaryDirectory, "kodex-settings-${Random.nextLong()}")
    SystemCoroutineFileSystem.createDirectories(root, mustCreate = true)
    try {
        block(Path(root, "settings"))
    } finally {
        withContext(NonCancellable) {
            withTimeout(10.seconds) { deleteSettingsDirectory(root) }
        }
    }
}

private suspend fun deleteSettingsDirectory(path: Path) {
    val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) {
        SystemCoroutineFileSystem.list(path).forEach { deleteSettingsDirectory(it) }
    }
    SystemCoroutineFileSystem.delete(path, mustExist = false)
}
