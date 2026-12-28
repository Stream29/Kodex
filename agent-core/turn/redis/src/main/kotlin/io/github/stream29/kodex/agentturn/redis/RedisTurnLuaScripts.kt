package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentturn.contract.ParkedStopLeasePrefix
import io.github.stream29.kodex.utils.redis.RedisLuaScript

private val CLOCK = """
    local function nowMs(override)
      if override ~= '' then return tonumber(override) end
      local time = redis.call('TIME')
      return tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
    end
""".trimIndent()

internal const val STORED_JSON_DECODE_ERROR = "KODEX_TURN_STORED_JSON"

private val LEASE_HELPERS = """
    local function corruptRecord(key, reason)
      error('$STORED_JSON_DECODE_ERROR key ' .. key .. ': ' .. reason)
    end

    local function decodeRecord(raw, key)
      local ok, record = pcall(cjson.decode, raw)
      if not ok then corruptRecord(key, record) end
      if type(record) ~= 'table' then corruptRecord(key, 'Expected a JSON object') end
      return record
    end

    local function decodeLease(raw, key)
      local state = decodeRecord(raw, key)
      if state.type ~= 'active' or type(state.leaseId) ~= 'string' or state.leaseId:match('^%s*$')
          or type(state.phase) ~= 'table' or type(state.phase.type) ~= 'string' then
        corruptRecord(key, 'Expected an active lease with a leaseId and phase')
      end
      return state
    end

    local function liveTurn()
      local raw = redis.call('GET', turn)
      if not raw then return nil end
      local deadline = redis.call('ZSCORE', watchdog, member)
      if deadline and tonumber(deadline) > now then return raw end
      return nil
    end

    local function ownedTurn(leaseId)
      local raw = liveTurn()
      if not raw then return nil end
      local state = decodeLease(raw, turn)
      if state.leaseId == leaseId then return state end
      return nil
    end
""".trimIndent()

// Active ownership expires in Redis, but Watchdog retains the last state until recovery resolves.
// Keys and argument positions here match RedisTurnStoreImpl.runTurnScript.
internal fun turnScript(body: String): RedisLuaScript = RedisLuaScript(
    """
    $CLOCK
    local turn, controls, version, watchdog, states, claims = unpack(KEYS, 1, 6)
    local stream, queued, turnEvents, controlEvents, admission, activeTurnsEvents, sealedStream = unpack(KEYS, 7, 13)
    local member, leaseTtl, claimTtl, maxStreamLen, dedupTtl = unpack(ARGV, 2, 6)
    local now = nowMs(ARGV[1])

    $LEASE_HELPERS
    $COMPARE_CLOCKS
    local nowText = ARGV[1] ~= '' and ARGV[1] or string.format('%.0f', now)

    local function revokeSealed(expectedFlowId, expectedLeaseId, expectedRevertClock, expectedTurnClock)
      if not sealedStream or sealedStream == '' then return 0 end
      local f = redis.call('HMGET', sealedStream, 'wakeupChannel', 'flowId', 'leaseId', 'revertClock', 'turnClock')
      if not f[1] then return 0 end
      if expectedFlowId and expectedFlowId ~= '' and f[2] ~= expectedFlowId then return 0 end
      if expectedLeaseId and expectedLeaseId ~= '' and f[3] ~= expectedLeaseId then return 0 end
      if expectedRevertClock and expectedRevertClock ~= '' and f[4] ~= expectedRevertClock then return 0 end
      if expectedTurnClock and expectedTurnClock ~= '' and f[5] ~= expectedTurnClock then return 0 end
      redis.call('DEL', sealedStream)
      redis.call('PUBLISH', f[1], '')
      return 1
    end

    local function tryDecodeRoutingControl(raw)
      local ok, control = pcall(cjson.decode, raw)
      if not ok or type(control) ~= 'table' then return nil end
      if type(control.type) ~= 'string' or type(control.commandId) ~= 'string' or control.commandId:match('^%s*$') then
        return nil
      end
      return control
    end

    local function decodeRoutingControl(raw)
      local control = tryDecodeRoutingControl(raw)
      if not control then
        corruptRecord(controls, 'Expected a control with a type and commandId')
      end
      return control
    end

    local function saveState(raw)
      redis.call('SET', turn, raw, 'KEEPTTL')
      redis.call('HSET', states, member, raw)
      redis.call('PUBLISH', turnEvents, 'changed')
    end

    local function disarm()
      redis.call('ZREM', watchdog, member)
      redis.call('HDEL', claims, member)
      redis.call('HDEL', states, member)
      redis.call('DEL', queued)
    end

    local function queueWakeup()
      if stream ~= '' and redis.call('SET', queued, '1', 'NX', 'PX', claimTtl) then
        redis.call('XADD', stream, 'MAXLEN', '~', maxStreamLen, '*', 'agent_id', member)
      end
    end

    local function controlsChanged()
      redis.call('INCR', version)
      redis.call('PUBLISH', controlEvents, 'changed')
    end

    local function appendUnseen(raw, fingerprint, notAfterMs)
      local existing = redis.call('GET', admission)
      if existing then
        if existing ~= fingerprint then return 'PayloadConflict' end
        return 'AlreadyAccepted'
      end
      if notAfterMs and notAfterMs ~= '' and compareDecimal(nowText, notAfterMs) > 0 then
        return 'WindowExpired'
      end
      decodeRoutingControl(raw)
      redis.call('SET', admission, fingerprint, 'PX', dedupTtl)
      redis.call('RPUSH', controls, raw)
      controlsChanged()
      return 'Accepted'
    end

    local function currentClaim(id, deadline)
      if liveTurn() or redis.call('HGET', claims, member) ~= id then return false end
      local score = redis.call('ZSCORE', watchdog, member)
      return score and tonumber(score) == tonumber(deadline) and tonumber(score) > now
    end

    local function wasStopped()
      local previous = redis.call('HGET', states, member)
      return previous and decodeLease(previous, states).phase.type == 'cancelling'
    end

    ${body.trimIndent()}
    """.trimIndent(),
)

internal val LUA_START_TURN = turnScript("""
    if liveTurn() then return 0 end
    if redis.call('HEXISTS', claims, member) == 1 then return -1 end
    local raw = ARGV[7]
    local previous = redis.call('HGET', states, member)
    if previous then
      -- Only a released cancellation can be taken over. An expired owner must first be claimed.
      if not wasStopped() or tonumber(redis.call('ZSCORE', watchdog, member) or '0') <= now then return -1 end
      local state = decodeLease(previous, states)
      state.leaseId = decodeLease(raw, turn).leaseId
      raw = cjson.encode(state)
    end
    revokeSealed()
    local deadline = now + tonumber(leaseTtl)
    redis.call('SET', turn, raw, 'PX', leaseTtl)
    redis.call('HSET', states, member, raw)
    redis.call('HDEL', claims, member)
    redis.call('DEL', queued)
    redis.call('ZADD', watchdog, deadline, member)
    redis.call('PUBLISH', turnEvents, 'changed')
    redis.call('PUBLISH', activeTurnsEvents, member)
    return deadline
""")

internal val LUA_ACQUIRE_PARKED_STOP_LEASE = turnScript("""
    if liveTurn()
        or redis.call('HEXISTS', states, member) == 1
        or redis.call('HEXISTS', claims, member) == 1 then
      return 0
    end
    local expectedVersion = ARGV[8]
    if expectedVersion ~= '' then
      if (redis.call('GET', version) or '0') ~= expectedVersion then return 0 end
    elseif redis.call('LLEN', controls) > 0 then
      return 0
    end
    revokeSealed()
    local raw = ARGV[7]
    local deadline = now + tonumber(leaseTtl)
    redis.call('SET', turn, raw, 'PX', leaseTtl)
    redis.call('HSET', states, member, raw)
    redis.call('DEL', queued)
    redis.call('ZADD', watchdog, deadline, member)
    redis.call('PUBLISH', turnEvents, 'changed')
    redis.call('PUBLISH', activeTurnsEvents, member)
    return deadline
""")

internal val LUA_HEARTBEAT_TURN = turnScript("""
    if not ownedTurn(ARGV[7]) then return 0 end
    local deadline = now + tonumber(leaseTtl)
    redis.call('PEXPIRE', turn, leaseTtl)
    redis.call('ZADD', watchdog, deadline, member)
    return deadline
""")

internal val LUA_GET_TURN = turnScript("return {liveTurn()}")

internal val LUA_LIST_ACTIVE_AGENTS = RedisLuaScript("""
    $CLOCK
    local now = nowMs(ARGV[1])
    local function hasTurn(member)
      return redis.call('EXISTS', ARGV[2] .. ':{' .. member .. '}:turn') == 1
    end
    local result = {}
    if #ARGV == 2 then
      local live = redis.call('ZRANGEBYSCORE', KEYS[1], '(' .. string.format('%.0f', now), '+inf')
      for _, member in ipairs(live) do
        if hasTurn(member) then result[#result + 1] = member end
      end
    else
      for i = 4, #ARGV do
        local member = ARGV[i]
        local score = redis.call('ZSCORE', KEYS[1], member)
        if score and tonumber(score) > now and hasTurn(member) then
          if ARGV[3] == 'any' then return {member} end
          result[#result + 1] = member
        end
      end
    end
    return result
""".trimIndent())

internal val LUA_TRANSITION_TURN = turnScript("""
    local current = liveTurn()
    if not current or current ~= ARGV[7] then return 0 end
    if current ~= ARGV[8] then
      local nextState = decodeLease(ARGV[8], turn)
      if nextState.phase.type == 'compacting'
          or (nextState.phase.type == 'request_llm' and type(nextState.phase.stream) == 'table') then
        revokeSealed()
      end
      saveState(ARGV[8])
    end
    return 1
""")

internal val LUA_SIGNAL_CANCEL = turnScript("""
    local raw = liveTurn()
    if not raw then return 'NoActiveLease' end
    local state = decodeLease(raw, turn)
    local parkedPrefix = '$ParkedStopLeasePrefix'
    if state.leaseId:sub(1, #parkedPrefix) == parkedPrefix then return 'LeaseChanged' end
    if state.leaseId ~= ARGV[7] then return 'LeaseChanged' end
    if state.phase.type == 'cancelling' then return 'AlreadyRequested' end
    -- Stop supersedes silent drain. Do not round the frontier through cjson.
    state.geminiDrainFrontier = nil
    state.phase = {type = 'cancelling', reason = decodeRecord(ARGV[8], turn)}
    revokeSealed()
    saveState(cjson.encode(state))
    return 'Requested'
""")

internal val LUA_RELEASE_TURN = turnScript("""
    local state = ownedTurn(ARGV[7])
    if not state then return 'INVALID_TURN' end
    local cancelling = state.phase.type == 'cancelling'
    local function finishSealed(preserve)
      if preserve and not cancelling then
        if sealedStream and sealedStream ~= '' and redis.call('HGET', sealedStream, 'leaseId') == ARGV[7] then
          redis.call('HDEL', sealedStream, 'leaseId')
        end
      else
        revokeSealed('', ARGV[7])
      end
    end
    if ARGV[8] == 'idle' then
      if cancelling then return 'CANCELLING' end
      if (redis.call('GET', version) or '0') ~= ARGV[9] then return 'PENDING_WORK' end
      finishSealed(ARGV[10] == '1')
      redis.call('DEL', turn)
      disarm()
      redis.call('PUBLISH', turnEvents, 'changed')
      redis.call('PUBLISH', activeTurnsEvents, member)
      return 'OK_ACTIVE'
    elseif cancelling and ARGV[9] ~= '1' then
      return 'CANCELLING_UNSETTLED'
    end
    local pending = redis.call('LLEN', controls) > 0 or (not cancelling and ARGV[10] == '1')
    finishSealed(ARGV[11] == '1')
    redis.call('DEL', turn)
    disarm()
    if pending then
      redis.call('ZADD', watchdog, now + tonumber(claimTtl), member)
      queueWakeup()
    end
    redis.call('PUBLISH', turnEvents, 'changed')
    redis.call('PUBLISH', activeTurnsEvents, member)
    if cancelling then return 'OK_CANCELLING' end
    return 'OK_ACTIVE'
""")

internal val LUA_ENQUEUE_CONTROL = turnScript("""
    local admissionResult = appendUnseen(ARGV[7], ARGV[8], ARGV[9])
    if admissionResult ~= 'Accepted' then return admissionResult end
    -- Never clear unprocessed expired states or active Watchdog claims; only queue work.
    if not liveTurn()
        and redis.call('HEXISTS', states, member) == 0
        and redis.call('HEXISTS', claims, member) == 0
        and redis.call('LLEN', controls) > 0 then
      redis.call('ZADD', watchdog, 'NX', now + tonumber(claimTtl), member)
      queueWakeup()
    end
    return 'Accepted'
""")

internal val LUA_CURRENT_TIME_MS = RedisLuaScript("""
    $CLOCK
    return nowMs(ARGV[1])
""".trimIndent())

internal val LUA_INSPECT_TURN_RECOVERY_STATE = turnScript("""
    local live = liveTurn() or ''
    local retained = redis.call('HGET', states, member) or ''
    local claimed = redis.call('HEXISTS', claims, member) == 1 and '1' or '0'
    return {live, retained, claimed}
""")

internal val LUA_ACK_CONTROL = turnScript("""
    if not ownedTurn(ARGV[7]) then return -1 end
    if ARGV[8] ~= '' and (redis.call('GET', version) or '0') ~= ARGV[8] then return 0 end
    local index, raw = ARGV[9], ARGV[10]
    if index == '' then
      if redis.call('LREM', controls, 1, raw) == 0 then return 0 end
    else
      if index:sub(1,1) == '-' or redis.call('LINDEX', controls, index) ~= raw then return 0 end
      local marker = 'ack:' .. index
      while redis.call('LPOS', controls, marker) do marker = marker .. ':' end
      redis.call('LSET', controls, index, marker)
      redis.call('LREM', controls, 1, marker)
    end
    controlsChanged()
    return 1
""")

internal val LUA_LIST_CONTROLS = turnScript("""
    local result = {redis.call('GET', version) or '0'}
    for _, raw in ipairs(redis.call('LRANGE', controls, 0, -1)) do result[#result + 1] = raw end
    return result
""")

// Integer clocks may exceed Lua's exact double range, and come in as canonical decimal strings.
private const val COMPARE_CLOCKS = """
    local function compareDecimal(a, b)
      if a == b then return 0 end
      local aNeg, bNeg = a:sub(1, 1) == '-', b:sub(1, 1) == '-'
      if aNeg ~= bNeg then return aNeg and -1 or 1 end
      local smaller
      if #a ~= #b then smaller = #a < #b else smaller = a < b end
      if aNeg then smaller = not smaller end
      return smaller and -1 or 1
    end
"""

// Kotlin validates all records and chooses what to retain before any destructive write.
internal val LUA_PRUNE_CONTROLS = turnScript("""
    if (redis.call('GET', version) or '0') ~= ARGV[7] then return 0 end
    local keep = ARGV[8]
    local queue = redis.call('LRANGE', controls, 0, -1)
    if #queue ~= #keep then return 0 end
    for i, raw in ipairs(queue) do
      if raw ~= ARGV[8+i] then return 0 end
    end
    redis.call('DEL', controls)
    for index, raw in ipairs(queue) do
      if keep:sub(index, index) == '1' then redis.call('RPUSH', controls, raw) end
    end
    controlsChanged()
    return 1
""")

internal val LUA_PUBLISH_HEAD = RedisLuaScript("""
    $COMPARE_CLOCKS
    local previous = redis.call('GET', KEYS[1])
    if previous then
      local clock, index = previous:match('^(.-):(.*)$')
      local order = compareDecimal(ARGV[1], clock)
      if order < 0 or (order == 0 and compareDecimal(ARGV[2], index) <= 0) then return 0 end
    end
    redis.call('SET', KEYS[1], ARGV[1] .. ':' .. ARGV[2])
    redis.call('PUBLISH', KEYS[2], 'changed')
    return 1
""".trimIndent())

internal val LUA_CLAIM_EXPIRED_WATCHDOG = RedisLuaScript("""
    $CLOCK
    local watchdog, states, claims = KEYS[1], KEYS[2], KEYS[3]
    local activeTurnsEvents = KEYS[4]
    local evictedMembers = {}
    local now = nowMs(ARGV[1])
    local deadline = now + tonumber(ARGV[2])
    local expired = redis.call('ZRANGEBYSCORE', watchdog, '-inf', now, 'LIMIT', 0, ARGV[3])
    local result = {string.format('%.0f', deadline)}
    for _, member in ipairs(expired) do
      local base = ARGV[4] .. ':{' .. member .. '}'
      local previous = redis.call('HGET', states, member)
      local firstEviction = redis.call('HEXISTS', claims, member) == 0
      redis.call('DEL', base .. ':turn')
      redis.call('ZADD', watchdog, deadline, member)
      redis.call('HSET', claims, member, ARGV[5])
      if previous and firstEviction then
        evictedMembers[#evictedMembers + 1] = member
        local sealedKey = base .. ':sealed_stream'
        local sealedWake = redis.call('HGET', sealedKey, 'wakeupChannel')
        if sealedWake then
          redis.call('DEL', sealedKey)
          redis.call('PUBLISH', sealedWake, '')
        end
        redis.call('PUBLISH', base .. ':events:turn', 'changed')
      end
      result[#result + 1] = member
      result[#result + 1] = previous and '1' or '0'
      result[#result + 1] = previous or ''
    end
    if #evictedMembers > 256 then
      redis.call('PUBLISH', activeTurnsEvents, '*')
    elseif #evictedMembers > 0 then
      redis.call('PUBLISH', activeTurnsEvents, table.concat(evictedMembers, ','))
    end
    return result
""".trimIndent())

internal val LUA_WAKE_WATCHDOG = turnScript("""
    if not currentClaim(ARGV[7], ARGV[8]) then return 0 end
    local stopped = wasStopped()
    local recovery = ARGV[9] ~= '' and decodeRoutingControl(ARGV[9]) or nil
    if recovery then
      if stopped or recovery.type ~= 'resume' then return 0 end
      local covered = false
      for _, raw in ipairs(redis.call('LRANGE', controls, 0, -1)) do
        local command = tryDecodeRoutingControl(raw)
        if command then
          local sameRevertClock = command.targetRevertClock == recovery.targetRevertClock
          if command.type == 'resume' and (not command.targetRevertClock or sameRevertClock) then
            covered = true
            break
          end
        end
      end
      if not covered then
        if appendUnseen(ARGV[9], ARGV[10], '') ~= 'Accepted' then return 0 end
      end
    end
    if redis.call('LLEN', controls) == 0 and not stopped and ARGV[11] ~= '1' then return 0 end
    if not stopped then redis.call('HDEL', states, member) end
    redis.call('HDEL', claims, member)
    redis.call('ZADD', watchdog, now + tonumber(claimTtl), member)
    redis.call('DEL', queued)
    queueWakeup()
    return 1
""")

internal val LUA_RESOLVE_WATCHDOG = turnScript("""
    if not currentClaim(ARGV[7], ARGV[8]) then return 0 end
    if ARGV[9] == 'discard' then
      if redis.call('DEL', controls) == 1 then controlsChanged() end
    elseif wasStopped() or redis.call('LLEN', controls) > 0 then
      return 0
    end
    disarm()
    return 1
""")

internal val LUA_CLEAR_DELETED_AGENT_WORK = turnScript("""
    local wasLive = liveTurn() ~= nil
    revokeSealed()
    if redis.call('DEL', controls) == 1 then controlsChanged() end
    redis.call('DEL', turn)
    disarm()
    if wasLive then
      redis.call('PUBLISH', turnEvents, 'changed')
      redis.call('PUBLISH', activeTurnsEvents, member)
    end
    return 1
""")

// Single-RTT stream fence scripts: reuse liveTurn()/ownedTurn() and compare only string fields
// (leaseId, phase.type, phase.stream.flowId). Never compare 64-bit numeric clocks in Lua.
private val STREAM_MATCH = """
    local function matchesStream(state, flowId)
      local stream = state.phase.stream
      return state.phase.type == 'request_llm' and type(stream) == 'table'
          and type(stream.flowId) == 'string' and stream.flowId == flowId
    end
""".trimIndent()

internal val LUA_READ_TURN_STREAM_BATCH = RedisLuaScript("""
    $CLOCK
    local turn, watchdog, streamKey, sealedStream = unpack(KEYS, 1, 4)
    local now = nowMs(ARGV[1])
    local member, flowId, firstId = ARGV[2], ARGV[3], ARGV[4]
    $LEASE_HELPERS
    $STREAM_MATCH

    local raw = liveTurn()
    if raw then
      local state = decodeLease(raw, turn)
      if matchesStream(state, flowId) then
        local tail = redis.call('XREVRANGE', streamKey, '+', '-', 'COUNT', 1)[1]
        if not tail then return {'ACTIVE', raw, 'MISSING'} end
        local rows = {}
        if firstId ~= '' then
          rows = redis.call('XRANGE', streamKey, firstId, '+', 'COUNT', 64)
        end
        return {'ACTIVE', raw, tail[1], rows}
      end
    end
    local f = redis.call('HMGET', sealedStream, 'revertClock', 'turnClock', 'flowId', 'mainTrackIndex', 'commitIndex', 'sealedThrough', 'leaseId')
    if not f[1] or f[3] ~= flowId then return {} end
    if raw then
      local state = decodeLease(raw, turn)
      if not f[7]
          or state.leaseId ~= f[7]
          or state.phase.type == 'cancelling'
          or state.phase.type == 'compacting'
          or (state.phase.type == 'request_llm' and type(state.phase.stream) == 'table') then
        return {}
      end
    elseif f[7] then
      return {}
    end
    local tail = redis.call('XREVRANGE', streamKey, '+', '-', 'COUNT', 1)[1]
    if not tail then return {'SEALED', f[1], f[2], f[3], f[4], f[5], f[6], 'MISSING'} end
    local rows = {}
    if firstId ~= '' then
      rows = redis.call('XRANGE', streamKey, firstId, '+', 'COUNT', 64)
    end
    return {'SEALED', f[1], f[2], f[3], f[4], f[5], f[6], tail[1], rows}
""".trimIndent())

internal val LUA_SEAL_TURN_STREAM = RedisLuaScript("""
    $CLOCK
    local turn, watchdog, states, turnEvents, streamKey, wakeupChannel, sealedStream = unpack(KEYS, 1, 7)
    local now = nowMs(ARGV[1])
    local member, expectedLeaseId, expectedStateRaw, nextStateRaw = ARGV[2], ARGV[3], ARGV[4], ARGV[5]
    local revertClock, turnClock, flowId, mainTrackIndex = ARGV[6], ARGV[7], ARGV[8], ARGV[9]
    local commitIndex, sealedThrough, confirmedOffset = ARGV[10], ARGV[11], ARGV[12]
    $LEASE_HELPERS
    $STREAM_MATCH

    local function saveState(raw)
      redis.call('SET', turn, raw, 'KEEPTTL')
      redis.call('HSET', states, member, raw)
      redis.call('PUBLISH', turnEvents, 'changed')
    end

    local expectedTail = '1-' .. confirmedOffset
    local current = liveTurn()
    if current == expectedStateRaw then
      local state = decodeLease(current, turn)
      if state.leaseId ~= expectedLeaseId or state.phase.type == 'cancelling' then return 'FENCED' end
      if not matchesStream(state, flowId) then return 'CHANGED' end
      local tail = redis.call('XREVRANGE', streamKey, '+', '-', 'COUNT', 1)[1]
      local pttl = redis.call('PTTL', streamKey)
      if not tail or pttl == -2 then return 'MISSING' end
      if tail[1] ~= expectedTail then return 'CONFLICT' end
      local oldWakeup = redis.call('HGET', sealedStream, 'wakeupChannel')
      saveState(nextStateRaw)
      redis.call('DEL', sealedStream)
      redis.call(
        'HSET', sealedStream,
        'revertClock', revertClock,
        'turnClock', turnClock,
        'flowId', flowId,
        'mainTrackIndex', mainTrackIndex,
        'commitIndex', commitIndex,
        'sealedThrough', sealedThrough,
        'wakeupChannel', wakeupChannel,
        'leaseId', expectedLeaseId
      )
      if pttl > 0 then redis.call('PEXPIRE', sealedStream, pttl) end
      if oldWakeup and oldWakeup ~= wakeupChannel then redis.call('PUBLISH', oldWakeup, '') end
      redis.call('PUBLISH', wakeupChannel, '')
      return 'SEALED'
    end

    local f = redis.call('HMGET', sealedStream, 'revertClock', 'turnClock', 'flowId', 'mainTrackIndex', 'commitIndex', 'sealedThrough', 'wakeupChannel', 'leaseId')
    if f[1] and f[1] == revertClock and f[2] == turnClock and f[3] == flowId and f[4] == mainTrackIndex
        and f[5] == commitIndex and f[6] == sealedThrough and f[7] == wakeupChannel then
      local tail = redis.call('XREVRANGE', streamKey, '+', '-', 'COUNT', 1)[1]
      if not tail or redis.call('PTTL', streamKey) == -2 then return 'MISSING' end
      if tail[1] ~= expectedTail then return 'CONFLICT' end
      if not f[8] or f[8] ~= expectedLeaseId then return 'FENCED' end
      local st = ownedTurn(expectedLeaseId)
      if not st or st.phase.type == 'cancelling' then return 'FENCED' end
      redis.call('PUBLISH', wakeupChannel, '')
      return 'ALREADY_SEALED'
    end
    if not current then return 'FENCED' end
    local state = decodeLease(current, turn)
    if state.leaseId ~= expectedLeaseId or state.phase.type == 'cancelling' then return 'FENCED' end
    return 'CHANGED'
""".trimIndent())

internal val LUA_REVOKE_SEALED_STREAM = RedisLuaScript("""
    local sealedStream = KEYS[1]
    local expectedFlowId, expectedLeaseId, expectedRevertClock, expectedTurnClock = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
    local f = redis.call('HMGET', sealedStream, 'wakeupChannel', 'flowId', 'leaseId', 'revertClock', 'turnClock')
    if not f[1] then return 0 end
    if expectedFlowId ~= '' and f[2] ~= expectedFlowId then return 0 end
    if expectedLeaseId ~= '' and f[3] ~= expectedLeaseId then return 0 end
    if expectedRevertClock ~= '' and f[4] ~= expectedRevertClock then return 0 end
    if expectedTurnClock ~= '' and f[5] ~= expectedTurnClock then return 0 end
    redis.call('DEL', sealedStream)
    redis.call('PUBLISH', f[1], '')
    return 1
""".trimIndent())

private fun streamScript(body: String): RedisLuaScript = RedisLuaScript(
    """
    $CLOCK
    local turn, watchdog, streamKey, wakeupChannel = KEYS[1], KEYS[2], KEYS[3], KEYS[4]
    local now = nowMs(ARGV[1])
    local member, expectedLeaseId, expectedFlowId = ARGV[2], ARGV[3], ARGV[4]

    $LEASE_HELPERS

    $STREAM_MATCH
    local function ownedStreamingTurn()
      local state = ownedTurn(expectedLeaseId)
      if not state or not matchesStream(state, expectedFlowId) then return nil end
      return state
    end

    ${body.trimIndent()}
    """.trimIndent(),
)

internal val LUA_APPEND_TURN_STREAM_BATCH = streamScript("""
    local retentionMs = ARGV[5]
    local expectedPrevId = ARGV[6]
    local count = tonumber(ARGV[7])
    if not count or count <= 0 or #ARGV ~= 7 + count * 2 then
      return {'CONFLICT', 'invalid_batch'}
    end
    if not ownedStreamingTurn() then
      return {'FENCED'}
    end
    local tailEntries = redis.call('XREVRANGE', streamKey, '+', '-', 'COUNT', 1)
    local tailEntry = tailEntries[1]
    if not tailEntry then
      return {'CONFLICT', 'stream_not_retained'}
    end
    local function parseSeq(id)
      return id:match('^1%-(%d+)$')
    end
    local function compareUInt64(a, b)
      if a == b then return 0 end
      if #a ~= #b then return #a < #b and -1 or 1 end
      return a < b and -1 or 1
    end
    local tailSeq = parseSeq(tailEntry[1])
    local prevSeq = parseSeq(expectedPrevId)
    local firstId = ARGV[8]
    local lastId = ARGV[8 + (count - 1) * 2]
    local lastSeq = parseSeq(lastId)
    if not tailSeq or not prevSeq or not lastSeq then
      return {'CONFLICT', 'invalid_stream_id'}
    end
    local cmp = compareUInt64(tailSeq, prevSeq)
    if cmp < 0 then
      return {'CONFLICT', 'offset_gap'}
    end
    if cmp == 0 then
      -- Pre-validate the entire batch before executing the first XADD to prevent partial writes.
      local priorSeq = prevSeq
      for i = 1, count do
        local entryId = ARGV[8 + (i - 1) * 2]
        local seq = parseSeq(entryId)
        if not seq or compareUInt64(seq, priorSeq) <= 0 then
          return {'CONFLICT', 'non_monotonic_batch'}
        end
        priorSeq = seq
      end
      for i = 1, count do
        local base = 8 + (i - 1) * 2
        redis.call('XADD', streamKey, ARGV[base], 'delta', ARGV[base + 1])
      end
      redis.call('PEXPIRE', streamKey, retentionMs)
      redis.call('PUBLISH', wakeupChannel, '')
      return {'APPENDED'}
    end
    -- tailSeq > prevSeq: must fully cover the duplicate range with byte-identical payloads.
    if compareUInt64(tailSeq, lastSeq) < 0 then
      return {'CONFLICT', 'partial_overlap'}
    end
    local existing = redis.call('XRANGE', streamKey, firstId, lastId)
    if #existing ~= count then
      return {'CONFLICT', 'missing_retained_frame'}
    end
    for i = 1, count do
      local base = 8 + (i - 1) * 2
      local row = existing[i]
      if row[1] ~= ARGV[base] or not row[2] or row[2][1] ~= 'delta' or row[2][2] ~= ARGV[base + 1] then
        return {'CONFLICT', 'payload_mismatch'}
      end
    end
    redis.call('PEXPIRE', streamKey, retentionMs)
    return {'DUPLICATE'}
""")

internal val LUA_RENEW_TURN_STREAM = streamScript("""
    local raw = liveTurn()
    if not raw then return 'FENCED' end
    local state = decodeLease(raw, turn)
    if state.leaseId ~= expectedLeaseId then return 'FENCED' end
    if state.phase.type == 'cancelling' then return 'CANCELLING' end
    if not matchesStream(state, expectedFlowId) then return 'FENCED' end
    local renewed = redis.call('PEXPIRE', streamKey, ARGV[5])
    if renewed == 1 then return 'RENEWED' end
    if renewed == 0 then return 'MISSING' end
    error('Unexpected PEXPIRE result: ' .. tostring(renewed))
""")

internal val LUA_CLOSE_TURN_STREAM = streamScript("""
    local raw = liveTurn()
    if raw then
      local state = decodeLease(raw, turn)
      if state.leaseId ~= expectedLeaseId then return 0 end
    end
    if redis.call('EXISTS', streamKey) == 1 then
      redis.call('PUBLISH', wakeupChannel, '')
      return 1
    end
    return 0
""")
