package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.test.withInMemoryBackendServices
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentControlProtocolVersion
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.env.protocol.WorkspaceEntryKind as DaemonEntryKind
import io.github.stream29.kodex.env.protocol.WorkspaceEntryMetadata
import io.github.stream29.kodex.env.protocol.WorkspaceFilePreviewKind
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceEntry
import io.github.stream29.kodex.rpc.models.WorkspaceEntryKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileReadResult
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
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
import kotlinx.io.files.Path
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val alpha = EnvironmentId("workspace-alpha")
private val beta = EnvironmentId("workspace-beta")
private const val listPath = "/api/workspace/entries/list"
private const val readPath = "/api/workspace/files/read"
private const val openPath = "/api/workspace/files/open-local"
private const val root = "/project"
private const val directory = "$root/assets"
private const val sameFile = "$root/shared.html"

val workspaceFilesHttpTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("G107–G109 require user authentication and preserve JSON, caps, and daemon results") {
        withWorkspaceHttp { hub ->
            for ((path, body) in workspaceRequests(alpha)) {
                client.workspacePost(path, body, token = null).assertError(BusinessErrorCode.UNAUTHENTICATED)
                client.workspacePost(path, body, token = "daemon").assertError(BusinessErrorCode.FORBIDDEN)
            }
            client.workspacePost(listPath, """{"rootDirectory":"$root","directory":"$root"}""")
                .assertError(BusinessErrorCode.INVALID_REQUEST)
            client.workspacePost(readPath, fileBody(alpha, ",\"maxBytes\":1024"))
                .assertError(BusinessErrorCode.INVALID_REQUEST)
            client.workspacePost(openPath, fileBody(alpha), nonce = null)
                .assertError(BusinessErrorCode.INVALID_REQUEST)

            createClient { install(ClientWebSockets) }.workspacePeer(hub, alpha) {
                coroutineScope {
                    val list = async { client.workspacePost(listPath, entriesBody(alpha)) }
                    val listCall = dispatch(EnvironmentOperation.ListWorkspaceEntries(root, directory, 500))
                    reply(listCall, EnvironmentOperationResult.WorkspaceDirectoryListing(
                        root, directory, listOf(
                            WorkspaceEntryMetadata("docs", "$directory/docs", DaemonEntryKind.Directory),
                            WorkspaceEntryMetadata(
                                "alias", "$directory/alias", DaemonEntryKind.Other, isSymlink = true, readable = false,
                            ),
                        ), truncated = true, totalCount = 12,
                    ))
                    assertEquals(
                        WorkspaceEntriesResult(root, directory, listOf(
                            WorkspaceEntry("docs", "$directory/docs", WorkspaceEntryKind.Directory),
                            WorkspaceEntry("alias", "$directory/alias", WorkspaceEntryKind.Other, isSymlink = true, readable = false),
                        ), truncated = true, totalCount = 12),
                        list.await().success(WorkspaceEntriesResult.serializer()),
                    )

                    val read = async { client.workspacePost(readPath, fileBody(alpha, ",\"maxBytes\":\"1024\"")) }
                    val readCall = dispatch(EnvironmentOperation.ReadWorkspaceFile(root, sameFile, 1024))
                    reply(readCall, EnvironmentOperationResult.WorkspaceFileContent(
                        sameFile, "image/png", WorkspaceFilePreviewKind.Image, 3,
                        dataBase64 = "AQID", imageWidth = 2, imageHeight = 1,
                    ))
                    assertEquals(
                        WorkspaceFileReadResult(sameFile, "image/png", WorkspaceFileKind.Image, 3,
                            dataBase64 = "AQID", imageWidth = 2, imageHeight = 1),
                        read.await().success(WorkspaceFileReadResult.serializer()),
                    )

                    val openBody = fileBody(alpha, ",\"maxBytes\":\"0\"")
                    val open = async { client.workspacePost(openPath, openBody, nonce = "one-open") }
                    val openCall = dispatch(EnvironmentOperation.OpenWorkspaceFileLocally(root, sameFile))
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
                            val call = peer.dispatch(EnvironmentOperation.ReadWorkspaceFile(root, sameFile, 2L * 1024 * 1024))
                            val text = "from ${id.value}"
                            peer.reply(call, EnvironmentOperationResult.WorkspaceFileContent(
                                sameFile, "text/html", WorkspaceFilePreviewKind.Html, text.length.toLong(), textContent = text,
                            ))
                            assertEquals(text, response.await().success(WorkspaceFileReadResult.serializer()).textContent)
                        }
                    }
                }
                hub.environments.first { list -> list.any { it.environmentId == beta && it.status == EnvironmentStatus.Offline } }
                val dispatched = ConcurrentLinkedQueue<EnvironmentOperation>()
                coroutineScope {
                    val monitor = async {
                        val call = nextDispatch()
                        dispatched.add(call.operation)
                        reply(call, EnvironmentOperationResult.WorkspaceFileContent(
                            sameFile, "text/html", WorkspaceFilePreviewKind.Html, 5, textContent = "alpha",
                        ))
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
                assertEquals(listOf(EnvironmentOperation.ReadWorkspaceFile(root, sameFile)), dispatched.toList())
            }
        }
    }
}

private fun withWorkspaceHttp(block: suspend ApplicationTestBuilder.(EnvironmentConnectionHub) -> Unit) {
    testApplication {
        val hub = EnvironmentConnectionHub(WorkspaceEnvironmentStore())
        val registry = hub.agentCliRegistry
        val config = CloudBackendServerConfig(insecureHttp = true)
        val auth = CloudBusinessAuthentication(
            config, validateTransportConfig(config), registry,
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
        val home = Files.createTempDirectory("kodex-workspace-http-").toFile()
        try {
            val path = Path(home.path)
            withInMemoryBackendServices(
                home = path, codexHome = path, agentsHome = path, createClient = { mockOpenAiClient() },
                openOAuthListener = { _, _, _ -> error("No OAuth listener expected") },
                seedDefaultProvider = false, workspaceFiles = CloudWorkspaceFiles { hub },
            ) { services ->
                val subscriptions = CloudBusinessSubscriptions(this, config)
                application {
                    install(WebSockets)
                    routing {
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
                try {
                    withTimeout(15.seconds) { block(hub) }
                } finally {
                    hub.closeAll()
                }
            }
        } finally {
            home.deleteRecursively()
        }
    }
}

private suspend fun HttpClient.workspacePeer(
    hub: EnvironmentConnectionHub,
    id: EnvironmentId,
    block: suspend DefaultClientWebSocketSession.() -> Unit,
) {
    webSocket(urlString = "ws://localhost/workspace-daemon/${id.value}") {
        sendControl(EnvironmentControlFrame.AgentHello(
            EnvironmentControlProtocolVersion, hub.backendInstanceId, id, id.value,
            OsPlatform.Linux, id.value, EnvironmentCapabilities(),
        ))
        assertEquals(id, assertIs<EnvironmentControlFrame.BackendWelcome>(receiveControl()).environmentId)
        hub.environments.first { environments -> environments.any { it.environmentId == id && it.status == EnvironmentStatus.Online } }
        block()
    }
}

private suspend fun DefaultClientWebSocketSession.nextDispatch(): EnvironmentControlFrame.DispatchCall {
    while (true) {
        when (val frame = receiveControl()) {
            is EnvironmentControlFrame.Heartbeat -> sendControl(frame)
            else -> return assertIs<EnvironmentControlFrame.DispatchCall>(frame)
        }
    }
}

private suspend fun DefaultClientWebSocketSession.dispatch(operation: EnvironmentOperation) =
    nextDispatch().also { assertEquals(operation, it.operation) }

private suspend fun DefaultClientWebSocketSession.reply(
    call: EnvironmentControlFrame.DispatchCall,
    result: EnvironmentOperationResult,
) = sendControl(EnvironmentControlFrame.CallResult(call.callId, call.generation, EnvironmentCallOutcome.Succeeded(result)))

private suspend fun DefaultClientWebSocketSession.sendControl(frame: EnvironmentControlFrame) =
    send(Frame.Text(EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), frame)))

private suspend fun DefaultClientWebSocketSession.receiveControl(): EnvironmentControlFrame =
    EnvironmentControlJson.decodeFromString(EnvironmentControlFrame.serializer(), assertIs<Frame.Text>(incoming.receive()).readText())

private fun entriesBody(id: EnvironmentId) =
    """{"environmentId":"${id.value}","rootDirectory":"$root","directory":"$directory"}"""

private fun fileBody(id: EnvironmentId, extra: String = "") =
    """{"environmentId":"${id.value}","rootDirectory":"$root","path":"$sameFile"$extra}"""

private fun workspaceRequests(id: EnvironmentId) = listOf(
    listPath to entriesBody(id), readPath to fileBody(id), openPath to fileBody(id),
)

private suspend fun HttpClient.workspacePost(path: String, body: String, token: String? = "operator", nonce: String? = null) =
    post(path) {
        contentType(ContentType.Application.Json)
        header(BusinessProtocolHeader, BackendBusinessProtocol)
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
    override val ioDispatcher = Dispatchers.Default
    override fun getBackendInstanceId() = BackendInstanceId("workspace-fixture")
    override fun listEnvironments() = records.values.toList()
    override fun isEnvironmentRevoked(environmentId: EnvironmentId) = false
    override fun upsertEnvironment(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
        capabilities: EnvironmentCapabilities,
    ) = PersistedEnvironmentRecord(
        environmentId, displayName, osPlatform, hostname, capabilities, createdAt = Clock.System.now(),
    ).also { records[environmentId] = it }
    override fun updateEnvironmentHeartbeat(environmentId: EnvironmentId, heartbeatAt: Instant) =
        records.computeIfPresent(environmentId) { _, record -> record.copy(lastHeartbeatAt = heartbeatAt) } != null
    override fun revokeEnvironmentAndCollectTokenIds(environmentId: EnvironmentId): Pair<Boolean, List<String>> =
        error("No revocation expected")
    override fun renameEnvironment(environmentId: EnvironmentId, displayName: String): PersistedEnvironmentRecord? =
        error("No rename expected")
    override fun isTokenActive(tokenId: String) = true
}
