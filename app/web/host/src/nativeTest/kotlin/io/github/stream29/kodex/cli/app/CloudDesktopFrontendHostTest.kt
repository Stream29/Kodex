@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.cli.settings.KodexAuthSource
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.createBuiltInLocalEnvironmentDescriptor
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpCodexImportCandidate
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.client.RpcWireSerializers
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.local.ActiveRpcPeer
import io.github.stream29.kodex.rpc.local.ManagedFrontendRpcConnection
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.ContextPathQuery
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission
import io.github.stream29.kodex.rpc.models.GeneratedImageArtifact
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.OAuthLoginEvent
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.ShellSessionState
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.websocket.WebSocketRpcTransport
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.Source
import kotlinx.io.files.Path
import kotlinx.io.writeString
import kotlinx.rpc.krpc.client.InitializedKrpcClient
import kotlinx.rpc.krpc.rpcClientConfig
import kotlinx.rpc.krpc.rpcServerConfig
import kotlinx.rpc.krpc.serialization.json.json
import kotlinx.rpc.krpc.server.KrpcServer
import kotlinx.rpc.registerService
import kotlinx.rpc.withService
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private fun stringSource(text: String): Source = Buffer().apply { writeString(text) }

private fun sampleAssets(): Map<String, String> = mapOf(
    "index.html" to "<!doctype html><html><body>Kodex Desktop</body></html>",
    "kodex-web.js" to "console.log('kodex');",
    "kodex-web.wasm" to "wasm-bytes",
    "styles/app.css" to "body { margin: 0; }",
    "icons/logo.svg" to "<svg/>",
    "manifest.json" to """{"name":"kodex"}""",
)

private fun openSampleAsset(path: String): Source? = sampleAssets()[path]?.let(::stringSource)

private fun sampleSettings(authSource: KodexAuthSource = KodexAuthSource.Codex): BackendSettings =
    BackendSettings(
        authSource = authSource,
        shell = Shell(ShellType.Sh, Path("/bin/sh")),
        contextSources = AgentContextSourceSettings(),
        newSession = KodexNewSessionSettings(),
        sessionTitle = SessionTitleSettings(),
        mcpServers = emptyMap(),
    )

private class FakeUpstreamGlobalRpc : GlobalRpc {
    val settingsFlow = MutableStateFlow(sampleSettings(KodexAuthSource.Codex))
    val createdSessions = mutableListOf<Pair<Path, String>>()
    val environmentsFlow = MutableStateFlow(
        listOf(
            createBuiltInLocalEnvironmentDescriptor(OsPlatform.Linux, "cloud-host"),
            EnvironmentDescriptor(
                environmentId = EnvironmentId("mac-laptop"),
                displayName = "MacBook Pro",
                osPlatform = OsPlatform.Macos,
                hostname = "mbp.local",
                capabilities = EnvironmentCapabilities(capabilities = emptySet()),
                status = EnvironmentStatus.Online,
            ),
        ),
    )
    var nextAgentId = 10
    private val sessionEnvs = mutableMapOf<AgentId, String>()
    val groups = mutableListOf(
        SessionGroupSummary(
            cwd = "/workspace/demo",
            groupNonce = 7L,
            latestUpdatedAt = Instant.fromEpochMilliseconds(1_700_000_000_000L),
            hasRunning = false,
            hasUnarchived = true,
            environmentId = "local",
        ),
        SessionGroupSummary(
            cwd = "/workspace/demo",
            groupNonce = 3L,
            latestUpdatedAt = Instant.fromEpochMilliseconds(1_700_000_050_000L),
            hasRunning = false,
            hasUnarchived = true,
            environmentId = "mac-laptop",
        ),
    )

    override suspend fun getSettings(): BackendSettings = settingsFlow.value
    override fun getSettingsFlow(): Flow<BackendSettings> = settingsFlow.asStateFlow()
    override suspend fun getEnvironments(): List<EnvironmentDescriptor> = environmentsFlow.value
    override fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> = environmentsFlow.asStateFlow()
    override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        if (environmentId == BuiltInLocalEnvironmentId) return false
        var changed = false
        environmentsFlow.value = environmentsFlow.value.map { desc ->
            if (desc.environmentId == environmentId && desc.status != EnvironmentStatus.Revoked) {
                changed = true
                desc.copy(status = EnvironmentStatus.Revoked)
            } else {
                desc
            }
        }
        return changed
    }
    override suspend fun getSessionEnvironmentId(rootAgentId: AgentId): String =
        sessionEnvs[rootAgentId] ?: "local"
    override suspend fun createSession(cwd: Path, environmentId: String): AgentId {
        val id = AgentId(nextAgentId++)
        createdSessions += cwd to environmentId
        sessionEnvs[id] = environmentId
        return id
    }
    override suspend fun listSessionGroups(): List<SessionGroupSummary> = groups.toList()
    override fun getSessionGroupNonceFlow(cwd: String?, environmentId: String): Flow<Long> =
        MutableStateFlow(if (environmentId == "mac-laptop") 3L else 7L)
    override suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String,
    ): SessionGroupPage = SessionGroupPage(
        cwd = cwd,
        groupNonce = if (environmentId == "mac-laptop") 3L else 7L,
        entries = sessionEnvs.entries
            .filter { (_, env) -> env == environmentId }
            .map { (id, env) -> SessionCatalogEntry(rootAgentId = id, environmentId = env) },
        hiddenCount = 0,
        environmentId = environmentId,
    )

    override suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult = error("unused")
    override suspend fun listDirectories(query: DirectoryQuery): DirectoryListResult = error("unused")
    override suspend fun evaluateContextPaths(query: ContextPathQuery): ContextPathEvaluation = error("unused")
    override suspend fun getFrontendSettings(): CliFrontendSettings = error("unused")
    override fun getFrontendSettingsFlow(): Flow<CliFrontendSettings> = error("unused")
    override suspend fun compareAndSetFrontendSettings(expect: CliFrontendSettings, update: CliFrontendSettings): Boolean = error("unused")
    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean = error("unused")
    override suspend fun getModels(): List<ModelInfo> = error("unused")
    override fun getModelsFlow(): Flow<List<ModelInfo>> = error("unused")
    override suspend fun getAuthentication(): SettingsAuthenticationState = error("unused")
    override fun getAuthenticationFlow(): Flow<SettingsAuthenticationState> = error("unused")
    override suspend fun getAccountUsage(): SettingsAccountUsageState = error("unused")
    override fun getAccountUsageFlow(): Flow<SettingsAccountUsageState> = error("unused")
    override suspend fun refreshAccountUsage(): Unit = error("unused")
    override suspend fun consumeUsageReset(creditId: String): CodexRateLimitResetOutcome = error("unused")
    override fun startOAuthLogin(target: OAuthTarget): Flow<OAuthLoginEvent> = error("unused")
    override suspend fun reportFrontendError(message: String?): FrontendErrorAdmission = error("unused")
    override suspend fun cancelOAuthLogin(attemptId: Long): Unit = error("unused")
    override suspend fun removeAuthentication(source: KodexAuthSource): Unit = error("unused")
    override suspend fun getMcpServers(): List<McpManagedServerState> = error("unused")
    override fun getMcpServersFlow(): Flow<List<McpManagedServerState>> = error("unused")
    override suspend fun reconnectMcpServer(serverName: String): Unit = error("unused")
    override suspend fun logoutMcpServer(serverName: String): Unit = error("unused")
    override suspend fun getCodexMcpSettings(): List<McpCodexImportCandidate> = error("unused")
    override suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry> = error("unused")
    override fun getSessionGroupsNonceFlow(): Flow<Long> = error("unused")
    override suspend fun isRootAgent(agentId: AgentId): Boolean = error("unused")
    override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult = error("unused")
    override suspend fun queryAgentSql(sql: String): AgentSqlQueryResult = error("unused")
    override suspend fun getAgentSqlSchema(): AgentSqlSchemaResult = error("unused")
    override suspend fun createSchedule(agentId: AgentId, triggerAt: Instant, cron: String?, description: String): ScheduleRecord = error("unused")
    override suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord> = error("unused")
    override suspend fun deleteSchedule(scheduleId: Long): Boolean = error("unused")
    override suspend fun listMcpTools(): List<McpCatalogTool> = error("unused")
    override suspend fun callMcpTool(serverName: String, toolName: String, arguments: JsonObject): CallToolResult = error("unused")
    override suspend fun archiveSession(rootAgentId: AgentId): Unit = error("unused")
    override suspend fun unarchiveSession(rootAgentId: AgentId): Unit = error("unused")
    override suspend fun forkAgent(agentId: AgentId): AgentId = error("unused")
    override suspend fun forkAgentHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long): AgentId = error("unused")
    override suspend fun deleteSession(rootAgentId: AgentId): Boolean = error("unused")
}

private class FakeUpstreamAgentRuntimeRpc : AgentRuntimeRpc {
    val pendingSteerFlow = MutableStateFlow<List<AgentCommit.Steerable>>(
        listOf(StableUserMessage(listOf(ContentItem.InputText("initial-steer")))),
    )

    override suspend fun getPendingSteer(agentId: AgentId): List<AgentCommit.Steerable> = pendingSteerFlow.value
    override fun getPendingSteerFlow(agentId: AgentId): Flow<List<AgentCommit.Steerable>> = pendingSteerFlow.asStateFlow()

    override suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult = error("unused")
    override suspend fun completeAgent(agentId: AgentId, expectedInvocationId: String?): Unit = error("unused")
    override suspend fun keepAgentAlive(agentId: AgentId): Unit = error("unused")
    override suspend fun getCacheNonce(agentId: AgentId): Long = error("unused")
    override fun getCacheNonceFlow(agentId: AgentId): Flow<Long> = error("unused")
    override suspend fun getLatestIndex(agentId: AgentId): Int = error("unused")
    override fun getLatestIndexFlow(agentId: AgentId): Flow<Int> = error("unused")
    override suspend fun countCommitsIn(agentId: AgentId, cacheNonce: Long, fromInclusive: Int, toInclusive: Int, types: Set<AgentCommitType>): Int = error("unused")
    override suspend fun getFirstCommitsIn(agentId: AgentId, cacheNonce: Long, fromInclusive: Int, toInclusive: Int, types: Set<AgentCommitType>, limit: Int): List<IndexedAgentCommit> = error("unused")
    override suspend fun getLastCommitsIn(agentId: AgentId, cacheNonce: Long, fromInclusive: Int, toInclusive: Int, types: Set<AgentCommitType>, limit: Int): List<IndexedAgentCommit> = error("unused")
    override suspend fun compareAndSetSettings(agentId: AgentId, expect: KodexAgentSettings, update: KodexAgentSettings): Boolean = error("unused")
    override suspend fun getState(agentId: AgentId): AgentStateValue = error("unused")
    override fun getStateFlow(agentId: AgentId): Flow<AgentStateValue> = error("unused")
    override fun currentFlow(agentId: AgentId, nonce: Long): Flow<ResponsesStreamEvent> = error("unused")
    override suspend fun submit(agentId: AgentId, content: List<ContentItem>, expectedInvocationId: String?): Unit = error("unused")
    override suspend fun submitAskUserAnswer(agentId: AgentId, askId: AskId, response: RequestUserInputResponse): Unit = error("unused")
    override suspend fun createAskUser(agentId: AgentId, arguments: RequestUserInputArgs): AskUserEntry = error("unused")
    override suspend fun runWebSearch(agentId: AgentId, commands: SearchCommands): SearchResponse = error("unused")
    override suspend fun generateImage(agentId: AgentId, arguments: ImageGenToolArguments): GeneratedImageArtifact = error("unused")
    override suspend fun resume(agentId: AgentId): Unit = error("unused")
    override suspend fun requestResume(agentId: AgentId): Boolean = error("unused")
    override suspend fun forcedCompact(agentId: AgentId): Int = error("unused")
    override suspend fun clearPending(agentId: AgentId): Int = error("unused")
    override suspend fun revertHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long): Unit = error("unused")
    override suspend fun getShellSessions(agentId: AgentId): Map<Int, ShellSessionState> = error("unused")
    override fun getShellSessionsFlow(agentId: AgentId): Flow<Map<Int, ShellSessionState>> = error("unused")
    override suspend fun readShellSessionOutput(agentId: AgentId, shellSessionId: Int, offset: ULong, limit: UInt, expectedRegistrationNonce: String?): StdoutSlice = error("unused")
    override suspend fun writeShellSessionStdin(agentId: AgentId, shellSessionId: Int, chars: String, closeInput: Boolean): Unit = error("unused")
    override suspend fun closeShellSession(agentId: AgentId, shellSessionId: Int, expectedRegistrationNonce: String?): Unit = error("unused")
    override suspend fun getRunningTurn(agentId: AgentId): Boolean = error("unused")
    override fun getRunningTurnFlow(agentId: AgentId): Flow<Boolean> = error("unused")
    override suspend fun cancelRunningTurn(agentId: AgentId): Unit = error("unused")
}

private suspend fun <R> withFakeUpstreamConnection(
    globalRpc: FakeUpstreamGlobalRpc,
    runtimeRpc: FakeUpstreamAgentRuntimeRpc,
    block: suspend (ManagedFrontendRpcConnection) -> R,
): R = coroutineScope {
    val upstreamServer = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
        install(ServerWebSockets)
        routing {
            webSocket("/upstream-rpc") {
                val transport = WebSocketRpcTransport(this, coroutineContext)
                try {
                    val server = object : KrpcServer(
                        rpcServerConfig { serialization { json { serializersModule = RpcWireSerializers } } },
                        transport,
                    ) {}
                    server.registerService<GlobalRpc> { globalRpc }
                    server.registerService<AgentRuntimeRpc> { runtimeRpc }
                    transport.awaitClosed()
                } finally {
                    withContext(NonCancellable) { transport.shutdown() }
                }
            }
        }
    }
    val upstreamClient = HttpClient(ClientCIO) {
        followRedirects = false
        install(ClientWebSockets)
    }
    val connection = ManagedFrontendRpcConnection()
    val connected = CompletableDeferred<Unit>()
    upstreamServer.startSuspend()
    val upstreamPort = upstreamServer.engine.resolvedConnectors().single().port
    val clientJob = launch {
        var transport: WebSocketRpcTransport? = null
        var peer: ActiveRpcPeer? = null
        try {
            val socket = upstreamClient.webSocketSession("ws://127.0.0.1:$upstreamPort/upstream-rpc")
            try {
                val opened = WebSocketRpcTransport(socket, currentCoroutineContext()).also { transport = it }
                val rpcClient = object : InitializedKrpcClient(
                    rpcClientConfig { serialization { json { serializersModule = RpcWireSerializers } } },
                    opened,
                ) {}
                val activePeer = ActiveRpcPeer(rpcClient) { opened.alive }.also { peer = it }
                connection.install(activePeer)
                connected.complete(Unit)
                opened.awaitClosed()
            } finally {
                withContext(NonCancellable) { socket.close() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            peer?.let(connection::detach)
            withContext(NonCancellable) { transport?.shutdown() }
        }
    }
    try {
        withTimeout(10_000) { connected.await() }
        block(connection)
    } finally {
        withContext(NonCancellable) {
            clientJob.cancelAndJoin()
            upstreamClient.close()
            upstreamServer.stopSuspend()
        }
    }
}

private fun parseOriginFromLaunchUrl(launchUrl: String): Pair<String, Int> {
    val withoutScheme = launchUrl.removePrefix("http://")
    val authority = withoutScheme.substringBefore('/')
    val port = authority.substringAfter(':').toInt()
    return "http://$authority" to port
}

private fun extractDesktopCookieHeader(setCookieHeaders: List<String>): String {
    val header = setCookieHeaders.first { it.startsWith("$DesktopSessionCookieName=") }
    return header.substringBefore(';')
}

val cloudDesktopFrontendHostTest by testSuite {
    test("OS CSPRNG secret generator and desktop signal hook behave safely") {
        val first = newDesktopSecret()
        val second = newDesktopSecret()
        assertTrue(first.matches(Regex("[0-9a-f]{64}")))
        assertTrue(second.matches(Regex("[0-9a-f]{64}")))
        assertNotEquals(first, second)
        installDesktopSignals()
        assertFalse(desktopStopSignalReceived())
    }

    test("single-use launch ticket issues HttpOnly SameSite=Strict cookie and rejects reuse or bad tickets") {
        val connection = ManagedFrontendRpcConnection()
        val http = HttpClient(ClientCIO) { followRedirects = false }
        try {
            withCloudDesktopFrontendHost(
                connection = connection,
                workingDirectory = "/workspace/project",
                backendLabel = "kodex.example.com:8443",
                openResource = ::openSampleAsset,
                newSecret = ::newDesktopSecret,
            ) { launchUrl ->
                val (origin, _) = parseOriginFromLaunchUrl(launchUrl)

                // Invalid and missing tickets are rejected (403) without issuing a cookie.
                val missingTicket = http.get("$origin/launch")
                assertEquals(HttpStatusCode.Forbidden, missingTicket.status)
                assertTrue(missingTicket.headers.getAll(HttpHeaders.SetCookie).orEmpty().isEmpty())

                val wrongTicket = http.get("$origin/launch?ticket=${"0".repeat(64)}")
                assertEquals(HttpStatusCode.Forbidden, wrongTicket.status)
                assertTrue(wrongTicket.headers.getAll(HttpHeaders.SetCookie).orEmpty().isEmpty())

                // Valid launch ticket succeeds ONCE with HttpOnly; SameSite=Strict; Path=/ and 302 -> /.
                val firstLaunch = http.get(launchUrl)
                assertEquals(HttpStatusCode.Found, firstLaunch.status)
                assertEquals("/", firstLaunch.headers[HttpHeaders.Location])
                val setCookies = firstLaunch.headers.getAll(HttpHeaders.SetCookie).orEmpty()
                assertTrue(setCookies.isNotEmpty(), "Expected Set-Cookie header")
                val cookieLine = setCookies.single()
                assertContains(cookieLine, "$DesktopSessionCookieName=")
                assertContains(cookieLine, "HttpOnly", ignoreCase = true)
                assertContains(cookieLine, "SameSite=Strict", ignoreCase = true)
                assertContains(cookieLine, "Path=/", ignoreCase = true)

                // Reusing the same launch ticket MUST fail with 403.
                val replay = http.get(launchUrl)
                assertEquals(HttpStatusCode.Forbidden, replay.status)
                assertTrue(replay.headers.getAll(HttpHeaders.SetCookie).orEmpty().isEmpty())
            }
        } finally {
            http.close()
        }
    }

    test("security gates enforce Origin, Host, cookie auth, protocol version, and host-owned auth boundaries") {
        val connection = ManagedFrontendRpcConnection()
        val http = HttpClient(ClientCIO) {
            followRedirects = false
            install(ClientWebSockets)
        }
        try {
            withCloudDesktopFrontendHost(
                connection = connection,
                workingDirectory = "/workspace/project",
                backendLabel = "kodex.example.com:8443",
                openResource = ::openSampleAsset,
                newSecret = ::newDesktopSecret,
            ) { launchUrl ->
                val (origin, port) = parseOriginFromLaunchUrl(launchUrl)

                // Unauthenticated /api/v1/auth/session -> 401
                val unauthSession = http.get("$origin/api/v1/auth/session")
                assertEquals(HttpStatusCode.Unauthorized, unauthSession.status)

                // Acquire valid desktop cookie via single-use /launch
                val launchReply = http.get(launchUrl)
                assertEquals(HttpStatusCode.Found, launchReply.status)
                val cookieHeader = extractDesktopCookieHeader(launchReply.headers.getAll(HttpHeaders.SetCookie).orEmpty())

                // Cross-origin Origin on /api/v1/auth/session -> 403
                val crossOriginSession = http.get("$origin/api/v1/auth/session") {
                    header(HttpHeaders.Cookie, cookieHeader)
                    header(HttpHeaders.Origin, "https://evil.example")
                }
                assertEquals(HttpStatusCode.Forbidden, crossOriginSession.status)

                // Host header mismatch -> 403
                val badHost = http.get("$origin/") {
                    header(HttpHeaders.Host, "localhost:$port")
                }
                assertEquals(HttpStatusCode.Forbidden, badHost.status)

                // POST /api/v1/auth/login & /logout -> 403 (auth is owned by desktop host)
                val loginReply = http.post("$origin/api/v1/auth/login") {
                    header(HttpHeaders.Cookie, cookieHeader)
                    header(HttpHeaders.Origin, origin)
                }
                assertEquals(HttpStatusCode.Forbidden, loginReply.status)

                val logoutReply = http.post("$origin/api/v1/auth/logout") {
                    header(HttpHeaders.Cookie, cookieHeader)
                    header(HttpHeaders.Origin, origin)
                }
                assertEquals(HttpStatusCode.Forbidden, logoutReply.status)

                // WS /rpc/v1 cross-origin -> 403
                val wsCrossOrigin = http.get("$origin/rpc/v1?protocol=$BackendBusinessProtocol") {
                    header(HttpHeaders.Cookie, cookieHeader)
                    header(HttpHeaders.Origin, "https://evil.example")
                }
                assertEquals(HttpStatusCode.Forbidden, wsCrossOrigin.status)

                // WS /rpc/v1 missing Origin -> 403
                val wsMissingOrigin = http.get("$origin/rpc/v1?protocol=$BackendBusinessProtocol") {
                    header(HttpHeaders.Cookie, cookieHeader)
                }
                assertEquals(HttpStatusCode.Forbidden, wsMissingOrigin.status)

                // WS /rpc/v1 unauthenticated -> 401
                val wsUnauth = http.get("$origin/rpc/v1?protocol=$BackendBusinessProtocol") {
                    header(HttpHeaders.Origin, origin)
                }
                assertEquals(HttpStatusCode.Unauthorized, wsUnauth.status)

                // WS /rpc/v1 wrong protocol -> 426
                val wsBadProto = http.get("$origin/rpc/v1?protocol=0.0.1") {
                    header(HttpHeaders.Cookie, cookieHeader)
                    header(HttpHeaders.Origin, origin)
                }
                assertEquals(HttpStatusCode.UpgradeRequired, wsBadProto.status)

                // WS /rpc/v1 missing protocol -> 426
                val wsNoProto = http.get("$origin/rpc/v1") {
                    header(HttpHeaders.Cookie, cookieHeader)
                    header(HttpHeaders.Origin, origin)
                }
                assertEquals(HttpStatusCode.UpgradeRequired, wsNoProto.status)
            }
        } finally {
            http.close()
        }
    }

    test("embedded static assets enforce safe paths, MIME types, and strict loopback-only CSP") {
        val connection = ManagedFrontendRpcConnection()
        val http = HttpClient(ClientCIO) { followRedirects = false }
        try {
            withCloudDesktopFrontendHost(
                connection = connection,
                workingDirectory = "/workspace/project",
                backendLabel = "kodex.example.com:8443",
                openResource = ::openSampleAsset,
                newSecret = ::newDesktopSecret,
            ) { launchUrl ->
                val (origin, port) = parseOriginFromLaunchUrl(launchUrl)

                val root = http.get("$origin/")
                assertEquals(HttpStatusCode.OK, root.status)
                assertContains(root.headers[HttpHeaders.ContentType].orEmpty(), "text/html")
                assertEquals("no-store", root.headers[HttpHeaders.CacheControl])
                assertEquals("nosniff", root.headers["X-Content-Type-Options"])
                val csp = assertNotNull(root.headers["Content-Security-Policy"])
                assertContains(csp, "default-src 'self' 'wasm-unsafe-eval';")
                assertContains(csp, "connect-src 'self' ws://127.0.0.1:$port;")
                assertContains(root.bodyAsText(), "Kodex Desktop")

                val js = http.get("$origin/kodex-web.js")
                assertEquals(HttpStatusCode.OK, js.status)
                assertContains(js.headers[HttpHeaders.ContentType].orEmpty(), "javascript")

                val wasm = http.get("$origin/kodex-web.wasm")
                assertEquals(HttpStatusCode.OK, wasm.status)
                assertContains(wasm.headers[HttpHeaders.ContentType].orEmpty(), "application/wasm")

                val css = http.get("$origin/styles/app.css")
                assertEquals(HttpStatusCode.OK, css.status)
                assertContains(css.headers[HttpHeaders.ContentType].orEmpty(), "text/css")

                val svg = http.get("$origin/icons/logo.svg")
                assertEquals(HttpStatusCode.OK, svg.status)
                assertContains(svg.headers[HttpHeaders.ContentType].orEmpty(), "image/svg+xml")

                val json = http.get("$origin/manifest.json")
                assertEquals(HttpStatusCode.OK, json.status)
                assertContains(json.headers[HttpHeaders.ContentType].orEmpty(), "application/json")

                // Path traversal & missing assets rejected with 404
                assertEquals(HttpStatusCode.NotFound, http.get("$origin/missing.js").status)
                assertEquals(HttpStatusCode.NotFound, http.get("$origin/%2e%2e/secret.txt").status)
                assertFalse(frontendAssetPath("../etc/passwd"))
                assertFalse(frontendAssetPath("/index.html"))
                assertFalse(frontendAssetPath("a\u0000b.js"))
                assertFalse(frontendAssetPath("a\\b.js"))
            }
        } finally {
            http.close()
        }
    }

    test("full two-hop kRPC roundtrip bridges suspend calls, live flows, session metadata, and upstream failure") {
        withContext(Dispatchers.Default) {
        val upstreamGlobal = FakeUpstreamGlobalRpc()
        val upstreamRuntime = FakeUpstreamAgentRuntimeRpc()
        val secretTokenSentinel = "super-secret-bearer-token-do-not-leak"
        val secretUrlSentinel = "https://private-cloud.internal:9443/hidden-prefix"

        withFakeUpstreamConnection(upstreamGlobal, upstreamRuntime) { upstreamConnection ->
            val http = HttpClient(ClientCIO) {
                followRedirects = false
                install(ClientWebSockets)
            }
            try {
                withCloudDesktopFrontendHost(
                    connection = upstreamConnection,
                    workingDirectory = "/workspace/demo",
                    backendLabel = "private-cloud.internal:9443",
                    openResource = ::openSampleAsset,
                    newSecret = ::newDesktopSecret,
                ) { launchUrl ->
                    val (origin, port) = parseOriginFromLaunchUrl(launchUrl)
                    val launchReply = http.get(launchUrl)
                    assertEquals(HttpStatusCode.Found, launchReply.status)
                    val cookieHeader = extractDesktopCookieHeader(
                        launchReply.headers.getAll(HttpHeaders.SetCookie).orEmpty(),
                    )

                    // Verify /api/v1/auth/session payload & zero credential leakage
                    val sessionReply = http.get("$origin/api/v1/auth/session") {
                        header(HttpHeaders.Cookie, cookieHeader)
                        header(HttpHeaders.Origin, origin)
                    }
                    assertEquals(HttpStatusCode.OK, sessionReply.status)
                    val sessionBody = sessionReply.bodyAsText()
                    assertFalse(sessionBody.contains(secretTokenSentinel))
                    assertFalse(sessionBody.contains(secretUrlSentinel))
                    val sessionJson = Json.parseToJsonElement(sessionBody).jsonObject
                    assertEquals(true, sessionJson["authenticated"]?.jsonPrimitive?.booleanOrNull)
                    assertEquals(BackendBusinessProtocol, sessionJson["business_protocol"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("/workspace/demo", sessionJson["working_directory"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("private-cloud.internal:9443", sessionJson["token_label"]?.jsonPrimitive?.contentOrNull)
                    assertEquals(true, sessionJson["hostManagedAuth"]?.jsonPrimitive?.booleanOrNull)

                    // Open loopback WS kRPC client (Hop 1 -> Hop 2 -> Upstream KrpcServer)
                    val wsSocket = http.webSocketSession(
                        "ws://127.0.0.1:$port/rpc/v1?protocol=$BackendBusinessProtocol",
                    ) {
                        header(HttpHeaders.Cookie, cookieHeader)
                        header(HttpHeaders.Origin, origin)
                    }
                    val transport = WebSocketRpcTransport(wsSocket, currentCoroutineContext())
                    try {
                        val localClient = object : InitializedKrpcClient(
                            rpcClientConfig { serialization { json { serializersModule = RpcWireSerializers } } },
                            transport,
                        ) {}
                        val global = localClient.withService<GlobalRpc>()
                        val runtime = localClient.withService<AgentRuntimeRpc>()

                        // Suspend RPCs across both hops
                        assertEquals(KodexAuthSource.Codex, global.getSettings().authSource)
                        val envs = global.getEnvironments()
                        assertEquals(listOf(BuiltInLocalEnvironmentId, EnvironmentId("mac-laptop")), envs.map { it.environmentId })
                        assertFalse(global.revokeEnvironment(BuiltInLocalEnvironmentId))
                        val createdId = global.createSession(Path("/workspace/demo/sub"), environmentId = "mac-laptop")
                        assertEquals(AgentId(10), createdId)
                        assertEquals(listOf(Path("/workspace/demo/sub") to "mac-laptop"), upstreamGlobal.createdSessions)
                        assertEquals("mac-laptop", global.getSessionEnvironmentId(createdId))
                        val groups = global.listSessionGroups()
                        assertEquals(2, groups.size)
                        assertEquals(listOf("local", "mac-laptop"), groups.map { it.environmentId })
                        val remotePage = global.listSessionsInGroup("/workspace/demo", includeArchived = true, limit = 10, environmentId = "mac-laptop")
                        assertEquals("mac-laptop", remotePage.environmentId)
                        assertEquals(listOf(createdId), remotePage.entries.map { it.rootAgentId })
                        assertTrue(global.revokeEnvironment(EnvironmentId("mac-laptop")))
                        val initialSteers = runtime.getPendingSteer(createdId)
                        assertEquals(1, initialSteers.size)

                        // Server-streaming Flows across both hops (live updates + clean cancellation)
                        val firstSettingsReceived = CompletableDeferred<BackendSettings>()
                        val settingsUpdates = async {
                            val collected = mutableListOf<BackendSettings>()
                            global.getSettingsFlow().take(2).collect { value ->
                                collected += value
                                if (collected.size == 1) firstSettingsReceived.complete(value)
                            }
                            collected.toList()
                        }
                        val firstSteerReceived = CompletableDeferred<List<AgentCommit.Steerable>>()
                        val steerUpdates = async {
                            val collected = mutableListOf<List<AgentCommit.Steerable>>()
                            runtime.getPendingSteerFlow(createdId).take(2).collect { value ->
                                collected += value
                                if (collected.size == 1) firstSteerReceived.complete(value)
                            }
                            collected.toList()
                        }

                        // Wait until initial snapshots cross both hops before mutating upstream StateFlows
                        assertEquals(KodexAuthSource.Codex, withTimeout(10_000) { firstSettingsReceived.await() }.authSource)
                        assertEquals(1, withTimeout(10_000) { firstSteerReceived.await() }.size)

                        upstreamGlobal.settingsFlow.value = sampleSettings(KodexAuthSource.Kodex)
                        upstreamRuntime.pendingSteerFlow.value = listOf(
                            StableUserMessage(listOf(ContentItem.InputText("initial-steer"))),
                            StableUserMessage(listOf(ContentItem.InputText("live-steer-update"))),
                        )

                        val receivedSettings = withTimeout(10_000) { settingsUpdates.await() }
                        assertEquals(2, receivedSettings.size)
                        assertEquals(KodexAuthSource.Kodex, receivedSettings.last().authSource)

                        val receivedSteers = withTimeout(10_000) { steerUpdates.await() }
                        assertEquals(2, receivedSteers.size)
                        assertEquals(2, receivedSteers.last().size)

                        // Upstream terminal failure closes the active loopback WS cleanly
                        val failureMessage = "Cloud backend rejected authentication (HTTP 401). Check your device token."
                        upstreamConnection.fail(failureMessage)
                        withTimeout(5_000) { transport.awaitClosed() }
                        assertFalse(transport.alive)

                        // Subsequent /api/v1/auth/session surfaces main-process diagnostic cleanly
                        val postFailureSession = http.get("$origin/api/v1/auth/session") {
                            header(HttpHeaders.Cookie, cookieHeader)
                            header(HttpHeaders.Origin, origin)
                        }
                        assertEquals(HttpStatusCode.Forbidden, postFailureSession.status)
                        val failureBody = postFailureSession.bodyAsText()
                        assertContains(failureBody, failureMessage)
                        assertFalse(failureBody.contains(secretTokenSentinel))
                        assertFalse(failureBody.contains(secretUrlSentinel))
                    } finally {
                        withContext(NonCancellable) {
                            transport.shutdown()
                            wsSocket.close()
                        }
                    }
                }
            } finally {
                http.close()
            }
        }
        }
    }

    test("failureWatcher closes active loopback WebSocket even when caller thread is blocked in native GUI loop") {
        @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        kotlinx.coroutines.newSingleThreadContext("simulated-gui-main").use { mainThread ->
            val upstreamGlobal = FakeUpstreamGlobalRpc()
            val upstreamRuntime = FakeUpstreamAgentRuntimeRpc()
            withContext(Dispatchers.Default) {
                withFakeUpstreamConnection(upstreamGlobal, upstreamRuntime) { upstreamConnection ->
                    withContext(mainThread) {
                        withCloudDesktopFrontendHost(
                            connection = upstreamConnection,
                            workingDirectory = "/workspace/demo",
                            backendLabel = "kodex.example.com:8443",
                            openResource = ::openSampleAsset,
                            newSecret = ::newDesktopSecret,
                        ) { launchUrl ->
                            val unparkMain = kotlin.concurrent.AtomicInt(0)
                            val mainBlocked = CompletableDeferred<Unit>()
                            val verifier = async(Dispatchers.Default) {
                                mainBlocked.await()
                                val http = HttpClient(ClientCIO) {
                                    followRedirects = false
                                    install(ClientWebSockets)
                                }
                                try {
                                    val (origin, port) = parseOriginFromLaunchUrl(launchUrl)
                                    val launchReply = http.get(launchUrl)
                                    val cookieHeader = extractDesktopCookieHeader(
                                        launchReply.headers.getAll(HttpHeaders.SetCookie).orEmpty(),
                                    )
                                    val wsSocket = http.webSocketSession(
                                        "ws://127.0.0.1:$port/rpc/v1?protocol=$BackendBusinessProtocol",
                                    ) {
                                        header(HttpHeaders.Cookie, cookieHeader)
                                        header(HttpHeaders.Origin, origin)
                                    }
                                    val transport = WebSocketRpcTransport(wsSocket, currentCoroutineContext())
                                    try {
                                        val localClient = object : InitializedKrpcClient(
                                            rpcClientConfig { serialization { json { serializersModule = RpcWireSerializers } } },
                                            transport,
                                        ) {}
                                        assertEquals(KodexAuthSource.Codex, localClient.withService<GlobalRpc>().getSettings().authSource)
                                        upstreamConnection.fail("Upstream dropped while GUI main thread blocked.")
                                        withTimeout(5_000) { transport.awaitClosed() }
                                        assertFalse(transport.alive)
                                    } finally {
                                        withContext(NonCancellable) {
                                            transport.shutdown()
                                            wsSocket.close()
                                        }
                                    }
                                } finally {
                                    http.close()
                                    unparkMain.value = 1
                                }
                            }
                            mainBlocked.complete(Unit)
                            while (unparkMain.value == 0) {
                                platform.posix.usleep(10_000u)
                            }
                            verifier.await()
                        }
                    }
                }
            }
        }
    }
}
