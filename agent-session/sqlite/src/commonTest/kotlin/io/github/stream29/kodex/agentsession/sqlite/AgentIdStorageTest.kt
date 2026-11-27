package io.github.stream29.kodex.agentsession.sqlite

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestCompartment
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.AgentForkSourceChanged
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentruntime.contract.submitUserMessage
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SteerSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getSteerAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.sqlite.initializeKodexHomeDatabase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.utils.coroutines.use
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import io.github.stream29.kodex.utils.sqlite.openSqliteConnection
import io.github.stream29.kodex.utils.sqlite.SqliteFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val fs = SystemCoroutineFileSystem

val agentIdStorageTest by testSuite(compartment = { TestCompartment.RealTime }) {
    testFixture {
        val home = Path(SystemTemporaryDirectory, "kodex-agent-id-${Random.nextLong().toULong()}")
        fs.createDirectories(home, mustCreate = true)
        home
    } closeWith { deleteTree(this) } asParameterForEach {
        test("concurrent Agent opens share an owner; root close and running-child delete do not stop it") { home ->
            val running = CompletableDeferred<Unit>()
            val client = mockOpenAiClient {
                createResponse { flow { running.complete(Unit); awaitCancellation() } }
            }
            testKodexAgentDependencies(client).use { dependencies ->
                SqliteKodexSessionRepository(home, dependencies, InMemoryMqBroker()).use { repository ->
                    val rootId = repository.create()
                    val root = repository.open(rootId)
                    assertEquals(rootId, root.runtime.agentId)
                    val childId = repository.createChild(rootId).agentId
                    val owners = coroutineScope { List(4) { async { repository.openAgent(childId) } }.awaitAll() }
                    val child = checkNotNull(owners.first())
                    owners.forEach { assertSame(child, it) }
                    assertEquals(rootId, child.rootAgentId)
                    assertSame(root, repository.openAgent(rootId))
                    // Session-management operations explicitly reject child AgentId.
                    assertFailsWith<IllegalArgumentException> { repository.getEntry(childId) }
                    assertFailsWith<IllegalArgumentException> { repository.open(childId) }
                    assertFailsWith<IllegalArgumentException> { repository.delete(childId) }
                    assertFailsWith<IllegalArgumentException> { repository.closeSession(childId) }
                    child.runtime.modify { it.initialize(settings("child")) }
                    child.runtime.submitUserMessage(listOf(ContentItem.InputText("Keep this child running")))
                    withTimeout(5.seconds) { running.await() }
                    val turn = checkNotNull(child.runtime.runningTurn.value)
                    assertFailsWith<RunningSubagentsPreventDeletion> { repository.delete(rootId) }
                    assertEquals(childId, repository.getAgentRecord(childId)?.agentId)
                    repository.closeSession(rootId)
                    assertSame(child, repository.openSessions.value[childId])
                    assertTrue(turn.isActive)
                    turn.cancelAndJoin()
                    repository.delete(rootId)
                    assertNull(repository.openAgent(childId))
                    assertTrue(repository.openSessions.value.isEmpty())
                }
            }
        }
        test("root lookup, fork, archive and child relations use unified root AgentId") { home ->
            val dbPath = Path(home, "kodex.db")
            openSqliteConnection(dbPath).use { db ->
                initializeKodexHomeDatabase(db)
                db.execute("INSERT INTO agents(agent_id, root_agent_id) VALUES(90, 90), (12, 12)")
                db.execute("INSERT INTO session_catalog_view(root_agent_id) VALUES(12), (90)")
                for (includeArchived in listOf(false, true)) {
                    val plan = db.query("EXPLAIN QUERY PLAN ${rootCatalogQuery(includeArchived)}").toString()
                    assertTrue("agent_commits" !in plan && "commits_global_index" !in plan, plan)
                }
            }
            testKodexAgentDependencies().use { dependencies ->
                SqliteKodexSessionRepository(home, dependencies, InMemoryMqBroker()).use { repository ->
                    assertEquals(StoredAgent(AgentId(90), AgentId(90), null, false), repository.getAgentRecord(AgentId(90)))
                    assertEquals(StoredAgent(AgentId(12), AgentId(12), null, false), repository.getAgentRecord(AgentId(12)))
                    assertTrue(repository.openSessions.value.isEmpty())
                    assertNull(repository.getAgentRecord(AgentId(91)))
                    val root = repository.open(AgentId(90))
                    assertEquals(AgentId(90), root.runtime.agentId)
                    root.runtime.modify { it.initialize(settings("real root")) }
                    repository.open(AgentId(12)).runtime.modify { it.initialize(settings("unrelated root")) }
                    val child = repository.createChild(AgentId(90))
                    val grandchild = repository.createChild(child.agentId)
                    assertEquals(StoredAgent(AgentId(91), AgentId(90), AgentId(90), false), child)
                    assertEquals(StoredAgent(AgentId(92), AgentId(90), AgentId(91), false), grandchild)
                    assertNull(repository.markChildCompleted(AgentId(90)))
                    assertEquals(AgentId(91), repository.markChildCompleted(AgentId(92)))
                    assertNull(repository.markChildCompleted(AgentId(92)))
                    assertEquals(grandchild.copy(completed = true), repository.getAgentRecord(AgentId(92)))
                    assertFalse(repository.discardUninitializedChild(AgentId(90)))
                    assertFalse(repository.discardUninitializedChild(AgentId(91)))
                    assertFalse(repository.discardUninitializedChild(AgentId(92)))
                    val transient = repository.createChild(AgentId(90))
                    assertTrue(repository.discardUninitializedChild(transient.agentId))
                    assertNull(repository.getAgentRecord(transient.agentId))
                    assertFailsWith<IllegalArgumentException> { repository.createChild(transient.agentId) }

                    val creation = StableSubagentCreatedEvent(child.agentId)
                    val completion = StableSubagentCompletedEvent(child.agentId)
                    val compaction = StableContextCompaction(encryptedContent = "fixture", retainedItems = listOf(creation))
                    val (before, spawnAt, packedAt, completedAt, after) = root.runtime.modify { storage ->
                        listOf(
                            storage.commit(StableUserMessage(listOf(ContentItem.InputText("before")))),
                            storage.commit(creation),
                            storage.commit(compaction),
                            storage.commit(completion),
                            storage.commit(StableUserMessage(listOf(ContentItem.InputText("after")))),
                        )
                    }
                    val forkId = repository.createFork(AgentId(90))
                    val fork = repository.open(forkId)
                    assertEquals(AgentId(94), forkId)
                    assertEquals(AgentId(94), fork.runtime.agentId)
                    assertEquals("real root", fork.storage.getSettingsAt(0).name)
                    assertNull(fork.storage.getCommitExact(spawnAt, AgentCommitType.IndexTypes))
                    assertEquals(creation, root.storage.getCommitExact(spawnAt, AgentCommitType.IndexTypes)?.commit)
                    for (retained in listOf(before, packedAt, completedAt, after)) {
                        val allTypes = AgentCommitType.IndexTypes + AgentCommitType.WorkTypes
                        val source = root.storage.getCommitExact(retained, allTypes)
                        assertTrue(source != null)
                        assertEquals(source.commit, fork.storage.getCommitExact(retained, allTypes)?.commit)
                    }
                    assertEquals(compaction, fork.storage.getCommitExact(packedAt, AgentCommitType.IndexTypes)?.commit)
                    assertEquals(listOf(AgentId(12), AgentId(90), AgentId(94)), repository.listEntries().map { it.rootAgentId })
                    repository.getEntry(AgentId(90)).archive()
                    assertTrue(repository.getEntry(AgentId(90)).archived)
                    assertFalse(repository.getEntry(AgentId(12)).archived)
                    repository.closeAndJoin()
                    assertFalse(fs.exists(Path(home, "sessions")))
                    openSqliteConnection(dbPath).use { db ->
                        assertEquals(listOf(listOf(94L)), db.query("SELECT agent_id FROM agents WHERE root_agent_id = ?", listOf(forkId.value.toLong())))
                    }
                }
                assertFalse(fs.exists(Path(home, "sessions")))
                SqliteKodexSessionRepository(home, dependencies, InMemoryMqBroker()).use { repository ->
                    assertEquals(AgentId(90), repository.getEntry(AgentId(90)).rootAgentId)
                    assertEquals("real root", repository.getEntry(AgentId(90)).name)
                    assertEquals("unrelated root", repository.getEntry(AgentId(12)).name)
                    repository.delete(AgentId(90))
                    assertNull(repository.getAgentRecord(AgentId(90)))
                    assertNull(repository.getAgentRecord(AgentId(91)))
                    assertNull(repository.getAgentRecord(AgentId(92)))
                    assertEquals(AgentId(12), repository.getEntry(AgentId(12)).rootAgentId)
                    val created = repository.create()
                    assertEquals(AgentId(95), created)
                }
                assertFalse(fs.exists(Path(home, "sessions")))
            }
        }

        test("fork copy accepts a sparse exclusive boundary and rejects a replaced owner") { home ->
            testKodexAgentDependencies().use { dependencies ->
                SqliteKodexSessionRepository(home, dependencies, InMemoryMqBroker()).use { repository ->
                    val agentId = repository.create()
                    val source = repository.open(agentId)
                    source.runtime.modify {
                        it.initialize(settings("initial settings"))
                        it.commit(settings("beyond the boundary"))
                    }
                    repository.closeSession(agentId)
                    openSqliteConnection(Path(home, "kodex.db")).use { db ->
                        db.execute(
                            """UPDATE agent_commits SET "index" = 5 WHERE agent_id = ? AND "index" = 1""",
                            listOf(agentId.value.toLong()),
                        )
                    }
                    val reopened = repository.open(agentId)
                    assertFailsWith<AgentForkSourceChanged> { repository.createAgentFork(agentId, source, 4) }
                    assertEquals(listOf(agentId), repository.list())
                    val fork = reopened.runtime.modify { checkNotNull(repository.createAgentFork(agentId, reopened, 4)) }
                    assertEquals("initial settings", fork.boundarySettings.name)
                    val target = repository.open(fork.rootAgentId).storage
                    assertEquals(0, target.latestIndex())
                    assertEquals("initial settings", target.getSettingsAt(0).name)
                    assertEquals("beyond the boundary", reopened.storage.getSettingsAt(5).name)
                }
            }
        }
    }
}

private fun settings(name: String) = KodexAgentSettings(model = OpenAiModelId("test"), name = name)

private suspend fun deleteTree(path: Path) {
    val metadata = fs.metadataOrNull(path) ?: return
    if (metadata.isDirectory) fs.list(path).forEach { deleteTree(it) }
    fs.delete(path, mustExist = false)
}
