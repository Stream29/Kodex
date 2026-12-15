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
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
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

            assertTrue(global.listSessionGroupHeads().isEmpty())
            var root: AgentId? = null
            change(global.unifiedSessionCatalogNonce()) { root = global.spawnTestSession(oldPath) }
            val sessionId = checkNotNull(root)
            assertEquals(AgentCwd(FixtureDaemonId, oldPath), global.getSessionCatalog(false).single().cwd)
            val oldGroup = UnifiedSessionGroupQuery(FixtureDaemonId, oldPath)
            val newGroup = oldGroup.copy(cwd = newPath)
            val page = global.listUnifiedSessionsInGroup(oldGroup)
            assertEquals(FixtureDaemonId, page.environmentId)
            assertEquals(oldPath, page.entries.single().cwd)
            assertEquals(sessionId, page.entries.single().rootAgentId)
            assertEquals(0, page.hiddenCount)

            change(global.unifiedSessionCatalogNonce()) {
                agent.renameSession(sessionId, "Grouped fixture")
            }
            assertEquals("Grouped fixture", global.listUnifiedSessionsInGroup(oldGroup).entries.single().name)
            change(global.unifiedSessionCatalogNonce()) {
                persistence.sessions.updateAgentCwd(sessionId, AgentCwd(FixtureDaemonId, newPath))
            }
            assertEquals(listOf(FixtureDaemonId to newPath), global.listSessionGroupHeads().map { it.environmentId to it.cwd })
            assertEquals(sessionId, global.listUnifiedSessionsInGroup(newGroup).entries.single().rootAgentId)
            assertTrue(global.listUnifiedSessionsInGroup(oldGroup.copy(includeArchived = true)).entries.isEmpty())
            change(global.unifiedSessionCatalogNonce()) { global.archiveSession(sessionId) }
            assertEquals(newPath, global.listSessionGroupHeads().single().cwd)
            assertTrue(global.listSessionGroupHeads().single().visiblePartitions(false, false).isEmpty())
            assertTrue(global.listUnifiedSessionsInGroup(newGroup).entries.isEmpty())
            assertTrue(global.listUnifiedSessionsInGroup(newGroup.copy(includeArchived = true)).entries.single().lifecycle.isArchived)
            change(global.unifiedSessionCatalogNonce()) { global.unarchiveSession(sessionId) }
            assertTrue(global.listSessionGroupHeads().single().visiblePartitions(false, false).isNotEmpty())
            assertEquals(sessionId, global.getSessionCatalog(false).single().rootAgentId)
            change(global.unifiedSessionCatalogNonce()) { assertTrue(global.deleteSession(sessionId)) }
            assertTrue(global.listSessionGroupHeads().isEmpty())
        }
    }

    test("multi-environment global service exposes live environment updates, remote cwd resolution, and strict (environmentId, cwd) group isolation") {
        val tempRoot = Path(SystemTemporaryDirectory, "kodex-multi-env-svc-${Random.nextLong().toULong()}")
        SystemCoroutineFileSystem.createDirectories(tempRoot)
        try {
            var capturedPersistence: InMemoryBackendPersistence? = null
            withInMemoryBackendServices(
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
                        assertTrue(global.listSessionGroupHeads().none { it.cwd == "/child/work" })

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

                        val repoGroups = global.listSessionGroupHeads().filter { it.cwd == "/workspace/repo" }
                        assertEquals(2, repoGroups.size)
                        assertEquals(setOf("env-a", "env-b"), repoGroups.map { it.environmentId }.toSet())

                        val query = UnifiedSessionGroupQuery("env-a", "/workspace/repo")
                        val pageA = global.listUnifiedSessionsInGroup(query)
                        val pageB = global.listUnifiedSessionsInGroup(query.copy(environmentId = "env-b"))
                        val otherPage = global.listUnifiedSessionsInGroup(query.copy(environmentId = FixtureDaemonId))
                        assertEquals(listOf(rootA), pageA.entries.map { it.rootAgentId })
                        assertEquals(listOf(rootB), pageB.entries.map { it.rootAgentId })
                        assertTrue(otherPage.entries.isEmpty())

                        global.archiveSession(rootA)
                        assertTrue(global.listUnifiedSessionsInGroup(query).entries.isEmpty())
                        assertEquals(pageB, global.listUnifiedSessionsInGroup(query.copy(environmentId = "env-b")))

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
