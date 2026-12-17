@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.postgres.readAgentState
import java.sql.Connection

import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** Terminals survive WS replacement. A process without a terminal is bound to one WS generation. */
public data class AgentCliHostKey(
    public val agentId: AgentId,
    public val invocationId: String,
    public val environmentId: EnvironmentId,
    public val connectionGeneration: ConnectionGeneration? = null,
    public val terminalId: EnvironmentTerminalRef? = null,
)

internal data class AgentCliHostAgent(val completed: Boolean, val environmentId: String, val acp: Boolean = false)

/** Reads current host state without loading the Agent or acquiring an execution lease. */
internal class AgentCliHostLiveness(
    private val readAgent: suspend (AgentId) -> AgentCliHostAgent?,
    private val activeGeneration: suspend (EnvironmentId) -> ConnectionGeneration?,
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
                AgentsTable.select(AgentsTable.cwdEnvironment, AgentsTable.providerConfig)
                    .where { AgentsTable.agentId eq agentId.value }
                    .singleOrNull()
                    ?.let {
                        AgentCliHostAgent(
                            (connection.connection as Connection).readAgentState(agentId) is AgentState.Completed,
                            it[AgentsTable.cwdEnvironment],
                            it[AgentsTable.providerConfig] is AgentProviderConfig.Acp,
                        )
                    }
            }
        },
        activeGeneration = { activeHub.activeGeneration(it) },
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
        val generation = host.connectionGeneration
        if (host.terminalId == null && (generation == null || activeGeneration(host.environmentId) != generation)) {
            return false
        }
        val agent = readAgent(host.agentId) ?: return false
        if (agent.environmentId != host.environmentId.value) return false
        if (host.terminalId != null) return hasLiveTerminal(host)
        // Another ACP invocation can hold a valid turn lease for this same Agent.
        val live = if (agent.acp) hasLiveBridge(host) else readTurnState(host.agentId) is TurnState.Active
        return live && activeGeneration(host.environmentId) == generation
    }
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

/** Only the digest crosses the Redis boundary. Deletion revokes an immutable, never-reused ID. */
public class AgentCliCredentialRegistry(
    private val redis: SharedRedisClient,
    namespace: String,
    internal val replicaId: String,
) {
    private val root = "${namespace.trimEnd(':')}:agent-cli:"
    private val revocations = authRevocationChannel(namespace)
    private val secureRandom = SecureRandom()

    @Volatile
    private var revocationListener: ((Set<String>) -> Unit)? = null

    init {
        require(namespace.trimEnd(':').isNotBlank() && replicaId.isNotBlank())
    }

    public fun setRevocationListener(listener: ((Set<String>) -> Unit)?) {
        revocationListener = listener
    }

    internal fun isCliToken(rawToken: String): Boolean = rawToken.trim().startsWith(TokenPrefix)

    public suspend fun issue(hostKey: AgentCliHostKey, ttl: Duration = 15.minutes): IssuedAgentCliCredential =
        issue(hostKey, ttl, rotate = false)

    public suspend fun rotate(hostKey: AgentCliHostKey, ttl: Duration = 15.minutes): IssuedAgentCliCredential =
        issue(hostKey, ttl, rotate = true)

    private suspend fun issue(host: AgentCliHostKey, ttl: Duration, rotate: Boolean): IssuedAgentCliCredential {
        require(ttl.isPositive() && ttl.isFinite()) { "AgentCli credential TTL must be positive and finite." }
        require((host.connectionGeneration == null) != (host.terminalId == null)) {
            "AgentCli needs exactly one terminal or connection generation."
        }
        val bytes = ByteArray(32).also(secureRandom::nextBytes)
        val token = TokenPrefix + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val id = "acli_${UUID.randomUUID()}"
        val result = execute(
            Issue, sha256Hex(token), id, host.agentId.value.toString(), host.invocationId, host.environmentId.value,
            host.connectionGeneration?.value?.toString().orEmpty(), host.terminalId?.value.orEmpty(), replicaId,
            ttl.inWholeMilliseconds.coerceAtLeast(1L).toString(), rotate.toString(),
        )
        notifyRevoked(result.drop(1))
        return IssuedAgentCliCredential(id, host, token, Instant.fromEpochMilliseconds(result.first().toLong()))
    }

    public suspend fun verify(rawToken: String): ActiveAgentCliCredential? {
        if (!isCliToken(rawToken)) return null
        return execute(Read, sha256Hex(rawToken.trim())).takeIf { it.isNotEmpty() }?.let(::credential)
    }

    public suspend fun isActive(credentialId: String): Boolean = execute(Check, credentialId).isNotEmpty()

    /** A host read can suspend past revocation or expiry, so check on both sides. */
    internal suspend fun isAuthorized(
        credential: ActiveAgentCliCredential,
        isLiveHost: suspend (AgentCliHostKey) -> Boolean,
    ): Boolean = isActive(credential.credentialId) && isLiveHost(credential.hostKey) && isActive(credential.credentialId)

    internal suspend fun hasLiveInvocation(
        agentId: AgentId,
        invocationId: String,
        isLiveHost: suspend (AgentCliHostKey) -> Boolean,
    ): Boolean {
        // Read the indexed candidates in one snapshot; only positive host reads need a second lookup.
        val rows = execute(Invocation, agentId.value.toString(), invocationId)
        return rows.asSequence().chunked(7).any { fields ->
            val entry = credential(fields)
            isLiveHost(entry.hostKey) && isActive(entry.credentialId)
        }
    }

    private fun credential(row: List<String>) = ActiveAgentCliCredential(
        credentialId = row[0],
        hostKey = AgentCliHostKey(
            AgentId(row[1].toInt()), row[2], EnvironmentId(row[3]),
            row[4].takeIf(String::isNotEmpty)?.let { ConnectionGeneration(it.toLong()) },
            row[5].takeIf(String::isNotEmpty)?.let(::EnvironmentTerminalRef),
        ),
        expiresAt = Instant.fromEpochMilliseconds(row[6].toLong()),
    )

    public suspend fun revokeByCredentialId(credentialId: String): Boolean =
        notifyRevoked(execute(RevokeId, credentialId)).isNotEmpty()

    public suspend fun revokeByAgent(agentId: AgentId, invocationId: String? = null): Set<String> =
        revoke(if (invocationId == null) "agent:${agentId.value}" else "inv:${agentId.value}:$invocationId")

    public suspend fun revokeByTerminal(terminalId: EnvironmentTerminalRef): Set<String> =
        revoke("term:${terminalId.value}")

    /** Generation supersession must leave terminal-bound credentials alone. */
    public suspend fun revokeByEnvironment(
        environmentId: EnvironmentId,
        generation: ConnectionGeneration? = null,
    ): Set<String> = revoke("env:${environmentId.value}", generation)

    public suspend fun revokeOwnedEphemeral(replicaId: String): Set<String> {
        require(replicaId == this.replicaId) { "Cannot shut down another replica's credentials." }
        return revoke("owner:$replicaId")
    }

    public suspend fun activeCount(): Int = execute(Count).single().toInt()

    private suspend fun revoke(index: String, generation: ConnectionGeneration? = null) =
        notifyRevoked(execute(RevokeIndex, index, generation?.value?.toString().orEmpty()))

    private fun notifyRevoked(ids: List<String>): Set<String> =
        ids.toSet().also { if (it.isNotEmpty()) revocationListener?.invoke(it) }

    private suspend fun execute(script: RedisLuaScript, vararg args: String): List<String> =
        checkNotNull(
            redis.connectStrings().evalLuaScript<String, String, List<String>>(
                script, ScriptOutputType.MULTI, arrayOf(root, revocations), arrayOf(*args),
            ),
        )

    private companion object {
        const val TokenPrefix = "kdx_cli_"

        // Keep generation as a decimal string: a PG bigint need not fit a Lua double.
        const val Lookup = """
            local root = KEYS[1]
            local function read(digest)
                if not digest then return nil end
                local key = root .. 'token:' .. digest
                local row = redis.call('HMGET', key, 'id', 'agent', 'invocation', 'env', 'gen', 'term', 'expires', 'owner')
                if not row[1] or redis.call('GET', root .. 'id:' .. row[1]) ~= digest then return nil end
                return row
            end
            local function byId(id)
                return read(redis.call('GET', root .. 'id:' .. id))
            end
        """
        val Read = RedisLuaScript(Lookup + """
            local row = read(ARGV[1])
            if not row then return {} end
            return {unpack(row, 1, 7)}
        """)
        val Check = RedisLuaScript(Lookup + """
            return byId(ARGV[1]) and {ARGV[1]} or {}
        """)
        val Invocation = RedisLuaScript(Lookup + """
            local result = {}
            local index = root .. 'inv:' .. ARGV[1] .. ':' .. ARGV[2]
            for _, id in ipairs(redis.call('ZRANGE', index, 0, -1)) do
                local row = byId(id)
                if row and row[2] == ARGV[1] and row[3] == ARGV[2] then
                    for i = 1, 7 do result[#result+1] = row[i] end
                end
            end
            return result
        """)
        const val Clock = """
            local time = redis.call('TIME')
            local now = time[1] * 1000 + math.floor(time[2] / 1000)
        """
        val Count = RedisLuaScript(Clock + """
            return {tostring(redis.call('ZCOUNT', KEYS[1] .. 'all', '(' .. now, '+inf'))}
        """)

        // ZSET scores are absolute Redis deadlines. Expire cold indexes at their last member,
        // and prune hot indexes as new credentials arrive. Terminals never join the owner index.
        const val Mutation = Lookup + """
            local function indexes(row)
                local id, agent, invocation, env, gen, term, expires, owner = unpack(row)
                return {
                    root .. 'all', root .. 'agent:' .. agent, root .. 'inv:' .. agent .. ':' .. invocation,
                    root .. 'env:' .. env, term ~= '' and root .. 'term:' .. term or root .. 'owner:' .. owner
                }
            end
            local revoked = {}
            local function revoke(id, row)
                if not row then return end
                local reverse = root .. 'id:' .. id
                redis.call('DEL', root .. 'token:' .. redis.call('GET', reverse), reverse)
                for _, key in ipairs(indexes(row)) do redis.call('ZREM', key, id) end
                revoked[#revoked+1] = id
            end
            local function publish()
                if #revoked > 0 then redis.call('PUBLISH', KEYS[2], 'cli') end
                return revoked
            end
        """
        val RevokeId = RedisLuaScript(Mutation + """
            revoke(ARGV[1], byId(ARGV[1]))
            return publish()
        """)
        val RevokeIndex = RedisLuaScript(Mutation + """
            for _, id in ipairs(redis.call('ZRANGE', root .. ARGV[1], 0, -1)) do
                local row = byId(id)
                if row and (ARGV[2] == '' or row[5] == ARGV[2]) then revoke(id, row) end
            end
            return publish()
        """)
        val Issue = RedisLuaScript(Mutation + Clock + """
            local digest, id, agent, invocation, env, gen, term, owner, ttl, rotate = unpack(ARGV)
            local expires = string.format('%.0f', now + tonumber(ttl))
            local row = {id, agent, invocation, env, gen, term, expires, owner}
            if rotate == 'true' then
                local index = root .. 'inv:' .. agent .. ':' .. invocation
                for _, oldId in ipairs(redis.call('ZRANGE', index, 0, -1)) do
                    local old = byId(oldId)
                    if old and old[4] == env and old[5] == gen and old[6] == term then revoke(oldId, old) end
                end
            end
            local key = root .. 'token:' .. digest
            redis.call('HSET', key, 'id', id, 'agent', agent, 'invocation', invocation, 'env', env,
                'gen', gen, 'term', term, 'owner', owner, 'expires', expires)
            redis.call('PEXPIREAT', key, expires)
            redis.call('SET', root .. 'id:' .. id, digest, 'PXAT', expires)
            for _, idx in ipairs(indexes(row)) do
                redis.call('ZREMRANGEBYSCORE', idx, '-inf', now)
                redis.call('ZADD', idx, expires, id)
                redis.call('PEXPIREAT', idx, redis.call('ZRANGE', idx, -1, -1, 'WITHSCORES')[2])
            end
            publish()
            table.insert(revoked, 1, expires)
            return revoked
        """)
    }
}
