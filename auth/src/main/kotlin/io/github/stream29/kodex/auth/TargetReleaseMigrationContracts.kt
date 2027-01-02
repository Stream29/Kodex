package io.github.stream29.kodex.auth

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID

/** Canonical v0.24.0 Redis Turn execution root (`P1-09`). */
public const val CanonicalTurnExecutionKeyPrefix: String = "v24:kodex:turn"

/** Canonical v0.24.0 Redis Turn wakeup stream derived from [CanonicalTurnExecutionKeyPrefix]. */
public const val CanonicalTurnWakeupStreamKey: String = "$CanonicalTurnExecutionKeyPrefix:wakeups"

/** Canonical v0.24.0 Redis Turn streaming/preview cache prefix derived from [CanonicalTurnExecutionKeyPrefix]. */
public const val CanonicalTurnStreamingKeyPrefix: String = "$CanonicalTurnExecutionKeyPrefix:streaming"

/** Stable root prefix for frontend command admission ledgers (`kodex:frontend-command-admission:v1:<namespace>`). */
public const val CanonicalCommandAdmissionRedisRoot: String = "kodex:frontend-command-admission:v1"

/** Default preserved stable Redis root for TurnControl admission deduplication continuity. */
public const val DefaultStableTurnAdmissionKeyPrefix: String = "kodex:turn"

/** Default preserved stable Redis root for `env-terminal:v30` continuity. */
public const val DefaultStableEnvTerminalKeyPrefix: String = "kodex:turn:env-terminal:v30"

private const val MaxDirectiveBytes: Int = 64 * 1024
private const val DefaultDirectiveFileName: String = "directive.json"
private const val TargetDirectiveSchemaVersion: Int = 1

private val DirectiveJson: Json = Json {
    ignoreUnknownKeys = false
    encodeDefaults = true
}

private val ValidOperationIdRegex: Regex = Regex("^[A-Za-z0-9._:@/-]{1,128}$")
private val ValidSha256HexRegex: Regex = Regex("^[0-9a-f]{64}$")
private val ValidArtifactDigestRegex: Regex = Regex("^(?:sha256:)?[0-9a-fA-F]{64}$")
private val ValidCommandNamespaceRegex: Regex = Regex("^[A-Za-z0-9_-]{1,64}$")
private val ValidSafeProjectionDirRegex: Regex = Regex("^\\.\\.[A-Za-z0-9._-]{1,128}$")

/**
 * Complete Redis key-root tuple verified on `0.24.0` startup and bound into HU39 §5 L50
 * target-release migration authorization (`P1-09`):
 * - [turnKeyPrefix] is FIXED to [CanonicalTurnExecutionKeyPrefix] (`v24:kodex:turn`) and its
 *   derived execution streams (`v24:kodex:turn:wakeups`, `v24:kodex:turn:streaming`).
 * - [turnAdmissionKeyPrefix], [envTerminalKeyPrefix] (Cloud), and [commandAdmissionNamespace]
 *   (covering `kodex:frontend-command-admission:v1:<ns>`, `<ns>:acp`, and `<ns>:env`) preserve continuity with the
 *   order-verified pre-cutover stable roots.
 */
public data class ExpectedRedisKeyRoots(
    public val turnKeyPrefix: String = CanonicalTurnExecutionKeyPrefix,
    public val turnAdmissionKeyPrefix: String,
    public val envTerminalKeyPrefix: String? = null,
    public val commandAdmissionNamespace: String,
)

/**
 * Enforces the `0.24.0` Redis key-root separation and continuity contract (`P1-09`):
 * 1. [actual.turnKeyPrefix] MUST normalize to canonical [CanonicalTurnExecutionKeyPrefix]
 *    (`v24:kodex:turn`).
 * 2. Stable roots ([ExpectedRedisKeyRoots.turnAdmissionKeyPrefix],
 *    [ExpectedRedisKeyRoots.envTerminalKeyPrefix], and
 *    [ExpectedRedisKeyRoots.commandAdmissionNamespace]) must be non-blank, syntactically valid,
 *    and strictly non-overlapping with the execution root and with command/ACP/env namespaces.
 * 3. When [expectedOrderRoots] is supplied (order-bound migration startup), EVERY root must match
 *    the order-verified root verbatim after trailing-colon normalization.
 */
public fun validateRedisKeyRootsContract(
    actual: ExpectedRedisKeyRoots,
    requireEnvTerminal: Boolean,
    expectedOrderRoots: ExpectedRedisKeyRoots? = null,
): ExpectedRedisKeyRoots {
    val normalizedActual = normalizeAndValidateSingleRedisKeyRoots(
        roots = actual,
        requireEnvTerminal = requireEnvTerminal,
        label = "runtime",
    )
    if (expectedOrderRoots != null) {
        val normalizedExpected = normalizeAndValidateSingleRedisKeyRoots(
            roots = expectedOrderRoots,
            requireEnvTerminal = requireEnvTerminal,
            label = "expected-order",
        )
        require(normalizedActual.turnKeyPrefix == normalizedExpected.turnKeyPrefix) {
            "Redis turnKeyPrefix '${normalizedActual.turnKeyPrefix}' does not match order-verified " +
                "'${normalizedExpected.turnKeyPrefix}'."
        }
        require(normalizedActual.turnAdmissionKeyPrefix == normalizedExpected.turnAdmissionKeyPrefix) {
            "Redis turnAdmissionKeyPrefix '${normalizedActual.turnAdmissionKeyPrefix}' does not match " +
                "order-verified '${normalizedExpected.turnAdmissionKeyPrefix}'."
        }
        require(normalizedActual.commandAdmissionNamespace == normalizedExpected.commandAdmissionNamespace) {
            "Redis commandAdmissionNamespace '${normalizedActual.commandAdmissionNamespace}' does not match " +
                "order-verified '${normalizedExpected.commandAdmissionNamespace}'."
        }
        if (requireEnvTerminal ||
            normalizedActual.envTerminalKeyPrefix != null ||
            normalizedExpected.envTerminalKeyPrefix != null
        ) {
            require(normalizedActual.envTerminalKeyPrefix == normalizedExpected.envTerminalKeyPrefix) {
                "Redis envTerminalKeyPrefix '${normalizedActual.envTerminalKeyPrefix}' does not match " +
                    "order-verified '${normalizedExpected.envTerminalKeyPrefix}'."
            }
        }
    }
    return normalizedActual
}

/**
 * Resolves and validates Cloud (`requireEnvTerminal = true`) or Admin (`requireEnvTerminal = false`)
 * Redis key roots (`P1-09`):
 * - Always enforces fixed v0.24.0 execution root (`v24:kodex:turn`).
 * - When [migrationModeConfigured] is `true`, refuses startup if ANY actual stable root or ANY
 *   independent order-verified stable root is omitted, blank, or mismatched (never falls back to
 *   defaults).
 */
public fun resolveRoleRedisKeyRoots(
    migrationModeConfigured: Boolean,
    requireEnvTerminal: Boolean,
    turnKeyPrefix: String,
    turnAdmissionKeyPrefix: String?,
    envTerminalKeyPrefix: String?,
    commandAdmissionNamespace: String?,
    expectedTurnAdmissionKeyPrefix: String?,
    expectedEnvTerminalKeyPrefix: String?,
    expectedCommandAdmissionNamespace: String?,
): Pair<ExpectedRedisKeyRoots, ExpectedRedisKeyRoots?> {
    val resolvedAdmission = if (migrationModeConfigured) {
        requireNotNull(turnAdmissionKeyPrefix) {
            "Migration mode requires explicit --turn-admission-key-prefix / KODEX_TURN_ADMISSION_KEY_PREFIX."
        }
    } else {
        turnAdmissionKeyPrefix ?: DefaultStableTurnAdmissionKeyPrefix
    }
    val resolvedEnvTerminal = if (!requireEnvTerminal) {
        null
    } else if (migrationModeConfigured) {
        requireNotNull(envTerminalKeyPrefix) {
            "Migration mode requires explicit --env-terminal-key-prefix / KODEX_ENV_TERMINAL_KEY_PREFIX."
        }
    } else {
        envTerminalKeyPrefix ?: DefaultStableEnvTerminalKeyPrefix
    }
    val resolvedNamespace = if (migrationModeConfigured) {
        requireNotNull(commandAdmissionNamespace) {
            "Migration mode requires explicit --command-admission-namespace / KODEX_COMMAND_ADMISSION_NAMESPACE."
        }
    } else {
        commandAdmissionNamespace ?: "default"
    }

    val expectedOrderRoots = if (migrationModeConfigured) {
        val expectedAdmission = requireNotNull(expectedTurnAdmissionKeyPrefix) {
            "Migration mode requires explicit --expected-turn-admission-key-prefix / KODEX_EXPECTED_TURN_ADMISSION_KEY_PREFIX."
        }
        val expectedEnvTerminal = if (requireEnvTerminal) {
            requireNotNull(expectedEnvTerminalKeyPrefix) {
                "Migration mode requires explicit --expected-env-terminal-key-prefix / KODEX_EXPECTED_ENV_TERMINAL_KEY_PREFIX."
            }
        } else {
            null
        }
        val expectedNamespace = requireNotNull(expectedCommandAdmissionNamespace) {
            "Migration mode requires explicit --expected-command-admission-namespace / KODEX_EXPECTED_COMMAND_ADMISSION_NAMESPACE."
        }
        ExpectedRedisKeyRoots(
            turnKeyPrefix = CanonicalTurnExecutionKeyPrefix,
            turnAdmissionKeyPrefix = expectedAdmission,
            envTerminalKeyPrefix = expectedEnvTerminal,
            commandAdmissionNamespace = expectedNamespace,
        )
    } else {
        null
    }

    val actualRoots = validateRedisKeyRootsContract(
        actual = ExpectedRedisKeyRoots(
            turnKeyPrefix = turnKeyPrefix,
            turnAdmissionKeyPrefix = resolvedAdmission,
            envTerminalKeyPrefix = resolvedEnvTerminal,
            commandAdmissionNamespace = resolvedNamespace,
        ),
        requireEnvTerminal = requireEnvTerminal,
        expectedOrderRoots = expectedOrderRoots,
    )
    val normalizedExpected = expectedOrderRoots?.let {
        validateRedisKeyRootsContract(actual = it, requireEnvTerminal = requireEnvTerminal, expectedOrderRoots = null)
    }
    return actualRoots to normalizedExpected
}

private fun normalizeAndValidateSingleRedisKeyRoots(
    roots: ExpectedRedisKeyRoots,
    requireEnvTerminal: Boolean,
    label: String,
): ExpectedRedisKeyRoots {
    fun requireCleanPrefix(raw: String, field: String): String {
        require(raw.isNotBlank() && '\u0000' !in raw && raw.none(Char::isWhitespace)) {
            "Redis $label $field must not be blank or contain whitespace/NUL bytes."
        }
        val normalized = raw.trimEnd(':')
        require(normalized.isNotBlank()) {
            "Redis $label $field must not normalize to empty."
        }
        return normalized
    }

    val turnPrefix = requireCleanPrefix(roots.turnKeyPrefix, "turnKeyPrefix")
    require(turnPrefix == CanonicalTurnExecutionKeyPrefix) {
        "v0.24.0 Redis $label turnKeyPrefix is fixed to '$CanonicalTurnExecutionKeyPrefix' " +
            "(refusing legacy or custom execution prefix '$turnPrefix')."
    }
    require("$turnPrefix:wakeups" == CanonicalTurnWakeupStreamKey) {
        "Derived Redis wakeup stream key must equal '$CanonicalTurnWakeupStreamKey'."
    }
    require("$turnPrefix:streaming" == CanonicalTurnStreamingKeyPrefix) {
        "Derived Redis streaming key prefix must equal '$CanonicalTurnStreamingKeyPrefix'."
    }

    val admissionPrefix = requireCleanPrefix(roots.turnAdmissionKeyPrefix, "turnAdmissionKeyPrefix")
    val namespace = roots.commandAdmissionNamespace
    require(ValidCommandNamespaceRegex.matches(namespace)) {
        "Invalid Redis $label commandAdmissionNamespace '$namespace'."
    }
    val envTerminalPrefix = if (roots.envTerminalKeyPrefix != null) {
        requireCleanPrefix(roots.envTerminalKeyPrefix, "envTerminalKeyPrefix")
    } else {
        require(!requireEnvTerminal) {
            "Redis $label envTerminalKeyPrefix is required."
        }
        null
    }

    val commandPrefix = "$CanonicalCommandAdmissionRedisRoot:$namespace"
    val acpPrefix = "$namespace:acp"
    val envPrefix = "$namespace:env"
    fun overlaps(a: String, b: String): Boolean = a == b || a.startsWith("$b:") || b.startsWith("$a:")

    require(!overlaps(turnPrefix, commandPrefix)) {
        "Redis $label turn and command admission prefixes must not overlap."
    }
    require(!overlaps(admissionPrefix, commandPrefix)) {
        "Redis $label turn admission and command admission prefixes must not overlap."
    }
    require(!overlaps(turnPrefix, admissionPrefix)) {
        "Redis $label turn execution and turn admission prefixes must not overlap."
    }
    require(!overlaps(turnPrefix, acpPrefix) && !overlaps(turnPrefix, envPrefix)) {
        "Redis $label turn execution prefix must not overlap ACP or environment directory namespaces."
    }
    if (envTerminalPrefix != null) {
        require(!overlaps(envTerminalPrefix, commandPrefix)) {
            "Redis $label env-terminal and command admission prefixes must not overlap."
        }
        require(!overlaps(turnPrefix, envTerminalPrefix)) {
            "Redis $label turn execution and env-terminal prefixes must not overlap."
        }
        require(!overlaps(envTerminalPrefix, acpPrefix) && !overlaps(envTerminalPrefix, envPrefix)) {
            "Redis $label env-terminal prefix must not overlap ACP or environment directory namespaces."
        }
    }

    return ExpectedRedisKeyRoots(
        turnKeyPrefix = turnPrefix,
        turnAdmissionKeyPrefix = admissionPrefix,
        envTerminalKeyPrefix = envTerminalPrefix,
        commandAdmissionNamespace = namespace,
    )
}

/**
 * Configuration for HU39 §5 L50 `.0` target-release directory projection + `emptyDir` persisted-state
 * + one-time certified bootstrap anchor startup/restart authorization gate (`P1-08`, `P1-09`).
 *
 * - Passing ANY field enables migration-authorization mode (`configured == true`), in which ALL
 *   independent order bindings ([directiveDir], [stateFile], [expectedOperationId],
 *   [expectedPlanSha256], [expectedArtifactDigest], [expectedMinGeneration], and
 *   [expectedRedisRoots]) are MANDATORY and may NEVER be self-declared by the ConfigMap projection.
 * - Passing an explicit blank path or value ALWAYS fails closed (never degrades to unconfigured).
 * - When all fields are `null` (projection removed after `F`), only phase `"F"` is permitted;
 *   `"L0"`/`"L1"` fail closed for missing authorization.
 */
public data class TargetReleaseDirectiveConfig(
    public val directiveDir: String?,
    public val stateFile: String?,
    public val expectedOperationId: String? = null,
    public val expectedPlanSha256: String? = null,
    public val expectedArtifactDigest: String? = null,
    public val expectedMinGeneration: Long? = null,
    public val bootstrapAnchorFile: String? = null,
    public val expectedRedisRoots: ExpectedRedisKeyRoots? = null,
) {
    public val configured: Boolean
        get() = directiveDir != null ||
            stateFile != null ||
            expectedOperationId != null ||
            expectedPlanSha256 != null ||
            expectedArtifactDigest != null ||
            expectedMinGeneration != null ||
            bootstrapAnchorFile != null ||
            expectedRedisRoots != null
}

/**
 * One-time certified first-start bootstrap anchor placed in the Pod's writable `emptyDir`
 * before the container's first boot (`P1-08`). Consumed atomically (deleted + parent dir `fsync`)
 * before persisting the first durable state file so genuine certified first start is strictly
 * distinguishable from lost/wiped `emptyDir` state.
 */
@Serializable
public data class TargetReleaseBootstrapAnchor(
    public val schemaVersion: Int = TargetDirectiveSchemaVersion,
    public val operationId: String,
    public val planSha256: String,
    public val generation: Long,
    public val role: String,
    public val targetVersion: String,
    public val artifactDigest: String,
    public val turnKeyPrefix: String = CanonicalTurnExecutionKeyPrefix,
    public val turnAdmissionKeyPrefix: String,
    public val envTerminalKeyPrefix: String? = null,
    public val commandAdmissionNamespace: String,
)

@Serializable
private data class TargetReleaseDirectiveDocument(
    val schemaVersion: Int = TargetDirectiveSchemaVersion,
    val operationId: String,
    val planSha256: String,
    val generation: Long,
    val role: String,
    val targetVersion: String,
    val action: String,
    val artifactDigest: String? = null,
    val imageDigest: String? = null,
    val allowedStates: List<String>? = null,
    val turnKeyPrefix: String,
    val turnAdmissionKeyPrefix: String,
    val envTerminalKeyPrefix: String? = null,
    val commandAdmissionNamespace: String,
)

@Serializable
private data class PersistedTargetReleaseDirectiveState(
    val schemaVersion: Int = TargetDirectiveSchemaVersion,
    val highestGeneration: Long,
    val operationId: String,
    val planSha256: String,
    val role: String,
    val targetVersion: String,
    val artifactDigest: String,
    val turnKeyPrefix: String,
    val turnAdmissionKeyPrefix: String,
    val envTerminalKeyPrefix: String? = null,
    val commandAdmissionNamespace: String,
    val lastAction: String,
    val revoked: Boolean,
)

/**
 * Bound authorization snapshot observed during [TargetReleaseDirectiveCore.validatePrePool] and
 * carried into [TargetReleaseDirectiveCore.verifyPostLockAndPersist] to prevent cross-read
 * generation regression and same-generation content conflicts (`P1-08`).
 */
public data class PrePoolObservedAuthorization(
    public val operationId: String,
    public val planSha256: String,
    public val role: String,
    public val targetVersion: String,
    public val artifactDigest: String,
    public val expectedRedisRoots: ExpectedRedisKeyRoots,
    public val generation: Long,
    public val directiveSha256: String,
)

/** Pure phase-token result emitted by [TargetReleaseDirectiveCore.verifyPostLockAndPersist]. */
public data class VerifiedTargetReleasePhaseAuthorization(
    public val phaseName: String,
    public val operationId: String?,
    public val generation: Long?,
)

/**
 * Pure, zero-JDBC/zero-Redis HU39 §5 L50 startup/restart target-release authorization engine
 * (`P1-08`, `P1-09`) shared by persistence hosts and unit-tested under `:auth`.
 */
public object TargetReleaseDirectiveCore {
    private val ValidPhaseTokens: Set<String> = setOf("L0", "L1", "F")

    /**
     * Validates configuration, independent order bindings, path isolation, directive, persisted
     * state (or certified first-start anchor), and Redis roots BEFORE opening database/Redis pools,
     * returning the bound [PrePoolObservedAuthorization] (or `null` when directive mode is not
     * configured) so post-lock verification enforces non-regression and same-generation consistency.
     *
     * Does NOT consume [TargetReleaseDirectiveConfig.bootstrapAnchorFile] or persist
     * `authorize_target` state yet so pre-pool failures remain retryable; on `revoke`, immediately
     * consumes any residual bootstrap anchor, atomically persists revocation, and throws.
     */
    public fun validatePrePool(
        config: TargetReleaseDirectiveConfig,
        role: String,
        compiledVersion: String,
    ): PrePoolObservedAuthorization? {
        val normalized = validateAndNormalizeConfig(config, role) ?: return null
        val paths = resolveValidatedPaths(normalized)
        val persisted = readPersistedStateOrNull(paths.stateFile)
        val loaded = readControlledDirective(paths.directiveFile)
        evaluateAuthorization(
            normalized = normalized,
            paths = paths,
            directive = loaded.document,
            directiveSha256 = loaded.rawSha256,
            persisted = persisted,
            prePoolObservation = null,
            role = role,
            compiledVersion = compiledVersion,
            phaseName = null,
            commitChanges = false,
        )
        return PrePoolObservedAuthorization(
            operationId = normalized.expectedOperationId,
            planSha256 = normalized.expectedPlanSha256,
            role = role,
            targetVersion = compiledVersion,
            artifactDigest = normalized.expectedArtifactDigest,
            expectedRedisRoots = normalized.expectedRedisRoots,
            generation = loaded.document.generation,
            directiveSha256 = loaded.rawSha256,
        )
    }

    /**
     * Re-validates the projected directive, persisted `emptyDir` state (or one-time certified
     * bootstrap anchor), optional [prePoolObservation] bound from [validatePrePool], and
     * order-verified Redis roots jointly against the post-lock verified PostgreSQL [phaseName]
     * (`"L0"` / `"L1"` / `"F"`), atomically consumes the one-time bootstrap anchor (on certified
     * first start), and atomically persists the highest observed generation.
     */
    public fun verifyPostLockAndPersist(
        config: TargetReleaseDirectiveConfig,
        role: String,
        compiledVersion: String,
        phaseName: String,
        prePoolObservation: PrePoolObservedAuthorization? = null,
    ): VerifiedTargetReleasePhaseAuthorization {
        require(phaseName in ValidPhaseTokens) {
            "Unsupported PostgreSQL schema phase token '$phaseName'."
        }
        val normalized = validateAndNormalizeConfig(config, role)
        if (normalized == null) {
            check(prePoolObservation == null) {
                "Unexpected pre-pool target-release observation when directive authorization is not configured."
            }
            check(phaseName == "F") {
                "Refusing startup in rolling-migration phase $phaseName without HU39 target-release " +
                    "directive projection and independent order bindings."
            }
            return VerifiedTargetReleasePhaseAuthorization(
                phaseName = phaseName,
                operationId = null,
                generation = null,
            )
        }
        val paths = resolveValidatedPaths(normalized)
        val persisted = readPersistedStateOrNull(paths.stateFile)
        val loaded = readControlledDirective(paths.directiveFile)
        val nextState = evaluateAuthorization(
            normalized = normalized,
            paths = paths,
            directive = loaded.document,
            directiveSha256 = loaded.rawSha256,
            persisted = persisted,
            prePoolObservation = prePoolObservation,
            role = role,
            compiledVersion = compiledVersion,
            phaseName = phaseName,
            commitChanges = true,
        )
        persistStateAtomically(paths.stateFile, nextState)
        return VerifiedTargetReleasePhaseAuthorization(
            phaseName = phaseName,
            operationId = loaded.document.operationId,
            generation = loaded.document.generation,
        )
    }

    private data class LoadedDirective(
        val document: TargetReleaseDirectiveDocument,
        val rawSha256: String,
    )

    private data class NormalizedConfig(
        val directiveDir: Path,
        val stateFile: Path,
        val bootstrapAnchorFile: Path?,
        val expectedOperationId: String,
        val expectedPlanSha256: String,
        val expectedArtifactDigest: String,
        val expectedMinGeneration: Long,
        val expectedRedisRoots: ExpectedRedisKeyRoots,
        val requireEnvTerminal: Boolean,
    )

    private data class ValidatedPaths(
        val directiveDir: Path,
        val directiveFile: Path,
        val stateFile: Path,
        val bootstrapAnchorFile: Path?,
    )

    private fun validateAndNormalizeConfig(
        config: TargetReleaseDirectiveConfig,
        role: String,
    ): NormalizedConfig? {
        require(role.isNotBlank() && '\u0000' !in role) { "Process role must not be blank." }
        if (!config.configured) return null

        val rawDir = requireNotNull(config.directiveDir) {
            "HU39 target-release authorization requires --migration-directive-dir."
        }
        val rawState = requireNotNull(config.stateFile) {
            "HU39 target-release authorization requires --migration-state-file."
        }
        val rawOpId = requireNotNull(config.expectedOperationId) {
            "HU39 target-release authorization requires independent --migration-operation-id."
        }
        val rawPlanSha = requireNotNull(config.expectedPlanSha256) {
            "HU39 target-release authorization requires independent --migration-plan-sha256."
        }
        val rawDigest = requireNotNull(config.expectedArtifactDigest) {
            "HU39 target-release authorization requires independent --expected-artifact-digest."
        }
        val minGen = requireNotNull(config.expectedMinGeneration) {
            "HU39 target-release authorization requires independent --migration-min-generation."
        }
        val rawRedisRoots = requireNotNull(config.expectedRedisRoots) {
            "HU39 target-release authorization requires order-verified expectedRedisRoots."
        }

        require(rawDir.isNotBlank() && '\u0000' !in rawDir) {
            "Explicit --migration-directive-dir must not be blank or contain NUL bytes."
        }
        require(rawState.isNotBlank() && '\u0000' !in rawState) {
            "Explicit --migration-state-file must not be blank or contain NUL bytes."
        }
        val bootstrapPath = config.bootstrapAnchorFile?.let { raw ->
            require(raw.isNotBlank() && '\u0000' !in raw) {
                "Explicit --migration-bootstrap-file must not be blank or contain NUL bytes."
            }
            requireAbsoluteNoTraversal(raw, "--migration-bootstrap-file")
        }

        val opId = rawOpId.trim()
        require(opId == rawOpId && ValidOperationIdRegex.matches(opId)) {
            "Invalid independent --migration-operation-id '$rawOpId'."
        }
        require(ValidSha256HexRegex.matches(rawPlanSha)) {
            "Independent --migration-plan-sha256 must be a 64-character lowercase hex SHA-256."
        }
        require(rawDigest == rawDigest.trim() && ValidArtifactDigestRegex.matches(rawDigest)) {
            "Independent --expected-artifact-digest must be a 64-hex SHA-256 (with optional 'sha256:' prefix)."
        }
        require(minGen >= 1L) {
            "Independent --migration-min-generation must be >= 1 (actual=$minGen)."
        }

        val requireEnvTerminal = role != "admin"
        val normalizedRoots = validateRedisKeyRootsContract(
            actual = rawRedisRoots,
            requireEnvTerminal = requireEnvTerminal,
            expectedOrderRoots = null,
        )

        return NormalizedConfig(
            directiveDir = requireAbsoluteNoTraversal(rawDir, "--migration-directive-dir"),
            stateFile = requireAbsoluteNoTraversal(rawState, "--migration-state-file"),
            bootstrapAnchorFile = bootstrapPath,
            expectedOperationId = opId,
            expectedPlanSha256 = rawPlanSha,
            expectedArtifactDigest = normalizeDigest(rawDigest),
            expectedMinGeneration = minGen,
            expectedRedisRoots = normalizedRoots,
            requireEnvTerminal = requireEnvTerminal,
        )
    }

    private fun requireAbsoluteNoTraversal(raw: String, label: String): Path {
        val path = Path.of(raw)
        require(path.isAbsolute) { "$label must be an absolute path: '$raw'." }
        for (segment in path) {
            val name = segment.toString()
            require(name != ".." && name != ".") { "$label must not contain '.' or '..' segments: '$raw'." }
        }
        return path
    }

    private fun resolveValidatedPaths(normalized: NormalizedConfig): ValidatedPaths {
        check(verifyNoSymlinkDirectoryChain(normalized.directiveDir)) {
            "Target-release directive directory '${normalized.directiveDir}' does not exist or traverses a symbolic link."
        }
        val stateParent = checkNotNull(normalized.stateFile.parent) {
            "Target-release state file '${normalized.stateFile}' must have a parent directory."
        }
        check(verifyNoSymlinkDirectoryChain(stateParent)) {
            "Target-release state parent directory '$stateParent' does not exist or traverses a symbolic link."
        }
        verifyOptionalRegularFileNoFollow(normalized.stateFile, "Target-release state file")

        val bootstrapFile = normalized.bootstrapAnchorFile
        if (bootstrapFile != null) {
            val bootParent = checkNotNull(bootstrapFile.parent) {
                "Target-release bootstrap anchor '$bootstrapFile' must have a parent directory."
            }
            check(verifyNoSymlinkDirectoryChain(bootParent)) {
                "Target-release bootstrap anchor parent directory '$bootParent' does not exist or traverses a symbolic link."
            }
            verifyOptionalRegularFileNoFollow(bootstrapFile, "Target-release bootstrap anchor file")
        }

        val directiveFile = normalized.directiveDir.resolve(DefaultDirectiveFileName)
        check(verifyRuntimePathIsolation(directiveFile, normalized.stateFile, bootstrapFile)) {
            "Target-release directive directory, state file, and bootstrap anchor must not overlap or alias."
        }
        return ValidatedPaths(
            directiveDir = normalized.directiveDir,
            directiveFile = directiveFile,
            stateFile = normalized.stateFile,
            bootstrapAnchorFile = bootstrapFile,
        )
    }

    private fun verifyOptionalRegularFileNoFollow(target: Path, label: String) {
        val attrs = try {
            Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return
        }
        check(!attrs.isSymbolicLink && attrs.isRegularFile) {
            "$label '$target' must be a regular non-symlink file."
        }
    }

    private fun readControlledDirective(directiveFile: Path): LoadedDirective {
        repeat(2) { attempt ->
            val resolved = resolveControlledDirectiveFile(directiveFile)
            when (resolved) {
                is ResolvedDirectivePath.Regular -> {
                    val bytes = try {
                        readBoundedRegularFileNoFollow(resolved.realFile, MaxDirectiveBytes)
                    } catch (e: NoSuchFileException) {
                        if (attempt == 0 && resolved.viaConfigMapProjection) return@repeat
                        throw IllegalStateException("Missing target-release directive file '$directiveFile'.", e)
                    } catch (e: UnsafePathException) {
                        if (attempt == 0 && resolved.viaConfigMapProjection) return@repeat
                        throw IllegalStateException("Unsafe target-release directive file '$directiveFile': ${e.code}", e)
                    }
                    if (resolved.viaConfigMapProjection) {
                        val rechecked = resolveControlledDirectiveFile(directiveFile)
                        if (rechecked !is ResolvedDirectivePath.Regular || rechecked.realFile != resolved.realFile) {
                            if (attempt == 0) return@repeat
                            error("Target-release directive projection rotated unstably during read.")
                        }
                    }
                    val text = try {
                        bytes.decodeToString(throwOnInvalidSequence = true)
                    } catch (e: CharacterCodingException) {
                        throw IllegalStateException("Target-release directive file '$directiveFile' is not valid UTF-8.", e)
                    }
                    val document = try {
                        DirectiveJson.decodeFromString(TargetReleaseDirectiveDocument.serializer(), text)
                    } catch (e: SerializationException) {
                        throw IllegalStateException("Target-release directive file '$directiveFile' has invalid JSON.", e)
                    }
                    return LoadedDirective(
                        document = document,
                        rawSha256 = sha256Hex(bytes),
                    )
                }
                is ResolvedDirectivePath.Missing -> {
                    if (attempt == 0) return@repeat
                    error("Missing target-release directive file '$directiveFile'.")
                }
                is ResolvedDirectivePath.Unsafe -> {
                    error("Unsafe target-release directive path '$directiveFile' (${resolved.code}).")
                }
                is ResolvedDirectivePath.IoError -> {
                    error("I/O error reading target-release directive path '$directiveFile'.")
                }
            }
        }
        error("Missing target-release directive file '$directiveFile'.")
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val v = byte.toInt() and 0xff
            hex.append(Character.forDigit(v ushr 4, 16))
            hex.append(Character.forDigit(v and 0x0f, 16))
        }
        return hex.toString()
    }

    private fun readPersistedStateOrNull(stateFile: Path): PersistedTargetReleaseDirectiveState? {
        val bytes = try {
            readBoundedRegularFileNoFollow(stateFile, MaxDirectiveBytes)
        } catch (_: NoSuchFileException) {
            return null
        } catch (e: UnsafePathException) {
            throw IllegalStateException("Unsafe persisted target-release state '$stateFile': ${e.code}", e)
        }
        val text = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (e: CharacterCodingException) {
            throw IllegalStateException("Persisted target-release state '$stateFile' is not valid UTF-8.", e)
        }
        return try {
            DirectiveJson.decodeFromString(PersistedTargetReleaseDirectiveState.serializer(), text)
        } catch (e: SerializationException) {
            throw IllegalStateException("Persisted target-release state '$stateFile' has corrupted JSON.", e)
        }
    }

    private fun readBootstrapAnchor(anchorFile: Path): TargetReleaseBootstrapAnchor {
        val bytes = try {
            readBoundedRegularFileNoFollow(anchorFile, MaxDirectiveBytes)
        } catch (e: NoSuchFileException) {
            throw IllegalStateException(
                "state_missing_without_bootstrap_anchor: persisted target-release state is missing and " +
                    "certified first-start anchor '$anchorFile' is absent.",
                e,
            )
        } catch (e: UnsafePathException) {
            throw IllegalStateException("Unsafe bootstrap anchor '$anchorFile': ${e.code}", e)
        }
        val text = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (e: CharacterCodingException) {
            throw IllegalStateException("Bootstrap anchor '$anchorFile' is not valid UTF-8.", e)
        }
        return try {
            DirectiveJson.decodeFromString(TargetReleaseBootstrapAnchor.serializer(), text)
        } catch (e: SerializationException) {
            throw IllegalStateException("Bootstrap anchor '$anchorFile' has corrupted JSON.", e)
        }
    }

    private fun evaluateAuthorization(
        normalized: NormalizedConfig,
        paths: ValidatedPaths,
        directive: TargetReleaseDirectiveDocument,
        directiveSha256: String,
        persisted: PersistedTargetReleaseDirectiveState?,
        prePoolObservation: PrePoolObservedAuthorization?,
        role: String,
        compiledVersion: String,
        phaseName: String?,
        commitChanges: Boolean,
    ): PersistedTargetReleaseDirectiveState {
        check(directive.schemaVersion == TargetDirectiveSchemaVersion) {
            "Unsupported target-release directive schemaVersion=${directive.schemaVersion}."
        }
        check(directive.operationId == normalized.expectedOperationId) {
            "Target-release directive operationId '${directive.operationId}' does not match " +
                "independent expected operationId '${normalized.expectedOperationId}'."
        }
        check(directive.planSha256 == normalized.expectedPlanSha256) {
            "Target-release directive planSha256 does not match independent expected planSha256."
        }
        check(directive.generation >= 1L) {
            "Target-release directive generation must be >= 1 (actual=${directive.generation})."
        }
        check(directive.role == role) {
            "Target-release directive role '${directive.role}' does not match process role '$role'."
        }
        check(directive.targetVersion == compiledVersion) {
            "Target-release directive targetVersion '${directive.targetVersion}' does not match compiled version '$compiledVersion'."
        }
        val normalizedDirectiveDigest = validateDirectiveDigests(
            artifactDigest = directive.artifactDigest,
            imageDigest = directive.imageDigest,
            expectedDigest = normalized.expectedArtifactDigest,
        )
        validateRedisKeyRootsContract(
            actual = ExpectedRedisKeyRoots(
                turnKeyPrefix = directive.turnKeyPrefix,
                turnAdmissionKeyPrefix = directive.turnAdmissionKeyPrefix,
                envTerminalKeyPrefix = directive.envTerminalKeyPrefix,
                commandAdmissionNamespace = directive.commandAdmissionNamespace,
            ),
            requireEnvTerminal = normalized.requireEnvTerminal,
            expectedOrderRoots = normalized.expectedRedisRoots,
        )

        val normalizedAction = directive.action.trim()
        check(normalizedAction == "authorize_target" || normalizedAction == "revoke") {
            "Unsupported target-release directive action '$normalizedAction'."
        }

        if (prePoolObservation != null) {
            check(prePoolObservation.generation >= 1L) {
                "Pre-pool observed authorization generation must be >= 1 (actual=${prePoolObservation.generation})."
            }
            check(ValidSha256HexRegex.matches(prePoolObservation.directiveSha256)) {
                "Pre-pool observed authorization directiveSha256 must be a 64-character lowercase hex SHA-256."
            }
            check(
                prePoolObservation.operationId == normalized.expectedOperationId &&
                    prePoolObservation.planSha256 == normalized.expectedPlanSha256 &&
                    prePoolObservation.role == role &&
                    prePoolObservation.targetVersion == compiledVersion &&
                    prePoolObservation.artifactDigest == normalized.expectedArtifactDigest &&
                    prePoolObservation.expectedRedisRoots == normalized.expectedRedisRoots,
            ) {
                "Pre-pool observed authorization identity conflicts with post-lock startup order/process identity."
            }
        }

        if (persisted != null) {
            val bootFile = paths.bootstrapAnchorFile
            if (bootFile != null && Files.exists(bootFile, LinkOption.NOFOLLOW_LINKS)) {
                error(
                    "bootstrap_anchor_still_present: durable state '${paths.stateFile}' already exists " +
                        "while one-time bootstrap anchor '$bootFile' is still present.",
                )
            }
            check(persisted.schemaVersion == TargetDirectiveSchemaVersion) {
                "Unsupported persisted target-release state schemaVersion=${persisted.schemaVersion}."
            }
            check(persisted.highestGeneration >= 1L) {
                "Persisted target-release state highestGeneration must be >= 1."
            }
            check(
                (persisted.lastAction == "revoke" && persisted.revoked) ||
                    (persisted.lastAction == "authorize_target" && !persisted.revoked),
            ) {
                "Persisted target-release state action/revoked mismatch " +
                    "(lastAction='${persisted.lastAction}', revoked=${persisted.revoked})."
            }
            check(
                persisted.operationId == normalized.expectedOperationId &&
                    persisted.planSha256 == normalized.expectedPlanSha256 &&
                    persisted.role == role &&
                    persisted.targetVersion == compiledVersion,
            ) {
                "Persisted target-release state identity conflicts with independent order/process identity " +
                    "(persisted operationId='${persisted.operationId}', role='${persisted.role}')."
            }
            check(
                persisted.artifactDigest == persisted.artifactDigest.trim() &&
                    ValidArtifactDigestRegex.matches(persisted.artifactDigest) &&
                    normalizeDigest(persisted.artifactDigest) == normalized.expectedArtifactDigest,
            ) {
                "Persisted target-release state artifactDigest conflicts with independent expected digest."
            }
            validateRedisKeyRootsContract(
                actual = ExpectedRedisKeyRoots(
                    turnKeyPrefix = persisted.turnKeyPrefix,
                    turnAdmissionKeyPrefix = persisted.turnAdmissionKeyPrefix,
                    envTerminalKeyPrefix = persisted.envTerminalKeyPrefix,
                    commandAdmissionNamespace = persisted.commandAdmissionNamespace,
                ),
                requireEnvTerminal = normalized.requireEnvTerminal,
                expectedOrderRoots = normalized.expectedRedisRoots,
            )
            check(directive.generation >= persisted.highestGeneration) {
                "Target-release directive generation ${directive.generation} is stale behind persisted " +
                    "generation ${persisted.highestGeneration}; refusing startup."
            }
        }

        if (prePoolObservation != null) {
            check(directive.generation >= prePoolObservation.generation) {
                "Target-release directive generation ${directive.generation} regressed behind pre-pool " +
                    "observed generation ${prePoolObservation.generation}; refusing startup."
            }
        }

        if (normalizedAction == "revoke") {
            val revokeGen = maxOf(
                directive.generation,
                persisted?.highestGeneration ?: 0L,
                prePoolObservation?.generation ?: 0L,
            )
            val revokedState = PersistedTargetReleaseDirectiveState(
                schemaVersion = TargetDirectiveSchemaVersion,
                highestGeneration = revokeGen,
                operationId = normalized.expectedOperationId,
                planSha256 = normalized.expectedPlanSha256,
                role = role,
                targetVersion = compiledVersion,
                artifactDigest = normalizedDirectiveDigest,
                turnKeyPrefix = normalized.expectedRedisRoots.turnKeyPrefix,
                turnAdmissionKeyPrefix = normalized.expectedRedisRoots.turnAdmissionKeyPrefix,
                envTerminalKeyPrefix = normalized.expectedRedisRoots.envTerminalKeyPrefix,
                commandAdmissionNamespace = normalized.expectedRedisRoots.commandAdmissionNamespace,
                lastAction = "revoke",
                revoked = true,
            )
            paths.bootstrapAnchorFile?.let(::consumeBootstrapAnchorIfPresentAtomically)
            persistStateAtomically(paths.stateFile, revokedState)
            error(
                "Target-release authorization revoked at generation=$revokeGen " +
                    "(operationId=${normalized.expectedOperationId}); persisted revocation and refusing startup.",
            )
        }

        if (prePoolObservation != null && directive.generation == prePoolObservation.generation) {
            check(directiveSha256 == prePoolObservation.directiveSha256) {
                "Target-release directive content conflict at generation ${directive.generation} " +
                    "between pre-pool and post-lock reads; refusing startup."
            }
        }

        val effectiveMinGeneration = maxOf(
            persisted?.highestGeneration ?: 0L,
            normalized.expectedMinGeneration,
            prePoolObservation?.generation ?: 0L,
        )
        check(directive.generation >= effectiveMinGeneration) {
            "Target-release directive generation ${directive.generation} lags behind required " +
                "generation floor $effectiveMinGeneration; refusing startup."
        }
        if (persisted != null && persisted.revoked) {
            check(
                directive.generation > persisted.highestGeneration &&
                    normalized.expectedMinGeneration > persisted.highestGeneration,
            ) {
                "Target-release authorization was revoked at generation ${persisted.highestGeneration}; " +
                    "cannot re-authorize without both directive generation and independent " +
                    "expectedMinGeneration strictly exceeding ${persisted.highestGeneration}."
            }
        }

        if (persisted == null) {
            val bootFile = checkNotNull(paths.bootstrapAnchorFile) {
                "state_missing_without_bootstrap_anchor: persisted target-release state '${paths.stateFile}' " +
                    "is missing and no --migration-bootstrap-file was supplied."
            }
            val anchor = readBootstrapAnchor(bootFile)
            check(anchor.schemaVersion == TargetDirectiveSchemaVersion) {
                "Unsupported bootstrap anchor schemaVersion=${anchor.schemaVersion}."
            }
            check(
                anchor.operationId == normalized.expectedOperationId &&
                    anchor.planSha256 == normalized.expectedPlanSha256 &&
                    anchor.role == role &&
                    anchor.targetVersion == compiledVersion,
            ) {
                "Bootstrap anchor identity does not match independent order/process identity."
            }
            check(
                anchor.artifactDigest == anchor.artifactDigest.trim() &&
                    ValidArtifactDigestRegex.matches(anchor.artifactDigest) &&
                    normalizeDigest(anchor.artifactDigest) == normalized.expectedArtifactDigest,
            ) {
                "Bootstrap anchor artifactDigest does not match independent expected digest."
            }
            check(
                anchor.generation >= normalized.expectedMinGeneration &&
                    anchor.generation <= directive.generation,
            ) {
                "Bootstrap anchor generation ${anchor.generation} must lie within " +
                    "[${normalized.expectedMinGeneration}, ${directive.generation}]."
            }
            validateRedisKeyRootsContract(
                actual = ExpectedRedisKeyRoots(
                    turnKeyPrefix = anchor.turnKeyPrefix,
                    turnAdmissionKeyPrefix = anchor.turnAdmissionKeyPrefix,
                    envTerminalKeyPrefix = anchor.envTerminalKeyPrefix,
                    commandAdmissionNamespace = anchor.commandAdmissionNamespace,
                ),
                requireEnvTerminal = normalized.requireEnvTerminal,
                expectedOrderRoots = normalized.expectedRedisRoots,
            )
        }

        val allowed = directive.allowedStates?.toSet() ?: ValidPhaseTokens
        check(allowed.isNotEmpty() && allowed.all { it in ValidPhaseTokens }) {
            "Target-release directive allowedStates contains invalid phase token(s): $allowed."
        }
        if (phaseName != null) {
            check(phaseName in allowed) {
                "Observed PostgreSQL schema phase $phaseName is not authorized by target-release directive (allowed=$allowed)."
            }
        }

        if (commitChanges && persisted == null) {
            val bootFile = checkNotNull(paths.bootstrapAnchorFile)
            consumeBootstrapAnchorAtomically(bootFile)
        }

        return PersistedTargetReleaseDirectiveState(
            schemaVersion = TargetDirectiveSchemaVersion,
            highestGeneration = directive.generation,
            operationId = normalized.expectedOperationId,
            planSha256 = normalized.expectedPlanSha256,
            role = role,
            targetVersion = compiledVersion,
            artifactDigest = normalizedDirectiveDigest,
            turnKeyPrefix = normalized.expectedRedisRoots.turnKeyPrefix,
            turnAdmissionKeyPrefix = normalized.expectedRedisRoots.turnAdmissionKeyPrefix,
            envTerminalKeyPrefix = normalized.expectedRedisRoots.envTerminalKeyPrefix,
            commandAdmissionNamespace = normalized.expectedRedisRoots.commandAdmissionNamespace,
            lastAction = "authorize_target",
            revoked = false,
        )
    }

    private fun validateDirectiveDigests(
        artifactDigest: String?,
        imageDigest: String?,
        expectedDigest: String,
    ): String {
        val normArtifact = artifactDigest?.let { raw ->
            check(raw == raw.trim() && ValidArtifactDigestRegex.matches(raw)) {
                "Target-release directive artifactDigest has invalid format."
            }
            normalizeDigest(raw)
        }
        val normImage = imageDigest?.let { raw ->
            check(raw == raw.trim() && ValidArtifactDigestRegex.matches(raw)) {
                "Target-release directive imageDigest has invalid format."
            }
            normalizeDigest(raw)
        }
        check(normArtifact != null || normImage != null) {
            "Target-release directive must provide artifactDigest or imageDigest."
        }
        if (normArtifact != null) {
            check(normArtifact == expectedDigest) {
                "Target-release directive artifactDigest mismatch."
            }
        }
        if (normImage != null) {
            check(normImage == expectedDigest) {
                "Target-release directive imageDigest mismatch."
            }
        }
        return expectedDigest
    }

    private fun normalizeDigest(raw: String): String {
        val trimmed = raw.trim().lowercase()
        return if (trimmed.startsWith("sha256:")) trimmed else "sha256:$trimmed"
    }

    private fun consumeBootstrapAnchorAtomically(anchorFile: Path) {
        val parent = checkNotNull(anchorFile.parent)
        check(verifyNoSymlinkDirectoryChain(parent)) {
            "Bootstrap anchor parent directory '$parent' is unsafe."
        }
        val attrs = Files.readAttributes(anchorFile, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        check(!attrs.isSymbolicLink && attrs.isRegularFile) {
            "Bootstrap anchor '$anchorFile' must be a regular non-symlink file."
        }
        Files.delete(anchorFile)
        FileChannel.open(parent, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { dirChannel ->
            dirChannel.force(true)
        }
    }

    private fun consumeBootstrapAnchorIfPresentAtomically(anchorFile: Path) {
        if (!Files.exists(anchorFile, LinkOption.NOFOLLOW_LINKS)) return
        consumeBootstrapAnchorAtomically(anchorFile)
    }

    private fun persistStateAtomically(
        stateFile: Path,
        state: PersistedTargetReleaseDirectiveState,
    ) {
        val parent = checkNotNull(stateFile.parent)
        check(verifyNoSymlinkDirectoryChain(parent)) {
            "Target-release state parent directory '$parent' is unsafe."
        }
        val payload = (DirectiveJson.encodeToString(PersistedTargetReleaseDirectiveState.serializer(), state) + "\n")
            .toByteArray(StandardCharsets.UTF_8)
        val tmpFile = parent.resolve(".kodex-target-directive-${UUID.randomUUID()}.tmp")
        var moved = false
        try {
            val openOptions = setOf(
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            )
            val channel = try {
                FileChannel.open(
                    tmpFile,
                    openOptions,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
                )
            } catch (_: UnsupportedOperationException) {
                FileChannel.open(tmpFile, openOptions)
            }
            channel.use { ch ->
                val buf = ByteBuffer.wrap(payload)
                while (buf.hasRemaining()) {
                    ch.write(buf)
                }
                ch.force(true)
                val writtenAttrs = Files.readAttributes(tmpFile, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                check(!writtenAttrs.isSymbolicLink && writtenAttrs.isRegularFile && writtenAttrs.size() == payload.size.toLong()) {
                    "Temporary target-release state file identity became invalid before move."
                }
            }
            verifyOptionalRegularFileNoFollow(stateFile, "Target-release state file")
            Files.move(
                tmpFile,
                stateFile,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            moved = true
            FileChannel.open(parent, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { dirChannel ->
                dirChannel.force(true)
            }
        } finally {
            if (!moved) {
                runCatching { Files.deleteIfExists(tmpFile) }
            }
        }
    }

    private sealed interface ResolvedDirectivePath {
        data class Regular(val realFile: Path, val viaConfigMapProjection: Boolean) : ResolvedDirectivePath
        data object Missing : ResolvedDirectivePath
        data class Unsafe(val code: String) : ResolvedDirectivePath
        data object IoError : ResolvedDirectivePath
    }

    private class UnsafePathException(val code: String) : IOException("Target-release path rejected: $code")

    private data class TargetFileIdentity(
        val realParent: Path,
        val parentFileKey: Any?,
        val fileName: String,
        val fileKey: Any?,
        val resolvedFileKey: Any? = null,
    )

    private fun verifyNoSymlinkDirectoryChain(directory: Path): Boolean {
        val root = directory.root ?: return false
        var current = root
        try {
            val rootAttrs = Files.readAttributes(current, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (rootAttrs.isSymbolicLink || !rootAttrs.isDirectory) return false
            for (i in 0 until directory.nameCount) {
                val segment = directory.getName(i).toString()
                if (segment == "." || segment == "..") return false
                current = current.resolve(segment)
                val attrs = Files.readAttributes(current, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (attrs.isSymbolicLink || !attrs.isDirectory) return false
            }
            return true
        } catch (_: IOException) {
            return false
        }
    }

    private fun resolveControlledDirectiveFile(directiveFile: Path): ResolvedDirectivePath {
        val mountDir = directiveFile.parent ?: return ResolvedDirectivePath.Unsafe("directive_parent_missing")
        if (!verifyNoSymlinkDirectoryChain(mountDir)) {
            return ResolvedDirectivePath.Unsafe("directive_dir_unsafe_or_missing")
        }
        val fileName = directiveFile.fileName?.toString()
            ?: return ResolvedDirectivePath.Unsafe("directive_filename_missing")
        val directAttrs = try {
            Files.readAttributes(directiveFile, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return ResolvedDirectivePath.Missing
        } catch (_: IOException) {
            return ResolvedDirectivePath.IoError
        }
        if (!directAttrs.isSymbolicLink) {
            return if (directAttrs.isRegularFile) {
                ResolvedDirectivePath.Regular(directiveFile, viaConfigMapProjection = false)
            } else {
                ResolvedDirectivePath.Unsafe("directive_not_regular_file")
            }
        }

        val leafLinkTarget = try {
            Files.readSymbolicLink(directiveFile)
        } catch (_: NoSuchFileException) {
            return ResolvedDirectivePath.Missing
        } catch (_: IOException) {
            return ResolvedDirectivePath.IoError
        }
        val expectedLeafTarget = Path.of("..data", fileName)
        if (leafLinkTarget.isAbsolute || leafLinkTarget != expectedLeafTarget) {
            return ResolvedDirectivePath.Unsafe("directive_symlink_outside_projection")
        }

        val dotData = mountDir.resolve("..data")
        val dotDataAttrs = try {
            Files.readAttributes(dotData, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return ResolvedDirectivePath.Missing
        } catch (_: IOException) {
            return ResolvedDirectivePath.IoError
        }
        if (!dotDataAttrs.isSymbolicLink) {
            return ResolvedDirectivePath.Unsafe("directive_projection_dotdata_not_symlink")
        }
        val genDirTarget = try {
            Files.readSymbolicLink(dotData)
        } catch (_: NoSuchFileException) {
            return ResolvedDirectivePath.Missing
        } catch (_: IOException) {
            return ResolvedDirectivePath.IoError
        }
        val genDirName = genDirTarget.toString()
        if (genDirTarget.isAbsolute ||
            genDirTarget.nameCount != 1 ||
            genDirName == "." ||
            genDirName == ".." ||
            '/' in genDirName ||
            '\\' in genDirName ||
            !ValidSafeProjectionDirRegex.matches(genDirName)
        ) {
            return ResolvedDirectivePath.Unsafe("directive_projection_target_unsafe")
        }

        val genDir = mountDir.resolve(genDirName)
        val genDirAttrs = try {
            Files.readAttributes(genDir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return ResolvedDirectivePath.Missing
        } catch (_: IOException) {
            return ResolvedDirectivePath.IoError
        }
        if (genDirAttrs.isSymbolicLink || !genDirAttrs.isDirectory || genDir.parent != mountDir) {
            return ResolvedDirectivePath.Unsafe("directive_projection_dir_unsafe")
        }

        val leafFile = genDir.resolve(fileName)
        val leafAttrs = try {
            Files.readAttributes(leafFile, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return ResolvedDirectivePath.Missing
        } catch (_: IOException) {
            return ResolvedDirectivePath.IoError
        }
        if (leafAttrs.isSymbolicLink || !leafAttrs.isRegularFile || leafFile.parent != genDir) {
            return ResolvedDirectivePath.Unsafe("directive_projection_leaf_unsafe")
        }

        val canonicalMount = try {
            mountDir.toRealPath(LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return ResolvedDirectivePath.IoError
        }
        val canonicalLeaf = try {
            leafFile.toRealPath(LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return ResolvedDirectivePath.Missing
        } catch (_: IOException) {
            return ResolvedDirectivePath.IoError
        }
        if (!canonicalLeaf.startsWith(canonicalMount)) {
            return ResolvedDirectivePath.Unsafe("directive_projection_escape")
        }
        return ResolvedDirectivePath.Regular(canonicalLeaf, viaConfigMapProjection = true)
    }

    private fun inspectTargetIdentity(path: Path, isDirective: Boolean): TargetFileIdentity? {
        val parent = path.parent ?: return null
        val fileName = path.fileName?.toString() ?: return null
        if (!verifyNoSymlinkDirectoryChain(parent)) return null
        val parentAttrs = try {
            Files.readAttributes(parent, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return null
        }
        if (parentAttrs.isSymbolicLink || !parentAttrs.isDirectory) return null
        val realParent = try {
            parent.toRealPath(LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return null
        }
        val fileAttrs = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            null
        } catch (_: IOException) {
            return null
        }
        if (fileAttrs != null && !isDirective && (fileAttrs.isSymbolicLink || !fileAttrs.isRegularFile)) {
            return null
        }
        val resolvedFileKey = if (isDirective) {
            when (val resolved = resolveControlledDirectiveFile(path)) {
                is ResolvedDirectivePath.Regular -> try {
                    Files.readAttributes(resolved.realFile, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
                } catch (_: IOException) {
                    null
                }
                else -> null
            }
        } else {
            null
        }
        return TargetFileIdentity(
            realParent = realParent,
            parentFileKey = parentAttrs.fileKey(),
            fileName = fileName,
            fileKey = fileAttrs?.fileKey(),
            resolvedFileKey = resolvedFileKey,
        )
    }

    private fun sameDirectory(a: TargetFileIdentity, b: TargetFileIdentity): Boolean =
        a.realParent == b.realParent ||
            (a.parentFileKey != null && b.parentFileKey != null && a.parentFileKey == b.parentFileKey)

    private fun aliasesSameTarget(a: TargetFileIdentity, b: TargetFileIdentity): Boolean {
        if (sameDirectory(a, b) && a.fileName == b.fileName) return true
        if (a.fileKey != null && b.fileKey != null && a.fileKey == b.fileKey) return true
        if (a.resolvedFileKey != null && b.fileKey != null && a.resolvedFileKey == b.fileKey) return true
        if (b.resolvedFileKey != null && a.fileKey != null && b.resolvedFileKey == a.fileKey) return true
        return false
    }

    private fun verifyRuntimePathIsolation(
        directiveFile: Path,
        stateFile: Path,
        bootstrapAnchorFile: Path?,
    ): Boolean {
        val directiveId = inspectTargetIdentity(directiveFile, isDirective = true) ?: return false
        val stateId = inspectTargetIdentity(stateFile, isDirective = false) ?: return false
        if (sameDirectory(directiveId, stateId) || aliasesSameTarget(directiveId, stateId)) return false
        if (stateId.realParent.startsWith(directiveId.realParent) || directiveId.realParent.startsWith(stateId.realParent)) {
            return false
        }
        if (bootstrapAnchorFile != null) {
            val bootId = inspectTargetIdentity(bootstrapAnchorFile, isDirective = false) ?: return false
            if (sameDirectory(directiveId, bootId) || aliasesSameTarget(directiveId, bootId)) return false
            if (bootId.realParent.startsWith(directiveId.realParent) || directiveId.realParent.startsWith(bootId.realParent)) {
                return false
            }
            if (aliasesSameTarget(stateId, bootId)) return false
        }
        return true
    }

    private fun readBoundedRegularFileNoFollow(path: Path, maxBytes: Int): ByteArray {
        val attrsBefore = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (attrsBefore.isSymbolicLink || !attrsBefore.isRegularFile) {
            throw UnsafePathException("not_regular_file")
        }
        if (attrsBefore.size() !in 1L..maxBytes.toLong()) {
            throw UnsafePathException("invalid_file_size_${attrsBefore.size()}")
        }
        val output = ByteArrayOutputStream(attrsBefore.size().toInt())
        val attrsAfter: BasicFileAttributes
        var total = 0
        FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            if (channel.size() !in 1L..maxBytes.toLong()) {
                throw UnsafePathException("invalid_file_size_${channel.size()}")
            }
            val buffer = ByteBuffer.allocate(4096)
            while (true) {
                buffer.clear()
                val read = channel.read(buffer)
                if (read <= 0) break
                total += read
                if (total > maxBytes) throw UnsafePathException("file_too_large")
                output.write(buffer.array(), 0, read)
            }
            attrsAfter = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }
        if (attrsAfter.isSymbolicLink || !attrsAfter.isRegularFile) {
            throw UnsafePathException("file_changed_during_read")
        }
        val beforeKey = attrsBefore.fileKey()
        val afterKey = attrsAfter.fileKey()
        if ((beforeKey != null || afterKey != null) && beforeKey != afterKey) {
            throw UnsafePathException("file_identity_changed_during_read")
        }
        if (attrsAfter.lastModifiedTime() != attrsBefore.lastModifiedTime() ||
            attrsAfter.size() != attrsBefore.size() ||
            total.toLong() != attrsAfter.size()
        ) {
            throw UnsafePathException("file_changed_during_read")
        }
        return output.toByteArray()
    }
}
