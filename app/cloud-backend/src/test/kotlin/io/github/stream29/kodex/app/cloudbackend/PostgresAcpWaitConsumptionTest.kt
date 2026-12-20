package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.composition.AcpProviderFactory
import io.github.stream29.kodex.agentsession.AgentControlOperations
import io.github.stream29.kodex.agentsession.InvocationVerifierPort
import io.github.stream29.kodex.agentsession.StreamingContentReader
import io.github.stream29.kodex.agentsession.asTimelineHeadBus
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.app.backend.persistence.handleCloudTurnWakeup
import io.github.stream29.kodex.app.backend.persistence.sealAndInspectPostgresAgentSnapshot
import io.github.stream29.kodex.cli.server.core.CliEngine
import io.github.stream29.kodex.cli.server.core.CliHandlers
import io.github.stream29.kodex.cli.server.streaming.registerCliEventAwaitCommand
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.scheduler.contract.JobRef
import io.github.stream29.kodex.scheduler.postgres.withJobs
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import java.sql.Connection
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow

private fun PostgresDatabase.managedCli(turns: TurnStore) = CliEngine(CliHandlers().apply {
    registerCliEventAwaitCommand(this@managedCli, turns, { true }) { _, _ -> error("Expected a managed wait") }
})

private suspend fun TurnStore.bindPrompt(agent: AgentId, turn: TurnClock): TurnLease {
    val lease = startTurn(agent, TurnLeaseId("managed"))
    val active = TurnState.Active(lease.leaseId)
    assertTrue(transitionTurnState(agent, active, active.copy(turnClock = turn)))
    assertEquals(1L, advancePromptSeq(agent, lease.leaseId, turn, listControlsWithVersion(agent).version))
    return lease
}

private val acpSettings = KodexAgentSettings(
    cwd = AgentCwd("test", "/"), runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("native")),
)

private fun controlOpsFor(sessions: PostgresKodexSessionRepository): AgentControlOperations =
    AgentControlOperations(
        sessions = sessions,
        turnStore = sessions.turnStore,
        controls = AgentControlSubmission(
            object : AgentControlTargetPort {
                override suspend fun exists(agentId: AgentId): Boolean = sessions.getAgentRecord(agentId) != null
                override suspend fun currentRevertClock(agentId: AgentId): RevertClock? =
                    sessions.getAgentStorage(agentId)?.currentHead()?.revertClock
            },
            sessions.turnStore,
        ),
        streaming = StreamingContentReader { _, _ -> emptyFlow() },
        invocations = InvocationVerifierPort { _, _ -> true },
        headBus = sessions.turnStore.asTimelineHeadBus(),
    )

private fun PostgresDatabase.outboxSteersFor(agent: AgentId): List<TurnControl.Steer> = transaction {
    (connection.connection as Connection).prepareStatement(
        "SELECT payload_json FROM pg_wakeup_outbox WHERE agent_id = ? ORDER BY id ASC",
    ).use { stmt ->
        stmt.setInt(1, agent.value)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    val cmd = TurnControlJson.decodeFromString(TurnControl.serializer(), rs.getString(1))
                    if (cmd is TurnControl.Steer) add(cmd)
                }
            }
        }
    }
}

private class CountingFinishProvider(private val calls: AtomicInteger) : AgentLlmProvider {
    override val switchCodec = object : SwitchCodec {
        override fun canReuseContinuation(
            source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings,
        ): Boolean = false
        override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean = true
    }

    override suspend fun requestLlm(host: ProviderHost, turn: ProviderTurn, prefix: AgentContextPrefixSource): RequestFinish {
        calls.incrementAndGet()
        host.commit(host.currentFrontier(), listOf(Completed.Success))
        return RequestFinish.Finish
    }

    override suspend fun compact(
        host: ProviderHost, prefix: AgentContextPrefixSource, trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase,
    ): Long = error("Unexpected compaction")

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Long =
        error("Unexpected tool completion")
}

private class TimeoutProvider(private val enqueue: suspend (MainTrackFrontier, Long) -> Unit) : AgentLlmProvider {
    private var sent = false
    override val switchCodec = object : SwitchCodec {
        override fun canReuseContinuation(
            source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings,
        ): Boolean = false
        override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean = true
    }

    override suspend fun requestLlm(host: ProviderHost, turn: ProviderTurn, prefix: AgentContextPrefixSource): RequestFinish {
        if (!sent) {
            sent = true
            enqueue(host.currentFrontier(), host.advancePromptSeq())
            return RequestFinish.Deferred
        }
        host.commit(host.currentFrontier(), listOf(Completed.Success))
        return RequestFinish.Finish
    }

    override suspend fun compact(
        host: ProviderHost, prefix: AgentContextPrefixSource, trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase,
    ): Long = error("Unexpected compaction")

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Long =
        error("Unexpected tool completion")
}

internal val postgresAcpWaitConsumptionTest by testSuite(testConfig = integrationConfig) {
    test("first retained fact in request order returns stdout and retracts earlier registrations without cancelling") {
        withAgentTree { db, sessions, root, child ->
            val source = PostgresAgentStorage.open(db, child)
            val previous = source.beginTurn().second
            source.commitIfAt(previous.revertClock, previous.turnClock, previous.mainTrackIndex, listOf(Completed.Success))
            assertTrue(source.stopTurn(previous.turnClock))
            val stopped = DynamicEventId.Stopped(child, previous.turnClock).encode()
            val pending = DynamicEventId.Completed(root).encode()
            val host = PostgresAgentStorage.open(db, root)
            val turn = host.beginTurn().second
            val turns = sessions.turnStore
            val lease = turns.bindPrompt(root, turn.turnClock)
            val result = db.managedCli(turns).waitResult(
                "event", "await", "--event", pending, "--event", stopped, "--event", DynamicEventId.Completed(child).encode(),
                "--timeout", "60", caller = root,
            )
            assertEquals(0, result.exitCode, result.stderr)
            assertTrue(stopped in result.stdout)
            assertTrue(assertNotNull(db.event(pending)).listeners.isEmpty())
            assertEquals(TurnPhase.Running, assertIs<TurnState.Active>(turns.getTurnState(root)).phase)
            assertTrue(turns.finishTurnIfIdle(root, lease.leaseId))
        }
    }

    test("disconnect removes the prompt listener and its timeout without suppressing owner delivery") {
        withAgentTree { db, sessions, root, child -> coroutineScope {
            val host = PostgresAgentStorage.open(db, root)
            val frontier = host.beginTurn().second
            val turns = sessions.turnStore
            turns.bindPrompt(root, frontier.turnClock)
            val id = DynamicEventId.Completed(child).encode()
            val anchor = AwaitTimeoutAnchor.Acp(frontier.revertClock.value, frontier.turnClock.value, 1L, listOf(id))
            val ref = JobRef(AwaitTimeoutJob, AwaitTimeoutJob.key(AwaitTimeoutJobPayload(root, anchor)))
            val stream = launch { db.managedCli(turns).waitResult("event", "await", "--event", id, "--timeout", "60", caller = root) }
            withTimeout(5.seconds) { while (root !in db.event(id)?.listeners.orEmpty()) delay(10) }
            assertNotNull(db.transaction { withJobs { inspect(ref) } })
            stream.cancelAndJoin()
            assertTrue(assertNotNull(db.event(id)).listeners.isEmpty())
            assertNull(db.transaction { withJobs { inspect(ref) } })
            val source = PostgresAgentStorage.open(db, child)
            val next = source.beginTurn().second
            source.commitIfAt(next.revertClock, next.turnClock, next.mainTrackIndex, listOf(Completed.Success))
            assertEquals(root, db.event(id)?.payload?.ownerAgentId)
        } }
    }

    for (occurred in listOf(true, false)) {
        test("ACP timeout checks PG before committing a timeout (occurred=$occurred)") {
            lateinit var provider: TimeoutProvider
            withAgentTree(acp = AcpProviderFactory { _, _, _, _ -> provider }) { db, sessions, _, child ->
                val turns = sessions.turnStore
                val agent = sessions.create(acpSettings.cwd, acpSettings.runner.providerConfig)
                val storage = PostgresAgentStorage.open(db, agent)
                storage.commitInitial(storage.currentHead().revertClock, listOf(acpSettings), Clock.System.now())
                val source = PostgresAgentStorage.open(db, child)
                val previous = source.beginTurn().second
                val id = DynamicEventId.Stopped(child, previous.turnClock).encode()
                provider = TimeoutProvider { frontier, seq ->
                    db.transaction { PostgresEventLedger(this, db.schema).listen(id, agent) }
                    if (occurred) assertTrue(source.stopTurn(previous.turnClock))
                    val anchor = AwaitTimeoutAnchor.Acp(frontier.revertClock.value, frontier.turnClock.value, seq, listOf(id))
                    turns.enqueueControl(agent, TurnControl.AwaitTimeout("timeout", frontier.revertClock, anchor))
                }
                val start = StableUserMessage(listOf(ContentItem.InputText("start")))
                turns.enqueueControl(agent, TurnControl.Steer("start", storage.currentHead().revertClock, listOf(start)))
                withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(agent)).drainControls() }
                val work = storage.getCommitsIn(1L..storage.latestIndex(), setOf(CommitType.WorkEvent)).map { it.commit }
                if (occurred) assertEquals(id, assertIs<Work.Event.DynamicEventObserved>(work.single()).eventId)
                else assertEquals(listOf(id), assertIs<Work.Event.AwaitTimedOut>(work.single()).eventIds)
                assertTrue(assertNotNull(db.event(id)).listeners.isEmpty())
            }
        }
    }

    test("Watchdog hands off a queue-less Stop and invalidates the unfenced ACP continuation") {
        val now = AtomicLong(10)
        withAgentTree(nowMs = now::get) { db, sessions, _, _ -> coroutineScope {
            val agent = sessions.create(acpSettings.cwd, acpSettings.runner.providerConfig)
            val storage = PostgresAgentStorage.open(db, agent)
            storage.commitInitial(storage.currentHead().revertClock, listOf(acpSettings), Clock.System.now())
            val frontier = storage.beginTurn().second
            val index = storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                listOf(Continuation.Acp("native", acpSettings.cwd, "external", 1L)))
            val turns = sessions.turnStore
            val lease = turns.bindPrompt(agent, frontier.turnClock)
            assertEquals(StopResult.Requested, turns.signalCancel(agent, lease.leaseId))
            now.set(lease.deadlineEpochMs + 1)
            val watchdog = TurnWatchdog(turns) { sealAndInspectPostgresAgentSnapshot(db, it) }
            assertEquals(1, watchdog.reconcileExpired())
            handleCloudTurnWakeup(agent, turns, sessions, this)
            val group = storage.getCommitExact(storage.latestIndex()).map { it.commit }
            assertEquals(Continuation.Invalid("cancel_unfenced", index), group.filterIsInstance<Continuation.Invalid>().single())
            assertTrue(group.filterIsInstance<Completed.Failure>().single().wasCancelled)
            assertEquals(TurnState.NotActive, turns.getTurnState(agent))
        } }
    }

    test("end-to-end parked AwaitPending Stop settles subagent offline, preserves Owner outbox, notifies parent, and allows re-await after in-flight listener drop") {
        val providerCalls = AtomicInteger(0)
        withAgentTree(acp = AcpProviderFactory { _, _, _, _ -> CountingFinishProvider(providerCalls) }) { db, sessions, root, child ->
            val ops = controlOpsFor(sessions)
            val childStorage = PostgresAgentStorage.open(db, child)
            val rootStorage = PostgresAgentStorage.open(db, root)

            // Create a third observer event that already occurred (dead-letter / un-relayed outbox case).
            val rootTurn = rootStorage.beginTurn().second
            val targetEvent = DynamicEventId.Stopped(root, rootTurn.turnClock).encode()

            val childTurn = childStorage.beginTurn().second
            val termRef = EnvironmentTerminalRef.forAgent(child.value, 1L)
            val awaitCall = PendingAwait(
                callId = "child-aw-1",
                arguments = AwaitEventArguments("wait root", 60, eventIds = listOf(targetEvent)),
                timeoutAt = Clock.System.now() + 60.seconds,
            )
            val termAwait = PendingSpawnTerminalAwait(
                callId = "child-term-1",
                arguments = SpawnTerminalArguments("sleep 60", "offline-term", 60, notifyOnExit = false),
                terminalId = termRef,
                startedAt = Clock.System.now(),
                timeoutAt = Clock.System.now() + 60.seconds,
            )
            val pendingIdx = childStorage.commitIfAt(
                childTurn.revertClock,
                childTurn.turnClock,
                childTurn.mainTrackIndex,
                listOf(Snapshot.PendingTools(listOf(awaitCall, termAwait))),
            )
            assertTrue(childStorage.stopTurn(childTurn.turnClock))

            // Emit targetEvent so pending_events.payload IS NOT NULL and unclaimed listener row exists in outbox.
            assertTrue(rootStorage.stopTurn(rootTurn.turnClock))
            assertTrue(db.outboxSteersFor(child).any { it.commandId == "event:$targetEvent:$child" })

            // Snapshot projects exact pendingSnapshotIndex for the parked subagent.
            val head = childStorage.currentHead()
            val core = assertIs<AgentSnapshotResult.Core>(ops.snapshot(child, AgentSnapshotQuery.Core(head))).core
            assertEquals(pendingIdx, core.pendingSnapshotIndex)

            // Execute parked Stop via AgentControlOperations.stop without any daemon connection.
            assertEquals(
                StopResult.SettledParked,
                ops.stop(child, AgentControlStopRequest(epoch = head.revertClock, pendingSnapshotIndex = pendingIdx)),
            )
            assertEquals(TurnState.NotActive, sessions.turnStore.getTurnState(child))
            assertEquals(childTurn.turnClock, childStorage.currentMainTrackFrontier().turnClock)
            assertEquals(
                AgentState.Completed.Failure("Turn cancelled.", cancelled = true),
                childStorage.getStateAt(head.revertClock, childStorage.latestIndex()),
            )
            // Pure-listener outbox row was cleaned up in the same transaction; parent received SubagentCompleted(Failure).
            assertTrue(db.outboxSteersFor(child).none { it.commandId == "event:$targetEvent:$child" })
            val parentCompleted = db.outboxSteersFor(root)
                .flatMap { it.events }
                .filterIsInstance<StableSubagentCompletedEvent>()
                .single { it.childAgentId == child }
            assertEquals(AgentCompletionOutcome.Failure, parentCompleted.outcome)
            assertEquals("Turn cancelled.", parentCompleted.errorMessage)

            // Repeat Stop returns NoActiveWork.
            assertEquals(
                StopResult.NoActiveWork,
                ops.stop(child, AgentControlStopRequest(epoch = head.revertClock, pendingSnapshotIndex = pendingIdx)),
            )

            // Now test in-flight pure-listener DynamicEventObserved arriving on an ACP-configured agent after Parked Stop,
            // verifying it is silently dropped without calling provider, without advancing turn_clock, and without writing source_event_id,
            // and that a subsequent await_event on the same event still resolves cleanly!
            val agent = sessions.create(acpSettings.cwd, acpSettings.runner.providerConfig)
            val agentStorage = PostgresAgentStorage.open(db, agent)
            agentStorage.commitInitial(agentStorage.currentHead().revertClock, listOf(acpSettings), Clock.System.now())
            val t1 = agentStorage.beginTurn().second
            val agentPendingIdx = agentStorage.addPendingIfAt(
                t1.revertClock,
                t1.turnClock,
                PendingAwait("aw-acp-1", arguments = AwaitEventArguments("wait", 60, eventIds = listOf(targetEvent)), timeoutAt = Clock.System.now() + 60.seconds),
                Clock.System.now(),
            )
            assertTrue(agentStorage.stopTurn(t1.turnClock))
            assertEquals(
                StopResult.SettledParked,
                ops.stop(agent, AgentControlStopRequest(epoch = t1.revertClock, pendingSnapshotIndex = agentPendingIdx)),
            )
            val settledIndex = agentStorage.latestIndex()

            // Simulate an already-claimed in-flight pure-listener wakeup arriving in TurnStore after Parked Stop.
            val sourceId = "event:$targetEvent:$agent"
            sessions.turnStore.enqueueControl(
                agent,
                TurnControl.Steer(
                    commandId = "$sourceId:inflight",
                    events = listOf(Work.Event.DynamicEventObserved(targetEvent, "Agent stopped")),
                    sourceEventId = sourceId,
                    ownerAgentId = null,
                ),
            )
            withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(agent)).drainControls() }

            assertEquals(0, providerCalls.get())
            assertEquals(t1.turnClock, agentStorage.currentMainTrackFrontier().turnClock)
            assertEquals(settledIndex, agentStorage.latestIndex())
            assertTrue(agentStorage.findCommittedSourceEventIds(setOf(sourceId), t1.revertClock).isEmpty())

            // Re-awaiting the same event later still fires and resolves with EventOutcome.Occurred!
            val t2 = agentStorage.beginTurn().second
            agentStorage.addPendingIfAt(
                t2.revertClock,
                t2.turnClock,
                PendingAwait("aw-acp-2", arguments = AwaitEventArguments("wait again", 60, eventIds = listOf(targetEvent)), timeoutAt = Clock.System.now() + 60.seconds),
                Clock.System.now(),
            )
            assertTrue(agentStorage.stopTurn(t2.turnClock))
            val immediateOutbox = db.outboxSteersFor(agent).last { it.commandId == sourceId }
            sessions.turnStore.enqueueControl(agent, immediateOutbox)
            withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(agent)).drainControls() }

            assertEquals(1, providerCalls.get())
            val settledAwait = agentStorage.getCommitsIn(1L..agentStorage.latestIndex(), setOf(CommitType.WorkCompletedTool))
                .map { it.commit }
                .filterIsInstance<StableAwait>()
                .last { it.callId == "aw-acp-2" }
            val output = assertIs<StableAwaitEventResult.Output>(settledAwait.result).value
            assertEquals(targetEvent, output.eventId)
            assertFalse(output.interrupted)
            assertFalse(output.timedOut)
        }
    }

    test("end-to-end built-in and ACP native AskUser are excluded from pendingSnapshotIndex and parked Stop") {
        withAgentTree { db, sessions, root, child ->
            val ops = controlOpsFor(sessions)
            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Confirm", "Continue?")))
            val answer = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))

            // 1. Root agent parked in AwaitPending + built-in AskUser -> excluded until answered.
            val rootStorage = PostgresAgentStorage.open(db, root)
            val rt = rootStorage.beginTurn().second
            val rootPendingIdx = rootStorage.addPendingIfAt(
                rt.revertClock,
                rt.turnClock,
                PendingAwait("root-aw", arguments = AwaitEventArguments("wait", 60), timeoutAt = Clock.System.now() + 60.seconds),
                Clock.System.now(),
            )
            assertTrue(rootStorage.stopTurn(rt.turnClock))
            val rootAsk = rootStorage.createAskUser(questions, Clock.System.now(), AskUserDeliveryMode.SteerTurn, rt.revertClock)
            assertNull(
                assertIs<AgentSnapshotResult.Core>(ops.snapshot(root, AgentSnapshotQuery.Core(rootStorage.currentHead())))
                    .core.pendingSnapshotIndex,
            )
            assertEquals(
                StopResult.NoActiveWork,
                ops.stop(root, AgentControlStopRequest(epoch = rt.revertClock, pendingSnapshotIndex = rootPendingIdx)),
            )

            // 2. Subagent parked in AwaitPending + ACP native AskUser -> excluded even though Core.ask is null for subagent.
            val childStorage = PostgresAgentStorage.open(db, child)
            val ct = childStorage.beginTurn().second
            val childPendingIdx = childStorage.addPendingIfAt(
                ct.revertClock,
                ct.turnClock,
                PendingAwait("child-aw", arguments = AwaitEventArguments("wait", 60), timeoutAt = Clock.System.now() + 60.seconds),
                Clock.System.now(),
            )
            assertTrue(childStorage.stopTurn(ct.turnClock))
            childStorage.createAskUser(
                questions,
                Clock.System.now(),
                AskUserDeliveryMode.SteerTurn,
                ct.revertClock,
                AskUserSource.AcpNative("ext-acp-1", "native-ask-1"),
            )
            val childCore = assertIs<AgentSnapshotResult.Core>(
                ops.snapshot(child, AgentSnapshotQuery.Core(childStorage.currentHead())),
            ).core
            assertNull(childCore.ask)
            assertNull(childCore.pendingSnapshotIndex)
            assertEquals(
                StopResult.NoActiveWork,
                ops.stop(child, AgentControlStopRequest(epoch = ct.revertClock, pendingSnapshotIndex = childPendingIdx)),
            )

            // 3. Answering root's AskUser restores pendingSnapshotIndex and allows parked Stop.
            rootStorage.answerAskUser(rootAsk.askId, answer, Clock.System.now(), rt.revertClock)
            assertEquals(
                rootPendingIdx,
                assertIs<AgentSnapshotResult.Core>(ops.snapshot(root, AgentSnapshotQuery.Core(rootStorage.currentHead())))
                    .core.pendingSnapshotIndex,
            )
            assertEquals(
                StopResult.SettledParked,
                ops.stop(root, AgentControlStopRequest(epoch = rt.revertClock, pendingSnapshotIndex = rootPendingIdx)),
            )
        }
    }

    test("ACP timeout reconciliation uses per-commit completion key, deduplicates with emit in both orders, and delivers subsequent completions") {
        lateinit var activeProvider: AgentLlmProvider
        withAgentTree(acp = AcpProviderFactory { _, _, _, _ -> activeProvider }) { db, sessions, _, _ ->
            val turns = sessions.turnStore
            val parent = sessions.create(acpSettings.cwd, acpSettings.runner.providerConfig)
            val parentStorage = PostgresAgentStorage.open(db, parent)
            parentStorage.commitInitial(parentStorage.currentHead().revertClock, listOf(acpSettings), Clock.System.now())
            val child = sessions.spawnSubagent(
                parent,
                acpSettings.copy(name = "child"),
                StableUserMessage(listOf(ContentItem.InputText("acp child task"))),
            ).agentId
            val childStorage = PostgresAgentStorage.open(db, child)
            val completedId = DynamicEventId.Completed(child).encode()

            // Phase 1: consumeAcpTimeout reconciles source1 before emit's outbox steer reaches TurnStore.
            lateinit var source1: String
            activeProvider = TimeoutProvider { frontier, seq ->
                val c1 = childStorage.beginTurn().second
                childStorage.commitIfAt(c1.revertClock, c1.turnClock, c1.mainTrackIndex, listOf(Completed.Failure("acp-r1")))
                assertTrue(childStorage.stopTurn(c1.turnClock))
                source1 = assertNotNull(assertIs<DynamicEventBody.SubagentCompleted>(db.event(completedId)?.payload?.body).sourceEventId)
                val anchor = AwaitTimeoutAnchor.Acp(frontier.revertClock.value, frontier.turnClock.value, seq, listOf(completedId))
                turns.enqueueControl(parent, TurnControl.AwaitTimeout("acp-to-1", frontier.revertClock, anchor))
            }
            turns.enqueueControl(
                parent,
                TurnControl.Steer("acp-start-1", parentStorage.currentHead().revertClock, listOf(StableUserMessage(listOf(ContentItem.InputText("start-1"))))),
            )
            withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(parent)).drainControls() }

            val key1 = "event:$source1:$parent"
            val afterPhase1 = parentStorage.getCommitsIn(1L..parentStorage.latestIndex(), setOf(CommitType.IndexEventSteer))
                .map { it.commit }
                .filterIsInstance<StableSubagentCompletedEvent>()
            assertEquals(1, afterPhase1.size)
            assertEquals(AgentCompletionOutcome.Failure, afterPhase1.single().outcome)
            assertEquals("acp-r1", afterPhase1.single().errorMessage)
            assertEquals(completedId, afterPhase1.single().completionEventId)
            assertEquals(setOf(key1), parentStorage.findCommittedSourceEventIds(setOf(key1)))

            // Replaying emit's outbox steer for source1 after consumeAcpTimeout already committed key1 must not duplicate or re-invoke provider.
            val steer1 = db.outboxSteersFor(parent).single { it.commandId == key1 }
            val replayCalls = AtomicInteger(0)
            activeProvider = CountingFinishProvider(replayCalls)
            turns.enqueueControl(parent, steer1, ControlDeduplicationScope.System)
            withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(parent)).drainControls() }
            assertEquals(0, replayCalls.get())
            assertEquals(
                1,
                parentStorage.getCommitsIn(1L..parentStorage.latestIndex(), setOf(CommitType.IndexEventSteer))
                    .map { it.commit }
                    .filterIsInstance<StableSubagentCompletedEvent>().size,
            )

            // Phase 2: child completes again with source2; emit arrives first, then consumeAcpTimeout fires for the same completedId.
            val c2 = childStorage.beginTurn().second
            childStorage.commitIfAt(c2.revertClock, c2.turnClock, c2.mainTrackIndex, listOf(Completed.Success))
            assertTrue(childStorage.stopTurn(c2.turnClock))
            val source2 = assertNotNull(assertIs<DynamicEventBody.SubagentCompleted>(db.event(completedId)?.payload?.body).sourceEventId)
            assertNotEquals(source1, source2)
            val key2 = "event:$source2:$parent"
            val steer2 = db.outboxSteersFor(parent).single { it.commandId == key2 }

            activeProvider = TimeoutProvider { frontier, seq ->
                val anchor = AwaitTimeoutAnchor.Acp(frontier.revertClock.value, frontier.turnClock.value, seq, listOf(completedId))
                turns.enqueueControl(parent, TurnControl.AwaitTimeout("acp-to-2", frontier.revertClock, anchor))
            }
            turns.enqueueControl(parent, steer2, ControlDeduplicationScope.System)
            withTimeout(10.seconds) { assertNotNull(sessions.newRuntime(parent)).drainControls() }

            val afterPhase2 = parentStorage.getCommitsIn(1L..parentStorage.latestIndex(), setOf(CommitType.IndexEventSteer))
                .map { it.commit }
                .filterIsInstance<StableSubagentCompletedEvent>()
            assertEquals(2, afterPhase2.size)
            assertEquals(listOf(AgentCompletionOutcome.Failure, AgentCompletionOutcome.Success), afterPhase2.map { it.outcome })
            assertEquals(setOf(key1, key2), parentStorage.findCommittedSourceEventIds(setOf(key1, key2)))
            assertTrue(parentStorage.findCommittedSourceEventIds(setOf(completedId, "event:$completedId:$parent")).isEmpty())
        }
    }
}
