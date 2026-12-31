package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.tool.spawnterminal.KodexAgentIdEnvironmentVariable
import io.github.stream29.kodex.tool.spawnterminal.KodexInvocationIdEnvironmentVariable

internal const val DefaultRootHelpReadBudgetMillis: Long = 1_750L

internal class CliRemote(
    protocolVersion: String,
    env: (String) -> String?,
    resolveBackend: suspend () -> CloudBackendConfig = { resolveCloudBackendConfig(env) },
    withInterrupt: suspend (suspend () -> Int) -> Int = { it() },
    currentWorkingDirectory: () -> String? = ::cliCurrentWorkingDirectory,
    private val businessDriver: CliBusinessDriver = CliBusinessDriver(
        protocolVersion = protocolVersion,
        env = env,
        resolveBackend = resolveBackend,
        withInterrupt = withInterrupt,
        currentWorkingDirectory = currentWorkingDirectory,
    ),
) {
    /**
     * Parses remote commands locally and executes migrated business leaves strictly over shared
     * HTTP business APIs.
     */
    suspend fun execute(args: List<String>, output: (text: String, error: Boolean) -> Boolean): Int =
        businessDriver.execute(args, output)

    /**
     * Fetches dynamic MCP servers via `G30` within [readBudgetMillis] (default 1.75s) and renders
     * root `--help` locally, moving initial HTTP 426 recovery strictly outside the read timeout budget (§3).
     *
     * Returns `null` on missing config, timeout, or non-fatal recovery/update failure so
     * `CliDispatch` renders local offline root help and exits `0`.
     * Propagates `CancellationException` and [CliReentryVerificationException].
     */
    suspend fun executeRootHelp(
        readBudgetMillis: Long = DefaultRootHelpReadBudgetMillis,
        output: (text: String, error: Boolean) -> Boolean,
    ): Int? = businessDriver.executeRootHelp(readBudgetMillis, output)
}

internal class CliContextHeaders(env: (String) -> String?) {
    val agentId: String? = env(KodexAgentIdEnvironmentVariable)
    val invocationId: String? = env(KodexInvocationIdEnvironmentVariable)
}
