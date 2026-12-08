package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import io.github.stream29.kodex.acp.contract.AcpAskUserSource
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Timestamp
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class AcpCatalogReadTest {
    private val ask = AcpAskUserEntry(
        1, AcpAskUserArgs(listOf(AcpAskUserQuestion("choice", "Choice", "Continue?"))),
        source = AcpAskUserSource.KodexAsk, createdAt = Instant.fromEpochMilliseconds(0),
    )

    @Test
    fun emptyDirectoryExecutesOneSqlAndNeverReadsRedis() = runTest {
        val fixture = Fixture(emptyList(), this)
        fixture.service.use { service ->
            assertEquals(emptyList(), service.listSessions("Online"))
            assertEquals(mapOf(1 to "online"), fixture.jdbc.executed.single().parameters)
            assertTrue("cfg.environment_id = ?" in fixture.jdbc.executed.single().sql)
        }
        assertEquals(0, fixture.hotBatches.size)
        fixture.assertNoPointReads()
    }

    @Test
    fun nonemptyDirectoryWithNoTailCandidatesExecutesOnlyOneSql() = runTest {
        val fixture = Fixture(listOf(Row(1, latestSeq = -1)), this)
        fixture.service.use { service ->
            val row = service.listSessions().single()
            assertEquals(-1, row.latestSeq)
            assertTrue(row.online)
            assertEquals("online-client", row.clientConfigId)
            assertEquals("online client", row.clientName)
        }
        assertEquals(1, fixture.jdbc.executed.size)
        assertEquals(listOf(listOf(AcpSessionId(1))), fixture.hotBatches)
        fixture.assertNoPointReads()
    }

    @Test
    fun unifiedCatalogReadsHotAndDurableFactsInBatchesWithoutPointReads() = runTest {
        val interrupted = Row(1, latestSeq = 5, boundary = "user_message")
        val archived = Row(2, latestSeq = 5, boundary = "user_message", archived = true)
        val waiting = Row(3, latestSeq = 5, boundary = "user_message", pending = true)
        val stopped = Row(4, latestSeq = 5, boundary = "stopped")
        val queued = Row(5, latestSeq = -1)
        val continuation = Row(6, latestSeq = 5, continuation = true)
        val rows = listOf(interrupted, archived, waiting, stopped, queued, continuation)
        val fixture = Fixture(rows, this, expectDirectory = false)
        for (row in listOf(queued, waiting)) {
            fixture.backing.enqueueControl(row.id, AcpControl.Prompt("queued", listOf(AcpPromptPart.Text("next")), 0))
        }
        fixture.service.use { service ->
            val facts = service.readCatalogFacts(rows.associate { it.id to it.archived })
            assertEquals(setOf(interrupted.id, queued.id, continuation.id), facts.filterValues { it.awaitingRecovery }.keys)
            assertEquals(mapOf(waiting.id to ask), facts.mapNotNull { (id, facts) ->
                facts.pendingAsk?.let { id to it }
            }.toMap())
            assertEquals(AcpSessionStateValue.Stopped, facts.getValue(stopped.id).state)
        }
        assertEquals(listOf(rows.map { it.id }), fixture.hotBatches)
        assertTrue("ask_user_snapshot" in fixture.jdbc.executed.single().sql)
        fixture.assertNoPointReads()
    }

    @Test
    fun catalogExecutesOneDirectorySqlAndExactlyOneSqlForEachNonemptyTailBatch() = runTest {
        val candidates = (1..AcpCatalogTailBatchSize + 1).map { Row(it, latestSeq = it * 2) }
        val empty = Row(candidates.size + 1, latestSeq = -1)
        val attached = Row(candidates.size + 2, latestSeq = 7)
        val offline = Row(candidates.size + 3, environmentId = "offline", latestSeq = 3)
        val rows = (candidates + listOf(empty, attached, offline)).reversed()
        val fixture = Fixture(rows, this)
        fixture.backing.commitState(attached.id, AcpHotSnapshot(state = AcpSessionStateValue.Idle, latestSeq = 99))
        fixture.backing.commitState(candidates.first().id, AcpHotSnapshot(latestSeq = 99))
        val queued = QueuedAcpPrompt("queued", listOf(AcpPromptPart.Text("next")), 0)
        fixture.backing.enqueueScheduleControl(candidates.last().id, "catalog-queue", AcpControl.SchedulePrompt(
            queued.messageId, "catalog-queue", 1L, queued.parts, queued.submittedAtEpochMs,
        ))

        fixture.service.use { service ->
            val summaries = service.listSessions()
            assertEquals(rows.map { it.id }, summaries.map { it.sessionId })
            assertEquals(rows.map { it.latestSeq }, summaries.map { it.latestSeq })
            val byId = summaries.associateBy { it.sessionId }
            assertEquals(AcpSessionStateValue.AwaitingAnswer, byId.getValue(attached.id).state)
            assertEquals(AcpSessionStateValue.AwaitingAnswer, byId.getValue(offline.id).state)
            assertEquals(AcpSessionStateValue.Detached(), byId.getValue(empty.id).state)
            assertEquals(1, byId.getValue(candidates.last().id).pendingInputCount)
            assertEquals(listOf(queued), byId.getValue(candidates.last().id).pendingInputs)
            for (id in listOf(attached.id, offline.id, candidates.last().id)) assertEquals(ask, byId.getValue(id).pendingAsk)
            assertEquals(
                AcpSessionStateValue.AwaitingAnswer,
                byId.getValue(candidates.last().id).state,
            )
        }

        assertEquals(listOf(rows.map { it.id }), fixture.hotBatches)
        val executed = fixture.jdbc.executed
        assertEquals(3, executed.size)
        assertTrue(executed.first().sql.contains("LEFT JOIN LATERAL"))
        assertTrue(executed.first().sql.contains("JOIN acp_client_configs"))
        assertTrue(executed.first().sql.contains("ORDER BY c.commit_index DESC"))
        assertFalse(executed.any { it.sql.contains("MAX(commit_index)", ignoreCase = true) })
        assertTrue(executed.drop(1).all { "ask_user_snapshot" in it.sql && "LIMIT 1" in it.sql })
        val expectedBounds = rows.filter { it.latestSeq >= 0 }.chunked(AcpCatalogTailBatchSize).map { batch ->
            batch.flatMap { listOf(it.id.value, it.latestSeq) }
        }
        assertEquals(expectedBounds, executed.drop(1).map { it.parameters.toSortedMap().values.toList() })
        fixture.assertNoPointReads()
    }

    private data class Row(
        val number: Int,
        val environmentId: String = "online",
        val latestSeq: Int,
        val boundary: String? = null,
        val archived: Boolean = false,
        val pending: Boolean = false,
        val continuation: Boolean = false,
    ) {
        val id get() = AcpSessionId(number)
    }

    private inner class Fixture(rows: List<Row>, scope: TestScope, private val expectDirectory: Boolean = true) {
        val jdbc = CatalogJdbcStub(rows)
        val backing = InMemoryAcpHotStateBacking()
        val hotBatches = mutableListOf<List<AcpSessionId>>()
        private val pointReads = mutableListOf<String>()
        private var environmentSnapshots = 0

        private fun unexpectedRead(method: String): Nothing {
            pointReads += method
            error("Unexpected P04 read: $method")
        }

        val service = AcpSessionService(
            scope,
            object : AcpStore by PostgresAcpStore(jdbc.dataSource) {
                override suspend fun latestSeq(sessionId: AcpSessionId): Int = unexpectedRead("latestSeq")
                override suspend fun getSession(sessionId: AcpSessionId): StoredAcpSession? = unexpectedRead("getSession")
                override suspend fun deriveTailAwaitingAnswer(sessionId: AcpSessionId): AcpAskUserEntry? =
                    unexpectedRead("deriveTailAwaitingAnswer")
            },
            object : AcpHotStateBacking by backing {
                override suspend fun getSnapshot(sessionId: AcpSessionId): AcpHotSnapshot? = unexpectedRead("getSnapshot")
                override suspend fun readCatalogHotStates(sessionIds: List<AcpSessionId>): Map<AcpSessionId, AcpCatalogHotState> {
                    assertEquals(0, jdbc.openConnections, "PG connection held across Redis read")
                    assertEquals(if (expectDirectory) 1 else 0, jdbc.executed.size, "Tails must be queried after Redis")
                    hotBatches += sessionIds
                    return backing.readCatalogHotStates(sessionIds)
                }
            },
            object : AcpEnvironmentBridgeProvider {
                override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> {
                    environmentSnapshots++
                    return listOf(
                        AcpEnvironmentDescriptor("online", "Online", online = true, agyAcp = true),
                        AcpEnvironmentDescriptor("offline", "Offline", online = false, agyAcp = true),
                    )
                }
                override fun resolveEnvironmentByName(name: String): Nothing = unexpectedRead("resolveEnvironmentByName")
                override fun resolveEnvironmentById(environmentId: String): Nothing = unexpectedRead("resolveEnvironmentById")
                override suspend fun openTransport(environmentId: String, command: String, args: List<String>, sessionId: AcpSessionId?): Nothing =
                    unexpectedRead("openTransport")
            },
            enableWatchdog = false,
        )

        fun assertNoPointReads() {
            assertEquals(emptyList(), pointReads)
            assertEquals(if (expectDirectory) 1 else 0, environmentSnapshots)
            assertEquals(0, jdbc.openConnections)
        }
    }

    private inner class CatalogJdbcStub(private val rows: List<Row>) {
        val executed = mutableListOf<Query>()
        var openConnections = 0
            private set
        val dataSource = stub<DataSource> { method, _ ->
            check(method == "getConnection")
            openConnections++
            stub<Connection> { connectionMethod, args ->
                when (connectionMethod) {
                    "prepareStatement" -> prepare(args.single() as String)
                    "close" -> { openConnections--; null }
                    else -> error(connectionMethod)
                }
            }
        }

        private fun prepare(sql: String): PreparedStatement {
            val parameters = mutableMapOf<Int, Any?>()
            return stub<PreparedStatement> { method, args ->
                when (method) {
                    "setInt", "setString" -> { parameters[args[0] as Int] = args[1]; null }
                    "executeQuery" -> {
                        executed += Query(sql, parameters.toMap())
                        when {
                            "JOIN acp_client_configs" in sql -> result(rows.map { row ->
                                mapOf(
                                    "acp_session_id" to row.number,
                                    "environment_id" to row.environmentId,
                                    "external_session_id" to "test-${row.number}",
                                    "cwd" to "/fixture",
                                    "title" to "fixture",
                                    "manually_renamed" to false,
                                    "archived" to row.archived,
                                    "last_config_json" to "[]",
                                    "created_at" to Timestamp(0),
                                    "updated_at" to Timestamp(0),
                                    "client_config_id" to "${row.environmentId}-client",
                                    "client_name" to "${row.environmentId} client",
                                    "command" to "fixture-acp",
                                    "args_json" to "[]",
                                    "latest_seq" to row.latestSeq,
                                )
                            })
                            "ask_user_snapshot" in sql -> result(askRecord(parameters))
                            else -> error("Unexpected P04 SQL: $sql")
                        }
                    }
                    "close" -> null
                    else -> error(method)
                }
            }
        }

        private fun askRecord(parameters: Map<Int, Any?>): List<Map<Any, Any?>> {
            val ids = setOf(AcpCatalogTailBatchSize + 1, AcpCatalogTailBatchSize + 3, AcpCatalogTailBatchSize + 4)
            val snapshot = AcpContractJson.encodeToString(AcpAskLedger.serializer(), AcpAskLedger(listOf(ask)))
            return parameters.toSortedMap().values.chunked(2).map { (id, _) ->
                val row = rows.single { it.number == id }
                mapOf(
                    1 to id, 2 to snapshot.takeIf { id in ids || row.pending },
                    3 to row.latestSeq, 4 to row.boundary, 5 to Timestamp(0), 6 to "{}", 7 to row.continuation,
                )
            }
        }

        private fun result(rows: List<Map<Any, Any?>>): ResultSet {
            var index = -1
            return stub<ResultSet> { method, args ->
                when (method) {
                    "next" -> ++index < rows.size
                    "close" -> null
                    "getInt", "getString", "getBoolean", "getTimestamp" -> rows[index][args.single()]
                    else -> error(method)
                }
            }
        }
    }

    private data class Query(val sql: String, val parameters: Map<Int, Any?>)
}

private inline fun <reified T> stub(crossinline call: (String, Array<out Any?>) -> Any?): T =
    T::class.java.cast(Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
        call(method.name, args.orEmpty())
    })
