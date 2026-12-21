package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.contract.SessionCatalogSummary
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.cli.server.core.CliCoreBackend
import io.github.stream29.kodex.cli.server.core.CliEngine
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val hasErrorPgDatabase = System.getenv("KODEX_TEST_PG_DATABASE")
private val expectedCliRowKeys = setOf(
    "root_agent_id", "name", "lifecycle", "has_error",
    "running", "is_active", "created_at", "updated_at",
)

private fun PostgresKodexSessionRepository.sessionListCli(): CliEngine {
    val sessions = this
    return object : CliCoreBackend by unusedPorts {
        override suspend fun listSessionSummaries(includeArchived: Boolean): List<SessionCatalogSummary> =
            sessions.listSessionSummaries(includeArchived)
    }.engine()
}

private suspend fun CliEngine.runSessionListJson(includeArchived: Boolean = false): JsonObject {
    val body = if (includeArchived) {
        runCliText("session", "list", "--include-archived")
    } else {
        runCliText("session", "list")
    }
    val envelope = Json.parseToJsonElement(body).jsonObject
    assertEquals(JsonPrimitive(true), envelope["ok"])
    return envelope.getValue("result").jsonObject
}

private fun assertCliRowsMatchSummaries(cli: JsonObject, expected: List<SessionCatalogSummary>) {
    val rows = cli.getValue("sessions").jsonArray.map { it.jsonObject }
    assertEquals(expected.size, rows.size)
    rows.zip(expected).forEach { (row, summary) ->
        assertEquals(expectedCliRowKeys, row.keys)
        assertEquals(summary.rootAgentId.value, row.getValue("root_agent_id").jsonPrimitive.int)
        assertEquals(summary.name?.let(::JsonPrimitive) ?: JsonNull, row["name"])
        assertEquals(summary.hasError, row.getValue("has_error").jsonPrimitive.boolean)
        assertEquals(summary.running, row.getValue("running").jsonPrimitive.boolean)
        assertFalse(row.getValue("is_active").jsonPrimitive.boolean)
        assertEquals(summary.createdAt?.toString()?.let(::JsonPrimitive) ?: JsonNull, row["created_at"])
        assertEquals(summary.updatedAt?.toString()?.let(::JsonPrimitive) ?: JsonNull, row["updated_at"])
        val lifecycle = row.getValue("lifecycle").jsonObject
        when (val expectedLifecycle = summary.lifecycle) {
            SessionLifecycle.Active -> assertEquals(JsonPrimitive("active"), lifecycle["type"])
            SessionLifecycle.Scheduled -> assertEquals(JsonPrimitive("scheduled"), lifecycle["type"])
            is SessionLifecycle.Archived -> {
                assertEquals(JsonPrimitive("archived"), lifecycle["type"])
                assertEquals(JsonPrimitive(expectedLifecycle.at.toString()), lifecycle["at"])
            }
        }
    }
}

private suspend fun PostgresAgentStorage.appendCommits(
    commits: List<AgentCommit>,
    timestamp: Instant,
): Long {
    val (_, frontier) = beginTurn()
    val index = commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits, timestamp)
    assertTrue(stopTurn(frontier.turnClock))
    return index
}

private fun ordinaryPendingTool(id: String, summary: String? = null): PendingAcpToolCall =
    PendingAcpToolCall(toolCallId = id, title = "tool-$id", summary = summary)

private fun pureAwaitRecord(callId: String, anchor: Instant): PendingAwait =
    PendingAwait(
        callId = callId,
        arguments = AwaitEventArguments(message = "wait-$callId", timeoutSeconds = 60L),
        timeoutAt = anchor + 60.seconds,
    )

private fun terminalAwaitRecord(callId: String, agentId: AgentId, anchor: Instant): PendingSpawnTerminalAwait =
    PendingSpawnTerminalAwait(
        callId = callId,
        arguments = SpawnTerminalArguments(cmd = "echo ok", name = "term-$callId", timeout = 60L),
        terminalId = EnvironmentTerminalRef.forAgent(agentId.value, 1L),
        startedAt = anchor,
        timeoutAt = anchor + 60.seconds,
    )

private fun completedToolCommit(callId: String): StableFallbackJsonTool =
    StableFallbackJsonTool(
        callId = callId,
        name = "tool_$callId",
        arguments = JsonObject(emptyMap()),
        result = JsonPrimitive("ok"),
        success = true,
    )

private suspend fun assertThreeWaySummaryEquivalence(
    sessions: PostgresKodexSessionRepository,
    cli: CliEngine,
    includeArchived: Boolean,
) {
    val summaries = sessions.listSessionSummaries(includeArchived)
    val entries = sessions.listEntries(includeArchived)
    val cliResult = cli.runSessionListJson(includeArchived)

    assertEquals(entries.map { it.rootAgentId }, summaries.map { it.rootAgentId })
    for ((summary, entry) in summaries.zip(entries)) {
        val state = checkNotNull(sessions.readAgentState(summary.rootAgentId))
        val expectedHasError = state is AgentState.Completed.Failure
        assertEquals(entry.name, summary.name)
        assertEquals(entry.lifecycle, summary.lifecycle)
        assertEquals(entry.running, summary.running)
        assertEquals(entry.createdAt, summary.createdAt)
        assertEquals(entry.lastActivityAt, summary.updatedAt)
        assertEquals(entry.hasError, summary.hasError, "summary vs listEntries mismatch for ${summary.rootAgentId}")
        assertEquals(expectedHasError, summary.hasError, "summary vs readAgentState mismatch for ${summary.rootAgentId}")
    }
    assertCliRowsMatchSummaries(cliResult, summaries)
}

/**
 * Transparent PostgreSQL wire protocol v3 loopback observer.
 * Captures every executed SQL statement (both Simple Query `'Q'` and Extended Query `'P'`/`'B'`/`'E'`),
 * including raw JDBC `prepareStatement` calls that bypass Exposed's `SqlLogger`.
 */
private class PostgresWireQueryObserver(
    private val upstreamHost: String,
    private val upstreamPort: Int,
) : AutoCloseable {
    private val serverSocket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val openSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val closed = AtomicBoolean(false)
    private val recording = AtomicBoolean(false)
    private val executedSql = ConcurrentLinkedQueue<String>()

    val port: Int get() = serverSocket.localPort

    init {
        executor.execute {
            while (!closed.get()) {
                val client = try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
                executor.execute { proxyConnection(client) }
            }
        }
    }

    suspend fun <T> capture(block: suspend () -> T): Pair<List<String>, T> {
        executedSql.clear()
        recording.set(true)
        return try {
            val result = block()
            executedSql.toList() to result
        } finally {
            recording.set(false)
        }
    }

    private fun proxyConnection(client: Socket) {
        val server = try {
            Socket(upstreamHost, upstreamPort)
        } catch (_: IOException) {
            runCatching { client.close() }
            return
        }
        client.tcpNoDelay = true
        server.tcpNoDelay = true
        openSockets += client
        openSockets += server
        val reverse = executor.submit {
            try {
                val input = server.getInputStream()
                val output = client.getOutputStream()
                val buf = ByteArray(16_384)
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    output.write(buf, 0, read)
                    output.flush()
                }
            } catch (_: IOException) {
                // Connection closed by either side.
            } finally {
                runCatching { client.shutdownOutput() }
            }
        }
        try {
            forwardClientToServer(client, server)
        } catch (_: IOException) {
            // Connection closed by either side.
        } finally {
            runCatching { server.shutdownOutput() }
            runCatching { reverse.get() }
            openSockets.remove(client)
            openSockets.remove(server)
            runCatching { client.close() }
            runCatching { server.close() }
        }
    }

    private fun forwardClientToServer(client: Socket, server: Socket) {
        val clientIn = DataInputStream(BufferedInputStream(client.getInputStream()))
        val serverOut = DataOutputStream(BufferedOutputStream(server.getOutputStream()))

        // Startup phase: forward SSLRequest / GSSENCRequest negotiation until PG v3.0 StartupMessage.
        while (true) {
            val len = try {
                clientIn.readInt()
            } catch (_: EOFException) {
                return
            }
            require(len >= 8) { "Unexpected PostgreSQL startup packet length: $len" }
            val payload = ByteArray(len - 4)
            clientIn.readFully(payload)
            serverOut.writeInt(len)
            serverOut.write(payload)
            serverOut.flush()
            val code = ByteBuffer.wrap(payload, 0, 4).int
            if (code == 196608) break // Protocol 3.0 StartupMessage
            if (code == 80877102) return // CancelRequest (single packet)
        }

        val preparedStatements = HashMap<String, String>()
        val boundPortals = HashMap<String, String>()
        while (true) {
            val tag = clientIn.read()
            if (tag < 0) return
            val len = clientIn.readInt()
            require(len >= 4) { "Unexpected PostgreSQL v3 message length: $len" }
            val payload = ByteArray(len - 4)
            clientIn.readFully(payload)
            when (tag.toChar()) {
                'Q' -> {
                    val sql = readCString(payload, 0).first
                    if (recording.get()) executedSql += sql
                }
                'P' -> {
                    val (stmtName, nextOffset) = readCString(payload, 0)
                    val (sql, _) = readCString(payload, nextOffset)
                    preparedStatements[stmtName] = sql
                }
                'B' -> {
                    val (portalName, nextOffset) = readCString(payload, 0)
                    val (stmtName, _) = readCString(payload, nextOffset)
                    preparedStatements[stmtName]?.let { boundPortals[portalName] = it }
                }
                'E' -> {
                    val (portalName, _) = readCString(payload, 0)
                    if (recording.get()) {
                        executedSql += boundPortals[portalName] ?: "<unbound-portal:$portalName>"
                    }
                }
                'C' -> {
                    if (payload.isNotEmpty()) {
                        val kind = payload[0].toInt().toChar()
                        val (name, _) = readCString(payload, 1)
                        if (kind == 'S') preparedStatements.remove(name)
                        else if (kind == 'P') boundPortals.remove(name)
                    }
                }
            }
            serverOut.write(tag)
            serverOut.writeInt(len)
            serverOut.write(payload)
            serverOut.flush()
            if (tag.toChar() == 'X') return
        }
    }

    private fun readCString(bytes: ByteArray, start: Int): Pair<String, Int> {
        var end = start
        while (end < bytes.size && bytes[end] != 0.toByte()) end++
        return String(bytes, start, end - start, Charsets.UTF_8) to (end + 1)
    }

    override fun close() {
        closed.set(true)
        runCatching { serverSocket.close() }
        openSockets.forEach { runCatching { it.close() } }
        openSockets.clear()
        executor.close()
    }
}

private fun isTransactionControlSql(sql: String): Boolean {
    val trimmed = sql.trim().uppercase()
    return trimmed == "BEGIN" ||
        trimmed == "COMMIT" ||
        trimmed == "ROLLBACK" ||
        trimmed.startsWith("SET TRANSACTION ") ||
        trimmed.startsWith("DEALLOCATE ")
}

private suspend fun withObservedEmptySessionRepo(
    block: suspend (PostgresWireQueryObserver, PostgresDatabase, PostgresKodexSessionRepository) -> Unit,
) = withContext(Dispatchers.Default) {
    val upstreamHost = System.getenv("KODEX_TEST_PG_HOST") ?: "127.0.0.1"
    val upstreamPort = System.getenv("KODEX_TEST_PG_PORT")?.toInt() ?: 5432
    val schema = "haserr_obs_${UUID.randomUUID().toString().replace("-", "")}"
    val credentials = PostgresCredentials(
        System.getenv("KODEX_TEST_PG_USER") ?: System.getProperty("user.name"),
        System.getenv("KODEX_TEST_PG_PASSWORD").orEmpty(),
    )
    PostgresWireQueryObserver(upstreamHost, upstreamPort).use { observer ->
        val config = PostgresConfig(
            host = "127.0.0.1",
            port = observer.port,
            database = checkNotNull(hasErrorPgDatabase),
            schema = schema,
            sslMode = PostgresSslMode.Disable,
            appPool = PostgresPoolConfig(maximumPoolSize = 1, minimumIdle = 1),
        )
        PostgresDatabase.open(config, credentials).use { db ->
            db.transaction { exec("CREATE SCHEMA $schema") }
            try {
                initializeKodexPostgresSchema(db)
                val provider = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))
                ownedProviderModelCatalog(OfflineModelClient, provider).use { catalog ->
                    InMemoryTurnStore().use { store ->
                        val dependencies = KodexAgentDependencies(
                            OfflineModelClient, catalog, TestAgentContextSettings, turnStore = store,
                        )
                        val sessions = PostgresKodexSessionRepository(db, dependencies)
                        try {
                            // Warm up the pooled connection and Exposed's one-time identifier metadata cache before capture.
                            db.transaction { AgentsTable.select(AgentsTable.agentId).limit(1).toList() }
                            block(observer, db, sessions)
                        } finally {
                            sessions.closeAndJoin()
                        }
                    }
                }
            } finally {
                db.transaction { exec("DROP SCHEMA $schema CASCADE") }
            }
        }
    }
}

val postgresSessionListHasErrorProjectionTest by testSuite(
    testConfig = if (hasErrorPgDatabase == null) TestConfig.disable() else TestConfig,
) {
    test("has_error matches full state projection across all legal commit shapes, pending subtypes, empty pending, Resume, and revert") {
        withAgentTree { db, sessions, root, _ ->
            val cli = sessions.sessionListCli()
            val settings = KodexAgentSettings(
                cwd = AgentCwd("test", "/workspace"),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test"))),
            )
            val base = Instant.fromEpochSeconds(2_000_000_100L)
            var offsetSec = 0L
            fun nextTs(): Instant {
                offsetSec += 1L
                return base + offsetSec.seconds
            }

            suspend fun createInitializedRoot(name: String): Pair<AgentId, PostgresAgentStorage> {
                val id = sessions.create(settings.cwd, settings.runner.providerConfig, name)
                val storage = PostgresAgentStorage.open(db, id)
                storage.commitInitial(storage.currentHead().revertClock, listOf(settings), nextTs())
                return id to storage
            }

            // 1. Empty history (0 commits) -> false.
            val emptyRoot = sessions.create(settings.cwd, settings.runner.providerConfig, "empty-history")

            // 2. Non-error state commits -> false.
            val (successRoot, successStorage) = createInitializedRoot("completed-success")
            successStorage.appendCommits(listOf(Completed.Success), nextTs())

            val (finalMsgRoot, finalMsgStorage) = createInitializedRoot("assistant-final")
            finalMsgStorage.appendCommits(listOf(AssistantMessage.Final(listOf(ContentItem.OutputText("done")))), nextTs())

            val (compactionSummaryRoot, compactionSummaryStorage) = createInitializedRoot("compaction-summary")
            compactionSummaryStorage.appendCommits(listOf(CompactionPoint.Summary("condensed")), nextTs())

            val (compactionNativeRoot, compactionNativeStorage) = createInitializedRoot("compaction-native")
            compactionNativeStorage.appendCommits(listOf(CompactionPoint.Native(encryptedContent = "opaque")), nextTs())

            val (completedToolRoot, completedToolStorage) = createInitializedRoot("completed-tool")
            completedToolStorage.appendCommits(listOf(completedToolCommit("c1")), nextTs())

            val (userMsgRoot, userMsgStorage) = createInitializedRoot("user-message")
            userMsgStorage.appendCommits(listOf(StableUserMessage(listOf(ContentItem.InputText("hello")))), nextTs())

            val (commentaryRoot, commentaryStorage) = createInitializedRoot("assistant-commentary")
            commentaryStorage.appendCommits(listOf(AssistantMessage.Commentary(listOf(ContentItem.OutputText("thinking")))), nextTs())

            // 3. Completed.Failure with no pending -> true.
            val (failureOnlyRoot, failureOnlyStorage) = createInitializedRoot("failure-only")
            failureOnlyStorage.appendCommits(listOf(Completed.Failure("provider error", TurnAbortReason.Failed)), nextTs())

            // 4. Completed.Failure followed by non-empty pending: ordinary tool, mixed tool+await, pure await, terminal await -> false.
            val (failureOrdinaryPendingRoot, failureOrdinaryPendingStorage) = createInitializedRoot("failure-ordinary-pending")
            failureOrdinaryPendingStorage.appendCommits(listOf(Completed.Failure("masked-by-tool")), nextTs())
            failureOrdinaryPendingStorage.appendCommits(listOf(Snapshot.PendingTools(listOf(ordinaryPendingTool("ord-1")))), nextTs())

            val (failureMixedPendingRoot, failureMixedPendingStorage) = createInitializedRoot("failure-mixed-pending")
            val mixedTs = nextTs()
            failureMixedPendingStorage.appendCommits(listOf(Completed.Failure("masked-by-mixed")), mixedTs)
            failureMixedPendingStorage.appendCommits(
                listOf(Snapshot.PendingTools(listOf(ordinaryPendingTool("mix-1"), pureAwaitRecord("mix-await", mixedTs)))),
                nextTs(),
            )

            val (failurePureAwaitRoot, failurePureAwaitStorage) = createInitializedRoot("failure-pure-await")
            val pureAwaitTs = nextTs()
            failurePureAwaitStorage.appendCommits(listOf(Completed.Failure("masked-by-await")), pureAwaitTs)
            failurePureAwaitStorage.appendCommits(
                listOf(Snapshot.PendingTools(listOf(pureAwaitRecord("pure-await", pureAwaitTs)))),
                nextTs(),
            )

            val (failureTermAwaitRoot, failureTermAwaitStorage) = createInitializedRoot("failure-terminal-await")
            val termAwaitTs = nextTs()
            failureTermAwaitStorage.appendCommits(listOf(Completed.Failure("masked-by-term-await")), termAwaitTs)
            failureTermAwaitStorage.appendCommits(
                listOf(Snapshot.PendingTools(listOf(terminalAwaitRecord("term-await", failureTermAwaitRoot, termAwaitTs)))),
                nextTs(),
            )

            // 5. Empty Snapshot.PendingTools(emptyList()) after pending with no new state commit -> true re-emerges.
            val (reemergedFailureRoot, reemergedFailureStorage) = createInitializedRoot("failure-reemerged")
            reemergedFailureStorage.appendCommits(listOf(Completed.Failure("re-emerged")), nextTs())
            reemergedFailureStorage.appendCommits(listOf(Snapshot.PendingTools(listOf(ordinaryPendingTool("temp-1")))), nextTs())
            reemergedFailureStorage.appendCommits(listOf(Snapshot.PendingTools(emptyList())), nextTs())

            // 6. Completed.Failure followed by Resume -> false.
            val (failureResumedRoot, failureResumedStorage) = createInitializedRoot("failure-resumed")
            failureResumedStorage.appendCommits(listOf(Completed.Failure("before-resume")), nextTs())
            failureResumedStorage.appendCommits(listOf(Resume(ResumeReason.UserRequest)), nextTs())

            // 7. Completed.Failure followed by transparent CompactionPoint.Handoff -> still true.
            val (failureHandoffRoot, failureHandoffStorage) = createInitializedRoot("failure-transparent-handoff")
            val failHandoffIdx = failureHandoffStorage.appendCommits(listOf(Completed.Failure("before-handoff")), nextTs())
            failureHandoffStorage.appendCommits(listOf(CompactionPoint.Handoff(failHandoffIdx, 0)), nextTs())

            val expectedHasErrorByRoot = mapOf(
                root to false,
                emptyRoot to false,
                successRoot to false,
                finalMsgRoot to false,
                compactionSummaryRoot to false,
                compactionNativeRoot to false,
                completedToolRoot to false,
                userMsgRoot to false,
                commentaryRoot to false,
                failureOnlyRoot to true,
                failureOrdinaryPendingRoot to false,
                failureMixedPendingRoot to false,
                failurePureAwaitRoot to false,
                failureTermAwaitRoot to false,
                reemergedFailureRoot to true,
                failureResumedRoot to false,
                failureHandoffRoot to true,
            )

            assertThreeWaySummaryEquivalence(sessions, cli, includeArchived = false)
            assertThreeWaySummaryEquivalence(sessions, cli, includeArchived = true)
            val summariesById = sessions.listSessionSummaries(includeArchived = false).associateBy { it.rootAgentId }
            assertEquals(expectedHasErrorByRoot.keys, summariesById.keys)
            for ((agentId, expectedHasError) in expectedHasErrorByRoot) {
                assertEquals(expectedHasError, summariesById.getValue(agentId).hasError, "Unexpected hasError for $agentId")
            }

            // Explicit AgentState phase sanity checks for each pending / terminal subtype.
            assertIs<AgentState.Empty>(sessions.readAgentState(emptyRoot))
            assertIs<AgentState.Completed.Success>(sessions.readAgentState(successRoot))
            assertIs<AgentState.Completed.Success>(sessions.readAgentState(finalMsgRoot))
            assertIs<AgentState.Completed.Success>(sessions.readAgentState(compactionSummaryRoot))
            assertIs<AgentState.Completed.Success>(sessions.readAgentState(compactionNativeRoot))
            assertIs<AgentState.ToolCompleted>(sessions.readAgentState(completedToolRoot))
            assertIs<AgentState.UserMessage>(sessions.readAgentState(userMsgRoot))
            assertIs<AgentState.AssistantCommentary>(sessions.readAgentState(commentaryRoot))
            assertIs<AgentState.Completed.Failure>(sessions.readAgentState(failureOnlyRoot))
            assertIs<AgentState.ToolPending>(sessions.readAgentState(failureOrdinaryPendingRoot))
            assertIs<AgentState.ToolPending>(sessions.readAgentState(failureMixedPendingRoot))
            assertIs<AgentState.AwaitPending>(sessions.readAgentState(failurePureAwaitRoot))
            assertIs<AgentState.AwaitPending>(sessions.readAgentState(failureTermAwaitRoot))
            assertIs<AgentState.Completed.Failure>(sessions.readAgentState(reemergedFailureRoot))
            assertIs<AgentState.Resuming>(sessions.readAgentState(failureResumedRoot))
            assertIs<AgentState.Completed.Failure>(sessions.readAgentState(failureHandoffRoot))

            // 8. Step-by-step lifecycle & revert transitions on one root.
            val (transitionRoot, transitionStorage) = createInitializedRoot("transition-and-revert")
            suspend fun assertTransitionState(expectedHasError: Boolean) {
                assertThreeWaySummaryEquivalence(sessions, cli, includeArchived = false)
                val summary = sessions.listSessionSummaries(includeArchived = false).single { it.rootAgentId == transitionRoot }
                assertEquals(expectedHasError, summary.hasError)
            }

            val beforeFailIdx = transitionStorage.appendCommits(
                listOf(StableUserMessage(listOf(ContentItem.InputText("step 1")))),
                nextTs(),
            )
            assertTransitionState(expectedHasError = false)

            val failIdx = transitionStorage.appendCommits(
                listOf(Completed.Failure("transient failure", TurnAbortReason.Failed)),
                nextTs(),
            )
            assertTransitionState(expectedHasError = true)

            val stepTs = nextTs()
            transitionStorage.appendCommits(listOf(Snapshot.PendingTools(listOf(ordinaryPendingTool("t-1")))), stepTs)
            assertTransitionState(expectedHasError = false)

            transitionStorage.appendCommits(
                listOf(Snapshot.PendingTools(listOf(ordinaryPendingTool("t-1"), pureAwaitRecord("t-await", stepTs)))),
                nextTs(),
            )
            assertTransitionState(expectedHasError = false)

            transitionStorage.appendCommits(listOf(Snapshot.PendingTools(listOf(pureAwaitRecord("t-await", stepTs)))), nextTs())
            assertTransitionState(expectedHasError = false)

            transitionStorage.appendCommits(listOf(Snapshot.PendingTools(emptyList())), nextTs())
            assertTransitionState(expectedHasError = true)

            transitionStorage.appendCommits(listOf(Resume(ResumeReason.Recovery)), nextTs())
            assertTransitionState(expectedHasError = false)

            // Revert back TO the failure commit (resume = false) -> has_error becomes true again.
            val revertToFailTurn = transitionStorage.beginTurn().second
            val atFailHead = transitionStorage.revertTo(
                revertToFailTurn.revertClock,
                revertToFailTurn.turnClock,
                failIdx,
                resume = false,
            )
            assertTrue(transitionStorage.stopTurn(revertToFailTurn.turnClock))
            assertEquals(failIdx, atFailHead.headIndex)
            assertIs<AgentState.Completed.Failure>(sessions.readAgentState(transitionRoot))
            assertTransitionState(expectedHasError = true)

            // Revert back BEFORE the failure commit (resume = false) -> has_error becomes false again.
            val revertBeforeFailTurn = transitionStorage.beginTurn().second
            transitionStorage.revertTo(
                revertBeforeFailTurn.revertClock,
                revertBeforeFailTurn.turnClock,
                beforeFailIdx,
                resume = false,
            )
            assertTrue(transitionStorage.stopTurn(revertBeforeFailTurn.turnClock))
            assertIs<AgentState.Completed.Success>(sessions.readAgentState(transitionRoot))
            assertTransitionState(expectedHasError = false)

            // Revert a failed root all the way to 0L -> Empty and has_error = false.
            val zeroRevertTurn = failureOnlyStorage.beginTurn().second
            val zeroHead = failureOnlyStorage.revertTo(
                zeroRevertTurn.revertClock,
                zeroRevertTurn.turnClock,
                0L,
                resume = false,
            )
            assertTrue(failureOnlyStorage.stopTurn(zeroRevertTurn.turnClock))
            assertEquals(0L, zeroHead.headIndex)
            assertIs<AgentState.Empty>(sessions.readAgentState(failureOnlyRoot))
            assertThreeWaySummaryEquivalence(sessions, cli, includeArchived = false)
            assertFalse(sessions.listSessionSummaries(includeArchived = false).single { it.rootAgentId == failureOnlyRoot }.hasError)
        }
    }

    test("large legal payloads return accurate has_error and summaries avoid decoding failure or pending payloads") {
        withAgentTree { db, sessions, _, _ ->
            val cli = sessions.sessionListCli()
            val settings = KodexAgentSettings(
                cwd = AgentCwd("test", "/large"),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test"))),
            )
            val base = Instant.fromEpochSeconds(2_000_000_500L)

            val largeFailureReason = "F".repeat(256_000)
            val largeFailureRoot = sessions.create(settings.cwd, settings.runner.providerConfig, "large-failure")
            val largeFailureStorage = PostgresAgentStorage.open(db, largeFailureRoot)
            largeFailureStorage.commitInitial(largeFailureStorage.currentHead().revertClock, listOf(settings), base)
            largeFailureStorage.appendCommits(listOf(Completed.Failure(largeFailureReason, TurnAbortReason.Failed)), base + 1.seconds)

            val largePendingSummary = "P".repeat(256_000)
            val largePendingRecord = ordinaryPendingTool("large-pending-call", summary = largePendingSummary)
            val largePendingRoot = sessions.create(settings.cwd, settings.runner.providerConfig, "large-pending")
            val largePendingStorage = PostgresAgentStorage.open(db, largePendingRoot)
            largePendingStorage.commitInitial(largePendingStorage.currentHead().revertClock, listOf(settings), base + 2.seconds)
            largePendingStorage.appendCommits(listOf(Completed.Failure("masked-by-large-pending")), base + 3.seconds)
            largePendingStorage.appendCommits(listOf(Snapshot.PendingTools(listOf(largePendingRecord))), base + 4.seconds)

            assertThreeWaySummaryEquivalence(sessions, cli, includeArchived = false)
            val summaries = sessions.listSessionSummaries(includeArchived = false).associateBy { it.rootAgentId }
            assertTrue(summaries.getValue(largeFailureRoot).hasError)
            assertFalse(summaries.getValue(largePendingRoot).hasError)

            // Full state reads still decode complete large payloads intact.
            val fullFailureState = assertIs<AgentState.Completed.Failure>(sessions.getEntry(largeFailureRoot).state)
            assertEquals(largeFailureReason, fullFailureState.reason)
            assertFalse(fullFailureState.cancelled)
            val fullPendingState = assertIs<AgentState.ToolPending>(sessions.getEntry(largePendingRoot).state)
            assertEquals(listOf(largePendingRecord), fullPendingState.events)

            // Corrupt JSONB shapes in agent_commits to prove listSessionSummaries never decodes failure or pending payloads in JVM.
            db.transaction {
                exec(
                    """
                    UPDATE agent_commits
                    SET payload = '{"type":"Completed.Failure","message":{"corrupt":true}}'::jsonb
                    WHERE agent_id = ${largeFailureRoot.value} AND commit_type = 'Completed.Failure'
                    """.trimIndent(),
                )
                exec(
                    """
                    UPDATE agent_commits
                    SET payload = '{"type":"Snapshot.PendingTools","items":[{"type":"corrupt_pending_item"}]}'::jsonb
                    WHERE agent_id = ${largePendingRoot.value} AND commit_type = 'Snapshot.PendingTools'
                    """.trimIndent(),
                )
            }

            val summariesAfterCorrupt = sessions.listSessionSummaries(includeArchived = false).associateBy { it.rootAgentId }
            assertTrue(summariesAfterCorrupt.getValue(largeFailureRoot).hasError)
            assertFalse(summariesAfterCorrupt.getValue(largePendingRoot).hasError)
            assertCliRowsMatchSummaries(cli.runSessionListJson(includeArchived = false), sessions.listSessionSummaries(includeArchived = false))

            assertFailsWith<SerializationException> { sessions.readAgentState(largeFailureRoot) }
            assertFailsWith<SerializationException> { sessions.readAgentState(largePendingRoot) }
            assertFailsWith<SerializationException> { sessions.getEntry(largeFailureRoot) }
            assertFailsWith<SerializationException> { sessions.getEntry(largePendingRoot) }
            assertFailsWith<SerializationException> { sessions.listEntries(includeArchived = false) }
        }
    }

    test("listSessionSummaries executes exactly one PG data query for both non-empty and empty results without readAgentStates") {
        withObservedEmptySessionRepo { observer, db, sessions ->
            fun assertSingleSummaryQuery(captured: List<String>, label: String) {
                assertTrue(
                    captured.any { it.trim().equals("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY", ignoreCase = true) },
                    "$label expected REPEATABLE READ READ ONLY transaction, captured=$captured",
                )
                val dataQueries = captured.filterNot(::isTransactionControlSql)
                assertEquals(
                    1,
                    dataQueries.size,
                    "$label expected exactly 1 PG data query, captured=$captured",
                )
                val sql = dataQueries.single().lowercase()
                assertTrue("session_catalog_view" in sql, "$label query must target session_catalog_view: $sql")
                assertTrue("frontier_is_error" in sql, "$label query must select frontier_is_error: $sql")
                assertFalse("agent_history_position" in sql, "$label query must not invoke readAgentStates: $sql")
                assertFalse("provider_config" in sql, "$label query must not select provider_config: $sql")
                assertFalse("cwd_environment" in sql, "$label query must not select cwd_environment: $sql")
                assertFalse("cwd_path" in sql, "$label query must not select cwd_path: $sql")
            }

            // 1. Empty catalog (zero root rows).
            val (emptyActiveSql, emptyActive) = observer.capture { sessions.listSessionSummaries(includeArchived = false) }
            assertTrue(emptyActive.isEmpty())
            assertSingleSummaryQuery(emptyActiveSql, "empty includeArchived=false")

            val (emptyAllSql, emptyAll) = observer.capture { sessions.listSessionSummaries(includeArchived = true) }
            assertTrue(emptyAll.isEmpty())
            assertSingleSummaryQuery(emptyAllSql, "empty includeArchived=true")

            // 2. Non-empty catalog covering failed, pending-over-failed, active, archived, and subagent rows.
            val settings = KodexAgentSettings(
                cwd = AgentCwd("test", "/obs"),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test"))),
            )
            val base = Instant.fromEpochSeconds(2_000_001_000L)

            val failedRoot = sessions.create(settings.cwd, settings.runner.providerConfig, "obs-failed")
            val failedStorage = PostgresAgentStorage.open(db, failedRoot)
            failedStorage.commitInitial(failedStorage.currentHead().revertClock, listOf(settings), base)
            sessions.spawnSubagent(
                failedRoot,
                settings.copy(name = "obs-child"),
                StableUserMessage(listOf(ContentItem.InputText("subtask"))),
            )
            failedStorage.appendCommits(listOf(Completed.Failure("obs-boom")), base + 1.seconds)

            val pendingRoot = sessions.create(settings.cwd, settings.runner.providerConfig, "obs-pending")
            val pendingStorage = PostgresAgentStorage.open(db, pendingRoot)
            pendingStorage.commitInitial(pendingStorage.currentHead().revertClock, listOf(settings), base + 2.seconds)
            pendingStorage.appendCommits(listOf(Completed.Failure("obs-masked")), base + 3.seconds)
            pendingStorage.appendCommits(listOf(Snapshot.PendingTools(listOf(ordinaryPendingTool("obs-call")))), base + 4.seconds)

            val archivedRoot = sessions.create(settings.cwd, settings.runner.providerConfig, "obs-archived")
            val archivedStorage = PostgresAgentStorage.open(db, archivedRoot)
            archivedStorage.commitInitial(archivedStorage.currentHead().revertClock, listOf(settings), base + 5.seconds)
            archivedStorage.appendCommits(listOf(Completed.Failure("obs-archived-boom")), base + 6.seconds)
            sessions.archiveSession(archivedRoot)

            val (nonEmptyActiveSql, nonEmptyActive) = observer.capture { sessions.listSessionSummaries(includeArchived = false) }
            assertEquals(listOf(pendingRoot, failedRoot), nonEmptyActive.map { it.rootAgentId })
            assertEquals(listOf(false, true), nonEmptyActive.map { it.hasError })
            assertSingleSummaryQuery(nonEmptyActiveSql, "non-empty includeArchived=false")

            val (nonEmptyAllSql, nonEmptyAll) = observer.capture { sessions.listSessionSummaries(includeArchived = true) }
            assertEquals(listOf(archivedRoot, pendingRoot, failedRoot), nonEmptyAll.map { it.rootAgentId })
            assertEquals(listOf(true, false, true), nonEmptyAll.map { it.hasError })
            assertSingleSummaryQuery(nonEmptyAllSql, "non-empty includeArchived=true")

            // Positive control: listEntries executes 2 PG data queries (session_catalog_view + readAgentStates).
            val (entriesSql, entries) = observer.capture { sessions.listEntries(includeArchived = false) }
            assertEquals(listOf(pendingRoot, failedRoot), entries.map { it.rootAgentId })
            val entriesDataQueries = entriesSql.filterNot(::isTransactionControlSql)
            assertEquals(
                2,
                entriesDataQueries.size,
                "Positive control: listEntries should execute 2 data queries, captured=$entriesSql",
            )
            assertTrue("session_catalog_view" in entriesDataQueries[0].lowercase())
            assertFalse("frontier_is_error" in entriesDataQueries[0].lowercase())
            assertTrue("agent_history_position" in entriesDataQueries[1].lowercase())

            // 3. All roots archived -> includeArchived=false returns empty list with 1 data query.
            sessions.archiveSession(failedRoot)
            sessions.archiveSession(pendingRoot)
            val (filteredEmptySql, filteredEmpty) = observer.capture { sessions.listSessionSummaries(includeArchived = false) }
            assertTrue(filteredEmpty.isEmpty())
            assertSingleSummaryQuery(filteredEmptySql, "all-archived includeArchived=false")
        }
    }

    test("preserved catalog behaviors, running sampling, CLI 8-field contract, and full-read non-regression") {
        withAgentTree { db, sessions, root, child ->
            val cli = sessions.sessionListCli()
            val settings = KodexAgentSettings(
                cwd = AgentCwd("env-full", "/full/path"),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test"))),
            )
            val rootEntry = sessions.getEntry(root)
            val base = maxOf(rootEntry.lastActivityAt ?: Instant.fromEpochSeconds(1), Instant.fromEpochSeconds(2_000_002_000L)) + 10.seconds

            val failedRoot = sessions.create(settings.cwd, settings.runner.providerConfig, "failed-active")
            val scheduledRoot = sessions.create(settings.cwd, settings.runner.providerConfig, "scheduled-tie")
            val blankNamedPendingRoot = sessions.create(settings.cwd, settings.runner.providerConfig, "temp-name")
            val awaitRoot = sessions.create(settings.cwd, settings.runner.providerConfig, "await-root")
            val archivedFailedRoot = sessions.create(settings.cwd, settings.runner.providerConfig, "archived-failed")
            val emptyOlderRoot = sessions.create(settings.cwd, settings.runner.providerConfig, "empty-older")
            val emptyNewerRoot = sessions.create(settings.cwd, settings.runner.providerConfig, null)

            val tieUpdated = base + 10.seconds
            val failedStart = base + 1.seconds
            val failedStorage = PostgresAgentStorage.open(db, failedRoot)
            failedStorage.commitInitial(failedStorage.currentHead().revertClock, listOf(settings), failedStart)
            failedStorage.appendCommits(listOf(Completed.Failure("cancelled detail", TurnAbortReason.Cancelled)), tieUpdated)

            // Scheduled root sharing tieUpdated with failedRoot; higher root_agent_id must sort first.
            val scheduledStart = base + 2.seconds
            val scheduledStorage = PostgresAgentStorage.open(db, scheduledRoot)
            scheduledStorage.commitInitial(scheduledStorage.currentHead().revertClock, listOf(settings), scheduledStart)
            scheduledStorage.appendMessageCommit("tie-marker", timestamp = tieUpdated)
            db.transaction { exec("UPDATE agents SET session_type = 'Root.Scheduled' WHERE agent_id = ${scheduledRoot.value}") }

            // Blank-named active root with pending tool masking failure.
            val pendingStart = base + 3.seconds
            val pendingUpdated = base + 7.seconds
            val expectedPending = ordinaryPendingTool("full-tool-1", summary = "running tool")
            val pendingStorage = PostgresAgentStorage.open(db, blankNamedPendingRoot)
            pendingStorage.commitInitial(pendingStorage.currentHead().revertClock, listOf(settings), pendingStart)
            pendingStorage.appendCommits(listOf(Completed.Failure("masked")), base + 6.seconds)
            pendingStorage.appendCommits(listOf(Snapshot.PendingTools(listOf(expectedPending))), pendingUpdated)
            db.transaction { exec("UPDATE agents SET name = '  \t  ' WHERE agent_id = ${blankNamedPendingRoot.value}") }

            // Pure await root masking failure.
            val awaitStart = base + 4.seconds
            val awaitUpdated = base + 6.seconds
            val expectedAwait = pureAwaitRecord("full-await-1", awaitUpdated)
            val awaitStorage = PostgresAgentStorage.open(db, awaitRoot)
            awaitStorage.commitInitial(awaitStorage.currentHead().revertClock, listOf(settings), awaitStart)
            awaitStorage.appendCommits(listOf(Completed.Failure("masked-by-await")), base + 5.seconds)
            awaitStorage.appendCommits(listOf(Snapshot.PendingTools(listOf(expectedAwait))), awaitUpdated)

            // Archived failed root sorted between tieUpdated (base + 10s) and pendingUpdated (base + 7s).
            val archivedStart = base + 5.seconds
            val archivedUpdated = base + 8.seconds
            val archivedStorage = PostgresAgentStorage.open(db, archivedFailedRoot)
            archivedStorage.commitInitial(archivedStorage.currentHead().revertClock, listOf(settings), archivedStart)
            archivedStorage.appendCommits(listOf(Completed.Failure("archived detail", TurnAbortReason.Failed)), archivedUpdated)
            val archivedLifecycle = assertIs<SessionLifecycle.Archived>(checkNotNull(sessions.archiveSession(archivedFailedRoot)).lifecycle)

            // Give child a failure commit too so listAgents can verify full subagent state while summaries exclude child.
            val childStorage = PostgresAgentStorage.open(db, child)
            childStorage.appendCommits(listOf(Completed.Failure("child-failure-detail", TurnAbortReason.Failed)), base + 9.seconds)

            val leaseId = TurnLeaseId("has-error-running-lease")
            sessions.turnStore.startTurn(failedRoot, leaseId)
            try {
                val expectedActive = listOf(
                    SessionCatalogSummary(scheduledRoot, "scheduled-tie", SessionLifecycle.Scheduled, hasError = false, running = false, createdAt = scheduledStart, updatedAt = tieUpdated),
                    SessionCatalogSummary(failedRoot, "failed-active", SessionLifecycle.Active, hasError = true, running = true, createdAt = failedStart, updatedAt = tieUpdated),
                    SessionCatalogSummary(blankNamedPendingRoot, null, SessionLifecycle.Active, hasError = false, running = false, createdAt = pendingStart, updatedAt = pendingUpdated),
                    SessionCatalogSummary(awaitRoot, "await-root", SessionLifecycle.Active, hasError = false, running = false, createdAt = awaitStart, updatedAt = awaitUpdated),
                    SessionCatalogSummary(root, null, SessionLifecycle.Active, hasError = false, running = false, createdAt = rootEntry.createdAt, updatedAt = rootEntry.lastActivityAt),
                    SessionCatalogSummary(emptyNewerRoot, null, SessionLifecycle.Active, hasError = false, running = false, createdAt = null, updatedAt = null),
                    SessionCatalogSummary(emptyOlderRoot, "empty-older", SessionLifecycle.Active, hasError = false, running = false, createdAt = null, updatedAt = null),
                )
                val expectedAll = listOf(
                    expectedActive[0],
                    expectedActive[1],
                    SessionCatalogSummary(archivedFailedRoot, "archived-failed", archivedLifecycle, hasError = true, running = false, createdAt = archivedStart, updatedAt = archivedUpdated),
                    expectedActive[2],
                    expectedActive[3],
                    expectedActive[4],
                    expectedActive[5],
                    expectedActive[6],
                )

                assertEquals(expectedActive, sessions.listSessionSummaries(includeArchived = false))
                assertEquals(expectedAll, sessions.listSessionSummaries(includeArchived = true))
                assertTrue(sessions.listSessionSummaries(includeArchived = true).none { it.rootAgentId == child })
                assertCliRowsMatchSummaries(cli.runSessionListJson(includeArchived = false), expectedActive)
                assertCliRowsMatchSummaries(cli.runSessionListJson(includeArchived = true), expectedAll)

                // Full-read non-regression: getEntry, listEntries, and listAgents retain complete AgentState details.
                val failedEntry = sessions.getEntry(failedRoot)
                assertEquals(AgentState.Completed.Failure(reason = "cancelled detail", cancelled = true), failedEntry.state)
                assertEquals(settings.cwd, failedEntry.cwd)
                assertEquals(settings.runner.providerConfig, failedEntry.providerConfig)
                assertTrue(failedEntry.running)

                val pendingEntry = sessions.getEntry(blankNamedPendingRoot)
                assertEquals(AgentState.ToolPending(listOf(expectedPending)), pendingEntry.state)

                val awaitEntry = sessions.getEntry(awaitRoot)
                assertEquals(AgentState.AwaitPending(listOf(expectedAwait)), awaitEntry.state)

                val allEntriesById = sessions.listEntries(includeArchived = true).associateBy { it.rootAgentId }
                assertEquals(AgentState.Completed.Failure("cancelled detail", cancelled = true), allEntriesById.getValue(failedRoot).state)
                assertEquals(AgentState.Completed.Failure("archived detail", cancelled = false), allEntriesById.getValue(archivedFailedRoot).state)
                assertEquals(AgentState.ToolPending(listOf(expectedPending)), allEntriesById.getValue(blankNamedPendingRoot).state)
                assertEquals(AgentState.AwaitPending(listOf(expectedAwait)), allEntriesById.getValue(awaitRoot).state)
                assertEquals(AgentState.Empty, allEntriesById.getValue(emptyOlderRoot).state)

                val agentsPage = sessions.listAgents(
                    AgentCatalogQuery(
                        sessionTypes = setOf("Root.Active", "Root.Scheduled", "Root.Archived", "Subagent"),
                        limit = 50,
                    ),
                )
                val agentsById = agentsPage.items.associateBy { it.agentId }
                assertEquals(AgentState.Completed.Failure("cancelled detail", cancelled = true), agentsById.getValue(failedRoot).state)
                assertTrue(agentsById.getValue(failedRoot).running)
                assertEquals(AgentState.Completed.Failure("archived detail", cancelled = false), agentsById.getValue(archivedFailedRoot).state)
                assertEquals(AgentState.ToolPending(listOf(expectedPending)), agentsById.getValue(blankNamedPendingRoot).state)
                assertEquals(AgentState.AwaitPending(listOf(expectedAwait)), agentsById.getValue(awaitRoot).state)
                assertEquals(AgentState.Completed.Failure("child-failure-detail", cancelled = false), agentsById.getValue(child).state)
            } finally {
                assertTrue(sessions.turnStore.finishTurnIfIdle(failedRoot, leaseId))
            }

            // Releasing the Turn lease flips running back to false while preserving hasError = true.
            val afterRelease = sessions.listSessionSummaries(includeArchived = false).single { it.rootAgentId == failedRoot }
            assertFalse(afterRelease.running)
            assertTrue(afterRelease.hasError)
            assertThreeWaySummaryEquivalence(sessions, cli, includeArchived = false)
            assertThreeWaySummaryEquivalence(sessions, cli, includeArchived = true)
        }
    }
}
