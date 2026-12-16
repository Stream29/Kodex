package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.test.withInMemoryBackendServices
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.AgentFileTransferPathPrefix
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DirectoryEntry
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceEntry
import io.github.stream29.kodex.rpc.models.WorkspaceEntryKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileReadResult
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.bearer
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal val workspaceTestAlpha = EnvironmentId("workspace-alpha")
internal val workspaceTestBeta = EnvironmentId("workspace-beta")
private val alpha get() = workspaceTestAlpha
private val beta get() = workspaceTestBeta
private const val listPath = "/api/workspace/entries/list"
private const val readPath = "/api/workspace/files/read"
private const val openPath = "/api/workspace/files/open-local"
private const val root = "/project"
private const val directory = "$root/assets"
private const val sameFile = "$root/shared.html"

val workspaceFilesHttpTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("backend preview classifies original bytes and retains the original digest") {
        val image = Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aEioAAAAASUVORK5CYII=")
        val preview = workspaceFilePreview("/repo/pixel.png", image, fixtureSha256(image), WorkspacePreviewMaxBytes)
        assertEquals(WorkspaceFileKind.Image, preview.kind)
        assertEquals(1, preview.imageWidth)
        assertEquals(1, preview.imageHeight)
        assertEquals(fixtureSha256(image), preview.contentSha256)
        val spoofed = workspaceFilePreview("/repo/pixel.html", image, fixtureSha256(image), WorkspacePreviewMaxBytes)
        assertEquals(WorkspaceFileKind.UnsupportedBinary, spoofed.kind)
        assertEquals(fixtureSha256(image), spoofed.contentSha256)
        val markdown = "# Title".encodeToByteArray()
        assertEquals(
            WorkspaceFileKind.Markdown,
            workspaceFilePreview("/repo/readme.md", markdown, fixtureSha256(markdown), WorkspacePreviewMaxBytes).kind,
        )
    }

    test("G107–G109 require user authentication and preserve JSON, caps, and daemon results") {
        withWorkspaceHttp { hub ->
            for ((path, body) in workspaceRequests(alpha)) {
                client.workspacePost(path, body, token = null).assertError(BusinessErrorCode.UNAUTHENTICATED)
                client.workspacePost(path, body, token = "daemon").assertError(BusinessErrorCode.FORBIDDEN)
            }
            client.workspacePost(listPath, """{"directory":"$root"}""")
                .assertError(BusinessErrorCode.INVALID_REQUEST)
            client.workspacePost(readPath, fileBody(alpha, ",\"maxBytes\":1024"))
                .assertError(BusinessErrorCode.INVALID_REQUEST)
            client.workspacePost(openPath, fileBody(alpha), nonce = null)
                .assertError(BusinessErrorCode.INVALID_REQUEST)

            createClient { install(ClientWebSockets) }.workspacePeer(hub, alpha) {
                coroutineScope {
                    val list = async { client.workspacePost(listPath, entriesBody(alpha)) }
                    val listCall = dispatch(EnvironmentOperation.ListDirectory(directory, root))
                    reply(listCall, EnvironmentOperationResult.DirectoryEntries(
                        directory, root, listOf(
                            DirectoryEntry("docs", "$directory/docs", FileKind.Directory),
                            DirectoryEntry(
                                "alias", "$directory/alias", FileKind.Other, isSymlink = true, readable = false,
                            ),
                        ), truncated = true, totalCount = 12,
                    ))
                    assertEquals(
                        WorkspaceEntriesResult(directory, root, listOf(
                            WorkspaceEntry("docs", "$directory/docs", WorkspaceEntryKind.Directory),
                            WorkspaceEntry("alias", "$directory/alias", WorkspaceEntryKind.Other, isSymlink = true, readable = false),
                        ), truncated = true, totalCount = 12),
                        list.await().success(WorkspaceEntriesResult.serializer()),
                    )

                    val read = async { client.workspacePost(readPath, fileBody(alpha, ",\"maxBytes\":\"1024\"")) }
                    val readCall = readDispatch(1024)
                    val bytes = "<h1>preview</h1>".encodeToByteArray()
                    completeRead(client, alpha, readCall, bytes)
                    assertEquals(
                        WorkspaceFileReadResult(sameFile, "text/html", WorkspaceFileKind.Html, bytes.size.toLong(),
                            textContent = bytes.decodeToString(), contentSha256 = fixtureSha256(bytes)),
                        read.await().success(WorkspaceFileReadResult.serializer()),
                    )

                    val openBody = fileBody(alpha, ",\"maxBytes\":\"0\"")
                    val open = async { client.workspacePost(openPath, openBody, nonce = "one-open") }
                    val openCall = dispatch(EnvironmentOperation.OpenFileLocally(sameFile, root))
                    reply(openCall, EnvironmentOperationResult.LocalFileOpened(false, "No desktop session"))
                    assertEquals(
                        WorkspaceFileOpenLocalResult(false, "No desktop session"),
                        open.await().success(WorkspaceFileOpenLocalResult.serializer()),
                    )
                    client.workspacePost(openPath, openBody, nonce = "one-open")
                        .assertError(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED)
                }
            }
        }
    }

    test("same path stays isolated by environment and offline targets never fall back") {
        withWorkspaceHttp { hub ->
            val ws = createClient { install(ClientWebSockets) }
            ws.workspacePeer(hub, alpha) alphaPeer@{
                ws.workspacePeer(hub, beta) betaPeer@{
                    coroutineScope {
                        for ((id, peer) in listOf(alpha to this@alphaPeer, beta to this@betaPeer)) {
                            val response = async { client.workspacePost(readPath, fileBody(id)) }
                            val call = peer.readDispatch(WorkspacePreviewMaxBytes)
                            val text = "from ${id.value}"
                            peer.completeRead(client, id, call, text.encodeToByteArray())
                            assertEquals(text, response.await().success(WorkspaceFileReadResult.serializer()).textContent)
                        }
                    }
                }
                hub.environments.first { list -> list.any { it.environmentId == beta && it.status == EnvironmentStatus.Offline } }
                val dispatched = ConcurrentLinkedQueue<EnvironmentOperation>()
                coroutineScope {
                    val monitor = async {
                        val call = readDispatch(WorkspacePreviewMaxBytes)
                        dispatched.add(call.operation)
                        completeRead(client, alpha, call, "alpha".encodeToByteArray())
                    }
                    for (id in listOf(beta, EnvironmentId(" ${alpha.value} "))) {
                        for ((path, body) in workspaceRequests(id)) {
                            val error = client.workspacePost(path, body, nonce = "offline-${id.value.trim()}-$path")
                                .assertError(BusinessErrorCode.UNAVAILABLE)
                            assertEquals(BusinessEffect.NotApplied, error.effect)
                            assertContains(error.details.toString(), "offline")
                        }
                    }
                    assertEquals("alpha", client.workspacePost(readPath, fileBody(alpha))
                        .success(WorkspaceFileReadResult.serializer()).textContent)
                    monitor.await()
                }
                assertEquals(1, dispatched.size)
            }
        }
    }
}

internal fun workspaceHub(
    redis: SharedRedisClient,
    namespace: String,
    replicaId: String,
    store: EnvironmentConnectionStore = WorkspaceEnvironmentStore(),
) = EnvironmentConnectionHub(
    store, redis = redis, bus = redis.bus, namespace = namespace, replicaId = replicaId,
    agentCliRegistry = AgentCliCredentialRegistry(redis, namespace, replicaId),
)

internal fun Application.workspaceAgentAuth() {
    install(Authentication) {
        bearer(AgentBearerAuth) {
            authenticate { credential ->
                val id = listOf(alpha, beta).firstOrNull { it.value == credential.token }
                id?.let { AgentPrincipal(AuthenticatedTokenContext(it.value, TokenRole.EnvironmentAgent, it)) }
            }
        }
    }
}

internal suspend fun withWorkspaceHttp(block: suspend ApplicationTestBuilder.(EnvironmentConnectionHub) -> Unit) =
    withIsolatedRedisNamespaces(prefix = "workspace") { redis, namespaces ->
        workspaceApplication(workspaceHub(redis, namespaces.turnKeyPrefix, "workspace-ws"), block)
    }

private fun workspaceApplication(hub: EnvironmentConnectionHub, block: suspend ApplicationTestBuilder.(EnvironmentConnectionHub) -> Unit) {
    testApplication {
        val registry = hub.agentCliRegistry
        val config = CloudBackendServerConfig(insecureHttp = true)
        val auth = CloudBusinessAuthentication(
            TestBusinessProtocolVersion, config, validateTransportConfig(config), registry,
            resolvePrincipal = { call ->
                when (call.request.headers[HttpHeaders.Authorization]) {
                    "Bearer operator" -> AuthenticatedPrincipal("operator-token", "Operator", TokenRole.FrontendClient, null, false)
                    "Bearer daemon" -> AuthenticatedPrincipal("daemon-token", "Daemon", TokenRole.EnvironmentAgent, alpha, false)
                    else -> null
                }
            },
            isBrowserActive = { false }, isTokenActive = { it == "operator-token" }, isLiveHost = { false },
        )
        val usedNonces = ConcurrentHashMap.newKeySet<String>()
        try {
            withInMemoryBackendServices(
                createClient = { mockOpenAiClient() },
                seedDefaultProvider = false, workspaceFiles = CloudWorkspaceFiles { hub },
            ) { services ->
                val subscriptions = CloudBusinessSubscriptions(this, config)
                application {
                    install(WebSockets)
                    workspaceAgentAuth()
                    routing {
                        installCloudAgentFileTransferRoutes(hub.fileTransfers)
                        installCloudBusinessRoutes(auth, subscriptions, commandAdmission = { headers ->
                            val nonce = headers?.singleOrNull() ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
                            if (!usedNonces.add(nonce)) rejectBusiness(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED)
                        }, access = { error("No access operation expected") }, observe = {}) {
                            registerGlobalDomains(services)
                        }
                        webSocket("/workspace-daemon/{id}") {
                            val id = EnvironmentId(checkNotNull(call.parameters["id"]))
                            hub.handleAgentWebSocket(this, AuthenticatedTokenContext("daemon-${id.value}", TokenRole.EnvironmentAgent, id))
                        }
                    }
                }
                withTimeout(90.seconds) { block(hub) }
            }
        } finally {
            hub.closeAll()
        }
    }
}

internal suspend fun HttpClient.workspacePeer(
    hub: EnvironmentConnectionHub,
    id: EnvironmentId,
    block: suspend DefaultClientWebSocketSession.() -> Unit,
) {
    webSocket(urlString = "ws://localhost/workspace-daemon/${id.value}") {
        sendControl(EnvironmentControlFrame.AgentHello(
            TestBusinessProtocolVersion, hub.backendInstanceId, id, id.value,
            OsPlatform.Linux, id.value, FixtureKodexHome,
        ))
        assertEquals(id, assertIs<EnvironmentControlFrame.BackendWelcome>(receiveControl()).environmentId)
        hub.environments.first { environments -> environments.any { it.environmentId == id && it.status == EnvironmentStatus.Online } }
        block()
    }
}

internal suspend fun DefaultClientWebSocketSession.nextDispatch(): EnvironmentControlFrame.DispatchCall {
    while (true) {
        when (val frame = receiveControl()) {
            is EnvironmentControlFrame.Heartbeat -> sendControl(frame)
            is EnvironmentControlFrame.McpStdioConfigSync -> Unit
            else -> return assertIs<EnvironmentControlFrame.DispatchCall>(frame)
        }
    }
}

internal suspend fun DefaultClientWebSocketSession.dispatch(operation: EnvironmentOperation) =
    nextDispatch().also { assertEquals(operation, it.operation) }

internal suspend fun DefaultClientWebSocketSession.reply(
    call: EnvironmentControlFrame.DispatchCall,
    result: EnvironmentOperationResult,
) = sendControl(EnvironmentControlFrame.CallResult(call.callId, call.generation, EnvironmentCallOutcome.Succeeded(result)))

internal suspend fun DefaultClientWebSocketSession.sendControl(frame: EnvironmentControlFrame) =
    send(Frame.Text(EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), frame)))

internal suspend fun DefaultClientWebSocketSession.receiveControl(): EnvironmentControlFrame =
    EnvironmentControlJson.decodeFromString(EnvironmentControlFrame.serializer(), assertIs<Frame.Text>(incoming.receive()).readText())

private fun entriesBody(id: EnvironmentId) =
    """{"environmentId":"${id.value}","workingDirectory":"$root","directory":"$directory"}"""

private fun fileBody(id: EnvironmentId, extra: String = "") =
    """{"environmentId":"${id.value}","workingDirectory":"$root","path":"$sameFile"$extra}"""

private suspend fun DefaultClientWebSocketSession.readDispatch(limit: Long) = nextDispatch().also {
    val operation = assertIs<EnvironmentOperation.ReadFile>(it.operation)
    assertEquals(EnvironmentOperation.ReadFile(sameFile, root, operation.transferId, maxBytes = limit), operation)
}

private suspend fun DefaultClientWebSocketSession.completeRead(
    http: HttpClient,
    id: EnvironmentId,
    call: EnvironmentControlFrame.DispatchCall,
    bytes: ByteArray,
) {
    val operation = assertIs<EnvironmentOperation.ReadFile>(call.operation)
    assertEquals(HttpStatusCode.NoContent, http.pushFileBytes(id, operation.transferId, bytes).status)
    reply(call, EnvironmentOperationResult.FileReadOutcome.Completed(
        fixtureFileStat(sameFile, bytes.size.toLong()), bytes.size.toLong(), fixtureSha256(bytes),
    ))
}

internal suspend fun HttpClient.pushFileBytes(id: EnvironmentId, transferId: String, bytes: ByteArray) =
    put("$AgentFileTransferPathPrefix/$transferId") {
        header(HttpHeaders.Authorization, "Bearer ${id.value}")
        contentType(ContentType.Application.OctetStream)
        setBody(bytes)
    }

private fun workspaceRequests(id: EnvironmentId) = listOf(
    listPath to entriesBody(id), readPath to fileBody(id), openPath to fileBody(id),
)

private suspend fun HttpClient.workspacePost(path: String, body: String, token: String? = "operator", nonce: String? = null) =
    post(path) {
        contentType(ContentType.Application.Json)
        header(BusinessProtocolHeader, TestBusinessProtocolVersion)
        token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        nonce?.let { header(BusinessCommandNonceHeader, it) }
        setBody(body)
    }

private suspend fun HttpResponse.assertError(code: BusinessErrorCode): BusinessError {
    val json = bodyAsText()
    assertEquals(code.status, status.value, json)
    return BusinessJson.decode(BusinessError.serializer(), json).also {
        assertEquals(code, it.code)
        assertEquals(assertNotNull(headers[HttpHeaders.XRequestId]), it.requestId)
    }
}

private suspend fun <T> HttpResponse.success(serializer: kotlinx.serialization.KSerializer<T>): T {
    val json = bodyAsText()
    assertEquals(HttpStatusCode.OK, status, json)
    assertEquals(ContentType.Application.Json, contentType()?.withoutParameters())
    return BusinessJson.decode(serializer, json)
}

private class WorkspaceEnvironmentStore : EnvironmentConnectionStore {
    private val records = ConcurrentHashMap<EnvironmentId, PersistedEnvironmentRecord>()
    private val generations = ConcurrentHashMap<EnvironmentId, ConnectionGeneration>()
    override val ioDispatcher = Dispatchers.Default
    override fun getBackendInstanceId() = BackendInstanceId("workspace-fixture")
    override fun listEnvironments() = records.values.toList()
    override fun isEnvironmentRevoked(environmentId: EnvironmentId) = false
    override fun upsertEnvironment(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
    ) = PersistedEnvironmentRecord(
        environmentId, displayName, osPlatform, hostname, DefaultEnvironmentCapabilities, createdAt = Clock.System.now(),
    ).also { records[environmentId] = it }
    override fun nextConnectionGeneration(environmentId: EnvironmentId) =
        generations.compute(environmentId) { _, old -> ConnectionGeneration((old?.value ?: 0L) + 1) }
    override fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration) =
        generations[environmentId] == generation
    override fun updateEnvironmentHeartbeat(environmentId: EnvironmentId, heartbeatAt: Instant, generation: ConnectionGeneration) =
        isCurrentGeneration(environmentId, generation) &&
            records.computeIfPresent(environmentId) { _, record -> record.copy(lastHeartbeatAt = heartbeatAt) } != null
    override fun revokeEnvironmentAndCollectTokenIds(environmentId: EnvironmentId): Pair<Boolean, List<String>> =
        error("No revocation expected")
    override fun renameEnvironment(environmentId: EnvironmentId, displayName: String): PersistedEnvironmentRecord? =
        error("No rename expected")
    override fun isTokenActive(tokenId: String) = true
}
