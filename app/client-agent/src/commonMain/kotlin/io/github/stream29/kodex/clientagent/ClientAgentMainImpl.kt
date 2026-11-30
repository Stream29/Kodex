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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.io.files.Path

public actual suspend fun executeClientAgentRegister(
    options: ClientAgentDaemonOptions,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): Int {
    val effectiveEnv = env ?: ::environmentVariable
    return try {
        val configPath = options.configPath?.trim()?.takeIf(String::isNotEmpty)?.let(::Path)
            ?: defaultClientAgentConfigFile(effectiveEnv)
        val config = buildConfigFromOptions(
            base = null,
            backendUrl = options.backendUrl,
            token = options.token,
            envId = options.envId,
            displayName = options.displayName,
            expectedBackendInstanceId = options.expectedBackendInstanceId,
            hostname = options.hostname,
            allowInsecureLoopback = options.allowInsecureLocal,
            reconnectDelayMillis = options.reconnectDelayMillis ?: 1_000L,
            agentConfigFile = configPath,
            env = effectiveEnv,
        )
        ClientAgentConfigStore.save(configPath, config)
        output(
            "Registered Client Agent environment '${config.environmentId}' (${config.displayName}) at $configPath",
            false,
        )
        0
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalArgumentException) {
        output("Error: ${failure.message}", true)
        1
    } catch (failure: IllegalStateException) {
        output("Error: ${failure.message}", true)
        1
    }
}

public actual suspend fun executeClientAgentRun(
    options: ClientAgentDaemonOptions,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): Int {
    val effectiveEnv = env ?: ::environmentVariable
    return try {
        runDaemonLoop(options, output, effectiveEnv)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalArgumentException) {
        output("Error: ${failure.message}", true)
        1
    } catch (failure: IllegalStateException) {
        output("Error: ${failure.message}", true)
        1
    }
}

public actual suspend fun runClientAgentCli(
    args: List<String>,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): Int {
    val root = KodexDaemonRootCommand()
    var selected: KodexDaemonLeafCommand? = null
    try {
        CommandLineParser.parseAndRun(root, args) { invoked ->
            when (invoked) {
                is KodexDaemonRootCommand -> {
                    if (invoked.currentContext.invokedSubcommand == null) {
                        throw PrintHelpMessage(invoked.currentContext)
                    }
                }
                is KodexDaemonLeafCommand -> {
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

    return when (val leaf = selected ?: return 0) {
        is RegisterDaemonCommand -> executeClientAgentRegister(leaf.toOptions(), output, env)
        is RunDaemonCommand -> executeClientAgentRun(leaf.toOptions(), output, env)
    }
}

private suspend fun runDaemonLoop(
    options: ClientAgentDaemonOptions,
    output: (message: String, error: Boolean) -> Unit,
    env: (String) -> String?,
): Int = coroutineScope {
    val explicitConfigPath = options.configPath?.trim()?.takeIf(String::isNotEmpty)?.let(::Path)
    if (explicitConfigPath != null) {
        require(SystemCoroutineFileSystem.exists(explicitConfigPath)) {
            "Daemon config file does not exist: $explicitConfigPath"
        }
    }
    val defaultConfigPath = defaultClientAgentConfigFile(env)
    val baseConfig = when {
        explicitConfigPath != null -> ClientAgentConfigStore.load(explicitConfigPath)
        SystemCoroutineFileSystem.exists(defaultConfigPath) &&
            (options.backendUrl == null || options.token == null || options.envId == null || options.displayName == null) -> {
            ClientAgentConfigStore.load(defaultConfigPath)
        }
        else -> null
    }
    val config = buildConfigFromOptions(
        base = baseConfig,
        backendUrl = options.backendUrl,
        token = options.token,
        envId = options.envId,
        displayName = options.displayName,
        expectedBackendInstanceId = options.expectedBackendInstanceId,
        hostname = options.hostname,
        allowInsecureLoopback = options.allowInsecureLocal || (baseConfig?.allowInsecureLoopback == true),
        reconnectDelayMillis = options.reconnectDelayMillis ?: baseConfig?.reconnectDelayMillis ?: 1_000L,
        agentConfigFile = explicitConfigPath ?: baseConfig?.agentConfigFile,
        env = env,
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
    env: (String) -> String?,
): ClientAgentConfig {
    val resolvedBackendUrl = backendUrl
        ?: base?.backendUrl
        ?: env("KODEX_AGENT_BACKEND_URL")?.trim()?.takeIf(String::isNotEmpty)
        ?: throw IllegalArgumentException("Missing --backend-url (or KODEX_AGENT_BACKEND_URL / --config).")
    val resolvedToken = token
        ?: base?.token
        ?: env("KODEX_AGENT_TOKEN")?.trim()?.takeIf(String::isNotEmpty)
        ?: throw IllegalArgumentException("Missing --token (or KODEX_AGENT_TOKEN / --config).")
    val resolvedEnvId = envId
        ?: base?.environmentId?.value
        ?: env("KODEX_AGENT_ENV_ID")?.trim()?.takeIf(String::isNotEmpty)
        ?: throw IllegalArgumentException("Missing --env-id (or KODEX_AGENT_ENV_ID / --config).")
    val resolvedDisplayName = displayName
        ?: base?.displayName
        ?: env("KODEX_AGENT_NAME")?.trim()?.takeIf(String::isNotEmpty)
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

private sealed class KodexDaemonCliktCommand(
    name: String,
) : BaseCliktCommand<KodexDaemonCliktCommand>(name = name)

private sealed class KodexDaemonLeafCommand(
    name: String,
    private val helpText: String,
) : KodexDaemonCliktCommand(name = name) {
    override fun help(context: Context): String = helpText
    abstract fun toOptions(): ClientAgentDaemonOptions
}

private class KodexDaemonRootCommand : KodexDaemonCliktCommand(name = "daemon") {
    init {
        context { helpOptionNames = setOf("-h", "--help") }
        subcommands(RunDaemonCommand(), RegisterDaemonCommand())
    }

    override fun help(context: Context): String =
        "Kodex Client Agent daemon: host local PTY/Shell, filesystem, context, local MCP, and environment hooks."
}

private class RunDaemonCommand : KodexDaemonLeafCommand(
    name = "run",
    helpText = "Run the Client Agent outbound WebSocket daemon against a Kodex Cloud Backend.",
) {
    val backendUrl: String? by option("--backend-url", metavar = "URL", help = "Cloud Backend URL (https:// or wss://).")
    val token: String? by option("--token", metavar = "TOKEN", help = "EnvironmentAgent Bearer token.")
    val envId: String? by option("--env-id", metavar = "ID", help = "Registered environment identifier.")
    val displayName: String? by option("--name", metavar = "NAME", help = "Human-readable environment display name.")
    val expectedBackendInstanceId: String? by option("--backend-id", metavar = "ID", help = "Expected backend instance ID.")
    val hostname: String? by option("--hostname", metavar = "HOST", help = "Override reported hostname.")
    val configPath: String? by option("--config", metavar = "PATH", help = "Path to daemon.yml configuration file.")
    val allowInsecureLocal: Boolean by option("--allow-insecure-local", help = "Allow ws:// or http:// on loopback hosts.").flag(default = false)
    val reconnectDelayMillis: Long? by option("--reconnect-delay-ms", metavar = "MS", help = "Reconnect backoff delay in milliseconds.").long()

    override fun toOptions(): ClientAgentDaemonOptions = ClientAgentDaemonOptions(
        backendUrl = backendUrl,
        token = token,
        envId = envId,
        displayName = displayName,
        expectedBackendInstanceId = expectedBackendInstanceId,
        hostname = hostname,
        configPath = configPath,
        allowInsecureLocal = allowInsecureLocal,
        reconnectDelayMillis = reconnectDelayMillis,
    )
}

private class RegisterDaemonCommand : KodexDaemonLeafCommand(
    name = "register",
    helpText = "Save Client Agent registration configuration to ~/.kodex/daemon.yml.",
) {
    val backendUrl: String? by option("--backend-url", metavar = "URL", help = "Cloud Backend URL (https:// or wss://).")
    val token: String? by option("--token", metavar = "TOKEN", help = "EnvironmentAgent Bearer token.")
    val envId: String? by option("--env-id", metavar = "ID", help = "Registered environment identifier.")
    val displayName: String? by option("--name", metavar = "NAME", help = "Human-readable environment display name.")
    val expectedBackendInstanceId: String? by option("--backend-id", metavar = "ID", help = "Expected backend instance ID.")
    val hostname: String? by option("--hostname", metavar = "HOST", help = "Override reported hostname.")
    val configPath: String? by option("--config", metavar = "PATH", help = "Path to daemon.yml configuration file.")
    val allowInsecureLocal: Boolean by option("--allow-insecure-local", help = "Allow ws:// or http:// on loopback hosts.").flag(default = false)
    val reconnectDelayMillis: Long by option("--reconnect-delay-ms", metavar = "MS", help = "Reconnect backoff delay in milliseconds.").long().default(1_000L)

    override fun toOptions(): ClientAgentDaemonOptions = ClientAgentDaemonOptions(
        backendUrl = backendUrl,
        token = token,
        envId = envId,
        displayName = displayName,
        expectedBackendInstanceId = expectedBackendInstanceId,
        hostname = hostname,
        configPath = configPath,
        allowInsecureLocal = allowInsecureLocal,
        reconnectDelayMillis = reconnectDelayMillis,
    )
}
