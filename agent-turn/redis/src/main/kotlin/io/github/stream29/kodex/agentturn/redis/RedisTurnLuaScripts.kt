package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.utils.redis.RedisLuaScript

private val FIND_COMMAND = """
    local function findCommand(key, commandId)
      for _, raw in ipairs(redis.call('LRANGE', key, 0, -1)) do
        local ok, obj = pcall(cjson.decode, raw)
        if ok and type(obj) == 'table' and obj.commandId == commandId then return raw end
      end
      return nil
    end
""".trimIndent()

private val QUEUE_WAKEUP = """
    local function queueWakeup(streamKey, queuedKey, ttlMs, maxStreamLen, member)
      if streamKey ~= '' and redis.call('SET', queuedKey, '1', 'NX', 'PX', ttlMs) then
        redis.call('XADD', streamKey, 'MAXLEN', '~', maxStreamLen, '*', 'agent_id', member)
      end
    end
""".trimIndent()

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
    redis.call('HDEL', KEYS[3], member)
    redis.call('DEL', KEYS[4])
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
    $FIND_COMMAND
    $QUEUE_WAKEUP
    local turnKey = KEYS[1]
    local controlsKey = KEYS[2]
    local watchdogKey = KEYS[3]
    local wakeupStreamKey = KEYS[4]
    local member, commandId, cmdJson = ARGV[1], ARGV[2], ARGV[3]
    local rearmDeadlineMs, controlsPubChannel, maxStreamLen = tonumber(ARGV[4]), ARGV[5], tonumber(ARGV[6])

    if not commandId or commandId == '' or not cmdJson or cmdJson == '' then
      return redis.error_reply('ERR_INVALID_CONTROL')
    end

    local existingRaw = findCommand(controlsKey, commandId) or findCommand(KEYS[5], commandId)

    local resultRaw = existingRaw
    if not existingRaw then
      redis.call('RPUSH', controlsKey, cmdJson)
      redis.call('PUBLISH', controlsPubChannel, 'changed')
      resultRaw = cmdJson
    end

    if redis.call('EXISTS', turnKey) == 0 then
      redis.call('ZADD', watchdogKey, 'NX', rearmDeadlineMs, member)
      queueWakeup(wakeupStreamKey, KEYS[6], ARGV[7], maxStreamLen, member)
    end
    return resultRaw
    """.trimIndent(),
)

internal val LUA_ENQUEUE_CONTROL_IF_IDLE = RedisLuaScript(
    """
    $FIND_COMMAND
    $QUEUE_WAKEUP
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

    if not (findCommand(controlsKey, commandId) or findCommand(KEYS[5], commandId)) then
      redis.call('RPUSH', controlsKey, cmdJson)
      redis.call('PUBLISH', controlsPubChannel, 'changed')
    end
    redis.call('ZADD', watchdogKey, 'NX', rearmDeadlineMs, member)
    queueWakeup(wakeupStreamKey, KEYS[6], ARGV[7], maxStreamLen, member)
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
    $QUEUE_WAKEUP
    local turnKey, controlsKey, watchdogKey, wakeupStreamKey = KEYS[1], KEYS[2], KEYS[3], KEYS[4]
    local member, turnId, turnPubChannel, activeLeasesChannel = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
    local mode, rearmDeadlineMs, maxStreamLen = ARGV[5], tonumber(ARGV[6]), tonumber(ARGV[7])

    local curTurnId = redis.call('HGET', turnKey, 'turn_id')
    if not curTurnId or curTurnId ~= turnId then return 'INVALID_TURN' end

    local curCancelling = redis.call('HGET', turnKey, 'cancelling')
    local legacyKind = redis.call('HGET', turnKey, 'state_kind')
    local isCancelling = (curCancelling == '1') or (legacyKind and string.sub(legacyKind, -11) == '.Cancelling')
    local pendingCount = redis.call('LLEN', controlsKey) + redis.call('LLEN', KEYS[5])

    if mode ~= 'force' and isCancelling then return 'CANCELLING' end
    if mode == 'idle' and pendingCount > 0 then return 'HAS_CONTROLS' end
    if mode == 'try_idle' and pendingCount > 0 then return 'PENDING_WORK' end

    local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
    if prevStreamKey and prevStreamKey ~= '' then redis.call('DEL', prevStreamKey) end
    redis.call('DEL', turnKey)

    if mode == 'recover' then
      redis.call('ZADD', watchdogKey, rearmDeadlineMs, member)
    elseif pendingCount > 0 then
      redis.call('ZADD', watchdogKey, rearmDeadlineMs, member)
      queueWakeup(wakeupStreamKey, KEYS[6], ARGV[8], maxStreamLen, member)
    else
      redis.call('ZREM', watchdogKey, member)
    end

    redis.call('PUBLISH', turnPubChannel, '')
    redis.call('PUBLISH', activeLeasesChannel, 'changed')
    if mode ~= 'recover' and pendingCount > 0 then return 'WOKEN' end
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
    local watchdogKey, claimsKey = KEYS[1], KEYS[2]
    local nowMs, claimUntilMs, limit, keyPrefix, activeLeasesChannel = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3]), ARGV[4], ARGV[5]
    local claimId = ARGV[6]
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
      local previousClaim = redis.call('HGET', claimsKey, member)
      if not cancelling and not legacyKind and previousClaim and string.sub(previousClaim, 1, 2) == '1:' then
        isCancelling = true
      end
      local stopFlag = isCancelling and '1' or '0'
      if isCancelling and redis.call('LLEN', base .. ':controls') == 0
          and redis.call('LLEN', base .. ':stopped_inputs') == 0 then
        redis.call('ZREM', watchdogKey, member)
        redis.call('HDEL', claimsKey, member)
      else
        redis.call('ZADD', watchdogKey, claimUntilMs, member)
        redis.call('HSET', claimsKey, member, stopFlag .. ':' .. claimId)
        table.insert(claimed, member)
        table.insert(claimed, stopFlag)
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

internal val LUA_WAKE_WATCHDOG_WORK_IF_CLAIMED = RedisLuaScript(
    """
    $QUEUE_WAKEUP
    local member, expectedScore, recovery, epoch = ARGV[1], tonumber(ARGV[2]), ARGV[3], ARGV[4]
    if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
    if redis.call('HGET', KEYS[6], member) ~= ARGV[7] then return 0 end
    local score = redis.call('ZSCORE', KEYS[3], member)
    if not score or tonumber(score) ~= expectedScore then return 0 end

    local controls, stopped = KEYS[2], KEYS[5]
    local pendingStop = redis.call('LLEN', stopped) > 0
    if recovery ~= '' and not pendingStop then
      local alreadyPending = false
      for _, raw in ipairs(redis.call('LRANGE', controls, 0, -1)) do
        local ok, command = pcall(cjson.decode, raw)
        if ok and type(command) == 'table' and command.type == 'resume' then
          -- Compare the original decimal string; cjson can round Int64 epochs.
          local target = string.match(raw, '"targetEpoch"%s*:%s*"?(%-?%d+)')
          if not target or target == epoch then
            alreadyPending = true
            break
          end
        end
      end
      if not alreadyPending then
        redis.call('RPUSH', controls, recovery)
        redis.call('PUBLISH', ARGV[5], 'changed')
      end
    end
    if not pendingStop and redis.call('LLEN', controls) == 0 then return 0 end
    queueWakeup(KEYS[4], KEYS[7], ARGV[8], ARGV[6], member)
    return 1
    """.trimIndent(),
)

internal val LUA_RESOLVE_WATCHDOG_WORK = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local controlsKey = KEYS[2]
    local watchdogKey = KEYS[3]
    local member, expectedScore = ARGV[1], tonumber(ARGV[2])
    if redis.call('EXISTS', turnKey) == 1 then return 0 end
    if expectedScore then
      if redis.call('HGET', KEYS[5], member) ~= ARGV[3] then return 0 end
      local score = redis.call('ZSCORE', watchdogKey, member)
      if not score or tonumber(score) ~= expectedScore then return 0 end
    end
    if ARGV[4] == '1' then
      local hadControls = redis.call('DEL', controlsKey)
      redis.call('DEL', KEYS[4])
      if hadControls == 1 then redis.call('PUBLISH', ARGV[5], 'changed') end
    elseif redis.call('LLEN', controlsKey) > 0 or redis.call('LLEN', KEYS[4]) > 0 then
      return 0
    end
    redis.call('HDEL', KEYS[5], member)
    redis.call('ZREM', watchdogKey, member)
    redis.call('DEL', KEYS[6])
    return 1
    """.trimIndent(),
)

internal val LUA_ENQUEUE_SCHEDULE_TRIGGER = RedisLuaScript(
    """
    $FIND_COMMAND
    $QUEUE_WAKEUP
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

    if not (findCommand(controlsKey, commandId) or findCommand(KEYS[6], commandId)) then
      redis.call('RPUSH', controlsKey, cmdJson)
      redis.call('PUBLISH', controlsPubChannel, 'changed')
    end
    if redis.call('EXISTS', turnKey) == 0 then
      redis.call('ZADD', watchdogKey, 'NX', rearmDeadlineMs, member)
      queueWakeup(wakeupStreamKey, KEYS[7], ARGV[8], maxStreamLen, member)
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
    redis.call('DEL', KEYS[5])
    if receiptsKey and receiptsKey ~= '' then redis.call('DEL', receiptsKey) end
    redis.call('ZREM', watchdogKey, member)
    redis.call('HDEL', KEYS[6], member)
    redis.call('DEL', KEYS[7])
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

internal val LUA_READ_OWNED_QUEUE = RedisLuaScript(
    """
    local turnKey, queueKey = KEYS[1], KEYS[2]
    local leaseId, mode = ARGV[1], ARGV[2]
    if redis.call('HGET', turnKey, 'turn_id') ~= leaseId then return {'INVALID_TURN'} end
    if mode ~= 'stopped' then
      local legacyKind = redis.call('HGET', turnKey, 'state_kind')
      if redis.call('HGET', turnKey, 'cancelling') == '1'
          or (legacyKind and string.sub(legacyKind, -11) == '.Cancelling') then
        return {'CANCELLING'}
      end
    end
    local result = {'OK'}
    if mode ~= 'steers' then
      local head = redis.call('LINDEX', queueKey, 0)
      if head then table.insert(result, head) end
      return result
    end
    for _, raw in ipairs(redis.call('LRANGE', queueKey, 0, -1)) do
      local ok, obj = pcall(cjson.decode, raw)
      if not ok or type(obj) ~= 'table' or obj.type ~= 'steer' then break end
      table.insert(result, raw)
    end
    return result
    """.trimIndent(),
)

internal val LUA_ACK_OWNED_HEAD = RedisLuaScript(
    """
    local turnKey, queueKey = KEYS[1], KEYS[2]
    local leaseId, commandId, channel = ARGV[1], ARGV[2], ARGV[3]
    if redis.call('HGET', turnKey, 'turn_id') ~= leaseId then return 0 end
    local head = redis.call('LINDEX', queueKey, 0)
    if not head then return 0 end
    local ok, obj = pcall(cjson.decode, head)
    if not ok or type(obj) ~= 'table' or obj.commandId ~= commandId then return 0 end
    redis.call('LPOP', queueKey)
    if channel ~= '' then redis.call('PUBLISH', channel, 'changed') end
    return 1
    """.trimIndent(),
)

internal val LUA_STOP = RedisLuaScript(
    """
    local turnKey, controlsKey, stoppedKey = KEYS[1], KEYS[2], KEYS[3]
    local expectedLeaseId, turnChannel, controlsChannel, cancelInputs = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
    local leaseId = redis.call('HGET', turnKey, 'turn_id')
    if not leaseId or leaseId == '' then return 'NO_ACTIVE_LEASE' end
    if leaseId ~= expectedLeaseId then return 'LEASE_CHANGED' end
    local legacyKind = redis.call('HGET', turnKey, 'state_kind')
    if redis.call('HGET', turnKey, 'cancelling') == '1'
        or (legacyKind and string.sub(legacyKind, -11) == '.Cancelling') then
      return 'ALREADY_REQUESTED'
    end

    if cancelInputs == '1' then
      local kept, stopped = {}, {}
      for _, raw in ipairs(redis.call('LRANGE', controlsKey, 0, -1)) do
        local ok, obj = pcall(cjson.decode, raw)
        local userOnly = ok and type(obj) == 'table' and obj.type == 'steer'
          and type(obj.events) == 'table' and #obj.events > 0
        if userOnly then
          for _, event in ipairs(obj.events) do
            if type(event) ~= 'table' or event.type ~= 'user_message' then
              userOnly = false
              break
            end
          end
        end
        if userOnly then table.insert(stopped, raw) else table.insert(kept, raw) end
      end
      if #stopped > 0 then
        redis.call('DEL', controlsKey)
        for _, raw in ipairs(kept) do redis.call('RPUSH', controlsKey, raw) end
        for _, raw in ipairs(stopped) do redis.call('RPUSH', stoppedKey, raw) end
        redis.call('PUBLISH', controlsChannel, 'changed')
      end
    end

    redis.call('HSET', turnKey, 'cancelling', '1')
    redis.call('PUBLISH', turnChannel, cjson.encode({turnId = leaseId, cancelling = true}))
    return 'REQUESTED'
    """.trimIndent(),
)

internal val LUA_HAS_PENDING_CONTROL_WORK = RedisLuaScript(
    """
    return redis.call('LLEN', KEYS[1]) + redis.call('LLEN', KEYS[2])
    """.trimIndent(),
)
