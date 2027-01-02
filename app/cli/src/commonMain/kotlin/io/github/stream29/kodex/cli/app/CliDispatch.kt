package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.contract.CliContract
import io.github.stream29.kodex.cli.contract.CliParseResult
import io.github.stream29.kodex.cli.usage.contract.CliNamespace
import io.github.stream29.kodex.cli.usage.contract.cliTopLevelNamespaces
import io.github.stream29.kodex.cli.usage.contract.retiredCliTopLevelNames
import kotlinx.coroutines.CancellationException

public actual fun parseCloudBackendUrl(value: String): String = normalizeCloudBackendUrl(value)

internal suspend fun dispatchCli(
    arguments: List<String>,
    output: (message: String, error: Boolean) -> Unit,
    remote: CliRemote,
    remoteOutput: (text: String, error: Boolean) -> Boolean,
    launcherMaintenance: CliInstallationMaintenance = CliInstallationMaintenance(),
    execute: suspend (LocalCliCommand) -> Int,
): Int {
    val first = arguments.firstOrNull()
    if (first == null || arguments.size == 1 && (first == "--help" || first == "-h")) {
        val help = StringBuilder()
        val status = try {
            remote.executeRootHelp(DefaultRootHelpReadBudgetMillis) { text, error ->
                if (!error) help.append(text)
                true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (verificationFailure: CliReentryVerificationException) {
            throw verificationFailure
        } catch (_: Exception) {
            null
        }
        if (status == 0 && help.isNotBlank()) {
            if (!remoteOutput("${help.trimEnd()}\n\n${LocalCliContract.renderLocalCommands()}\n", false)) {
                return 1
            }
        } else output(LocalCliContract.renderOfflineRootHelp(), false)
        return 0
    }
    if (first.startsWith('-')) {
        output("Unsupported root option. Run 'kodex --help' or configure credentials with 'kodex config login'.", true)
        return 2
    }
    if (first in retiredCliTopLevelNames) {
        val retired = CliContract.parse(arguments, dynamicCommands = null) as CliParseResult.UsageError
        output(retired.text, true)
        return retired.exitCode
    }
    return when (cliTopLevelNamespaces[first]) {
        CliNamespace.Launcher -> launcherMaintenance.dispatch(
            arguments = arguments,
            output = output,
            rawStdout = { text -> remoteOutput(text, false) },
        )
        CliNamespace.Local -> when (val parsed = LocalCliContract.parse(arguments)) {
            is LocalCliParseResult.Help -> { output(parsed.text, false); 0 }
            is LocalCliParseResult.UsageError -> { output(parsed.text, true); parsed.exitCode }
            is LocalCliParseResult.ParsedCommand -> execute(parsed.command)
        }
        CliNamespace.RemoteStatic, CliNamespace.DynamicMcp, null -> remote.execute(arguments, remoteOutput)
    }
}
