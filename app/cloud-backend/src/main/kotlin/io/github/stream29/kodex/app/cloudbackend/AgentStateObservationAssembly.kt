package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.backend.persistence.CloudCommitHints
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.auth.AuthRevocationScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope

/**
 * Concrete single-process API A72 target-scoped observation stack bound to [CloudBackendAssembly]'s
 * single [CloudTurnRecoveryGate], shared [CloudCommitHints], and single
 * [CloudTurnRecoveryCoordinator] (§2.6, §3.3, §4.5, U14).
 *
 * Invariants:
 * - Strictly API-only: never instantiated or started on Worker-only processes (`!role.runsApi`).
 * - Opens zero extra Redis connections and launches zero per-target polling loops: shares the
 *   process-level `CloudTurnRecoveryCoordinator` event stream, in-memory `CloudCommitHints` relay,
 *   and existing auth revocation / membership / tenant-deletion hooks.
 * - Passes `coveredDurableOwnersProvider = null` and `coveredLiveOwnersProvider = null` to
 *   [AgentStateProcessHintBridge] while G168's internal aggregate/delta encoders remain untapped,
 *   guaranteeing lossless conservative recheck wakes for every held A72 stream (including owners
 *   concurrently observed via G168) without skipping wakes or leaking personal `H` / `ActiveSet`.
 * - Never registers HTTP/business routes or alters authentication/authorization scopes; every
 *   outbound A72 frame stays gated inside [reader] and [stream] behind live `AgentAction.Observe`
 *   and independent `AgentAction.ListAgents`.
 */
internal class InstalledAgentStateObservation(
    val hintBridge: AgentStateProcessHintBridge,
    val reader: AgentStateObservationReader,
    val stream: AgentStateObservationStream,
) : CoroutineCloseable {
    val isClosed: Boolean
        get() = hintBridge.isClosed

    val revocations: AgentStateRevocationBindings
        get() = hintBridge.revocations

    fun snapshot(): AgentStateProcessHintBridgeSnapshot = hintBridge.snapshot()

    /**
     * Starts the single in-memory personal commit-hint relay on [parentScope] using
     * `CoroutineStart.UNDISPATCHED`. Idempotent while open; throws `BackendStopping` if closed or
     * draining.
     */
    fun start(parentScope: CoroutineScope) {
        hintBridge.startPersonalCommitHintRelay(parentScope)
    }

    /** Signals held A72 streams to re-verify live credentials after local AgentCli revocations. */
    fun notifyAgentCliCredentialsRevoked(): Int =
        hintBridge.hubs.revocations.onAuthRevocationScope(AuthRevocationScope.AgentCli)

    /** Signals held A72 streams to re-verify live credentials after local device/env token revocations. */
    fun notifyDeviceTokenRevoked(): Int =
        hintBridge.hubs.revocations.onAuthRevocationScope(AuthRevocationScope.All)

    /** Signals held A72 streams to re-verify live credentials after local browser session logout. */
    suspend fun notifyBrowserSessionRevoked() {
        revocations.onReverifySubscriptions(AuthRevocationScope.All)
    }

    /** Signals held A72 streams (including cross-owner tenant managers) after owner deletion/revocation. */
    fun notifyOwnerAccessChanged(owner: ProjectionOwner): Int =
        revocations.onUserAccessChanged(
            tenantId = owner.tenantId,
            userId = owner.ownerUserId,
            includeTenantManagers = true,
        )

    /** Signals held A72 streams (including cross-owner tenant managers) after user deletion/revocation. */
    fun notifyUserAccessChanged(tenantId: TenantId, userId: UserId): Int =
        revocations.onUserAccessChanged(
            tenantId = tenantId,
            userId = userId,
            includeTenantManagers = true,
        )

    /** Signals all held A72 streams in [tenantId] after verified tenant deletion/revocation. */
    fun notifyTenantAccessChanged(tenantId: TenantId): Int =
        revocations.onTenantAccessChanged(tenantId)

    /** Signals held A72 streams conservatively when unspecified member removals are pending. */
    fun notifyMemberRemovalsPending(): Int =
        revocations.onMemberRemovalsPending()

    /**
     * Permanently stops the commit-hint relay and closes both A72 wake hubs inside `NonCancellable`.
     * Idempotent.
     */
    override suspend fun close() {
        hintBridge.close()
    }
}

/**
 * Creates the single API-process A72 [InstalledAgentStateObservation] bundle prior to binding the
 * process-level [CloudTurnRecoveryCoordinator] so coordinator events fan out into
 * [InstalledAgentStateObservation.hintBridge] from startup (§2.6, §3.3, §4.5, U14).
 */
internal fun createCloudAgentStateObservation(
    database: PostgresDatabase,
    turnStore: RedisTurnStoreHandle,
    recoveryGate: CloudTurnRecoveryGate,
    commitHints: CloudCommitHints,
    isDraining: () -> Boolean,
    readerConfig: AgentStateObservationReaderConfig = AgentStateObservationReaderConfig(),
): InstalledAgentStateObservation {
    val hintBridge = AgentStateProcessHintBridge(
        turnStore = turnStore,
        recoveryGate = recoveryGate,
        commitHints = commitHints,
        coveredDurableOwnersProvider = null,
        coveredLiveOwnersProvider = null,
        isDraining = isDraining,
    )
    val reader = AgentStateObservationReader(
        database = database,
        turnStore = turnStore,
        recoveryGate = recoveryGate,
        config = readerConfig,
        dispatcher = database.ioDispatcher,
    )
    val stream = AgentStateObservationStream(
        reader = reader,
        wakeSource = hintBridge.wakeSource,
    )
    return InstalledAgentStateObservation(
        hintBridge = hintBridge,
        reader = reader,
        stream = stream,
    )
}

/**
 * Executes all authoritative revocation re-verification [consumers] in order, propagating
 * [CancellationException] immediately and aggregating any non-cancellation failures so no consumer
 * can silence sibling SSE, G168, or A72 revocation handlers.
 */
internal suspend fun runAuthReverifyConsumers(
    vararg consumers: suspend () -> Unit,
) {
    var primaryFailure: Throwable? = null
    for (consumer in consumers) {
        try {
            consumer()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            val existing = primaryFailure
            if (existing == null) {
                primaryFailure = failure
            } else if (existing !== failure) {
                existing.addSuppressed(failure)
            }
        }
    }
    primaryFailure?.let { throw it }
}
