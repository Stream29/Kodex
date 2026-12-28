package io.github.stream29.kodex.cli.server.contract

import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.usage.contract.CliNamespace
import io.github.stream29.kodex.cli.usage.contract.cliTopLevelNamespaces
import io.github.stream29.kodex.cli.usage.contract.retiredCliTopLevelNames

import com.github.ajalt.clikt.core.BaseCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.output.HelpFormatter
import com.github.ajalt.clikt.output.HelpFormatter.ParameterHelp
import com.github.ajalt.clikt.output.Localization
import com.github.ajalt.clikt.output.ParameterFormatter
import com.github.ajalt.clikt.output.PlaintextHelpFormatter
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import io.github.stream29.kodex.mcp.contract.isMountableMcpServerName

internal data class CliOption(
    val name: String,
    val value: String? = null,
    val description: String,
    val aliases: List<String> = emptyList(),
    val repeatable: Boolean = false,
    val hidden: Boolean = false,
)

internal data class CliOperand(val name: String, val optional: Boolean = false, val help: String = "")

internal data class CliLeaf(
    val id: CliCommandId,
    val summary: String,
    val options: List<CliOption> = emptyList(),
    val operands: List<CliOperand> = emptyList(),
    val epilog: String = "",
    val validate: CliArguments.() -> ParsedStaticArgs = { ParsedStaticArgs.None },
)

internal class CliSyntax(
    name: String,
    private val summary: String,
    val namespace: CliNamespace? = null,
    val leaf: CliLeaf? = null,
    val dynamic: DynamicMcpCommand? = null,
    children: List<CliSyntax> = emptyList(),
    options: List<CliOption> = leaf?.options ?: if (dynamic != null) DynamicOptions else emptyList(),
    internal var epilog: String = leaf?.epilog.orEmpty(),
    private val isRoot: Boolean = false,
    private val formattedProgramName: String? = null,
) : BaseCliktCommand<CliSyntax>(name) {
    val optionSpecs: List<CliOption> = options
    val group: Boolean = leaf == null && dynamic == null
    override val invokeWithoutSubcommand: Boolean = true
    // Dynamic commands belong in the root help's dedicated MCP Servers section.
    override val hiddenFromHelp: Boolean get() = dynamic != null

    init {
        context {
            helpOptionNames = listOf("-h", "--help")
            allowInterspersedArgs = !group
            readArgumentFile = null
            autoEnvvarPrefix = null
            readEnvvar = { null }
            printExtraMessages = false
            if (isRoot || formattedProgramName != null) {
                helpFormatter = { ctx -> cliHelpFormatter(ctx, isRoot, formattedProgramName) }
            }
            if (isRoot) {
                val defaultSuggestor = suggestTypoCorrection
                suggestTypoCorrection = { enteredValue, possibleValues ->
                    if (possibleValues == registeredSubcommandNames() && !enteredValue.startsWith('-')) {
                        defaultSuggestor(enteredValue, (possibleValues + localAndLauncherTopLevelNames).distinct())
                    } else {
                        defaultSuggestor(enteredValue, possibleValues)
                    }
                }
            }
        }
        if (children.isNotEmpty()) subcommands(*children.toTypedArray())
        for (definition in optionSpecs) {
            val option = option(
                definition.name, *definition.aliases.toTypedArray(),
                help = definition.description, metavar = definition.value, hidden = definition.hidden,
            )
            if (definition.value == null) registerOption(option.flag()) else registerOption(option)
        }
        when {
            dynamic != null -> registerArgument(argument("TOOL", help = "Published MCP tool to invoke.").optional())
            leaf != null -> for (operand in leaf.operands) {
                val argument = argument(operand.name, help = operand.help)
                if (operand.optional) registerArgument(argument.optional()) else registerArgument(argument)
            }
        }
    }

    override fun help(context: Context): String = summary
    override fun helpEpilog(context: Context): String = epilog

    override fun allHelpParams(): List<ParameterHelp> {
        val params = super.allHelpParams()
        if (!group || namespace == CliNamespace.DynamicMcp) return params
        val path = currentContext.commandNameWithParents().drop(1)
        // The installed client supplies its own local commands. MCP servers stay in the epilog.
        return params.filterNot { it is ParameterHelp.Subcommand } + CliCommandId.entries
            .filter { it.path.take(path.size) == path }
            .map { ParameterHelp.Subcommand(it.commandLine, "", emptyMap()) }
    }
}

internal val DynamicOptions: List<CliOption> = listOf(
    CliOption("--json", "JSON", "Tool arguments JSON object matching the input schema (defaults to {})."),
    CliOption("--file", "[ENV:]PATH", "Read the tool arguments JSON object from a Daemon file ([<env>:]<path>)."),
    CliOption("--env", "ENV_NAME", "Target environment name for inline image output.", aliases = listOf("-e")),
)

internal const val RootSummary: String =
    "Common forms only. Run 'kodex <command> --help' for all options and requirements."

private val staticLeaves = remoteCliLeaves.also { leaves ->
    check(leaves.map { it.id }.sorted() == CliCommandId.entries.sorted()) {
        "The CLI contract must declare each remote static command exactly once."
    }
}
private class StaticCliNode(
    val name: String,
    val summary: String,
    val namespace: CliNamespace,
    val leaf: CliLeaf?,
    val children: List<StaticCliNode>,
)

private val leavesByPath = staticLeaves.associateBy { it.id.path }
private val staticRootNodes: List<StaticCliNode> = run {
    val childrenByParent = linkedMapOf<List<String>, MutableList<List<String>>>()
    val seenPaths = mutableSetOf<List<String>>()
    for (leaf in staticLeaves) {
        for (depth in 1..leaf.id.path.size) {
            val path = leaf.id.path.take(depth)
            if (seenPaths.add(path)) {
                childrenByParent.getOrPut(path.dropLast(1), ::mutableListOf).add(path)
            }
        }
    }
    fun build(path: List<String>): StaticCliNode {
        val leaf = leavesByPath[path]
        return StaticCliNode(
            name = path.last(),
            summary = leaf?.summary ?: checkNotNull(cliGroupHelp[path]),
            namespace = CliNamespace.RemoteStatic,
            leaf = leaf,
            children = childrenByParent[path].orEmpty().map(::build),
        )
    }
    childrenByParent[emptyList()].orEmpty()
        .sortedBy { it.single() }
        .map(::build)
}

private val localAndLauncherTopLevelNames: Set<String> = cliTopLevelNamespaces
    .filterValues { it == CliNamespace.Launcher || it == CliNamespace.Local }
    .keys
internal val staticCommandSummaries: List<CliCommandSummary> =
    staticLeaves.map { CliCommandSummary(it.id, it.summary) }.sortedBy { it.id.path.joinToString(" ") }

internal fun isDynamicCandidate(name: String): Boolean =
    name !in retiredCliTopLevelNames && isMountableMcpServerName(name)

internal fun projectDynamicCommands(commands: List<DynamicMcpCommand>): List<DynamicMcpCommand> {
    val filtered = commands.filter { isDynamicCandidate(it.name) }.distinctBy { it.name }
    return if ((1 until filtered.size).any { filtered[it - 1].name > filtered[it].name }) {
        filtered.sortedBy { it.name }
    } else {
        filtered
    }
}

internal fun dynamicMcpEpilog(commands: List<DynamicMcpCommand>?): String {
    val discovered = commands?.let(::projectDynamicCommands)
        ?: return "MCP Servers:\n  Unable to list servers offline or without Backend credentials."
    if (discovered.isEmpty()) {
        return "MCP Servers:\n  No mountable MCP servers available as CLI commands. Run 'kodex mcp list' to inspect configured servers."
    }
    return discovered.joinToString("\n", prefix = "MCP Servers:\n") {
        "  ${formatCliArg(it.name)}  ${it.summary.singleLineCliSummary()}"
    }
}

internal fun CliSyntax.mountDynamicCommands(commands: List<DynamicMcpCommand>): Boolean {
    val existing = registeredSubcommands().mapTo(mutableSetOf()) { it.commandName }
    val added = projectDynamicCommands(commands).filter { it.name !in existing }
    if (added.isEmpty()) return false
    subcommands(added.map { CliSyntax(it.name, it.summary.singleLineCliSummary(), CliNamespace.DynamicMcp, dynamic = it) })
    return true
}

internal fun cliTree(commands: List<DynamicMcpCommand>?, inferred: DynamicMcpCommand? = null): CliSyntax {
    fun staticNode(spec: StaticCliNode): CliSyntax = CliSyntax(
        name = spec.name,
        summary = spec.summary,
        namespace = spec.namespace,
        leaf = spec.leaf,
        children = spec.children.map(::staticNode),
    )
    val dynamicNodes = (commands?.let(::projectDynamicCommands).orEmpty() + listOfNotNull(inferred)).map {
        CliSyntax(it.name, it.summary.singleLineCliSummary(), CliNamespace.DynamicMcp, dynamic = it)
    }
    return CliSyntax(
        "kodex",
        RootSummary,
        children = staticRootNodes.map(::staticNode) + dynamicNodes,
        isRoot = true,
    )
}

private fun cliHelpFormatter(
    ctx: Context,
    isRootTree: Boolean,
    formattedProgramName: String?,
): HelpFormatter {
    val delegate = PlaintextHelpFormatter(ctx)
    return object : HelpFormatter {
        override fun formatHelp(
            error: UsageError?,
            prolog: String,
            epilog: String,
            parameters: List<HelpFormatter.ParameterHelp>,
            programName: String,
        ): String {
            val displayProgramName = formattedProgramName ?: formatCliProgramName(ctx)
            val wrapRoot = isRootTree && ctx.parent == null
            val displayError = if (wrapRoot && error != null) {
                object : UsageError(error.message, error.paramName, error.statusCode) {
                    override fun formatMessage(localization: Localization, formatter: ParameterFormatter): String {
                        val subcommandFormatter = object : ParameterFormatter by formatter {
                            override fun formatSubcommand(name: String): String =
                                formatter.formatSubcommand(if (name in cliTopLevelNamespaces) name else formatCliArg(name))
                        }
                        return error.formatMessage(localization, subcommandFormatter)
                    }
                }.also { it.context = error.context }
            } else {
                error
            }
            val displayParameters = if (wrapRoot) {
                parameters.map { param ->
                    if (param is ParameterHelp.Subcommand && param.name !in cliTopLevelNamespaces) {
                        param.copy(name = formatCliArg(param.name))
                    } else {
                        param
                    }
                }
            } else {
                parameters
            }
            return delegate.formatHelp(displayError, prolog, epilog, displayParameters, displayProgramName)
        }
    }
}

private fun formatCliProgramName(ctx: Context): String {
    val path = ctx.commandNameWithParents()
    val command = ctx.command as? CliSyntax
    val hasDynamicServerSegment = path.size >= 2 && (
        command?.namespace == CliNamespace.DynamicMcp || (ctx.parent?.command as? CliSyntax)?.namespace == CliNamespace.DynamicMcp
        )
    return if (hasDynamicServerSegment) {
        path.mapIndexed { index, segment -> if (index == 1) formatCliArg(segment) else segment }
            .joinToString(" ")
    } else {
        path.joinToString(" ")
    }
}

private fun Char.isSafeBashTokenChar(): Boolean =
    this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' || this in "_./:@%+=,-"

private fun Char.isCliControlOrLineSeparator(): Boolean =
    isISOControl() || this == '\u2028' || this == '\u2029'

internal fun formatCliArg(arg: String): String {
    if (arg.isNotEmpty() && arg.all(Char::isSafeBashTokenChar)) return arg
    return buildString {
        append("$'")
        for (ch in arg) {
            when {
                ch == '\\' -> append("\\\\")
                ch == '\'' -> append("\\'")
                ch.isCliControlOrLineSeparator() -> {
                    for (byte in ch.toString().encodeToByteArray()) {
                        val octal = (byte.toInt() and 0xff).toString(8).padStart(3, '0')
                        append('\\').append(octal)
                    }
                }
                else -> append(ch)
            }
        }
        append('\'')
    }
}

internal fun String.singleLineCliSummary(): String = buildString(length) {
    for (ch in this@singleLineCliSummary) {
        append(if (ch.isCliControlOrLineSeparator()) ' ' else ch)
    }
}

internal fun formatMcpManagementCommand(subcommand: String, serverName: String): String =
    "kodex mcp $subcommand -- ${formatCliArg(serverName)}"
