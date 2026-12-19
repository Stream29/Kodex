package io.github.stream29.kodex.cli.contract

import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parsers.CommandInvocation
import com.github.ajalt.clikt.parsers.CommandLineParser

internal actual fun parseCliContract(args: List<String>, dynamicCommands: List<DynamicMcpCommand>?): CliParseResult {
    // The probe stops interpreting options after the first operand. Clikt, not an argv scan,
    // consumes the values of root options and locates the first word of the command path.
    val top = if (args.isEmpty()) null else CommandLineParser.parse(cliRootProbe(), args).invocation
        .argumentInvocations.firstOrNull()?.values?.firstOrNull()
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
            val backend = resolveBackend(chain)
            if (node.group) return formattedHelp(root, PrintHelpMessage(node.currentContext), backend)
            val arguments = chain.last().projectArguments()
            if (node.namespace == CliNamespace.RemoteStatic) {
                arguments.option("--agent")?.let { raw ->
                    requireSyntax(raw.toIntOrNull()?.let { it >= 0 } == true) { "Invalid --agent ID." }
                }
            }
            val leaf = node.leaf
            val command = if (leaf != null) {
                leaf.validate(arguments, backend)
                CliCommand.Static(leaf.id)
            } else {
                val tool = arguments.positionals.singleOrNull()
                arguments.exclusive("--json", "--stdin")
                requireSyntax(tool != null || node.optionSpecs.none { arguments.flag(it.name) }) {
                    "Specify a TOOL before tool options."
                }
                CliCommand.DynamicMcp(checkNotNull(node.dynamic).name, tool)
            }
            val stdinSpec = if (arguments.flag("--stdin")) leaf?.stdin ?: DynamicStdin else null
            CliParseResult.ParsedCommand(command, arguments, backend, stdinSpec, remoteArgv(command, arguments, node.optionSpecs))
        } catch (error: UsageError) {
            if (error.context == null) error.context = node.currentContext
            throw error
        }
    } catch (error: PrintHelpMessage) {
        val chain = recoverInvocationChain(root, args)
        val backend = chain?.let(::resolveBackendOrNull)
        val dynamic = (error.context?.command as? CliSyntax)?.dynamic
        val dynamicTarget = dynamic?.let { server ->
            val tool = chain?.lastOrNull()?.takeIf { it.command.dynamic != null }
                ?.argumentInvocations?.flatMap { it.values }?.singleOrNull()
            CliCommand.DynamicMcp(server.name, tool)
        }
        formattedHelp(root, error, backend, dynamicTarget)
    } catch (error: CliktError) {
        val text = root.getFormattedHelp(error).orEmpty()
        val backend = recoverInvocationChain(root, args)?.let(::resolveBackendOrNull)
        CliParseResult.UsageError(text, namespace, backend = backend)
    }
}

internal actual fun renderDynamicServerHelp(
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

internal actual fun renderDynamicToolHelp(server: String, tool: DynamicMcpTool): String {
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
    backend: CliBackendOptions? = null,
    dynamicTarget: CliCommand.DynamicMcp? = null,
): CliParseResult.Help =
    CliParseResult.Help(root.getFormattedHelp(error).orEmpty(), error.context?.command == root, backend, dynamicTarget)

private fun invocationChain(root: CommandInvocation<CliSyntax>): List<CommandInvocation<CliSyntax>> =
    generateSequence(root) { it.subcommandInvocations.singleOrNull() }.toList()

// Eager help and faulty invocations can stop Clikt before it returns a finalized result.
private fun recoverInvocationChain(root: CliSyntax, args: List<String>): List<CommandInvocation<CliSyntax>>? =
    try {
        invocationChain(CommandLineParser.parse(root, args).invocation)
    } catch (_: CliktError) {
        null
    }

private fun resolveBackendOrNull(chain: List<CommandInvocation<CliSyntax>>): CliBackendOptions? =
    try {
        resolveBackend(chain)
    } catch (_: UsageError) {
        null
    }

private fun resolveBackend(chain: List<CommandInvocation<CliSyntax>>): CliBackendOptions? {
    var backendUrl: String? = null
    var token: String? = null
    for (invocation in chain) {
        for ((option, uses) in invocation.optionInvocations) {
            val global = option.names.firstOrNull { it in CloudBackendOptions.names } ?: continue
            val raw = uses.singleOrNull()?.values?.singleOrNull() ?: throw UsageError(
                "$global requires exactly one value here.",
            ).also {
                it.context = invocation.command.currentContext
            }
            if (global == "--backend-url") backendUrl = raw else token = raw
        }
    }
    requireSyntax(backendUrl?.isNotBlank() != false) { "--backend-url must not be blank." }
    requireSyntax(token == null || token.isNotBlank() && token.none { it <= ' ' || it == '\u007f' }) {
        "--token must be non-blank and must not contain whitespace or control characters."
    }
    return if (backendUrl == null && token == null) null else CliBackendOptions(backendUrl, token)
}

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

private fun remoteArgv(command: CliCommand, args: CliArguments, options: List<CliOption>): List<String> {
    val path = when (command) {
        is CliCommand.Static -> {
            if (command.namespace != CliNamespace.RemoteStatic) return emptyList()
            command.id.path
        }
        is CliCommand.DynamicMcp -> listOf(command.server)
    }
    return buildList {
        addAll(path)
        for (option in options) {
            if (!args.flag(option.name)) continue
            // The equals form protects value words such as --help, --, or --token.
            if (option.value == null) add(option.name)
            else args.values(option.name).forEach { add("${option.name}=$it") }
        }
        if (args.positionals.isNotEmpty()) {
            add("--")
            addAll(args.positionals)
        }
    }
}
