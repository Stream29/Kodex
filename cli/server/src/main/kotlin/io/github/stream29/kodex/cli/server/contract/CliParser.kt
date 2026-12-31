package io.github.stream29.kodex.cli.server.contract

import io.github.stream29.kodex.cli.usage.contract.CliNamespace
import io.github.stream29.kodex.cli.usage.contract.cliTopLevelNamespaces
import io.github.stream29.kodex.cli.usage.contract.retiredCliTopLevelNames

import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parsers.CommandInvocation
import com.github.ajalt.clikt.parsers.CommandLineParser
import com.github.ajalt.clikt.parsers.flatten

internal sealed interface RawCliParse {
    data class Help(
        val error: PrintHelpMessage,
        val dynamicTarget: CliCommand.DynamicMcp?,
    ) : RawCliParse

    data class UsageError(val result: CliParseResult.UsageError) : RawCliParse
    data class Parsed(val result: CliParseResult.ParsedCommand) : RawCliParse
}

internal inline fun <R> resolveCliParse(
    root: CliSyntax,
    args: List<String>,
    onHelp: (PrintHelpMessage, CliCommand.DynamicMcp?) -> R,
    onUsageError: (CliParseResult.UsageError) -> R,
    onParsed: (CliParseResult.ParsedCommand) -> R,
): R = when (val outcome = parseCliSyntax(root, args)) {
    is RawCliParse.Help -> onHelp(outcome.error, outcome.dynamicTarget)
    is RawCliParse.UsageError -> onUsageError(outcome.result)
    is RawCliParse.Parsed -> onParsed(outcome.result)
}

internal fun parseCliContract(args: List<String>, dynamicCommands: List<DynamicMcpCommand>?): CliParseResult {
    val top = args.firstOrNull()
    val inferred = top?.takeIf { dynamicCommands == null && isDynamicCandidate(it) }
        ?.let { DynamicMcpCommand(it, "Invoke a published MCP tool or list the server's tools.") }
    val root = cliTree(dynamicCommands, inferred)
    return resolveCliParse(
        root = root,
        args = args,
        onHelp = { error, dynamicTarget ->
            val isRoot = error.context?.command == root
            if (isRoot) root.epilog = dynamicMcpEpilog(dynamicCommands)
            CliParseResult.Help(root.getFormattedHelp(error).orEmpty(), isRoot, dynamicTarget)
        },
        onUsageError = { it },
        onParsed = { it },
    )
}

internal fun parseCliSyntax(root: CliSyntax, args: List<String>): RawCliParse {
    val top = args.firstOrNull()
    val topNamespace = top?.let { cliTopLevelNamespaces[it] }
    if (topNamespace == CliNamespace.Launcher || topNamespace == CliNamespace.Local) {
        val message = when (topNamespace) {
            CliNamespace.Launcher ->
                "Error: '$top' is a launcher command and must be run locally with the installed Kodex launcher."
            else ->
                "Error: '$top' is a local command and must be run locally with the Kodex CLI."
        }
        return RawCliParse.UsageError(CliParseResult.UsageError(message, namespace = topNamespace, exitCode = 2))
    }
    if (top != null && top in retiredCliTopLevelNames) {
        return RawCliParse.UsageError(
            CliParseResult.UsageError(retiredCommandUsageMessage(args), namespace = null, exitCode = 2),
        )
    }
    val isConfirmedDynamicTop = top != null && root.registeredSubcommands().any {
        it.commandName == top && it.dynamic != null
    }
    val cliktArgs = if (isConfirmedDynamicTop) listOf("--") + args else args
    val namespace = root.registeredSubcommands().firstOrNull { it.commandName == top }?.namespace
        ?: top?.takeIf(::isDynamicCandidate)?.let { CliNamespace.DynamicMcp }
    val parse = CommandLineParser.parse(root, cliktArgs)
    return try {
        val lastInvocation = parse.invocation.flatten().use { it.last() }
        val node = lastInvocation.command
        try {
            if (node.group) return RawCliParse.Help(PrintHelpMessage(node.currentContext), dynamicTarget = null)
            val rawArguments = lastInvocation.projectArguments()
            val explicitAgentId = if (node.namespace == CliNamespace.RemoteStatic) {
                rawArguments.option("--agent")?.let { raw ->
                    raw.toIntOrNull()?.takeIf { it >= 0 } ?: throw UsageError("Invalid --agent ID.")
                }
            } else null
            val leaf = node.leaf
            val (command, parsed) = if (leaf != null) {
                val validated = leaf.validate(rawArguments)
                rawArguments.nonBlank("--file")
                CliCommand.Static(leaf.id) to validated
            } else {
                val tool = rawArguments.positionals.singleOrNull()
                rawArguments.exclusive("--json", "--file")
                rawArguments.nonBlank("--file")
                requireSyntax(tool != null || node.optionSpecs.none { rawArguments.flag(it.name) }) {
                    "Specify a TOOL before tool options."
                }
                CliCommand.DynamicMcp(checkNotNull(node.dynamic).name, tool) to ParsedStaticArgs.None
            }
            val arguments = if (explicitAgentId == null && parsed === ParsedStaticArgs.None) {
                rawArguments
            } else {
                rawArguments.withValidated(explicitAgentId, parsed)
            }
            RawCliParse.Parsed(CliParseResult.ParsedCommand(command, arguments))
        } catch (error: UsageError) {
            if (error.context == null) error.context = node.currentContext
            throw error
        }
    } catch (error: PrintHelpMessage) {
        if (error.context?.command == root && args.size > 1) {
            val usage = UsageError("Unexpected extra arguments after help option.").also { it.context = error.context }
            return RawCliParse.UsageError(
                CliParseResult.UsageError(root.getFormattedHelp(usage).orEmpty(), namespace = null),
            )
        }
        val dynamic = (error.context?.command as? CliSyntax)?.dynamic
        val dynamicTarget = dynamic?.let { server ->
            val tool = parse.invocation.subcommandInvocations.singleOrNull()
                ?.takeIf { it.command.dynamic != null }
                ?.argumentInvocations?.flatMap { it.values }?.singleOrNull()
            CliCommand.DynamicMcp(server.name, tool)
        }
        RawCliParse.Help(error, dynamicTarget)
    } catch (error: CliktError) {
        RawCliParse.UsageError(CliParseResult.UsageError(root.getFormattedHelp(error).orEmpty(), namespace))
    }
}

internal fun renderDynamicServerHelp(
    server: String,
    summary: String,
    tools: List<DynamicMcpTool>,
): String {
    val toolNodes = tools.sortedBy { it.name }.map { tool ->
        CliSyntax(
            name = tool.name,
            summary = tool.summary,
            namespace = CliNamespace.DynamicMcp,
        )
    }
    val serverNode = CliSyntax(
        name = "kodex $server",
        summary = summary.ifBlank { "Invoke tools published by MCP server ${formatCliArg(server)}." },
        namespace = CliNamespace.DynamicMcp,
        children = toolNodes,
        formattedProgramName = "kodex ${formatCliArg(server)}",
    )
    return serverNode.getFormattedHelp().orEmpty()
}

internal fun renderDynamicToolHelp(server: String, tool: DynamicMcpTool): String {
    val formattedServer = formatCliArg(server)
    val summary = tool.summary.ifBlank { "Invoke MCP tool '${tool.name}' on $formattedServer." }
    val epilog = tool.inputSchemaJson?.takeIf { it.isNotBlank() }?.let { "Input JSON Schema:\n$it" }.orEmpty()
    val isDashTool = tool.name.length > 1 && tool.name[0] == '-'
    val programName = if (isDashTool) "kodex $formattedServer" else "kodex $formattedServer ${tool.name}"
    val toolNode = CliSyntax(
        name = if (isDashTool) "kodex $server" else "kodex $server ${tool.name}",
        summary = summary,
        namespace = CliNamespace.DynamicMcp,
        options = DynamicOptions,
        epilog = epilog,
        formattedProgramName = programName,
    )
    val rendered = toolNode.getFormattedHelp().orEmpty()
    if (!isDashTool) return rendered
    val programStart = rendered.indexOf(programName)
    check(programStart >= 0) { "Rendered help does not contain program name '$programName'." }
    // Start after the full program name so embedded newlines cannot split the Usage line.
    val usageEnd = rendered.indexOf('\n', startIndex = programStart + programName.length)
        .let { if (it < 0) rendered.length else it }
    return rendered.substring(0, usageEnd) + " -- " + formatPosixCliWord(tool.name) + rendered.substring(usageEnd)
}

private fun retiredCommandUsageMessage(args: List<String>): String {
    val top = args[0]
    val sub = args.getOrNull(1)
    return when (top) {
        "provider" ->
            "Error: 'kodex provider' has been removed. Use 'kodex llm' instead."
        "shell" -> when (sub) {
            "list", "refresh", "add", "update", "remove" ->
                "Error: 'kodex shell $sub' has been removed. Use 'kodex script $sub' instead."
            else ->
                "Error: 'kodex shell' has been removed. Use 'kodex script (list | refresh | add | update | remove)' instead."
        }
        "terminal" -> when (sub) {
            "spawn" ->
                "Error: 'kodex terminal spawn' has been removed. Use 'kodex script spawn' instead (use --interpreter instead of --shell)."
            "list" ->
                "Error: 'kodex terminal list' has been removed. Use 'kodex script runs' instead."
            "details", "read", "write", "kill" ->
                "Error: 'kodex terminal $sub' has been removed. Use 'kodex script $sub' instead."
            else ->
                "Error: 'kodex terminal' has been removed. Use 'kodex script (spawn | runs | details | read | write | kill)' instead."
        }
        else -> "Error: 'kodex $top' has been removed. Use 'kodex script' instead."
    }
}

private fun formatPosixCliWord(word: String): String =
    if (word.isNotEmpty() && word.all(Char::isPosixBareWordChar)) word
    else "'${word.replace("'", "'\\''")}'"

private fun Char.isPosixBareWordChar(): Boolean =
    this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' || this in "_@%+=:,./-"

private fun CommandInvocation<CliSyntax>.projectArguments(): CliArguments {
    val byName = optionInvocations.entries.associateBy { (option, _) ->
        option.names.firstOrNull { it.startsWith("--") }
    }
    val values = buildMap {
        for (option in command.optionSpecs) {
            val uses = byName[option.name]?.value ?: continue
            requireSyntax(option.repeatable || uses.size == 1) { "${option.name} cannot be repeated." }
            put(option.name, if (option.value == null) listOf("") else uses.flatMap { it.values })
        }
    }
    return CliArguments(argumentInvocations.flatMap { it.values }, values)
}
