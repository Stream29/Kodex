package io.github.stream29.kodex.agentturn.redis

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
    local stream, queued, turnEvents, controlEvents, admission, legacyAdmission = unpack(KEYS, 7, 12)
    local acpScope, waits = unpack(KEYS, 13, 14)
    local member, leaseTtl, claimTtl, maxStreamLen, dedupTtl = unpack(ARGV, 2, 6)
    local now = nowMs(ARGV[1])

    $LEASE_HELPERS
    $COMPARE_CLOCKS
    local nowText = ARGV[1] ~= '' and ARGV[1] or string.format('%.0f', now)

    local function positiveId(s)
      return type(s) == 'string' and s:match('^[1-9]%d*$') and compareDecimal(s, '9223372036854775807') <= 0
    end

    local function matchesPrompt(c, p)
      return c and c.type == 'acp_await_event' and c.lease_id == p.leaseId and c.turn_clock == p.turnClock
        and c.prompt_seq == p.promptSeq and c.targetEpoch == p.epoch
    end

    local function tryDecodeRoutingControl(raw)
      local ok, control = pcall(cjson.decode, raw)
      if not ok or type(control) ~= 'table' then return nil end
      local p
      if control.type == 'sealed_winner' then
        p = control.p
        if type(p) ~= 'table' or type(control.raw) ~= 'string'
            or type(p.leaseId) ~= 'string' or p.leaseId:match('^%s*$')
            or type(p.invocationId) ~= 'string' or p.invocationId:match('^%s*$')
            or not positiveId(p.attachmentGeneration) or not positiveId(p.epoch)
            or not positiveId(p.turnClock) or not positiveId(p.promptSeq) then return nil end
        ok, control = pcall(cjson.decode, control.raw)
        if not ok or type(control) ~= 'table' or not matchesPrompt(control, p) then return nil end
      end
      if control.type == 'acp_await_event' and not positiveId(control.await_id) then return nil end
      if type(control.type) ~= 'string' or type(control.commandId) ~= 'string' or control.commandId:match('^%s*$') then
        return nil
      end
      return control, p
    end

    local function decodeRoutingControl(raw)
      local control, p = tryDecodeRoutingControl(raw)
      if not control then
        corruptRecord(controls, 'Expected a control with a type and commandId')
      end
      return control, p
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

    local function existingAdmissionFingerprint()
      local existing = redis.call('GET', admission)
      if existing then return existing end
      if legacyAdmission and legacyAdmission ~= '' then
        local legacy = redis.call('GET', legacyAdmission)
        if legacy then return legacy end
      end
      return nil
    end

    local function appendUnseen(raw, fingerprint, notAfterMs, repairMissingFailTurn, validate)
      local existing = existingAdmissionFingerprint()
      if existing then
        if existing ~= fingerprint then return 'PayloadConflict' end
        if not repairMissingFailTurn then return 'AlreadyAccepted' end
      end
      if notAfterMs and notAfterMs ~= '' and compareDecimal(nowText, notAfterMs) > 0 then
        return 'WindowExpired'
      end
      local command, proof = decodeRoutingControl(raw)
      if proof or (command.type == 'acp_await_event' and not validate) then return 'PayloadConflict' end
      if validate then
        local rejection = validate(command)
        if rejection then return rejection end
      end
      redis.call('SET', admission, fingerprint, 'PX', dedupTtl)
      redis.call(command.type == 'fail_turn' and 'LPUSH' or 'RPUSH', controls, raw)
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
    if redis.call('HEXISTS', states, member) == 1 or
        (redis.call('HEXISTS', claims, member) == 1 and tonumber(redis.call('ZSCORE', watchdog, member) or '0') > now) then
      return -1
    end
    local deadline = now + tonumber(leaseTtl)
    redis.call('SET', turn, ARGV[7], 'PX', leaseTtl)
    redis.call('HSET', states, member, ARGV[7])
    redis.call('HDEL', claims, member)
    redis.call('DEL', queued)
    redis.call('ZADD', watchdog, deadline, member)
    redis.call('PUBLISH', turnEvents, 'changed')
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
    local filter = nil
    if #ARGV > 2 then
      filter = {}
      for i = 3, #ARGV do filter[ARGV[i]] = true end
    end
    local result = {}
    local live = redis.call('ZRANGEBYSCORE', KEYS[1], '(' .. string.format('%.0f', now), '+inf')
    for _, member in ipairs(live) do
      if (not filter or filter[member]) and redis.call('EXISTS', ARGV[2] .. ':{' .. member .. '}:turn') == 1 then
        result[#result + 1] = member
      end
    end
    return result
""".trimIndent())

internal val LUA_TRANSITION_TURN = turnScript("""
    local current = liveTurn()
    if not current or current ~= ARGV[7] then return 0 end
    if current ~= ARGV[8] then saveState(ARGV[8]) end
    return 1
""")

internal val LUA_SIGNAL_CANCEL = turnScript("""
    local raw = liveTurn()
    if not raw then return 'NoActiveLease' end
    local state = decodeLease(raw, turn)
    if state.leaseId ~= ARGV[7] then return 'LeaseChanged' end
    if state.phase.type == 'cancelling' then return 'AlreadyRequested' end
    state.phase = {type = 'cancelling'}
    state.promptSeq = state.promptSeq or '0'
    saveState(cjson.encode(state))
    return 'Requested'
""")

internal val LUA_RELEASE_TURN = turnScript("""
    local state = ownedTurn(ARGV[7])
    if not state then return 'INVALID_TURN' end
    local cancelling = state.phase.type == 'cancelling'
    if ARGV[8] == 'idle' then
      if cancelling then return 'CANCELLING' end
      if redis.call('LLEN', controls) > 0 then return 'PENDING_WORK' end
    elseif cancelling and ARGV[9] ~= '1' then
      return 'CANCELLING_UNSETTLED'
    end
    local pending = redis.call('LLEN', controls) > 0
    redis.call('DEL', turn)
    disarm()
    if pending then
      redis.call('ZADD', watchdog, now + tonumber(claimTtl), member)
      queueWakeup()
    end
    redis.call('PUBLISH', turnEvents, 'changed')
    if cancelling then return 'OK_CANCELLING' end
    return 'OK_ACTIVE'
""")

internal val LUA_ENQUEUE_CONTROL = turnScript("""
    if decodeRecord(ARGV[7], controls).type == 'sealed_winner' then return 'PayloadConflict' end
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

internal val LUA_HAS_ADMISSION_RECORD = turnScript("""
    return existingAdmissionFingerprint() and 1 or 0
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

private val SELECT_CONTROL = """
    local function selectControl(selection, inspected)
      if selection == 'Head' then
        local raw = redis.call('LINDEX', controls, 0)
        if raw and inspected then inspected[#inspected + 1] = raw end
        return raw, 0
      end
      for index, raw in ipairs(redis.call('LRANGE', controls, 0, -1)) do
        if inspected then inspected[#inspected + 1] = raw end
        local parsed = tryDecodeRoutingControl(raw)
        if not parsed then return nil, -1 end
        local kind = parsed.type
        if kind ~= 'steer' and kind ~= 'await_timeout' and kind ~= 'builtin_await_event' then
          if index > 1 and (kind == 'resume' or kind == 'clear_pending') then return raw, index - 1 end
          return nil, -1
        end
      end
      return nil, -1
    end

    local state = ownedTurn(ARGV[7])
    if not state then return {'INVALID_TURN'} end
    if state.phase.type == 'cancelling' then return {'CANCELLING'} end
    local observedVersion = redis.call('GET', version) or '0'
""".trimIndent()

internal val LUA_CLAIM_HEAD = turnScript("""
    $SELECT_CONTROL
    local result = {'OK', observedVersion, '0'}
    local selected = selectControl(ARGV[8], result)
    if selected then result[3] = '1' end
    return result
""")

internal val LUA_PEEK_HEAD_ENTRY = turnScript("""
    local state = ownedTurn(ARGV[7])
    if not state then return {'INVALID_TURN'} end
    if state.phase.type == 'cancelling' and ARGV[9] ~= '1' then return {'CANCELLING'} end
    local observedVersion = redis.call('GET', version) or '0'
    if ARGV[8] == 'Head' then
      local raw = redis.call('LINDEX', controls, 0)
      if not raw then return {'OK', observedVersion, '0'} end
      return {'OK', observedVersion, '1', '0', raw}
    end
    for index, raw in ipairs(redis.call('LRANGE', controls, 0, -1)) do
      local parsed = tryDecodeRoutingControl(raw)
      if not parsed then return {'OK', observedVersion, '0'} end
      local kind = parsed.type
      if kind ~= 'steer' and kind ~= 'await_timeout' and kind ~= 'builtin_await_event' then
        if index > 1 and (kind == 'resume' or kind == 'clear_pending') then
          return {'OK', observedVersion, '1', tostring(index - 1), raw}
        end
        return {'OK', observedVersion, '0'}
      end
    end
    return {'OK', observedVersion, '0'}
""")

internal val LUA_DEQUEUE_HEAD = turnScript("""
    $SELECT_CONTROL
    if observedVersion ~= ARGV[9] then return {'CHANGED'} end
    local raw, index = selectControl(ARGV[8])
    if not raw or raw ~= ARGV[11] or tostring(index) ~= ARGV[12] then return {'CHANGED'} end
    local command, proof = decodeRoutingControl(raw)
    if proof or command.commandId ~= ARGV[10] then return {'CHANGED'} end
    if ARGV[8] == 'Head' then
      redis.call('LPOP', controls)
    else
      -- The selected Resume/ClearPending follows only Steers/AwaitTimeouts/BuiltinAwaitEvents.
      redis.call('LREM', controls, 1, raw)
    end
    controlsChanged()
    return {'OK'}
""")

internal val LUA_DEQUEUE_FAIL_TURN = turnScript("""
    local state = ownedTurn(ARGV[7])
    if not state then return {'INVALID_TURN'} end
    if ARGV[10] ~= '1' then return {'CHANGED'} end
    local observedVersion = redis.call('GET', version) or '0'
    if observedVersion ~= ARGV[8] then return {'CHANGED'} end
    local raw = redis.call('LINDEX', controls, 0)
    if not raw or raw ~= ARGV[11] or ARGV[12] ~= '0' then return {'CHANGED'} end
    local head = decodeRoutingControl(raw)
    if head.type ~= 'fail_turn' or head.commandId ~= ARGV[9] then return {'CHANGED'} end
    -- Non-destructive verification only: do not LPOP and do not mutate lease phase to cancelling.
    return {'OK'}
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
      if order < 0 or (order == 0 and tonumber(ARGV[2]) <= tonumber(index)) then return 0 end
    end
    redis.call('SET', KEYS[1], ARGV[1] .. ':' .. ARGV[2])
    redis.call('PUBLISH', KEYS[2], 'changed')
    return 1
""".trimIndent())

internal val LUA_CLAIM_EXPIRED_WATCHDOG = RedisLuaScript("""
    $CLOCK
    local watchdog, states, claims = KEYS[1], KEYS[2], KEYS[3]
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
      if previous and firstEviction then redis.call('PUBLISH', base .. ':events:turn', 'changed') end
      result[#result + 1] = member
      result[#result + 1] = previous and '1' or '0'
      result[#result + 1] = previous or ''
    end
    return result
""".trimIndent())

internal val LUA_WAKE_WATCHDOG = turnScript("""
    if not currentClaim(ARGV[7], ARGV[8]) then return 0 end
    local stopped = wasStopped()
    local recovery = ARGV[9] ~= '' and decodeRoutingControl(ARGV[9]) or nil
    local kind = recovery and recovery.type
    if stopped and recovery ~= nil and kind ~= 'fail_turn' then return 0 end
    if recovery then
      if kind ~= 'resume' and kind ~= 'clear_pending' and kind ~= 'fail_turn' then return 0 end
      local covered = false
      for _, raw in ipairs(redis.call('LRANGE', controls, 0, -1)) do
        local command = tryDecodeRoutingControl(raw)
        if command then
          local sameEpoch = command.targetEpoch == recovery.targetEpoch
          if command.type == kind and (
              (kind == 'resume' and (not command.targetEpoch or sameEpoch))
              or (kind == 'fail_turn' and command.commandId == recovery.commandId)
              or (kind == 'clear_pending' and sameEpoch
                  and (command.include_awaits ~= false) == (recovery.include_awaits ~= false))) then
            covered = true
            break
          end
        end
      end
      if not covered then
        -- A deduplication marker alone does not substitute for a queued FailTurn.
        local result = appendUnseen(ARGV[9], ARGV[10], '', stopped)
        if stopped and result ~= 'Accepted' then return 0 end
      end
    end
    if redis.call('LLEN', controls) == 0 then return 0 end
    -- Atomic handoff: clear processed expired state & claim, arm queued-only watchdog, reset queued marker, wake.
    redis.call('HDEL', states, member)
    redis.call('HDEL', claims, member)
    redis.call('ZADD', watchdog, now + tonumber(claimTtl), member)
    redis.call('DEL', queued)
    queueWakeup()
    return 1
""")

internal val LUA_RESOLVE_WATCHDOG = turnScript("""
    if not currentClaim(ARGV[7], ARGV[8]) then return 0 end
    if ARGV[9] == 'discard' then
      redis.call('DEL', acpScope, waits)
      if redis.call('DEL', controls) == 1 then controlsChanged() end
    elseif redis.call('LLEN', controls) > 0 then
      return 0
    end
    disarm()
    return 1
""")

// Maintenance cutover primitive (v8 -> v9): removes retired completion-cleanup ClearPending entries
// matched by exact raw JSON predicate (type == "clear_pending" and JSON boolean from_completion == true).
internal val LUA_DRAIN_LEGACY_COMPLETION_CLEAR_PENDING = RedisLuaScript("""
    local controls, version, controlEvents = KEYS[1], KEYS[2], KEYS[3]
    if redis.call('TYPE', controls).ok ~= 'list' then return 0 end
    local queue = redis.call('LRANGE', controls, 0, -1)
    if #queue == 0 then return 0 end
    local kept = {}
    local removed = 0
    for _, raw in ipairs(queue) do
      local ok, record = pcall(cjson.decode, raw)
      if ok and type(record) == 'table'
          and record.type == 'clear_pending'
          and type(record.from_completion) == 'boolean'
          and record.from_completion == true then
        removed = removed + 1
      else
        kept[#kept + 1] = raw
      end
    end
    if removed == 0 then return 0 end
    redis.call('DEL', controls)
    if #kept > 0 then
      for i = 1, #kept, 256 do
        local chunkEnd = math.min(i + 255, #kept)
        redis.call('RPUSH', controls, unpack(kept, i, chunkEnd))
      end
    end
    redis.call('INCR', version)
    redis.call('PUBLISH', controlEvents, 'changed')
    return removed
""".trimIndent())

// Single-RTT stream fence scripts: reuse liveTurn()/ownedTurn() and compare only string fields
// (leaseId, phase.type, phase.stream.flowId). Never compare 64-bit numeric clocks in Lua.
private fun streamScript(body: String): RedisLuaScript = RedisLuaScript(
    """
    $CLOCK
    local turn, watchdog, streamKey, wakeupChannel = KEYS[1], KEYS[2], KEYS[3], KEYS[4]
    local now = nowMs(ARGV[1])
    local member, expectedLeaseId, expectedFlowId = ARGV[2], ARGV[3], ARGV[4]

    $LEASE_HELPERS

    local function ownedStreamingTurn()
      local state = ownedTurn(expectedLeaseId)
      if not state then return nil end
      if state.phase.type ~= 'request_llm' then return nil end
      local stream = state.phase.stream
      if type(stream) ~= 'table' or type(stream.flowId) ~= 'string' or stream.flowId ~= expectedFlowId then
        return nil
      end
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
    return {'DUPLICATE'}
""")

internal val LUA_RENEW_TURN_STREAM = streamScript("""
    if not ownedStreamingTurn() then return 0 end
    return redis.call('PEXPIRE', streamKey, ARGV[5])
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
