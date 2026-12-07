@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ParameterHolder
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.check
import com.github.ajalt.clikt.parameters.arguments.convert
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.groups.MutuallyExclusiveOptions
import com.github.ajalt.clikt.parameters.groups.default
import com.github.ajalt.clikt.parameters.groups.mutuallyExclusiveOptions
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.groups.required
import com.github.ajalt.clikt.parameters.groups.single
import com.github.ajalt.clikt.parameters.options.check
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.options.switch
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import com.github.ajalt.clikt.parameters.types.uint
import com.github.ajalt.clikt.parameters.types.ulong
import io.github.stream29.kodex.acp.contract.AcpProvider
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.isAcpSubmitCommandId
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchQuery
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import kotlin.time.Instant
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject

/** Source of a structured JSON payload passed inline via option or streamed via `--stdin`. */
public sealed interface CliPayloadInput<out T> {
    public data class Inline<out T>(public val value: T) : CliPayloadInput<T>
    public data object Stdin : CliPayloadInput<Nothing>
}

/** Validated trigger specification for `kodex schedule create` and `update`. */
public sealed interface CliScheduleTrigger {
    public data class DelaySeconds(public val seconds: Long) : CliScheduleTrigger {
        init {
            require(seconds > 0L) { "Schedule delay seconds must be positive: $seconds" }
        }
    }

    public data class At(public val triggerAt: Instant) : CliScheduleTrigger

    public data class Cron(public val expression: String) : CliScheduleTrigger {
        init {
            require(expression.trim().split(Regex("\\s+")).size == 5) {
                "Cron expression must contain 5 space-separated fields (minute hour day-of-month month day-of-week)."
            }
        }
    }
}

private fun <T : Any> ParameterHolder.jsonPayloadOptions(
    serializer: KSerializer<T>,
    jsonHelp: String,
): MutuallyExclusiveOptions<CliPayloadInput<T>, CliPayloadInput<T>?> =
    jsonPayloadOptions(jsonHelp) { CliToolJson.decodeFromString(serializer, it) }

private fun <T : Any> ParameterHolder.jsonPayloadOptions(
    jsonHelp: String,
    decode: (String) -> T,
): MutuallyExclusiveOptions<CliPayloadInput<T>, CliPayloadInput<T>?> = mutuallyExclusiveOptions(
    option("--json", metavar = "JSON", help = jsonHelp)
        .convert { CliPayloadInput.Inline(decode(it)) },
    option(help = "Read JSON payload from standard input.")
        .switch("--stdin" to CliPayloadInput.Stdin),
).single()

private fun KodexToolLeafCommand.terminalRefArgument(help: String = "Opaque environment terminal reference.") =
    argument("terminal-id", help = help).convert { raw ->
        runCatching { EnvironmentTerminalRef(raw) }
            .getOrElse { fail("Invalid terminal-id '$raw': expected 128-bit base64url reference.") }
    }

public class TerminalCommand : KodexGroupCommand(
    "terminal",
    "Spawn, inspect, follow, write to, or terminate environment shell sessions.",
    TerminalSpawnCommand(),
    TerminalListCommand(),
    TerminalDetailsCommand(),
    TerminalReadCommand(),
    TerminalWriteCommand(),
    TerminalKillCommand(),
    isToolGroup = true,
)

public class TerminalSpawnCommand : KodexToolLeafCommand(
    "spawn",
    "Execute a shell command on an environment and keep long-running commands alive as a tracked terminal.",
) {
    public val environmentName: String? by option("--env", "-e", metavar = "ENV", help = "Target environment name or ID (optional when bound to an Agent or only one environment is online).")
    public val cwd: String by option("--cwd", metavar = "DIR", help = "Working directory on the target environment (defaults to '~').").default("~")
    public val yieldTimeMs: Long by option("--yield-ms", metavar = "MS", help = "Milliseconds to wait for initial output before returning (default 10000).").long().default(10_000L).check("yield-ms must be non-negative.") { it >= 0L }
    public val maxOutputTokens: UInt? by option("--max-output-tokens", metavar = "TOKENS", help = "Optional output token cap for initial yield response.").uint()
    public val shell: String? by option("--shell", metavar = "SHELL", help = "Optional shell executable override on the target environment.")
    public val noTty: Boolean by option("--no-tty", help = "Disable PTY allocation and run with piped stdio.").flag()
    public val noLogin: Boolean by option("--no-login", help = "Disable login shell initialization.").flag()
    public val ttlSeconds: Long? by option("--ttl", metavar = "SECONDS", help = "Optional maximum runtime lease in seconds before automatic termination.").long().check("ttl must be positive.") { it > 0L }
    public val command: String by argument("command", help = "Shell command string to execute.")
}

public class TerminalListCommand : KodexToolLeafCommand(
    "list",
    "List active and recently retained environment terminals.",
) {
    public val environmentName: String? by option("--env", "-e", metavar = "ENV", help = "Filter environment terminals by environment name or ID.")
}

public class TerminalDetailsCommand : KodexToolLeafCommand(
    "details",
    "Inspect metadata and lifecycle state for one environment terminal.",
) {
    public val ref: EnvironmentTerminalRef by terminalRefArgument()
}

public class TerminalReadCommand : KodexToolLeafCommand(
    "read",
    "Non-destructively read or follow buffered output from an environment terminal.",
) {
    public val ref: EnvironmentTerminalRef by terminalRefArgument()
    public val offset: ULong by option("--offset", metavar = "BYTES", help = "Zero-based byte offset.").ulong().default(0uL)
    public val limit: UInt by option("--limit", metavar = "BYTES", help = "Maximum bytes to return.").uint().default(UInt.MAX_VALUE)
    public val follow: Boolean by option("--follow", "-f", help = "Stream incremental UTF-8 chunks via SSE until the terminal exits or disconnects.").flag()
}

public class TerminalWriteCommand : KodexToolLeafCommand(
    "write",
    "Write UTF-8 text or stdin bytes to a running environment terminal.",
) {
    public val ref: EnvironmentTerminalRef by terminalRefArgument()
    public val chars: String? by argument("chars", help = "UTF-8 text to write (omit with --stdin or --eof).").optional()
    public val useStdin: Boolean by option("--stdin", help = "Read input bytes from standard input.").flag()
    public val closeInput: Boolean by option("--eof", help = "Close process stdin after writing.").flag()
    public val yieldTimeMs: Long by option("--yield-ms", metavar = "MS", help = "Milliseconds to wait for post-write output (default 250).").long().default(250L).check("yield-ms must be non-negative.") { it >= 0L }
    public val maxOutputTokens: UInt? by option("--max-output-tokens", metavar = "TOKENS", help = "Optional output token cap for write response.").uint()

    override fun validate() {
        if (chars != null && useStdin) throw UsageError("Cannot combine positional chars with --stdin.", paramName = "--stdin")
        if (chars == null && !useStdin && !closeInput) throw UsageError("Provide positional chars, --stdin, or --eof.")
    }
}

public class TerminalKillCommand : KodexToolLeafCommand(
    "kill",
    "Request termination of a background environment terminal.",
) {
    public val ref: EnvironmentTerminalRef by terminalRefArgument()
}

public class EventCommand : KodexGroupCommand(
    "event",
    "Wait for events across terminals, ACP sessions, Agents, and user questions.",
    EventAwaitCommand(),
    isToolGroup = true,
)

internal fun decodeCliAwaitEvents(input: String): AwaitEventsRequest =
    BusinessJson.decode(AwaitEventsRequest.serializer(), input)

public class EventAwaitCommand : KodexToolLeafCommand(
    "await",
    "Wait until any listed event is satisfied or the optional timeout expires.",
) {
    public val arguments: CliPayloadInput<AwaitEventsRequest> by jsonPayloadOptions(
        "JSON object with a nonempty events array. See examples below.",
        ::decodeCliAwaitEvents,
    ).required()

    override fun helpEpilog(context: Context): String = """
        Each event has a type and the following fields:
          terminal_exited: terminal_id (opaque 128-bit base64url string)
          acp_session_stopped: acp_session_id, optional expected_turn_id
          agent_stopped: agent_id, optional expected_cache_nonce (require an advanced cache epoch)
          ask_user_answered: agent_id, ask_id
          timeout: duration_ms (positive JSON integer); the shortest timeout wins
        IDs other than terminal_id and expected_turn_id are JSON integers. Unknown fields are rejected.
        Omit timeout to wait without a deadline. The command prints one JSON result, including on timeout.

        Example:
          kodex event await --json '{"events":[{"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"},{"type":"timeout","duration_ms":300000}]}'
        To read the same JSON from a file:
          kodex event await --stdin < events.json
    """.trimIndent()
}

internal fun ParameterHolder.acpSessionOption(
    name: String = "--session",
    help: String = "Positive ACP session ID (defaults to KODEX_ACP_SESSION_ID).",
) =
    option(name, metavar = "ID", help = help)
        .int().convert { if (it > 0) AcpSessionId(it) else fail("Session ID must be positive.") }

private fun ParameterHolder.acpProviderOption() =
    option("--provider", metavar = "PROVIDER", help = "ACP provider (currently agy).")
        .convert { AcpProvider.fromWireNameOrNull(it) ?: fail("Unknown ACP provider; expected agy.") }

private fun ParameterHolder.acpClientIdOption(name: String, help: String) =
    option(name, metavar = "ID", help = help).convert {
        if (it.isBlank()) fail("ACP client profile ID must not be blank.")
        it
    }

private fun ParameterHolder.acpCwdOption() =
    option("--cwd", metavar = "DIR", help = "Working directory on the target environment.").convert {
        if (it.isBlank() || '\u0000' in it) fail("Working directory must not be blank or contain NUL bytes.")
        it
    }

private fun ParameterHolder.acpConfigOption(name: String, help: String) =
    option(name, metavar = "KEY=VALUE", help = help).convert {
        val separator = it.indexOf('=')
        if (separator < 1 || it.substring(0, separator).isBlank()) fail("Expected KEY=VALUE with a nonblank key.")
        it.substring(0, separator) to it.substring(separator + 1)
    }

private fun ParameterHolder.acpMessageOptions(help: String) = mutuallyExclusiveOptions(
    option("--message", metavar = "TEXT", help = help).convert {
        if (it.isBlank()) fail("Message must not be blank.")
        CliPayloadInput.Inline(it)
    },
    option(help = "Read raw UTF-8 message text from standard input.").switch("--stdin" to CliPayloadInput.Stdin),
).single()

public class AcpCommand : KodexGroupCommand(
    "acp",
    "Manage ACP client profiles and Kodex-tracked sessions.",
    AcpEnvsCommand(),
    AcpListCommand(),
    AcpSpawnCommand(),
    AcpStatusCommand(),
    AcpReadCommand(),
    AcpSubmitCommand(),
    AcpStopCommand(),
    AcpConfigCommand(),
    AcpRenameCommand(),
    AcpArchiveCommand(),
    AcpDeleteCommand(),
    AcpSqlCommand(),
    AcpClientCommand(),
    isToolGroup = true,
)

public sealed class AcpToolCommand(name: String, summary: String) : KodexToolLeafCommand(name, summary)

public class AcpClientCommand : KodexGroupCommand(
    "client",
    "Manage ACP client profiles.",
    AcpClientListCommand(),
    AcpClientAddCommand(),
    AcpClientProbeCommand(),
    AcpClientDeleteCommand(),
    isToolGroup = true,
)

public class AcpClientListCommand : AcpToolCommand("list", "List ACP client profiles.")

public class AcpClientAddCommand : AcpToolCommand("add", "Create or update an ACP client profile.") {
    public val id: String? by acpClientIdOption("--id", "Client profile ID to update; omit to generate an ID.")
    public val name: String by option("--name", metavar = "NAME", help = "Client profile name.")
        .required().check("Client profile name must not be blank.") { it.isNotBlank() }
    public val environment: String by option("--env", metavar = "ENV", help = "Target environment name or ID.")
        .required().check("Environment name or ID must not be blank.") { it.isNotBlank() }
    public val command: String by option("--command", metavar = "CMD", help = "ACP client executable.")
        .required().check("Command must not be blank or contain NUL bytes.") { it.isNotBlank() && '\u0000' !in it }
    public val args: List<String> by option("--arg", metavar = "ARG", help = "Executable argument (repeatable).")
        .multiple().check("Arguments must not contain NUL bytes.") { args -> args.none { '\u0000' in it } }
    public val defaults: List<Pair<String, String>> by acpConfigOption("--default", "Default config option (repeatable).").multiple()
    public val probe: Boolean by option("--probe", help = "Probe the saved profile and return its discovered config options.").flag()
}

public class AcpClientProbeCommand : AcpToolCommand("probe", "Discover and cache an ACP client profile's config options.") {
    public val id: String by acpClientIdOption("--id", "ACP client profile ID.").required()
    public val cwd: String? by acpCwdOption()
}

public class AcpClientDeleteCommand : AcpToolCommand("delete", "Delete an ACP client profile.") {
    public val id: String by acpClientIdOption("--id", "ACP client profile ID.").required()
}

public sealed class AcpSessionTargetCommand(name: String, summary: String) : AcpToolCommand(name, summary) {
    public val sessionId: AcpSessionId? by acpSessionOption()
}

public class AcpEnvsCommand : AcpToolCommand("envs", "List online environments that support agy ACP.")

public class AcpListCommand : AcpToolCommand("list", "List ACP sessions created through Kodex.") {
    public val environmentName: String? by option("--env", metavar = "NAME", help = "Filter by environment name.")
    public val includeArchived: Boolean by option("--include-archived", help = "Include archived sessions.").flag()
}

public class AcpSpawnCommand : AcpToolCommand("spawn", "Create an ACP session without waiting for its first turn.") {
    public val environmentName: String? by option("--env", metavar = "NAME", help = "Target environment name; must match the profile when --client is used.")
    public val clientConfigId: String? by acpClientIdOption("--client", "Use an ACP client profile and its bound environment.")
    public val cwd: String by acpCwdOption().required()
    public val provider: AcpProvider by acpProviderOption().default(AcpProvider.Agy)
    public val configOverrides: List<Pair<String, String>> by acpConfigOption("--config", "Override an initial config option (repeatable).").multiple()
    public val message: CliPayloadInput<String>? by acpMessageOptions("Initial prompt text.")
}

public class AcpStatusCommand : AcpSessionTargetCommand("status", "Show session state or look up a prompt receipt.") {
    public val commandId: String? by acpSubmitCommandIdOption("Look up a retained prompt receipt without resending.")
}

public class AcpReadCommand : AcpSessionTargetCommand("read", "Read one page of persisted ACP events.") {
    public val afterSeq: Int? by option("--after", metavar = "SEQ", help = "Exclusive lower sequence bound; -1 starts at the first event.")
        .int().check("After sequence must be at least -1.") { it >= -1 }
    public val beforeSeq: Int? by option("--before", metavar = "SEQ", help = "Exclusive upper sequence bound.")
        .int().check("Before sequence must be non-negative.") { it >= 0 }
    public val limit: Int by option("--limit", metavar = "N", help = "Maximum records to request (default 100; server caps pages at 500).")
        .int().default(100).check("Limit must be positive.") { it > 0 }
    public val view: AcpReadView by option("--view", help = "Event detail (default full).")
        .choice("summary" to AcpReadView.Summary, "messages" to AcpReadView.Messages, "full" to AcpReadView.Full)
        .default(AcpReadView.Full)
}

public class AcpSubmitCommand : AcpSessionTargetCommand("submit", "Submit a prompt; stop and replace a running turn when eligible.") {
    public val message: CliPayloadInput<String> by acpMessageOptions("Prompt text.").required()
    public val commandId: String? by acpSubmitCommandIdOption(
        "Set a command ID before sending. Reuse it only to retry the same prompt within the receipt window.",
    )
}

private fun ParameterHolder.acpSubmitCommandIdOption(help: String) =
    option("--command-id", metavar = "ID", help = help)
        .check("Invalid command ID; use 1–128 letters, digits, hyphens, underscores, or dots.", ::isAcpSubmitCommandId)

public class AcpStopCommand : AcpSessionTargetCommand("stop", "Request cancellation of the active turn and clear pending input.")

public class AcpConfigCommand : AcpToolCommand("config", "Set one session option, or list or replace provider defaults.") {
    public val sessionId: AcpSessionId? by acpSessionOption()
    public val defaults: Boolean by option("--defaults", help = "Manage defaults for new sessions instead of a single session.").flag()
    public val provider: AcpProvider? by acpProviderOption()
    public val settings: List<Pair<String, String>> by acpConfigOption(
        "--set", "Set one session option, or supply the replacement defaults (repeatable with --defaults).",
    ).multiple()

    public override fun validate() {
        if (defaults && sessionId != null) throw UsageError("--session and --defaults cannot be used together.")
        if (!defaults && provider != null) throw UsageError("--provider requires --defaults.", paramName = "--provider")
        if (!defaults && settings.size != 1) throw UsageError("Session config requires exactly one --set KEY=VALUE.", paramName = "--set")
    }
}

public class AcpRenameCommand : AcpSessionTargetCommand("rename", "Change the title of a tracked ACP session.") {
    public val title: String by option("--title", metavar = "TITLE", help = "New session title.")
        .required().check("Title must not be blank.") { it.isNotBlank() }
}

public class AcpArchiveCommand : AcpSessionTargetCommand("archive", "Archive or unarchive a tracked ACP session.") {
    public val unarchive: Boolean by option("--unarchive", help = "Restore the session to the active catalog.").flag()
}

public class AcpDeleteCommand : AcpToolCommand("delete", "Permanently delete Kodex's session record and history without deleting remote files.") {
    public val sessionId: AcpSessionId by acpSessionOption(help = "Positive ACP session ID returned by Kodex.").required()
}

public class AcpSqlCommand : AcpToolCommand("sql", "Query the ACP tables with read-only SQL, or describe their schema.") {
    public val schema: Boolean by option("--schema", help = "Show the ACP SQL schema without running a query.").flag()
    public val query: String? by argument("query", help = "One quoted SQL statement (ACP tables only).")
        .optional().check("SQL query must not be blank.") { it.isNotBlank() }

    public override fun validate() {
        if (schema == (query != null)) throw UsageError("Provide either --schema or a quoted SQL query.")
    }
}

public class AskCommand : KodexGroupCommand(
    "ask",
    "Create, inspect, or answer structured user-input questions for an Agent or ACP session.",
    AskCreateCommand(),
    AskListCommand(),
    AskGetCommand(),
    AskAnswerCommand(),
    isToolGroup = true,
)

public sealed class AskTargetCommand(name: String, summary: String) : KodexAgentToolCommand(name, summary) {
    public val acpSessionId: AcpSessionId? by acpSessionOption(
        "--acp-session",
        "Target ACP session ID. Without either option, KODEX_ACP_SESSION_ID takes precedence over KODEX_AGENT_ID.",
    )

    public override fun validate() {
        if (agent.agentId != null && acpSessionId != null) throw UsageError("--agent and --acp-session cannot be used together.")
    }
}

public class AskCreateCommand : AskTargetCommand(
    "create",
    "Create a user-input prompt and return its receipt, or wait for an ACP answer.",
) {
    public val arguments: CliPayloadInput<JsonObject> by jsonPayloadOptions(
        JsonObject.serializer(),
        "Question JSON object ({\"questions\":[{\"id\":\"q1\",\"header\":\"Topic\",\"question\":\"...\"}]}).",
    ).required()

    public val waitForAnswer: Boolean by option(
        "--wait",
        help = "For ACP only, wait for the user and print just the structured answer JSON instead of a creation receipt.",
    ).flag()
}

public class AskListCommand : AskTargetCommand(
    "list",
    "List all AskUserSnapshot entries for the target Agent or ACP session.",
)

public class AskGetCommand : AskTargetCommand(
    "get",
    "Get one AskUserSnapshot entry by its local ask-id.",
) {
    public val askId: AskId by argument("ask-id", help = "1-based local ask_id.")
        .int().convert { if (it < 1) fail("ask-id must be positive.") else AskId(it) }
}

public class ScheduleCommand : KodexGroupCommand(
    "schedule",
    "Create, list, update, or delete persisted one-shot and recurring cron schedules.",
    ScheduleCreateCommand(),
    ScheduleListCommand(),
    ScheduleUpdateCommand(),
    ScheduleDeleteCommand(),
    isToolGroup = true,
)

public sealed class ScheduleTargetCommand(name: String, summary: String) : KodexAgentToolCommand(name, summary) {
    public val acpSessionId: AcpSessionId? by acpSessionOption("--acp-session")

    public override fun validate() {
        if (agent.agentId != null && acpSessionId != null) throw UsageError("--agent and --acp-session cannot be used together.")
    }
}

public class ScheduleCreateCommand : ScheduleTargetCommand(
    "create",
    "Create a persisted one-shot (--delay-seconds / --at) or recurring (--cron) schedule.",
) {
    public val description: String by option("--description", "-d", metavar = "TEXT", help = "Reminder description.").required()
    public val trigger: CliScheduleTrigger by scheduleTriggerOptions().required()
}

private fun ParameterHolder.scheduleTriggerOptions(): MutuallyExclusiveOptions<CliScheduleTrigger, CliScheduleTrigger?> =
    mutuallyExclusiveOptions(
        option("--delay-seconds", metavar = "SECONDS", help = "One-shot delay in positive seconds.")
            .long().convert { CliScheduleTrigger.DelaySeconds(it) },
        option("--at", metavar = "INSTANT", help = "One-shot ISO-8601 trigger instant.")
            .convert { CliScheduleTrigger.At(Instant.parse(it)) },
        option("--cron", metavar = "EXPR", help = "Recurring 5-field cron expression in the backend time zone.")
            .convert { CliScheduleTrigger.Cron(it.trim()) },
    ).single()

public class ScheduleListCommand : ScheduleTargetCommand(
    "list",
    "List active persisted schedules for an Agent or ACP session.",
) {
    public val all: Boolean by option("--all", help = "List the active schedule catalog.").flag()

    public override fun validate() {
        super.validate()
        if (all && agent.agentId != null) throw UsageError("--all and --agent cannot be used together.")
        if (all && acpSessionId != null) throw UsageError("--all and --acp-session cannot be used together.")
    }
}

public class ScheduleUpdateCommand : KodexToolLeafCommand(
    "update",
    "Update a schedule's description or replace its one-shot/cron trigger by schedule ID.",
) {
    public val scheduleId: Long by argument("schedule-id", help = "Schedule ID to update.").long()
    public val description: String? by option("--description", "-d", metavar = "TEXT", help = "New reminder description.")
    public val trigger: CliScheduleTrigger? by scheduleTriggerOptions()

    public override fun validate() {
        if (description == null && trigger == null) {
            throw UsageError("Provide --description or one of --delay-seconds, --at, and --cron.")
        }
    }
}

public class ScheduleDeleteCommand : KodexToolLeafCommand(
    "delete",
    "Delete an active schedule by its schedule-id.",
) {
    public val scheduleId: Long by argument("schedule-id", help = "Schedule ID to delete.").long()
}

public class SearchCommand : KodexAgentToolCommand(
    "search",
    "Execute web search or page inspection via the backend; no Agent required.",
) {
    public val queries: List<String> by option("-q", "--query", metavar = "QUERY", help = "Web search query (repeatable).").multiple()
    public val domains: List<String> by option("--domain", metavar = "DOMAIN", help = "Domain filter for -q/--query (repeatable).").multiple()
    public val recency: Long? by option("--recency", metavar = "DAYS", help = "Recency filter in days for -q/--query.")
        .long().check("Recency days must be non-negative.") { it >= 0L }
    public val payload: CliPayloadInput<SearchCommands>? by jsonPayloadOptions(
        SearchCommands.serializer(),
        "Full SearchCommands JSON object (search_query, image_query, open, click, find, finance, weather, sports, time).",
    )

    public fun resolveCommands(): CliPayloadInput<SearchCommands> {
        if ((domains.isNotEmpty() || recency != null) && queries.isEmpty()) {
            throw UsageError("--domain and --recency require at least one -q/--query.")
        }
        val explicitPayload = payload
        if (queries.isNotEmpty() == (explicitPayload != null)) {
            throw UsageError("Provide either -q/--query or (--json / --stdin).")
        }
        return explicitPayload ?: CliPayloadInput.Inline(
            SearchCommands(
                searchQuery = queries.map { q ->
                    SearchQuery(q = q, recency = recency, domains = domains.ifEmpty { null })
                },
            ),
        )
    }

    override fun validate() {
        resolveCommands()
    }
}

public class ImageCommand : KodexAgentToolCommand(
    "image",
    "Generate or edit a PNG image via the backend and print its local path; no Agent required.",
) {
    public val prompt: String by option("-p", "--prompt", metavar = "PROMPT", help = "Image generation or edit prompt.").required()
    public val referencedImagePaths: List<String> by option(
        "-i",
        "--image",
        metavar = "PATH",
        help = "Local reference image path for editing (repeatable; relative paths resolve against the current directory).",
    ).multiple()
}

/** `kodex mcp (list | status | add | remove | reconnect | enable | disable | login | logout)` — MCP server meta-management domain. */
public class McpCommand : KodexGroupCommand(
    "mcp",
    "Inspect, configure, authenticate, or reconnect MCP servers.",
    McpListCommand(),
    McpStatusCommand(),
    McpAddCommand(),
    McpRemoveCommand(),
    McpReconnectCommand(),
    McpEnableCommand(),
    McpDisableCommand(),
    McpLoginCommand(),
    McpLogoutCommand(),
    isToolGroup = true,
)

public class McpListCommand : KodexToolLeafCommand(
    "list",
    "List all configured MCP servers and their connection/auth states.",
)

public class McpStatusCommand : KodexToolLeafCommand(
    "status",
    "Show sanitized status and published tools for one configured MCP server.",
) {
    public val serverName: String by argument("server", help = "Configured MCP server name.")
}

public class McpAddCommand : KodexToolLeafCommand(
    "add",
    "Add a Streamable HTTP or Stdio MCP server to backend settings.",
) {
    public val serverName: String by argument(
        "server",
        help = "Unique MCP server name (must not match a built-in kodex command).",
    )

    public val url: String? by option(
        "--url",
        metavar = "URL",
        help = "Streamable HTTP MCP endpoint URL.",
    )

    public val envName: String? by option(
        "--env",
        metavar = "ENV_NAME",
        help = "Target client-agent environment name for a Stdio MCP server.",
    )

    public val command: String? by option(
        "--command",
        metavar = "COMMAND",
        help = "Single-line shell command launching a Stdio MCP server.",
    )

    public val description: String by option(
        "--description",
        metavar = "TEXT",
        help = "Optional user-facing summary.",
    ).default("")

    public val disabled: Boolean by option(
        "--disabled",
        help = "Add the server disabled instead of connecting immediately.",
    ).flag(default = false)

    public val headers: List<String> by option(
        "--header",
        metavar = "NAME=VALUE",
        help = "HTTP header for Streamable HTTP transport (repeatable; stored as a secret).",
    ).multiple()

    public val oauth: Boolean by option(
        "--oauth",
        help = "Enable OAuth configuration on a Streamable HTTP server for 'kodex mcp login'.",
    ).flag(default = false)

    public val clientId: String? by option(
        "--client-id",
        metavar = "ID",
        help = "Optional pre-registered OAuth client ID (defaults to dynamic registration).",
    )

    public val clientSecret: String? by option(
        "--client-secret",
        metavar = "SECRET",
        help = "Optional pre-registered OAuth client secret (requires --client-id).",
    )

    public val redirectUri: String? by option(
        "--redirect-uri",
        metavar = "URI",
        help = "Optional OAuth redirect URI (defaults to '<backend-url>/oauth/mcp/callback' when available).",
    )

    public val authorizationEndpoint: String? by option(
        "--authorization-endpoint",
        metavar = "URL",
        help = "Optional explicit OAuth authorization endpoint URL.",
    )

    public val tokenEndpoint: String? by option(
        "--token-endpoint",
        metavar = "URL",
        help = "Optional explicit OAuth token endpoint URL.",
    )

    public val resource: String? by option(
        "--resource",
        metavar = "URI",
        help = "Optional explicit OAuth target resource URI.",
    )

    public val scopes: List<String> by option(
        "--scope",
        metavar = "SCOPE",
        help = "Optional OAuth scope (repeatable or comma-separated).",
    ).multiple()
}

public class McpRemoveCommand : KodexToolLeafCommand(
    "remove",
    "Remove a configured MCP server and any embedded credentials from backend settings.",
) {
    public val serverName: String by argument("server", help = "Configured MCP server name.")
}

public class McpReconnectCommand : KodexToolLeafCommand(
    "reconnect",
    "Reconnect an enabled MCP server and refresh its published tool catalog.",
) {
    public val serverName: String by argument("server", help = "Enabled MCP server name.")
}

public sealed class McpSetEnabledCommand(
    name: String,
    summary: String,
    public val enabled: Boolean,
) : KodexToolLeafCommand(name, summary) {
    public val serverName: String by argument("server", help = "Configured MCP server name.")
}

public class McpEnableCommand : McpSetEnabledCommand(
    "enable",
    "Enable a configured MCP server in backend settings.",
    enabled = true,
)

public class McpDisableCommand : McpSetEnabledCommand(
    "disable",
    "Disable a configured MCP server in backend settings while retaining its credentials.",
    enabled = false,
)

public class McpLoginCommand : KodexToolLeafCommand(
    "login",
    "Authenticate a configured Streamable HTTP MCP server using OAuth.",
) {
    public val serverName: String by argument("server", help = "Configured OAuth MCP server name.")
}

public class McpLogoutCommand : KodexToolLeafCommand(
    "logout",
    "Clear stored OAuth credentials from a configured MCP server and close its connection.",
) {
    public val serverName: String by argument("server", help = "Configured MCP server name.")
}

/**
 * Dynamic top-level domain mounted as `kodex <server>` for one enabled MCP server, exposing each
 * published [McpCatalogTool] as a direct subcommand (`kodex <server> <tool>`).
 */
public class McpServerDomainCommand(
    public val serverName: String,
    serverInstructions: String = "",
    tools: List<McpCatalogTool>,
) : KodexGroupCommand(
    serverName,
    serverInstructions.ifBlank { "Invoke tools published by MCP server '$serverName'." },
    *tools.map(::McpServerToolCommand).toTypedArray(),
    isToolGroup = true,
)

/**
 * Dynamic leaf command `kodex <server> <tool>` backed by [tool]; accepts `--json` or `--stdin`
 * (defaulting to `{}`) and renders [McpCatalogTool.inputSchema] in `--help` epilog.
 */
public class McpServerToolCommand(
    public val tool: McpCatalogTool,
) : KodexToolLeafCommand(
    tool.toolName,
    tool.description.ifBlank { "Invoke MCP tool '${tool.toolName}' on '${tool.serverName}'." },
) {
    public val arguments: CliPayloadInput<JsonObject> by jsonPayloadOptions(
        JsonObject.serializer(),
        "Tool arguments JSON object matching the input schema below (defaults to {} when omitted).",
    ).default(CliPayloadInput.Inline(JsonObject(emptyMap())))

    override fun helpEpilog(context: Context): String =
        "Input JSON Schema:\n" + CliToolJson.encodeToString(ObjectPropertyDefinition.serializer(), tool.inputSchema)
}

public class ToolCommand : KodexGroupCommand(
    "tool",
    "Discover available Kodex CLI and MCP tool commands.",
    ToolListCommand(),
    isToolGroup = true,
)

public class ToolListCommand : KodexToolLeafCommand(
    "list",
    "Print '<command>\\t<summary>' lines for built-in CLI tools and MCP servers. " +
        "Use 'kodex <server> --help' to see a server's tools.",
)
