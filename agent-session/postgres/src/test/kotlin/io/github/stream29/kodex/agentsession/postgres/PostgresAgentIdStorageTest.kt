package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.utils.coroutines.use
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val TestCwd = AgentCwd(TestDaemonId, ".")
private val TestProvider = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test"))
private fun settings(name: String) = KodexAgentSettings(TestCwd, name, AgentRunnerSettings.fresh(TestProvider))

private suspend fun <T> withTestDependencies(
    client: OpenAiClient = mockOpenAiClient(),
    block: suspend (KodexAgentDependencies) -> T,
): T = InMemoryTurnStore().use { turnStore ->
    testKodexAgentDependencies(client, turnStore = turnStore).use { block(it) }
}

private suspend fun MutableKodexAgentStorage.append(commit: AgentCommit): Int {
    val frontier = currentMainTrackFrontier()
    return commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(commit))
}

private fun JdbcTransaction.alignAgentIdSequenceForTest(minWatermark: Long? = null) {
    val maxExpr = AgentsTable.agentId.max()
    val countExpr = AgentsTable.agentId.count()
    val row = AgentsTable.select(maxExpr, countExpr).single()
    val maxId = if (row[countExpr] == 0L) null else row[maxExpr]?.toLong()
    val watermark = listOfNotNull(maxId, minWatermark).maxOrNull()
    if (watermark == null) {
        exec("SELECT setval(pg_get_serial_sequence('agents', 'agent_id'), 1, false)")
    } else {
        exec(
            "SELECT setval(pg_get_serial_sequence('agents', 'agent_id'), ?, true)",
            listOf(LongColumnType() to watermark),
        )
    }
}

val postgresAgentIdStorageTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("concurrent Agent opens share an owner; root close and running-child delete do not stop it") {
        withIsolatedSessionPostgres { db ->
            val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
            try {
                val running = CompletableDeferred<Unit>()
                val client = mockOpenAiClient {
                    createResponse { flow { running.complete(Unit); awaitCancellation() } }
                }
                withTestDependencies(client) { dependencies ->
                    scope.PostgresKodexSessionRepository(db, dependencies).use { repository ->
                        val rootId = repository.create(TestCwd, TestProvider)
                        assertTrue(repository.isRootAgent(rootId))
                        val root = repository.open(rootId)
                        assertEquals(rootId, root.runtime.agentId)
                        val childId = repository.createChild(rootId, TestCwd, TestProvider).agentId
                        assertFalse(repository.isRootAgent(childId))
                        assertFalse(repository.isRootAgent(AgentId(9999)))

                        val owners = coroutineScope { List(4) { async { repository.openAgent(childId) } }.awaitAll() }
                        val child = checkNotNull(owners.first())
                        owners.forEach { assertSame(child, it) }
                        assertEquals(rootId, child.rootAgentId)
                        assertSame(root, repository.openAgent(rootId))

                        assertFailsWith<IllegalArgumentException> { repository.getEntry(childId) }
                        assertFailsWith<IllegalArgumentException> { repository.open(childId) }
                        assertFailsWith<IllegalArgumentException> { repository.delete(childId) }
                        assertFailsWith<IllegalArgumentException> { repository.closeSession(childId) }

                        (child.storage as PostgresAgentStorage).initialize(settings("child"))
                        val turnStore = repository.turnStore
                        val steer = TurnControl.Steer(
                            commandId = "keep-child-running",
                            targetEpoch = child.storage.currentHead().revertClock,
                            events = listOf(StableUserMessage(listOf(ContentItem.InputText("Keep this child running")))),
                        )
                        check(turnStore.enqueueControl(childId, steer) == ControlAdmission.Accepted)
                        coroutineScope {
                            val turn = launch { child.runtime.drainControls() }
                            withTimeout(5.seconds) { running.await() }
                            val lease = checkNotNull(turnStore.getTurnState(childId) as? TurnState.Active)
                            assertFalse(repository.getEntry(rootId).running)
                            assertFalse(repository.listSessionGroups().single().hasRunning)
                            assertFailsWith<RunningSubagentsPreventDeletion> { repository.delete(rootId) }
                            assertEquals(childId, repository.getAgentRecord(childId)?.agentId)
                            repository.closeSession(rootId)
                            assertSame(child, repository.openSessions.value[childId])
                            assertTrue(turn.isActive)
                            check(turnStore.signalCancel(childId, lease.leaseId) == StopResult.Requested)
                            withTimeout(5.seconds) { turn.join() }
                        }
                        repository.delete(rootId)
                        assertNull(repository.openAgent(childId))
                        assertTrue(repository.openSessions.value.isEmpty())
                    }
                }
            } finally {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    test("root lookup, fork, archive and child relations use unified root AgentId") {
        withIsolatedSessionPostgres { db ->
            db.transaction {
                AgentsTable.batchInsert(listOf(90, 12), shouldReturnGeneratedValues = false) { id ->
                    this[AgentsTable.agentId] = id
                    this[AgentsTable.rootAgentId] = id
                    this[AgentsTable.cwdEnvironment] = TestDaemonId
                    this[AgentsTable.cwdPath] = "."
                    this[AgentsTable.providerConfig] = TestProvider
                }
                SessionsTable.batchInsert(listOf(12, 90), shouldReturnGeneratedValues = false) { id ->
                    this[SessionsTable.rootAgentId] = id
                    this[SessionsTable.cwdEnvironment] = TestDaemonId
                    this[SessionsTable.cwdPath] = "."
                }
                alignAgentIdSequenceForTest()
            }
            val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
            try {
                withTestDependencies { dependencies ->
                    scope.PostgresKodexSessionRepository(db, dependencies).use { repository ->
                        assertEquals(StoredAgent(AgentId(90), AgentId(90), null, false), repository.getAgentRecord(AgentId(90)))
                        assertEquals(StoredAgent(AgentId(12), AgentId(12), null, false), repository.getAgentRecord(AgentId(12)))
                        assertTrue(repository.openSessions.value.isEmpty())
                        assertNull(repository.getAgentRecord(AgentId(91)))
                        val root = repository.open(AgentId(90))
                        assertEquals(AgentId(90), root.runtime.agentId)
                        val rootStorage = root.storage as PostgresAgentStorage
                        rootStorage.initialize(settings("real root"))
                        (repository.open(AgentId(12)).storage as PostgresAgentStorage).initialize(settings("unrelated root"))
                        repository.renameSession(AgentId(90), "real root")
                        repository.renameSession(AgentId(12), "unrelated root")
                        val child = repository.createChild(AgentId(90), TestCwd, TestProvider)
                        val grandchild = repository.createChild(child.agentId, TestCwd, TestProvider)
                        assertEquals(StoredAgent(AgentId(91), AgentId(90), AgentId(90), false), child)
                        assertEquals(StoredAgent(AgentId(92), AgentId(90), AgentId(91), false), grandchild)
                        assertFalse(repository.markChildCompleted(AgentId(90)).transitioned)
                        assertTrue(repository.markChildCompleted(AgentId(92)).transitioned)
                        assertFalse(repository.markChildCompleted(AgentId(92)).transitioned)
                        assertTrue(repository.getAgentRecord(AgentId(92))?.completed == true)
                        assertFalse(repository.discardUninitializedChild(AgentId(90)))
                        assertFalse(repository.discardUninitializedChild(AgentId(91)))
                        assertFalse(repository.discardUninitializedChild(AgentId(92)))
                        val transient = repository.createChild(AgentId(90), TestCwd, TestProvider)
                        assertTrue(repository.discardUninitializedChild(transient.agentId))
                        assertNull(repository.getAgentRecord(transient.agentId))
                        assertFailsWith<IllegalArgumentException> { repository.createChild(transient.agentId, TestCwd, TestProvider) }

                        val creation = StableSubagentCreatedEvent(child.agentId)
                        val completion = StableSubagentCompletedEvent(child.agentId)
                        val compaction = StableContextCompaction(encryptedContent = "fixture", retainedItems = listOf(creation))
                        val before = rootStorage.append(StableUserMessage(listOf(ContentItem.InputText("before"))))
                        val spawnAt = rootStorage.append(creation)
                        val packedAt = rootStorage.append(compaction)
                        val completedAt = rootStorage.append(completion)
                        val after = rootStorage.append(StableUserMessage(listOf(ContentItem.InputText("after"))))
                        val forkId = checkNotNull(
                            repository.createAgentFork(AgentId(90), untilExclusive = null),
                        ).rootAgentId
                        val fork = repository.open(forkId)
                        assertEquals(AgentId(94), forkId)
                        assertEquals(AgentId(94), fork.runtime.agentId)
                        assertEquals("real root", fork.storage.getSettingsAt(0).name)
                        assertEquals("[fork] real root", repository.getSessionName(forkId))
                        assertTrue(fork.storage.getCommitExact(before, AgentCommitType.IndexTypes).isEmpty())
                        assertTrue(fork.storage.getCommitExact(spawnAt, AgentCommitType.IndexTypes).isEmpty())
                        assertEquals(creation, root.storage.getCommitExact(spawnAt, AgentCommitType.IndexTypes).single().commit)
                        val allTypes = AgentCommitType.IndexTypes + AgentCommitType.WorkTypes
                        for (retained in listOf(packedAt, completedAt, after)) {
                            val source = root.storage.getCommitExact(retained, allTypes).map { it.commit }
                            assertTrue(source.isNotEmpty())
                            assertEquals(source, fork.storage.getCommitExact(retained, allTypes).map { it.commit })
                        }
                        assertEquals(compaction, fork.storage.getCommitExact(packedAt, AgentCommitType.IndexTypes).single().commit)
                        assertEquals(listOf(AgentId(12), AgentId(90), AgentId(94)), repository.listEntries().map { it.rootAgentId })
                        repository.getEntry(AgentId(90)).archive()
                        assertTrue(repository.getEntry(AgentId(90)).lifecycle.isArchived)
                        assertFalse(repository.getEntry(AgentId(12)).lifecycle.isArchived)
                        assertFalse(checkNotNull(repository.getAgentRecord(AgentId(90))).completed)
                        assertTrue(checkNotNull(repository.getAgentRecord(AgentId(92))).completed)
                        assertFalse(repository.listEntries(includeArchived = false).any { it.rootAgentId == AgentId(90) })
                        repository.closeAndJoin()
                    }
                    scope.PostgresKodexSessionRepository(db, dependencies).use { repository ->
                        assertEquals(AgentId(90), repository.getEntry(AgentId(90)).rootAgentId)
                        assertEquals("real root", repository.getEntry(AgentId(90)).name)
                        assertTrue(repository.getEntry(AgentId(90)).lifecycle.isArchived)
                        repository.getEntry(AgentId(90)).unarchive()
                        assertFalse(repository.getEntry(AgentId(90)).lifecycle.isArchived)
                        assertTrue(repository.listEntries(includeArchived = false).any { it.rootAgentId == AgentId(90) })
                        assertEquals("unrelated root", repository.getEntry(AgentId(12)).name)
                        repository.delete(AgentId(90))
                        assertNull(repository.getAgentRecord(AgentId(90)))
                        assertNull(repository.getAgentRecord(AgentId(91)))
                        assertNull(repository.getAgentRecord(AgentId(92)))
                        assertEquals(AgentId(12), repository.getEntry(AgentId(12)).rootAgentId)
                        val created = repository.create(TestCwd, TestProvider)
                        assertEquals(AgentId(95), created)
                    }
                }
            } finally {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    test("fork copy accepts a sparse exclusive boundary and rejects a stale revert clock") {
        withIsolatedSessionPostgres { db ->
            val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
            try {
                withTestDependencies { dependencies ->
                    scope.PostgresKodexSessionRepository(db, dependencies).use { repository ->
                        val agentId = repository.create(TestCwd, TestProvider)
                        val source = repository.open(agentId).storage as PostgresAgentStorage
                        source.initialize(settings("initial settings"))
                        val beyond = source.append(source.getSettingsAt(0).copy(name = "beyond the boundary"))
                        val frontier = source.currentMainTrackFrontier()
                        repository.closeSession(agentId)
                        db.transaction {
                            AgentCommitsTable.update({
                                (AgentCommitsTable.agentId eq agentId.value) and (AgentCommitsTable.commitIndex eq beyond)
                            }) {
                                it[commitIndex] = 5
                            }
                        }
                        val reopened = repository.open(agentId).storage as PostgresAgentStorage
                        // Advance the revert clock without deleting the sparse history.
                        val current = reopened.revertTo(frontier.revertClock, frontier.turnClock, commitIndex = 5)
                        assertFailsWith<RevertClockMismatchException> {
                            repository.createAgentFork(agentId, untilExclusive = 4, expectedRevertClock = frontier.revertClock)
                        }
                        assertEquals(listOf(agentId), repository.listEntries().map { it.rootAgentId })
                        val fork = checkNotNull(
                            repository.createAgentFork(agentId, untilExclusive = 4, expectedRevertClock = current.revertClock),
                        )
                        assertEquals("initial settings", fork.boundarySettings.name)
                        val target = repository.open(fork.rootAgentId).storage
                        assertEquals(0, target.latestIndex())
                        assertEquals("initial settings", target.getSettingsAt(0).name)
                        assertEquals("beyond the boundary", reopened.getSettingsAt(5).name)
                    }
                }
            } finally {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }
}
