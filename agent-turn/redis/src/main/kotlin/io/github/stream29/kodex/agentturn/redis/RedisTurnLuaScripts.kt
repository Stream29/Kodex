package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.utils.stream.redis.RedisLuaScript

internal val LUA_START_TURN = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local watchdogKey = KEYS[2]
    local member, turnId, stateJson, stateKind = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
    local deadlineMs, pubChannel, flowId, streamKey = tonumber(ARGV[5]), ARGV[6], ARGV[7], ARGV[8]

    if redis.call('EXISTS', turnKey) == 1 then return 'ALREADY_ACTIVE' end

    redis.call('HSET', turnKey, 'turn_id', turnId, 'state_kind', stateKind, 'state_json', stateJson, 'flow_id', flowId, 'stream_key', streamKey)
    redis.call('ZADD', watchdogKey, deadlineMs, member)
    redis.call('PUBLISH', pubChannel, stateJson)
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

internal val LUA_TRANSITION_TURN_STATE = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local turnId, nextKind, nextJson, nextFlowId, nextStreamKey, pubChannel, expectedKind = ARGV[1], ARGV[2], ARGV[3], ARGV[4], ARGV[5], ARGV[6], ARGV[7]
    local curTurnId = redis.call('HGET', turnKey, 'turn_id')
    if not curTurnId or curTurnId ~= turnId then return 'INVALID_TURN' end
    local curKind = redis.call('HGET', turnKey, 'state_kind')
    if curKind == 'RequestLlm.Cancelling' or curKind == 'ExecuteTool.Cancelling' or curKind == 'Compacting.Cancelling' then
      return 'CANCELLING'
    end
    if expectedKind ~= '' and curKind ~= expectedKind then
      if curKind == 'RequestLlm.Steered' then return 'STEERED' end
      return 'STATE_MISMATCH'
    end
    local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
    if prevStreamKey and prevStreamKey ~= '' and prevStreamKey ~= nextStreamKey then
      redis.call('DEL', prevStreamKey)
    end
    redis.call('HSET', turnKey, 'state_kind', nextKind, 'state_json', nextJson, 'flow_id', nextFlowId, 'stream_key', nextStreamKey)
    redis.call('PUBLISH', pubChannel, nextJson)
    return 'OK'
    """.trimIndent(),
)

internal val LUA_OPEN_STREAMING = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local turnId, epoch, latestIndex, streamingType, flowId, streamKey, pubChannel = ARGV[1], tonumber(ARGV[2]), tonumber(ARGV[3]), ARGV[4], ARGV[5], ARGV[6], ARGV[7]
    local curTurnId = redis.call('HGET', turnKey, 'turn_id')
    if not curTurnId or curTurnId ~= turnId then return 'INVALID_TURN' end
    local curKind = redis.call('HGET', turnKey, 'state_kind')
    if curKind == 'RequestLlm.Cancelling' or curKind == 'ExecuteTool.Cancelling' or curKind == 'Compacting.Cancelling' then
      return 'CANCELLING'
    end
    if curKind == 'RequestLlm.Steered' then return 'STEERED' end
    if curKind ~= 'RequestLlm.Streaming' then return 'STATE_MISMATCH' end
    local state = cjson.decode(redis.call('HGET', turnKey, 'state_json'))
    state.kind = 'RequestLlm.Streaming'
    state.epoch = epoch
    state.latestIndex = latestIndex
    state.streamingType = streamingType
    state.flowId = flowId
    local nextJson = cjson.encode(state)
    local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
    if prevStreamKey and prevStreamKey ~= '' and prevStreamKey ~= streamKey then
      redis.call('DEL', prevStreamKey)
    end
    redis.call('HSET', turnKey, 'state_kind', 'RequestLlm.Streaming', 'state_json', nextJson, 'flow_id', flowId, 'stream_key', streamKey)
    redis.call('PUBLISH', pubChannel, nextJson)
    return 'OK'
    """.trimIndent(),
)

internal val LUA_ENQUEUE_CONTROL = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local controlsKey = KEYS[2]
    local cmdJson, interruptMode, turnPubChannel, controlsPubChannel = ARGV[1], ARGV[2], ARGV[3], ARGV[4]

    redis.call('RPUSH', controlsKey, cmdJson)
    redis.call('PUBLISH', controlsPubChannel, 'changed')

    local curKind = redis.call('HGET', turnKey, 'state_kind')
    if curKind then
      local nextKind = nil
      if interruptMode == 'steer' and curKind == 'RequestLlm.Streaming' then
        nextKind = 'RequestLlm.Steered'
      elseif interruptMode == 'cancel' then
        if curKind == 'RequestLlm.Streaming' or curKind == 'RequestLlm.Steered' then
          nextKind = 'RequestLlm.Cancelling'
        elseif curKind == 'ExecuteTool.Dispatched' or curKind == 'ExecuteTool.Executing' then
          nextKind = 'ExecuteTool.Cancelling'
        elseif curKind == 'Compacting.Running' then
          nextKind = 'Compacting.Cancelling'
        end
      end
      if nextKind then
        local state = cjson.decode(redis.call('HGET', turnKey, 'state_json'))
        state.kind = nextKind
        state.flowId = nil
        state.streamingType = nil
        local nextJson = cjson.encode(state)
        local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
        if prevStreamKey and prevStreamKey ~= '' then redis.call('DEL', prevStreamKey) end
        redis.call('HSET', turnKey, 'state_kind', nextKind, 'state_json', nextJson, 'flow_id', '', 'stream_key', '')
        redis.call('PUBLISH', turnPubChannel, nextJson)
      end
    end
    return 1
    """.trimIndent(),
)

internal val LUA_ENQUEUE_CONTROL_IF_IDLE = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local controlsKey = KEYS[2]
    local cmdJson, controlsPubChannel = ARGV[1], ARGV[2]
    if redis.call('EXISTS', turnKey) == 1 then return 0 end
    redis.call('RPUSH', controlsKey, cmdJson)
    redis.call('PUBLISH', controlsPubChannel, 'changed')
    return 1
    """.trimIndent(),
)

internal val LUA_SIGNAL_CANCEL = RedisLuaScript(
    """
    local turnKey, pubChannel = KEYS[1], ARGV[1]
    local curKind = redis.call('HGET', turnKey, 'state_kind')
    if not curKind then return 0 end
    local nextKind = nil
    if curKind == 'RequestLlm.Streaming' or curKind == 'RequestLlm.Steered' then
      nextKind = 'RequestLlm.Cancelling'
    elseif curKind == 'ExecuteTool.Dispatched' or curKind == 'ExecuteTool.Executing' then
      nextKind = 'ExecuteTool.Cancelling'
    elseif curKind == 'Compacting.Running' then
      nextKind = 'Compacting.Cancelling'
    else
      return 0
    end
    local state = cjson.decode(redis.call('HGET', turnKey, 'state_json'))
    state.kind = nextKind
    state.flowId = nil
    state.streamingType = nil
    local nextJson = cjson.encode(state)
    local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
    if prevStreamKey and prevStreamKey ~= '' then redis.call('DEL', prevStreamKey) end
    redis.call('HSET', turnKey, 'state_kind', nextKind, 'state_json', nextJson, 'flow_id', '', 'stream_key', '')
    redis.call('PUBLISH', pubChannel, nextJson)
    return 1
    """.trimIndent(),
)

internal val LUA_FINISH_TURN = RedisLuaScript(
    """
    local turnKey, controlsKey, watchdogKey = KEYS[1], KEYS[2], KEYS[3]
    local member, turnId, pubChannel, notActiveJson, force = ARGV[1], ARGV[2], ARGV[3], ARGV[4], ARGV[5]
    local curTurnId = redis.call('HGET', turnKey, 'turn_id')
    if not curTurnId or curTurnId ~= turnId then return 'INVALID_TURN' end
    if force ~= '1' and redis.call('LLEN', controlsKey) > 0 then
      return 'HAS_CONTROLS'
    end
    local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
    if prevStreamKey and prevStreamKey ~= '' then redis.call('DEL', prevStreamKey) end
    redis.call('DEL', turnKey)
    redis.call('ZREM', watchdogKey, member)
    redis.call('PUBLISH', pubChannel, notActiveJson)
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

internal val LUA_PRUNE_CONTROLS = RedisLuaScript(
    """
    local controlsKey = KEYS[1]
    local maxEpoch, controlsPubChannel = tonumber(ARGV[1]), ARGV[2]
    local items = redis.call('LRANGE', controlsKey, 0, -1)
    if #items == 0 then return {} end
    local kept = {}
    local removed = {}
    for _, raw in ipairs(items) do
      local ok, obj = pcall(cjson.decode, raw)
      local drop = false
      if ok and type(obj) == 'table' and obj.targetEpoch ~= nil and obj.targetEpoch ~= cjson.null then
        local ep = tonumber(obj.targetEpoch)
        if ep ~= nil and ep <= maxEpoch then
          drop = true
        end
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

internal val LUA_APPEND_STREAM_CHUNK = RedisLuaScript(
    """
    local turnKey, streamKey = KEYS[1], KEYS[2]
    local turnId, expectedFlowId, chunk, streamTtlMs = ARGV[1], ARGV[2], ARGV[3], tonumber(ARGV[4])
    local curTurnId = redis.call('HGET', turnKey, 'turn_id')
    if not curTurnId or curTurnId ~= turnId then return 'INVALID_TURN' end
    local curKind = redis.call('HGET', turnKey, 'state_kind')
    if curKind == 'RequestLlm.Cancelling' or curKind == 'ExecuteTool.Cancelling' or curKind == 'Compacting.Cancelling' then
      return 'CANCELLING'
    end
    if curKind == 'RequestLlm.Steered' then return 'STEERED' end
    local curFlowId = redis.call('HGET', turnKey, 'flow_id')
    if curKind ~= 'RequestLlm.Streaming' or curFlowId ~= expectedFlowId then return 'NOT_LATEST' end
    redis.call('XADD', streamKey, '*', 'd', chunk)
    redis.call('PEXPIRE', streamKey, streamTtlMs)
    return 'OK'
    """.trimIndent(),
)

internal val LUA_CLAIM_EXPIRED_WATCHDOG = RedisLuaScript(
    """
    local watchdogKey = KEYS[1]
    local nowMs, claimUntilMs, limit, keyPrefix, notActiveJson = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3]), ARGV[4], ARGV[5]
    local expired = redis.call('ZRANGEBYSCORE', watchdogKey, '-inf', nowMs, 'LIMIT', 0, limit)
    for _, member in ipairs(expired) do
      redis.call('ZADD', watchdogKey, claimUntilMs, member)
      local base = keyPrefix .. ':{' .. member .. '}'
      local turnKey = base .. ':turn'
      local pubChannel = base .. ':turn_events'
      local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
      if prevStreamKey and prevStreamKey ~= '' then redis.call('DEL', prevStreamKey) end
      if redis.call('DEL', turnKey) == 1 then redis.call('PUBLISH', pubChannel, notActiveJson) end
    end
    return expired
    """.trimIndent(),
)

internal val LUA_REMOVE_WATCHDOG_IF_CLAIMED = RedisLuaScript(
    """
    local turnKey = KEYS[1]
    local watchdogKey = KEYS[2]
    local member, expectedScore = ARGV[1], tonumber(ARGV[2])
    if redis.call('EXISTS', turnKey) == 1 then return 0 end
    local score = redis.call('ZSCORE', watchdogKey, member)
    if not score or tonumber(score) ~= expectedScore then return 0 end
    return redis.call('ZREM', watchdogKey, member)
    """.trimIndent(),
)

internal val LUA_PUBLISH_COMMAND_REPLY = RedisLuaScript(
    """
    local replyKey = KEYS[1]
    local replyChannel, payload, ttlMs = ARGV[1], ARGV[2], tonumber(ARGV[3])
    redis.call('SET', replyKey, payload, 'PX', ttlMs)
    redis.call('PUBLISH', replyChannel, payload)
    return 1
    """.trimIndent(),
)
