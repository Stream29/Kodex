package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.auth.sha256Hex
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.environment.host.ActiveConnectionAuthCheck
import io.github.stream29.kodex.environment.host.EnvironmentAuthPort
import io.github.stream29.kodex.environment.host.StoredEnvironmentEnrollment
import io.github.stream29.kodex.utils.redis.RedisIpAttemptLimiter
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

internal val WireJson: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = true }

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
        val key = "$keyPrefix:${sha256Hex(token)}"
        val ttlSeconds = ttl.inWholeSeconds.coerceAtLeast(1L)
        redis.connectStrings().async().setex(key, ttlSeconds, WireJson.encodeToString(StoredEnvironmentEnrollment.serializer(), enrollment))
            .awaitRedisCancellable()
    }

    override suspend fun consumeEnrollment(token: String): StoredEnvironmentEnrollment? {
        val key = "$keyPrefix:${sha256Hex(token)}"
        val raw = redis.connectStrings().async().getdel(key).awaitRedisCancellable() ?: return null
        return runCatching { WireJson.decodeFromString(StoredEnvironmentEnrollment.serializer(), raw) }.getOrNull()
    }

    override suspend fun issueDeviceTokens(environmentId: EnvironmentId, displayName: String): Pair<String, String> =
        withContext(tokenStore.ioDispatcher) {
            val (agent, client) = tokenStore.createEnrolledEnvironmentTokens(environmentId, displayName)
            agent.plaintextToken to client.plaintextToken
        }
}
