package io.github.stream29.kodex.acp.contract

import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Single-reader UTF-8 accumulator. LF terminates a record, CR before LF counts toward the byte budget. */
public expect class AcpStreamLineDecoder(maxLineBytes: Int) {
    public class LineTooLongException : IllegalArgumentException

    /** @throws LineTooLongException if a record exceeds the limit, including across fragments. */
    public fun feed(chunk: ByteArray): List<String>
    public fun reset()
}

@Serializable
public enum class AcpSystemPromptDelivery { Applied, Disabled, FallbackRequired }

@Serializable
public data class AcpV1SessionOpenResult(
    public val externalSessionId: String,
    public val configOptions: List<AcpConfigOption>,
    public val systemPromptDelivery: AcpSystemPromptDelivery,
)

/** One peer notification, including unmodified tool IDs and incremental input/output fields. */
@Serializable
public data class AcpV1SessionUpdate(
    public val externalSessionId: String,
    public val updateType: String,
    public val updateObject: JsonObject,
) {
    override fun toString(): String = "AcpV1SessionUpdate(type=$updateType)"
}

@Serializable
public data class AcpV1PromptResult(
    public val stopReason: String,
    public val usage: AcpContextUsage?,
    public val rawResultJson: String,
    public val outputTokens: Long? = null,
    public val elapsedNanoseconds: Long? = null,
) {
    override fun toString(): String = "AcpV1PromptResult(stopReason=$stopReason, elapsedNanoseconds=$elapsedNanoseconds)"
}

@Serializable
public data class AcpConfigOptionWriteOutcome(
    public val options: List<AcpConfigOption>,
    public val freshObservedValue: String?,
)

public sealed interface AcpFencedPromptOutcome {
    public data object NotSent : AcpFencedPromptOutcome
    public data class Completed(
        public val result: AcpV1PromptResult,
        public val cancelWritesEntered: Int,
        public val dirtyCancelExit: Boolean,
    ) : AcpFencedPromptOutcome
}

public const val InvalidParams: String = "-32602"
public const val MethodNotFound: String = "-32601"

/** A rejected attach is neither a disconnect nor evidence that the external session was lost. */
public class AcpAttachFailure(
    public val retryable: Boolean,
    public val stage: String,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(redactMcpDiagnostic(message).replace("\u0000", ""), cause)

/** Only [rpcMessage] from this top-level error is eligible for missing-session classification. */
public class AcpRpcException(
    public val code: String,
    message: String,
    public val data: JsonElement? = null,
) : IllegalStateException(redactMcpDiagnostic(buildString {
    append("ACP RPC error")
    if (code.isNotBlank()) append(" ($code)")
    if (message.isNotBlank()) append(": ").append(message)
    if (data != null) append("\nRPC error data: ").append(data)
}).replace("\u0000", "")) {
    public val rpcMessage: String = message
}

public open class AcpPromptNotAttemptedException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Checks only the peer's top-level rejection, never a nested failure or missing child resource. */
public expect fun AcpRpcException.isExternalMissingError(): Boolean

/** Strip NUL from decoded keys and values, not from serialized escapes or raw tool identities. */
public expect fun JsonObject.withoutAcpNul(): JsonObject

public class AcpTransportClosedException(
    internal val reason: String,
    internal val bridgeId: String?,
    cause: Throwable?,
) : IllegalStateException(buildString {
    append(reason)
    if (bridgeId != null) append(" (bridgeId=").append(bridgeId).append(')')
    if (cause != null) {
        append(": ").append(cause::class.simpleName)
        cause.message?.takeIf(String::isNotBlank)?.let { append(": ").append(redactMcpDiagnostic(it)) }
    }
}, cause)

/** One reader per process. The caller owns deadlines, attachment ownership and persistence. */
public expect class AcpV1Bridge(
    scope: CoroutineScope,
    transport: AcpTransport,
    onConfigOptions: ((String, List<AcpConfigOption>) -> Unit)? = null,
    onSessionUpdate: (suspend (AcpV1SessionUpdate) -> Unit)? = null,
) : AutoCloseable {
    public val isOpen: Boolean
    public val transportFailure: AcpTransportClosedException?
    public fun onReaderEnd(action: () -> Unit)
    public fun supportsSlashCommand(name: String): Boolean
    public suspend fun ensureInitialized()
    public suspend fun newSession(cwd: String, systemPromptAppend: String? = null): AcpV1SessionOpenResult
    /** @throws AcpAttachFailure if the peer explicitly rules out both restore methods. */
    public suspend fun resumeSession(externalSessionId: String, cwd: String, systemPromptAppend: String? = null): AcpV1SessionOpenResult
    public suspend fun closeSession(externalSessionId: String)
    public suspend fun setConfigOptionDetailed(externalSessionId: String, configId: String, value: String): AcpConfigOptionWriteOutcome
    public fun observedConfigOptions(externalSessionId: String): List<AcpConfigOption>?
    public fun knownConfigOptionValue(externalSessionId: String, configId: String): String?
    public suspend fun compactNative(externalSessionId: String, writeTimeoutMs: Long, beforeWireSend: suspend () -> Unit): AcpV1PromptResult
    /** @throws AcpPromptNotAttemptedException if the transport has already failed. */
    public fun requireTransportReady()
    /** The send callback must run at most once, after authorization. Returning false proves no write was attempted. */
    public suspend fun promptFenced(
        externalSessionId: String,
        parts: JsonArray,
        writeTimeoutMs: Long,
        gateLock: SynchronizedObject = SynchronizedObject(),
        beforeWireSend: suspend () -> Unit = {},
        onSendEntered: () -> Unit = {},
        transmit: suspend (send: suspend () -> Unit, gate: PromptRpcGate) -> Boolean,
    ): AcpFencedPromptOutcome
    public suspend fun sendCancelLineRaw(externalSessionId: String)
    public fun closeWithCause(cause: Throwable? = null, urgent: Boolean = cause != null)
    public override fun close()

    /** The gate and the attachment must share one reentrant lock. No suspending operation may run under it. */
    public class PromptRpcGate {
        public fun setOnCloseHandler(handler: (() -> Unit)?)
        public fun isSealed(): Boolean
        public fun isWireSendEntered(): Boolean
        public fun acceptsUpdates(): Boolean
        public fun failedWriteIsUnknown(failure: Throwable): Boolean
        public fun isPromptSendCompleted(): Boolean
        public fun cancelWritesEnteredSnapshot(): Int
        public fun tryEnterCancelWrite(canSendLocked: () -> Boolean): Int?
        public fun finishCancelWrite(succeeded: Boolean)
        public fun tryFailOrTimeout(failure: Throwable, onWinLocked: () -> Unit = {}): Boolean
        public fun sealNotSent()
    }
}
