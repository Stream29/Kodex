package io.github.stream29.kodex.backend.http

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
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

    // The body cap allows JSON escaping of every byte in a maximal stdin payload.
    public const val MaxRequestBytes: Int = 8 * 1024 * 1024
    public const val MaxStdinBytes: Int = 1024 * 1024

    public const val StdoutEvent: String = "stdout"
    public const val StderrEvent: String = "stderr"
    public const val CursorEvent: String = "cursor"
    public const val TerminalResultEvent: String = "terminal_result"
    public const val TerminalOutputEvent: String = "terminal_output"
    public const val ExitEvent: String = "exit"

    /** Validates a constructed request without serializing it. Command-specific checks follow at dispatch. */
    public fun validateRequest(request: CliInvocation) {
        (request as? CliInvocation.Command)?.stdin?.let {
            require(it.length <= MaxStdinBytes && utf8ByteCount(it) <= MaxStdinBytes) {
                "CLI stdin exceeds $MaxStdinBytes UTF-8 bytes."
            }
        }
    }

    /** Encodes a validated request as UTF-8 for HTTP. */
    public fun encodeRequest(request: CliInvocation): ByteArray {
        validateRequest(request)
        val bytes = Json.encodeToString(CliInvocation.serializer(), request).encodeToByteArray(throwOnInvalidSequence = true)
        require(bytes.size <= MaxRequestBytes) { "CLI request exceeds $MaxRequestBytes wire bytes." }
        return bytes
    }

    /** HTTP adapters must also cap the body at [MaxRequestBytes] while reading it. */
    public fun decodeRequest(bytes: ByteArray): CliInvocation {
        require(bytes.size <= MaxRequestBytes) { "CLI request exceeds $MaxRequestBytes wire bytes." }
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        return Json.decodeFromString(CliInvocation.serializer(), text).also(::validateRequest)
    }

    public fun encodeDynamicCommands(commands: List<CliDynamicCommand>): String =
        Json.encodeToString(ListSerializer(CliDynamicCommand.serializer()), commands)

    public fun decodeDynamicCommands(text: String): List<CliDynamicCommand> =
        Json.decodeFromString(ListSerializer(CliDynamicCommand.serializer()), text)

    /** Writes one complete SSE event. Each `data:` value is a compact JSON variant payload. */
    public fun encodeSseFrame(frame: CliStreamFrame): String {
        val (event, data) = when (frame) {
            is CliStreamFrame.Stdout -> StdoutEvent to Json.encodeToString(CliStreamFrame.Stdout.serializer(), frame)
            is CliStreamFrame.Stderr -> StderrEvent to Json.encodeToString(CliStreamFrame.Stderr.serializer(), frame)
            is CliStreamFrame.Cursor -> CursorEvent to Json.encodeToString(CliStreamFrame.Cursor.serializer(), frame)
            is CliStreamFrame.TerminalResult -> TerminalResultEvent to Json.encodeToString(CliStreamFrame.TerminalResult.serializer(), frame)
            is CliStreamFrame.TerminalOutput -> TerminalOutputEvent to Json.encodeToString(CliStreamFrame.TerminalOutput.serializer(), frame)
            is CliStreamFrame.Exit -> ExitEvent to Json.encodeToString(CliStreamFrame.Exit.serializer(), frame)
        }
        return "event: $event\ndata: $data\n\n"
    }

    /** Decodes the event name and data from one complete SSE event, not an arbitrary network chunk. */
    public fun decodeSseEvent(event: String, data: String): CliStreamFrame = when (event) {
        StdoutEvent -> Json.decodeFromString(CliStreamFrame.Stdout.serializer(), data)
        StderrEvent -> Json.decodeFromString(CliStreamFrame.Stderr.serializer(), data)
        CursorEvent -> Json.decodeFromString(CliStreamFrame.Cursor.serializer(), data)
        TerminalResultEvent -> Json.decodeFromString(CliStreamFrame.TerminalResult.serializer(), data)
        TerminalOutputEvent -> Json.decodeFromString(CliStreamFrame.TerminalOutput.serializer(), data)
        ExitEvent -> Json.decodeFromString(CliStreamFrame.Exit.serializer(), data)
        else -> throw SerializationException("Unknown CLI SSE event.")
    }

    private fun utf8ByteCount(text: String): Int = text.encodeToByteArray(throwOnInvalidSequence = true).size
}

@Serializable
public sealed interface CliInvocation {
    /** [args] excludes the executable name and transport credentials. [tty] does not request a PTY. */
    @Serializable
    @SerialName("command")
    public data class Command(
        public val args: List<String>,
        public val tty: Boolean,
        public val stdin: String? = null,
    ) : CliInvocation {
        override fun toString(): String = "CliInvocation.Command(tty=$tty, argc=${args.size}, hasStdin=${stdin != null})"
    }

    /** Resume an existing operation; authenticate and authorize this request independently. */
    @Serializable
    @SerialName("resume")
    public data class Resume(public val cursor: CliResumeCursor) : CliInvocation

    @Serializable
    @SerialName("discover_dynamic_commands")
    public data object DiscoverDynamicCommands : CliInvocation
}

/** Server-issued continuation data, not argv and not an authorization credential. */
@Serializable
public sealed interface CliResumeCursor {
    @Serializable
    @SerialName("terminal_follow")
    public data class TerminalFollow(
        @SerialName("terminal_id") public val terminalId: String,
        public val offset: ULong,
    ) : CliResumeCursor

    /** Identifies an existing event or Ask wait. Reattaching does not change its version. */
    @Serializable
    @SerialName("event_await")
    public data class EventAwait(
        @SerialName("await_id") public val awaitId: Long,
        @SerialName("attach_version") public val attachVersion: Long,
    ) : CliResumeCursor {
        init {
            require(awaitId > 0L) { "EventAwait cursor await_id must be positive." }
            require(attachVersion >= 0L) { "EventAwait cursor attach_version must be non-negative." }
        }
    }

    @Serializable
    @SerialName("oauth_attempt")
    public data class OAuthAttempt(
        @SerialName("attempt_ref") public val attemptRef: String,
        public val target: CliOAuthResumeTarget,
    ) : CliResumeCursor
}

/** The original OAuth operation, used to validate the attempt binding and project its result. */
@Serializable
public sealed interface CliOAuthResumeTarget {
    @Serializable
    @SerialName("provider_login")
    public data class ProviderLogin(
        @SerialName("relogin_provider_id") public val reloginProviderId: String? = null,
    ) : CliOAuthResumeTarget

    @Serializable
    @SerialName("mcp_login")
    public data class McpLogin(@SerialName("server_name") public val serverName: String) : CliOAuthResumeTarget

    @Serializable
    @SerialName("mcp_add")
    public data class McpAdd(@SerialName("server_name") public val serverName: String) : CliOAuthResumeTarget
}

/** Entry in the text response to [CliInvocation.DiscoverDynamicCommands]. */
@Serializable
public data class CliDynamicCommand(
    public val name: String,
    public val summary: String,
)

/**
 * Stream frames for `event await`, `terminal read --follow`, `ask create --wait`, `ask wait`, and OAuth
 * `provider login` / `mcp add` / `mcp login`.
 *
 * Only [TerminalResult] or [Exit] ends a stream. On interruption resume from the last complete
 * [Cursor] or [TerminalOutput], never from the original argv or stdin.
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

    /** Nonterminal checkpoint for [CliInvocation.Resume]. */
    @Serializable
    @SerialName(CliWireProtocol.CursorEvent)
    public data class Cursor(
        public val cursor: CliResumeCursor,
        /** A one-time challenge travels with the first checkpoint, never in the Resume request. */
        public val stderr: String = "",
    ) : CliStreamFrame

    /** A single receipt: no part of the result is published until the whole event arrives. */
    @Serializable
    @SerialName(CliWireProtocol.TerminalResultEvent)
    public data class TerminalResult(
        public val stdout: String,
        public val stderr: String,
        @SerialName("exit_code") public val exitCode: Int,
    ) : CliStreamFrame

    /** Follow output and its logical byte offset, independent of rendered text length. */
    @Serializable
    @SerialName(CliWireProtocol.TerminalOutputEvent)
    public data class TerminalOutput(
        public val text: String,
        @SerialName("next_offset") public val nextOffset: ULong,
    ) : CliStreamFrame

    /** Completes a stream without additional output. */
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
