package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import org.slf4j.LoggerFactory
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.backend.http.BusinessCacheControl
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseFrame
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionItem
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionMaxPerStream
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionTarget
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.rpc.models.OpenSubscriptionStreamRequest
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.SubscriptionStreamFrame
import io.github.stream29.kodex.rpc.models.SubscriptionStreamRef
import io.github.stream29.kodex.rpc.models.UpdateSubscriptionStreamRequest
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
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
import io.lettuce.core.api.async.RedisAsyncCommands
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
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.http.HttpClient as JdkHttpClient
import java.net.http.HttpClient.Version.HTTP_1_1
import java.net.http.HttpClient.Version.HTTP_2
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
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
    stateFlow: MutableStateFlow<TurnState>,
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
    RegisteredBusinessStream(GlobalBusinessRoutes.followEnvironmentTerminalOutput) { p, _ ->
        flow {
            emit(terminalTestFrame(p.ref, TerminalLifecycle.Running, "ACP-"))
            emit(terminalTestFrame(p.ref, TerminalLifecycle.Exited(0), "流完成", offset = 4uL))
        }
    },
    RegisteredBusinessStream(GlobalBusinessRoutes.listEnvironmentTerminalsFlow) { _, req ->
        flow {
            if (req.environmentName == "oversized") {
                emit(
                    listOf(
                        EnvironmentTerminalSummary(
                            ref = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
                            environmentId = "env-oversized",
                            environmentName = "oversized",
                            command = "x".repeat(GlobalBusinessRoutes.openSubscriptionStream.budget.responseBytes),
                            cwd = "/work",
                            lifecycle = TerminalLifecycle.Running,
                            createdAt = kotlin.time.Instant.fromEpochMilliseconds(0),
                        ),
                    ),
                )
            } else {
                emit(emptyList())
            }
            awaitCancellation()
        }
    },
    RegisteredBusinessStream(StatelessAgentRoutes.turnState) { p, _ ->
        if (p.agentId != AgentId(37)) rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
        stateFlow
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
                    val items = listOf(
                        contentItem(1L, cursor),
                        contentItem(2L, cursor.copy(offset = 9uL)),
                        BusinessSubscriptionItem(
                            3L, "req-3", BusinessSubscriptionTarget(errors.id, path = mapOf("agentId" to "37")),
                        ),
                        BusinessSubscriptionItem(4L, "req-4", BusinessSubscriptionTarget(global.id)),
                    )
                    assertTrue(session.reconcileFromRedis { items.initialSnapshot() })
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

    test("real Jetty server and 3-connection HTTP/1.1 client multiplex 12+ streams, enforce URL token validation, and bound frame quota") {
        withRedisMux { multiplexer, _, _ ->
            val bgScope = CoroutineScope(coroutineContext + SupervisorJob())
            val subscriptions = CloudBusinessSubscriptions(
                bgScope,
                CloudBackendServerConfig(insecureHttp = true, sseMaxPerCredential = 1),
            )
            val tokenActive = AtomicBoolean(true)
            val stateFlow = MutableStateFlow<TurnState>(TurnState.NotActive)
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
                    protocolVersion = TestBusinessProtocolVersion,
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
                    val stateHistory = CompletableDeferred<List<TurnState>>()
                    val openStreamTerminations = List(11) { CompletableDeferred<Throwable?>() }

                    val jobs = buildList {
                        for (i in 0 until 9) {
                            add(launch {
                                openStreamTerminations[i].complete(runCatching {
                                    http.snapshots(
                                        GlobalBusinessRoutes.unifiedSessionCatalogNonce,
                                        Unit,
                                        Unit,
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
                                http.snapshots(StatelessAgentRoutes.turnState, BusinessParameters.Agent(AgentId(37)), Unit)
                                    .take(2)
                                    .toList(),
                            )
                        })
                    }

                    try {
                        withTimeout(8.seconds) {
                            assertEquals(List(9) { 1L }, groupReady.map { it.await() })
                            assertEquals(0, modelsReady.await())
                            assertEquals(0, envsReady.await())
                            assertEquals(1, subscriptions.snapshot().open)
                            assertEquals(0, subscriptions.snapshot().pending)

                            // Schedules, unified catalog, and terminal output share the same SSE stream.
                            assertEquals(
                                listOf(emptyList()),
                                http.snapshots(GlobalBusinessRoutes.getSchedulesFlow, Unit, Unit).take(1).toList(),
                            )
                            assertTrue(http.snapshots(GlobalBusinessRoutes.unifiedSessionCatalogNonce, Unit, Unit).first() >= 1L)
                            val terminalRef = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
                            assertEquals(
                                listOf("ACP-", "流完成"),
                                http.snapshots(
                                    GlobalBusinessRoutes.followEnvironmentTerminalOutput,
                                    BusinessParameters.TerminalFollow(terminalRef),
                                    Unit,
                                ).toList().map { it.slice.head.decodeToString() },
                            )

                            val limited = runCatching {
                                http.snapshots(
                                    GlobalBusinessRoutes.listEnvironmentTerminalsFlow,
                                    Unit,
                                    BusinessRequests.EnvironmentTerminalList(environmentName = "oversized"),
                                ).take(1).toList()
                            }.exceptionOrNull()
                            assertEquals(
                                BusinessErrorCode.RESPONSE_LIMIT,
                                assertIs<BusinessCallFailure.Reported>(assertIs<BusinessCallException>(limited).failure).error.code,
                            )

                            // Unary HTTP call runs cleanly without deadlocking on the 3-connection pool.
                            assertEquals(emptyList(), http.unary(GlobalBusinessRoutes.getProviderCatalogs, Unit, Unit))

                            // Isolated SubError for missing agent does not disturb active streams.
                            val subErr = runCatching {
                                http.snapshots(StatelessAgentRoutes.turnState, BusinessParameters.Agent(AgentId(404)), Unit)
                                    .take(1).toList()
                            }.exceptionOrNull()
                            val callEx = assertIs<BusinessCallException>(subErr)
                            assertEquals(
                                BusinessErrorCode.AGENT_NOT_FOUND,
                                assertIs<BusinessCallFailure.Reported>(callEx.failure).error.code,
                            )

                            // Live state update reaches stateHistory over the open stream.
                            val nextState = TurnState.Active(TurnLeaseId("mux-fixture"))
                            stateFlow.value = nextState
                            assertEquals(
                                listOf(TurnState.NotActive, nextState),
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
                    finiteRuns.incrementAndGet()
                    flow {
                        emit(terminalTestFrame(p.ref, TerminalLifecycle.Exited(0), "ok"))
                    }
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
                            routeId = GlobalBusinessRoutes.followEnvironmentTerminalOutput.id,
                            path = mapOf("ref" to "AAAAAAAAAAAAAAAAAAAAAA"),
                            query = mapOf("offset" to "0"),
                        ),
                    )
                    session.reconcileFromRedis {
                        RedisDesiredSnapshot(
                            revision = 1L,
                            items = mapOf(1L to badItem, 2L to finiteItem),
                            maxSubscribedId = 2L,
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
                            maxSubscribedId = 3L,
                        )
                    }
                    val modelsSnap = assertIs<SubscriptionStreamFrame.Snapshot>(outbound.receive())
                    assertEquals(3L, modelsSnap.subId)
                    assertEquals(1, finiteRuns.get(), "Naturally completed subId=2 must never be restarted")
                    assertEquals(1, modelsRuns.get())

                    // Late stale HGETALL from revision=1 arrives out of order: must be ignored so subId=3 stays alive.
                    session.reconcileFromRedis {
                        RedisDesiredSnapshot(revision = 1L, items = emptyMap(), maxSubscribedId = 2L)
                    }
                    session.reconcileFromRedis {
                        RedisDesiredSnapshot(revision = 2L, items = mapOf(3L to modelsItem), maxSubscribedId = 3L)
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
        withRedisMux { multiplexer, _, _ ->
            val bgScope = CoroutineScope(coroutineContext + SupervisorJob())
            val subscriptions = CloudBusinessSubscriptions(
                bgScope,
                CloudBackendServerConfig(insecureHttp = true, sseMaxPerCredential = 4),
            )
            val stateFlow = MutableStateFlow<TurnState>(TurnState.NotActive)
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
                bgScope.cancel()
                server.stop(100, 1_000)
            }
        }
    }

    test("unexpected mux SubError logs INTERNAL once with item requestId and subId without disturbing sibling streams") {
        coroutineScope {
            val logger = (LoggerFactory.getILoggerFactory() as LoggerContext)
                .getLogger("io.github.stream29.kodex.app.cloudbackend")
            val capture = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(capture)
            val catalogUpdates = MutableStateFlow(10L)
            val failingRoute = GlobalBusinessRoutes.getProvidersFlow
            val conflictRoute = GlobalBusinessRoutes.getEnvironmentsFlow
            val siblingRoute = GlobalBusinessRoutes.unifiedSessionCatalogNonce
            val streams = listOf<RegisteredBusinessStream<*, *, *>>(
                RegisteredBusinessStream(failingRoute) { _, _ ->
                    flow {
                        emit(emptyList())
                        throw IllegalStateException("mux unexpected boom; token=secret-mux-token")
                    }
                },
                RegisteredBusinessStream(conflictRoute) { _, _ ->
                    flow {
                        rejectBusiness(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT, "expected conflict")
                    }
                },
                RegisteredBusinessStream(siblingRoute) { _, _ -> catalogUpdates },
            ).associateBy { it.spec.id }
            val outbound = Channel<SubscriptionStreamFrame>(Channel.UNLIMITED)
            val context = CloudBusinessCall(
                BusinessObservation(GlobalBusinessRoutes.openSubscriptionStream, "req-outer-stream") {},
                CloudBusinessIdentity(BusinessCaller.OperatorBearer, sseTestCredential("mux-log")),
            ) { error("Unused legacy services") }
            val session = LocalMultiplexedSession(
                ref = SubscriptionStreamRef("AAAAAAAAAAAAAAAAAAAAAA"),
                credentialDigest = "device:mux-log",
                streamScope = this,
                context = context,
                lookupStreamById = streams::get,
                sendFrame = outbound::send,
                onSubCompletedInRedis = null,
            )
            try {
                withTimeout(5.seconds) {
                    val items = listOf(
                        BusinessSubscriptionItem(11L, "req-sub-internal", BusinessSubscriptionTarget(failingRoute.id)),
                        BusinessSubscriptionItem(12L, "req-sub-conflict", BusinessSubscriptionTarget(conflictRoute.id)),
                        BusinessSubscriptionItem(13L, "req-sub-sibling", BusinessSubscriptionTarget(siblingRoute.id)),
                    )
                    assertTrue(session.reconcileFromRedis { items.initialSnapshot() })
                    val initial = List(4) { outbound.receive() }
                    val subErrors = initial.filterIsInstance<SubscriptionStreamFrame.SubError>().associateBy { it.subId }
                    assertEquals(BusinessErrorCode.INTERNAL, subErrors.getValue(11L).error.code)
                    assertEquals("req-sub-internal", subErrors.getValue(11L).error.requestId)
                    assertEquals(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT, subErrors.getValue(12L).error.code)
                    assertEquals("req-sub-conflict", subErrors.getValue(12L).error.requestId)

                    // Sibling subscription stays alive and continues delivering snapshots.
                    catalogUpdates.value = 11L
                    val nextSibling = assertIs<SubscriptionStreamFrame.Snapshot>(outbound.receive())
                    assertEquals(13L, nextSibling.subId)
                    assertEquals(BusinessJson.encodeToElement(siblingRoute.responseSerializer, 11L), nextSibling.value)

                    val internalLogs = capture.list.filter {
                        it.level == Level.ERROR && "business internal failure" in it.formattedMessage
                    }
                    assertEquals(1, internalLogs.size, internalLogs.map { it.formattedMessage }.toString())
                    val event = internalLogs.single()
                    assertTrue("requestId=req-sub-internal" in event.formattedMessage, event.formattedMessage)
                    assertTrue("subId=11" in event.formattedMessage, event.formattedMessage)
                    assertTrue("code=INTERNAL" in event.formattedMessage, event.formattedMessage)
                    val chain = generateSequence(event.throwableProxy) { it.cause }.toList()
                    assertTrue(chain.any { "mux unexpected boom" in it.message.orEmpty() })
                    assertTrue(chain.none { "secret-mux-token" in it.message.orEmpty() })
                }
            } finally {
                session.closeAll()
                outbound.close()
                logger.detachAppender(capture)
                capture.stop()
            }
        }
    }
}

val cloudSubscriptionMultiplexerRedisLiveTest by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    test("two Jetty nodes synchronize G82/G83 over real Redis Lua and PubSub, survive busy TTL > 2x, and enforce credential isolation") {
        withTwoMuxRedisClients { redisNodeA, redisNodeB ->
            val namespace = "muxtest-" + UUID.randomUUID().toString().replace("-", "").take(12)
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
                val stateFlow = MutableStateFlow<TurnState>(TurnState.NotActive)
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
                        protocolVersion = TestBusinessProtocolVersion,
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
                                    listOf(1L),
                                    http.snapshots(
                                        GlobalBusinessRoutes.unifiedSessionCatalogNonce,
                                        Unit,
                                        Unit,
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
        }
    }

    test("registered G82/G83 recycle fields, preserve the capacity boundary, and clean up on disconnect") {
        withRedisMux { mux, namespace, redis ->
            val max = BusinessSubscriptionMaxPerStream.toLong()
            val config = CloudBackendServerConfig(sseMaxPerCredential = 1, sseMaxPerInstance = 2)
            withLocalBusinessSse(HTTP_1_1, config, multiplexer = mux) { fixture, client ->
                val finite = BusinessSubscriptionItem(
                    2L, "finite", BusinessSubscriptionTarget(
                        GlobalBusinessRoutes.followEnvironmentTerminalOutput.id,
                        path = mapOf("ref" to localTerminalRef.value),
                        query = mapOf("offset" to "0"),
                    ),
                )
                val invalid = BusinessSubscriptionItem(3L, "missing", BusinessSubscriptionTarget("missing"))
                val initial = listOf(muxItem(1L), finite, invalid)
                val ref = client.openMux(fixture, initial).use { stream ->
                    val ref = stream.opened()
                    val key = muxKey(namespace, ref)
                    val frames = List(5) { stream.nextMuxFrame() }
                    assertEquals(listOf(1L, 2L, 2L), frames.filterIsInstance<SubscriptionStreamFrame.Snapshot>().map { it.subId }.sorted())
                    assertEquals(SubscriptionStreamFrame.SubEof(2L), frames.filterIsInstance<SubscriptionStreamFrame.SubEof>().single())
                    assertEquals(BusinessErrorCode.INVALID_REQUEST, frames.filterIsInstance<SubscriptionStreamFrame.SubError>().single().error.code)
                    awaitMuxRedis { redis.hlen(key).awaitRedisCancellable() == 4L }
                    assertEquals(setOf("_cred", "_rev", "_maxSub", "sub:1"), redis.hkeys(key).awaitRedisCancellable().toSet())

                    client.openMux(fixture).use { it.checkHeadError(BusinessErrorCode.BUSY) }
                    client.openLocal(fixture, localSidebar, credential = 1).use { direct ->
                        assertEquals("event: snapshot\ndata: \"0\"\n\n", direct.nextEvent())
                        client.openMux(fixture, credential = 2).use { it.checkHeadError(BusinessErrorCode.BUSY) }
                        fixture.tick.value = 1L
                        assertEquals("event: snapshot\ndata: \"1\"\n\n", direct.nextEvent())
                    }
                    assertTrue(fixture.observations.any { it.sseLimit == BusinessSseLimitReason.CredentialFull })
                    assertTrue(fixture.observations.any { it.sseLimit == BusinessSseLimitReason.InstanceFull })

                    // Completed IDs cannot reopen; fill the other slots with fresh IDs.
                    val fill = (4L..(max + 2L)).map(::muxItem)
                    client.updateMux(fixture, ref, UpdateSubscriptionStreamRequest(1L, fill + finite)).use {
                        assertEquals(204, it.status)
                    }
                    assertEquals(3L + max, redis.hlen(key).awaitRedisCancellable())
                    // Duplicates are one removal. Without normalization this update admitted max + 1 fields.
                    val replacement = max + 3L
                    client.updateMux(fixture, ref, UpdateSubscriptionStreamRequest(
                        2L, listOf(muxItem(replacement), muxItem(replacement + 1)), listOf(1L, 1L),
                    )).use { it.checkHeadError(BusinessErrorCode.BUSY) }
                    assertEquals(3L + max, redis.hlen(key).awaitRedisCancellable())
                    assertEquals("1", redis.hget(key, "_rev").awaitRedisCancellable())
                    client.updateMux(fixture, ref, UpdateSubscriptionStreamRequest(
                        2L, listOf(muxItem(replacement)), listOf(1L, 1L),
                    )).use { assertEquals(204, it.status) }
                    assertFalse(redis.hexists(key, "sub:1").awaitRedisCancellable())
                    assertTrue(redis.hexists(key, "sub:$replacement").awaitRedisCancellable())
                    assertEquals(3L + max, redis.hlen(key).awaitRedisCancellable())
                    ref
                }
                awaitMuxRedis { redis.exists(muxKey(namespace, ref)).awaitRedisCancellable() == 0L }
                awaitSseState { fixture.subscriptions.snapshot().let { it.open == 0 && it.pending == 0 && it.inFlightBytes == 0 } }
                client.updateMux(fixture, ref, UpdateSubscriptionStreamRequest(3L)).use {
                    it.checkHeadError(BusinessErrorCode.SUBSCRIPTION_STREAM_NOT_FOUND)
                }
                client.openMux(fixture).use { reopened ->
                    val key = muxKey(namespace, reopened.opened())
                    fixture.subscriptions.stop()
                    val terminal = assertIs<BusinessSseFrame.Error>(reopened.nextMuxEvent())
                    assertEquals(BusinessErrorCode.UNAVAILABLE, terminal.error.code)
                    assertEquals(null, reopened.nextFrame())
                    awaitMuxRedis { redis.exists(key).awaitRedisCancellable() == 0L }
                }
            }
        }
    }

    test("idle G82 renews Redis TTL and ends after authoritative expiry") {
        withRedisMux(ttlMs = 1_500L, refreshMs = 300L) { mux, namespace, redis ->
            withLocalBusinessSse(HTTP_1_1, timing = BusinessIoTiming(keepalive = 100.milliseconds), multiplexer = mux) { fixture, client ->
                client.openMux(fixture).use { stream ->
                    val key = muxKey(namespace, stream.opened())
                    val start = TimeSource.Monotonic.markNow()
                    while (start.elapsedNow() < 3.seconds) assertEquals(BusinessSseKeepalive, stream.nextFrame())
                    assertTrue(redis.pttl(key).awaitRedisCancellable() in 1L..1_500L)

                    // Force the missing-key branch without restarting or affecting any shared Redis.
                    assertEquals(true, redis.pexpire(key, 0L).awaitRedisCancellable())
                    val terminal = assertIs<BusinessSseFrame.Error>(stream.nextMuxEvent())
                    assertEquals(BusinessErrorCode.UNAVAILABLE, terminal.error.code)
                    assertEquals(null, stream.nextFrame())
                }
                awaitSseState { fixture.subscriptions.snapshot().open == 0 }
            }
        }
    }

    test("the original Redis TTL reclaims the key when owner cleanup is unavailable") {
        withTwoMuxRedisClients { owner, observer ->
            val namespace = UUID.randomUUID().toString()
            val redis = observer.connectStrings().async()
            CloudSubscriptionMultiplexer(owner, namespace, 3_000L, 500.milliseconds).use { mux ->
                withLocalBusinessSse(HTTP_1_1, multiplexer = mux) { fixture, client ->
                    val key = client.openMux(fixture).use { stream ->
                        val key = muxKey(namespace, stream.opened())
                        val initialTtl = redis.pttl(key).awaitRedisCancellable()
                        assertTrue(initialTtl in 1L..3_000L, "Expected an expiring stream before owner shutdown, PTTL=$initialTtl")
                        // Closing the mux alone no longer takes down the owner's shared Redis connection.
                        owner.close()
                        assertTrue(owner.isClosed)
                        key
                    }
                    awaitSseState(2.seconds) { fixture.subscriptions.snapshot().open == 0 }
                    val remainingTtl = redis.pttl(key).awaitRedisCancellable()
                    assertTrue(remainingTtl in 1L..3_000L, "Expected TTL fallback after owner shutdown, PTTL=$remainingTtl")
                    awaitMuxRedis { redis.pttl(key).awaitRedisCancellable() == -2L }
                }
            }
        }
    }

    test("slow G82 write frees Redis and its lease without interrupting direct SSE") {
        val timing = BusinessIoTiming(keepalive = 150.milliseconds, write = 800.milliseconds)
        withRedisMux { mux, namespace, redis ->
            withLocalBusinessSse(HTTP_2, timing = timing, multiplexer = mux) { fixture, client ->
                client.openLocal(fixture, localSidebar, track = "direct").use { direct ->
                    assertEquals(HTTP_2, direct.response.version())
                    assertEquals("event: snapshot\ndata: \"0\"\n\n", direct.nextEvent())
                    val flood = BusinessSubscriptionItem(
                        1L, "slow", BusinessSubscriptionTarget(StatelessAgentRoutes.turnState.id, path = mapOf("agentId" to "42")),
                    )
                    client.openMux(fixture, listOf(flood), track = "mux").use { slow ->
                        assertEquals(HTTP_2, slow.response.version())
                        val key = muxKey(namespace, slow.opened())
                        assertEquals(fixture.trackedConnections.getValue("direct"), fixture.trackedConnections.getValue("mux"))
                        fixture.trigger.complete(Unit)
                        // Do not read the mux body again: real HTTP/2 backpressure.
                        awaitSseState(12.seconds) {
                            fixture.observations.any { it.operation == "G82" && it.sseLimit == BusinessSseLimitReason.SlowWriter }
                        }
                        awaitMuxRedis { redis.exists(key).awaitRedisCancellable() == 0L }
                        awaitSseState {
                            fixture.subscriptions.snapshot().let { it.open == 1 && it.pending == 0 && it.inFlightBytes == 0 }
                        }
                        fixture.tick.value = 1L
                        assertEquals("event: snapshot\ndata: \"1\"\n\n", direct.nextEvent())
                        client.openLocal(fixture, localUnary).use { assertEquals("[]", it.body()) }
                    }
                }
            }
        }
    }
}

private fun muxItem(id: Long) =
    BusinessSubscriptionItem(id, "req-$id", BusinessSubscriptionTarget(GlobalBusinessRoutes.unifiedSessionCatalogNonce.id))

private fun muxKey(namespace: String, ref: SubscriptionStreamRef) =
    "kodex:sse-mux:v1:$namespace:stream:${ref.value}"

private suspend fun JdkHttpClient.openMux(
    fixture: LocalBusinessSseFixture,
    items: List<BusinessSubscriptionItem> = emptyList(),
    credential: Int = 0,
    track: String? = null,
) = openLocal(fixture, "/api/subscriptions/streams", credential, track,
    BusinessJson.encode(OpenSubscriptionStreamRequest.serializer(), OpenSubscriptionStreamRequest(items)))

private suspend fun JdkHttpClient.updateMux(
    fixture: LocalBusinessSseFixture,
    ref: SubscriptionStreamRef,
    request: UpdateSubscriptionStreamRequest,
) = openLocal(fixture, "/api/subscriptions/streams/${ref.value}/update",
    json = BusinessJson.encode(UpdateSubscriptionStreamRequest.serializer(), request))

private suspend fun LocalSseReply.nextMuxEvent() = BusinessSse.decodeFrame(
    nextEvent().encodeToByteArray(), BusinessSseEvent.Snapshot, SubscriptionStreamFrame.serializer(),
)

private suspend fun LocalSseReply.nextMuxFrame() =
    assertIs<BusinessSseFrame.Value<SubscriptionStreamFrame>>(nextMuxEvent()).value

private suspend fun LocalSseReply.opened(): SubscriptionStreamRef {
    assertEquals(200, status)
    return assertIs<SubscriptionStreamFrame.Opened>(nextMuxFrame()).streamRef
}

private suspend fun awaitMuxRedis(check: suspend () -> Boolean) = withTimeout(6.seconds) {
    while (!check()) delay(20.milliseconds)
}

private fun List<BusinessSubscriptionItem>.initialSnapshot() =
    RedisDesiredSnapshot(0L, associateBy { it.subId }, maxOf { it.subId })

private suspend fun withRedisMux(
    ttlMs: Long = DefaultStreamRedisTtlMs,
    refreshMs: Long = DefaultStreamRedisRefreshInterval.inWholeMilliseconds,
    block: suspend CoroutineScope.(CloudSubscriptionMultiplexer, String, RedisAsyncCommands<String, String>) -> Unit,
) = withEphemeralMuxRedis { uri ->
    SharedRedisClient.open(RedisConnectionConfig(uri)).use { shared ->
        val namespace = UUID.randomUUID().toString()
        CloudSubscriptionMultiplexer(shared, namespace, ttlMs, refreshMs.milliseconds).use { mux ->
            coroutineScope { block(mux, namespace, shared.connectStrings().async()) }
        }
    }
}

private suspend fun withTwoMuxRedisClients(block: suspend (SharedRedisClient, SharedRedisClient) -> Unit) =
    withEphemeralMuxRedis { uri ->
        SharedRedisClient.open(RedisConnectionConfig(uri)).use { first ->
            SharedRedisClient.open(RedisConnectionConfig(uri)).use { second -> block(first, second) }
        }
    }

/** Never consume the general cloud test URI: these cases deliberately expire fixture state. */
private suspend fun withEphemeralMuxRedis(block: suspend (String) -> Unit) {
    val temp = Files.createTempDirectory(Path.of("/tmp"), "wt-multiplex-redis-").toFile()
    try {
        val loopback = InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        val password = UUID.randomUUID().toString()
        val log = temp.resolve("redis.log")
        val process = ProcessBuilder(
            "redis-server", "--bind", "127.0.0.1", "--port", "$port", "--dir", temp.absolutePath,
            "--save", "", "--appendonly", "no", "--daemonize", "no", "--requirepass", password,
        ).redirectErrorStream(true).redirectOutput(log).start()
        try {
            awaitMuxRedis {
                check(process.isAlive) { "Ephemeral Redis exited: ${log.readText()}" }
                runCatching {
                    Socket().use { it.connect(InetSocketAddress(loopback, port), 100) }
                }.isSuccess
            }
            block("redis://:$password@127.0.0.1:$port/0")
        } finally {
            process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                check(process.waitFor(2, TimeUnit.SECONDS)) { "Ephemeral Redis did not exit" }
            }
        }
    } finally {
        check(temp.deleteRecursively()) { "Could not remove ephemeral Redis directory $temp" }
    }
}
