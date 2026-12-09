package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parsers.CommandLineParser
import io.github.stream29.kodex.mcp.contract.ReservedMcpServerNames
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json

@OptIn(ExperimentalSerializationApi::class)
public actual val CliToolJson: Json = Json {
    ignoreUnknownKeys = false
    explicitNulls = false
}

public actual fun parseCloudBackendUrl(value: String): String = normalizeCloudBackendUrl(value)

private fun retiredCommandDiagnostic(token: String): String? = when (token) {
    "backend" ->
        "Command 'kodex backend' has been retired: the local Native SQLite backend has been removed in favor of 'kodex-cloud-backend'. " +
            "Run kodex-cloud-backend and configure credentials with 'kodex config login --backend-url <url> --token <token>', " +
            "pass '--backend-url <url> --token <token>', or set $KodexBackendUrlEnvironmentVariable and $KodexBackendTokenEnvironmentVariable."
    "auth" ->
        "Command 'kodex auth' has been replaced by 'kodex provider' (list, login, add-codex-api, update, delete, test, routing, models refresh)."
    else -> null
}

public actual suspend fun dispatchCli(
    arguments: List<String>,
    output: (message: String, error: Boolean) -> Unit,
    withMcpDomains: suspend (
        target: CliBackendTarget?,
        block: suspend (List<McpServerDomainCommand>) -> Int,
    ) -> Int,
    execute: suspend (KodexLeafCommand) -> Int,
): Int = dispatchCliWithEnvironment(arguments, output, ::environmentVariable, withMcpDomains, execute)

internal suspend fun dispatchCliWithEnvironment(
    arguments: List<String>,
    output: (message: String, error: Boolean) -> Unit,
    env: (String) -> String?,
    withMcpDomains: suspend (
        target: CliBackendTarget?,
        block: suspend (List<McpServerDomainCommand>) -> Int,
    ) -> Int,
    execute: suspend (KodexLeafCommand) -> Int,
): Int {
    val firstToken = arguments.firstOrNull()
    if (firstToken != null) {
        retiredCommandDiagnostic(firstToken)?.let { message ->
            output(message, true)
            return 1
        }
    }

    val baseCommand = KodexCommand()
    val needsDynamicMcp =
        firstToken != null &&
            !firstToken.startsWith("-") &&
            !firstToken.startsWith("@") &&
            firstToken !in ReservedMcpServerNames
    if (!needsDynamicMcp) {
        return parseAndExecuteCli(baseCommand, emptyList(), arguments, output, env, execute)
    }

    val target = try {
        val helpRequested = "-h" in arguments || "--help" in arguments
        try {
            extractDynamicBackendTarget(arguments.drop(1))
        } catch (error: UsageError) {
            if (helpRequested) null else throw error
        }
    } catch (failure: CliktError) {
        baseCommand.getFormattedHelp(failure)?.let { message ->
            output(message, if (failure is PrintHelpMessage) failure.error else failure.printError)
        }
        return failure.statusCode
    }

    return withMcpDomains(target) { mcpDomains ->
        parseAndExecuteCli(baseCommand, mcpDomains, arguments, output, env, execute)
    }
}

private suspend fun parseAndExecuteCli(
    baseCommand: KodexCommand,
    mcpDomains: List<McpServerDomainCommand>,
    arguments: List<String>,
    output: (message: String, error: Boolean) -> Unit,
    env: (String) -> String?,
    execute: suspend (KodexLeafCommand) -> Int,
): Int {
    val command = if (mcpDomains.isEmpty()) baseCommand else KodexCommand(mcpDomains)
    var selected: KodexLeafCommand? = null
    try {
        CommandLineParser.parseAndRun(command, arguments) { invoked ->
            when (invoked) {
                is KodexGroupCommand -> {
                    if (invoked.currentContext.invokedSubcommand == null) {
                        throw PrintHelpMessage(invoked.currentContext)
                    }
                }
                is KodexLeafCommand -> {
                    invoked.validate()
                    validateAskInput(invoked, env)
                    selected = invoked
                }
            }
        }
    } catch (failure: CliktError) {
        val isGroupEmptyHelp = failure is PrintHelpMessage && failure.context?.command is KodexGroupCommand
        command.getFormattedHelp(failure)?.let { message ->
            val isError = when {
                isGroupEmptyHelp -> false
                failure is PrintHelpMessage -> failure.error
                else -> failure.printError
            }
            output(message, isError)
        }
        return if (isGroupEmptyHelp) 0 else failure.statusCode
    }

    val leaf = checkNotNull(selected) { "No CLI leaf command selected." }
    return execute(leaf)
}

internal fun collectToolListLines(
    command: KodexCliCommand,
    prefix: String = command.commandName,
): List<String> = when (command) {
    is KodexLeafCommand -> if (command.isToolCommand) {
        listOf(formatToolListLine(prefix, command.summary))
    } else {
        emptyList()
    }
    is KodexGroupCommand -> if (command.isToolGroup || command is KodexCommand) {
        command.registeredSubcommands().filterIsInstance<KodexCliCommand>().flatMap { child ->
            collectToolListLines(child, "$prefix ${child.commandName}")
        }
    } else {
        emptyList()
    }
}

internal fun formatToolListLine(command: String, summary: String): String =
    "$command\t${summary.replace(Regex("[\\r\\n\\t]+"), " ").trim()}"

private fun parseDynamicBackendUrlOption(raw: String): String =
    try {
        parseCloudBackendUrl(raw)
    } catch (e: IllegalArgumentException) {
        throw UsageError(e.message ?: "Invalid --backend-url", paramName = "--backend-url")
    }

private fun parseDynamicBackendTokenOption(raw: String): String =
    try {
        validateBackendTokenValue(raw)
    } catch (e: IllegalArgumentException) {
        throw UsageError(e.message ?: "Invalid --token", paramName = "--token")
    }

private fun extractDynamicBackendTarget(tokens: List<String>): CliBackendTarget? {
    var backendUrl: String? = null
    var token: String? = null
    var index = 0
    while (index < tokens.size) {
        val tokenArg = tokens[index]
        if (tokenArg == "--") break
        when {
            tokenArg == "--backend-url" -> {
                val raw = tokens.getOrNull(++index)
                    ?: throw UsageError("option --backend-url requires a value", paramName = "--backend-url")
                backendUrl = parseDynamicBackendUrlOption(raw)
            }
            tokenArg.startsWith("--backend-url=") -> {
                backendUrl = parseDynamicBackendUrlOption(tokenArg.substringAfter("--backend-url="))
            }
            tokenArg == "--token" -> {
                val raw = tokens.getOrNull(++index)
                    ?: throw UsageError("option --token requires a value", paramName = "--token")
                token = parseDynamicBackendTokenOption(raw)
            }
            tokenArg.startsWith("--token=") -> {
                token = parseDynamicBackendTokenOption(tokenArg.substringAfter("--token="))
            }
        }
        index++
    }
    return if (backendUrl == null && token == null) null else CliBackendTarget(backendUrl = backendUrl, token = token)
}
