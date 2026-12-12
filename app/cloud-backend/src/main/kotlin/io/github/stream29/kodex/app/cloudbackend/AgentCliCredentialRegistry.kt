@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Execution-host binding key for an in-memory [AgentCliCredentialRegistry] entry.
 *
 * Remote terminal credentials bind to [terminalId] (with [connectionGeneration] = `null`) so they
 * survive short WebSocket disconnects and are revoked on terminal exit/kill/rollback/environment
 * revocation/TTL. ACP bridge credentials bind to [connectionGeneration] (with [terminalId] = `null`).
 */
public data class AgentCliHostKey(
    public val agentId: AgentId,
    public val invocationId: String,
    public val environmentId: EnvironmentId,
    public val connectionGeneration: ConnectionGeneration? = null,
    public val terminalId: EnvironmentTerminalRef? = null,
)

internal data class AgentCliHostAgent(val completed: Boolean, val environmentId: String)

/** Reads current host state without loading the Agent or acquiring an execution lease. */
internal class AgentCliHostLiveness(
    private val readAgent: suspend (AgentId) -> AgentCliHostAgent?,
    private val activeGeneration: (EnvironmentId) -> ConnectionGeneration?,
    private val readTurnState: suspend (AgentId) -> TurnState,
    private val hasLiveBridge: suspend (AgentCliHostKey) -> Boolean,
    private val hasLiveTerminal: suspend (AgentCliHostKey) -> Boolean,
) {
    constructor(
        database: PostgresDatabase,
        activeHub: EnvironmentConnectionHub,
        turnStore: TurnStore?,
        acpBridges: AcpBridgeRegistry?,
        terminalStore: EnvironmentTerminalStore?,
    ) : this(
        readAgent = { agentId ->
            database.suspendTransaction {
                AgentsTable.select(AgentsTable.completionStatus, AgentsTable.cwdEnvironment)
                    .where { AgentsTable.agentId eq agentId.value }
                    .singleOrNull()
                    ?.let { AgentCliHostAgent(it[AgentsTable.completionStatus] != null, it[AgentsTable.cwdEnvironment]) }
            }
        },
        activeGeneration = activeHub::activeGeneration,
        readTurnState = { agentId -> turnStore?.getTurnState(agentId) ?: TurnState.NotActive },
        hasLiveBridge = { host ->
            val gen = host.connectionGeneration
            gen != null && acpBridges?.hasLiveBridge(
                host.agentId, host.invocationId, host.environmentId.value, gen.value,
            ) == true
        },
        hasLiveTerminal = { host ->
            val tid = host.terminalId
            tid != null && terminalStore?.isTerminalRunning(tid, host.environmentId, host.agentId) == true
        },
    )

    suspend fun isLiveHost(host: AgentCliHostKey): Boolean {
        if (host.terminalId != null) {
            val agent = readAgent(host.agentId) ?: return false
            if (agent.environmentId != host.environmentId.value) return false
            return hasLiveTerminal(host)
        }
        if (!hasCurrentGeneration(host)) return false
        val agent = readAgent(host.agentId) ?: return false
        if (agent.environmentId != host.environmentId.value) return false
        val hasExecutionHost = readTurnState(host.agentId) is TurnState.Active ||
            hasLiveBridge(host)
        // A disconnect or replacement can occur while any of the source reads is suspended.
        return hasExecutionHost && hasCurrentGeneration(host)
    }

    private fun hasCurrentGeneration(host: AgentCliHostKey): Boolean {
        val gen = host.connectionGeneration ?: return false
        return activeGeneration(host.environmentId) == gen
    }
}

/** Verified in-memory `AgentCli` credential bound to one active execution host. */
public data class ActiveAgentCliCredential(
    public val credentialId: String,
    public val hostKey: AgentCliHostKey,
    public val issuedAt: Instant,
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

/**
 * Process-local in-memory registry for host-bound `AgentCli` credentials.
 *
 * Replaces PG token row churn on every `spawn_terminal` with zero-DB-write issuance, expiry/rotation,
 * and immediate revocation on host/session close, session delete, environment revocation, or remote
 * connection generation supersession.
 */
public class AgentCliCredentialRegistry(
    private val clock: Clock = Clock.System,
) {
    private data class StoredEntry(
        val credentialId: String,
        val tokenHash: String,
        val hostKey: AgentCliHostKey,
        val issuedAt: Instant,
        val expiresAt: Instant,
        @Volatile var revoked: Boolean = false,
    )

    private val secureRandom = SecureRandom()
    private val lock = Any()
    private val byHash = ConcurrentHashMap<String, StoredEntry>()
    private val byId = ConcurrentHashMap<String, StoredEntry>()
    private val revocationListener = AtomicReference<((Set<String>) -> Unit)?>(null)

    internal suspend fun hasLiveInvocation(
        agentId: AgentId,
        invocationId: String,
        isLiveHost: suspend (AgentCliHostKey) -> Boolean,
    ): Boolean {
        for (entry in byId.values) {
            val host = entry.hostKey
            if (host.agentId != agentId || host.invocationId != invocationId) continue
            if (entry.revoked || entry.expiresAt <= clock.now()) continue
            if (isLiveHost(host) && byId[entry.credentialId] === entry &&
                !entry.revoked && entry.expiresAt > clock.now()
            ) return true
        }
        return false
    }

    /** Registers a callback invoked whenever one or more credential IDs are revoked. */
    public fun setRevocationListener(listener: ((Set<String>) -> Unit)?) {
        revocationListener.set(listener)
    }

    /**
     * Issues a fresh in-memory credential bound to [hostKey] with [ttl].
     *
     * Opportunistically prunes expired entries; callers may rotate credentials by issuing a new
     * credential and revoking the previous ID (or revoking by [hostKey]).
     */
    public fun issue(
        hostKey: AgentCliHostKey,
        ttl: Duration = 15.minutes,
    ): IssuedAgentCliCredential {
        require(ttl.isPositive()) { "AgentCli credential TTL must be positive: $ttl" }
        val now = clock.now()
        val expiresAt = now + ttl
        val randomBytes = ByteArray(32)
        secureRandom.nextBytes(randomBytes)
        val plaintext = "kdx_cli_" + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes)
        val hash = sha256Hex(plaintext)
        val credentialId = "acli_${UUID.randomUUID()}"
        val entry = StoredEntry(
            credentialId = credentialId,
            tokenHash = hash,
            hostKey = hostKey,
            issuedAt = now,
            expiresAt = expiresAt,
        )
        synchronized(lock) {
            pruneExpiredLocked(now)
            byHash[hash] = entry
            byId[credentialId] = entry
        }
        return IssuedAgentCliCredential(
            credentialId = credentialId,
            hostKey = hostKey,
            plaintextToken = plaintext,
            expiresAt = expiresAt,
        )
    }

    /**
     * Rotates the credential for [hostKey], revoking any prior credentials for that exact [hostKey]
     * and returning a newly issued credential.
     */
    public fun rotate(
        hostKey: AgentCliHostKey,
        ttl: Duration = 15.minutes,
    ): IssuedAgentCliCredential {
        val revokedIds = mutableSetOf<String>()
        synchronized(lock) {
            for (entry in byId.values.toList()) {
                if (entry.hostKey == hostKey) {
                    removeEntryLocked(entry)
                    revokedIds.add(entry.credentialId)
                }
            }
        }
        if (revokedIds.isNotEmpty()) {
            notifyRevoked(revokedIds)
        }
        return issue(hostKey, ttl)
    }

    /** Verifies [rawToken], returning its [ActiveAgentCliCredential] if present, unrevoked, and unexpired. */
    public fun verify(rawToken: String): ActiveAgentCliCredential? {
        val trimmed = rawToken.trim()
        if (!trimmed.startsWith("kdx_cli_")) return null
        val entry = byHash[sha256Hex(trimmed)] ?: return null
        val now = clock.now()
        if (entry.revoked || now >= entry.expiresAt) {
            synchronized(lock) {
                removeEntryLocked(entry)
            }
            return null
        }
        return ActiveAgentCliCredential(
            credentialId = entry.credentialId,
            hostKey = entry.hostKey,
            issuedAt = entry.issuedAt,
            expiresAt = entry.expiresAt,
        )
    }

    /** Returns `true` if [credentialId] is currently active and unexpired. */
    public fun isActive(credentialId: String): Boolean {
        val entry = byId[credentialId] ?: return false
        return !entry.revoked && clock.now() < entry.expiresAt
    }

    /** A host read can suspend past revocation or expiry, so check the credential on both sides. */
    internal suspend fun isAuthorized(
        credential: ActiveAgentCliCredential,
        isLiveHost: suspend (AgentCliHostKey) -> Boolean,
    ): Boolean {
        val id = credential.credentialId
        return isActive(id) && isLiveHost(credential.hostKey) && isActive(id)
    }

    /** Immediately revokes one credential by [credentialId]. */
    public fun revokeByCredentialId(credentialId: String): Boolean {
        val removed = synchronized(lock) {
            val entry = byId[credentialId] ?: return@synchronized false
            removeEntryLocked(entry)
            true
        }
        if (removed) notifyRevoked(setOf(credentialId))
        return removed
    }

    /** Immediately revokes all credentials bound to [agentId] (and optional [invocationId]). */
    public fun revokeByAgent(agentId: AgentId, invocationId: String? = null): Set<String> {
        val revoked = mutableSetOf<String>()
        synchronized(lock) {
            for (entry in byId.values.toList()) {
                if (entry.hostKey.agentId == agentId &&
                    (invocationId == null || entry.hostKey.invocationId == invocationId)
                ) {
                    removeEntryLocked(entry)
                    revoked.add(entry.credentialId)
                }
            }
        }
        if (revoked.isNotEmpty()) notifyRevoked(revoked)
        return revoked
    }

    /** Immediately revokes all credentials bound to [terminalId]. */
    public fun revokeByTerminal(terminalId: EnvironmentTerminalRef): Set<String> {
        val revoked = mutableSetOf<String>()
        synchronized(lock) {
            for (entry in byId.values.toList()) {
                if (entry.hostKey.terminalId == terminalId) {
                    removeEntryLocked(entry)
                    revoked.add(entry.credentialId)
                }
            }
        }
        if (revoked.isNotEmpty()) notifyRevoked(revoked)
        return revoked
    }

    /**
     * Immediately revokes all credentials bound to [environmentId].
     *
     * When [generation] is non-null (WS disconnect / supersession), only credentials pinned to
     * that exact [generation] are revoked; terminal-bound credentials (`connectionGeneration == null`)
     * survive short WebSocket disconnects. When [generation] is null (environment revocation),
     * every credential for [environmentId] is revoked.
     */
    public fun revokeByEnvironment(
        environmentId: EnvironmentId,
        generation: ConnectionGeneration? = null,
    ): Set<String> {
        val revoked = mutableSetOf<String>()
        synchronized(lock) {
            for (entry in byId.values.toList()) {
                if (entry.hostKey.environmentId == environmentId &&
                    (generation == null || entry.hostKey.connectionGeneration == generation)
                ) {
                    removeEntryLocked(entry)
                    revoked.add(entry.credentialId)
                }
            }
        }
        if (revoked.isNotEmpty()) notifyRevoked(revoked)
        return revoked
    }

    /** Immediately revokes every credential in this registry (used on server shutdown). */
    public fun revokeAll(): Set<String> {
        val revoked = mutableSetOf<String>()
        synchronized(lock) {
            for (entry in byId.values.toList()) {
                removeEntryLocked(entry)
                revoked.add(entry.credentialId)
            }
        }
        if (revoked.isNotEmpty()) notifyRevoked(revoked)
        return revoked
    }

    public fun activeCount(): Int {
        val now = clock.now()
        return synchronized(lock) {
            pruneExpiredLocked(now)
            byId.size
        }
    }

    private fun pruneExpiredLocked(now: Instant) {
        for (entry in byId.values.toList()) {
            if (entry.revoked || now >= entry.expiresAt) {
                removeEntryLocked(entry)
            }
        }
    }

    private fun removeEntryLocked(entry: StoredEntry) {
        entry.revoked = true
        byHash.remove(entry.tokenHash, entry)
        byId.remove(entry.credentialId, entry)
    }

    private fun notifyRevoked(ids: Set<String>) {
        revocationListener.get()?.invoke(ids)
    }
}
