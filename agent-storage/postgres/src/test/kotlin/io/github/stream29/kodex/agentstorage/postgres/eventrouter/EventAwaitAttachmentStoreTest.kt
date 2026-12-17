package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.postgres.*
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private val permit = DynamicEventAuthorizer { _, _, _, _ -> true }
private val root = AgentId(100)
private val child = AgentId(101)
private val completed = DynamicEventId.Completed(child).encode()

private suspend fun PostgresDatabase.fixture(): PostgresAgentStorage {
    transaction {
        insertTestAgent(100)
        insertTestSession(100)
        insertTestAgent(101, root = 100, parent = 100)
        insertTestAgent(200)
        insertTestSession(200)
    }
    return PostgresAgentStorage(this, root).also {
        it.initialize(KodexAgentSettings(cwd = AgentCwd(StorageTestDaemonId, "."), runner = AgentRunnerSettings.Responses(StorageTestProvider)))
    }
}

private fun PostgresDatabase.emitCompletion() {
    transaction {
        emitDynamicEventInTx(
            schema = config.schema, eventId = completed,
            payload = DynamicEventRecordPayload(
                ownerAgentId = root, authScope = DynamicEventAuthScope(rootAgentId = root, agentId = child, parentAgentId = root),
                body = DynamicEventBody.SubagentCompleted(child, root, AgentCompletionOutcome.Success, null),
            ),
            now = pgClockTimestamp(), allowInsertOnEmit = true,
        )
    }
}

private fun PostgresDatabase.countRows(table: String): Int = transaction {
    waitConnection.createStatement().use { it.executeQuery("SELECT count(*) FROM $table").use { rs -> rs.next(); rs.getInt(1) } }
}

private fun PostgresDatabase.expireGrace(id: AwaitId) {
    transaction {
        waitConnection.prepareStatement("UPDATE event_awaits SET attached_until = statement_timestamp() WHERE await_id = ? AND attach_handle IS NULL").use {
            it.setLong(1, id.value)
            assertEquals(1, it.executeUpdate())
        }
    }
}

private suspend fun EventAwaitAttachmentStore.acp(ids: List<String>, handle: String) = assertIs<RegisterAcpWaitResult.Attached>(
    registerAcpWait("agent", root, RevertClock(1), TurnClock(1), "lease", 1, "inv", Long.MAX_VALUE, ids, 60.seconds, permit, handle),
)

val eventAwaitAttachmentStoreTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("external rejects whole batches, resumes the same cursor and fences stale connections") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.fixture()
            val store = EventAwaitAttachmentStore(db)
            for ((id, code) in listOf(completed to DynamicEventErrorCode.InvalidEventId, "await:1:timeout" to DynamicEventErrorCode.Forbidden,
                "agent:200:stopped:9" to DynamicEventErrorCode.UnissuedGeneration)) {
                assertEquals(code, assertFailsWith<DynamicEventException> {
                    store.registerExternalWait("p", listOf(completed, id), 60.seconds, permit, "h")
                }.code)
            }
            for (table in listOf("event_awaits", "event_interests", "scheduled_jobs", "pg_wakeup_outbox")) assertEquals(0, db.countRows(table))
            val start = assertIs<RegisterExternalWaitResult.Attached>(store.registerExternalWait("p", listOf(completed), 60.seconds, permit, "h"))
            val id = start.record.awaitId
            assertTrue(store.heartbeatWait(id, start.ticket).renewed)
            assertTrue(store.disconnectAttachment(id, start.ticket))
            val offline = assertNotNull(store.readWaitRecord(id))
            assertEquals(0L, offline.attachVersion)
            assertNull(offline.attachHandle)
            assertEquals(1, db.countRows("event_awaits WHERE attach_claimed"))
            repeat(2) {
                assertEquals(DynamicEventErrorCode.CursorExpired, assertFailsWith<DynamicEventException> {
                    store.resumeOrClaimWait(id, 1, "p", "unused")
                }.code)
                assertEquals(offline, store.readWaitRecord(id))
            }
            val first = assertIs<ResumeEventAwaitResult.Claimed>(store.resumeOrClaimWait(id, 0, "p", "h1"))
            assertIs<ResumeEventAwaitResult.ActiveConflict>(store.resumeOrClaimWait(id, 0, "p", "h2"))
            // A crashed instance never calls disconnect. Advance only its active deadline, not grace.
            db.transaction {
                waitConnection.prepareStatement("UPDATE event_awaits SET active_until = statement_timestamp() WHERE await_id = ?").use {
                    it.setLong(1, id.value)
                    assertEquals(1, it.executeUpdate())
                }
            }
            assertFalse(store.heartbeatWait(id, first.ticket).renewed)
            val second = assertIs<ResumeEventAwaitResult.Claimed>(store.resumeOrClaimWait(id, 0, "p", "h2"))
            assertEquals(AcpWaitTicket(0, 3, "h2"), second.ticket)
            assertEquals(start.record.expiresAt, second.record.expiresAt)
            assertFalse(store.disconnectAttachment(id, first.ticket))
            assertFalse(store.heartbeatWait(id, first.ticket).renewed)
            assertEquals(second.record, store.readWaitRecord(id))
            db.emitCompletion()
            val result = assertIs<EventOutcome.Occurred>(store.inspectAndResolveExternalOrAskWait(id, second.ticket))
            assertNull(store.heartbeatWait(id, first.ticket).resolvedOutcome)
            assertEquals(DynamicEventErrorCode.CursorExpired, assertFailsWith<DynamicEventException> {
                store.inspectAndResolveExternalOrAskWait(id, first.ticket)
            }.code)
            assertEquals(result, assertIs<ResumeEventAwaitResult.ReadOnlyResolved>(store.resumeOrClaimWait(id, 0, "p", "h3")).outcome)
            assertEquals(result, assertIs<RegisterExternalWaitResult.ImmediateResult>(store.registerExternalWait("p", listOf(completed), null, permit, "h")).outcome)
            db.transaction { waitConnection.createStatement().use { it.executeUpdate("UPDATE event_awaits SET retain_until = statement_timestamp()") } }
            assertEquals(DynamicEventErrorCode.CursorExpired, assertFailsWith<DynamicEventException> { store.resumeOrClaimWait(id, 0, "p", "h") }.code)
            assertEquals(2, store.sweepAttachmentsAndRetention(null))
            assertNull(store.readWaitRecord(id))
        }
    }

    test("a completed wait remains readable; new waits after reopen use the same address") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.fixture()
            val store = EventAwaitAttachmentStore(db)
            val issued = assertNotNull(db.transaction {
                markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, reason = null, schema = db.config.schema)
            })
            assertTrue(issued.transitioned)
            assertEquals(completed, issued.completionEventId)
            val retained = assertIs<RegisterExternalWaitResult.ImmediateResult>(
                store.registerExternalWait("p", listOf(completed), null, permit, "retained"),
            )
            assertEquals(completed, assertIs<EventOutcome.Occurred>(retained.outcome).eventId)
            val reopened = db.transaction { reopenAgentWithResultInTransaction(child) }
            assertTrue(reopened.transitioned)
            val next = assertNotNull(reopened.completionEventId)
            assertEquals(completed, next)

            // GC must first be free of the original Owner delivery's event FK.
            WakeupOutboxWorker(db, CoroutineScope(Job().apply { cancel() }), FakeRelayTurnStore()).use {
                assertEquals(1, it.drainOnce())
            }
            val collected = db.transaction {
                collectExpiredEventsAndAwaitsInTx(pgClockTimestamp() + DefaultOccurredEventRetention + 1.seconds)
            }
            assertEquals(1 to 1, collected)
            assertEquals(DynamicEventErrorCode.InvalidEventId, assertFailsWith<DynamicEventException> {
                store.registerExternalWait("p", listOf("agent:200:stopped:1", next, completed), 60.seconds, permit, "expired")
            }.code)
            for (table in listOf("event_awaits", "scheduled_jobs", "pg_wakeup_outbox")) {
                assertEquals(0, db.countRows(table), table)
            }
            assertEquals(1, db.countRows("dynamic_events"))
            assertEquals(1, db.countRows("dynamic_events WHERE event_id = '$next' AND occurred_at IS NULL"))
            assertEquals(1, db.countRows("event_interests"))
            assertEquals(1, db.countRows("event_interests WHERE event_id = '$next' AND owner_agent_id = ${root.value}"))
        }
    }

    test("revert freezes an answer emitted before the creator observed it and retires pending waits") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val storage = db.fixture()
            val store = EventAwaitAttachmentStore(db)
            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Scope", "Which scope?")))
            val created = store.createAskUserWithCreatorWait(storage, questions, "p", "inv", "h")
            val boundary = storage.latestIndex()
            val id = created.awaitRecord.awaitId
            val target = DynamicEventId.Resolved(root, created.revertClock, created.entry.askId).encode()
            storage.answerAskUser(created.entry.askId, RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("yes")))))
            val fact = db.transaction { lockDynamicEventsAscending(listOf(target)).getValue(target) }
            assertNull(store.readWaitRecord(id)?.resultJson)
            val (_, turn) = storage.beginTurn(leaseId = "lease", expectedTurnClock = TurnClock(0))
            val pending = store.acp(emptyList(), "pending")
            storage.revertTo(created.revertClock, turn.turnClock, boundary, expectedLeaseId = "lease")
            assertEquals(EventOutcome.Occurred(target, checkNotNull(fact.occurredAt), checkNotNull(fact.payloadJson), null),
                store.inspectAndResolveExternalOrAskWait(id, created.ticket))
            assertNotNull(store.readWaitRecord(pending.record.awaitId)?.consumedAt)
            assertEquals(0, db.countRows("event_interests WHERE await_id IS NOT NULL"))
            assertEquals(0, db.countRows("scheduled_jobs"))
        }
    }

    test("a Redis failure and protected winner cannot starve a creator with the same grace deadline") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val storage = db.fixture()
            storage.beginTurn(leaseId = "lease", expectedTurnClock = TurnClock(0))
            val store = EventAwaitAttachmentStore(db)
            val broken = store.acp(emptyList(), "broken")
            val winner = store.acp(emptyList(), "winner")
            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Scope", "Which scope?")))
            val creator = store.createAskUserWithCreatorWait(storage, questions, "p", "inv", "h")
            db.transaction {
                waitConnection.createStatement().use {
                    it.executeUpdate("UPDATE event_awaits SET attached_until = statement_timestamp(), active_until = statement_timestamp() - interval '1 second'")
                }
            }
            val seen = mutableListOf<AwaitId>()
            val turns = object : TurnStore by FakeRelayTurnStore() {
                override suspend fun revokeAcpWait(agentId: AgentId, scope: AcpPromptScope, awaitId: AwaitId,
                    expectedAttachVersion: Long?, expectedAttachSeq: Long?): AcpWaitRevokeResult {
                    assertEquals(0L, expectedAttachVersion)
                    assertEquals(1L, expectedAttachSeq)
                    seen += awaitId
                    if (awaitId == broken.record.awaitId) error("Redis unavailable")
                    return AcpWaitRevokeResult.ProtectedWinner
                }
            }
            assertEquals(1, store.sweepAttachmentsAndRetention(turns, batchLimit = 1))
            assertEquals(listOf(broken.record.awaitId, winner.record.awaitId), seen)
            assertNull(store.readWaitRecord(winner.record.awaitId)?.consumedAt)
            assertNotNull(store.readWaitRecord(creator.awaitRecord.awaitId)?.resultJson)
            assertEquals(AskUserCancellationReason.WaiterDisconnected, db.transaction { latestAskUserEntries(100).single().cancelled?.reason })
        }
    }

    test("active sweep arms the exact PG claim after a crash and leaves same-ticket leases unchanged") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.fixture().beginTurn(leaseId = "lease", expectedTurnClock = TurnClock(0))
            val store = EventAwaitAttachmentStore(db)
            val first = store.acp(emptyList(), "first")
            val second = store.acp(emptyList(), "old")
            val id = second.record.awaitId
            assertTrue(store.disconnectAttachment(id, second.ticket))
            val claim = assertIs<ResumeEventAwaitResult.Claimed>(store.resumeOrClaimWait(id, 0, "agent", "new") { _, _ -> true })
            val armed = mutableMapOf<AwaitId, AcpWaitTicket>()
            val turns = object : TurnStore by FakeRelayTurnStore() {
                override suspend fun armOrResumeAcpWait(agentId: AgentId, scope: AcpPromptScope, awaitId: AwaitId,
                    ticket: AcpWaitTicket, remainingActiveMs: Long): AcpWaitArmResult {
                    assertTrue(remainingActiveMs in 1L..WaitAttachmentPolicy().heartbeatLease.inWholeMilliseconds)
                    return if (armed.put(awaitId, ticket) == ticket) AcpWaitArmResult.AlreadyLiveSameTicket else AcpWaitArmResult.Armed
                }
                override suspend fun pauseAcpWait(agentId: AgentId, scope: AcpPromptScope, awaitId: AwaitId,
                    ticket: AcpWaitTicket): AcpWaitPauseResult {
                    assertEquals(armed[awaitId], ticket)
                    return if (awaitId == id) AcpWaitPauseResult.Paused else AcpWaitPauseResult.AlreadyWinner
                }
            }
            assertEquals(2, store.sweepAttachmentsAndRetention(turns, batchLimit = 1))
            assertEquals(mapOf(first.record.awaitId to first.ticket, id to claim.ticket), armed)
            assertEquals(0, store.sweepAttachmentsAndRetention(turns, batchLimit = 1))
            assertEquals(claim.record, store.readWaitRecord(id))
            db.transaction {
                waitConnection.createStatement().use { it.executeUpdate("UPDATE event_awaits SET active_until = statement_timestamp()") }
            }
            assertEquals(1, store.sweepAttachmentsAndRetention(turns, batchLimit = 1))
            val offline = assertNotNull(store.readWaitRecord(id))
            assertEquals(claim.ticket.attachSeq + 1, offline.attachSeq)
            assertNull(offline.attachHandle)
            assertNull(offline.activeUntil)
            assertEquals(first.ticket, store.readWaitRecord(first.record.awaitId)?.ticket())
        }
    }

    test("only the synchronous creator may cancel on grace expiry") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val storage = db.fixture()
            val store = EventAwaitAttachmentStore(db)
            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Scope", "Which scope?")))
            assertFailsWith<IllegalArgumentException> { store.createAskUserWithCreatorWait(storage, questions, "p", "", "h") }
            assertTrue(db.transaction { latestAskUserEntries(100).isEmpty() })
            val created = store.createAskUserWithCreatorWait(storage, questions, "p", "inv", "h")
            val ask = created.entry.askId
            val observer = assertIs<RegisterExternalWaitResult.Attached>(store.registerAskObserverWait("p2", root, ask, created.revertClock, permit, "observer"))
            assertTrue(store.disconnectAttachment(observer.record.awaitId, observer.ticket))
            db.expireGrace(observer.record.awaitId)
            assertEquals(1, store.sweepAttachmentsAndRetention(null))
            assertTrue(db.transaction { latestAskUserEntries(100).single().isPending })
            val id = created.awaitRecord.awaitId
            assertTrue(store.disconnectAttachment(id, created.ticket))
            val restarted = EventAwaitAttachmentStore(db)
            val claim = assertIs<ResumeEventAwaitResult.Claimed>(restarted.resumeOrClaimWait(id, 0, "p", "new"))
            assertEquals(AcpWaitTicket(0, 2, "new"), claim.ticket)
            assertFalse(store.disconnectAttachment(id, created.ticket))
            assertEquals(claim.record, restarted.readWaitRecord(id))
            assertTrue(restarted.disconnectAttachment(id, claim.ticket))
            db.expireGrace(id)
            assertEquals(DynamicEventErrorCode.CursorExpired, assertFailsWith<DynamicEventException> {
                restarted.resumeOrClaimWait(id, 0, "p", "too-late")
            }.code)
            var cancelled = false
            store.sweepAttachmentsAndRetention(null, { agent, _ ->
                assertEquals(root, agent)
                assertEquals(AskUserCancellationReason.WaiterDisconnected, db.transaction { latestAskUserEntries(100).single().cancelled?.reason })
                cancelled = true
            })
            assertTrue(cancelled)
            assertIs<RegisterExternalWaitResult.ImmediateResult>(store.registerAskObserverWait("p3", root, ask, created.revertClock, permit, "late"))
        }
    }

    test("builtin validates before registration and subscribes to foreign status in ANY order") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val storage = db.fixture()
            val (_, turn) = storage.beginTurn(leaseId = "lease", expectedTurnClock = TurnClock(0))
            suspend fun commit(ids: List<String>) {
                val intent = PendingAwaitIntent("call", arguments = AwaitEventArguments("waiting", 60, eventIds = ids))
                storage.commitIfAt(turn.revertClock, turn.turnClock, null, emptyList(), expectedLeaseId = "lease",
                    pendingDrafts = listOf(PendingToolDraft.Await(intent)))
            }
            commit(listOf(completed, "await:1:timeout"))
            val invalid = db.transaction { latestPendingSnapshotWithIndex(100)?.second?.single() }
            assertTrue(assertIs<PendingInvalidToolCall>(invalid).message.startsWith("FORBIDDEN:"))
            for (table in listOf("event_awaits", "event_interests", "scheduled_jobs", "pg_wakeup_outbox")) assertEquals(0, db.countRows(table))
            commit(listOf("agent:200:stopped:1", completed))
            val pending = assertIs<PendingAwait>(db.transaction { latestPendingSnapshotWithIndex(100)?.second?.single() })
            val id = assertNotNull(pending.awaitId)
            assertEquals(3, db.countRows("event_interests"))
            db.emitCompletion()
            DynamicEventWaitConsumer(db, CoroutineScope(Job().apply { cancel() })).use { assertEquals(1, it.drainReadyManagedWaits()) }
            assertEquals(completed, assertIs<EventOutcome.Occurred>(storage.inspectManagedWait(id)?.outcome).eventId)
        }
    }

    test("sealed waits supplement an Owner once, preserve the second settlement and replay idempotently") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val storage = db.fixture()
            val (_, turn) = storage.beginTurn(leaseId = "lease", expectedTurnClock = TurnClock(0))
            val store = EventAwaitAttachmentStore(db)
            db.transaction {
                ensurePendingDynamicEventInTx(completed)
                registerOwnerInterestInTx(completed, root, RevertClock(1))
            }
            db.emitCompletion()
            repeat(2) {
                val ready = store.acp(listOf(completed), "h$it")
                val outcome = assertIs<EventOutcome.Occurred>(ready.immediateOutcome)
                assertEquals(root, outcome.ownerAgentId)
                suspend fun consume() = storage.consumeSealedAcpWaitIfAt(turn.revertClock, turn.turnClock, "lease",
                    ready.record.awaitId, outcome, Clock.System.now())
                val index = assertNotNull(consume().commitIndex)
                assertTrue(consume().alreadyConsumedOrTerminated)
                assertEquals(index, storage.latestIndex())
            }
            assertEquals(1, db.countRows("agent_commits WHERE source_event_id IS NOT NULL"))
            assertEquals(0, db.countRows("pg_wakeup_outbox WHERE command_id LIKE 'wait:%'"))
            val timeout = store.acp(emptyList(), "timeout")
            assertEquals(1, db.countRows("event_interests WHERE position = 0"))
            val scope = storage.listUnconsumedAcpWaits().single().scope
            val id = timeout.record.awaitId
            assertEquals(emptySet(), storage.closeArbitratedAcpWaits(listOf(scope.copy(promptSeq = 2) to id), "lost", Clock.System.now()))
            assertEquals(setOf(id), storage.closeArbitratedAcpWaits(listOf(scope to id), "lost", Clock.System.now()))
            assertTrue(storage.listUnconsumedAcpWaits().isEmpty())
        }
    }

    test("relay arms the unarmed ticket, defers paused without charge and lets ordinary traffic pass") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.fixture().beginTurn(leaseId = "lease", expectedTurnClock = TurnClock(0))
            val store = EventAwaitAttachmentStore(db)
            db.emitCompletion()
            val live = store.acp(listOf(completed), "live")
            val paused = store.acp(listOf(completed), "paused")
            assertTrue(store.disconnectAttachment(paused.record.awaitId, paused.ticket))
            val fake = FakeRelayTurnStore()
            val turns = object : TurnStore by fake {
                var armed = false
                override suspend fun enqueueAcpAwaitControl(agentId: AgentId, control: TurnControl.AcpAwaitEvent,
                    deduplicationScope: ControlDeduplicationScope, notAfterMs: Long?): AcpControlAdmission = when {
                    control.awaitId == paused.record.awaitId -> AcpControlAdmission.NotLiveAwait(AcpNotLiveReason.PausedOrActiveExpired)
                    !armed -> AcpControlAdmission.NotLiveAwait(AcpNotLiveReason.Unarmed)
                    else -> AcpControlAdmission.Accepted
                }
                override suspend fun armOrResumeAcpWait(agentId: AgentId, scope: AcpPromptScope, awaitId: AwaitId,
                    ticket: AcpWaitTicket, remainingActiveMs: Long): AcpWaitArmResult {
                    assertEquals(live.ticket, ticket)
                    armed = true
                    return AcpWaitArmResult.Armed
                }
            }
            db.transaction {
                insertWakeupOutboxInTx(db.config.schema, root, TurnControl.Steer("ordinary", RevertClock(1),
                    listOf(StableDeveloperMessage(listOf(ContentItem.InputText("go"))))))
            }
            WakeupOutboxWorker(db, CoroutineScope(Job().apply { cancel() }), turns, maxAttempts = 1).use { worker ->
                repeat(3) { assertEquals(1, worker.drainOnce()) }
                assertTrue(turns.armed)
                assertEquals("ordinary", fake.admittedLog.single().second.commandId)
                assertEquals(1, db.countRows("pg_wakeup_outbox WHERE attempts = 0 AND dead_letter_error IS NULL AND claim_token IS NULL"))
            }
        }
    }
}
