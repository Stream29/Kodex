package io.github.stream29.kodex.acp.contract

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

private val AcpBridgeLogger = KotlinLogging.logger {}

private fun JsonObject.stringField(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

public actual fun JsonObject.withoutAcpNul(): JsonObject =
    JsonObject(entries.associate { (key, value) -> key.replace("\u0000", "") to value.withoutNulValue() })

private fun JsonElement.withoutNulValue(): JsonElement = when (this) {
    is JsonObject -> withoutAcpNul()
    is JsonArray -> JsonArray(map { it.withoutNulValue() })
    is JsonPrimitive -> if (isString) JsonPrimitive(content.replace("\u0000", "")) else this
}

private const val ExternalMissingSubjectNoun = "(?:session|conversation)"
private const val NonSessionChildSubject =
    "(?:model|config(?:uration)?|resource|option|tool|file|path|command|method|workspace|dir(?:ectory)?|client|provider|permission|token|key|endpoint|route|handler)"
private val ExternalMissingPatterns = listOf(
    Regex("""\b${ExternalMissingSubjectNoun}[_-]not[_-]found\b""", RegexOption.IGNORE_CASE),
    Regex("""\b(?:unknown|no\s+such)\s+(?:external\s+|acp\s+)?${ExternalMissingSubjectNoun}\b""", RegexOption.IGNORE_CASE),
    Regex(
        """\b${ExternalMissingSubjectNoun}\b(?:\s+id)?(?:\s*:\s*|\s+)(?:(?!${NonSessionChildSubject}\b)(?:['"`][^\s'"`]+['"`]|[A-Za-z0-9_.:@/-]+)\s+)?(?:(?:is|was)\s+not\s+found|not\s+found|(?:could|can)\s*not\s+be\s+found|can't\s+be\s+found|does\s+not\s+exist|doesn't\s+exist)\b""",
        RegexOption.IGNORE_CASE,
    ),
    Regex(
        """\b(?:could\s+not|cannot|can't|failed\s+to|unable\s+to)\s+find\s+(?:the\s+)?(?:external\s+|acp\s+)?${ExternalMissingSubjectNoun}\b(?!\s+${NonSessionChildSubject}\b)""",
        RegexOption.IGNORE_CASE,
    ),
)

public actual fun AcpRpcException.isExternalMissingError(): Boolean =
    code != MethodNotFound && code != InvalidParams && ExternalMissingPatterns.any { it.containsMatchIn(rpcMessage) }

internal suspend fun withPromptWriteTimeout(writeTimeoutMs: Long, send: suspend () -> Unit) {
    try {
        withTimeout(writeTimeoutMs) { send() }
    } catch (timeout: TimeoutCancellationException) {
        if (currentCoroutineContext().isActive) {
            throw IllegalStateException("ACP prompt write timed out after $writeTimeoutMs ms.", timeout)
        }
        throw timeout
    }
}

internal enum class AcpSystemPromptCapability {
    StandardAppend,
    AntigravityMetaAppend,
    Unsupported,
}

internal data class InitializedCapabilities(
    val resume: Boolean?,
    val load: Boolean?,
    val systemPrompt: AcpSystemPromptCapability,
) {
    fun restoreMethod(): String = when {
        resume == true -> "session/resume"
        load == true -> "session/load"
        resume == false -> throw AcpAttachFailure(
            retryable = false,
            stage = "session_resume",
            message = "ACP client does not support resuming or loading sessions (resume=false, load=${load ?: "absent"}).",
        )
        else -> "session/resume"
    }

    fun canFallbackToLoad(code: String?): Boolean = resume == true && load == true && code == MethodNotFound
}

private fun JsonObject.child(name: String): JsonObject? = get(name) as? JsonObject

private fun JsonObject.selectCanonicalOrAlias(canonical: String, alias: String): Pair<String, JsonElement>? {
    val canonicalElem = get(canonical)
    if (canonicalElem != null && canonicalElem !is JsonNull) return canonical to canonicalElem
    val aliasElem = get(alias)
    if (aliasElem != null && aliasElem !is JsonNull) return alias to aliasElem
    return null
}

private fun JsonElement.parseStrictBoolean(fieldName: String): Boolean? {
    val value = (this as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    if (value == null) {
        AcpBridgeLogger.warn { "Ignoring malformed ACP initialize capability '$fieldName': expected boolean." }
    }
    return value
}

private fun JsonElement.parseObjectOrBoolean(fieldName: String): Boolean? = when (this) {
    is JsonObject -> true
    is JsonPrimitive -> {
        val value = takeUnless { isString }?.booleanOrNull
        if (value == null) {
            AcpBridgeLogger.warn { "Ignoring malformed ACP initialize capability '$fieldName': expected object or boolean." }
        }
        value
    }
    else -> {
        AcpBridgeLogger.warn { "Ignoring malformed ACP initialize capability '$fieldName': expected object or boolean." }
        null
    }
}

internal fun JsonObject.initializedCapabilities(): InitializedCapabilities {
    val agentCapabilities = get("agentCapabilities").let { elem ->
        when (elem) {
            null, is JsonNull -> null
            is JsonObject -> elem
            else -> {
                AcpBridgeLogger.warn { "Ignoring malformed ACP initialize field 'agentCapabilities': expected object." }
                null
            }
        }
    }
    val sessionCapabilities = agentCapabilities?.selectCanonicalOrAlias("sessionCapabilities", "session_capabilities")
        ?.let { (name, elem) ->
            if (elem is JsonObject) {
                elem
            } else {
                AcpBridgeLogger.warn { "Ignoring malformed ACP initialize field 'agentCapabilities.$name': expected object." }
                null
            }
        }
    val resume = sessionCapabilities?.get("resume")?.takeUnless { it is JsonNull }
        ?.parseObjectOrBoolean("sessionCapabilities.resume")
    val topLoad = agentCapabilities?.selectCanonicalOrAlias("loadSession", "load_session")
        ?.let { (name, elem) -> elem.parseStrictBoolean("agentCapabilities.$name") }
    val sessionLoad = sessionCapabilities?.get("load")?.takeUnless { it is JsonNull }
        ?.parseObjectOrBoolean("sessionCapabilities.load")
    val load = topLoad ?: sessionLoad

    val standardSystemPrompt = sessionCapabilities?.selectCanonicalOrAlias("systemPrompt", "system_prompt")
        ?.let { (name, elem) ->
            if (elem is JsonObject) {
                elem
            } else {
                AcpBridgeLogger.warn { "Ignoring malformed ACP initialize field 'sessionCapabilities.$name': expected object." }
                null
            }
        }
    val standardAppendFlag = standardSystemPrompt?.get("append")?.takeUnless { it is JsonNull }
        ?.parseStrictBoolean("sessionCapabilities.systemPrompt.append") == true
    val standardAppendMode = standardSystemPrompt?.get("modes")?.takeUnless { it is JsonNull }?.let { elem ->
        if (elem is JsonArray) {
            elem.contains(JsonPrimitive("append"))
        } else {
            AcpBridgeLogger.warn { "Ignoring malformed ACP initialize field 'sessionCapabilities.systemPrompt.modes': expected array." }
            false
        }
    } == true
    fun JsonObject.hasAntigravityAppend(): Boolean =
        child("_meta")?.child("antigravity")?.child("systemPrompt")?.get("append")?.let { elem ->
            (elem as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
        } == true
    val systemPrompt = when {
        standardAppendFlag || standardAppendMode -> AcpSystemPromptCapability.StandardAppend
        hasAntigravityAppend() || agentCapabilities?.hasAntigravityAppend() == true ->
            AcpSystemPromptCapability.AntigravityMetaAppend
        else -> AcpSystemPromptCapability.Unsupported
    }
    return InitializedCapabilities(
        resume = resume,
        load = load,
        systemPrompt = systemPrompt,
    )
}

public actual class AcpV1Bridge actual constructor(
    scope: CoroutineScope,
    private val transport: AcpTransport,
    private val onConfigOptions: ((String, List<AcpConfigOption>) -> Unit)?,
    private val onSessionUpdate: (suspend (AcpV1SessionUpdate) -> Unit)?,
) : AutoCloseable {
    internal data class RpcResult(
        val value: JsonObject,
        val elapsedNanoseconds: Long?,
    )

    internal data class ConfigOptionObservation(
        val seq: Long,
        val value: String?,
    ) {
        fun after(startSeq: Long): ConfigOptionObservation? = takeIf { seq > startSeq }
    }

    /**
     * Single shared termination gate for one `session/prompt` RPC.
     * Serializes `CancelWriteEntered`, `ReplyAdmitted`, and `RpcFailedOrTimedOut` on [lock]
     * without ever suspending while holding the lock.
     */
    public actual class PromptRpcGate internal constructor(private val lock: SynchronizedObject) {
        internal val response: CompletableDeferred<RpcResult> = CompletableDeferred()
        private var wireSendEntered: Boolean = false
        private var promptSendCompleted: Boolean = false
        private var sealed: Boolean = false
        private var cancelWritesEntered: Int = 0
        private var cancelWriteInFlight: Boolean = false
        private var dirtyCancelWriteObserved: Boolean = false
        private var frozenCancelWritesEntered: Int = 0
        private var frozenCancelInFlightAtClose: Boolean = false
        private var onCloseHandler: (() -> Unit)? = null

        public actual fun setOnCloseHandler(handler: (() -> Unit)?) {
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

        public actual fun isSealed(): Boolean = synchronized(lock) { sealed || response.isCompleted }

        public actual fun isWireSendEntered(): Boolean = synchronized(lock) { wireSendEntered }

        public actual fun acceptsUpdates(): Boolean = synchronized(lock) { wireSendEntered && !sealed && !response.isCompleted }

        public actual fun failedWriteIsUnknown(failure: Throwable): Boolean =
            isWireSendEntered() && failure !is AcpPromptNotAttemptedException && failure !is AcpAttachFailure

        internal fun markWireSendEntered() {
            synchronized(lock) {
                check(!wireSendEntered) { "ACP prompt already entered the writer" }
                if (sealed || response.isCompleted) {
                    throw AcpPromptNotAttemptedException("ACP prompt closed before send")
                }
                wireSendEntered = true
            }
        }

        public actual fun isPromptSendCompleted(): Boolean = synchronized(lock) { promptSendCompleted }

        public actual fun cancelWritesEnteredSnapshot(): Int = synchronized(lock) { cancelWritesEntered }

        internal fun markPromptSendCompleted() {
            synchronized(lock) { promptSendCompleted = true }
        }

        public actual fun tryEnterCancelWrite(canSendLocked: () -> Boolean): Int? = synchronized(lock) {
            if (sealed || response.isCompleted || !promptSendCompleted || cancelWriteInFlight) return null
            if (!canSendLocked()) return null
            check(cancelWritesEntered < Int.MAX_VALUE) { "ACP cancel counter exhausted" }
            cancelWritesEntered += 1
            cancelWriteInFlight = true
            cancelWritesEntered
        }

        public actual fun finishCancelWrite(succeeded: Boolean) {
            synchronized(lock) {
                cancelWriteInFlight = false
                if (!succeeded) dirtyCancelWriteObserved = true
            }
        }

        internal fun admitReply(result: RpcResult, observeResult: () -> Unit): Boolean {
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

        public actual fun tryFailOrTimeout(failure: Throwable, onWinLocked: () -> Unit): Boolean {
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

        public actual fun sealNotSent() {
            synchronized(lock) {
                if (!sealed) {
                    sealed = true
                    val close = onCloseHandler
                    onCloseHandler = null
                    close?.invoke()
                }
            }
        }

        internal fun frozenCancelFacts(): Pair<Int, Boolean> = synchronized(lock) {
            frozenCancelWritesEntered to frozenCancelInFlightAtClose
        }
    }

    private class PendingRpcCall(
        val observeResult: (JsonObject) -> Unit,
        val gate: PromptRpcGate? = null,
    ) {
        val response: CompletableDeferred<RpcResult> = gate?.response ?: CompletableDeferred()

        @Volatile
        var sentAt: TimeSource.Monotonic.ValueTimeMark? = null
    }

    // Only snapshot under the RPC lock. Completing a call can re-enter the attachment owner.
    private val rpcLock = SynchronizedObject()
    private var lastId = 0
    private val pending = mutableMapOf<Int, PendingRpcCall>()
    private var terminalFailure: AcpTransportClosedException? = null
    public actual val transportFailure: AcpTransportClosedException? get() = synchronized(rpcLock) { terminalFailure }
    private val availableCommandsBySession = mutableMapOf<String, Set<String>>()
    private val latestUsageBySession = mutableMapOf<String, AcpContextUsage>()
    private val configStateLock = SynchronizedObject()
    private var configObservationSeq: Long = 0L
    private val configOptionsBySession = HashMap<String, List<AcpConfigOption>>()
    private val observedOptionValues = HashMap<Pair<String, String>, ConfigOptionObservation>()
    private val initMutex = Mutex()
    private var initializedCapabilities: InitializedCapabilities? = null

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

    public actual val isOpen: Boolean
        get() = transportFailure == null && transport.isOpen && readerJob.isActive

    public actual fun onReaderEnd(action: () -> Unit) {
        readerJob.invokeOnCompletion { action() }
    }

    /** The commands advertised for the currently attached ACP session. */
    private val availableCommands: Set<String>
        get() = synchronized(configStateLock) { activeExternalSessionId?.let { availableCommandsBySession[it] }.orEmpty() }

    /** Whether the currently attached ACP session advertised the given slash command. */
    public actual fun supportsSlashCommand(name: String): Boolean {
        val normalized = name.removePrefix("/")
        return normalized in availableCommands
    }

    public actual suspend fun ensureInitialized() {
        initialize()
    }

    private suspend fun initialize(): InitializedCapabilities =
        initMutex.withLock {
            initializedCapabilities?.let { return@withLock it }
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
            rpcCall("initialize", params).value.initializedCapabilities().also { initializedCapabilities = it }
        }

    public actual suspend fun newSession(cwd: String, systemPromptAppend: String?): AcpV1SessionOpenResult {
        val caps = initialize()
        val params = buildJsonObject {
            put("cwd", cwd)
            put("mcpServers", buildJsonArray {})
        }
        var request = withSystemPromptAppend(params, systemPromptAppend, caps.systemPrompt)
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
        val sid = result.stringField("sessionId")?.takeIf(String::isNotBlank)
            ?: throw AcpAttachFailure(
                retryable = false,
                stage = "session_new",
                message = "ACP session/new returned no sessionId.",
            )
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
            synchronized(configStateLock) { activeExternalSessionId = sid }
        }
    }

    /**
     * Restores an existing session according to `initialize` capability declarations.
     * Falls back from `session/resume` to `session/load` only when both capabilities are declared
     * and `session/resume` fails with JSON-RPC `-32601 MethodNotFound`.
     * Callers discard replayed `session/load` chunks before prompt delivery.
     */
    public actual suspend fun resumeSession(
        externalSessionId: String,
        cwd: String,
        systemPromptAppend: String?,
    ): AcpV1SessionOpenResult {
        val caps = initialize()
        val primaryMethod = caps.restoreMethod()
        val params = buildJsonObject {
            put("sessionId", externalSessionId)
            put("cwd", cwd)
            put("mcpServers", buildJsonArray {})
        }
        var request = withSystemPromptAppend(params, systemPromptAppend, caps.systemPrompt)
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
            restore(primaryMethod)
        } catch (failure: AcpRpcException) {
            if (caps.canFallbackToLoad(failure.code)) {
                retryAfter(failure) { restore("session/load") }
            } else {
                throw failure
            }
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
            synchronized(configStateLock) { activeExternalSessionId = externalSessionId }
        }
    }

    private fun withSystemPromptAppend(
        params: JsonObject,
        append: String?,
        capability: AcpSystemPromptCapability,
    ): JsonObject {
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

    public actual suspend fun closeSession(externalSessionId: String) {
        val params = buildJsonObject {
            put("sessionId", externalSessionId)
        }
        try {
            rpcCall("session/close", params)
        } catch (failure: AcpRpcException) {
            if (failure.code != MethodNotFound) throw failure
        }
    }

    public actual suspend fun setConfigOptionDetailed(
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
                val latest = observedOptionValues[externalSessionId to configId]?.after(startSeq)
                if (latest != null) {
                    freshValue = latest.value
                    null
                } else {
                    // Response succeeded without echoing configId and no fresher config_option_update
                    // arrived: mark ONLY this option's cached currentValue unknown at this wire point.
                    val nextSeq = nextConfigSequence()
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

    public actual fun observedConfigOptions(externalSessionId: String): List<AcpConfigOption>? =
        synchronized(configStateLock) { configOptionsBySession[externalSessionId] }

    public actual fun knownConfigOptionValue(externalSessionId: String, configId: String): String? =
        synchronized(configStateLock) { observedOptionValues[externalSessionId to configId]?.value }

    private fun nextConfigSequence(): Long {
        check(configObservationSeq < Long.MAX_VALUE) { "ACP config observation counter exhausted" }
        return ++configObservationSeq
    }

    private fun recordConfigOptions(externalSessionId: String, result: JsonObject) {
        val options = result["configOptions"] as? JsonArray ?: return
        val parsed = parseConfigOptions((result.withoutAcpNul()["configOptions"] as? JsonArray) ?: options)
        synchronized(configStateLock) {
            val seq = nextConfigSequence()
            configOptionsBySession[externalSessionId] = parsed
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
    public actual suspend fun compactNative(
        externalSessionId: String,
        writeTimeoutMs: Long,
        beforeWireSend: suspend () -> Unit,
    ): AcpV1PromptResult {
        val outcome = promptFenced(
            externalSessionId = externalSessionId,
            parts = buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "/compact") }) },
            writeTimeoutMs = writeTimeoutMs,
            beforeWireSend = beforeWireSend,
        ) { send, _ -> send(); true }
        val completed = outcome as? AcpFencedPromptOutcome.Completed
            ?: error("ACP /compact prompt was not sent.")
        return completed.result.copy(usage = completed.result.usage ?: synchronized(configStateLock) { latestUsageBySession[externalSessionId] })
    }

    public actual fun requireTransportReady() {
        transportFailure?.let {
            throw AcpPromptNotAttemptedException(
                "ACP transport closed before sending prompt: ${it.message ?: it::class.simpleName}",
                it.forCaller(),
            )
        }
    }

    /**
     * The session owner controls just the transport write, not the lifetime of the RPC.
     * Returning false proves that no write was attempted and yields [AcpFencedPromptOutcome.NotSent].
     */
    public actual suspend fun promptFenced(
        externalSessionId: String,
        parts: JsonArray,
        writeTimeoutMs: Long,
        gateLock: SynchronizedObject,
        beforeWireSend: suspend () -> Unit,
        onSendEntered: () -> Unit,
        transmit: suspend (send: suspend () -> Unit, gate: PromptRpcGate) -> Boolean,
    ): AcpFencedPromptOutcome {
        ensureInitialized()
        val params = buildJsonObject {
            put("sessionId", externalSessionId)
            put("prompt", parts)
        }
        val gate = PromptRpcGate(gateLock)
        // Prompt turns can run for many minutes; no short RPC timeout on session/prompt,
        // while the transport send itself uses the caller-supplied writeTimeoutMs budget.
        val response = rpcCallPrompt(
            params = params,
            writeTimeoutMs = writeTimeoutMs,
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

    public actual suspend fun sendCancelLineRaw(externalSessionId: String) {
        val line = encodeCancelNotification(externalSessionId)
        transportFailure?.let { throw it.forCaller() }
        sendTransportLine(line)
    }

    private fun encodeCancelNotification(externalSessionId: String): String {
        val notif = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/cancel")
            put("params", buildJsonObject { put("sessionId", externalSessionId) })
        }
        return AcpContractJson.encodeToString(JsonObject.serializer(), notif)
    }

    public actual override fun close() {
        closeWithCause()
    }

    public actual fun closeWithCause(cause: Throwable?, urgent: Boolean) {
        endTransport("ACP transport closed locally", cause, urgent = urgent)
        readerJob.cancel()
    }

    private fun endTransport(reason: String, cause: Throwable? = null, urgent: Boolean = false) {
        if (transportFailure != null) return
        val failure = AcpTransportClosedException(reason, transport.bridgeId, cause)
        val waiting = synchronized(rpcLock) {
            if (terminalFailure != null) return
            terminalFailure = failure
            pending.values.toList().also { pending.clear() }
        }
        // Wake all pending RPC waiters before closing the transport so close() cannot block wakeups.
        for (call in waiting) {
            val callerFailure = failure.forCaller()
            val gate = call.gate
            if (gate != null) gate.tryFailOrTimeout(callerFailure)
            else call.response.completeExceptionally(callerFailure)
        }
        try {
            if (urgent) {
                transport.closeUrgently()
            } else {
                transport.close()
            }
        } catch (cleanup: Exception) {
            if (cleanup !== cause) failure.addSuppressed(cleanup)
            AcpBridgeLogger.warn(cleanup) { "Failed to close ACP transport ${transport.bridgeId}" }
        }
    }

    private suspend fun sendTransportLine(line: String) {
        try {
            transport.sendLine(line)
        } catch (cancelled: CancellationException) {
            if (cancelled !is TimeoutCancellationException && currentCoroutineContext().isActive) {
                throw transportFailure?.forCaller()
                    ?: AcpTransportClosedException("ACP transport closed while sending", transport.bridgeId, cancelled)
            }
            throw cancelled
        }
    }

    private fun register(call: PendingRpcCall): Int = synchronized(rpcLock) {
        check(lastId < Int.MAX_VALUE) { "ACP request ID space exhausted" }
        val id = ++lastId
        if (terminalFailure == null) pending[id] = call
        id
    }

    private suspend fun rpcCallPrompt(
        params: JsonObject,
        writeTimeoutMs: Long,
        gate: PromptRpcGate,
        beforeWireSend: suspend () -> Unit,
        onSendEntered: () -> Unit,
        transmit: suspend (send: suspend () -> Unit, gate: PromptRpcGate) -> Boolean,
    ): RpcResult? {
        val call = PendingRpcCall(observeResult = {}, gate = gate)
        val id = register(call)
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "session/prompt")
            put("params", params)
        }
        try {
            requireTransportReady()
            val line = AcpContractJson.encodeToString(JsonObject.serializer(), req)
            val send: suspend () -> Unit = {
                requireTransportReady()
                beforeWireSend()
                call.sentAt = TimeSource.Monotonic.markNow()
                gate.markWireSendEntered()
                onSendEntered()
                withPromptWriteTimeout(writeTimeoutMs) { sendTransportLine(line) }
                gate.markPromptSendCompleted()
            }
            if (!transmit(send, gate)) {
                check(!gate.isWireSendEntered()) { "An attempted ACP prompt cannot be reported as unsent" }
                gate.sealNotSent()
                return null
            }
            return gate.response.await()
        } finally {
            synchronized(rpcLock) { pending.remove(id) }
        }
    }

    private suspend fun rpcCall(
        method: String,
        params: JsonObject,
        observeResult: (JsonObject) -> Unit = {},
    ): RpcResult {
        val call = PendingRpcCall(observeResult)
        val deferred = call.response
        val id = register(call)
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }
        try {
            transportFailure?.let { throw it.forCaller() }
            val line = AcpContractJson.encodeToString(JsonObject.serializer(), req)
            call.sentAt = TimeSource.Monotonic.markNow()
            sendTransportLine(line)
            return deferred.await()
        } finally {
            synchronized(rpcLock) { pending.remove(id) }
        }
    }

    private suspend fun handleIncomingLine(line: String) {
        val receivedAt = TimeSource.Monotonic.markNow()
        val parsed = try {
            AcpContractJson.parseToJsonElement(line)
        } catch (_: IllegalArgumentException) {
            // Parser exceptions can quote arbitrary portions of the peer's input.
            return malformedLine("invalid JSON", line.length)
        }
        val obj = parsed as? JsonObject ?: return malformedLine("expected a JSON object", line.length)
        val idElem = (obj["id"] as? JsonPrimitive)?.takeUnless { it == JsonNull }
        val method = obj.stringField("method")

        // Native questions arrive as tool updates; only reverse RPCs have a request ID.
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
                sendTransportLine(AcpContractJson.encodeToString(JsonObject.serializer(), reply))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                AcpBridgeLogger.warn { "Failed to send ACP reverse RPC reply" }
            }
            return
        }

        // RPC response
        if (idElem != null && (obj.containsKey("result") || obj.containsKey("error"))) {
            val id = idElem.content.toIntOrNull() ?: return malformedLine("invalid response id", line.length)
            val call = synchronized(rpcLock) { pending[id] } ?: return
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
                val elapsedNanoseconds = call.sentAt
                    ?.let { (receivedAt - it).inWholeNanoseconds }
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
                    synchronized(configStateLock) {
                        availableCommandsBySession[sid] = commands
                        activeExternalSessionId = sid
                    }
                }
            }
            if (updateType == "usage_update") {
                parseUsage(update)?.let { usage -> synchronized(configStateLock) { latestUsageBySession[sid] = usage } }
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

    private companion object {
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

// Each caller may attach suppressed cleanup failures without mutating the shared terminal reason.
private fun AcpTransportClosedException.forCaller(): AcpTransportClosedException =
    AcpTransportClosedException(reason, bridgeId, cause).also { copy ->
        suppressedExceptions.forEach(copy::addSuppressed)
    }

private inline fun <T> retryAfter(rejection: AcpRpcException, retry: () -> T): T = try {
    retry()
} catch (failure: Exception) {
    if (failure !== rejection) failure.addSuppressed(rejection)
    throw failure
}
