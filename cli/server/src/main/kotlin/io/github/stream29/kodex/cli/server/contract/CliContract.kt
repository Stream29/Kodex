package io.github.stream29.kodex.cli.server.contract

import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.usage.contract.CliHookSection
import io.github.stream29.kodex.cli.usage.contract.CliNamespace
import io.github.stream29.kodex.cli.usage.contract.cliReservedTopLevelNames

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.identity.ResourceScope
import kotlin.time.Duration

/** Pure remote CLI syntax owned by the cloud backend. Each parse uses a fresh command tree. */
public object CliContract {
    public val reservedTopLevelNames: Set<String> = cliReservedTopLevelNames
    public val staticCommands: List<CliCommandSummary> = staticCommandSummaries

    /**
     * A null [dynamicCommands] permits offline parsing of an unknown top-level name as an MCP server.
     * A non-null list is authoritative, including an empty list.
     */
    public fun parse(args: List<String>, dynamicCommands: List<DynamicMcpCommand>? = null): CliParseResult =
        parseCliContract(args, dynamicCommands)

    public fun renderRootHelp(dynamicCommands: List<DynamicMcpCommand>? = null): String =
        CliSyntax("kodex", RootSummary, epilog = dynamicMcpEpilog(dynamicCommands)).getFormattedHelp().orEmpty()

    public fun renderDynamicMcpServerHelp(
        server: String,
        summary: String,
        tools: List<DynamicMcpTool>,
    ): String = renderDynamicServerHelp(server, summary, tools)

    public fun renderDynamicMcpToolHelp(
        server: String,
        tool: DynamicMcpTool,
    ): String = renderDynamicToolHelp(server, tool)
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

internal sealed interface ParsedStaticArgs {
    data object None : ParsedStaticArgs
    data class AcpOverrides(val entries: List<Pair<String, String>>) : ParsedStaticArgs
    data class AgentList(
        val parentAgentId: Int?,
        val sessionTypes: Set<String>?,
        val offset: Int,
        val limit: Int,
    ) : ParsedStaticArgs
    data class AgentRead(
        val types: Set<CommitType>,
        val from: Long,
        val to: Long?,
        val first: Int?,
        val last: Int?,
    ) : ParsedStaticArgs
    data class Name(val value: String) : ParsedStaticArgs
    data class Resume(val value: Boolean?) : ParsedStaticArgs
    data class ConfigSet(
        val resume: Boolean?,
        val acpOverrides: List<Pair<String, String>>,
    ) : ParsedStaticArgs
    data class AgentRevert(
        val resume: Boolean,
        val untilExclusive: Long,
    ) : ParsedStaticArgs
    data class Ask(
        val address: CliAskAddress,
    ) : ParsedStaticArgs
    data class EventAwait(val timeout: Duration?) : ParsedStaticArgs
    data class HookList(val sections: List<CliHookSection>) : ParsedStaticArgs
    data class HookWrite(val section: CliHookSection) : ParsedStaticArgs
    data class Image(
        val prompt: String,
        val frameCount: Int?,
        val frameDurationMs: Int?,
    ) : ParsedStaticArgs
    data class Schedule(
        val cron: String?,
        val enabled: Boolean? = null,
    ) : ParsedStaticArgs
    data class TerminalSpawn(
        val timeoutSeconds: Long,
        val maxOutputTokens: UInt?,
        val ttlSeconds: Long?,
    ) : ParsedStaticArgs
    data class TargetScope(val value: ResourceScope) : ParsedStaticArgs
}

public class CliArguments internal constructor(
    public val positionals: List<String>,
    private val options: Map<String, List<String>>,
    internal val explicitAgentId: Int? = null,
    internal val parsed: ParsedStaticArgs = ParsedStaticArgs.None,
) {
    public fun option(name: String): String? = values(name).singleOrNull()
    public fun flag(name: String): Boolean = name in options
    public fun values(name: String): List<String> = options[name].orEmpty()
    public fun typeFilter(): Set<String>? =
        options["--types"]?.flatMap { it.split(',') }?.toSet()

    internal fun withValidated(explicitAgentId: Int?, parsed: ParsedStaticArgs): CliArguments =
        CliArguments(positionals, options, explicitAgentId, parsed)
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
