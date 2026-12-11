package io.github.stream29.kodex.tool.unifiedexec

import io.github.stream29.kodex.tool.intentname.isValidIntentName
import io.github.stream29.kodex.utils.shellclient.Shell
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Default approximate output-token budget for each returned chunk. */
public const val UnifiedExecDefaultMaxOutputTokens: Long = 10_000L

/**
 * Arguments accepted by the `exec_command` function tool. Commands run in a
 * pseudoterminal; terminal allocation is not a caller-selectable option.
 *
 * @property command Nonblank command text to execute in the selected shell.
 * @property name Required nonblank, single-line intent shown to the user.
 * C0/C1 control characters and Unicode line separators are invalid.
 * @property workdir Nullable because a command normally uses the session
 * working directory; `null` or an empty path uses that directory, while a
 * relative path resolves against it.
 * @property shell Nullable because the host selects its current configured
 * shell when no shell is given; `null` uses that shell at process start.
 * @property yieldTimeMillis Required wait the caller chose for this command
 * before returning available output; the call returns earlier when the
 * command exits, and the host may clamp the value to supported limits.
 * Negative values are invalid.
 * @property maxOutputTokens Approximate token budget for the returned output;
 * negative values are invalid and the byte ceiling still applies.
 */
@Serializable
public data class ExecCommandArguments(
    @SerialName("cmd")
    public val command: String,
    public val name: String,
    public val workdir: String? = null,
    public val shell: Shell? = null,
    @SerialName("yield_time_ms")
    public val yieldTimeMillis: Long,
    @SerialName("max_output_tokens")
    public val maxOutputTokens: Long = UnifiedExecDefaultMaxOutputTokens,
) {
    init {
        require(name.isValidIntentName()) { "`name` must be nonblank, single-line text." }
    }
}

/**
 * Historical arguments recorded by legacy `write_stdin` tool commits.
 *
 * Retained as a serializable DTO for deserializing and rendering existing session history.
 */
@Serializable
public data class WriteStdinArguments(
    @SerialName("session_id")
    public val sessionId: Int,
    public val chars: String = "",
    @SerialName("yield_time_ms")
    public val yieldTimeMillis: Long,
    @SerialName("max_output_tokens")
    public val maxOutputTokens: Long = UnifiedExecDefaultMaxOutputTokens,
)

/** Starts a PTY; [timeout] is the wait budget in seconds, with zero meaning no wait. */
@Serializable
public data class SpawnTerminalArguments(
    public val cmd: String,
    public val name: String,
    public val timeout: Long,
    @SerialName("notify_on_exit")
    public val notifyOnExit: Boolean = true,
    public val workdir: String? = null,
    public val shell: Shell? = null,
    @SerialName("max_output_tokens")
    public val maxOutputTokens: Long = UnifiedExecDefaultMaxOutputTokens,
) {
    init {
        require(cmd.isNotBlank()) { "`cmd` must not be blank." }
        require(name.isValidIntentName()) { "`name` must be nonblank, single-line text." }
        require(timeout >= 0) { "`timeout` must be nonnegative." }
        require(maxOutputTokens > 0) { "`max_output_tokens` must be positive." }
    }
}

/** Parses a new model call without coercing quoted numbers or booleans or accepting unknown fields. */
public fun decodeSpawnTerminalArguments(input: String): SpawnTerminalArguments {
    val fields = Json.parseToJsonElement(input) as? JsonObject
        ?: throw IllegalArgumentException("spawn_terminal requires an arguments object.")
    require(fields["timeout"].isJsonLong()) {
        "`timeout` must be a nonnegative JSON integer in seconds."
    }
    require(fields["notify_on_exit"]?.let {
        it is JsonPrimitive && !it.isString && (it.content == "true" || it.content == "false")
    } != false) {
        "`notify_on_exit` must be a JSON boolean."
    }
    require(fields["max_output_tokens"]?.isJsonLong() != false) {
        "`max_output_tokens` must be a positive JSON integer."
    }
    // Unlike the historical DTOs, the new model projection must reject non-string JSON values.
    for (name in listOf("cmd", "name", "workdir", "shell")) {
        val value = fields[name]
        val optional = name == "workdir" || name == "shell"
        require((optional && (value == null || value == JsonNull)) || (value is JsonPrimitive && value.isString)) {
            "`$name` must be a JSON string."
        }
    }
    return Json.decodeFromJsonElement(SpawnTerminalArguments.serializer(), fields)
}

private val JsonIntegerPattern = Regex("-?(0|[1-9][0-9]*)")

private fun JsonElement?.isJsonLong(): Boolean =
    this is JsonPrimitive && !isString && JsonIntegerPattern.matches(content) && content.toLongOrNull() != null

@Serializable
public enum class TerminalExecutionStatus {
    @SerialName("running") Running,
    @SerialName("exited") Exited,
    @SerialName("disconnected") Disconnected,
}

/** A registered terminal and its immediate result, or `null` when the caller should await it. */
public data class SpawnTerminalStart(
    public val terminalId: EnvironmentTerminalRef,
    public val immediateResult: UnifiedExecOutput?,
)

/**
 * JSON result returned by `spawn_terminal` or `exec_command` (also recorded in historical `write_stdin` commits).
 *
 * @property exitCode Observed process exit code, if known.
 * @property terminalId Address of the spawned terminal. Legacy results may omit it after exit.
 * @property chunkId Identifier of this output chunk, not a process/session ID.
 * @property wallTimeSeconds Elapsed time since the operation started.
 * @property originalTokenCount Approximate token count before truncation for
 * this chunk, not a cumulative total for the process.
 * @property output Collected text, possibly shortened with a truncation marker
 * while [originalTokenCount] still describes the pre-truncation text.
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
public data class UnifiedExecOutput(
    @SerialName("chunk_id")
    public val chunkId: String,
    @SerialName("wall_time_seconds")
    public val wallTimeSeconds: Double,
    @SerialName("exit_code")
    public val exitCode: Int? = null,
    @SerialName("original_token_count")
    public val originalTokenCount: Long,
    public val output: String,
    @SerialName("terminal_id")
    public val terminalId: EnvironmentTerminalRef? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val status: TerminalExecutionStatus? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("timed_out")
    public val timedOut: Boolean = false,
)

/** Invalid request, unavailable session, or local process failure reported by unified exec. */
public open class UnifiedExecToolException(
    message: String,
    cause: Throwable?,
) : IllegalArgumentException(message, cause) {
    public constructor(message: String) : this(message, null)
}

/** Normal input closure proved by the process owner (not arbitrary I/O failure). */
public class ShellStdinClosed(message: String, cause: Throwable?) : UnifiedExecToolException(message, cause) {
    public constructor(message: String) : this(message, null)
}
