package io.github.stream29.kodex.cli.contract

import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parsers.CommandInvocation
import com.github.ajalt.clikt.parsers.CommandLineParser

internal fun parseCliContract(args: List<String>, dynamicCommands: List<DynamicMcpCommand>?): CliParseResult {
    val top = args.firstOrNull()
    val inferred = top?.takeIf {
        dynamicCommands == null && it.isNotBlank() && !it.startsWith('-') && it !in staticTopLevelNames
    }?.let { DynamicMcpCommand(it, "Invoke a published MCP tool or list the server's tools.") }
    val root = cliTree(dynamicCommands, inferred)
    val namespace = root.registeredSubcommands().firstOrNull { it.commandName == top }?.namespace
        ?: top?.takeIf { it.isNotBlank() && !it.startsWith('-') }?.let { CliNamespace.DynamicMcp }
    val invoked = mutableListOf<CliSyntax>()
    return try {
        val parse = CommandLineParser.parseAndRun(root, args) { invoked += it }
        val node = invoked.last()
        try {
            val chain = invocationChain(parse.invocation)
            if (node.group) return formattedHelp(root, PrintHelpMessage(node.currentContext))
            val arguments = chain.last().projectArguments()
            if (node.namespace == CliNamespace.RemoteStatic) {
                arguments.option("--agent")?.let { raw ->
                    requireSyntax(raw.toIntOrNull()?.let { it >= 0 } == true) { "Invalid --agent ID." }
                }
            }
            val leaf = node.leaf
            val command = if (leaf != null) {
                leaf.validate(arguments)
                arguments.nonBlank("--file")
                CliCommand.Static(leaf.id)
            } else {
                val tool = arguments.positionals.singleOrNull()
                arguments.exclusive("--json", "--file")
                arguments.nonBlank("--file")
                requireSyntax(tool != null || node.optionSpecs.none { arguments.flag(it.name) }) {
                    "Specify a TOOL before tool options."
                }
                CliCommand.DynamicMcp(checkNotNull(node.dynamic).name, tool)
            }
            CliParseResult.ParsedCommand(command, arguments)
        } catch (error: UsageError) {
            if (error.context == null) error.context = node.currentContext
            throw error
        }
    } catch (error: PrintHelpMessage) {
        if (error.context?.command == root && args.size > 1) {
            val usage = UsageError("Unexpected extra arguments after help option.").also { it.context = error.context }
            return CliParseResult.UsageError(root.getFormattedHelp(usage).orEmpty(), namespace = null)
        }
        val dynamic = (error.context?.command as? CliSyntax)?.dynamic
        val dynamicTarget = dynamic?.let { server ->
            val tool = try {
                CommandLineParser.parse(root, args).invocation.subcommandInvocations.singleOrNull()
                    ?.takeIf { it.command.dynamic != null }
                    ?.argumentInvocations?.flatMap { it.values }?.singleOrNull()
            } catch (_: CliktError) {
                null
            }
            CliCommand.DynamicMcp(server.name, tool)
        }
        formattedHelp(root, error, dynamicTarget)
    } catch (error: CliktError) {
        val text = root.getFormattedHelp(error).orEmpty()
        CliParseResult.UsageError(text, namespace)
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
        name = server,
        summary = summary.ifBlank { "Invoke tools published by MCP server '$server'." },
        namespace = CliNamespace.DynamicMcp,
        children = toolNodes,
    )
    val root = CliSyntax("kodex", RootSummary, children = listOf(serverNode))
    return formatSyntaxHelp(root, listOf(server, "--help"))
}

internal fun renderDynamicToolHelp(server: String, tool: DynamicMcpTool): String {
    val summary = tool.summary.ifBlank { "Invoke MCP tool '${tool.name}' on '$server'." }
    val epilog = tool.inputSchemaJson?.takeIf { it.isNotBlank() }?.let { "Input JSON Schema:\n$it" }.orEmpty()
    if (tool.name.startsWith('-')) {
        val standalone = CliSyntax(
            name = "kodex $server ${tool.name}",
            summary = summary,
            namespace = CliNamespace.DynamicMcp,
            options = DynamicOptions,
            epilog = epilog,
        )
        return formatSyntaxHelp(standalone, listOf("--help"))
    }
    val toolNode = CliSyntax(
        name = tool.name,
        summary = summary,
        namespace = CliNamespace.DynamicMcp,
        options = DynamicOptions,
        epilog = epilog,
    )
    val serverNode = CliSyntax(
        name = server,
        summary = "",
        namespace = CliNamespace.DynamicMcp,
        children = listOf(toolNode),
    )
    val root = CliSyntax("kodex", RootSummary, children = listOf(serverNode))
    return formatSyntaxHelp(root, listOf(server, tool.name, "--help"))
}

private fun formatSyntaxHelp(root: CliSyntax, args: List<String>): String =
    try {
        CommandLineParser.parseAndRun(root, args) {}
        ""
    } catch (error: PrintHelpMessage) {
        root.getFormattedHelp(error).orEmpty()
    }

private fun formattedHelp(
    root: CliSyntax,
    error: PrintHelpMessage,
    dynamicTarget: CliCommand.DynamicMcp? = null,
): CliParseResult.Help =
    CliParseResult.Help(root.getFormattedHelp(error).orEmpty(), error.context?.command == root, dynamicTarget)

private fun invocationChain(root: CommandInvocation<CliSyntax>): List<CommandInvocation<CliSyntax>> =
    generateSequence(root) { it.subcommandInvocations.singleOrNull() }.toList()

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
