package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal data class AcpCliHostKey(
    val sessionId: AcpSessionId,
    val bridgeId: String,
    val environmentId: EnvironmentId,
    val connectionGeneration: ConnectionGeneration,
)

internal data class ActiveAcpCliCredential(val credentialId: String, val hostKey: AcpCliHostKey, val expiresAt: Instant)

internal const val AcpCliTokenPrefix = "kdx_acp_"

/**
 * Stores only token digests. A token expires at the configured TTL or when its exact bridge closes.
 */
internal class AcpCliCredentialRegistry(
    private val stateLock: Any,
    private val clock: Clock = Clock.System,
    private val ttlSeconds: Long = EnvironmentHubConfig.DefaultAgentCliTokenTtlSeconds,
    private val isLiveBridge: (AcpCliHostKey) -> Boolean,
) {
    private val byHash = mutableMapOf<String, ActiveAcpCliCredential>()
    private val byHost = mutableMapOf<AcpCliHostKey, String>()

    @Volatile
    var onRevoked: ((String) -> Unit)? = null

    fun issue(host: AcpCliHostKey): String = synchronized(stateLock) {
        check(isLiveBridge(host) && host !in byHost) { "ACP CLI credential requires a new, live bridge." }
        val token = AcpCliTokenPrefix + randomUrlSafeToken(32)
        val hash = sha256Hex(token)
        byHost[host] = hash
        byHash[hash] = ActiveAcpCliCredential("acli_acp_${UUID.randomUUID()}", host, clock.now() + ttlSeconds.seconds)
        token
    }

    fun verify(token: String): ActiveAcpCliCredential? {
        if (!token.startsWith(AcpCliTokenPrefix)) return null
        val hash = sha256Hex(token)
        return synchronized(stateLock) { byHash[hash]?.takeIf { clock.now() < it.expiresAt && isLiveBridge(it.hostKey) } }
    }

    fun isActive(credential: ActiveAcpCliCredential): Boolean = synchronized(stateLock) {
        val host = credential.hostKey
        clock.now() < credential.expiresAt && byHost[host]?.let { byHash[it] === credential } == true && isLiveBridge(host)
    }

    fun revoke(host: AcpCliHostKey) {
        val removed = synchronized(stateLock) { byHost.remove(host)?.let { byHash.remove(it) } }
        removed?.let { onRevoked?.invoke(it.credentialId) }
    }
}
