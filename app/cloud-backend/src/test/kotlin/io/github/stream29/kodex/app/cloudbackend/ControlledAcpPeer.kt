package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpStreamLineDecoder
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBinaryFragmentAssembler
import io.github.stream29.kodex.env.protocol.AcpBinaryFrameDecodeResult
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.compressBlockIfBeneficialSuspending
import io.github.stream29.kodex.utils.zlib.decompressBlockSuspending
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/** An ACP v1 endpoint with explicitly controlled prompt replies, over the actual environment socket. */
internal class ControlledAcpPeer(
    private val trustCertFile: File? = null,
    private val supportsSystemPromptAppend: Boolean = false,
    private val confirmConfigWrites: Boolean = false,
    private val rejectConfigWriteOnce: String? = null,
    private val beforeBridgeReady: (suspend (EnvironmentControlFrame.AcpBridgeOpen) -> Unit)? = null,
) {
    data class Request(val bridgeId: String, val message: JsonObject) {
        val method get() = message.getValue("method").jsonPrimitive.content
        val params get() = message.getValue("params").jsonObject
        val sessionId get() = params.getValue("sessionId").jsonPrimitive.content
        val texts get() = params.getValue("prompt").jsonArray.map { it.jsonObject.getValue("text").jsonPrimitive.content }
        val businessTexts get() = texts.filterNot {
            it.startsWith("<tool_cli_instructions>") || it.startsWith("<acp_runtime_state>")
        }
    }

    val requests = Channel<Request>(Channel.UNLIMITED)
    val sessionOpens = Channel<Request>(Channel.UNLIMITED)
    val bridgeOpens = Channel<EnvironmentControlFrame.AcpBridgeOpen>(Channel.UNLIMITED)
    val bridgeCloses = Channel<EnvironmentControlFrame.AcpBridgeClose>(Channel.UNLIMITED)
    private lateinit var socket: DefaultClientWebSocketSession
    internal var generation: ConnectionGeneration = ConnectionGeneration(1)
        private set
    private var rejectedConfigWrite = false

    suspend fun connected(handle: CloudBackendHandle, id: EnvironmentId, token: String, block: suspend () -> Unit) {
        createTestBusinessHttpClient(trustCertFile) { install(WebSockets) }.use { client ->
            val scheme = if (handle.isTls) "wss" else "ws"
            client.webSocket("$scheme://127.0.0.1:${handle.boundPort}$AgentConnectWebSocketPath", request = {
                bearerAuth(token)
            }) {
                socket = this
                sendControl(EnvironmentControlFrame.AgentHello(
                    TestBusinessProtocolVersion, handle.backendInstanceId, id,
                    "Controlled ACP peer", OsPlatform.Linux, "fixture", FixtureKodexHome,
                ))
                val welcome = receiveControl() as EnvironmentControlFrame.BackendWelcome
                generation = welcome.connectionGeneration
                val reader = launch {
                    val assembler = AcpBinaryFragmentAssembler()
                    val decoders = mutableMapOf<String, AcpStreamLineDecoder>()
                    for (raw in socket.incoming) {
                        when (raw) {
                            is Frame.Ping, is Frame.Pong -> continue
                            is Frame.Binary -> {
                                val decoded = assembler.accept(raw.data, raw.fin) ?: continue
                                val valid = decoded as? AcpBinaryFrameDecodeResult.Valid
                                    ?: error("Unexpected invalid binary ACP frame: $decoded")
                                val bin = valid.frame
                                val payload = when (bin.encoding) {
                                    AcpBinaryEncoding.Identity -> bin.payload
                                    AcpBinaryEncoding.Zlib -> decompressBlockSuspending(
                                        bin.payload,
                                        ZlibFormat.Zlib,
                                        AcpStreamMaxChunkBytes,
                                    )
                                }
                                val decoder = decoders.getOrPut(bin.bridgeId) { AcpStreamLineDecoder() }
                                for (line in decoder.feed(payload)) {
                                    onRequest(bin.bridgeId, line)
                                }
                            }
                            is Frame.Text -> {
                                when (val frame = EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(raw.readText())) {
                                    is EnvironmentControlFrame.AcpBridgeOpen -> {
                                        bridgeOpens.send(frame)
                                        beforeBridgeReady?.invoke(frame)
                                        sendControl(EnvironmentControlFrame.AcpBridgeStatePush(generation, frame.bridgeId, AcpBridgeState.Ready))
                                    }
                                    is EnvironmentControlFrame.DispatchCall -> {
                                        val result = when (val op = frame.operation) {
                                            is EnvironmentOperation.ScanEnvironmentContext ->
                                                EnvironmentOperationResult.EnvironmentContextScanned(op.workingDirectory, emptyList())
                                            is EnvironmentOperation.StatFile ->
                                                fixtureDirectoryStat(if (op.path == "~") "/fixture" else op.path)
                                            else -> error("Unexpected environment operation $op")
                                        }
                                        sendControl(EnvironmentControlFrame.CallResult(frame.callId, generation, EnvironmentCallOutcome.Succeeded(result)))
                                    }
                                    is EnvironmentControlFrame.Heartbeat -> sendControl(frame)
                                    is EnvironmentControlFrame.AcpBridgeClose -> {
                                        decoders.remove(frame.bridgeId)
                                        bridgeCloses.send(frame)
                                    }
                                    is EnvironmentControlFrame.McpStdioConfigSync -> Unit
                                    else -> error("Unexpected environment frame $frame")
                                }
                            }
                            else -> continue
                        }
                    }
                }
                try {
                    handle.environmentHub.environments.first { descriptors ->
                        descriptors.any { it.environmentId == id && it.status == io.github.stream29.kodex.env.protocol.EnvironmentStatus.Online }
                    }
                    block()
                } finally {
                    reader.cancelAndJoin()
                }
            }
        }
    }

    private suspend fun onRequest(bridgeId: String, line: String) {
        val request = Request(bridgeId, AcpContractJson.parseToJsonElement(line).jsonObject)
        when (request.method) {
            "initialize" -> reply(request, buildJsonObject {
                if (supportsSystemPromptAppend) put("agentCapabilities", buildJsonObject {
                    put("sessionCapabilities", buildJsonObject {
                        put("systemPrompt", buildJsonObject { put("append", true) })
                    })
                })
            })
            "session/new", "session/resume", "session/load" -> {
                sessionOpens.send(request)
                reply(request, buildJsonObject {
                    if (request.method == "session/new") put("sessionId", "external-$bridgeId")
                    if (request.method == "session/new" || confirmConfigWrites) {
                        put("configOptions", buildJsonArray {
                            add(buildJsonObject {
                                put("id", "fixture-option")
                                put("currentValue", "ready")
                            })
                        })
                    }
                })
            }
            "session/set_config_option" -> {
                val id = request.params.getValue("configId")
                if (!rejectedConfigWrite && id.jsonPrimitive.content == rejectConfigWriteOnce) {
                    rejectedConfigWrite = true
                    sendJson(bridgeId, buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", request.message.getValue("id"))
                        put("error", buildJsonObject { put("code", -32000); put("message", "Prompt in progress") })
                    })
                } else {
                    reply(request, buildJsonObject {
                        if (confirmConfigWrites) put("configOptions", buildJsonArray {
                            add(buildJsonObject { put("id", id); put("currentValue", request.params.getValue("value")) })
                        })
                    })
                }
            }
            "session/close" -> reply(request, buildJsonObject {})
            "session/prompt", "session/cancel" -> requests.send(request)
            else -> error("Unexpected ACP method ${request.method}")
        }
    }

    private val emittedTextRequests = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun requestKey(request: Request): String = "${request.bridgeId}:${request.message["id"]}"

    suspend fun finish(request: Request, reason: String = "end_turn", allowEmpty: Boolean = false) {
        if (reason == "end_turn" && !allowEmpty && requestKey(request) !in emittedTextRequests) {
            update(request, buildJsonObject {
                put("sessionUpdate", "agent_message_chunk")
                put("content", buildJsonObject { put("type", "text"); put("text", "done") })
            })
        }
        reply(request, buildJsonObject { put("stopReason", reason) })
    }

    suspend fun update(request: Request, update: JsonObject) {
        if (update["sessionUpdate"]?.jsonPrimitive?.content == "agent_message_chunk") {
            emittedTextRequests += requestKey(request)
        }
        sendJson(request.bridgeId, buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/update")
            put("params", buildJsonObject {
                put("sessionId", request.sessionId)
                put("update", update)
            })
        })
    }

    suspend fun disconnect(request: Request) =
        sendControl(EnvironmentControlFrame.AcpBridgeStatePush(generation, request.bridgeId, AcpBridgeState.Exited(23)))

    private suspend fun reply(request: Request, result: JsonElement) = sendJson(request.bridgeId, buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", request.message.getValue("id"))
        put("result", result)
    })

    private suspend fun sendJson(bridgeId: String, value: JsonObject) {
        val raw = "$value\n".encodeToByteArray()
        for (offset in raw.indices step AcpStreamMaxChunkBytes) {
            val slice = raw.copyOfRange(offset, minOf(raw.size, offset + AcpStreamMaxChunkBytes))
            val encoded = compressBlockIfBeneficialSuspending(slice, ZlibFormat.Zlib)
            val wire = encodeAcpBinaryFrame(
                generation = generation,
                bridgeId = bridgeId,
                encoding = if (encoded.compressed) AcpBinaryEncoding.Zlib else AcpBinaryEncoding.Identity,
                payload = encoded.bytes,
            )
            socket.send(Frame.Binary(fin = true, data = wire))
        }
    }

    private suspend fun sendControl(frame: EnvironmentControlFrame) =
        socket.send(Frame.Text(EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(frame)))

    private suspend fun receiveControl(): EnvironmentControlFrame =
        EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>((socket.incoming.receive() as Frame.Text).readText())
}
