@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.auth.AuthRevocationScope
import io.github.stream29.kodex.auth.monitorAuthRevocations
import io.github.stream29.kodex.auth.ActiveAgentCliCredential
import io.github.stream29.kodex.auth.AgentCliCredentialRegistry
import io.github.stream29.kodex.auth.AgentCliCredentialStore
import io.github.stream29.kodex.auth.AgentCliHostLiveness
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import java.sql.Connection
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.terminal.TerminalStore
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import kotlin.time.Duration
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select

/** One shared listener per API. A dropped Pub/Sub hint must not extend the CLI check interval. */
public suspend fun monitorCloudCredentialRevocations(
    bus: RedisPubSubBus,
    namespace: String,
    authReverifyIntervalMs: Long,
    reverifyConnections: suspend () -> Unit,
    reverifyUser: suspend (UserId) -> Unit,
    reverifySubscriptions: suspend (AuthRevocationScope) -> Unit,
): Unit = monitorAuthRevocations(
    { notify -> listenForAuthRevocations(bus, namespace, notify, reverifyUser) },
    authReverifyIntervalMs.coerceAtMost(5_000L), reverifyConnections, reverifySubscriptions,
)

public suspend fun AgentCliCredentialRegistry.revokeByEnvironment(
    environmentId: EnvironmentId, generation: ConnectionGeneration? = null,
): Set<String> = revokeByEnvironment(environmentId.value, generation?.value)

internal data class AgentCliHostAgent(
    val environmentId: String,
    val acp: Boolean = false,
    val terminalAuthFloor: Long = 0L,
)

/** Reads current host state without loading the Agent or acquiring an execution lease. */
public class CloudAgentCliHostLiveness internal constructor(
    private val readAgent: suspend (AgentId) -> AgentCliHostAgent?,
    private val activeGeneration: suspend (EnvironmentId) -> ConnectionGeneration?,
    private val hasLiveBridge: suspend (AgentCliHostKey) -> Boolean,
    private val hasLiveTerminal: suspend (AgentCliHostKey) -> Boolean,
) : AgentCliHostLiveness {
    public constructor(
        database: PostgresDatabase,
        generation: suspend (EnvironmentId) -> ConnectionGeneration?,
        @Suppress("UNUSED_PARAMETER") turnStore: TurnStore?,
        acpBridges: AcpBridgeRegistry?,
        terminalStore: TerminalStore?,
    ) : this(
        readAgent = { agentId ->
            database.suspendTransaction {
                AgentsTable.select(
                    AgentsTable.cwdEnvironment,
                    AgentsTable.providerConfig,
                    AgentsTable.terminalAuthFloor,
                )
                    .where { AgentsTable.agentId eq agentId.value }
                    .singleOrNull()
                    ?.let {
                        AgentCliHostAgent(
                            environmentId = it[AgentsTable.cwdEnvironment],
                            acp = it[AgentsTable.providerConfig] is AgentProviderConfig.Acp,
                            terminalAuthFloor = it[AgentsTable.terminalAuthFloor],
                        )
                    }
            }
        },
        activeGeneration = generation,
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

    override suspend fun isLiveHost(host: AgentCliHostKey): Boolean {
        val terminalId = host.terminalId
        if (terminalId != null) {
            if (host.connectionGeneration != null) return false
            val parsed = terminalId.parseAgentAddressOrNull() ?: return false
            if (parsed.agentId != host.agentId.value) return false
            val agent = readAgent(host.agentId) ?: return false
            if (parsed.sequence <= agent.terminalAuthFloor) return false
            return hasLiveTerminal(host)
        }
        val generation = host.connectionGeneration
        if (generation == null || activeGeneration(host.environmentId) != generation) {
            return false
        }
        val agent = readAgent(host.agentId) ?: return false
        if (agent.environmentId != host.environmentId.value) return false
        // Generation-bound tokens are issued only by the socket's ACP launcher. Switching
        // to another runner must not turn such a token into a generic active-Turn credential.
        return agent.acp && hasLiveBridge(host) && activeGeneration(host.environmentId) == generation
    }
}

public class RedisAgentCliCredentialStore(
    private val redis: SharedRedisClient,
    namespace: String,
    private val database: PostgresDatabase,
) : AgentCliCredentialStore {
    private val root = "${namespace.trimEnd(':')}:agent-cli:v22:"
    private val revocations = authRevocationChannel(namespace)
    init { require(namespace.trimEnd(':').isNotBlank()) }

    override suspend fun activeOwner(agentId: AgentId): UserContext? = database.suspendTransaction {
        (connection.connection as Connection).prepareStatement(
            """SELECT u.user_id, u.tenant_id, u.tenant_role FROM agents a
               JOIN users u ON (u.user_id, u.tenant_id) = (a.owner_user_id, a.tenant_id)
               WHERE a.agent_id = ? AND u.deleting_at IS NULL""",
        ).use { stmt ->
            stmt.setInt(1, agentId.value)
            stmt.executeQuery().use { rows ->
                if (!rows.next()) null else UserContext(
                    UserId(rows.getString(1)), TenantId(rows.getString(2)), tenantRole(rows.getString(3)),
                )
            }
        }
    }

    override suspend fun issue(
        digest: String, id: String, host: AgentCliHostKey, replicaId: String, ttl: Duration, rotate: Boolean,
        user: UserContext,
    ): Pair<Instant, List<String>> {
        val result = execute(
            Issue, digest, id, host.agentId.value.toString(), host.invocationId, host.environmentId.value,
            host.connectionGeneration?.value?.toString().orEmpty(), host.terminalId?.value.orEmpty(), replicaId,
            ttl.inWholeMilliseconds.coerceAtLeast(1L).toString(), rotate.toString(),
            user.userId.value, user.tenantId.value, user.role.name,
        )
        return Instant.fromEpochMilliseconds(result.first().toLong()) to result.drop(1)
    }

    override suspend fun read(digest: String): ActiveAgentCliCredential? = execute(Read, digest).takeIf { it.isNotEmpty() }?.let(::credential)
    override suspend fun isActive(id: String): Boolean = execute(Check, id).isNotEmpty()
    override suspend fun invocation(agentId: AgentId, invocationId: String): List<ActiveAgentCliCredential> =
        execute(Invocation, agentId.value.toString(), invocationId).chunked(10, ::credential)
    override suspend fun revokeId(id: String): List<String> = execute(RevokeId, id)
    override suspend fun revokeIndex(index: String, generation: Long?): List<String> =
        execute(RevokeIndex, index, generation?.toString().orEmpty())
    override suspend fun revokeAgentTerminalsUpTo(agentId: AgentId, maxSequence: Long): List<String> {
        require(maxSequence >= 0L) { "maxSequence must be non-negative: $maxSequence" }
        return execute(RevokeAgentTerminalsUpTo, agentId.value.toString(), maxSequence.toString())
    }
    override suspend fun activeCount(): Int = execute(Count).single().toInt()

    private fun credential(row: List<String>) = ActiveAgentCliCredential(
        credentialId = row[0],
        hostKey = AgentCliHostKey(
            AgentId(row[1].toInt()), row[2], EnvironmentId(row[3]),
            row[4].takeIf(String::isNotEmpty)?.let { ConnectionGeneration(it.toLong()) },
            row[5].takeIf(String::isNotEmpty)?.let(::EnvironmentTerminalRef),
        ),
        expiresAt = Instant.fromEpochMilliseconds(row[6].toLong()),
        user = UserContext(UserId(row[7]), TenantId(row[8]), TenantRole.valueOf(row[9])),
    )

    private suspend fun execute(script: RedisLuaScript, vararg args: String): List<String> =
        checkNotNull(
            redis.connectStrings().evalLuaScript<String, String, List<String>>(
                script, ScriptOutputType.MULTI, arrayOf(root, revocations), arrayOf(*args),
            ),
        )

    private companion object {

        // Keep generation as a decimal string: a PG bigint need not fit a Lua double.
        const val Lookup = """
            local root = KEYS[1]
            local function read(digest)
                if not digest then return nil end
                local key = root .. 'token:' .. digest
                local row = redis.call('HMGET', key, 'id', 'agent', 'invocation', 'env', 'gen', 'term', 'expires',
                    'user', 'tenant', 'role', 'owner')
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
            return {unpack(row, 1, 10)}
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
                    for i = 1, 10 do result[#result+1] = row[i] end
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
                local id, agent, invocation, env, gen, term, expires, user, tenant, role, owner = unpack(row)
                return {
                    root .. 'user:' .. user,
                    root .. 'all', root .. 'agent:' .. agent, root .. 'inv:' .. agent .. ':' .. invocation,
                    root .. 'env:' .. env, term ~= '' and root .. 'term:' .. term or root .. 'owner:' .. owner
                }
            end
            local revoked = {}
            local users = {}
            local function revoke(id, row)
                if not row then return end
                local reverse = root .. 'id:' .. id
                redis.call('DEL', root .. 'token:' .. redis.call('GET', reverse), reverse)
                for _, key in ipairs(indexes(row)) do redis.call('ZREM', key, id) end
                revoked[#revoked+1] = id
                users[row[8]] = true
            end
            local function publish()
                for user in pairs(users) do redis.call('PUBLISH', KEYS[2], 'user:' .. user) end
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
        val RevokeAgentTerminalsUpTo = RedisLuaScript(Mutation + """
            local maxLong = '9223372036854775807'
            local function shouldRevokeTerminal(term, targetAgent, maxSeq)
                local owner, seq = string.match(term, '^([0-9]+):([0-9]+)$')
                if not owner or not seq then return true end
                if owner ~= '0' and string.sub(owner, 1, 1) == '0' then return true end
                if string.sub(seq, 1, 1) == '0' then return true end
                if #seq > #maxLong or (#seq == #maxLong and seq > maxLong) then return true end
                if owner ~= targetAgent then return true end
                if maxSeq == '0' then return false end
                if #seq ~= #maxSeq then return #seq < #maxSeq end
                return seq <= maxSeq
            end
            for _, id in ipairs(redis.call('ZRANGE', root .. 'agent:' .. ARGV[1], 0, -1)) do
                local row = byId(id)
                if row and row[6] ~= '' and shouldRevokeTerminal(row[6], ARGV[1], ARGV[2]) then
                    revoke(id, row)
                end
            end
            return publish()
        """)
        val Issue = RedisLuaScript(Mutation + Clock + """
            local digest, id, agent, invocation, env, gen, term, owner, ttl, rotate, user, tenant, role = unpack(ARGV)
            local expires = string.format('%.0f', now + tonumber(ttl))
            local row = {id, agent, invocation, env, gen, term, expires, user, tenant, role, owner}
            if rotate == 'true' then
                local index = root .. 'inv:' .. agent .. ':' .. invocation
                for _, oldId in ipairs(redis.call('ZRANGE', index, 0, -1)) do
                    local old = byId(oldId)
                    if old and old[4] == env and old[5] == gen and old[6] == term then revoke(oldId, old) end
                end
            end
            local key = root .. 'token:' .. digest
            redis.call('HSET', key, 'id', id, 'agent', agent, 'invocation', invocation, 'env', env,
                'gen', gen, 'term', term, 'owner', owner, 'expires', expires, 'user', user, 'tenant', tenant, 'role', role)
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
