package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateRestartExitCode
import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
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
    payload.linuxHandoffDirTuple?.let { tuple ->
        require(tuple.deviceId.none { it == '\u0000' || it == '\r' || it == '\n' }) {
            "linuxHandoffDirTuple.deviceId must not contain CR, LF, or NUL."
        }
        require(tuple.directoryId.none { it == '\u0000' || it == '\r' || it == '\n' }) {
            "linuxHandoffDirTuple.directoryId must not contain CR, LF, or NUL."
        }
    }
}

public actual fun executeLinuxVerifiedFdHandoff(
    installDir: Path,
    entryFileName: String,
    expectedTuple: KodexLinuxHandoffDirTuple,
    expectedSha256: String,
    arguments: List<String>,
    environment: Map<String, String?>,
): Nothing = kodexInstallationPlatform().executeLinuxFdHandoff(
    installDir = installDir,
    entryFileName = entryFileName,
    expectedTuple = expectedTuple,
    expectedSha256 = expectedSha256,
    arguments = arguments,
    environment = environment,
)

internal fun resolveSupervisedExitCode(
    category: KodexManagedExitCategory,
    supervisorMode: KodexDaemonSupervisorMode,
    managed: Boolean,
): Int {
    if (!managed) return if (category == KodexManagedExitCategory.CleanStop) 0 else 1
    return when (supervisorMode) {
        KodexDaemonSupervisorMode.None -> if (category == KodexManagedExitCategory.CleanStop) 0 else 1
        KodexDaemonSupervisorMode.Linux -> when (category) {
            KodexManagedExitCategory.CleanStop -> 0
            KodexManagedExitCategory.PermanentInstallationBlock -> DaemonSupervisorPermanentBlockExitCode
            KodexManagedExitCategory.RetryableStartupFailure -> DaemonSupervisorRetryableExitCode
            KodexManagedExitCategory.GeneralFailure -> 1
        }
        KodexDaemonSupervisorMode.Launchd -> when (category) {
            KodexManagedExitCategory.CleanStop -> 0
            // New launchd plist uses KeepAlive={SuccessfulExit=false}; confirmed permanent installation
            // block logs clearly to stderr and exits 0 so launchd does not hot-restart.
            KodexManagedExitCategory.PermanentInstallationBlock -> 0
            KodexManagedExitCategory.RetryableStartupFailure,
            KodexManagedExitCategory.GeneralFailure,
            -> 1
        }
    }
}

private fun supervisedExited(
    category: KodexManagedExitCategory,
    options: ClientAgentDaemonOptions,
    output: (message: String, error: Boolean) -> Unit,
): ClientAgentRunOutcome.Exited {
    val managed = options.managedLaunch != null
    val exitCode = resolveSupervisedExitCode(category, options.supervisorMode, managed)
    if (managed &&
        options.supervisorMode == KodexDaemonSupervisorMode.Launchd &&
        category == KodexManagedExitCategory.PermanentInstallationBlock
    ) {
        output(
            "Error: permanent installation block detected under launchd supervision; exiting 0 to prevent restart loop.",
            true,
        )
    }
    return ClientAgentRunOutcome.Exited(exitCode = exitCode, exitCategory = category)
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
        ClientAgentRunOutcome.Exited(1, KodexManagedExitCategory.GeneralFailure)
    } catch (failure: IllegalStateException) {
        output("Error: ${failure.message}", true)
        ClientAgentRunOutcome.Exited(1, KodexManagedExitCategory.GeneralFailure)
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
    distributionService: DefaultKodexManagedDistributionService? = null,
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
    distributionService: DefaultKodexManagedDistributionService? = null,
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
        val resolvedDistribution = distributionService ?: createDefaultKodexManagedDistributionService()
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
                return supervisedExited(admission.category, options, output)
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
            // Instance lock contention must never exit 75 (RetryableStartupFailure).
            return supervisedExited(KodexManagedExitCategory.GeneralFailure, options, output)
        }
        is DaemonInstanceLockResult.Failed -> {
            val location = lock.path?.let { " $it" }.orEmpty()
            val message = "$target: failed to acquire instance lock$location: ${lock.cause}"
            output(message.redactClientAgentCredentials(listOf(config.token)), true)
            return supervisedExited(KodexManagedExitCategory.GeneralFailure, options, output)
        }
    }

    var exitCategory = KodexManagedExitCategory.GeneralFailure
    var protocolRejectionCode: HandshakeErrorCode? = null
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
                exitCategory = outcome.exitCategory
                protocolRejectionCode = outcome.rejectedCode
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
        return supervisedExited(KodexManagedExitCategory.GeneralFailure, options, output)
    }
    val cleanupFailure = daemon?.localCleanupFailure()
    if (cleanupFailure != null) {
        val reason = if (handoffCandidate) "blocking auto-update restart" else "shutdown did not complete cleanly"
        output(
            "$target: local cleanup failed ($reason): ${cleanupFailure.safeClientAgentCause(listOf(config.token))}",
            true,
        )
        return supervisedExited(KodexManagedExitCategory.GeneralFailure, options, output)
    }
    if (handoffCandidate && admitted != null) {
        if (signalSeenAfterUnregister) {
            output("$target: shutdown signal observed during finalization; suppressing auto-update restart", true)
            return supervisedExited(KodexManagedExitCategory.CleanStop, options, output)
        }
        if (daemon?.wasSupervisorCancelled == true) {
            output("$target: daemon cancelled during shutdown; suppressing auto-update restart", true)
            return supervisedExited(KodexManagedExitCategory.CleanStop, options, output)
        }
        val stagedExpectation = daemon?.stagedAutoUpdateHandoff()
        return when (
            val postDrain = verifyPostDrainHandoff(
                admitted = admitted,
                config = config,
                stagedExpectation = stagedExpectation,
                protocolVersion = protocolVersion,
            )
        ) {
            is PostDrainHandoffResult.Verified -> ClientAgentRunOutcome.Handoff(
                exitCode = DaemonAutoUpdateRestartExitCode,
                handoff = postDrain.handoff,
            )
            is PostDrainHandoffResult.Failed -> {
                output("$target: ${postDrain.reason.redactClientAgentCredentials(listOf(config.token))}", true)
                supervisedExited(postDrain.category, options, output)
            }
        }
    }
    val finalCategory = if (
        admitted != null &&
        daemon?.requiresPostProtocolRejectionInstallCheck == true &&
        (protocolRejectionCode == HandshakeErrorCode.UNSUPPORTED_PROTOCOL ||
            protocolRejectionCode == HandshakeErrorCode.INVALID_HELLO)
    ) {
        classifyManagedProtocolRejectionCategory(admitted, protocolVersion)
    } else {
        exitCategory
    }
    return supervisedExited(finalCategory, options, output)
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

    data class Rejected(
        val reason: String,
        val category: KodexManagedExitCategory,
    ) : ManagedDaemonAdmission
}

private sealed interface PostDrainHandoffResult {
    data class Verified(val handoff: ClientAgentRunHandoffTarget) : PostDrainHandoffResult
    data class Failed(val category: KodexManagedExitCategory, val reason: String) : PostDrainHandoffResult
}

private fun classifyClaimIneligibleCategory(reason: KodexEligibilityRejectionReason): KodexManagedExitCategory =
    when (reason) {
        KodexEligibilityRejectionReason.UnsupportedPlatform,
        KodexEligibilityRejectionReason.ReadOnlyOrUnwritable,
        KodexEligibilityRejectionReason.ElevatedProcess,
        KodexEligibilityRejectionReason.TemporaryOrSharedLocation,
        KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
        KodexEligibilityRejectionReason.SymlinkOrReparsePoint,
        KodexEligibilityRejectionReason.OwnerOrAclViolation,
        KodexEligibilityRejectionReason.NonRegularEntry,
        -> KodexManagedExitCategory.PermanentInstallationBlock

        // Claim attempt already started; transient/unknown I/O must neither pretend permanent nor grant 75.
        KodexEligibilityRejectionReason.TransientIoFailure,
        KodexEligibilityRejectionReason.PathResolutionFailed,
        -> KodexManagedExitCategory.GeneralFailure
    }

private fun classifyClaimReinstallCategory(reason: KodexClaimRejectionReason): KodexManagedExitCategory =
    when (reason) {
        KodexClaimRejectionReason.InvalidManifest -> KodexManagedExitCategory.GeneralFailure
        KodexClaimRejectionReason.NotOfficialDefaultPath,
        KodexClaimRejectionReason.EntryAbsent,
        KodexClaimRejectionReason.BindingConflict,
        KodexClaimRejectionReason.UnsettledTransactionOrCorruptReceipt,
        KodexClaimRejectionReason.UnsettledArtifactsPresent,
        KodexClaimRejectionReason.EntryVersionOrDigestMismatch,
        KodexClaimRejectionReason.RunningImageMismatch,
        -> KodexManagedExitCategory.PermanentInstallationBlock
    }

private fun classifyPreClaimManifestCategory(result: KodexManagedManifestCheckResult): KodexManagedExitCategory =
    when (result) {
        KodexManagedManifestCheckResult.NotFound,
        KodexManagedManifestCheckResult.TimedOut,
        is KodexManagedManifestCheckResult.TransportError,
        -> KodexManagedExitCategory.RetryableStartupFailure

        is KodexManagedManifestCheckResult.HttpError ->
            if (result.retryable) KodexManagedExitCategory.RetryableStartupFailure else KodexManagedExitCategory.GeneralFailure

        is KodexManagedManifestCheckResult.Available,
        is KodexManagedManifestCheckResult.NotModified,
        is KodexManagedManifestCheckResult.RedirectForbidden,
        KodexManagedManifestCheckResult.TooLarge,
        is KodexManagedManifestCheckResult.InvalidManifest,
        -> KodexManagedExitCategory.GeneralFailure
    }

private suspend fun admitManagedDaemonRun(
    config: ClientAgentConfig,
    actualRunTarget: DaemonLaunchTarget.Run,
    protocolVersion: String,
    managedContext: ClientAgentManagedLaunchContext,
    env: (String) -> String?,
    distributionService: DefaultKodexManagedDistributionService,
    installationService: KodexInstallationService,
): ManagedDaemonAdmission {
    // Compare non-secret target identity before connecting (allowing same-identity credential rotation).
    if (managedContext.expectedRunTarget != null && managedContext.expectedRunTarget != actualRunTarget) {
        return ManagedDaemonAdmission.Rejected(
            reason = "Managed daemon target mismatch before connect: expected ${managedContext.expectedRunTarget.environmentId} " +
                "at ${managedContext.expectedRunTarget.httpBaseUrl}, resolved ${actualRunTarget.environmentId} at ${actualRunTarget.httpBaseUrl}.",
            category = KodexManagedExitCategory.GeneralFailure,
        )
    }

    val runningSemVer = KodexSemVer.parseOrNull(protocolVersion)
        ?: return ManagedDaemonAdmission.Rejected(
            reason = "Managed daemon requires a strict X.Y.Z compiled version, got '$protocolVersion'.",
            category = KodexManagedExitCategory.PermanentInstallationBlock,
        )

    val layout = distributionService.resolveLayout(
        explicitInstallDir = managedContext.installDir,
        targetPlatform = null,
        env = env,
    ) ?: return ManagedDaemonAdmission.Rejected(
        reason = "Managed daemon cannot resolve a supported single-binary installation target or directory.",
        category = if (distributionService.currentTargetPlatform() == null) {
            KodexManagedExitCategory.PermanentInstallationBlock
        } else {
            KodexManagedExitCategory.GeneralFailure
        },
    )

    val isPostHandoff = managedContext.handoffExpectation != null
    var claimAttempted = false

    suspend fun admitSingleLock(
        targetLayout: KodexInstallationLayout,
        expectation: KodexInstallationHandoffExpectation?,
    ): KodexManagedAdmissionOutcome = try {
        distributionService.admitManagedLaunch(
            layout = targetLayout,
            compiledVersion = protocolVersion,
            expectation = expectation,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (busy: KodexInstallationLockBusyException) {
        KodexManagedAdmissionOutcome.Retryable(
            reason = "installation_lock_busy",
            detail = busy.safeClientAgentCause(),
        )
    }

    val outcome = when (val initial = admitSingleLock(layout, managedContext.handoffExpectation)) {
        is KodexManagedAdmissionOutcome.UnboundOfficial -> {
            if (isPostHandoff) {
                return ManagedDaemonAdmission.Rejected(
                    reason = "Post-handoff startup verification failed: installation is unbound without a receipt.",
                    category = KodexManagedExitCategory.GeneralFailure,
                )
            }
            if (!managedContext.allowClaimOfficialUnbound) {
                return ManagedDaemonAdmission.Rejected(
                    reason = "Managed daemon entry is unbound without a receipt; trusted reinstallation is required.",
                    category = KodexManagedExitCategory.PermanentInstallationBlock,
                )
            }
            if (config.endpoint.httpBaseUrl != OfficialKodexBackendOrigin || config.allowInsecureLoopback) {
                return ManagedDaemonAdmission.Rejected(
                    reason = "Unbound single binary can only be claimed against the official origin $OfficialKodexBackendOrigin.",
                    category = KodexManagedExitCategory.PermanentInstallationBlock,
                )
            }
            val manifestCheck = try {
                distributionService.checkManifest(
                    binding = KodexInstallationBinding.official(),
                    ifNoneMatch = null,
                    bypassCache = true,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                return ManagedDaemonAdmission.Rejected(
                    reason = "Cannot claim unbound official binary: manifest verification failed (${failure.safeClientAgentCause()}).",
                    category = KodexManagedExitCategory.GeneralFailure,
                )
            }
            val officialManifest = (manifestCheck as? KodexManagedManifestCheckResult.Available)?.manifest
                ?: return ManagedDaemonAdmission.Rejected(
                    reason = "Cannot claim unbound official binary: failed to verify current official manifest ($manifestCheck).",
                    category = classifyPreClaimManifestCategory(manifestCheck),
                )
            val officialTarget = officialManifest.targets[layout.targetPlatform]
                ?: return ManagedDaemonAdmission.Rejected(
                    reason = "Official manifest is missing target '${layout.targetPlatform}'.",
                    category = KodexManagedExitCategory.GeneralFailure,
                )
            claimAttempted = true
            val canonicalClaimLayout = layout.withCanonicalInstallDir(initial.canonicalInstallDir)
            val claim = try {
                installationService.claimOfficialUnboundEntry(
                    layout = canonicalClaimLayout,
                    manifest = officialManifest,
                    target = officialTarget,
                    compiledVersion = protocolVersion,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Claim failure or unknown outcome must never grant 75.
                return ManagedDaemonAdmission.Rejected(
                    reason = "Failed to claim unbound official binary: ${failure.safeClientAgentCause()}",
                    category = KodexManagedExitCategory.GeneralFailure,
                )
            }
            when (claim) {
                is KodexClaimOutcome.Claimed,
                is KodexClaimOutcome.AlreadyBound,
                -> admitSingleLock(canonicalClaimLayout, expectation = null)

                is KodexClaimOutcome.Ineligible -> {
                    return ManagedDaemonAdmission.Rejected(
                        reason = "Managed daemon installation ineligible (${claim.reason}): ${claim.detail}",
                        category = classifyClaimIneligibleCategory(claim.reason),
                    )
                }
                is KodexClaimOutcome.ReinstallRequired -> {
                    return ManagedDaemonAdmission.Rejected(
                        reason = "Unbound official binary cannot be claimed (${claim.reason}): ${claim.detail}. Trusted reinstallation is required.",
                        category = classifyClaimReinstallCategory(claim.reason),
                    )
                }
                is KodexClaimOutcome.Failed -> {
                    return ManagedDaemonAdmission.Rejected(
                        reason = "Failed to claim unbound official binary (${claim.reason}): ${claim.detail}",
                        category = KodexManagedExitCategory.GeneralFailure,
                    )
                }
            }
        }
        else -> initial
    }

    val ready = when (outcome) {
        is KodexManagedAdmissionOutcome.Ready -> outcome
        is KodexManagedAdmissionOutcome.PermanentBlock -> {
            return ManagedDaemonAdmission.Rejected(
                reason = "Managed daemon blocked (${outcome.reason}): ${outcome.detail}",
                category = KodexManagedExitCategory.PermanentInstallationBlock,
            )
        }
        is KodexManagedAdmissionOutcome.Retryable -> {
            return ManagedDaemonAdmission.Rejected(
                reason = "Managed daemon startup temporarily blocked (${outcome.reason}): ${outcome.detail}",
                category = if (!isPostHandoff && !claimAttempted) {
                    KodexManagedExitCategory.RetryableStartupFailure
                } else {
                    KodexManagedExitCategory.GeneralFailure
                },
            )
        }
        is KodexManagedAdmissionOutcome.Failed -> {
            return ManagedDaemonAdmission.Rejected(
                reason = "Managed daemon admission failed (${outcome.reason}): ${outcome.detail}",
                category = KodexManagedExitCategory.GeneralFailure,
            )
        }
        is KodexManagedAdmissionOutcome.UnboundOfficial -> {
            return ManagedDaemonAdmission.Rejected(
                reason = "Managed daemon requires a verified bound installation receipt before connecting.",
                category = KodexManagedExitCategory.PermanentInstallationBlock,
            )
        }
    }

    val receipt = ready.receipt
    val active = receipt.active
        ?: return ManagedDaemonAdmission.Rejected(
            reason = "Committed installation receipt is missing active artifact.",
            category = KodexManagedExitCategory.PermanentInstallationBlock,
        )

    val binding = receipt.binding()
    if (!binding.matchesReleaseOrigin(config.endpoint.httpBaseUrl)) {
        return ManagedDaemonAdmission.Rejected(
            reason = "Managed daemon backend (${config.endpoint.httpBaseUrl}) does not match installation release origin " +
                "(${binding.releaseOrigin}); --backend-url does not rebind an installation.",
            category = KodexManagedExitCategory.PermanentInstallationBlock,
        )
    }

    val canonicalLayout = layout.withCanonicalInstallDir(ready.canonicalInstallDir)
    val activeSemVer = KodexSemVer.parseOrNull(active.version)
        ?: return ManagedDaemonAdmission.Rejected(
            reason = "Committed installation receipt has invalid version '${active.version}'.",
            category = KodexManagedExitCategory.PermanentInstallationBlock,
        )

    // Running A, verified installed B > A: hand off to B immediately without connecting or overwriting B (§2).
    if (ready.installedNewerThanRunning || activeSemVer > runningSemVer) {
        val linuxTuple = if (receipt.schemaVersion == KodexInstallationReceiptSchemaVersionV2) {
            ready.linuxDirTuple ?: return ManagedDaemonAdmission.Rejected(
                reason = "Linux v2 installation is missing handoff directory evidence; refusing auto-update handoff.",
                category = KodexManagedExitCategory.GeneralFailure,
            )
        } else {
            null
        }
        return ManagedDaemonAdmission.ImmediateHandoff(
            ClientAgentRunHandoffTarget(
                entryExecutablePath = ready.entryExecutablePath,
                installDir = ready.canonicalInstallDir,
                runTarget = actualRunTarget,
                expectation = KodexInstallationHandoffExpectation(
                    expectedVersion = active.version,
                    expectedSha256 = active.sha256,
                    releaseOrigin = receipt.releaseOrigin,
                    allowInsecureLoopback = receipt.allowInsecureLoopback,
                    linuxHandoffDirTuple = linuxTuple,
                ),
            ),
        )
    }
    if (activeSemVer < runningSemVer) {
        return ManagedDaemonAdmission.Rejected(
            reason = "Running version $protocolVersion is ahead of installed receipt version ${active.version}; refusing start.",
            category = KodexManagedExitCategory.PermanentInstallationBlock,
        )
    }
    if (!ready.runningMatchesInstalled) {
        return ManagedDaemonAdmission.Rejected(
            reason = "Running executable startup image does not match verified installed entry ${ready.entryExecutablePath}.",
            category = KodexManagedExitCategory.PermanentInstallationBlock,
        )
    }

    val cache = DaemonCache.resolve(env, config.osPlatform)
        ?: return ManagedDaemonAdmission.Rejected(
            reason = "Managed daemon requires a resolvable local cache directory for the auto-update guard.",
            category = KodexManagedExitCategory.GeneralFailure,
        )

    val updateSource = KodexManagedDaemonUpdateSource(
        layout = canonicalLayout,
        compiledVersion = protocolVersion,
        binding = binding,
        startupArtifact = active,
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

private suspend fun classifyManagedProtocolRejectionCategory(
    admitted: ManagedDaemonAdmission.Admitted,
    protocolVersion: String,
): KodexManagedExitCategory = try {
    when (
        admitted.updateSource.service.admitManagedLaunch(
            layout = admitted.canonicalLayout,
            compiledVersion = protocolVersion,
            expectation = null,
        )
    ) {
        is KodexManagedAdmissionOutcome.PermanentBlock -> KodexManagedExitCategory.PermanentInstallationBlock
        // Healthy installation (e.g. INVALID_HELLO with no upgrade candidate) or transient/unknown errors
        // must never be misclassified as a permanent installation block or 75 retryable startup failure.
        is KodexManagedAdmissionOutcome.Ready,
        is KodexManagedAdmissionOutcome.UnboundOfficial,
        is KodexManagedAdmissionOutcome.Retryable,
        is KodexManagedAdmissionOutcome.Failed,
        -> KodexManagedExitCategory.GeneralFailure
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    KodexManagedExitCategory.GeneralFailure
}

private suspend fun verifyPostDrainHandoff(
    admitted: ManagedDaemonAdmission.Admitted,
    config: ClientAgentConfig,
    stagedExpectation: KodexInstallationHandoffExpectation?,
    protocolVersion: String,
): PostDrainHandoffResult {
    fun failGeneral(reason: String) = PostDrainHandoffResult.Failed(KodexManagedExitCategory.GeneralFailure, reason)

    if (stagedExpectation == null) {
        return failGeneral("post-drain handoff expectation is missing; refusing auto-update handoff.")
    }
    val currentRunTarget = config.runTarget()
    if (currentRunTarget != admitted.runTarget) {
        return failGeneral("post-drain daemon target changed; refusing auto-update handoff.")
    }

    val binding = admitted.updateSource.binding
    if (!binding.matchesReleaseOrigin(stagedExpectation.releaseOrigin) ||
        binding.allowInsecureLoopback != stagedExpectation.allowInsecureLoopback
    ) {
        return failGeneral("post-drain release origin does not match installation binding; refusing auto-update handoff.")
    }

    val runningSemVer = KodexSemVer.parseOrNull(protocolVersion)
        ?: return failGeneral("running version '$protocolVersion' is invalid; refusing auto-update handoff.")
    val expectedSemVer = KodexSemVer.parseOrNull(stagedExpectation.expectedVersion)
        ?: return failGeneral("staged handoff version '${stagedExpectation.expectedVersion}' is invalid; refusing auto-update handoff.")

    val admission = try {
        admitted.updateSource.service.admitManagedLaunch(
            layout = admitted.canonicalLayout,
            compiledVersion = protocolVersion,
            expectation = null,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return failGeneral("post-drain installation receipt recheck failed; refusing auto-update handoff.")
    }

    val ready = when (admission) {
        is KodexManagedAdmissionOutcome.Ready -> admission
        is KodexManagedAdmissionOutcome.PermanentBlock -> {
            return PostDrainHandoffResult.Failed(
                category = KodexManagedExitCategory.PermanentInstallationBlock,
                reason = "post-drain installation check confirmed permanent block (${admission.reason}): ${admission.detail}",
            )
        }
        // Post-drain handoff failures and unknown/retryable outcomes must never grant 75.
        is KodexManagedAdmissionOutcome.UnboundOfficial,
        is KodexManagedAdmissionOutcome.Retryable,
        is KodexManagedAdmissionOutcome.Failed,
        -> return failGeneral("post-drain installation receipt or target recheck failed; refusing auto-update handoff.")
    }

    val receipt = ready.receipt
    val active = receipt.takeIf { it.phase == KodexTransactionPhase.Committed && it.pending == null }?.active
        ?: return failGeneral("post-drain installation receipt is not committed; refusing auto-update handoff.")
    if (receipt.binding() != binding) {
        return failGeneral("post-drain installation binding changed; refusing auto-update handoff.")
    }

    val activeSemVer = KodexSemVer.parseOrNull(active.version)
        ?: return failGeneral("post-drain installed version is invalid; refusing auto-update handoff.")
    if (!ready.installedNewerThanRunning || activeSemVer <= runningSemVer) {
        return failGeneral("post-drain installed version is not newer than running version; refusing auto-update handoff.")
    }
    if (activeSemVer < expectedSemVer) {
        return failGeneral("post-drain installed version regressed below staged target; refusing auto-update handoff.")
    }
    if (activeSemVer == expectedSemVer && active.sha256 != stagedExpectation.expectedSha256) {
        return failGeneral("post-drain installed SHA-256 does not match staged target; refusing auto-update handoff.")
    }

    val linuxTuple = if (receipt.schemaVersion == KodexInstallationReceiptSchemaVersionV2) {
        ready.linuxDirTuple ?: return failGeneral(
            "post-drain Linux v2 installation is missing handoff directory evidence; refusing auto-update handoff.",
        )
    } else {
        null
    }

    return PostDrainHandoffResult.Verified(
        ClientAgentRunHandoffTarget(
            entryExecutablePath = ready.entryExecutablePath,
            installDir = ready.canonicalInstallDir,
            runTarget = currentRunTarget,
            expectation = KodexInstallationHandoffExpectation(
                expectedVersion = active.version,
                expectedSha256 = active.sha256,
                releaseOrigin = receipt.releaseOrigin,
                allowInsecureLoopback = receipt.allowInsecureLoopback,
                linuxHandoffDirTuple = linuxTuple,
            ),
        ),
    )
}

private data class DaemonExitOutcome(
    val exitCategory: KodexManagedExitCategory,
    val rejectedCode: HandshakeErrorCode? = null,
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
            DaemonExitOutcome(
                exitCategory = daemon.lastTerminalExitCategory.takeIf { it != KodexManagedExitCategory.CleanStop }
                    ?: KodexManagedExitCategory.GeneralFailure,
                rejectedCode = end.code,
                handoffCandidate = false,
            )
        }
        ClientAgentSessionState.Closed -> {
            val handoff = handoffEnabled &&
                !shutdownSignalObserved &&
                !daemon.wasSupervisorCancelled &&
                daemon.acceptedShutdownReason == AutoUpdateDrainReason
            DaemonExitOutcome(
                exitCategory = KodexManagedExitCategory.CleanStop,
                handoffCandidate = handoff,
            )
        }
        else -> DaemonExitOutcome(
            exitCategory = KodexManagedExitCategory.CleanStop,
            handoffCandidate = false,
        )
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
