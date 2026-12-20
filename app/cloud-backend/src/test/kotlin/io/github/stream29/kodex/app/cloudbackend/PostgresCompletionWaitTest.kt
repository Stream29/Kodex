package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.composition.AcpProviderFactory
import io.github.stream29.kodex.agentsession.AskOperations
import io.github.stream29.kodex.agentsession.InvocationVerifierPort
import io.github.stream29.kodex.agentsession.asTimelineHeadBus
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.*
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.app.backend.persistence.*
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.cli.server.core.*
import io.github.stream29.kodex.cli.server.streaming.*
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.terminal.TerminalHttpReportResult
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import java.sql.Connection
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaInstant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.single

internal val integrationConfig = if (System.getenv("KODEX_TEST_PG_DATABASE") == null) TestConfig.disable()
    else TestConfig.testScope(isEnabled = false)

internal fun PostgresDatabase.event(id: String): PendingEvent? = transaction { PostgresEventLedger(this, schema).read(id) }

private fun PostgresDatabase.deliveries(agent: AgentId): List<TurnControl.Steer> = transaction {
    (connection.connection as Connection).prepareStatement(
        "SELECT payload_json FROM pg_wakeup_outbox WHERE agent_id = ? ORDER BY id",
    ).use { stmt ->
        stmt.setInt(1, agent.value)
        stmt.executeQuery().use { rows ->
            buildList {
                while (rows.next()) {
                    val command = TurnControlJson.decodeFromString(TurnControl.serializer(), rows.getString(1))
                    if (command is TurnControl.Steer) add(command)
                }
            }
        }
    }
}

private val completionAcpSettings = KodexAgentSettings(
    cwd = AgentCwd("test", "/"),
    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("native")),
)

private class CompletionFinishProvider(
    private val calls: AtomicInteger = AtomicInteger(0),
) : AgentLlmProvider {
    override val switchCodec = object : SwitchCodec {
        override fun canReuseContinuation(
            source: KodexAgentSettings,
            continuation: Continuation,
            target: KodexAgentSettings,
        ): Boolean = false
        override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean = true
    }

    override suspend fun requestLlm(host: ProviderHost, turn: ProviderTurn, prefix: AgentContextPrefixSource): RequestFinish {
        calls.incrementAndGet()
        host.commit(host.currentFrontier(), listOf(Completed.Success))
        return RequestFinish.Finish
    }

    override suspend fun compact(
        host: ProviderHost,
        prefix: AgentContextPrefixSource,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Long = error("Unexpected compaction")

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Long =
        error("Unexpected tool completion")
}

private fun PostgresDatabase.outboxStatusRows(agent: AgentId): List<Pair<String, String?>> = transaction {
    (connection.connection as Connection).prepareStatement(
        "SELECT command_id, dead_letter_error FROM pg_wakeup_outbox WHERE agent_id = ? ORDER BY id ASC",
    ).use { stmt ->
        stmt.setInt(1, agent.value)
        stmt.executeQuery().use { rows ->
            buildList { while (rows.next()) add(rows.getString(1) to rows.getString(2)) }
        }
    }
}

private fun deterministicOutboxWorker(
    db: PostgresDatabase,
    turnStore: TurnStore,
    deadLetters: MutableList<Triple<AgentId, String, String>>,
): WakeupOutboxWorker = WakeupOutboxWorker(
    database = db,
    scope = CoroutineScope(SupervisorJob()).apply { cancel() },
    turnStore = turnStore,
    onDeadLetterAlert = { agentId, commandId, reason -> deadLetters += Triple(agentId, commandId, reason) },
)

private suspend fun drainOutboxFully(worker: WakeupOutboxWorker) {
    repeat(32) {
        if (worker.drainOnce() == 0) return
    }
    error("Outbox did not drain within 32 cycles.")
}

private suspend fun PostgresAgentStorage.subagentCompletionEvents(): List<StableSubagentCompletedEvent> =
    getCommitsIn(1L..latestIndex(), setOf(CommitType.IndexEventSteer))
        .map { it.commit }
        .filterIsInstance<StableSubagentCompletedEvent>()

internal suspend fun CliEngine.waitResult(vararg args: String, caller: AgentId? = null): CliStreamFrame.TerminalResult {
    val context = cliTestContext(*args, caller = caller)
    val stream = assertIs<CliResult.Stream>(execute(context))
    return context.withVerifiedCaller { assertIs<CliStreamFrame.TerminalResult>(stream.frames.single()) }
}

internal val postgresCompletionWaitTest by testSuite(testConfig = integrationConfig) {
    test("completion and stopped wake another session; owner delivery is unique and beginTurn resets completion") {
        withAgentTree { db, sessions, root, child ->
            val storage = PostgresAgentStorage.open(db, child)
            val settings = storage.getSettingsAt(storage.latestIndex())
            val observer = sessions.create(settings.cwd, settings.runner.providerConfig)
            val frontier = storage.beginTurn().second
            val completed = DynamicEventId.Completed(child).encode()
            val stopped = DynamicEventId.Stopped(child, frontier.turnClock).encode()
            db.transaction {
                val ledger = PostgresEventLedger(this, db.schema)
                assertNull(ledger.listen(completed, root))
                assertNull(ledger.listen(completed, observer))
                assertNull(ledger.listen(stopped, observer))
            }
            storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(Completed.Failure("R1")))
            assertTrue(storage.stopTurn(frontier.turnClock))
            assertFalse(storage.stopTurn(frontier.turnClock))
            assertEquals("R1", assertIs<DynamicEventBody.SubagentCompleted>(db.event(completed)?.payload?.body).reason)
            assertTrue(assertNotNull(db.event(completed)).listeners.isEmpty())
            assertEquals(1, db.deliveries(root).count { it.events.single() is StableSubagentCompletedEvent })
            val facts = db.deliveries(observer).map { assertIs<Work.Event.DynamicEventObserved>(it.events.single()) }
            assertEquals(listOf(completed, stopped), facts.map { it.eventId })
            assertIs<DynamicEventBody.AgentStopped>(db.event(stopped)?.payload?.body)
            val next = storage.beginTurn().second
            assertNull(db.event(completed))
            assertEquals(1, reconcileUnclosedTurnsOnce(db, sessions.turnStore))
            assertFalse(storage.stopTurn(next.turnClock))
        }
    }

    test("external CLI listens before the read, leaves no subscription and recognizes a collected stop") {
        withAgentTree { db, sessions, _, child -> coroutineScope {
            val storage = PostgresAgentStorage.open(db, child)
            val frontier = storage.beginTurn().second
            val stopped = DynamicEventId.Stopped(child, frontier.turnClock)
            val hub = PostgresListenHub(db, this)
            try {
                val waits = PostgresEventWaits(db, hub) { false }
                val engine = CliEngine(CliHandlers().apply {
                    registerCliEventAwaitCommand(db, sessions.turnStore, { false }, waits::await)
                })
                val result = async { engine.waitResult("event", "await", "--event", stopped.encode(), "--timeout", "5") }
                withTimeout(5.seconds) { hub.status.first { it == PostgresListenStatus.Listening } }
                assertTrue(assertNotNull(db.event(stopped.encode())).listeners.isEmpty())
                assertTrue(storage.stopTurn(frontier.turnClock))
                assertTrue(result.await().stdout.contains("agent_stopped"))
                db.transaction { PostgresEventLedger(this, db.schema).gc(pgClockTimestamp() + 2.days) }
                assertNull(db.event(stopped.encode()))
                assertIs<EventOutcome.Occurred>(waits.await(listOf(stopped), 1.seconds))
                assertIs<EventOutcome.Retired>(waits.await(listOf(DynamicEventId.Completed(AgentId(Int.MAX_VALUE))), 1.seconds))
            } finally {
                hub.closeAndJoin()
            }
        } }
    }

    test("disconnect withdraws a synchronous ask and wakes observers without an answer event") {
        withAgentTree { db, sessions, root, _ -> coroutineScope {
            val storage = PostgresAgentStorage.open(db, root)
            val created = CompletableDeferred<Unit>()
            val asks = AskOperations(sessions, sessions.turnStore.asTimelineHeadBus(), InvocationVerifierPort { _, _ -> true }) {
                created.complete(Unit)
            }
            val engine = CliEngine(CliHandlers().apply {
                registerCoreSessionAndAgentCommands(unusedPorts)
                registerCliAskWaitCommands(asks)
            })
            val creator = launch {
                engine.waitResult("ask", "create", "--agent=$root", "--wait", "--json",
                    """{"questions":[{"id":"q","header":"Next","question":"What next?"}]}""")
            }
            withTimeout(5.seconds) { created.await() }
            val entry = storage.getAskUsersAt(storage.latestIndex()).single()
            val observer = async { engine.waitResult("ask", "wait", "$root:${entry.askId}") }
            creator.cancelAndJoin()
            assertTrue(storage.getAskUsersAt(storage.latestIndex()).isEmpty())
            val unavailable = withTimeout(5.seconds) { observer.await() }
            assertNotEquals(0, unavailable.exitCode)
            assertTrue("ASK_UNAVAILABLE" in unavailable.stderr)
            assertNull(db.event(DynamicEventId.Resolved(root, storage.currentHead().revertClock, entry.askId).encode()))
        } }
    }

    test("subagent Failure then Success and consecutive Successes deliver without CONTROL_CONFLICT or AlreadyAccepted loss") {
        val providerCalls = AtomicInteger(0)
        withAgentTree(acp = AcpProviderFactory { _, _, _, _ -> CompletionFinishProvider(providerCalls) }) { db, sessions, _, _ ->
            val parent = sessions.create(completionAcpSettings.cwd, completionAcpSettings.runner.providerConfig)
            val parentStorage = PostgresAgentStorage.open(db, parent)
            parentStorage.commitInitial(parentStorage.currentHead().revertClock, listOf(completionAcpSettings), Clock.System.now())
            val child = sessions.spawnSubagent(
                parent,
                completionAcpSettings.copy(name = "child"),
                StableUserMessage(listOf(ContentItem.InputText("work"))),
            ).agentId
            val childStorage = PostgresAgentStorage.open(db, child)
            val completedId = DynamicEventId.Completed(child).encode()
            val deadLetters = mutableListOf<Triple<AgentId, String, String>>()
            val worker = deterministicOutboxWorker(db, sessions.turnStore, deadLetters)
            try {
                // 1. Failure
                val f1 = childStorage.beginTurn().second
                childStorage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(Completed.Failure("upstream failed")))
                assertTrue(childStorage.stopTurn(f1.turnClock))
                val source1 = assertNotNull(assertIs<DynamicEventBody.SubagentCompleted>(db.event(completedId)?.payload?.body).sourceEventId)
                val key1 = "event:$source1:$parent"
                assertEquals(listOf(key1 to null), db.outboxStatusRows(parent))
                drainOutboxFully(worker)
                assertEquals(listOf(key1), sessions.turnStore.listControlsWithVersion(parent).commands.map { it.commandId })
                withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(parent)).drainControls() }

                // 2. Success immediately after Failure within System dedup window -> no CONTROL_CONFLICT dead letter.
                val f2 = childStorage.beginTurn().second
                childStorage.commitIfAt(f2.revertClock, f2.turnClock, f2.mainTrackIndex, listOf(Completed.Success))
                assertTrue(childStorage.stopTurn(f2.turnClock))
                val source2 = assertNotNull(assertIs<DynamicEventBody.SubagentCompleted>(db.event(completedId)?.payload?.body).sourceEventId)
                assertNotEquals(source1, source2)
                val key2 = "event:$source2:$parent"
                assertEquals(listOf(key2 to null), db.outboxStatusRows(parent))
                drainOutboxFully(worker)
                assertEquals(listOf(key2), sessions.turnStore.listControlsWithVersion(parent).commands.map { it.commandId })
                withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(parent)).drainControls() }

                // 3. Consecutive Success with identical payload -> accepted as a new key, not swallowed by AlreadyAccepted.
                val f3 = childStorage.beginTurn().second
                childStorage.commitIfAt(f3.revertClock, f3.turnClock, f3.mainTrackIndex, listOf(Completed.Success))
                assertTrue(childStorage.stopTurn(f3.turnClock))
                val source3 = assertNotNull(assertIs<DynamicEventBody.SubagentCompleted>(db.event(completedId)?.payload?.body).sourceEventId)
                assertNotEquals(source2, source3)
                val key3 = "event:$source3:$parent"
                assertEquals(listOf(key3 to null), db.outboxStatusRows(parent))
                drainOutboxFully(worker)
                assertEquals(listOf(key3), sessions.turnStore.listControlsWithVersion(parent).commands.map { it.commandId })
                withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(parent)).drainControls() }

                val delivered = parentStorage.subagentCompletionEvents()
                assertEquals(3, delivered.size)
                assertEquals(
                    listOf(AgentCompletionOutcome.Failure, AgentCompletionOutcome.Success, AgentCompletionOutcome.Success),
                    delivered.map { it.outcome },
                )
                assertEquals(listOf("upstream failed", null, null), delivered.map { it.errorMessage })
                assertEquals(listOf(completedId, completedId, completedId), delivered.map { it.completionEventId })
                assertEquals(setOf(key1, key2, key3), parentStorage.findCommittedSourceEventIds(setOf(key1, key2, key3)))
                assertTrue(parentStorage.findCommittedSourceEventIds(setOf(completedId, "event:$completedId:$parent")).isEmpty())
                assertEquals(emptyList(), deadLetters)
                assertEquals(emptyList(), db.outboxStatusRows(parent))
                assertEquals(emptyList(), db.transaction { (connection.connection as Connection).scanActionableOutboxDeadLetters() })
            } finally {
                worker.closeAndJoin()
            }
        }
    }

    test("same-turn new completion updates pending_events and delivers once, while duplicate emit and revert to old completion do not redeliver") {
        val providerCalls = AtomicInteger(0)
        withAgentTree(acp = AcpProviderFactory { _, _, _, _ -> CompletionFinishProvider(providerCalls) }) { db, sessions, _, _ ->
            val parent = sessions.create(completionAcpSettings.cwd, completionAcpSettings.runner.providerConfig)
            val parentStorage = PostgresAgentStorage.open(db, parent)
            parentStorage.commitInitial(parentStorage.currentHead().revertClock, listOf(completionAcpSettings), Clock.System.now())
            val child = sessions.spawnSubagent(
                parent,
                completionAcpSettings.copy(name = "child"),
                StableUserMessage(listOf(ContentItem.InputText("work"))),
            ).agentId
            val childStorage = PostgresAgentStorage.open(db, child)
            val completedId = DynamicEventId.Completed(child).encode()
            val deadLetters = mutableListOf<Triple<AgentId, String, String>>()
            val worker = deterministicOutboxWorker(db, sessions.turnStore, deadLetters)
            try {
                // 1. First completion in turn 1.
                val f1 = childStorage.beginTurn().second
                val idx1 = childStorage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(Completed.Failure("initial error")))
                val event1 = assertNotNull(db.event(completedId))
                val payload1 = assertNotNull(event1.payload)
                val source1 = assertNotNull(assertIs<DynamicEventBody.SubagentCompleted>(payload1.body).sourceEventId)
                drainOutboxFully(worker)
                withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(parent)).drainControls() }
                assertEquals(1, parentStorage.subagentCompletionEvents().size)

                // 2. Same turn without beginTurn/resetCompletion: CompactionPoint.Summary overwrites pending_events and delivers once.
                childStorage.commitIfAt(f1.revertClock, f1.turnClock, idx1, listOf(CompactionPoint.Summary("manual summary")))
                val event2 = assertNotNull(db.event(completedId))
                val payload2 = assertNotNull(event2.payload)
                val body2 = assertIs<DynamicEventBody.SubagentCompleted>(payload2.body)
                val source2 = assertNotNull(body2.sourceEventId)
                assertNotEquals(source1, source2)
                assertEquals(AgentCompletionOutcome.Success, body2.outcome)
                assertTrue(assertNotNull(event2.deadline) >= assertNotNull(event1.deadline))
                assertEquals(listOf("event:$source2:$parent" to null), db.outboxStatusRows(parent))
                drainOutboxFully(worker)
                withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(parent)).drainControls() }
                assertEquals(
                    listOf(AgentCompletionOutcome.Failure, AgentCompletionOutcome.Success),
                    parentStorage.subagentCompletionEvents().map { it.outcome },
                )

                // 3. Re-emitting the exact same source_event_id is idempotent (returns false, leaves deadline & outbox unchanged).
                val duplicateEmitted = db.transaction {
                    PostgresEventLedger(this, db.schema).emit(completedId, payload2, pgClockTimestamp() + 30.seconds)
                }
                assertFalse(duplicateEmitted)
                assertEquals(event2.deadline, db.event(completedId)?.deadline)
                assertEquals(emptyList(), db.outboxStatusRows(parent))

                // 4. Reverting child to expose only the older completion commit does not redeliver.
                childStorage.revertTo(f1.revertClock, f1.turnClock, idx1, resume = false)
                assertNull(db.event(completedId))
                assertEquals(emptyList(), db.outboxStatusRows(parent))

                // Even if the older completion fact were re-emitted into pending_events, dedup prevents duplicating parent history.
                val reEmittedOld = db.transaction {
                    PostgresEventLedger(this, db.schema).emit(completedId, payload1, pgClockTimestamp())
                }
                assertTrue(reEmittedOld)
                drainOutboxFully(worker)
                withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(parent)).drainControls() }
                assertEquals(2, parentStorage.subagentCompletionEvents().size)
                assertEquals(emptyList(), deadLetters)
            } finally {
                worker.closeAndJoin()
            }
        }
    }

    test("stale unclaimed or dead-lettered completion outbox rows do not block or swallow a new completion commit") {
        val providerCalls = AtomicInteger(0)
        withAgentTree(acp = AcpProviderFactory { _, _, _, _ -> CompletionFinishProvider(providerCalls) }) { db, sessions, _, _ ->
            val parent = sessions.create(completionAcpSettings.cwd, completionAcpSettings.runner.providerConfig)
            val parentStorage = PostgresAgentStorage.open(db, parent)
            parentStorage.commitInitial(parentStorage.currentHead().revertClock, listOf(completionAcpSettings), Clock.System.now())
            val child = sessions.spawnSubagent(
                parent,
                completionAcpSettings.copy(name = "child"),
                StableUserMessage(listOf(ContentItem.InputText("work"))),
            ).agentId
            val childStorage = PostgresAgentStorage.open(db, child)
            val completedId = DynamicEventId.Completed(child).encode()
            val legacyCommandId = "event:$completedId:$parent"
            val staleUnclaimedCommandId = "event:completion-commit:999991:$parent"

            db.transaction {
                val jdbc = connection.connection as Connection
                val nowOffset = Clock.System.now().toJavaInstant().atOffset(ZoneOffset.UTC)
                fun insertRow(commandId: String, control: TurnControl.Steer, deadLetterError: String?) {
                    jdbc.prepareStatement(
                        """
                        INSERT INTO pg_wakeup_outbox(agent_id, command_id, payload_json, dead_letter_error, created_at)
                        VALUES (?, ?, ?, ?, ?)
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.setInt(1, parent.value)
                        stmt.setString(2, commandId)
                        stmt.setString(3, TurnControlJson.encodeToString(TurnControl.serializer(), control))
                        stmt.setString(4, deadLetterError)
                        stmt.setObject(5, nowOffset)
                        stmt.executeUpdate()
                    }
                }
                insertRow(
                    legacyCommandId,
                    TurnControl.Steer(
                        commandId = legacyCommandId,
                        events = listOf(StableSubagentCompletedEvent(child, AgentCompletionOutcome.Failure, "legacy dead", completedId)),
                        sourceEventId = legacyCommandId,
                        ownerAgentId = parent,
                    ),
                    deadLetterError = "CONTROL_CONFLICT",
                )
                insertRow(
                    staleUnclaimedCommandId,
                    TurnControl.Steer(
                        commandId = staleUnclaimedCommandId,
                        events = listOf(StableSubagentCompletedEvent(child, AgentCompletionOutcome.Failure, "prior unclaimed", completedId)),
                        sourceEventId = staleUnclaimedCommandId,
                        ownerAgentId = parent,
                    ),
                    deadLetterError = null,
                )
            }

            val f1 = childStorage.beginTurn().second
            childStorage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(Completed.Success))
            val newSource = assertNotNull(assertIs<DynamicEventBody.SubagentCompleted>(db.event(completedId)?.payload?.body).sourceEventId)
            val newCommandId = "event:$newSource:$parent"

            assertEquals(
                listOf(
                    legacyCommandId to "CONTROL_CONFLICT",
                    staleUnclaimedCommandId to null,
                    newCommandId to null,
                ),
                db.outboxStatusRows(parent),
            )

            val deadLetters = mutableListOf<Triple<AgentId, String, String>>()
            val worker = deterministicOutboxWorker(db, sessions.turnStore, deadLetters)
            try {
                drainOutboxFully(worker)
                assertEquals(emptyList(), deadLetters)
                assertEquals(listOf(legacyCommandId to "CONTROL_CONFLICT"), db.outboxStatusRows(parent))
                assertEquals(
                    listOf(staleUnclaimedCommandId, newCommandId),
                    sessions.turnStore.listControlsWithVersion(parent).commands.map { it.commandId },
                )
                withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(parent)).drainControls() }
                val delivered = parentStorage.subagentCompletionEvents()
                assertEquals(
                    listOf(AgentCompletionOutcome.Failure, AgentCompletionOutcome.Success),
                    delivered.map { it.outcome },
                )
                assertEquals(
                    setOf(staleUnclaimedCommandId, newCommandId),
                    parentStorage.findCommittedSourceEventIds(setOf(staleUnclaimedCommandId, newCommandId)),
                )
            } finally {
                worker.closeAndJoin()
            }
        }
    }

    test("syncAwaits immediate hit uses per-commit completion key, deduplicates against emit, and allows subsequent completions") {
        val providerCalls = AtomicInteger(0)
        withAgentTree(acp = AcpProviderFactory { _, _, _, _ -> CompletionFinishProvider(providerCalls) }) { db, sessions, _, _ ->
            val parent = sessions.create(completionAcpSettings.cwd, completionAcpSettings.runner.providerConfig)
            val parentStorage = PostgresAgentStorage.open(db, parent)
            parentStorage.commitInitial(parentStorage.currentHead().revertClock, listOf(completionAcpSettings), Clock.System.now())
            val child = sessions.spawnSubagent(
                parent,
                completionAcpSettings.copy(name = "child"),
                StableUserMessage(listOf(ContentItem.InputText("work"))),
            ).agentId
            val childStorage = PostgresAgentStorage.open(db, child)
            val completedId = DynamicEventId.Completed(child).encode()
            val deadLetters = mutableListOf<Triple<AgentId, String, String>>()
            val worker = deterministicOutboxWorker(db, sessions.turnStore, deadLetters)
            try {
                // 1. Child completes turn 1 -> emit delivers key1 to parent.
                val c1 = childStorage.beginTurn().second
                childStorage.commitIfAt(c1.revertClock, c1.turnClock, c1.mainTrackIndex, listOf(Completed.Failure("first")))
                assertTrue(childStorage.stopTurn(c1.turnClock))
                val source1 = assertNotNull(assertIs<DynamicEventBody.SubagentCompleted>(db.event(completedId)?.payload?.body).sourceEventId)
                val key1 = "event:$source1:$parent"
                drainOutboxFully(worker)
                withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(parent)).drainControls() }
                assertEquals(1, parentStorage.subagentCompletionEvents().size)

                // 2. Parent registers PendingAwait while pending_events still holds source1 -> syncAwaits immediate hit uses key1.
                val pt = parentStorage.beginTurn().second
                val await1 = PendingAwait(
                    callId = "aw-imm-1",
                    arguments = AwaitEventArguments("wait child", 60, eventIds = listOf(completedId)),
                    timeoutAt = Clock.System.now() + 60.seconds,
                )
                parentStorage.addPendingIfAt(pt.revertClock, pt.turnClock, await1, Clock.System.now())
                val immediateSteer = db.deliveries(parent).single()
                assertEquals(key1, immediateSteer.commandId)
                assertEquals(key1, immediateSteer.sourceEventId)
                assertEquals(parent, immediateSteer.ownerAgentId)
                drainOutboxFully(worker)
                assertEquals(emptyList(), deadLetters)

                // Settling aw-imm-1 does not duplicate the already-committed source1 completion.
                parentStorage.settleBuiltinAwaitsBatchIfAt(
                    revertClock = pt.revertClock,
                    turnClock = pt.turnClock,
                    expectedLeaseId = null,
                    targets = listOf(await1),
                    trailingCommits = emptyList(),
                    trailingSourceEventIds = emptyMap(),
                    buildCompletedCommit = { record, outcome, pgNow ->
                        val wait = record as PendingAwait
                        val occurred = outcome as? EventOutcome.Occurred
                        StableAwait(
                            wait.callId,
                            wait.itemId,
                            wait.arguments,
                            StableAwaitEventResult.Output(AwaitEventOutput(pgNow, eventId = occurred?.eventId)),
                        )
                    },
                    timestamp = Clock.System.now(),
                )
                assertTrue(parentStorage.stopTurn(pt.turnClock))
                assertEquals(1, parentStorage.subagentCompletionEvents().size)

                // 3. Subsequent completion source2 is not suppressed by source1.
                val c2 = childStorage.beginTurn().second
                childStorage.commitIfAt(c2.revertClock, c2.turnClock, c2.mainTrackIndex, listOf(Completed.Success))
                assertTrue(childStorage.stopTurn(c2.turnClock))
                val source2 = assertNotNull(assertIs<DynamicEventBody.SubagentCompleted>(db.event(completedId)?.payload?.body).sourceEventId)
                assertNotEquals(source1, source2)
                val key2 = "event:$source2:$parent"
                drainOutboxFully(worker)
                withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(parent)).drainControls() }

                val delivered = parentStorage.subagentCompletionEvents()
                assertEquals(listOf(AgentCompletionOutcome.Failure, AgentCompletionOutcome.Success), delivered.map { it.outcome })
                assertEquals(setOf(key1, key2), parentStorage.findCommittedSourceEventIds(setOf(key1, key2)))
                assertEquals(emptyList(), deadLetters)
            } finally {
                worker.closeAndJoin()
            }
        }
    }

    test("WakeupOutboxWorker recovers via AlreadyAccepted when Redis already admitted the completion wakeup before outbox deletion") {
        withAgentTree { db, sessions, root, child ->
            val childStorage = PostgresAgentStorage.open(db, child)
            val completedId = DynamicEventId.Completed(child).encode()
            val f1 = childStorage.beginTurn().second
            childStorage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(Completed.Success))
            val source1 = assertNotNull(assertIs<DynamicEventBody.SubagentCompleted>(db.event(completedId)?.payload?.body).sourceEventId)
            val expectedKey = "event:$source1:$root"

            val outboxSteer = db.deliveries(root).single()
            assertEquals(expectedKey, outboxSteer.commandId)
            assertEquals(expectedKey, outboxSteer.sourceEventId)

            // Simulate crash after Redis admission but before PG outbox DELETE.
            assertEquals(
                ControlAdmission.Accepted,
                sessions.turnStore.enqueueControl(root, outboxSteer, ControlDeduplicationScope.System),
            )
            assertEquals(listOf(expectedKey to null), db.outboxStatusRows(root))

            val deadLetters = mutableListOf<Triple<AgentId, String, String>>()
            val worker = deterministicOutboxWorker(db, sessions.turnStore, deadLetters)
            try {
                assertTrue(worker.drainOnce() >= 1)
                assertEquals(emptyList(), deadLetters)
                assertEquals(emptyList(), db.outboxStatusRows(root))
                assertEquals(listOf(expectedKey), sessions.turnStore.listControlsWithVersion(root).commands.map { it.commandId })
            } finally {
                worker.closeAndJoin()
            }
        }
    }
}

private val redisUrl = System.getenv("KODEX_TEST_REDIS_URL")?.takeIf { it.isNotBlank() }

internal val postgresTerminalBridgeTest by testSuite(testConfig = if (redisUrl == null) TestConfig.disable() else integrationConfig) {
    test("early exit survives rollback and bridge restart; no notification still produces a waitable fact") {
        withAgentTree { db, _, root, _ -> coroutineScope {
            val hub = PostgresListenHub(db, this)
            val prefix = "test:exit:${UUID.randomUUID()}"
            try {
                SharedRedisClient.open(RedisConnectionConfig(checkNotNull(redisUrl))).use { redis ->
                    val store = RedisEnvironmentTerminalStore(redis, redis.bus, prefix)
                    val events = PostgresTerminalEvents(db, PostgresEventWaits(db, hub, store::hasPendingExit))
                    val env = EnvironmentId("test")
                    try {
                        val ref = events.allocateRef(root).ref
                        store.reserveTerminalTicket(ref, "ticket", env, root, root, false, "test", "true", "/")
                        assertTrue(store.claimDispatchTicket(ref, "ticket"))
                        assertFalse(store.claimDispatchTicket(ref, "ticket"))
                        assertEquals(TerminalLifecycle.Running, events.awaitExit(ref, 0))
                        assertIs<TerminalHttpReportResult.Accepted>(store.acceptHttpReport(ref, env, 0uL, byteArrayOf(), 7))
                        store.rollbackSpawn(ref, env, root, "ticket")
                        val bridge = store.startLeaseReaper(this, events) { _, _ -> error("Unexpected kill") }
                        try {
                            assertEquals(TerminalLifecycle.Exited(7), events.awaitExit(ref, 5))
                            withTimeout(5.seconds) { while (store.hasPendingExit(ref)) delay(10) }
                            assertFailsWith<IllegalStateException> {
                                store.reserveTerminalTicket(ref, "ticket", env, root, root, false, "test", "true", "/")
                            }
                            val fact = assertNotNull(db.event(DynamicEventId.Exited(ref).encode())?.payload)
                            assertNull(fact.ownerAgentId)
                            assertEquals(7, assertIs<DynamicEventBody.TerminalExited>(fact.body).exitCode)
                            assertTrue(db.deliveries(root).none { it.events.single() is StableTerminalExitedEvent })
                        } finally {
                            bridge.cancelAndJoin()
                        }
                    } finally {
                        store.close()
                        val commands = redis.connectStrings().async()
                        val keys = commands.keys("$prefix:*").awaitRedisCancellable()
                        if (keys.isNotEmpty()) commands.del(*keys.toTypedArray()).awaitRedisCancellable()
                    }
                }
            } finally {
                hub.closeAndJoin()
            }
        } }
    }
}

private val readOnlyUser = System.getenv("KODEX_TEST_PG_RO_USER")

internal val postgresAgentSqlRoleTest by testSuite(testConfig = if (readOnlyUser == null) TestConfig.disable() else integrationConfig) {
    test("SQL v3 role can execute all three public functions and cannot read private data or write") {
        val role = checkNotNull(readOnlyUser)
        val credentials = PostgresCredentials(role, System.getenv("KODEX_TEST_PG_RO_PASSWORD").orEmpty())
        withAgentTree(readOnly = credentials) { db, _, root, _ ->
            grantReadOnlySqlRole(db, role, enforceReadOnlyRole = false)
            verifyReadOnlySqlRole(db, role)
            val sql = PostgresBackendAgentSqlService(db, db.ioDispatcher)
            assertEquals(3, sql.schema().queryModelVersion)
            val result = sql.query(
                """SELECT c.commit_type, c.part_index, c.payload->>'type', agent_history_frontier(c.agent_id),
                    is_public_agent_commit(c.commit_type, c.payload), h.state_index
                   FROM agent_commits c CROSS JOIN LATERAL agent_history_position(c.agent_id, c.commit_index) h
                   WHERE c.agent_id = $root""",
            )
            assertNull(result.error)
            assertTrue(assertNotNull(result.rows).isNotEmpty())
            assertNull(sql.query("SELECT * FROM agent_timeline_preview_view LIMIT 1").error)
            assertNotNull(sql.query("SELECT * FROM pending_events").error)
            assertNotNull(sql.query("DELETE FROM agents WHERE false").error)
        }
    }
}
