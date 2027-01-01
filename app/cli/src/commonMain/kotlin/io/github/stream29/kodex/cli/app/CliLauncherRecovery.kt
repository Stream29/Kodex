@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_clear_launch_value
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_free
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_launch_value
import io.github.stream29.kodex.clientagent.KodexDaemonSupervisorEnvVar
import io.github.stream29.kodex.clientagent.KodexHandoffVerification
import io.github.stream29.kodex.clientagent.KodexInstallationHandoffExpectation
import io.github.stream29.kodex.clientagent.KodexLinuxHandoffDirTuple
import io.github.stream29.kodex.clientagent.KodexManagedDistributionService
import io.github.stream29.kodex.clientagent.KodexSemVer
import io.github.stream29.kodex.clientagent.createKodexManagedDistributionService
import io.github.stream29.kodex.clientagent.executeLinuxVerifiedFdHandoff
import io.github.stream29.kodex.clientagent.isValidKodexSha256
import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.utils.osenvironment.ProcessHandoffStatusException
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.handoffProcess
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.files.Path
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.system.exitProcess
import kotlin.uuid.Uuid

/**
 * Single one-shot environment variable carrying the non-secret CLI/TUI single-reentry binding.
 * Must be captured and cleared immediately at process entry and must never be written to disk
 * or printed to stdout/stderr/logs (§3).
 */
internal const val KodexCliReentryHandoffEnvVar: String = "KODEX_CLI_REENTRY_HANDOFF_V1"

private const val CliReentryPayloadSchemaVersion: Int = 1
private const val CliReentrySha256HexLength: Int = 64
private const val CliReentryLowerHexDigits: String = "0123456789abcdef"

private val ReentrySha256RoundConstants: IntArray = intArrayOf(
    0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
    0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
    0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
    0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
    0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
    0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
    0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
    0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
    0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
    0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
    0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
    0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
)

@OptIn(ExperimentalSerializationApi::class)
private val CliReentryPayloadJson: Json = Json {
    ignoreUnknownKeys = false
    encodeDefaults = true
    explicitNulls = true
    isLenient = false
    exceptionsWithDebugInfo = false
}

@Serializable
internal enum class CliReentryOperationKind {
    @SerialName("remote_command")
    RemoteCommand,

    @SerialName("root_help")
    RootHelp,

    @SerialName("config_login_token_verify")
    ConfigLoginTokenVerify,

    @SerialName("config_status_preflight")
    ConfigStatusPreflight,

    @SerialName("tui_session_preflight")
    TuiSessionPreflight,

    @SerialName("tui_pre_login_preflight")
    TuiPreLoginPreflight,
}

@Serializable
internal enum class CliReentryCredentialSourceKind {
    @SerialName("file")
    File,

    @SerialName("environment")
    Environment,

    @SerialName("cli_token_option")
    CliTokenOption,

    @SerialName("unsaved")
    Unsaved,
}

internal data class CliReentryCredentialSource(
    val kind: CliReentryCredentialSourceKind,
    val filePath: String? = null,
) {
    init {
        when (kind) {
            CliReentryCredentialSourceKind.File -> require(
                !filePath.isNullOrBlank() && filePath.none { it == '\u0000' || it == '\r' || it == '\n' },
            ) { "File credential source requires a valid non-blank file path." }
            CliReentryCredentialSourceKind.Environment,
            CliReentryCredentialSourceKind.CliTokenOption,
            CliReentryCredentialSourceKind.Unsaved,
            -> require(filePath == null) { "Non-file credential source must not carry a filePath." }
        }
    }
}

internal fun CloudCredentialSource.toReentryCredentialSource(): CliReentryCredentialSource = when (this) {
    is CloudCredentialSource.File -> CliReentryCredentialSource(
        kind = CliReentryCredentialSourceKind.File,
        filePath = path.toString(),
    )
    CloudCredentialSource.Environment -> CliReentryCredentialSource(
        kind = CliReentryCredentialSourceKind.Environment,
    )
    CloudCredentialSource.Unsaved -> CliReentryCredentialSource(
        kind = CliReentryCredentialSourceKind.Unsaved,
    )
}

@Serializable
internal sealed interface CliReentryAuthBinding {
    @Serializable
    @SerialName("credential")
    data class Credential(
        @SerialName("source_kind") val sourceKind: CliReentryCredentialSourceKind,
        @SerialName("source_file_path") val sourceFilePath: String? = null,
        @SerialName("salt_hex") val saltHex: String,
        @SerialName("token_fingerprint_sha256") val tokenFingerprintSha256: String,
    ) : CliReentryAuthBinding {
        override fun toString(): String =
            "Credential(sourceKind=$sourceKind, sourceFilePath=$sourceFilePath, saltHex=<redacted>, tokenFingerprintSha256=<redacted>)"
    }

    @Serializable
    @SerialName("pre_login")
    data class PreLogin(
        @SerialName("tui_sign_in_mode") val tuiSignInMode: TuiSignInMode,
    ) : CliReentryAuthBinding
}

/**
 * One-shot non-secret binding transferred across a single CLI/TUI update re-entry (§3).
 *
 * Binds verified installation target identity, canonical backend URL, working directory,
 * Agent/Invocation headers, canonical argv digest, and either credential source + random-salted
 * token fingerprint or pre-login TUI mode. Never contains raw tokens or passwords.
 */
@Serializable
internal data class CliReentryOneShotPayload(
    @SerialName("schema_version") val schemaVersion: Int = CliReentryPayloadSchemaVersion,
    @SerialName("install_dir") val installDir: String,
    @SerialName("expected_version") val expectedVersion: String,
    @SerialName("expected_sha256") val expectedSha256: String,
    @SerialName("release_origin") val releaseOrigin: String,
    @SerialName("allow_insecure_loopback") val allowInsecureLoopback: Boolean = false,
    @SerialName("operation_kind") val operationKind: CliReentryOperationKind,
    @SerialName("backend_url") val backendUrl: String,
    @SerialName("cwd") val workingDirectory: String? = null,
    @SerialName("agent_id") val agentId: String? = null,
    @SerialName("invocation_id") val invocationId: String? = null,
    @SerialName("arguments_sha256") val argumentsSha256: String,
    @SerialName("auth_binding") val authBinding: CliReentryAuthBinding,
    @SerialName("linux_handoff_dir_tuple") val linuxHandoffDirTuple: KodexLinuxHandoffDirTuple? = null,
) {
    fun toHandoffExpectation(): KodexInstallationHandoffExpectation = KodexInstallationHandoffExpectation(
        expectedVersion = expectedVersion,
        expectedSha256 = expectedSha256,
        releaseOrigin = releaseOrigin,
        allowInsecureLoopback = allowInsecureLoopback,
        linuxHandoffDirTuple = linuxHandoffDirTuple,
    )

    override fun toString(): String =
        "CliReentryOneShotPayload(" +
            "schemaVersion=$schemaVersion, " +
            "installDir=$installDir, " +
            "expectedVersion=$expectedVersion, " +
            "expectedSha256=$expectedSha256, " +
            "releaseOrigin=$releaseOrigin, " +
            "allowInsecureLoopback=$allowInsecureLoopback, " +
            "operationKind=$operationKind, " +
            "backendUrl=$backendUrl, " +
            "workingDirectory=$workingDirectory, " +
            "agentId=$agentId, " +
            "invocationId=$invocationId, " +
            "authBinding=$authBinding" +
            ")"
}

internal sealed interface CliReentryStartupState {
    /** Normal initial invocation with no one-shot CLI re-entry envelope present. */
    data object None : CliReentryStartupState

    /** Valid one-shot CLI re-entry envelope captured and cleared at process entry. */
    data class Captured(val payload: CliReentryOneShotPayload) : CliReentryStartupState

    /** Malformed or invalid one-shot re-entry envelope observed at entry (cleared); must fail closed. */
    data class Invalid(val reason: String) : CliReentryStartupState
}

internal sealed interface CliReentryAuthCheck {
    data class Credential(
        val token: String,
        val credentialSource: CliReentryCredentialSource,
    ) : CliReentryAuthCheck {
        override fun toString(): String =
            "Credential(token=<redacted>, credentialSource=$credentialSource)"
    }

    data class PreLogin(
        val tuiSignInMode: TuiSignInMode,
    ) : CliReentryAuthCheck
}

internal data class CliReentryDispatchCheck(
    val operationKind: CliReentryOperationKind,
    val backendUrl: String,
    val workingDirectory: String?,
    val contextHeaders: CliContextHeaders,
    val authCheck: CliReentryAuthCheck,
) {
    val credentialOrNull: String?
        get() = (authCheck as? CliReentryAuthCheck.Credential)?.token
}

internal fun CloudBackendConfig.toReentryAuthCheck(): CliReentryAuthCheck.Credential =
    CliReentryAuthCheck.Credential(
        token = token,
        credentialSource = credentialSource.toReentryCredentialSource(),
    )

/**
 * Typed pre-dispatch target passed to [withLauncherPreflight].
 * Captures the exact immutable URL, working directory, Agent/Invocation headers, and either
 * credential source + token or pre-login TUI mode used for both pre-dispatch re-verification
 * and single-reentry handoff.
 */
internal sealed interface CliReentryPreflightTarget {
    fun toDispatchCheck(): CliReentryDispatchCheck

    data class Credential(
        val operationKind: CliReentryOperationKind,
        val backendUrl: String,
        val token: String,
        val credentialSource: CliReentryCredentialSource,
        val workingDirectory: String?,
        val contextHeaders: CliContextHeaders,
    ) : CliReentryPreflightTarget {
        override fun toDispatchCheck(): CliReentryDispatchCheck = CliReentryDispatchCheck(
            operationKind = operationKind,
            backendUrl = backendUrl,
            workingDirectory = workingDirectory,
            contextHeaders = contextHeaders,
            authCheck = CliReentryAuthCheck.Credential(
                token = token,
                credentialSource = credentialSource,
            ),
        )

        override fun toString(): String =
            "Credential(operationKind=$operationKind, backendUrl=$backendUrl, token=<redacted>, credentialSource=$credentialSource)"
    }

    data class PreLogin(
        val backendUrl: String,
        val tuiSignInMode: TuiSignInMode,
        val workingDirectory: String?,
        val contextHeaders: CliContextHeaders,
    ) : CliReentryPreflightTarget {
        override fun toDispatchCheck(): CliReentryDispatchCheck = CliReentryDispatchCheck(
            operationKind = CliReentryOperationKind.TuiPreLoginPreflight,
            backendUrl = backendUrl,
            workingDirectory = workingDirectory,
            contextHeaders = contextHeaders,
            authCheck = CliReentryAuthCheck.PreLogin(tuiSignInMode = tuiSignInMode),
        )
    }
}

/**
 * Thrown when a re-entered CLI/TUI process fails startup image/receipt verification or detects
 * any drift in immutable dispatch inputs before sending a request (§3).
 */
internal class CliReentryVerificationException(
    message: String,
    credential: String? = null,
) : CliCredentialFailure(message, null, credential)

/**
 * Captures and immediately clears [KodexCliReentryHandoffEnvVar] at native CLI entry before any
 * command or child process executes (§3). Throws if reading or clearing the variable fails.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun captureAndClearCliReentryStartupState(): CliReentryStartupState = memScoped {
    val ok = alloc<IntVar>()
    val rawPtr = kodex_cli_launch_value(KodexCliReentryHandoffEnvVar, ok.ptr)
    check(ok.value != 0) { "Unable to capture Kodex CLI re-entry environment." }
    val rawValue = try {
        rawPtr?.toKString()
    } finally {
        if (rawPtr != null) kodex_cli_free(rawPtr)
    }
    check(kodex_cli_clear_launch_value(KodexCliReentryHandoffEnvVar) != 0) {
        "Unable to clear Kodex CLI re-entry environment."
    }
    parseCliReentryStartupState(rawValue)
}

internal fun parseCliReentryStartupState(rawValue: String?): CliReentryStartupState {
    if (rawValue == null) return CliReentryStartupState.None
    val decoded = decodeCliReentryOneShotPayload(rawValue)
        ?: return CliReentryStartupState.Invalid("Invalid or malformed Kodex CLI re-entry context.")
    return CliReentryStartupState.Captured(decoded)
}

internal fun encodeCliReentryOneShotPayload(payload: CliReentryOneShotPayload): String {
    validateCliReentryOneShotPayload(payload)
    return CliReentryPayloadJson.encodeToString(CliReentryOneShotPayload.serializer(), payload)
}

internal fun decodeCliReentryOneShotPayload(json: String): CliReentryOneShotPayload? = try {
    val decoded = CliReentryPayloadJson.decodeFromString(CliReentryOneShotPayload.serializer(), json)
    validateCliReentryOneShotPayload(decoded)
    decoded
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private fun validateCliReentryOneShotPayload(payload: CliReentryOneShotPayload) {
    require(payload.schemaVersion == CliReentryPayloadSchemaVersion) {
        "Unsupported CLI re-entry payload schema version: ${payload.schemaVersion}"
    }
    require(
        payload.installDir.isNotBlank() &&
            payload.installDir.none { it == '\u0000' || it == '\r' || it == '\n' } &&
            Path(payload.installDir).isAbsolute,
    ) { "installDir must be an absolute path without NUL, CR, or LF." }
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
        rawUrl = payload.backendUrl,
        allowInsecureLoopback = payload.allowInsecureLoopback,
        stripAgentConnectSuffix = true,
    )
    require(targetEndpoint.httpBaseUrl == payload.backendUrl) {
        "backendUrl must be canonical: ${payload.backendUrl}"
    }
    require(targetEndpoint.httpBaseUrl == payload.releaseOrigin) {
        "backendUrl must match bound releaseOrigin for CLI re-entry."
    }
    require(isValidKodexSha256(payload.argumentsSha256)) {
        "argumentsSha256 must be 64 lowercase hex characters."
    }
    payload.linuxHandoffDirTuple?.let { tuple ->
        require(tuple.deviceId.none { it == '\u0000' || it == '\r' || it == '\n' }) {
            "linuxHandoffDirTuple.deviceId must not contain CR, LF, or NUL."
        }
        require(tuple.directoryId.none { it == '\u0000' || it == '\r' || it == '\n' }) {
            "linuxHandoffDirTuple.directoryId must not contain CR, LF, or NUL."
        }
    }
    when (val auth = payload.authBinding) {
        is CliReentryAuthBinding.Credential -> {
            require(payload.operationKind != CliReentryOperationKind.TuiPreLoginPreflight) {
                "Credential binding is invalid for TuiPreLoginPreflight."
            }
            CliReentryCredentialSource(auth.sourceKind, auth.sourceFilePath)
            require(isValidKodexSha256(auth.saltHex)) {
                "saltHex must be 64 lowercase hex characters."
            }
            require(isValidKodexSha256(auth.tokenFingerprintSha256)) {
                "tokenFingerprintSha256 must be 64 lowercase hex characters."
            }
        }
        is CliReentryAuthBinding.PreLogin -> {
            require(payload.operationKind == CliReentryOperationKind.TuiPreLoginPreflight) {
                "PreLogin binding is permitted only for TuiPreLoginPreflight."
            }
        }
    }
}

/**
 * Shared single-binary CLI/TUI protocol-mismatch recovery and pre-dispatch re-entry verifier (§2–§3).
 *
 * - Shares [KodexManagedDistributionService] via [CliInstallationMaintenance]; never uses `argv[0]`,
 *   `PATH`, or legacy thin-launcher environment/cache lookups.
 * - Allows at most one re-entry after an initial unexecuted HTTP 426 or pre-dispatch preflight 426.
 * - Re-verifies startup binary identity and immutable request inputs before dispatching in a
 *   re-entered process; stops immediately on any drift, tamper, or lost eligibility.
 * - Never replays `Resume`, login writes, enrollment redemption, password-file reads, started
 *   streams, or unknown outcomes.
 */
internal class CliLauncherRecovery(
    private val arguments: List<String>,
    internal val startupState: CliReentryStartupState = CliReentryStartupState.None,
    private val env: (String) -> String? = ::environmentVariable,
    private val compiledVersion: String = GeneratedKodexApplicationVersion,
    private val explicitInstallDir: Path? = null,
    private val distributionServiceProvider: () -> KodexManagedDistributionService = ::createKodexManagedDistributionService,
    private val maintenanceProvider: (() -> CliInstallationMaintenance)? = null,
    private val handoff: (String, List<String>, Map<String, String?>) -> Int = ::handoffProcess,
    private val linuxFdHandoff: (
        installDir: Path,
        entryFileName: String,
        expectedTuple: KodexLinuxHandoffDirTuple,
        expectedSha256: String,
        arguments: List<String>,
        environment: Map<String, String?>,
    ) -> Nothing = ::executeLinuxVerifiedFdHandoff,
    private val generateSaltHex: () -> String = ::defaultReentrySaltHex,
    private val withUpdateInterrupt: suspend (suspend () -> Unit) -> Unit = ::defaultReentryUpdateInterrupt,
    private val reportStatusFailure: (String) -> Unit = { writeCliText("Unable to run Kodex: $it\n", true) },
    private val terminate: (Int) -> Nothing = ::exitProcess,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CliLauncherRecovery>

    private val distributionService: KodexManagedDistributionService by lazy(distributionServiceProvider)
    private val maintenance: CliInstallationMaintenance by lazy {
        maintenanceProvider?.invoke() ?: CliInstallationMaintenance(
            serviceProvider = { distributionService },
            env = env,
            compiledVersion = compiledVersion,
            explicitInstallDir = explicitInstallDir,
        )
    }

    private val isReenteredProcess: Boolean = startupState !is CliReentryStartupState.None
    private var handoffAttempted: Boolean = false
    private var verificationConsumed: Boolean = false
    private var verificationFailureReason: String? = null

    /**
     * Verifies startup binary identity and all bound immutable dispatch arguments before sending
     * any request in a re-entered process (§3). No-op on a normal first invocation.
     *
     * Throws [CliReentryVerificationException] and refuses dispatch on any tampering, drift, or
     * lost installation eligibility.
     */
    suspend fun verifyBeforeDispatch(actual: CliReentryDispatchCheck) {
        when (val state = startupState) {
            CliReentryStartupState.None -> return
            is CliReentryStartupState.Invalid -> {
                throw CliReentryVerificationException(state.reason, actual.credentialOrNull)
            }
            is CliReentryStartupState.Captured -> {
                if (verificationConsumed) return
                verificationFailureReason?.let { prior ->
                    throw CliReentryVerificationException(prior, actual.credentialOrNull)
                }
                verifyCapturedPayload(state.payload, actual)
                verificationConsumed = true
            }
        }
    }

    /**
     * Fail-closed guard when credential resolution fails or returns absent before reaching a
     * credentialed pre-dispatch check (for example, `auth.yml` removed during a credentialed
     * CLI/TUI re-entry). No-op on normal initial invocations or pre-login handoffs.
     */
    fun ensureNotExpectingCredentialReentry() {
        when (val state = startupState) {
            CliReentryStartupState.None -> return
            is CliReentryStartupState.Invalid -> throw CliReentryVerificationException(state.reason)
            is CliReentryStartupState.Captured -> {
                if (verificationConsumed) return
                if (state.payload.authBinding is CliReentryAuthBinding.Credential) {
                    val reason = "Credential required for CLI/TUI update re-entry is no longer available; refusing dispatch."
                    verificationFailureReason = reason
                    throw CliReentryVerificationException(reason)
                }
            }
        }
    }

    /**
     * Performs single-binary update preparation through [CliInstallationMaintenance] and hands off
     * at most once when recovery is allowed.
     *
     * Returns normally only when recovery is disabled, ineligible, cross-origin, already attempted,
     * already up-to-date, or fails before spawning the replacement binary. Pre-start launch failures
     * propagate unless caught by root-help fallback. Once the child process has started (Windows),
     * this never returns to the caller.
     */
    suspend fun recoverAndHandoff(check: CliReentryDispatchCheck) {
        if (isReenteredProcess || handoffAttempted) return
        if (!isCommandEligibleForCliReentry(arguments, check)) return
        if (!isAutoUpdateAllowed(CliAutoUpdatePolicy.OrdinaryCli, env)) return
        handoffAttempted = true

        var preparation: CliAutoUpdatePreparation? = null
        withUpdateInterrupt {
            preparation = maintenance.prepareOrdinaryCliAutoUpdate(
                targetBackendUrl = check.backendUrl,
                allowClaimOfficialUnbound = true,
            )
        }
        val ready = preparation as? CliAutoUpdatePreparation.ReadyToReenter ?: return

        val entryPath = ready.entryExecutablePath
        val installDir = ready.installDir
        val entryPathText = entryPath.toString()
        val installDirText = installDir.toString()
        if (!entryPath.isAbsolute || !installDir.isAbsolute) return
        if (entryPathText.any { it == '\u0000' || it == '\r' || it == '\n' }) return
        if (installDirText.any { it == '\u0000' || it == '\r' || it == '\n' }) return

        val canonicalBackendUrl = try {
            validateBackendEndpoint(
                rawUrl = check.backendUrl,
                allowInsecureLoopback = ready.expectation.allowInsecureLoopback,
                stripAgentConnectSuffix = true,
            ).httpBaseUrl
        } catch (_: IllegalArgumentException) {
            return
        }
        if (canonicalBackendUrl != ready.expectation.releaseOrigin) return

        val authBinding = when (val auth = check.authCheck) {
            is CliReentryAuthCheck.Credential -> {
                val saltHex = generateSaltHex()
                require(isValidKodexSha256(saltHex)) { "Generated re-entry salt must be 64 lowercase hex chars." }
                CliReentryAuthBinding.Credential(
                    sourceKind = auth.credentialSource.kind,
                    sourceFilePath = auth.credentialSource.filePath,
                    saltHex = saltHex,
                    tokenFingerprintSha256 = computeSaltedTokenFingerprint(saltHex, auth.token),
                )
            }
            is CliReentryAuthCheck.PreLogin -> CliReentryAuthBinding.PreLogin(
                tuiSignInMode = auth.tuiSignInMode,
            )
        }

        val payload = CliReentryOneShotPayload(
            schemaVersion = CliReentryPayloadSchemaVersion,
            installDir = installDirText,
            expectedVersion = ready.expectation.expectedVersion,
            expectedSha256 = ready.expectation.expectedSha256,
            releaseOrigin = ready.expectation.releaseOrigin,
            allowInsecureLoopback = ready.expectation.allowInsecureLoopback,
            operationKind = check.operationKind,
            backendUrl = canonicalBackendUrl,
            workingDirectory = check.workingDirectory,
            agentId = check.contextHeaders.agentId,
            invocationId = check.contextHeaders.invocationId,
            argumentsSha256 = hashCliArguments(arguments),
            authBinding = authBinding,
            linuxHandoffDirTuple = ready.expectation.linuxHandoffDirTuple,
        )
        val encoded = encodeCliReentryOneShotPayload(payload)
        val linuxV2Target = buildCliLinuxV2HandoffTarget(
            installDir = installDir,
            entryExecutablePath = entryPath,
            expectation = ready.expectation,
        )

        currentCoroutineContext().ensureActive()
        val status = try {
            executeVerifiedCliProcessHandoff(
                executable = entryPathText,
                arguments = arguments,
                environment = mapOf(
                    KodexCliReentryHandoffEnvVar to encoded,
                    KodexDaemonRunHandoffEnvVar to null,
                    KodexDaemonEnrollHandoffEnvVar to null,
                    KodexDaemonSupervisorEnvVar to null,
                ),
                linuxV2Target = linuxV2Target,
                pathHandoff = handoff,
                linuxFdHandoff = linuxFdHandoff,
            )
        } catch (failure: ProcessHandoffStatusException) {
            try {
                reportStatusFailure(failure.cliDiagnostic())
            } catch (_: Throwable) {
                // Best-effort stderr diagnostic; never return to the caller once the child started.
            }
            terminate(1)
        }
        terminate(status)
    }

    private suspend fun verifyCapturedPayload(
        payload: CliReentryOneShotPayload,
        actual: CliReentryDispatchCheck,
    ) {
        fun fail(reason: String): Nothing {
            verificationFailureReason = reason
            throw CliReentryVerificationException(reason, actual.credentialOrNull)
        }

        val layout = distributionService.resolveLayout(
            explicitInstallDir = Path(payload.installDir),
            targetPlatform = null,
            env = env,
        ) ?: fail("CLI re-entry cannot resolve installation layout at '${payload.installDir}'.")

        val verification = try {
            distributionService.verifyHandoffLaunch(
                layout = layout,
                expectation = payload.toHandoffExpectation(),
                compiledVersion = compiledVersion,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            fail("CLI re-entry startup identity verification failed: ${failure.cliDiagnostic(actual.credentialOrNull)}")
        }
        when (verification) {
            is KodexHandoffVerification.ExactMatch -> {
                if (!verification.receipt.binding().matchesReleaseOrigin(payload.backendUrl)) {
                    fail("CLI re-entry backend URL does not match verified installation release origin.")
                }
            }
            is KodexHandoffVerification.AcceptedNewerVersion -> {
                if (!verification.receipt.binding().matchesReleaseOrigin(payload.backendUrl)) {
                    fail("CLI re-entry backend URL does not match verified installation release origin.")
                }
            }
            is KodexHandoffVerification.SupersededByNewerInstalled -> {
                fail(
                    "Installation was superseded by ${verification.installed.version} after single CLI re-entry " +
                        "(running ${verification.runningVersion}); refusing further re-entry.",
                )
            }
            is KodexHandoffVerification.Rejected -> {
                fail(
                    "CLI re-entry startup verification rejected (${verification.reason}): " +
                        verification.detail.redactCliDiagnostic(),
                )
            }
        }

        if (hashCliArguments(arguments) != payload.argumentsSha256) {
            fail("CLI arguments changed across update re-entry; refusing dispatch.")
        }
        if (actual.operationKind != payload.operationKind) {
            fail("CLI operation kind changed across update re-entry; refusing dispatch.")
        }
        val actualBackendUrl = try {
            validateBackendEndpoint(
                rawUrl = actual.backendUrl,
                allowInsecureLoopback = payload.allowInsecureLoopback,
                stripAgentConnectSuffix = true,
            ).httpBaseUrl
        } catch (_: IllegalArgumentException) {
            fail("Resolved backend URL is no longer valid across update re-entry; refusing dispatch.")
        }
        if (actualBackendUrl != payload.backendUrl) {
            fail("Target backend URL changed across update re-entry; refusing dispatch.")
        }
        if (actual.workingDirectory != payload.workingDirectory) {
            fail("Working directory changed across update re-entry; refusing dispatch.")
        }
        if (actual.contextHeaders.agentId != payload.agentId) {
            fail("Agent context header changed across update re-entry; refusing dispatch.")
        }
        if (actual.contextHeaders.invocationId != payload.invocationId) {
            fail("Invocation context header changed across update re-entry; refusing dispatch.")
        }

        when (val expectedAuth = payload.authBinding) {
            is CliReentryAuthBinding.Credential -> {
                val actualAuth = actual.authCheck as? CliReentryAuthCheck.Credential
                    ?: fail("Authentication mode changed from credential to pre-login across re-entry; refusing dispatch.")
                if (actualAuth.credentialSource.kind != expectedAuth.sourceKind) {
                    fail("Credential source changed across update re-entry; refusing dispatch.")
                }
                if (actualAuth.credentialSource.filePath != expectedAuth.sourceFilePath) {
                    fail("Credential source path changed across update re-entry; refusing dispatch.")
                }
                val actualFingerprint = computeSaltedTokenFingerprint(expectedAuth.saltHex, actualAuth.token)
                if (!constantTimeHexEquals(actualFingerprint, expectedAuth.tokenFingerprintSha256)) {
                    fail("Credential token changed across update re-entry; refusing dispatch.")
                }
            }
            is CliReentryAuthBinding.PreLogin -> {
                val actualAuth = actual.authCheck as? CliReentryAuthCheck.PreLogin
                    ?: fail("Authentication mode changed from pre-login to credential across re-entry; refusing dispatch.")
                if (actualAuth.tuiSignInMode != expectedAuth.tuiSignInMode) {
                    fail("TUI sign-in mode changed across update re-entry; refusing dispatch.")
                }
            }
        }
    }
}

/**
 * Only wrap read-only pre-dispatch probes (never login writes, enrollment redemption, password
 * file reads, Resume, or commands that may already have taken effect).
 *
 * Verifies captured one-shot re-entry bindings BEFORE invoking [probe], and on
 * [BackendPreflightProtocolMismatch] attempts single-binary update recovery at most once.
 */
internal suspend inline fun <T> withLauncherPreflight(
    target: CliReentryPreflightTarget,
    probe: () -> T,
): T {
    val dispatchCheck = target.toDispatchCheck()
    val recovery = currentCoroutineContext()[CliLauncherRecovery]
    recovery?.verifyBeforeDispatch(dispatchCheck)
    return try {
        probe()
    } catch (failure: BackendPreflightProtocolMismatch) {
        recovery?.recoverAndHandoff(dispatchCheck)
        throw failure
    }
}

private fun isCommandEligibleForCliReentry(
    arguments: List<String>,
    check: CliReentryDispatchCheck,
): Boolean {
    val first = arguments.firstOrNull()
    if (first == "daemon" || first == "launcher") return false
    if (first == "config") {
        val sub = arguments.getOrNull(1)
        if (sub == "logout") return false
        if (sub == "login") {
            if (check.operationKind != CliReentryOperationKind.ConfigLoginTokenVerify) return false
            val auth = check.authCheck as? CliReentryAuthCheck.Credential ?: return false
            if (auth.credentialSource.kind != CliReentryCredentialSourceKind.CliTokenOption) return false
            // Never allow re-entry for password/file/browser interactive login invocations.
            if (arguments.any { arg ->
                    arg == "--file" || arg.startsWith("--file=") ||
                        arg == "--password" || arg == "--login" || arg.startsWith("--login=")
                }
            ) {
                return false
            }
        }
    }
    return true
}

private suspend fun defaultReentryUpdateInterrupt(block: suspend () -> Unit) {
    if (currentCoroutineContext()[CliInterruptActive] != null) {
        block()
    } else {
        withStartupInterrupt { block() }
    }
}

private fun defaultReentrySaltHex(): String =
    Uuid.random().toString().replace("-", "").lowercase() +
        Uuid.random().toString().replace("-", "").lowercase()

internal fun computeSaltedTokenFingerprint(saltHex: String, token: String): String {
    require(isValidKodexSha256(saltHex)) { "saltHex must be 64 lowercase hex characters." }
    val material = "kodex-cli-reentry-token-v1\n$saltHex\n$token"
    return reentrySha256LowerHex(material.encodeToByteArray())
}

internal fun hashCliArguments(arguments: List<String>): String {
    val encoded = buildString {
        append("kodex-cli-reentry-args-v1\n")
        append(arguments.size)
        append('\n')
        for (arg in arguments) {
            val bytes = arg.encodeToByteArray()
            append(bytes.size)
            append(':')
            append(arg)
            append('\n')
        }
    }
    return reentrySha256LowerHex(encoded.encodeToByteArray())
}

private fun constantTimeHexEquals(a: String, b: String): Boolean {
    if (a.length != b.length) return false
    var diff = 0
    for (i in a.indices) {
        diff = diff or (a[i].code xor b[i].code)
    }
    return diff == 0
}

private fun reentrySha256LowerHex(bytes: ByteArray): String {
    val length = bytes.size
    val bitLength = length.toLong() shl 3
    val paddedLength = ((length + 9 + 63) / 64) * 64
    val padded = ByteArray(paddedLength)
    bytes.copyInto(padded, destinationOffset = 0, startIndex = 0, endIndex = length)
    padded[length] = 0x80.toByte()
    for (i in 0 until 8) {
        padded[paddedLength - 8 + i] = ((bitLength ushr (56 - i * 8)) and 0xFFL).toByte()
    }

    var h0 = 0x6a09e667
    var h1 = 0xbb67ae85.toInt()
    var h2 = 0x3c6ef372
    var h3 = 0xa54ff53a.toInt()
    var h4 = 0x510e527f
    var h5 = 0x9b05688c.toInt()
    var h6 = 0x1f83d9ab
    var h7 = 0x5be0cd19

    val w = IntArray(64)
    var offset = 0
    while (offset < paddedLength) {
        for (i in 0 until 16) {
            val base = offset + i * 4
            w[i] = ((padded[base].toInt() and 0xFF) shl 24) or
                ((padded[base + 1].toInt() and 0xFF) shl 16) or
                ((padded[base + 2].toInt() and 0xFF) shl 8) or
                (padded[base + 3].toInt() and 0xFF)
        }
        for (i in 16 until 64) {
            val w15 = w[i - 15]
            val w2 = w[i - 2]
            val s0 = w15.rotateRight(7) xor w15.rotateRight(18) xor (w15 ushr 3)
            val s1 = w2.rotateRight(17) xor w2.rotateRight(19) xor (w2 ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }

        var a = h0
        var b = h1
        var c = h2
        var d = h3
        var e = h4
        var f = h5
        var g = h6
        var h = h7

        for (i in 0 until 64) {
            val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val ch = (e and f) xor (e.inv() and g)
            val temp1 = h + s1 + ch + ReentrySha256RoundConstants[i] + w[i]
            val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val temp2 = s0 + maj

            h = g
            g = f
            f = e
            e = d + temp1
            d = c
            c = b
            b = a
            a = temp1 + temp2
        }

        h0 += a
        h1 += b
        h2 += c
        h3 += d
        h4 += e
        h5 += f
        h6 += g
        h7 += h
        offset += 64
    }

    val state = intArrayOf(h0, h1, h2, h3, h4, h5, h6, h7)
    val hexChars = CharArray(CliReentrySha256HexLength)
    for (wordIndex in 0 until 8) {
        val word = state[wordIndex]
        val charBase = wordIndex * 8
        for (nibble in 0 until 8) {
            hexChars[charBase + nibble] = CliReentryLowerHexDigits[(word ushr (28 - nibble * 4)) and 0x0F]
        }
    }
    return hexChars.concatToString()
}
