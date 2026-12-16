@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.coroutines.FlowPreview::class)

package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.InteractiveControlAdmissionResult
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.use
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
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

private val Provider = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test"))
private fun settings(name: String, cwd: AgentCwd = AgentCwd(TestDaemonId, ".")) =
    KodexAgentSettings(cwd, name, AgentRunnerSettings.fresh(Provider))

private suspend fun PostgresKodexSessionRepository.createFixture(env: String = TestDaemonId) = create(AgentCwd(env, "."), Provider)

internal suspend fun withPgDependencies(
    client: OpenAiClient = mockOpenAiClient(),
    block: suspend (KodexAgentDependencies) -> Unit,
) {
    InMemoryTurnStore().use { turnStore ->
        testKodexAgentDependencies(client, turnStore = turnStore).use { block(it) }
    }
}

private suspend fun PostgresKodexSessionRepository.fixtureStorage(id: AgentId): PostgresAgentStorage =
    checkNotNull(openAgentStorage(id) {})

private suspend fun PostgresAgentStorage.appendFixture(timestamp: Instant, vararg commits: AgentCommit): Int {
    val at = currentMainTrackFrontier()
    return commitIfAt(at.revertClock, at.turnClock, at.mainTrackIndex, commits.toList(), timestamp)
}

private suspend fun PostgresAgentStorage.revertThrough(index: Int) {
    val at = currentMainTrackFrontier()
    revertTo(at.revertClock, at.turnClock, index)
}

private suspend fun PostgresKodexSessionRepository.runControl(session: KodexAgentSession, control: TurnControl) {
    assertEquals(ControlAdmission.Accepted, turnStore.enqueueControl(session.runtime.agentId, control))
    session.runtime.drainControls()
}

private suspend fun PostgresKodexSessionRepository.revertSession(session: KodexAgentSession, untilExclusive: Int) {
    val head = session.storage.currentHead()
    runControl(
        session,
        TurnControl.Revert("revert:${head.revertClock.value}:$untilExclusive", head.revertClock, untilExclusive),
    )
    assertNotEquals(head.revertClock, session.storage.currentHead().revertClock)
}

private suspend fun Flow<Long>.nextCatalogChangeAfter(
    timeoutMs: Long = 5_000,
    write: suspend () -> Unit,
): Long? = coroutineScope {
    // Nonces are subscription-local; observe the baseline and change on the same collection.
    val changes = produceIn(this)
    try {
        withTimeout(5_000) { changes.receive() }
        write()
        withTimeoutOrNull(timeoutMs) { changes.receive() }
    } finally {
        changes.cancel()
    }
}

private suspend fun KodexAgentStorage.armedAwait(): PendingAwait? =
    getUnstableAtOrNull(latestIndex()).orEmpty().filterIsInstance<PendingAwait>()
        .firstOrNull { it.armedForAgentId != null }

private suspend fun PostgresDatabase.pgFixture(block: suspend CoroutineScope.(PostgresDatabase) -> Unit) {
    val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
    try {
        scope.block(this)
    } finally {
        scope.coroutineContext[Job]?.cancelAndJoin()
    }
}

private suspend fun SessionTestDatabase.pgFixture(block: suspend CoroutineScope.(PostgresDatabase) -> Unit) {
    withCleanAgentData { it.pgFixture(block) }
}

private suspend fun isolatedPgFixture(block: suspend CoroutineScope.(PostgresDatabase) -> Unit) {
    withIsolatedSessionPostgres { it.pgFixture(block) }
}

val postgresRepositoryTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val shared = testFixture { openSessionTestDatabase() } closeWith { close() }

    test("Agent snapshot reads metadata and history on one repeatable read read only connection") {
        withIsolatedSessionPostgres(maxPoolSize = 1) { db ->
            db.pgFixture {
                withPgDependencies { dependencies ->
                    PostgresKodexSessionRepository(db, dependencies).use { repo ->
                        val root = repo.createFixture()
                        val writer = repo.fixtureStorage(root)
                        assertEquals(-1, repo.withAgentReadSnapshot(root) { storage.latestIndex() })
                        assertNull(repo.withAgentReadSnapshot(AgentId(root.value + 1)) { Unit })
                        writer.initialize(settings("initial"))
                        val message = writer.appendMessageCommit("one")
                        val expected = writer.currentHead()
                        val escaped = assertNotNull(repo.withAgentReadSnapshot(root) {
                            val tx = TransactionManager.current()
                            val pid = tx.exec(
                                "SELECT pg_backend_pid(), current_setting('transaction_isolation'), current_setting('transaction_read_only')",
                            ) { rows ->
                                assertTrue(rows.next())
                                assertEquals("repeatable read", rows.getString(2))
                                assertEquals("on", rows.getString(3))
                                rows.getInt(1)
                            }
                            assertEquals(expected, storage.currentHead())
                            assertEquals(message, storage.getLastCommitsIn(0..expected.headIndex, limit = 1).single())
                            assertEquals(1, storage.summarizeWorkIntervals(listOf(WorkIntervalRange(0, expected.headIndex))).single().messageCommitCount)
                            assertEquals(message.createdAt, readNeighborhood(root, false, emptySet())?.selected?.updatedAt)
                            assertEquals(pid, TransactionManager.current().exec("SELECT pg_backend_pid()") { it.next(); it.getInt(1) })
                            coroutineScope {
                                async { assertFailsWith<IllegalStateException> { storage.currentHead() } }.await()
                            }
                            storage
                        })
                        assertFailsWith<IllegalStateException> { escaped.currentHead() }
                        assertTrue(repo.openSessions.value.isEmpty())
                        assertEquals(expected, writer.currentHead())
                    }
                }
            }
        }
    }

    test("concurrent revert and replacement leave the snapshot head, rows and selected activity on the old generation") {
        shared().pgFixture { db ->
            withPgDependencies { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    val root = repo.createFixture()
                    val writer = repo.fixtureStorage(root)
                    writer.initialize(settings("initial"))
                    val before = writer.appendMessageCommit("before", Instant.fromEpochSeconds(10))
                    val old = writer.currentHead()
                    withTimeout(10_000) {
                        val captured = CompletableDeferred<Unit>()
                        val replacement = async(Dispatchers.Default) {
                            captured.await()
                            writer.revertThrough(0)
                            writer.appendMessageCommit("after", Instant.fromEpochSeconds(20))
                        }
                        assertNotNull(repo.withAgentReadSnapshot(root) {
                            assertEquals(old, storage.currentHead())
                            captured.complete(Unit)
                            val after = replacement.await()
                            assertEquals(before.index, after.index)
                            assertEquals(old, storage.currentHead())
                            val rows = storage.getFirstCommitsIn(before.index..before.index, expectedRevertClock = old.revertClock)
                            assertEquals(before, rows.single())
                            assertEquals(before.createdAt, readNeighborhood(root, false, emptySet())?.selected?.updatedAt)
                        })
                        assertEquals(replacement.await(), repo.withAgentReadSnapshot(root) {
                            assertNotEquals(old.revertClock, storage.currentHead().revertClock)
                            assertFailsWith<RevertClockMismatchException> {
                                storage.countCommitsIn(IntRange.EMPTY, expectedRevertClock = old.revertClock)
                            }
                            storage.getLastCommitsIn(0..old.headIndex, limit = 1).single()
                        })
                    }
                }
            }
        }
    }

    test("runtime AskUser answers publish the committed head and only SteerTurn answers enqueue a wakeup") {
        shared().pgFixture { db ->
            withPgDependencies { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    val id = repo.createFixture()
                    val storage = repo.fixtureStorage(id)
                    storage.initialize(settings("asking"))
                    val runtime = assertNotNull(repo.newRuntime(id))
                    val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Confirm", "Proceed?")))
                    val response = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))

                    val sync = storage.createAskUser(questions, Instant.fromEpochSeconds(10), AskUserDeliveryMode.SynchronousCli)
                    val syncAnswer = runtime.answerAskUser(sync.askId, response)
                    assertEquals(response, syncAnswer.answer?.response)
                    assertEquals(storage.currentHead(), withTimeout(5_000) { repo.turnStore.subscribeHead(id).first() })
                    assertEquals(0, db.transaction { exec("SELECT count(*) FROM pg_wakeup_outbox") { it.next(); it.getInt(1) } })

                    val steer = storage.createAskUser(questions, Instant.fromEpochSeconds(11), AskUserDeliveryMode.SteerTurn)
                    val applied = runtime.answerAskUser(steer.askId, response)
                    val head = storage.currentHead()
                    assertEquals(head, withTimeout(5_000) { repo.turnStore.subscribeHead(id).first() })
                    assertEquals(listOf(syncAnswer, applied), storage.getAskUsersAt(head.headIndex))
                    db.transaction {
                        exec("SELECT agent_id, payload_json FROM pg_wakeup_outbox") { rows ->
                            assertTrue(rows.next())
                            assertEquals(id.value, rows.getInt(1))
                            val wake = assertIs<TurnControl.Steer>(
                                TurnControlJson.decodeFromString(TurnControl.serializer(), rows.getString(2)),
                            )
                            assertEquals(head.revertClock, wake.targetEpoch)
                            assertEquals(listOf(StableAskUserEvent(steer.askId, questions, response)), wake.events)
                            assertFalse(rows.next())
                        }
                    }
                }
            }
        }
    }

    test("subagent neighborhood reads direct Responses and ACP children and immediate parent without opening") {
        shared().pgFixture { db ->
            withPgDependencies { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    val cwd = AgentCwd(TestDaemonId, "/parent")
                    val root = repo.create(cwd, Provider)
                    assertEquals(emptyList(), assertNotNull(repo.readAgentNeighborhood(root)).children)
                    repo.open(root)
                    repo.fixtureStorage(root).initialize(settings("legacy root settings name", cwd))
                    repo.closeSession(root)
                    val childCwd = AgentCwd(TestDaemonId, "/child")
                    val child = repo.createChild(root, childCwd, Provider)
                    val acpProvider = AgentProviderConfig.Acp("profile", mapOf("mode" to "review"))
                    val acp = repo.createChild(root, cwd, acpProvider)
                    val grandchild = repo.createChild(child.agentId, cwd, Provider)
                    assertNull(repo.readAgentNeighborhood(child.agentId)?.parent?.name)
                    repo.renameSession(root, "parent")
                    repo.fixtureStorage(child.agentId).initialize(settings("worker", childCwd))
                    assertTrue(repo.markChildCompleted(child.agentId).transitioned)
                    assertNotNull(repo.newRuntime(child.agentId))
                    val rootView = assertNotNull(repo.readAgentNeighborhood(root))
                    assertNull(rootView.parent)
                    assertEquals(SessionLifecycle.Active, rootView.selectedSessionLifecycle)
                    assertEquals(listOf(child.agentId, acp.agentId), rootView.children.map { it.identity.agentId })
                    assertEquals(
                        listOf(acp.agentId),
                        assertNotNull(repo.readAgentNeighborhood(root, includeCompleted = false)).children.map { it.identity.agentId },
                    )
                    val children = rootView.children.associateBy { it.identity.agentId }
                    assertEquals(acpProvider, children.getValue(acp.agentId).providerConfig)
                    assertEquals(childCwd, children.getValue(child.agentId).cwd)
                    assertEquals("worker", children.getValue(child.agentId).name)
                    assertTrue(children.getValue(child.agentId).identity.completed)
                    assertFalse(children.getValue(acp.agentId).identity.completed)
                    val nested = assertNotNull(repo.readAgentNeighborhood(child.agentId))
                    assertEquals(listOf(grandchild), nested.children.map { it.identity })
                    assertNull(nested.selectedSessionLifecycle)
                    assertEquals("parent", nested.parent?.name)
                    assertEquals(root, nested.parent?.identity?.agentId)
                    assertNotNull(nested.parent?.updatedAt)
                    assertEquals(child.agentId, repo.readAgentNeighborhood(grandchild.agentId)?.parent?.identity?.agentId)
                    assertEquals("worker", repo.readAgentNeighborhood(grandchild.agentId)?.parent?.name)

                    // G106: completed children with pending ask, await_pending, or error are active buckets and must NOT be truncated by idleLimit = 0.
                    val askChild = repo.createChild(root, cwd, Provider)
                    val awaitChild = repo.createChild(root, cwd, Provider)
                    val askQuestions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Confirm", "Ready?")))
                    val askChildStorage = repo.fixtureStorage(askChild.agentId)
                    askChildStorage.initialize(settings("ask-child", cwd))
                    askChildStorage.createAskUser(askQuestions)
                    repo.completeAgent(askChild.agentId, AgentCompletionOutcome.Success, null)

                    val awaitChildStorage = repo.fixtureStorage(awaitChild.agentId)
                    val (_, awaitTurn) = awaitChildStorage.beginTurn()
                    awaitChildStorage.commitIfAt(
                        awaitTurn.revertClock,
                        awaitTurn.turnClock,
                        null,
                        listOf(
                            UnstableSnapshot(
                                listOf(
                                    PendingAwait(
                                        callId = "wait-completed",
                                        arguments = AwaitEventArguments(listOf(AwaitEventInput.Timeout(60_000L)), name = "wait"),
                                        timeoutAt = Instant.parse("2035-01-01T00:00:00Z"),
                                    ),
                                ),
                            ),
                        ),
                    )
                    repo.completeAgent(awaitChild.agentId, AgentCompletionOutcome.Success, null)

                    val errorChildStorage = repo.fixtureStorage(acp.agentId)
                    val (_, acpTurn) = errorChildStorage.beginTurn()
                    errorChildStorage.commitIfAt(acpTurn.revertClock, acpTurn.turnClock, null, listOf(StableError("acp boom")))

                    val capped = assertNotNull(repo.readAgentNeighborhood(root, includeCompleted = true, idleLimit = 0))
                    assertEquals(setOf(acp.agentId, askChild.agentId, awaitChild.agentId), capped.children.map { it.identity.agentId }.toSet())
                    val cappedById = capped.children.associateBy { it.identity.agentId }
                    assertTrue(cappedById.getValue(acp.agentId).hasError)
                    assertTrue(cappedById.getValue(acp.agentId).identity.completed)
                    assertEquals(ExecutionFrontierKind.Error, cappedById.getValue(acp.agentId).frontierKind)
                    assertTrue(cappedById.getValue(askChild.agentId).hasPendingAsk)
                    assertTrue(cappedById.getValue(askChild.agentId).identity.completed)
                    assertTrue(cappedById.getValue(awaitChild.agentId).awaitingEvent)
                    assertTrue(cappedById.getValue(awaitChild.agentId).identity.completed)
                    assertEquals(1, capped.hiddenIdleCount)

                    // includeCompleted = false excludes completed children before tail bucketing.
                    val openOnlyCapped = assertNotNull(repo.readAgentNeighborhood(root, includeCompleted = false, idleLimit = 0))
                    assertTrue(openOnlyCapped.children.isEmpty())
                    assertEquals(0, openOnlyCapped.hiddenIdleCount)

                    // Root selectedSessionLifecycle reflects Active / Archived / Scheduled, while subagents always report null.
                    assertNotNull(repo.archiveSession(root))
                    assertTrue(assertNotNull(repo.readAgentNeighborhood(root, includeChildren = false)).selectedSessionLifecycle?.isArchived == true)
                    assertNull(assertNotNull(repo.readAgentNeighborhood(child.agentId, includeChildren = false)).selectedSessionLifecycle)
                    assertNotNull(repo.unarchiveSession(root))
                    db.transaction {
                        SchedulesTable.insert {
                            it[rootAgentId] = root.value
                            it[description] = "scheduled neighborhood check"
                            it[createdAt] = Instant.parse("2026-12-13T00:00:00Z")
                        }
                    }
                    assertEquals(SessionLifecycle.Scheduled, assertNotNull(repo.readAgentNeighborhood(root)).selectedSessionLifecycle)
                    assertEquals(SessionLifecycle.Scheduled, assertNotNull(repo.readAgentNeighborhood(root, includeChildren = false)).selectedSessionLifecycle)
                    assertNull(assertNotNull(repo.readAgentNeighborhood(child.agentId, includeChildren = false)).selectedSessionLifecycle)
                    assertNull(repo.readAgentNeighborhood(AgentId(Int.MAX_VALUE)))
                    assertTrue(repo.openSessions.value.isEmpty())
                }
            }
        }
    }

    test("workspace switch updates the catalog and binding without replacing the owner or moving children") {
        shared().pgFixture { db ->
            withPgDependencies { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    val id = repo.createFixture("daemon-a")
                    val owner = repo.open(id)
                    val storage = repo.fixtureStorage(id)
                    val previous = AgentCwd("daemon-a", "/before")
                    val target = AgentCwd("daemon-b", "/after")
                    val childCwd = AgentCwd("child-daemon", "/child")
                    storage.initialize(settings("original", previous))
                    val child = repo.createChild(id, childCwd, Provider)
                    val childOwner = checkNotNull(repo.openAgent(child.agentId))
                    val childStorage = repo.fixtureStorage(child.agentId)
                    childStorage.initialize(settings("child", childCwd))
                    val original = storage.getSettingsAt(0)
                    repo.renameSession(id, "renamed")

                    coroutineScope {
                        val changes = repo.sessionCatalogNonce.produceIn(this)
                        try {
                            val baseline = withTimeout(5_000) { changes.receive() }
                            val epoch = storage.currentHead().revertClock
                            repo.runControl(owner, TurnControl.ReconfigureExecution(
                                "move-root", epoch, ExecutionConfigurationIntent.Patch.Workspace(target),
                            ))
                            assertEquals(target, storage.getWorkspace())
                            val index = storage.latestIndex()
                            withTimeout(5_000) {
                                assertTrue(changes.receive() > baseline)
                            }
                            repo.resync()
                            assertEquals(index, owner.storage.latestIndexFlow.value)
                            assertEquals(original.copy(cwd = target), owner.storage.getSettingsAt(index))
                            repo.runControl(owner, TurnControl.ReconfigureExecution(
                                "repeat-move", epoch, ExecutionConfigurationIntent.Patch.Workspace(target),
                            ))
                            assertEquals(index, storage.latestIndex())
                            assertEquals(target, repo.getEntry(id).cwd)
                            assertEquals("renamed", repo.getEntry(id).name)
                            assertEquals(listOf(target), repo.listEntries().map { it.cwd })
                            assertSame(owner, repo.open(id))
                            assertSame(childOwner, repo.openAgent(child.agentId))
                            assertEquals(child, repo.getAgentRecord(child.agentId))
                            assertEquals(childCwd, childStorage.getWorkspace())
                            val childNext = AgentCwd("child-next", "/new")
                            repo.runControl(childOwner, TurnControl.ReconfigureExecution(
                                "move-child", childStorage.currentHead().revertClock,
                                ExecutionConfigurationIntent.Patch.Workspace(childNext),
                            ))
                            assertEquals(childNext, repo.getAgentCwd(child.agentId))
                            assertEquals(target, repo.getEntry(id).cwd)
                            val revertLease = "test-revert-child-workspace"
                            val (_, revertFrontier) = childStorage.beginTurn(revertLease)
                            childStorage.revertTo(revertFrontier.revertClock, revertFrontier.turnClock, 0, expectedLeaseId = revertLease)
                            childStorage.stopTurn(revertFrontier.turnClock, revertLease)
                            assertEquals(childCwd, repo.getAgentCwd(child.agentId))
                        } finally {
                            changes.cancel()
                        }
                    }
                }
            }
        }
    }

    test("catalog writes notify after commit and the projection follows root workspace changes") {
        shared().pgFixture { db ->
            withPgDependencies { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    val changes = repo.sessionCatalogNonce
                    assertEquals(0L, changes.first())
                    val id = repo.createFixture()
                    assertEquals(AgentCwd(TestDaemonId, "."), repo.getEntry(id).cwd)
                    val storage = repo.fixtureStorage(id)
                    val first = settings("original", AgentCwd(TestDaemonId, "/first"))
                    storage.commitInitial(
                        storage.currentHead().revertClock,
                        listOf(first, LlmRequestMeta.Initialization(0L)),
                        Instant.fromEpochSeconds(1),
                    )
                    assertEquals(first.cwd, repo.getEntry(id).cwd)
                    val second = first.copy(cwd = first.cwd.copy(path = "/second"))
                    assertNotNull(changes.nextCatalogChangeAfter {
                        storage.appendFixture(Instant.fromEpochSeconds(1, 1_000), second)
                    })
                    assertEquals(second.cwd, repo.getEntry(id).cwd)
                    assertNotNull(changes.nextCatalogChangeAfter { repo.renameSession(id, "renamed") })
                    assertEquals("renamed", repo.getEntry(id).name)

                    val childCwd = AgentCwd("child-daemon", "/child")
                    val child = repo.createChild(id, childCwd, Provider)
                    val childStorage = repo.fixtureStorage(child.agentId)
                    childStorage.commitInitial(
                        childStorage.currentHead().revertClock,
                        listOf(settings("child", childCwd), LlmRequestMeta.Initialization(0L)),
                        Instant.fromEpochSeconds(2),
                    )
                    assertEquals(childCwd, repo.getAgentCwd(child.agentId))
                    assertEquals(second.cwd, repo.listEntries().single().cwd)
                    storage.revertThrough(1)
                    assertEquals(second.cwd, repo.getEntry(id).cwd)
                    assertNotNull(changes.nextCatalogChangeAfter { storage.revertThrough(0) })
                    assertEquals(first.cwd, repo.getEntry(id).cwd)
                    assertEquals("renamed", repo.getEntry(id).name)
                    var forkId: AgentId? = null
                    assertNotNull(changes.nextCatalogChangeAfter {
                        forkId = checkNotNull(repo.createAgentFork(id, untilExclusive = null)).rootAgentId
                    })
                    val fork = checkNotNull(forkId)
                    assertEquals(listOf(first.cwd, first.cwd), repo.listEntries().map { it.cwd })
                    repo.getEntry(fork).archive()
                    repo.getEntry(id).archive()
                    assertNull(
                        changes.nextCatalogChangeAfter(timeoutMs = 250) { repo.getEntry(id).archive() },
                        "No-op archive must not invalidate groups.",
                    )
                    assertTrue(repo.listEntries(includeArchived = false).isEmpty())
                    assertEquals(2, repo.listEntries(includeArchived = true).size)
                    repo.getEntry(id).unarchive()
                    assertEquals(id, repo.listEntries(includeArchived = false).single().rootAgentId)
                    repo.delete(fork)
                    repo.delete(id)
                    assertTrue(repo.listEntries(includeArchived = true).isEmpty())
                }
            }
        }
    }

    test("PostgreSQL catalog, fork, revert, archive, and persistence across reopen") {
        shared().pgFixture { db ->
            val client = mockOpenAiClient {
                createResponse {
                    flowOf(
                        ResponsesStreamEvent.OutputItemDone(
                            0,
                            ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("done"))),
                        ),
                        ResponsesStreamEvent.Completed(Response(id = "repository-steer", endTurn = true)),
                    )
                }
            }
            withPgDependencies(client) { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repository ->
                    assertTrue(repository.listEntries().isEmpty())
                    val first = repository.createFixture()
                    assertEquals(AgentId(1), first)
                    val firstEntry = repository.getEntry(first)
                    assertNull(firstEntry.name)
                    assertEquals(first, firstEntry.rootAgentId)
                    val session = repository.open(first)
                    assertEquals(firstEntry.rootAgentId, session.storage.agentId)
                    assertEquals(firstEntry.rootAgentId, session.runtime.agentId)
                    assertSame(session, repository.open(first))
                    val storage = repository.fixtureStorage(first)
                    storage.initialize(settings(""))
                    repository.renameSession(first, "original")
                    val created = repository.getEntry(first).createdAt
                    assertNotNull(created)
                    val switchedProvider = Provider.copy(providerId = "historical-provider")
                    val appendedIndex = storage.appendFixture(
                        Instant.fromEpochSeconds(123, 456_000),
                        storage.getSettingsAt(0).copy(runner = AgentRunnerSettings.fresh(switchedProvider)),
                    )
                    assertEquals(1, appendedIndex)
                    repository.resync()
                    val observable = session.storage
                    assertEquals(1, observable.latestIndexFlow.value)
                    val nonce = observable.cacheNonce.value
                    val second = checkNotNull(
                        repository.createAgentFork(first, untilExclusive = null),
                    ).rootAgentId
                    assertEquals(AgentId(2), second)
                    val fork = repository.open(second)
                    assertNotEquals(session.storage.agentId, fork.storage.agentId)
                    assertEquals("[fork] original", repository.getEntry(second).name)
                    assertEquals(switchedProvider, repository.getEntry(second).providerConfig)
                    assertEquals(switchedProvider, fork.storage.getSettingsAt(1).runner.providerConfig)
                    repository.revertSession(fork, untilExclusive = 1)
                    assertEquals("[fork] original", repository.getEntry(second).name)
                    assertEquals(Provider, repository.getEntry(second).providerConfig)
                    assertEquals(created, repository.getEntry(second).lastActivityAt)
                    repository.revertSession(session, untilExclusive = 1)
                    assertEquals(Provider, session.storage.getSettingsAt(0).runner.providerConfig)
                    assertNotEquals(nonce, observable.cacheNonce.value)
                    assertEquals(0, observable.latestIndexFlow.value)
                    val steered = listOf(StableUserMessage(listOf(ContentItem.InputText("steered"))))
                    repository.runControl(
                        session,
                        TurnControl.Steer("repository-steer", session.storage.currentHead().revertClock, steered),
                    )
                    assertEquals<List<AgentCommit>>(
                        steered,
                        session.storage.getCommitsIn(0..session.storage.latestIndex(), setOf(AgentCommitType.UserMessage))
                            .map { it.commit },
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
                        assertEquals("", reopened.open(second).storage.getSettingsAt(0).name)
                        assertEquals(Provider, reopened.getEntry(second).providerConfig)
                        reopened.delete(first)
                        assertEquals(listOf(second), reopened.listEntries(true).map { it.rootAgentId })
                        val third = reopened.createFixture()
                        assertEquals(AgentId(3), third)
                        assertEquals(-1, reopened.open(third).storage.latestIndex())
                    }
                }
            }
        }
    }

    test("rollback leaves cache flows and catalog untouched") {
        isolatedPgFixture { db ->
            db.transaction {
                AgentsTable.insert {
                    it[agentId] = 0
                    it[rootAgentId] = 0
                    it[cwdEnvironment] = TestDaemonId
                    it[cwdPath] = "."
                    it[providerConfig] = Provider
                }
                SessionsTable.insert {
                    it[rootAgentId] = 0
                }
            }
            withPgDependencies { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repository ->
                    val id = AgentId(0)
                    val storage = repository.fixtureStorage(id)
                    val nonce = storage.cacheNonce.value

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
                    assertFailsWith<PostgresFailure> { storage.initialize(settings("failed")) }
                    assertEquals(-1, storage.latestIndexFlow.value)
                    assertEquals(nonce, storage.cacheNonce.value)
                    assertEquals(-1, storage.latestIndex())
                    assertNull(repository.getEntry(id).name)
                    db.transaction { exec("DROP TRIGGER reject_init ON agent_commits") }

                    storage.initialize(settings("committed"))
                    repository.renameSession(id, "committed title")
                    assertEquals(0, storage.latestIndexFlow.value)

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
                                row[SessionCatalogViewTable.cwdEnvironment],
                                row[SessionCatalogViewTable.name],
                                row[SessionCatalogViewTable.cwdPath],
                                row[SessionCatalogViewTable.createdAt],
                                row[SessionCatalogViewTable.updatedAt],
                            )
                        }
                    }
                    val originalCatalog = readCatalogSnapshot()
                    val message = StableUserMessage(listOf(ContentItem.InputText("batch fixture")))
                    val renamed = storage.getSettingsAt(0)
                        .copy(cwd = AgentCwd(TestDaemonId, "/batch/cwd"))
                    val timestamp = Instant.fromEpochSeconds(123)
                    assertFailsWith<PostgresFailure> { storage.appendFixture(timestamp, renamed, message) }
                    assertEquals(0, storage.latestIndex())
                    assertEquals(0, storage.latestIndexFlow.value)
                    assertNull(storage.getCommitAtOrBefore(Int.MAX_VALUE, AgentCommitType.IndexTypes))
                    assertEquals(originalCatalog, readCatalogSnapshot())
                    db.transaction { exec("DROP TRIGGER reject_catalog ON sessions") }

                    assertEquals(1, storage.appendFixture(timestamp, renamed, message))
                    assertEquals("committed title", repository.getEntry(id).name)
                    storage.revertThrough(0)
                    assertEquals(originalCatalog, readCatalogSnapshot())
                }
            }
        }
    }

    test("fork with a resident source and concurrent repository writes succeed cleanly") {
        shared().pgFixture { db ->
            withPgDependencies { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repository ->
                    val sourceId = repository.createFixture()
                    val source = repository.open(sourceId)
                    val storage = repository.fixtureStorage(sourceId)
                    storage.initialize(settings(""))
                    repository.renameSession(sourceId, "source")
                    val resolvedTargetId = checkNotNull(
                        repository.createAgentFork(
                            source.runtime.agentId, untilExclusive = null, expectedRevertClock = storage.currentHead().revertClock,
                        ),
                    ).rootAgentId
                    repository.revertSession(repository.open(resolvedTargetId), untilExclusive = 1)
                    assertEquals("[fork] source", repository.getEntry(resolvedTargetId).name)
                    val ids = coroutineScope { (0 until 8).map { async { repository.createFixture() } }.awaitAll() }
                    assertEquals(8, ids.distinct().size)
                    coroutineScope {
                        ids.map { id ->
                            async {
                                repository.open(id)
                                repository.fixtureStorage(id).initialize(settings("session-$id"))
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
        shared().pgFixture { db ->
            withPgDependencies { dependencies ->
                val owner = SupervisorJob()
                val scope = CoroutineScope(coroutineContext + owner)
                val repository = scope.PostgresKodexSessionRepository(db, dependencies)
                val index = repository.createFixture()
                val session = repository.open(index)
                repository.fixtureStorage(index).initialize(settings("closed"))
                owner.cancelAndJoin()
                assertFalse(session.coroutineContext[Job]!!.isActive)
                assertFailsWith<IllegalStateException> { session.storage.latestIndex() }
                assertFailsWith<IllegalStateException> { repository.listEntries() }
            }
        }
    }

    test("idle TTL eviction drains session without self-deadlocking and allows clean reopen") {
        withContext(Dispatchers.Default) {
            shared().pgFixture { db ->
                withPgDependencies { dependencies ->
                    val repository = PostgresKodexSessionRepository(
                        database = db,
                        dependencies = dependencies,
                        // Leave enough time for the initial PG write under a parallel build.
                        sessionTtl = 500.milliseconds,
                    )
                    try {
                        val agentId = repository.createFixture()
                        val first = repository.open(agentId)
                        repository.fixtureStorage(agentId).initialize(settings("ttl-pg"))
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

    test("create persists each Agent's cwd and provider; fork uses the child binding") {
        shared().pgFixture { db ->
            withPgDependencies { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    val rootCwd = AgentCwd("env-macbook-arm64", "/root")
                    val boundRoot = repo.create(rootCwd, Provider)
                    assertEquals(rootCwd, repo.getAgentCwd(boundRoot))
                    assertEquals(Provider, repo.getEntry(boundRoot).providerConfig)
                    repo.fixtureStorage(boundRoot).initialize(settings("remote-root", rootCwd))

                    val childCwd = AgentCwd("env-child", "/child")
                    val childProvider = Provider.copy(providerId = "child-provider")
                    val child = repo.createChild(boundRoot, childCwd, childProvider)
                    assertEquals(childCwd, repo.getAgentCwd(child.agentId))
                    repo.fixtureStorage(child.agentId)
                        .initialize(settings("remote-child", childCwd).copy(runner = AgentRunnerSettings.fresh(childProvider)))

                    val forkedRoot = checkNotNull(
                        repo.createAgentFork(child.agentId, untilExclusive = null),
                    ).rootAgentId
                    assertEquals(childCwd, repo.getAgentCwd(forkedRoot))
                    assertEquals(childProvider, repo.getEntry(forkedRoot).providerConfig)
                    assertEquals("[fork] remote-child", repo.getSessionName(forkedRoot))
                }
            }
        }
    }

    test("catalog preserves environment identity for roots with identical paths") {
        shared().pgFixture { db ->
            withPgDependencies { dependencies ->
                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    val sharedPath = "/workspace/repo"
                    val cwdA = AgentCwd("env-a", sharedPath)
                    val rootEnvA = repo.create(cwdA, Provider)
                    repo.fixtureStorage(rootEnvA).initialize(settings("alpha", cwdA))

                    val cwdB = AgentCwd("env-b", sharedPath)
                    val rootEnvB = repo.create(cwdB, Provider)
                    repo.fixtureStorage(rootEnvB).initialize(settings("beta", cwdB))

                    assertEquals(
                        mapOf(rootEnvA to cwdA, rootEnvB to cwdB),
                        repo.listEntries().associate { it.rootAgentId to it.cwd },
                    )
                }
            }
        }
    }

    test("createAgentFork preserves answered asks without inheriting an armed await across reopen") {
        shared().pgFixture { db ->
            withPgDependencies { dependencies ->
                val q1 = RequestUserInputArgs(
                    questions = listOf(RequestUserInputQuestion(id = "q1", header = "H1", question = "Fork ok?")),
                )
                val resp1 = RequestUserInputResponse(answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
                val deadlineAt = Instant.parse("2026-12-01T15:00:00Z")

                val sourceId = PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    val sourceId = repo.createFixture()
                    val storage = repo.fixtureStorage(sourceId)
                    storage.initialize(settings("fork-source"))

                    val ask1 = storage.createAskUser(q1, Instant.fromEpochSeconds(10))
                    val answered = storage.answerAskUser(ask1.askId, resp1, Instant.fromEpochSeconds(11))
                    storage.appendFixture(
                        Instant.fromEpochSeconds(12),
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
                    )

                    assertEquals(deadlineAt, storage.armedAwait()?.timeoutAt)

                    val agentForkId = checkNotNull(
                        repo.createAgentFork(sourceId, untilExclusive = null),
                    ).rootAgentId

                    val fork = repo.fixtureStorage(agentForkId)
                    assertNull(fork.armedAwait())
                    val answer = assertNotNull(answered.answer)
                    assertEquals(storage.cacheNonce.value, answer.resolvedEpoch?.value)
                    assertEquals(listOf(answered.copy(answer = answer.copy(resolvedEpoch = null))), fork.getAskUsersAt(fork.latestIndex()))
                    sourceId
                }

                PostgresKodexSessionRepository(db, dependencies).use { reopened ->
                    val deadlines = reopened.listEntries().mapNotNull { entry ->
                        val id = entry.rootAgentId
                        reopened.fixtureStorage(id).armedAwait()?.let { await ->
                            assertEquals(id, await.armedForAgentId)
                            id to await.timeoutAt
                        }
                    }.toMap()
                    assertEquals(setOf(sourceId), deadlines.keys)
                    assertEquals(deadlineAt, deadlines.getValue(sourceId))
                }
            }
        }
    }

    test("root title CAS normalizes blank rows, commits once and ignores missing roots") {
        shared().pgFixture { db ->
            withPgDependencies { dependencies ->
                var rootId = AgentId(0)
                var childId = AgentId(0)
                PostgresKodexSessionRepository(db, dependencies).use { repo ->
                    rootId = repo.createFixture()
                    childId = repo.createChild(rootId, AgentCwd(TestDaemonId, "."), Provider).agentId
                    assertNull(repo.getSessionName(rootId))
                    assertFalse(repo.compareAndSetDefaultSessionName(childId, "wrong identity"))
                    assertFailsWith<SessionNotFound> { repo.renameSession(childId, "wrong identity") }
                    assertFailsWith<IllegalArgumentException> { repo.renameSession(rootId, "  ") }

                    db.transaction {
                        SessionsTable.update({ SessionsTable.rootAgentId eq rootId.value }) { it[name] = "   " }
                    }
                    assertNull(repo.getSessionName(rootId))
                    assertNull(repo.getEntry(rootId).name)

                    val candidates = listOf("First", "Second")
                    val written = coroutineScope {
                        candidates.map { name -> async { repo.compareAndSetDefaultSessionName(rootId, "  $name  ") } }.awaitAll()
                    }
                    assertEquals(1, written.count { it })
                    assertEquals(candidates[written.indexOf(true)], repo.getSessionName(rootId))
                    repo.renameSession(rootId, "  Session 42  ")
                    assertFalse(repo.compareAndSetDefaultSessionName(rootId, "Generated title"))
                }
                PostgresKodexSessionRepository(db, dependencies).use { reopened ->
                    assertEquals("Session 42", reopened.getSessionName(rootId))
                    assertNull(reopened.getSessionName(childId))
                    reopened.delete(rootId)
                    assertFalse(reopened.compareAndSetDefaultSessionName(rootId, "deleted"))
                    assertFailsWith<SessionNotFound> { reopened.renameSession(rootId, "deleted") }
                }
            }
        }
    }

    test("archiveSession, unarchiveSession, admitInteractiveControl, and spawnSubagent preserve v9 invariants even on a single-connection pool") {
        withIsolatedSessionPostgres(maxPoolSize = 1) { db ->
            db.pgFixture {
                withPgDependencies { dependencies ->
                    PostgresKodexSessionRepository(db, dependencies).use { repo ->
                        val root = repo.createFixture()
                        val storage = repo.fixtureStorage(root)
                        storage.initialize(settings("interactive"))

                        // Scheduled session rejects archive with SchedulesPreventArchiving; unarchive is idempotent.
                        db.transaction {
                            SchedulesTable.insert {
                                it[rootAgentId] = root.value
                                it[description] = "scheduled"
                                it[createdAt] = Instant.parse("2026-12-13T00:00:00Z")
                            }
                        }
                        assertFailsWith<SchedulesPreventArchiving> { repo.archiveSession(root) }
                        val unarchiveScheduled = assertNotNull(repo.unarchiveSession(root))
                        assertEquals(SessionLifecycle.Scheduled, unarchiveScheduled.lifecycle)
                        assertFalse(unarchiveScheduled.changed)
                        db.transaction { SchedulesTable.deleteWhere { SchedulesTable.rootAgentId eq root.value } }

                        // Archive and idempotent re-archive.
                        val archived = assertNotNull(repo.archiveSession(root))
                        assertTrue(archived.changed)
                        assertTrue(archived.lifecycle.isArchived)
                        val archivedAgain = assertNotNull(repo.archiveSession(root))
                        assertFalse(archivedAgain.changed)
                        assertEquals(archived.lifecycle, archivedAgain.lifecycle)

                        // Roots reject completeAgent and reopenAgent; test admitInteractiveControl under single-connection pool.
                        assertFailsWith<IllegalArgumentException> { repo.completeAgent(root, AgentCompletionOutcome.Success, null) }
                        assertFailsWith<IllegalArgumentException> { repo.reopenAgent(root) }

                        val already = assertNotNull(repo.admitInteractiveControl(root) { ControlAdmission.AlreadyAccepted })
                        assertEquals(InteractiveControlAdmissionResult(ControlAdmission.AlreadyAccepted, false, false), already)
                        assertFalse(already.firstAdmission)
                        assertTrue(repo.getEntry(root).lifecycle.isArchived)

                        val conflict = assertNotNull(repo.admitInteractiveControl(root) { ControlAdmission.PayloadConflict })
                        assertEquals(InteractiveControlAdmissionResult(ControlAdmission.PayloadConflict, false, false), conflict)
                        assertFalse(conflict.firstAdmission)
                        assertTrue(repo.getEntry(root).lifecycle.isArchived)

                        // Failed admission callback must roll back without touching durable state.
                        assertFailsWith<IllegalStateException> {
                            repo.admitInteractiveControl(root) { error("redis unreachable") }
                        }
                        assertTrue(repo.getEntry(root).lifecycle.isArchived)

                        // First Accepted admission unarchives root in one single-connection transaction and publishes catalog change after commit.
                        var accepted: InteractiveControlAdmissionResult? = null
                        assertNotNull(
                            repo.sessionCatalogNonce.nextCatalogChangeAfter {
                                accepted = repo.admitInteractiveControl(root) { ControlAdmission.Accepted }
                            },
                        )
                        assertEquals(
                            InteractiveControlAdmissionResult(ControlAdmission.Accepted, reopenedAgent = false, unarchivedSession = true),
                            accepted,
                        )
                        assertTrue(assertNotNull(accepted).firstAdmission)
                        assertEquals(SessionLifecycle.Active, repo.getEntry(root).lifecycle)

                        // Child interactive admission reopens child without unarchiving root and publishes catalog change; child archive returns null.
                        val child = repo.createChild(root, AgentCwd(TestDaemonId, "."), Provider)
                        repo.fixtureStorage(child.agentId).initialize(settings("child-interactive"))
                        assertNull(repo.archiveSession(child.agentId))
                        assertNull(repo.unarchiveSession(child.agentId))
                        assertNotNull(repo.archiveSession(root))
                        repo.completeAgent(child.agentId, AgentCompletionOutcome.Success, null)

                        // Completed subagent parent can still spawn grandchildren.
                        val grandchild = repo.spawnSubagent(
                            child.agentId,
                            settings("from-completed-parent"),
                            StableUserMessage(listOf(ContentItem.InputText("run"))),
                        )
                        assertEquals(child.agentId, grandchild.parentAgentId)

                        var childAccepted: InteractiveControlAdmissionResult? = null
                        assertNotNull(
                            repo.sessionCatalogNonce.nextCatalogChangeAfter {
                                childAccepted = repo.admitInteractiveControl(child.agentId) { ControlAdmission.Accepted }
                            },
                        )
                        assertEquals(
                            InteractiveControlAdmissionResult(
                                ControlAdmission.Accepted,
                                reopenedAgent = true,
                                unarchivedSession = false,
                                reopenedCompletionEventId = "agent:${child.agentId.value}:completed:1",
                            ),
                            childAccepted,
                        )
                        assertTrue(repo.getEntry(root).lifecycle.isArchived)
                        assertNull(repo.getAgentRecord(child.agentId)?.completionStatus)
                        assertNotNull(repo.unarchiveSession(root))

                        // spawnSubagent uses touchSessionCatalogTimestamp and preserves parent's last_error_turn_clock.
                        val (_, turn) = storage.beginTurn()
                        storage.commitIfAt(turn.revertClock, turn.turnClock, null, listOf(StableError("root error")))
                        assertEquals(turn.turnClock, storage.lastErrorTurnClock())
                        repo.spawnSubagent(root, settings("spawned"), StableUserMessage(listOf(ContentItem.InputText("go"))))
                        assertEquals(turn.turnClock, storage.lastErrorTurnClock())
                    }
                }
            }
        }
    }

    test("concurrent deleteSession, spawnSubagent, completeAgent, archiveSession, schedule creation, and createAskUser obey global lock DAG without deadlocks") {
        isolatedPgFixture { db ->
            withPgDependencies { dependencies ->
                var deleteCallbacks = 0
                PostgresKodexSessionRepository(
                    database = db,
                    dependencies = dependencies,
                    onDeleteInTransaction = { _, _ ->
                        { deleteCallbacks++ }
                    },
                ).use { repo ->
                    // 1. delete(root) x concurrent spawnSubagent -> completeAgent(child) + child StableError.
                    repeat(6) { round ->
                        val root = repo.createFixture()
                        repo.fixtureStorage(root).initialize(settings("tree-$round"))
                        val existingChild = repo.spawnSubagent(
                            root,
                            settings("seed-child-$round"),
                            StableUserMessage(listOf(ContentItem.InputText("seed"))),
                        )
                        val seedChildStorage = repo.fixtureStorage(existingChild.agentId)
                        val (_, childTurn) = seedChildStorage.beginTurn()
                        coroutineScope {
                            val spawnJob = async(Dispatchers.IO) {
                                runCatching {
                                    val spawned = repo.spawnSubagent(
                                        root,
                                        settings("race-child-$round"),
                                        StableUserMessage(listOf(ContentItem.InputText("race"))),
                                    )
                                    repo.completeAgent(spawned.agentId, AgentCompletionOutcome.Success, null)
                                }
                            }
                            val failChildJob = async(Dispatchers.IO) {
                                runCatching {
                                    seedChildStorage.commitIfAt(
                                        childTurn.revertClock,
                                        childTurn.turnClock,
                                        null,
                                        listOf(StableError("race fail")),
                                    )
                                }
                            }
                            val deleteJob = async(Dispatchers.IO) { repo.delete(root) }
                            withTimeout(10_000) {
                                listOf(spawnJob, failChildJob, deleteJob).awaitAll()
                            }
                        }
                        assertNull(repo.getAgentRecord(root))
                    }
                    assertEquals(6, deleteCallbacks)

                    // 2. archiveSession(root) x concurrent schedule insert (agents -> sessions -> schedules):
                    //    zero deadlocks and Archived => schedules = empty always holds.
                    repeat(8) { round ->
                        val root = repo.createFixture()
                        coroutineScope {
                            val archiveJob = async(Dispatchers.IO) { runCatching { repo.archiveSession(root) } }
                            val scheduleJob = async(Dispatchers.IO) {
                                db.suspendTransaction(Dispatchers.IO) {
                                    AgentsTable.select(AgentsTable.agentId)
                                        .where { AgentsTable.agentId eq root.value }
                                        .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
                                        .single()
                                    val archivedAt = SessionsTable.select(SessionsTable.archivedAt)
                                        .where { SessionsTable.rootAgentId eq root.value }
                                        .forUpdate()
                                        .single()[SessionsTable.archivedAt]
                                    if (archivedAt != null) {
                                        SessionsTable.update({ SessionsTable.rootAgentId eq root.value }) {
                                            it[SessionsTable.archivedAt] = null
                                        }
                                    }
                                    SchedulesTable.insert {
                                        it[rootAgentId] = root.value
                                        it[description] = "race-$round"
                                        it[createdAt] = Instant.parse("2026-12-13T00:00:00Z")
                                    }
                                }
                            }
                            withTimeout(10_000) {
                                val archiveOutcome = archiveJob.await()
                                scheduleJob.await()
                                val failure = archiveOutcome.exceptionOrNull()
                                assertTrue(failure == null || failure is SchedulesPreventArchiving, "Unexpected archive error: $failure")
                            }
                        }
                        val entry = repo.getEntry(root)
                        assertEquals(SessionLifecycle.Scheduled, entry.lifecycle)
                    }

                    // 3. createAskUser x concurrent completeAgent(child): row-lock serialized, orthogonal (both succeed and AskUser stays pending).
                    val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Confirm", "Proceed?")))
                    repeat(8) {
                        val root = repo.createFixture()
                        val child = repo.createChild(root, AgentCwd(TestDaemonId, "."), Provider)
                        val storage = repo.fixtureStorage(child.agentId)
                        storage.initialize(settings("ask-race"))
                        coroutineScope {
                            val askJob = async(Dispatchers.IO) { storage.createAskUser(questions) }
                            val completeJob = async(Dispatchers.IO) {
                                repo.completeAgent(child.agentId, AgentCompletionOutcome.Success, null)
                            }
                            withTimeout(10_000) {
                                assertTrue(askJob.await().isPending)
                                completeJob.await()
                            }
                        }
                        assertEquals(AgentCompletionOutcome.Success, repo.getAgentRecord(child.agentId)?.completionStatus)
                        assertTrue(storage.getAskUsersAt(Int.MAX_VALUE).single().isPending)
                        assertTrue(db.transaction {
                            AgentsTable.select(AgentsTable.hasPendingAsk).where { AgentsTable.agentId eq child.agentId.value }.single()[AgentsTable.hasPendingAsk]
                        })
                    }
                }
            }
        }
    }
}
