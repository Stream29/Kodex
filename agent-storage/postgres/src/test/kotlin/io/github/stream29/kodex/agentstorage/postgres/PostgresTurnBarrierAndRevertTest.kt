package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitIntent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnBarrierMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnBarrierSnapshot
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStopResult
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventAuthScope
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventBody
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventErrorCode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventException
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventJson
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventRecordPayload
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.emitDynamicEventInTx
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.utils.applypatch.Patch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private fun barrierSettings(model: String = "barrier-model"): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd(StorageTestDaemonId, "."),
        runner = AgentRunnerSettings.Responses(
            AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId(model)),
        ),
    )

private val barrierAskQuestions = RequestUserInputArgs(
    listOf(RequestUserInputQuestion("confirm", "Confirm", "Proceed?")),
)
private val barrierAskAnswer = RequestUserInputResponse(
    mapOf("confirm" to RequestUserInputAnswer(listOf("yes"))),
)

val postgresTurnBarrierAndRevertTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("PG turn write barrier fences stale leases, emits Stopped once, and supports Watchdog seal and unclosed scan") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val agent = AgentId(10)
            db.transaction {
                insertTestAgent(10)
                insertTestSession(10)
            }
            val storage = PostgresAgentStorage.open(db, agent)
            storage.initialize(barrierSettings())
            assertEquals(TurnBarrierSnapshot(TurnClock(0), TurnClock(0), null), storage.currentTurnBarrier())

            // 1. beginTurn with lease-1 activates turn 1; same-lease retry is idempotent.
            val (_, f1) = storage.beginTurn(leaseId = "lease-1", expectedTurnClock = TurnClock(0))
            assertEquals(TurnClock(1), f1.turnClock)
            assertEquals(TurnBarrierSnapshot(TurnClock(1), TurnClock(0), "lease-1"), storage.currentTurnBarrier())
            val (_, f1Again) = storage.beginTurn(leaseId = "lease-1", expectedTurnClock = TurnClock(0))
            assertEquals(f1, f1Again)
            assertTrue(db.scanUnclosedTurnAgents(limit = 1, afterAgentId = agent).isEmpty())

            // Unclosed turn appears in scanUnclosedTurnAgents; another lease cannot steal without confirmedClosedLeaseId.
            assertEquals(
                listOf(UnclosedTurnAgentRow(agent, TurnClock(1), TurnClock(0), "lease-1")),
                db.scanUnclosedTurnAgents(),
            )
            assertFailsWith<TurnBarrierMismatchException> {
                storage.beginTurn(leaseId = "lease-2", expectedTurnClock = TurnClock(1))
            }
            assertFailsWith<TurnBarrierMismatchException> {
                storage.beginTurn(leaseId = "lease-2", expectedTurnClock = TurnClock(0))
            }

            // Foreign lease is rejected by checkWriteFrontier across commitIfAt, pending ops, settings patch, and revertTo.
            val pendingPatch = PendingPatch("call-patch", diff = Patch("*** Begin Patch\n*** End Patch", emptyList()))
            assertFailsWith<TurnBarrierMismatchException> {
                storage.commitIfAt(f1.revertClock, f1.turnClock, 0, listOf(StableUserMessage(listOf(ContentItem.InputText("foreign")))), expectedLeaseId = "foreign-lease")
            }
            assertFailsWith<TurnBarrierMismatchException> {
                storage.addPendingIfAt(f1.revertClock, f1.turnClock, pendingPatch, Clock.System.now(), expectedLeaseId = "foreign-lease")
            }
            assertFailsWith<TurnBarrierMismatchException> {
                storage.patchSettingsIfAt(
                    f1.revertClock,
                    f1.turnClock,
                    timestamp = Clock.System.now(),
                    expectedLeaseId = "foreign-lease",
                ) { it.copy(name = "nope") }
            }
            assertFailsWith<TurnBarrierMismatchException> {
                storage.revertTo(f1.revertClock, f1.turnClock, 0, expectedLeaseId = "foreign-lease")
            }

            // Active lease-1 succeeds on fenced write and stopCommandId error tracking.
            val msgIdx = storage.commitIfAt(
                f1.revertClock,
                f1.turnClock,
                0,
                listOf(StableError("stopped once", stopCommandId = "stop-cmd-1")),
                expectedLeaseId = "lease-1",
            )
            assertEquals(1, msgIdx)
            assertTrue(storage.hasStopErrorCommand("stop-cmd-1"))
            assertFalse(storage.hasStopErrorCommand("stop-cmd-other"))

            // 2. stopTurn seals turn 1 and emits Stopped(10, 1) EXACTLY ONCE; repeat/wrong lease returns transitioned=false.
            val wrongStop = storage.stopTurn(TurnClock(1), "wrong-lease")
            assertFalse(wrongStop.transitioned)
            assertFalse(wrongStop.matchedLease)

            val firstStop = storage.stopTurn(TurnClock(1), "lease-1")
            assertEquals(TurnStopResult(TurnClock(1), TurnClock(1), transitioned = true, matchedLease = true), firstStop)
            assertEquals(TurnBarrierSnapshot(TurnClock(1), TurnClock(1), null), storage.currentTurnBarrier())
            assertTrue(db.scanUnclosedTurnAgents().isEmpty())

            val stopped1Id = DynamicEventId.Stopped(agent, TurnClock(1)).encode()
            val stopped1OccurredAt = db.transaction {
                exec("SELECT occurred_at::text, payload_json FROM dynamic_events WHERE event_id = '$stopped1Id'") { rs ->
                    check(rs.next())
                    rs.getString(1) to rs.getString(2)
                }!!
            }
            val decodedStopped1 = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), stopped1OccurredAt.second)
            assertNull(decodedStopped1.ownerAgentId)
            assertEquals(DynamicEventBody.AgentStopped(agent, TurnClock(1)), decodedStopped1.body)

            // Second stopTurn on already-sealed turn is a no-op and does not overwrite occurred_at.
            val repeatStop = storage.stopTurn(TurnClock(1), "lease-1")
            assertFalse(repeatStop.transitioned)
            assertEquals(
                stopped1OccurredAt.first,
                db.transaction {
                    exec("SELECT occurred_at::text FROM dynamic_events WHERE event_id = '$stopped1Id'") { rs ->
                        check(rs.next()); rs.getString(1)
                    }
                },
            )

            // Sealed barrier blocks further writes with lease-1!
            assertFailsWith<TurnBarrierMismatchException> {
                storage.commitIfAt(f1.revertClock, f1.turnClock, 1, listOf(StableUserMessage(listOf(ContentItem.InputText("after-seal")))), expectedLeaseId = "lease-1")
            }

            // 3. beginTurn(confirmedClosedLeaseId) seals a prior confirmed-closed turn and advances atomically.
            val (_, f2) = storage.beginTurn(leaseId = "lease-2", expectedTurnClock = TurnClock(1))
            assertEquals(TurnClock(2), f2.turnClock)
            val (_, f3) = storage.beginTurn(
                leaseId = "lease-3",
                expectedTurnClock = TurnClock(2),
                confirmedClosedLeaseId = "lease-2",
            )
            assertEquals(TurnClock(3), f3.turnClock)
            assertEquals(TurnBarrierSnapshot(TurnClock(3), TurnClock(2), "lease-3"), storage.currentTurnBarrier())
            assertEquals(
                1,
                db.transaction {
                    exec("SELECT count(*) FROM dynamic_events WHERE event_id = '${DynamicEventId.Stopped(agent, TurnClock(2)).encode()}' AND occurred_at IS NOT NULL") { rs ->
                        check(rs.next()); rs.getInt(1)
                    }
                },
            )

            // 4. Watchdog stopAgentTurnIfLeaseMatches seals matching lease once, ignores foreign lease, returns null for missing agent.
            assertNull(db.stopAgentTurnIfLeaseMatches(AgentId(999), "lease-3"))
            val mismatchSnap = assertNotNull(db.stopAgentTurnIfLeaseMatches(agent, "stale-lease"))
            assertFalse(mismatchSnap.transitioned)
            assertNull(mismatchSnap.sealedTurnClock)
            assertEquals("lease-3", mismatchSnap.activeLeaseId)

            val sealedSnap = assertNotNull(db.stopAgentTurnIfLeaseMatches(agent, "lease-3"))
            assertTrue(sealedSnap.transitioned)
            assertEquals(TurnClock(3), sealedSnap.sealedTurnClock)
            assertEquals(TurnClock(3), sealedSnap.stoppedThrough)
            assertNull(sealedSnap.activeLeaseId)
            assertEquals(1, sealedSnap.mainTrackIndex)

            val sealedAgain = assertNotNull(db.stopAgentTurnIfLeaseMatches(agent, "lease-3"))
            assertFalse(sealedAgain.transitioned)
            assertNull(sealedAgain.sealedTurnClock)
            assertEquals(
                1,
                db.transaction {
                    exec("SELECT count(*) FROM dynamic_events WHERE event_id = '${DynamicEventId.Stopped(agent, TurnClock(3)).encode()}' AND occurred_at IS NOT NULL") { rs ->
                        check(rs.next()); rs.getInt(1)
                    }
                },
            )

            // 5. Reverting past the error suffix clears stop_command_id evidence so stale suffix never matches.
            val (_, f4) = storage.beginTurn(leaseId = "lease-4", expectedTurnClock = TurnClock(3))
            storage.revertTo(f4.revertClock, f4.turnClock, 0, expectedLeaseId = "lease-4")
            assertFalse(storage.hasStopErrorCommand("stop-cmd-1"))

            // 6. Long.MAX_VALUE turn_clock rejects next beginTurn with GenerationExhausted.
            storage.stopTurn(TurnClock(4), "lease-4")
            db.transaction {
                AgentsTable.update({ AgentsTable.agentId eq agent.value }) {
                    it[turnClock] = Long.MAX_VALUE
                    it[stoppedThrough] = Long.MAX_VALUE
                    it[activeLeaseId] = null
                }
            }
            val exhausted = assertFailsWith<DynamicEventException> {
                storage.beginTurn(leaseId = "lease-overflow", expectedTurnClock = TurnClock(Long.MAX_VALUE))
            }
            assertEquals(DynamicEventErrorCode.GenerationExhausted, exhausted.code)
        }
    }

    test("revertTo settles old-branch asks as Reverted, cancels retained SynchronousCli asks, and strips v9/v10 waits and bound spawns") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val agent = AgentId(20)
            db.transaction {
                insertTestAgent(20)
                insertTestSession(20)
            }
            val storage = PostgresAgentStorage.open(db, agent)
            storage.initialize(barrierSettings("revert-v10"))
            val (_, turn1) = storage.beginTurn(leaseId = "rev-lease-1", expectedTurnClock = TurnClock(0))

            // Retained asks at cut point: one SynchronousCli, one SteerTurn.
            val retainedSyncAsk = storage.createAskUser(barrierAskQuestions, deliveryMode = AskUserDeliveryMode.SynchronousCli)
            val retainedAsyncAsk = storage.createAskUser(barrierAskQuestions, deliveryMode = AskUserDeliveryMode.SteerTurn)

            // Build a snapshot at the cut point containing:
            // - v9 PendingAwait (awaitId == null)
            // - v10 materialized PendingAwait (awaitId != null)
            // - PendingSpawnTerminalAwait (bound to terminal ref whose exit later occurs in dynamic_events)
            // - PendingSpawnTerminal (UNBOUND at cut point, then bound in the truncated suffix!)
            // - A v9 spawn with no binding or positive evidence of dispatch must fail closed.
            // - PendingPatch (ordinary tool -> MUST be preserved!)
            val refForAwait = EnvironmentTerminalRef.fromSequence(9001L)
            val v9Await = PendingAwait(
                callId = "v9-await",
                arguments = AwaitEventArguments("v9 wait", timeoutSeconds = 30),
                timeoutAt = Instant.parse("2040-01-01T00:00:00Z"),
                awaitId = null,
            )
            val termAwait = PendingSpawnTerminalAwait(
                callId = "term-await",
                arguments = SpawnTerminalArguments("echo term-await", "wait term", timeout = 30),
                terminalId = refForAwait,
                startedAt = Instant.parse("2039-12-31T23:59:00Z"),
                timeoutAt = Instant.parse("2040-01-01T00:00:30Z"),
                awaitId = AwaitId(999L),
            )
            val spawnBoundLater = PendingSpawnTerminal(
                callId = "spawn-bound-in-suffix",
                arguments = SpawnTerminalArguments("echo bound-later", "bound later", timeout = 5),
            )
            val spawnUntouched = PendingSpawnTerminal(
                callId = "spawn-untouched",
                arguments = SpawnTerminalArguments("echo untouched", "untouched", timeout = 5),
            )
            val keepPatch = PendingPatch("keep-patch", diff = Patch("*** Begin Patch\n*** End Patch", emptyList()))

            val cutIndex = storage.commitIfAt(
                revertClock = turn1.revertClock,
                turnClock = turn1.turnClock,
                mainTrackIndex = null,
                commits = emptyList(),
                expectedLeaseId = "rev-lease-1",
                pendingDrafts = listOf(
                    PendingToolDraft.Ready(v9Await),
                    PendingToolDraft.Await(PendingAwaitIntent("v10-await", arguments = AwaitEventArguments("v10 wait", timeoutSeconds = 60))),
                    PendingToolDraft.Ready(termAwait),
                    PendingToolDraft.Ready(spawnBoundLater),
                    PendingToolDraft.Ready(spawnUntouched),
                    PendingToolDraft.Ready(keepPatch),
                ),
            )

            // Suffix commits AFTER cutIndex:
            // 1. Bind spawnBoundLater in the truncated suffix (so cutIndex snapshot still shows unbound, but suffix proves binding!).
            val boundResult = storage.bindPendingSpawnTerminalIfAt(
                revertClock = turn1.revertClock,
                turnClock = turn1.turnClock,
                expectedLeaseId = "rev-lease-1",
                pending = spawnBoundLater,
                dispatchTicket = "ticket-suffix-1",
                environmentId = StorageTestDaemonId,
                prepareDeadline = Clock.System.now() + 60.seconds,
                timestamp = Clock.System.now(),
            )
            assertNotNull(boundResult.commitIndex)
            // 2. Emit Exited fact for refForAwait in dynamic_events so revert synthesizes its known exit status.
            db.transaction {
                emitDynamicEventInTx(
                    schema = db.config.schema,
                    eventId = DynamicEventId.Exited(refForAwait).encode(),
                    payload = DynamicEventRecordPayload(
                        ownerAgentId = null,
                        authScope = DynamicEventAuthScope(rootAgentId = agent, agentId = agent),
                        body = DynamicEventBody.TerminalExited(
                            terminalId = refForAwait,
                            name = "wait term",
                            command = "echo term-await",
                            status = StableTerminalExitedEvent.Status.Exited,
                            exitCode = 7,
                        ),
                    ),
                    now = Clock.System.now(),
                )
            }
            // 3. Create an old-branch ask after cutIndex that will be truncated away.
            val truncatedAsk = storage.createAskUser(barrierAskQuestions, deliveryMode = AskUserDeliveryMode.SteerTurn)

            // Perform revertTo(cutIndex) on epoch 1 -> epoch 2.
            val revertedHead = storage.revertTo(turn1.revertClock, turn1.turnClock, cutIndex, expectedLeaseId = "rev-lease-1")
            assertEquals(RevertClock(2), revertedHead.revertClock)

            // Old-branch pending asks (truncatedAsk, retainedSyncAsk, retainedAsyncAsk on epoch 1) settled as Reverted with ownerAgentId=null (zero Steer outbox!).
            for (oldAskId in listOf(retainedSyncAsk.askId, retainedAsyncAsk.askId, truncatedAsk.askId)) {
                val oldEventId = DynamicEventId.Resolved(agent, RevertClock(1), oldAskId).encode()
                val rawPayload = db.transaction {
                    exec("SELECT payload_json FROM dynamic_events WHERE event_id = '$oldEventId' AND occurred_at IS NOT NULL") { rs ->
                        check(rs.next()); rs.getString(1)
                    }!!
                }
                val parsed = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), rawPayload)
                assertNull(parsed.ownerAgentId, "Reverted ask must never produce an Owner Steer")
                val body = assertIs<DynamicEventBody.AskCancelled>(parsed.body)
                assertEquals(AskUserCancellationReason.Reverted, body.reason)
            }
            assertEquals(
                0,
                db.transaction {
                    exec("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = 20") { rs -> check(rs.next()); rs.getInt(1) }
                },
            )

            // On new branch (epoch 2): retainedSyncAsk cancelled as WaiterDisconnected (resolvedEpoch=2);
            // retainedAsyncAsk stays pending and re-registered as Owner interest on epoch 2!
            val asksAfter = storage.getAskUsersAt(revertedHead.headIndex)
            val syncAfter = asksAfter.single { it.askId == retainedSyncAsk.askId }
            assertEquals(AskUserCancellationReason.WaiterDisconnected, syncAfter.cancelled?.reason)
            assertEquals(RevertClock(2), syncAfter.cancelled?.resolvedEpoch)
            val asyncAfter = asksAfter.single { it.askId == retainedAsyncAsk.askId }
            assertTrue(asyncAfter.isPending)
            val asyncEpoch2Event = DynamicEventId.Resolved(agent, RevertClock(2), retainedAsyncAsk.askId).encode()
            assertEquals(
                1,
                db.transaction {
                    exec("SELECT count(*) FROM event_interests WHERE event_id = '$asyncEpoch2Event' AND owner_agent_id = 20 AND owner_epoch = 2") { rs ->
                        check(rs.next()); rs.getInt(1)
                    }
                },
            )

            // Normalized snapshot at revertedHead.headIndex stripped v9Await, v10Await, termAwait, and spawnBoundLater,
            // Only the unrelated patch survives.
            val normCommits = storage.getCommitExact(revertedHead.headIndex)
            val normSnapshot = assertIs<UnstableSnapshot>(normCommits.first().commit)
            assertEquals(listOf(keepPatch), normSnapshot.events)

            val synthesizedAwaits = normCommits.map { it.commit }.filterIsInstance<StableAwait>()
            assertEquals(setOf("v9-await", "v10-await"), synthesizedAwaits.map { it.callId }.toSet())
            assertTrue(synthesizedAwaits.all { it.result is StableAwaitEventResult.Failure })

            val synthesizedSpawns = normCommits.map { it.commit }.filterIsInstance<StableSpawnTerminal>().associateBy { it.callId }
            val termAwaitResult = assertIs<StableSpawnTerminalResult.Failure>(assertNotNull(synthesizedSpawns["term-await"]).result)
            assertTrue("exited with code 7" in termAwaitResult.message, termAwaitResult.message)
            val boundLaterResult = assertIs<StableSpawnTerminalResult.Failure>(assertNotNull(synthesizedSpawns["spawn-bound-in-suffix"]).result)
            assertTrue("UnknownOutcome" in boundLaterResult.message, boundLaterResult.message)
            val ambiguous = assertIs<StableSpawnTerminalResult.Failure>(synthesizedSpawns.getValue("spawn-untouched").result)
            assertTrue("UnknownOutcome" in ambiguous.message)
            assertTrue(boundResult.terminalId.value in boundLaterResult.message, boundLaterResult.message)

            // Also verify empty UnstableSnapshot is written when ALL pending records at the cut point are waits!
            val (_, turn2) = storage.beginTurn(leaseId = "rev-lease-2", expectedTurnClock = TurnClock(1), confirmedClosedLeaseId = "rev-lease-1")
            val onlyAwaitCut = storage.commitIfAt(
                revertClock = revertedHead.revertClock,
                turnClock = turn2.turnClock,
                mainTrackIndex = null,
                commits = emptyList(),
                expectedLeaseId = "rev-lease-2",
                pendingDrafts = listOf(
                    PendingToolDraft.Await(PendingAwaitIntent("sole-await", arguments = AwaitEventArguments("sole", timeoutSeconds = 30))),
                ),
            )
            val emptyNormHead = storage.revertTo(revertedHead.revertClock, turn2.turnClock, onlyAwaitCut, expectedLeaseId = "rev-lease-2")
            assertEquals(onlyAwaitCut + 1, emptyNormHead.headIndex)
            val emptySnap = assertIs<UnstableSnapshot>(
                storage.getCommitExact(emptyNormHead.headIndex, setOf(AgentCommitType.UnstableSnapshot)).single().commit,
            )
            assertTrue(emptySnap.events.isEmpty(), "Empty UnstableSnapshot must be appended so stripped waits never resurface")
        }
    }

    test("first AskUser answer vs cancel race settles Resolved exactly once and late stale-epoch answer fails closed") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 8) { db ->
            val agent = AgentId(21)
            db.transaction {
                insertTestAgent(21)
                insertTestSession(21)
            }
            val storageA = PostgresAgentStorage.open(db, agent, dispatcher = Dispatchers.IO)
            val storageB = PostgresAgentStorage.open(db, agent, dispatcher = Dispatchers.IO)
            storageA.initialize(barrierSettings("ask-race"))

            repeat(6) { round ->
                val ask = storageA.createAskUser(barrierAskQuestions, deliveryMode = AskUserDeliveryMode.SteerTurn)
                val epoch = storageA.currentHead().revertClock
                val start = CompletableDeferred<Unit>()
                val (answerRes, cancelRes) = coroutineScope {
                    val a = async(Dispatchers.IO) {
                        start.await()
                        runCatching { storageA.answerAskUser(ask.askId, barrierAskAnswer, expectedRevertClock = epoch) }
                    }
                    val c = async(Dispatchers.IO) {
                        start.await()
                        storageB.cancelAskUser(ask.askId, AskUserCancellationReason.WaiterDisconnected, expectedRevertClock = epoch)
                    }
                    start.complete(Unit)
                    a.await() to c.await()
                }

                val eventId = DynamicEventId.Resolved(agent, epoch, ask.askId).encode()
                val rawEvent = db.transaction {
                    exec("SELECT payload_json FROM dynamic_events WHERE event_id = '$eventId' AND occurred_at IS NOT NULL") { rs ->
                        check(rs.next()); rs.getString(1)
                    }!!
                }
                val parsed = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), rawEvent)
                val outboxCount = db.transaction {
                    exec("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = 21 AND event_id = '$eventId'") { rs ->
                        check(rs.next()); rs.getInt(1)
                    }!!
                }

                if (answerRes.isSuccess) {
                    assertNull(cancelRes, "Round $round: cancel must lose when answer won")
                    assertEquals(epoch, answerRes.getOrThrow().answer?.resolvedEpoch)
                    assertIs<DynamicEventBody.AskAnswered>(parsed.body)
                    assertEquals(agent, parsed.ownerAgentId)
                    assertEquals(1, outboxCount, "Round $round: SteerTurn answer emits exactly one Owner outbox row")
                    assertFailsWith<AskUserAlreadyAnswered> {
                        storageB.answerAskUser(ask.askId, barrierAskAnswer, expectedRevertClock = epoch)
                    }
                } else {
                    assertIs<AskUserAlreadyCancelled>(answerRes.exceptionOrNull(), "Round $round")
                    val cancelled = assertNotNull(cancelRes)
                    assertEquals(epoch, cancelled.cancelled?.resolvedEpoch)
                    assertIs<DynamicEventBody.AskCancelled>(parsed.body)
                    assertNull(parsed.ownerAgentId)
                    assertEquals(0, outboxCount, "Round $round: cancellation must NEVER enqueue an Owner Steer")
                }
            }

            // Late answer targeting an old revertClock is rejected with RevertClockMismatchException.
            val freshAsk = storageA.createAskUser(barrierAskQuestions, deliveryMode = AskUserDeliveryMode.SteerTurn)
            val oldEpoch = storageA.currentHead().revertClock
            val (_, turn) = storageA.beginTurn(leaseId = "stale-ask-lease", expectedTurnClock = TurnClock(0))
            storageA.revertTo(oldEpoch, turn.turnClock, storageA.currentHead().headIndex, expectedLeaseId = "stale-ask-lease")
            assertFailsWith<RevertClockMismatchException> {
                storageA.answerAskUser(freshAsk.askId, barrierAskAnswer, expectedRevertClock = oldEpoch)
            }
        }
    }
}
