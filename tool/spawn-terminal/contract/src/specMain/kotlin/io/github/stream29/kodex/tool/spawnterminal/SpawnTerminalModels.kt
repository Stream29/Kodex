package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.rpc.models.TerminalOutputIssue
import io.github.stream29.kodex.tool.intentname.isValidIntentName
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
import kotlinx.serialization.json.jsonObject

/** Starts a PTY; [timeout] is the wait budget in seconds, with zero meaning no wait. */
@Serializable
public data class SpawnTerminalArguments(
    public val cmd: String,
    public val name: String,
    public val timeout: Long,
    @SerialName("notify_on_exit")
    public val notifyOnExit: Boolean = true,
    public val workdir: String? = null,
    public val shell: String? = null,
    @SerialName("max_output_tokens")
    public val maxOutputTokens: Long = SpawnTerminalDefaultMaxOutputTokens,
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
    require(fields["notify_on_exit"]?.isJsonBoolean() != false) {
        "`notify_on_exit` must be a JSON boolean."
    }
    require(fields["max_output_tokens"]?.isJsonLong() != false) {
        "`max_output_tokens` must be a positive JSON integer."
    }
    // Model ingress must reject non-string JSON values.
    for (name in listOf("cmd", "name")) {
        requireSpawnString(fields, name)
    }
    for (name in listOf("workdir", "shell")) {
        optionalSpawnString(fields, name)
    }
    return Json.decodeFromJsonElement(SpawnTerminalArguments.serializer(), fields)
}

private val SpawnScriptArgumentKeys: Set<String> = setOf(
    "script",
    "name",
    "timeout",
    "notify_on_exit",
    "workdir",
    "interpreter",
    "max_output_tokens",
)

/**
 * Parses a new `spawn_script` model call into [SpawnTerminalArguments] without coercing
 * quoted numbers or booleans, accepting unknown or legacy (`cmd`/`shell`) keys, or mixing key sets.
 */
public fun decodeSpawnScriptArguments(input: String): SpawnTerminalArguments {
    val fields = Json.parseToJsonElement(input) as? JsonObject
        ?: throw IllegalArgumentException("spawn_script requires an arguments object.")
    val unexpectedKeys = fields.keys - SpawnScriptArgumentKeys
    require(unexpectedKeys.isEmpty()) {
        "spawn_script accepts only `script`, `name`, `timeout`, `notify_on_exit`, `workdir`, `interpreter`, and `max_output_tokens`."
    }
    val timeout = parseSpawnLong(fields["timeout"], "`timeout` must be a nonnegative JSON integer in seconds.")
    val notifyOnExit = fields["notify_on_exit"]?.let(::parseSpawnBoolean) ?: true
    val maxOutputTokens = if ("max_output_tokens" in fields) {
        parseSpawnLong(fields["max_output_tokens"], "`max_output_tokens` must be a positive JSON integer.")
    } else {
        SpawnTerminalDefaultMaxOutputTokens
    }
    val script = requireSpawnString(fields, "script")
    val name = requireSpawnString(fields, "name")
    val workdir = optionalSpawnString(fields, "workdir")
    val interpreter = optionalSpawnString(fields, "interpreter")
    require(script.isNotBlank()) { "`script` must not be blank." }
    return SpawnTerminalArguments(
        cmd = script,
        name = name,
        timeout = timeout,
        notifyOnExit = notifyOnExit,
        workdir = workdir,
        shell = interpreter,
        maxOutputTokens = maxOutputTokens,
    )
}

/** Encodes [arguments] as JSON using the model-facing `spawn_script` keys (`script`, `interpreter`). */
public fun encodeSpawnScriptArguments(arguments: SpawnTerminalArguments): String {
    val stored = Json.encodeToJsonElement(SpawnTerminalArguments.serializer(), arguments).jsonObject
    val model = JsonObject(
        stored.entries.associate { (key, value) ->
            val modelKey = when (key) {
                "cmd" -> "script"
                "shell" -> "interpreter"
                else -> key
            }
            modelKey to value
        },
    )
    return Json.encodeToString(JsonObject.serializer(), model)
}

private val JsonIntegerPattern = Regex("-?(0|[1-9][0-9]*)")

private fun JsonElement?.isJsonLong(): Boolean =
    this is JsonPrimitive && !isString && JsonIntegerPattern.matches(content) && content.toLongOrNull() != null

private fun JsonElement?.isJsonBoolean(): Boolean =
    this is JsonPrimitive && !isString && (content == "true" || content == "false")

private fun parseSpawnLong(element: JsonElement?, message: String): Long {
    require(element.isJsonLong()) { message }
    return (element as JsonPrimitive).content.toLong()
}

private fun parseSpawnBoolean(element: JsonElement): Boolean {
    require(element.isJsonBoolean()) { "`notify_on_exit` must be a JSON boolean." }
    return (element as JsonPrimitive).content == "true"
}

private fun requireSpawnString(fields: JsonObject, name: String): String {
    val value = fields[name]
    require(value is JsonPrimitive && value.isString) { "`$name` must be a JSON string." }
    return value.content
}

private fun optionalSpawnString(fields: JsonObject, name: String): String? {
    val value = fields[name]
    if (value == null || value == JsonNull) return null
    require(value is JsonPrimitive && value.isString) { "`$name` must be a JSON string." }
    return value.content
}

@Serializable
public enum class TerminalExecutionStatus {
    @SerialName("running") Running,
    @SerialName("exited") Exited,
    @SerialName("killed") Killed,
    @SerialName("disconnected") Disconnected,
}

/** A registered terminal and its immediate result, or `null` when the caller should await it. */
public data class SpawnTerminalStart(
    public val terminalId: ScriptRunRef,
    public val immediateResult: SpawnTerminalOutput?,
)

/**
 * JSON result returned by `spawn_terminal`.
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
public data class SpawnTerminalOutput(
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
    public val terminalId: ScriptRunRef? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val status: TerminalExecutionStatus? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("timed_out")
    public val timedOut: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val shell: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("exited_event_id")
    public val exitedEventId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("output_issue")
    public val outputIssue: TerminalOutputIssue? = null,
)

/** Invalid request, unavailable session, or local process failure reported by spawn terminal. */
public open class SpawnTerminalToolException(
    message: String,
    cause: Throwable?,
) : IllegalArgumentException(message, cause) {
    public constructor(message: String) : this(message, null)
}

/** Normal input closure proved by the process owner (not arbitrary I/O failure). */
public class ShellStdinClosed(message: String, cause: Throwable?) : SpawnTerminalToolException(message, cause) {
    public constructor(message: String) : this(message, null)
}
