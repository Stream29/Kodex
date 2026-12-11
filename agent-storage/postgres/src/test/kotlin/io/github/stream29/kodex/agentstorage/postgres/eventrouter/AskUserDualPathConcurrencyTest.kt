package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdWorkspace
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwdResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSetCwd
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.StorageTestDaemonId
import io.github.stream29.kodex.agentstorage.postgres.withIsolatedPostgresDatabaseSuspend
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private fun sampleQuestions(label: String): RequestUserInputArgs =
    RequestUserInputArgs(listOf(RequestUserInputQuestion("choice", label, "Pick an option")))

private fun sampleResponse(value: String): RequestUserInputResponse =
    RequestUserInputResponse(mapOf("choice" to RequestUserInputAnswer(listOf(value))))

/**
 * Mirrors production single-PG-transaction dual-path AskUser answer semantics:
 * - Always emits the epoch-scoped EventRouter answer key in the same transaction.
 * - For `SteerTurn` (`wait=false`), also inserts a steer wakeup into `pg_wakeup_outbox` in the same transaction.
 * - For `SynchronousCli` (`wait=true`), does NOT insert a steer wakeup into `pg_wakeup_outbox`.
 */
private suspend fun PostgresAgentStorage.answerAskUserDualPath(
    router: EventRouter,
    askId: AskId,
    response: RequestUserInputResponse,
    expectedRevertClock: RevertClock?,
): AskUserEntry = answerAskUser(askId, response, Clock.System.now(), expectedRevertClock) { answered, revertClock ->
    val eventKey = EventRouter.askUserAnsweredEventKey(agentId, revertClock.value, answered.askId.value.toString())
    val payload = Json.encodeToJsonElement(RequestUserInputResponse.serializer(), response)
    router.emitInTransaction(this, eventKey, payload)
    if (answered.deliveryMode == AskUserDeliveryMode.SteerTurn) {
        insertSteerWakeupOutbox(
            agentId = agentId,
            commandId = "ask-answer:${agentId.value}:${revertClock.value}:${answered.askId.value}",
            payloadJson = buildJsonObject {
                put("type", JsonPrimitive("steer"))
                put("askId", JsonPrimitive(answered.askId.value))
                put("epoch", JsonPrimitive(revertClock.value))
                put("answer", payload)
            }.toString(),
        )
    }
}

private fun JdbcTransaction.insertSteerWakeupOutbox(agentId: AgentId, commandId: String, payloadJson: String) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, created_at)
        VALUES (?, ?, ?, statement_timestamp())
        ON CONFLICT (agent_id, command_id) DO NOTHING
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.setString(2, commandId)
        stmt.setString(3, payloadJson)
        stmt.executeUpdate()
    }
}

val askUserDualPathConcurrencyTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("wait=true (SynchronousCli) vs wait=false (SteerTurn) single-PG-tx semantics and atomic rollback") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 10) { db ->
            val agentId = AgentId(201)
            db.seedAgent(agentId.value)
            val storage = PostgresAgentStorage.open(db, agentId)
            storage.initialize(testSettings("ask-dual-path"))
            val router = EventRouter(db)
            val initialFrontier = storage.currentMainTrackFrontier()
            assertEquals(MainTrackFrontier(RevertClock(1), TurnClock(0), 0), initialFrontier)

            val syncAsk = storage.createAskUser(
                sampleQuestions("sync"),
                Clock.System.now(),
                AskUserDeliveryMode.SynchronousCli,
                RevertClock(1),
            )
            val asyncAsk = storage.createAskUser(
                sampleQuestions("async"),
                Clock.System.now(),
                AskUserDeliveryMode.SteerTurn,
                RevertClock(1),
            )
            assertEquals(AskId(1), syncAsk.askId)
            assertEquals(AskId(2), asyncAsk.askId)
            // Both A-track writes advance headIndex without moving mainTrackIndex.
            assertEquals(2, storage.currentHead().headIndex)
            assertEquals(initialFrontier, storage.currentMainTrackFrontier())

            // Path 1: wait=true (SynchronousCli) wakes CLI EventRouter waiter without touching pg_wakeup_outbox.
            val cliWaitGroup = UUID.randomUUID()
            val syncKey = EventRouter.askUserAnsweredEventKey(agentId, 1L, syncAsk.askId.value.toString())
            assertEquals(EventSelectResult.Pending, router.await(EventAwaitRequest(cliWaitGroup, listOf(syncKey))))

            val syncResponse = sampleResponse("approved-sync")
            storage.answerAskUserDualPath(router, syncAsk.askId, syncResponse, RevertClock(1))

            val syncWon = assertIs<EventSelectResult.Won>(router.read(cliWaitGroup))
            assertEquals(syncKey, syncWon.eventKey)
            assertEquals(Json.encodeToJsonElement(RequestUserInputResponse.serializer(), syncResponse), syncWon.payload)
            assertEquals(0, db.countRows("pg_wakeup_outbox"), "SynchronousCli answer must not enqueue a turn steer wakeup")
            assertEquals(initialFrontier, storage.currentMainTrackFrontier())

            // Path 2 failure injection: a DB failure on pg_wakeup_outbox rolls back the entire single PG transaction.
            db.suspendTransaction {
                exec("ALTER TABLE pg_wakeup_outbox ADD CONSTRAINT reject_async_ask CHECK (agent_id <> ${agentId.value})")
            }
            val asyncResponse = sampleResponse("approved-async")
            assertFailsWith<PostgresFailure> {
                storage.answerAskUserDualPath(router, asyncAsk.askId, asyncResponse, RevertClock(1))
            }
            val asyncKey = EventRouter.askUserAnsweredEventKey(agentId, 1L, asyncAsk.askId.value.toString())
            val afterRollback = storage.getAskUsersAt(storage.currentHead().headIndex).first { it.askId == asyncAsk.askId }
            assertNull(afterRollback.answer, "Rolled-back outbox write must not persist AskUser answer")
            assertEquals(0, db.countRows("event_promises", "event_key = '$asyncKey' AND status = 'RESOLVED'"))
            assertEquals(0, db.countRows("pg_wakeup_outbox"))

            // Remove injected constraint: single PG tx now commits snapshot + event_promise + pg_wakeup_outbox atomically.
            db.suspendTransaction {
                exec("ALTER TABLE pg_wakeup_outbox DROP CONSTRAINT reject_async_ask")
            }
            withRedisTurnNamespace { redis, ns ->
                coroutineScope {
                    EventRouterNotifications(db, router, this).use { notifications ->
                        storage.answerAskUserDualPath(router, asyncAsk.askId, asyncResponse, RevertClock(1))
                        assertEquals(1, db.countRows("pg_wakeup_outbox", "agent_id = ${agentId.value}"))
                        assertEquals(1, db.countRows("event_promises", "event_key = '$asyncKey' AND status = 'RESOLVED'"))
                        assertEquals(initialFrontier, storage.currentMainTrackFrontier())

                        // Drain pg_wakeup_outbox into real Redis 7 via EventRouterWorkers.
                        EventRouterWorkers(
                            db,
                            router,
                            this,
                            notifications,
                            delivery = { entry ->
                                assertEquals("ACCEPTED", ns.enqueue(redis, entry.commandId, "fp-${entry.commandId}", entry.payload.toString()))
                            },
                            outboxSweepInterval = 25.milliseconds,
                        ).use {
                            withTimeout(5.seconds) {
                                while (db.countRows("pg_wakeup_outbox") != 0) delay(15.milliseconds)
                            }
                        }
                        val queued = ns.listQueue(redis)
                        assertEquals(1, queued.size)
                        val decoded = Json.parseToJsonElement(queued.single()).jsonObject
                        assertEquals("steer", decoded.getValue("type").jsonPrimitive.content)
                        assertEquals(asyncAsk.askId.value, decoded.getValue("askId").jsonPrimitive.content.toInt())
                    }
                }
            }
        }
    }

    test("ToolPending running ask create --wait does not deadlock or invalidate active turn MainTrackFrontier") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 10) { db ->
            val agentId = AgentId(202)
            db.seedAgent(agentId.value)
            val turnStorage = PostgresAgentStorage.open(db, agentId)
            val operatorStorage = PostgresAgentStorage.open(db, agentId)
            turnStorage.initialize(testSettings("tool-pending-ask"))

            // Turn enters ToolPending with a PendingSetCwd at mainTrackIndex = 1.
            val (_, turnFrontier) = turnStorage.beginTurn()
            val pendingTool = PendingSetCwd(callId = "call-ask-wait", rawCwd = "/work/ask")
            val pendingIdx = turnStorage.commitIfAt(
                turnFrontier.revertClock,
                turnFrontier.turnClock,
                turnFrontier.mainTrackIndex,
                listOf(UnstableSnapshot(listOf(pendingTool))),
            )
            assertEquals(1, pendingIdx)
            val activeFrontier = turnStorage.currentMainTrackFrontier()
            assertEquals(MainTrackFrontier(RevertClock(1), TurnClock(1), 1), activeFrontier)

            val router = EventRouter(db)
            coroutineScope {
                EventRouterNotifications(db, router, this).use { notifications ->
                    val askReady = CompletableDeferred<AskId>()
                    val waitGroup = UUID.randomUUID()

                    // Tool execution runs `ask create --wait` (SynchronousCli) while turn stays in ToolPending.
                    val cliWaiter = async(Dispatchers.IO) {
                        val created = turnStorage.createAskUser(
                            sampleQuestions("tool-confirm"),
                            Clock.System.now(),
                            AskUserDeliveryMode.SynchronousCli,
                            activeFrontier.revertClock,
                        )
                        val key = EventRouter.askUserAnsweredEventKey(agentId, activeFrontier.revertClock.value, created.askId.value.toString())
                        notifications.withSubscription(waitGroup) { signals ->
                            var state = router.await(EventAwaitRequest(waitGroup, listOf(key)))
                            askReady.complete(created.askId)
                            while (state == EventSelectResult.Pending) {
                                signals.receive()
                                state = router.read(waitGroup) ?: error("Wait group vanished")
                            }
                            assertIs<EventSelectResult.Won>(state)
                        }
                    }

                    // Operator answers concurrently from another connection.
                    val operator = async(Dispatchers.IO) {
                        val askId = withTimeout(5.seconds) { askReady.await() }
                        operatorStorage.answerAskUserDualPath(
                            router,
                            askId,
                            sampleResponse("tool-ok"),
                            expectedRevertClock = activeFrontier.revertClock,
                        )
                    }

                    val won = withTimeout(10.seconds) {
                        operator.await()
                        cliWaiter.await()
                    }
                    assertTrue(won.payload.toString().contains("tool-ok"))
                }
            }

            // Head advanced by +2 (create + answer on A-track), but active turn's MainTrackFrontier is completely untouched.
            assertEquals(TimelineHead(RevertClock(1), 3), turnStorage.currentHead())
            assertEquals(activeFrontier, turnStorage.currentMainTrackFrontier())
            assertEquals(0, db.countRows("pg_wakeup_outbox"))

            // Active turn settles PendingSetCwd and commits follow-up message using its original frontier without conflict.
            val completed = StableSetCwd(
                callId = pendingTool.callId,
                target = SetCwdWorkspace(StorageTestDaemonId, "/work/ask"),
                result = StableSetCwdResult.Success(
                    previous = SetCwdWorkspace(StorageTestDaemonId, "."),
                    updated = SetCwdWorkspace(StorageTestDaemonId, "/work/ask"),
                ),
            )
            val settledIdx = turnStorage.settlePendingIfAt(activeFrontier.revertClock, activeFrontier.turnClock, pendingTool, completed)
            assertEquals(4, settledIdx)
            val nextIdx = turnStorage.commitIfAt(
                activeFrontier.revertClock,
                activeFrontier.turnClock,
                settledIdx,
                listOf(userMsg("after-tool-ask")),
            )
            assertEquals(5, nextIdx)
            assertEquals(5, turnStorage.currentMainTrackFrontier().mainTrackIndex)
        }
    }

    test("concurrent identical and conflicting answers to the same AskId yield strictly one consistent winner") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 16) { db ->
            val agentId = AgentId(203)
            db.seedAgent(agentId.value)
            val seedStorage = PostgresAgentStorage.open(db, agentId)
            seedStorage.initialize(testSettings("ask-race"))
            val ask = seedStorage.createAskUser(
                sampleQuestions("concurrent-answer"),
                Clock.System.now(),
                AskUserDeliveryMode.SteerTurn,
                RevertClock(1),
            )
            val router = EventRouter(db)

            val racers = List(16) { idx ->
                val choice = if (idx % 2 == 0) "option-A" else "option-B"
                PostgresAgentStorage.open(db, agentId) to choice
            }

            val outcomes = coroutineScope {
                val start = CompletableDeferred<Unit>()
                val jobs = racers.map { (store, choice) ->
                    async(Dispatchers.IO) {
                        start.await()
                        runCatching {
                            store.answerAskUserDualPath(router, ask.askId, sampleResponse(choice), RevertClock(1))
                        } to choice
                    }
                }
                start.complete(Unit)
                withTimeout(15.seconds) { jobs.awaitAll() }
            }

            val successes = outcomes.filter { it.first.isSuccess }
            val failures = outcomes.filter { it.first.isFailure }
            assertEquals(1, successes.size, "Exactly one concurrent answer must win")
            assertEquals(15, failures.size)
            assertTrue(failures.all { it.first.exceptionOrNull() is AskUserAlreadyAnswered })

            val winningEntry = successes.single().first.getOrThrow()
            val winningChoice = successes.single().second
            val expectedResponse = sampleResponse(winningChoice)
            assertEquals(expectedResponse, winningEntry.answer?.response)

            // Snapshot, event_promises, and pg_wakeup_outbox must all agree on the exact same winning answer.
            val stored = seedStorage.getAskUsersAt(seedStorage.currentHead().headIndex).single { it.askId == ask.askId }
            assertEquals(expectedResponse, stored.answer?.response)

            val eventKey = EventRouter.askUserAnsweredEventKey(agentId, 1L, ask.askId.value.toString())
            val probeGroup = UUID.randomUUID()
            val latched = assertIs<EventSelectResult.Won>(router.await(EventAwaitRequest(probeGroup, listOf(eventKey))))
            assertEquals(Json.encodeToJsonElement(RequestUserInputResponse.serializer(), expectedResponse), latched.payload)

            assertEquals(1, db.countRows("pg_wakeup_outbox", "agent_id = ${agentId.value}"))
            val outboxPayload = db.suspendTransaction {
                exec("SELECT payload_json FROM pg_wakeup_outbox WHERE agent_id = ${agentId.value}") { rs ->
                    check(rs.next())
                    val json = rs.getString(1)
                    check(!rs.next())
                    json
                }
            }
            val outboxAnswer = Json.parseToJsonElement(assertNotNull(outboxPayload)).jsonObject.getValue("answer")
            assertEquals(Json.encodeToJsonElement(RequestUserInputResponse.serializer(), expectedResponse), outboxAnswer)
        }
    }

    test("concurrent answerAskUser and revertTo serialize cleanly with single consistent outcome and epoch isolation") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 12) { db ->
            val agentId = AgentId(204)
            db.seedAgent(agentId.value)
            val answerer = PostgresAgentStorage.open(db, agentId)
            val reverter = PostgresAgentStorage.open(db, agentId)
            answerer.initialize(testSettings("ask-vs-revert"))
            val router = EventRouter(db)

            var answerWonFirstCount = 0
            var revertWonFirstCount = 0

            repeat(12) { round ->
                val (_, frontier) = reverter.beginTurn()
                val baseIndex = reverter.currentHead().headIndex
                val ask = answerer.createAskUser(
                    sampleQuestions("round-$round"),
                    Clock.System.now(),
                    AskUserDeliveryMode.SteerTurn,
                    frontier.revertClock,
                )
                val epoch = frontier.revertClock
                val eventKey = EventRouter.askUserAnsweredEventKey(agentId, epoch.value, ask.askId.value.toString())
                val waitGroup = UUID.randomUUID()
                assertEquals(
                    EventSelectResult.Pending,
                    router.await(EventAwaitRequest(waitGroup, listOf(eventKey), agentId, epoch.value, "ask-$round")),
                )

                val useExpectedClock = round % 2 == 0
                val (answerOutcome, revertOutcome) = coroutineScope {
                    val start = CompletableDeferred<Unit>()
                    val answerJob = async(Dispatchers.IO) {
                        start.await()
                        runCatching {
                            answerer.answerAskUserDualPath(
                                router,
                                ask.askId,
                                sampleResponse("ans-$round"),
                                expectedRevertClock = if (useExpectedClock) epoch else null,
                            )
                        }
                    }
                    val revertJob = async(Dispatchers.IO) {
                        start.await()
                        runCatching {
                            reverter.revertTo(epoch, frontier.turnClock, baseIndex)
                        }
                    }
                    start.complete(Unit)
                    withTimeout(10.seconds) { answerJob.await() to revertJob.await() }
                }

                // Revert always succeeds because its frontier matches (answer only touches A-track, never turnClock/revertClock).
                val revertedHead = revertOutcome.getOrThrow()
                assertEquals(RevertClock(epoch.value + 1), revertedHead.revertClock)
                assertEquals(baseIndex, revertedHead.headIndex)
                assertTrue(
                    reverter.getAskUsersAt(revertedHead.headIndex).none { it.askId == ask.askId && it.questions == ask.questions },
                    "Reverted ask must be absent after revertTo",
                )
                assertEquals(0, db.countRows("pending_event_waiters", "select_group_id = '$waitGroup'"))

                if (answerOutcome.isSuccess) {
                    answerWonFirstCount++
                    // Answer committed before revert: group won for old epoch before revert truncated timeline.
                    assertIs<EventSelectResult.Won>(router.read(waitGroup))
                } else {
                    revertWonFirstCount++
                    // Revert committed before answer: answer MUST fail with RevertClockMismatch or AskUserEntryNotFound.
                    val err = answerOutcome.exceptionOrNull()
                    if (useExpectedClock) {
                        assertIs<RevertClockMismatchException>(err)
                    } else {
                        assertIs<AskUserEntryNotFound>(err)
                    }
                    assertEquals(EventSelectResult.Cancelled, router.read(waitGroup))
                    assertEquals(0, db.countRows("event_promises", "event_key = '$eventKey' AND status = 'RESOLVED'"))
                    val cmdId = "ask-answer:${agentId.value}:${epoch.value}:${ask.askId.value}"
                    assertEquals(0, db.countRows("pg_wakeup_outbox", "command_id = '$cmdId'"))
                }
            }

            assertEquals(12, answerWonFirstCount + revertWonFirstCount)

            // Verify epoch isolation when AskId(1) is allocated again in the new epoch.
            val currentEpoch = reverter.currentHead().revertClock
            val reusedAsk = answerer.createAskUser(
                sampleQuestions("post-revert-reused"),
                Clock.System.now(),
                AskUserDeliveryMode.SynchronousCli,
                currentEpoch,
            )
            assertEquals(AskId(1), reusedAsk.askId)
            val newEpochKey = EventRouter.askUserAnsweredEventKey(agentId, currentEpoch.value, reusedAsk.askId.value.toString())
            val newGroup = UUID.randomUUID()
            assertEquals(
                EventSelectResult.Pending,
                router.await(EventAwaitRequest(newGroup, listOf(newEpochKey), agentId, currentEpoch.value, "reused")),
            )
            // Emitting a stale epoch key must never wake the new-epoch waiter.
            val staleKey = EventRouter.askUserAnsweredEventKey(agentId, currentEpoch.value - 1, reusedAsk.askId.value.toString())
            router.emit(staleKey, JsonPrimitive("stale"))
            assertEquals(EventSelectResult.Pending, router.read(newGroup))

            // Answering in the new epoch resolves the new group cleanly.
            val freshResp = sampleResponse("fresh-epoch-answer")
            answerer.answerAskUserDualPath(router, reusedAsk.askId, freshResp, currentEpoch)
            val won = assertIs<EventSelectResult.Won>(router.read(newGroup))
            assertEquals(newEpochKey, won.eventKey)
            assertEquals(Json.encodeToJsonElement(RequestUserInputResponse.serializer(), freshResp), won.payload)
        }
    }
}
