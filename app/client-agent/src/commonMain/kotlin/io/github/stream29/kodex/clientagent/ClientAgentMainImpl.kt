package io.github.stream29.kodex.clientagent

import com.github.ajalt.clikt.core.BaseCliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.long
import com.github.ajalt.clikt.parsers.CommandLineParser
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlin.system.exitProcess

public actual fun main(args: Array<String>) {
    val exitCode = runBlocking {
        runClientAgentCli(args.asList())
    }
    if (exitCode != 0) exitProcess(exitCode)
}

public actual suspend fun runClientAgentCli(
    args: List<String>,
    output: (message: String, error: Boolean) -> Unit,
): Int {
    val root = KodexAgentRootCommand()
    var selected: KodexAgentLeafCommand? = null
    try {
        CommandLineParser.parseAndRun(root, args) { invoked ->
            when (invoked) {
                is KodexAgentRootCommand -> {
                    if (invoked.currentContext.invokedSubcommand == null) {
                        throw PrintHelpMessage(invoked.currentContext)
                    }
                }
                is KodexAgentLeafCommand -> {
                    selected = invoked
                }
            }
        }
    } catch (error: CliktError) {
        root.getFormattedHelp(error)?.let { helpText ->
            output(helpText, if (error is PrintHelpMessage) error.error else error.printError)
        }
        return error.statusCode
    }

    val leaf = selected ?: return 0
    return try {
        when (leaf) {
            is RegisterAgentCommand -> executeRegisterCommand(leaf, output)
            is RunAgentCommand -> executeRunCommand(leaf, output)
        }
    } catch (failure: IllegalArgumentException) {
        output("Error: ${failure.message}", true)
        1
    } catch (failure: IllegalStateException) {
        output("Error: ${failure.message}", true)
        1
    }
}

private suspend fun executeRegisterCommand(
    command: RegisterAgentCommand,
    output: (message: String, error: Boolean) -> Unit,
): Int {
    val configPath = command.configPath?.let(::Path) ?: defaultClientAgentConfigFile()
    val config = buildConfigFromOptions(
        base = null,
        backendUrl = command.backendUrl,
        token = command.token,
        envId = command.envId,
        displayName = command.displayName,
        expectedBackendInstanceId = command.expectedBackendInstanceId,
        hostname = command.hostname,
        allowInsecureLoopback = command.allowInsecureLocal,
        reconnectDelayMillis = command.reconnectDelayMillis,
        agentConfigFile = configPath,
    )
    ClientAgentConfigStore.save(configPath, config)
    output(
        "Registered Client Agent environment '${config.environmentId}' (${config.displayName}) at $configPath",
        false,
    )
    return 0
}

private suspend fun executeRunCommand(
    command: RunAgentCommand,
    output: (message: String, error: Boolean) -> Unit,
): Int = coroutineScope {
    val explicitConfigPath = command.configPath?.let(::Path)
    val defaultConfigPath = defaultClientAgentConfigFile()
    val baseConfig = when {
        explicitConfigPath != null -> ClientAgentConfigStore.load(explicitConfigPath)
        SystemCoroutineFileSystem.exists(defaultConfigPath) &&
            (command.backendUrl == null || command.token == null || command.envId == null || command.displayName == null) -> {
            ClientAgentConfigStore.load(defaultConfigPath)
        }
        else -> null
    }
    val config = buildConfigFromOptions(
        base = baseConfig,
        backendUrl = command.backendUrl,
        token = command.token,
        envId = command.envId,
        displayName = command.displayName,
        expectedBackendInstanceId = command.expectedBackendInstanceId,
        hostname = command.hostname,
        allowInsecureLoopback = command.allowInsecureLocal || (baseConfig?.allowInsecureLoopback == true),
        reconnectDelayMillis = command.reconnectDelayMillis ?: baseConfig?.reconnectDelayMillis ?: 1_000L,
        agentConfigFile = explicitConfigPath ?: baseConfig?.agentConfigFile,
    )

    val daemon = ClientAgentDaemon(config)
    daemon.start()
    try {
        val terminal = daemon.state.first { state ->
            state is ClientAgentSessionState.Rejected || state is ClientAgentSessionState.Closed
        }
        when (terminal) {
            is ClientAgentSessionState.Rejected -> {
                output("Handshake rejected (${terminal.code}): ${terminal.message}", true)
                1
            }
            is ClientAgentSessionState.Closed -> 0
            else -> 0
        }
    } finally {
        daemon.shutdown("cli-exit")
    }
}

private fun buildConfigFromOptions(
    base: ClientAgentConfig?,
    backendUrl: String?,
    token: String?,
    envId: String?,
    displayName: String?,
    expectedBackendInstanceId: String?,
    hostname: String?,
    allowInsecureLoopback: Boolean,
    reconnectDelayMillis: Long,
    agentConfigFile: Path?,
): ClientAgentConfig {
    val resolvedBackendUrl = backendUrl
        ?: base?.backendUrl
        ?: environmentVariable("KODEX_AGENT_BACKEND_URL")?.trim()?.takeIf(String::isNotEmpty)
        ?: throw IllegalArgumentException("Missing --backend-url (or KODEX_AGENT_BACKEND_URL / --config).")
    val resolvedToken = token
        ?: base?.token
        ?: environmentVariable("KODEX_AGENT_TOKEN")?.trim()?.takeIf(String::isNotEmpty)
        ?: throw IllegalArgumentException("Missing --token (or KODEX_AGENT_TOKEN / --config).")
    val resolvedEnvId = envId
        ?: base?.environmentId?.value
        ?: environmentVariable("KODEX_AGENT_ENV_ID")?.trim()?.takeIf(String::isNotEmpty)
        ?: throw IllegalArgumentException("Missing --env-id (or KODEX_AGENT_ENV_ID / --config).")
    val resolvedDisplayName = displayName
        ?: base?.displayName
        ?: environmentVariable("KODEX_AGENT_NAME")?.trim()?.takeIf(String::isNotEmpty)
        ?: throw IllegalArgumentException("Missing --name (or KODEX_AGENT_NAME / --config).")
    val resolvedExpectedBackendId = expectedBackendInstanceId?.let(::BackendInstanceId)
        ?: base?.expectedBackendInstanceId

    return ClientAgentConfig(
        backendUrl = resolvedBackendUrl,
        token = resolvedToken,
        environmentId = EnvironmentId(resolvedEnvId),
        displayName = resolvedDisplayName,
        expectedBackendInstanceId = resolvedExpectedBackendId,
        hostname = hostname ?: base?.hostname ?: defaultHostname(),
        osPlatform = base?.osPlatform ?: currentOsPlatform(),
        capabilities = base?.capabilities ?: defaultClientAgentCapabilities(),
        allowInsecureLoopback = allowInsecureLoopback,
        reconnectDelayMillis = reconnectDelayMillis,
        localMcpServers = base?.localMcpServers ?: emptyMap(),
        agentConfigFile = agentConfigFile,
    )
}

private sealed class KodexAgentCommand(
    name: String,
) : BaseCliktCommand<KodexAgentCommand>(name = name)

private sealed class KodexAgentLeafCommand(
    name: String,
    private val helpText: String,
) : KodexAgentCommand(name = name) {
    override fun help(context: Context): String = helpText
}

private class KodexAgentRootCommand : KodexAgentCommand(name = "kodex-agent") {
    init {
        context { helpOptionNames = setOf("-h", "--help") }
        subcommands(RunAgentCommand(), RegisterAgentCommand())
    }

    override fun help(context: Context): String =
        "Kodex Client Agent daemon: host local PTY/Shell, filesystem, context, local MCP, and environment hooks."
}

private class RunAgentCommand : KodexAgentLeafCommand(
    name = "run",
    helpText = "Run the Client Agent outbound WebSocket daemon against a Kodex Cloud Backend.",
) {
    val backendUrl: String? by option("--backend-url", metavar = "URL", help = "Cloud Backend URL (https:// or wss://).")
    val token: String? by option("--token", metavar = "TOKEN", help = "EnvironmentAgent Bearer token.")
    val envId: String? by option("--env-id", metavar = "ID", help = "Registered environment identifier.")
    val displayName: String? by option("--name", metavar = "NAME", help = "Human-readable environment display name.")
    val expectedBackendInstanceId: String? by option("--backend-id", metavar = "ID", help = "Expected backend instance ID.")
    val hostname: String? by option("--hostname", metavar = "HOST", help = "Override reported hostname.")
    val configPath: String? by option("--config", metavar = "PATH", help = "Path to agent.yml configuration file.")
    val allowInsecureLocal: Boolean by option("--allow-insecure-local", help = "Allow ws:// or http:// on loopback hosts.").flag(default = false)
    val reconnectDelayMillis: Long? by option("--reconnect-delay-ms", metavar = "MS", help = "Reconnect backoff delay in milliseconds.").long()
}

private class RegisterAgentCommand : KodexAgentLeafCommand(
    name = "register",
    helpText = "Save Client Agent registration configuration to agent.yml.",
) {
    val backendUrl: String? by option("--backend-url", metavar = "URL", help = "Cloud Backend URL (https:// or wss://).")
    val token: String? by option("--token", metavar = "TOKEN", help = "EnvironmentAgent Bearer token.")
    val envId: String? by option("--env-id", metavar = "ID", help = "Registered environment identifier.")
    val displayName: String? by option("--name", metavar = "NAME", help = "Human-readable environment display name.")
    val expectedBackendInstanceId: String? by option("--backend-id", metavar = "ID", help = "Expected backend instance ID.")
    val hostname: String? by option("--hostname", metavar = "HOST", help = "Override reported hostname.")
    val configPath: String? by option("--config", metavar = "PATH", help = "Path to agent.yml configuration file.")
    val allowInsecureLocal: Boolean by option("--allow-insecure-local", help = "Allow ws:// or http:// on loopback hosts.").flag(default = false)
    val reconnectDelayMillis: Long by option("--reconnect-delay-ms", metavar = "MS", help = "Reconnect backoff delay in milliseconds.").long().default(1_000L)
}
