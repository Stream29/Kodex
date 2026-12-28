package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.auth.AuthReason
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.auth.sha256Hex
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemRequest
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.environment.host.ActiveConnectionAuthCheck
import io.github.stream29.kodex.environment.host.EnvironmentAuthPort
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.environment.host.RedeemEnrollmentResult
import io.github.stream29.kodex.environment.host.StoredEnvironmentEnrollment
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal val WireJson: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = true }

@Serializable
private class EnrollmentGrant(
    val enrollment: StoredEnvironmentEnrollment, val createdAt: Instant,
) {
    val scope: ResourceScope get() = if (enrollment.owner is ResourceOwner.Tenant) ResourceScope.Tenant else ResourceScope.User
}

private class Redemption(val request: EnvironmentEnrollmentRedeemRequest) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<Redemption>
    val grant = AtomicReference<EnrollmentGrant?>()
}

public class CloudEnvironmentAuth(
    private val redis: SharedRedisClient,
    private val tokenStore: PostgresAuthTokenStore,
    namespace: String,
) : EnvironmentAuthPort {
    private val keyPrefix = "kodex:env-connect:$namespace:v30"
    public val rateLimiter: RedisIpAttemptLimiter = RedisIpAttemptLimiter(redis, namespace, "enrollment", 20, 1.minutes)

    override val backendInstanceId: BackendInstanceId = tokenStore.getBackendInstanceId()
    override fun isTokenActive(tokenId: String): Boolean = tokenStore.isTokenActive(tokenId)
    override fun findRevokedConnections(
        connections: Collection<ActiveConnectionAuthCheck>,
    ): Set<ActiveConnectionAuthCheck> = tokenStore.findRevokedConnections(connections)

    override suspend fun issueEnrollment(token: String, enrollment: StoredEnvironmentEnrollment, ttl: Duration) {
        if (!enrollment.owner.canWriteBy(enrollment.caller)) throw AuthRejected(AuthReason.FORBIDDEN)
        val created = withContext(tokenStore.ioDispatcher) { tokenStore.approverCreatedAt(enrollment.caller) }
        val grant = EnrollmentGrant(enrollment, created)
        val key = "$keyPrefix:${sha256Hex(token)}"
        val ttlSeconds = ttl.inWholeSeconds.coerceAtLeast(1L)
        redis.connectStrings().async().setex(key, ttlSeconds, WireJson.encodeToString(grant))
            .awaitRedisCancellable()
    }

    public suspend fun redeem(
        inventory: EnvironmentInventory, clientIp: String, request: EnvironmentEnrollmentRedeemRequest,
    ): RedeemEnrollmentResult = withContext(Redemption(request)) {
        try {
            inventory.redeem(clientIp, request) { caller, owner, id, name ->
                val grant = currentCoroutineContext()[Redemption]?.grant?.get() ?: throw AuthRejected(AuthReason.FORBIDDEN)
                if (grant.enrollment.caller != caller || grant.enrollment.owner != owner) throw AuthRejected(AuthReason.FORBIDDEN)
                issueDeviceTokens(id, name)
            }
        } catch (_: AuthRejected) {
            RedeemEnrollmentResult.InvalidOrExpired
        }
    }

    override suspend fun consumeEnrollment(token: String): StoredEnvironmentEnrollment? {
        val redemption = currentCoroutineContext()[Redemption] ?: return null
        if (token != redemption.request.enrollmentToken.trim() || redemption.request.osPlatform == null ||
            redemption.request.hostname.isNullOrBlank() || '\u0000' in redemption.request.hostname.orEmpty()) return null
        val key = "$keyPrefix:${sha256Hex(token)}"
        val raw = redis.connectStrings().async().getdel(key).awaitRedisCancellable() ?: return null
        val grant = try { WireJson.decodeFromString<EnrollmentGrant>(raw) } catch (_: IllegalArgumentException) { return null }
        if (!grant.enrollment.owner.canWriteBy(grant.enrollment.caller) ||
            redemption.request.scope?.let { it != grant.scope } == true) return null
        return grant.enrollment.takeIf { redemption.grant.compareAndSet(null, grant) }
    }

    override suspend fun issueDeviceTokens(environmentId: EnvironmentId, displayName: String): Pair<String, String> {
        val redemption = currentCoroutineContext()[Redemption] ?: throw AuthRejected(AuthReason.FORBIDDEN)
        val grant = redemption.grant.getAndSet(null) ?: throw AuthRejected(AuthReason.FORBIDDEN)
        return withContext(tokenStore.ioDispatcher) {
            val (agent, client) = tokenStore.createEnrolledEnvironmentTokens(
                grant.enrollment.caller, grant.createdAt, grant.scope, environmentId, displayName,
                checkNotNull(redemption.request.osPlatform), checkNotNull(redemption.request.hostname),
                Instant.fromEpochMilliseconds(grant.enrollment.expiresAtEpochMillis),
            )
            agent.plaintextToken to client.plaintextToken
        }
    }
}
