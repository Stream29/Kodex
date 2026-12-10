package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.backend.http.BusinessCacheControl
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionItem
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionTarget
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalFollowChunk
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.OpenSubscriptionStreamRequest
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.SubscriptionStreamFrame
import io.github.stream29.kodex.rpc.models.SubscriptionStreamRef
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.rpc.models.UpdateSubscriptionStreamRequest
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.endpoint
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.readLine
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private fun testStreams(
    stateFlow: MutableStateFlow<AgentStateSnapshot>,
    fastCounterOpened: AtomicInteger? = null,
): Map<String, RegisteredBusinessStream<*, *, *>> = listOf<RegisteredBusinessStream<*, *, *>>(
    RegisteredBusinessStream(GlobalBusinessRoutes.getProviderCatalogsFlow) { _, _ ->
        flow { emit(emptyList()); awaitCancellation() }
    },
    RegisteredBusinessStream(GlobalBusinessRoutes.getEnvironmentsFlow) { _, _ ->
        flow { emit(emptyList()); awaitCancellation() }
    },
    RegisteredBusinessStream(GlobalBusinessRoutes.getSchedulesFlow) { _, _ ->
        flow { emit(emptyList()); awaitCancellation() }
    },
    RegisteredBusinessStream(GlobalBusinessRoutes.getSessionGroupNonceFlow) { _, g ->
        flow { emit(g.cwd.orEmpty().length.toLong() + 100L); awaitCancellation() }
    },
    RegisteredBusinessStream(GlobalBusinessRoutes.unifiedSessionCatalogNonce) { _, _ ->
        fastCounterOpened?.incrementAndGet()
        flow {
            var tick = 1L
            while (true) {
                emit(tick++)
                delay(40.milliseconds)
            }
        }
    },
    RegisteredBusinessStream(AgentBusinessRoutes.awaitAskUserAnswer) { p, _ ->
        flow {
            when (p.askId.value) {
                1 -> return@flow
                2 -> {
                    emit(
                        RequestUserInputResponse(
                            mapOf("q" to RequestUserInputAnswer(listOf("x".repeat(GlobalBusinessRoutes.openSubscriptionStream.budget.responseBytes)))),
                        ),
                    )
                    return@flow
                }
                else -> {
                    emit(RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("ACP-")))))
                    emit(RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("流完成")))))
                }
            }
        }
    },
    RegisteredBusinessStream(GlobalBusinessRoutes.followEnvironmentTerminalOutput) { p, _ ->
        flow {
            emit(
                EnvironmentTerminalFollowChunk(
                    ref = p.ref,
                    text = "ok",
                    nextOffset = 2uL,
                    status = io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus.Running,
                ),
            )
        }
    },
    RegisteredBusinessStream(AgentBusinessRoutes.getStateFlow) { p, _ ->
        if (p.agentId != AgentId(37)) rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
        stateFlow
    },
    RegisteredBusinessStream(AgentBusinessRoutes.followText) { p, _ ->
        if (p.agentId != AgentId(37)) rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
        flow {
            if (p.offset == 0u) {
                emit("多路复用")
                return@flow // Unexpected SubEof; the client must resume at the last applied byte.
            }
            assertEquals(12u, p.offset)
            emit("文本流验证")
            awaitCancellation()
        }
    },
).associateBy { it.spec.id }

val cloudSubscriptionMultiplexerLiveTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("mux preserves A53 cursor order and isolates its errors from A54 and global subscriptions") {
        coroutineScope {
            val content = StatelessAgentRoutes.streamingContent
            val errors = StatelessAgentRoutes.turnErrors
            val cursor = StreamingCursor(RevertClock(3), TurnClock(4), "stream-test", 7uL)
            val snapshot = StreamingContentFrame.Snapshot(cursor, 8uL)
            val delta = StreamingContentFrame.Delta(cursor, StreamingDelta.PartStarted(0u))
            val liveError = TurnError("command", "resume", "TEST", "Test failure")
            val publishError = CompletableDeferred<Unit>()
            val catalogUpdates = MutableStateFlow(0L)
            val global = GlobalBusinessRoutes.unifiedSessionCatalogNonce
            val streams = listOf<RegisteredBusinessStream<*, *, *>>(
                RegisteredBusinessStream(content) { params, requested ->
                    assertEquals(AgentId(37), params.agentId)
                    flow {
                        if (requested.offset != cursor.offset) rejectBusiness(BusinessErrorCode.OFFSET_OUT_OF_RANGE)
                        assertEquals(cursor, requested)
                        emit(snapshot)
                        emit(delta)
                        rejectBusiness(BusinessErrorCode.STREAM_NOT_CURRENT)
                    }
                },
                RegisteredBusinessStream(errors) { _, _ ->
                    flow { publishError.await(); emit(liveError); awaitCancellation() }
                },
                RegisteredBusinessStream(global) { _, _ -> catalogUpdates },
            ).associateBy { it.spec.id }
            val outbound = Channel<SubscriptionStreamFrame>(Channel.UNLIMITED)
            val context = CloudBusinessCall(
                BusinessObservation(GlobalBusinessRoutes.openSubscriptionStream, "req-mux") {},
                CloudBusinessIdentity(BusinessCaller.OperatorBearer, sseTestCredential("mux")),
            ) { error("Unused legacy services") }
            val session = LocalMultiplexedSession(
                ref = SubscriptionStreamRef("AAAAAAAAAAAAAAAAAAAAAA"),
                credentialDigest = "device:mux",
                streamScope = this,
                context = context,
                lookupStreamById = streams::get,
                sendFrame = outbound::send,
                onSubCompletedInRedis = null,
            )
            fun contentItem(id: Long, requestCursor: StreamingCursor) = BusinessSubscriptionItem(
                id, "req-$id", BusinessSubscriptionTarget(
                    content.id,
                    path = mapOf("agentId" to "37"),
                    body = BusinessJson.encode(StreamingCursor.serializer(), requestCursor),
                ),
            )
            try {
                withTimeout(5.seconds) {
                    session.initializeInMemory(
                        listOf(
                            contentItem(1L, cursor),
                            contentItem(2L, cursor.copy(offset = 9uL)),
                            BusinessSubscriptionItem(
                                3L, "req-3", BusinessSubscriptionTarget(errors.id, path = mapOf("agentId" to "37")),
                            ),
                            BusinessSubscriptionItem(4L, "req-4", BusinessSubscriptionTarget(global.id)),
                        ),
                    )
                    val initial = List(5) { outbound.receive() }
                    val snapshots = initial.filterIsInstance<SubscriptionStreamFrame.Snapshot>()
                    assertEquals(
                        listOf(snapshot, delta).map { BusinessJson.encodeToElement(content.responseSerializer, it) },
                        snapshots.filter { it.subId == 1L }.map { it.value },
                    )
                    assertEquals(4L, snapshots.filter { it.subId != 1L }.single().subId)
                    val failures = initial.filterIsInstance<SubscriptionStreamFrame.SubError>().associateBy { it.subId }
                    assertEquals(BusinessErrorCode.STREAM_NOT_CURRENT, failures.getValue(1L).error.code)
                    assertEquals(BusinessErrorCode.OFFSET_OUT_OF_RANGE, failures.getValue(2L).error.code)
                    assertEquals("req-2", failures.getValue(2L).error.requestId)
                    assertTrue(outbound.tryReceive().isFailure, "A54 must not emit an initial value")

                    publishError.complete(Unit)
                    val edge = assertIs<SubscriptionStreamFrame.Snapshot>(outbound.receive())
                    assertEquals(3L, edge.subId)
                    assertEquals(BusinessJson.encodeToElement(errors.responseSerializer, liveError), edge.value)
                    catalogUpdates.value = 1L
                    val nextCatalog = assertIs<SubscriptionStreamFrame.Snapshot>(outbound.receive())
                    assertEquals(4L, nextCatalog.subId)
                    assertEquals(BusinessJson.encodeToElement(global.responseSerializer, 1L), nextCatalog.value)
                }
            } finally {
                session.closeAll()
                outbound.close()
            }
        }
    }

    test("real Netty server and 3-connection HTTP/1.1 client multiplex 12+ streams, enforce URL token validation, and bound frame quota") {
        coroutineScope {
            val bgScope = CoroutineScope(coroutineContext + SupervisorJob())
            val subscriptions = CloudBusinessSubscriptions(
                bgScope,
                CloudBackendServerConfig(insecureHttp = true, sseMaxPerCredential = 1),
            )
            val multiplexer = CloudSubscriptionMultiplexer()
            val tokenActive = AtomicBoolean(true)
            val stateFlow = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.Empty)
            val streamOpenCalls = AtomicInteger(0)
            val streams = testStreams(stateFlow)

            fun identity(): CloudBusinessIdentity = CloudBusinessIdentity(
                caller = BusinessCaller.OperatorBearer,
                credential = BusinessCredential(
                    key = BusinessCredentialKey.Device("tok_live_mux"),
                    parentDeviceId = "tok_live_mux",
                    expiresAt = null,
                    verify = { tokenActive.get() },
                ),
            )

            val server = embeddedServer(
                Jetty,
                configure = { configureCloudJetty(); connector { host = "127.0.0.1"; port = 0 } },
            ) {
                routing {
                    get("/api/providers/catalogs") {
                        val reqId = call.request.headers[HttpHeaders.XRequestId] ?: UUID.randomUUID().toString()
                        call.response.header(HttpHeaders.XRequestId, reqId)
                        call.response.header(HttpHeaders.CacheControl, BusinessCacheControl)
                        call.respondBytes("[]".encodeToByteArray(), ContentType.Application.Json, HttpStatusCode.OK)
                    }
                    post("/api/subscriptions/streams") {
                        streamOpenCalls.incrementAndGet()
                        val reqId = call.request.headers[HttpHeaders.XRequestId] ?: UUID.randomUUID().toString()
                        call.response.header(HttpHeaders.XRequestId, reqId)
                        call.response.header(HttpHeaders.CacheControl, BusinessCacheControl)
                        val openSpec = GlobalBusinessRoutes.openSubscriptionStream
                        val obs = BusinessObservation(openSpec, reqId) {}
                        val id = identity()
                        val body = BusinessJson.decode(OpenSubscriptionStreamRequest.serializer(), call.receiveText())
                        val ctx = CloudBusinessCall(obs, id) { error("Unused legacy services") }
                        subscriptions.registered(checkNotNull(id.credential), 10.seconds) { lease ->
                            multiplexer.serveStream(
                                call = call,
                                spec = openSpec,
                                observation = obs,
                                subscriptions = subscriptions,
                                lease = lease,
                                timing = BusinessIoTiming(),
                                context = ctx,
                                initialRequest = body,
                                lookupStreamById = streams::get,
                            )
                        }
                    }
                    post("/api/subscriptions/streams/{ref}/update") {
                        val reqId = call.request.headers[HttpHeaders.XRequestId] ?: UUID.randomUUID().toString()
                        call.response.header(HttpHeaders.XRequestId, reqId)
                        call.response.header(HttpHeaders.CacheControl, BusinessCacheControl)
                        try {
                            val ref = SubscriptionStreamRef(checkNotNull(call.parameters["ref"]))
                            val body = BusinessJson.decode(UpdateSubscriptionStreamRequest.serializer(), call.receiveText())
                            multiplexer.updateStream(identity(), ref, body)
                            call.respond(HttpStatusCode.NoContent)
                        } catch (rejected: BusinessRejected) {
                            val err = BusinessError(rejected.code, reqId, rejected.effect)
                            call.respondBytes(
                                BusinessJson.encode(BusinessError.serializer(), err).encodeToByteArray(),
                                ContentType.Application.Json,
                                HttpStatusCode.fromValue(rejected.code.status),
                            )
                        }
                    }
                }
            }
            server.start(wait = false)
            val port = server.engine.resolvedConnectors().single().port
            val baseUrl = "http://127.0.0.1:$port"

            try {
                withBearerBusinessHttpClient(
                    baseUrl = baseUrl,
                    token = "secret-bearer-token",
                    createClient = { cfg ->
                        HttpClient(CIO) {
                            engine {
                                maxConnectionsCount = 3
                                endpoint { maxConnectionsPerRoute = 3 }
                            }
                            cfg()
                        }
                    },
                    multiplexSubscriptions = true,
                ) { http ->
                    val groupReady = List(9) { CompletableDeferred<Long>() }
                    val modelsReady = CompletableDeferred<Int>()
                    val envsReady = CompletableDeferred<Int>()
                    val stateHistory = CompletableDeferred<List<AgentStateSnapshot>>()
                    val openStreamTerminations = List(11) { CompletableDeferred<Throwable?>() }

                    val jobs = buildList {
                        for (i in 0 until 9) {
                            add(launch {
                                openStreamTerminations[i].complete(runCatching {
                                    http.snapshots(
                                        GlobalBusinessRoutes.getSessionGroupNonceFlow,
                                        Unit,
                                        BusinessRequests.SessionGroup("/workspace-$i", "env"),
                                    ).collect { groupReady[i].complete(it) }
                                }.exceptionOrNull())
                            })
                        }
                        add(launch {
                            openStreamTerminations[9].complete(runCatching {
                                http.snapshots(GlobalBusinessRoutes.getProviderCatalogsFlow, Unit, Unit)
                                    .collect { modelsReady.complete(it.size) }
                            }.exceptionOrNull())
                        })
                        add(launch {
                            openStreamTerminations[10].complete(runCatching {
                                http.snapshots(GlobalBusinessRoutes.getEnvironmentsFlow, Unit, Unit)
                                    .collect { envsReady.complete(it.size) }
                            }.exceptionOrNull())
                        })
                        add(launch {
                            stateHistory.complete(
                                http.snapshots(AgentBusinessRoutes.getStateFlow, BusinessParameters.Agent(AgentId(37)), Unit)
                                    .take(2)
                                    .toList(),
                            )
                        })
                    }

                    try {
                        withTimeout(8.seconds) {
                            assertEquals((0 until 9).map { "/workspace-$it".length.toLong() + 100L }, groupReady.map { it.await() })
                            assertEquals(0, modelsReady.await())
                            assertEquals(0, envsReady.await())
                            assertEquals(1, subscriptions.snapshot().open)
                            assertEquals(0, subscriptions.snapshot().pending)

                            // Schedules, unified catalog, and FiniteStream (non-empty and empty) share the same SSE stream.
                            assertEquals(
                                listOf(emptyList()),
                                http.snapshots(GlobalBusinessRoutes.getSchedulesFlow, Unit, Unit).take(1).toList(),
                            )
                            assertTrue(http.snapshots(GlobalBusinessRoutes.unifiedSessionCatalogNonce, Unit, Unit).first() >= 1L)
                            assertEquals(
                                listOf(
                                    RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("ACP-")))),
                                    RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("流完成")))),
                                ),
                                http.snapshots(
                                    AgentBusinessRoutes.awaitAskUserAnswer,
                                    BusinessParameters.Ask(AgentId(37), AskId(0)),
                                    Unit,
                                ).toList(),
                            )
                            assertEquals(
                                emptyList(),
                                http.snapshots(
                                    AgentBusinessRoutes.awaitAskUserAnswer,
                                    BusinessParameters.Ask(AgentId(37), AskId(1)),
                                    Unit,
                                ).toList(),
                            )

                            val limited = runCatching {
                                http.snapshots(
                                    AgentBusinessRoutes.awaitAskUserAnswer,
                                    BusinessParameters.Ask(AgentId(37), AskId(2)),
                                    Unit,
                                ).toList()
                            }.exceptionOrNull()
                            assertEquals(
                                BusinessErrorCode.RESPONSE_LIMIT,
                                assertIs<BusinessCallFailure.Reported>(assertIs<BusinessCallException>(limited).failure).error.code,
                            )

                            // Invalid Opaque128 token in Output is rejected before dispatch by url.encode.
                            val badToken = runCatching {
                                http.snapshots(
                                    AgentBusinessRoutes.followText,
                                    BusinessParameters.Output(AgentId(37), 1L, TextKey("not-opaque-128"), 0u),
                                    Unit,
                                ).toList()
                            }.exceptionOrNull()
                            assertIs<IllegalArgumentException>(badToken)

                            // Unary HTTP call runs cleanly without deadlocking on the 3-connection pool.
                            assertEquals(emptyList(), http.unary(GlobalBusinessRoutes.getProviderCatalogs, Unit, Unit))

                            // Isolated SubError for missing agent does not disturb active streams.
                            val subErr = runCatching {
                                http.snapshots(AgentBusinessRoutes.getStateFlow, BusinessParameters.Agent(AgentId(404)), Unit)
                                    .take(1).toList()
                            }.exceptionOrNull()
                            val callEx = assertIs<BusinessCallException>(subErr)
                            assertEquals(
                                BusinessErrorCode.AGENT_NOT_FOUND,
                                assertIs<BusinessCallFailure.Reported>(callEx.failure).error.code,
                            )

                            // Unexpected SubEof resumes only this subscription at its UTF-8 cursor.
                            val textOut = StringBuilder()
                            val textReceived = CompletableDeferred<String>()
                            val textReader = launch {
                                http.followText(
                                    BusinessParameters.Output(AgentId(37), 1L, TextKey("AAAAAAAAAAAAAAAAAAAAAA"), 0u),
                                    isCurrent = { true },
                                ) { offset, chunk ->
                                    textOut.append(chunk)
                                    if (offset != 0u) textReceived.complete(textOut.toString())
                                }
                            }
                            assertEquals("多路复用文本流验证", textReceived.await())
                            textReader.cancelAndJoin()

                            // Live state update reaches stateHistory over the open stream.
                            stateFlow.value = AgentStateSnapshot.AssistantFinal
                            assertEquals(
                                listOf(AgentStateSnapshot.Empty, AgentStateSnapshot.AssistantFinal),
                                stateHistory.await(),
                            )
                            // The client can observe the frame before the server's write finally releases quota.
                            withTimeout(2.seconds) {
                                while (subscriptions.snapshot().inFlightBytes != 0) delay(10.milliseconds)
                            }

                            // Revoking device token immediately terminates all 11 open multiplexed subscriptions with UNAUTHENTICATED.
                            tokenActive.set(false)
                            subscriptions.revokeDevice("tok_live_mux")
                            for (termination in openStreamTerminations) {
                                val term = assertIs<BusinessCallException>(termination.await())
                                assertEquals(
                                    BusinessErrorCode.UNAUTHENTICATED,
                                    assertIs<BusinessCallFailure.Reported>(term.failure).error.code,
                                )
                            }
                        }
                        assertEquals(1, streamOpenCalls.get(), "All 12+ subscriptions must share 1 SSE stream")
                    } finally {
                        jobs.forEach { it.cancel() }
                    }
                }
            } finally {
                subscriptions.stop()
                multiplexer.close()
                bgScope.cancel()
                server.stop(100, 1_000)
            }
        }
    }

    test("server validates malformed multiplexed URL tokens and rejects stale or completed Redis snapshots") {
        coroutineScope {
            val outbound = Channel<SubscriptionStreamFrame>(Channel.UNLIMITED)
            val finiteRuns = AtomicInteger(0)
            val modelsRuns = AtomicInteger(0)
            val streams = mapOf<String, RegisteredBusinessStream<*, *, *>>(
                GlobalBusinessRoutes.followEnvironmentTerminalOutput.id to RegisteredBusinessStream(GlobalBusinessRoutes.followEnvironmentTerminalOutput) { p, _ ->
                    flow {
                        emit(
                            EnvironmentTerminalFollowChunk(
                                ref = p.ref,
                                text = "ok",
                                nextOffset = 2uL,
                                status = io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus.Running,
                            ),
                        )
                    }
                },
                AgentBusinessRoutes.awaitAskUserAnswer.id to RegisteredBusinessStream(AgentBusinessRoutes.awaitAskUserAnswer) { _, _ ->
                    finiteRuns.incrementAndGet()
                    flow { emit(RequestUserInputResponse(emptyMap())) }
                },
                GlobalBusinessRoutes.getProviderCatalogsFlow.id to RegisteredBusinessStream(GlobalBusinessRoutes.getProviderCatalogsFlow) { _, _ ->
                    modelsRuns.incrementAndGet()
                    flow { emit(emptyList()); awaitCancellation() }
                },
            )
            val obs = BusinessObservation(GlobalBusinessRoutes.openSubscriptionStream, "req-test") {}
            val id = CloudBusinessIdentity(
                caller = BusinessCaller.OperatorBearer,
                credential = BusinessCredential(
                    key = BusinessCredentialKey.Device("tok_unit"),
                    parentDeviceId = "tok_unit",
                    expiresAt = null,
                    verify = { true },
                ),
            )
            val ctx = CloudBusinessCall(obs, id) { error("Unused") }
            val session = LocalMultiplexedSession(
                ref = SubscriptionStreamRef("AAAAAAAAAAAAAAAAAAAAAA"),
                credentialDigest = "device:tok_unit",
                streamScope = this,
                context = ctx,
                lookupStreamById = streams::get,
                sendFrame = outbound::send,
                onSubCompletedInRedis = null,
            )
            try {
                withTimeout(5.seconds) {
                    assertFalse(session.reconcileFromRedis { null })
                    // 1. Handcrafted invalid Opaque128 terminal ref is rejected by server spec.url.decode with INVALID_REQUEST.
                    val badItem = BusinessSubscriptionItem(
                        subId = 1L,
                        requestId = "req-bad-key",
                        target = BusinessSubscriptionTarget(
                            routeId = GlobalBusinessRoutes.followEnvironmentTerminalOutput.id,
                            path = mapOf("ref" to "invalid_non_opaque_key!!"),
                        ),
                    )
                    val finiteItem = BusinessSubscriptionItem(
                        subId = 2L,
                        requestId = "req-finite",
                        target = BusinessSubscriptionTarget(
                            routeId = AgentBusinessRoutes.awaitAskUserAnswer.id,
                            path = mapOf("agentId" to "37", "askId" to "1"),
                        ),
                    )
                    session.reconcileFromRedis {
                        RedisDesiredSnapshot(
                            revision = 1L,
                            items = mapOf(1L to badItem, 2L to finiteItem),
                        )
                    }
                    val frames = listOf(outbound.receive(), outbound.receive(), outbound.receive())
                    val subErr = frames.filterIsInstance<SubscriptionStreamFrame.SubError>().single()
                    assertEquals(1L, subErr.subId)
                    assertEquals(BusinessErrorCode.INVALID_REQUEST, subErr.error.code)
                    assertTrue(frames.any { it is SubscriptionStreamFrame.SubEof && it.subId == 2L })
                    assertEquals(1, finiteRuns.get())

                    // 2. Subsequent Redis snapshot (rev = 2) still carrying completed subId=2 (HDEL lag) never resurrects subId=2;
                    //    and an out-of-order stale snapshot (rev = 1) arriving afterwards is discarded without cancelling subId=3.
                    val modelsItem = BusinessSubscriptionItem(
                        subId = 3L,
                        requestId = "req-models",
                        target = BusinessSubscriptionTarget(routeId = GlobalBusinessRoutes.getProviderCatalogsFlow.id),
                    )
                    session.reconcileFromRedis {
                        RedisDesiredSnapshot(
                            revision = 2L,
                            items = mapOf(2L to finiteItem, 3L to modelsItem),
                        )
                    }
                    val modelsSnap = assertIs<SubscriptionStreamFrame.Snapshot>(outbound.receive())
                    assertEquals(3L, modelsSnap.subId)
                    assertEquals(1, finiteRuns.get(), "Naturally completed subId=2 must never be restarted")
                    assertEquals(1, modelsRuns.get())

                    // Late stale HGETALL from revision=1 arrives out of order: must be ignored so subId=3 stays alive.
                    session.reconcileFromRedis {
                        RedisDesiredSnapshot(revision = 1L, items = emptyMap())
                    }
                    session.reconcileFromRedis {
                        RedisDesiredSnapshot(revision = 2L, items = mapOf(3L to modelsItem))
                    }
                    assertEquals(1, modelsRuns.get(), "Out-of-order stale snapshot must not cancel and restart active subId=3")
                }
            } finally {
                session.closeAll()
                outbound.close()
            }
        }
    }

    test("emits periodic keepalives even while an active substream continuously emits frames") {
        coroutineScope {
            val bgScope = CoroutineScope(coroutineContext + SupervisorJob())
            val subscriptions = CloudBusinessSubscriptions(
                bgScope,
                CloudBackendServerConfig(insecureHttp = true, sseMaxPerCredential = 4),
            )
            val multiplexer = CloudSubscriptionMultiplexer()
            val stateFlow = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.Empty)
            val streams = testStreams(stateFlow)

            fun identity(): CloudBusinessIdentity = CloudBusinessIdentity(
                caller = BusinessCaller.OperatorBearer,
                credential = BusinessCredential(
                    key = BusinessCredentialKey.Device("tok_keepalive_mux"),
                    parentDeviceId = "tok_keepalive_mux",
                    expiresAt = null,
                    verify = { true },
                ),
            )

            val server = embeddedServer(
                Jetty,
                configure = { configureCloudJetty(); connector { host = "127.0.0.1"; port = 0 } },
            ) {
                routing {
                    post("/api/subscriptions/streams") {
                        val reqId = call.request.headers[HttpHeaders.XRequestId] ?: UUID.randomUUID().toString()
                        call.response.header(HttpHeaders.XRequestId, reqId)
                        call.response.header(HttpHeaders.CacheControl, BusinessCacheControl)
                        val openSpec = GlobalBusinessRoutes.openSubscriptionStream
                        val obs = BusinessObservation(openSpec, reqId) {}
                        val id = identity()
                        val body = BusinessJson.decode(OpenSubscriptionStreamRequest.serializer(), call.receiveText())
                        val ctx = CloudBusinessCall(obs, id) { error("Unused legacy services") }
                        subscriptions.registered(checkNotNull(id.credential), 10.seconds) { lease ->
                            multiplexer.serveStream(
                                call = call,
                                spec = openSpec,
                                observation = obs,
                                subscriptions = subscriptions,
                                lease = lease,
                                timing = BusinessIoTiming(keepalive = 150.milliseconds),
                                context = ctx,
                                initialRequest = body,
                                lookupStreamById = streams::get,
                            )
                        }
                    }
                }
            }
            server.start(wait = false)
            val port = server.engine.resolvedConnectors().single().port
            val client = HttpClient(CIO)
            try {
                var snapshotFrames = 0
                var keepaliveFrames = 0
                val payload = BusinessJson.encode(
                    OpenSubscriptionStreamRequest.serializer(),
                    OpenSubscriptionStreamRequest(
                        listOf(
                            BusinessSubscriptionItem(
                                subId = 1L,
                                requestId = UUID.randomUUID().toString(),
                                target = BusinessSubscriptionTarget(GlobalBusinessRoutes.unifiedSessionCatalogNonce.id),
                            ),
                        ),
                    ),
                )
                withTimeout(5.seconds) {
                    client.preparePost("http://127.0.0.1:$port/api/subscriptions/streams") {
                        contentType(ContentType.Application.Json)
                        setBody(payload)
                    }.execute { response ->
                        assertEquals(HttpStatusCode.OK, response.status)
                        val channel = response.bodyAsChannel()
                        val deadline = TimeSource.Monotonic.markNow() + 650.milliseconds
                        while (deadline.elapsedNow() < 0.milliseconds && (keepaliveFrames < 2 || snapshotFrames < 5)) {
                            val line = channel.readLine() ?: break
                            when {
                                line == ": keepalive" -> keepaliveFrames++
                                line == "event: snapshot" -> snapshotFrames++
                            }
                        }
                    }
                }
                assertTrue(
                    snapshotFrames >= 5,
                    "Expected continuous fast substream frames (40ms interval), got $snapshotFrames",
                )
                assertTrue(
                    keepaliveFrames >= 2,
                    "Expected periodic : keepalive frames (150ms interval) despite busy outbound traffic, got $keepaliveFrames",
                )
            } finally {
                client.close()
                subscriptions.stop()
                multiplexer.close()
                bgScope.cancel()
                server.stop(100, 1_000)
            }
        }
    }
}

val cloudSubscriptionMultiplexerRedisLiveTest by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    test("two Netty nodes synchronize G82/G83 over real Redis Lua and PubSub, survive busy TTL > 2x, and enforce credential isolation") {
        val redisUri = requireCloudTestRedis()
        val namespace = "muxtest-" + UUID.randomUUID().toString().replace("-", "").take(12)
        val redisNodeA = SharedRedisClient.open(RedisConnectionConfig(uri = redisUri))
        val redisNodeB = SharedRedisClient.open(RedisConnectionConfig(uri = redisUri))
        try {
            coroutineScope {
                val bgScope = CoroutineScope(coroutineContext + SupervisorJob())
                val subscriptionsA = CloudBusinessSubscriptions(
                    bgScope,
                    CloudBackendServerConfig(insecureHttp = true, sseMaxPerCredential = 1),
                )
                // Short 1,200ms TTL with 300ms refresh proves busy streams stay alive past 2x TTL!
                val muxNodeA = CloudSubscriptionMultiplexer(
                    sharedRedis = redisNodeA,
                    namespace = namespace,
                    streamTtlMs = 1_200L,
                    ttlRefreshInterval = 300.milliseconds,
                )
                val muxNodeB = CloudSubscriptionMultiplexer(
                    sharedRedis = redisNodeB,
                    namespace = namespace,
                    streamTtlMs = 1_200L,
                    ttlRefreshInterval = 300.milliseconds,
                )
                val stateFlow = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.Empty)
                val streams = testStreams(stateFlow)
                val capturedStreamRef = AtomicReference<SubscriptionStreamRef?>(null)
                val nodeAOpens = AtomicInteger(0)
                val nodeBUpdates = AtomicInteger(0)

                fun identityFor(tokenHeader: String?): CloudBusinessIdentity {
                    val tok = when (tokenHeader) {
                        "Bearer token-owner" -> "tok_owner"
                        "Bearer token-intruder" -> "tok_intruder"
                        else -> rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                    }
                    return CloudBusinessIdentity(
                        caller = BusinessCaller.OperatorBearer,
                        credential = BusinessCredential(
                            key = BusinessCredentialKey.Device(tok),
                            parentDeviceId = tok,
                            expiresAt = null,
                            verify = { true },
                        ),
                    )
                }

                // Node A owns G82 SSE and forwards G83 updates to node B.
                val nodeB = embeddedServer(
                    Jetty,
                    configure = { configureCloudJetty(); connector { host = "127.0.0.1"; port = 0 } },
                ) {
                    routing {
                        post("/api/subscriptions/streams/{ref}/update") {
                            nodeBUpdates.incrementAndGet()
                            val reqId = call.request.headers[HttpHeaders.XRequestId] ?: UUID.randomUUID().toString()
                            call.response.header(HttpHeaders.XRequestId, reqId)
                            call.response.header(HttpHeaders.CacheControl, BusinessCacheControl)
                            try {
                                val id = identityFor(call.request.header(HttpHeaders.Authorization))
                                val ref = SubscriptionStreamRef(checkNotNull(call.parameters["ref"]))
                                capturedStreamRef.set(ref)
                                val body = BusinessJson.decode(UpdateSubscriptionStreamRequest.serializer(), call.receiveText())
                                muxNodeB.updateStream(id, ref, body)
                                call.respond(HttpStatusCode.NoContent)
                            } catch (rejected: BusinessRejected) {
                                val err = BusinessError(rejected.code, reqId, rejected.effect)
                                call.respondBytes(
                                    BusinessJson.encode(BusinessError.serializer(), err).encodeToByteArray(),
                                    ContentType.Application.Json,
                                    HttpStatusCode.fromValue(rejected.code.status),
                                )
                            }
                        }
                    }
                }
                nodeB.start(wait = false)
                val nodeBPort = nodeB.engine.resolvedConnectors().single().port

                val proxyClient = HttpClient(CIO)
                val nodeA = embeddedServer(
                    Jetty,
                    configure = { configureCloudJetty(); connector { host = "127.0.0.1"; port = 0 } },
                ) {
                    routing {
                        post("/api/subscriptions/streams") {
                            nodeAOpens.incrementAndGet()
                            val reqId = call.request.headers[HttpHeaders.XRequestId] ?: UUID.randomUUID().toString()
                            call.response.header(HttpHeaders.XRequestId, reqId)
                            call.response.header(HttpHeaders.CacheControl, BusinessCacheControl)
                            val openSpec = GlobalBusinessRoutes.openSubscriptionStream
                            val obs = BusinessObservation(openSpec, reqId) {}
                            val id = identityFor(call.request.header(HttpHeaders.Authorization))
                            val body = BusinessJson.decode(OpenSubscriptionStreamRequest.serializer(), call.receiveText())
                            val ctx = CloudBusinessCall(obs, id) { error("Unused") }
                            subscriptionsA.registered(checkNotNull(id.credential), 10.seconds) { lease ->
                                muxNodeA.serveStream(
                                    call = call,
                                    spec = openSpec,
                                    observation = obs,
                                    subscriptions = subscriptionsA,
                                    lease = lease,
                                    timing = BusinessIoTiming(),
                                    context = ctx,
                                    initialRequest = body,
                                    lookupStreamById = streams::get,
                                )
                            }
                        }
                        post("/api/subscriptions/streams/{ref}/update") {
                            val ref = checkNotNull(call.parameters["ref"])
                            val reqId = call.request.headers[HttpHeaders.XRequestId] ?: UUID.randomUUID().toString()
                            val auth = call.request.header(HttpHeaders.Authorization)
                            val payload = call.receiveText()
                            val upstream = proxyClient.post("http://127.0.0.1:$nodeBPort/api/subscriptions/streams/$ref/update") {
                                header(HttpHeaders.XRequestId, reqId)
                                if (auth != null) header(HttpHeaders.Authorization, auth)
                                contentType(ContentType.Application.Json)
                                setBody(payload)
                            }
                            call.response.header(HttpHeaders.XRequestId, upstream.headers[HttpHeaders.XRequestId] ?: reqId)
                            call.response.header(HttpHeaders.CacheControl, BusinessCacheControl)
                            if (upstream.status == HttpStatusCode.NoContent) {
                                call.respond(HttpStatusCode.NoContent)
                            } else {
                                call.respondBytes(
                                    upstream.bodyAsText().encodeToByteArray(),
                                    ContentType.Application.Json,
                                    upstream.status,
                                )
                            }
                        }
                    }
                }
                nodeA.start(wait = false)
                val nodeAPort = nodeA.engine.resolvedConnectors().single().port

                try {
                    withBearerBusinessHttpClient(
                        baseUrl = "http://127.0.0.1:$nodeAPort",
                        token = "token-owner",
                        createClient = { cfg -> HttpClient(CIO) { cfg() } },
                        multiplexSubscriptions = true,
                    ) { http ->
                        // Keep a high-frequency stream (every 40ms) continuously busy so Node A never enters idle timeout!
                        val busyFrames = AtomicInteger(0)
                        val busyJob = launch {
                            http.snapshots(GlobalBusinessRoutes.unifiedSessionCatalogNonce, Unit, Unit).collect {
                                busyFrames.incrementAndGet()
                            }
                        }
                        try {
                            withTimeout(10.seconds) {
                                while (busyFrames.get() < 3) delay(20.milliseconds)

                                // Dynamic G83 routed to node B wakes node A via Redis Pub/Sub.
                                assertEquals(
                                    listOf(emptyList()),
                                    http.snapshots(GlobalBusinessRoutes.getProviderCatalogsFlow, Unit, Unit).take(1).toList(),
                                )
                                assertTrue(nodeBUpdates.get() >= 1)

                                // Cross-credential G83 sent directly to node B must return 403.
                                val ref = checkNotNull(capturedStreamRef.get())
                                val intruderResp = proxyClient.post("http://127.0.0.1:$nodeBPort/api/subscriptions/streams/${ref.value}/update") {
                                    bearerAuth("token-intruder")
                                    contentType(ContentType.Application.Json)
                                    setBody(
                                        BusinessJson.encode(
                                            UpdateSubscriptionStreamRequest.serializer(),
                                            UpdateSubscriptionStreamRequest(revision = 999L),
                                        ),
                                    )
                                }
                                assertEquals(HttpStatusCode.Forbidden, intruderResp.status)

                                // Keep sending data past 2x TTL. Conflation and scheduling can reduce the
                                // client's observed rate, so wait for both elapsed time and progress.
                                val busySince = TimeSource.Monotonic.markNow()
                                val enoughFrames = busyFrames.get() + 40
                                while (busySince.elapsedNow() < 2_600.milliseconds || busyFrames.get() < enoughFrames) {
                                    delay(20.milliseconds)
                                }

                                // G83 on node B still succeeds because periodic TTL refresh kept the Redis key alive.
                                assertEquals(
                                    listOf(110L),
                                    http.snapshots(
                                        GlobalBusinessRoutes.getSessionGroupNonceFlow,
                                        Unit,
                                        BusinessRequests.SessionGroup("/keptalive", "env"),
                                    ).take(1).toList(),
                                )
                                assertEquals(ref, capturedStreamRef.get())
                                assertEquals(1, nodeAOpens.get(), "The original stream must survive without reconnecting")
                            }
                        } finally {
                            busyJob.cancelAndJoin()
                        }
                    }
                } finally {
                    subscriptionsA.stop()
                    muxNodeA.close()
                    muxNodeB.close()
                    proxyClient.close()
                    bgScope.cancel()
                    nodeA.stop(100, 1_000)
                    nodeB.stop(100, 1_000)
                }
            }
        } finally {
            runCatching { redisNodeA.close() }
            runCatching { redisNodeB.close() }
        }
    }
}
