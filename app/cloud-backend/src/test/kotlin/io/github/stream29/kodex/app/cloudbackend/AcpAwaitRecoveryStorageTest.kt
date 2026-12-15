package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.postgres.*
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.*
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.CliEventWaits
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.homeEventReader
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.single
import org.jetbrains.exposed.v1.jdbc.insert
import java.io.IOException
import java.sql.Connection
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private class AcpRecoveryFixture(
    val db: PostgresDatabase,
    val turns: TurnStore,
    val storage: PostgresAgentStorage,
    val prompt: AcpPromptScope,
    val stopped: String,
) {
    val agent = storage.agentId
    val waits = EventAwaitAttachmentStore(db)
    private val principal = "agent:${agent.value}"

    suspend fun attach(targets: List<String> = emptyList()): RegisterAcpWaitResult.Attached {
        val wait = assertIs<RegisterAcpWaitResult.Attached>(waits.registerAcpWait(
            principal, agent, prompt.epoch, prompt.turnClock, prompt.leaseId.value, prompt.promptSeq,
            prompt.invocationId, prompt.attachmentGeneration, targets, 60.seconds, homeEventReader, "original",
        ))
        assertEquals(AcpWaitArmResult.Armed,
            turns.armOrResumeAcpWait(agent, prompt, wait.record.awaitId, wait.ticket, wait.remainingActiveMs))
        assertEquals(setOf(wait.record.awaitId), turns.inspectControlsAndAcpScope(agent, prompt).liveAwaitIds)
        return wait
    }

    suspend fun resume(id: AwaitId, version: Long, handle: String) =
        waits.resumeOrClaimWait(id, version, principal, handle) { row, host ->
            row.agentId == agent && row.epoch == prompt.epoch && row.turnClock == prompt.turnClock &&
                row.leaseId == prompt.leaseId.value && row.promptSeq == prompt.promptSeq &&
                host == AcpHostBinding(prompt.invocationId, prompt.attachmentGeneration)
        }

    suspend fun assertFenced(id: AwaitId, old: AcpWaitTicket) {
        assertFalse(waits.heartbeatWait(id, old).renewed)
        assertFalse(waits.disconnectAttachment(id, old))
        assertEquals(AcpWaitHeartbeatResult.RejectedNotLive, turns.heartbeatAcpWait(agent, prompt, id, old, 30_000))
        assertEquals(AcpWaitArmResult.RejectedStaleTicket, turns.armOrResumeAcpWait(agent, prompt, id, old, 30_000))
    }

    suspend fun releasePrompt() {
        turns.releaseAndWake(agent, prompt.leaseId)
        assertTrue(storage.stopTurn(prompt.turnClock, prompt.leaseId.value).transitioned)
    }
}

private suspend fun withAcpRecovery(
    stack: ManagedTwoPieceStack,
    admin: CloudPostgresAdminPool,
    block: suspend AcpRecoveryFixture.() -> Unit,
) {
    withIsolatedCloudStorage(adminPool = admin, services = stack, prefix = "acp_recovery", maxAppPoolSize = 3) { lease ->
        val db = lease.database
        val agent = AgentId(1)
        val cwd = AgentCwd(TurnControlDaemonId.value, "/acp")
        val config = AgentProviderConfig.Acp("recovery")
        db.suspendTransaction {
            assertEquals(17, (connection.connection as Connection).metaData.databaseMajorVersion)
            AgentsTable.insert {
                it[agentId] = agent.value
                it[rootAgentId] = agent.value
                it[cwdEnvironment] = TurnControlDaemonId.value
                it[cwdPath] = cwd.path
                it[providerConfig] = config
            }
            SessionsTable.insert {
                it[rootAgentId] = agent.value
                it[cwdEnvironment] = TurnControlDaemonId.value
                it[cwdPath] = cwd.path
            }
        }
        val storage = PostgresAgentStorage.open(db, agent)
        storage.initialize(KodexAgentSettings(cwd = cwd, runner = AgentRunnerSettings.Acp(config)))
        RedisTurnStore(client = lease.redis, keyPrefix = lease.turnKeyPrefix, wakeupStreamKey = lease.wakeupStreamKey,
            leaseTtlMs = 60_000L).use { turns ->
            withTimeout(30.seconds) {
                val prior = TurnLeaseId("prior")
                turns.startTurn(agent, prior)
                val (_, previous) = storage.beginTurn(prior.value, TurnClock(0))
                assertTrue(turns.finishTurnIfIdle(agent, prior))
                assertTrue(storage.stopTurn(previous.turnClock, prior.value).transitioned)
                val stopped = DynamicEventId.Stopped(agent, previous.turnClock).encode()
                val owner = TurnLeaseId("original")
                turns.startTurn(agent, owner)
                val (_, frontier) = storage.beginTurn(owner.value, previous.turnClock)
                val state = TurnState.Active(owner, frontier.turnClock, TurnPhase.RequestLlm())
                assertTrue(turns.transitionTurnState(agent, TurnState.Active(owner), state))
                val prompt = assertNotNull(turns.openAcpPromptScope(agent, state, 0, "invocation", Long.MAX_VALUE, frontier.revertClock))
                AcpRecoveryFixture(db, turns, storage, prompt, stopped).block()
            }
        }
    }
}

val acpAwaitRecoveryStorageTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val stack = testFixture { ManagedTwoPieceStack.fromEnvironment() }
    val admin = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }

    test("lost pause receipt leaves PG intact; expiry fences the old handle without creating a live client") {
        withAcpRecovery(stack(), admin()) {
            val wait = attach()
            val id = wait.record.awaitId
            val lost = object : TurnStore by turns {
                override suspend fun pauseAcpWait(agentId: AgentId, scope: AcpPromptScope, awaitId: AwaitId,
                    ticket: AcpWaitTicket): AcpWaitPauseResult {
                    assertEquals(AcpWaitPauseResult.Paused, turns.pauseAcpWait(agentId, scope, awaitId, ticket))
                    throw IOException("pause reply lost")
                }
            }
            val stream = CliEventWaits(waits, lost, CompletableDeferred(), null, 30.seconds, null, { true })
                .segment(wait.record, wait.ticket, ask = false, scope = prompt)
            assertNotNull(stream.onDisconnect)(false)
            assertEquals(wait.record, waits.readWaitRecord(id))
            assertEquals(0, waits.sweepAttachmentsAndRetention(turns))
            assertTrue(turns.inspectControlsAndAcpScope(agent, prompt).liveAwaitIds.isEmpty())
            assertEquals(AcpWaitHeartbeatResult.RejectedNotLive, turns.heartbeatAcpWait(agent, prompt, id, wait.ticket, 30_000))

            // Advance just the PG heartbeat deadline. The original grace deadline must survive repair.
            db.suspendTransaction {
                (connection.connection as Connection).prepareStatement(
                    "UPDATE event_awaits SET active_until = statement_timestamp() WHERE await_id = ?",
                ).use { it.setLong(1, id.value); assertEquals(1, it.executeUpdate()) }
            }
            val recovery = EventAwaitAttachmentStore(db)
            assertEquals(1, recovery.sweepAttachmentsAndRetention(turns))
            val offline = wait.record.copy(attachSeq = 2, attachHandle = null, activeUntil = null)
            assertEquals(offline, recovery.readWaitRecord(id))
            assertFenced(id, wait.ticket)
            assertEquals(0, recovery.sweepAttachmentsAndRetention(turns))
            assertTrue(turns.inspectControlsAndAcpScope(agent, prompt).liveAwaitIds.isEmpty())
            val claim = assertIs<ResumeEventAwaitResult.Claimed>(resume(id, 0, "new"))
            assertEquals(AcpWaitTicket(0, 3, "new"), claim.ticket)
            val droppedArm = object : TurnStore by turns {
                override suspend fun armOrResumeAcpWait(agentId: AgentId, scope: AcpPromptScope, awaitId: AwaitId,
                    ticket: AcpWaitTicket, remainingActiveMs: Long): AcpWaitArmResult {
                    assertEquals(claim.ticket, ticket)
                    assertEquals(AcpWaitArmResult.Armed,
                        turns.armOrResumeAcpWait(agentId, scope, awaitId, ticket, remainingActiveMs))
                    throw IOException("arm reply lost")
                }
            }
            assertEquals(0, recovery.sweepAttachmentsAndRetention(droppedArm))
            assertEquals(setOf(id), turns.inspectControlsAndAcpScope(agent, prompt).liveAwaitIds)
            assertEquals(0, recovery.sweepAttachmentsAndRetention(turns))
            assertFenced(id, wait.ticket)
            assertEquals(setOf(id), turns.inspectControlsAndAcpScope(agent, prompt).liveAwaitIds)
            assertEquals(claim.record, recovery.readWaitRecord(id))
        }
    }

    test("two lost reconnect frames keep the cursor unclaimed; only a PG claim restores live before stale prompt recovery") {
        withAcpRecovery(stack(), admin()) {
            val wait = attach()
            val id = wait.record.awaitId
            val draining = CompletableDeferred<Unit>().apply { complete(Unit) }
            val segment = CliEventWaits(waits, turns, draining, null, 30.seconds, null, { true })
                .segment(wait.record, wait.ticket, ask = false, scope = prompt)
            val cut = assertIs<CliStreamFrame.Reconnect>(segment.frames.filterNotNull().single())
            assertEquals(CliResumeCursor.EventAwait(id.value, 1), cut.cursor)
            assertNotNull(segment.onDisconnect)(false)
            val offline = assertNotNull(waits.readWaitRecord(id))
            assertEquals(1L, offline.attachVersion)
            assertEquals(wait.ticket.attachSeq, offline.attachSeq)
            assertFalse(offline.attachClaimed)
            assertNull(offline.attachHandle)
            assertNull(offline.activeUntil)
            repeat(2) {
                val retry = assertIs<ResumeEventAwaitResult.PureReconnect>(resume(id, 0, "lost-$it"))
                assertEquals(id, retry.awaitId)
                assertEquals(1L, retry.nextAttachVersion)
                assertTrue(assertNotNull(retry.remainingMs) in 1L..60_000L)
                assertEquals(0, waits.sweepAttachmentsAndRetention(turns))
                assertEquals(offline, waits.readWaitRecord(id))
                assertTrue(turns.inspectControlsAndAcpScope(agent, prompt).liveAwaitIds.isEmpty())
            }
            val claim = assertIs<ResumeEventAwaitResult.Claimed>(resume(id, 1, "new"))
            assertEquals(AcpWaitTicket(1, 2, "new"), claim.ticket)
            assertFenced(id, wait.ticket)
            assertTrue(turns.inspectControlsAndAcpScope(agent, prompt).liveAwaitIds.isEmpty())
            val recovery = EventAwaitAttachmentStore(db)
            assertEquals(1, recovery.sweepAttachmentsAndRetention(turns))
            assertEquals(AcpWaitArmResult.AlreadyLiveSameTicket,
                turns.armOrResumeAcpWait(agent, prompt, id, claim.ticket, claim.remainingActiveMs))
            assertEquals(0, recovery.sweepAttachmentsAndRetention(turns))
            assertFenced(id, wait.ticket)
            assertEquals(claim.record, recovery.readWaitRecord(id))
            assertEquals(setOf(id), turns.inspectControlsAndAcpScope(agent, prompt).liveAwaitIds)

            coroutineScope {
                val listening = CompletableDeferred<Unit>()
                val recovered = CompletableDeferred<Unit>()
                val wakeups = flow {
                    listening.complete(Unit)
                    emit(recovered.await())
                }
                val original = CliEventWaits(waits, turns, CompletableDeferred(), wakeups, 30.seconds, null, { true })
                    .segment(claim.record, claim.ticket, ask = false, scope = prompt)
                val exit = async { original.frames.filterNotNull().single() }
                listening.await()
                releasePrompt()
                assertEquals(1, recovery.sweepAttachmentsAndRetention(turns))
                recovered.complete(Unit)
                assertEquals(CliStreamFrame.Exit(0), exit.await())
            }
            val closed = assertNotNull(recovery.readWaitRecord(id))
            assertNotNull(closed.consumedAt)
            assertNotNull(closed.retainUntil)
            assertNull(closed.attachHandle)
            assertTrue(storage.listUnconsumedAcpWaits().isEmpty())
            assertIs<AcpScopeArbitrationResult.SealedEmpty>(turns.arbitrateAcpPromptScope(
                agent, AcpScopeArbitrationMode.RecoverStaleScope(prompt, setOf(id))))
            assertEquals(DynamicEventErrorCode.CursorExpired, assertFailsWith<DynamicEventException> {
                resume(id, 1, "too-late")
            }.code)
        }
    }

    test("sealed winner survives lease change and a failed write; lost commit receipt replays once and ACK removes only the proof") {
        withAcpRecovery(stack(), admin()) {
            val wait = attach(listOf(stopped))
            val id = wait.record.awaitId
            val outcome = assertIs<EventOutcome.Occurred>(wait.immediateOutcome)
            assertEquals(stopped, outcome.eventId)
            // Drive one real relay claim without a concurrent polling worker.
            WakeupOutboxWorker(db, CoroutineScope(Job().apply { cancel() }), turns).use { assertEquals(1, it.drainOnce()) }
            val queue = turns.listRawControlsWithVersion(agent)
            val raw = assertIs<QueuedControlEntry.Valid>(queue.entries.single())
            val event = assertIs<TurnControl.AcpAwaitEvent>(raw.control)
            assertEquals(id, event.awaitId)
            assertEquals(outcome, event.outcome)
            assertNull(raw.sealedScope)
            assertEquals(AcpWinnerClaimResult.Won(id), turns.tryClaimAcpAwaitWinner(
                agent, prompt, queue.version, raw.index, raw.rawToken, id, event.commandId))
            val seal = AcpScopeArbitrationMode.SealWinner(prompt, id, event.commandId)
            assertIs<AcpScopeArbitrationResult.SealedWinner>(turns.arbitrateAcpPromptScope(agent, seal))
            releasePrompt()
            val next = TurnLeaseId("replacement")
            turns.startTurn(agent, next)
            val (_, frontier) = storage.beginTurn(next.value, prompt.turnClock)
            assertTrue(turns.transitionTurnState(agent, TurnState.Active(next), TurnState.Active(next, frontier.turnClock)))
            assertEquals(0, waits.sweepAttachmentsAndRetention(turns))
            val proof = assertIs<QueuedControlEntry.Valid>(assertNotNull(turns.peekHeadEntry(agent, next)).entry)
            assertEquals(prompt, proof.sealedScope)
            assertEquals(event, proof.control)
            assertNotEquals(raw.rawToken, proof.rawToken)
            val before = storage.latestIndex()
            suspend fun consume(writer: PostgresAgentStorage) = writer.consumeSealedAcpWaitIfAt(
                frontier.revertClock, frontier.turnClock, next.value, id, event.outcome, Clock.System.now())
            var disconnected = false
            val writer = PostgresAgentStorage.open(db, agent, requireAccess = {
                if (disconnected) throw IOException("writer disconnected before PG transaction")
            })
            disconnected = true
            assertFailsWith<IOException> { consume(writer) }
            assertEquals(before, storage.latestIndex())
            assertEquals(wait.record, waits.readWaitRecord(id))
            assertEquals(proof, assertNotNull(turns.peekHeadEntry(agent, next)).entry)

            assertFailsWith<IOException> {
                consume(storage)
                throw IOException("commit receipt lost before Redis ACK")
            }
            val committed = assertNotNull(waits.readWaitRecord(id))
            assertNotNull(committed.consumedAt)
            assertEquals(wait.record.resultJson, committed.resultJson)
            assertEquals(before + 1, storage.latestIndex())
            val replay = assertNotNull(turns.peekHeadEntry(agent, next))
            assertEquals(proof, replay.entry)
            val receipt = consume(PostgresAgentStorage.open(db, agent))
            assertTrue(receipt.alreadyConsumedOrTerminated)
            assertNull(receipt.commitIndex)
            assertEquals(before + 1, storage.latestIndex())
            assertEquals(committed, waits.readWaitRecord(id))
            assertTrue(storage.listUnconsumedAcpWaits().isEmpty())
            val tail = TurnControl.Resume("unrelated")
            turns.enqueueControl(agent, tail)
            assertFalse(turns.ackControl(agent, next, proof.rawToken, replay.version, proof.index))
            val refreshed = assertNotNull(turns.peekHeadEntry(agent, next))
            assertEquals(proof, refreshed.entry)
            assertFalse(turns.ackControl(agent, next, raw.rawToken, refreshed.version, proof.index))
            assertTrue(turns.ackControl(agent, next, proof.rawToken, refreshed.version, proof.index))
            assertEquals(tail, turns.listControlsWithVersion(agent).commands.single())
            assertNull(turns.inspectControlsAndAcpScope(agent, prompt).winnerAwaitId)
            assertFalse(turns.ackControl(agent, next, proof.rawToken))
        }
    }
}
