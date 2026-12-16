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
import io.github.stream29.kodex.backend.http.WorkspaceFileConflictReasonWire
import io.github.stream29.kodex.backend.http.WorkspaceFileConflictWire
import io.github.stream29.kodex.backend.http.WorkspaceFileContentPath
import io.github.stream29.kodex.backend.http.WorkspaceFileKindWire
import io.github.stream29.kodex.backend.http.WorkspaceFilePathHeader
import io.github.stream29.kodex.backend.http.WorkspaceFileSizeHeader
import io.github.stream29.kodex.backend.http.WorkspaceFileStatWire
import io.github.stream29.kodex.backend.http.WorkspaceFileWrittenWire
import io.github.stream29.kodex.backend.http.WorkspaceTextMaxBytes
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
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.env.protocol.FileWriteConflictReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceEntry
import io.github.stream29.kodex.rpc.models.WorkspaceEntryKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileOpenLocalResult
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.decodeURLPart
import io.ktor.http.encodeURLParameter
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.bearer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.readFully
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal val workspaceTestAlpha = EnvironmentId("workspace-alpha")
internal val workspaceTestBeta = EnvironmentId("workspace-beta")
private val alpha get() = workspaceTestAlpha
private val beta get() = workspaceTestBeta
private const val listPath = "/api/workspace/entries/list"
private const val openPath = "/api/workspace/files/open-local"
private const val root = "/project"
private const val directory = "$root/assets"
private const val sameFile = "$root/shared.html"

val workspaceFilesHttpTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("workspace reads require a version and user identity; list and open retain their JSON contracts") {
        withWorkspaceHttp { hub ->
            for ((path, body) in workspaceRequests(alpha)) {
                client.workspacePost(path, body, token = null).assertError(BusinessErrorCode.UNAUTHENTICATED)
                client.workspacePost(path, body, token = "daemon").assertError(BusinessErrorCode.FORBIDDEN)
            }
            client.workspacePost(listPath, """{"directory":"$root"}""")
                .assertError(BusinessErrorCode.INVALID_REQUEST)
            client.get(contentPath(alpha)).assertError(BusinessErrorCode.UPGRADE_REQUIRED)
            client.workspaceGet(alpha, token = null).assertError(BusinessErrorCode.UNAUTHENTICATED)
            client.workspaceGet(alpha, token = "daemon").assertError(BusinessErrorCode.FORBIDDEN)
            client.workspaceGet(alpha, "&maxBytes=0").assertError(BusinessErrorCode.INVALID_REQUEST)
            client.workspaceGet(alpha, "&path=/other").assertError(BusinessErrorCode.INVALID_REQUEST)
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

                    val openBody = fileBody(alpha)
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

    test("binary reads preserve bytes and canonical metadata, with no framing length even for empty files") {
        withWorkspaceHttp { hub ->
            createClient { install(ClientWebSockets) }.workspacePeer(hub, alpha) {
                coroutineScope {
                    val canonical = "/real/目录 + #?.html"
                    for ((stat, code) in listOf(
                        fixtureFileStat(canonical, 0).copy(exists = false, kind = FileKind.Other, sizeBytes = null) to
                            BusinessErrorCode.NOT_FOUND,
                        fixtureFileStat(canonical, 0).copy(kind = FileKind.Directory, sizeBytes = null) to
                            BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                        fixtureFileStat(canonical, 0).copy(readable = false) to BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                    )) {
                        val unavailable = async { client.workspaceGet(alpha) }
                        reply(dispatch(EnvironmentOperation.StatFile(sameFile, root)), stat)
                        val error = unavailable.await().assertError(code)
                        assertEquals(stat.exists && stat.kind != FileKind.File, "workspace_not_a_file" in error.details.toString())
                    }
                    val limited = async { client.workspaceGet(alpha, "&maxBytes=10") }
                    reply(dispatch(EnvironmentOperation.StatFile(sameFile, root)), fixtureFileStat(canonical, 11))
                    limited.await().apply {
                        assertError(BusinessErrorCode.REQUEST_TOO_LARGE)
                        assertEquals("11", headers[WorkspaceFileSizeHeader])
                        assertEquals(canonical, headers[WorkspaceFilePathHeader]?.decodeURLPart())
                    }
                    for (bytes in listOf(byteArrayOf(), ByteArray(150_000) { it.toByte() })) {
                        val response = async { client.workspaceGet(alpha, "&maxBytes=150000") }
                        val read = readDispatch(bytes.size, 150_000L, canonical)
                        completeRead(client, alpha, read, bytes, canonical)
                        response.await().apply {
                            assertEquals(HttpStatusCode.OK, status)
                            assertEquals(ContentType.Application.OctetStream, contentType())
                            assertNull(headers[HttpHeaders.ContentLength])
                            assertEquals("attachment", headers[HttpHeaders.ContentDisposition])
                            assertEquals("nosniff", headers["X-Content-Type-Options"])
                            assertEquals("no-store", headers[HttpHeaders.CacheControl])
                            assertEquals(bytes.size.toString(), headers[WorkspaceFileSizeHeader])
                            assertEquals(canonical, headers[WorkspaceFilePathHeader]?.decodeURLPart())
                            assertContentEquals(bytes, bodyAsBytes())
                        }
                    }
                }
            }
        }
    }

    test("Cookie PUT requires same origin, protocol, nonce and CAS, and verifies the write receipt") {
        withWorkspaceHttp { hub ->
            val original = fixtureSha256("old".encodeToByteArray())
            val bytes = "编辑后\n".encodeToByteArray()
            val current = fixtureSha256(bytes)
            suspend fun save(
                nonce: String? = "save",
                origin: String? = "http://localhost",
                version: String? = TestBusinessProtocolVersion,
                expected: String = original,
                target: EnvironmentId = alpha,
                suffix: String = "",
                body: Any = bytes,
                cookie: Boolean = true,
            ) = client.put("$WorkspaceFileContentPath?environmentId=${target.value}&path=$sameFile&expectedSha256=$expected$suffix") {
                header(HttpHeaders.Host, "localhost")
                if (cookie) header(HttpHeaders.Cookie, "workspace=session")
                origin?.let { header(HttpHeaders.Origin, it) }
                version?.let { header(BusinessProtocolHeader, it) }
                nonce?.let { header(BusinessCommandNonceHeader, it) }
                contentType(ContentType.Application.OctetStream)
                setBody(body)
            }
            suspend fun HttpResponse.notApplied(code: BusinessErrorCode) =
                assertEquals(BusinessEffect.NotApplied, assertError(code).effect)
            suspend fun HttpResponse.unknown(code: BusinessErrorCode) =
                assertEquals(BusinessEffect.Unknown, assertError(code).effect)
            save(version = null).notApplied(BusinessErrorCode.UPGRADE_REQUIRED)
            save(cookie = false).notApplied(BusinessErrorCode.UNAUTHENTICATED)
            save(origin = null).notApplied(BusinessErrorCode.FORBIDDEN)
            save(origin = "https://other.example").notApplied(BusinessErrorCode.FORBIDDEN)
            save(nonce = null).notApplied(BusinessErrorCode.INVALID_REQUEST)
            save("invalid", expected = "bad").notApplied(BusinessErrorCode.INVALID_REQUEST)
            save("cwd", suffix = "&workingDirectory=$root").notApplied(BusinessErrorCode.INVALID_REQUEST)
            val oversized = ByteArray(WorkspaceTextMaxBytes.toInt() + 1)
            save("length-cap", body = oversized).notApplied(BusinessErrorCode.REQUEST_TOO_LARGE)
            save("offline", target = beta).notApplied(BusinessErrorCode.UNAVAILABLE)
            createClient { install(ClientWebSockets) }.workspacePeer(hub, alpha) {
                coroutineScope {
                    val stat = fixtureFileStat(sameFile, bytes.size.toLong())
                    for (nonce in listOf("save", "conflict", "deleted", "corrupt")) {
                        val response = async { save(nonce) }
                        val call = nextDispatch()
                        val write = assertIs<EnvironmentOperation.WriteFile>(call.operation)
                        assertEquals(FileWriteCondition.IfMatch(original), write.condition)
                        assertEquals(sameFile, write.path)
                        assertNull(write.workingDirectory)
                        assertEquals(false, write.createParents)
                        assertEquals(WorkspaceTextMaxBytes, write.maxBytes)
                        if (nonce == "conflict" || nonce == "deleted") {
                            val deleted = nonce == "deleted"
                            val outcome = if (deleted) EnvironmentOperationResult.FileWriteOutcome.Conflict(
                                FileWriteConflictReason.NotFound, null,
                            ) else EnvironmentOperationResult.FileWriteOutcome.Conflict(
                                FileWriteConflictReason.RevisionMismatch, stat.copy(sha256 = current),
                            )
                            reply(call, outcome)
                            val error = response.await().assertError(BusinessErrorCode.WORKSPACE_FILE_CONFLICT)
                            assertEquals(BusinessEffect.NotApplied, error.effect)
                            assertEquals(
                                if (deleted) WorkspaceFileConflictWire(WorkspaceFileConflictReasonWire.NotFound)
                                else WorkspaceFileConflictWire(WorkspaceFileConflictReasonWire.RevisionMismatch,
                                    WorkspaceFileStatWire(true, WorkspaceFileKindWire.File, bytes.size.toLong(), current)),
                                BusinessJson.decode(WorkspaceFileConflictWire.serializer(), error.details.toString()),
                            )
                            continue
                        }
                        val pulled = client.get("$AgentFileTransferPathPrefix/${write.transferId}") { bearerAuth(alpha.value) }
                        assertContentEquals(bytes, pulled.bodyAsBytes())
                        reply(call, EnvironmentOperationResult.FileWriteOutcome.Written(
                            stat, bytes.size.toLong(), if (nonce == "save") current else original,
                        ))
                        if (nonce == "save") {
                            assertEquals(WorkspaceFileWrittenWire(sameFile, bytes.size.toLong(), current),
                                response.await().success(WorkspaceFileWrittenWire.serializer()))
                            save().unknown(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED)
                        } else {
                            response.await().unknown(BusinessErrorCode.UNAVAILABLE)
                        }
                    }
                    for ((toolCode, errorCode, effect) in listOf(
                        Triple("FILE_WRITE_PATH_REJECTED", BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, BusinessEffect.NotApplied),
                        Triple("FILE_TRANSFER_TIMEOUT", BusinessErrorCode.DEADLINE_EXCEEDED, BusinessEffect.Unknown),
                        Triple("FILE_TRANSFER_FAILED", BusinessErrorCode.UNAVAILABLE, BusinessEffect.Unknown),
                        Triple(null, BusinessErrorCode.UNAVAILABLE, BusinessEffect.Unknown),
                    )) {
                        val response = async { save("failure-$toolCode") }
                        val call = nextDispatch()
                        sendControl(EnvironmentControlFrame.CallResult(call.callId, call.generation,
                            EnvironmentCallOutcome.ToolError("fixture tool error", toolCode)))
                        assertEquals(effect, response.await().assertError(errorCode).effect)
                    }
                    val streamed = async {
                        save("stream-cap", body = object : OutgoingContent.WriteChannelContent() {
                            override val contentType = ContentType.Application.OctetStream
                            override suspend fun writeTo(channel: ByteWriteChannel) {
                                channel.writeFully(oversized)
                            }
                        })
                    }
                    val write = assertIs<EnvironmentOperation.WriteFile>(nextDispatch().operation)
                    val pull = async {
                        runCatching { client.get("$AgentFileTransferPathPrefix/${write.transferId}") { bearerAuth(alpha.value) } }
                    }
                    streamed.await().notApplied(BusinessErrorCode.REQUEST_TOO_LARGE)
                    pull.await()
                }
            }
            coroutineScope {
                val peerReady = CompletableDeferred<Unit>()
                val pending = async { peerReady.await(); save("disconnected") }
                createClient { install(ClientWebSockets) }.workspacePeer(hub, alpha) {
                    peerReady.complete(Unit)
                    assertIs<EnvironmentOperation.WriteFile>(nextDispatch().operation)
                    close()
                }
                pending.await().unknown(BusinessErrorCode.UNAVAILABLE)
            }
        }
    }

    test("Jetty interrupts a committed read on digest mismatch and cancels the daemon on disconnect") {
        withWorkspaceHttp { hub ->
            createClient { install(ClientWebSockets) }.workspacePeer(hub, alpha) {
                withWorkspaceJetty(hub) { http ->
                    coroutineScope {
                        val bytes = ByteArray(128 * 1024) { it.toByte() }
                        for (disconnect in listOf(false, true)) {
                            val received = CompletableDeferred<Unit>()
                            val response = async {
                                http.prepareGet(contentPath(alpha)).execute { response ->
                                    assertEquals(HttpStatusCode.OK, response.status)
                                    assertNull(response.headers[HttpHeaders.ContentLength])
                                    val input = response.bodyAsChannel()
                                    val delivered = ByteArray(bytes.size)
                                    input.readFully(delivered)
                                    assertContentEquals(bytes, delivered)
                                    received.complete(Unit)
                                    val end = runCatching { input.awaitContent() }
                                    assertTrue(end.isFailure || input.closedCause != null, "Unexpected clean EOF")
                                }
                            }
                            val call = readDispatch(bytes.size)
                            val op = assertIs<EnvironmentOperation.ReadFile>(call.operation)
                            assertEquals(HttpStatusCode.NoContent, client.pushFileBytes(alpha, op.transferId, bytes).status)
                            received.await()
                            if (disconnect) {
                                response.cancelAndJoin()
                                val cancel = assertIs<EnvironmentControlFrame.CancelCall>(receiveControl())
                                assertEquals(call.callId, cancel.callId)
                                sendControl(EnvironmentControlFrame.CallResult(
                                    call.callId, call.generation, EnvironmentCallOutcome.Cancelled(),
                                ))
                            } else {
                                reply(call, EnvironmentOperationResult.FileReadOutcome.Completed(
                                    fixtureFileStat(sameFile, bytes.size.toLong()), bytes.size.toLong(),
                                    fixtureSha256(ByteArray(bytes.size)),
                                ))
                                response.await()
                            }
                        }
                    }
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
                            val text = "from ${id.value}"
                            val response = async { client.workspaceGet(id) }
                            val call = peer.readDispatch(text.length)
                            peer.completeRead(client, id, call, text.encodeToByteArray())
                            assertEquals(text, response.await().bodyAsText())
                        }
                    }
                }
                hub.environments.first { list -> list.any { it.environmentId == beta && it.status == EnvironmentStatus.Offline } }
                val dispatched = ConcurrentLinkedQueue<EnvironmentOperation>()
                coroutineScope {
                    val monitor = async {
                        val call = readDispatch(5)
                        dispatched.add(call.operation)
                        completeRead(client, alpha, call, "alpha".encodeToByteArray())
                    }
                    for (id in listOf(beta, EnvironmentId(" ${alpha.value} "))) {
                        client.workspaceGet(id).assertError(BusinessErrorCode.UNAVAILABLE)
                        for ((path, body) in workspaceRequests(id)) {
                            val error = client.workspacePost(path, body, nonce = "offline-${id.value.trim()}-$path")
                                .assertError(BusinessErrorCode.UNAVAILABLE)
                            assertEquals(BusinessEffect.NotApplied, error.effect)
                            assertContains(error.details.toString(), "offline")
                        }
                    }
                    assertEquals("alpha", client.workspaceGet(alpha).bodyAsText())
                    monitor.await()
                }
                assertEquals(1, dispatched.size)
            }
        }
    }
}

private suspend fun withWorkspaceJetty(hub: EnvironmentConnectionHub, block: suspend (HttpClient) -> Unit) {
    val server = embeddedServer(
        Jetty, configure = { configureCloudJetty(); connector { host = "127.0.0.1"; port = 0 } },
    ) {
        val subscriptions = CloudBusinessSubscriptions(this, CloudBackendServerConfig(insecureHttp = true))
        routing {
            installCloudBusinessRoutes(
                authentication = { CloudBusinessIdentity(BusinessCaller.OperatorBearer) },
                subscriptions = subscriptions,
                commandAdmission = { error("Read only") }, access = { error("No access operations") },
            ) { registerWorkspaceContent { hub } }
        }
    }
    try {
        server.start(wait = false)
        val port = server.engine.resolvedConnectors().single().port
        HttpClient(CIO) { defaultRequest { url("http://127.0.0.1:$port") } }.use { block(it) }
    } finally {
        server.stop(0, 1_000)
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
                    null -> if (call.request.headers[HttpHeaders.Cookie] == "workspace=session") {
                        AuthenticatedPrincipal(null, "Browser", TokenRole.FrontendClient, null, true, sessionId = "session")
                    } else null
                    else -> null
                }
            },
            isBrowserActive = { it == "session" }, isTokenActive = { it == "operator-token" }, isLiveHost = { false },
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
                            registerWorkspaceContent { hub }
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

private fun fileBody(id: EnvironmentId) =
    """{"environmentId":"${id.value}","workingDirectory":"$root","path":"$sameFile"}"""

private fun contentPath(id: EnvironmentId) =
    "$WorkspaceFileContentPath?environmentId=${id.value.encodeURLParameter()}&workingDirectory=$root&path=$sameFile"

private suspend fun HttpClient.workspaceGet(id: EnvironmentId, options: String = "", token: String? = "operator") =
    get(contentPath(id) + options) {
        header(BusinessProtocolHeader, TestBusinessProtocolVersion)
        token?.let { bearerAuth(it) }
    }

private suspend fun DefaultClientWebSocketSession.readDispatch(size: Int, limit: Long? = null, canonical: String = sameFile): EnvironmentControlFrame.DispatchCall {
    reply(dispatch(EnvironmentOperation.StatFile(sameFile, root)), fixtureFileStat(canonical, size.toLong()))
    return nextDispatch().also {
        val operation = assertIs<EnvironmentOperation.ReadFile>(it.operation)
        assertEquals(EnvironmentOperation.ReadFile(sameFile, root, operation.transferId, maxBytes = limit), operation)
    }
}

private suspend fun DefaultClientWebSocketSession.completeRead(
    http: HttpClient,
    id: EnvironmentId,
    call: EnvironmentControlFrame.DispatchCall,
    bytes: ByteArray,
    canonical: String = sameFile,
) {
    val operation = assertIs<EnvironmentOperation.ReadFile>(call.operation)
    assertEquals(HttpStatusCode.NoContent, http.pushFileBytes(id, operation.transferId, bytes).status)
    reply(call, EnvironmentOperationResult.FileReadOutcome.Completed(
        fixtureFileStat(canonical, bytes.size.toLong()), bytes.size.toLong(), fixtureSha256(bytes),
    ))
}

internal suspend fun HttpClient.pushFileBytes(id: EnvironmentId, transferId: String, bytes: ByteArray) =
    put("$AgentFileTransferPathPrefix/$transferId") {
        header(HttpHeaders.Authorization, "Bearer ${id.value}")
        contentType(ContentType.Application.OctetStream)
        setBody(bytes)
    }

private fun workspaceRequests(id: EnvironmentId) = listOf(
    listPath to entriesBody(id), openPath to fileBody(id),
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
        environmentId, displayName, osPlatform, hostname, createdAt = Clock.System.now(),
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
