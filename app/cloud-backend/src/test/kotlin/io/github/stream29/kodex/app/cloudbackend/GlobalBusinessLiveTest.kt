package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliJson
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliOperationEnvelope
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliScheduleDeleteOutput
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliSessionCatalogOutput
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpOAuthClient
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests.CompleteAgent
import io.github.stream29.kodex.rpc.server.AgentOperationRejected
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.retry
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.math.ceil
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val A = EnvironmentId("fhp04-a")
private val B = EnvironmentId("fhp04-b")
private val missing = AgentId(600_000)
private const val shared = "/work/shared"
private const val sql = "select cast(9007199254740997 as bigint) as exact_number"

val globalBusinessLiveTest by testSuite(
    compartment = { CloudStorageConcurrentCompartment },
) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val sharedRedis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    suspend fun withLiveFixture(
        useRedisTurns: Boolean = false,
        protocolVersion: String = TestBusinessProtocolVersion,
        enableReadOnlyPool: Boolean = true,
        block: suspend GlobalLiveFixture.() -> Unit,
    ) = withGlobalBusinessLiveFixture(
        useRedisTurns = useRedisTurns,
        protocolVersion = protocolVersion,
        adminPool = adminPool(),
        sharedRedis = sharedRedis(),
        enableReadOnlyPool = enableReadOnlyPool,
        block = block,
    )

    test("subagents G106 shares Tasks statuses and refreshes through multiplexed G87 without opening agents") {
        withTimeout(60.seconds) {
            withLiveFixture(useRedisTurns = true) {
                val sessions = services.sessionRepository as PostgresKodexSessionRepository
                business(multiplexSubscriptions = true) { g ->
                    daemon(A, "subagents") {
                        val root = g.spawnTestSession(shared, A.value)
                        val rootSettings = checkNotNull(sessions.getAgentStorage(root)).getSettingsAt(0)
                        val cwd = rootSettings.cwd
                        val provider = rootSettings.runner.providerConfig
                        val nonces = g.unifiedSessionCatalogNonce().produceIn(this)
                        try {
                            nonces.receive()
                            suspend fun refreshed(matches: (SubagentsSnapshot) -> Boolean): SubagentsSnapshot {
                                while (true) {
                                    nonces.receive()
                                    val snapshot = g.listSubagents(root)
                                    if (matches(snapshot)) return snapshot
                                }
                            }
                            assertEquals(
                                SubagentsSnapshot(emptyList(), null, selectedSessionLifecycle = SessionLifecycle.Active),
                                g.listSubagents(root),
                            )
                            reported(BusinessErrorCode.AGENT_NOT_FOUND) { g.listSubagents(missing) }
                            business(restricted(root, A).plaintextToken) { cli ->
                                reported(BusinessErrorCode.FORBIDDEN) { cli.listSubagents(root) }
                            }
                            val child = sessions.createChild(root, cwd, provider).agentId
                            val idle = refreshed { it.children.any { row -> row.agentId == child } }.children.single()
                            assertEquals(TaskSessionStatus.Idle, idle.status)
                            assertFalse(idle.running || idle.completed)
                            assertTrue(idle.online)
                            assertEquals(root, g.listSubagents(child).parent?.agentId)
                            assertNull(g.listSubagents(child).selectedSessionLifecycle)
                            assertFalse(child in sessions.openSessions.value)
                            val storage = checkNotNull(sessions.openAgentStorage(child) {})
                            storage.initialize(rootSettings.copy(name = "child settings name"))
                            refreshed { it.children.single().name == "child settings name" }
                            val metadata = g.listSubagents(child, SubagentsQuery(metadataOnly = true))
                            assertNotNull(metadata.selected?.createdAt)
                            assertTrue(metadata.children.isEmpty())
                            assertEquals(1, g.listSubagents(root, SubagentsQuery(idleLimit = 0)).hiddenIdleCount)
                            services.agent.renameSession(root, "renamed root")
                            assertEquals("renamed root", g.listSubagents(child).parent?.name)
                            val acp = AgentProviderConfig.Acp("registered-profile")
                            val grandchild = sessions.createChild(child, AgentCwd(B.value, "/acp"), acp).agentId
                            assertEquals(listOf(child), g.listSubagents(root).children.map { it.agentId })
                            val childView = g.listSubagents(child)
                            assertEquals(root, childView.parent?.agentId)
                            assertEquals(grandchild, childView.children.single().agentId)
                            assertEquals(acp, childView.children.single().providerConfig)
                            assertFalse(childView.children.single().online)
                            assertEquals("child settings name", g.listSubagents(grandchild).parent?.name)

                            storage.seedCommits(UnstableSnapshot(listOf(PendingAwait(
                                "wait", arguments = AwaitEventArguments(listOf(AwaitEventInput.TerminalExited(9)), name = "permanent"),
                            ))))
                            refreshed { it.children.single().status == TaskSessionStatus.AwaitingEvent }
                            val lease = TurnLeaseId("subagent-catalog")
                            sessions.turnStore.startTurn(child, lease)
                            assertEquals(TaskSessionStatus.Running, g.listSubagents(root).children.single().status)
                            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Decision", "Proceed?")))
                            storage.seedCommits(AskUserSnapshot(listOf(AskUserEntry(AskId(1), questions, createdAt = Clock.System.now()))))
                            assertTrue(refreshed { it.children.single().status == TaskSessionStatus.AwaitingReply }.children.single().running)
                            storage.seedCommits(AskUserSnapshot(emptyList()), UnstableSnapshot(emptyList()))
                            refreshed { it.children.single().status == TaskSessionStatus.Running }
                            assertEquals(child, services.agent.completeAgent(child, CompleteAgent(null)).agentId)
                            with(refreshed { it.children.single().completed }.children.single()) {
                                assertTrue(running)
                                assertEquals(TaskSessionStatus.Running, status)
                            }
                            sessions.turnStore.releaseAndWake(child, lease)
                            with(g.listSubagents(root).children.single()) {
                                assertTrue(completed)
                                assertFalse(running)
                                assertEquals(TaskSessionStatus.Idle, status)
                            }
                            sessions.closeAllSessions()
                            val openBefore = sessions.openSessions.value
                            assertTrue(openBefore.isEmpty())
                            assertEquals(child, g.listSubagents(grandchild).parent?.agentId)
                            assertEquals(listOf(child), g.listSubagents(root).children.map { it.agentId })
                            assertEquals(openBefore, sessions.openSessions.value)
                            assertTrue(observations.any { it.operation == "G82" })
                            assertTrue(observations.none { it.operation == "G87" })
                        } finally {
                            nonces.cancel()
                        }
                    }
                }
            }
        }
    }

    test("G84-G87 use root-only PG and Redis facts; filter before paging and keep restricted tokens out") {
        withTimeout(60.seconds) {
            withLiveFixture(useRedisTurns = true) {
                val sessions = services.sessionRepository as PostgresKodexSessionRepository
                business(multiplexSubscriptions = true) { g ->
                    val query = UnifiedSessionGroupQuery(A.value, shared)
                    val nonces = g.unifiedSessionCatalogNonce().produceIn(this)
                    try {
                        nonces.receive()
                        val askingRef = daemon(A, "unified") {
                            val asking = g.spawnTestSession(shared, A.value)
                            val waiting = g.spawnTestSession(shared, A.value)
                            val errored = g.spawnTestSession(shared, A.value)
                            val idle = g.spawnTestSession(shared, A.value)
                            val archived = g.spawnTestSession(shared, A.value)
                            val scheduled = g.spawnTestSession(shared, A.value)
                            val idleSettings = checkNotNull(sessions.getAgentStorage(idle)).getSettingsAt(0)
                            val child = sessions.createChild(idle, idleSettings.cwd, idleSettings.runner.providerConfig).agentId
                            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Decision", "Proceed?")))
                            val pending = AskUserSnapshot(listOf(AskUserEntry(AskId(1), questions, createdAt = Clock.System.now())))
                            checkNotNull(sessions.openAgentStorage(asking) {}).seedCommits(pending)
                            checkNotNull(sessions.openAgentStorage(child) {}).seedCommits(pending)
                            checkNotNull(sessions.openAgentStorage(waiting) {}).seedCommits(UnstableSnapshot(listOf(PendingAwait(
                                "wait", arguments = AwaitEventArguments(listOf(AwaitEventInput.TerminalExited(9)), name = "permanent"),
                            ))))
                            checkNotNull(sessions.openAgentStorage(errored) {}).seedCommits(StableError("provider failure"))
                            sessions.turnStore.startTurn(asking, TurnLeaseId("catalog-root"))
                            sessions.turnStore.startTurn(child, TurnLeaseId("catalog-child"))
                            val schedule = createDelaySchedule(scheduled, 3_600, "future")
                            assertTrue(g.archiveSession(archived).lifecycle.isArchived)
                            reported(BusinessErrorCode.SESSION_HAS_SCHEDULES) { g.archiveSession(scheduled) }
                            productionCli("schedule", "create", "--agent", child.value.toString(), "--delay-seconds", "3600", "-d", "not allowed")
                                .assertCliRejected()
                            productionCli("schedule", "list", "--agent", child.value.toString()).assertCliRejected()
                            assertEquals(setOf(scheduled), g.listAllSchedules().map { it.rootAgentId }.toSet())
                            reported(BusinessErrorCode.INVALID_REQUEST) { g.listUnifiedSessionsInGroup(query.copy(limit = -1)) }
                            val restricted = restricted(asking, A)
                            business(restricted.plaintextToken, multiplexSubscriptions = true) { cli ->
                                reported(BusinessErrorCode.FORBIDDEN) { cli.listSessionGroupHeads() }
                                reported(BusinessErrorCode.FORBIDDEN) { cli.listUnifiedSessionsInGroup(query) }
                                reported(BusinessErrorCode.FORBIDDEN) { cli.listTaskSessions() }
                                reported(BusinessErrorCode.FORBIDDEN) { cli.unifiedSessionCatalogNonce().first() }
                            }

                            val openBefore = sessions.openSessions.value
                            val default = setOf(asking, waiting, errored, idle)
                            val head = g.listSessionGroupHeads().single()
                            assertEquals(A.value, head.environmentId)
                            assertEquals(shared, head.cwd)
                            assertEquals(
                                setOf(SessionLifecycleKind.Active, SessionLifecycleKind.Scheduled, SessionLifecycleKind.Archived),
                                head.partitions.keys,
                            )
                            val activePart = head.partitions.getValue(SessionLifecycleKind.Active)
                            assertTrue(activePart.hasRunning && activePart.hasError)
                            assertFalse(head.partitions.getValue(SessionLifecycleKind.Scheduled).hasError)
                            assertFalse(head.partitions.getValue(SessionLifecycleKind.Archived).hasError)
                            for (a in listOf(false, true)) for (s in listOf(false, true)) {
                                val expected = buildSet {
                                    addAll(default)
                                    if (a) add(archived)
                                    if (s) add(scheduled)
                                }
                                val q = query.copy(includeArchived = a, includeScheduled = s)
                                val complete = g.listUnifiedSessionsInGroup(q.copy(limit = 20))
                                assertEquals(expected, complete.entries.map { it.rootAgentId }.toSet())
                                val page = g.listUnifiedSessionsInGroup(q.copy(limit = 1))
                                assertEquals(complete.entries.take(1), page.entries)
                                assertEquals(expected.size - 1, page.hiddenCount)
                                assertEquals(expected.size, g.listUnifiedSessionsInGroup(q.copy(limit = 0)).hiddenCount)
                                val tasks = g.listTaskSessions(UnifiedTasksQuery(a, s)).entries
                                assertEquals(expected, tasks.map { it.rootAgentId }.toSet())
                                assertEquals(complete.entries.sortedBy { it.taskStatus }, tasks)
                            }
                            val byId = g.listTaskSessions(UnifiedTasksQuery(true, true)).entries.associateBy { it.rootAgentId }
                            with(byId.getValue(asking)) {
                                assertTrue(running && hasPendingAsk && environmentOnline)
                                assertEquals(TaskSessionStatus.AwaitingReply, taskStatus)
                            }
                            assertEquals(TaskSessionStatus.AwaitingEvent, byId.getValue(waiting).taskStatus)
                            with(byId.getValue(errored)) {
                                assertTrue(hasError)
                                assertEquals(TaskSessionStatus.Error, taskStatus)
                            }
                            assertEquals(TaskSessionStatus.Idle, byId.getValue(idle).taskStatus)
                            assertTrue(byId.getValue(archived).lifecycle.isArchived)
                            with(byId.getValue(scheduled)) {
                                assertEquals(SessionLifecycle.Scheduled, lifecycle)
                                assertFalse(awaitingEvent)
                                assertEquals(TaskSessionStatus.Idle, taskStatus)
                            }
                            assertEquals(openBefore, sessions.openSessions.value)
                            assertEquals(6, g.queryAgentSql("select root_agent_id from session_catalog_view").rows?.size)
                            val askSchedule = createDelaySchedule(asking, 3_600, "after reply")
                            val summary = g.listAllSchedules().single { it.record.scheduleId == askSchedule.scheduleId }
                            assertEquals(asking, summary.rootAgentId)
                            assertTrue(summary.sessionRunning && summary.sessionHasPendingAsk && summary.environmentOnline)
                            assertFalse(summary.sessionHasError)
                            assertTrue(g.deleteSchedule(askSchedule.scheduleId))

                            // Fresh subscriptions are invalidations, not globally ordered versions.
                            assertTrue(g.deleteSchedule(schedule.scheduleId))
                            g.unifiedSessionCatalogNonce().first()
                            assertTrue(g.listTaskSessions().entries.any { it.rootAgentId == scheduled && it.lifecycle == SessionLifecycle.Active })
                            asking
                        }
                        g.getEnvironmentsFlow().first { envs -> envs.none { it.environmentId == A && it.status == EnvironmentStatus.Online } }
                        val offline = g.listTaskSessions().entries.associateBy { it.rootAgentId }
                        val entry = offline.getValue(askingRef)
                        assertFalse(entry.environmentOnline)
                        assertEquals(TaskSessionStatus.AwaitingReply, entry.taskStatus)
                        assertTrue(observations.any { it.operation == "G82" })
                        assertTrue(observations.any { it.operation == "G83" })
                        assertTrue(observations.none { it.operation == "G87" })
                    } finally {
                        nonces.cancel()
                    }
                }
            }
        }
    }

    test("large archived tail does not truncate active buckets or pollute group partitions") {
        withTimeout(60.seconds) {
            withLiveFixture(useRedisTurns = true) {
                val sessions = services.sessionRepository as PostgresKodexSessionRepository
                business { g ->
                    daemon(A, "archived-tail") {
                        val root = g.spawnTestSession(shared, A.value)
                        val asking = g.spawnTestSession(shared, A.value)
                        val waiting = g.spawnTestSession(shared, A.value)
                        val running = g.spawnTestSession(shared, A.value)
                        val scheduled = g.spawnTestSession(shared, A.value)
                        val settings = checkNotNull(sessions.getAgentStorage(root)).getSettingsAt(0)
                        val now = Clock.System.now()
                        checkNotNull(sessions.openAgentStorage(asking) {}).seedCommits(AskUserSnapshot(listOf(
                            AskUserEntry(AskId(1), RequestUserInputArgs(listOf(
                                RequestUserInputQuestion("q", "Decision", "Proceed?"),
                            )), createdAt = now),
                        )))
                        checkNotNull(sessions.openAgentStorage(waiting) {}).seedCommits(UnstableSnapshot(listOf(
                            PendingSpawnTerminalAwait(
                                "wait-terminal", arguments = SpawnTerminalArguments("true", "fixture", 0),
                                terminalId = EnvironmentTerminalRef.random(), startedAt = now, timeoutAt = now + 60.seconds,
                            ),
                        )))
                        val runningLease = TurnLeaseId("running-archived")
                        val scheduledLease = TurnLeaseId("running-scheduled")
                        assertTrue(g.archiveSession(running).lifecycle.isArchived)
                        createDelaySchedule(scheduled, 3_600, "scheduled future")
                        checkNotNull(sessions.openAgentStorage(scheduled) {}).seedCommits(UnstableSnapshot(listOf(
                            PendingAwait(
                                "wait-scheduled",
                                arguments = AwaitEventArguments(listOf(AwaitEventInput.TerminalExited(11)), name = "scheduled wait"),
                            ),
                        )))
                        sessions.turnStore.startTurn(running, runningLease)
                        sessions.turnStore.startTurn(scheduled, scheduledLease)
                        try {
                            db.suspendTransaction {
                                val jdbc = connection.connection as java.sql.Connection
                                jdbc.prepareStatement("""
                                    INSERT INTO agents (agent_id, root_agent_id, cwd_environment, cwd_path, provider_config)
                                    SELECT ids.id, ids.id, a.cwd_environment, a.cwd_path, a.provider_config
                                    FROM agents a CROSS JOIN generate_series(100000, 100509) ids(id)
                                    WHERE a.agent_id = ?
                                """.trimIndent()).use {
                                    it.setInt(1, root.value)
                                    assertEquals(510, it.executeUpdate())
                                }
                                exec("""
                                    INSERT INTO sessions (root_agent_id, archived_at, created_at, updated_at)
                                    SELECT agent_id, '2099-01-01 UTC', '2099-01-01 UTC', '2099-01-01 UTC'
                                    FROM agents WHERE agent_id BETWEEN 100000 AND 100509
                                """.trimIndent())
                                exec("""
                                    INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json)
                                    SELECT a.agent_id, history.n, t.ordinal, t.kind, '2099-01-01 UTC', t.payload
                                    FROM agents a CROSS JOIN generate_series(1, 4) history(n)
                                    CROSS JOIN (VALUES (0, 'unstable_snapshot', '[]'),
                                                       (1, 'ask_user_snapshot', '[]')) t(ordinal, kind, payload)
                                    WHERE a.agent_id BETWEEN 100000 AND 100509
                                """.trimIndent())
                            }
                            val partitions = g.listSessionGroupHeads().single().partitions
                            val activePart = partitions.getValue(SessionLifecycleKind.Active)
                            val archivedPart = partitions.getValue(SessionLifecycleKind.Archived)
                            val scheduledPart = partitions.getValue(SessionLifecycleKind.Scheduled)
                            assertFalse(activePart.hasRunning)
                            assertTrue(checkNotNull(activePart.latestUpdatedAt) < checkNotNull(archivedPart.latestUpdatedAt))
                            assertTrue(archivedPart.hasRunning)
                            assertTrue(scheduledPart.hasRunning)
                            val tasks = g.listTaskSessions(UnifiedTasksQuery(includeArchived = true, idleLimit = 20))
                            reported(BusinessErrorCode.INVALID_REQUEST) { g.listTaskSessions(UnifiedTasksQuery(idleLimit = -1)) }
                            reported(BusinessErrorCode.INVALID_REQUEST) { g.listSubagents(root, SubagentsQuery(idleLimit = -1)) }
                            assertEquals(mapOf(
                                asking to TaskSessionStatus.AwaitingReply, waiting to TaskSessionStatus.AwaitingEvent,
                                running to TaskSessionStatus.Running,
                            ), tasks.entries.filter { it.taskStatus != TaskSessionStatus.Idle }.associate { it.rootAgentId to it.taskStatus })
                            assertEquals((100509 downTo 100490).map(::AgentId), tasks.entries.filter {
                                it.taskStatus == TaskSessionStatus.Idle
                            }.map { it.rootAgentId })
                            assertEquals(491, tasks.hiddenIdleCount)
                            val countIdle = g.listTaskSessions(UnifiedTasksQuery(includeArchived = true, idleLimit = 0))
                            assertEquals(tasks.entries.filter { it.taskStatus != TaskSessionStatus.Idle }, countIdle.entries)
                            assertEquals(511, countIdle.hiddenIdleCount)
                            val groupQuery = UnifiedSessionGroupQuery(A.value, shared, includeArchived = true)
                            val page = g.listUnifiedSessionsInGroup(groupQuery)
                            assertEquals((100509 downTo 100505).map(::AgentId), page.entries.map { it.rootAgentId })
                            assertEquals(509, page.hiddenCount)
                            assertEquals(514, g.listUnifiedSessionsInGroup(groupQuery.copy(limit = 0)).hiddenCount)
                            with(g.listAllSchedules().single()) {
                                assertTrue(sessionRunning)
                                assertTrue(sessionAwaitingEvent)
                                assertFalse(sessionHasError)
                                assertNotNull(createdAt)
                                assertNotNull(updatedAt)
                            }
                            assertEquals(SessionLifecycle.Scheduled, g.listSubagents(scheduled).selectedSessionLifecycle)
                            val child = sessions.createChild(root, settings.cwd, settings.runner.providerConfig).agentId
                            checkNotNull(sessions.openAgentStorage(child) {}).initialize(settings)
                            val childPage = g.listSubagents(root, SubagentsQuery(idleLimit = 1))
                            assertTrue(childPage.children.single().online)
                            assertNotNull(childPage.children.single().createdAt)
                        } finally {
                            sessions.turnStore.releaseAndWake(running, runningLease)
                            sessions.turnStore.releaseAndWake(scheduled, scheduledLease)
                        }
                    }
                }
            }
        }
    }

    test("Directory selection, unified session groups, CLI fork, and real spawn receipt loss") {
        withTimeout(90.seconds) {
            withLiveFixture(protocolVersion = TestBusinessProtocolVersion) {
                business { g ->
                    assertEquals(emptyList(), g.getEnvironments())
                    assertEquals(emptyList(), g.getEnvironmentsFlow().first())
                    val q = DirectoryQuery("shared", "/work", A.value)
                    assertEquals(DirectoryQueryFailure.UnknownEnvironment, assertIs<DirectoryListResult.Failure>(g.listDirectories(q)).reason)
                    assertEquals(
                        DirectoryQueryFailure.EnvironmentRequired,
                        assertIs<DirectoryValidationResult.Failure>(g.validateDirectory(q.copy(environmentId = null))).reason,
                    )
                    assertFalse(g.revokeEnvironment(EnvironmentId("unused")))
                    assertEquals(SessionSpawnResult.Rejected(SessionSpawnRejection.UnknownEnvironment),
                        g.spawnSession(SessionSpawnRequest(AgentCwd(A.value, shared))))
                    assertEquals(SessionSpawnResult.Rejected(SessionSpawnRejection.EnvironmentRequired), g.spawnSession(SessionSpawnRequest()))
                    daemon(A, "目录-A") { a ->
                        daemon(B, "目录-B") { b ->
                            val reqA = q.copy(environmentId = " ${A.value} ")
                            val reqB = q.copy(environmentId = B.value)
                            val listedA = assertIs<DirectoryListResult.Directories>(g.listDirectories(reqA))
                            val listedB = assertIs<DirectoryListResult.Directories>(g.listDirectories(reqB))
                            assertEquals(listOf("目录-A"), listedA.children.map { it.name })
                            assertEquals(listOf("目录-B"), listedB.children.map { it.name })
                            assertEquals("/work", listedA.parentDirectory)
                            assertEquals(shared, listedB.directory)
                            val invalidPath = assertIs<DirectoryValidationResult.Failure>(g.validateDirectory(q.copy(path = "$shared/missing/tail")))
                            assertEquals(DirectoryQueryFailure.NotDirectory, invalidPath.reason)
                            assertEquals(shared, invalidPath.parentDirectory)
                            val rootA = g.spawnTestSession(shared, A.value)
                            val rootB = assertIs<SessionSpawnResult.Created>(
                                g.spawnSession(SessionSpawnRequest(AgentCwd(B.value, shared))),
                            ).rootAgentId
                            assertTrue(g.isRootAgent(rootA))
                            assertFalse(g.isRootAgent(missing))
                            assertEquals(A.value, services.sessionRepository.getAgentCwd(rootA)?.environmentId)
                            assertEquals(B.value, services.sessionRepository.getAgentCwd(rootB)?.environmentId)
                            assertNull(services.sessionRepository.getAgentCwd(missing))
                            val groupA = UnifiedSessionGroupQuery(A.value, shared)
                            val groupB = UnifiedSessionGroupQuery(" ${B.value} ", shared, limit = 1)
                            assertEquals(setOf(A.value, B.value),
                                g.listSessionGroupHeads().filter { it.cwd == shared }.map { it.environmentId }.toSet())
                            assertEquals(listOf(rootB), g.listUnifiedSessionsInGroup(groupB).entries.map { it.rootAgentId })
                            reported(BusinessErrorCode.INVALID_REQUEST) { g.listUnifiedSessionsInGroup(groupA.copy(cwd = "")) }
                            reported(BusinessErrorCode.INVALID_REQUEST) { g.listUnifiedSessionsInGroup(groupA.copy(environmentId = "")) }
                            assertTrue(g.listUnifiedSessionsInGroup(groupA.copy(cwd = null)).entries.isEmpty())
                            assertEquals(setOf(rootA, rootB), sessionCatalogIds().toSet())
                            val before = checkNotNull(services.sessionRepository.getAgentStorage(rootA)).currentHead()
                            assertFalse(rootA in services.sessionRepository.openSessions.value)
                            assertEquals(
                                BusinessErrorCode.INVALID_REQUEST,
                                assertFailsWith<AgentOperationRejected> {
                                    services.agent.completeAgent(rootA, CompleteAgent())
                                }.code,
                            )
                            assertEquals(setOf(rootA, rootB), sessionCatalogIds().toSet())
                            assertTrue(g.archiveSession(rootA).lifecycle.isArchived)
                            assertEquals(listOf(rootB), sessionCatalogIds())
                            assertEquals(setOf(rootA, rootB), sessionCatalogIds(includeArchived = true).toSet())
                            assertFalse(g.unarchiveSession(rootA).lifecycle.isArchived)
                            assertEquals(
                                BusinessErrorCode.INVALID_REQUEST,
                                assertFailsWith<AgentOperationRejected> {
                                    services.agent.reopenAgent(rootA)
                                }.code,
                            )
                            assertFalse(rootA in services.sessionRepository.openSessions.value)

                            // The same value after EOF is still an invalidation; each frame rereads its own resource.
                            eofCatalogChanges.set(true)
                            val markers = mutableListOf<Long>()
                            g.unifiedSessionCatalogNonce().retry(1) {
                                (it as? BusinessCallException)?.failure == BusinessCallFailure.Transient
                            }.take(2).collect { token ->
                                markers += token
                                assertEquals(listOf(rootB), g.listUnifiedSessionsInGroup(groupB).entries.map { it.rootAgentId })
                                assertEquals(2, g.listSessionGroupHeads().size)
                            }
                            assertEquals(2, markers.size)
                            assertEquals(markers.first(), markers.last())

                            // Legacy /rpc/v1 is retired (426 Upgrade Required) on the cutover backend; HTTP/SSE serves the PG/daemon graph.
                            assertRpcV1Retired426(http, oldHttp) {
                                header(HttpHeaders.Authorization, "Bearer $operator")
                            }
                            suspend fun probe(load: String) {
                                for ((op, readOp) in listOf<Pair<String, suspend () -> Any>>(
                                    "G08" to suspend { g.validateDirectory(reqA) },
                                    "G09" to suspend { g.listDirectories(reqA) },
                                    "G84" to suspend { g.listSessionGroupHeads() },
                                    "G85" to suspend { g.listUnifiedSessionsInGroup(groupA.copy(includeArchived = true, limit = 3)) },
                                )) {
                                    val newElapsed = mutableListOf<Long>()
                                    val newDaemon = mutableListOf<Pair<String, Long>>()
                                    fun drainIo(to: MutableList<Pair<String, Long>>) {
                                        while (true) to += a.io.poll() ?: return
                                    }
                                    a.io.clear()
                                    repeat(12) {
                                        val t = TimeSource.Monotonic.markNow()
                                        readOp()
                                        newElapsed += t.elapsedNow().inWholeMicroseconds
                                        drainIo(newDaemon)
                                    }
                                    val daemonCount = when (op) { "G08" -> 12; "G09" -> 24; else -> 0 }
                                    assertEquals(daemonCount, newDaemon.size)
                                    println("FHP04 sample load=$load op=$op transport=http_us ${percentiles(newElapsed)}")
                                    for (kind in listOf("list", "validate")) {
                                        val newIo = newDaemon.filter { it.first == kind }.map { it.second }
                                        if (newIo.isNotEmpty()) {
                                            println("FHP04 sample load=$load op=$op daemon=$kind http_fs_us ${percentiles(newIo)}")
                                        }
                                    }
                                    for (stage in listOf(BusinessStage.Auth, BusinessStage.Handler, BusinessStage.Daemon)) {
                                        val samples = observations.filter { it.operation == op && it.stage == stage }.takeLast(12)
                                        if (samples.size == 12) println("FHP04 sample load=$load op=$op stage=$stage http_ms ${percentiles(samples.map { it.elapsedMs })}")
                                    }
                                }
                            }
                            probe("idle")
                            coroutineScope {
                                val churn = launch {
                                    while (true) {
                                        g.unifiedSessionCatalogNonce().first()
                                    }
                                }
                                try { probe("sse_churn") } finally { churn.cancelAndJoin() }
                            }
                            val credentialSamples = (1..12).map {
                                val t = TimeSource.Monotonic.markNow()
                                withContext(db.ioDispatcher) { assertNotNull(tokens.verifyTokenContext(operator)) }
                                t.elapsedNow().inWholeMicroseconds
                            }
                            println("FHP04 sample original_pg_credential_us ${percentiles(credentialSamples)}")

                            coroutineScope {
                                a.blockNextList.set(true)
                                val listing = async { g.listDirectories(reqA) }
                                a.listEntered.await()
                                assertEquals(DirectoryValidationResult.Directory(shared), withTimeout(3.seconds) { g.validateDirectory(reqA) })
                                assertFalse(listing.isCompleted)
                                listing.cancelAndJoin()
                                withTimeout(5.seconds) { a.listCancelled.await() }
                            }
                            assertTrue(g.revokeEnvironment(B))
                            assertEquals(DirectoryQueryFailure.EnvironmentRevoked, assertIs<DirectoryListResult.Failure>(g.listDirectories(reqB)).reason)
                            assertTrue(g.getEnvironments().any { it.environmentId == B && it.status == EnvironmentStatus.Revoked })

                            val beforeCreate = sessionCatalogIds(includeArchived = true).size
                            dropCreate.set(true)
                            assertEquals(BusinessCallFailure.Unconfirmed,
                                assertFailsWith<BusinessCallException> { g.spawnTestSession(shared, A.value) }.failure)
                            assertEquals(beforeCreate + 1, sessionCatalogIds(includeArchived = true).size)
                            assertEquals(1, observations.count { it.operation == "G45" && it.stage == BusinessStage.End && it.outcome == BusinessOutcome.Cancelled })

                            val forkResult = productionCli("agent", "fork", "--agent", rootA.value.toString()).operationResult()
                            val forked = AgentId(forkResult.getValue("root_agent_id").jsonPrimitive.int)
                            val forkedHistory = g.forkAgentHistory(rootA, 1, before.revertClock.value)
                            assertTrue(g.isRootAgent(forked))
                            assertTrue(g.isRootAgent(forkedHistory))
                            val missingFork = productionCli("agent", "fork", "--agent", missing.value.toString())
                            val missingForkBody = missingFork.assertCliRejected()
                            val missingForkError = assertNotNull(CliJson.decodeFromString(CliOperationEnvelope.serializer(), missingForkBody).error)
                            assertEquals("target_not_found", missingForkError.code)
                            assertEquals("fork", missingForkError.phase)
                            reported(BusinessErrorCode.CACHE_NONCE_MISMATCH) { g.forkAgentHistory(rootA, 1, before.revertClock.value + 1) }
                            reported(BusinessErrorCode.INVALID_HISTORY_BOUNDARY) { g.forkAgentHistory(rootA, Int.MAX_VALUE, before.revertClock.value) }
                            assertTrue(g.deleteSession(forked))
                            assertFalse(g.deleteSession(forked))
                            assertNotNull(b.credential)
                        }
                        assertEquals(DirectoryQueryFailure.EnvironmentRevoked,
                            assertIs<DirectoryValidationResult.Failure>(g.validateDirectory(q.copy(environmentId = B.value))).reason)
                    }
                    assertEquals(DirectoryQueryFailure.EnvironmentOffline, assertIs<DirectoryValidationResult.Failure>(g.validateDirectory(q)).reason)
                }
            }
        }
    }

    test("G01-G07 and G11-G28: settings CAS, snapshots, real Access, and current account owner") {
        withTimeout(65.seconds) {
            withLiveFixture(protocolVersion = TestBusinessProtocolVersion) {
                business { g ->
                    val device = g.createDeviceToken(CreateAccessDeviceToken("new frontend", AccessDeviceRole.Frontend, expiresInDays = 1))
                    val daemonDevice = g.createDeviceToken(CreateAccessDeviceToken("new daemon", AccessDeviceRole.Agent, A.value))
                    val tokens = g.listDeviceTokens()
                    assertEquals(AccessDeviceRole.Frontend, tokens.single { it.id == device.metadata.id }.role)
                    assertEquals(A.value, tokens.single { it.id == daemonDevice.metadata.id }.environmentId)
                    val raw = request("/api/access/device-tokens", bearer = operator).bodyAsText()
                    assertFalse(raw.contains(device.token))
                    assertFalse(raw.contains(daemonDevice.token))
                    assertFalse(raw.contains("hash", ignoreCase = true))
                    reported(BusinessErrorCode.INVALID_ACCESS_TARGET) { g.createDeviceToken(CreateAccessDeviceToken("bad", AccessDeviceRole.Agent)) }
                    assertTrue(g.revokeDeviceToken(" ${device.metadata.id} "))
                    assertFalse(g.revokeDeviceToken(device.metadata.id))
                    val passkeyId = "fixture-existing"
                    val store = CloudPasskeyStore(db)
                    db.transaction {
                        assertNotNull(store.insert(
                            this, passkeyId, "fixture browser key", byteArrayOf(1, 2, 3), 0L, listOf("internal"), null,
                        ))
                    }
                    assertEquals(passkeyId, g.listPasskeys().single().id)
                    val passkeyJson = request("/api/access/passkeys", bearer = operator).bodyAsText()
                    assertFalse("cose" in passkeyJson.lowercase())
                    assertFalse("publickey" in passkeyJson.lowercase())
                    assertTrue(g.deletePasskey(passkeyId))
                    assertFalse(g.deletePasskey("missing"))
                    val password = GlobalTestPassword
                    val nextPassword = "$password changed"
                    assertEquals(AccessPasswordChangeResult.WrongPassword, g.changeAccessPassword(ChangeAccessPassword("wrong", nextPassword)))
                    val cookie = cookie()
                    assertEquals(200, request("/api/settings/frontend", cookie = cookie).status.value)
                    assertEquals(AccessPasswordChangeResult.Changed, g.changeAccessPassword(ChangeAccessPassword(password, nextPassword)))
                    assertError(BusinessErrorCode.UNAUTHENTICATED, request("/api/settings/frontend", cookie = cookie))
                    val nextCookie = cookie()
                    g.logoutAllBrowserSessions()
                    assertError(BusinessErrorCode.UNAUTHENTICATED, request("/api/settings/backend", cookie = nextCookie))
                    assertEquals(200, request("/api/settings/backend", bearer = operator).status.value)

                    val beforeFrontend = g.getFrontendSettings()
                    val beforeBackend = g.getSettings()
                    assertEquals(beforeFrontend, g.getFrontendSettingsFlow().first())
                    assertEquals(beforeBackend, g.getSettingsFlow().first())
                    val changedFrontend = beforeFrontend.copy(newLineKey = NewLineKey.entries.first { it != beforeFrontend.newLineKey })
                    assertTrue(g.compareAndSetFrontendSettings(beforeFrontend, changedFrontend))
                    assertEquals(changedFrontend, g.getFrontendSettingsFlow().first())
                    assertEquals(beforeBackend, g.getSettings())
                    assertFalse(g.compareAndSetFrontendSettings(beforeFrontend, changedFrontend))
                    reported(BusinessErrorCode.INVALID_SETTINGS) {
                        g.compareAndSetFrontendSettings(changedFrontend, changedFrontend.copy(hooks = listOf(
                            NotificationHook("invalid frontend type", setOf(NotificationHookType.AskUserCreated), "true", "env-1"),
                        )))
                    }
                    val changedBackend = beforeBackend.copy(
                        sessionTitle = beforeBackend.sessionTitle.copy(
                            model = io.github.stream29.kodex.openai.OpenAiModelId("title-model-fixture"),
                        ),
                    )
                    assertTrue(g.compareAndSetSettings(beforeBackend, changedBackend))
                    assertTrue(g.compareAndSetSettings(changedBackend, changedBackend))
                    assertEquals(changedBackend, g.getSettingsFlow().first())
                    assertEquals(changedFrontend, g.getFrontendSettings())
                    assertFalse(g.compareAndSetSettings(beforeBackend, changedBackend))
                    reported(BusinessErrorCode.INVALID_SETTINGS) {
                        g.compareAndSetSettings(changedBackend,
                            changedBackend.copy(mcpServers = mapOf(
                                "settings" to McpServerConfiguration.StreamableHttp("http://127.0.0.1:1/mcp", enabled = false),
                            )))
                    }
                    assertEquals(changedBackend, g.getSettings())
                    assertEquals(g.getProviderCatalogs(), g.getProviderCatalogsFlow().first())
                    val blank = request("/api/providers/missing/usage/consume-reset", HttpMethod.Post, bearer = operator, body = """{"creditId":" "}""", nonce = nonce())
                    assertError(BusinessErrorCode.INVALID_REQUEST, blank)
                    assertEquals(FrontendErrorAdmission.Admitted, g.reportFrontendError(null))
                    assertError(BusinessErrorCode.REQUEST_TOO_LARGE, request("/api/frontend-errors", HttpMethod.Post,
                        bearer = operator, body = """{"message":"${"中".repeat(2731)}"}""", nonce = nonce()))
                    val providers = g.listProviders()
                    assertEquals("Test Responses Provider", providers.single().label)
                    assertEquals(providers, g.getProvidersFlow().first())
                    reported(BusinessErrorCode.CREDENTIAL_NOT_FOUND) {
                        g.updateProvider(UpdateProviderRequest(id = "missing-credential-id", expectedGeneration = 0L, label = "Updated"))
                    }
                    assertFalse(g.deleteProvider("missing-credential-id"))
                    assertEquals(providers, g.getProvidersFlow().first())
                }
            }
        }
    }

    test("HTTP and CLI parity, SQL, cross-agent schedules, and individual MCP cancellation") {
        withTimeout(75.seconds) {
            withLiveFixture(protocolVersion = TestBusinessProtocolVersion) {
                withGlobalMcpTestPeer { peer ->
                    daemon(A, "auth-probe") { a ->
                        business { g ->
                            val owner = g.spawnTestSession(shared, A.value)
                            val other = g.spawnTestSession(shared, A.value)
                            val current = g.getSettings()
                            val configured = mapOf(
                                "fixture-http" to McpServerConfiguration.StreamableHttp(
                                    peer.url, headers = mapOf("Fixture-Header" to McpSecret("only-test-data"))),
                                "fixture-stdio" to McpServerConfiguration.Stdio(command = "fixture-stdio-not-spawned", environmentId = A.value, enabled = false),
                                "fixture-logout" to McpServerConfiguration.StreamableHttp(peer.url, enabled = false,
                                    oauth = McpOAuthConfiguration.Uninitialized(McpOAuthClient(clientId = "fixture"))),
                            )
                            assertTrue(g.compareAndSetSettings(current, current.copy(mcpServers = configured)))
                            val servers = withTimeout(10.seconds) {
                                g.getMcpServersFlow().first { states ->
                                    states.any { it.serverName == "fixture-http" && it.connection == McpClientState.Healthy && it.toolCount == 1 }
                                }
                            }
                            assertEquals(servers, g.getMcpServers())
                            assertEquals(listOf("Fixture-Header"), servers.single { it.serverName == "fixture-http" }.headerNames)
                            g.logoutMcpServer("fixture-logout")
                            assertEquals(configured.getValue("fixture-logout"), g.getSettings().mcpServers.getValue("fixture-logout"))
                            reported(BusinessErrorCode.MCP_SERVER_NOT_FOUND) { g.logoutMcpServer("missing") }
                            reported(BusinessErrorCode.MCP_SERVER_NOT_FOUND) { g.setMcpServerEnabled("missing", true) }

                            val cookie = cookie()
                            assertError(BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER,
                                request("/api/agent-sql/query", HttpMethod.Post, cookie = cookie,
                                    body = BusinessJson.encode(io.github.stream29.kodex.rpc.contract.http.BusinessRequests.QuerySql.serializer(),
                                        io.github.stream29.kodex.rpc.contract.http.BusinessRequests.QuerySql(sql))))
                            assertError(BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER, request("/api/agent-sql/schema", cookie = cookie))
                            val answer = g.queryAgentSql(sql)
                            assertNull(answer.error)
                            assertEquals("9007199254740997", answer.rows!!.single().single().jsonObject.getValue("value").jsonPrimitive.content)
                            assertNotNull(g.queryAgentSql("delete from agent_commits").error)
                            assertTrue(g.getAgentSqlSchema().relations.isNotEmpty())

                            // This listener does not mount the separately tested OAuth domain.
                            val every = GlobalBusinessRoutes.all.filter { it.id.startsWith('G') && it.id !in setOf("G25", "G27") }
                            val sampleOpaqueRef = "AAAAAAAAAAAAAAAAAAAAAA"
                            for (route in every) {
                                val method = if (route.method == BusinessHttpMethod.GET) HttpMethod.Get else HttpMethod.Post
                                val path = route.pathTemplate
                                    .replace("{ref}", sampleOpaqueRef)
                                    .replace(Regex("\\{[^}]+}"), owner.value.toString())
                                assertError(BusinessErrorCode.UNAUTHENTICATED, request(path, method))
                                assertError(BusinessErrorCode.FORBIDDEN, request(path, method, bearer = a.credential))
                            }
                            assertEquals(404, request("/api/oauth/attempts", HttpMethod.Post, bearer = operator).status.value)

                            liveCliBusiness(owner, A) { restricted, token ->
                                assertEquals(g.getProviderCatalogs(), restricted.getProviderCatalogs())
                                assertEquals(restricted.getProviderCatalogs(), restricted.getProviderCatalogsFlow().first())
                                assertTrue(restricted.getEnvironments().any { it.environmentId == A })
                                assertTrue(restricted.getEnvironmentsFlow().first().any { it.environmentId == A })
                                val cliConnect = restricted.createEnvironmentConnectCommand(EnvironmentConnectRequest("live-cli-paired"))
                                assertEquals("live-cli-paired", cliConnect.displayName)
                                val one = restricted.getMcpServers()
                                assertEquals(one, restricted.getMcpServersFlow().first())
                                assertEquals(g.getMcpServers(), one)
                                assertEquals(g.getAgentSqlSchema(), restricted.getAgentSqlSchema())
                                assertEquals("fixture-stdio-not-spawned", one.single { it.serverName == "fixture-stdio" }.stdioCommand)
                                assertTrue(restricted.isRootAgent(owner))
                                assertTrue(restricted.isRootAgent(other))
                                val created = createDelaySchedule(owner, 600, "fixture own", token)
                                val foreign = createDelaySchedule(other, 600, "fixture other")
                                val ownRecord = cliSchedules(owner, token).single()
                                assertEquals(created.scheduleId, ownRecord.scheduleId)
                                assertEquals(created.description, ownRecord.description)
                                assertEquals(owner, ownRecord.agentId)
                                // PostgreSQL timestamptz rounds to microseconds; the original create receipt uses Clock.
                                assertTrue(kotlin.math.abs((created.triggerAt - ownRecord.triggerAt).inWholeNanoseconds) <= 1_000)
                                assertEquals(foreign.scheduleId, cliSchedules(other, token).single().scheduleId)
                                for (id in listOf(foreign.scheduleId, created.scheduleId)) {
                                    assertEquals(CliScheduleDeleteOutput(id, deleted = true),
                                        productionCli("schedule", "delete", id.toString(), token = token).decode(CliScheduleDeleteOutput.serializer()))
                                }
                                assertTrue(cliSchedules(other).isEmpty())
                                productionCli("schedule", "delete", created.scheduleId.toString(), token = token)
                                    .assertBusinessError(BusinessErrorCode.SCHEDULE_NOT_FOUND)
                                productionCli("schedule", "create", "--agent", owner.value.toString(), "--cron", "invalid", "-d", "invalid cron")
                                    .assertCliRejected(2)
                                productionCli("schedule", "create", "--agent", missing.value.toString(), "--delay-seconds", "600", "-d", "missing agent")
                                    .assertCliRejected()
                                assertTrue(g.listAllSchedules().isEmpty())

                                assertContains(productionCli("tool", "list", token = token).requireSuccess(), "kodex fixture-http\t")
                                val commands = TestCloudCliCommands(http, oldHttp, token, protocolVersion)
                                assertEquals(listOf("probe"), commands.mcpStatus("fixture-http").tools.map { it.toolName })
                                suspend fun probeTool(): String =
                                    productionCli("fixture-http", "probe", token = token).decode(CallToolResult.serializer())
                                        .content.single().jsonObject.getValue("text").jsonPrimitive.content
                                assertEquals("fixture-ok", probeTool())
                                assertContains(productionCli("fixture-http", "missing", token = token).assertCliRejected(2), "Unknown tool 'missing'")
                                assertContains(productionCli("fixture-stdio", "probe", token = token).assertCliRejected(), "is disabled")
                                coroutineScope {
                                    val tool = async { productionCli("fixture-http", "probe", "--json", peer.slowArgument.toString(), token = token) }
                                    peer.entered.await()
                                    tool.cancelAndJoin()
                                    val cancelledCallId = withTimeout(8.seconds) { peer.cancelled.await() }
                                    assertEquals(peer.entered.await(), cancelledCallId)
                                }
                                assertEquals("fixture-ok", probeTool())
                            }
                            g.reconnectMcpServer("fixture-http")
                            assertFalse(g.setMcpServerEnabled("fixture-http", false).enabled)
                            withTimeout(8.seconds) {
                                // The configuration receipt is separate from the async runtime inventory.
                                g.getMcpServersFlow().first { states ->
                                    states.any { it.serverName == "fixture-http" && !it.enabled && it.toolCount == 0 }
                                }
                            }
                            reported(BusinessErrorCode.MCP_SERVER_DISABLED) { g.reconnectMcpServer("fixture-http") }
                            assertTrue(g.getSettings().mcpServers.containsKey("fixture-http"))
                            assertTrue(TestCloudCliCommands(http, oldHttp, operator, protocolVersion).mcpStatus("fixture-http").tools.isEmpty())
                            assertContains(productionCli("fixture-http", "probe").assertCliRejected(), "is disabled")
                        }
                    }
                }
            }
        }
    }

    test("native CLI exercises environment list, session and agent spawn, event await, and root-only schedules") {
        val cliBinary = requireCloudTestCli()
        val executable = File(cliBinary).canonicalFile
        check(executable.canExecute()) { "KODEX_TEST_CLOUD_CLI must point to a built native kodex executable" }
        withTimeout(90.seconds) {
            withLiveFixture(protocolVersion = TestBusinessProtocolVersion) {
                val homeDir = Files.createTempDirectory("kodex-cli-live-home-").toFile()
                val parentLease = TurnLeaseId("native-cli-parent")
                var leasedParent: AgentId? = null
                try {
                    suspend fun execCli(
                        args: List<String>,
                        token: String = operator,
                        extraEnv: Map<String, String> = emptyMap(),
                        stdinText: String = "",
                    ): Triple<Int, String, String> = withContext(Dispatchers.IO) {
                        val pb = ProcessBuilder(listOf(executable.absolutePath) + args)
                        pb.environment().apply {
                            put("HOME", homeDir.absolutePath)
                            put("KODEX_HOME", homeDir.absolutePath)
                            put("KODEX_BACKEND_URL", oldHttp)
                            put("KODEX_BACKEND_TOKEN", token)
                            remove("KODEX_AUTH_CONFIG")
                            remove("KODEX_LAUNCHER_BIN")
                            remove("KODEX_AGENT_ID")
                            remove("KODEX_INVOCATION_ID")
                            putAll(extraEnv)
                        }
                        val process = pb.start()
                        process.outputStream.bufferedWriter().use { it.write(stdinText) }
                        val stdout = process.inputStream.bufferedReader().readText()
                        val stderr = process.errorStream.bufferedReader().readText()
                        val exit = process.waitFor()
                        Triple(exit, stdout, stderr)
                    }

                    business { g ->
                        // Register an offline daemon (connected briefly then cleanly shut down) + a revoked tombstone.
                        daemon(B, "offline-host") {}
                        val tombstoneId = EnvironmentId("tombstone-id")
                        // Legacy revoked rows had the raw ID as their display name. Revoking
                        // an unenrolled token alone no longer creates an environment row.
                        daemon(tombstoneId, tombstoneId.value) {}
                        assertTrue(g.revokeEnvironment(tombstoneId))

                        daemon(A, "host-a") {
                            // 1. Operator `kodex environment list`: Online + Offline + Tombstone, no raw environment IDs leaked.
                            val (listExit, listOut, listErr) = execCli(listOf("environment", "list"))
                            assertEquals(0, listExit, "stderr=$listErr stdout=$listOut")
                            assertFalse(A.value in listOut)
                            assertFalse(B.value in listOut)
                            assertFalse(tombstoneId.value in listOut)
                            val rows = Json.parseToJsonElement(listOut).jsonArray.map { it.jsonObject }
                            val hostARow = rows.single { it["env_name"]?.jsonPrimitive?.content == "host-a" }
                            assertEquals("online", hostARow["status"]?.jsonPrimitive?.content)
                            assertEquals(null, hostARow["cwd_unusable_reason"]?.let { el -> if (el.jsonPrimitive.isString) el.jsonPrimitive.content else null })
                            val offlineRow = rows.single { it["env_name"]?.jsonPrimitive?.content == "offline-host" }
                            assertEquals("offline", offlineRow["status"]?.jsonPrimitive?.content)
                            val tombstoneRow = rows.single { it["status"]?.jsonPrimitive?.content == "revoked" }
                            assertTrue(tombstoneRow["env_name"]?.jsonPrimitive?.isString != true)
                            assertEquals("name_unavailable", tombstoneRow["cwd_unusable_reason"]?.jsonPrimitive?.content)

                            // The native CLI hits the production listener and reads the retained terminal event.
                            val terminal = g.spawnEnvironmentTerminal(
                                EnvironmentTerminalSpawnRequest("host-a", "exit 7", cwd = "/work", timeoutSeconds = 5L, tty = false, login = false),
                            )
                            val eventId = "terminal:${terminal.ref.value}:exited"
                            val (awaitExit, awaitOut, awaitErr) = execCli(listOf("event", "await", "--event", eventId, "--timeout", "5"))
                            assertEquals(0, awaitExit, "stderr=$awaitErr stdout=$awaitOut")
                            val awaited = Json.parseToJsonElement(awaitOut.lineSequence().single { it.isNotBlank() }).jsonObject
                            assertEquals("occurred", awaited.getValue("type").jsonPrimitive.content)
                            assertEquals(eventId, awaited.getValue("event_id").jsonPrimitive.content)
                            assertEquals("7", awaited.getValue("payload").jsonObject.getValue("body").jsonObject.getValue("exit_code").jsonPrimitive.content)

                            // 2. Operator `kodex session spawn --cwd <env_name>:<path>` & negative validations.
                            val (badFlagExit, _, badFlagErr) = execCli(listOf("session", "spawn", "--env-id", A.value))
                            assertNotEquals(0, badFlagExit)
                            assertTrue(badFlagErr.isNotBlank())

                            val (tombSpawnExit, _, tombSpawnErr) = execCli(
                                listOf("session", "spawn", "--cwd", "${tombstoneId.value}:/work/shared/host-a"),
                            )
                            assertNotEquals(0, tombSpawnExit)
                            assertEquals(
                                "unknown_environment",
                                Json.parseToJsonElement(tombSpawnErr).jsonObject.getValue("error").jsonObject.getValue("code").jsonPrimitive.content,
                            )

                            val (rawIdExit, _, rawIdErr) = execCli(
                                listOf("session", "spawn", "--cwd", "${A.value}:/work/shared/host-a"),
                            )
                            assertNotEquals(0, rawIdExit)
                            assertEquals(
                                "unknown_environment",
                                Json.parseToJsonElement(rawIdErr).jsonObject.getValue("error").jsonObject.getValue("code").jsonPrimitive.content,
                            )

                            val (spawnExit, spawnOut, spawnErr) = execCli(
                                listOf("session", "spawn", "--cwd", "host-a:/work/shared/host-a"),
                            )
                            assertEquals(0, spawnExit, "stderr=$spawnErr stdout=$spawnOut")
                            val spawnEnvelope = Json.parseToJsonElement(spawnOut).jsonObject
                            assertTrue(spawnEnvelope.getValue("ok").jsonPrimitive.boolean)
                            val rootAgentId = AgentId(spawnEnvelope.getValue("result").jsonObject.getValue("root_agent_id").jsonPrimitive.int)
                            assertEquals(A.value, services.sessionRepository.getAgentCwd(rootAgentId)?.environmentId)
                            assertEquals(
                                rootAgentId,
                                g.listUnifiedSessionsInGroup(UnifiedSessionGroupQuery(A.value, "/work/shared/host-a")).entries.single().rootAgentId,
                            )

                            // 3. AgentCli can list environments and issue connect commands, while destructive environment remove remains forbidden and `agent spawn` honors parent binding.
                            val cli = restricted(rootAgentId, A)
                            val callerInvocation = services.sessionRepository.openSessions.value.getValue(rootAgentId).runtime.invocationId
                            services.sessionRepository.turnStore.startTurn(rootAgentId, parentLease)
                            leasedParent = rootAgentId
                            val cliEnv = mapOf(
                                "KODEX_AGENT_ID" to rootAgentId.value.toString(),
                                "KODEX_INVOCATION_ID" to callerInvocation,
                            )
                            val (cliEnvExit, cliEnvOut, cliEnvErr) = execCli(listOf("environment", "list"), token = cli.plaintextToken, extraEnv = cliEnv)
                            assertEquals(0, cliEnvExit, "stderr=$cliEnvErr stdout=$cliEnvOut")
                            assertTrue(Json.parseToJsonElement(cliEnvOut).jsonArray.any {
                                it.jsonObject["env_name"]?.jsonPrimitive?.content == "host-a"
                            })

                            val (cliConnectExit, cliConnectOut, cliConnectErr) = execCli(
                                listOf("environment", "connect", "--name", "agent-paired"),
                                token = cli.plaintextToken,
                                extraEnv = cliEnv,
                            )
                            assertEquals(0, cliConnectExit, "stderr=$cliConnectErr stdout=$cliConnectOut")
                            assertContains(cliConnectOut, "connect.sh")

                            val (cliRemoveExit, cliRemoveOut, cliRemoveErr) = execCli(
                                listOf("environment", "remove", "--name", "host-a"),
                                token = cli.plaintextToken,
                                extraEnv = cliEnv,
                            )
                            assertNotEquals(0, cliRemoveExit)
                            assertEquals("", cliRemoveOut.trim())
                            assertTrue(cliRemoveErr.isNotBlank())

                            val (childOkExit, childOkOut, childOkErr) = execCli(
                                args = listOf("agent", "spawn", "--name", "cli-child", "--cwd", "host-a:/work/shared/host-a", "--stdin"),
                                token = cli.plaintextToken,
                                extraEnv = cliEnv,
                                stdinText = "hello from native cli",
                            )
                            assertEquals(0, childOkExit, "stderr=$childOkErr stdout=$childOkOut")
                            val childEnvelope = Json.parseToJsonElement(childOkOut).jsonObject
                            assertTrue(childEnvelope.getValue("ok").jsonPrimitive.boolean)
                            val childAgentId = AgentId(childEnvelope.getValue("result").jsonObject.getValue("agent_id").jsonPrimitive.int)
                            val (scheduleExit, scheduleOut, scheduleErr) = execCli(listOf(
                                "schedule", "create", "--agent", childAgentId.value.toString(), "--delay-seconds", "600", "-d", "not allowed",
                            ))
                            assertEquals(1, scheduleExit)
                            assertTrue(scheduleOut.isBlank(), scheduleOut)
                            assertTrue(scheduleErr.isNotBlank())
                            assertTrue(g.listAllSchedules().none { it.record.agentId == childAgentId })
                            val childWsResp = http.request("$oldHttp/api/agents/${childAgentId.value}/workspace") {
                                header("X-Kodex-Protocol", protocolVersion)
                                header(HttpHeaders.Authorization, "Bearer $operator")
                            }
                            assertEquals(200, childWsResp.status.value)
                            assertEquals(
                                AgentCwd(A.value, "/work/shared/host-a"),
                                BusinessJson.decode(AgentCwd.serializer(), childWsResp.bodyAsText().encodeToByteArray()),
                            )

                            val (childBadExit, _, childBadErr) = execCli(
                                args = listOf("agent", "spawn", "--name", "cli-child-wrong", "--cwd", "offline-host:/work/shared/host-a", "--stdin"),
                                token = cli.plaintextToken,
                                extraEnv = cliEnv,
                                stdinText = "should reject",
                            )
                            assertNotEquals(0, childBadExit)
                            val childErr = Json.parseToJsonElement(childBadErr).jsonObject.getValue("error").jsonObject
                            assertEquals("environment_offline", childErr.getValue("code").jsonPrimitive.content)
                            assertEquals("rejected", childErr.getValue("outcome").jsonPrimitive.content)
                            assertFalse("host-a" in childBadErr)
                            assertFalse(A.value in childBadErr)
                        }
                    }
                } finally {
                    try {
                        leasedParent?.let { services.sessionRepository.turnStore.releaseAndWake(it, parentLease) }
                    } finally {
                        homeDir.deleteRecursively()
                    }
                }
            }
        }
    }
}

private suspend fun GlobalLiveFixture.liveCliBusiness(
    agent: AgentId,
    environment: EnvironmentId,
    block: suspend CoroutineScope.(GlobalBusiness, String) -> Unit,
) {
    val turnStore = services.sessionRepository.turnStore
    val lease = TurnLeaseId("global-cli-fixture")
    turnStore.startTurn(agent, lease)
    try {
        val token = restricted(agent, environment).plaintextToken
        business(token) { block(it, token) }
    } finally {
        withContext(NonCancellable) { turnStore.releaseAndWake(agent, lease) }
    }
}

private suspend fun GlobalLiveFixture.createDelaySchedule(
    agent: AgentId,
    seconds: Int,
    description: String,
    token: String = operator,
): ScheduleRecord = productionCli("schedule", "create", "--agent", agent.value.toString(), "--delay-seconds", seconds.toString(),
    "-d", description, token = token).decode(ScheduleRecord.serializer())

private suspend fun GlobalLiveFixture.cliSchedules(agent: AgentId, token: String = operator): List<ScheduleRecord> =
    productionCli("schedule", "list", "--agent", agent.value.toString(), token = token).decode(ListSerializer(ScheduleRecord.serializer()))

private suspend fun GlobalLiveFixture.sessionCatalogIds(includeArchived: Boolean = false): List<AgentId> {
    val args = if (includeArchived) arrayOf("session", "list", "--include-archived") else arrayOf("session", "list")
    return CliJson.decodeFromJsonElement(CliSessionCatalogOutput.serializer(), productionCli(*args).operationResult()).sessions.map { it.rootAgentId }
}

private suspend fun GlobalLiveFixture.productionCli(vararg args: String, token: String = operator): TestCloudCliReply =
    TestCloudCliCommands(http, oldHttp, token, protocolVersion).run(*args)

private fun TestCloudCliReply.assertCliRejected(expectedExit: Int = 1): String = body.also {
    assertEquals(expectedExit, exitCode, it)
    assertTrue(it.isNotBlank())
}

private suspend inline fun reported(code: BusinessErrorCode, call: () -> Unit) {
    val failure = assertFailsWith<BusinessCallException> { call() }
    assertEquals(code, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
}

private suspend fun assertError(code: BusinessErrorCode, response: HttpResponse) {
    assertEquals(code.status, response.status.value)
    assertEquals(code, BusinessJson.decode(BusinessError.serializer(), response.bodyAsText().encodeToByteArray()).code)
}

private suspend fun GlobalLiveFixture.request(
    path: String,
    method: HttpMethod = HttpMethod.Get,
    bearer: String? = null,
    cookie: String? = null,
    body: String? = null,
    nonce: String? = null,
): HttpResponse = http.request(origin + path) {
    this.method = method
    bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
    header("X-Kodex-Protocol", protocolVersion)
    cookie?.let {
        header(HttpHeaders.Cookie, it)
        header(HttpHeaders.Origin, origin)
    }
    nonce?.let { header(BusinessCommandNonceHeader, it) }
    body?.let { contentType(ContentType.Application.Json); setBody(it) }
}

private fun nonce(): String = "${Clock.System.now().toEpochMilliseconds()}.${UUID.randomUUID()}"

private fun percentiles(values: List<Long>): String {
    val sorted = values.sorted()
    fun nth(p: Double) = sorted[(ceil(sorted.size * p).toInt() - 1).coerceIn(sorted.indices)]
    return "n=${values.size} p50=${nth(.50)} p95=${nth(.95)} p99=${nth(.99)}"
}
