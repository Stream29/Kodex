package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.utils.redis.RedisLuaScript

internal val LUA_START_TURN = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local watchdogKey = KEYS[2]
    local member, turnId, stateJson = ARGV[1], ARGV[2], ARGV[3]
    local deadlineMs, turnPubChannel, activeLeasesChannel = tonumber(ARGV[4]), ARGV[5], ARGV[6]

    if redis.call('EXISTS', turnKey) == 1 then
      local existingId = redis.call('HGET', turnKey, 'turn_id')
      if existingId and existingId ~= '' then
        return 'ALREADY_ACTIVE'
      end
      redis.call('DEL', turnKey)
    end

    redis.call('HSET', turnKey, 'turn_id', turnId, 'cancelling', '0')
    redis.call('ZADD', watchdogKey, deadlineMs, member)
    redis.call('PUBLISH', turnPubChannel, stateJson)
    redis.call('PUBLISH', activeLeasesChannel, 'changed')
    return 'OK'
    """.trimIndent(),
)

internal val LUA_HEARTBEAT_TURN = RedisLuaScript(
    """
    local curTurnId = redis.call('HGET', KEYS[1], 'turn_id')
    if not curTurnId or curTurnId ~= ARGV[2] then return 'INVALID_TURN' end
    redis.call('ZADD', KEYS[2], tonumber(ARGV[3]), ARGV[1])
    return 'OK'
    """.trimIndent(),
)

internal val LUA_ENQUEUE_CONTROL = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local controlsKey = KEYS[2]
    local watchdogKey = KEYS[3]
    local wakeupStreamKey = KEYS[4]
    local member, commandId, cmdJson = ARGV[1], ARGV[2], ARGV[3]
    local rearmDeadlineMs, controlsPubChannel, maxStreamLen = tonumber(ARGV[4]), ARGV[5], tonumber(ARGV[6])

    if not commandId or commandId == '' or not cmdJson or cmdJson == '' then
      return redis.error_reply('ERR_INVALID_CONTROL')
    end

    local items = redis.call('LRANGE', controlsKey, 0, -1)
    local existingRaw = nil
    for _, raw in ipairs(items) do
      local ok, obj = pcall(cjson.decode, raw)
      if ok and type(obj) == 'table' and obj.commandId == commandId then
        existingRaw = raw
        break
      end
    end

    local resultRaw = existingRaw
    if not existingRaw then
      redis.call('RPUSH', controlsKey, cmdJson)
      redis.call('PUBLISH', controlsPubChannel, 'changed')
      resultRaw = cmdJson
    end

    if redis.call('EXISTS', turnKey) == 0 then
      redis.call('ZADD', watchdogKey, 'NX', rearmDeadlineMs, member)
    end
    if wakeupStreamKey ~= '' then
      redis.call('XADD', wakeupStreamKey, 'MAXLEN', '~', maxStreamLen, '*', 'agent_id', member)
    end
    return resultRaw
    """.trimIndent(),
)

internal val LUA_ENQUEUE_CONTROL_IF_IDLE = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local controlsKey = KEYS[2]
    local watchdogKey = KEYS[3]
    local wakeupStreamKey = KEYS[4]
    local member, commandId, cmdJson = ARGV[1], ARGV[2], ARGV[3]
    local rearmDeadlineMs, controlsPubChannel, maxStreamLen = tonumber(ARGV[4]), ARGV[5], tonumber(ARGV[6])

    if not commandId or commandId == '' or not cmdJson or cmdJson == '' then
      return redis.error_reply('ERR_INVALID_CONTROL')
    end
    if redis.call('EXISTS', turnKey) == 1 then
      local curTurnId = redis.call('HGET', turnKey, 'turn_id')
      if curTurnId and curTurnId ~= '' then
        return 0
      end
      redis.call('DEL', turnKey)
    end

    local items = redis.call('LRANGE', controlsKey, 0, -1)
    local exists = false
    for _, raw in ipairs(items) do
      local ok, obj = pcall(cjson.decode, raw)
      if ok and type(obj) == 'table' and obj.commandId == commandId then
        exists = true
        break
      end
    end

    if not exists then
      redis.call('RPUSH', controlsKey, cmdJson)
      redis.call('PUBLISH', controlsPubChannel, 'changed')
    end
    redis.call('ZADD', watchdogKey, 'NX', rearmDeadlineMs, member)
    if wakeupStreamKey ~= '' then
      redis.call('XADD', wakeupStreamKey, 'MAXLEN', '~', maxStreamLen, '*', 'agent_id', member)
    end
    return 1
    """.trimIndent(),
)

internal val LUA_SIGNAL_CANCEL = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local expectedTurnId, turnPubChannel = ARGV[1], ARGV[2]
    local curTurnId = redis.call('HGET', turnKey, 'turn_id')
    if not curTurnId or curTurnId == '' then return 0 end
    if expectedTurnId ~= '' and curTurnId ~= expectedTurnId then return 0 end

    local curCancelling = redis.call('HGET', turnKey, 'cancelling')
    local legacyKind = redis.call('HGET', turnKey, 'state_kind')
    if curCancelling == '1' or (legacyKind and string.sub(legacyKind, -11) == '.Cancelling') then
      return 0
    end

    redis.call('HSET', turnKey, 'cancelling', '1')
    redis.call('HDEL', turnKey, 'state_kind', 'state_json', 'flow_id', 'stream_key')
    local nextJson = cjson.encode({ turnId = curTurnId, cancelling = true })
    redis.call('PUBLISH', turnPubChannel, nextJson)
    return 1
    """.trimIndent(),
)

internal val LUA_FINISH_TURN = RedisLuaScript(
    """
    local turnKey, controlsKey, watchdogKey, wakeupStreamKey = KEYS[1], KEYS[2], KEYS[3], KEYS[4]
    local member, turnId, turnPubChannel, activeLeasesChannel = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
    local mode, rearmDeadlineMs, maxStreamLen = ARGV[5], tonumber(ARGV[6]), tonumber(ARGV[7])

    local curTurnId = redis.call('HGET', turnKey, 'turn_id')
    if not curTurnId or curTurnId ~= turnId then return 'INVALID_TURN' end

    local curCancelling = redis.call('HGET', turnKey, 'cancelling')
    local legacyKind = redis.call('HGET', turnKey, 'state_kind')
    local isCancelling = (curCancelling == '1') or (legacyKind and string.sub(legacyKind, -11) == '.Cancelling')
    local pendingCount = redis.call('LLEN', controlsKey)

    if mode ~= 'force' and isCancelling then return 'CANCELLING' end
    if mode == 'idle' and pendingCount > 0 then return 'HAS_CONTROLS' end

    local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
    if prevStreamKey and prevStreamKey ~= '' then redis.call('DEL', prevStreamKey) end
    redis.call('DEL', turnKey)

    if mode == 'recover' then
      redis.call('ZADD', watchdogKey, rearmDeadlineMs, member)
    elseif pendingCount > 0 then
      redis.call('ZADD', watchdogKey, rearmDeadlineMs, member)
      if wakeupStreamKey ~= '' then
        redis.call('XADD', wakeupStreamKey, 'MAXLEN', '~', maxStreamLen, '*', 'agent_id', member)
      end
    else
      redis.call('ZREM', watchdogKey, member)
    end

    redis.call('PUBLISH', turnPubChannel, '')
    redis.call('PUBLISH', activeLeasesChannel, 'changed')
    return 'OK'
    """.trimIndent(),
)

internal val LUA_ACK_CONTROL_HEAD = RedisLuaScript(
    """
    local controlsKey = KEYS[1]
    local expected, controlsPubChannel = ARGV[1], ARGV[2]
    local head = redis.call('LINDEX', controlsKey, 0)
    if head and head == expected then
      redis.call('LPOP', controlsKey)
      redis.call('PUBLISH', controlsPubChannel, 'changed')
      return 1
    end
    return 0
    """.trimIndent(),
)

internal val LUA_REMOVE_CONTROL_MATCHING = RedisLuaScript(
    """
    local controlsKey = KEYS[1]
    local target, controlsPubChannel = ARGV[1], ARGV[2]
    local n = redis.call('LREM', controlsKey, 1, target)
    if n > 0 then
      redis.call('PUBLISH', controlsPubChannel, 'changed')
    end
    return n
    """.trimIndent(),
)

internal val LUA_REMOVE_CONTROLS_BATCH = RedisLuaScript(
    """
    local controlsKey = KEYS[1]
    local controlsPubChannel = ARGV[1]
    local removed = 0
    for i = 2, #ARGV do
      local n = redis.call('LREM', controlsKey, 1, ARGV[i])
      removed = removed + n
    end
    if removed > 0 then
      redis.call('PUBLISH', controlsPubChannel, 'changed')
    end
    return removed
    """.trimIndent(),
)

/**
 * Lossless 64-bit decimal integer comparison in Lua (never coerces to IEEE 754 float).
 * Extracts `"targetEpoch"` directly from raw JSON (matching both integer and string encodings).
 */
internal val LUA_PRUNE_CONTROLS = RedisLuaScript(
    """
    local function normalizeDec(s)
      local neg = false
      if string.sub(s, 1, 1) == '-' then
        neg = true
        s = string.sub(s, 2)
      end
      s = string.gsub(s, '^0+', '')
      if s == '' then return false, '0' end
      return neg, s
    end

    local function decLte(a, b)
      local aNeg, aDigits = normalizeDec(a)
      local bNeg, bDigits = normalizeDec(b)
      if aNeg ~= bNeg then
        return aNeg
      end
      if #aDigits ~= #bDigits then
        if aNeg then return #aDigits > #bDigits else return #aDigits < #bDigits end
      end
      if aDigits == bDigits then return true end
      if aNeg then return aDigits > bDigits else return aDigits < bDigits end
    end

    local controlsKey = KEYS[1]
    local maxEpochStr, controlsPubChannel = ARGV[1], ARGV[2]
    local items = redis.call('LRANGE', controlsKey, 0, -1)
    if #items == 0 then return {} end
    local kept = {}
    local removed = {}
    for _, raw in ipairs(items) do
      local epStr = string.match(raw, '"targetEpoch"%s*:%s*"(%-?%d+)"')
      if not epStr then
        epStr = string.match(raw, '"targetEpoch"%s*:%s*(%-?%d+)')
      end
      local drop = false
      if epStr and decLte(epStr, maxEpochStr) then
        drop = true
      end
      if drop then
        table.insert(removed, raw)
      else
        table.insert(kept, raw)
      end
    end
    if #removed > 0 then
      redis.call('DEL', controlsKey)
      for _, raw in ipairs(kept) do
        redis.call('RPUSH', controlsKey, raw)
      end
      redis.call('PUBLISH', controlsPubChannel, 'changed')
    end
    return removed
    """.trimIndent(),
)

internal val LUA_CLEAR_CONTROLS = RedisLuaScript(
    """
    local controlsKey = KEYS[1]
    local controlsPubChannel = ARGV[1]
    local items = redis.call('LRANGE', controlsKey, 0, -1)
    redis.call('DEL', controlsKey)
    if #items > 0 then
      redis.call('PUBLISH', controlsPubChannel, 'changed')
    end
    return items
    """.trimIndent(),
)

internal val LUA_CLAIM_EXPIRED_WATCHDOG = RedisLuaScript(
    """
    local watchdogKey = KEYS[1]
    local nowMs, claimUntilMs, limit, keyPrefix, activeLeasesChannel = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3]), ARGV[4], ARGV[5]
    local expired = redis.call('ZRANGEBYSCORE', watchdogKey, '-inf', nowMs, 'LIMIT', 0, limit)
    local claimed = {}
    local evictedAny = false
    for _, member in ipairs(expired) do
      local base = keyPrefix .. ':{' .. member .. '}'
      local turnKey = base .. ':turn'
      local pubChannel = base .. ':turn_events'
      local cancelling = redis.call('HGET', turnKey, 'cancelling')
      local legacyKind = redis.call('HGET', turnKey, 'state_kind')
      local isCancelling = (cancelling == '1') or (legacyKind and string.sub(legacyKind, -11) == '.Cancelling')
      if isCancelling and redis.call('LLEN', base .. ':controls') == 0 then
        redis.call('ZREM', watchdogKey, member)
      else
        redis.call('ZADD', watchdogKey, claimUntilMs, member)
        table.insert(claimed, member)
      end
      local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
      if prevStreamKey and prevStreamKey ~= '' then redis.call('DEL', prevStreamKey) end
      if redis.call('DEL', turnKey) == 1 then
        redis.call('PUBLISH', pubChannel, '')
        evictedAny = true
      end
    end
    if evictedAny then
      redis.call('PUBLISH', activeLeasesChannel, 'changed')
    end
    return claimed
    """.trimIndent(),
)

internal val LUA_REMOVE_WATCHDOG_IF_CLAIMED = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local controlsKey = KEYS[2]
    local watchdogKey = KEYS[3]
    local member, expectedScore = ARGV[1], tonumber(ARGV[2])
    if redis.call('EXISTS', turnKey) == 1 then return 0 end
    if redis.call('LLEN', controlsKey) > 0 then return 0 end
    local score = redis.call('ZSCORE', watchdogKey, member)
    if not score or tonumber(score) ~= expectedScore then return 0 end
    return redis.call('ZREM', watchdogKey, member)
    """.trimIndent(),
)

internal val LUA_ENQUEUE_SCHEDULE_TRIGGER = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local controlsKey = KEYS[2]
    local watchdogKey = KEYS[3]
    local wakeupStreamKey = KEYS[4]
    local receiptsKey = KEYS[5]
    local member, commandId, cmdJson = ARGV[1], ARGV[2], ARGV[3]
    local rearmDeadlineMs, controlsPubChannel, maxStreamLen = tonumber(ARGV[4]), ARGV[5], tonumber(ARGV[6])
    local receiptKey = ARGV[7]

    if not commandId or commandId == '' or not cmdJson or cmdJson == '' or not receiptKey or receiptKey == '' then
      return redis.error_reply('ERR_INVALID_CONTROL')
    end
    if redis.call('SISMEMBER', receiptsKey, receiptKey) == 1 then
      return 0
    end
    redis.call('SADD', receiptsKey, receiptKey)

    local items = redis.call('LRANGE', controlsKey, 0, -1)
    local exists = false
    for _, raw in ipairs(items) do
      local ok, obj = pcall(cjson.decode, raw)
      if ok and type(obj) == 'table' and obj.commandId == commandId then
        exists = true
        break
      end
    end
    if not exists then
      redis.call('RPUSH', controlsKey, cmdJson)
      redis.call('PUBLISH', controlsPubChannel, 'changed')
    end
    if redis.call('EXISTS', turnKey) == 0 then
      redis.call('ZADD', watchdogKey, 'NX', rearmDeadlineMs, member)
    end
    if wakeupStreamKey ~= '' then
      redis.call('XADD', wakeupStreamKey, 'MAXLEN', '~', maxStreamLen, '*', 'agent_id', member)
    end
    return 1
    """.trimIndent(),
)

internal val LUA_DELETE_AGENT_STATE = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local controlsKey = KEYS[2]
    local watchdogKey = KEYS[3]
    local receiptsKey = KEYS[4]
    local member, turnPubChannel, controlsPubChannel, activeLeasesChannel = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
    local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
    if prevStreamKey and prevStreamKey ~= '' then redis.call('DEL', prevStreamKey) end
    local hadTurn = redis.call('DEL', turnKey)
    local hadControls = redis.call('DEL', controlsKey)
    if receiptsKey and receiptsKey ~= '' then redis.call('DEL', receiptsKey) end
    redis.call('ZREM', watchdogKey, member)
    if hadTurn == 1 then
      redis.call('PUBLISH', turnPubChannel, '')
      redis.call('PUBLISH', activeLeasesChannel, 'changed')
    end
    if hadControls == 1 then
      redis.call('PUBLISH', controlsPubChannel, 'changed')
    end
    return hadTurn + hadControls
    """.trimIndent(),
)
