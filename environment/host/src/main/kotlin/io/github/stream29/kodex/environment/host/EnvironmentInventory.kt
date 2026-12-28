@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.environment.host

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentConnectUnixScriptPath
import io.github.stream29.kodex.env.protocol.EnvironmentConnectWindowsScriptPath
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemRequest
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemResponse
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentNameMatch
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.matchEnvironmentName
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

@Serializable
public data class StoredEnvironmentEnrollment(
    public val caller: UserContext,
    public val owner: ResourceOwner,
    public val displayName: String? = null,
    public val foreground: Boolean = false,
    public val backendUrl: String,
    public val expiresAtEpochMillis: Long,
)

public sealed interface RedeemEnrollmentResult {
    public data class Redeemed(public val response: EnvironmentEnrollmentRedeemResponse) : RedeemEnrollmentResult
    public data object InvalidOrExpired : RedeemEnrollmentResult
    public data object RateLimited : RedeemEnrollmentResult
}

public class InvalidEnvironmentConnectRequest : Exception()

public fun posixSingleQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"

public fun psSingleQuote(value: String): String =
    "'" + value.replace("'", "''") + "'"

private val inventoryLogger = KotlinLogging.logger {}

public class EnvironmentInventory internal constructor(
    private val channel: EnvironmentChannel,
    private val rateLimiter: IpAttemptLimiter,
    private val newEnrollmentToken: () -> String,
    private val ttl: Duration = 15.minutes,
) {
    private val store = channel.store
    private val auth = channel.auth
    private val owners = channel.owners
    private val clock = channel.clock
    private val environmentTokenRevocationListeners = CopyOnWriteArrayList<(List<String>) -> Unit>()

    public fun addEnvironmentTokenRevocationListener(listener: (List<String>) -> Unit): () -> Unit {
        environmentTokenRevocationListeners += listener
        return { environmentTokenRevocationListeners -= listener }
    }

    private val inventoryLock = Mutex()
    private val _environments = MutableStateFlow(store.listEnvironments().map { it.descriptor() })
    /** Internal mount for backend runtimes. User-facing streams must use [observe]. */
    public val runtimeEnvironments: StateFlow<List<EnvironmentDescriptor>> = _environments.asStateFlow()

    public fun observe(caller: UserContext): Flow<List<EnvironmentDescriptor>> = runtimeEnvironments
        .map { inventory -> inventory.mapNotNull { it.forCaller(caller) } }.distinctUntilChanged()

    public fun snapshot(caller: UserContext): List<EnvironmentDescriptor> =
        runtimeEnvironments.value.mapNotNull { it.forCaller(caller) }

    private fun PersistedEnvironmentRecord.descriptor() = EnvironmentDescriptor(
        environmentId = environmentId,
        owner = owner,
        displayName = displayName,
        osPlatform = osPlatform,
        hostname = hostname,
        status = if (revokedAt == null) EnvironmentStatus.Offline else EnvironmentStatus.Revoked,
        connectionGeneration = null,
        lastHeartbeatEpochMillis = lastHeartbeatAt?.toEpochMilliseconds(),
    )

    /** Hot path: inventory changes are observed separately. Only leases are volatile per read. */
    public suspend fun list(caller: UserContext): List<EnvironmentDescriptor> =
        projectOwners(snapshot(caller))

    public suspend fun get(caller: UserContext, environmentId: EnvironmentId): EnvironmentDescriptor? =
        _environments.value.firstOrNull { it.environmentId == environmentId }?.forCaller(caller)
            ?.withOwner(owners.current(environmentId))

    private suspend fun bindEnvironmentRecord(
        caller: UserContext,
        environmentId: EnvironmentId,
    ): PersistedEnvironmentRecord? =
        withContext(store.ioDispatcher) { store.bindEnvironment(caller, environmentId) }

    public suspend fun canBindEnvironment(caller: UserContext, environmentId: EnvironmentId): Boolean =
        bindEnvironmentRecord(caller, environmentId)?.owner.isVisibleEnvironmentOwner(caller)

    public suspend fun bindEnvironment(caller: UserContext, environmentId: EnvironmentId): EnvironmentDescriptor? {
        val record = bindEnvironmentRecord(caller, environmentId) ?: return null
        return record.descriptor().forCaller(caller)?.withOwner(owners.current(environmentId))
    }

    /**
     * Matches a managed environment name against committed visible records for locating its ID only.
     * The matched descriptor does not reflect live online status or connection generation;
     * rename receipts still report post-write state.
     */
    public suspend fun matchManagedEnvironment(caller: UserContext, name: String): EnvironmentNameMatch =
        withContext(store.ioDispatcher) { store.listVisibleEnvironments(caller) }
            .mapNotNull { it.descriptor().forCaller(caller) }
            .matchEnvironmentName(name)

    private suspend fun projectOwners(inventory: List<EnvironmentDescriptor>): List<EnvironmentDescriptor> {
        val activeIds = inventory.mapNotNull { descriptor ->
            if (descriptor.status == EnvironmentStatus.Revoked) null else descriptor.environmentId
        }
        val online = owners.snapshot(activeIds)
        return inventory.map { it.withOwner(online[it.environmentId]) }
    }

    private fun EnvironmentDescriptor.withOwner(owner: EnvironmentOwner?): EnvironmentDescriptor {
        if (status == EnvironmentStatus.Revoked) return this
        val generation = owner?.takeIf { it.envOwner == this.owner }?.generation
        return copy(
            status = if (generation == null) EnvironmentStatus.Offline else EnvironmentStatus.Online,
            connectionGeneration = generation,
        )
    }

    internal suspend fun refreshEnvironments(): List<EnvironmentDescriptor> = inventoryLock.withLock {
        val inventory = withContext(store.ioDispatcher) { store.listEnvironments() }.map { it.descriptor() }
        val projected = projectOwners(inventory)
        _environments.update { previous ->
            val remembered = previous.associateBy { it.environmentId }
            projected.map { descriptor ->
                val prior = remembered[descriptor.environmentId]?.lastHeartbeatEpochMillis
                if (prior != null && prior > (descriptor.lastHeartbeatEpochMillis ?: Long.MIN_VALUE)) {
                    descriptor.copy(lastHeartbeatEpochMillis = prior)
                } else descriptor
            }
        }
        _environments.value
    }

    public suspend fun observeEnvironmentDirectory() {
        while (true) {
            try {
                owners.withSubscription(owners.changes, capacity = 1) { signals ->
                    while (true) {
                        refreshEnvironments()
                        // Lease expiry after a crash publishes nothing.
                        if (withTimeoutOrNull(channel.config.deadTimeoutMillis) { signals.receiveCatching().isClosed } == true) {
                            break
                        }
                    }
                }
                return
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                inventoryLogger.warn(channel.diagnostics.forLog(failure)) { "Environment inventory refresh failed; resubscribing." }
                delay(1_000L)
            }
        }
    }

    public suspend fun revoke(
        caller: UserContext,
        expectedOwner: ResourceOwner,
        environmentId: EnvironmentId,
    ): Boolean {
        val (revokedInDb, revokedIds) = channel.admissionLockFor(environmentId).withLock {
            withContext(store.ioDispatcher) {
                channel.onRevoked.revoke(caller, expectedOwner, environmentId)
            }
        }
        if (!revokedInDb) return false
        val active = channel.liveSession(environmentId)
        if (active != null) channel.detachSession(active, DisconnectReason.EnvironmentRevoked)
        if (revokedIds.isNotEmpty()) {
            for (listener in environmentTokenRevocationListeners) {
                listener(revokedIds)
            }
        }
        channel.injector.revokeByEnvironment(environmentId)
        owners.signal(owners.takeover(environmentId))
        owners.signal(owners.changes)
        refreshEnvironments()
        return true
    }

    public suspend fun rename(
        caller: UserContext,
        expectedOwner: ResourceOwner,
        environmentId: EnvironmentId,
        displayName: String,
    ): EnvironmentDescriptor? {
        val name = requireNotNull(normalizeOptionalEnvironmentDisplayName(displayName))
        return channel.admissionLockFor(environmentId).withLock {
            val matched = withContext(store.ioDispatcher) {
                store.renameEnvironment(caller, expectedOwner, environmentId, name)
            }
            if (!matched) return@withLock null
            owners.signal(owners.changes)
            refreshEnvironments()
                .firstOrNull { it.environmentId == environmentId }?.forCaller(caller)
        }
    }

    public suspend fun transferScope(
        caller: UserContext,
        environmentId: EnvironmentId,
        targetScope: ResourceScope,
    ): EnvironmentScopeTransferResult {
        val (result, active) = channel.admissionLockFor(environmentId).withLock {
            val transfer = withContext(store.ioDispatcher) {
                store.transferEnvironmentScope(caller, environmentId, targetScope)
            }
            if (transfer !is EnvironmentScopeTransferResult.Transferred || !transfer.changed) {
                return transfer
            }
            transfer to channel.liveSession(environmentId)
        }
        if (active != null && active.envOwner != result.owner) {
            channel.detachSession(active, DisconnectReason.SocketClosed)
        }
        owners.signal(owners.takeover(environmentId))
        owners.signal(owners.changes)
        refreshEnvironments()
        return result
    }

    internal fun updateLiveHeartbeatInMemory(
        environmentId: EnvironmentId,
        generation: ConnectionGeneration,
        heartbeatEpochMillis: Long,
    ) {
        _environments.update { current ->
            current.map { descriptor ->
                if (descriptor.environmentId == environmentId && descriptor.connectionGeneration == generation &&
                    heartbeatEpochMillis > (descriptor.lastHeartbeatEpochMillis ?: Long.MIN_VALUE)
                ) descriptor.copy(lastHeartbeatEpochMillis = heartbeatEpochMillis) else descriptor
            }
        }
    }

    public suspend fun createConnectCommand(
        caller: UserContext,
        owner: ResourceOwner,
        backendBaseUrl: String,
        request: EnvironmentConnectRequest,
    ): EnvironmentConnectCommand {
        require(owner.canWriteBy(caller)) { "Cannot enroll an environment for this owner." }
        val cleanName = try {
            normalizeOptionalEnvironmentDisplayName(request.displayName)
        } catch (invalid: IllegalArgumentException) {
            throw IllegalArgumentException(invalid.message ?: "Invalid environment display name.", InvalidEnvironmentConnectRequest())
        }
        val cleanBaseUrl = backendBaseUrl.trim().trimEnd('/')
        require(cleanBaseUrl.isNotBlank()) { "Public backend URL is required to issue an environment connect command." }

        val token = "kdex_enr_${newEnrollmentToken()}"
        val expiresAt = clock.now() + ttl
        val stored = StoredEnvironmentEnrollment(
            caller = caller,
            owner = owner,
            displayName = cleanName,
            foreground = request.foreground,
            backendUrl = cleanBaseUrl,
            expiresAtEpochMillis = expiresAt.toEpochMilliseconds(),
        )
        auth.issueEnrollment(token, stored, ttl)

        val unixArgs = buildList {
            add("--token")
            add(token)
            if (cleanName != null) {
                add("--name")
                add(posixSingleQuote(cleanName))
            }
            if (request.foreground) add("--foreground")
        }.joinToString(" ")
        val unixCmd = "curl -fsSL ${posixSingleQuote("$cleanBaseUrl$EnvironmentConnectUnixScriptPath")} | sh -s -- $unixArgs"

        val winParams = buildList {
            add("-Token ${psSingleQuote(token)}")
            if (cleanName != null) add("-Name ${psSingleQuote(cleanName)}")
            if (request.foreground) add("-Foreground")
        }.joinToString(" ")
        val windowsCmd = "& ([scriptblock]::Create((irm ${psSingleQuote("$cleanBaseUrl$EnvironmentConnectWindowsScriptPath")}))) $winParams"

        return EnvironmentConnectCommand(
            unixCommand = unixCmd,
            windowsCommand = windowsCmd,
            expiresAt = expiresAt,
            displayName = cleanName,
            foreground = request.foreground,
        )
    }

    public suspend fun redeem(
        clientIp: String,
        request: EnvironmentEnrollmentRedeemRequest,
        issuer: EnvironmentEnrollmentIssuer,
    ): RedeemEnrollmentResult {
        if (!rateLimiter.tryAcquire(clientIp)) return RedeemEnrollmentResult.RateLimited

        val token = request.enrollmentToken.trim()
        if (token.isBlank() || token.any { it.isWhitespace() || it.isISOControl() }) {
            return RedeemEnrollmentResult.InvalidOrExpired
        }
        val stored = auth.consumeEnrollment(token) ?: return RedeemEnrollmentResult.InvalidOrExpired

        if (stored.expiresAtEpochMillis <= clock.now().toEpochMilliseconds()) return RedeemEnrollmentResult.InvalidOrExpired

        val candidateTargetName = runCatching {
            normalizeOptionalEnvironmentDisplayName(request.displayName)
                ?: normalizeOptionalEnvironmentDisplayName(request.hostname)
        }.getOrNull()
        val envId = EnvironmentId(UUID.randomUUID().toString())
        val displayName = stored.displayName
            ?: candidateTargetName
            ?: "env-${envId.value.take(8)}"

        val (agentIssued, clientIssued) = issuer.issueDeviceTokens(stored.caller, stored.owner, envId, displayName)
        return RedeemEnrollmentResult.Redeemed(
            EnvironmentEnrollmentRedeemResponse(
                environmentId = envId,
                displayName = displayName,
                agentToken = agentIssued,
                clientToken = clientIssued,
                backendUrl = stored.backendUrl,
            ),
        )
    }
}

private fun ResourceOwner?.isVisibleEnvironmentOwner(caller: UserContext): Boolean {
    val resource = this ?: return false
    return resource != ResourceOwner.Platform && resource.isVisibleTo(caller)
}

internal fun EnvironmentDescriptor.forCaller(caller: UserContext): EnvironmentDescriptor? {
    val resource = owner?.takeIf { it.isVisibleEnvironmentOwner(caller) } ?: return null
    return if (resource.canWriteBy(caller)) this else copy(hostname = "", readOnly = true)
}
