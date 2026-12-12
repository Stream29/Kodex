package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path

private const val SignalPollIntervalMillis: Long = 50L
private const val GracefulShutdownTimeoutMillis: Long = 5_000L

public actual suspend fun executeClientAgentRegister(
    options: ClientAgentDaemonOptions,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): Int {
    val effectiveEnv = env ?: ::environmentVariable
    return try {
        val configPath = options.configPath?.trim()?.takeIf(String::isNotEmpty)?.let(::Path)
            ?: defaultKodexAuthFile(effectiveEnv)

        // Preserve existing daemon tuning options ONLY when normalized endpoint & environmentId match;
        // ignore a client-only auth.yml that has no `daemon` section yet.
        val existingConfig = ClientAgentConfigStore.loadAuth(configPath)?.daemon

        val candidateBackendUrl = options.backendUrl
            ?: effectiveEnv("KODEX_AGENT_BACKEND_URL")?.trim()?.takeIf(String::isNotEmpty)
        val candidateEnvId = options.envId
            ?: effectiveEnv("KODEX_AGENT_ENV_ID")?.trim()?.takeIf(String::isNotEmpty)

        val sameTargetBase = if (existingConfig != null && candidateBackendUrl != null && candidateEnvId != null) {
            val allowInsecure = options.allowInsecureLocal || existingConfig.allowInsecureLoopback
            val existingNormalized = runCatching {
                clientAgentWebSocketUrl(existingConfig.backendUrl, existingConfig.allowInsecureLoopback)
            }.getOrNull()
            val candidateNormalized = runCatching {
                clientAgentWebSocketUrl(candidateBackendUrl, allowInsecure)
            }.getOrNull()
            if (existingNormalized != null &&
                existingNormalized == candidateNormalized &&
                existingConfig.environmentId.value == candidateEnvId
            ) {
                existingConfig
            } else {
                null
            }
        } else {
            null
        }

        val config = buildConfigFromOptions(
            base = sameTargetBase,
            backendUrl = options.backendUrl,
            token = options.token,
            envId = options.envId,
            displayName = options.displayName,
            expectedBackendInstanceId = options.expectedBackendInstanceId,
            hostname = options.hostname,
            allowInsecureLoopback = options.allowInsecureLocal || (sameTargetBase?.allowInsecureLoopback == true),
            reconnectDelayMillis = options.reconnectDelayMillis ?: sameTargetBase?.reconnectDelayMillis ?: 1_000L,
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

internal suspend fun runDaemonLoop(
    options: ClientAgentDaemonOptions,
    output: (message: String, error: Boolean) -> Unit,
    env: (String) -> String?,
    createDaemon: CoroutineScope.(ClientAgentConfig) -> ClientAgentDaemon = { config ->
        ClientAgentDaemon(
            this, config, null, null,
            createAutoUpdater = { ClientAgentAutoUpdater.create(config.backendUrl, it, env) },
        )
    },
): Int = coroutineScope {
    val explicitConfigPath = options.configPath?.trim()?.takeIf(String::isNotEmpty)?.let(::Path)
    if (explicitConfigPath != null) {
        require(SystemCoroutineFileSystem.exists(explicitConfigPath)) {
            "Daemon config file does not exist: $explicitConfigPath"
        }
    }
    val defaultConfigPath = defaultKodexAuthFile(env)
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

    val signalRegistration = installDaemonShutdownSignalHandler()
    val daemon = createDaemon(config)
    val statusLogJob = launch {
        daemon.state.collect { state ->
            when (state) {
                ClientAgentSessionState.Disconnected -> Unit
                ClientAgentSessionState.Connecting ->
                    output("kodex daemon [${config.environmentId}]: connecting to ${config.backendUrl}", true)
                is ClientAgentSessionState.Connected ->
                    output(
                        "kodex daemon [${config.environmentId}]: connected (backend=${state.backendInstanceId}, generation=${state.generation})",
                        true,
                    )
                is ClientAgentSessionState.Reconnecting ->
                    output("kodex daemon [${config.environmentId}]: reconnecting (${state.reason})", true)
                is ClientAgentSessionState.Rejected ->
                    output("kodex daemon [${config.environmentId}]: rejected (${state.code}): ${state.message}", true)
                ClientAgentSessionState.Closed ->
                    output("kodex daemon [${config.environmentId}]: stopped", true)
            }
        }
    }
    val signalWatchJob = launch {
        while (isActive) {
            if (isDaemonShutdownSignalRequested()) {
                output("kodex daemon [${config.environmentId}]: shutdown signal received; draining...", true)
                withTimeoutOrNull(GracefulShutdownTimeoutMillis) {
                    daemon.shutdown("signal")
                }
                return@launch
            }
            delay(SignalPollIntervalMillis)
        }
    }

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
        withContext(NonCancellable) {
            signalWatchJob.cancel()
            withTimeoutOrNull(GracefulShutdownTimeoutMillis) {
                daemon.shutdown("cli-exit")
            }
            statusLogJob.cancel()
            runCatching { signalRegistration.close() }
        }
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
        agentConfigFile = agentConfigFile,
    )
}
