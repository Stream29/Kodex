@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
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
import io.github.stream29.kodex.agentstorage.contract.UndeliveredAskUserAnswer
import io.github.stream29.kodex.agentstorage.contract.ext.createAskUser
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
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
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import kotlinx.coroutines.CoroutineScope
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
    test("catalog writes explicitly invalidate only affected groups after commit") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                PostgresKodexSessionRepository(db, dependencies, InMemoryMqBroker()).use { repo ->
                    assertEquals(0L, repo.sessionGroupsNonce.first())
                    val id = repo.create()
                    assertEquals(listOf(null), repo.listSessionGroups().map { it.cwd })
                    val storage = repo.open(id).storage
                    val first = settings("original").copy(cwd = Path("/first"))
                    storage.commit(listOf(first), Instant.fromEpochSeconds(1))
                    assertEquals(listOf("/first"), repo.listSessionGroups().map { it.cwd })
                    val firstNonce = repo.sessionGroupNonce("/first").first()
                    val second = first.copy(name = "renamed", cwd = Path("/second"))
                    storage.commit(listOf(second), Instant.fromEpochSeconds(1, 1_000))
                    assertTrue(repo.sessionGroupsNonce.first() > firstNonce)
                    assertEquals(listOf("/second"), repo.listSessionGroups().map { it.cwd })
                    val page = repo.listSessionsInGroup("/second", false, 5)
                    assertEquals(listOf(id), page.entries.map { it.rootAgentId })

                    val beforeChild = repo.sessionGroupsNonce.first()
                    val child = repo.createChild(id)
                    repo.openAgent(child.agentId)!!.storage.commit(
                        listOf(settings("child").copy(cwd = Path("/child"))),
                        Instant.fromEpochSeconds(2),
                    )
                    assertEquals(beforeChild, repo.sessionGroupsNonce.first())
                    assertEquals(listOf("/second"), repo.listSessionGroups().map { it.cwd })

                    storage.revert(2)
                    assertEquals(beforeChild, repo.sessionGroupsNonce.first(), "No-op revert must not invalidate groups.")
                    storage.revert(1)
                    assertEquals(listOf("/first"), repo.listSessionGroups().map { it.cwd })
                    val sourceBeforeFork = repo.listSessionGroups().single().groupNonce
                    val fork = repo.createFork(id)
                    assertTrue(repo.listSessionGroups().single().groupNonce > sourceBeforeFork)
                    assertEquals(2, repo.listSessionsInGroup("/first", false, 5).entries.size)
                    repo.getEntry(fork).archive()
                    repo.getEntry(id).archive()
                    val archived = repo.sessionGroupsNonce.first()
                    repo.getEntry(id).archive()
                    assertEquals(archived, repo.sessionGroupsNonce.first(), "No-op archive must not invalidate groups.")
                    assertTrue(repo.listSessionsInGroup("/first", false, 5).entries.isEmpty())
                    assertEquals(2, repo.listSessionsInGroup("/first", true, 5).entries.size)
                    repo.getEntry(id).unarchive()
                    assertEquals(listOf(id), repo.listSessionsInGroup("/first", false, 5).entries.map { it.rootAgentId })
                    repo.delete(fork)
                    repo.delete(id)
                    assertTrue(repo.listSessionGroups().isEmpty())
                    assertEquals(0L, repo.listSessionsInGroup("/first", true, 5).groupNonce)
                }
            }
        }
    }

    test("PostgreSQL catalog, fork, revert, archive, and persistence across reopen") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                PostgresKodexSessionRepository(db, dependencies, InMemoryMqBroker()).use { repository ->
                    assertTrue(repository.entries.value.isEmpty())
                    val first = repository.create()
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
                    val second = repository.createFork(first)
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
                    assertEquals(listOf(first, second), repository.list())
                    repository.getEntry(first).unarchive()
                    repository.closeAndJoin()

                    PostgresKodexSessionRepository(db, dependencies, InMemoryMqBroker()).use { reopened ->
                        assertEquals(listOf(first, second), reopened.list())
                        assertEquals("original", reopened.getEntry(first).name)
                        assertEquals(created, reopened.getEntry(second).createdAt)
                        assertEquals("original", reopened.open(second).storage.getSettingsAt(0).name)
                        reopened.delete(first)
                        assertEquals(listOf(second), reopened.entries.value)
                        val third = reopened.create()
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
                SessionCatalogViewTable.insert {
                    it[rootAgentId] = 0
                }
            }
            testKodexAgentDependencies().use { dependencies ->
                PostgresKodexSessionRepository(db, dependencies, InMemoryMqBroker()).use { repository ->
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
                        exec("CREATE TRIGGER reject_catalog BEFORE UPDATE ON session_catalog_view FOR EACH ROW EXECUTE FUNCTION reject_catalog_fn()")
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
                    val renamed = settings("catalog batch").copy(cwd = Path("/batch/cwd"))
                    val timestamp = Instant.fromEpochSeconds(123)
                    assertFailsWith<PostgresFailure> { session.storage.commit(listOf(renamed, message), timestamp) }
                    assertEquals(0, session.storage.latestIndex())
                    assertEquals(0, observable.latestIndexFlow.value)
                    assertNull(session.storage.getCommitAtOrBefore(Int.MAX_VALUE, AgentCommitType.IndexTypes))
                    assertEquals(originalCatalog, readCatalogSnapshot())
                    db.transaction { exec("DROP TRIGGER reject_catalog ON session_catalog_view") }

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
                PostgresKodexSessionRepository(db, dependencies, InMemoryMqBroker()).use { repository ->
                    val sourceId = repository.create()
                    val source = repository.open(sourceId)
                    source.runtime.modify { it.initialize(settings("source")) }
                    var targetId: AgentId? = null
                    source.runtime.modify {
                        val forked = repository.createFork(sourceId)
                        targetId = forked
                        repository.open(forked).runtime.modify { target -> target.revert(1) }
                    }
                    val resolvedTargetId = checkNotNull(targetId)
                    assertEquals("source", repository.getEntry(resolvedTargetId).name)
                    val ids = coroutineScope { (0 until 8).map { async { repository.create() } }.awaitAll() }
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
                val repository = scope.PostgresKodexSessionRepository(db, dependencies, InMemoryMqBroker())
                val index = repository.create()
                val session = repository.open(index)
                session.runtime.modify { it.initialize(settings("closed")) }
                owner.cancelAndJoin()
                assertFalse(session.coroutineContext[Job]!!.isActive)
                assertFailsWith<IllegalStateException> { session.storage.latestIndex() }
                assertFailsWith<IllegalStateException> { repository.list() }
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
                        broker = InMemoryMqBroker(),
                        sessionTtl = 40.milliseconds,
                    )
                    try {
                        val agentId = repository.create()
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

    test("listUndeliveredAskUserAnswers scans only agents with ask_user_snapshot and respects delivery, revert, and limit") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                PostgresKodexSessionRepository(db, dependencies, InMemoryMqBroker()).use { repo ->
                    // Agent 1 (root): no ask_user commits at all.
                    val idleRoot = repo.create()
                    repo.open(idleRoot).storage.initialize(settings("idle"))

                    // Agent 2 (root): one answered + one unanswered.
                    val rootA = repo.create()
                    val storageA = repo.open(rootA).storage
                    storageA.initialize(settings("root-a"))

                    // Agent 3 (root): only unanswered.
                    val rootB = repo.create()
                    val storageB = repo.open(rootB).storage
                    storageB.initialize(settings("root-b"))

                    // Agent 4 (child of rootA): two answered, one already delivered.
                    val childId = repo.createChild(rootA).agentId
                    val storageChild = repo.openAgent(childId)!!.storage
                    storageChild.initialize(settings("child-a"))

                    val q1 = RequestUserInputArgs(
                        questions = listOf(RequestUserInputQuestion(id = "q1", header = "Q1", question = "Continue?")),
                    )
                    val q2 = RequestUserInputArgs(
                        questions = listOf(RequestUserInputQuestion(id = "q2", header = "Q2", question = "Confirm?")),
                    )
                    val resp1 = RequestUserInputResponse(answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
                    val resp2 = RequestUserInputResponse(answers = mapOf("q2" to RequestUserInputAnswer(listOf("done"))))

                    val askA1 = storageA.createAskUser(q1, Instant.fromEpochSeconds(10))
                    val askA2 = storageA.createAskUser(q2, Instant.fromEpochSeconds(11))
                    val answeredA1 = askA1.copy(answer = AskUserAnswer(resp1, Instant.fromEpochSeconds(12)))
                    storageA.commit(AskUserSnapshot(listOf(answeredA1, askA2)), Instant.fromEpochSeconds(12))

                    storageB.createAskUser(q1, Instant.fromEpochSeconds(13))

                    val askC1 = storageChild.createAskUser(q1, Instant.fromEpochSeconds(14))
                    val askC2 = storageChild.createAskUser(q2, Instant.fromEpochSeconds(15))
                    val answeredC1 = askC1.copy(answer = AskUserAnswer(resp1, Instant.fromEpochSeconds(16)))
                    val answeredC2 = askC2.copy(answer = AskUserAnswer(resp2, Instant.fromEpochSeconds(17)))
                    storageChild.commit(AskUserSnapshot(listOf(answeredC1, answeredC2)), Instant.fromEpochSeconds(17))
                    // Deliver askC1, leaving askC2 undelivered.
                    val evC1Idx = storageChild.commit(
                        StableAskUserEvent(askC1.askId, q1, resp1),
                        Instant.fromEpochSeconds(18),
                    )

                    val expected = listOf(
                        UndeliveredAskUserAnswer(rootA, answeredA1),
                        UndeliveredAskUserAnswer(childId, answeredC2),
                    )
                    assertEquals(expected, repo.listUndeliveredAskUserAnswers())
                    assertEquals(listOf(UndeliveredAskUserAnswer(rootA, answeredA1)), repo.listUndeliveredAskUserAnswers(limit = 1))
                    assertEquals(emptyList(), repo.listUndeliveredAskUserAnswers(limit = 0))

                    // Deliver askA1 -> only askC2 remains.
                    storageA.commit(StableAskUserEvent(askA1.askId, q1, resp1), Instant.fromEpochSeconds(19))
                    assertEquals(
                        listOf(UndeliveredAskUserAnswer(childId, answeredC2)),
                        repo.listUndeliveredAskUserAnswers(),
                    )

                    // Revert child back before evC1Idx -> both askC1 and askC2 appear in snapshot order.
                    storageChild.revert(evC1Idx)
                    assertEquals(
                        listOf(
                            UndeliveredAskUserAnswer(childId, answeredC1),
                            UndeliveredAskUserAnswer(childId, answeredC2),
                        ),
                        repo.listUndeliveredAskUserAnswers(),
                    )
                }
            }
        }
    }

    test("create persists environmentId and resolves getSessionEnvironmentId across subagents and forks") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                PostgresKodexSessionRepository(db, dependencies, InMemoryMqBroker()).use { repo ->
                    val boundRoot = repo.create(environmentId = "env-macbook-arm64")
                    repo.open(boundRoot).runtime.modify { it.initialize(settings("remote-root")) }

                    assertEquals("env-macbook-arm64", repo.getSessionEnvironmentId(boundRoot))
                    assertEquals("env-macbook-arm64", repo.getEntry(boundRoot).environmentId)

                    val child = repo.createChild(boundRoot)
                    repo.openAgent(child.agentId)!!.runtime.modify { it.initialize(settings("remote-child")) }
                    assertEquals("env-macbook-arm64", repo.getSessionEnvironmentId(child.agentId))

                    val forkedRoot = repo.createFork(boundRoot)
                    assertEquals("env-macbook-arm64", repo.getSessionEnvironmentId(forkedRoot))
                    assertEquals("env-macbook-arm64", repo.getEntry(forkedRoot).environmentId)
                }
            }
        }
    }

    test("identical cwd on distinct environments produces separate StoredSessionGroup rows and isolated pages") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                PostgresKodexSessionRepository(db, dependencies, InMemoryMqBroker()).use { repo ->
                    val sharedPath = kotlinx.io.files.Path("/workspace/repo")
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
                    val pageLocal = repo.listSessionsInGroup("/workspace/repo", includeArchived = true, limit = 10, environmentId = "local")

                    assertEquals(listOf(rootEnvA), pageA.entries.map { it.rootAgentId })
                    assertEquals(listOf(rootEnvB), pageB.entries.map { it.rootAgentId })
                    assertTrue(pageLocal.entries.isEmpty())
                    assertEquals(0L, pageLocal.groupNonce)
                }
            }
        }
    }

    test("createFork and createAgentFork sync pending_ask_user_deliveries and agent_await_deadlines projections across startup reload") {
        pgFixture { db ->
            testKodexAgentDependencies().use { dependencies ->
                val q1 = RequestUserInputArgs(
                    questions = listOf(RequestUserInputQuestion(id = "q1", header = "H1", question = "Fork ok?")),
                )
                val resp1 = RequestUserInputResponse(answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
                val deadlineAt = Instant.parse("2026-12-01T15:00:00Z")

                var sourceId = AgentId(0)
                var forkedRootId = AgentId(0)
                var agentForkId = AgentId(0)

                PostgresKodexSessionRepository(db, dependencies, InMemoryMqBroker()).use { repo ->
                    sourceId = repo.create()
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

                    forkedRootId = repo.createFork(sourceId)
                    agentForkId = checkNotNull(
                        repo.createAgentFork(sourceId, expectedOwner = sourceSession, untilExclusive = null),
                    ).rootAgentId

                    // Forked agents copy undelivered ask_user answers independently, while NOT inheriting armed deadlines!
                    assertNull(repo.pendingAwaitDeadlines.value[forkedRootId])
                    assertNull(repo.pendingAwaitDeadlines.value[agentForkId])
                    assertEquals(
                        listOf(
                            UndeliveredAskUserAnswer(sourceId, answered1),
                            UndeliveredAskUserAnswer(forkedRootId, answered1),
                            UndeliveredAskUserAnswer(agentForkId, answered1),
                        ),
                        repo.listUndeliveredAskUserAnswers(),
                    )
                }

                // Reopen a brand-new repository from PG: queryAwaitDeadlines() & listUndeliveredAskUserAnswers() read projections directly.
                PostgresKodexSessionRepository(db, dependencies, InMemoryMqBroker()).use { reopened ->
                    assertEquals(setOf(sourceId), reopened.pendingAwaitDeadlines.value.keys)
                    assertEquals(deadlineAt, reopened.pendingAwaitDeadlines.value.getValue(sourceId).timeoutAt)
                    assertEquals(
                        setOf(sourceId, forkedRootId, agentForkId),
                        reopened.listUndeliveredAskUserAnswers().map { it.agentId }.toSet(),
                    )
                }
            }
        }
    }
}
