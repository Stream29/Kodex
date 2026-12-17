package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.postgres.readAgentState
import java.sql.Connection
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.reopenAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentCompletion
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.outboxReadyChannel
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ownerEventCommandId
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.registerBuiltinWaitLockedInTx
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentstorage.postgres.markAgentCompletedInTransaction
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import org.postgresql.PGConnection
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val postgresChildCompletionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("child completion rejects roots, commits parent notification atomically, and performs zero AskUser/outbox/runtime cleanup") {
        withIsolatedSessionPostgres { db ->
            val (parent, child) = db.transaction {
                val parentId = createRoot(CompletionCwd, CompletionProvider)
                parentId to createChild(parentId, CompletionCwd, CompletionProvider).agentId
            }
            assertFailsWith<IllegalArgumentException> {
                db.transaction { markAgentCompletedInTransaction(parent, AgentCompletionOutcome.Success, null, db.config.schema) }
            }
            db.transaction {
                assertEquals(AgentState.Empty, (connection.connection as Connection).readAgentState(parent))
            }

            val storage = PostgresAgentStorage(db, child)
            storage.initialize(completionSettings("child"))
            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Question", "Proceed?")))
            val ask = storage.createAskUser(questions)
            val eventId = "agent:${child.value}:completed"
            val pending = terminalAwait("keep-pending")
            val wait = db.transaction {
                registerBuiltinWaitLockedInTx(
                    db.config.schema, child, RevertClock(1), pending.callId,
                    emptyList(), pending.timeoutAt, pgClockTimestamp(),
                ).first
            }
            storage.append(UnstableSnapshot(listOf(pending.copy(awaitId = wait))))
            val countExpiry = "SELECT count(*) FROM scheduled_jobs WHERE kind = 'await.expire' AND job_key = '${wait.value}'"
            val channel = outboxReadyChannel(db.config.schema)
            db.jdbcDataSource.connection.use { listener ->
                listener.createStatement().use { it.execute("LISTEN $channel") }
                try {
                    val pg = listener.unwrap(PGConnection::class.java)
                    db.transaction {
                        exec("UPDATE agents SET revert_clock = 7 WHERE agent_id = ${parent.value}")
                        exec("ALTER TABLE pg_wakeup_outbox ADD CONSTRAINT reject_parent_wake CHECK (agent_id <> ${parent.value})")
                    }
                    assertFailsWith<PostgresFailure> {
                        db.transaction { markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null, db.config.schema) }
                    }
                    db.transaction {
                        assertIs<AgentState.AwaitPending>((connection.connection as Connection).readAgentState(child))
                        assertEquals(1, exec(countExpiry) { it.next(); it.getInt(1) })
                        exec("ALTER TABLE pg_wakeup_outbox DROP CONSTRAINT reject_parent_wake")
                    }
                    assertFailsWith<IllegalStateException> {
                        db.transaction {
                            assertEquals(
                                PostgresAgentCompletion(AgentCompletionOutcome.Success, transitioned = true, completionEventId = eventId),
                                markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null, db.config.schema),
                            )
                            error("Roll back after enqueue and notify")
                        }
                    }
                    assertTrue(pg.getNotifications(100).orEmpty().isEmpty())
                    assertEquals(ask, storage.getAskUsersAt(Int.MAX_VALUE).single())
                    assertEquals(1, db.transaction {
                        exec(countExpiry) { it.next(); it.getInt(1) }
                    })

                    assertEquals(
                        PostgresAgentCompletion(AgentCompletionOutcome.Success, transitioned = true, completionEventId = eventId),
                        db.transaction { markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null, db.config.schema) },
                    )
                    // Monotonic terminal state: a repeat completion (even with the opposite outcome) does not overwrite or re-notify.
                    assertEquals(
                        PostgresAgentCompletion(AgentCompletionOutcome.Success, transitioned = false, completionEventId = eventId),
                        db.transaction { markAgentCompletedInTransaction(child, AgentCompletionOutcome.Failure, "ignored", db.config.schema) },
                    )
                    // Pending AskUser and await-timeout remain intact; zero ClearPending or completion-guard rows are written.
                    assertEquals(ask, storage.getAskUsersAt(Int.MAX_VALUE).single())
                    assertTrue(storage.getAskUsersAt(Int.MAX_VALUE).single().isPending)
                    assertEquals(listOf(channel to ""), pg.getNotifications(5_000).orEmpty().map { it.name to it.parameter })
                    db.transaction {
                        assertEquals(AgentState.Completed.Success, (connection.connection as Connection).readAgentState(child))
                        val occurrence = checkNotNull(exec("SELECT 'completion-commit:' || id FROM agent_commits WHERE agent_id = ${child.value} AND type = 'agent_completed'") {
                            check(it.next()); it.getString(1)
                        })
                        assertEquals(1, exec(countExpiry) {
                            it.next(); it.getInt(1)
                        })
                        assertEquals(0, exec("SELECT count(*) FROM pg_wakeup_outbox WHERE command_id LIKE 'completion-guard:%' OR command_id LIKE 'complete-clear-pending:%'") {
                            it.next(); it.getInt(1)
                        })
                        exec("SELECT agent_id, command_id, payload_json FROM pg_wakeup_outbox WHERE agent_id = ${parent.value}") {
                            assertTrue(it.next())
                            assertEquals(parent.value, it.getInt(1))
                            val commandId = it.getString(2)
                            assertEquals(ownerEventCommandId(occurrence, parent), commandId)
                            val command = assertIs<TurnControl.Steer>(
                                TurnControlJson.decodeFromString(TurnControl.serializer(), it.getString(3)),
                            )
                            assertEquals(commandId, command.commandId)
                            assertEquals(RevertClock(7), command.targetEpoch)
                            assertEquals(listOf(StableSubagentCompletedEvent(child, completionEventId = eventId)), command.events)
                            assertFalse(it.next())
                        }
                    }
                    db.transaction {
                        assertFalse(reopenAgent(parent))
                        assertTrue(reopenAgent(child))
                        assertFalse(reopenAgent(child))
                        assertEquals(
                            PostgresAgentCompletion(AgentCompletionOutcome.Failure, true, eventId),
                            markAgentCompletedInTransaction(child, AgentCompletionOutcome.Failure, "failed after reopen", db.config.schema),
                        )
                        assertEquals(2, exec("SELECT count(DISTINCT command_id) FROM pg_wakeup_outbox WHERE agent_id = ${parent.value}") {
                            it.next(); it.getInt(1)
                        })
                    }
                } finally {
                    listener.createStatement().use { it.execute("UNLISTEN $channel") }
                }
            }
        }
    }

    test("a completed direct parent is STILL notified unconditionally when its child completes") {
        withIsolatedSessionPostgres { db ->
            db.transaction {
                val root = createRoot(CompletionCwd, CompletionProvider)
                val parent = createChild(root, CompletionCwd, CompletionProvider).agentId
                val child = createChild(parent, CompletionCwd, CompletionProvider).agentId
                assertTrue(assertNotNull(markAgentCompletedInTransaction(parent, AgentCompletionOutcome.Success, null, db.config.schema)).transitioned)
                assertTrue(assertNotNull(markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null, db.config.schema)).transitioned)
                assertEquals(AgentState.Completed.Success, (connection.connection as Connection).readAgentState(child))
                assertEquals(
                    listOf(root.value, parent.value),
                    exec("SELECT agent_id FROM pg_wakeup_outbox ORDER BY id") {
                        buildList { while (it.next()) add(it.getInt(1)) }
                    },
                )
            }
        }
    }

    test("each new StableError replaces the effective result and notifies only the direct parent") {
        withIsolatedSessionPostgres { db ->
            val (root, child) = db.transaction {
                val rootId = createRoot(CompletionCwd, CompletionProvider)
                rootId to createChild(rootId, CompletionCwd, CompletionProvider).agentId
            }
            val rootStorage = PostgresAgentStorage(db, root)
            val childStorage = PostgresAgentStorage(db, child)
            childStorage.initialize(completionSettings("child-error"))
            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Question", "Keep?")))
            childStorage.createAskUser(questions)
            childStorage.append(UnstableSnapshot(listOf(terminalAwait("child-term"))))

            assertEquals(
                PostgresAgentCompletion(AgentCompletionOutcome.Success, true, "agent:${child.value}:completed"),
                db.transaction { markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null, db.config.schema) },
            )

            // An independent error commit has its own delivery id and leaves pending asks intact.
            childStorage.append(UnstableSnapshot(emptyList()), StableError("late failure"))
            assertTrue(childStorage.getAskUsersAt(Int.MAX_VALUE).single().isPending)
            db.transaction {
                assertEquals(AgentState.Completed.Failure("late failure", false), (connection.connection as Connection).readAgentState(child))
                assertEquals(0, exec("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = ${child.value} AND command_id LIKE 'await-timeout:%'") {
                    it.next(); it.getInt(1)
                })
                assertEquals(2, exec("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = ${root.value}") {
                    it.next(); it.getInt(1)
                })
            }

            // Reopening and then encountering StableError transitions Open -> Failure and sends a new parent notification.
            assertTrue(db.transaction { reopenAgent(child) })
            childStorage.append(StableError("failure after reopen"))
            db.transaction {
                assertEquals(AgentState.Completed.Failure("failure after reopen", false), (connection.connection as Connection).readAgentState(child))
                val notices = exec("SELECT payload_json FROM pg_wakeup_outbox WHERE agent_id = ${root.value} ORDER BY id") { rs ->
                    buildList {
                        while (rs.next()) {
                            add(assertIs<TurnControl.Steer>(TurnControlJson.decodeFromString(TurnControl.serializer(), rs.getString(1))))
                        }
                    }
                }.orEmpty()
                assertEquals(3, notices.size)
                assertEquals(
                    listOf(StableSubagentCompletedEvent(child, AgentCompletionOutcome.Failure, "failure after reopen", "agent:${child.value}:completed")),
                    notices.last().events,
                )
            }

            // A root has a durable failure but no parent to notify.
            rootStorage.append(UnstableSnapshot(listOf(terminalAwait("root-term"))))
            rootStorage.append(UnstableSnapshot(emptyList()), StableError("root boom"))
            db.transaction {
                assertEquals(AgentState.Completed.Failure("root boom", false), (connection.connection as Connection).readAgentState(root))
                assertEquals(0, exec("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = ${root.value} AND command_id LIKE 'await-timeout:%'") {
                    it.next(); it.getInt(1)
                })
                assertEquals(0, exec("SELECT count(*) FROM pg_wakeup_outbox WHERE command_id LIKE 'completion-guard:%' OR command_id LIKE 'complete-clear-pending:%'") {
                    it.next(); it.getInt(1)
                })
            }
        }
    }

    test("completed subagent continues to allow settlePendingIfAt, createAskUser, revertTo, and createChild without preemption") {
        withIsolatedSessionPostgres { db ->
            val (root, child) = db.transaction {
                val rootId = createRoot(CompletionCwd, CompletionProvider)
                rootId to createChild(rootId, CompletionCwd, CompletionProvider).agentId
            }
            val storage = PostgresAgentStorage(db, child)
            storage.initialize(completionSettings("child-unblocked"))
            val pending = terminalAwait("live-term")
            val at = storage.append(UnstableSnapshot(listOf(pending)))

            db.transaction {
                assertEquals(
                    PostgresAgentCompletion(AgentCompletionOutcome.Success, true, "agent:${child.value}:completed"),
                    markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null, db.config.schema),
                )
            }

            // Settlement, AskUser creation, child spawning, and revert all remain unblocked while completed.
            val frontier = storage.currentMainTrackFrontier()
            storage.settlePendingIfAt(frontier.revertClock, frontier.turnClock, pending, completed = null)
            val ask = storage.createAskUser(RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Confirm", "Continue?"))))
            assertTrue(ask.isPending)
            val grandchild = db.transaction { createChild(child, CompletionCwd, CompletionProvider) }
            assertEquals(child, grandchild.parentAgentId)
            assertEquals(root, grandchild.rootAgentId)

            val rewound = storage.rewind(at)
            assertTrue(rewound.headIndex > at)
            db.transaction {
                assertFalse(checkNotNull((connection.connection as Connection).readAgentState(child)) is AgentState.Completed)
                assertEquals(0, exec("SELECT count(*) FROM pg_wakeup_outbox WHERE command_id LIKE 'completion-guard:%' OR command_id LIKE 'complete-clear-pending:%'") {
                    it.next(); it.getInt(1)
                })
            }
        }
    }
}

private val CompletionCwd = AgentCwd("daemon", "/completion")
private val CompletionProvider = AgentProviderConfig.Responses("fixture", OpenAiModelId("test"))
private fun completionSettings(name: String): KodexAgentSettings =
    KodexAgentSettings(CompletionCwd, name, AgentRunnerSettings.fresh(CompletionProvider))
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
