package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateHandoffFlag
import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateRestartExitCode
import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.LauncherDaemonAutoUpdateHandoffEnvVar
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.selectDaemonRunTarget
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path

private const val SignalPollIntervalMillis: Long = 50L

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
): Int {
    val explicitLoopback = allowDaemonLoopback(options.allowInsecureLocal, env)
    val explicitConfigPath = options.configPath?.trim()?.takeIf(String::isNotEmpty)?.let(::Path)
    if (explicitConfigPath != null) {
        require(SystemCoroutineFileSystem.exists(explicitConfigPath)) {
            "Daemon config file does not exist: $explicitConfigPath"
        }
    }
    val defaultConfigPath = explicitConfigPath ?: defaultKodexAuthFile(env)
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
    val selected = options.nativeLaunch?.let {
        selectDaemonRunTarget(
            saved = baseConfig?.runTarget(),
            explicitEnvironmentId = options.envId,
            explicitBackendInstanceId = options.expectedBackendInstanceId,
            agentBackendUrl = env("KODEX_AGENT_BACKEND_URL"),
            agentEnvironmentId = env("KODEX_AGENT_ENV_ID"),
            allowInsecureLoopback = explicitLoopback,
        )
    }
    val saved = baseConfig?.takeIf {
        it.matchesTarget(options.backendUrl ?: it.backendUrl, options.envId ?: it.environmentId.value)
    }
    val config = buildConfigFromOptions(
        base = saved,
        backendUrl = options.backendUrl ?: saved?.backendUrl ?: selected?.connectionUrl,
        token = options.token,
        envId = selected?.environmentId?.value ?: options.envId,
        displayName = options.displayName,
        expectedBackendInstanceId = selected?.expectedBackendInstanceId?.value ?: options.expectedBackendInstanceId,
        hostname = options.hostname,
        allowInsecureLoopback = explicitLoopback || (saved?.allowInsecureLoopback == true),
        reconnectDelayMillis = options.reconnectDelayMillis ?: saved?.reconnectDelayMillis ?: 1_000L,
        agentConfigFile = explicitConfigPath ?: saved?.agentConfigFile,
        env = env,
    )

    val source = admitDaemonRun(config, options, env, output)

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
    var exitCode = 1
    var bodyFailure: Throwable? = null
    var signalUnregisterFailure: Throwable? = null
    var unlockFailure: Throwable? = null
    var signalSeenAfterUnregister = false
    var handoffCandidate = false
    var daemon: ClientAgentDaemon? = null
    try {
        val signalRegistration = try {
            installDaemonShutdownSignalHandler()
        } catch (cancelled: CancellationException) {
            bodyFailure = cancelled
            throw cancelled
        } catch (failure: Throwable) {
            bodyFailure = failure
            if (failure is Error) throw failure
            val message = "$target: failed to install shutdown signal handler: " +
                failure.safeClientAgentCause(listOf(config.token))
            output(message, true)
            null
        }
        if (signalRegistration != null) {
            try {
                val outcome = coroutineScope {
                    val statusOutput: (String) -> Unit = { output(it, true) }
                    val created = ClientAgentDaemon(
                        this, config, null, null, protocolVersion, env,
                        createAutoUpdater = { http ->
                            ClientAgentAutoUpdater.create(
                                config.backendUrl, http, env, config.allowInsecureLoopback, source = source,
                            )
                        },
                        oneShotWarning = statusOutput,
                        onUpdateSummary = statusOutput,
                    ).also { daemon = it }
                    val handoffEnabled = source != null && (
                        options.autoUpdateHandoff || options.nativeLaunch?.target is DaemonLaunchTarget.Run
                        )
                    awaitDaemonExit(created, handoffEnabled, output)
                }
                exitCode = outcome.exitCode
                handoffCandidate = outcome.handoffCandidate
            } catch (cancelled: CancellationException) {
                bodyFailure = cancelled
                throw cancelled
            } catch (failure: Throwable) {
                bodyFailure = failure
                if (failure is Error) throw failure
                output(
                    "$target: daemon failed: ${failure.safeClientAgentCause(listOf(config.token))}",
                    true,
                )
            } finally {
                // Unregister signal handlers before re-reading the flag and before releasing the instance lock.
                withContext(NonCancellable) {
                    try {
                        signalRegistration.close()
                    } catch (failure: Throwable) {
                        signalUnregisterFailure = failure
                    } finally {
                        signalSeenAfterUnregister = isDaemonShutdownSignalRequested()
                    }
                }
            }
        }
    } finally {
        // Keep the lock through all child cleanup and signal unregistration, never across a launcher handoff (exit 85).
        withContext(NonCancellable) {
            try {
                lockHandle.close()
            } catch (failure: Throwable) {
                unlockFailure = failure
            }
            signalUnregisterFailure?.let { failure ->
                if (failure !is Error) {
                    output(
                        "$target: failed to unregister shutdown signal handler: " +
                            failure.safeClientAgentCause(listOf(config.token)),
                        true,
                    )
                }
            }
            unlockFailure?.let { failure ->
                if (failure !is Error) {
                    output(
                        "$target: failed to release instance lock: " +
                            failure.safeClientAgentCause(listOf(config.token)),
                        true,
                    )
                }
            }
        }
    }
    (signalUnregisterFailure as? Error)?.let { throw it }
    (unlockFailure as? Error)?.let { throw it }
    if (bodyFailure != null || signalUnregisterFailure != null || unlockFailure != null) {
        return 1
    }
    val cleanupFailure = daemon?.localCleanupFailure()
    if (cleanupFailure != null) {
        val reason = if (handoffCandidate) "blocking auto-update restart" else "shutdown did not complete cleanly"
        output(
            "$target: local cleanup failed ($reason): ${cleanupFailure.safeClientAgentCause(listOf(config.token))}",
            true,
        )
        return 1
    }
    if (handoffCandidate) {
        if (signalSeenAfterUnregister) {
            output("$target: shutdown signal observed during finalization; suppressing auto-update restart", true)
            return 0
        }
        if (daemon?.wasSupervisorCancelled == true) {
            output("$target: daemon cancelled during shutdown; suppressing auto-update restart", true)
            return 0
        }
        return DaemonAutoUpdateRestartExitCode
    }
    return exitCode
}

/**
 * @param env Returns null for unset variables.
 * @return Null only for an unmanaged or opted-out library invocation.
 */
private fun admitDaemonRun(
    config: ClientAgentConfig,
    options: ClientAgentDaemonOptions,
    env: (String) -> String?,
    output: (message: String, error: Boolean) -> Unit,
): DaemonUpdateSource? {
    val launch = options.nativeLaunch
    if (launch == null) {
        val source = ClientAgentAutoUpdater.librarySource(env) ?: return null
        if (options.autoUpdateHandoff) {
            val supported = if (config.osPlatform == OsPlatform.Windows) {
                env(LauncherDaemonAutoUpdateHandoffEnvVar) == "1"
            } else Path(source.launcher).isAbsolute
            if (!supported) {
                output("Warning: disabling daemon auto-update; launcher does not support $DaemonAutoUpdateHandoffFlag.", true)
                return null
            }
        }
        return source
    }
    val actual = config.runTarget()
    launch.checkTarget(actual)
    val source = launch.requireUpdateSource(actual, env)
    if ((options.autoUpdateHandoff || launch.target is DaemonLaunchTarget.Run) && currentOsPlatform() == OsPlatform.Windows) {
        check(launch.windowsHandoffArmed) { LauncherRequired }
    }
    if (launch.target == null) {
        output(
            if (options.autoUpdateHandoff) "Older launcher: daemon restart cannot recheck the original target."
            else "Older launcher: after staging an update the daemon exits; an external restart is required.",
            true,
        )
    }
    return source
}

private data class DaemonExitOutcome(
    val exitCode: Int,
    val handoffCandidate: Boolean,
)

private suspend fun CoroutineScope.awaitDaemonExit(
    daemon: ClientAgentDaemon,
    handoffEnabled: Boolean,
    output: (message: String, error: Boolean) -> Unit,
): DaemonExitOutcome {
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
    var shutdownSignalObserved = isDaemonShutdownSignalRequested()
    val signalWatchJob = launch {
        while (isActive) {
            if (isDaemonShutdownSignalRequested()) {
                shutdownSignalObserved = true
                output("kodex daemon [${config.environmentId}]: shutdown signal received; draining...", true)
                daemon.shutdown("signal")
                return@launch
            }
            delay(SignalPollIntervalMillis)
        }
    }

    val terminal = try {
        daemon.start()
        daemon.state.first { state ->
            state is ClientAgentSessionState.Rejected || state is ClientAgentSessionState.Closed
        }
    } finally {
        withContext(NonCancellable) {
            signalWatchJob.cancelAndJoin()
            try {
                daemon.shutdown("cli-exit")
            } finally {
                // A signal arriving during drain suppresses the automatic restart.
                if (isDaemonShutdownSignalRequested()) shutdownSignalObserved = true
                statusLogJob.cancelAndJoin()
            }
        }
    }
    return when (val end = terminal) {
        is ClientAgentSessionState.Rejected -> {
            output("Handshake rejected (${end.code}): ${end.message}", true)
            DaemonExitOutcome(exitCode = 1, handoffCandidate = false)
        }
        ClientAgentSessionState.Closed -> {
            val handoff = handoffEnabled &&
                !shutdownSignalObserved &&
                !daemon.wasSupervisorCancelled &&
                daemon.acceptedShutdownReason == AutoUpdateDrainReason
            DaemonExitOutcome(exitCode = 0, handoffCandidate = handoff)
        }
        else -> DaemonExitOutcome(exitCode = 0, handoffCandidate = false)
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
