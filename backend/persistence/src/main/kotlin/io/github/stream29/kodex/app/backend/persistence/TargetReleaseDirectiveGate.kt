package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentturn.redis.DefaultTurnExecutionKeyPrefix
import io.github.stream29.kodex.app.backend.persistence.schema.KodexRuntimeSchemaPhase
import io.github.stream29.kodex.auth.CanonicalCommandAdmissionRedisRoot
import io.github.stream29.kodex.auth.CanonicalTurnExecutionKeyPrefix
import io.github.stream29.kodex.auth.CanonicalTurnStreamingKeyPrefix
import io.github.stream29.kodex.auth.CanonicalTurnWakeupStreamKey
import io.github.stream29.kodex.auth.TargetReleaseDirectiveCore
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups

public typealias ExpectedRedisKeyRoots = io.github.stream29.kodex.auth.ExpectedRedisKeyRoots

public typealias TargetReleaseDirectiveConfig = io.github.stream29.kodex.auth.TargetReleaseDirectiveConfig

public typealias TargetReleaseBootstrapAnchor = io.github.stream29.kodex.auth.TargetReleaseBootstrapAnchor

public typealias PrePoolObservedAuthorization = io.github.stream29.kodex.auth.PrePoolObservedAuthorization

/**
 * Enforces the `0.24.0` Redis key-root separation and continuity contract (`P1-09`), delegating
 * pure contract validation to `:auth` while asserting live Redis constant alignment.
 */
public fun validateRedisKeyRootsContract(
    actual: ExpectedRedisKeyRoots,
    requireEnvTerminal: Boolean,
    expectedOrderRoots: ExpectedRedisKeyRoots? = null,
): ExpectedRedisKeyRoots {
    check(DefaultTurnExecutionKeyPrefix == CanonicalTurnExecutionKeyPrefix) {
        "Turn execution prefix constant drift: '$DefaultTurnExecutionKeyPrefix' != '$CanonicalTurnExecutionKeyPrefix'."
    }
    check(CommandAdmissionRedisRoot == CanonicalCommandAdmissionRedisRoot) {
        "Command admission root constant drift: '$CommandAdmissionRedisRoot' != '$CanonicalCommandAdmissionRedisRoot'."
    }
    val validated = io.github.stream29.kodex.auth.validateRedisKeyRootsContract(
        actual = actual,
        requireEnvTerminal = requireEnvTerminal,
        expectedOrderRoots = expectedOrderRoots,
    )
    require(RedisTurnWakeups.streamKeyFor(validated.turnKeyPrefix) == CanonicalTurnWakeupStreamKey) {
        "Derived Redis wakeup stream key must equal '$CanonicalTurnWakeupStreamKey'."
    }
    require(turnStreamingKeyPrefix(validated.turnKeyPrefix) == CanonicalTurnStreamingKeyPrefix) {
        "Derived Redis streaming key prefix must equal '$CanonicalTurnStreamingKeyPrefix'."
    }
    return validated
}

/**
 * Verified target-release authorization record emitted on startup/restart after jointly checking
 * the independent order bindings, the projected ConfigMap directive, the persisted `emptyDir`
 * generation state (or one-time certified bootstrap anchor on first start), the bound pre-pool
 * observation, and the post-lock PostgreSQL schema phase (`L0` / `L1` / `F`).
 */
public data class VerifiedTargetReleaseAuthorization(
    public val phase: KodexRuntimeSchemaPhase,
    public val operationId: String?,
    public val generation: Long?,
)

/**
 * Persistence-layer facade over [TargetReleaseDirectiveCore] enforcing HU39 §5 L50 startup/restart
 * target-release authorization against typed [KodexRuntimeSchemaPhase].
 */
public object TargetReleaseDirectiveGate {
    public fun validatePrePool(
        config: TargetReleaseDirectiveConfig,
        role: String,
        compiledVersion: String,
    ): PrePoolObservedAuthorization? = TargetReleaseDirectiveCore.validatePrePool(
        config = config,
        role = role,
        compiledVersion = compiledVersion,
    )

    public fun verifyPostLockAndPersist(
        config: TargetReleaseDirectiveConfig,
        role: String,
        compiledVersion: String,
        phase: KodexRuntimeSchemaPhase,
        prePoolObservation: PrePoolObservedAuthorization?,
    ): VerifiedTargetReleaseAuthorization {
        if (config.configured) {
            check(prePoolObservation != null) {
                "Target-release post-lock verification requires the bound PrePoolObservedAuthorization from validatePrePool()."
            }
        }
        val verified = TargetReleaseDirectiveCore.verifyPostLockAndPersist(
            config = config,
            role = role,
            compiledVersion = compiledVersion,
            phaseName = phase.name,
            prePoolObservation = prePoolObservation,
        )
        return VerifiedTargetReleaseAuthorization(
            phase = phase,
            operationId = verified.operationId,
            generation = verified.generation,
        )
    }
}
