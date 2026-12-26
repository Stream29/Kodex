package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateHandoffFlag
import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateRestartExitCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.LauncherDaemonAutoUpdateHandoffEnvVar
import io.github.stream29.kodex.env.protocol.OsPlatform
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

internal fun allowDaemonLoopback(explicitFlag: Boolean, env: (String) -> String?): Boolean =
    explicitFlag || env(AllowInsecureLoopbackEnvironmentVariable) == "1"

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
        val candidateBackendUrl = options.backendUrl
            ?: effectiveEnv("KODEX_AGENT_BACKEND_URL")?.trim()?.takeIf(String::isNotEmpty)
        val candidateEnvId = options.envId
            ?: effectiveEnv("KODEX_AGENT_ENV_ID")?.trim()?.takeIf(String::isNotEmpty)

        val config = ClientAgentConfigStore.updateDaemon(configPath) { existingConfig ->
            val sameTargetBase = existingConfig?.takeIf {
                candidateBackendUrl != null && candidateEnvId != null && it.matchesTarget(candidateBackendUrl, candidateEnvId)
            }
            buildConfigFromOptions(
                base = sameTargetBase,
                backendUrl = options.backendUrl,
                token = options.token,
                envId = options.envId,
                displayName = options.displayName,
                expectedBackendInstanceId = options.expectedBackendInstanceId,
                hostname = options.hostname,
                allowInsecureLoopback = allowDaemonLoopback(options.allowInsecureLocal, effectiveEnv) ||
                    (sameTargetBase?.allowInsecureLoopback == true),
                reconnectDelayMillis = options.reconnectDelayMillis ?: sameTargetBase?.reconnectDelayMillis ?: 1_000L,
                agentConfigFile = configPath,
                env = effectiveEnv,
            )
        }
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
    protocolVersion: String,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): Int {
    val effectiveEnv = env ?: ::environmentVariable
    return try {
        runDaemonLoop(options, output, effectiveEnv, protocolVersion)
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
    protocolVersion: String,
    acquireLock: suspend (ClientAgentConfig, (String) -> String?) -> DaemonInstanceLockResult = DaemonInstanceLock::acquire,
    createDaemon: CoroutineScope.(ClientAgentConfig, Boolean) -> ClientAgentDaemon = { config, disableAutoUpdate ->
        val statusOutput: (String) -> Unit = { output(it, true) }
        if (disableAutoUpdate) {
            ClientAgentDaemon(
                this, config, null, null, protocolVersion, env,
                createAutoUpdater = { null },
                oneShotWarning = statusOutput,
                onUpdateSummary = statusOutput,
            )
        } else {
            ClientAgentDaemon(
                this, config, null, null, protocolVersion, env,
                oneShotWarning = statusOutput,
                onUpdateSummary = statusOutput,
            )
        }
    },
): Int {
    val explicitLoopback = allowDaemonLoopback(options.allowInsecureLocal, env)
    val explicitConfigPath = options.configPath?.trim()?.takeIf(String::isNotEmpty)?.let(::Path)
    if (explicitConfigPath != null) {
        require(SystemCoroutineFileSystem.exists(explicitConfigPath)) {
            "Daemon config file does not exist: $explicitConfigPath"
        }
    }
    val defaultConfigPath = defaultKodexAuthFile(env)
    val baseConfig = when {
        explicitConfigPath != null -> ClientAgentConfigStore.loadFromFileSystem(
            explicitConfigPath,
            SystemCoroutineFileSystem,
            allowInsecureLoopback = explicitLoopback,
        )
        SystemCoroutineFileSystem.exists(defaultConfigPath) &&
            (options.backendUrl == null || options.token == null || options.envId == null || options.displayName == null) -> {
            ClientAgentConfigStore.loadFromFileSystem(
                defaultConfigPath,
                SystemCoroutineFileSystem,
                allowInsecureLoopback = explicitLoopback,
            )
        }
        else -> null
    }
    val saved = baseConfig?.takeIf {
        it.matchesTarget(options.backendUrl ?: it.backendUrl, options.envId ?: it.environmentId.value)
    }
    val config = buildConfigFromOptions(
        base = saved,
        backendUrl = options.backendUrl,
        token = options.token,
        envId = options.envId,
        displayName = options.displayName,
        expectedBackendInstanceId = options.expectedBackendInstanceId,
        hostname = options.hostname,
        allowInsecureLoopback = explicitLoopback || (saved?.allowInsecureLoopback == true),
        reconnectDelayMillis = options.reconnectDelayMillis ?: saved?.reconnectDelayMillis ?: 1_000L,
        agentConfigFile = explicitConfigPath ?: saved?.agentConfigFile,
        env = env,
    )

    val disableAutoUpdater = options.autoUpdateHandoff && when {
        env("KODEX_NO_AUTO_UPDATE") == "1" -> true
        config.osPlatform == OsPlatform.Windows -> {
            val supported = env(LauncherDaemonAutoUpdateHandoffEnvVar) == "1"
            if (!supported) {
                output(
                    "Warning: disabling daemon auto-update because this Windows launcher does not support " +
                        "$DaemonAutoUpdateHandoffFlag; update kodex.exe and retry.",
                    true,
                )
            }
            !supported
        }
        else -> {
            val launcherBin = env("KODEX_LAUNCHER_BIN")?.trim()?.takeIf(String::isNotEmpty)
            val supported = launcherBin != null && Path(launcherBin).isAbsolute
            if (!supported) {
                output(
                    "Warning: disabling daemon auto-update because KODEX_LAUNCHER_BIN is missing or not an absolute path.",
                    true,
                )
            }
            !supported
        }
    }

    val target = "kodex daemon [${config.environmentId}] at ${config.endpoint.httpBaseUrl}"
    val lockHandle = when (val lock = acquireLock(config, env)) {
        is DaemonInstanceLockResult.Acquired -> lock.handle
        is DaemonInstanceLockResult.AlreadyHeld -> {
            val message = "$target is already running (instance lock: ${lock.path})"
            output(message.redactClientAgentCredentials(listOf(config.token)), true)
            return 1
        }
        is DaemonInstanceLockResult.Failed -> {
            val location = lock.path?.let { " $it" }.orEmpty()
            val message = "$target: failed to acquire instance lock$location: ${lock.cause}"
            output(message.redactClientAgentCredentials(listOf(config.token)), true)
            return 1
        }
    }
    return try {
        val signalRegistration = installDaemonShutdownSignalHandler()
        try {
            coroutineScope {
                val daemon = createDaemon(config, disableAutoUpdater)
                awaitDaemonExit(daemon, options, env, output)
            }
        } finally {
            runCatching { signalRegistration.close() }
        }
    } finally {
        // Keep the lock through all child cleanup, but not through a launcher handoff (exit 85).
        withContext(NonCancellable) { runCatching { lockHandle.close() } }
    }
}

private suspend fun CoroutineScope.awaitDaemonExit(
    daemon: ClientAgentDaemon,
    options: ClientAgentDaemonOptions,
    env: (String) -> String?,
    output: (message: String, error: Boolean) -> Unit,
): Int {
    val config = daemon.config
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

    var shutdownSignalObserved = false
    val terminal = try {
        daemon.start()
        daemon.state.first { state ->
            state is ClientAgentSessionState.Rejected || state is ClientAgentSessionState.Closed
        }
    } finally {
        withContext(NonCancellable) {
            signalWatchJob.cancel()
            try {
                withTimeoutOrNull(GracefulShutdownTimeoutMillis) {
                    daemon.shutdown("cli-exit")
                }
            } finally {
                // A signal arriving during drain suppresses the automatic restart.
                shutdownSignalObserved = isDaemonShutdownSignalRequested()
                statusLogJob.cancel()
            }
        }
    }
    return when (val end = terminal) {
        is ClientAgentSessionState.Rejected -> {
            output("Handshake rejected (${end.code}): ${end.message}", true)
            1
        }
        ClientAgentSessionState.Closed -> {
            if (options.autoUpdateHandoff &&
                env("KODEX_NO_AUTO_UPDATE") != "1" &&
                !shutdownSignalObserved &&
                daemon.acceptedShutdownReason == AutoUpdateDrainReason
            ) {
                DaemonAutoUpdateRestartExitCode
            } else {
                0
            }
        }
        else -> 0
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
        allowInsecureLoopback = allowInsecureLoopback,
        reconnectDelayMillis = reconnectDelayMillis,
        agentConfigFile = agentConfigFile,
    )
}
