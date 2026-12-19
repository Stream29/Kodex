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

/** Negotiated outcome for `systemPrompt.append` on one ACP session open or restore. */
public enum class AcpSystemPromptDelivery {
    Applied,
    Disabled,
    FallbackRequired,
}

/** Parsed `session/new` or `session/resume` result from `agy acp` v1. */
public data class AcpV1SessionOpenResult(
    public val externalSessionId: String,
    public val configOptions: List<AcpConfigOption>,
    public val systemPromptDelivery: AcpSystemPromptDelivery = AcpSystemPromptDelivery.Disabled,
) {
    public val systemPromptAppendApplied: Boolean
        get() = systemPromptDelivery == AcpSystemPromptDelivery.Applied
}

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

internal data class AcpConfigOptionWriteOutcome(
    val options: List<AcpConfigOption>,
    val freshObservedValue: String?,
)

internal sealed interface AcpFencedPromptOutcome {
    data object NotSent : AcpFencedPromptOutcome

    data class Completed(
        val result: AcpV1PromptResult,
        val cancelWritesEntered: Int,
        val dirtyCancelExit: Boolean,
    ) : AcpFencedPromptOutcome
}

/**
 * Thin ACP v1 protocol adapter isolating all v1-specific wire details inside `:acp-backend`.
 *
 * When `agy` ships ACP v2, an `AcpV2Bridge` can replace or coexist beside this class without
 * touching `env/control-protocol`, `ClientAgentAcpHost`, PG/Redis schemas, or frontends.
 */
public class AcpV1Bridge(
    scope: CoroutineScope,
    private val transport: AcpTransport,
    internal val rpcTimeoutMs: Long = 30_000L,
    private val onConfigOptions: ((String, List<AcpConfigOption>) -> Unit)? = null,
    private val onSessionUpdate: (suspend (AcpV1SessionUpdate) -> Unit)? = null,
) : AutoCloseable {
    internal data class RpcResult(
        val value: JsonObject,
        val elapsedNanoseconds: Long?,
    )

    private data class ConfigOptionObservation(
        val seq: Long,
        val value: String?,
    )

    /**
     * Single shared termination gate for one `session/prompt` RPC.
     * Serializes `CancelWriteEntered`, `ReplyAdmitted`, and `RpcFailedOrTimedOut` on [lock]
     * without ever suspending while holding the lock.
     */
    internal class PromptRpcGate(private val lock: Any) {
        val response: CompletableDeferred<RpcResult> = CompletableDeferred()
        private var promptSendCompleted: Boolean = false
        private var sealed: Boolean = false
        private var cancelWritesEntered: Int = 0
        private var cancelWriteInFlight: Boolean = false
        private var dirtyCancelWriteObserved: Boolean = false
        private var frozenCancelWritesEntered: Int = 0
        private var frozenCancelInFlightAtClose: Boolean = false
        private var onCloseHandler: (() -> Unit)? = null

        fun setOnCloseHandler(handler: (() -> Unit)?) {
            val invokeImmediately = synchronized(lock) {
                if (sealed) {
                    onCloseHandler = null
                    true
                } else {
                    onCloseHandler = handler
                    false
                }
            }
            if (invokeImmediately) handler?.invoke()
        }

        fun isSealed(): Boolean = synchronized(lock) { sealed || response.isCompleted }

        fun isPromptSendCompleted(): Boolean = synchronized(lock) { promptSendCompleted }

        fun cancelWritesEnteredSnapshot(): Int = synchronized(lock) { cancelWritesEntered }

        fun markPromptSendCompleted() {
            synchronized(lock) { promptSendCompleted = true }
        }

        fun tryEnterCancelWrite(canSendLocked: () -> Boolean): Int? = synchronized(lock) {
            if (sealed || response.isCompleted || !promptSendCompleted || cancelWriteInFlight) return null
            if (!canSendLocked()) return null
            cancelWritesEntered += 1
            cancelWriteInFlight = true
            cancelWritesEntered
        }

        fun finishCancelWrite(succeeded: Boolean) {
            synchronized(lock) {
                cancelWriteInFlight = false
                if (!succeeded) dirtyCancelWriteObserved = true
            }
        }

        fun admitReply(result: RpcResult, observeResult: () -> Unit): Boolean {
            val won = synchronized(lock) {
                if (sealed || response.isCompleted) return false
                sealed = true
                frozenCancelWritesEntered = cancelWritesEntered
                frozenCancelInFlightAtClose = cancelWriteInFlight || dirtyCancelWriteObserved
                val close = onCloseHandler
                onCloseHandler = null
                close?.invoke()
                true
            }
            if (!won) return false
            observeResult()
            response.complete(result)
            return true
        }

        fun tryFailOrTimeout(failure: Throwable, onWinLocked: () -> Unit = {}): Boolean {
            val won = synchronized(lock) {
                if (sealed || response.isCompleted) return false
                sealed = true
                frozenCancelWritesEntered = cancelWritesEntered
                frozenCancelInFlightAtClose = cancelWriteInFlight || dirtyCancelWriteObserved
                val close = onCloseHandler
                onCloseHandler = null
                close?.invoke()
                onWinLocked()
                true
            }
            if (!won) return false
            response.completeExceptionally(failure)
            return true
        }

        fun sealNotSent() {
            synchronized(lock) {
                if (!sealed) {
                    sealed = true
                    val close = onCloseHandler
                    onCloseHandler = null
                    close?.invoke()
                }
            }
        }

        fun frozenCancelFacts(): Pair<Int, Boolean> = synchronized(lock) {
            frozenCancelWritesEntered to frozenCancelInFlightAtClose
        }
    }

    private class PendingRpcCall(
        val observeResult: (JsonObject) -> Unit,
        val gate: PromptRpcGate? = null,
    ) {
        val response: CompletableDeferred<RpcResult> = gate?.response ?: CompletableDeferred()

        @Volatile
        var sentAtNanos: Long? = null
    }

    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, PendingRpcCall>()
    private val terminalFailure = AtomicReference<AcpTransportClosedException?>()
    internal val transportFailure: AcpTransportClosedException? get() = terminalFailure.get()
    private val availableCommandsBySession = ConcurrentHashMap<String, Set<String>>()
    private val latestUsageBySession = ConcurrentHashMap<String, AcpContextUsage>()
    private val configStateLock = Any()
    private var configObservationSeq: Long = 0L
    private val configOptionsBySession = HashMap<String, List<AcpConfigOption>>()
    private val observedOptionValues = HashMap<Pair<String, String>, ConfigOptionObservation>()
    private val initMutex = Mutex()
    private var systemPromptCapability: AcpSystemPromptCapability? = null

    @Volatile
    private var activeExternalSessionId: String? = null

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
        val delivery = when {
            systemPromptAppend == null -> AcpSystemPromptDelivery.Disabled
            request != params -> AcpSystemPromptDelivery.Applied
            else -> AcpSystemPromptDelivery.FallbackRequired
        }
        return AcpV1SessionOpenResult(
            externalSessionId = sid,
            configOptions = observedConfigOptions(sid).orEmpty(),
            systemPromptDelivery = delivery,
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
        val delivery = when {
            systemPromptAppend == null -> AcpSystemPromptDelivery.Disabled
            request != params -> AcpSystemPromptDelivery.Applied
            else -> AcpSystemPromptDelivery.FallbackRequired
        }
        return AcpV1SessionOpenResult(
            externalSessionId = externalSessionId,
            configOptions = observedConfigOptions(externalSessionId).orEmpty(),
            systemPromptDelivery = delivery,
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
    ): List<AcpConfigOption> = setConfigOptionDetailed(externalSessionId, configId, value).options

    internal suspend fun setConfigOptionDetailed(
        externalSessionId: String,
        configId: String,
        value: String,
    ): AcpConfigOptionWriteOutcome {
        ensureInitialized()
        val params = buildJsonObject {
            put("sessionId", externalSessionId)
            put("configId", configId)
            put("value", value)
        }
        val startSeq = synchronized(configStateLock) { configObservationSeq }
        var freshValue: String? = null
        rpcCall("session/set_config_option", params, observeResult = { result ->
            recordConfigOptions(externalSessionId, result)
            val publishedAfterInvalidate = synchronized(configStateLock) {
                val latest = observedOptionValues[externalSessionId to configId]
                if (latest != null && latest.seq > startSeq) {
                    freshValue = latest.value
                    null
                } else {
                    // Response succeeded without echoing configId and no fresher config_option_update
                    // arrived: mark ONLY this option's cached currentValue unknown at this wire point.
                    val nextSeq = ++configObservationSeq
                    observedOptionValues[externalSessionId to configId] = ConfigOptionObservation(nextSeq, null)
                    val existing = configOptionsBySession[externalSessionId]
                    if (existing != null) {
                        val updated = existing.map { opt ->
                            if (opt.id == configId) opt.copy(currentValue = "") else opt
                        }
                        configOptionsBySession[externalSessionId] = updated
                        updated
                    } else {
                        null
                    }
                }
            }
            if (publishedAfterInvalidate != null) {
                onConfigOptions?.invoke(externalSessionId, publishedAfterInvalidate)
            }
        })
        return AcpConfigOptionWriteOutcome(
            options = observedConfigOptions(externalSessionId).orEmpty(),
            freshObservedValue = freshValue,
        )
    }

    internal fun observedConfigOptions(externalSessionId: String): List<AcpConfigOption>? =
        synchronized(configStateLock) { configOptionsBySession[externalSessionId] }

    internal fun knownConfigOptionValue(externalSessionId: String, configId: String): String? =
        synchronized(configStateLock) { observedOptionValues[externalSessionId to configId]?.value }

    private fun recordConfigOptions(externalSessionId: String, result: JsonObject) {
        val options = result["configOptions"] as? JsonArray ?: return
        val parsed = parseConfigOptions((result.withoutNul()["configOptions"] as? JsonArray) ?: options)
        synchronized(configStateLock) {
            configOptionsBySession[externalSessionId] = parsed
            val seq = ++configObservationSeq
            val presentIds = HashSet<String>(parsed.size)
            for (opt in parsed) {
                presentIds.add(opt.id)
                val value = opt.currentValue.takeIf { it.isNotBlank() }
                observedOptionValues[externalSessionId to opt.id] = ConfigOptionObservation(seq, value)
            }
            val iterator = observedOptionValues.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key.first == externalSessionId && entry.key.second !in presentIds) {
                    entry.setValue(ConfigOptionObservation(seq, null))
                }
            }
        }
        onConfigOptions?.invoke(externalSessionId, parsed)
    }

    /**
     * Runs ACP's native in-place compaction command. ACP implementations may intentionally
     * produce no message or thought chunks for this prompt; the terminal `end_turn` result is
     * still a successful prompt result and the session remains attached.
     */
    public suspend fun compactNative(externalSessionId: String): AcpV1PromptResult =
        compactNative(externalSessionId) {}

    internal suspend fun compactNative(
        externalSessionId: String,
        beforeWireSend: suspend () -> Unit,
    ): AcpV1PromptResult {
        val outcome = promptFenced(
            externalSessionId = externalSessionId,
            parts = listOf(AcpPromptPart.Text("/compact")),
            beforeWireSend = beforeWireSend,
        ) { send, _ -> send(); true }
        val completed = outcome as? AcpFencedPromptOutcome.Completed
            ?: error("ACP /compact prompt was not sent.")
        return completed.result.copy(usage = completed.result.usage ?: latestUsageBySession[externalSessionId])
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
     * Returning false proves that no write was attempted and yields [AcpFencedPromptOutcome.NotSent].
     */
    internal suspend fun promptFenced(
        externalSessionId: String,
        parts: List<AcpPromptPart>,
        gateLock: Any = Any(),
        beforeWireSend: suspend () -> Unit = {},
        onSendEntered: () -> Unit = {},
        transmit: suspend (send: suspend () -> Unit, gate: PromptRpcGate) -> Boolean,
    ): AcpFencedPromptOutcome {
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
        val gate = PromptRpcGate(gateLock)
        // Prompt turns can run for many minutes; no short RPC timeout on session/prompt,
        // while the transport send itself uses the bounded rpcTimeoutMs write budget.
        val response = rpcCallPrompt(
            params = params,
            gate = gate,
            beforeWireSend = beforeWireSend,
            onSendEntered = onSendEntered,
            transmit = transmit,
        ) ?: return AcpFencedPromptOutcome.NotSent
        val result = response.value
        val stopReason = (result["stopReason"] as? JsonPrimitive)?.content
        val usageObj = result["usage"] as? JsonObject
        val usage = usageObj?.let { u ->
            val used = u["totalTokens"]?.jsonPrimitive?.longOrNull
                ?: u["inputTokens"]?.jsonPrimitive?.longOrNull
            if (used != null) AcpContextUsage(used = used, size = 0L) else null
        }
        val (cancelWritesEntered, dirtyCancelExit) = gate.frozenCancelFacts()
        return AcpFencedPromptOutcome.Completed(
            result = AcpV1PromptResult(
                stopReason = stopReason ?: "end_turn",
                usage = usage,
                rawResultJson = AcpContractJson.encodeToString(JsonObject.serializer(), result),
                outputTokens = (usageObj?.get("outputTokens") as? JsonPrimitive)
                    ?.takeUnless { it.isString }
                    ?.longOrNull
                    ?.takeIf { it >= 0 && stopReason == "end_turn" },
                elapsedNanoseconds = response.elapsedNanoseconds,
            ),
            cancelWritesEntered = cancelWritesEntered,
            dirtyCancelExit = dirtyCancelExit,
        )
    }

    internal suspend fun cancelFenced(externalSessionId: String, awaitingResponse: () -> Boolean) {
        val line = encodeCancelNotification(externalSessionId)
        transportFailure?.let { throw it.forCaller() }
        if (awaitingResponse()) transport.sendLine(line)
    }

    internal suspend fun sendCancelLineRaw(externalSessionId: String) {
        val line = encodeCancelNotification(externalSessionId)
        transportFailure?.let { throw it.forCaller() }
        transport.sendLine(line)
    }

    private fun encodeCancelNotification(externalSessionId: String): String {
        val notif = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/cancel")
            put("params", buildJsonObject { put("sessionId", externalSessionId) })
        }
        return AcpContractJson.encodeToString(JsonObject.serializer(), notif)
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
        // Wake all pending RPC waiters before closing the transport so close() cannot block wakeups.
        for ((_, call) in pending) {
            val callerFailure = failure.forCaller()
            val gate = call.gate
            if (gate != null) gate.tryFailOrTimeout(callerFailure)
            else call.response.completeExceptionally(callerFailure)
        }
        try {
            transport.close()
        } catch (cleanup: Exception) {
            if (cleanup !== cause) failure.addSuppressed(cleanup)
            AcpBridgeLogger.warn(cleanup) { "Failed to close ACP transport ${transport.bridgeId}" }
        }
    }

    private suspend fun rpcCallPrompt(
        params: JsonObject,
        gate: PromptRpcGate,
        beforeWireSend: suspend () -> Unit,
        onSendEntered: () -> Unit,
        transmit: suspend (send: suspend () -> Unit, gate: PromptRpcGate) -> Boolean,
    ): RpcResult? {
        val id = nextId.getAndIncrement()
        val call = PendingRpcCall(observeResult = {}, gate = gate)
        pending[id] = call
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "session/prompt")
            put("params", params)
        }
        try {
            transportFailure?.let {
                throw AcpPromptNotAttemptedException(
                    "ACP transport closed before sending prompt: ${it.message ?: it.javaClass.simpleName}",
                    it.forCaller(),
                )
            }
            val line = AcpContractJson.encodeToString(JsonObject.serializer(), req)
            val send: suspend () -> Unit = {
                transportFailure?.let {
                    throw AcpPromptNotAttemptedException(
                        "ACP transport closed before sending prompt: ${it.message ?: it.javaClass.simpleName}",
                        it.forCaller(),
                    )
                }
                beforeWireSend()
                call.sentAtNanos = System.nanoTime()
                onSendEntered()
                withTimeout(rpcTimeoutMs) {
                    transport.sendLine(line)
                }
                gate.markPromptSendCompleted()
            }
            if (!transmit(send, gate)) {
                gate.sealNotSent()
                return null
            }
            return gate.response.await()
        } finally {
            pending.remove(id)
        }
    }

    private suspend fun rpcCall(
        method: String,
        params: JsonObject,
        timeoutMs: Long? = rpcTimeoutMs,
        observeResult: (JsonObject) -> Unit = {},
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
            transportFailure?.let { throw it.forCaller() }
            val line = AcpContractJson.encodeToString(JsonObject.serializer(), req)
            call.sentAtNanos = System.nanoTime()
            transport.sendLine(line)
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
            val gate = call.gate
            if (gate == null && call.response.isCompleted) return
            val err = obj["error"] as? JsonObject
            if (err != null) {
                val msg = (err["message"] as? JsonPrimitive)?.content ?: "ACP RPC error"
                val code = (err["code"] as? JsonPrimitive)?.content ?: ""
                val rpcFailure = AcpRpcException(code, msg, err["data"])
                if (gate != null) gate.tryFailOrTimeout(rpcFailure)
                else call.response.completeExceptionally(rpcFailure)
            } else {
                if ("error" in obj || (obj["result"] !is JsonObject && obj["result"] != JsonNull)) {
                    malformedLine("invalid result or error for response $id", line.length)
                }
                val resultObj = (obj["result"] as? JsonObject) ?: JsonObject(emptyMap())
                val elapsedNanoseconds = call.sentAtNanos
                    ?.let { receivedAtNanos - it }
                    ?.takeIf { it in 1L until Long.MAX_VALUE }
                val rpcResult = RpcResult(resultObj, elapsedNanoseconds)
                if (gate != null) {
                    gate.admitReply(rpcResult) { call.observeResult(resultObj) }
                } else {
                    call.observeResult(resultObj)
                    call.response.complete(rpcResult)
                }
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
            fun JsonElement?.nonNullPrimitiveContent(): String? =
                (this as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
            return array.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val id = obj["id"].nonNullPrimitiveContent() ?: return@mapNotNull null
                val name = obj["name"].nonNullPrimitiveContent() ?: id
                val category = obj["category"].nonNullPrimitiveContent()
                val type = obj["type"].nonNullPrimitiveContent() ?: "select"
                val currentValue = obj["currentValue"].nonNullPrimitiveContent() ?: ""
                val choices = (obj["options"] as? JsonArray).orEmpty()
                    .filterIsInstance<JsonObject>()
                    .flatMap { choiceOrGroup ->
                        // ACP select options can be flat or grouped. The catalog uses a flat choice list.
                        (choiceOrGroup["options"] as? JsonArray)?.filterIsInstance<JsonObject>()
                            ?: listOf(choiceOrGroup)
                    }.mapNotNull { choice ->
                        val value = choice["value"].nonNullPrimitiveContent() ?: return@mapNotNull null
                        AcpConfigChoice(
                            value = value,
                            name = choice["name"].nonNullPrimitiveContent() ?: value,
                            description = choice["description"].nonNullPrimitiveContent(),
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
}).withoutNul()) {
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
