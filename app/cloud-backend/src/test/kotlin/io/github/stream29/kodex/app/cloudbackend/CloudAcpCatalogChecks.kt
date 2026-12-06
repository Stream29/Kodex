package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor
import io.github.stream29.kodex.acp.backend.AcpHotSnapshot
import io.github.stream29.kodex.acp.backend.AcpHotStateBacking
import io.github.stream29.kodex.acp.backend.AcpSessionService
import io.github.stream29.kodex.acp.backend.PostgresAcpStore
import io.github.stream29.kodex.acp.backend.RedisAcpHotStateBacking
import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserSnapshot
import io.github.stream29.kodex.acp.contract.AcpAskUserSource
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpDetachReason
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpProvider
import io.github.stream29.kodex.acp.contract.AcpQuestion
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import io.lettuce.core.RedisCommandExecutionException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.time.TimeSource

internal suspend fun verifyBatchedAcpCatalog() = withFrontendHttpFixture(listen = false) { fixture ->
    coroutineScope {
        val dataSource = CloudAcpDataSource(fixture.database)
        val store = PostgresAcpStore(dataSource)
        store.ensureSchema()
        val env = CatalogEnvironments(
            AcpEnvironmentDescriptor("target", "Unique", online = true, agyAcp = true),
            AcpEnvironmentDescriptor("shadow", "target", online = true, agyAcp = true),
            AcpEnvironmentDescriptor("padding", "Duplicate", online = true, agyAcp = true),
            AcpEnvironmentDescriptor("offline", "Duplicate", online = false, agyAcp = true),
        )
        suspend fun create(title: String, environment: String = "target") =
            store.createSession(environment, title, AcpProvider.Agy, "/catalog", title).sessionId

        fun ask(askId: Int, text: String) = AcpAskUserEntry(
            askId, AcpAskUserArgs(listOf(AcpAskUserQuestion("q", "Choice", text))),
            source = AcpAskUserSource.KodexAsk, createdAt = Instant.fromEpochMilliseconds(0),
        )
        val answer = AcpAskUserAnswer(mapOf("q" to AcpAskUserQuestionAnswer(listOf("Yes"))))
        suspend fun snapshot(id: AcpSessionId, vararg entries: AcpAskUserEntry) = store.appendCommit(
            id, AcpCommitType.AskUserSnapshot,
            AcpContractJson.encodeToString(AcpAskUserSnapshot.serializer(), AcpAskUserSnapshot(entries.toList())),
        )

        val waiting = create("missing snapshot and multiple questions")
        val firstAsk = ask(1, "First?")
        val closedAsk = ask(2, "Already answered?")
        val secondAsk = ask(3, "Second?")
        snapshot(waiting, firstAsk, closedAsk, secondAsk)
        snapshot(waiting, firstAsk, closedAsk.copy(answer = answer), secondAsk)
        store.appendCommit(waiting, AcpCommitType.AssistantMessage, "{}")
        val shortHistory = create("short history after ask snapshot")
        val shortAsk = ask(1, "Short history?")
        snapshot(shortHistory, shortAsk)
        val longHistory = create("long history after ask snapshot")
        val longAsk = ask(1, "Long history?")
        snapshot(longHistory, longAsk)
        val shadow = create("display name collision", "shadow")
        val offline = create("offline", "offline")
        val offlineAsk = ask(1, "Offline?")
        snapshot(offline, offlineAsk)

        dataSource.executeCatalogSql(
            """INSERT INTO acp_session_commits(acp_session_id, commit_index, type, created_at, payload_json)
               SELECT id, i, 'assistant_message', now(), '{}'
               FROM (VALUES (${shortHistory.value}, 31), (${longHistory.value}, 512)) AS windows(id, n)
               CROSS JOIN LATERAL generate_series(1, n) AS i""",
        )
        // This puts target sessions on both sides of the production Redis and PG batch boundaries.
        seedCatalog(dataSource, "padding", sessions = 132, history = 1)

        val empty = create("empty history")
        val cancelled = create("detached, no pending ask")
        store.appendCommit(cancelled, AcpCommitType.TurnFinished, """{"stopReason":"cancelled"}""")
        val completed = create("completed")
        val completedAsk = ask(1, "Completed?")
        snapshot(completed, completedAsk)
        snapshot(completed, completedAsk.copy(answer = answer))
        val attached = create("attached")
        val attachedAsk = ask(1, "Do not project detached state?")
        snapshot(attached, attachedAsk)
        val archived = create("archived")
        store.setArchived(archived, true)
        dataSource.executeCatalogSql(
            "UPDATE acp_sessions SET updated_at = TIMESTAMPTZ '2025-01-01 00:00:00Z'",
            "UPDATE acp_sessions SET updated_at = TIMESTAMPTZ '2025-01-02 00:00:00Z' WHERE acp_session_id = ${empty.value}",
        )

        val prefix = "acp-catalog:${fixture.admissionNamespace}"
        val cleanupKeys = listOf(waiting, cancelled, completed, offline, attached, empty).flatMap {
            listOf("$prefix:{${it.value}}:state", "$prefix:{${it.value}}:queue")
        }
        RedisAcpHotStateBacking(fixture.redis, prefix).use { hot ->
            try {
                val detached = AcpSessionStateValue.Detached(AcpDetachReason.IdleEvicted)
                hot.commitState(cancelled, AcpHotSnapshot(state = detached), expireAfterDetachMs = 300_000)
                for (id in listOf(offline, attached)) hot.commitState(id, AcpHotSnapshot(state = AcpSessionStateValue.Idle, latestSeq = 99))
                val queue = listOf(
                    QueuedAcpPrompt("queued-1", listOf(AcpPromptPart.Text("next")), 0),
                    QueuedAcpPrompt("queued-2", listOf(AcpPromptPart.Text("later")), 1),
                )
                for (prompt in queue) hot.enqueuePrompt(waiting, prompt)

                AcpSessionService(this, store, hot, env, enableWatchdog = false).use { service ->
                    val all = service.listSessions(includeArchived = true)
                    val targetOrder = listOf(empty, archived, attached, completed, cancelled, longHistory, shortHistory, waiting)
                    assertEquals(142, all.size)
                    assertEquals(listOf(empty) + all.map { it.sessionId }.filter { it != empty }.sortedByDescending { it.value },
                        all.map { it.sessionId })
                    assertEquals(targetOrder, service.listSessions("target", includeArchived = true).map { it.sessionId })
                    val filtered = service.listSessions("Unique")
                    assertEquals(all.filter { it.environmentName == "Unique" && !it.archived }, filtered)
                    assertEquals(all.filterNot { it.archived }, service.listSessions())
                    assertTrue(service.listSessions("Duplicate").isEmpty())
                    assertTrue(service.listSessions("Unknown").isEmpty())
                    assertTrue(all.any { it.sessionId == shadow })
                    assertTrue(all.single { it.sessionId == archived }.archived)

                    val byId = all.associateBy { it.sessionId }
                    assertEquals(-1, byId.getValue(empty).latestSeq)
                    assertEquals(AcpSessionStateValue.Detached(), byId.getValue(empty).state)
                    assertEquals(AcpSessionStateValue.Detached(AcpDetachReason.Disconnected), byId.getValue(offline).state)
                    assertFalse(byId.getValue(offline).online)
                    assertEquals(offlineAsk, byId.getValue(offline).pendingAsk)
                    assertEquals(AcpSessionStateValue.Idle, byId.getValue(attached).state)
                    assertEquals(attachedAsk, byId.getValue(attached).pendingAsk)
                    assertEquals(0, byId.getValue(attached).latestSeq)
                    assertEquals(AcpSessionStateValue.Detached(), byId.getValue(completed).state)
                    assertEquals(null, byId.getValue(completed).pendingAsk)
                    assertEquals(detached, byId.getValue(cancelled).state)
                    assertEquals(shortAsk, byId.getValue(shortHistory).pendingAsk)
                    assertEquals(longAsk, byId.getValue(longHistory).pendingAsk)
                    assertEquals(AcpSessionStateValue.AwaitingAnswer(listOf(AcpQuestion("Long history?"))),
                        byId.getValue(longHistory).state)
                    assertEquals(AcpSessionStateValue.AwaitingAnswer(listOf(AcpQuestion("First?"))),
                        byId.getValue(waiting).state)
                    assertEquals(firstAsk, byId.getValue(waiting).pendingAsk)
                    assertEquals(queue.size, byId.getValue(waiting).pendingInputCount)
                    assertEquals(queue, byId.getValue(waiting).pendingInputs)
                    for (id in targetOrder + offline) assertEquals(service.getSessionSummary(id), byId.getValue(id))

                    // A WRONGTYPE failure in either command must fail the read, not resemble a missing key.
                    fixture.redis.connectStrings().use { connection ->
                        val commands = connection.async()
                        for (suffix in listOf("state", "queue")) {
                            val key = "$prefix:{${empty.value}}:$suffix"
                            commands.set(key, "wrong type").await()
                            assertFailsWith<RedisCommandExecutionException> { service.listSessions("target") }
                            commands.del(key).await()
                        }
                    }
                }

                val appendDuringRedisRead = object : AcpHotStateBacking by hot {
                    override suspend fun readCatalogHotStates(sessionIds: List<AcpSessionId>) =
                        hot.readCatalogHotStates(sessionIds).also {
                            snapshot(waiting, firstAsk.copy(answer = answer), closedAsk.copy(answer = answer), secondAsk)
                        }
                }
                AcpSessionService(this, store, appendDuringRedisRead, env, enableWatchdog = false).use { service ->
                    val summary = service.listSessions("target").single { it.sessionId == waiting }
                    assertEquals(2, summary.latestSeq)
                    assertEquals(firstAsk, summary.pendingAsk)
                    assertEquals(AcpSessionStateValue.AwaitingAnswer(listOf(AcpQuestion("First?"))), summary.state)
                    val current = assertNotNull(service.getSessionSummary(waiting))
                    assertEquals(3, current.latestSeq)
                    assertEquals(secondAsk, current.pendingAsk)
                    assertEquals(AcpSessionStateValue.AwaitingAnswer(listOf(AcpQuestion("Second?"))), current.state)
                }
            } finally {
                withContext(NonCancellable) {
                    fixture.redis.connectStrings().use { it.async().del(*cleanupKeys.toTypedArray()).await() }
                }
            }
        }
    }
}

internal suspend fun verifyAcpCatalogQueryBudget() = withFrontendHttpFixture(listen = false) { fixture ->
    coroutineScope {
        val dataSource = CloudAcpDataSource(fixture.database)
        val sqlTrace = CatalogSqlTrace(dataSource)
        val store = PostgresAcpStore(sqlTrace)
        PostgresAcpStore(dataSource).ensureSchema()
        val env = CatalogEnvironments(AcpEnvironmentDescriptor("gradient", "Gradient", online = true, agyAcp = true))
        RedisAcpHotStateBacking(fixture.redis, "acp-plan:${fixture.admissionNamespace}").use { hot ->
            AcpSessionService(this, store, hot, env, enableWatchdog = false).use { service ->
                for ((sessions, expectedQueries) in listOf(16 to 2, 260 to 4)) {
                    for (history in listOf(8, 512)) {
                        dataSource.executeCatalogSql("TRUNCATE acp_sessions RESTART IDENTITY CASCADE")
                        seedCatalog(dataSource, "gradient", sessions, history)
                        dataSource.executeCatalogSql("ANALYZE acp_sessions", "ANALYZE acp_session_commits")
                        repeat(4) { iteration ->
                            val start = TimeSource.Monotonic.markNow()
                            val result = service.listSessions("Gradient")
                            val elapsed = start.elapsedNow()
                            val queries = sqlTrace.takeQueries()
                            assertEquals(sessions, result.size)
                            assertTrue(result.all { it.online && it.latestSeq == history - 1 })
                            assertEquals(expectedQueries, queries.size)
                            assertTrue(queries.first().sql.contains("LEFT JOIN LATERAL"))
                            assertTrue(queries.drop(1).all { it.sql.contains("CROSS JOIN LATERAL") })
                            assertFalse(queries.any { it.sql.contains("MAX(commit_index)", ignoreCase = true) })
                            println("P04 sessions=$sessions history=$history iteration=$iteration SQL=${queries.size} elapsed=$elapsed")
                            if (iteration == 3) {
                                for ((index, query) in queries.withIndex()) {
                                    val plan = query.explain(dataSource)
                                    assertTrue("Limit" in plan && "Buffers:" in plan && "Execution Time:" in plan, plan)
                                    if (history == 512) {
                                        val indexName = if (index == 0) "acp_session_commits_pkey"
                                            else "idx_acp_session_commits_session_type_index"
                                        assertTrue(indexName in plan, plan)
                                    }
                                    println("P04 sessions=$sessions history=$history query=${index + 1}\n$plan")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private class CatalogEnvironments(vararg entries: AcpEnvironmentDescriptor) : AcpEnvironmentBridgeProvider {
    private val environments = entries.toList()
    override fun listAcpEnvironments() = environments
    override fun resolveEnvironmentByName(name: String) =
        environments.firstOrNull { it.environmentId == name } ?: environments.singleOrNull { it.displayName == name }
    override fun resolveEnvironmentById(environmentId: String) = environments.firstOrNull { it.environmentId == environmentId }
    override suspend fun openTransport(environmentId: String, command: String?, args: List<String>, sessionId: AcpSessionId?): Nothing =
        error("Catalog reads must not attach")
}

private fun seedCatalog(dataSource: DataSource, environment: String, sessions: Int, history: Int) {
    dataSource.executeCatalogSql(
        """
        WITH inserted AS (
            INSERT INTO acp_sessions(environment_id, external_session_id, cwd, created_at, updated_at)
            SELECT '$environment', 'seed-' || n, '/catalog', now(), TIMESTAMPTZ '2025-01-01 00:00:00Z'
            FROM generate_series(1, $sessions) AS n
            RETURNING acp_session_id
        )
        INSERT INTO acp_session_commits(acp_session_id, commit_index, type, created_at, payload_json)
        SELECT acp_session_id, i, 'assistant_message', now(), '{}'
        FROM inserted CROSS JOIN generate_series(0, ${history - 1}) AS i
        """.trimIndent(),
    )
}

private fun DataSource.executeCatalogSql(vararg statements: String) = connection.use { connection ->
    connection.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
}

/** Counts executions rather than prepares and retains the actual bind values for EXPLAIN. */
private class CatalogSqlTrace(private val source: DataSource) : DataSource by source {
    data class Query(val sql: String, val parameters: Map<Int, Any?>) {
        fun explain(source: DataSource): String = source.connection.use { connection ->
            connection.prepareStatement("EXPLAIN (ANALYZE, BUFFERS) $sql").use { statement ->
                for ((index, value) in parameters) statement.setObject(index, value)
                statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) }.joinToString("\n") }
            }
        }
    }

    private val queries = ConcurrentLinkedQueue<Query>()
    fun takeQueries(): List<Query> = buildList { while (true) add(queries.poll() ?: break) }

    override fun getConnection(): Connection = trace<Connection>(source.connection) { connection, method, args ->
        when (method.name) {
            "prepareStatement" -> {
                val delegate = method.call(connection, args) as PreparedStatement
                val sql = args.first() as String
                val parameters = mutableMapOf<Int, Any?>()
                trace<PreparedStatement>(delegate) { statement, statementMethod, statementArgs ->
                    when (statementMethod.name) {
                        "setInt", "setString" -> parameters[statementArgs[0] as Int] = statementArgs[1]
                        else -> if (statementMethod.name.startsWith("execute")) queries.add(Query(sql, parameters.toMap()))
                    }
                    statementMethod.call(statement, statementArgs)
                }
            }
            "createStatement", "prepareCall", "unwrap" -> error("Untracked P04 SQL path: ${method.name}")
            else -> method.call(connection, args)
        }
    }
}

private inline fun <reified T> trace(delegate: T, crossinline call: (T, Method, Array<out Any?>) -> Any?): T =
    T::class.java.cast(Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
        call(delegate, method, args.orEmpty())
    })

private fun Method.call(target: Any?, args: Array<out Any?>): Any? = try {
    invoke(target, *args)
} catch (exception: InvocationTargetException) {
    throw exception.targetException
}
