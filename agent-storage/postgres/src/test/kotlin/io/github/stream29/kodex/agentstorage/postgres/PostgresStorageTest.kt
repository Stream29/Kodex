package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.ControlSettlementWrite
import io.github.stream29.kodex.agentstorage.contract.StorageOwnerMismatchException
import io.github.stream29.kodex.agentstorage.contract.withOwnerFence
import io.github.stream29.kodex.agentstorage.contract.ext.createAskUser
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrAfter
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlRejection
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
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

private suspend fun checkSparseFamily(
    storage: PostgresAgentStorage,
    types: Set<AgentCommitType>,
    first: AgentCommit,
    second: AgentCommit,
    spacer: AgentCommit,
) {
    storage.revert(0)
    assertEquals(-1, storage.latestIndex())
    assertNull(storage.getCommitExact(0, types))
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
    assertEquals(IndexedAgentCommit(2, first, t2), storage.getCommitExact(2, types))
    assertNull(storage.getCommitExact(8, types))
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
    storage.revert(9)
    assertEquals(8, storage.latestIndex())
    assertEquals(IndexedAgentCommit(2, first, t2), storage.getCommitAtOrBefore(8, types))
    storage.revert(0)
    assertEquals(-1, storage.latestIndex())
}

val postgresStorageTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("same-index settings invalidation and compaction continuation groups round-trip") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val id = AgentId(0)
            val storage = PostgresAgentStorage.open(db, id)
            val settings = pgSettings("initial")
            storage.initialize(settings)
            val clock = storage.currentFrontier().epoch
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

    test("command effects and receipts commit atomically under the durable owner fence") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val oldStorage = PostgresAgentStorage.open(db, AgentId(0))
            val newStorage = PostgresAgentStorage.open(db, AgentId(0))
            oldStorage.initialize(pgSettings("initial"))
            val initial = oldStorage.currentFrontier()
            val old = assertNotNull(oldStorage.compareAndSetOwnerFence(oldStorage.currentOwnerFence(), TurnLeaseId("old")))
            val next = assertNotNull(newStorage.compareAndSetOwnerFence(old, TurnLeaseId("new")))
            assertNull(oldStorage.compareAndSetOwnerFence(old, null))
            val message = StableUserMessage(listOf(ContentItem.InputText("input")))
            val command = TurnControl.Steer("input", initial.epoch, listOf(message))
            val batches = listOf(listOf(message), listOf(message))
            assertFailsWith<StorageOwnerMismatchException> { oldStorage.commitIfAt(initial, old, command, batches) }
            assertFailsWith<StorageOwnerMismatchException> { oldStorage.withOwnerFence(old) { oldStorage.commit(message) } }
            assertEquals(initial, newStorage.currentFrontier())
            assertNull(oldStorage.getControlResult(command.commandId))

            val rollback = TurnControl.Compact("rollback", initial.epoch)
            db.transaction {
                exec("ALTER TABLE agent_control_settlements ADD CHECK (command_id <> 'rollback')")
            }
            assertFailsWith<PostgresFailure> { newStorage.commitIfAt(initial, next, rollback, batches) }
            assertEquals(initial, oldStorage.currentFrontier())
            assertNull(newStorage.getControlResult(rollback.commandId))

            val applied = ControlResult.Applied(initial.epoch, initial.latestIndex + 2)
            assertEquals(ControlSettlementWrite.Recorded(applied), newStorage.commitIfAt(initial, next, command, batches))
            assertEquals(ControlSettlementWrite.Existing(applied), oldStorage.commitIfAt(initial, old, command, batches))
            assertEquals(ControlAdmission.PayloadConflict, newStorage.getControlAdmission(command.copy(targetEpoch = null)))
            val revert = TurnControl.Revert("revert", initial.epoch, initial.latestIndex + 1)
            val prior = newStorage.currentFrontier()
            val reverted = ControlResult.Applied(initial.epoch + 1, initial.latestIndex)
            assertEquals(ControlSettlementWrite.Recorded(reverted), newStorage.revertIfAt(prior, next, revert))
            assertEquals(ControlSettlementWrite.Existing(reverted), newStorage.revertIfAt(prior, next, revert))
            assertEquals(applied, oldStorage.getControlResult(command.commandId))

            val stale = TurnControl.Compact("stale", initial.epoch)
            val current = newStorage.currentFrontier()
            assertFailsWith<StorageFrontierMismatchException> { newStorage.commitIfAt(current, next, stale, emptyList()) }
            val rejected = ControlResult.Rejected(ControlRejection.StaleEpoch)
            assertEquals(ControlSettlementWrite.Recorded(rejected), newStorage.settleControl(current, next, stale, rejected))
            assertEquals(ControlAdmission.AlreadySettled(rejected), oldStorage.getControlAdmission(stale))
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
            assertEquals(spawn, parent.getCommitExact(0, AgentCommitType.IndexTypes)?.commit)
            assertEquals(completion, parent.getCommitExact(1, AgentCommitType.IndexTypes)?.commit)
            assertNull(parent.getCommitExact(1, AgentCommitType.WorkTypes))
            for (elsewhere in listOf(12, 90, 92)) {
                assertEquals(-1, PostgresAgentStorage(db, AgentId(elsewhere)).latestIndex())
            }
        }
    }

    test("timeline metadata refreshes from durable state; only destructive reverts increment the nonce") {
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

            store.revert(3) // No-op revert beyond tail must not increment nonce or emit callback.
            assertEquals(1L, store.cacheNonce.value)
            assertEquals(2, store.latestIndexFlow.value)

            store.revert(2)
            assertEquals(2L, store.cacheNonce.value)
            assertEquals(1, store.latestIndexFlow.value)
            store.revert(2) // Already reverted; no-op.
            assertEquals(2L, observer.cacheNonce())
            assertEquals(1L, observer.cacheNonce.value)
            observer.refreshObservableState()
            assertEquals(2L, observer.cacheNonce.value)
            assertEquals(1, observer.latestIndexFlow.value)

            store.revert(1)
            assertEquals(3L, store.cacheNonce())
            assertEquals(0, store.latestIndexFlow.value)
            assertEquals(
                listOf(Triple(0, false, 1L), Triple(1, false, 1L), Triple(2, false, 1L), Triple(1, true, 2L), Triple(0, true, 3L)),
                seen,
            )

            val reopened = PostgresAgentStorage(db, AgentId(0))
            assertEquals(3L, reopened.cacheNonce.value)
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
            val failure = assertFailsWith<PostgresFailure> { store.revert(0) }
            assertEquals(PostgresErrorKind.DataException, failure.kind)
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
            assertFailsWith<PostgresFailure> { storage.revert(0) }
            assertNotNull(storage.getCommitExact(0, AgentCommitType.SettingsTypes))
        }
    }

    test("getFirstCommitsIn and getLastCommitsIn apply AgentCommitType ordinal ordering before limit") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val storage = PostgresAgentStorage(db, AgentId(0))
            val message = StableUserMessage(listOf(ContentItem.InputText("hello")))
            val settings = pgSettings("test")
            val t10 = Instant.fromEpochSeconds(10)
            val index = storage.commit(listOf(settings, message), t10)
            assertEquals(0, index)
            assertEquals(
                listOf(IndexedAgentCommit(0, message, t10)),
                storage.getFirstCommitsIn(0..0, setOf(AgentCommitType.UserMessage, AgentCommitType.SettingsSnapshot), limit = 1),
            )
            assertEquals(
                listOf(IndexedAgentCommit(0, settings, t10)),
                storage.getLastCommitsIn(0..0, setOf(AgentCommitType.UserMessage, AgentCommitType.SettingsSnapshot), limit = 1),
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

    test("commitIfAt and revertIfAt enforce PostgreSQL frontier fencing across concurrent writers and stale epochs") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 8) { db ->
            db.seedRootZero()
            var historyCallbacks = 0
            val workerA = PostgresAgentStorage(db, AgentId(0), dispatcher = Dispatchers.IO, onHistoryChanged = { historyCallbacks++ })
            val workerB = PostgresAgentStorage(db, AgentId(0), dispatcher = Dispatchers.IO)
            val workerC = PostgresAgentStorage(db, AgentId(0), dispatcher = Dispatchers.IO)

            val fInit = workerA.currentFrontier()
            assertEquals(StorageFrontier(epoch = 1L, latestIndex = -1), fInit)

            // Matching frontier succeeds on empty timeline.
            assertEquals(0, workerA.commitIfAt(fInit, listOf(StableUserMessage(listOf(ContentItem.InputText("m0"))))))
            assertEquals(1, historyCallbacks)
            val f0 = workerA.currentFrontier()
            assertEquals(StorageFrontier(epoch = 1L, latestIndex = 0), f0)

            // Stale latestIndex is rejected inside PG without modifying rows or emitting callbacks.
            val staleIdx = assertFailsWith<StorageFrontierMismatchException> {
                workerA.commitIfAt(fInit, listOf(StableUserMessage(listOf(ContentItem.InputText("stale")))))
            }
            assertEquals(fInit, staleIdx.expected)
            assertEquals(f0, staleIdx.actual)
            assertEquals(1, historyCallbacks)
            assertEquals(0, workerB.latestIndex())

            // Concurrent multi-connection commitIfAt race at the same frontier: exactly one wins.
            val racers = listOf(workerA, workerB, workerC, PostgresAgentStorage(db, AgentId(0), dispatcher = Dispatchers.IO))
            val raceResults = coroutineScope {
                racers.mapIndexed { idx, writer ->
                    async(Dispatchers.IO) {
                        runCatching {
                            writer.commitIfAt(f0, listOf(StableUserMessage(listOf(ContentItem.InputText("race-$idx")))))
                        }
                    }
                }.awaitAll()
            }
            assertEquals(1, raceResults.count { it.isSuccess })
            assertEquals(3, raceResults.count { it.exceptionOrNull() is StorageFrontierMismatchException })
            val f1 = workerA.currentFrontier()
            assertEquals(StorageFrontier(epoch = 1L, latestIndex = 1), f1)

            // revertIfAt on matching epoch advances cache_nonce in PG and returns expectedEpoch + 1.
            val epoch2 = workerB.revertIfAt(expectedEpoch = 1L, untilExclusive = 1)
            assertEquals(2L, epoch2)
            assertEquals(StorageFrontier(epoch = 2L, latestIndex = 0), workerA.currentFrontier())

            // Zombie worker holding stale epoch (even though latestIndex == 0 matches!) is fenced out by PG.
            val callbacksBeforeZombie = historyCallbacks
            val zombieErr = assertFailsWith<StorageFrontierMismatchException> {
                workerA.commitIfAt(f0, listOf(StableUserMessage(listOf(ContentItem.InputText("zombie")))))
            }
            assertEquals(f0, zombieErr.expected)
            assertEquals(StorageFrontier(epoch = 2L, latestIndex = 0), zombieErr.actual)
            assertEquals(callbacksBeforeZombie, historyCallbacks)

            // Stale revertIfAt on workerC (whose in-memory cacheNonce is still 1!) is rejected inside PG transaction.
            assertEquals(1L, workerC.cacheNonce.value)
            val staleRevertErr = assertFailsWith<StorageFrontierMismatchException> {
                workerC.revertIfAt(expectedEpoch = 1L, untilExclusive = 0)
            }
            assertEquals(StorageFrontier(epoch = 1L, latestIndex = 0), staleRevertErr.expected)
            assertEquals(StorageFrontier(epoch = 2L, latestIndex = 0), staleRevertErr.actual)
            assertEquals(0, workerA.latestIndex())

            // Fresh commitIfAt at epoch 2 succeeds.
            assertEquals(1, workerC.commitIfAt(StorageFrontier(epoch = 2L, latestIndex = 0), listOf(StableUserMessage(listOf(ContentItem.InputText("post-revert"))))))
            assertEquals(StorageFrontier(epoch = 2L, latestIndex = 1), workerA.currentFrontier())
        }
    }

    test("agent_await_deadlines projection updates directly from in-memory UnstableSnapshot and stays exact across revert and revertIfAt") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.seedRootZero()
            val storage = PostgresAgentStorage(db, AgentId(0))
            storage.initialize(pgSettings("pg-await"))

            assertNull(db.transaction { queryAgentAwaitDeadline(AgentId(0)) })

            val d1 = Instant.parse("2026-12-01T12:00:10Z")
            val d2 = Instant.parse("2026-12-01T12:00:05Z")
            val unarmedAwait = PendingAwait(
                callId = "call-unarmed",
                arguments = AwaitEventArguments(listOf(AwaitEventInput.Timeout(10_000L)), name = "wait"),
                timeoutAt = d2,
                armedForAgentId = null,
            )
            val armedLater = PendingAwait(
                callId = "call-later",
                arguments = AwaitEventArguments(listOf(AwaitEventInput.Timeout(10_000L)), name = "wait"),
                timeoutAt = d1,
                armedForAgentId = AgentId(0),
            )
            val armedEarlier = PendingAwait(
                callId = "call-earlier",
                arguments = AwaitEventArguments(listOf(AwaitEventInput.Timeout(5_000L)), name = "wait"),
                timeoutAt = d2,
                armedForAgentId = AgentId(0),
            )

            // Unarmed await does not populate agent_await_deadlines.
            val unarmedIdx = storage.commit(UnstableSnapshot(listOf(unarmedAwait)))
            assertNull(db.transaction { queryAgentAwaitDeadline(AgentId(0)) })

            // Armed awaits store the earliest armed deadline for AgentId(0).
            val armedIdx = storage.commit(UnstableSnapshot(listOf(armedLater, armedEarlier)))
            assertEquals(
                StoredAgentAwaitDeadline(
                    agentId = AgentId(0),
                    snapshotCommitIndex = armedIdx,
                    callId = "call-earlier",
                    deadline = d2,
                ),
                db.transaction { queryAgentAwaitDeadline(AgentId(0)) },
            )

            // Clearing pending awaits deletes the deadline row.
            val clearedIdx = storage.commit(UnstableSnapshot(emptyList()))
            assertNull(db.transaction { queryAgentAwaitDeadline(AgentId(0)) })

            // Reverting past clearedIdx re-exposes the armed deadline at armedIdx.
            storage.revert(clearedIdx)
            assertEquals(
                StoredAgentAwaitDeadline(
                    agentId = AgentId(0),
                    snapshotCommitIndex = armedIdx,
                    callId = "call-earlier",
                    deadline = d2,
                ),
                db.transaction { queryAgentAwaitDeadline(AgentId(0)) },
            )

            // revertIfAt past armedIdx restores the unarmed snapshot and removes the deadline row.
            val epoch = storage.cacheNonce()
            storage.revertIfAt(epoch, armedIdx)
            assertEquals(unarmedIdx, storage.latestIndex())
            assertNull(db.transaction { queryAgentAwaitDeadline(AgentId(0)) })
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
}
