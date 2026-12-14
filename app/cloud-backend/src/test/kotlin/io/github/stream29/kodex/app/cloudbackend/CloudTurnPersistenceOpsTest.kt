package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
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
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.insert
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The existing Gradle storage slice selects all cloudTurnControlEndToEndTest* suites.
val cloudTurnControlEndToEndTestPersistenceOps by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }

    test("postgresWatchdogSnapshotStates") { postgresWatchdogSnapshotStates(adminPool()) }
    test("postgresWatchdogReconcilesExpiredTurns") { postgresWatchdogReconcilesExpiredTurns(adminPool()) }

    test("outbox wakeups deliver background, schedule, and matching await timeouts to completed subagents without completion gating") {
        withIsolatedTurnPostgres(adminPool()) { database ->
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(nowMs = { 0L }, onWakeup = { wakeups += it }).use { turns ->
                val root = database.seedTurnTestAgent(AgentId(100))
                val idleStorage = database.seedTurnTestAgent(AgentId(101), parent = root.agentId, completed = true)
                val activeStorage = database.seedTurnTestAgent(AgentId(102), parent = root.agentId, completed = true)
                val awaitRecord = PendingAwait("await-open", arguments = AwaitEventArguments(listOf(AwaitEventInput.UserMessage), "wait"))
                idleStorage.appendWatchdogHistory(UnstableSnapshot(listOf(awaitRecord)))
                activeStorage.appendWatchdogHistory(UnstableSnapshot(listOf(awaitRecord)))
                turns.startTurn(activeStorage.agentId, TurnLeaseId("active-completion"))

                database.jdbcDataSource.connection.use { connection ->
                    suspend fun deliver(id: AgentId, control: TurnControl) {
                        val entry = WakeupOutboxEntry(id, control.commandId, TurnControlJson.encodeToJsonElement(
                            TurnControl.serializer(), control,
                        ))
                        deliverCloudEventWakeup(connection, entry, turns)
                    }

                    for (storage in listOf(idleStorage, activeStorage)) {
                        val id = storage.agentId
                        val state = turns.getTurnState(id)
                        val head = storage.currentHead()
                        val background = TurnControl.Steer(
                            "background-${id.value}", head.revertClock, listOf(StableTerminalExitedEvent(17, "worker", "exit 0", 0)),
                        )
                        repeat(2) { deliver(id, background) }
                        val staleTimeout = TurnControl.AwaitTimeout("await-stale-${id.value}", head.revertClock, "missing-call")
                        deliver(id, staleTimeout)
                        val matchingTimeout = TurnControl.AwaitTimeout("await-match-${id.value}", head.revertClock, awaitRecord.callId)
                        repeat(2) { deliver(id, matchingTimeout) }
                        val scheduled = TurnControl.Steer(
                            "schedule-${id.value}", head.revertClock, listOf(StableScheduleEvent(1L, "nightly")),
                        )
                        repeat(2) { deliver(id, scheduled) }
                        assertEquals(listOf(background, matchingTimeout, scheduled), turns.listControlsWithVersion(id).commands)
                        assertEquals(state, turns.getTurnState(id))
                    }
                }
                assertEquals(listOf(idleStorage.agentId), wakeups)
            }
        }
    }
}

internal suspend fun postgresWatchdogSnapshotStates(
    adminPool: CloudPostgresAdminPool? = null,
) = withIsolatedTurnPostgres(adminPool) { database ->
    val storage = database.seedTurnTestAgent(AgentId(1))
    storage.initialize(seedTurnTestSettings())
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
    storage.appendWatchdogHistory(watchdogSettings(), StableSummaryCompaction("summary"))
    checkSnapshot("Compacted", WatchdogAgentPhase.Parked)

    val compacted = storage.currentMainTrackFrontier()
    storage.createAskUser(WatchdogQuestions)
    assertEquals(compacted.mainTrackIndex + 1, storage.currentHead().headIndex)
    assertEquals(storage.currentHead(), readCloudAgentFrontier(database, database.ioDispatcher, storage.agentId))
    assertEquals(compacted, storage.currentMainTrackFrontier())
    checkSnapshot("Compacted with a later AskUser commit", WatchdogAgentPhase.Parked)

    val (_, errorFrontier) = storage.beginTurn()
    storage.appendWatchdogHistory(StableError("boom"))
    val errorSnap = assertNotNull(inspectPostgresAgentSnapshot(database, storage.agentId))
    assertEquals(WatchdogAgentPhase.Parked, errorSnap.phase)
    assertTrue(errorSnap.isError)
    assertEquals(errorFrontier.turnClock, errorSnap.lastErrorTurnClock)

    storage.appendWatchdogHistory(StableUserMessage(listOf(ContentItem.InputText("retry"))))
    val recoveredSnap = assertNotNull(inspectPostgresAgentSnapshot(database, storage.agentId))
    assertEquals(WatchdogAgentPhase.NeedsResume, recoveredSnap.phase)
    assertFalse(recoveredSnap.isError)
    assertNull(recoveredSnap.lastErrorTurnClock)
}

internal suspend fun postgresWatchdogReconcilesExpiredTurns(
    adminPool: CloudPostgresAdminPool? = null,
) = withIsolatedTurnPostgres(adminPool) { database ->
    val parked = database.seedTurnTestAgent(AgentId(1))
    parked.appendWatchdogHistory(StableSummaryCompaction("summary"))
    val cancelling = database.seedTurnTestAgent(AgentId(2), parent = parked.agentId, completed = true)
    val request = StableUserMessage(listOf(ContentItem.InputText("interrupted request")))
    cancelling.appendWatchdogHistory(request)
    val interrupted = database.seedTurnTestAgent(AgentId(3))
    interrupted.revertTo(interrupted.currentHead().revertClock, interrupted.currentMainTrackFrontier().turnClock, -1)
    interrupted.appendWatchdogHistory(seedTurnTestSettings(), request)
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

internal fun watchdogSettings(): KodexAgentSettings = KodexAgentSettings(
    cwd = AgentCwd("watchdog-test", "."),
    runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "fixture", model = OpenAiModelId("test"))),
)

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

internal fun seedTurnTestSettings(): KodexAgentSettings = KodexAgentSettings(
    cwd = AgentCwd("watchdog-test", "."),
    runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "fixture", model = OpenAiModelId("test"))),
    requestUserInputMode = RequestUserInputMode.AskUser,
)

internal suspend fun withIsolatedTurnPostgres(
    adminPool: CloudPostgresAdminPool? = null,
    block: suspend (PostgresDatabase) -> Unit,
) {
    withIsolatedPostgresSchema(
        adminPool = adminPool,
        schemaPrefix = "test_turn",
        enableReadOnlyPool = false,
        maxAppPoolSize = 4,
        initializeSchema = { database ->
            withContext(Dispatchers.IO) {
                initializeKodexPostgresSchema(database)
            }
        },
    ) { database, _ ->
        block(database)
    }
}
