package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.cli.auth.ProviderMutationResult
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.clientagent.ClientAgentConfig
import io.github.stream29.kodex.clientagent.ClientAgentDaemon
import io.github.stream29.kodex.clientagent.ClientAgentSessionState
import io.github.stream29.kodex.clientagent.DefaultClientAgentExecutor
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FailedResponse
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentPreview
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.ActiveTextMaxChunkBytes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.OutputPart
import io.github.stream29.kodex.rpc.models.OutputPresentation
import io.github.stream29.kodex.rpc.models.OutputSlot
import io.github.stream29.kodex.rpc.models.OutputToolKind
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.rpc.server.ActiveTextAppendResult
import io.github.stream29.kodex.rpc.server.ActiveTextRuntime
import io.github.stream29.kodex.rpc.server.ActiveTextSink
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.request.path
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonPrimitive
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val activeTextEnv = EnvironmentId("fixture")
private val activeTextModel = OpenAiModelId("fhp-07-model")

val activeTextDomainTest by testSuite(
    compartment = { TestCompartment.RealTime },
    testConfig = if (System.getenv("KODEX_TEST_CLOUD_PG_HOST") == null) TestConfig.disable() else TestConfig,
) {
    test("TEXT-01 multi-field non-empty init prefix replacement placeholders tools and unknown") {
        val gate = CompletableDeferred<Unit>()
        val msgDoneGate = CompletableDeferred<Unit>()
        val unknownGate = CompletableDeferred<Unit>()
        val agentMessageSeen = CompletableDeferred<Unit>()
        val reasoningSeen = CompletableDeferred<Unit>()
        val searchSeen = CompletableDeferred<Unit>()
        val turnCounter = AtomicInteger()
        withRealActiveTextHttp(
            createClient = {
                mockOpenAiClient {
                    listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                    createResponse {
                        when (turnCounter.getAndIncrement()) {
                            0 -> flow {
                                val msg = ResponseItem.Message(
                                    id = ResponseItemId("msg-1"),
                                    role = MessageRole.Assistant,
                                    content = listOf(
                                        ContentItem.OutputText("Init0 "),
                                        ContentItem.InputImage("https://example.invalid/img.png"),
                                    ),
                                )
                                emit(ResponsesStreamEvent.OutputItemAdded(0, msg))
                                emit(ResponsesStreamEvent.OutputTextDelta("msg-1", 0, 0, "tail"))
                                emit(
                                    ResponsesStreamEvent.ContentPartAdded(
                                        "msg-1", 0, 2, ContentItem.OutputText("Second "),
                                    ),
                                )
                                emit(ResponsesStreamEvent.OutputTextDelta("msg-1", 0, 2, "field"))
                                gate.await()
                                // Modify prefix on content 0: must assign a new TextKey while preserving content 2!
                                emit(ResponsesStreamEvent.OutputTextDone("msg-1", 0, 0, "Replaced0"))
                                msgDoneGate.await()
                                emit(
                                    ResponsesStreamEvent.OutputItemDone(
                                        0,
                                        msg.copy(
                                            content = listOf(
                                                ContentItem.OutputText("Replaced0"),
                                                ContentItem.InputImage("https://example.invalid/img.png"),
                                                ContentItem.OutputText("Second field"),
                                            ),
                                        ),
                                    ),
                                )
                                // Also emit AgentMessage with encrypted content + Reasoning + WebSearch Tool + Unknown.
                                val agentMsg = ResponseItem.AgentMessage(
                                    id = ResponseItemId("amsg-1"),
                                    author = "worker",
                                    recipient = "parent",
                                    content = listOf(
                                        AgentMessageInputContent.EncryptedContent("SECRET_CIPHERTEXT"),
                                        AgentMessageInputContent.InputText("visible note"),
                                    ),
                                )
                                emit(ResponsesStreamEvent.OutputItemAdded(1, agentMsg))
                                agentMessageSeen.await()
                                emit(ResponsesStreamEvent.OutputItemDone(1, agentMsg))

                                val reasoning = ResponseItem.Reasoning(
                                    id = ResponseItemId("rsn-1"),
                                    summary = listOf(ReasoningItemReasoningSummary.SummaryText("Thinking...")),
                                )
                                emit(ResponsesStreamEvent.OutputItemAdded(2, reasoning))
                                reasoningSeen.await()
                                emit(ResponsesStreamEvent.OutputItemDone(2, reasoning))

                                val ws = ResponseItem.WebSearchCall(id = ResponseItemId("ws-1"), status = "in_progress")
                                emit(ResponsesStreamEvent.OutputItemAdded(3, ws))
                                emit(ResponsesStreamEvent.WebSearchCallSearching("ws-1", 3))
                                searchSeen.await()
                                emit(ResponsesStreamEvent.OutputItemDone(3, ws.copy(status = "completed")))

                                val other = ResponseItem.Other
                                emit(ResponsesStreamEvent.OutputItemAdded(4, other))
                                emit(ResponsesStreamEvent.Other(JsonPrimitive("diag-visible")))
                                unknownGate.await()
                                emit(ResponsesStreamEvent.OutputItemDone(4, other))

                                emit(ResponsesStreamEvent.Completed(Response(id = "resp-1", endTurn = true)))
                            }
                            else -> flow { emit(ResponsesStreamEvent.Completed(Response(id = "resp-2", endTurn = true))) }
                        }
                    }
                }
            },
        ) { f ->
            val id = f.root()
            val statesSeen = java.util.concurrent.CopyOnWriteArrayList<AgentStateSnapshot>()
            val collectorScope = CoroutineScope(coroutineContext)
            val stateJob = collectorScope.launch {
                f.business { a ->
                    a.getStateFlow(id).collect { state ->
                        statesSeen.add(state)
                        // These are live snapshots, not a lossless event log. Keep each fixture
                        // output active until the HTTP subscriber has observed it.
                        when (state) {
                            is AgentStateSnapshot.ActiveOutput.AgentMessage ->
                                if (state.parts.size == 2) agentMessageSeen.complete(Unit)
                            is AgentStateSnapshot.ActiveOutput.Reasoning ->
                                if (state.parts.isNotEmpty()) reasoningSeen.complete(Unit)
                            is AgentStateSnapshot.ActiveOutput.ToolCall ->
                                if (state.presentation.kind == OutputToolKind.WebSearch &&
                                    state.presentation.status == "searching"
                                ) searchSeen.complete(Unit)
                            else -> Unit
                        }
                    }
                }
            }
            try {
                f.business { a ->
                    a.submit(id, listOf(ContentItem.InputText("go")))
                    a.requestResume(id)

                    // Wait until message has slot 0 (Text), slot 1 (ImagePlaceholder), slot 2 (Text).
                    val initialSnap = a.getStateFlow(id).filterIsInstance<AgentStateSnapshot.ActiveOutput.Message>().first {
                        it.parts.size == 3 &&
                            it.parts[0] is OutputPart.Text &&
                            it.parts[1] is OutputPart.ImagePlaceholder &&
                            it.parts[2] is OutputPart.Text
                    }
                    assertEquals(OutputPresentation.Message(MessageRole.Assistant), initialSnap.presentation)
                    assertEquals(initialSnap, a.getState(id))

                    val oldKey0 = (initialSnap.parts[0] as OutputPart.Text).textKey
                    val key2 = (initialSnap.parts[2] as OutputPart.Text).textKey
                    val read0 = async {
                        val out = StringBuilder()
                        val err = assertFailsWith<BusinessCallException> {
                            a.followText(id, initialSnap.nonce, oldKey0, 0u).collect { out.append(it) }
                        }
                        assertEquals(BusinessErrorCode.OUTPUT_NOT_CURRENT, assertIs<BusinessCallFailure.Reported>(err.failure).error.code)
                        out.toString()
                    }
                    eventually { read0.isActive }
                    // Confirm initial non-empty text + delta arrived before prefix replacement.
                    withTimeout(8.seconds) {
                        a.awaitText(id, initialSnap, oldKey0, "Init0 tail")
                        a.awaitText(id, initialSnap, key2, "Second field")
                    }

                        gate.complete(Unit)

                        // Prefix replaced on slot 0 -> new TextKey while slot 2 keeps key2!
                        val replacedSnap = a.getStateFlow(id).filterIsInstance<AgentStateSnapshot.ActiveOutput.Message>().first {
                            it.nonce == initialSnap.nonce &&
                                it.parts.size == 3 &&
                                (it.parts[0] as? OutputPart.Text)?.let { p -> p.textKey != oldKey0 } == true
                        }
                        val newKey0 = (replacedSnap.parts[0] as OutputPart.Text).textKey
                        assertEquals(key2, (replacedSnap.parts[2] as OutputPart.Text).textKey)
                        assertEquals("Init0 tail", read0.await())

                        // Old key0 must return OUTPUT_NOT_CURRENT immediately on new read.
                        val staleErr = assertFailsWith<BusinessCallException> {
                            a.followText(id, initialSnap.nonce, oldKey0, 0u).first()
                        }
                        assertEquals(BusinessErrorCode.OUTPUT_NOT_CURRENT, assertIs<BusinessCallFailure.Reported>(staleErr.failure).error.code)

                        withTimeout(8.seconds) { a.awaitText(id, replacedSnap, newKey0, "Replaced0") }
                        assertNotEquals(oldKey0, newKey0)

                    msgDoneGate.complete(Unit)
                    eventually {
                        statesSeen.filterIsInstance<AgentStateSnapshot.ActiveOutput.Unknown>().any {
                            it.presentation.diagnostic?.payload == JsonPrimitive("diag-visible")
                        }
                    }
                    unknownGate.complete(Unit)
                    a.getRunningTurnFlow(id).first { !it }
                }

                // Verify AgentMessage encrypted placeholder (no ciphertext!), Reasoning, WebSearch, Unknown appeared.
                val agentSnap = statesSeen.filterIsInstance<AgentStateSnapshot.ActiveOutput.AgentMessage>().first {
                    it.parts.size == 2
                }
                assertEquals(OutputPresentation.AgentMessage("worker", "parent"), agentSnap.presentation)
                assertIs<OutputPart.EncryptedPlaceholder>(agentSnap.parts.single { it.slot == OutputSlot.AgentMessageContent(0) })
                assertIs<OutputPart.Text>(agentSnap.parts.single { it.slot == OutputSlot.AgentMessageContent(1) })

                val reasoningSnap = statesSeen.filterIsInstance<AgentStateSnapshot.ActiveOutput.Reasoning>().first {
                    it.parts.isNotEmpty()
                }
                assertEquals(OutputSlot.ReasoningSummary(0), reasoningSnap.parts.single().slot)

                assertTrue(
                    statesSeen.filterIsInstance<AgentStateSnapshot.ActiveOutput.ToolCall>().any {
                        it.presentation.kind == OutputToolKind.WebSearch && it.presentation.status == "searching"
                    },
                )
                assertTrue(
                    statesSeen.filterIsInstance<AgentStateSnapshot.ActiveOutput.Unknown>().any {
                        it.presentation.diagnostic?.payload == JsonPrimitive("diag-visible")
                    },
                )
            } finally {
                stateJob.cancelAndJoin()
            }
        }
    }

    test("TEXT-02 concurrent readers torn SSE recovery UTF-8 boundaries and large multi-byte chunks") {
        val holdStream = CompletableDeferred<Unit>()
        // Create a > ActiveTextMaxChunkBytes (16 KiB) string with a 4-byte emoji crossing the 16384-byte boundary!
        val prefix16kMinus2 = "x".repeat(ActiveTextMaxChunkBytes - 2)
        val largeUnicode = prefix16kMinus2 + "🙂" + "y".repeat(4000)

        withRealActiveTextHttp(
            createClient = {
                mockOpenAiClient {
                    listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                    createResponse {
                        flow {
                            val msg = ResponseItem.Message(id = ResponseItemId("msg-utf8"), role = MessageRole.Assistant, content = emptyList())
                            emit(ResponsesStreamEvent.OutputItemAdded(0, msg))
                            emit(ResponsesStreamEvent.OutputTextDelta("msg-utf8", 0, 0, "a中🙂\r\n"))
                            emit(ResponsesStreamEvent.ContentPartAdded("msg-utf8", 0, 1, ContentItem.OutputText(largeUnicode)))
                            holdStream.await()
                            emit(ResponsesStreamEvent.OutputItemDone(0, msg.copy(content = listOf(ContentItem.OutputText("a中🙂\r\n"), ContentItem.OutputText(largeUnicode)))))
                            emit(ResponsesStreamEvent.Completed(Response(id = "resp-u", endTurn = true)))
                        }
                    }
                }
            },
        ) { f ->
            val id = f.root()
            f.business { a ->
                a.submit(id, listOf(ContentItem.InputText("utf8")))
                a.requestResume(id)

                val snap = a.getStateFlow(id).filterIsInstance<AgentStateSnapshot.ActiveOutput.Message>().first {
                    it.parts.size == 2
                }
                val key0 = (snap.parts[0] as OutputPart.Text).textKey
                val key1 = (snap.parts[1] as OutputPart.Text).textKey

                // Validate UTF-8 boundary rejections and out-of-range on "a中🙂\r\n" (10 bytes: 0,1,4,8,9,10).
                HttpClient(CIO).use { raw ->
                    for (badBoundary in listOf(2u, 3u, 5u, 6u, 7u)) {
                        val resp = raw.get("${f.url}/api/agents/${id.value}/outputs/${snap.nonce}/parts/${key0.value}?offset=$badBoundary") {
                            bearerAuth(f.operator)
                        }
                        assertEquals(416, resp.status.value)
                        assertEquals(BusinessErrorCode.OFFSET_NOT_UTF8_BOUNDARY, BusinessJson.decode(BusinessError.serializer(), resp.bodyAsText()).code)
                    }
                    val oob = raw.get("${f.url}/api/agents/${id.value}/outputs/${snap.nonce}/parts/${key0.value}?offset=11") {
                        bearerAuth(f.operator)
                    }
                    assertEquals(416, oob.status.value)
                    assertEquals(BusinessErrorCode.OFFSET_OUT_OF_RANGE, BusinessJson.decode(BusinessError.serializer(), oob.bodyAsText()).code)
                }

                // Concurrent reader 1 + torn SSE frame recovery via BusinessHttpClient (`followText`),
                // alongside concurrent reader 2 on the exact same field!
                f.tearPathPrefix.set("/api/agents/${id.value}/outputs/${snap.nonce}/parts/${key0.value}")
                val reader1 = async {
                    val buf = StringBuilder()
                    val err = assertFailsWith<BusinessCallException> {
                        a.followText(id, snap.nonce, key0, 0u).collect { buf.append(it) }
                    }
                    assertEquals(BusinessErrorCode.OUTPUT_NOT_CURRENT, assertIs<BusinessCallFailure.Reported>(err.failure).error.code)
                    buf.toString()
                }
                val reader2 = async {
                    val buf = StringBuilder()
                    val err = assertFailsWith<BusinessCallException> {
                        a.followText(id, snap.nonce, key0, 1u).collect { buf.append(it) }
                    }
                    assertEquals(BusinessErrorCode.OUTPUT_NOT_CURRENT, assertIs<BusinessCallFailure.Reported>(err.failure).error.code)
                    buf.toString()
                }

                // Large multi-byte chunk reader: every chunk must be <= ActiveTextMaxChunkBytes and decode cleanly.
                val largeChunks = mutableListOf<String>()
                val largeJob = async {
                    assertFailsWith<BusinessCallException> {
                        a.followText(id, snap.nonce, key1, 0u).collect { chunk ->
                            assertTrue(BusinessUtf8.byteCount(chunk) <= ActiveTextMaxChunkBytes.toUInt())
                            largeChunks.add(chunk)
                        }
                    }
                }
                withTimeout(8.seconds) {
                    while (largeChunks.sumOf { it.length } < largeUnicode.length) delay(15)
                }
                assertTrue(largeChunks.size >= 2)
                assertEquals(largeUnicode, largeChunks.joinToString(""))

                holdStream.complete(Unit)
                assertEquals("a中🙂\r\n", reader1.await())
                assertEquals("中🙂\r\n", reader2.await())
                largeJob.await()
                a.getRunningTurnFlow(id).first { !it }
            }
        }
    }

    test("TEXT-02b missed PubSub notification fallback and tail TTL expiry OUTPUT_NOT_RETAINED without reader extension") {
        val virtualClock = AtomicLong(1_000_000L)
        val holdStream = CompletableDeferred<Unit>()
        withRealActiveTextHttp(
            idleRetention = 300.milliseconds,
            absoluteRetention = 1000.milliseconds,
            readFallbackInterval = 120.milliseconds,
            nowMs = { virtualClock.get() },
            createClient = {
                mockOpenAiClient {
                    listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                    createResponse {
                        flow {
                            val msg = ResponseItem.Message(id = ResponseItemId("msg-ttl"), role = MessageRole.Assistant, content = emptyList())
                            emit(ResponsesStreamEvent.OutputItemAdded(0, msg))
                            // Empty initial string buffer!
                            emit(ResponsesStreamEvent.ContentPartAdded("msg-ttl", 0, 0, ContentItem.OutputText("")))
                            holdStream.await()
                            emit(ResponsesStreamEvent.OutputItemDone(0, msg))
                            emit(ResponsesStreamEvent.Completed(Response(id = "resp-ttl", endTurn = true)))
                        }
                    }
                }
            },
        ) { f ->
            val id = f.root()
            f.business { a ->
                a.submit(id, listOf(ContentItem.InputText("ttl")))
                a.requestResume(id)

                val snap = a.getStateFlow(id).filterIsInstance<AgentStateSnapshot.ActiveOutput.Message>().first {
                    it.parts.size == 1
                }
                val key = (snap.parts[0] as OutputPart.Text).textKey

                // 1. Missed Pub/Sub notification: append directly in Redis WITHOUT PUBLISH; fallback poll must deliver it.
                val bufRedisKey = "${f.prefix}:active-text:buf:${id.value}:${snap.nonce}:${key.value}"
                val readerChunks = mutableListOf<String>()
                val readerJob = async {
                    assertFailsWith<BusinessCallException> {
                        a.followText(id, snap.nonce, key, 0u).collect { readerChunks.add(it) }
                    }
                }
                withTimeout(5.seconds) {
                    f.fixture.redis.connectStrings().use { conn ->
                        conn.async().append(bufRedisKey, "missed-notify").awaitRedisCancellable()
                    }
                    while (readerChunks.joinToString("") != "missed-notify") delay(20)
                }

                // 2. Advance virtual clock past idleRetention while reader is actively polling at tail:
                // readers NEVER extend TTL -> must receive OUTPUT_NOT_RETAINED (410)!
                virtualClock.addAndGet(400L)
                val failure = readerJob.await()
                assertEquals(BusinessErrorCode.OUTPUT_NOT_RETAINED, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)

                // New request on the still-current output must also reject pre-header with 410 OUTPUT_NOT_RETAINED.
                val err = assertFailsWith<BusinessCallException> {
                    a.followText(id, snap.nonce, key, 13u).first()
                }
                assertEquals(BusinessErrorCode.OUTPUT_NOT_RETAINED, assertIs<BusinessCallFailure.Reported>(err.failure).error.code)

                holdStream.complete(Unit)
                a.getRunningTurnFlow(id).first { !it }
            }
        }
    }

    test("TEXT-03 unknown append receipt stale epoch and capacity overflow degrade preview without cancelling generation") {
        val failNextAppend = AtomicBoolean(false)
        val appendDone = CompletableDeferred<Unit>()
        val holdAfterFailure = CompletableDeferred<Unit>()
        val holdAfterOverflow = CompletableDeferred<Unit>()
        val turnCounter = AtomicInteger()

        withRealActiveTextHttp(
            maxFieldBytes = 32,
            maxOutputBytes = 48,
            createClient = {
                mockOpenAiClient {
                    listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                    createResponse {
                        when (turnCounter.getAndIncrement()) {
                            0 -> flow {
                                val msg = ResponseItem.Message(id = ResponseItemId("msg-unk"), role = MessageRole.Assistant, content = emptyList())
                                emit(ResponsesStreamEvent.OutputItemAdded(0, msg))
                                emit(ResponsesStreamEvent.OutputTextDelta("msg-unk", 0, 0, "ok-"))
                                emit(ResponsesStreamEvent.OutputTextDelta("msg-unk", 0, 0, "lost-receipt"))
                                holdAfterFailure.await()
                                emit(ResponsesStreamEvent.OutputTextDelta("msg-unk", 0, 0, "-after-recover"))
                                emit(
                                    ResponsesStreamEvent.OutputItemDone(
                                        0, msg.copy(content = listOf(ContentItem.OutputText("ok-lost-receipt-after-recover"))),
                                    ),
                                )
                                emit(ResponsesStreamEvent.Completed(Response(id = "resp-unk", endTurn = true)))
                            }
                            else -> flow {
                                // Exceed maxFieldBytes (32) -> must degrade to TextUnavailable without cancelling turn!
                                val msg = ResponseItem.Message(id = ResponseItemId("msg-cap"), role = MessageRole.Assistant, content = emptyList())
                                emit(ResponsesStreamEvent.OutputItemAdded(0, msg))
                                emit(ResponsesStreamEvent.OutputTextDelta("msg-cap", 0, 0, "0123456789abcdef"))
                                emit(ResponsesStreamEvent.OutputTextDelta("msg-cap", 0, 0, "0123456789abcdef0123"))
                                holdAfterOverflow.await()
                                emit(
                                    ResponsesStreamEvent.OutputItemDone(
                                        0, msg.copy(content = listOf(ContentItem.OutputText("0123456789abcdef0123456789abcdef0123"))),
                                    ),
                                )
                                emit(ResponsesStreamEvent.Completed(Response(id = "resp-cap", endTurn = true)))
                            }
                        }
                    }
                }
            },
        ) { f ->
            // Wrap ActiveTextSink to simulate an unknown append receipt after first write.
            val delegate = f.store
            val runtime = f.services.runtime as ActiveTextRuntime
            runtime.attachActiveTextSink(object : ActiveTextSink by delegate {
                override suspend fun appendPart(
                    agentId: AgentId, nonce: Long, ownerEpoch: Long, textKey: TextKey, expectedOffset: Long, deltaUtf8: ByteArray,
                ): ActiveTextAppendResult {
                    if (failNextAppend.compareAndSet(true, false)) {
                        appendDone.complete(Unit)
                        return ActiveTextAppendResult.Rejected
                    }
                    return delegate.appendPart(agentId, nonce, ownerEpoch, textKey, expectedOffset, deltaUtf8)
                }
            })

            // Verify stale ownerEpoch write is directly rejected by Redis Lua fence.
            val staleKey = TextKey("AAAAAAAAAAAAAAAAAAAAAA")
            assertEquals(
                io.github.stream29.kodex.rpc.server.ActiveTextInitResult.Initialized,
                delegate.initPart(AgentId(999), 1L, ownerEpoch = 100L, staleKey, "hi".encodeToByteArray()),
            )
            assertEquals(
                ActiveTextAppendResult.Rejected,
                delegate.appendPart(AgentId(999), 1L, ownerEpoch = 999L, staleKey, 2L, "!".encodeToByteArray()),
            )

            val id = f.root()
            f.business { a ->
                failNextAppend.set(true)
                a.submit(id, listOf(ContentItem.InputText("unknown-receipt")))
                a.requestResume(id)

                appendDone.await()
                val degraded = a.getStateFlow(id).filterIsInstance<AgentStateSnapshot.ActiveOutput.Message>().first {
                    it.parts.firstOrNull() is OutputPart.TextUnavailable
                }
                assertIs<OutputPart.TextUnavailable>(degraded.parts.single())
                holdAfterFailure.complete(Unit)
                a.getRunningTurnFlow(id).first { !it }
                // Full output still committed to durable history despite degraded preview!
                val lastIdx = a.getLatestIndex(id)
                val commits = a.getLastCommitsIn(
                    id, a.getCacheNonce(id), 0, lastIdx, types = setOf(AgentCommitType.AssistantMessageFinal), limit = 1,
                )
                assertTrue(commits.single().toString().contains("ok-lost-receipt-after-recover"))

                // Second turn: capacity overflow degrades to TextUnavailable without cancelling generation.
                a.submit(id, listOf(ContentItem.InputText("overflow")))
                a.requestResume(id)
                a.getStateFlow(id).filterIsInstance<AgentStateSnapshot.ActiveOutput.Message>().first {
                    it.parts.firstOrNull() is OutputPart.TextUnavailable
                }
                holdAfterOverflow.complete(Unit)
                a.getRunningTurnFlow(id).first { !it }
                val afterCap = a.getLatestIndex(id)
                assertTrue(afterCap > lastIdx)
            }
        }
    }

    test("TEXT-03b slow reader isolated from short requests, including cross-agent CLI reads") {
        val holdStream = CompletableDeferred<Unit>()
        withRealActiveTextHttp(
            createClient = {
                mockOpenAiClient {
                    listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                    createResponse {
                        flow {
                            val msg = ResponseItem.Message(id = ResponseItemId("msg-slow"), role = MessageRole.Assistant, content = emptyList())
                            emit(ResponsesStreamEvent.OutputItemAdded(0, msg))
                            emit(ResponsesStreamEvent.OutputTextDelta("msg-slow", 0, 0, "hello slow"))
                            holdStream.await()
                            emit(ResponsesStreamEvent.OutputItemDone(0, msg.copy(content = listOf(ContentItem.OutputText("hello slow")))))
                            emit(ResponsesStreamEvent.Completed(Response(id = "resp-slow", endTurn = true)))
                        }
                    }
                }
            },
        ) { f ->
            val id = f.root()
            val other = f.root()
            val cliToken = f.cli(id)

            f.business { a ->
                a.submit(id, listOf(ContentItem.InputText("slow")))
                a.requestResume(id)
                val snap = a.getStateFlow(id).filterIsInstance<AgentStateSnapshot.ActiveOutput.Message>().first {
                    it.parts.isNotEmpty()
                }
                val key = (snap.parts.single() as OutputPart.Text).textKey

                // Open a raw TCP socket that reads only HTTP headers and stops reading (stalled reader).
                val port = java.net.URI(f.url).port
                Socket().use { slowSocket ->
                    slowSocket.connect(InetSocketAddress("127.0.0.1", port), 3_000)
                    slowSocket.soTimeout = 3_000
                    val req = "GET /api/agents/${id.value}/outputs/${snap.nonce}/parts/${key.value}?offset=0 HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:$port\r\nAuthorization: Bearer ${f.operator}\r\nAccept: text/event-stream\r\n\r\n"
                    slowSocket.getOutputStream().write(req.encodeToByteArray())
                    slowSocket.getOutputStream().flush()
                    val headerByte = slowSocket.getInputStream().read()
                    assertTrue(headerByte > 0)

                    // While slowSocket sits stalled, short requests (getState, listDirectories) & second reader run fast!
                    withTimeout(3.seconds) {
                        assertEquals(snap, a.getState(id))
                        val dirResult = withBearerBusinessHttpClient(f.url, f.operator, { cfg -> HttpClient(CIO) { cfg(this) } }) { client ->
                            client.unary(GlobalBusinessRoutes.listDirectories, Unit, DirectoryQuery(".", f.fixture.root.toString(), activeTextEnv.value))
                        }
                        assertIs<DirectoryListResult.Directories>(dirResult)

                        f.business(cliToken) { cli ->
                            assertEquals(snap, cli.getState(id))
                            assertEquals(a.getState(other), cli.getState(other))
                        }
                    }
                }
                holdStream.complete(Unit)
                a.getRunningTurnFlow(id).first { !it }
            }
        }
    }

    test("TEXT-04 history handoff in both orders and failed turn without history") {
        val turnCounter = AtomicInteger()
        val holdBeforeDone = CompletableDeferred<Unit>()
        val holdSecondBeforeDone = CompletableDeferred<Unit>()
        withRealActiveTextHttp(
            createClient = {
                mockOpenAiClient {
                    listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                    createResponse {
                        when (turnCounter.getAndIncrement()) {
                            0 -> flow {
                                val msg = ResponseItem.Message(id = ResponseItemId("msg-h1"), role = MessageRole.Assistant, content = emptyList())
                                emit(ResponsesStreamEvent.OutputItemAdded(0, msg))
                                emit(ResponsesStreamEvent.OutputTextDelta("msg-h1", 0, 0, "first-commit"))
                                holdBeforeDone.await()
                                emit(ResponsesStreamEvent.OutputItemDone(0, msg.copy(content = listOf(ContentItem.OutputText("first-commit")))))
                                emit(ResponsesStreamEvent.Completed(Response(id = "resp-h1", endTurn = true)))
                            }
                            1 -> flow {
                                val msg = ResponseItem.Message(id = ResponseItemId("msg-h2"), role = MessageRole.Assistant, content = emptyList())
                                emit(ResponsesStreamEvent.OutputItemAdded(0, msg))
                                emit(ResponsesStreamEvent.OutputTextDelta("msg-h2", 0, 0, "second-commit"))
                                holdSecondBeforeDone.await()
                                emit(ResponsesStreamEvent.OutputItemDone(0, msg.copy(content = listOf(ContentItem.OutputText("second-commit")))))
                                emit(ResponsesStreamEvent.Completed(Response(id = "resp-h2", endTurn = true)))
                            }
                            else -> flow {
                                val msg = ResponseItem.Message(id = ResponseItemId("msg-fail"), role = MessageRole.Assistant, content = emptyList())
                                emit(ResponsesStreamEvent.OutputItemAdded(0, msg))
                                emit(ResponsesStreamEvent.OutputTextDelta("msg-fail", 0, 0, "ephemeral-failed"))
                                emit(ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(message = "boom"))))
                            }
                        }
                    }
                }
            },
        ) { f ->
            val id = f.root()
            f.business { a ->
                // 1. Normal completion: OutputItemDone commits history & detaches preview without merging/writing Redis back.
                a.submit(id, listOf(ContentItem.InputText("handoff-1")))
                a.requestResume(id)
                withTimeout(5.seconds) {
                    val snap = a.getStateFlow(id).filterIsInstance<AgentStateSnapshot.ActiveOutput.Message>()
                        .first { it.parts.any { part -> part is OutputPart.Text } }
                    a.awaitText(id, snap, (snap.parts.single() as OutputPart.Text).textKey, "first-commit")
                }
                holdBeforeDone.complete(Unit)
                a.getRunningTurnFlow(id).first { !it }
                assertFalse(a.getState(id) is AgentStateSnapshot.ActiveOutput)
                val afterFirst = a.getLatestIndex(id)

                // 2. Preview unmounts BEFORE OutputItemDone / history commit -> does not wait for EOF or mutate history.
                a.submit(id, listOf(ContentItem.InputText("handoff-2")))
                a.requestResume(id)
                withTimeout(5.seconds) {
                    val snap = a.getStateFlow(id).filterIsInstance<AgentStateSnapshot.ActiveOutput.Message>()
                        .first { it.parts.any { part -> part is OutputPart.Text } }
                    a.awaitText(id, snap, (snap.parts.single() as OutputPart.Text).textKey, "second-commit")
                }
                holdSecondBeforeDone.complete(Unit)
                a.getRunningTurnFlow(id).first { !it }
                val afterSecond = a.getLatestIndex(id)
                assertTrue(afterSecond > afterFirst)

                // 3. Failed turn with no OutputItemDone -> preview detaches cleanly, no assistant item committed.
                a.submit(id, listOf(ContentItem.InputText("fail-turn")))
                a.requestResume(id)
                a.getRunningTurnFlow(id).first { !it }
                assertFalse(a.getState(id) is AgentStateSnapshot.ActiveOutput)
                assertEquals(afterSecond + 1, a.getLatestIndex(id))
            }
        }
    }
}

private suspend fun AgentBusiness.awaitText(
    id: AgentId, snapshot: AgentStateSnapshot.ActiveOutput, key: io.github.stream29.kodex.rpc.models.TextKey, expected: String,
) {
    val text = StringBuilder()
    followText(id, snapshot.nonce, key, 0u).first { chunk ->
        text.append(chunk).toString() == expected
    }
}

private class ActiveTextHttpFixture(
    val url: String,
    val prefix: String,
    val services: BackendServices,
    val providerId: String,
    val store: RedisActiveTextStore,
    val fixture: FrontendHttpFixture,
    val hub: EnvironmentConnectionHub,
    val registry: AgentCliCredentialRegistry,
    val tearPathPrefix: AtomicReference<String?>,
) {
    val repo get() = services.sessionRepository
    val operator get() = fixture.operator.plaintextToken

    suspend fun root(): AgentId {
        val settings = cloudResponsesSettings(activeTextEnv.value, fixture.root.toString(), activeTextModel, providerId = providerId)
        val id = repo.create(settings.cwd, settings.runner.providerConfig)
        repo.open(id).runtime.modify {
            it.initialize(settings)
        }
        return id
    }

    suspend fun cli(id: AgentId): String = registry.issue(
        AgentCliHostKey(
            id,
            repo.openSessions.value.getValue(id).runtime.invocationId,
            activeTextEnv,
            checkNotNull(hub.activeGeneration(activeTextEnv)),
        ),
    ).plaintextToken

    suspend fun <R> business(token: String = operator, block: suspend CoroutineScope.(AgentBusiness) -> R): R =
        withBearerBusinessHttpClient(url, token, { cfg -> HttpClient(CIO) { cfg(this) } }) { client ->
            block(httpAgentBusiness(client, httpAgentPreview(client)))
        }
}

private suspend fun withRealActiveTextHttp(
    maxFieldBytes: Int = io.github.stream29.kodex.rpc.models.ActiveTextMaxFieldBytes,
    maxOutputBytes: Int = io.github.stream29.kodex.rpc.models.ActiveTextMaxOutputBytes,
    idleRetention: Duration = io.github.stream29.kodex.rpc.models.ActiveTextIdleRetention,
    absoluteRetention: Duration = io.github.stream29.kodex.rpc.models.ActiveTextAbsoluteRetention,
    readFallbackInterval: Duration = io.github.stream29.kodex.rpc.models.ActiveTextReadFallbackInterval,
    nowMs: () -> Long = { System.currentTimeMillis() },
    createClient: () -> OpenAiClient,
    run: suspend CoroutineScope.(ActiveTextHttpFixture) -> Unit,
) = withTimeout(75.seconds) {
    withFrontendHttpFixture(listen = false) { f ->
        val prefix = "fhp-07:${UUID.randomUUID()}"
        RedisTurnStore(client = f.redis, keyPrefix = prefix, wakeupStreamKey = "$prefix:wakeups").use { redisTurns ->
            RedisTurnWakeups(sharedClient = f.redis, streamKey = "$prefix:wakeups").use { wakeups ->
                RedisActiveTextStore(
                    sharedClient = f.redis,
                    keyPrefix = "$prefix:active-text",
                    maxFieldBytes = maxFieldBytes,
                    maxOutputBytes = maxOutputBytes,
                    idleRetention = idleRetention,
                    absoluteRetention = absoluteRetention,
                    readFallbackInterval = readFallbackInterval,
                    nowMs = nowMs,
                ).use { activeTextStore ->
                    val cfg = CloudBackendServerConfig(host = "127.0.0.1", port = 0, insecureHttp = true)
                    val bridge = CloudEnvironmentRuntimeBridge(dispatcher = f.database.ioDispatcher, sharedRedis = f.redis)
                    val registry = AgentCliCredentialRegistry()
                    val oauth = CloudOAuthCallbackHub()
                    val providerRepository = PostgresProviderRepository(f.database)
                    val provider = assertIs<ProviderMutationResult.Success>(providerRepository.upsertCodexApi(
                        UpsertCodexApiProviderRequest(
                            label = "Active text fixture",
                            baseUrl = "https://fixture.invalid/v1",
                            apiKey = "fixture-only",
                        ),
                        kotlin.time.Clock.System.now(),
                    )).record
                    withBackendServicesWithPersistence(
                        home = Path(f.root.toString(), "home"),
                        codexHome = Path(f.root.toString(), "codex"),
                        agentsHome = Path(f.root.toString(), "agents"),
                        defaults = defaultBackendSettings().copy(sessionTitle = SessionTitleSettings(enabled = false)),
                        providerRepository = providerRepository,
                        createClient = { createClient() },
                        turnStore = redisTurns,
                        openOAuthListener = { _, _, _ -> error("OAuth unused") },
                        createPersistence = { owner, dependencies, admission ->
                            createPostgresBackendPersistence(owner, f.database, dependencies, admission, environmentBridge = bridge)
                        },
                    ) { services ->
                        withCloudBackendServer(
                            cfg, f.database, f.tokens, services, oauth, { true },
                            sharedRedis = f.redis,
                            environmentBridge = bridge,
                            agentCliRegistry = registry,
                            turnStore = redisTurns,
                            turnWakeupSource = wakeups.asTurnWakeupSource(),
                            enableTurnWakeupWorker = true,
                            enableTurnWatchdog = false,
                        ) { cloud ->
                        val executor = DefaultClientAgentExecutor(defaultWorkingDirectory = Path(f.root.toString()))
                        val daemon = ClientAgentDaemon(
                            ClientAgentConfig(
                                backendUrl = "http://127.0.0.1:${cloud.boundPort}",
                                environmentId = activeTextEnv,
                                token = f.environment.plaintextToken,
                                displayName = "FHP-07 fixture",
                                expectedBackendInstanceId = cloud.backendInstanceId,
                                allowInsecureLoopback = true,
                            ),
                            executor,
                        )
                        val tearPathPrefix = AtomicReference<String?>(null)
                        val subscriptions = CloudBusinessSubscriptions(this, cfg)
                        val hub = cloud.environmentHub
                        val auth = CloudBusinessAuthentication(cfg, validateTransportConfig(cfg), f.database, f.tokens, registry) { host ->
                            val owner = services.sessionRepository.openSessions.value[host.agentId]
                            owner != null && owner.coroutineContext[kotlinx.coroutines.Job]?.isActive == true && owner.runtime.invocationId == host.invocationId &&
                                hub.activeGeneration(host.environmentId) == host.connectionGeneration &&
                                services.sessionRepository.getAgentCwd(host.agentId)?.environmentId == host.environmentId.value &&
                                services.sessionRepository.openSessions.value[host.agentId] === owner &&
                                owner.coroutineContext[kotlinx.coroutines.Job]?.isActive == true
                        }
                        val http = embeddedServer(Jetty, host = "127.0.0.1", port = 0) {
                            installCloudCallObservabilityAndCompression()
                            installCloudSecurityAndAuthPlugins(cfg, validateTransportConfig(cfg), f.database, f.tokens, registry)
                            sendPipeline.intercept(ApplicationSendPipeline.After) {
                                val path = context.request.path()
                                val content = subject as? OutgoingContent ?: return@intercept
                                val selected = tearPathPrefix.get()
                                if (selected != null && path == selected &&
                                    content is OutgoingContent.WriteChannelContent &&
                                    content.contentType?.withoutParameters() == ContentType.Text.EventStream &&
                                    tearPathPrefix.compareAndSet(selected, null)
                                ) {
                                    proceedWith(object : OutgoingContent.WriteChannelContent() {
                                        override val status: HttpStatusCode? = content.status
                                        override val contentType: ContentType? = content.contentType
                                        override suspend fun writeTo(channel: ByteWriteChannel) = coroutineScope {
                                            val conduit = ByteChannel(autoFlush = true)
                                            val writer = launch { content.writeTo(conduit) }
                                            try {
                                                // Forward keepalive + first complete frame, then tear the next line mid-frame.
                                                repeat(5) {
                                                    val line = checkNotNull(conduit.readLineStrict())
                                                    channel.writeFully("$line\n".encodeToByteArray())
                                                }
                                                channel.flush()
                                            } finally {
                                                writer.cancel()
                                                conduit.cancel(null)
                                            }
                                        }
                                    })
                                }
                            }
                            routing {
                                installCloudBusinessRoutes(
                                    auth::authenticate,
                                    subscriptions,
                                    CloudCommandAdmission(f.redis, prefix),
                                    legacy = { _, _ ->
                                        BusinessLegacyServices(services.global, services.runtime)
                                    },
                                ) {
                                    registerAgentDomains()
                                    registerActiveTextDomains(services, activeTextStore)
                                    unary(GlobalBusinessRoutes.listDirectories) { _, _ ->
                                        DirectoryListResult.Directories(f.root.toString(), null, emptyList())
                                    }
                                }
                            }
                        }
                        try {
                            daemon.start()
                            withTimeout(15.seconds) {
                                daemon.state.first { it is ClientAgentSessionState.Connected }
                                hub.environments.first { items -> items.any { it.environmentId == activeTextEnv } }
                            }
                            http.startSuspend(wait = false)
                            val url = "http://127.0.0.1:${http.engine.resolvedConnectors().single().port}"
                            run(
                                ActiveTextHttpFixture(
                                    url = url,
                                    prefix = prefix,
                                    services = services,
                                    providerId = provider.id,
                                    store = activeTextStore,
                                    fixture = f,
                                    hub = hub,
                                    registry = registry,
                                    tearPathPrefix = tearPathPrefix,
                                ),
                            )
                        } finally {
                            withContext(NonCancellable) {
                                subscriptions.stop()
                                http.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
                                daemon.shutdown()
                                executor.close()
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

private suspend fun eventually(timeout: Duration = 5.seconds, done: () -> Boolean) = withTimeout(timeout) {
    while (!done()) delay(15.milliseconds)
}
