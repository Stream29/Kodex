package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.usage.contract.CliNamespace
import io.github.stream29.kodex.cli.usage.contract.cliTopLevelNamespaces
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

public actual fun parseCloudBackendUrl(value: String): String = normalizeCloudBackendUrl(value)

internal suspend fun dispatchCli(
    arguments: List<String>,
    output: (message: String, error: Boolean) -> Unit,
    remote: CliRemote,
    remoteOutput: (text: String, error: Boolean) -> Boolean,
    execute: suspend (LocalCliCommand) -> Int,
): Int {
    val first = arguments.firstOrNull()
    if (first == null || arguments.size == 1 && (first == "--help" || first == "-h")) {
        val help = StringBuilder()
        val status = try {
            withTimeoutOrNull(1_750L) {
                remote.execute(listOf("--help")) { text, error ->
                    if (!error) help.append(text)
                    true
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (status == 0 && help.isNotBlank()) {
            remoteOutput("${help.trimEnd()}\n\n${LocalCliContract.renderLocalCommands()}\n", false)
        } else output(LocalCliContract.renderOfflineRootHelp(), false)
        return 0
    }
    if (first.startsWith('-')) {
        output("Unsupported root option. Run 'kodex --help' or configure credentials with 'kodex config login'.", true)
        return 2
    }
    return when (cliTopLevelNamespaces[first]) {
        CliNamespace.Launcher -> {
            output("Use the installed Kodex launcher to manage cached executables (kodex launcher --help).", false)
            0
        }
        CliNamespace.Local -> when (val parsed = LocalCliContract.parse(arguments)) {
            is LocalCliParseResult.Help -> { output(parsed.text, false); 0 }
            is LocalCliParseResult.UsageError -> { output(parsed.text, true); parsed.exitCode }
            is LocalCliParseResult.ParsedCommand -> execute(parsed.command)
        }
        CliNamespace.RemoteStatic, CliNamespace.DynamicMcp, null -> remote.execute(arguments, remoteOutput)
    }
}
