package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentturn.contract.ParkedStopLeasePrefix
import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.environment.host.EnvironmentOwner
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import java.util.UUID
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Digests of the exact credential-free preparation and launch inputs, never the launch environment. */
@Serializable
internal data class AcpPreparationPin(
    val call: AcpCallIdentity,
    val expected: AcpCallBinding?,
    val launchHash: String,
    val preparationHash: String,
) {
    init {
        require(expected == null || expected.call == call)
        require(launchHash.isNotBlank() && preparationHash.isNotBlank())
    }

    override fun toString(): String = "AcpPreparationPin(call=$call)"
}

internal enum class AcpPreparationReceipt { Reserved, Enqueued, First, Running, Conflict, Unknown }

/**
 * Internal split point between environment reserve/submit and claim/dispatch. Only a new logical
 * call can reserve. Only First may notify the local gate of a first admission; Running
 * is a lookup, not permission to prepare again. Lost replies must never cause a new reservation.
 */
internal class RedisAcpPreparationAdmission(
    private val redis: SharedRedisClient,
    private val owners: RedisEnvironmentOwnerDirectory,
    private val prefix: String,
    private val turns: String,
    private val replicaId: String,
) {
    /** The initiating Worker allocates the logical id once (or binds an explicit id). Retrying an existing id cannot reserve. */
    suspend fun <T> withNewPreparation(
        commands: RedisEnvironmentCommandStore, owner: EnvironmentOwner, ttl: Long,
        prepare: (ExecutionCallId) -> AcpPreparationPin,
        block: suspend (String, AcpPreparationPin, AcpPreparationReceipt, ReceiveChannel<Unit>) -> T,
    ): T = withNewPreparation(commands, owner, ttl, ExecutionCallId(UUID.randomUUID().toString()), prepare, block)

    suspend fun <T> withNewPreparation(
        commands: RedisEnvironmentCommandStore, owner: EnvironmentOwner, ttl: Long,
        id: ExecutionCallId,
        prepare: (ExecutionCallId) -> AcpPreparationPin,
        block: suspend (String, AcpPreparationPin, AcpPreparationReceipt, ReceiveChannel<Unit>) -> T,
    ): T {
        require(ttl > 0)
        val pin = prepare(id)
        require(pin.call.callId == id)
        return commands.withPreparationReply(pin.call.environmentId, owner, ttl) { key, wakeups ->
            block(key, pin, observe(key, owner, pin, ttl, "reserve"), wakeups)
        }
    }

    /** Submit only the reserved pin. Enqueued is not permission to start preparation. */
    suspend fun submitReserved(
        key: String, owner: EnvironmentOwner, pin: AcpPreparationPin, ttl: Long,
    ): AcpPreparationReceipt {
        require(ttl > 0)
        return observe(key, owner, pin, ttl, "submit")
    }

    suspend fun admitClaimed(key: String, owner: EnvironmentOwner, pin: AcpPreparationPin, ttl: Long): AcpPreparationReceipt {
        require(ttl > 0)
        if (owner.replicaId != replicaId) return AcpPreparationReceipt.Unknown
        return observe(key, owner, pin, ttl, "admit")
    }

    private suspend fun observe(
        key: String, owner: EnvironmentOwner, pin: AcpPreparationPin, ttl: Long, operation: String,
    ): AcpPreparationReceipt {
        val caller = currentUserOrNull() ?: return AcpPreparationReceipt.Unknown
        val call = pin.call
        val stream = commandStream(prefix.removeSuffix(":acp") + ":env", owner, call.environmentId)
        if (!key.startsWith("$stream:reply:") || !key.substringAfterLast(':').startsWith(AcpPreparationTag) ||
            (operation != "admit" && !key.startsWith("$stream:reply:$replicaId:$AcpPreparationTag")) ||
            !owner.permits(caller) || owner.generation != call.generation ||
            call.turnLeaseId.startsWith(ParkedStopLeasePrefix)
        ) return AcpPreparationReceipt.Unknown
        val agent = call.agentId.value.toString()
        val bridge = "$prefix:owner:$agent"
        val connection = redis.connectStrings()
        // Decode Long generations in Kotlin and compare the entire original value again inside Lua.
        val raw = connection.async().hget(bridge, "owner").awaitRedisCancellable() ?: return AcpPreparationReceipt.Unknown
        val process = Json.decodeFromString<BridgeOwner>(raw)
        if (process.envId != call.environmentId || process.gen != call.generation.value ||
            process.invocationId != call.invocationId || process.bridgeId != call.bridgeId
        ) return AcpPreparationReceipt.Conflict
        val result = connection.evalLuaScript<String, String, String>(
            prepareAdmission, ScriptOutputType.VALUE,
            arrayOf(owners.key(call.environmentId), bridge, "$turns:{$agent}:turn", "$turns:watchdog:active_turns",
                key, permitKey(key), "$prefix:call:$agent", stream),
            arrayOf(Json.encodeToString(owner), raw, agent, call.turnLeaseId, Json.encodeToString(caller),
                Json.encodeToString(pin), pin.expected?.attachmentGeneration?.toString().orEmpty(), ttl.toString(),
                operation),
        )
        return when (result) {
            "reserved" -> AcpPreparationReceipt.Reserved
            "enqueued" -> AcpPreparationReceipt.Enqueued
            "first" -> AcpPreparationReceipt.First
            "running" -> AcpPreparationReceipt.Running
            "conflict" -> AcpPreparationReceipt.Conflict
            else -> AcpPreparationReceipt.Unknown
        }
    }
}

// One persistent obligation per Agent, independent of the short RPC and the process directory.
// Neither releaseCall nor process termination settles it. Only PG reconciliation may remove it.
private val prepareAdmission = RedisLuaScript(
    """
    $ReserveEnvironmentCommand
    $SubmitEnvironmentCommand
    $AdmitEnvironmentCommand
    local env, bridge, turn, watchdog, command, permit, pending, stream = unpack(KEYS)
    local lease, process, agent, original, caller, pin, attachment, ttl, op = unpack(ARGV)
    local state = redis.call('GET', command)
    if redis.call('GET', env) ~= lease then return nil end
    local t = redis.call('TIME')
    local now = t[1] * 1000 + math.floor(t[2] / 1000)
    local deadline = tonumber(redis.call('ZSCORE', watchdog, agent) or '0')
    local raw = redis.call('GET', turn)
    if not raw or not deadline or deadline <= now then return nil end
    local valid, active = pcall(cjson.decode, raw)
    if not valid or type(active) ~= 'table' or active.type ~= 'active' or active.leaseId ~= original
        or type(active.turnClock) ~= 'string' or not active.turnClock:match('^[1-9][0-9]*$') or type(active.phase) ~= 'table'
        or active.phase.type ~= 'request_llm' then return nil end
    local b = redis.call('HMGET', bridge, 'owner', 'env', 'lease', 'state', 'openingTurn', 'attachment', 'config')
    if b[1] ~= process or b[2] ~= env or b[3] ~= lease or b[4] ~= 'ready'
        or (b[5] and b[5] ~= original) then return nil end
    if (b[6] or '') ~= attachment then return nil end
    if attachment ~= '' then
        if not b[7] then return nil end
        local ok, config = pcall(cjson.decode, b[7])
        if not ok or type(config) ~= 'table' then return nil end
        local request = cjson.decode(pin)
        if config.clientConfigId ~= request.call.clientId or config.cwd ~= request.call.cwd
            or config.externalSessionId ~= request.expected.externalSessionId
            or config.launchHash ~= request.launchHash then return nil end
    elseif not b[5] or b[7] then return nil end

    local marker = 'acp:' .. agent
    if op == 'reserve' then
        if redis.call('EXISTS', pending) ~= 0 then return 'conflict' end
        if redis.call('EXISTS', permit) ~= 0 or not reserve(command, permit, ttl, marker) then return nil end
        redis.call('HSET', pending, 'command', command, 'lease', lease, 'process', process,
            'caller', caller, 'pin', pin, 'phase', 'reserved', 'turnClock', active.turnClock)
        return 'reserved'
    end
    if op == 'submit' then
        if not state or redis.call('GET', permit) ~= marker or redis.call('PTTL', permit) <= 0 then return nil end
    elseif op ~= 'admit' or (state ~= 'claimed' and state ~= 'running') then return nil end
    local p = redis.call('HMGET', pending, 'command', 'lease', 'process', 'caller', 'pin', 'phase', 'turnClock')
    if p[7] ~= active.turnClock then return nil end
    if (op == 'submit' or state == 'claimed') and p[6] ~= 'reserved' then return nil end
    if state == 'running' and (p[6] ~= 'running' or redis.call('EXISTS', permit) ~= 0) then return nil end
    for i = 1, 5 do if not p[i] then return nil end end
    if p[1] ~= command or p[2] ~= lease or p[3] ~= process or p[4] ~= caller or p[5] ~= pin then return 'conflict' end
    if op == 'submit' then
        if state == 'new' then return submit(stream, command, ttl, 'call', pin) end
        if state == 'claimed' or state:match('^%d+%-%d+$') then return 'enqueued' end
        return nil
    end
    local receipt = admit(command, permit, state, ttl, marker)
    if receipt == 'first' then redis.call('HSET', pending, 'phase', 'running') end
    return receipt
    """.trimIndent(),
)
