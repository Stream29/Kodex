package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SteerSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrAfter
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSteerAt
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private fun PostgresDatabase.seedRootZero() {
    withConnection { conn ->
        conn.execute("INSERT INTO agents(agent_id, root_agent_id) VALUES (0, 0)")
        conn.execute("INSERT INTO session_catalog_view(root_agent_id) VALUES (0)")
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
    test("subagent creation and completion stay on the direct parent's correct timelines") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val spawn = StableSubagentCreatedEvent(AgentId(92))
            val completion = StableSubagentCompletedEvent(AgentId(92))
            db.withConnection { conn ->
                conn.execute(
                    """
                    INSERT INTO agents(agent_id, root_agent_id, parent_agent_id)
                    VALUES (90, 90, NULL), (91, 90, 90), (92, 90, 91), (12, 12, NULL)
                    """.trimIndent(),
                )
                conn.execute("INSERT INTO session_catalog_view(root_agent_id) VALUES (12), (90)")
            }
            val directParent = PostgresAgentStorage(db, AgentId(91))
            assertEquals(0, directParent.commit(spawn))
            val oldPayload = """{"type":"event_subagent_completed","child_agent_id":92}"""
            db.withConnection { conn ->
                conn.execute(
                    """
                    INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json)
                    VALUES (91, 1, 'event_subagent_completed', '2026-11-19T00:00:00Z', ?),
                           (91, 2, 'steer_snapshot', '2026-11-19T00:00:00Z', ?)
                    """.trimIndent(),
                    listOf(oldPayload, "[$oldPayload]"),
                )
            }
            val parent = PostgresAgentStorage(db, AgentId(91))
            assertEquals(spawn, parent.getCommitExact(0, AgentCommitType.IndexTypes)?.commit)
            assertEquals(completion, parent.getCommitExact(1, AgentCommitType.IndexTypes)?.commit)
            assertNull(parent.getCommitExact(1, AgentCommitType.WorkTypes))
            assertEquals(listOf(completion), parent.getSteerAt(2))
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
                val nonce = db.withConnection {
                    (it.query("SELECT cache_nonce FROM agents WHERE agent_id = 0").single()[0] as Number).toLong()
                }
                seen += Triple(store.latestIndexFlow.value, types == null, nonce)
            })
            assertEquals(1L, store.cacheNonce())
            assertEquals(-1, store.latestIndexFlow.value)
            store.commit(SteerSnapshot(listOf(StableUserMessage(listOf(ContentItem.InputText("queued"))))))
            store.commit(SteerSnapshot(emptyList()))
            assertEquals(1L, store.cacheNonce())

            store.revert(2) // Clears the older non-empty steer snapshot without deleting a row.
            assertEquals(2L, store.cacheNonce.value)
            assertEquals(1, store.latestIndexFlow.value)
            assertTrue(store.getSteerAt(0).isEmpty())
            store.revert(2) // Both remaining snapshots are already empty.
            assertEquals(2L, observer.cacheNonce())
            assertEquals(1L, observer.cacheNonce.value)
            observer.refreshObservableState()
            assertEquals(2L, observer.cacheNonce.value)
            assertEquals(1, observer.latestIndexFlow.value)

            store.revert(1)
            assertEquals(3L, store.cacheNonce())
            assertEquals(0, store.latestIndexFlow.value)
            assertEquals(
                listOf(Triple(0, false, 1L), Triple(1, false, 1L), Triple(1, true, 2L), Triple(0, true, 3L)),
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
            db.withConnection { it.execute("UPDATE agents SET cache_nonce = ? WHERE agent_id = 0", listOf(Long.MAX_VALUE)) }
            var callbacks = 0
            val store = PostgresAgentStorage(db, AgentId(0), onHistoryChanged = { callbacks++ })
            store.commit(SteerSnapshot(emptyList()))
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
                KodexAgentSettings(model = OpenAiModelId("a")),
                KodexAgentSettings(model = OpenAiModelId("b")),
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

            storage.commit(LlmRequestMeta.Legacy(1))
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("u"))))
            storage.commit(LlmRequestMeta.Initialization(2))
            storage.commit(StableAssistantMessage(listOf(ContentItem.OutputText("c")), phase = MessagePhase.Commentary))
            storage.commit(LlmRequestMeta.Compaction(3))
            storage.commit(StableAssistantMessage(listOf(ContentItem.OutputText("f")), phase = MessagePhase.FinalAnswer))
            storage.commit(LlmRequestMeta.Response(4, elapsedNanoseconds = 1_000_000L, outputTokens = 1))
            storage.commit(StableAssistantMessage(listOf(ContentItem.OutputText("n")), phase = null))

            val rows = db.withConnection {
                it.query("SELECT commit_index, type FROM agent_commits WHERE agent_id = 0 ORDER BY commit_index, type")
            }
            assertEquals(
                listOf(
                    listOf(0, "llm_request_meta_legacy"),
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
            db.withConnection { conn ->
                conn.execute(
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
                conn.execute("CREATE TRIGGER reject_init BEFORE INSERT ON agent_commits FOR EACH ROW EXECUTE FUNCTION reject_init_fn()")
            }
            assertFailsWith<PostgresFailure> {
                storage.initialize(KodexAgentSettings(model = OpenAiModelId("test")))
            }
            assertEquals(-1, storage.latestIndex())
            assertTrue(db.withConnection { it.query("SELECT * FROM agent_commits WHERE agent_id = 0") }.isEmpty())

            db.withConnection { it.execute("DROP TRIGGER reject_init ON agent_commits") }
            storage.initialize(KodexAgentSettings(model = OpenAiModelId("test")))
            assertEquals(0, storage.latestIndex())

            db.withConnection { conn ->
                conn.execute(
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
                conn.execute("CREATE TRIGGER reject_revert BEFORE DELETE ON agent_commits FOR EACH ROW EXECUTE FUNCTION reject_revert_fn()")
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
            val settings = KodexAgentSettings(model = OpenAiModelId("test"))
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
                db.withConnection { conn ->
                    conn.query("SELECT pg_terminate_backend(pg_backend_pid())")
                }
            }

            // HikariCP must discard the broken connection and complete subsequent reads and writes cleanly.
            assertEquals(1, storage.commit(StableUserMessage(listOf(ContentItem.InputText("after-drop")))))
            assertEquals(1, storage.latestIndex())
            assertEquals(2, storage.countCommitsIn(0..10, AgentCommitType.IndexTypes))
        }
    }
}
