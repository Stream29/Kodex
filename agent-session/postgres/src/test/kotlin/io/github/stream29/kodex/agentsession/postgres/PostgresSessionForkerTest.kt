package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readRootName
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSwitchHandoff
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SwitchBoundary
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SwitchMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.historyReadInstruction
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val ForkCwd = AgentCwd(TestDaemonId, "/fork")
private val ForkResponses = AgentProviderConfig.Responses("test-provider", OpenAiModelId("test"))

private fun forkSettings(provider: AgentProviderConfig, name: String) =
    KodexAgentSettings(ForkCwd, name, AgentRunnerSettings.fresh(provider))

private fun forkMessage(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

private suspend fun PostgresDatabase.seedForkSource(settings: KodexAgentSettings, sessionName: String? = null): PostgresAgentStorage {
    val id = transaction { createRoot(settings.cwd, settings.runner.providerConfig, sessionName) }
    return PostgresAgentStorage.open(this, id).also { it.initialize(settings) }
}

private suspend fun PostgresAgentStorage.appendForkFixture(timestamp: Instant, vararg commits: AgentCommit): Int {
    val frontier = currentMainTrackFrontier()
    return commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits.toList(), timestamp)
}

private fun JdbcTransaction.fork(
    id: AgentId,
    untilExclusive: Int? = null,
    expectedRevertClock: RevertClock? = null,
    remoteRunning: Boolean = false,
): AgentForkTxOutcome? = executeAgentForkInTransaction(
    sourceAgentId = id,
    remoteRunning = remoteRunning,
    untilExclusive = untilExclusive,
    expectedRevertClock = expectedRevertClock,
)

private data class ForkCommitRow(
    val id: Long,
    val index: Int,
    val ordinal: Int,
    val type: AgentCommitType,
    val createdAt: Instant,
    val payload: String,
)

private fun JdbcTransaction.forkRows(id: AgentId): List<ForkCommitRow> =
    AgentCommitsTable.selectAll()
        .where { AgentCommitsTable.agentId eq id.value }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.ASC, AgentCommitsTable.ordinal to SortOrder.ASC)
        .map {
            ForkCommitRow(
                it[AgentCommitsTable.id],
                it[AgentCommitsTable.commitIndex],
                it[AgentCommitsTable.ordinal],
                AgentCommitType.fromWireName(it[AgentCommitsTable.type]),
                it[AgentCommitsTable.createdAt],
                it[AgentCommitsTable.payloadJson],
            )
        }

val postgresSessionForkerTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("fork across delayed switch recovery keeps readback history and delivers intervening input once") {
        withIsolatedSessionPostgres { db ->
            val settings = forkSettings(ForkResponses, "switch")
            val source = db.seedForkSource(settings)
            val time = Instant.fromEpochSeconds(100)
            val original = forkMessage("original task")
            val first = source.appendForkFixture(time, original)
            source.appendForkFixture(time, StableSummaryCompaction("previous window"))
            val prior = forkMessage("same group as switch")
            val switched = source.appendForkFixture(time, prior, settings, StableSwitchHandoff(SwitchMode.Replay, 2))
            val cutoff = HistoryPosition(switched, 2)
            val input = forkMessage("new input")
            source.appendForkFixture(time, settings, input)
            val boundary = StableSummaryCompaction("read history", handoff = SwitchBoundary(cutoff, readHistory = true))
            val recovered = source.appendForkFixture(
                time, boundary, settings, StableSwitchHandoff(SwitchMode.ReadHistory, 1, through = cutoff),
            )
            source.appendForkFixture(time, StableSummaryCompaction("later independent window"))

            val copy = db.transaction { assertNotNull(fork(source.agentId, untilExclusive = recovered + 1)) }
            val target = PostgresAgentStorage.open(db, copy.targetAgent)
            val history = target.getCommitsIn(first..switched, setOf(AgentCommitType.UserMessage))
            assertEquals(listOf(original, prior), history.map { it.commit })
            assertEquals(switched to 0, history.last().let { it.index to it.ordinal })
            val instruction = target.historyReadInstruction(cutoff, target.currentHead().revertClock)
            assertEquals(listOf(boundary.copy(summary = instruction), input), target.activeMessageWindowAt(recovered))
        }
    }

    test("ACP and Responses forks preserve grouped history with new row IDs and no source continuation") {
        withIsolatedSessionPostgres { db ->
            val acp = AgentProviderConfig.Acp("test-acp")
            val cases = listOf(
                acp to ContinuationCursor.Acp(acp.clientConfigId, ForkCwd, "source-external-session"),
                ForkResponses to ContinuationCursor.Responses(
                    ForkResponses.providerId, ForkResponses.model, ForkCwd, previousResponseId = "source-response",
                ),
            )
            for ((provider, cursor) in cases) {
                val source = db.seedForkSource(forkSettings(provider, ""), sessionName = "Source title")
                val boundarySettings = source.getSettingsAt(0).copy(instructions = "boundary")
                val sourceCursor = StableContinuation(cursor, source.cacheNonce.value)
                val t1 = Instant.fromEpochSeconds(100)
                val t2 = Instant.fromEpochSeconds(101)
                val t3 = Instant.fromEpochSeconds(102)
                assertEquals(
                    1,
                    source.appendForkFixture(t1, forkMessage("first"), sourceCursor, forkMessage("second"), boundarySettings),
                )
                assertEquals(2, source.appendForkFixture(t2, StableContinuationInvalid("source-only")))
                assertEquals(3, source.appendForkFixture(t3, forkMessage("after the boundary")))
                val sourceRows = db.transaction {
                    AgentCommitsTable.update({
                        (AgentCommitsTable.agentId eq source.agentId.value) and (AgentCommitsTable.commitIndex eq 3)
                    }) { it[commitIndex] = 8 }
                    forkRows(source.agentId)
                }
                assertEquals(sourceCursor, source.latestActiveContinuation(source.cacheNonce.value, 1))

                for ((exclusive, expectedTail) in listOf(2 to 1, 7 to 2, 9 to 8, null to 8)) {
                    val fork = db.transaction { assertNotNull(fork(source.agentId, untilExclusive = exclusive)) }
                    assertEquals(boundarySettings, fork.settings)
                    assertEquals("[fork] Source title", db.transaction { readRootName(fork.targetAgent) })
                    val targetRows = db.transaction { forkRows(fork.targetAgent) }
                    val expectedHistory = sourceRows.filter {
                        it.index <= expectedTail && it.type !in AgentCommitType.ContinuationTypes
                    }
                    assertEquals(expectedHistory.map { it.copy(id = 0) }, targetRows.dropLast(1).map { it.copy(id = 0) })
                    assertTrue(targetRows.none { row -> sourceRows.any { it.id == row.id } })
                    val marker = targetRows.last()
                    assertEquals(expectedTail, marker.index)
                    assertEquals(sourceRows.last { it.index == expectedTail }.ordinal + 1, marker.ordinal)
                    assertEquals(AgentCommitType.ContinuationInvalid, marker.type)
                    assertEquals(StableContinuationInvalid("fork"), marker.type.decodePayloadJson(marker.payload))
                    val target = PostgresAgentStorage.open(db, fork.targetAgent)
                    assertEquals(expectedTail, target.latestIndex())
                    assertNull(target.latestActiveContinuation(target.cacheNonce.value, expectedTail))
                    assertNull(target.latestActiveContinuation(target.cacheNonce.value, 1))
                }
                assertEquals(sourceRows, db.transaction { forkRows(source.agentId) })
            }
        }
    }

    test("fork sanitizes every snapshot and carries only read-only ask history across compaction") {
        withIsolatedSessionPostgres { db ->
            val source = db.seedForkSource(forkSettings(ForkResponses, ""))
            val sourceId = source.agentId
            val settings = source.getSettingsAt(0).copy(instructions = "carried settings")
            val timestamp = Instant.fromEpochSeconds(200)
            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Question", "Proceed?")))
            val response = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
            source.appendForkFixture(timestamp, settings)
            val firstAsk = source.createAskUser(questions, timestamp)
            val answered = source.answerAskUser(firstAsk.askId, response, timestamp)
            val answer = assertNotNull(answered.answer)
            assertEquals(RevertClock(1), answer.resolvedEpoch)
            val inherited = answered.copy(answer = answer.copy(resolvedEpoch = null))
            val answerEvent = StableAskUserEvent(answered.askId, questions, response)
            val answerEventIndex = source.appendForkFixture(timestamp, answerEvent)
            val synchronous = source.createAskUser(questions, timestamp, AskUserDeliveryMode.SynchronousCli)
            val cancelled = assertNotNull(source.cancelAskUser(synchronous.askId, AskUserCancellationReason.WaiterDisconnected, timestamp))
            val waiting = source.createAskUser(questions, timestamp, AskUserDeliveryMode.SynchronousCli)
            val pending = source.createAskUser(questions, timestamp)
            val await = PendingAwait(
                callId = "source-await",
                arguments = AwaitEventArguments(listOf(AwaitEventInput.Timeout(60_000L)), name = "source wait"),
                timeoutAt = Instant.fromEpochSeconds(260),
                armedForAgentId = sourceId,
            )
            val terminal = PendingSpawnTerminalAwait(
                callId = "source-terminal", arguments = SpawnTerminalArguments("true", "Run fixture", 60),
                terminalId = EnvironmentTerminalRef.random(), startedAt = timestamp, timeoutAt = checkNotNull(await.timeoutAt),
            )
            val spawn = PendingSpawnTerminal(
                callId = "bound-spawn", arguments = terminal.arguments,
                terminalId = EnvironmentTerminalRef.random(), dispatchTicket = "dispatch",
            )
            val awaitIndex = source.appendForkFixture(timestamp, UnstableSnapshot(listOf(await, terminal, spawn)))
            val checkpoint = StableContextCompaction(encryptedContent = "checkpoint", retainedItems = listOf(answerEvent))
            val note = forkMessage("checkpoint group")
            val checkpointIndex = source.appendForkFixture(timestamp, checkpoint, note)

            val (historical, compacted) = db.transaction {
                assertNotNull(fork(sourceId, untilExclusive = checkpointIndex)) to assertNotNull(fork(sourceId))
            }
            db.transaction {
                assertEquals("[fork] Session $sourceId", readRootName(historical.targetAgent))
                assertEquals("[fork] Session $sourceId", readRootName(compacted.targetAgent))
            }

            val historicStorage = PostgresAgentStorage.open(db, historical.targetAgent)
            val copiedAsks = historicStorage.getCommitsIn(0..awaitIndex, AgentCommitType.AskUserTypes)
                .map { (it.commit as AskUserSnapshot).entries }
            assertTrue(copiedAsks.isNotEmpty())
            assertTrue(copiedAsks.flatten().all { it == inherited })
            assertEquals(listOf(inherited), historicStorage.getAskUsersAt(answerEventIndex))
            assertEquals(listOf(inherited), historicStorage.getAskUsersAt(awaitIndex))
            assertEquals(listOf(answerEvent), historicStorage.getCommitsIn(answerEventIndex..answerEventIndex).map { it.commit })
            assertEquals(
                listOf(UnstableSnapshot(emptyList())),
                historicStorage.getCommitsIn(awaitIndex..awaitIndex, AgentCommitType.UnstableTypes).map { it.commit },
            )
            assertFailsWith<AskUserEntryNotFound> { historicStorage.answerAskUser(pending.askId, response, timestamp) }

            val compactedStorage = PostgresAgentStorage.open(db, compacted.targetAgent)
            assertEquals(settings, compactedStorage.getSettingsAt(checkpointIndex))
            assertEquals(listOf(inherited), compactedStorage.getAskUsersAt(checkpointIndex))
            assertEquals(
                listOf(checkpoint, note, settings, AskUserSnapshot(listOf(inherited)), UnstableSnapshot(emptyList()), StableContinuationInvalid("fork")),
                compactedStorage.getCommitsIn(checkpointIndex..checkpointIndex).map { it.commit },
            )
            assertEquals(listOf(answered, cancelled, waiting, pending), source.getAskUsersAt(checkpointIndex))
            db.transaction {
                val targets = "${historical.targetAgent.value},${compacted.targetAgent.value}"
                assertEquals(0, exec("SELECT count(*) FROM event_awaits WHERE agent_id IN ($targets)") { it.next(); it.getInt(1) })
                assertEquals(0, exec("SELECT count(*) FROM event_interests WHERE owner_agent_id IN ($targets)") { it.next(); it.getInt(1) })
                assertEquals(listOf(sourceId.value), exec("SELECT agent_id FROM pg_wakeup_outbox") { rs ->
                    buildList { while (rs.next()) add(rs.getInt(1)) }
                })
            }
        }
    }

    test("fork checks source nonce under its writer lock and rejects without allocating a root") {
        withIsolatedSessionPostgres { db ->
            val source = db.seedForkSource(forkSettings(ForkResponses, "source"))
            val nonce = source.cacheNonce.value
            db.jdbcDataSource.connection.use { writer ->
                writer.autoCommit = false
                writer.createStatement().use {
                    // A concurrent writer holds the agent row while advancing the revert clock.
                    it.executeUpdate("UPDATE agents SET cache_nonce = cache_nonce + 1 WHERE agent_id = ${source.agentId.value}")
                }
                coroutineScope {
                    val forkPid = CompletableDeferred<Int>()
                    val attempt = async {
                        assertFailsWith<RevertClockMismatchException> {
                            db.suspendTransaction {
                                exec("SET LOCAL lock_timeout = '10s'")
                                forkPid.complete(checkNotNull(exec("SELECT pg_backend_pid()") { rs ->
                                    check(rs.next())
                                    rs.getInt(1)
                                }))
                                fork(source.agentId, expectedRevertClock = RevertClock(nonce))
                            }
                        }
                    }
                    try {
                        withTimeout(5.seconds) {
                            val pid = forkPid.await()
                            while (db.suspendTransaction {
                                    exec("SELECT cardinality(pg_blocking_pids($pid))") { rs ->
                                        check(rs.next())
                                        rs.getInt(1)
                                    } == 0
                                }) {
                                delay(10)
                            }
                        }
                        writer.commit()
                        val mismatch = attempt.await()
                        assertEquals(RevertClock(nonce), mismatch.expected)
                        assertEquals(RevertClock(nonce + 1), mismatch.actual)
                    } finally {
                        writer.rollback()
                    }
                }
            }
            for (boundary in listOf(Int.MIN_VALUE, 0, 2)) {
                assertFailsWith<AgentForkRejected.Boundary> { db.transaction { fork(source.agentId, untilExclusive = boundary) } }
            }
            assertFailsWith<AgentForkRejected.Running> { db.transaction { fork(source.agentId, remoteRunning = true) } }
            db.transaction {
                assertNull(fork(AgentId(Int.MAX_VALUE)))
                assertEquals(listOf(source.agentId.value), AgentsTable.selectAll().map { it[AgentsTable.agentId] })
                assertNotNull(fork(source.agentId, untilExclusive = 1, expectedRevertClock = RevertClock(nonce + 1)))
            }
        }
    }

    test("fork strips standalone spawn_terminal_await snapshots and recomputes target frontier projections") {
        withIsolatedSessionPostgres { db ->
            val source = db.seedForkSource(forkSettings(ForkResponses, "terminal-await-source"))
            val timestamp = Instant.fromEpochSeconds(300)
            source.appendForkFixture(timestamp, forkMessage("run build"))
            val terminalAwait = PendingSpawnTerminalAwait(
                callId = "solo-term-await",
                arguments = SpawnTerminalArguments("true", "Solo build", 60),
                terminalId = EnvironmentTerminalRef.random(),
                startedAt = timestamp,
                timeoutAt = Instant.fromEpochSeconds(360),
            )
            val awaitIndex = source.appendForkFixture(timestamp, UnstableSnapshot(listOf(terminalAwait)))
            val forked = db.transaction { assertNotNull(fork(source.agentId)) }
            val targetStorage = PostgresAgentStorage.open(db, forked.targetAgent)
            assertEquals(
                listOf(UnstableSnapshot(emptyList())),
                targetStorage.getCommitsIn(awaitIndex..awaitIndex, AgentCommitType.UnstableTypes).map { it.commit },
            )
            db.transaction {
                val row = AgentsTable.select(AgentsTable.frontierKind, AgentsTable.lastErrorTurnClock, AgentsTable.hasPendingAsk)
                    .where { AgentsTable.agentId eq forked.targetAgent.value }
                    .single()
                assertEquals(ExecutionFrontierKind.UserMessage.wireName, row[AgentsTable.frontierKind])
                assertNull(row[AgentsTable.lastErrorTurnClock])
                assertFalse(row[AgentsTable.hasPendingAsk])
            }
        }
    }
}
