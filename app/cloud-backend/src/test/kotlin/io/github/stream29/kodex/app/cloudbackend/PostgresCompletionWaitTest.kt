package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentTransactions
import io.github.stream29.kodex.app.backend.persistence.handleCloudTurnWakeup
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitIntent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.eventbus.contract.DynamicEventAuthorizer
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.DynamicEventJson
import io.github.stream29.kodex.eventbus.contract.DynamicEventRecordPayload
import io.github.stream29.kodex.eventbus.postgres.EventAwaitAttachmentStore
import io.github.stream29.kodex.eventbus.contract.RegisterExternalWaitResult
import io.github.stream29.kodex.eventbus.postgres.WakeupOutboxWorker
import io.github.stream29.kodex.eventbus.postgres.collectExpiredEventsAndAwaitsInTx
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.eventbus.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentstorage.postgres.readAgentState
import io.github.stream29.kodex.agentstorage.postgres.settleAgentStop
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.sql.Connection
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

private val child = AgentId(2)
private val initialSettings = KodexAgentSettings(
    cwd = AgentCwd("test", "/"),
    name = "child",
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test"))),
)
private val completed = DynamicEventId.Completed(child).encode()
private val firstResult = StableAgentCompleted(AgentCompletionOutcome.Failure, "R1")
private val nextResult = StableAgentCompleted(AgentCompletionOutcome.Success)

private fun EventOutcome?.completion(expected: StableAgentCompleted): String {
    val event = assertIs<EventOutcome.Occurred>(this)
    assertEquals(completed, event.eventId)
    val payload = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), event.payloadJson)
    val body = assertIs<DynamicEventBody.SubagentCompleted>(payload.body)
    assertEquals(child, body.childAgentId)
    assertEquals(expected.outcome, body.outcome)
    assertEquals(expected.reason, body.reason)
    return assertNotNull(body.sourceEventId)
}

private class CompletionFixture(val db: PostgresDatabase, val storage: PostgresAgentStorage) {
    private val waits = EventAwaitAttachmentStore(db)

    suspend fun register() = waits.awaitExternal(
        principal = "observer", rawEventIds = listOf(completed), timeoutDuration = null,
        authorizer = DynamicEventAuthorizer { _, _, _, agent -> agent == child },
        attachHandle = UUID.randomUUID().toString(),
    )

    suspend fun inspect(wait: RegisterExternalWaitResult.Attached) =
        waits.inspectAndResolveExternalOrAskWait(wait.record.awaitId, wait.ticket)

    fun count(query: String): Int = db.transaction {
        (connection.connection as Connection).createStatement().use { stmt ->
            stmt.executeQuery(query).use { rows -> check(rows.next()); rows.getInt(1) }
        }
    }

    fun seedLegacyOccurrence() = db.transaction {
        exec(
            """
            INSERT INTO dynamic_events (event_id, payload_json, occurred_at, deadline)
            SELECT '$completed', payload_json, occurred_at, deadline
            FROM dynamic_events WHERE event_id LIKE 'completion-commit:%'
            """.trimIndent(),
        )
    }
}

// Opt in with a local database where the test role can create an isolated schema.
private val testDatabase = System.getenv("KODEX_TEST_PG_DATABASE")

private suspend fun withCompletedChild(
    initialResult: StableAgentCompleted = firstResult,
    block: suspend CompletionFixture.() -> Unit,
) {
    val schema = "completion_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = "127.0.0.1", port = System.getenv("KODEX_TEST_PG_PORT")?.toInt() ?: 5432,
        database = checkNotNull(testDatabase), schema = schema, sslMode = PostgresSslMode.Disable,
        appPool = PostgresPoolConfig(maximumPoolSize = 1),
    )
    val credentials = PostgresCredentials(
        System.getenv("KODEX_TEST_PG_USER") ?: System.getProperty("user.name"),
        System.getenv("KODEX_TEST_PG_PASSWORD").orEmpty(),
    )
    PostgresDatabase.open(config, credentials).use { db ->
        db.transaction { exec("CREATE SCHEMA $schema") }
        try {
            initializeKodexPostgresSchema(db)
            db.transaction {
                exec(
                    """
                    INSERT INTO agents (agent_id, parent_agent_id, session_type, cwd_environment, cwd_path, provider_config)
                    VALUES (1, NULL, 'Root.Active', 'test', '/', '{"type":"responses","providerId":"test"}'),
                           (2, 1, 'Subagent', 'test', '/', '{"type":"responses","providerId":"test"}')
                    """.trimIndent(),
                )
            }
            val storage = PostgresAgentStorage.open(db, child)
            storage.commitInitial(RevertClock(1L), listOf(initialSettings), Clock.System.now())
            val first = storage.beginTurn().second
            storage.commitIfAt(first.revertClock, first.turnClock, first.mainTrackIndex, listOf(initialResult))
            assertTrue(storage.stopTurn(first.turnClock))
            CompletionFixture(db, storage).block()
        } finally {
            db.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}

private val root = AgentId(1)
private val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Next", "What next?")))
private val answer = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("continue"))))

private suspend fun CompletionFixture.withSessions(
    block: suspend (PostgresKodexSessionRepository, KodexAgentDependencies) -> Unit,
) = withContext(Dispatchers.Default) {
    val config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))
    ownedProviderModelCatalog(OfflineModelClient, config).use { catalog ->
        InMemoryTurnStore().use { store ->
            val dependencies = KodexAgentDependencies(OfflineModelClient, catalog, TestAgentContextSettings, turnStore = store)
            val sessions = PostgresKodexSessionRepository(db, dependencies)
            try {
                block(sessions, dependencies)
            } finally {
                sessions.closeAndJoin()
            }
        }
    }
}

private suspend fun CompletionFixture.consumeChildInput(dependencies: KodexAgentDependencies) {
    val provider = object : AgentLlmProvider by ResponsesLlmProvider(OfflineModelClient) {
        override suspend fun requestLlm(
            host: ProviderHost, turn: ProviderTurn, prefix: AgentContextPrefixSource,
        ): RequestFinish {
            assertEquals(AgentState.UserMessage, db.transaction { (connection.connection as Connection).readAgentState(child) })
            val reply = StableAssistantMessage(listOf(ContentItem.OutputText("R2")), phase = MessagePhase.FinalAnswer)
            host.commit(host.currentFrontier(), listOf(reply))
            return RequestFinish.Finish
        }
    }
    buildMasterAgentRuntime(storage, dependencies, isSubagent = true, responsesProvider = provider).drainControls()
    assertEquals(AgentState.Completed.Success, db.transaction { (connection.connection as Connection).readAgentState(child) })
    assertEquals(0, count("SELECT count(*) FROM agent_commits WHERE agent_id = 2 AND type = 'resume'"))
}

val postgresInteractiveAdmissionTest by testSuite(
    testConfig = if (testDatabase == null) TestConfig.disable() else TestConfig,
) {
    for (previous in listOf(firstResult, nextResult)) {
        test("submit preserves ${previous.outcome} until the worker consumes the queued input") {
            withCompletedChild(previous) {
                withSessions { sessions, dependencies ->
                    val before = storage.currentHead()
                    val message = StableUserMessage(listOf(ContentItem.InputText("try again")))
                    val command = TurnControl.Steer("submit", before.revertClock, listOf(message))
                    val original = assertIs<RegisterExternalWaitResult.ImmediateResult>(register()).outcome.completion(previous)
                    val result = assertNotNull(sessions.admitInteractiveControl(child, command) {
                        sessions.turnStore.enqueueControl(child, command)
                    })
                    assertTrue(result.firstAdmission)
                    assertFalse(result.unarchivedSession)
                    assertEquals(before, storage.currentHead())
                    assertEquals(original, assertIs<RegisterExternalWaitResult.ImmediateResult>(register()).outcome.completion(previous))
                    consumeChildInput(dependencies)
                    val updated = assertIs<RegisterExternalWaitResult.ImmediateResult>(register()).outcome.completion(nextResult)
                    assertNotEquals(original, updated)
                    assertEquals(1, count("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = 1 AND event_id = '$updated'"))
                    assertEquals(2, count("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = 1"))
                }
            }
        }
    }

    for (mode in listOf(AskUserDeliveryMode.SteerTurn, AskUserDeliveryMode.SynchronousCli)) {
        test("answering a completed child's $mode Ask only advances execution on delivery") {
            withCompletedChild {
                withSessions { sessions, dependencies ->
                    val store = sessions.turnStore
                    val ask = storage.createAskUser(questions, deliveryMode = mode)
                    val before = storage.currentHead()
                    val answered = storage.answerAskUser(ask.askId, answer, expectedRevertClock = before.revertClock)
                    val resolved = DynamicEventId.Resolved(child, before.revertClock, ask.askId).encode()
                    val appended = storage.getCommitsIn((before.headIndex + 1)..storage.latestIndex())
                    assertEquals(AskUserSnapshot(listOf(answered)), appended.single().commit)
                    assertEquals(1, count("SELECT count(*) FROM dynamic_events WHERE event_id = '$resolved' AND occurred_at IS NOT NULL"))
                    val steer = mode == AskUserDeliveryMode.SteerTurn
                    assertEquals(if (steer) 1 else 0, count("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = 2 AND event_id = '$resolved'"))
                    val frontier = storage.currentMainTrackFrontier()
                    coroutineScope { handleCloudTurnWakeup(child, store, sessions, this) }
                    assertEquals(frontier, storage.currentMainTrackFrontier())
                    assertEquals(AgentState.Completed.Failure("R1", false), sessions.readAgentState(child))
                    if (steer) {
                        val delivery = coroutineScope {
                            val worker = WakeupOutboxWorker(db, this, store)
                            try {
                                withTimeout(5.seconds) { store.subscribeControls(child).first { it.commands.isNotEmpty() } }
                            } finally {
                                worker.closeAndJoin()
                            }
                        }
                        val command = assertIs<TurnControl.Steer>(delivery.commands.single())
                        assertEquals(resolved, command.sourceEventId)
                        assertEquals(StableAskUserEvent(ask.askId, questions, answer), command.events.single())
                        consumeChildInput(dependencies)
                        assertEquals(setOf(resolved), storage.findCommittedSourceEventIds(setOf(resolved)))
                    }
                }
            }
        }
    }

    test("an archived root is unarchived by its answer or the first current-epoch submit or resume") {
        withCompletedChild {
            withSessions { sessions, _ ->
                val rootStorage = PostgresAgentStorage.open(db, root)
                val epoch = rootStorage.currentHead().revertClock
                val ask = rootStorage.createAskUser(questions)
                fun assertActive() {
                    assertEquals(1, count("SELECT count(*) FROM agents WHERE agent_id = 1 AND session_type = 'Root.Active' AND archived_at IS NULL"))
                }
                fun assertArchived() {
                    assertEquals(1, count("SELECT count(*) FROM agents WHERE agent_id = 1 AND session_type = 'Root.Archived' AND archived_at IS NOT NULL"))
                }
                assertTrue(assertNotNull(sessions.archiveSession(root)).changed)
                rootStorage.answerAskUser(ask.askId, answer, expectedRevertClock = epoch)
                assertActive()

                suspend fun admit(command: TurnControl) = assertNotNull(sessions.admitInteractiveControl(root, command) {
                    sessions.turnStore.enqueueControl(root, command)
                })
                for (kind in listOf("submit", "resume")) {
                    fun command(id: String, target: RevertClock) = if (kind == "resume") TurnControl.Resume(id, target)
                        else TurnControl.Steer(id, target, listOf(StableUserMessage(listOf(ContentItem.InputText(id)))))
                    sessions.archiveSession(root)
                    val stale = admit(command("stale-$kind", RevertClock(epoch.value - 1)))
                    assertTrue(stale.firstAdmission)
                    assertFalse(stale.unarchivedSession)
                    assertArchived()
                    val current = command(kind, epoch)
                    assertTrue(admit(current).unarchivedSession)
                    assertActive()
                    assertTrue(assertNotNull(sessions.archiveSession(root)).changed)
                    val duplicate = admit(current)
                    assertEquals(ControlAdmission.AlreadyAccepted, duplicate.admission)
                    assertFalse(duplicate.unarchivedSession)
                    assertArchived()
                }
            }
        }
    }
}

val postgresCompletionWaitTest by testSuite(
    testConfig = if (testDatabase == null) TestConfig.disable() else TestConfig,
) {
    test("stopped result is immediate; a running turn waits for the new commit despite legacy rows") {
        withCompletedChild {
            val original = assertIs<RegisterExternalWaitResult.ImmediateResult>(register()).outcome.completion(firstResult)
            seedLegacyOccurrence()
            val run = storage.beginTurn().second
            assertEquals(0, count("SELECT count(*) FROM dynamic_events WHERE event_id = '$completed'"))
            seedLegacyOccurrence()
            val wait = assertIs<RegisterExternalWaitResult.Attached>(register())
            assertNull(inspect(wait))
            storage.commitIfAt(run.revertClock, run.turnClock, run.mainTrackIndex, listOf(StableResume()))
            storage.commitIfAt(run.revertClock, run.turnClock, null, listOf(nextResult))
            assertNotEquals(original, inspect(wait).completion(nextResult))
            assertTrue(storage.stopTurn(run.turnClock))
        }
    }

    test("only the current stop settles an unchanged completion and never repeats parent delivery") {
        withCompletedChild {
            val run = storage.beginTurn().second
            val wait = assertIs<RegisterExternalWaitResult.Attached>(register())
            val replacement = storage.beginTurn().second
            assertFalse(db.settleAgentStop(child, run.turnClock))
            assertNull(inspect(wait))
            assertTrue(storage.stopTurn(replacement.turnClock))
            assertFalse(storage.stopTurn(replacement.turnClock))
            inspect(wait).completion(firstResult)
            assertEquals(1, count("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = 1"))
        }
    }

    test("watchdog recovers the original commit after GC without reviving the owner") {
        withCompletedChild {
            val original = assertIs<RegisterExternalWaitResult.ImmediateResult>(register()).outcome.completion(firstResult)
            db.transaction {
                exec("DELETE FROM pg_wakeup_outbox WHERE agent_id = 1")
                collectExpiredEventsAndAwaitsInTx(PostgresAgentTransactions, pgClockTimestamp() + 2.days)
            }
            assertEquals(0, count("SELECT count(*) FROM dynamic_events WHERE event_id = '$original'"))
            val run = storage.beginTurn().second
            val wait = assertIs<RegisterExternalWaitResult.Attached>(register())
            assertTrue(db.settleAgentStop(child, run.turnClock))
            val event = assertIs<EventOutcome.Occurred>(inspect(wait))
            assertEquals(original, event.completion(firstResult))
            assertNull(event.ownerAgentId)
            assertEquals(0, count("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = 1"))
            assertEquals(0, count("SELECT count(*) FROM event_interests WHERE owner_agent_id = 1"))
        }
    }

    test("parking on an await keeps completion pending until a later turn actually completes") {
        withCompletedChild {
            val run = storage.beginTurn().second
            val wait = assertIs<RegisterExternalWaitResult.Attached>(register())
            storage.commitIfAt(run.revertClock, run.turnClock, run.mainTrackIndex, listOf(StableResume()))
            val intent = PendingAwaitIntent("park", arguments = AwaitEventArguments("Wait for input", 60))
            storage.commitIfAt(
                run.revertClock, run.turnClock, null, emptyList(), pendingDrafts = listOf(PendingToolDraft.Await(intent)),
            )
            assertIs<AgentState.AwaitPending>(db.transaction { (connection.connection as Connection).readAgentState(child) })
            assertTrue(storage.stopTurn(run.turnClock))
            assertNull(inspect(wait))
            val next = storage.beginTurn().second
            storage.commitIfAt(next.revertClock, next.turnClock, next.mainTrackIndex, listOf(UnstableSnapshot(emptyList())))
            storage.commitIfAt(next.revertClock, next.turnClock, null, listOf(nextResult))
            inspect(wait).completion(nextResult)
            assertTrue(storage.stopTurn(next.turnClock))
        }
    }
}
