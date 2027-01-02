package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnAgentDeletedException
import io.github.stream29.kodex.agentturn.contract.TurnDetailSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnNotAdmittedException
import io.github.stream29.kodex.utils.redis.RedisLuaScript

// Single-Lua atomic read of the four store-authoritative A52 detail facts (§4.4):
//   result[1] = canonical non-negative controls_ver decimal string ('' only in managed mode when
//               controls_ver is absent and the controls list is empty, so Kotlin verifies physical
//               Agent existence before returning 0L or TurnAgentDeletedException)
//   result[2] = '1' iff any live unexpired internal turn lease or pre-publication reservation owns
//               the Agent slot (unbound, parked-stop, provisional p:<k>, or issued i:<k>:s)
//   result[3] = '1' iff any unreleased retained turn state (watchdog:turn_states) or active
//               Watchdog recovery claim (watchdog:claims) exists
//   result[4..] = raw FIFO control elements in queue order (LRANGE controls 0 -1)
//
// Pure read-only: performs zero mutations, zero turn-clock issuance, zero floating-point conversion
// of controls_ver, and fails closed on key-type, version, JSON, or companion integrity violations.
private fun readTurnDetailSnapshotScript(managedVersionGuard: Boolean): RedisLuaScript {
    val missingEmptyVersionFallback = if (managedVersionGuard) "''" else "'0'"
    val readVersionBlock = """
        local ver = readControlsVersionForRead()
        local verText = ver or $missingEmptyVersionFallback
    """.trimIndent()
    return turnScript(
        """
    local controlsType = redis.call('TYPE', controls).ok
    if controlsType ~= 'none' and controlsType ~= 'list' then
      controlsVerError('$CONTROLS_VER_INVALID_ERROR', 'controls key has invalid type ' .. controlsType)
    end
    local versionType = redis.call('TYPE', version).ok
    if versionType ~= 'none' and versionType ~= 'string' then
      controlsVerError('$CONTROLS_VER_INVALID_ERROR', 'controls_ver key has invalid type ' .. versionType)
    end
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(claims, 'hash', 'claims')
    $readVersionBlock
    local rawLive = liveTurn()
    local rawTurn = redis.call('GET', turn)
    local rawRetained = redis.call('HGET', states, member)
    local claimed = redis.call('HEXISTS', claims, member) == 1
    local rawCompanion = redis.call('HGET', phaseSeq, member)
    if rawLive then
      local liveState = decodeLease(rawLive, turn)
      validateCompanionForState(liveState, rawCompanion, turn)
      if rawRetained then
        local retainedState = decodeLease(rawRetained, states)
        validateCompanionForState(retainedState, rawCompanion, states)
      end
    elseif rawRetained then
      local retainedState = decodeLease(rawRetained, states)
      validateCompanionForState(retainedState, rawCompanion, states)
    elseif rawTurn then
      decodeLease(rawTurn, turn)
      corruptRecord(turn, 'expired or unwatched turn key present without watchdog:turn_states entry')
    else
      validateCompanionForState(nil, rawCompanion, states)
    end
    local result = {
      verText,
      rawLive and '1' or '0',
      (rawRetained or claimed) and '1' or '0',
    }
    for _, raw in ipairs(redis.call('LRANGE', controls, 0, -1)) do
      result[#result + 1] = raw
    end
    return result
    """,
        managedVersionGuard = managedVersionGuard,
    )
}

internal val LUA_READ_TURN_DETAIL_SNAPSHOT: RedisLuaScript =
    readTurnDetailSnapshotScript(managedVersionGuard = false)

internal val LUA_READ_TURN_DETAIL_SNAPSHOT_MANAGED: RedisLuaScript =
    readTurnDetailSnapshotScript(managedVersionGuard = true)

internal suspend fun decodeTurnDetailSnapshotReply(
    agentId: AgentId,
    controlsKey: String,
    reply: List<String>,
    managedRetention: Boolean,
    agentExists: (suspend (AgentId) -> Boolean)?,
): TurnDetailSnapshot {
    check(reply.size >= 3) {
        "Unexpected readTurnDetailSnapshot reply size ${reply.size} for agentId=${agentId.value}."
    }
    val versionRaw = reply[0]
    val internalActiveOrReserved = parseDetailBinaryFlag(reply[1], "internalActiveOrReserved", agentId)
    val retainedOrClaimed = parseDetailBinaryFlag(reply[2], "retainedOrClaimed", agentId)
    val rawItems = reply.subList(3, reply.size)

    val queueVersion = if (managedRetention && versionRaw.isEmpty()) {
        if (rawItems.isNotEmpty()) {
            throw TurnNotAdmittedException("Controls version is missing for non-empty queue (agentId=${agentId.value}).")
        }
        val exists = checkNotNull(agentExists).invoke(agentId)
        if (!exists) {
            throw TurnAgentDeletedException("Agent ${agentId.value} has been deleted.")
        }
        0L
    } else {
        parseCanonicalControlsVersionOrNull(versionRaw)
            ?: throw TurnNotAdmittedException("Controls version is corrupted or non-canonical (agentId=${agentId.value}).")
    }

    val controls = rawItems.map { raw -> decodeControl(raw, agentId, controlsKey) }
    return TurnDetailSnapshot(
        controls = controls,
        queueVersion = queueVersion,
        internalActiveOrReserved = internalActiveOrReserved,
        retainedOrClaimed = retainedOrClaimed,
    )
}

private fun parseDetailBinaryFlag(raw: String, field: String, agentId: AgentId): Boolean = when (raw) {
    "1" -> true
    "0" -> false
    else -> throw IllegalStateException("Unexpected $field flag '$raw' for agentId=${agentId.value}.")
}

private fun parseCanonicalControlsVersionOrNull(raw: String): Long? =
    raw.toLongOrNull()?.takeIf { it >= 0L && it.toString() == raw }
