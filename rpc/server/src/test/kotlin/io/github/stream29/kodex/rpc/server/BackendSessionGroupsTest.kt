package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val backendSessionGroupsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("subagent query preserves running and completed independently without opening the child") {
        lateinit var persistence: InMemoryBackendPersistence
        withServices(onPersistenceCreated = { persistence = it }) { services, _ ->
            val repository = services.sessionRepository
            val global = services.global
            val cwd = AgentCwd(FixtureDaemonId, ".")
            val provider = AgentProviderConfig.Acp("test")
            val root = repository.create(cwd, provider)
            val child = repository.spawnSubagent(
                root,
                KodexAgentSettings(cwd, name = "child", runner = AgentRunnerSettings.fresh(provider)),
                StableUserMessage(emptyList()),
            ).agentId
            assertEquals(root, global.listSubagents(child).parent?.agentId)
            assertTrue(global.listSubagents(child).children.isEmpty())
            assertFailsWith<AgentNotFound> { global.listSubagents(AgentId(Int.MAX_VALUE)) }
            val lease = TurnLeaseId("subagent-read")
            repository.turnStore.startTurn(child, lease)
            services.agent.completeAgent(child, BusinessRequests.CompleteAgent())
            with(global.listSubagents(root).children.single()) {
                assertTrue(running && completed)
                assertEquals(TaskSessionStatus.Running, status)
            }
            assertTrue(repository.turnStore.finishTurnIfIdle(child, lease))
            with(global.listSubagents(root).children.single()) {
                assertTrue(completed)
                assertFalse(running)
                assertEquals(TaskSessionStatus.Idle, status)
            }
            assertTrue(persistence.sessions.openSessions.value.isEmpty())
        }
    }

    test("independent service observers share committed group changes and retain Session addressing") {
        lateinit var persistence: InMemoryBackendPersistence
        withServices(onPersistenceCreated = { persistence = it }) { services, _ ->
            val home = services.settings.contextSettings.value.kodexHome
            suspend fun directory(name: String): Path {
                val path = Path(home, name)
                SystemCoroutineFileSystem.createDirectories(path)
                return SystemCoroutineFileSystem.resolve(path)
            }
            val oldCwd = directory("project")
            val newCwd = directory("renamed-project")
            val oldPath = oldCwd.toString()
            val newPath = newCwd.toString()
            val global = services.global
            val agent = services.agent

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

            assertTrue(global.listSessionGroups().isEmpty())
            var root: AgentId? = null
            change(global.getSessionGroupsNonceFlow()) { root = global.spawnTestSession(oldPath) }
            val sessionId = checkNotNull(root)
            assertEquals(AgentCwd(FixtureDaemonId, oldPath), global.getSessionCatalog(false).single().cwd)
            val page = global.listSessionsInGroup(oldPath, false, 5, FixtureDaemonId)
            assertEquals(AgentCwd(FixtureDaemonId, oldPath), page.cwd)
            assertEquals(sessionId, page.entries.single().rootAgentId)
            assertEquals(0, page.hiddenCount)

            val head = agent.getHead(sessionId)
            val settings = agent.getLastCommitsIn(
                sessionId,
                BusinessRequests.HistoryPage(head.revertClock.value, 0, Int.MAX_VALUE, setOf(AgentCommitType.SettingsSnapshot), 1),
            ).single().commit as KodexAgentSettings
            val renamed = settings.copy(name = "Grouped fixture")
            change(global.getSessionGroupNonceFlow(oldPath, FixtureDaemonId)) {
                assertTrue(agent.compareAndSetSettings(sessionId, settings, renamed))
            }
            assertEquals("Grouped fixture", global.listSessionsInGroup(oldPath, false, environmentId = FixtureDaemonId).entries.single().name)
            change(global.getSessionGroupsNonceFlow()) {
                persistence.sessions.updateAgentCwd(sessionId, AgentCwd(FixtureDaemonId, newPath))
            }
            assertEquals(listOf(AgentCwd(FixtureDaemonId, newPath)), global.listSessionGroups().map { it.cwd })
            assertTrue(global.listSessionGroups().single().hasUnarchived)
            assertTrue(global.listSessionsInGroup(oldPath, true, environmentId = FixtureDaemonId).entries.isEmpty())
            change(global.getSessionGroupsNonceFlow()) { global.archiveSession(sessionId) }
            assertEquals(AgentCwd(FixtureDaemonId, newPath), global.listSessionGroups().single().cwd)
            assertFalse(global.listSessionGroups().single().hasUnarchived)
            assertTrue(global.listSessionsInGroup(newPath, false, 5, FixtureDaemonId).entries.isEmpty())
            assertTrue(global.listSessionsInGroup(newPath, true, 5, FixtureDaemonId).entries.single().archived)
            change(global.getSessionGroupsNonceFlow()) { global.unarchiveSession(sessionId) }
            assertTrue(global.listSessionGroups().single().hasUnarchived)
            assertEquals(sessionId, global.getSessionCatalog(false).single().rootAgentId)
            change(global.getSessionGroupNonceFlow(newPath, FixtureDaemonId)) { assertTrue(global.deleteSession(sessionId)) }
            assertTrue(global.listSessionGroups().isEmpty())
        }
    }

    test("multi-environment global service exposes live environment updates, remote cwd resolution, and strict (environmentId, cwd) group isolation") {
        val tempRoot = Path(SystemTemporaryDirectory, "kodex-multi-env-svc-${Random.nextLong().toULong()}")
        SystemCoroutineFileSystem.createDirectories(tempRoot)
        try {
            var capturedPersistence: InMemoryBackendPersistence? = null
            withInMemoryBackendServices(
                home = Path(tempRoot, "kodex"),
                codexHome = Path(tempRoot, "codex"),
                agentsHome = Path(tempRoot, "agents"),
                providerRepository = testLlmProviderRepository(),
                onPersistenceCreated = { capturedPersistence = it },
            ) { services ->
                val persistence = checkNotNull(capturedPersistence)
                val global = services.global
                val agent = services.agent

                val fixtureId = EnvironmentId(FixtureDaemonId)
                val initialEnvs = global.getEnvironments()
                assertEquals(1, initialEnvs.size)
                assertEquals(fixtureId, initialEnvs.first().environmentId)
                assertEquals(EnvironmentStatus.Online, initialEnvs.first().status)
                assertFalse(global.revokeEnvironment(EnvironmentId("unregistered")))

                coroutineScope {
                    val envEvents = global.getEnvironmentsFlow().produceIn(this)
                    try {
                        val firstSnapshot = withTimeout(5.seconds) { envEvents.receive() }
                        assertEquals(listOf(fixtureId), firstSnapshot.map { it.environmentId })

                        val envA = EnvironmentDescriptor(
                            environmentId = EnvironmentId("env-a"),
                            displayName = "Workstation A",
                            osPlatform = OsPlatform.Linux,
                            hostname = "alpha",
                            capabilities = EnvironmentCapabilities(),
                            status = EnvironmentStatus.Online,
                            connectionGeneration = ConnectionGeneration(1L),
                        )
                        val envB = EnvironmentDescriptor(
                            environmentId = EnvironmentId("env-b"),
                            displayName = "MacBook B",
                            osPlatform = OsPlatform.Macos,
                            hostname = "bravo",
                            capabilities = EnvironmentCapabilities(),
                            status = EnvironmentStatus.Online,
                            connectionGeneration = ConnectionGeneration(1L),
                        )
                        persistence.upsertRemoteEnvironment(envA)
                        val afterA = withTimeout(5.seconds) { envEvents.receive() }
                        assertEquals(listOf(fixtureId, EnvironmentId("env-a")), afterA.map { it.environmentId })

                        persistence.upsertRemoteEnvironment(envB)
                        val afterB = withTimeout(5.seconds) { envEvents.receive() }
                        assertEquals(
                            listOf(fixtureId, EnvironmentId("env-a"), EnvironmentId("env-b")),
                            afterB.map { it.environmentId },
                        )

                        // Identical cwd="/workspace/repo" on env-a vs env-b NEVER merges!
                        val sharedRepo = "/workspace/repo"
                        val rootA = global.spawnTestSession(sharedRepo, environmentId = "env-a")
                        val rootB = global.spawnTestSession(sharedRepo, environmentId = "env-b")

                        assertEquals("env-a", persistence.sessionRepository.getAgentCwd(rootA)?.environmentId)
                        assertEquals("env-b", persistence.sessionRepository.getAgentCwd(rootB)?.environmentId)
                        assertNull(persistence.sessionRepository.getAgentCwd(AgentId(999_999)))

                        // The child's own workspace does not create a sidebar group.
                        val childSpawn = assertIs<SubagentSpawnResult.Created>(
                            agent.spawnSubagent(
                                SubagentSpawnRequest(
                                    source = SessionSpawnSource(rootA, "live-invocation"),
                                    message = "check child",
                                    name = "worker",
                                    cwd = AgentCwd("env-b", "/child/work"),
                                ),
                            ),
                        )
                        assertEquals(AgentCwd("env-b", "/child/work"), persistence.sessionRepository.getAgentCwd(childSpawn.agentId))
                        assertTrue(global.listSessionGroups().none { it.cwd.path == "/child/work" })

                        // Remote "~" resolves via validateEnvironmentDirectory on target host.
                        val tildeRootB = global.spawnTestSession("~/proj", environmentId = "env-b")
                        val tildeHead = agent.getHead(tildeRootB)
                        val tildeSettings = agent.getLastCommitsIn(
                            tildeRootB,
                            BusinessRequests.HistoryPage(
                                tildeHead.revertClock.value,
                                0,
                                Int.MAX_VALUE,
                                setOf(AgentCommitType.SettingsSnapshot),
                                1,
                            ),
                        ).single().commit as KodexAgentSettings
                        assertEquals(AgentCwd("env-b", "/home/bravo/proj"), tildeSettings.cwd)

                        val groups = global.listSessionGroups()
                        val repoGroups = groups.filter { it.cwd.path == "/workspace/repo" }
                        assertEquals(2, repoGroups.size)
                        assertEquals(setOf("env-a", "env-b"), repoGroups.map { it.cwd.environmentId }.toSet())

                        val pageA = global.listSessionsInGroup("/workspace/repo", includeArchived = true, environmentId = "env-a")
                        val pageB = global.listSessionsInGroup("/workspace/repo", includeArchived = true, environmentId = "env-b")
                        val otherPage = global.listSessionsInGroup("/workspace/repo", includeArchived = true, environmentId = FixtureDaemonId)
                        assertEquals(listOf(rootA), pageA.entries.map { it.rootAgentId })
                        assertEquals(listOf(rootB), pageB.entries.map { it.rootAgentId })
                        assertTrue(otherPage.entries.isEmpty())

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
                            assertTrue(
                                nonceEventsB.tryReceive().isFailure,
                                "env-b nonce must not emit when env-a mutates: initial=$initialNonceB",
                            )
                        } finally {
                            nonceEventsA.cancel()
                            nonceEventsB.cancel()
                        }

                        assertTrue(global.revokeEnvironment(EnvironmentId("env-b")))
                        val afterRevoke = withTimeout(5.seconds) { envEvents.receive() }
                        assertEquals(fixtureId, afterRevoke.first().environmentId)
                        assertEquals(
                            EnvironmentStatus.Revoked,
                            afterRevoke.single { it.environmentId == EnvironmentId("env-b") }.status,
                        )
                        assertFalse(global.revokeEnvironment(EnvironmentId("env-b")))
                        assertEquals(
                            SessionSpawnResult.Rejected(SessionSpawnRejection.EnvironmentRevoked),
                            global.spawnSession(SessionSpawnRequest(AgentCwd("env-b", "/workspace/repo"))),
                        )
                    } finally {
                        envEvents.cancel()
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
