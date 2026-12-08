@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.ext.createAskUser
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentWorkspace
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.use
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private fun settings(name: String) = KodexAgentSettings(model = OpenAiModelId("test"), name = name)

private suspend fun pgFixture(block: suspend CoroutineScope.(PostgresDatabase) -> Unit) {
    withIsolatedSessionPostgres { db ->
        val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
        try {
            scope.block(db)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }
}

val postgresRepositoryTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("workspace switch commits settings, binding and both group invalidations without replacing the owner") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    val id = repo.create("daemon-a")
                    val owner = repo.open(id)
                    val storage = assertIs<PostgresAgentStorage>(owner.storage)
                    val previous = PostgresAgentWorkspace("daemon-a", "/before")
                    val target = PostgresAgentWorkspace("daemon-b", "/after")
                    owner.runtime.modify { it.initialize(settings("original").copy(cwd = previous.cwd)) }
                    val child = repo.createChild(id)
                    val childOwner = checkNotNull(repo.openAgent(child.agentId))
                    childOwner.runtime.modify { it.initialize(settings("child").copy(cwd = "/child")) }
                    owner.runtime.updateSettings(settings("renamed").copy(cwd = previous.cwd))

                    val oldPage = repo.sessionGroupNonce(previous.cwd, previous.environmentId)
                    val newPage = repo.sessionGroupNonce(target.cwd, target.environmentId)
                    val oldBaseline = oldPage.first()
                    val newBaseline = newPage.first()
                    coroutineScope {
                        val oldChanged = async(start = CoroutineStart.UNDISPATCHED) { oldPage.first { it > oldBaseline } }
                        val newChanged = async(start = CoroutineStart.UNDISPATCHED) { newPage.first { it > newBaseline } }
                        val timestamp = Instant.fromEpochSeconds(20)
                        owner.runtime.modify { assertTrue(storage.compareAndSetWorkspace(previous, target, timestamp)) }
                        assertEquals(target, storage.getWorkspace())
                        val index = storage.latestIndex()
                        assertEquals(index, owner.runtime.latestIndex.value)
                        assertEquals(settings("renamed").copy(cwd = target.cwd), storage.getSettingsAt(index))
                        assertFalse(storage.compareAndSetWorkspace(previous, target, timestamp))
                        assertEquals(index, storage.latestIndex())
                        assertEquals(target.environmentId, repo.getEntry(id).environmentId)
                        assertEquals(listOf(target.environmentId to target.cwd), repo.listSessionGroups().map { it.environmentId to it.cwd })
                        assertSame(owner, repo.open(id))
                        assertSame(childOwner, repo.openAgent(child.agentId))
                        assertEquals(child, repo.getAgentRecord(child.agentId))
                        assertEquals(
                            target.copy(cwd = "/child"),
                            assertIs<PostgresAgentStorage>(childOwner.storage).getWorkspace(),
                        )
                        withTimeout(5_000) { oldChanged.await(); newChanged.await() }
                    }
                }
            }
        }
    }

    test("catalog writes explicitly invalidate only affected groups after commit") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    assertEquals(0L, repo.sessionGroupsNonce.first())
                    val id = repo.create(TestDaemonId)
                    assertEquals(listOf(TestDaemonId to null), repo.listSessionGroups().map { it.environmentId to it.cwd })
                    val storage = repo.open(id).storage
                    val first = settings("original").copy(cwd = "/first")
                    storage.commit(listOf(first), Instant.fromEpochSeconds(1))
                    assertEquals(listOf("/first"), repo.listSessionGroups().map { it.cwd })
                    val firstNonce = repo.sessionGroupNonce("/first", TestDaemonId).first()
                    val second = first.copy(name = "renamed", cwd = "/second")
                    storage.commit(listOf(second), Instant.fromEpochSeconds(1, 1_000))
                    assertTrue(repo.sessionGroupsNonce.first() > firstNonce)
                    assertEquals(listOf("/second"), repo.listSessionGroups().map { it.cwd })
                    val page = repo.listSessionsInGroup("/second", false, 5, TestDaemonId)
                    assertEquals(listOf(id), page.entries.map { it.rootAgentId })

                    val beforeChild = repo.sessionGroupsNonce.first()
                    val child = repo.createChild(id)
                    repo.openAgent(child.agentId)!!.storage.commit(
                        listOf(settings("child").copy(cwd = "/child")),
                        Instant.fromEpochSeconds(2),
                    )
                    assertEquals(beforeChild, repo.sessionGroupsNonce.first())
                    assertEquals(listOf("/second"), repo.listSessionGroups().map { it.cwd })

                    storage.revert(2)
                    assertEquals(beforeChild, repo.sessionGroupsNonce.first(), "No-op revert must not invalidate groups.")
                    storage.revert(1)
                    assertEquals(listOf("/first"), repo.listSessionGroups().map { it.cwd })
                    val sourceBeforeFork = repo.sessionGroupsNonce.first()
                    val fork = checkNotNull(
                        repo.createAgentFork(id, expectedOwner = repo.openSessions.value[id], untilExclusive = null),
                    ).rootAgentId
                    assertTrue(repo.sessionGroupsNonce.first() > sourceBeforeFork)
                    assertEquals(2, repo.listSessionsInGroup("/first", false, 5, TestDaemonId).entries.size)
                    repo.getEntry(fork).archive()
                    repo.getEntry(id).archive()
                    val archived = repo.sessionGroupsNonce.first()
                    repo.getEntry(id).archive()
                    assertEquals(archived, repo.sessionGroupsNonce.first(), "No-op archive must not invalidate groups.")
                    assertTrue(repo.listSessionsInGroup("/first", false, 5, TestDaemonId).entries.isEmpty())
                    assertEquals(2, repo.listSessionsInGroup("/first", true, 5, TestDaemonId).entries.size)
                    repo.getEntry(id).unarchive()
                    assertEquals(listOf(id), repo.listSessionsInGroup("/first", false, 5, TestDaemonId).entries.map { it.rootAgentId })
                    repo.delete(fork)
                    repo.delete(id)
                    assertTrue(repo.listSessionGroups().isEmpty())
                    assertTrue(repo.listSessionsInGroup("/first", true, 5, TestDaemonId).entries.isEmpty())
                }
            }
        }
    }

    test("PostgreSQL catalog, fork, revert, archive, and persistence across reopen") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repository ->
                    assertTrue(repository.listEntries().isEmpty())
                    val first = repository.create(TestDaemonId)
                    assertEquals(AgentId(1), first)
                    val firstEntry = repository.getEntry(first)
                    assertNull(firstEntry.name)
                    assertEquals(first, firstEntry.rootAgentId)
                    val session = repository.open(first)
                    assertEquals(firstEntry.rootAgentId, session.storage.agentId)
                    assertEquals(firstEntry.rootAgentId, session.runtime.agentId)
                    assertSame(session, repository.open(first))
                    session.runtime.modify { it.initialize(settings("original")) }
                    val created = repository.getEntry(first).createdAt
                    assertNotNull(created)
                    val appendedIndex = session.storage.commit(
                        listOf(settings("new")),
                        Instant.fromEpochSeconds(123, 456_000),
                    )
                    assertEquals(1, appendedIndex)
                    val observable = session.storage
                    assertEquals(1, observable.latestIndexFlow.value)
                    val nonce = observable.cacheNonce.value
                    val second = checkNotNull(
                        repository.createAgentFork(first, expectedOwner = session, untilExclusive = null),
                    ).rootAgentId
                    assertEquals(AgentId(2), second)
                    val fork = repository.open(second)
                    assertNotEquals(session.storage.agentId, fork.storage.agentId)
                    assertEquals("new", repository.getEntry(second).name)
                    fork.storage.revert(1)
                    assertEquals("original", repository.getEntry(second).name)
                    assertEquals(created, repository.getEntry(second).lastActivityAt)
                    session.storage.revert(1)
                    assertNotEquals(nonce, observable.cacheNonce.value)
                    assertEquals(0, observable.latestIndexFlow.value)
                    session.runtime.steer(listOf(StableUserMessage(listOf(ContentItem.InputText("steered")))))
                    assertEquals(
                        listOf(StableUserMessage(listOf(ContentItem.InputText("steered")))),
                        session.runtime.consumeSteer(),
                    )
                    repository.getEntry(first).archive()
                    assertEquals(listOf(second), repository.listEntries(false).map { it.rootAgentId })
                    assertEquals(listOf(first, second), repository.listEntries(true).map { it.rootAgentId })
                    repository.getEntry(first).unarchive()
                    repository.closeAndJoin()

                    PostgresKodexSessionRepository(db, dependencies).use { reopened ->
                        assertEquals(listOf(first, second), reopened.listEntries(true).map { it.rootAgentId })
                        assertEquals("original", reopened.getEntry(first).name)
                        assertEquals(created, reopened.getEntry(second).createdAt)
                        assertEquals("original", reopened.open(second).storage.getSettingsAt(0).name)
                        reopened.delete(first)
                        assertEquals(listOf(second), reopened.listEntries(true).map { it.rootAgentId })
                        val third = reopened.create(TestDaemonId)
                        assertEquals(AgentId(3), third)
                        assertEquals(-1, reopened.open(third).storage.latestIndex())
                    }
                }
            }
        }
    }

    test("rollback leaves cache flows and catalog untouched") {
        pgFixture { db ->
            db.transaction {
                AgentsTable.insert {
                    it[agentId] = 0
                    it[rootAgentId] = 0
                }
                SessionsTable.insert {
                    it[kind] = BuiltInKind
                    it[rootAgentId] = 0
                    it[environmentId] = TestDaemonId
                }
            }
            testKodexAgentDependencies().use { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repository ->
                    val session = repository.open(AgentId(0))
                    val observable = session.storage
                    val nonce = observable.cacheNonce.value

                    db.transaction {
                        exec(
                            """
                            CREATE FUNCTION reject_init_fn() RETURNS trigger LANGUAGE plpgsql AS $$
                            BEGIN
                                IF NEW.type = 'llm_request_meta_initialization' AND NEW.commit_index = 0 THEN
                                    RAISE EXCEPTION 'injected';
                                END IF;
                                RETURN NEW;
                            END;
                            $$
                            """.trimIndent(),
                        )
                        exec("CREATE TRIGGER reject_init BEFORE INSERT ON agent_commits FOR EACH ROW EXECUTE FUNCTION reject_init_fn()")
                    }
                    assertFailsWith<PostgresFailure> { session.runtime.modify { it.initialize(settings("failed")) } }
                    assertEquals(-1, observable.latestIndexFlow.value)
                    assertEquals(nonce, observable.cacheNonce.value)
                    assertEquals(-1, session.storage.latestIndex())
                    assertNull(repository.getEntry(AgentId(0)).name)
                    db.transaction { exec("DROP TRIGGER reject_init ON agent_commits") }

                    session.runtime.modify { it.initialize(settings("committed")) }
                    assertEquals(0, observable.latestIndexFlow.value)

                    db.transaction {
                        exec(
                            """
                            CREATE FUNCTION reject_catalog_fn() RETURNS trigger LANGUAGE plpgsql AS $$
                            BEGIN
                                RAISE EXCEPTION 'injected catalog failure';
                            END;
                            $$
                            """.trimIndent(),
                        )
                        exec("CREATE TRIGGER reject_catalog BEFORE UPDATE ON sessions FOR EACH ROW EXECUTE FUNCTION reject_catalog_fn()")
                    }
                    fun readCatalogSnapshot() = db.transaction {
                        SessionCatalogViewTable.selectAll().map { row ->
                            listOf(
                                row[SessionCatalogViewTable.rootAgentId],
                                row[SessionCatalogViewTable.environmentId],
                                row[SessionCatalogViewTable.name],
                                row[SessionCatalogViewTable.cwd],
                                row[SessionCatalogViewTable.createdAt],
                                row[SessionCatalogViewTable.updatedAt],
                            )
                        }
                    }
                    val originalCatalog = readCatalogSnapshot()
                    val message = StableUserMessage(listOf(ContentItem.InputText("batch fixture")))
                    val renamed = settings("catalog batch").copy(cwd = "/batch/cwd")
                    val timestamp = Instant.fromEpochSeconds(123)
                    assertFailsWith<PostgresFailure> { session.storage.commit(listOf(renamed, message), timestamp) }
                    assertEquals(0, session.storage.latestIndex())
                    assertEquals(0, observable.latestIndexFlow.value)
                    assertNull(session.storage.getCommitAtOrBefore(Int.MAX_VALUE, AgentCommitType.IndexTypes))
                    assertEquals(originalCatalog, readCatalogSnapshot())
                    db.transaction { exec("DROP TRIGGER reject_catalog ON sessions") }

                    assertEquals(1, session.storage.commit(listOf(renamed, message), timestamp))
                    assertEquals("catalog batch", repository.getEntry(AgentId(0)).name)
                    session.storage.revert(1)
                    assertEquals(originalCatalog, readCatalogSnapshot())
                }
            }
        }
    }

    test("fork inside runtime modify and concurrent repository writes succeed cleanly") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repository ->
                    val sourceId = repository.create(TestDaemonId)
                    val source = repository.open(sourceId)
                    source.runtime.modify { it.initialize(settings("source")) }
                    var targetId: AgentId? = null
                    source.runtime.modify {
                        val forked = checkNotNull(
                            repository.createAgentFork(sourceId, expectedOwner = source, untilExclusive = null),
                        ).rootAgentId
                        targetId = forked
                        repository.open(forked).runtime.modify { target -> target.revert(1) }
                    }
                    val resolvedTargetId = checkNotNull(targetId)
                    assertEquals("source", repository.getEntry(resolvedTargetId).name)
                    val ids = coroutineScope { (0 until 8).map { async { repository.create(TestDaemonId) } }.awaitAll() }
                    assertEquals(8, ids.distinct().size)
                    coroutineScope {
                        ids.map { id ->
                            async {
                                repository.open(id).runtime.modify { it.initialize(settings("session-$id")) }
                            }
                        }.awaitAll()
                    }
                    assertEquals(10, repository.listEntries().size)
                    repository.delete(resolvedTargetId)
                }
            }
        }
    }

    test("scope cancellation closes storage owners cleanly") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                val owner = SupervisorJob()
                val scope = CoroutineScope(coroutineContext + owner)
                val repository = scope.PostgresKodexSessionRepository(db, dependencies)
                val index = repository.create(TestDaemonId)
                val session = repository.open(index)
                session.runtime.modify { it.initialize(settings("closed")) }
                owner.cancelAndJoin()
                assertFalse(session.coroutineContext[Job]!!.isActive)
                assertFailsWith<IllegalStateException> { session.storage.latestIndex() }
                assertFailsWith<IllegalStateException> { repository.listEntries() }
            }
        }
    }

    test("idle TTL eviction drains session without self-deadlocking and allows clean reopen") {
        withContext(Dispatchers.Default) {
            pgFixture { db ->
                testKodexAgentDependencies().use { dependencies ->
                    val repository = PostgresKodexSessionRepository(
                        database = db,
                        dependencies = dependencies,
                        // Leave enough time for the initial PG write under a parallel build.
                        sessionTtl = 500.milliseconds,
                    )
                    try {
                        val agentId = repository.create(TestDaemonId)
                        val first = repository.open(agentId)
                        first.runtime.modify { it.initialize(settings("ttl-pg")) }
                        assertTrue(agentId in repository.openSessions.value)
                        withTimeout(5000.milliseconds) {
                            while (agentId in repository.openSessions.value) {
                                delay(10.milliseconds)
                            }
                            first.coroutineContext[Job]?.join()
                        }
                        assertFalse(first.coroutineContext[Job]?.isActive ?: true)
                        val reopened = repository.open(agentId)
                        assertNotSame(first, reopened)
                        assertEquals("ttl-pg", reopened.storage.getSettingsAt(0).name)
                    } finally {
                        repository.closeAndJoin()
                    }
                }
            }
        }
    }

    test("create persists environmentId and resolves getSessionEnvironmentId across subagents and forks") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    val boundRoot = repo.create(environmentId = "env-macbook-arm64")
                    repo.open(boundRoot).runtime.modify { it.initialize(settings("remote-root")) }

                    assertEquals("env-macbook-arm64", repo.getSessionEnvironmentId(boundRoot))
                    assertEquals("env-macbook-arm64", repo.getEntry(boundRoot).environmentId)

                    val child = repo.createChild(boundRoot)
                    repo.openAgent(child.agentId)!!.runtime.modify { it.initialize(settings("remote-child")) }
                    assertEquals("env-macbook-arm64", repo.getSessionEnvironmentId(child.agentId))

                    val forkedRoot = checkNotNull(
                        repo.createAgentFork(boundRoot, expectedOwner = repo.openSessions.value[boundRoot], untilExclusive = null),
                    ).rootAgentId
                    assertEquals("env-macbook-arm64", repo.getSessionEnvironmentId(forkedRoot))
                    assertEquals("env-macbook-arm64", repo.getEntry(forkedRoot).environmentId)
                }
            }
        }
    }

    test("identical cwd on distinct environments produces separate StoredSessionGroup rows and isolated pages") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    val sharedPath = "/workspace/repo"
                    val rootEnvA = repo.create(environmentId = "env-a")
                    repo.open(rootEnvA).runtime.modify { it.initialize(settings("alpha").copy(cwd = sharedPath)) }

                    val rootEnvB = repo.create(environmentId = "env-b")
                    repo.open(rootEnvB).runtime.modify { it.initialize(settings("beta").copy(cwd = sharedPath)) }

                    val groups = repo.listSessionGroups()
                    assertEquals(2, groups.size)
                    assertEquals(
                        setOf("env-a" to "/workspace/repo", "env-b" to "/workspace/repo"),
                        groups.map { it.environmentId to it.cwd }.toSet(),
                    )

                    val pageA = repo.listSessionsInGroup("/workspace/repo", includeArchived = true, limit = 10, environmentId = "env-a")
                    val pageB = repo.listSessionsInGroup("/workspace/repo", includeArchived = true, limit = 10, environmentId = "env-b")
                    val pageOther = repo.listSessionsInGroup("/workspace/repo", includeArchived = true, limit = 10, environmentId = TestDaemonId)

                    assertEquals(listOf(rootEnvA), pageA.entries.map { it.rootAgentId })
                    assertEquals(listOf(rootEnvB), pageB.entries.map { it.rootAgentId })
                    assertTrue(pageOther.entries.isEmpty())
                    assertEquals(0, pageOther.hiddenCount)
                }
            }
        }
    }

    test("createAgentFork syncs pending_ask_user_deliveries and agent_await_deadlines projections across startup reload") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                val q1 = RequestUserInputArgs(
                    questions = listOf(RequestUserInputQuestion(id = "q1", header = "H1", question = "Fork ok?")),
                )
                val resp1 = RequestUserInputResponse(answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
                val deadlineAt = Instant.parse("2026-12-01T15:00:00Z")

                var sourceId = AgentId(0)
                var agentForkId = AgentId(0)

                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    sourceId = repo.create(TestDaemonId)
                    val sourceSession = repo.open(sourceId)
                    val storage = sourceSession.storage
                    storage.initialize(settings("fork-source"))

                    val ask1 = storage.createAskUser(q1, Instant.fromEpochSeconds(10))
                    val answered1 = ask1.copy(answer = AskUserAnswer(resp1, Instant.fromEpochSeconds(11)))
                    storage.commit(AskUserSnapshot(listOf(answered1)), Instant.fromEpochSeconds(11))
                    storage.commit(
                        UnstableSnapshot(
                            listOf(
                                PendingAwait(
                                    callId = "src-await",
                                    arguments = AwaitEventArguments(
                                        listOf(AwaitEventInput.Timeout(60_000L)),
                                        name = "wait",
                                    ),
                                    timeoutAt = deadlineAt,
                                    armedForAgentId = sourceId,
                                ),
                            ),
                        ),
                        Instant.fromEpochSeconds(12),
                    )

                    assertEquals(deadlineAt, repo.pendingAwaitDeadlines.value[sourceId]?.timeoutAt)

                    agentForkId = checkNotNull(
                        repo.createAgentFork(sourceId, expectedOwner = sourceSession, untilExclusive = null),
                    ).rootAgentId

                    // Forked agents do NOT inherit armed deadlines!
                    assertNull(repo.pendingAwaitDeadlines.value[agentForkId])
                }

                // Reopen a brand-new repository from PG: queryAwaitDeadlines() reads projection directly.
                PostgresKodexSessionRepository(db, dependencies).use { reopened ->
                    assertEquals(setOf(sourceId), reopened.pendingAwaitDeadlines.value.keys)
                    assertEquals(deadlineAt, reopened.pendingAwaitDeadlines.value.getValue(sourceId).timeoutAt)
                }
            }
        }
    }

    test("root manually_renamed flag persists across reopen and stays root-scoped") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                var rootId = AgentId(0)
                var childId = AgentId(0)
                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    rootId = repo.create(TestDaemonId)
                    childId = repo.createChild(rootId).agentId
                    assertEquals(false, repo.isManuallyRenamed(rootId))
                    assertEquals(false, repo.isManuallyRenamed(childId))
                    repo.markManuallyRenamed(childId)
                    assertEquals(false, repo.isManuallyRenamed(rootId))
                    repo.markManuallyRenamed(rootId)
                    assertEquals(true, repo.isManuallyRenamed(rootId))
                }
                PostgresKodexSessionRepository(db, dependencies).use { reopened ->
                    assertEquals(true, reopened.isManuallyRenamed(rootId))
                    assertEquals(false, reopened.isManuallyRenamed(childId))
                }
            }
        }
    }
}
