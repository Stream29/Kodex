package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateRestartExitCode
import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OfficialKodexBackendOrigin
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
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
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private const val SignalPollIntervalMillis: Long = 50L

@OptIn(ExperimentalSerializationApi::class)
private val RunHandoffPayloadJson: Json = Json {
    ignoreUnknownKeys = false
    encodeDefaults = true
    explicitNulls = true
    isLenient = false
    exceptionsWithDebugInfo = false
}

public actual fun encodeClientAgentRunHandoffPayload(payload: ClientAgentRunHandoffPayload): String {
    validateRunHandoffPayload(payload)
    return RunHandoffPayloadJson.encodeToString(ClientAgentRunHandoffPayload.serializer(), payload)
}

public actual fun decodeClientAgentRunHandoffPayload(json: String): ClientAgentRunHandoffPayload? = try {
    val decoded = RunHandoffPayloadJson.decodeFromString(ClientAgentRunHandoffPayload.serializer(), json)
    validateRunHandoffPayload(decoded)
    decoded
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private fun validateRunHandoffPayload(payload: ClientAgentRunHandoffPayload) {
    KodexSemVer.parse(payload.expectedVersion)
    require(isValidKodexSha256(payload.expectedSha256)) {
        "expectedSha256 must be 64 lowercase hex characters."
    }
    val origin = validateBackendEndpoint(
        rawUrl = payload.releaseOrigin,
        allowInsecureLoopback = payload.allowInsecureLoopback,
        stripAgentConnectSuffix = true,
    )
    require(origin.httpBaseUrl == payload.releaseOrigin) {
        "releaseOrigin must be canonical: ${payload.releaseOrigin}"
    }
    val targetEndpoint = validateBackendEndpoint(
        rawUrl = payload.runTarget.httpBaseUrl,
        allowInsecureLoopback = payload.allowInsecureLoopback,
        stripAgentConnectSuffix = true,
    )
    require(targetEndpoint.httpBaseUrl == payload.runTarget.httpBaseUrl) {
        "runTarget.httpBaseUrl must be canonical: ${payload.runTarget.httpBaseUrl}"
    }
    payload.installDir?.let { dir ->
        require(dir.isNotBlank() && dir.none { it == '\u0000' || it == '\r' || it == '\n' }) {
            "installDir must not be blank or contain CR, LF, or NUL."
        }
    }
}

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

public actual suspend fun executeClientAgentRunWithOutcome(
    options: ClientAgentDaemonOptions,
    protocolVersion: String,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): ClientAgentRunOutcome {
    val effectiveEnv = env ?: ::environmentVariable
    return try {
        runDaemonLoopWithOutcome(
            options = options,
            output = output,
            env = effectiveEnv,
            protocolVersion = protocolVersion,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalArgumentException) {
        output("Error: ${failure.message}", true)
        ClientAgentRunOutcome.Exited(1)
    } catch (failure: IllegalStateException) {
        output("Error: ${failure.message}", true)
        ClientAgentRunOutcome.Exited(1)
    }
}

public actual suspend fun executeClientAgentRun(
    options: ClientAgentDaemonOptions,
    protocolVersion: String,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): Int = executeClientAgentRunWithOutcome(
    options = options,
    protocolVersion = protocolVersion,
    output = output,
    env = env,
).exitCode

internal suspend fun runDaemonLoop(
    options: ClientAgentDaemonOptions,
    output: (message: String, error: Boolean) -> Unit,
    env: (String) -> String?,
    protocolVersion: String,
    acquireLock: suspend (ClientAgentConfig, (String) -> String?) -> DaemonInstanceLockResult = DaemonInstanceLock::acquire,
    distributionService: KodexManagedDistributionService? = null,
    installationService: KodexInstallationService? = null,
): Int = runDaemonLoopWithOutcome(
    options = options,
    output = output,
    env = env,
    protocolVersion = protocolVersion,
    acquireLock = acquireLock,
    distributionService = distributionService,
    installationService = installationService,
).exitCode

internal suspend fun runDaemonLoopWithOutcome(
    options: ClientAgentDaemonOptions,
    output: (message: String, error: Boolean) -> Unit,
    env: (String) -> String?,
    protocolVersion: String,
    acquireLock: suspend (ClientAgentConfig, (String) -> String?) -> DaemonInstanceLockResult = DaemonInstanceLock::acquire,
    distributionService: KodexManagedDistributionService? = null,
    installationService: KodexInstallationService? = null,
): ClientAgentRunOutcome {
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

    // Preserve parameter overrides, config source, scoped loopback consent, and same-identity token rotation.
    val effectiveBackendForMatch = options.backendUrl
        ?: baseConfig?.backendUrl
        ?: env("KODEX_AGENT_BACKEND_URL")?.trim()?.takeIf(String::isNotEmpty)
    val effectiveEnvIdForMatch = options.envId
        ?: baseConfig?.environmentId?.value
        ?: env("KODEX_AGENT_ENV_ID")?.trim()?.takeIf(String::isNotEmpty)
    val saved = baseConfig?.takeIf {
        effectiveBackendForMatch != null &&
            effectiveEnvIdForMatch != null &&
            it.matchesTarget(effectiveBackendForMatch, effectiveEnvIdForMatch)
    }

    val config = buildConfigFromOptions(
        base = saved,
        backendUrl = options.backendUrl ?: saved?.backendUrl,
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

    val actualRunTarget = config.runTarget()
    val managedContext = options.managedLaunch
    val admitted: ManagedDaemonAdmission.Admitted? = if (managedContext != null) {
        val resolvedDistribution = distributionService ?: createKodexManagedDistributionService()
        val resolvedInstallation = installationService ?: defaultKodexInstallationService()
        when (
            val admission = admitManagedDaemonRun(
                config = config,
                actualRunTarget = actualRunTarget,
                protocolVersion = protocolVersion,
                managedContext = managedContext,
                env = env,
                distributionService = resolvedDistribution,
                installationService = resolvedInstallation,
            )
        ) {
            is ManagedDaemonAdmission.Admitted -> admission
            is ManagedDaemonAdmission.ImmediateHandoff -> {
                output(
                    "kodex daemon [${config.environmentId}]: verified newer installed binary " +
                        "${admission.handoff.expectation.expectedVersion} (${admission.handoff.expectation.expectedSha256}) " +
                        "found before connect; handing off.",
                    true,
                )
                return ClientAgentRunOutcome.Handoff(
                    exitCode = DaemonAutoUpdateRestartExitCode,
                    handoff = admission.handoff,
                )
            }
            is ManagedDaemonAdmission.Rejected -> {
                output(admission.reason.redactClientAgentCredentials(listOf(config.token)), true)
                return ClientAgentRunOutcome.Exited(1)
            }
        }
    } else {
        null
    }

    // Fix the real CLI directory for spawned terminals/hooks once at daemon startup (§3).
    val fixedCliDirectory: String? = admitted?.canonicalLayout?.installDir?.toString()
        ?: currentExecutableDirectory()?.trim()?.takeIf(String::isNotEmpty)

    val target = "kodex daemon [${config.environmentId}] at ${config.endpoint.httpBaseUrl}"
    val lockHandle = when (val lock = acquireLock(config, env)) {
        is DaemonInstanceLockResult.Acquired -> lock.handle
        is DaemonInstanceLockResult.AlreadyHeld -> {
            val message = "$target is already running (instance lock: ${lock.path})"
            output(message.redactClientAgentCredentials(listOf(config.token)), true)
            return ClientAgentRunOutcome.Exited(1)
        }
        is DaemonInstanceLockResult.Failed -> {
            val location = lock.path?.let { " $it" }.orEmpty()
            val message = "$target: failed to acquire instance lock$location: ${lock.cause}"
            output(message.redactClientAgentCredentials(listOf(config.token)), true)
            return ClientAgentRunOutcome.Exited(1)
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
                        parentScope = this,
                        config = config,
                        suppliedExecutor = null,
                        suppliedHttpClient = null,
                        protocolVersion = protocolVersion,
                        env = env,
                        createAutoUpdater = {
                            admitted?.let { managed ->
                                ClientAgentAutoUpdater.createManaged(
                                    backendUrl = config.backendUrl,
                                    source = managed.updateSource,
                                    allowInsecureLoopback = config.allowInsecureLoopback,
                                )
                            }
                        },
                        fixedExecutableDir = fixedCliDirectory,
                        oneShotWarning = statusOutput,
                        onUpdateSummary = statusOutput,
                    ).also { daemon = it }
                    val handoffEnabled = admitted != null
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
        // Hold instance lock through drain, resource teardown, and signal unregistration; release before handoff.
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
        return ClientAgentRunOutcome.Exited(1)
    }
    val cleanupFailure = daemon?.localCleanupFailure()
    if (cleanupFailure != null) {
        val reason = if (handoffCandidate) "blocking auto-update restart" else "shutdown did not complete cleanly"
        output(
            "$target: local cleanup failed ($reason): ${cleanupFailure.safeClientAgentCause(listOf(config.token))}",
            true,
        )
        return ClientAgentRunOutcome.Exited(1)
    }
    if (handoffCandidate && admitted != null) {
        if (signalSeenAfterUnregister) {
            output("$target: shutdown signal observed during finalization; suppressing auto-update restart", true)
            return ClientAgentRunOutcome.Exited(0)
        }
        if (daemon?.wasSupervisorCancelled == true) {
            output("$target: daemon cancelled during shutdown; suppressing auto-update restart", true)
            return ClientAgentRunOutcome.Exited(0)
        }
        val stagedExpectation = daemon?.stagedAutoUpdateHandoff()
        val verifiedHandoff = verifyPostDrainHandoff(
            admitted = admitted,
            config = config,
            stagedExpectation = stagedExpectation,
            protocolVersion = protocolVersion,
        )
        if (verifiedHandoff == null) {
            output(
                "$target: post-drain installation receipt or target recheck failed; refusing auto-update handoff.",
                true,
            )
            return ClientAgentRunOutcome.Exited(1)
        }
        return ClientAgentRunOutcome.Handoff(
            exitCode = DaemonAutoUpdateRestartExitCode,
            handoff = verifiedHandoff,
        )
    }
    return ClientAgentRunOutcome.Exited(exitCode)
}

private sealed interface ManagedDaemonAdmission {
    data class Admitted(
        val canonicalLayout: KodexInstallationLayout,
        val updateSource: KodexManagedDaemonUpdateSource,
        val runTarget: DaemonLaunchTarget.Run,
    ) : ManagedDaemonAdmission

    data class ImmediateHandoff(
        val handoff: ClientAgentRunHandoffTarget,
    ) : ManagedDaemonAdmission

    data class Rejected(val reason: String) : ManagedDaemonAdmission
}

private suspend fun admitManagedDaemonRun(
    config: ClientAgentConfig,
    actualRunTarget: DaemonLaunchTarget.Run,
    protocolVersion: String,
    managedContext: ClientAgentManagedLaunchContext,
    env: (String) -> String?,
    distributionService: KodexManagedDistributionService,
    installationService: KodexInstallationService,
): ManagedDaemonAdmission {
    // Compare non-secret target identity before connecting (allowing same-identity credential rotation).
    if (managedContext.expectedRunTarget != null && managedContext.expectedRunTarget != actualRunTarget) {
        return ManagedDaemonAdmission.Rejected(
            "Managed daemon target mismatch before connect: expected ${managedContext.expectedRunTarget.environmentId} " +
                "at ${managedContext.expectedRunTarget.httpBaseUrl}, resolved ${actualRunTarget.environmentId} at ${actualRunTarget.httpBaseUrl}.",
        )
    }

    val runningSemVer = KodexSemVer.parseOrNull(protocolVersion)
        ?: return ManagedDaemonAdmission.Rejected(
            "Managed daemon requires a strict X.Y.Z compiled version, got '$protocolVersion'.",
        )

    val layout = distributionService.resolveLayout(
        explicitInstallDir = managedContext.installDir,
        targetPlatform = null,
        env = env,
    ) ?: return ManagedDaemonAdmission.Rejected(
        "Managed daemon cannot resolve a supported single-binary installation target or directory.",
    )

    // If started from an update handoff, verify startup identity against the handoff expectation first (§2).
    val handoffExpectation = managedContext.handoffExpectation
    if (handoffExpectation != null) {
        when (val verification = distributionService.verifyHandoffLaunch(layout, handoffExpectation, protocolVersion)) {
            is KodexHandoffVerification.ExactMatch,
            is KodexHandoffVerification.AcceptedNewerVersion,
            -> Unit

            is KodexHandoffVerification.SupersededByNewerInstalled -> {
                val receipt = verification.receipt
                if (!receipt.binding().matchesReleaseOrigin(config.endpoint.httpBaseUrl)) {
                    return ManagedDaemonAdmission.Rejected(
                        "Managed daemon target ${config.endpoint.httpBaseUrl} does not match installation binding ${receipt.releaseOrigin}.",
                    )
                }
                val snapshot = distributionService.inspectStatus(layout, protocolVersion)
                if (snapshot.eligibility !is KodexInstallationEligibility.Ready) {
                    return ManagedDaemonAdmission.Rejected(
                        "Installation directory became ineligible during superseded handoff check.",
                    )
                }
                val canonicalLayout = snapshot.layout
                return ManagedDaemonAdmission.ImmediateHandoff(
                    ClientAgentRunHandoffTarget(
                        entryExecutablePath = canonicalLayout.entryPath,
                        installDir = canonicalLayout.installDir,
                        runTarget = actualRunTarget,
                        expectation = KodexInstallationHandoffExpectation(
                            expectedVersion = verification.installed.version,
                            expectedSha256 = verification.installed.sha256,
                            releaseOrigin = receipt.releaseOrigin,
                            allowInsecureLoopback = receipt.allowInsecureLoopback,
                        ),
                    ),
                )
            }

            is KodexHandoffVerification.Rejected -> {
                return ManagedDaemonAdmission.Rejected(
                    "Post-handoff startup verification failed (${verification.reason}): ${verification.detail}",
                )
            }
        }
    }

    // Reconcile installation state under short installation lock (hard reject if read-only, unsupported, or rescue).
    val reconciled = when (val initial = distributionService.reconcile(layout)) {
        is KodexReconcileOutcome.UnboundEntry -> {
            if (!managedContext.allowClaimOfficialUnbound) {
                return ManagedDaemonAdmission.Rejected(
                    "Managed daemon entry is unbound without a receipt; trusted reinstallation is required.",
                )
            }
            if (config.endpoint.httpBaseUrl != OfficialKodexBackendOrigin || config.allowInsecureLoopback) {
                return ManagedDaemonAdmission.Rejected(
                    "Unbound single binary can only be claimed against the official origin $OfficialKodexBackendOrigin.",
                )
            }
            val manifestCheck = distributionService.checkManifest(
                binding = KodexInstallationBinding.official(),
                ifNoneMatch = null,
                bypassCache = true,
            )
            val officialManifest = (manifestCheck as? KodexManagedManifestCheckResult.Available)?.manifest
                ?: return ManagedDaemonAdmission.Rejected(
                    "Cannot claim unbound official binary: failed to verify current official manifest ($manifestCheck).",
                )
            val officialTarget = officialManifest.targets[layout.targetPlatform]
                ?: return ManagedDaemonAdmission.Rejected(
                    "Official manifest is missing target '${layout.targetPlatform}'.",
                )
            when (
                val claim = installationService.claimOfficialUnboundEntry(
                    layout = layout,
                    manifest = officialManifest,
                    target = officialTarget,
                    compiledVersion = protocolVersion,
                )
            ) {
                is KodexClaimOutcome.Claimed,
                is KodexClaimOutcome.AlreadyBound,
                -> distributionService.reconcile(layout)

                is KodexClaimOutcome.Ineligible -> {
                    return ManagedDaemonAdmission.Rejected(
                        "Managed daemon installation ineligible (${claim.reason}): ${claim.detail}",
                    )
                }
                is KodexClaimOutcome.ReinstallRequired -> {
                    return ManagedDaemonAdmission.Rejected(
                        "Unbound official binary cannot be claimed (${claim.reason}): ${claim.detail}. Trusted reinstallation is required.",
                    )
                }
                is KodexClaimOutcome.Failed -> {
                    return ManagedDaemonAdmission.Rejected(
                        "Failed to claim unbound official binary (${claim.reason}): ${claim.detail}",
                    )
                }
            }
        }
        else -> initial
    }

    val (receipt, liveEntry) = when (reconciled) {
        is KodexReconcileOutcome.Healthy -> reconciled.receipt to reconciled.entry
        is KodexReconcileOutcome.RecoveredCommitted -> reconciled.receipt to reconciled.entry
        is KodexReconcileOutcome.RecoveredRolledBack -> reconciled.receipt to reconciled.entry
        is KodexReconcileOutcome.Ineligible -> {
            return ManagedDaemonAdmission.Rejected(
                "Managed daemon cannot start on ineligible installation (${reconciled.reason}): ${reconciled.detail}",
            )
        }
        is KodexReconcileOutcome.RescueRequired -> {
            return ManagedDaemonAdmission.Rejected(
                "Managed daemon blocked: installation requires independent rescue (${reconciled.reason}): ${reconciled.detail}",
            )
        }
        KodexReconcileOutcome.Uninstalled,
        is KodexReconcileOutcome.RecoveredRolledBackToUninstalled,
        is KodexReconcileOutcome.UnboundEntry,
        -> {
            return ManagedDaemonAdmission.Rejected(
                "Managed daemon requires a verified bound installation receipt before connecting.",
            )
        }
    }

    val active = receipt.active
        ?: return ManagedDaemonAdmission.Rejected("Committed installation receipt is missing active artifact.")

    val binding = receipt.binding()
    if (!binding.matchesReleaseOrigin(config.endpoint.httpBaseUrl)) {
        return ManagedDaemonAdmission.Rejected(
            "Managed daemon backend (${config.endpoint.httpBaseUrl}) does not match installation release origin " +
                "(${binding.releaseOrigin}); --backend-url does not rebind an installation.",
        )
    }

    val statusSnapshot = distributionService.inspectStatus(layout, protocolVersion)
    if (statusSnapshot.eligibility !is KodexInstallationEligibility.Ready) {
        return ManagedDaemonAdmission.Rejected(
            "Managed daemon installation directory is no longer ready (${statusSnapshot.eligibility}).",
        )
    }
    val canonicalLayout = statusSnapshot.layout
    val activeSemVer = KodexSemVer.parse(active.version)

    // Running A, verified installed B > A: hand off to B immediately without connecting or overwriting B (§2).
    if (activeSemVer > runningSemVer) {
        return ManagedDaemonAdmission.ImmediateHandoff(
            ClientAgentRunHandoffTarget(
                entryExecutablePath = canonicalLayout.entryPath,
                installDir = canonicalLayout.installDir,
                runTarget = actualRunTarget,
                expectation = KodexInstallationHandoffExpectation(
                    expectedVersion = active.version,
                    expectedSha256 = active.sha256,
                    releaseOrigin = receipt.releaseOrigin,
                    allowInsecureLoopback = receipt.allowInsecureLoopback,
                ),
            ),
        )
    }
    if (activeSemVer < runningSemVer) {
        return ManagedDaemonAdmission.Rejected(
            "Running version $protocolVersion is ahead of installed receipt version ${active.version}; refusing start.",
        )
    }
    if (!runningMatchesInstalledArtifact(statusSnapshot.running, active, liveEntry)) {
        return ManagedDaemonAdmission.Rejected(
            "Running executable startup image does not match verified installed entry ${canonicalLayout.entryPath}.",
        )
    }

    val cache = DaemonCache.resolve(env, config.osPlatform)
        ?: return ManagedDaemonAdmission.Rejected(
            "Managed daemon requires a resolvable local cache directory for the auto-update guard.",
        )

    val updateSource = KodexManagedDaemonUpdateSource(
        layout = canonicalLayout,
        compiledVersion = protocolVersion,
        binding = binding,
        cache = cache,
        service = distributionService,
        allowClaimOfficialUnbound = managedContext.allowClaimOfficialUnbound,
    )
    return ManagedDaemonAdmission.Admitted(
        canonicalLayout = canonicalLayout,
        updateSource = updateSource,
        runTarget = actualRunTarget,
    )
}

private suspend fun verifyPostDrainHandoff(
    admitted: ManagedDaemonAdmission.Admitted,
    config: ClientAgentConfig,
    stagedExpectation: KodexInstallationHandoffExpectation?,
    protocolVersion: String,
): ClientAgentRunHandoffTarget? {
    if (stagedExpectation == null) return null
    val currentRunTarget = config.runTarget()
    if (currentRunTarget != admitted.runTarget) return null

    val binding = admitted.updateSource.binding
    if (!binding.matchesReleaseOrigin(stagedExpectation.releaseOrigin) ||
        binding.allowInsecureLoopback != stagedExpectation.allowInsecureLoopback
    ) {
        return null
    }

    val runningSemVer = KodexSemVer.parseOrNull(protocolVersion) ?: return null
    val expectedSemVer = KodexSemVer.parseOrNull(stagedExpectation.expectedVersion) ?: return null
    val snapshot = try {
        admitted.updateSource.service.inspectStatus(admitted.canonicalLayout, protocolVersion)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null
    }
    if (snapshot.eligibility !is KodexInstallationEligibility.Ready) return null
    if (snapshot.requiresRescue || snapshot.requiresReconciliation) return null

    val receipt = (snapshot.receiptStatus as? KodexReceiptStatus.Valid)?.receipt ?: return null
    val active = receipt.takeIf { it.phase == KodexTransactionPhase.Committed }?.active ?: return null
    if (receipt.binding() != binding) return null

    val entry = snapshot.entry as? KodexRegularFileInspection.Regular ?: return null
    if (!entryMatchesArtifact(entry, active)) return null

    val activeSemVer = KodexSemVer.parseOrNull(active.version) ?: return null
    if (activeSemVer <= runningSemVer) return null
    if (activeSemVer < expectedSemVer) return null
    if (activeSemVer == expectedSemVer && active.sha256 != stagedExpectation.expectedSha256) return null

    return ClientAgentRunHandoffTarget(
        entryExecutablePath = snapshot.layout.entryPath,
        installDir = snapshot.layout.installDir,
        runTarget = currentRunTarget,
        expectation = KodexInstallationHandoffExpectation(
            expectedVersion = active.version,
            expectedSha256 = active.sha256,
            releaseOrigin = receipt.releaseOrigin,
            allowInsecureLoopback = receipt.allowInsecureLoopback,
        ),
    )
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
