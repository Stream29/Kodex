package io.github.stream29.kodex.cli.contract

import com.github.ajalt.clikt.core.BaseCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option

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
    val stdin: StdinSpec? = null,
    val validate: CliArguments.(CliBackendOptions?) -> Unit = {},
) {
    init {
        require((stdin != null) == options.any { it.name == "--stdin" })
    }
}

private val backendUrlOption = CliOption(
    "--backend-url", "URL", "Cloud Backend base URL (defaults to KODEX_BACKEND_URL or ~/.kodex/auth.yml). For local HTTP development, set KODEX_ALLOW_INSECURE_LOOPBACK=1.",
)
private val tokenOption = CliOption(
    "--token", "TOKEN", "Bearer token (defaults to KODEX_BACKEND_TOKEN or ~/.kodex/auth.yml).",
)

/** The same two option identities are installed on the root, groups and leaves. */
internal class CloudBackendOptions : OptionGroup() {
    val backendUrl: String? by option(backendUrlOption.name, metavar = backendUrlOption.value, help = backendUrlOption.description)
    val token: String? by option(tokenOption.name, metavar = tokenOption.value, help = tokenOption.description)

    companion object {
        val names: Set<String> = setOf(backendUrlOption.name, tokenOption.name)
    }
}

internal class CliSyntax(
    name: String,
    private val summary: String,
    val namespace: CliNamespace? = null,
    val leaf: CliLeaf? = null,
    val dynamic: DynamicMcpCommand? = null,
    children: List<CliSyntax> = emptyList(),
    options: List<CliOption> = leaf?.options ?: if (dynamic != null) DynamicOptions else emptyList(),
    private val epilog: String = leaf?.epilog.orEmpty(),
    probe: Boolean = false,
) : BaseCliktCommand<CliSyntax>(name) {
    val backend: CloudBackendOptions by CloudBackendOptions()
    val optionSpecs: List<CliOption> = options
    val group: Boolean = leaf == null && dynamic == null && !probe
    override val invokeWithoutSubcommand: Boolean = true
    // Dynamic commands belong in the root help's dedicated MCP Servers section.
    override val hiddenFromHelp: Boolean get() = dynamic != null

    init {
        context {
            helpOptionNames = listOf("-h", "--help")
            allowInterspersedArgs = !probe && !group
            readArgumentFile = null
            autoEnvvarPrefix = null
            readEnvvar = { null }
            printExtraMessages = false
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
            probe -> registerArgument(argument("COMMAND").multiple())
            dynamic != null -> registerArgument(argument("TOOL", help = "Published MCP tool to invoke.").optional())
            leaf != null -> for (operand in leaf.operands) {
                val argument = argument(operand.name, help = operand.help)
                if (operand.optional) registerArgument(argument.optional()) else registerArgument(argument)
            }
        }
    }

    override fun help(context: Context): String = summary
    override fun helpEpilog(context: Context): String = epilog
}

internal val DynamicStdin: StdinSpec = StdinSpec(MaxCliStdinBytes, secret = false)

internal val DynamicOptions: List<CliOption> = listOf(
    CliOption("--json", "JSON", "Tool arguments JSON object matching the input schema (defaults to {})."),
    CliOption("--stdin", description = "Read the tool arguments JSON object from standard input."),
    CliOption("--env", "ENV", "Target environment for inline image output.", aliases = listOf("-e")),
)

internal const val RootSummary: String =
    "Kodex CLI. Manage Agents and environments, run tools, and launch the local interfaces."

private val staticLeaves = (localCliLeaves + remoteCliLeaves).also { leaves ->
    check(leaves.map { it.id }.sorted() == CliCommandId.entries.sorted()) {
        "The CLI contract must declare each static command exactly once."
    }
}
private val leavesByPath = staticLeaves.associateBy { it.id.path }
private val pathPrefixes = staticLeaves.flatMap { leaf ->
    leaf.id.path.indices.map { leaf.id.path.take(it + 1) }
}.distinct()

internal val staticTopLevelNames: Set<String> = pathPrefixes.filter { it.size == 1 }.map { it.single() }.toSet()
internal val staticCommandSummaries: List<CliCommandSummary> =
    staticLeaves.map { CliCommandSummary(it.id, it.summary) }.sortedBy { it.id.path.joinToString(" ") }

internal fun cliRootProbe(): CliSyntax = CliSyntax("kodex", RootSummary, probe = true)

internal fun cliTree(commands: List<DynamicMcpCommand>?, inferred: DynamicMcpCommand?): CliSyntax {
    fun staticNode(path: List<String>): CliSyntax {
        val leaf = leavesByPath[path]
        return CliSyntax(
            path.last(),
            summary = leaf?.summary ?: checkNotNull(cliGroupHelp[path]),
            namespace = leaf?.id?.namespace ?: staticLeaves.first { it.id.path.take(path.size) == path }.id.namespace,
            leaf = leaf,
            children = pathPrefixes.filter { it.size == path.size + 1 && it.dropLast(1) == path }.map(::staticNode),
        )
    }
    val discovered = commands.orEmpty().filter {
        it.name.isNotBlank() && !it.name.startsWith('-') && it.name !in staticTopLevelNames
    }.distinctBy { it.name }.sortedBy { it.name }
    val dynamicNodes = (discovered + listOfNotNull(inferred)).map {
        CliSyntax(it.name, it.summary, CliNamespace.DynamicMcp, dynamic = it)
    }
    val dynamicHelp = when {
        commands == null -> "MCP Servers:\n  Unable to list servers offline or without Backend credentials."
        discovered.isEmpty() -> "MCP Servers:\n  No servers available as CLI commands."
        else -> discovered.joinToString("\n", prefix = "MCP Servers:\n") {
            "  ${it.name}  ${it.summary.lines().joinToString(" ")}"
        }
    }
    return CliSyntax(
        "kodex",
        RootSummary,
        children = staticTopLevelNames.sorted().map { staticNode(listOf(it)) } + dynamicNodes,
        epilog = dynamicHelp,
    )
}
