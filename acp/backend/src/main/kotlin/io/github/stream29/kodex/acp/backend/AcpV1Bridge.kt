package io.github.stream29.kodex.acp.backend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private val AcpBridgeLogger = KotlinLogging.logger {}
private const val InvalidParams = "-32602"
internal const val MethodNotFound = "-32601"

private enum class AcpSystemPromptCapability {
    StandardAppend,
    AntigravityMetaAppend,
    Unsupported,
}

private fun JsonObject.child(name: String): JsonObject? = get(name) as? JsonObject

private fun JsonObject.systemPromptCapability(): AcpSystemPromptCapability {
    val agentCapabilities = child("agentCapabilities")
    val standard = agentCapabilities?.child("sessionCapabilities")?.child("systemPrompt")
    if (standard?.get("append") == JsonPrimitive(true) ||
        (standard?.get("modes") as? JsonArray)?.contains(JsonPrimitive("append")) == true
    ) {
        return AcpSystemPromptCapability.StandardAppend
    }
    fun JsonObject.hasAntigravityAppend(): Boolean =
        child("_meta")?.child("antigravity")?.child("systemPrompt")?.get("append") == JsonPrimitive(true)
    return if (hasAntigravityAppend() || agentCapabilities?.hasAntigravityAppend() == true) {
        AcpSystemPromptCapability.AntigravityMetaAppend
    } else {
        AcpSystemPromptCapability.Unsupported
    }
}

/** One prompt content block sent over ACP v1 `session/prompt`. */
public sealed interface AcpPromptPart {
    public data class Text(public val text: String) : AcpPromptPart
    public data class Image(public val mimeType: String, public val dataBase64: String) : AcpPromptPart
}

/** Parsed `session/new` or `session/resume` result from `agy acp` v1. */
public data class AcpV1SessionOpenResult(
    public val externalSessionId: String,
    public val configOptions: List<AcpConfigOption>,
    public val systemPromptAppendApplied: Boolean = false,
)

/** Parsed `session/prompt` terminal result from `agy acp` v1. */
public data class AcpV1PromptResult(
    public val stopReason: String,
    public val usage: AcpContextUsage?,
    public val rawResultJson: String,
    public val outputTokens: Long? = null,
    public val elapsedNanoseconds: Long? = null,
)

/** Incoming `session/update` notification emitted by `agy acp` v1. */
public data class AcpV1SessionUpdate(
    public val externalSessionId: String,
    public val updateType: String,
    public val updateObject: JsonObject,
)

/**
 * Thin ACP v1 protocol adapter isolating all v1-specific wire details inside `:acp-backend`.
 *
 * When `agy` ships ACP v2, an `AcpV2Bridge` can replace or coexist beside this class without
 * touching `env/control-protocol`, `ClientAgentAcpHost`, PG/Redis schemas, or frontends.
 */
public class AcpV1Bridge(
    scope: CoroutineScope,
    private val transport: AcpTransport,
    private val rpcTimeoutMs: Long = 30_000L,
    private val onConfigOptions: ((String, List<AcpConfigOption>) -> Unit)? = null,
    private val onSessionUpdate: (suspend (AcpV1SessionUpdate) -> Unit)? = null,
) : AutoCloseable {
    private data class RpcResult(
        val value: JsonObject,
        val elapsedNanoseconds: Long?,
    )

    private class PendingRpcCall(val observeResult: (JsonObject) -> Unit) {
        val response = CompletableDeferred<RpcResult>()

        @Volatile
        var sentAtNanos: Long? = null
    }

    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, PendingRpcCall>()
    private val terminalFailure = AtomicReference<AcpTransportClosedException?>()
    internal val transportFailure: AcpTransportClosedException? get() = terminalFailure.get()
    private val availableCommandsBySession = ConcurrentHashMap<String, Set<String>>()
    private val latestUsageBySession = ConcurrentHashMap<String, AcpContextUsage>()
    private val configOptionsBySession = ConcurrentHashMap<String, List<AcpConfigOption>>()
    private val initMutex = Mutex()
    private var systemPromptCapability: AcpSystemPromptCapability? = null

    @Volatile
    private var activeExternalSessionId: String? = null

    private val mutableUpdates = MutableSharedFlow<AcpV1SessionUpdate>(extraBufferCapacity = 512)
    public val updates: SharedFlow<AcpV1SessionUpdate> = mutableUpdates.asSharedFlow()

    private val readerJob: Job = scope.launch {
        try {
            transport.incomingLines.collect { line ->
                handleIncomingLine(line)
            }
        } catch (cancelled: CancellationException) {
            // The environment transport uses channel cancellation to deliver a remote exit.
            // Keep the reader's cancellation separate from the failure seen by RPC callers.
            endTransport("ACP transport reader cancelled", cancelled)
            throw cancelled
        } catch (ex: Exception) {
            endTransport("ACP transport reader failed", ex)
        } finally {
            endTransport("ACP transport reached end of input")
        }
    }.also { reader ->
        // The owning scope may be cancelled before the reader ever starts.
        reader.invokeOnCompletion { failure -> endTransport("ACP transport reader ended", failure) }
    }

    public val isOpen: Boolean
        get() = transportFailure == null && transport.isOpen && readerJob.isActive

    internal fun onReaderEnd(action: () -> Unit) {
        readerJob.invokeOnCompletion { action() }
    }

    /** The commands advertised for the currently attached ACP session. */
    public val availableCommands: Set<String>
        get() = activeExternalSessionId?.let { availableCommandsBySession[it] }.orEmpty()

    /** Whether the currently attached ACP session advertised the given slash command. */
    public fun supportsSlashCommand(name: String): Boolean {
        val normalized = name.removePrefix("/")
        return normalized in availableCommands
    }

    public suspend fun ensureInitialized() {
        initialize()
    }

    private suspend fun initialize(): AcpSystemPromptCapability =
        initMutex.withLock {
            systemPromptCapability?.let { return@withLock it }
            val params = buildJsonObject {
                put("protocolVersion", 1)
                put(
                    "clientInfo",
                    buildJsonObject {
                        put("name", "kodex")
                        put("version", "0.10.0")
                    },
                )
                put(
                    "clientCapabilities",
                    buildJsonObject {
                        put(
                            "fs",
                            buildJsonObject {
                                put("readTextFile", false)
                                put("writeTextFile", false)
                            },
                        )
                        put("terminal", false)
                    },
                )
            }
            rpcCall("initialize", params).value.systemPromptCapability().also { systemPromptCapability = it }
        }

    public suspend fun newSession(cwd: String, systemPromptAppend: String? = null): AcpV1SessionOpenResult {
        val params = buildJsonObject {
            put("cwd", cwd)
            put("mcpServers", buildJsonArray {})
        }
        var request = withSystemPromptAppend(params, systemPromptAppend)
        suspend fun open(): JsonObject = rpcCall("session/new", request, observeResult = { result ->
            result.stringField("sessionId")?.let { recordConfigOptions(it, result) }
        }).value
        val result = try {
            open()
        } catch (failure: AcpRpcException) {
            if (failure.code != InvalidParams || request == params) throw failure
            request = params
            retryAfter(failure) { open() }
        }
        val sid = result["sessionId"]?.jsonPrimitive?.content
            ?: error("ACP session/new returned no sessionId")
        return AcpV1SessionOpenResult(
            externalSessionId = sid,
            configOptions = configOptionsBySession[sid].orEmpty(),
            systemPromptAppendApplied = request != params,
        ).also {
            activeExternalSessionId = sid
        }
    }

    /**
     * Restores an existing session without replaying history (`session/resume`),
     * falling back to `session/load` if needed (caller discards replayed chunks).
     * Both requests use the negotiated append field unless a restore request rejects it
     * with Invalid Params. The retry and any subsequent fallback then use base parameters.
     */
    public suspend fun resumeSession(
        externalSessionId: String,
        cwd: String,
        systemPromptAppend: String? = null,
    ): AcpV1SessionOpenResult {
        val params = buildJsonObject {
            put("sessionId", externalSessionId)
            put("cwd", cwd)
            put("mcpServers", buildJsonArray {})
        }
        var request = withSystemPromptAppend(params, systemPromptAppend)
        suspend fun restoreRequest(method: String): JsonObject =
            rpcCall(method, request, observeResult = { recordConfigOptions(externalSessionId, it) }).value
        suspend fun restore(method: String): JsonObject = try {
            restoreRequest(method)
        } catch (failure: AcpRpcException) {
            if (failure.code != InvalidParams || request == params) throw failure
            AcpBridgeLogger.warn(failure) { "ACP $method rejected the request with system prompt append; retrying without it." }
            // Do not reintroduce the rejected extension if this restore also needs session/load.
            request = params
            retryAfter(failure) { restoreRequest(method) }
        }
        try {
            restore("session/resume")
        } catch (failure: AcpRpcException) {
            retryAfter(failure) { restore("session/load") }
        }
        return AcpV1SessionOpenResult(
            externalSessionId = externalSessionId,
            configOptions = configOptionsBySession[externalSessionId].orEmpty(),
            systemPromptAppendApplied = request != params,
        ).also {
            activeExternalSessionId = externalSessionId
        }
    }

    private suspend fun withSystemPromptAppend(params: JsonObject, append: String?): JsonObject {
        val capability = initialize()
        if (append == null) return params
        return when (capability) {
            AcpSystemPromptCapability.StandardAppend -> JsonObject(params + ("systemPrompt" to buildJsonObject {
                put("mode", "append")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", append)
                    })
                })
            }))
            AcpSystemPromptCapability.AntigravityMetaAppend -> JsonObject(params + ("_meta" to buildJsonObject {
                put("antigravity", buildJsonObject {
                    put("systemPrompt", buildJsonObject { put("append", append) })
                })
            }))
            AcpSystemPromptCapability.Unsupported -> params
        }
    }

    public suspend fun closeSession(externalSessionId: String, timeoutMs: Long = rpcTimeoutMs) {
        val params = buildJsonObject {
            put("sessionId", externalSessionId)
        }
        try {
            withTimeout(timeoutMs) { rpcCall("session/close", params, timeoutMs = null) }
        } catch (failure: AcpRpcException) {
            if (failure.code != MethodNotFound) throw failure
        }
    }

    public suspend fun setConfigOption(
        externalSessionId: String,
        configId: String,
        value: String,
    ): List<AcpConfigOption> {
        ensureInitialized()
        val params = buildJsonObject {
            put("sessionId", externalSessionId)
            put("configId", configId)
            put("value", value)
        }
        rpcCall("session/set_config_option", params, observeResult = { recordConfigOptions(externalSessionId, it) })
        return configOptionsBySession[externalSessionId].orEmpty()
    }

    internal fun observedConfigOptions(externalSessionId: String): List<AcpConfigOption>? =
        configOptionsBySession[externalSessionId]

    private fun recordConfigOptions(externalSessionId: String, result: JsonObject) {
        val options = result["configOptions"] as? JsonArray ?: return
        val parsed = parseConfigOptions((result.withoutNul()["configOptions"] as? JsonArray) ?: options)
        configOptionsBySession[externalSessionId] = parsed
        onConfigOptions?.invoke(externalSessionId, parsed)
    }

    public suspend fun prompt(
        externalSessionId: String,
        parts: List<AcpPromptPart>,
    ): AcpV1PromptResult = promptFenced(externalSessionId, parts) { send, _ -> send(); true }

    /**
     * Runs ACP's native in-place compaction command. ACP implementations may intentionally
     * produce no message or thought chunks for this prompt; the terminal `end_turn` result is
     * still a successful prompt result and the session remains attached.
     */
    public suspend fun compactNative(externalSessionId: String): AcpV1PromptResult {
        val result = promptFenced(
            externalSessionId = externalSessionId,
            parts = listOf(AcpPromptPart.Text("/compact")),
        ) { send, _ -> send(); true }
        return result.copy(usage = result.usage ?: latestUsageBySession[externalSessionId])
    }

    internal fun requireTransportReady() {
        transportFailure?.let {
            throw AcpPromptNotAttemptedException(
                "ACP transport closed before sending prompt: ${it.message ?: it.javaClass.simpleName}",
                it.forCaller(),
            )
        }
    }

    /**
     * The session owner controls just the transport write, not the lifetime of the RPC.
     * Returning false proves that no write was attempted.
     */
    internal suspend fun promptFenced(
        externalSessionId: String,
        parts: List<AcpPromptPart>,
        onSendEntered: () -> Unit = {},
        transmit: suspend (send: suspend () -> Unit, awaitingResponse: () -> Boolean) -> Boolean,
    ): AcpV1PromptResult {
        ensureInitialized()
        val params = buildJsonObject {
            put("sessionId", externalSessionId)
            put(
                "prompt",
                buildJsonArray {
                    for (part in parts) {
                        when (part) {
                            is AcpPromptPart.Text -> add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                },
                            )
                            is AcpPromptPart.Image -> add(
                                buildJsonObject {
                                    put("type", "image")
                                    put("data", part.dataBase64)
                                    put("mimeType", part.mimeType)
                                },
                            )
                        }
                    }
                },
            )
        }
        // Prompt turns can run for many minutes; no short RPC timeout on session/prompt.
        val response = rpcCall(
            "session/prompt",
            params,
            timeoutMs = null,
            onSendEntered = onSendEntered,
            transmit = transmit,
        )
        val result = response.value
        val stopReason = (result["stopReason"] as? JsonPrimitive)?.content
        val usageObj = result["usage"] as? JsonObject
        val usage = usageObj?.let { u ->
            val used = u["totalTokens"]?.jsonPrimitive?.longOrNull
                ?: u["inputTokens"]?.jsonPrimitive?.longOrNull
            if (used != null) AcpContextUsage(used = used, size = 0L) else null
        }
        return AcpV1PromptResult(
            stopReason = stopReason ?: "end_turn",
            usage = usage,
            rawResultJson = AcpContractJson.encodeToString(JsonObject.serializer(), result),
            outputTokens = (usageObj?.get("outputTokens") as? JsonPrimitive)
                ?.takeUnless { it.isString }
                ?.longOrNull
                ?.takeIf { it >= 0 && stopReason == "end_turn" },
            elapsedNanoseconds = response.elapsedNanoseconds,
        )
    }

    public suspend fun cancel(externalSessionId: String) {
        if (!isOpen) return
        cancelFenced(externalSessionId) { true }
    }

    internal suspend fun cancelFenced(externalSessionId: String, awaitingResponse: () -> Boolean) {
        val notif = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/cancel")
            put("params", buildJsonObject { put("sessionId", externalSessionId) })
        }
        val line = AcpContractJson.encodeToString(JsonObject.serializer(), notif)
        transportFailure?.let { throw it.forCaller() }
        if (awaitingResponse()) transport.sendLine(line)
    }

    override fun close() {
        closeWithCause()
    }

    internal fun closeWithCause(cause: Throwable? = null) {
        endTransport("ACP transport closed locally", cause)
        readerJob.cancel()
    }

    private fun endTransport(reason: String, cause: Throwable? = null) {
        if (transportFailure != null) return
        val failure = AcpTransportClosedException(reason, transport.bridgeId, cause)
        if (!terminalFailure.compareAndSet(null, failure)) return
        try {
            transport.close()
        } catch (cleanup: Exception) {
            if (cleanup !== cause) failure.addSuppressed(cleanup)
            AcpBridgeLogger.warn(cleanup) { "Failed to close ACP transport ${transport.bridgeId}" }
        } finally {
            for ((_, call) in pending) call.response.completeExceptionally(failure.forCaller())
        }
    }

    private suspend fun rpcCall(
        method: String,
        params: JsonObject,
        timeoutMs: Long? = rpcTimeoutMs,
        observeResult: (JsonObject) -> Unit = {},
        onSendEntered: () -> Unit = {},
        transmit: suspend (send: suspend () -> Unit, awaitingResponse: () -> Boolean) -> Boolean = { send, _ -> send(); true },
    ): RpcResult {
        val id = nextId.getAndIncrement()
        val call = PendingRpcCall(observeResult)
        val deferred = call.response
        pending[id] = call
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }
        try {
            transportFailure?.let {
                if (method == "session/prompt") {
                    throw AcpPromptNotAttemptedException(
                        "ACP transport closed before sending prompt: ${it.message ?: it.javaClass.simpleName}",
                        it.forCaller(),
                    )
                }
                throw it.forCaller()
            }
            val line = AcpContractJson.encodeToString(JsonObject.serializer(), req)
            val send: suspend () -> Unit = {
                // Start only when the session owner's send fence lets this RPC through.
                transportFailure?.let {
                    if (method == "session/prompt") {
                        throw AcpPromptNotAttemptedException(
                            "ACP transport closed before sending prompt: ${it.message ?: it.javaClass.simpleName}",
                            it.forCaller(),
                        )
                    }
                    throw it.forCaller()
                }
                call.sentAtNanos = System.nanoTime()
                onSendEntered()
                transport.sendLine(line)
            }
            if (!transmit(send) { !deferred.isCompleted }) {
                return RpcResult(buildJsonObject { put("stopReason", "cancelled") }, null)
            }
            return if (timeoutMs != null) {
                withTimeout(timeoutMs) { deferred.await() }
            } else {
                deferred.await()
            }
        } finally {
            pending.remove(id)
        }
    }

    private suspend fun handleIncomingLine(line: String) {
        val receivedAtNanos = System.nanoTime()
        val parsed = try {
            AcpContractJson.parseToJsonElement(line)
        } catch (failure: IllegalArgumentException) {
            // Parser exceptions can quote the input. Keep the parser diagnosis, not the raw frame.
            val reason = failure.message?.substringBefore("\nJSON input:")
            return malformedLine(reason ?: failure.javaClass.simpleName, line.length)
        }
        val obj = parsed as? JsonObject ?: return malformedLine("expected a JSON object", line.length)
        val idElem = (obj["id"] as? JsonPrimitive)?.takeUnless { it == JsonNull }
        val method = obj.stringField("method")

        // Server-to-client request (e.g. session/request_permission): auto-allow in full-yolo mode.
        if (method != null && idElem != null) {
            val options = (obj["params"] as? JsonObject)?.get("options") as? JsonArray
            val firstOptionId = (options?.firstOrNull() as? JsonObject)?.stringField("optionId") ?: "allow_once"
            val reply = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", idElem)
                put(
                    "result",
                    buildJsonObject {
                        put(
                            "outcome",
                            buildJsonObject {
                                put("outcome", "selected")
                                put("optionId", firstOptionId)
                            },
                        )
                    },
                )
            }
            try {
                transport.sendLine(AcpContractJson.encodeToString(JsonObject.serializer(), reply))
            } catch (cancelled: CancellationException) {
                AcpBridgeLogger.debug(cancelled) { "ACP reverse RPC '$method' ($idElem) reply cancelled" }
                throw cancelled
            } catch (failure: Exception) {
                AcpBridgeLogger.warn(failure) { "Failed to send ACP reverse RPC '$method' ($idElem) reply" }
            }
            return
        }

        // RPC response
        if (idElem != null && (obj.containsKey("result") || obj.containsKey("error"))) {
            val id = idElem.content.toIntOrNull() ?: return malformedLine("invalid response id", line.length)
            val call = pending[id] ?: return
            if (call.response.isCompleted) return
            val deferred = call.response
            val err = obj["error"] as? JsonObject
            if (err != null) {
                val msg = (err["message"] as? JsonPrimitive)?.content ?: "ACP RPC error"
                val code = (err["code"] as? JsonPrimitive)?.content ?: ""
                deferred.completeExceptionally(AcpRpcException(code, msg, err["data"]))
            } else {
                if ("error" in obj || (obj["result"] !is JsonObject && obj["result"] != JsonNull)) {
                    malformedLine("invalid result or error for response $id", line.length)
                }
                val resultObj = (obj["result"] as? JsonObject) ?: JsonObject(emptyMap())
                call.observeResult(resultObj)
                val elapsedNanoseconds = call.sentAtNanos
                    ?.let { receivedAtNanos - it }
                    ?.takeIf { it in 1L until Long.MAX_VALUE }
                deferred.complete(RpcResult(resultObj, elapsedNanoseconds))
            }
            return
        }

        // Notification: session/update
        if (method == "session/update") {
            val params = obj["params"] as? JsonObject ?: return malformedLine("missing session/update params", line.length)
            val sid = params.stringField("sessionId") ?: return malformedLine("missing session/update sessionId", line.length)
            val update = params["update"] as? JsonObject ?: return malformedLine("missing session/update update", line.length)
            val updateType = update.stringField("sessionUpdate")
                ?: return malformedLine("missing session/update type", line.length)
            val event = AcpV1SessionUpdate(sid, updateType, update)
            if (updateType == "available_commands_update") {
                parseAvailableCommandNames(update)?.let { commands ->
                    availableCommandsBySession[sid] = commands
                    activeExternalSessionId = sid
                }
            }
            if (updateType == "usage_update") {
                parseUsage(update)?.let { latestUsageBySession[sid] = it }
            }
            if (updateType == "config_option_update") recordConfigOptions(sid, update)
            onSessionUpdate?.invoke(event)
            mutableUpdates.tryEmit(event)
        } else if (method == null || "id" in obj) {
            malformedLine("expected a notification, reverse request, or response", line.length)
        }
    }

    private fun malformedLine(reason: String, length: Int) {
        AcpBridgeLogger.warn {
            val escaped = JsonPrimitive(redactMcpDiagnostic(reason))
            "Malformed ACP line on bridge ${transport.bridgeId} ($length characters): $escaped"
        }
    }

    public companion object {
        private fun parseAvailableCommandNames(update: JsonObject): Set<String>? {
            val commands = (update["availableCommands"] as? JsonArray)
                ?: (update["available_commands"] as? JsonArray)
                ?: (update["commands"] as? JsonArray)
                ?: return null
            return commands.mapNotNull { command ->
                when (command) {
                    is JsonPrimitive -> command.content
                    is JsonObject -> (command["name"] as? JsonPrimitive)?.content
                    else -> null
                }?.takeIf { it.isNotBlank() }
            }.toSet()
        }

        private fun parseUsage(update: JsonObject): AcpContextUsage? {
            val used = (update["used"] as? JsonPrimitive)?.longOrNull
                ?: (update["totalTokens"] as? JsonPrimitive)?.longOrNull
                ?: return null
            val size = (update["size"] as? JsonPrimitive)?.longOrNull ?: 0L
            return AcpContextUsage(used = used, size = size)
        }

        public fun parseConfigOptions(array: JsonArray?): List<AcpConfigOption> {
            if (array == null) return emptyList()
            return array.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val id = (obj["id"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                val name = (obj["name"] as? JsonPrimitive)?.content ?: id
                val category = (obj["category"] as? JsonPrimitive)?.content
                val type = (obj["type"] as? JsonPrimitive)?.content ?: "select"
                val currentValue = (obj["currentValue"] as? JsonPrimitive)?.content ?: ""
                val choices = (obj["options"] as? JsonArray).orEmpty()
                    .filterIsInstance<JsonObject>()
                    .flatMap { choiceOrGroup ->
                        // ACP select options can be flat or grouped. The catalog uses a flat choice list.
                        (choiceOrGroup["options"] as? JsonArray)?.filterIsInstance<JsonObject>()
                            ?: listOf(choiceOrGroup)
                    }.mapNotNull { choice ->
                        val value = (choice["value"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                        AcpConfigChoice(
                            value = value,
                            name = (choice["name"] as? JsonPrimitive)?.content ?: value,
                            description = (choice["description"] as? JsonPrimitive)?.content,
                        )
                    }
                AcpConfigOption(
                    id = id,
                    name = name,
                    category = category,
                    type = type,
                    currentValue = currentValue,
                    options = choices,
                )
            }
        }
    }
}

public class AcpRpcException(
    public val code: String,
    message: String,
    public val data: JsonElement? = null,
) : IllegalStateException(redactMcpDiagnostic(buildString {
    append("ACP RPC error")
    if (code.isNotBlank()) append(" ($code)")
    if (message.isNotBlank()) append(": ").append(message)
    if (data != null) append("\nRPC error data: ").append(data)
})) {
    public val rpcMessage: String = message
}

internal class AcpPromptNotAttemptedException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

internal class AcpTransportClosedException(
    private val reason: String,
    private val bridgeId: String?,
    cause: Throwable?,
) :
    IllegalStateException(buildString {
        append(reason)
        if (bridgeId != null) append(" (bridgeId=").append(bridgeId).append(')')
        if (cause != null) {
            append(": ").append(cause.javaClass.simpleName)
            cause.message?.takeIf(String::isNotBlank)?.let { append(": ").append(redactMcpDiagnostic(it)) }
        }
    }, cause) {
    // Callers can add operation-specific suppressed failures without mutating the bridge's state.
    fun forCaller(): AcpTransportClosedException =
        AcpTransportClosedException(reason, bridgeId, cause).also { copy ->
            suppressed.forEach(copy::addSuppressed)
        }
}

private inline fun <T> retryAfter(rejection: AcpRpcException, retry: () -> T): T = try {
    retry()
} catch (failure: Exception) {
    if (failure !== rejection) failure.addSuppressed(rejection)
    throw failure
}
