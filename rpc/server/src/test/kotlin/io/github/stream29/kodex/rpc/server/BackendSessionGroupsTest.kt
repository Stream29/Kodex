package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentCapability
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.rpc.withService
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val backendSessionGroupsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("two independent RPC clients share committed group changes and retain Session addressing") {
        withServices { services, _ ->
            val home = services.settings.contextSettings.value.kodexHome
            suspend fun directory(name: String): Path {
                val path = Path(home, name)
                SystemCoroutineFileSystem.createDirectories(path)
                return SystemCoroutineFileSystem.resolve(path)
            }
            // createSession and settings preserve the supplied cwd, even when the
            // temp directory has a symlink spelling (such as /var on macOS).
            val oldCwd = directory("project")
            val newCwd = directory("renamed-project")
            val oldPath = oldCwd.toString()
            val newPath = newCwd.toString()
            withInMemoryRpc(services::register) { writes ->
                withInMemoryRpc(services::register) { reads ->
                    val mutator = RestoringRpcClient(writes).withService<GlobalRpc>()
                    val runtime = RestoringRpcClient(writes).withService<AgentRuntimeRpc>()
                    val observer = RestoringRpcClient(reads).withService<GlobalRpc>()
                    suspend fun change(nonces: Flow<Long>, action: suspend () -> Unit) = coroutineScope {
                        val events = nonces.produceIn(this)
                        try {
                            val before = withTimeout(5.seconds) { events.receive() }
                            action()
                            withTimeout(5.seconds) {
                                while (events.receive() == before) { /* Drain repeats. */ }
                            }
                        } finally {
                            events.cancel()
                        }
                    }

                    assertTrue(observer.listSessionGroups().isEmpty())
                    var root: AgentId? = null
                    change(observer.getSessionGroupsNonceFlow()) { root = mutator.createSession(oldCwd) }
                    val sessionId = checkNotNull(root)
                    assertEquals("local", observer.getSessionEnvironmentId(sessionId))
                    val page = observer.listSessionsInGroup(oldPath, false, 5)
                    assertEquals("local", page.environmentId)
                    assertEquals(sessionId, page.entries.single().rootAgentId)
                    assertEquals(0, page.hiddenCount)

                    runtime.keepAgentAlive(sessionId)
                    val settings = runtime.getLastCommitsIn(sessionId, runtime.getCacheNonce(sessionId), 0, Int.MAX_VALUE,
                        setOf(AgentCommitType.SettingsSnapshot), 1).single().commit as KodexAgentSettings
                    val renamed = settings.copy(name = "Grouped fixture")
                    change(observer.getSessionGroupNonceFlow(oldPath)) {
                        assertTrue(runtime.compareAndSetSettings(sessionId, settings, renamed))
                    }
                    assertEquals("Grouped fixture", observer.listSessionsInGroup(oldPath, false).entries.single().name)
                    change(observer.getSessionGroupsNonceFlow()) {
                        assertTrue(runtime.compareAndSetSettings(sessionId, renamed, renamed.copy(cwd = newCwd)))
                    }
                    assertEquals(listOf(newPath), observer.listSessionGroups().map { it.cwd })
                    assertTrue(observer.listSessionGroups().single().hasUnarchived)
                    assertTrue(observer.listSessionsInGroup(oldPath, true).entries.isEmpty())
                    change(observer.getSessionGroupsNonceFlow()) { mutator.archiveSession(sessionId) }
                    assertEquals(newPath, observer.listSessionGroups().single().cwd)
                    assertFalse(observer.listSessionGroups().single().hasUnarchived)
                    assertTrue(observer.listSessionsInGroup(newPath, false, 5).entries.isEmpty())
                    assertTrue(observer.listSessionsInGroup(newPath, true, 5).entries.single().archived)
                    change(observer.getSessionGroupsNonceFlow()) { mutator.unarchiveSession(sessionId) }
                    assertTrue(observer.listSessionGroups().single().hasUnarchived)
                    assertEquals(sessionId, observer.getSessionCatalog(false).single().rootAgentId)
                    change(observer.getSessionGroupNonceFlow(newPath)) { assertTrue(mutator.deleteSession(sessionId)) }
                    assertTrue(observer.listSessionGroups().isEmpty())
                }
            }
        }
    }

    test("multi-environment GlobalRpc exposes built-in local, live environment updates, non-revocable local, remote cwd resolution, and strict (environmentId, cwd) group isolation") {
        val tempRoot = Path(SystemTemporaryDirectory, "kodex-multi-env-rpc-${Random.nextLong().toULong()}")
        SystemCoroutineFileSystem.createDirectories(tempRoot)
        try {
            var capturedPersistence: InMemoryBackendPersistence? = null
            withInMemoryBackendServices(
                home = Path(tempRoot, "kodex"),
                codexHome = Path(tempRoot, "codex"),
                agentsHome = Path(tempRoot, "agents"),
                onPersistenceCreated = { capturedPersistence = it },
            ) { services ->
                val persistence = checkNotNull(capturedPersistence)
                withInMemoryRpc(services::register) { rawClient ->
                    val global = RestoringRpcClient(rawClient).withService<GlobalRpc>()
                    val runtime = RestoringRpcClient(rawClient).withService<AgentRuntimeRpc>()

                    // 1. Built-in "local" is always leading, Online, and non-revocable
                    val initialEnvs = global.getEnvironments()
                    assertEquals(1, initialEnvs.size)
                    assertEquals(BuiltInLocalEnvironmentId, initialEnvs.first().environmentId)
                    assertEquals(EnvironmentStatus.Online, initialEnvs.first().status)
                    assertFalse(global.revokeEnvironment(BuiltInLocalEnvironmentId))

                    coroutineScope {
                        val envEvents = global.getEnvironmentsFlow().produceIn(this)
                        try {
                            val firstSnapshot = withTimeout(5.seconds) { envEvents.receive() }
                            assertEquals(listOf(BuiltInLocalEnvironmentId), firstSnapshot.map { it.environmentId })

                            val envA = EnvironmentDescriptor(
                                environmentId = EnvironmentId("env-a"),
                                displayName = "Workstation A",
                                osPlatform = OsPlatform.Linux,
                                hostname = "alpha",
                                capabilities = EnvironmentCapabilities(EnvironmentCapability.entries.toSet()),
                                status = EnvironmentStatus.Online,
                                connectionGeneration = ConnectionGeneration(1L),
                            )
                            val envB = EnvironmentDescriptor(
                                environmentId = EnvironmentId("env-b"),
                                displayName = "MacBook B",
                                osPlatform = OsPlatform.Macos,
                                hostname = "bravo",
                                capabilities = EnvironmentCapabilities(EnvironmentCapability.entries.toSet()),
                                status = EnvironmentStatus.Online,
                                connectionGeneration = ConnectionGeneration(1L),
                            )
                            persistence.upsertRemoteEnvironment(envA)
                            val afterA = withTimeout(5.seconds) { envEvents.receive() }
                            assertEquals(
                                listOf(BuiltInLocalEnvironmentId, EnvironmentId("env-a")),
                                afterA.map { it.environmentId },
                            )

                            persistence.upsertRemoteEnvironment(envB)
                            val afterB = withTimeout(5.seconds) { envEvents.receive() }
                            assertEquals(
                                listOf(BuiltInLocalEnvironmentId, EnvironmentId("env-a"), EnvironmentId("env-b")),
                                afterB.map { it.environmentId },
                            )

                            // 2. Identical cwd="/workspace/repo" on env-a vs env-b NEVER merges!
                            val sharedRepo = Path("/workspace/repo")
                            val rootA = global.createSession(sharedRepo, environmentId = "env-a")
                            val rootB = global.createSession(sharedRepo, environmentId = "env-b")

                            assertEquals("env-a", global.getSessionEnvironmentId(rootA))
                            assertEquals("env-b", global.getSessionEnvironmentId(rootB))
                            assertFailsWith<SessionNotFound> { global.getSessionEnvironmentId(AgentId(999_999)) }

                            // Child subagent is rejected by getSessionEnvironmentId with SessionNotFound
                            runtime.keepAgentAlive(rootA)
                            val rootAInvocationId = persistence.sessionRepository.openSessions.value.getValue(rootA).runtime.invocationId
                            val childSpawn = assertIs<SubagentSpawnResult.Created>(
                                runtime.spawnSubagent(
                                    SubagentSpawnRequest(
                                        source = SessionSpawnSource(rootA, rootAInvocationId),
                                        message = "check child",
                                        name = "worker",
                                    ),
                                ),
                            )
                            assertFailsWith<SessionNotFound> { global.getSessionEnvironmentId(childSpawn.agentId) }

                            // Remote "~" resolves via validateEnvironmentDirectory on target host!
                            val tildeRootB = global.createSession(Path("~/proj"), environmentId = "env-b")
                            runtime.keepAgentAlive(tildeRootB)
                            val tildeSettings = runtime.getLastCommitsIn(
                                tildeRootB,
                                runtime.getCacheNonce(tildeRootB),
                                0,
                                Int.MAX_VALUE,
                                setOf(AgentCommitType.SettingsSnapshot),
                                1,
                            ).single().commit as KodexAgentSettings
                            assertEquals(Path("/home/bravo/proj"), tildeSettings.cwd)

                            val groups = global.listSessionGroups()
                            val repoGroups = groups.filter { it.cwd == "/workspace/repo" }
                            assertEquals(2, repoGroups.size)
                            assertEquals(setOf("env-a", "env-b"), repoGroups.map { it.environmentId }.toSet())

                            val pageA = global.listSessionsInGroup("/workspace/repo", includeArchived = true, environmentId = "env-a")
                            val pageB = global.listSessionsInGroup("/workspace/repo", includeArchived = true, environmentId = "env-b")
                            val pageLocal = global.listSessionsInGroup("/workspace/repo", includeArchived = true, environmentId = "local")
                            assertEquals(listOf(rootA), pageA.entries.map { it.rootAgentId })
                            assertEquals(listOf(rootB), pageB.entries.map { it.rootAgentId })
                            assertTrue(pageLocal.entries.isEmpty())

                            // Independent group nonces: mutating rootA advances env-a:/workspace/repo without advancing env-b:/workspace/repo!
                            val nonceEventsA = global.getSessionGroupNonceFlow("/workspace/repo", environmentId = "env-a").produceIn(this)
                            val nonceEventsB = global.getSessionGroupNonceFlow("/workspace/repo", environmentId = "env-b").produceIn(this)
                            try {
                                val initialNonceA = withTimeout(5.seconds) { nonceEventsA.receive() }
                                val initialNonceB = withTimeout(5.seconds) { nonceEventsB.receive() }

                                global.archiveSession(rootA)
                                val nextNonceA = withTimeout(5.seconds) {
                                    var v = nonceEventsA.receive()
                                    while (v == initialNonceA) v = nonceEventsA.receive()
                                    v
                                }
                                assertTrue(nextNonceA > initialNonceA)
                                assertTrue(nonceEventsB.tryReceive().isFailure, "env-b nonce must not emit when env-a mutates: initial=$initialNonceB")
                            } finally {
                                nonceEventsA.cancel()
                                nonceEventsB.cancel()
                            }

                            // 3. Revoking env-b emits Revoked update, rejects repeat revoke, and fails remote createSession on revoked env-b
                            assertTrue(global.revokeEnvironment(EnvironmentId("env-b")))
                            val afterRevoke = withTimeout(5.seconds) { envEvents.receive() }
                            assertEquals(BuiltInLocalEnvironmentId, afterRevoke.first().environmentId)
                            assertEquals(
                                EnvironmentStatus.Revoked,
                                afterRevoke.single { it.environmentId == EnvironmentId("env-b") }.status,
                            )
                            assertFalse(global.revokeEnvironment(EnvironmentId("env-b")))
                            assertFailsWith<IllegalArgumentException> {
                                global.createSession(Path("/workspace/repo"), environmentId = "env-b")
                            }
                        } finally {
                            envEvents.cancel()
                        }
                    }
                }
            }
        } finally {
            suspend fun deleteRecursive(p: Path) {
                val meta = SystemCoroutineFileSystem.metadataOrNull(p) ?: return
                if (meta.isDirectory) SystemCoroutineFileSystem.list(p).forEach { deleteRecursive(it) }
                SystemCoroutineFileSystem.delete(p, mustExist = false)
            }
            deleteRecursive(tempRoot)
        }
    }
}
