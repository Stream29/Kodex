package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpClientConfigConflict
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpControl
import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor
import io.github.stream29.kodex.acp.backend.AcpHotSnapshot
import io.github.stream29.kodex.acp.backend.AcpHotStateBacking
import io.github.stream29.kodex.acp.backend.AcpSessionService
import io.github.stream29.kodex.acp.backend.PostgresAcpStore
import io.github.stream29.kodex.acp.backend.PostgresAcpSchema
import io.github.stream29.kodex.acp.backend.RedisAcpHotStateBacking
import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserSnapshot
import io.github.stream29.kodex.acp.contract.AcpAskUserSource
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpDetachReason
import io.github.stream29.kodex.acp.contract.AcpPromptPart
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
import java.sql.SQLException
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
        verifyOldAcpSchemaRejectedBeforeDdl(dataSource)
        val store = PostgresAcpStore(dataSource)
        store.ensureSchema()
        val env = CatalogEnvironments(
            AcpEnvironmentDescriptor("target", "Unique", online = true, agyAcp = true),
            AcpEnvironmentDescriptor("shadow", "target", online = true, agyAcp = true),
            AcpEnvironmentDescriptor("padding", "Duplicate", online = true, agyAcp = true),
            AcpEnvironmentDescriptor("offline", "Duplicate", online = false, agyAcp = true),
        )
        val profiles = env.listAcpEnvironments().associate { it.environmentId to store.registerCatalogClient(it.environmentId) }
        suspend fun create(title: String, environment: String = "target") =
            store.createSession(profiles.getValue(environment), title, "/catalog", title).sessionId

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
        seedCatalog(dataSource, profiles.getValue("padding"), sessions = 132, history = 1)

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
        val targetProfile = profiles.getValue("target")
        val renamed = store.upsertClientConfig(
            targetProfile.id, "Renamed client", targetProfile.environmentId, targetProfile.command, targetProfile.args,
            mapOf("model" to "quality"),
        )
        assertEquals(mapOf("model" to "quality"), renamed.defaults)
        dataSource.executeCatalogSql(
            "UPDATE sessions SET updated_at = TIMESTAMPTZ '2025-01-01 00:00:00Z' WHERE kind = 'acp'",
            "UPDATE sessions SET updated_at = TIMESTAMPTZ '2025-01-02 00:00:00Z' WHERE acp_session_id = ${empty.value}",
        )

        val prefix = "acp-catalog:${fixture.admissionNamespace}"
        val cleanupKeys = listOf(waiting, cancelled, completed, offline, attached, empty).flatMap {
            listOf("$prefix:{${it.value}}:state-v2", "$prefix:{${it.value}}:controls")
        } + "$prefix:{${waiting.value}}:schedule-receipts"
        RedisAcpHotStateBacking(fixture.redis, prefix).use { hot ->
            try {
                val detached = AcpSessionStateValue.Detached(AcpDetachReason.IdleEvicted)
                hot.commitState(cancelled, AcpHotSnapshot(state = detached), expireAfterDetachMs = 300_000)
                for (id in listOf(offline, attached)) hot.commitState(id, AcpHotSnapshot(state = AcpSessionStateValue.Idle, latestSeq = 99))
                val queue = listOf(
                    QueuedAcpPrompt("queued-1", listOf(AcpPromptPart.Text("next")), 0),
                    QueuedAcpPrompt("queued-2", listOf(AcpPromptPart.Text("later")), 1),
                )
                for (prompt in queue) {
                    val receipt = "catalog-${prompt.messageId}"
                    hot.enqueueScheduleControl(waiting, receipt,
                        AcpControl.SchedulePrompt(prompt.messageId, receipt, 1L, prompt.parts, prompt.submittedAtEpochMs))
                }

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
                    for (id in targetOrder) {
                        assertEquals(targetProfile.id, byId.getValue(id).clientConfigId)
                        assertEquals(renamed.name, byId.getValue(id).clientName)
                    }
                    assertEquals(-1, byId.getValue(empty).latestSeq)
                    assertEquals(AcpSessionStateValue.Detached(), byId.getValue(empty).state)
                    assertEquals(AcpSessionStateValue.AwaitingAnswer, byId.getValue(offline).state)
                    assertFalse(byId.getValue(offline).online)
                    assertEquals(offlineAsk, byId.getValue(offline).pendingAsk)
                    assertEquals(AcpSessionStateValue.AwaitingAnswer, byId.getValue(attached).state)
                    assertEquals(attachedAsk, byId.getValue(attached).pendingAsk)
                    assertEquals(0, byId.getValue(attached).latestSeq)
                    assertEquals(AcpSessionStateValue.Detached(), byId.getValue(completed).state)
                    assertEquals(null, byId.getValue(completed).pendingAsk)
                    assertEquals(detached, byId.getValue(cancelled).state)
                    assertEquals(shortAsk, byId.getValue(shortHistory).pendingAsk)
                    assertEquals(longAsk, byId.getValue(longHistory).pendingAsk)
                    assertEquals(AcpSessionStateValue.AwaitingAnswer, byId.getValue(longHistory).state)
                    assertEquals(AcpSessionStateValue.AwaitingAnswer, byId.getValue(waiting).state)
                    assertEquals(firstAsk, byId.getValue(waiting).pendingAsk)
                    assertEquals(queue.size, byId.getValue(waiting).pendingInputCount)
                    assertEquals(queue, byId.getValue(waiting).pendingInputs)
                    assertFalse(byId.getValue(waiting).awaitingRecovery)
                    for (id in targetOrder + offline) assertEquals(service.getSessionSummary(id), byId.getValue(id))

                    // A WRONGTYPE failure in either command must fail the read, not resemble a missing key.
                    fixture.redis.connectStrings().use { connection ->
                        val commands = connection.async()
                        for (suffix in listOf("state-v2", "controls")) {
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
                    assertEquals(AcpSessionStateValue.AwaitingAnswer, summary.state)
                    val current = assertNotNull(service.getSessionSummary(waiting))
                    assertEquals(3, current.latestSeq)
                    assertEquals(secondAsk, current.pendingAsk)
                    assertEquals(AcpSessionStateValue.AwaitingAnswer, current.state)
                }
            } finally {
                withContext(NonCancellable) {
                    fixture.redis.connectStrings().use { it.async().del(*cleanupKeys.toTypedArray()).await() }
                }
            }
        }
        verifyPostgresClientBinding(store, renamed)
    }
}

private fun verifyOldAcpSchemaRejectedBeforeDdl(dataSource: DataSource) {
    dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            connection.createStatement().use { statement ->
                statement.execute("CREATE TEMP TABLE acp_sessions (acp_session_id INTEGER) ON COMMIT DROP")
                statement.execute("SET LOCAL search_path TO pg_temp")
                val failure = assertFailsWith<IllegalStateException> { PostgresAcpSchema.ensureSchema(connection) }
                assertTrue(failure.message.orEmpty().contains("Apply the one-time unified Sessions migration"))
                statement.executeQuery("SELECT to_regclass('pg_temp.sessions') IS NULL").use { rows ->
                    assertTrue(rows.next())
                    assertTrue(rows.getBoolean(1))
                }
            }
        } finally {
            connection.rollback()
        }
    }
}

private suspend fun verifyPostgresClientBinding(store: PostgresAcpStore, first: AcpClientConfig) {
    val second = store.upsertClientConfig(
        "catalog-other-target", "Other client", first.environmentId, first.command, first.args, emptyMap(),
    )
    val remoteId = "same external ID"
    val stored = store.createSession(first, remoteId, "/catalog", "First binding")
    val other = store.createSession(second, remoteId, "/catalog", "Second binding")
    for (row in listOf(stored, other)) {
        assertEquals(remoteId, row.externalSessionId)
        assertEquals(remoteId, store.getSession(row.sessionId)?.externalSessionId)
    }
    val duplicate = assertFailsWith<SQLException> { store.createSession(first, remoteId, "/catalog", "Duplicate") }
    assertEquals("23505", duplicate.sqlState)
    val replacement = first.copy(args = first.args + "new argument")
    assertFailsWith<AcpClientConfigConflict> {
        store.upsertClientConfig(first.id, first.name, first.environmentId, first.command, replacement.args, first.defaults)
    }
    for (invalid in listOf(replacement, first.copy(id = "not-registered"))) {
        assertFailsWith<AcpClientConfigConflict> { store.createSession(invalid, "invalid", "/catalog", "Invalid") }
    }

    val archivedOnly = store.registerCatalogClient("archived-only")
    val archived = store.createSession(archivedOnly, remoteId, "/catalog", "Archived reference")
    store.setArchived(archived.sessionId, true)
    assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig(archivedOnly.id) }
    assertTrue(store.deleteSession(archived.sessionId))
    assertTrue(store.deleteClientConfig(archivedOnly.id))
}

internal suspend fun verifyAcpCatalogQueryBudget() = withFrontendHttpFixture(listen = false) { fixture ->
    coroutineScope {
        val dataSource = CloudAcpDataSource(fixture.database)
        val sqlTrace = CatalogSqlTrace(dataSource)
        val store = PostgresAcpStore(sqlTrace)
        val setup = PostgresAcpStore(dataSource)
        setup.ensureSchema()
        val env = CatalogEnvironments(AcpEnvironmentDescriptor("gradient", "Gradient", online = true, agyAcp = true))
        val profile = setup.registerCatalogClient("gradient")
        RedisAcpHotStateBacking(fixture.redis, "acp-plan:${fixture.admissionNamespace}").use { hot ->
            AcpSessionService(this, store, hot, env, enableWatchdog = false).use { service ->
                for ((sessions, expectedQueries) in listOf(16 to 2, 260 to 4)) {
                    for (history in listOf(8, 512)) {
                        dataSource.executeCatalogSql("DELETE FROM sessions WHERE kind = 'acp'")
                        seedCatalog(dataSource, profile, sessions, history)
                        dataSource.executeCatalogSql("ANALYZE sessions", "ANALYZE acp_session_runtime", "ANALYZE acp_session_commits")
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
    override suspend fun openTransport(environmentId: String, command: String, args: List<String>, sessionId: AcpSessionId?): Nothing =
        error("Catalog reads must not attach")
}

private suspend fun PostgresAcpStore.registerCatalogClient(environmentId: String): AcpClientConfig =
    upsertClientConfig("catalog-$environmentId", "$environmentId client", environmentId, "fixture-acp", emptyList(), emptyMap())

private fun seedCatalog(dataSource: DataSource, profile: AcpClientConfig, sessions: Int, history: Int) {
    dataSource.connection.use { connection ->
        connection.prepareStatement(
            """
            WITH inserted AS (
                INSERT INTO sessions(kind, client_config_id, acp_session_id, cwd, created_at, updated_at)
                SELECT 'acp', ?, nextval('acp_session_id_seq'), '/catalog', now(), TIMESTAMPTZ '2025-01-01 00:00:00Z'
                FROM generate_series(1, ?) AS n
                RETURNING acp_session_id, client_config_id
            ), runtime AS (
                INSERT INTO acp_session_runtime(acp_session_id, client_config_id, external_session_id)
                SELECT acp_session_id, client_config_id, 'seed-' || acp_session_id FROM inserted
                RETURNING acp_session_id
            )
            INSERT INTO acp_session_commits(acp_session_id, commit_index, type, created_at, payload_json)
            SELECT acp_session_id, i, 'assistant_message', now(), '{}'
            FROM runtime CROSS JOIN generate_series(0, ?) AS i
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, profile.id)
            statement.setInt(2, sessions)
            statement.setInt(3, history - 1)
            statement.executeUpdate()
        }
    }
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
