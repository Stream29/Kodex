package io.github.stream29.kodex.backend.http

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Standalone UTF-8 JSON request and text/SSE response contract for the thin CLI. */
public object CliWireProtocol {
    public const val Method: String = "POST"
    public const val Path: String = "/cli"
    public const val RequestContentType: String = "application/json"
    public const val TextContentType: String = "text/plain; charset=utf-8"
    public const val SseContentType: String = "text/event-stream; charset=utf-8"

    /** Required decimal process exit code for short results, even when the text is JSON. */
    public const val ExitCodeHeader: String = "X-Kodex-Cli-Exit-Code"

    /** The only CLI context headers. Credentials are separate; never forward the local env or auth.yml. */
    public const val AgentIdHeader: String = "KODEX_AGENT_ID"
    public const val InvocationIdHeader: String = "KODEX_INVOCATION_ID"

    public const val MaxRequestBytes: Int = 20 * 1024 * 1024
    public const val MaxStdinBytes: Int = 1024 * 1024
    public const val MaxInputFiles: Int = 16
    /** Total ASCII bytes of padded Base64 across all input files, not decoded bytes. */
    public const val MaxInputFilesBase64Bytes: Int = 10 * 1024 * 1024
    public const val MaxFileOutputBase64Bytes: Int = 10 * 1024 * 1024

    public const val StdoutEvent: String = "stdout"
    public const val StderrEvent: String = "stderr"
    public const val FileOutputEvent: String = "file_output"
    public const val ReconnectEvent: String = "reconnect"
    public const val ExitEvent: String = "exit"

    /** Validates a constructed request without serializing it. Command-specific checks follow at dispatch. */
    public fun validateRequest(request: CliRequest) {
        require(request.inputFiles.size <= MaxInputFiles) { "Too many CLI input files (max $MaxInputFiles)." }
        request.stdin?.let {
            require(it.length <= MaxStdinBytes && utf8ByteCount(it) <= MaxStdinBytes) {
                "CLI stdin exceeds $MaxStdinBytes UTF-8 bytes."
            }
        }

        var remaining = MaxInputFilesBase64Bytes
        for (file in request.inputFiles) {
            require(file.dataBase64.length <= remaining) {
                "CLI input files exceed $MaxInputFilesBase64Bytes Base64 bytes in total."
            }
            requireCanonicalBase64(file.dataBase64)
            remaining -= file.dataBase64.length
        }
    }

    /** Encodes a validated request as UTF-8 for HTTP. */
    public fun encodeRequest(request: CliRequest): ByteArray {
        validateRequest(request)
        val bytes = Json.encodeToString(CliRequest.serializer(), request).encodeToByteArray(throwOnInvalidSequence = true)
        require(bytes.size <= MaxRequestBytes) { "CLI request exceeds $MaxRequestBytes wire bytes." }
        return bytes
    }

    /** HTTP adapters must also cap the body at [MaxRequestBytes] while reading it. */
    public fun decodeRequest(bytes: ByteArray): CliRequest {
        require(bytes.size <= MaxRequestBytes) { "CLI request exceeds $MaxRequestBytes wire bytes." }
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        return Json.decodeFromString(CliRequest.serializer(), text).also(::validateRequest)
    }

    /** Writes one complete SSE event. Each `data:` value is a compact JSON variant payload. */
    public fun encodeSseFrame(frame: CliStreamFrame): String {
        val (event, data) = when (frame) {
            is CliStreamFrame.Stdout -> StdoutEvent to Json.encodeToString(CliStreamFrame.Stdout.serializer(), frame)
            is CliStreamFrame.Stderr -> StderrEvent to Json.encodeToString(CliStreamFrame.Stderr.serializer(), frame)
            is CliStreamFrame.FileOutput -> FileOutputEvent to Json.encodeToString(CliStreamFrame.FileOutput.serializer(), frame)
            is CliStreamFrame.Reconnect -> ReconnectEvent to Json.encodeToString(CliStreamFrame.Reconnect.serializer(), frame)
            is CliStreamFrame.Exit -> ExitEvent to Json.encodeToString(CliStreamFrame.Exit.serializer(), frame)
        }
        return "event: $event\ndata: $data\n\n"
    }

    /** Decodes the event name and data from one complete SSE event, not an arbitrary network chunk. */
    public fun decodeSseEvent(event: String, data: String): CliStreamFrame = when (event) {
        StdoutEvent -> Json.decodeFromString(CliStreamFrame.Stdout.serializer(), data)
        StderrEvent -> Json.decodeFromString(CliStreamFrame.Stderr.serializer(), data)
        FileOutputEvent -> Json.decodeFromString(CliStreamFrame.FileOutput.serializer(), data)
        ReconnectEvent -> Json.decodeFromString(CliStreamFrame.Reconnect.serializer(), data)
        ExitEvent -> Json.decodeFromString(CliStreamFrame.Exit.serializer(), data)
        else -> throw SerializationException("Unknown CLI SSE event.")
    }

    private fun utf8ByteCount(text: String): Int = text.encodeToByteArray(throwOnInvalidSequence = true).size
}

/**
 * [args] are argv without the executable name; empty argv requests help. [tty] means the client
 * has a terminal; it does not request a server PTY. Trace context is carried only by the headers.
 *
 * [inputFiles] are only for `kodex image`, one entry per `-i` path argument in argument order.
 * The server rejects missing or extra attachments and must never open an argv path on its host.
 */
@Serializable
public data class CliRequest(
    public val args: List<String>,
    public val tty: Boolean,
    public val stdin: String? = null,
    @SerialName("input_files") public val inputFiles: List<CliInputFile> = emptyList(),
)

/** Uploaded bytes as standard, padded Base64. No filesystem path is carried in this object. */
@Serializable
public data class CliInputFile(
    @SerialName("data_base64") public val dataBase64: String,
)

/**
 * Stream frames for `event await`, `terminal read --follow`, `ask create --wait`, and OAuth
 * `provider login` / `mcp add`. Image commands also use SSE when returning files.
 *
 * A segment ends with either [Reconnect] or [Exit]. EOF without either is an interruption,
 * not success; only [Exit] supplies a business exit code. Never replay the original argv on EOF.
 */
@Serializable
public sealed interface CliStreamFrame {
    /** Incremental UTF-8 text, not necessarily a complete line. */
    @Serializable
    @SerialName(CliWireProtocol.StdoutEvent)
    public data class Stdout(public val text: String) : CliStreamFrame

    /** Incremental UTF-8 text, not necessarily a complete line. */
    @Serializable
    @SerialName(CliWireProtocol.StderrEvent)
    public data class Stderr(public val text: String) : CliStreamFrame

    /** The client chooses a safe local destination, then prints the resulting local path to stdout. */
    @Serializable
    @SerialName(CliWireProtocol.FileOutputEvent)
    public data class FileOutput(
        @SerialName("suggested_file_name") public val suggestedFileName: String,
        @SerialName("media_type") public val mediaType: String,
        @SerialName("data_base64") public val dataBase64: String,
    ) : CliStreamFrame {
        init {
            require(dataBase64.length <= CliWireProtocol.MaxFileOutputBase64Bytes) {
                "CLI file output exceeds ${CliWireProtocol.MaxFileOutputBase64Bytes} Base64 bytes."
            }
            requireCanonicalBase64(dataBase64)
        }
    }

    /**
     * On a connection time limit or graceful shutdown, the server may end the segment with
     * explicit [resumeArgs] for the same operation: the original select group, next terminal
     * byte offset, existing ask IDs, or existing OAuth attempt. Reuse only those args, never
     * the original argv, stdin, or files. [remainingMs] is the remaining wait budget, or `null`
     * if no budget applies; reconnecting must not restart the original timeout.
     */
    @Serializable
    @SerialName(CliWireProtocol.ReconnectEvent)
    public data class Reconnect(
        @SerialName("resume_args") public val resumeArgs: List<String>,
        @SerialName("remaining_ms") public val remainingMs: Long?,
    ) : CliStreamFrame {
        init {
            require(resumeArgs.isNotEmpty()) { "CLI reconnect requires server-issued resume args." }
            require(remainingMs == null || remainingMs >= 0) { "CLI reconnect budget must not be negative." }
        }
    }

    /** The only authoritative business exit code for a stream. */
    @Serializable
    @SerialName(CliWireProtocol.ExitEvent)
    public data class Exit(public val code: Int) : CliStreamFrame
}

/** Route policy for already-authenticated callers, not a client assertion of identity. */
public enum class CliAuthPrincipal(public val policy: CliAuthPolicy) {
    OperatorBearer(CliAuthPolicy.UseControlledHeaders),
    AgentCli(CliAuthPolicy.OverrideWithVerifiedIdentityHost),
    OperatorCookie(CliAuthPolicy.Forbidden),
    EnvironmentAgent(CliAuthPolicy.Forbidden),
}

public enum class CliAuthPolicy(public val rejectionStatus: Int?) {
    UseControlledHeaders(null),

    /**
     * Require verified `identity.host` and replace both agentId and invocationId with its
     * values. Never fall back to a request-supplied value or elevate to operator privileges;
     * command-level caller and target restrictions still apply.
     */
    OverrideWithVerifiedIdentityHost(null),
    Forbidden(403),
}

private fun requireCanonicalBase64(text: String) {
    if (text.isEmpty()) return
    require(text.length % 4 == 0) { "CLI file bytes must use padded Base64." }
    val padding = when {
        text.endsWith("==") -> 2
        text.endsWith("=") -> 1
        else -> 0
    }
    val end = text.length - padding
    var last = 0
    for (i in 0 until end) {
        last = when (val ch = text[i]) {
            in 'A'..'Z' -> ch - 'A'
            in 'a'..'z' -> ch - 'a' + 26
            in '0'..'9' -> ch - '0' + 52
            '+' -> 62
            '/' -> 63
            else -> throw IllegalArgumentException("CLI file bytes contain invalid Base64.")
        }
    }
    // A tail of 1 or 2 source bytes leaves 4 or 2 unused low bits, respectively.
    val unusedBitMask = when (padding) {
        2 -> 0x0f
        1 -> 0x03
        else -> 0
    }
    require(last and unusedBitMask == 0) { "CLI file bytes contain non-canonical Base64 padding." }
}
