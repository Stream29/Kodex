package io.github.stream29.kodex.auth

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

public fun interface AgentCliHostLiveness {
    public suspend fun isLiveHost(host: AgentCliHostKey): Boolean
}

/** Verified `AgentCli` credential bound to one execution host. */
public data class ActiveAgentCliCredential(
    public val credentialId: String,
    public val hostKey: AgentCliHostKey,
    public val expiresAt: Instant,
)

/** One-time issuance result carrying [plaintextToken] (redacted in [toString]). */
public data class IssuedAgentCliCredential(
    public val credentialId: String,
    public val hostKey: AgentCliHostKey,
    public val plaintextToken: String,
    public val expiresAt: Instant,
) {
    override fun toString(): String =
        "IssuedAgentCliCredential(credentialId=$credentialId, hostKey=$hostKey, expiresAt=$expiresAt, plaintextToken=<redacted>)"
}

/** Atomic digest registration, rotation and indexed revocation on the store's clock. */
public interface AgentCliCredentialStore {
    public suspend fun issue(
        digest: String, id: String, host: AgentCliHostKey, replicaId: String, ttl: Duration, rotate: Boolean,
    ): Pair<Instant, List<String>>
    public suspend fun read(digest: String): ActiveAgentCliCredential?
    public suspend fun isActive(id: String): Boolean
    public suspend fun invocation(agentId: AgentId, invocationId: String): List<ActiveAgentCliCredential>
    public suspend fun revokeId(id: String): List<String>
    public suspend fun revokeIndex(index: String, generation: Long?): List<String>
    public suspend fun revokeAgentTerminalsUpTo(agentId: AgentId, maxSequence: Long): List<String>
    public suspend fun activeCount(): Int
}

public class AgentCliCredentialRegistry(
    private val store: AgentCliCredentialStore,
    public val replicaId: String,
) {
    private companion object { const val TokenPrefix = "kdx_cli_" }

    @Volatile
    private var revocationListener: ((Set<String>) -> Unit)? = null

    init {
        require(replicaId.isNotBlank())
    }

    public fun setRevocationListener(listener: ((Set<String>) -> Unit)?) {
        revocationListener = listener
    }

    public fun isCliToken(rawToken: String): Boolean = rawToken.trim().startsWith(TokenPrefix)

    public suspend fun issue(hostKey: AgentCliHostKey, ttl: Duration = 15.minutes): IssuedAgentCliCredential =
        issue(hostKey, ttl, rotate = false)

    public suspend fun rotate(hostKey: AgentCliHostKey, ttl: Duration = 15.minutes): IssuedAgentCliCredential =
        issue(hostKey, ttl, rotate = true)

    private suspend fun issue(host: AgentCliHostKey, ttl: Duration, rotate: Boolean): IssuedAgentCliCredential {
        require(ttl.isPositive() && ttl.isFinite()) { "AgentCli credential TTL must be positive and finite." }
        require((host.connectionGeneration == null) != (host.terminalId == null)) {
            "AgentCli needs exactly one terminal or connection generation."
        }
        val token = TokenPrefix + randomUrlSafeToken(32)
        val id = "acli_${UUID.randomUUID()}"
        val (expiresAt, revoked) = store.issue(sha256Hex(token), id, host, replicaId, ttl, rotate)
        notifyRevoked(revoked)
        return IssuedAgentCliCredential(id, host, token, expiresAt)
    }

    public suspend fun verify(rawToken: String): ActiveAgentCliCredential? {
        if (!isCliToken(rawToken)) return null
        return store.read(sha256Hex(rawToken.trim()))
    }

    public suspend fun isActive(credentialId: String): Boolean = store.isActive(credentialId)

    /** A host read can suspend past revocation or expiry, so check on both sides. */
    public suspend fun isAuthorized(
        credential: ActiveAgentCliCredential,
        liveness: AgentCliHostLiveness,
    ): Boolean = isActive(credential.credentialId) && liveness.isLiveHost(credential.hostKey) && isActive(credential.credentialId)

    public suspend fun hasLiveInvocation(
        agentId: AgentId,
        invocationId: String,
        liveness: AgentCliHostLiveness,
    ): Boolean {
        // Read the indexed candidates in one snapshot; only positive host reads need a second lookup.
        return store.invocation(agentId, invocationId).any { entry ->
            liveness.isLiveHost(entry.hostKey) && isActive(entry.credentialId)
        }
    }

    public suspend fun revokeByCredentialId(credentialId: String): Boolean =
        notifyRevoked(store.revokeId(credentialId)).isNotEmpty()

    public suspend fun revokeByAgent(agentId: AgentId, invocationId: String? = null): Set<String> =
        revoke(if (invocationId == null) "agent:${agentId.value}" else "inv:${agentId.value}:$invocationId")

    public suspend fun revokeByTerminal(terminalId: EnvironmentTerminalRef): Set<String> =
        revoke("term:${terminalId.value}")

    public suspend fun revokeAgentTerminalsUpTo(agentId: AgentId, maxSequence: Long): Set<String> =
        notifyRevoked(store.revokeAgentTerminalsUpTo(agentId, maxSequence))

    /** Generation supersession must leave terminal-bound credentials alone. */
    public suspend fun revokeByEnvironment(
        environmentId: String,
        generation: Long? = null,
    ): Set<String> = revoke("env:$environmentId", generation)

    public suspend fun revokeOwnedEphemeral(replicaId: String = this.replicaId): Set<String> {
        require(replicaId == this.replicaId) { "Cannot shut down another replica's credentials." }
        return revoke("owner:$replicaId")
    }

    public suspend fun activeCount(): Int = store.activeCount()

    private suspend fun revoke(index: String, generation: Long? = null) =
        notifyRevoked(store.revokeIndex(index, generation))

    private fun notifyRevoked(ids: List<String>): Set<String> =
        ids.toSet().also { if (it.isNotEmpty()) revocationListener?.invoke(it) }

}
