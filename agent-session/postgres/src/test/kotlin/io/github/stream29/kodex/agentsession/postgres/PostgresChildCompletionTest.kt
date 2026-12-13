package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.get
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.reopenAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.completionScopeKey
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TerminalCompletionPreemptedException
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentCompletion
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.hasTerminalCompletionGuard
import io.github.stream29.kodex.agentstorage.postgres.markAgentCompletedInTransaction
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.WakeupOutboxWorker
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.outboxReadyChannel
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.postgresql.PGConnection
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val postgresChildCompletionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("child completion, AskUser cancellation, delayed timeout deletion and notification commit or roll back together") {
        withIsolatedSessionPostgres { db ->
            val cwd = AgentCwd("daemon", "/completion")
            val provider = AgentProviderConfig.Responses("fixture", OpenAiModelId("test"))
            val (parent, child) = db.transaction {
                val parentId = createRoot(cwd, provider)
                parentId to createChild(parentId, cwd, provider).agentId
            }
            val storage = PostgresAgentStorage(db, child)
            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Question", "Proceed?")))
            val ask = storage.createAskUser(questions)
            val timeoutId = "await-timeout:0:parked"
            db.transaction {
                exec("""
                    INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, created_at, deliver_after)
                    VALUES (${child.value}, '$timeoutId', '{}', now(), now() + interval '1 hour')
                """.trimIndent())
            }
            val channel = outboxReadyChannel(db.config.schema)
            db.jdbcDataSource.connection.use { listener ->
                listener.createStatement().use { it.execute("LISTEN $channel") }
                try {
                    val pg = listener.unwrap(PGConnection::class.java)
                    db.transaction {
                        exec("UPDATE agents SET cache_nonce = 7 WHERE agent_id = ${parent.value}")
                        exec("ALTER TABLE pg_wakeup_outbox ADD CONSTRAINT reject_parent_wake CHECK (agent_id <> ${parent.value})")
                    }
                    assertFailsWith<PostgresFailure> { db.transaction { markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null) } }
                    db.transaction {
                        assertFalse(assertNotNull(get(child)).completed)
                        assertEquals(1, exec("SELECT count(*) FROM pg_wakeup_outbox") { it.next(); it.getInt(1) })
                        exec("ALTER TABLE pg_wakeup_outbox DROP CONSTRAINT reject_parent_wake")
                    }
                    assertFailsWith<IllegalStateException> {
                        db.transaction {
                            assertEquals(
                                PostgresAgentCompletion(AgentCompletionOutcome.Success, transitioned = true, askUsersCancelled = true),
                                markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null),
                            )
                            error("Roll back after enqueue and notify")
                        }
                    }
                    assertTrue(pg.getNotifications(100).orEmpty().isEmpty())
                    assertEquals(ask, storage.getAskUsersAt(Int.MAX_VALUE).single())
                    assertEquals(1, db.transaction {
                        exec("SELECT count(*) FROM pg_wakeup_outbox WHERE command_id = '$timeoutId'") { it.next(); it.getInt(1) }
                    })
                    assertEquals(
                        PostgresAgentCompletion(AgentCompletionOutcome.Success, transitioned = true, askUsersCancelled = true),
                        db.transaction { markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null) },
                    )
                    assertEquals(
                        PostgresAgentCompletion(AgentCompletionOutcome.Success, transitioned = false, askUsersCancelled = false),
                        db.transaction { markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null) },
                    )
                    assertEquals(AskUserCancellationReason.AgentCompleted,
                        storage.getAskUsersAt(Int.MAX_VALUE).single().cancelled?.reason)
                    assertEquals(listOf(channel to ""), pg.getNotifications(5_000).orEmpty().map { it.name to it.parameter })
                    db.transaction {
                        assertTrue(assertNotNull(get(child)).completed)
                        exec("SELECT agent_id, command_id, payload_json FROM pg_wakeup_outbox") {
                            assertTrue(it.next())
                            assertEquals(parent.value, it.getInt(1))
                            val commandId = it.getString(2)
                            assertTrue(commandId.startsWith("agent:${child.value}:completed:"))
                            val command = assertIs<TurnControl.Steer>(
                                TurnControlJson.decodeFromString(TurnControl.serializer(), it.getString(3)),
                            )
                            assertEquals(commandId, command.commandId)
                            assertEquals(RevertClock(7), command.targetEpoch)
                            assertEquals(listOf(StableSubagentCompletedEvent(child)), command.events)
                            assertFalse(it.next())
                        }
                    }
                    db.transaction {
                        assertFalse(reopenAgent(parent))
                        assertTrue(reopenAgent(child))
                        assertFalse(reopenAgent(child))
                        assertEquals(
                            PostgresAgentCompletion(AgentCompletionOutcome.Success, transitioned = true, askUsersCancelled = false),
                            markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null),
                        )
                        assertEquals(2, exec("SELECT count(DISTINCT command_id) FROM pg_wakeup_outbox") { it.next(); it.getInt(1) })
                    }
                } finally {
                    listener.createStatement().use { it.execute("UNLISTEN $channel") }
                }
            }
        }
    }

    test("a completed direct parent is not notified when its child completes") {
        withIsolatedSessionPostgres { db ->
            db.transaction {
                val cwd = AgentCwd("daemon", "/completion")
                val provider = AgentProviderConfig.Responses("fixture", OpenAiModelId("test"))
                val root = createRoot(cwd, provider)
                val parent = createChild(root, cwd, provider).agentId
                val child = createChild(parent, cwd, provider).agentId
                assertTrue(assertNotNull(markAgentCompletedInTransaction(parent, AgentCompletionOutcome.Success, null)).transitioned)
                assertTrue(assertNotNull(markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null)).transitioned)
                assertTrue(assertNotNull(get(child)).completed)
                assertEquals(listOf(root.value), exec("SELECT agent_id FROM pg_wakeup_outbox") {
                    buildList { while (it.next()) add(it.getInt(1)) }
                })
            }
        }
    }

    test("cleanup, terminal guard and parent notification are committed atomically for a self-completing child") {
        withIsolatedSessionPostgres { db ->
            val (parent, child) = db.transaction {
                val root = createRoot(CompletionCwd, CompletionProvider)
                root to createChild(root, CompletionCwd, CompletionProvider).agentId
            }
            val storage = PostgresAgentStorage(db, child)
            val pending = terminalAwait("self")
            val at = storage.append(UnstableSnapshot(listOf(pending)))
            val term = pending.terminalId
            val key = "completion-guard:term:${child.value}:${term.value}"
            db.transaction {
                exec("ALTER TABLE pg_wakeup_outbox ADD CONSTRAINT reject_parent_completion CHECK (agent_id <> ${parent.value})")
            }
            assertFailsWith<PostgresFailure> {
                db.transaction { markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null, callerTerminalId = term) }
            }
            db.transaction {
                assertFalse(assertNotNull(get(child)).completed)
                assertFalse(hasTerminalCompletionGuard(child, term))
                exec("ALTER TABLE pg_wakeup_outbox DROP CONSTRAINT reject_parent_completion")
            }
            assertTrue(db.cleanups(child).isEmpty())
            db.transaction {
                markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null, callerTerminalId = term)
                assertTrue(hasTerminalCompletionGuard(child, term))
                assertEquals(
                    """{"allowed_pending_keys":["${pending.completionScopeKey()}"],"completion_head_index":$at}""",
                    exec("SELECT payload_json FROM pg_wakeup_outbox WHERE command_id = '$key'") { it.next(); it.getString(1) },
                )
                assertEquals(1, exec("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = ${parent.value}") {
                    it.next(); it.getInt(1)
                })
            }
            val cleanup = db.cleanups(child).single()
            assertTrue(cleanup.fromCompletion && cleanup.includeAwaits)
            assertEquals(term, cleanup.completedByTerminalId)
            assertEquals(listOf(pending.completionScopeKey()), cleanup.allowedPendingKeys)
            assertEquals(at, cleanup.completionHeadIndex)
            assertEquals(storage.currentHead().revertClock, cleanup.targetEpoch)
            storage.append(UnstableSnapshot(emptyList()))
            db.transaction { assertFalse(hasTerminalCompletionGuard(child, term)) }
        }
    }

    test("only ACP or an explicit caller queues cleanup for an empty timeline; StableError never does") {
        withIsolatedSessionPostgres { db ->
            val (idle, acp, failed, detached) = db.transaction {
                listOf(
                    createRoot(CompletionCwd, CompletionProvider),
                    createRoot(CompletionCwd, AgentProviderConfig.Acp("fixture")),
                    createRoot(CompletionCwd, CompletionProvider),
                    createRoot(CompletionCwd, CompletionProvider),
                )
            }
            val terminal = EnvironmentTerminalRef.random()
            db.transaction {
                markAgentCompletedInTransaction(idle, AgentCompletionOutcome.Success, null)
                markAgentCompletedInTransaction(acp, AgentCompletionOutcome.Success, null)
                markAgentCompletedInTransaction(detached, AgentCompletionOutcome.Success, null, callerTerminalId = terminal)
            }
            val failedStorage = PostgresAgentStorage(db, failed)
            val failedChild = db.transaction { createChild(failed, CompletionCwd, CompletionProvider).agentId }
            val failedChildStorage = PostgresAgentStorage(db, failedChild)
            failedStorage.append(UnstableSnapshot(listOf(terminalAwait("failed"))))
            failedStorage.append(StableError("failed"))
            failedChildStorage.append(UnstableSnapshot(listOf(terminalAwait("failed-child"))))
            failedChildStorage.append(StableError("failed-child"))
            assertTrue(db.cleanups(idle).isEmpty())
            assertTrue(db.cleanups(failed).isEmpty())
            assertTrue(db.cleanups(failedChild).isEmpty())
            db.transaction {
                assertNull(assertNotNull(get(failed)).completionStatus)
                assertEquals(AgentCompletionOutcome.Failure, assertNotNull(get(failedChild)).completionStatus)
            }
            assertEquals(emptyList(), db.cleanups(acp).single().allowedPendingKeys)
            assertEquals(terminal, db.cleanups(detached).single().completedByTerminalId)
            db.transaction {
                assertEquals(0, exec("SELECT count(*) FROM pg_wakeup_outbox WHERE command_id LIKE 'completion-guard:%'") {
                    it.next(); it.getInt(1)
                })
            }
        }
    }

    val terminalFenceCases = listOf(
        Triple(false, false, false),
        Triple(true, false, false),
        Triple(true, true, false),
        Triple(true, true, true),
    )
    for ((deliveredBeforeSettle, reopened, englishIcu) in terminalFenceCases) {
        test("terminal fence rejects late settlement (delivered=$deliveredBeforeSettle, reopened=$reopened, englishIcu=$englishIcu)") {
            withIsolatedSessionPostgres { db ->
                if (englishIcu) db.transaction {
                    exec("ALTER TABLE pg_wakeup_outbox ALTER COLUMN command_id TYPE text COLLATE \"en-US-x-icu\"")
                }
                val id = db.transaction { createRoot(CompletionCwd, CompletionProvider) }
                val storage = PostgresAgentStorage(db, id)
                val self = terminalAwait("self")
                val sibling = terminalAwait("sibling")
                storage.append(UnstableSnapshot(listOf(self, sibling)))
                val frontier = storage.currentMainTrackFrontier()
                val readOpen = CompletableDeferred<Unit>()
                val resumeSettle = CompletableDeferred<Unit>()
                coroutineScope {
                    val lateSettlement = async {
                        db.transaction {
                            assertFalse(assertNotNull(get(id)).completed)
                            assertFalse(hasTerminalCompletionGuard(id, self.terminalId))
                        }
                        readOpen.complete(Unit)
                        resumeSettle.await()
                        for (rejectIfCompleted in listOf(false, true)) {
                            val failure = assertFailsWith<TerminalCompletionPreemptedException> {
                                storage.settlePendingIfNotCompletedByTerminal(
                                    frontier.revertClock, frontier.turnClock, self, completed = null,
                                    rejectIfTerminalGuarded = self.terminalId, rejectIfCompleted = rejectIfCompleted,
                                )
                            }
                            assertEquals(self.terminalId, failure.terminalId)
                        }
                    }
                    readOpen.await()
                    db.transaction {
                        markAgentCompletedInTransaction(id, AgentCompletionOutcome.Success, null, callerTerminalId = self.terminalId)
                    }
                    if (reopened) db.transaction { assertTrue(reopenAgent(id)) }
                    if (deliveredBeforeSettle) {
                        val delivered = Channel<String>(1)
                        val commandId = db.cleanups(id).single().commandId
                        WakeupOutboxWorker(db, this, delivery = { _, entry -> delivered.send(entry.commandId) }).use {
                            assertEquals(commandId, withTimeout(5.seconds) { delivered.receive() })
                            withTimeout(5.seconds) { while (db.cleanups(id).isNotEmpty()) delay(15.milliseconds) }
                        }
                    }
                    val before = storage.currentHead()
                    resumeSettle.complete(Unit)
                    lateSettlement.await()
                    assertEquals(before, storage.currentHead())
                    if (!reopened) {
                        assertFailsWith<TerminalCompletionPreemptedException> {
                            storage.settlePendingIfNotCompletedByTerminal(
                                frontier.revertClock, frontier.turnClock, sibling, completed = null,
                                rejectIfTerminalGuarded = sibling.terminalId, rejectIfCompleted = true,
                            )
                        }
                    }
                    // A different terminal is not fenced by self's guard.
                    storage.settlePendingIfNotCompletedByTerminal(
                        frontier.revertClock, frontier.turnClock, sibling, completed = null,
                        rejectIfTerminalGuarded = sibling.terminalId,
                    )
                    storage.settlePendingIfAt(frontier.revertClock, frontier.turnClock, self, completed = null)
                    db.transaction { assertFalse(hasTerminalCompletionGuard(id, self.terminalId)) }
                }
            }
        }
    }

    for (reopened in listOf(false, true)) {
        test("revert renews self-terminal cleanup and only retains sibling authorization while completed (reopened=$reopened)") {
            withIsolatedSessionPostgres { db ->
                val id = db.transaction { createRoot(CompletionCwd, CompletionProvider) }
                val storage = PostgresAgentStorage(db, id)
                val self = terminalAwait("self")
                val sibling = terminalAwait("sibling")
                val at = storage.append(UnstableSnapshot(listOf(self, sibling)))
                storage.createAskUser(RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Question", "Proceed?"))))
                db.transaction {
                    markAgentCompletedInTransaction(id, AgentCompletionOutcome.Success, null, callerTerminalId = self.terminalId)
                    if (reopened) assertTrue(reopenAgent(id))
                }
                val head = storage.rewind(at)
                val cleanup = db.cleanups(id).single { it.targetEpoch == head.revertClock }
                assertEquals(self.terminalId, cleanup.completedByTerminalId)
                assertEquals(head.headIndex, cleanup.completionHeadIndex)
                assertEquals(
                    if (reopened) emptyList() else listOf(self.completionScopeKey(), sibling.completionScopeKey()).sorted(),
                    cleanup.allowedPendingKeys,
                )
                db.transaction { assertTrue(hasTerminalCompletionGuard(id, self.terminalId)) }
                storage.rewind(-1)
                db.transaction { assertFalse(hasTerminalCompletionGuard(id, self.terminalId)) }
                assertEquals(2, db.cleanups(id).size)
            }
        }
    }

    test("revert renews a pending guard for a detached caller but not a reused call ID from an earlier round") {
        withIsolatedSessionPostgres { db ->
            val id = db.transaction { createRoot(CompletionCwd, CompletionProvider) }
            val storage = PostgresAgentStorage(db, id)
            val sibling = terminalAwait("sibling")
            val oldRound = PendingSpawnTerminal("reused", arguments = CompletionArguments)
            val prior = storage.append(UnstableSnapshot(listOf(sibling, oldRound)))
            storage.append(UnstableSnapshot(listOf(sibling)))
            val surviving = storage.append(UnstableSnapshot(listOf(sibling, oldRound)))
            storage.createAskUser(RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Question", "Proceed?"))))
            // A not-yet-spawned terminal conservatively gives the caller a term guard; reverting
            // this detached caller must convert it to a pending guard when only authorized work survives.
            val detached = EnvironmentTerminalRef.random()
            db.transaction {
                markAgentCompletedInTransaction(id, AgentCompletionOutcome.Success, null, callerTerminalId = detached)
                assertTrue(hasTerminalCompletionGuard(id, detached))
            }
            val rewind = storage.rewind(surviving)
            assertNull(db.cleanups(id).single { it.targetEpoch == rewind.revertClock }.completedByTerminalId)
            db.transaction { assertFalse(hasTerminalCompletionGuard(id, detached)) }
            val older = storage.rewind(prior)
            assertEquals(listOf(sibling.completionScopeKey()), db.cleanups(id).single { it.targetEpoch == older.revertClock }.allowedPendingKeys)
        }
    }

    test("a detached caller with only terminal awaits records a pending guard and reopen removes it") {
        withIsolatedSessionPostgres { db ->
            val id = db.transaction { createRoot(CompletionCwd, CompletionProvider) }
            val storage = PostgresAgentStorage(db, id)
            val sibling = terminalAwait("sibling")
            val at = storage.append(UnstableSnapshot(listOf(sibling)))
            val detached = EnvironmentTerminalRef.random()
            db.transaction {
                markAgentCompletedInTransaction(id, AgentCompletionOutcome.Success, null, callerTerminalId = detached)
                assertFalse(hasTerminalCompletionGuard(id, detached))
            }
            val head = storage.rewind(at)
            val renewed = db.cleanups(id).single { it.targetEpoch == head.revertClock }
            assertNull(renewed.completedByTerminalId)
            assertEquals(listOf(sibling.completionScopeKey()), renewed.allowedPendingKeys)
            db.transaction { assertTrue(reopenAgent(id)) }
            storage.rewind(at)
            assertEquals(2, db.cleanups(id).size)
        }
    }
}

private val CompletionCwd = AgentCwd("daemon", "/completion")
private val CompletionProvider = AgentProviderConfig.Responses("fixture", OpenAiModelId("test"))
private val CompletionArguments = SpawnTerminalArguments("true", "complete", 1)

private fun terminalAwait(callId: String) = PendingSpawnTerminalAwait(
    callId, arguments = CompletionArguments, terminalId = EnvironmentTerminalRef.random(),
    startedAt = Instant.parse("2026-01-01T00:00:00Z"), timeoutAt = Instant.parse("2040-01-01T00:00:00Z"),
)

private suspend fun PostgresAgentStorage.append(vararg commits: AgentCommit): Int {
    val frontier = currentMainTrackFrontier()
    return commitIfAt(frontier.revertClock, frontier.turnClock, null, commits.toList())
}

private suspend fun PostgresAgentStorage.rewind(index: Int) =
    currentMainTrackFrontier().let { revertTo(it.revertClock, it.turnClock, index) }

private fun PostgresDatabase.cleanups(agentId: AgentId): List<TurnControl.ClearPending> = transaction {
    checkNotNull(exec(
        "SELECT payload_json FROM pg_wakeup_outbox WHERE agent_id = ${agentId.value} AND command_id LIKE 'complete-clear-pending:%'",
    ) { rows ->
        buildList {
            while (rows.next()) add(assertIs<TurnControl.ClearPending>(
                TurnControlJson.decodeFromString(TurnControl.serializer(), rows.getString(1)),
            ))
        }
    })
}
