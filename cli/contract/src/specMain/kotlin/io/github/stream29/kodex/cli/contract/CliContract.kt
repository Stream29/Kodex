@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.usage.contract.CliHookSection
import io.github.stream29.kodex.cli.usage.contract.CliNamespace
import io.github.stream29.kodex.cli.usage.contract.CliScope
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentNameMatch
import io.github.stream29.kodex.env.protocol.QualifiedCwd
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import kotlin.time.Duration

/** Payload kind expected when a remote command selects `--stdin` during local CLI parsing. */
public enum class CliStdinKind {
    Text,
    Json,
    Sql,
    Secret,
}

/**
 * Validated `--stdin` slot returned only after full syntax validation succeeds.
 *
 * Callers must not read fd 0 when [CliArguments.stdinSlot] is `null`, on help output,
 * or on any syntax error.
 */
public data class CliStdinSlot(
    public val commandId: CliCommandId?,
    public val kind: CliStdinKind,
    public val maxBytes: Int,
) {
    init {
        require(maxBytes > 0) { "maxBytes must be positive." }
    }

    public companion object {
        public const val DefaultMaxBytes: Int = 1024 * 1024
        public const val SqlMaxBytes: Int = 64 * 1024
    }
}

/**
 * Parsing capabilities for [CliContract.parse].
 *
 * [allowStdin] defaults to `false` so the legacy `POST /api/cli` server route retains its exact
 * pre-cutover syntax while local native CLI callers opt into the R5 `--stdin` slots without
 * duplicating command definitions.
 */
public data class CliParseOptions(
    public val allowStdin: Boolean = false,
)

/** Explicit `--llm-kind` branch for delegated `agent config set`. */
public enum class CliLlmKind(public val wireName: String) {
    Codex("codex"),
    DeepSeek("deepseek"),
    Gemini("gemini"),
}

/**
 * Pure shared CLI syntax, help rendering, and argument contract consumable by both the native CLI
 * and the JVM server adapter without exposing Clikt types in the public API.
 *
 * Each parse constructs a fresh command tree.
 */
public expect object CliContract {
    public val reservedTopLevelNames: Set<String>
    public val staticCommands: List<CliCommandSummary>

    /**
     * Parses argv against the shared remote static and dynamic MCP command syntax.
     *
     * A `null` [dynamicCommands] permits offline parsing of an unknown mountable top-level name
     * as an MCP server. A non-null list is authoritative, including an empty list.
     */
    public fun parse(
        args: List<String>,
        dynamicCommands: List<DynamicMcpCommand>? = null,
        options: CliParseOptions = CliParseOptions(),
    ): CliParseResult

    public fun renderRootHelp(dynamicCommands: List<DynamicMcpCommand>? = null): String

    public fun renderDynamicMcpServerHelp(
        server: String,
        summary: String,
        tools: List<DynamicMcpTool>,
    ): String

    public fun renderDynamicMcpToolHelp(
        server: String,
        tool: DynamicMcpTool,
        options: CliParseOptions = CliParseOptions(),
    ): String

    /** Returns `true` when [name] is a mountable dynamic MCP top-level server candidate. */
    public fun isDynamicCandidate(name: String): Boolean

    /**
     * Returns `true` when dynamic MCP discovery should be deferred until a first-pass parse
     * confirms that [args] belongs to [CliNamespace.DynamicMcp].
     */
    public fun needsDeferredDynamicDiscovery(args: List<String>): Boolean

    /** Filters and deterministically sorts mountable dynamic MCP server descriptors. */
    public fun projectDynamicCommands(commands: List<DynamicMcpCommand>): List<DynamicMcpCommand>

    /** Formats a single CLI argument using safe Bash quoting for help and `tool list` output. */
    public fun formatCliArg(arg: String): String

    /** Collapses ISO controls and Unicode line/paragraph separators into spaces. */
    public fun singleLineSummary(text: String): String

    public fun formatMcpManagementCommand(subcommand: String, serverName: String): String

    public fun formatToolListLine(command: CliCommandSummary): String

    public fun formatDynamicToolListLine(command: DynamicMcpCommand): String

    public fun renderToolList(
        staticCommands: List<CliCommandSummary>? = null,
        dynamicCommands: List<DynamicMcpCommand> = emptyList(),
    ): String

    /**
     * Default machine-readable failure `phase` for an operation command.
     *
     * Preserves legacy `provider_*` phase tokens for the 12 `llm` commands migrated by CLI17.
     */
    public fun defaultFailurePhase(id: CliCommandId): String
}

public data class DynamicMcpCommand(public val name: String, public val summary: String)

public data class DynamicMcpTool(
    public val name: String,
    public val summary: String,
    public val inputSchemaJson: String? = null,
)

public data class CliCommandSummary(public val id: CliCommandId, public val summary: String)

public sealed interface CliCommand {
    public data class Static(public val id: CliCommandId) : CliCommand

    public data class DynamicMcp(public val server: String, public val tool: String?) : CliCommand
}

/** Validated, typed static command parameters produced by [CliContract.parse]. */
public sealed interface ParsedStaticArgs {
    public data object None : ParsedStaticArgs

    public data class AcpOverrides(public val entries: List<Pair<String, String>>) : ParsedStaticArgs

    public data class AgentList(
        public val parentAgentId: Int?,
        public val sessionTypes: Set<String>?,
        public val offset: Int,
        public val limit: Int,
    ) : ParsedStaticArgs

    public data class AgentRead(
        public val types: Set<CommitType>,
        public val from: Long,
        public val to: Long?,
        public val first: Int?,
        public val last: Int?,
    ) : ParsedStaticArgs

    public data class Name(public val value: String) : ParsedStaticArgs

    public data class Resume(public val value: Boolean?) : ParsedStaticArgs

    public data class ConfigSet(
        public val resume: Boolean?,
        public val acpOverrides: List<Pair<String, String>>,
    ) : ParsedStaticArgs

    public data class AgentRevert(
        public val resume: Boolean,
        public val untilExclusive: Long,
    ) : ParsedStaticArgs

    public data class Ask(
        public val address: CliAskAddress,
    ) : ParsedStaticArgs

    public data class EventAwait(public val timeout: Duration?) : ParsedStaticArgs

    public data class HookList(public val sections: List<CliHookSection>) : ParsedStaticArgs

    public data class HookWrite(public val section: CliHookSection) : ParsedStaticArgs

    public data class Image(
        public val prompt: String,
        public val frameCount: Int?,
        public val frameDurationMs: Int?,
    ) : ParsedStaticArgs

    public data class Schedule(
        public val cron: String?,
        public val enabled: Boolean? = null,
    ) : ParsedStaticArgs

    public data class TerminalSpawn(
        public val timeoutSeconds: Long,
        public val maxOutputTokens: UInt?,
        public val ttlSeconds: Long?,
    ) : ParsedStaticArgs

    public data class TargetScope(public val value: ResourceScope) : ParsedStaticArgs
}

public class CliArguments internal constructor(
    public val positionals: List<String>,
    private val options: Map<String, List<String>>,
    public val explicitAgentId: Int? = null,
    public val parsed: ParsedStaticArgs = ParsedStaticArgs.None,
    public val stdinSlot: CliStdinSlot? = null,
) {
    public fun option(name: String): String? = values(name).singleOrNull()
    public fun flag(name: String): Boolean = name in options
    public fun values(name: String): List<String> = options[name].orEmpty()
    public fun typeFilter(): Set<String>? =
        options["--types"]?.flatMap { it.split(',') }?.toSet()

    public val writeScopeOrNull: ResourceScope?
        get() = CliScope.parse(option("--scope"))?.owner

    internal fun withValidated(
        explicitAgentId: Int?,
        parsed: ParsedStaticArgs,
        stdinSlot: CliStdinSlot? = null,
    ): CliArguments = CliArguments(positionals, options, explicitAgentId, parsed, stdinSlot)
}

public sealed interface CliParseResult {
    public data class Help(
        public val text: String,
        public val isRoot: Boolean,
        public val dynamicTarget: CliCommand.DynamicMcp? = null,
    ) : CliParseResult

    public data class UsageError(
        public val text: String,
        public val namespace: CliNamespace?,
        public val exitCode: Int = 2,
    ) : CliParseResult

    public class ParsedCommand(
        public val command: CliCommand,
        public val arguments: CliArguments,
    ) : CliParseResult
}

/**
 * Validates and normalizes a single-line Agent/Session name by delegating to the single shared
 * KMP entry in `:cli-usage` (`io.github.stream29.kodex.cli.usage.contract.normalizeSingleLineAgentName`).
 */
public expect fun normalizeCliSingleLineAgentName(raw: String): String?

public expect fun parseCliLlmKind(raw: String): CliLlmKind?

public expect fun parseKnownReasoningEffort(raw: String): ReasoningEffort.Known?

public expect fun parseCliServiceTier(raw: String): ServiceTier?

public expect fun parseKeyValuePair(raw: String): Pair<String, String>?

public const val CLI_CWD_USAGE: String =
    "Expected <env_name>:<path> or a path. To disambiguate, use :env:C:/repo or :path:C:/repo."

public sealed interface CliCwd {
    public data class Path(public val path: String) : CliCwd
    public data class Named(public val cwd: QualifiedCwd, public val match: EnvironmentNameMatch) : CliCwd
    public class Collision(raw: String) : CliCwd {
        public val message: String =
            "Ambiguous --cwd '$raw'. Use ':env:$raw' to select the environment or ':path:$raw' to keep the whole path."
    }
}

public expect fun canBeUnqualifiedCwd(raw: String): Boolean

public expect fun hasValidCliCwdSyntax(raw: String): Boolean

/** Null denotes invalid syntax. Availability is checked by the command, not used to infer intent. */
public expect suspend fun resolveCliCwd(
    raw: String,
    loadEnvironments: suspend () -> List<EnvironmentDescriptor>,
): CliCwd?
