package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitIntent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserDisabledException
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.PendingRecordMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrAfter
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.applypatch.Patch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

private fun pgSettings(model: String): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd(StorageTestDaemonId, "."),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId(model))),
    )

private fun PostgresDatabase.seedRootZero() {
    transaction {
        insertTestAgent(0)
        insertTestSession(0)
    }
}

private suspend fun PostgresAgentStorage.commit(
    commits: List<AgentCommit>,
    timestamp: Instant = Clock.System.now(),
): Int {
    val (revert, turn) = currentMainTrackFrontier()
    return commitIfAt(revert, turn, null, commits, timestamp)
}

private suspend fun PostgresAgentStorage.commit(commit: AgentCommit): Int = commit(listOf(commit))

private suspend fun PostgresAgentStorage.revertKeeping(index: Int): TimelineHead {
    val (revert, turn) = currentMainTrackFrontier()
    return revertTo(revert, turn, index)
}

private fun message(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

private val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Confirm", "Ship?")))
private val answer = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("yes"))))

private suspend fun checkSparseFamily(
    storage: PostgresAgentStorage,
    types: Set<AgentCommitType>,
    first: AgentCommit,
    second: AgentCommit,
    spacer: AgentCommit,
) {
    storage.revertKeeping(-1)
    assertEquals(-1, storage.latestIndex())
    assertEquals(emptyList(), storage.getCommitExact(0, types))
    assertEquals(0, storage.countCommitsIn(0..8, types))
    assertNull(storage.getCommitAtOrBefore(8, types))
    assertNull(storage.getCommitAtOrAfter(0, types))

    val t0 = Instant.fromEpochSeconds(0)
    val t1 = Instant.fromEpochSeconds(1)
    val t2 = Instant.fromEpochSeconds(2)
    val t9 = Instant.fromEpochSeconds(9)
    storage.commit(listOf(spacer), t0)
    storage.commit(listOf(spacer), t1)
    val firstIndex = storage.commit(listOf(first), t2)
    repeat(6) { step ->
        storage.commit(listOf(spacer), Instant.fromEpochSeconds(3L + step))
    }
    val secondIndex = storage.commit(listOf(second), t9)

    assertEquals(2, firstIndex)
    assertEquals(9, secondIndex)
    assertEquals(9, storage.latestIndex())
    assertEquals(listOf(IndexedAgentCommit(2, first, t2)), storage.getCommitExact(2, types))
    assertEquals(emptyList(), storage.getCommitExact(8, types))
    assertEquals(1, storage.countCommitsIn(0..8, types))
    assertEquals(2, storage.countCommitsIn(0..99, types))
    assertEquals(IndexedAgentCommit(2, first, t2), storage.getCommitAtOrBefore(8, types))
    assertEquals(IndexedAgentCommit(9, second, t9), storage.getCommitAtOrAfter(8, types))
    assertEquals(
        listOf(IndexedAgentCommit(2, first, t2), IndexedAgentCommit(9, second, t9)),
        storage.getCommitsIn(0..99, types),
    )
    assertEquals(
        listOf(IndexedAgentCommit(2, first, t2)),
        storage.getFirstCommitsIn(0..99, types, limit = 1),
    )
    assertEquals(
        listOf(IndexedAgentCommit(9, second, t9)),
        storage.getLastCommitsIn(0..99, types, limit = 1),
    )
    assertTrue(storage.getCommitsIn(8..3, types).isEmpty())
    storage.revertKeeping(8)
    assertEquals(8, storage.latestIndex())
    assertEquals(IndexedAgentCommit(2, first, t2), storage.getCommitAtOrBefore(8, types))
    storage.revertKeeping(-1)
    assertEquals(-1, storage.latestIndex())
}

val postgresStorageTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("settings patch updates catalog activity without overwriting the independent root title") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val seen = mutableListOf<Set<AgentCommitType>?>()
            val storage = PostgresAgentStorage.open(db, AgentId(0), onHistoryChanged = { seen += it })
            val settings = pgSettings("initial")
            storage.initialize(settings)
            db.transaction {
                SessionsTable.update({ SessionsTable.rootAgentId eq 0 }) { it[name] = "Persisted title" }
            }
            seen.clear()
            val (before, turn) = storage.beginTurn()
            val timestamp = Instant.parse("2026-12-12T00:00:00Z")
            val trailing = listOf(StableMessageCommit("Note"))
            val index = assertNotNull(storage.patchSettingsIfAt(
                turn.revertClock, trailingCommits = trailing, timestamp = timestamp,
            ) { it.copy(name = "New title") })
            assertEquals(before.headIndex + 1, index)
            assertEquals(index, storage.latestIndexFlow.value)
            val (name, updatedAt) = db.transaction {
                val row = SessionsTable.select(SessionsTable.name, SessionsTable.updatedAt)
                    .where { SessionsTable.rootAgentId eq 0 }.single()
                row[SessionsTable.name] to row[SessionsTable.updatedAt]
            }
            assertEquals("Persisted title", name)
            assertEquals(timestamp, updatedAt)
            assertEquals(settings.cwd, storage.getWorkspace())
            assertNull(storage.patchSettingsIfAt(turn.revertClock, timestamp = timestamp) { null })
            val trailingIndex = storage.patchSettingsIfAt(
                turn.revertClock, trailingCommits = trailing, timestamp = timestamp,
            ) { null }
            assertEquals(index + 1, trailingIndex)
            assertEquals(
                listOf(setOf(AgentCommitType.SettingsSnapshot, AgentCommitType.MessageCommit), AgentCommitType.MessageCommitTypes),
                seen.toList(),
            )
        }
    }

    test("same-index settings invalidation and compaction continuation groups round-trip") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val id = AgentId(0)
            val storage = PostgresAgentStorage.open(db, id)
            val settings = pgSettings("initial")
            storage.initialize(settings)
            val clock = storage.currentHead().revertClock.value
            val cursor = ContinuationCursor.Responses("test-provider", OpenAiModelId("initial"), settings.cwd, previousResponseId = "response")
            val continuation = StableContinuation(cursor, clock)
            val before = storage.commit(continuation)
            val invalidGroup = listOf(settings, StableContinuationInvalid("new settings"))
            val invalidated = storage.commit(invalidGroup)

            val compactedSettings = pgSettings("compacted")
            val compactedContinuation = continuation.copy(cursor = cursor.copy(model = OpenAiModelId("compacted")))
            val compactedGroup = listOf(StableSummaryCompaction("summary"), compactedSettings, LlmRequestMeta.Compaction(12), compactedContinuation)
            val compacted = storage.commit(compactedGroup)

            val reopened = PostgresAgentStorage.open(db, id)
            assertEquals(before + 1, invalidated)
            assertEquals(invalidated + 1, compacted)
            for ((index, commits) in listOf(invalidated to invalidGroup, compacted to compactedGroup)) {
                val rows = reopened.getCommitsIn(index..index, AgentCommitType.All)
                assertEquals(commits.size, rows.size)
                assertTrue(rows.all { it.index == index })
                assertEquals(commits.toSet(), rows.map { it.commit }.toSet())
            }
            assertEquals(continuation, reopened.latestActiveContinuation(clock, before))
            assertNull(reopened.latestActiveContinuation(clock, invalidated))
            assertEquals(compactedContinuation, reopened.latestActiveContinuation(clock, compacted))
        }
    }

    test("AskUser writes use the whole head without invalidating the main track; a new turn fences the old writer") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val oldStorage = PostgresAgentStorage.open(db, AgentId(0))
            val newStorage = PostgresAgentStorage.open(db, AgentId(0))
            oldStorage.initialize(pgSettings("initial"))
            val (head, initial) = oldStorage.beginTurn()
            assertEquals(TimelineHead(RevertClock(1), 0), head)
            assertEquals(MainTrackFrontier(head.revertClock, TurnClock(1), 0), initial)
            val (revert, turn, mainIndex) = initial
            val asks = coroutineScope {
                listOf(oldStorage, newStorage).map { store ->
                    async(Dispatchers.IO) { store.createAskUser(questions, expectedRevertClock = revert) }
                }.awaitAll()
            }
            assertEquals(listOf(1, 2), asks.map { it.askId.value }.sorted())
            assertEquals(2, oldStorage.currentHead().headIndex)
            assertEquals(initial, oldStorage.currentMainTrackFrontier())
            assertEquals(3, oldStorage.commitIfAt(revert, turn, mainIndex, listOf(message("after asks"))))

            val main = oldStorage.currentMainTrackFrontier()
            val rejectedAnswer = assertFailsWith<IllegalStateException> {
                newStorage.answerAskUser(asks.first().askId, answer, Clock.System.now(), revert) { _, _ ->
                    error("injected durable event failure")
                }
            }
            assertEquals("injected durable event failure", rejectedAnswer.message)
            assertTrue(newStorage.getAskUsersAt(3).all { it.isPending })
            assertEquals(3, oldStorage.currentHead().headIndex)
            val answered = newStorage.answerAskUser(asks.first().askId, answer, expectedRevertClock = revert)
            assertEquals(answer, answered.answer?.response)
            assertEquals(4, oldStorage.currentHead().headIndex)
            assertEquals(main, oldStorage.currentMainTrackFrontier())

            val (takeoverHead, takeover) = newStorage.beginTurn()
            assertEquals(TimelineHead(revert, 4), takeoverHead)
            assertEquals(main.copy(turnClock = TurnClock(2)), takeover)
            val stale = assertFailsWith<MainTrackFrontierMismatchException> {
                oldStorage.commitIfAt(revert, turn, main.mainTrackIndex, listOf(message("zombie")))
            }
            assertEquals(takeover, stale.actual)
            assertFailsWith<MainTrackFrontierMismatchException> { oldStorage.revertTo(revert, turn, 0) }
            assertEquals(takeoverHead, oldStorage.currentHead())
        }
    }

    test("a fenced child error commits failure and one parent notification without cancelling pending asks, preserving terminal status until reopened") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val child = AgentId(1)
            db.transaction { insertTestAgent(1, root = 0, parent = 0) }
            val storage = PostgresAgentStorage.open(db, child)
            storage.initialize(pgSettings("child-error"))
            val pendingAsk = storage.createAskUser(questions)
            val (_, frontier) = storage.beginTurn()
            val reason = "First diagnostic line\n" + "full failure detail ".repeat(250) + "\nLast line"
            val index = storage.commitIfAt(
                frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                listOf(StableError(reason)), Clock.System.now(),
            )
            assertEquals(StableError(reason), storage.getCommitExact(index).single().commit)
            assertEquals(listOf(pendingAsk), storage.getAskUsersAt(storage.currentHead().headIndex))
            assertTrue(storage.getAskUsersAt(storage.currentHead().headIndex).single().isPending)
            db.transaction {
                val status = AgentsTable.select(AgentsTable.completionStatus).where { AgentsTable.agentId eq child.value }
                    .single()[AgentsTable.completionStatus]
                assertEquals("failure", status)
                val payload = WakeupOutboxTable.select(WakeupOutboxTable.payloadJson)
                    .where { WakeupOutboxTable.agentId eq 0 }.single()[WakeupOutboxTable.payloadJson]
                val notification = TurnControlJson.decodeFromString(TurnControl.serializer(), payload) as TurnControl.Steer
                assertEquals("agent:1:completed:0", notification.sourceEventId)
                assertEquals(AgentId(0), notification.ownerAgentId)
                assertEquals(
                    listOf(
                        StableSubagentCompletedEvent(
                            child,
                            AgentCompletionOutcome.Failure,
                            reason,
                            completionEventId = "agent:1:completed:0",
                        ),
                    ),
                    notification.events,
                )
            }

            // A subsequent StableError on an already-completed subagent keeps its terminal outcome and sends no duplicate parent notice.
            val (_, secondTurn) = storage.beginTurn()
            storage.commitIfAt(secondTurn.revertClock, secondTurn.turnClock, null, listOf(StableError("repeat error")))
            db.transaction {
                assertEquals("failure", AgentsTable.select(AgentsTable.completionStatus).where { AgentsTable.agentId eq child.value }.single()[AgentsTable.completionStatus])
                assertEquals(1, WakeupOutboxTable.select(WakeupOutboxTable.id).where { WakeupOutboxTable.agentId eq 0 }.toList().size)
            }

            // Reopening and then hitting StableError transitions Open -> Failure and emits a new parent notification.
            assertTrue(db.transaction { reopenAgentInTransaction(child) })
            val (_, thirdTurn) = storage.beginTurn()
            storage.commitIfAt(thirdTurn.revertClock, thirdTurn.turnClock, null, listOf(StableError("after reopen")))
            db.transaction {
                assertEquals("failure", AgentsTable.select(AgentsTable.completionStatus).where { AgentsTable.agentId eq child.value }.single()[AgentsTable.completionStatus])
                assertEquals(1L, AgentsTable.select(AgentsTable.completionEpoch).where { AgentsTable.agentId eq child.value }.single()[AgentsTable.completionEpoch])
                val payloads = WakeupOutboxTable.select(WakeupOutboxTable.payloadJson)
                    .where { WakeupOutboxTable.agentId eq 0 }
                    .orderBy(WakeupOutboxTable.id to SortOrder.ASC)
                    .map { TurnControlJson.decodeFromString(TurnControl.serializer(), it[WakeupOutboxTable.payloadJson]) as TurnControl.Steer }
                assertEquals(2, payloads.size)
                assertEquals("agent:1:completed:1", payloads.last().sourceEventId)
                assertEquals(
                    listOf(
                        StableSubagentCompletedEvent(
                            child,
                            AgentCompletionOutcome.Failure,
                            "after reopen",
                            completionEventId = "agent:1:completed:1",
                        ),
                    ),
                    payloads.last().events,
                )
            }
        }
    }

    test("in-transaction AskUser cancellation rolls back or commits with the caller's child update") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val childId = AgentId(1)
            db.transaction { insertTestAgent(1, root = 0, parent = 0) }
            val notifications = mutableListOf<Set<AgentCommitType>?>()
            val storage = PostgresAgentStorage.open(db, childId, onHistoryChanged = { notifications += it })
            storage.initialize(pgSettings("child-cancel"))
            val pending = storage.createAskUser(questions)
            val before = storage.currentHead()
            notifications.clear()
            val reason = AskUserCancellationReason.AgentCompleted
            val timestamp = Instant.parse("2026-11-15T10:01:00Z")
            val cancelled = pending.copy(cancelled = AskUserCancellation(reason, timestamp, resolvedEpoch = RevertClock(1)))

            val failure = assertFailsWith<IllegalStateException> {
                db.transaction {
                    AgentsTable.update({ AgentsTable.agentId eq childId.value }) { it[completionStatus] = "success" }
                    assertEquals(listOf(cancelled), cancelPendingAskUsersInTransaction(childId, reason, timestamp))
                    error("injected child completion failure")
                }
            }
            assertEquals("injected child completion failure", failure.message)
            assertEquals(before, storage.currentHead())
            assertEquals(listOf(pending), storage.getAskUsersAt(before.headIndex))
            assertFalse(db.transaction {
                AgentsTable.select(AgentsTable.completionStatus).where { AgentsTable.agentId eq childId.value }
                    .single()[AgentsTable.completionStatus] != null
            })

            db.transaction {
                AgentsTable.update({ AgentsTable.agentId eq childId.value }) { it[completionStatus] = "success" }
                assertEquals(listOf(cancelled), cancelPendingAskUsersInTransaction(childId, reason, timestamp))
                assertTrue(cancelPendingAskUsersInTransaction(childId, reason).isEmpty())
            }
            val after = before.copy(headIndex = before.headIndex + 1)
            assertEquals(after, storage.currentHead())
            assertEquals(listOf(cancelled), storage.getAskUsersAt(after.headIndex))
            assertTrue(db.transaction {
                AgentsTable.select(AgentsTable.completionStatus).where { AgentsTable.agentId eq childId.value }
                    .single()[AgentsTable.completionStatus] == "success"
            })
            assertEquals(before.headIndex, storage.latestIndexFlow.value)
            assertTrue(storage.cancelPendingAskUsers(reason).isEmpty())
            assertEquals(before.headIndex, storage.latestIndexFlow.value)
            assertTrue(notifications.isEmpty())
            storage.refreshObservableState()
            assertEquals(after.headIndex, storage.latestIndexFlow.value)

            assertFailsWith<AskUserAlreadyCancelled> {
                storage.answerAskUser(pending.askId, answer, timestamp, before.revertClock) { _, _ ->
                    error("a rejected answer must not persist effects")
                }
            }
            assertEquals(after, storage.currentHead())
            assertTrue(notifications.isEmpty())
        }
    }

    test("subagent creation and completion stay on the direct parent's correct timelines") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val spawn = StableSubagentCreatedEvent(AgentId(92))
            val completion = StableSubagentCompletedEvent(AgentId(92))
            db.transaction {
                for ((id, root, parent) in listOf(Triple(90, 90, null), Triple(91, 90, 90), Triple(92, 90, 91), Triple(12, 12, null))) {
                    insertTestAgent(id, root, parent)
                }
                for (root in listOf(12, 90)) {
                    insertTestSession(root)
                }
            }
            val directParent = PostgresAgentStorage(db, AgentId(91))
            assertEquals(0, directParent.commit(spawn))
            val oldPayload = """{"type":"event_subagent_completed","child_agent_id":92}"""
            db.transaction {
                AgentCommitsTable.insert {
                    it[agentId] = 91
                    it[commitIndex] = 1
                    it[type] = "event_subagent_completed"
                    it[createdAt] = Instant.parse("2026-11-19T00:00:00Z")
                    it[payloadJson] = oldPayload
                }
            }
            val parent = PostgresAgentStorage(db, AgentId(91))
            assertEquals(spawn, parent.getCommitExact(0, AgentCommitType.IndexTypes).single().commit)
            assertEquals(completion, parent.getCommitExact(1, AgentCommitType.IndexTypes).single().commit)
            assertEquals(emptyList(), parent.getCommitExact(1, AgentCommitType.WorkTypes))
            for (elsewhere in listOf(12, 90, 92)) {
                assertEquals(-1, PostgresAgentStorage(db, AgentId(elsewhere)).latestIndex())
            }
        }
    }

    test("timeline metadata refreshes from durable state and every successful revert increments the nonce") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val observer = PostgresAgentStorage(db, AgentId(0))
            val seen = mutableListOf<Triple<Int, Boolean, Long>>()
            lateinit var store: PostgresAgentStorage
            store = PostgresAgentStorage(db, AgentId(0), onHistoryChanged = { types ->
                val nonce = db.transaction {
                    AgentsTable
                        .select(AgentsTable.cacheNonce)
                        .where { AgentsTable.agentId eq 0 }
                        .single()[AgentsTable.cacheNonce]
                }
                seen += Triple(store.latestIndexFlow.value, types == null, nonce)
            })
            assertEquals(1L, store.cacheNonce())
            assertEquals(-1, store.latestIndexFlow.value)
            store.commit(StableUserMessage(listOf(ContentItem.InputText("first"))))
            store.commit(StableUserMessage(listOf(ContentItem.InputText("second"))))
            store.commit(StableUserMessage(listOf(ContentItem.InputText("third"))))
            assertEquals(1L, store.cacheNonce())

            store.revertKeeping(2) // No records deleted, but the generation still changes.
            assertEquals(2L, store.cacheNonce.value)
            assertEquals(2, store.latestIndexFlow.value)

            store.revertKeeping(1)
            assertEquals(3L, store.cacheNonce.value)
            assertEquals(1, store.latestIndexFlow.value)
            assertEquals(3L, observer.cacheNonce())
            assertEquals(1L, observer.cacheNonce.value)
            observer.refreshObservableState()
            assertEquals(3L, observer.cacheNonce.value)
            assertEquals(1, observer.latestIndexFlow.value)

            store.revertKeeping(0)
            assertEquals(4L, store.cacheNonce())
            assertEquals(0, store.latestIndexFlow.value)
            assertEquals(
                listOf(Triple(0, false, 1L), Triple(1, false, 1L), Triple(2, false, 1L), Triple(2, true, 2L), Triple(1, true, 3L), Triple(0, true, 4L)),
                seen,
            )

            val reopened = PostgresAgentStorage(db, AgentId(0))
            assertEquals(4L, reopened.cacheNonce.value)
            assertEquals(0, reopened.latestIndexFlow.value)
        }
    }

    test("a failed nonce overflow rolls back the timeline and emits no revert callback") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            db.transaction {
                AgentsTable.update({ AgentsTable.agentId eq 0 }) {
                    it[cacheNonce] = Long.MAX_VALUE
                }
            }
            var callbacks = 0
            val store = PostgresAgentStorage(db, AgentId(0), onHistoryChanged = { callbacks++ })
            store.commit(UnstableSnapshot(emptyList()))
            assertFailsWith<IllegalStateException> { store.revertKeeping(-1) }
            assertEquals(1, callbacks)
            assertEquals(0, store.latestIndex())
            assertEquals(0, store.latestIndexFlow.value)
            assertEquals(Long.MAX_VALUE, store.cacheNonce())
        }
    }

    test("all commit families retain change point semantics and fine-grained commit types") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val storage = PostgresAgentStorage(db, AgentId(0))
            assertEquals(AgentId(0), storage.agentId)
            val askSpacer = AskUserSnapshot(emptyList())
            checkSparseFamily(
                storage,
                AgentCommitType.IndexTypes,
                StableUserMessage(listOf(ContentItem.InputText("a"))),
                StableAssistantMessage(listOf(ContentItem.OutputText("b")), phase = MessagePhase.FinalAnswer),
                askSpacer,
            )
            checkSparseFamily(
                storage,
                AgentCommitType.WorkTypes,
                StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed")),
                StableWebSearchCall(ResponseItem.WebSearchCall(status = "failed")),
                askSpacer,
            )
            checkSparseFamily(
                storage,
                AgentCommitType.SettingsTypes,
                pgSettings("a"),
                pgSettings("b"),
                askSpacer,
            )
            checkSparseFamily(
                storage,
                AgentCommitType.LlmRequestMetaTypes,
                LlmRequestMeta.Initialization(0),
                LlmRequestMeta.Response(42, elapsedNanoseconds = 10_000_000L, outputTokens = 6),
                askSpacer,
            )
            checkSparseFamily(
                storage,
                AgentCommitType.UnstableTypes,
                UnstableSnapshot(emptyList()),
                UnstableSnapshot(emptyList()),
                askSpacer,
            )

            storage.commit(LlmRequestMeta.Usage(1))
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("u"))))
            storage.commit(LlmRequestMeta.Initialization(2))
            storage.commit(StableAssistantMessage(listOf(ContentItem.OutputText("c")), phase = MessagePhase.Commentary))
            storage.commit(LlmRequestMeta.Compaction(3))
            storage.commit(StableAssistantMessage(listOf(ContentItem.OutputText("f")), phase = MessagePhase.FinalAnswer))
            storage.commit(LlmRequestMeta.Response(4, elapsedNanoseconds = 1_000_000L, outputTokens = 1))
            storage.commit(StableAssistantMessage(listOf(ContentItem.OutputText("n")), phase = null))

            val rows = db.transaction {
                AgentCommitsTable
                    .select(AgentCommitsTable.commitIndex, AgentCommitsTable.type)
                    .where { AgentCommitsTable.agentId eq 0 }
                    .orderBy(
                        AgentCommitsTable.commitIndex to SortOrder.ASC,
                        AgentCommitsTable.type to SortOrder.ASC,
                    )
                    .map { listOf(it[AgentCommitsTable.commitIndex], it[AgentCommitsTable.type]) }
            }
            assertEquals(
                listOf(
                    listOf(0, "llm_request_meta_usage"),
                    listOf(1, "user_message"),
                    listOf(2, "llm_request_meta_initialization"),
                    listOf(3, "assistant_message_commentary"),
                    listOf(4, "llm_request_meta_compaction"),
                    listOf(5, "assistant_message_final"),
                    listOf(6, "llm_request_meta_response"),
                    listOf(7, "assistant_message_final"),
                ),
                rows,
            )
        }
    }

    test("injected PostgreSQL trigger failure rolls back entire multi-commit batch and revert") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val storage = PostgresAgentStorage(db, AgentId(0))
            db.transaction {
                exec(
                    """
                    CREATE FUNCTION reject_init_fn() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF NEW.type = 'llm_request_meta_initialization' THEN
                            RAISE EXCEPTION 'injected init failure';
                        END IF;
                        RETURN NEW;
                    END;
                    $$
                    """.trimIndent(),
                )
                exec("CREATE TRIGGER reject_init BEFORE INSERT ON agent_commits FOR EACH ROW EXECUTE FUNCTION reject_init_fn()")
            }
            assertFailsWith<PostgresFailure> {
                storage.initialize(pgSettings("test"))
            }
            assertEquals(-1, storage.latestIndex())
            assertTrue(
                db.transaction {
                    AgentCommitsTable.selectAll().where { AgentCommitsTable.agentId eq 0 }.empty()
                },
            )

            db.transaction { exec("DROP TRIGGER reject_init ON agent_commits") }
            storage.initialize(pgSettings("test"))
            assertEquals(0, storage.latestIndex())

            db.transaction {
                exec(
                    """
                    CREATE FUNCTION reject_revert_fn() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF OLD.type = 'settings_snapshot' THEN
                            RAISE EXCEPTION 'injected revert failure';
                        END IF;
                        RETURN OLD;
                    END;
                    $$
                    """.trimIndent(),
                )
                exec("CREATE TRIGGER reject_revert BEFORE DELETE ON agent_commits FOR EACH ROW EXECUTE FUNCTION reject_revert_fn()")
            }
            assertFailsWith<PostgresFailure> { storage.revertKeeping(-1) }
            assertEquals(AgentCommitType.SettingsSnapshot, storage.getCommitExact(0, AgentCommitType.SettingsTypes).single().commit.commitType)
        }
    }

    test("ordinal group pagination keeps all duplicate-type rows and filters before selecting groups") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val storage = PostgresAgentStorage(db, AgentId(0))
            val first = message("hello")
            val second = message("again")
            val settings = pgSettings("test")
            val t10 = Instant.fromEpochSeconds(10)
            assertEquals(0, storage.commit(listOf(settings, first, second), t10))
            assertEquals(1, storage.commit(listOf(AskUserSnapshot(emptyList())), t10))
            assertEquals(2, storage.commit(listOf(second, first), t10))
            val firstGroup = listOf(IndexedAgentCommit(0, settings, t10), IndexedAgentCommit(0, first, t10, 1), IndexedAgentCommit(0, second, t10, 2))
            val lastGroup = listOf(IndexedAgentCommit(2, second, t10), IndexedAgentCommit(2, first, t10, 1))
            assertEquals(firstGroup, storage.getFirstCommitsIn(0..20, limit = 1))
            assertEquals(lastGroup, storage.getLastCommitsIn(0..20, limit = 1))
            assertEquals(firstGroup, storage.getCommitExact(0))
            val messagesOnly = setOf(AgentCommitType.UserMessage)
            assertEquals(firstGroup.drop(1), storage.getFirstCommitsIn(0..20, messagesOnly, limit = 1))
            assertEquals(
                firstGroup.drop(1) + lastGroup,
                storage.getLastCommitsIn(0..20, messagesOnly, limit = 2, expectedRevertClock = storage.currentHead().revertClock),
            )
        }
    }

    test("rejects negative agent id") {
        withIsolatedPostgresDatabase { db ->
            assertFailsWith<IllegalArgumentException> { PostgresAgentStorage(db, AgentId(-1)) }
        }
    }

    test("concurrent FOR UPDATE writes across multiple PostgresAgentStorage instances serialize without conflicts") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 8) { db ->
            db.seedRootZero()
            val writerA = PostgresAgentStorage(db, AgentId(0), dispatcher = Dispatchers.IO)
            val writerB = PostgresAgentStorage(db, AgentId(0), dispatcher = Dispatchers.IO)
            val writerC = PostgresAgentStorage(db, AgentId(0), dispatcher = Dispatchers.IO)
            val writerD = PostgresAgentStorage(db, AgentId(0), dispatcher = Dispatchers.IO)
            val writers = listOf(writerA, writerB, writerC, writerD)

            val committedIndices = coroutineScope {
                writers.flatMapIndexed { writerIdx, writer ->
                    (0 until 10).map { seq ->
                        async(Dispatchers.IO) {
                            writer.commit(
                                listOf(StableUserMessage(listOf(ContentItem.InputText("w$writerIdx-$seq")))),
                            )
                        }
                    }
                }.awaitAll()
            }

            assertEquals((0 until 40).toList(), committedIndices.sorted())
            assertEquals(39, writerA.latestIndex())
            assertEquals(40, writerA.countCommitsIn(0..100, AgentCommitType.IndexTypes))
        }
    }

    test("recovers cleanly after a backend connection is forcibly terminated") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 2) { db ->
            db.seedRootZero()
            val storage = PostgresAgentStorage(db, AgentId(0))
            assertEquals(0, storage.commit(StableUserMessage(listOf(ContentItem.InputText("before-drop")))))

            // Force-terminate one live backend connection in PostgreSQL.
            assertFailsWith<PostgresFailure> {
                db.transaction {
                    exec("SELECT pg_terminate_backend(pg_backend_pid())") { rs -> rs.next() }
                }
            }

            // HikariCP must discard the broken connection and complete subsequent reads and writes cleanly.
            assertEquals(1, storage.commit(StableUserMessage(listOf(ContentItem.InputText("after-drop")))))
            assertEquals(1, storage.latestIndex())
            assertEquals(2, storage.countCommitsIn(0..10, AgentCommitType.IndexTypes))
        }
    }

    test("one concurrent main-track CAS wins and a revert fences stale writes and even empty reads") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 8) { db ->
            db.seedRootZero()
            var historyCallbacks = 0
            val workerA = PostgresAgentStorage(db, AgentId(0), dispatcher = Dispatchers.IO, onHistoryChanged = { historyCallbacks++ })
            val workerB = PostgresAgentStorage(db, AgentId(0), dispatcher = Dispatchers.IO)
            val workerC = PostgresAgentStorage(db, AgentId(0), dispatcher = Dispatchers.IO)

            val (_, fInit) = workerA.beginTurn()
            val (revert, turn, initIndex) = fInit
            assertEquals(MainTrackFrontier(RevertClock(1), TurnClock(1), -1), fInit)
            assertEquals(0, workerA.commitIfAt(revert, turn, initIndex, listOf(message("m0"))))
            assertEquals(1, historyCallbacks)
            val f0 = workerA.currentMainTrackFrontier()
            assertEquals(fInit.copy(mainTrackIndex = 0), f0)

            val staleIdx = assertFailsWith<MainTrackFrontierMismatchException> {
                workerA.commitIfAt(revert, turn, initIndex, listOf(message("stale")))
            }
            assertEquals(initIndex, staleIdx.expectedMainTrackIndex)
            assertEquals(f0, staleIdx.actual)
            assertEquals(1, historyCallbacks)
            assertEquals(0, workerB.latestIndex())

            // Concurrent multi-connection commitIfAt race at the same frontier: exactly one wins.
            val racers = listOf(workerA, workerB, workerC, PostgresAgentStorage(db, AgentId(0), dispatcher = Dispatchers.IO))
            val raceResults = coroutineScope {
                racers.mapIndexed { idx, writer ->
                    async(Dispatchers.IO) {
                        runCatching {
                            writer.commitIfAt(revert, turn, f0.mainTrackIndex, listOf(message("race-$idx")))
                        }
                    }
                }.awaitAll()
            }
            assertEquals(1, raceResults.count { it.isSuccess })
            assertEquals(3, raceResults.count { it.exceptionOrNull() is MainTrackFrontierMismatchException })
            assertEquals(f0.copy(mainTrackIndex = 1), workerA.currentMainTrackFrontier())

            val reverted = workerB.revertTo(revert, turn, 0)
            assertEquals(TimelineHead(RevertClock(2), 0), reverted)
            assertEquals(reverted, workerA.currentHead())
            val callbacksBeforeZombie = historyCallbacks
            val zombieErr = assertFailsWith<RevertClockMismatchException> {
                workerA.commitIfAt(revert, turn, 0, listOf(message("zombie")))
            }
            assertEquals(revert, zombieErr.expected)
            assertEquals(reverted.revertClock, zombieErr.actual)
            assertEquals(callbacksBeforeZombie, historyCallbacks)
            assertFailsWith<RevertClockMismatchException> { workerC.revertTo(revert, turn, -1) }
            assertFailsWith<RevertClockMismatchException> { workerC.getFirstCommitsIn(IntRange.EMPTY, limit = 0, expectedRevertClock = revert) }
            assertFailsWith<RevertClockMismatchException> { workerC.countCommitsIn(200..300, expectedRevertClock = revert) }
            assertFailsWith<RevertClockMismatchException> {
                workerC.createAskUser(questions, expectedRevertClock = revert)
            }
            assertEquals(1, workerC.commitIfAt(reverted.revertClock, turn, 0, listOf(message("post-revert"))))
            assertEquals(TimelineHead(reverted.revertClock, 1), workerA.currentHead())
        }
    }

    test("pending settlements merge concurrent completions and do not overwrite unrelated records") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val storage = PostgresAgentStorage(db, AgentId(0))
            val secondStore = PostgresAgentStorage(db, AgentId(0))
            fun pending(id: String) = PendingAwait(
                callId = id,
                arguments = AwaitEventArguments(listOf(AwaitEventInput.Timeout(5_000L)), name = "wait"),
                timeoutAt = Instant.fromEpochSeconds(5),
            )
            val (first, second, other) = listOf(pending("first"), pending("second"), pending("other"))
            val (_, frontier) = storage.beginTurn()
            val (revert, turn, main) = frontier
            assertEquals(0, storage.commitIfAt(revert, turn, main, listOf(UnstableSnapshot(listOf(first, second, other)))))
            val indices = coroutineScope {
                listOf(storage to first, secondStore to second).map { (writer, record) ->
                    async(Dispatchers.IO) { writer.settlePendingIfAt(revert, turn, record, null) }
                }.awaitAll()
            }
            assertEquals(listOf(1, 2), indices.sorted())
            assertEquals(UnstableSnapshot(listOf(other)), storage.getCommitExact(2).single().commit)
            assertFailsWith<PendingRecordMismatchException> { storage.settlePendingIfAt(revert, turn, first, null) }
            assertEquals(2, storage.latestIndex())
        }
    }

    test("revert rolls back timeline truncation and clock advance if await cleanup fails") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val storage = PostgresAgentStorage(db, AgentId(0))
            val (_, frontier) = storage.beginTurn()
            storage.commitIfAt(
                revertClock = frontier.revertClock,
                turnClock = frontier.turnClock,
                mainTrackIndex = null,
                commits = emptyList(),
                pendingDrafts = listOf(
                    PendingToolDraft.Await(
                        PendingAwaitIntent(
                            callId = "timer",
                            arguments = AwaitEventArguments("wait", timeoutSeconds = 60),
                        ),
                    ),
                ),
            )
            db.transaction {
                assertEquals(1, exec("SELECT count(*) FROM event_awaits WHERE agent_id = 0 AND result_json IS NULL") { it.next(); it.getInt(1) })
                assertEquals(1, exec("SELECT count(*) FROM scheduled_jobs WHERE kind = 'await.expire'") { it.next(); it.getInt(1) })
                exec(
                    """
                    CREATE FUNCTION reject_timeout_delete() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN RAISE EXCEPTION 'injected timeout cleanup failure'; END;
                    $$
                    """.trimIndent(),
                )
                exec("CREATE TRIGGER reject_timeout_delete BEFORE DELETE ON scheduled_jobs FOR EACH ROW EXECUTE FUNCTION reject_timeout_delete()")
            }
            assertFailsWith<PostgresFailure> { storage.revertKeeping(-1) }
            assertEquals(TimelineHead(RevertClock(1), 0), storage.currentHead())
            db.transaction {
                assertEquals(1, exec("SELECT count(*) FROM event_awaits WHERE agent_id = 0 AND result_json IS NULL") { it.next(); it.getInt(1) })
                assertEquals(1, exec("SELECT count(*) FROM scheduled_jobs WHERE kind = 'await.expire'") { it.next(); it.getInt(1) })
                exec("DROP TRIGGER reject_timeout_delete ON scheduled_jobs")
                exec("DROP FUNCTION reject_timeout_delete()")
            }
            assertEquals(TimelineHead(RevertClock(2), -1), storage.revertKeeping(-1))
            db.transaction {
                assertEquals(0, exec("SELECT count(*) FROM event_awaits WHERE agent_id = 0 AND consumed_at IS NULL") { it.next(); it.getInt(1) })
                assertEquals(0, exec("SELECT count(*) FROM scheduled_jobs WHERE kind = 'await.expire'") { it.next(); it.getInt(1) })
                assertEquals(0, exec("SELECT count(*) FROM event_interests") { it.next(); it.getInt(1) })
                assertEquals(0, exec("SELECT count(*) FROM dynamic_events WHERE starts_with(event_id, 'await:')") { it.next(); it.getInt(1) })
            }
        }
    }

    test("suspendTransaction and PostgresAgentStorage.open execute on Java 25 Virtual Threads and preserve failure mapping") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val (isVirtual, threadName) = db.suspendTransaction {
                val thread = Thread.currentThread()
                thread.isVirtual to thread.name
            }
            assertTrue(isVirtual, "Expected suspendTransaction to execute on a Java 25 Virtual Thread")
            assertTrue(threadName.startsWith("kodex-pg-vt-"), "Expected kodex-pg-vt- virtual thread name, got $threadName")

            val storage = PostgresAgentStorage.open(db, AgentId(0))
            val idx = storage.commit(StableUserMessage(listOf(ContentItem.InputText("vt-hello"))))
            assertEquals(0, idx)
            assertEquals(
                StableUserMessage(listOf(ContentItem.InputText("vt-hello"))),
                storage.getFirstCommitsIn(0..0, AgentCommitType.IndexTypes, limit = 1).single().commit,
            )

            assertFailsWith<kotlinx.coroutines.CancellationException> {
                db.suspendTransaction {
                    throw kotlinx.coroutines.CancellationException("cancelled inside tx")
                }
            }

            val failure = assertFailsWith<PostgresFailure> {
                db.suspendTransaction {
                    exec("SELECT * FROM nonexistent_table_vt_check")
                }
            }
            assertEquals(PostgresErrorKind.SyntaxOrAccessError, failure.kind)
        }
    }

    test("v9 frontier projection, single-entry StableError, root vs child error isolation, and AskUser completion/unarchive rules") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val root = AgentId(0)
            val child = AgentId(1)
            db.transaction { insertTestAgent(1, root = 0, parent = 0) }
            val rootStorage = PostgresAgentStorage.open(db, root)
            val childStorage = PostgresAgentStorage.open(db, child)

            fun readAgentCols(id: AgentId) = db.transaction {
                val row = AgentsTable.select(
                    AgentsTable.completionStatus,
                    AgentsTable.frontierKind,
                    AgentsTable.lastErrorTurnClock,
                    AgentsTable.hasPendingAsk,
                ).where { AgentsTable.agentId eq id.value }.single()
                listOf(
                    row[AgentsTable.completionStatus],
                    row[AgentsTable.frontierKind],
                    row[AgentsTable.lastErrorTurnClock],
                    row[AgentsTable.hasPendingAsk],
                )
            }

            // Single-entry StableError enforcement on commitInitial, patchSettingsIfAt, and settlePendingIfAt.
            assertFailsWith<IllegalArgumentException> {
                rootStorage.commitInitial(RevertClock(1), listOf(StableError("forbidden")), Clock.System.now())
            }
            rootStorage.initialize(pgSettings("v9"))
            val (_, turn1) = rootStorage.beginTurn()
            assertFailsWith<IllegalArgumentException> {
                rootStorage.patchSettingsIfAt(
                    turn1.revertClock,
                    turn1.turnClock,
                    trailingCommits = listOf(StableError("forbidden")),
                    timestamp = Clock.System.now(),
                ) { null }
            }
            val patchPending = PendingPatch("call-p1", diff = Patch("*** Begin Patch\n*** End Patch", emptyList()))
            val awaitIntent = PendingAwaitIntent(
                callId = "call-a1",
                arguments = AwaitEventArguments("wait", timeoutSeconds = 60),
            )
            rootStorage.addPendingIfAt(turn1.revertClock, turn1.turnClock, patchPending, Clock.System.now())
            assertEquals(listOf(null, ExecutionFrontierKind.ToolPending.wireName, null, false), readAgentCols(root))
            assertFailsWith<IllegalArgumentException> {
                rootStorage.settlePendingIfAt(
                    turn1.revertClock,
                    turn1.turnClock,
                    patchPending,
                    completed = null,
                    trailingCommits = listOf(StableError("forbidden")),
                )
            }

            // Root StableError terminates active built-in waits & expiry jobs, records lastErrorTurnClock, does NOT complete/archive root or cancel pending AskUser.
            rootStorage.commitIfAt(
                revertClock = turn1.revertClock,
                turnClock = turn1.turnClock,
                mainTrackIndex = null,
                commits = emptyList(),
                timestamp = Clock.System.now(),
                pendingDrafts = listOf(PendingToolDraft.Ready(patchPending), PendingToolDraft.Await(awaitIntent)),
            )
            val rootAsk = rootStorage.createAskUser(questions, deliveryMode = AskUserDeliveryMode.SynchronousCli)
            assertEquals(listOf(null, ExecutionFrontierKind.ToolPending.wireName, null, true), readAgentCols(root))
            assertEquals(1, db.transaction { exec("SELECT count(*) FROM event_awaits WHERE agent_id = 0 AND consumed_at IS NULL") { it.next(); it.getInt(1) } })
            assertEquals(1, db.transaction { exec("SELECT count(*) FROM scheduled_jobs WHERE kind = 'await.expire'") { it.next(); it.getInt(1) } })

            val frontierBeforeError = rootStorage.currentMainTrackFrontier()
            rootStorage.commitIfAt(
                frontierBeforeError.revertClock,
                frontierBeforeError.turnClock,
                frontierBeforeError.mainTrackIndex,
                listOf(UnstableSnapshot(emptyList()), StableError("root boom")),
                Clock.System.now(),
            )
            assertEquals(turn1.turnClock, rootStorage.lastErrorTurnClock())
            assertEquals(listOf(null, ExecutionFrontierKind.Error.wireName, turn1.turnClock.value, true), readAgentCols(root))
            assertEquals(0, db.transaction { exec("SELECT count(*) FROM event_awaits WHERE agent_id = 0 AND consumed_at IS NULL") { it.next(); it.getInt(1) } })
            assertEquals(0, db.transaction { exec("SELECT count(*) FROM scheduled_jobs WHERE kind = 'await.expire'") { it.next(); it.getInt(1) } })
            assertEquals(0, db.transaction { exec("SELECT count(*) FROM dynamic_events WHERE starts_with(event_id, 'await:')") { it.next(); it.getInt(1) } })
            assertTrue(rootStorage.getAskUsersAt(rootStorage.latestIndex()).single().isPending)

            // Resume(Error) -> addPending leaves Error (last_error_turn_clock = NULL) -> orphan settlePending re-exposes Error with last_error_turn_clock = NULL.
            val (_, turn2) = rootStorage.beginTurn()
            rootStorage.addPendingIfAt(turn2.revertClock, turn2.turnClock, patchPending, Clock.System.now())
            assertNull(rootStorage.lastErrorTurnClock())
            assertEquals(listOf(null, ExecutionFrontierKind.ToolPending.wireName, null, true), readAgentCols(root))
            rootStorage.settlePendingIfAt(turn2.revertClock, turn2.turnClock, patchPending, completed = null)
            assertNull(rootStorage.lastErrorTurnClock())
            assertEquals(listOf(null, ExecutionFrontierKind.Error.wireName, null, true), readAgentCols(root))

            // Answering AskUser on an archived root clears sessions.archived_at atomically (roots cannot carry completion_status);
            // duplicate answer throws AskUserAlreadyAnswered and does not unarchive after re-archiving.
            assertEquals("23514", assertFailsWith<PostgresFailure> {
                db.transaction { AgentsTable.update({ AgentsTable.agentId eq 0 }) { it[completionStatus] = "success" } }
            }.sqlState)
            db.transaction {
                SessionsTable.update({ SessionsTable.rootAgentId eq 0 }) { it[archivedAt] = Instant.parse("2026-12-10T00:00:00Z") }
            }
            rootStorage.answerAskUser(rootAsk.askId, answer)
            assertEquals(listOf(null, ExecutionFrontierKind.Error.wireName, null, false), readAgentCols(root))
            assertNull(db.transaction {
                SessionsTable.select(SessionsTable.archivedAt).where { SessionsTable.rootAgentId eq 0 }.single()[SessionsTable.archivedAt]
            })
            db.transaction {
                SessionsTable.update({ SessionsTable.rootAgentId eq 0 }) { it[archivedAt] = Instant.parse("2026-12-10T01:00:00Z") }
            }
            assertFailsWith<AskUserAlreadyAnswered> { rootStorage.answerAskUser(rootAsk.askId, answer) }
            assertNotNull(db.transaction {
                SessionsTable.select(SessionsTable.archivedAt).where { SessionsTable.rootAgentId eq 0 }.single()[SessionsTable.archivedAt]
            })

            // Completed child still permits createAskUser; answering reopens child without clearing root's archived_at,
            // and child revert recomputes child frontier_kind.
            val (_, childTurn) = childStorage.beginTurn()
            childStorage.commitIfAt(childTurn.revertClock, childTurn.turnClock, null, listOf(pgSettings("child-work"), message("child work")))
            db.transaction {
                AgentsTable.update({ AgentsTable.agentId eq 1 }) { it[completionStatus] = "success" }
            }
            val childAsk = childStorage.createAskUser(questions, deliveryMode = AskUserDeliveryMode.SynchronousCli)
            assertEquals(listOf("success", ExecutionFrontierKind.UserMessage.wireName, null, true), readAgentCols(child))
            childStorage.answerAskUser(childAsk.askId, answer)
            assertEquals(listOf(null, ExecutionFrontierKind.UserMessage.wireName, null, false), readAgentCols(child))
            assertNotNull(db.transaction {
                SessionsTable.select(SessionsTable.archivedAt).where { SessionsTable.rootAgentId eq 0 }.single()[SessionsTable.archivedAt]
            })
            childStorage.revertTo(childTurn.revertClock, childTurn.turnClock, -1)
            assertEquals(listOf(null, ExecutionFrontierKind.Empty.wireName, null, false), readAgentCols(child))
        }
    }

    test("revertTo atomically cancels retained SynchronousCli asks and updates Postgres has_pending_ask and session catalog") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val historySignals = mutableListOf<Set<AgentCommitType>?>()
            val groupSignals = mutableListOf<Set<AgentCwd>>()
            val storage = PostgresAgentStorage.open(
                db,
                AgentId(0),
                onHistoryChanged = { historySignals += it },
                onSessionGroupsChanged = { groupSignals += it },
            )
            fun hasPendingAskCol(): Boolean = db.transaction {
                AgentsTable.select(AgentsTable.hasPendingAsk).where { AgentsTable.agentId eq 0 }
                    .single()[AgentsTable.hasPendingAsk]
            }

            val (_, turn) = storage.beginTurn()
            storage.commitInitial(turn.revertClock, listOf(pgSettings("revert-sync-ask")), Clock.System.now())
            val syncAsk = storage.createAskUser(questions, deliveryMode = AskUserDeliveryMode.SynchronousCli)
            val asyncAsk = storage.createAskUser(questions, deliveryMode = AskUserDeliveryMode.SteerTurn)
            val mixedBoundary = storage.currentHead().headIndex
            storage.commitIfAt(turn.revertClock, turn.turnClock, 0, listOf(message("after-asks")), Clock.System.now())
            assertTrue(hasPendingAskCol())

            // Case 1: mixed SynchronousCli + SteerTurn retained -> sync cancelled, async kept, has_pending_ask stays true.
            historySignals.clear()
            groupSignals.clear()
            val rev1 = storage.revertTo(turn.revertClock, turn.turnClock, mixedBoundary)
            assertEquals(mixedBoundary + 1, rev1.headIndex)
            assertEquals(0, storage.currentMainTrackFrontier().mainTrackIndex)
            assertTrue(hasPendingAskCol())
            assertEquals(listOf<Set<AgentCommitType>?>(null), historySignals)
            assertEquals(1, groupSignals.size)
            val afterMixed = storage.getAskUsersAt(rev1.headIndex)
            assertEquals(AskUserCancellationReason.WaiterDisconnected, afterMixed.single { it.askId == syncAsk.askId }.cancelled?.reason)
            assertTrue(afterMixed.single { it.askId == asyncAsk.askId }.isPending)

            // Case 2: sync-only retained with deleted == 0 (head no-op revert) -> sync cancelled, has_pending_ask becomes false,
            // and catalog notification still fires for the root session.
            storage.answerAskUser(asyncAsk.askId, answer, expectedRevertClock = rev1.revertClock)
            assertFalse(hasPendingAskCol())
            val syncOnly = storage.createAskUser(questions, deliveryMode = AskUserDeliveryMode.SynchronousCli, expectedRevertClock = rev1.revertClock)
            assertTrue(hasPendingAskCol())
            val syncOnlyHead = storage.currentHead()
            historySignals.clear()
            groupSignals.clear()
            val rev2 = storage.revertTo(syncOnlyHead.revertClock, turn.turnClock, syncOnlyHead.headIndex)
            assertEquals(syncOnlyHead.headIndex + 1, rev2.headIndex)
            assertFalse(hasPendingAskCol())
            assertEquals(listOf<Set<AgentCommitType>?>(null), historySignals)
            assertEquals(1, groupSignals.size)
            assertEquals(
                AskUserCancellationReason.WaiterDisconnected,
                storage.getAskUsersAt(rev2.headIndex).single { it.askId == syncOnly.askId }.cancelled?.reason,
            )

            // Case 3: no pending sync asks -> zero append, headIndex stays unchanged.
            val rev3 = storage.revertTo(rev2.revertClock, turn.turnClock, rev2.headIndex)
            assertEquals(rev2.headIndex, rev3.headIndex)
            assertFalse(hasPendingAskCol())
        }
    }

    test("commitIfAt with UnstableSnapshot atomically terminates only removed built-in waits and rolls back on cleanup failure") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val storage = PostgresAgentStorage.open(db, AgentId(0))
            val (_, turn) = storage.beginTurn()
            storage.commitInitial(turn.revertClock, listOf(pgSettings("before-switch")), Clock.System.now())
            val pendingIdx = storage.commitIfAt(
                revertClock = turn.revertClock,
                turnClock = turn.turnClock,
                mainTrackIndex = 0,
                commits = emptyList(),
                pendingDrafts = listOf(
                    PendingToolDraft.Await(
                        PendingAwaitIntent(
                            callId = "await-a",
                            arguments = AwaitEventArguments("wait-a", timeoutSeconds = 60),
                        ),
                    ),
                    PendingToolDraft.Await(
                        PendingAwaitIntent(
                            callId = "await-b",
                            arguments = AwaitEventArguments("wait-b", timeoutSeconds = 120),
                        ),
                    ),
                ),
            )
            val materialized = (storage.getCommitExact(pendingIdx, setOf(AgentCommitType.UnstableSnapshot)).single().commit as UnstableSnapshot).events
            val first = materialized[0] as PendingAwait
            val second = materialized[1] as PendingAwait
            val firstAwaitKey = checkNotNull(first.awaitId).value.toString()
            val secondAwaitKey = checkNotNull(second.awaitId).value.toString()

            db.transaction {
                exec(
                    """
                    INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, created_at)
                    VALUES (0, 'schedule-wakeup:keep-me', '{}', statement_timestamp())
                    """.trimIndent(),
                )
            }
            fun activeExpiryJobKeys(): Set<String> = db.transaction {
                buildSet {
                    exec("SELECT job_key FROM scheduled_jobs WHERE kind = 'await.expire'") { rs ->
                        while (rs.next()) add(rs.getString(1))
                    }
                }
            }
            fun outboxCommandIds(): Set<String> = db.transaction {
                buildSet {
                    exec("SELECT command_id FROM pg_wakeup_outbox WHERE agent_id = 0") { rs ->
                        while (rs.next()) add(rs.getString(1))
                    }
                }
            }
            assertEquals(setOf(firstAwaitKey, secondAwaitKey), activeExpiryJobKeys())
            assertEquals(setOf("schedule-wakeup:keep-me"), outboxCommandIds())

            // Inject delete failure: entire switch-style commit batch must roll back atomically.
            db.transaction {
                exec(
                    """
                    CREATE FUNCTION reject_switch_timeout_delete() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN RAISE EXCEPTION 'injected switch timeout cleanup failure'; END;
                    $$
                    """.trimIndent(),
                )
                exec("CREATE TRIGGER reject_switch_timeout_delete BEFORE DELETE ON scheduled_jobs FOR EACH ROW EXECUTE FUNCTION reject_switch_timeout_delete()")
            }
            assertFailsWith<PostgresFailure> {
                storage.commitIfAt(
                    turn.revertClock,
                    turn.turnClock,
                    pendingIdx,
                    listOf(UnstableSnapshot(emptyList()), pgSettings("after-switch")),
                    replayThrough = pendingIdx,
                )
            }
            assertEquals(TimelineHead(turn.revertClock, pendingIdx), storage.currentHead())
            assertEquals(setOf(firstAwaitKey, secondAwaitKey), activeExpiryJobKeys())

            // Drop trigger: partial replacement closes only removed await-a while keeping await-b and unrelated outbox rows.
            db.transaction {
                exec("DROP TRIGGER reject_switch_timeout_delete ON scheduled_jobs")
                exec("DROP FUNCTION reject_switch_timeout_delete()")
            }
            val partialIdx = storage.commitIfAt(
                turn.revertClock,
                turn.turnClock,
                pendingIdx,
                listOf(UnstableSnapshot(listOf(second))),
                replayThrough = pendingIdx,
            )
            assertEquals(setOf(secondAwaitKey), activeExpiryJobKeys())
            assertEquals(setOf("schedule-wakeup:keep-me"), outboxCommandIds())

            // Empty snapshot clears remaining await-b without touching unrelated outbox rows.
            val clearedIdx = storage.commitIfAt(
                turn.revertClock,
                turn.turnClock,
                partialIdx,
                listOf(UnstableSnapshot(emptyList()), pgSettings("after-switch")),
                replayThrough = partialIdx,
            )
            assertEquals(partialIdx + 1, clearedIdx)
            assertEquals(emptySet(), activeExpiryJobKeys())
            assertEquals(setOf("schedule-wakeup:keep-me"), outboxCommandIds())
        }
    }

    test("createAskUser atomically rejects uninitialized and NoQuestion agents under row lock without writing snapshots or notifications") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val historySignals = mutableListOf<Set<AgentCommitType>?>()
            val groupSignals = mutableListOf<Set<AgentCwd>>()
            val storage = PostgresAgentStorage.open(
                db,
                AgentId(0),
                onHistoryChanged = { historySignals += it },
                onSessionGroupsChanged = { groupSignals += it },
            )
            fun hasPendingAskCol(): Boolean = db.transaction {
                AgentsTable.select(AgentsTable.hasPendingAsk).where { AgentsTable.agentId eq 0 }
                    .single()[AgentsTable.hasPendingAsk]
            }

            // Uninitialized timeline must fail atomically with zero writes/notifications.
            val uninitFailure = assertFailsWith<AskUserDisabledException> { storage.createAskUser(questions) }
            assertEquals(AgentId(0), uninitFailure.agentId)
            assertEquals(-1, storage.currentHead().headIndex)
            assertFalse(hasPendingAskCol())
            assertTrue(historySignals.isEmpty())
            assertTrue(groupSignals.isEmpty())

            // Initialized with AskUser succeeds and allocates AskId(1).
            val askSettings = pgSettings("ask-gate")
            storage.initialize(askSettings)
            val first = storage.createAskUser(questions)
            assertEquals(AskId(1), first.askId)
            assertTrue(hasPendingAskCol())
            storage.answerAskUser(first.askId, answer)
            assertFalse(hasPendingAskCol())

            // Switching to NoQuestion blocks createAskUser atomically without writing snapshots or notifications.
            storage.commit(askSettings.copy(requestUserInputMode = RequestUserInputMode.NoQuestion))
            val before = storage.currentHead()
            historySignals.clear()
            groupSignals.clear()
            val disabledFailure = assertFailsWith<AskUserDisabledException> {
                storage.createAskUser(questions, expectedRevertClock = before.revertClock)
            }
            assertEquals(AgentId(0), disabledFailure.agentId)
            assertEquals(before, storage.currentHead())
            assertFalse(hasPendingAskCol())
            assertEquals(listOf(first.askId), storage.getAskUsersAt(before.headIndex).map { it.askId })
            assertTrue(historySignals.isEmpty())
            assertTrue(groupSignals.isEmpty())

            // Re-enabling AskUser allocates AskId(2) (rejected attempt consumed no AskId).
            storage.commit(askSettings.copy(requestUserInputMode = RequestUserInputMode.AskUser))
            val second = storage.createAskUser(questions)
            assertEquals(AskId(2), second.askId)
        }
    }

    test("sub-microsecond timestamps normalize consistently between TIMESTAMPTZ columns and JSON commit payloads") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val storage = PostgresAgentStorage.open(db, AgentId(0))
            storage.initialize(pgSettings("sub-micro"))

            // 1. appendMessageCommit normalizes sub-microsecond nanos (testing second rollover .999999999 -> +1s).
            val msgRaw = Instant.fromEpochSeconds(1_700_000_001L, 999_999_999)
            val msgExpected = Instant.fromEpochSeconds(1_700_000_002L, 0)
            val msgCommit = storage.appendMessageCommit("note", timestamp = msgRaw)
            assertEquals(msgExpected, msgCommit.createdAt)
            assertEquals(msgExpected, storage.getCommitExact(msgCommit.index, AgentCommitType.MessageCommitTypes).single().createdAt)

            // 2. createAskUser (round up .789) + answerAskUser (round down .499) match TIMESTAMPTZ and JSON.
            val createRaw = Instant.fromEpochSeconds(1_700_000_002L, 123_456_789)
            val createExpected = Instant.fromEpochSeconds(1_700_000_002L, 123_457_000)
            val created = storage.createAskUser(questions, timestamp = createRaw)
            assertEquals(createExpected, created.createdAt)
            val createCommit = storage.getCommitExact(storage.latestIndex(), setOf(AgentCommitType.AskUserSnapshot)).single()
            assertEquals(createExpected, createCommit.createdAt)
            assertEquals(createCommit.createdAt, (createCommit.commit as AskUserSnapshot).entries.single().createdAt)

            val answerRaw = Instant.fromEpochSeconds(1_700_000_003L, 987_654_499)
            val answerExpected = Instant.fromEpochSeconds(1_700_000_003L, 987_654_000)
            val answered = storage.answerAskUser(created.askId, answer, timestamp = answerRaw)
            assertEquals(answerExpected, answered.answer?.answeredAt)
            val answerCommit = storage.getCommitExact(storage.latestIndex(), setOf(AgentCommitType.AskUserSnapshot)).single()
            assertEquals(answerExpected, answerCommit.createdAt)
            assertEquals(answerCommit.createdAt, (answerCommit.commit as AskUserSnapshot).entries.single().answer?.answeredAt)

            // 3. cancelAskUser + cancelPendingAskUsersInTransaction + cancelRetainedSynchronousAsks match TIMESTAMPTZ and JSON.
            val pendingOne = storage.createAskUser(questions, timestamp = Instant.fromEpochSeconds(1_700_000_004L, 111_222_333))
            val cancelOneRaw = Instant.fromEpochSeconds(1_700_000_005L, 555_666_777)
            val cancelOneExpected = Instant.fromEpochSeconds(1_700_000_005L, 555_667_000)
            val cancelledOne = assertNotNull(storage.cancelAskUser(pendingOne.askId, AskUserCancellationReason.WaiterDisconnected, timestamp = cancelOneRaw))
            assertEquals(cancelOneExpected, cancelledOne.cancelled?.cancelledAt)
            val cancelOneCommit = storage.getCommitExact(storage.latestIndex(), setOf(AgentCommitType.AskUserSnapshot)).single()
            assertEquals(cancelOneExpected, cancelOneCommit.createdAt)
            assertEquals(cancelOneCommit.createdAt, (cancelOneCommit.commit as AskUserSnapshot).entries.last().cancelled?.cancelledAt)

            val pendingTx = storage.createAskUser(questions, timestamp = Instant.fromEpochSeconds(1_700_000_006L, 444_555_666))
            val cancelTxRaw = Instant.fromEpochSeconds(1_700_000_007L, 888_999_500)
            val cancelTxExpected = Instant.fromEpochSeconds(1_700_000_007L, 889_000_000)
            val cancelledTx = db.transaction {
                cancelPendingAskUsersInTransaction(AgentId(0), AskUserCancellationReason.WaiterDisconnected, timestamp = cancelTxRaw)
            }.single()
            assertEquals(pendingTx.askId, cancelledTx.askId)
            assertEquals(cancelTxExpected, cancelledTx.cancelled?.cancelledAt)
            val cancelTxCommit = storage.getCommitExact(storage.latestIndex(), setOf(AgentCommitType.AskUserSnapshot)).single()
            assertEquals(cancelTxExpected, cancelTxCommit.createdAt)
            assertEquals(cancelTxCommit.createdAt, (cancelTxCommit.commit as AskUserSnapshot).entries.last().cancelled?.cancelledAt)

            val syncAsk = storage.createAskUser(
                questions,
                timestamp = Instant.fromEpochSeconds(1_700_000_008L, 123_456_789),
                deliveryMode = AskUserDeliveryMode.SynchronousCli,
            )
            val (headBeforeRevert, turnForRevert) = storage.beginTurn()
            val reverted = storage.revertTo(headBeforeRevert.revertClock, turnForRevert.turnClock, headBeforeRevert.headIndex)
            val syncCancelCommit = storage.getCommitExact(reverted.headIndex, setOf(AgentCommitType.AskUserSnapshot)).single()
            val cancelledSync = (syncCancelCommit.commit as AskUserSnapshot).entries.single { it.askId == syncAsk.askId }
            assertEquals(AskUserCancellationReason.WaiterDisconnected, cancelledSync.cancelled?.reason)
            assertEquals(reverted.revertClock, cancelledSync.cancelled?.resolvedEpoch)
            assertEquals(syncCancelCommit.createdAt, cancelledSync.cancelled?.cancelledAt)
            assertEquals(0, syncCancelCommit.createdAt.nanosecondsOfSecond % 1_000)
        }
    }
}
