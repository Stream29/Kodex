package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.inmemory.InMemoryKodexSessionRepository
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.WakeupOutboxEntry
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.agentturn.core.WatchdogAgentPhase
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.coroutines.CoroutineContext
import org.jetbrains.exposed.v1.jdbc.insert
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The existing Gradle storage slice selects all cloudTurnControlEndToEndTest* suites.
val cloudTurnControlEndToEndTestPersistenceOps by testSuite(compartment = { TestCompartment.RealTime }) {
    test("postgresWatchdogSnapshotStates") { postgresWatchdogSnapshotStates() }
    test("postgresWatchdogReconcilesExpiredTurns") { postgresWatchdogReconcilesExpiredTurns() }

    test("completion cleanup reaches an already completed Agent whether or not it has an active lease") {
        coroutineScope {
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(nowMs = { 0L }, onWakeup = { wakeups += it }).use { turns ->
                val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies(turnStore = turns))
                val sessions = object : KodexSessionRepository, SessionApplicationService by repository {
                    override val coroutineContext: CoroutineContext get() = repository.coroutineContext
                    override val openSessions: StateFlow<Map<AgentId, KodexAgentSession>> = MutableStateFlow(emptyMap())
                    override val turnStore = turns
                    override suspend fun getAgentStorage(agentId: AgentId): MutableKodexAgentStorage? = repository.storageOrNull(agentId)
                    override suspend fun openAgent(agentId: AgentId): KodexAgentSession? = error("Unused in wakeup test")
                    override suspend fun open(rootAgentId: AgentId): KodexAgentSession = error("Unused in wakeup test")
                    override suspend fun closeSession(rootAgentId: AgentId) = Unit
                    override suspend fun closeAllSessions() = Unit
                }
                val provider = AgentProviderConfig.Responses(providerId = "fixture", model = OpenAiModelId("test"))
                val cwd = AgentCwd("fixture", "/work")
                val idle = repository.create(cwd, provider)
                val active = repository.create(cwd, provider)
                turns.startTurn(active, TurnLeaseId("active-completion"))

                suspend fun deliver(id: AgentId, control: TurnControl) {
                    val entry = WakeupOutboxEntry(id, control.commandId, TurnControlJson.encodeToJsonElement(
                        TurnControl.serializer(), control,
                    ))
                    deliverCloudEventWakeup(entry, turns, sessions)
                }

                for (id in listOf(idle, active)) {
                    assertTrue(repository.completeAgent(id).completed)
                    val state = turns.getTurnState(id)
                    val head = assertNotNull(sessions.getAgentStorage(id)).currentHead()
                    val background = TurnControl.Steer(
                        "background-${id.value}", head.revertClock, listOf(StableTerminalExitedEvent(17, "worker", "exit 0", 0)),
                    )
                    deliver(id, background)
                    assertTrue(turns.listControlsWithVersion(id).commands.isEmpty())

                    val cleanup = TurnControl.ClearPending(
                        "complete-clear-pending:${id.value}:test", head.revertClock,
                        completedByTerminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
                        fromCompletion = true,
                        allowedPendingKeys = emptyList(),
                        completionHeadIndex = head.headIndex,
                    )
                    repeat(2) { deliver(id, cleanup) }
                    assertEquals(listOf(cleanup), turns.listControlsWithVersion(id).commands)
                    assertEquals(state, turns.getTurnState(id))
                    assertTrue(assertNotNull(repository.getAgentRecord(id)).completed)
                }
                assertEquals(listOf(idle), wakeups)
            }
        }
    }
}

internal suspend fun postgresWatchdogSnapshotStates() = withIsolatedTurnPostgres { database ->
    val storage = database.seedTurnTestAgent(AgentId(1))
    storage.beginTurn()

    suspend fun checkSnapshot(name: String, expectedPhase: WatchdogAgentPhase) {
        val head = storage.currentHead()
        val frontier = storage.currentMainTrackFrontier()
        val snapshot = assertNotNull(inspectPostgresAgentSnapshot(database, storage.agentId))
        assertEquals(frontier, snapshot.frontier, name)
        assertEquals(expectedPhase, snapshot.phase, name)
        assertEquals(head, storage.currentHead(), "Inspection must not append commits: $name")
        assertEquals(frontier, storage.currentMainTrackFrontier(), "Inspection must not start a turn: $name")
    }

    checkSnapshot("Empty", WatchdogAgentPhase.Parked)
    storage.appendWatchdogHistory(StableUserMessage(listOf(ContentItem.InputText("request"))))
    checkSnapshot("UserMessage", WatchdogAgentPhase.NeedsResume)
    storage.appendWatchdogHistory(
        StableAssistantMessage(listOf(ContentItem.OutputText("working")), phase = MessagePhase.Commentary),
    )
    checkSnapshot("AssistantCommentary", WatchdogAgentPhase.NeedsResume)
    storage.appendWatchdogHistory(StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer))
    checkSnapshot("AssistantFinal", WatchdogAgentPhase.Parked)

    val plan = UpdatePlanArgs(plan = emptyList())
    val await = PendingAwait("wait", arguments = AwaitEventArguments(listOf(AwaitEventInput.UserMessage), "wait"))
    val tool = PendingPlanUpdate("plan", arguments = plan)
    storage.appendWatchdogHistory(UnstableSnapshot(listOf(await, tool)))
    checkSnapshot("ToolPending (mixed await and ordinary tool)", WatchdogAgentPhase.ToolPending)
    storage.appendWatchdogHistory(UnstableSnapshot(listOf(await)), StablePlanUpdate(tool.callId, arguments = plan))
    checkSnapshot("AwaitPending", WatchdogAgentPhase.Parked)
    storage.appendWatchdogHistory(UnstableSnapshot(emptyList()))
    checkSnapshot("ToolCompleted", WatchdogAgentPhase.NeedsResume)
    storage.appendWatchdogHistory(StableSummaryCompaction("summary"))
    checkSnapshot("Compacted", WatchdogAgentPhase.Parked)

    val compacted = storage.currentMainTrackFrontier()
    storage.createAskUser(WatchdogQuestions)
    assertEquals(compacted.mainTrackIndex + 1, storage.currentHead().headIndex)
    assertEquals(storage.currentHead(), readCloudAgentFrontier(database, database.ioDispatcher, storage.agentId))
    assertEquals(compacted, storage.currentMainTrackFrontier())
    checkSnapshot("Compacted with a later AskUser commit", WatchdogAgentPhase.Parked)
}

internal suspend fun postgresWatchdogReconcilesExpiredTurns() = withIsolatedTurnPostgres { database ->
    val parked = database.seedTurnTestAgent(AgentId(1))
    parked.appendWatchdogHistory(StableSummaryCompaction("summary"))
    val cancelling = database.seedTurnTestAgent(AgentId(2), parent = parked.agentId, completed = true)
    val request = StableUserMessage(listOf(ContentItem.InputText("interrupted request")))
    cancelling.appendWatchdogHistory(request)
    val interrupted = database.seedTurnTestAgent(AgentId(3))
    interrupted.revertTo(interrupted.currentHead().revertClock, interrupted.currentMainTrackFrontier().turnClock, -1)
    interrupted.appendWatchdogHistory(request)
    interrupted.createAskUser(WatchdogQuestions)
    val missing = AgentId(4)
    assertNull(inspectPostgresAgentSnapshot(database, missing))
    assertEquals(WatchdogAgentPhase.NeedsResume, assertNotNull(inspectPostgresAgentSnapshot(database, cancelling.agentId)).phase)

    var now = 0L
    val wakeups = mutableListOf<AgentId>()
    InMemoryTurnStore(leaseTtlMs = 10L, nowMs = { now }, onWakeup = { wakeups += it }).use { turns ->
        val frontiers = listOf(parked, cancelling, interrupted).associate { it.agentId to it.beginTurn().second }
        val ids = listOf(parked.agentId, cancelling.agentId, interrupted.agentId, missing)
        val expiredClock = frontiers.getValue(parked.agentId).turnClock
        for (id in ids) {
            turns.startTurn(id, TurnLeaseId("expired-${id.value}"))
            val active = assertIs<TurnState.Active>(turns.getTurnState(id))
            val bound = active.copy(turnClock = frontiers[id]?.turnClock ?: expiredClock)
            assertTrue(turns.transitionTurnState(id, active, bound))
            if (id == cancelling.agentId) {
                assertEquals(StopResult.Requested, turns.signalCancel(id, bound.leaseId))
            }
        }
        turns.enqueueControl(missing, TurnControl.Compact("discard-${missing.value}", targetEpoch = null))

        val before = listOf(parked, cancelling, interrupted).associate { it.agentId to it.currentHead() }
        val evictions = mutableSetOf<AgentId>()
        val watchdog = TurnWatchdog(
            turnStore = turns,
            onExpiredTurnEvicted = { id, clock ->
                assertEquals(frontiers[id]?.turnClock ?: expiredClock, clock)
                evictions += id
            },
            inspectAgent = { inspectPostgresAgentSnapshot(database, it) },
        )
        now = 11L
        assertEquals(4, watchdog.reconcileExpired())
        assertEquals(setOf(parked.agentId, missing), evictions)
        assertEquals(setOf(cancelling.agentId, interrupted.agentId), wakeups.toSet())
        for (id in ids) assertEquals(TurnState.NotActive, turns.getTurnState(id))
        for (id in evictions) assertTrue(turns.listControlsWithVersion(id).commands.isEmpty())
        val cancelRecovery = assertIs<TurnControl.FailTurn>(turns.listControlsWithVersion(cancelling.agentId).commands.single())
        assertEquals(frontiers.getValue(cancelling.agentId).revertClock, cancelRecovery.targetEpoch)
        assertEquals("Turn cancelled.", cancelRecovery.message)
        val recovery = assertIs<TurnControl.Resume>(turns.listControlsWithVersion(interrupted.agentId).commands.single())
        val interruptedAt = frontiers.getValue(interrupted.agentId)
        assertEquals(ResumeReason.RecoveryAfterDisconnect, recovery.reason)
        assertEquals(interruptedAt.revertClock, recovery.targetEpoch)
        assertEquals(interruptedAt.mainTrackIndex, recovery.interruptedAtIndex)
        for (storage in listOf(parked, cancelling, interrupted)) {
            assertEquals(before.getValue(storage.agentId), storage.currentHead())
            assertEquals(frontiers.getValue(storage.agentId), storage.currentMainTrackFrontier())
        }
    }
}

private val WatchdogQuestions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Question", "Continue?")))

private suspend fun PostgresAgentStorage.appendWatchdogHistory(vararg commits: AgentCommit) {
    val (revertClock, turnClock, index) = currentMainTrackFrontier()
    commitIfAt(revertClock, turnClock, index, commits.toList())
}

internal suspend fun PostgresDatabase.seedTurnTestAgent(
    id: AgentId,
    parent: AgentId? = null,
    completed: Boolean = false,
): PostgresAgentStorage {
    suspendTransaction {
        AgentsTable.insert {
            it[agentId] = id.value
            it[rootAgentId] = parent?.value ?: id.value
            it[parentAgentId] = parent?.value
            it[AgentsTable.completionStatus] = "success".takeIf { completed }
            it[cwdEnvironment] = "watchdog-test"
            it[cwdPath] = "."
            it[providerConfig] = AgentProviderConfig.Responses(providerId = "fixture", model = OpenAiModelId("test"))
        }
        if (parent == null) {
            SessionsTable.insert {
                it[rootAgentId] = id.value
                it[cwdEnvironment] = "watchdog-test"
                it[cwdPath] = "."
            }
        }
    }
    return PostgresAgentStorage.open(this, id)
}

internal suspend fun withIsolatedTurnPostgres(block: suspend (PostgresDatabase) -> Unit) {
    val env = requireCloudTestPostgres()
    val schema = "test_turn_${UUID.randomUUID().toString().replace("-", "")}"
    val config = env.config
    PostgresDatabase.open(config.copy(schema = "public"), env.credentials).use { admin ->
        admin.transaction { exec("CREATE SCHEMA $schema") }
        try {
            PostgresDatabase.open(config.copy(schema = schema), env.credentials).use { database ->
                initializeKodexPostgresSchema(database)
                block(database)
            }
        } finally {
            admin.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}
