package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.composition.AcpProviderFactory
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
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
import io.github.stream29.kodex.scheduler.contract.JobRef
import io.github.stream29.kodex.scheduler.postgres.withJobs
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*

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
}
