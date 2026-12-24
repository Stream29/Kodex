package io.github.stream29.kodex.cli.contract

/** Pure remote CLI syntax owned by the cloud backend. Each parse uses a fresh command tree. */
public object CliContract {
    public val reservedTopLevelNames: Set<String> = staticTopLevelNames
    public val staticCommands: List<CliCommandSummary> = staticCommandSummaries

    /**
     * A null [dynamicCommands] permits offline parsing of an unknown top-level name as an MCP server.
     * A non-null list is authoritative, including an empty list.
     */
    public fun parse(args: List<String>, dynamicCommands: List<DynamicMcpCommand>? = null): CliParseResult =
        parseCliContract(args, dynamicCommands)

    public fun renderRootHelp(dynamicCommands: List<DynamicMcpCommand>? = null): String =
        (parse(emptyList(), dynamicCommands) as CliParseResult.Help).text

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
    public val namespace: CliNamespace

    public data class Static(public val id: CliCommandId) : CliCommand {
        override val namespace: CliNamespace get() = id.namespace
    }

    public data class DynamicMcp(public val server: String, public val tool: String?) : CliCommand {
        override val namespace: CliNamespace get() = CliNamespace.DynamicMcp
    }
}

public class CliArguments internal constructor(
    public val positionals: List<String>,
    private val options: Map<String, List<String>>,
) {
    public fun option(name: String): String? = values(name).singleOrNull()
    public fun flag(name: String): Boolean = name in options
    public fun values(name: String): List<String> = options[name].orEmpty()
    public fun typeFilter(): Set<String>? =
        options["--types"]?.flatMap { it.split(',') }?.toSet()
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
