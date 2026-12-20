package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getPendingToolsAtOrNull
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.eventbus.contract.DynamicEventAuthScope
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.DynamicEventRecordPayload
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.eventbus.postgres.PostgresEventLedger
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.insert
import java.sql.Connection
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.time.toJavaInstant

private fun parkedStopPgEnv(key: String): String? = System.getenv("KODEX_TEST_PG_$key")

private fun parkedStopTs(seconds: Long): Instant = Instant.fromEpochSeconds(1_720_000_000L + seconds)

private fun parkedStopSettings(model: String = "model-1"): KodexAgentSettings = KodexAgentSettings(
    cwd = AgentCwd("test-env", "/test"),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test-provider", OpenAiModelId(model))),
)

private suspend fun withParkedStopTestDb(block: suspend (PostgresDatabase, String) -> Unit) {
    val schema = "parked_stop_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = parkedStopPgEnv("HOST") ?: "127.0.0.1",
        port = parkedStopPgEnv("PORT")?.toInt() ?: 5432,
        database = checkNotNull(parkedStopPgEnv("DATABASE")),
        schema = schema,
        sslMode = PostgresSslMode.Disable,
    )
    val credentials = PostgresCredentials(
        parkedStopPgEnv("USER") ?: System.getProperty("user.name"),
        parkedStopPgEnv("PASSWORD").orEmpty(),
    )
    PostgresDatabase.open(config, credentials).use { db ->
        db.transaction { exec("CREATE SCHEMA $schema") }
        try {
            ensureKodexPostgresSchema(db)
            block(db, schema)
        } finally {
            db.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}

private fun JdbcTransaction.insertParkedStopAgent(
    id: AgentId,
    settings: KodexAgentSettings,
    parent: AgentId? = null,
) {
    AgentsTable.insert {
        it[agentId] = id.value
        it[parentAgentId] = parent?.value
        it[sessionType] = if (parent == null) PostgresSessionType.Active.wireName else PostgresSessionType.Subagent.wireName
        it[cwdEnvironment] = settings.cwd.environmentId
        it[cwdPath] = settings.cwd.path
        it[providerConfig] = settings.runner.providerConfig
    }
}

private fun JdbcTransaction.parkedStopOutboxCommandIds(agent: AgentId): List<String> {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(
        "SELECT command_id FROM pg_wakeup_outbox WHERE agent_id = ? ORDER BY id ASC",
    ).use { stmt ->
        stmt.setInt(1, agent.value)
        stmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.getString(1)) }
        }
    }
}

private fun JdbcTransaction.parkedStopScheduledJobCount(): Int {
    val jdbc = connection.connection as Connection
    return jdbc.createStatement().use { stmt ->
        stmt.executeQuery("SELECT COUNT(*) FROM scheduled_jobs").use { rs ->
            check(rs.next())
            rs.getInt(1)
        }
    }
}

private fun JdbcTransaction.insertParkedStopOutboxRow(
    agent: AgentId,
    commandId: String,
    control: TurnControl,
    createdAt: Instant,
) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        INSERT INTO pg_wakeup_outbox(agent_id, command_id, payload_json, created_at)
        VALUES (?, ?, ?, ?)
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agent.value)
        stmt.setString(2, commandId)
        stmt.setString(3, TurnControlJson.encodeToString(TurnControl.serializer(), control))
        stmt.setObject(4, createdAt.toJavaInstant().atOffset(ZoneOffset.UTC))
        stmt.executeUpdate()
    }
}

internal val postgresParkedAwaitStopTest by testSuite(
    testConfig = if (parkedStopPgEnv("DATABASE").isNullOrBlank()) TestConfig.disable() else TestConfig.testScope(isEnabled = false),
) {
    test("settleParkedAwaitStopIfAt settles AwaitPending in one tx without bumping turn_clock, cleans listener outbox, preserves Owner outbox, and works offline for spawn_terminal_await") {
        withParkedStopTestDb { db, schema ->
            val root = AgentId(1)
            val other = AgentId(2)
            val childOfRoot = AgentId(3)
            val initial = parkedStopSettings()
            db.transaction {
                insertParkedStopAgent(root, initial)
                insertParkedStopAgent(other, initial)
                insertParkedStopAgent(childOfRoot, initial, parent = root)
            }
            val storage = PostgresAgentStorage.open(db, root)
            storage.commitInitial(storage.currentHead().revertClock, listOf(initial), parkedStopTs(0))

            val otherStoppedEvent = DynamicEventId.Stopped(other, TurnClock(1L)).encode()
            val ownerChildCompletedEvent = DynamicEventId.Completed(childOfRoot).encode()
            val termRef = EnvironmentTerminalRef.forAgent(root.value, 1L)
            val termExitedEvent = DynamicEventId.Exited(termRef).encode()

            val awaitCall = PendingAwait(
                callId = "aw-1",
                arguments = AwaitEventArguments(
                    message = "wait events",
                    timeoutSeconds = 60,
                    eventIds = listOf(otherStoppedEvent, ownerChildCompletedEvent),
                ),
                timeoutAt = parkedStopTs(70),
            )
            val termAwait = PendingSpawnTerminalAwait(
                callId = "term-1",
                arguments = SpawnTerminalArguments(cmd = "sleep 60", name = "offline-term", timeout = 60, notifyOnExit = false),
                terminalId = termRef,
                startedAt = parkedStopTs(10),
                timeoutAt = parkedStopTs(70),
            )
            val (_, f1) = storage.beginTurn()
            val pendingIdx = storage.commitIfAt(
                f1.revertClock,
                f1.turnClock,
                f1.mainTrackIndex,
                listOf(Snapshot.PendingTools(listOf(awaitCall, termAwait))),
                parkedStopTs(10),
            )
            // Park the turn by closing stopped:<turnClock>.
            assertTrue(storage.stopTurn(f1.turnClock))

            // Emit an unclaimed pure-listener wakeup for otherStoppedEvent (dead-letter / not yet relayed)
            // AND an Owner wakeup for ownerChildCompletedEvent (must be preserved).
            db.transaction {
                val ledger = PostgresEventLedger(this, schema)
                assertEquals(listOf(root), ledger.read(otherStoppedEvent)?.listeners)
                assertEquals(listOf(root), ledger.read(termExitedEvent)?.listeners)
                assertEquals(2, parkedStopScheduledJobCount())

                assertTrue(
                    ledger.emit(
                        otherStoppedEvent,
                        DynamicEventRecordPayload(
                            ownerAgentId = null,
                            authScope = DynamicEventAuthScope(rootAgentId = other, agentId = other),
                            body = DynamicEventBody.AgentStopped(other, TurnClock(1L)),
                        ),
                        parkedStopTs(12),
                    ),
                )
                insertParkedStopOutboxRow(
                    root,
                    "event:$ownerChildCompletedEvent:$root",
                    TurnControl.Steer(
                        commandId = "event:$ownerChildCompletedEvent:$root",
                        events = listOf(StableSubagentCompletedEvent(childOfRoot, AgentCompletionOutcome.Success)),
                        sourceEventId = "event:$ownerChildCompletedEvent:$root",
                        ownerAgentId = root,
                    ),
                    parkedStopTs(13),
                )
                insertParkedStopOutboxRow(
                    root,
                    "event:completion-commit:901:$root",
                    TurnControl.Steer(
                        commandId = "event:completion-commit:901:$root",
                        events = listOf(
                            StableSubagentCompletedEvent(
                                childOfRoot,
                                AgentCompletionOutcome.Success,
                                completionEventId = ownerChildCompletedEvent,
                            ),
                        ),
                        sourceEventId = "event:completion-commit:901:$root",
                        ownerAgentId = root,
                    ),
                    parkedStopTs(14),
                )
                assertEquals(
                    listOf(
                        "event:$otherStoppedEvent:$root",
                        "event:$ownerChildCompletedEvent:$root",
                        "event:completion-commit:901:$root",
                    ),
                    parkedStopOutboxCommandIds(root),
                )
            }

            // Mismatched epoch, pendingSnapshotIndex, or expectedTurnClock returns null without mutating anything.
            assertNull(storage.settleParkedAwaitStopIfAt(RevertClock(f1.revertClock.value + 1), pendingIdx, f1.turnClock))
            assertNull(storage.settleParkedAwaitStopIfAt(f1.revertClock, pendingIdx - 1, f1.turnClock))
            assertNull(storage.settleParkedAwaitStopIfAt(f1.revertClock, pendingIdx, TurnClock(f1.turnClock.value + 1)))
            assertEquals(pendingIdx, storage.latestIndex())

            // Settle succeeds even though stopped:<turnClock> and otherStoppedEvent both have payload IS NOT NULL,
            // and without touching any daemon for PendingSpawnTerminalAwait.
            val settledIdx = assertNotNull(storage.settleParkedAwaitStopIfAt(f1.revertClock, pendingIdx, f1.turnClock))
            assertEquals(pendingIdx + 1L, settledIdx)
            // turn_clock must NOT advance and nextStopEventId must NOT exist in pending_events.
            assertEquals(f1.turnClock, storage.currentMainTrackFrontier().turnClock)
            assertEquals(f1.turnClock, storage.currentTurnStop().turnClock)
            assertEquals(AgentState.Completed.Failure("Turn cancelled.", cancelled = true), storage.getStateAt(f1.revertClock, settledIdx))
            assertEquals(emptyList(), storage.getPendingToolsAtOrNull(settledIdx))

            val group = storage.getCommitExact(settledIdx).map { it.commit }
            assertIs<StableAwaitEventResult.Failure>(assertIs<StableAwait>(group.single { it is StableAwait }).result)
            val failedTerm = assertIs<StableSpawnTerminalResult.Failure>(
                assertIs<StableSpawnTerminal>(group.single { it is StableSpawnTerminal }).result,
            )
            assertTrue(termRef.value in failedTerm.message)
            assertEquals(emptyList(), assertIs<Snapshot.PendingTools>(group.single { it is Snapshot.PendingTools }).items)
            val aborted = assertIs<IndexEvent.Steer.TurnAborted>(group.single { it is IndexEvent.Steer.TurnAborted })
            assertEquals(TurnAbortReason.Cancelled, aborted.abortReason)
            assertTrue(assertIs<Completed.Failure>(group.single { it is Completed.Failure }).wasCancelled)

            db.transaction {
                val ledger = PostgresEventLedger(this, schema)
                assertNull(ledger.read(DynamicEventId.Stopped(root, TurnClock(f1.turnClock.value + 1L)).encode()))
                assertEquals(emptyList(), ledger.read(termExitedEvent)?.listeners)
                assertEquals(emptyList(), ledger.read(ownerChildCompletedEvent)?.listeners)
                assertEquals(0, parkedStopScheduledJobCount())
                // Pure-listener outbox row deleted, Owner outbox rows preserved.
                assertEquals(
                    listOf("event:$ownerChildCompletedEvent:$root", "event:completion-commit:901:$root"),
                    parkedStopOutboxCommandIds(root),
                )
            }

            // Second settle on the already-completed position returns null.
            assertNull(storage.settleParkedAwaitStopIfAt(f1.revertClock, pendingIdx, f1.turnClock))
        }
    }

    test("settleParkedAwaitStopIfAt on a subagent notifies its direct parent with SubagentCompleted(Failure)") {
        withParkedStopTestDb { db, schema ->
            val root = AgentId(1)
            val child = AgentId(2)
            val initial = parkedStopSettings()
            db.transaction {
                insertParkedStopAgent(root, initial)
                insertParkedStopAgent(child, initial, parent = root)
            }
            val childStorage = PostgresAgentStorage.open(db, child)
            childStorage.commitInitial(childStorage.currentHead().revertClock, listOf(initial), parkedStopTs(0))

            val (_, f1) = childStorage.beginTurn()
            val awaitCall = PendingAwait(
                callId = "child-aw",
                arguments = AwaitEventArguments("wait", 30),
                timeoutAt = parkedStopTs(40),
            )
            val pendingIdx = childStorage.addPendingIfAt(f1.revertClock, f1.turnClock, awaitCall, parkedStopTs(10))
            assertTrue(childStorage.stopTurn(f1.turnClock))

            val settledIdx = assertNotNull(childStorage.settleParkedAwaitStopIfAt(f1.revertClock, pendingIdx, f1.turnClock))
            assertEquals(pendingIdx + 1L, settledIdx)
            assertEquals(f1.turnClock, childStorage.currentMainTrackFrontier().turnClock)

            val completedEventId = DynamicEventId.Completed(child).encode()
            db.transaction {
                val payload = assertNotNull(PostgresEventLedger(this, schema).read(completedEventId)?.payload)
                assertEquals(root, payload.ownerAgentId)
                val body = assertIs<DynamicEventBody.SubagentCompleted>(payload.body)
                assertEquals(child, body.childAgentId)
                assertEquals(root, body.parentAgentId)
                assertEquals(AgentCompletionOutcome.Failure, body.outcome)
                assertEquals("Turn cancelled.", body.reason)
                val sourceEventId = assertNotNull(body.sourceEventId)
                assertTrue(sourceEventId.startsWith("completion-commit:"))
                assertEquals(listOf("event:$sourceEventId:$root"), parkedStopOutboxCommandIds(root))
            }
        }
    }

    test("settleParkedAwaitStopIfAt excludes built-in AskUser, ACP native AskUser, and ToolPending, and allows stop once ask is answered") {
        withParkedStopTestDb { db, _ ->
            val root = AgentId(1)
            val initial = parkedStopSettings()
            db.transaction { insertParkedStopAgent(root, initial) }
            val storage = PostgresAgentStorage.open(db, root)
            storage.commitInitial(storage.currentHead().revertClock, listOf(initial), parkedStopTs(0))

            val (_, f1) = storage.beginTurn()
            val awaitCall = PendingAwait(
                callId = "aw-ask-guard",
                arguments = AwaitEventArguments("wait", 30),
                timeoutAt = parkedStopTs(40),
            )
            val pendingIdx = storage.addPendingIfAt(f1.revertClock, f1.turnClock, awaitCall, parkedStopTs(10))
            assertTrue(storage.stopTurn(f1.turnClock))

            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Approve", "Proceed?")))
            val answer = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))

            // 1. Built-in SteerTurn AskUser blocks parked stop until answered.
            val steerAsk = storage.createAskUser(questions, parkedStopTs(11), AskUserDeliveryMode.SteerTurn, f1.revertClock)
            assertNull(storage.settleParkedAwaitStopIfAt(f1.revertClock, pendingIdx, f1.turnClock))
            storage.answerAskUser(steerAsk.askId, answer, parkedStopTs(12), f1.revertClock)

            // 2. Built-in SynchronousCli AskUser blocks parked stop until removed/answered.
            val syncAsk = storage.createAskUser(questions, parkedStopTs(13), AskUserDeliveryMode.SynchronousCli, f1.revertClock)
            assertNull(storage.settleParkedAwaitStopIfAt(f1.revertClock, pendingIdx, f1.turnClock))
            assertTrue(storage.removePendingAskUser(syncAsk.askId, f1.revertClock, parkedStopTs(14)))

            // 3. ACP native AskUser blocks parked stop until answered.
            val acpAsk = storage.createAskUser(
                questions,
                parkedStopTs(15),
                AskUserDeliveryMode.SteerTurn,
                f1.revertClock,
                AskUserSource.AcpNative("ext-session-1", "native-call-1"),
            ).entry
            assertNull(storage.settleParkedAwaitStopIfAt(f1.revertClock, pendingIdx, f1.turnClock))
            storage.answerAskUser(acpAsk.askId, answer, parkedStopTs(16), f1.revertClock)

            // Once all asks are resolved, parked stop succeeds.
            val settledIdx = assertNotNull(storage.settleParkedAwaitStopIfAt(f1.revertClock, pendingIdx, f1.turnClock))
            assertEquals(AgentState.Completed.Failure("Turn cancelled.", cancelled = true), storage.getStateAt(f1.revertClock, settledIdx))

            // 4. Mixed ToolPending (ordinary tool + await) is rejected.
            val (_, f2) = storage.beginTurn()
            val mixedIdx = storage.commitIfAt(
                f2.revertClock,
                f2.turnClock,
                f2.mainTrackIndex,
                listOf(Snapshot.PendingTools(listOf(PendingAcpToolCall("t-1", "read"), awaitCall))),
                parkedStopTs(20),
            )
            assertNull(storage.settleParkedAwaitStopIfAt(f2.revertClock, mixedIdx, f2.turnClock))
            assertEquals(mixedIdx, storage.latestIndex())
        }
    }
}
