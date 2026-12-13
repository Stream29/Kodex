package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.parsers.CommandLineParser

public actual fun parseCloudBackendUrl(value: String): String = normalizeCloudBackendUrl(value)

internal suspend fun dispatchCli(
    arguments: List<String>,
    output: (message: String, error: Boolean) -> Unit,
    forward: suspend (List<String>) -> Int,
    execute: suspend (KodexLeafCommand) -> Int,
): Int {
    val name = arguments.firstOrNull()
    if (name != null && name !in setOf("tui", "web", "app", "config", "daemon")) {
        return forward(arguments)
    }

    val command = KodexCommand()
    val group = command.registeredSubcommands().firstOrNull { it.commandName == name } as? KodexGroupCommand
    val verb = arguments.getOrNull(1)
    if (group != null && verb != null && verb !in setOf("-h", "--help") && verb !in group.registeredSubcommandNames()) {
        return forward(arguments)
    }
    val localArguments = if (group != null && verb == null) arguments + "--help" else arguments
    var selected: KodexLeafCommand? = null
    try {
        CommandLineParser.parseAndRun(command, localArguments) { invoked ->
            when (invoked) {
                is KodexGroupCommand -> if (invoked.currentContext.invokedSubcommand == null) {
                    throw PrintHelpMessage(invoked.currentContext)
                }
                is KodexLeafCommand -> {
                    invoked.validate()
                    selected = invoked
                }
            }
        }
    } catch (failure: CliktError) {
        val emptyHelp = arguments.isEmpty() && failure is PrintHelpMessage
        command.getFormattedHelp(failure)?.let { message ->
            output(message, !emptyHelp && failure.printError)
        }
        return if (emptyHelp) 0 else failure.statusCode
    }
    return execute(checkNotNull(selected))
}

internal class ForwardedCliInvocation(
    val args: List<String>,
    val backend: CliBackendTarget?,
    val imagePaths: List<String>,
)

/** Only transport flags and the image file bridge are interpreted on the client. */
internal fun splitCliInvocation(arguments: List<String>): ForwardedCliInvocation {
    val args = mutableListOf<String>()
    val paths = mutableListOf<String>()
    var backendUrl: String? = null
    var token: String? = null
    var imageHelp = false
    var index = 0
    while (index < arguments.size) {
        val arg = arguments[index++]
        val name = arg.substringBefore('=')
        fun optionValue(): String? {
            if ('=' in arg) return arg.substringAfter('=')
            val next = arguments.getOrNull(index) ?: return null
            if (next == "--" || next.substringBefore('=') in setOf("--backend-url", "--token")) return null
            index++
            return next
        }
        when {
            arg == "--" -> {
                args.addAll(arguments.subList(index - 1, arguments.size))
                break
            }
            name == "--backend-url" -> backendUrl = requireNotNull(optionValue()) { "--backend-url requires a value." }
            name == "--token" -> token = requireNotNull(optionValue()) { "--token requires a value." }
            args.firstOrNull() == "image" -> {
                args += arg
                when (name) {
                    "-h", "--help" -> imageHelp = true
                    "-i", "--image", "-p", "--prompt", "-a", "--agent", "--frame-count", "--frame-duration-ms" -> {
                        val value = optionValue()
                        if (value != null) {
                            if ('=' !in arg) args += value
                            if (name == "-i" || name == "--image") paths += value
                        }
                    }
                    else -> if (arg.startsWith("-i") && !arg.startsWith("--")) paths += arg.drop(2)
                }
            }
            else -> args += arg
        }
    }
    val target = if (backendUrl == null && token == null) null else CliBackendTarget(backendUrl, token)
    return ForwardedCliInvocation(args, target, if (imageHelp) emptyList() else paths)
}
