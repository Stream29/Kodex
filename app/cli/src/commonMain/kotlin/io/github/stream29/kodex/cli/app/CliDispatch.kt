package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.contract.CliBackendOptions
import io.github.stream29.kodex.cli.contract.CliCommand
import io.github.stream29.kodex.cli.contract.CliContract
import io.github.stream29.kodex.cli.contract.CliNamespace
import io.github.stream29.kodex.cli.contract.CliParseResult
import io.github.stream29.kodex.cli.contract.StdinSpec

public actual fun parseCloudBackendUrl(value: String): String = normalizeCloudBackendUrl(value)

internal fun CliBackendOptions?.asHttpTarget(): CliBackendTarget? =
    this?.let { CliBackendTarget(it.backendUrl?.let(::parseCloudBackendUrl), it.token) }

internal val CliParseResult.ParsedCommand.staticId
    get() = (command as CliCommand.Static).id

internal suspend fun dispatchCli(
    arguments: List<String>,
    output: (message: String, error: Boolean) -> Unit,
    remote: CliRemote,
    readStdin: suspend (StdinSpec) -> String = ::readRequestedCliStdin,
    remoteOutput: (text: String, error: Boolean) -> Unit = output,
    execute: suspend (CliParseResult.ParsedCommand, String?) -> Int,
): Int = when (val parsed = CliContract.parse(arguments)) {
    is CliParseResult.Help -> {
        val target = parsed.dynamicTarget
        if (target != null) {
            val tool = target.tool
            val helpArgs = when {
                tool == null -> listOf(target.server, "--help")
                tool.startsWith('-') -> listOf(target.server, "--help", "--", tool)
                else -> listOf(target.server, tool, "--help")
            }
            remote.execute(helpArgs, parsed.backend, null, readStdin, remoteOutput)
        } else {
            val discovered = if (parsed.isRoot) remote.discover(parsed.backend) else null
            output(if (discovered == null) parsed.text else CliContract.renderRootHelp(discovered), false)
            0
        }
    }
    is CliParseResult.UsageError -> {
        val retryStatus = when (parsed.namespace) {
            CliNamespace.Local, CliNamespace.Launcher -> null
            CliNamespace.RemoteStatic, CliNamespace.DynamicMcp, null -> remote.retryIfOutdated(parsed.backend)
        }
        retryStatus ?: run {
            output(parsed.text, true)
            parsed.exitCode
        }
    }
    is CliParseResult.ParsedCommand -> when (parsed.command.namespace) {
        CliNamespace.Local -> execute(parsed, parsed.stdinSpec?.let { readStdin(it) })
        CliNamespace.Launcher -> {
            // The bootstrap owns launcher actions; a standalone core has no bootstrap to manage.
            output("Use the installed Kodex launcher to manage cached executables (kodex launcher --help).", false)
            0
        }
        CliNamespace.RemoteStatic, CliNamespace.DynamicMcp ->
            remote.execute(parsed.remoteArgs, parsed.backend, parsed.stdinSpec, readStdin, remoteOutput)
    }
}
