package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.auth.AuthReason
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.auth.sha256Hex
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemRequest
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.environment.host.ActiveConnectionAuthCheck
import io.github.stream29.kodex.environment.host.EnvironmentAuthPort
import io.github.stream29.kodex.environment.host.StoredEnvironmentEnrollment
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.resolveDeviceAuthOwner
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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal val WireJson: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = true }

@Serializable
private class EnrollmentGrant(
    val enrollment: StoredEnvironmentEnrollment, val approver: UserContext, val scope: ResourceScope, val createdAt: Instant,
)

private class Approval(val user: UserContext, val scope: ResourceScope) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<Approval>
}

private class Redemption(val request: EnvironmentEnrollmentRedeemRequest) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<Redemption>
    val grant = AtomicReference<EnrollmentGrant?>()
}

/** Scope the existing EnvironmentAuthPort calls to one approved connect command or one GETDEL redemption. */
public suspend fun <T> withEnrollmentApproval(
    caller: UserContext, scope: ResourceScope = ResourceScope.User, block: suspend () -> T,
): T {
    if (resolveDeviceAuthOwner(TokenRole.EnvironmentAgent, caller, scope) == null) throw AuthRejected(AuthReason.FORBIDDEN)
    return withContext(Approval(caller, scope)) { block() }
}

public suspend fun <T> withEnrollmentRedemption(
    request: EnvironmentEnrollmentRedeemRequest, block: suspend () -> T,
): T = withContext(Redemption(request)) { block() }

public class CloudEnvironmentAuth(
    private val redis: SharedRedisClient,
    private val tokenStore: PostgresAuthTokenStore,
    namespace: String,
) : EnvironmentAuthPort {
    private val keyPrefix = "kodex:env-connect:$namespace"
    public val rateLimiter: RedisIpAttemptLimiter = RedisIpAttemptLimiter(redis, namespace, "enrollment", 20, 1.minutes)

    override val backendInstanceId: BackendInstanceId = tokenStore.getBackendInstanceId()
    override fun isTokenActive(tokenId: String): Boolean = tokenStore.isTokenActive(tokenId)
    override fun findRevokedConnections(
        connections: Collection<ActiveConnectionAuthCheck>,
    ): Set<ActiveConnectionAuthCheck> = tokenStore.findRevokedConnections(connections)

    override suspend fun issueEnrollment(token: String, enrollment: StoredEnvironmentEnrollment, ttl: Duration) {
        val approval = currentCoroutineContext()[Approval] ?: throw AuthRejected(AuthReason.FORBIDDEN)
        val created = withContext(tokenStore.ioDispatcher) { tokenStore.approverCreatedAt(approval.user) }
        val grant = EnrollmentGrant(enrollment, approval.user, approval.scope, created)
        val key = "$keyPrefix:${sha256Hex(token)}"
        val ttlSeconds = ttl.inWholeSeconds.coerceAtLeast(1L)
        redis.connectStrings().async().setex(key, ttlSeconds, WireJson.encodeToString(grant))
            .awaitRedisCancellable()
    }

    override suspend fun consumeEnrollment(token: String): StoredEnvironmentEnrollment? {
        val redemption = currentCoroutineContext()[Redemption] ?: return null
        if (token != redemption.request.enrollmentToken.trim() || redemption.request.osPlatform == null ||
            redemption.request.hostname.isNullOrBlank()) return null
        val key = "$keyPrefix:${sha256Hex(token)}"
        val raw = redis.connectStrings().async().getdel(key).awaitRedisCancellable() ?: return null
        val grant = try { WireJson.decodeFromString<EnrollmentGrant>(raw) } catch (_: SerializationException) { return null }
        return grant.enrollment.takeIf { redemption.grant.compareAndSet(null, grant) }
    }

    override suspend fun issueDeviceTokens(environmentId: EnvironmentId, displayName: String): Pair<String, String> {
        val redemption = currentCoroutineContext()[Redemption] ?: throw AuthRejected(AuthReason.FORBIDDEN)
        val grant = redemption.grant.getAndSet(null) ?: throw AuthRejected(AuthReason.FORBIDDEN)
        return withContext(tokenStore.ioDispatcher) {
            val (agent, client) = tokenStore.createEnrolledEnvironmentTokens(
                grant.approver, grant.createdAt, grant.scope, environmentId, displayName,
                checkNotNull(redemption.request.osPlatform), checkNotNull(redemption.request.hostname),
                Instant.fromEpochMilliseconds(grant.enrollment.expiresAtEpochMillis),
            )
            agent.plaintextToken to client.plaintextToken
        }
    }
}
