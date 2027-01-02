package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentturn.contract.ParkedStopLeasePrefix
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups

private val CLOCK = """
    local function nowMs(override)
      if override ~= '' then return tonumber(override) end
      local time = redis.call('TIME')
      return tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
    end
""".trimIndent()

internal const val STORED_JSON_DECODE_ERROR = "KODEX_TURN_STORED_JSON"
internal const val CONTROLS_VER_MISSING_ERROR = "KODEX_TURN_CONTROLS_VER_MISSING"
internal const val CONTROLS_VER_MISSING_NONEMPTY_ERROR = "KODEX_TURN_CONTROLS_VER_MISSING_NONEMPTY"
internal const val CONTROLS_VER_INVALID_ERROR = "KODEX_TURN_CONTROLS_VER_INVALID"
internal const val CONTROLS_VER_OVERFLOW_ERROR = "KODEX_TURN_CONTROLS_VER_OVERFLOW"
private const val MAX_CONTROLS_VER_DECIMAL = "9223372036854775807"
internal const val COLD_TICKETS_MAX_SIZE = 64
internal const val COLD_TICKETS_TTL_MS = 30_000L
internal const val COLD_TICKET_ISSUED = "TICKET_ISSUED"
internal const val COLD_TICKET_FULL = "COLD_TICKET_FULL"
internal const val COLD_TICKET_LOST = "COLD_TICKET_LOST"
internal const val COLD_TICKET_INVALID = "COLD_TICKET_INVALID"
internal const val HEAD_INVALID_ERROR = "KODEX_TURN_HEAD_INVALID"
internal const val HEAD_PUBLISHED = "PUBLISHED"
internal const val HEAD_SKIPPED = "SKIPPED"
internal const val TURN_KEY_TYPE_ERROR = "KODEX_TURN_KEY_TYPE"
internal const val COMPANION_CORRUPT_ERROR = "KODEX_TURN_COMPANION_CORRUPT"
internal const val COMPANION_SEQ_EXHAUSTED_ERROR = "KODEX_TURN_PHASE_SEQ_EXHAUSTED"
internal const val COMPANION_ARGUMENT_ERROR = "KODEX_TURN_COMPANION_ARG"
internal const val MAX_ACTIVE_SEQ_DECIMAL = "9223372036854775806"
internal const val FINAL_SEQ_DECIMAL = "9223372036854775807"

// Shared cold-write fence helpers reused by managed enqueue now and head publish later (L22).
internal val COLD_TICKET_HELPERS = """
    local function issueColdTicket(ticketKey, ticketId)
      if type(ticketId) ~= 'string' or ticketId == '' then return '$COLD_TICKET_INVALID' end
      local count = redis.call('SCARD', ticketKey)
      if count >= $COLD_TICKETS_MAX_SIZE then return '$COLD_TICKET_FULL' end
      local added = redis.call('SADD', ticketKey, ticketId)
      if added ~= 1 then return '$COLD_TICKET_LOST' end
      local renewed = redis.call('PEXPIRE', ticketKey, $COLD_TICKETS_TTL_MS)
      if renewed ~= 1 then
        redis.call('SREM', ticketKey, ticketId)
        error('ERR Failed to set PEXPIRE on cold_tickets')
      end
      return '$COLD_TICKET_ISSUED'
    end

    local function consumeColdTicket(ticketKey, ticketId)
      if type(ticketId) ~= 'string' or ticketId == '' then return false end
      return redis.call('SREM', ticketKey, ticketId) == 1
    end
""".trimIndent()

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

// Exact 64-bit canonical decimal validation, increment (never via Lua double), key-type fencing,
// and companion Hash (`watchdog:turn_phase_seq`) integrity helpers shared across all turn scripts (§3.1–3.2).
private val COMPANION_HELPERS = """
    local function keyTypeError(key, expectedType, label, actualType)
      error('$TURN_KEY_TYPE_ERROR key ' .. key .. ': expected ' .. expectedType .. ' (' .. label .. '), got ' .. actualType)
    end

    local function assertKeyType(key, expectedType, label)
      if not key or key == '' then return end
      local actual = redis.call('TYPE', key).ok
      if actual ~= 'none' and actual ~= expectedType then
        keyTypeError(key, expectedType, label, actual)
      end
    end

    local function companionCorrupt(reason, key, detail)
      error('$COMPANION_CORRUPT_ERROR:' .. reason .. ' key ' .. tostring(key) .. ': ' .. detail)
    end

    local function companionArgError(detail)
      error('$COMPANION_ARGUMENT_ERROR: ' .. detail)
    end

    local function companionExhausted(key, clock)
      error('$COMPANION_SEQ_EXHAUSTED_ERROR key ' .. tostring(key) .. ': phaseSeq reached MAX_ACTIVE_SEQ for turnClock=' .. tostring(clock))
    end

    local function requirePhaseSeqKey(key)
      if type(key) ~= 'string' or key == '' then
        companionCorrupt('MissingCompanionKey', 'phaseSeq', 'watchdog:turn_phase_seq key is required')
      end
      assertKeyType(key, 'hash', 'watchdog:turn_phase_seq')
    end

    local function isCanonicalPositiveInt64(raw)
      if type(raw) ~= 'string' or raw == '' then return false end
      if raw:match('^[1-9][0-9]*$') == nil then return false end
      return compareDecimal(raw, '$FINAL_SEQ_DECIMAL') <= 0
    end

    local function isCanonicalNonNegativeInt64(raw, maxDecimal)
      if type(raw) ~= 'string' or raw == '' then return false end
      if raw == '0' then return true end
      if raw:match('^[1-9][0-9]*$') == nil then return false end
      return compareDecimal(raw, maxDecimal) <= 0
    end

    local function incrementDecimalString(raw)
      local digits = {}
      for i = 1, #raw do
        digits[i] = raw:byte(i) - 48
      end
      local carry = 1
      for i = #digits, 1, -1 do
        local sum = digits[i] + carry
        if sum == 10 then
          digits[i] = 0
          carry = 1
        else
          digits[i] = sum
          carry = 0
          break
        end
      end
      local out = {}
      if carry == 1 then out[1] = '1' end
      for i = 1, #digits do
        out[#out + 1] = string.char(digits[i] + 48)
      end
      return table.concat(out)
    end

    local function isParkedStopLease(leaseId)
      local p = '$ParkedStopLeasePrefix'
      return type(leaseId) == 'string' and leaseId:sub(1, #p) == p
    end

    -- Returns nil for unbound (null/absent), canonical positive Int64 string for valid bound clock,
    -- or false for zero/negative/non-string/overflow clock.
    local function extractBoundTurnClock(state)
      local raw = state.turnClock
      if raw == nil or raw == cjson.null then return nil end
      if type(raw) ~= 'string' or not isCanonicalPositiveInt64(raw) then
        return false
      end
      return raw
    end

    local function parseCompanion(raw)
      if type(raw) ~= 'string' or raw == '' then return nil end
      if raw:sub(1, 2) == 'p:' then
        local clock = raw:sub(3)
        if not isCanonicalPositiveInt64(clock) then return nil end
        return 'p', clock, nil
      end
      if raw:sub(1, 2) == 'i:' then
        local clock, seq = raw:match('^i:([^:]+):([^:]+)$')
        if not clock or not seq then return nil end
        if not isCanonicalPositiveInt64(clock) then return nil end
        if not isCanonicalNonNegativeInt64(seq, '$MAX_ACTIVE_SEQ_DECIMAL') then return nil end
        return 'i', clock, seq
      end
      return nil
    end

    -- Validates watchdog:turn_phase_seq against a decoded turn/retained state (or nil when absent).
    -- Fails closed on malformed encoding, missing companion on a bound positive turn, unexpected
    -- companion on an absent/unbound/parked-stop turn, or turnClock mismatch. Never guesses 0.
    local function validateCompanionForState(state, rawCompanion, stateKey)
      local compKind, compClock, compSeq = nil, nil, nil
      if rawCompanion then
        compKind, compClock, compSeq = parseCompanion(rawCompanion)
        if not compKind then
          companionCorrupt('MalformedEncoding', stateKey, 'companion entry is not canonical p:<k> or i:<k>:<seq>')
        end
      end
      if not state or isParkedStopLease(state.leaseId) then
        if compKind then
          companionCorrupt('UnexpectedCompanionEntry', stateKey, 'companion entry present for absent or parked-stop turn')
        end
        return nil, nil, nil
      end
      local boundClock = extractBoundTurnClock(state)
      if boundClock == false then
        companionCorrupt('TurnClockMismatch', stateKey, 'stored turnClock is non-canonical, zero, or non-string')
      end
      if not boundClock then
        if compKind then
          companionCorrupt('UnexpectedCompanionEntry', stateKey, 'companion entry present for unbound turn')
        end
        return nil, nil, nil
      end
      if not compKind then
        companionCorrupt('MissingForBoundTurn', stateKey, 'companion entry missing for bound turnClock=' .. boundClock)
      end
      if compClock ~= boundClock then
        companionCorrupt('TurnClockMismatch', stateKey, 'companion turnClock=' .. compClock .. ' disagrees with bound turnClock=' .. boundClock)
      end
      return compKind, compClock, compSeq
    end
""".trimIndent()

// Active ownership expires in Redis, but Watchdog retains the last state until recovery resolves.
// Keys and argument positions here match RedisTurnStoreImpl.runTurnScript.
internal fun turnScript(
    body: String,
    streamRetentionMs: Long? = null,
    managedVersionGuard: Boolean = false,
    managedColdTicket: Boolean = false,
): RedisLuaScript {
    val wakeupExpiryLine = streamRetentionMs?.let {
        "\n        redis.call('PEXPIRE', stream, $it)"
    }.orEmpty()
    val appendVersionGuardBlock = when {
        managedColdTicket -> """

      if coldPhase == 'commit' and ticketId ~= '' then
        local existingVer = redis.call('GET', version)
        if existingVer then
          requireControlsVersionForMutation(false)
          consumeColdTicket(coldTickets, ticketId)
        else
          if redis.call('LLEN', controls) > 0 then
            controlsVerError('$CONTROLS_VER_MISSING_NONEMPTY_ERROR', 'controls_ver missing while controls queue is non-empty')
          end
          if not consumeColdTicket(coldTickets, ticketId) then return '$COLD_TICKET_LOST' end
        end
      else
        local existingVer = requireControlsVersionForMutation(true)
        if not existingVer then
          if coldPhase == 'prepare' then
            return issueColdTicket(coldTickets, ticketId)
          end
          error('ERR Invalid cold enqueue phase: ' .. tostring(coldPhase))
        end
      end
        """.trimEnd()
        managedVersionGuard -> "\n      requireControlsVersionForMutation(true)"
        else -> ""
    }
    val coldTicketHelpersBlock = if (managedVersionGuard) COLD_TICKET_HELPERS else ""
    return RedisLuaScript(
    """
    $CLOCK
    local turn, controls, version, watchdog, states, claims = unpack(KEYS, 1, 6)
    local stream, queued, turnEvents, controlEvents, admission, activeTurnsEvents, sealedStream = unpack(KEYS, 7, 13)
    local coldTickets = KEYS[14]
    local leaseStart = KEYS[15]
    local phaseSeq = KEYS[16]
    local member, leaseTtl, claimTtl, maxStreamLen, dedupTtl = unpack(ARGV, 2, 6)
    local now = nowMs(ARGV[1])

    $LEASE_HELPERS
    $COMPARE_CLOCKS
    $COMPANION_HELPERS
    $coldTicketHelpersBlock
    local nowText = ARGV[1] ~= '' and ARGV[1] or string.format('%.0f', now)
    local sharedWakeupPublished = false

    -- Publishes one agent-targeted wakeup on the shared realtime channel (KEYS[12]) per successful
    -- Lua execution affecting A52 detail fields (controls, queueVersion, internalActiveOrReserved,
    -- retainedOrClaimed), deduplicating when one script mutates both queue and turn/claim state (§4.4).
    local function publishSharedWakeup()
      if not sharedWakeupPublished and activeTurnsEvents and activeTurnsEvents ~= '' then
        sharedWakeupPublished = true
        redis.call('PUBLISH', activeTurnsEvents, member)
      end
    end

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

    local function saveState(raw, nextCompanion, updateCompanion)
      redis.call('SET', turn, raw, 'KEEPTTL')
      redis.call('HSET', states, member, raw)
      if updateCompanion then
        if nextCompanion then
          redis.call('HSET', phaseSeq, member, nextCompanion)
        else
          redis.call('HDEL', phaseSeq, member)
        end
      end
      redis.call('PUBLISH', turnEvents, 'changed')
      publishSharedWakeup()
    end

    local function disarm()
      redis.call('ZREM', watchdog, member)
      redis.call('HDEL', claims, member)
      redis.call('HDEL', states, member)
      redis.call('HDEL', phaseSeq, member)
      redis.call('DEL', queued)
    end

    local function queueWakeup()
      if stream ~= '' and redis.call('SET', queued, '1', 'NX', 'PX', claimTtl) then
        redis.call('XADD', stream, 'MAXLEN', '~', maxStreamLen, '*', 'agent_id', member)$wakeupExpiryLine
      end
    end

    local function isCanonicalControlsVersion(raw)
      if type(raw) ~= 'string' or raw == '' then return false end
      if raw == '0' then return true end
      if raw:match('^[1-9][0-9]*$') == nil then return false end
      return compareDecimal(raw, '$MAX_CONTROLS_VER_DECIMAL') <= 0
    end

    local function controlsVerError(code, reason)
      error(code .. ' key ' .. version .. ': ' .. reason)
    end

    local function readControlsVersionForRead()
      local raw = redis.call('GET', version)
      if not raw then
        if redis.call('LLEN', controls) > 0 then
          controlsVerError('$CONTROLS_VER_MISSING_NONEMPTY_ERROR', 'controls_ver missing while controls queue is non-empty')
        end
        return nil
      end
      if not isCanonicalControlsVersion(raw) then
        controlsVerError('$CONTROLS_VER_INVALID_ERROR', 'non-canonical or out-of-range controls_ver')
      end
      return raw
    end

    local function requireControlsVersionForMutation(allowMissingIfEmpty)
      local raw = redis.call('GET', version)
      if not raw then
        if redis.call('LLEN', controls) > 0 then
          controlsVerError('$CONTROLS_VER_MISSING_NONEMPTY_ERROR', 'controls_ver missing while controls queue is non-empty')
        end
        if not allowMissingIfEmpty then
          controlsVerError('$CONTROLS_VER_MISSING_ERROR', 'controls_ver missing before queue mutation')
        end
        return nil
      end
      if not isCanonicalControlsVersion(raw) then
        controlsVerError('$CONTROLS_VER_INVALID_ERROR', 'non-canonical or out-of-range controls_ver')
      end
      if raw == '$MAX_CONTROLS_VER_DECIMAL' then
        controlsVerError('$CONTROLS_VER_OVERFLOW_ERROR', 'controls_ver cannot increment past Long.MAX_VALUE')
      end
      return raw
    end

    local function controlsChanged()
      redis.call('INCR', version)
      redis.call('PUBLISH', controlEvents, 'changed')
      publishSharedWakeup()
    end

    local function appendUnseen(raw, fingerprint, notAfterMs, coldPhase, ticketId)
      local function releaseCommitTicket()
        if coldPhase == 'commit' and ticketId and ticketId ~= '' and coldTickets and coldTickets ~= '' then
          consumeColdTicket(coldTickets, ticketId)
        end
      end
      local existing = redis.call('GET', admission)
      if existing then
        releaseCommitTicket()
        if existing ~= fingerprint then return 'PayloadConflict' end
        return 'AlreadyAccepted'
      end
      if notAfterMs and notAfterMs ~= '' and compareDecimal(nowText, notAfterMs) > 0 then
        releaseCommitTicket()
        return 'WindowExpired'
      end
      decodeRoutingControl(raw)$appendVersionGuardBlock
      redis.call('SET', admission, fingerprint, 'PX', dedupTtl)
      redis.call('RPUSH', controls, raw)
      controlsChanged()
      return 'Accepted'
    end

    local function currentClaim(id, deadline)
      if liveTurn() or redis.call('EXISTS', turn) == 1 or redis.call('HGET', claims, member) ~= id then return false end
      local score = redis.call('ZSCORE', watchdog, member)
      return score and tonumber(score) == tonumber(deadline) and tonumber(score) > now
    end

    local function wasStopped()
      local previous = redis.call('HGET', states, member)
      return previous and decodeLease(previous, states).phase.type == 'cancelling'
    end

    local function hasLeaseStart(expectedToken)
      if not leaseStart or leaseStart == '' or not expectedToken or expectedToken == '' then return false end
      return redis.call('GET', leaseStart) == expectedToken
    end

    ${body.trimIndent()}
    """.trimIndent(),
    )
}

// Acquires or refreshes a short-lived lease-start token. The sequence key prevents a delayed
// retry from resurrecting a deleted token; the adapter-supplied UUID lowers collision risk after
// an empty-store reset.
internal val LUA_PREPARE_LEASE_START = RedisLuaScript("""
    local tokenKey, seqKey = KEYS[1], KEYS[2]
    local nonce, ttlMs = ARGV[1], ARGV[2]
    local existing = redis.call('GET', tokenKey)
    if existing then
      redis.call('PEXPIRE', tokenKey, ttlMs)
      return existing
    end
    redis.call('INCR', seqKey)
    local seq = redis.call('GET', seqKey)
    local token = seq .. ':' .. nonce
    redis.call('SET', tokenKey, token, 'PX', ttlMs)
    return token
""".trimIndent())

internal val LUA_START_TURN = turnScript("""
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(claims, 'hash', 'claims')
    assertKeyType(queued, 'string', 'queued')
    assertKeyType(sealedStream, 'hash', 'sealed_stream')
    assertKeyType(leaseStart, 'string', 'lease_start')
    if not hasLeaseStart(ARGV[9]) then return {'START_INVALIDATED', '', '', ''} end
    if liveTurn() then return {'ALREADY_ACTIVE', '', '', ''} end
    if redis.call('EXISTS', turn) == 1 or redis.call('HEXISTS', claims, member) == 1 then
      return {'RECOVERY_PENDING', '', '', ''}
    end
    local raw = ARGV[7]
    local requireWatchdog = ARGV[8] == '1'
    local incoming = decodeLease(raw, turn)
    if isParkedStopLease(incoming.leaseId) then
      companionArgError('LUA_START_TURN does not accept parked-stop leases')
    end
    local incomingClock = extractBoundTurnClock(incoming)
    if incomingClock == false then
      companionCorrupt('TurnClockMismatch', turn, 'incoming start turnClock is non-canonical')
    end
    local previous = redis.call('HGET', states, member)
    local rawCompanion = redis.call('HGET', phaseSeq, member)
    local nextCompanion = nil
    local updateCompanion = false
    local finalCompanion = ''
    local origin = 'FRESH'
    if previous then
      -- Only a released cancellation can be taken over. An expired owner must first be claimed.
      local state = decodeLease(previous, states)
      if state.phase.type ~= 'cancelling' or tonumber(redis.call('ZSCORE', watchdog, member) or '0') <= now then
        return {'RECOVERY_PENDING', '', '', ''}
      end
      local compKind, compClock, compSeq = validateCompanionForState(state, rawCompanion, states)
      if compKind == 'p' then
        finalCompanion = rawCompanion
      elseif compKind == 'i' then
        if incoming.leaseId == state.leaseId then
          finalCompanion = rawCompanion
        else
          if compSeq == '$MAX_ACTIVE_SEQ_DECIMAL' then
            companionExhausted(phaseSeq, compClock)
          end
          nextCompanion = 'i:' .. compClock .. ':' .. incrementDecimalString(compSeq)
          updateCompanion = true
          finalCompanion = nextCompanion
        end
      end
      state.leaseId = incoming.leaseId
      raw = cjson.encode(state)
      origin = 'INHERITED_CANCELLATION'
    else
      validateCompanionForState(nil, rawCompanion, states)
      if requireWatchdog
          and redis.call('EXISTS', turn) == 0
          and not redis.call('ZSCORE', watchdog, member) then
        return {'NO_WATCHDOG', '', '', ''}
      end
      if incomingClock then
        nextCompanion = 'p:' .. incomingClock
        updateCompanion = true
        finalCompanion = nextCompanion
      end
    end
    revokeSealed()
    local deadline = now + tonumber(leaseTtl)
    redis.call('SET', turn, raw, 'PX', leaseTtl)
    redis.call('HSET', states, member, raw)
    if updateCompanion then
      redis.call('HSET', phaseSeq, member, nextCompanion)
    end
    redis.call('HDEL', claims, member)
    redis.call('DEL', queued)
    redis.call('ZADD', watchdog, deadline, member)
    redis.call('PUBLISH', turnEvents, 'changed')
    publishSharedWakeup()
    return {'ACQUIRED', origin, string.format('%.0f', deadline), finalCompanion}
""")

// Cancelling-takeover-only atomic acquisition fenced by exact (expectedRetainedLeaseId, expectedTurnClock)
// (§3.2, §3.4–3.5). Reuses lease_start deletion fence, companion validation/progression, raw turn JSON
// preservation, and notifications. Never creates a fresh Running turn or takes over a mismatched entry.
internal val LUA_TAKEOVER_RETAINED_CANCELLING_TURN = turnScript(
    """
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(claims, 'hash', 'claims')
    assertKeyType(queued, 'string', 'queued')
    assertKeyType(sealedStream, 'hash', 'sealed_stream')
    assertKeyType(leaseStart, 'string', 'lease_start')
    local incomingLeaseId = ARGV[7]
    local expectedRetainedLeaseId = ARGV[8]
    local expectedClock = ARGV[9]
    local startToken = ARGV[10]
    if type(incomingLeaseId) ~= 'string' or incomingLeaseId == '' or incomingLeaseId:match('^%s*$') then
      companionArgError('LUA_TAKEOVER_RETAINED_CANCELLING_TURN requires a non-blank leaseId')
    end
    if isParkedStopLease(incomingLeaseId) then
      companionArgError('LUA_TAKEOVER_RETAINED_CANCELLING_TURN does not accept parked-stop leases')
    end
    if type(expectedRetainedLeaseId) ~= 'string' or expectedRetainedLeaseId == '' or expectedRetainedLeaseId:match('^%s*$') then
      companionArgError('LUA_TAKEOVER_RETAINED_CANCELLING_TURN requires a non-blank expectedRetainedLeaseId')
    end
    if isParkedStopLease(expectedRetainedLeaseId) then
      companionArgError('LUA_TAKEOVER_RETAINED_CANCELLING_TURN does not accept parked-stop expectedRetainedLeaseId')
    end
    if not isCanonicalPositiveInt64(expectedClock) then
      companionArgError('LUA_TAKEOVER_RETAINED_CANCELLING_TURN requires a canonical positive expectedTurnClock')
    end
    if not hasLeaseStart(startToken) then return {'-3', ''} end
    if liveTurn() then return {'0', ''} end
    if redis.call('EXISTS', turn) == 1 or redis.call('HEXISTS', claims, member) == 1 then return {'-1', ''} end

    local previous = redis.call('HGET', states, member)
    local rawCompanion = redis.call('HGET', phaseSeq, member)
    if not previous then
      validateCompanionForState(nil, rawCompanion, states)
      return {'-2', ''}
    end
    local state = decodeLease(previous, states)
    local compKind, compClock, compSeq = validateCompanionForState(state, rawCompanion, states)
    local actualClock = extractBoundTurnClock(state)
    if state.phase.type ~= 'cancelling'
        or state.leaseId ~= expectedRetainedLeaseId
        or actualClock ~= expectedClock then
      return {'-2', ''}
    end
    local score = redis.call('ZSCORE', watchdog, member)
    if not score or tonumber(score) <= now then
      return {'-1', ''}
    end
    local nextCompanion = nil
    local updateCompanion = false
    local finalCompanion = ''
    if compKind == 'p' then
      finalCompanion = rawCompanion
    elseif compKind == 'i' then
      if incomingLeaseId == state.leaseId then
        finalCompanion = rawCompanion
      else
        if compSeq == '$MAX_ACTIVE_SEQ_DECIMAL' then
          companionExhausted(phaseSeq, compClock)
        end
        nextCompanion = 'i:' .. compClock .. ':' .. incrementDecimalString(compSeq)
        updateCompanion = true
        finalCompanion = nextCompanion
      end
    else
      companionCorrupt('MissingForBoundTurn', states, 'bound cancelling turn lacked companion entry')
    end
    state.leaseId = incomingLeaseId
    local raw = cjson.encode(state)
    revokeSealed()
    local deadline = now + tonumber(leaseTtl)
    redis.call('SET', turn, raw, 'PX', leaseTtl)
    redis.call('HSET', states, member, raw)
    if updateCompanion then
      redis.call('HSET', phaseSeq, member, nextCompanion)
    end
    redis.call('HDEL', claims, member)
    redis.call('DEL', queued)
    redis.call('ZADD', watchdog, deadline, member)
    redis.call('PUBLISH', turnEvents, 'changed')
    publishSharedWakeup()
    return {string.format('%.0f', deadline), finalCompanion}
    """,
)

private fun acquireParkedStopLeaseScript(managedVersionGuard: Boolean): RedisLuaScript {
    val versionCheck = if (managedVersionGuard) {
        """
        local ver = readControlsVersionForRead()
        if expectedVersion ~= '' then
          if not isCanonicalControlsVersion(expectedVersion) then return {'NOT_ACQUIRED', '', ''} end
          if compareDecimal(ver or '0', expectedVersion) ~= 0 then return {'NOT_ACQUIRED', '', ''} end
        elseif controlsLen > 0 then
          return {'NOT_ACQUIRED', '', ''}
        end
        """.trimIndent()
    } else {
        """
        if expectedVersion ~= '' then
          if (redis.call('GET', version) or '0') ~= expectedVersion then return {'NOT_ACQUIRED', '', ''} end
        elseif controlsLen > 0 then
          return {'NOT_ACQUIRED', '', ''}
        end
        """.trimIndent()
    }
    return turnScript(
        """
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(controls, 'list', 'controls')
    assertKeyType(version, 'string', 'controls_ver')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(claims, 'hash', 'claims')
    assertKeyType(queued, 'string', 'queued')
    assertKeyType(sealedStream, 'hash', 'sealed_stream')
    assertKeyType(leaseStart, 'string', 'lease_start')
    if not hasLeaseStart(ARGV[9]) then return {'START_INVALIDATED', '', ''} end
    if liveTurn()
        or redis.call('EXISTS', turn) == 1
        or redis.call('HEXISTS', states, member) == 1
        or redis.call('HEXISTS', claims, member) == 1 then
      return {'NOT_ACQUIRED', '', ''}
    end
    local raw = ARGV[7]
    local incoming = decodeLease(raw, turn)
    if not isParkedStopLease(incoming.leaseId) or extractBoundTurnClock(incoming) ~= nil then
      companionArgError('LUA_ACQUIRE_PARKED_STOP_LEASE requires an unbound parked-stop lease')
    end
    validateCompanionForState(nil, redis.call('HGET', phaseSeq, member), states)
    local expectedVersion = ARGV[8]
    local controlsLen = redis.call('LLEN', controls)
    $versionCheck
    if controlsLen == 0 and redis.call('ZSCORE', watchdog, member) then
      return {'NOT_ACQUIRED', '', ''}
    end
    revokeSealed()
    local deadline = now + tonumber(leaseTtl)
    redis.call('SET', turn, raw, 'PX', leaseTtl)
    redis.call('HSET', states, member, raw)
    redis.call('DEL', queued)
    redis.call('ZADD', watchdog, deadline, member)
    redis.call('PUBLISH', turnEvents, 'changed')
    publishSharedWakeup()
    return {'ACQUIRED', 'PARKED_STOP', string.format('%.0f', deadline)}
    """,
        managedVersionGuard = managedVersionGuard,
    )
}

internal val LUA_ACQUIRE_PARKED_STOP_LEASE = acquireParkedStopLeaseScript(managedVersionGuard = false)
internal val LUA_ACQUIRE_PARKED_STOP_LEASE_MANAGED = acquireParkedStopLeaseScript(managedVersionGuard = true)

internal val LUA_HEARTBEAT_TURN = turnScript("""
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(watchdog, 'zset', 'watchdog')
    local state = ownedTurn(ARGV[7])
    if not state then return 0 end
    validateCompanionForState(state, redis.call('HGET', phaseSeq, member), turn)
    local deadline = now + tonumber(leaseTtl)
    redis.call('PEXPIRE', turn, leaseTtl)
    redis.call('ZADD', watchdog, deadline, member)
    return deadline
""")

internal val LUA_GET_TURN = turnScript("return {liveTurn()}")

internal const val ACTIVE_AGENTS_OVERFLOW_MARKER = "overflow"

internal val LUA_LIST_ACTIVE_AGENTS = RedisLuaScript("""
    $CLOCK
    local now = nowMs(ARGV[1])
    local function hasTurn(member)
      return redis.call('EXISTS', ARGV[2] .. ':{' .. member .. '}:turn') == 1
    end
    local result = {}
    if #ARGV == 2 or #ARGV == 3 then
      local minScore = '(' .. string.format('%.0f', now)
      local live
      if #ARGV == 3 then
        local limit = tonumber(ARGV[3])
        live = redis.call('ZRANGEBYSCORE', KEYS[1], minScore, '+inf', 'LIMIT', 0, limit + 1)
        if #live > limit then return {'$ACTIVE_AGENTS_OVERFLOW_MARKER'} end
      else
        live = redis.call('ZRANGEBYSCORE', KEYS[1], minScore, '+inf')
      end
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
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(sealedStream, 'hash', 'sealed_stream')
    local expectedRaw, nextRaw = ARGV[7], ARGV[8]
    local publicChangedArg, confirmIssuedArg = ARGV[9], ARGV[10]
    if (publicChangedArg ~= '0' and publicChangedArg ~= '1')
        or (confirmIssuedArg ~= '0' and confirmIssuedArg ~= '1') then
      companionArgError('LUA_TRANSITION_TURN requires publicChanged and confirmIssued flags (0 or 1)')
    end
    local publicChanged = publicChangedArg == '1'
    local confirmIssued = confirmIssuedArg == '1'
    local current = liveTurn()
    if not current or current ~= expectedRaw then return {'0', '', '0'} end
    local expectedState = decodeLease(current, turn)
    local nextState = decodeLease(nextRaw, turn)
    if current == nextRaw and publicChanged then
      companionArgError('publicChanged=1 is invalid when expectedRaw equals nextRaw')
    end
    if isParkedStopLease(expectedState.leaseId) or isParkedStopLease(nextState.leaseId) then
      companionArgError('LUA_TRANSITION_TURN does not accept parked-stop leases')
    end
    if expectedState.phase.type ~= 'cancelling' and nextState.leaseId ~= expectedState.leaseId then
      companionArgError('leaseId cannot change in LUA_TRANSITION_TURN outside cancelling')
    end
    if expectedState.phase.type == 'cancelling' then
      if nextState.phase.type ~= 'cancelling' then
        companionArgError('cancelling phase cannot transition back to non-cancelling')
      end
      if confirmIssued then
        companionArgError('cancelling issuance confirmation must use LUA_CONFIRM_TURN_ISSUED')
      end
    end
    local rawCompanion = redis.call('HGET', phaseSeq, member)
    local compKind, compClock, compSeq = validateCompanionForState(expectedState, rawCompanion, turn)
    local expectedClock = extractBoundTurnClock(expectedState)
    local nextClock = extractBoundTurnClock(nextState)
    if nextClock == false then
      companionCorrupt('TurnClockMismatch', turn, 'next turnClock is non-canonical, zero, or non-string')
    end
    if expectedClock then
      if not nextClock then
        companionCorrupt('TurnClockMismatch', turn, 'bound turnClock cannot revert to unbound')
      end
      local cmp = compareDecimal(nextClock, expectedClock)
      if cmp < 0 then
        companionCorrupt('VersionRegression', turn, 'next turnClock=' .. nextClock .. ' regressed behind ' .. expectedClock)
      elseif cmp > 0 then
        companionCorrupt('TurnClockMismatch', turn, 'cannot advance turnClock inside the same lease')
      end
    end
    local nextCompanion = nil
    local updateCompanion = false
    local finalCompanion = rawCompanion or ''
    if not expectedClock then
      if not nextClock then
        if confirmIssued then
          companionArgError('cannot confirm issuance on an unbound turn')
        end
      else
        if confirmIssued then
          companionArgError('first turnClock reservation must write provisional p:<k> before confirming')
        end
        nextCompanion = 'p:' .. nextClock
        updateCompanion = true
        finalCompanion = nextCompanion
      end
    elseif compKind == 'p' then
      if confirmIssued then
        nextCompanion = 'i:' .. compClock .. ':0'
        updateCompanion = true
        finalCompanion = nextCompanion
      end
    elseif compKind == 'i' then
      if publicChanged then
        if compSeq == '$MAX_ACTIVE_SEQ_DECIMAL' then
          companionExhausted(phaseSeq, compClock)
        end
        nextCompanion = 'i:' .. compClock .. ':' .. incrementDecimalString(compSeq)
        updateCompanion = true
        finalCompanion = nextCompanion
      end
    end
    if current ~= nextRaw then
      if nextState.phase.type == 'compacting'
          or (nextState.phase.type == 'request_llm' and type(nextState.phase.stream) == 'table') then
        revokeSealed()
      end
      saveState(nextRaw, nextCompanion, updateCompanion)
    elseif updateCompanion then
      redis.call('HSET', phaseSeq, member, nextCompanion)
      redis.call('PUBLISH', turnEvents, 'changed')
      publishSharedWakeup()
    end
    return {'1', finalCompanion, updateCompanion and '1' or '0'}
""")

// Standalone companion-Hash confirmation primitive (`p:<k> -> i:<k>:0`) used by `settleInherited`
// and discovery fallback (§3.2). Validates companion integrity, PG issuance proof, and live/cancelling
// eligibility without rewriting raw turn/retained JSON or forcing phase transitions on Cancelling.
internal val LUA_CONFIRM_TURN_ISSUED = RedisLuaScript("""
    $CLOCK
    $COMPARE_CLOCKS
    local turn, watchdog, states, phaseSeq, turnEvents, activeTurnsEvents = unpack(KEYS, 1, 6)
    local now = nowMs(ARGV[1])
    local member, expectedTurnClock, expectedLeaseId, pgTurnOpen, previousConfirmed = unpack(ARGV, 2, 6)
    $LEASE_HELPERS
    $COMPANION_HELPERS

    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    if not isCanonicalPositiveInt64(expectedTurnClock) then
      companionArgError('LUA_CONFIRM_TURN_ISSUED requires a canonical positive expectedTurnClock')
    end
    if pgTurnOpen ~= '0' and pgTurnOpen ~= '1' then
      companionArgError('LUA_CONFIRM_TURN_ISSUED requires pgTurnOpen flag (0 or 1)')
    end
    local prevClock, prevSeq = nil, nil
    if previousConfirmed and previousConfirmed ~= '' then
      prevClock, prevSeq = previousConfirmed:match('^([^:]+):([^:]+)$')
      if not isCanonicalNonNegativeInt64(prevClock, '$FINAL_SEQ_DECIMAL')
          or not isCanonicalNonNegativeInt64(prevSeq, '$FINAL_SEQ_DECIMAL') then
        companionArgError('LUA_CONFIRM_TURN_ISSUED received malformed previousConfirmed version')
      end
    end

    local liveRaw = liveTurn()
    local retainedRaw = redis.call('HGET', states, member)
    local rawCompanion = redis.call('HGET', phaseSeq, member)
    if not liveRaw and not retainedRaw then
      validateCompanionForState(nil, rawCompanion, states)
      return {'ABSENT', '', '', ''}
    end
    local liveState = liveRaw and decodeLease(liveRaw, turn) or nil
    local retainedState = retainedRaw and decodeLease(retainedRaw, states) or nil
    local liveKind, liveClock, liveSeq = nil, nil, nil
    if liveState then
      liveKind, liveClock, liveSeq = validateCompanionForState(liveState, rawCompanion, turn)
    end
    local retKind, retClock, retSeq = nil, nil, nil
    if retainedState then
      retKind, retClock, retSeq = validateCompanionForState(retainedState, rawCompanion, states)
    end
    local target, targetRaw, targetSource, leaseLive, compKind, compClock, compSeq
    if liveState and liveState.phase.type == 'cancelling' then
      target, targetRaw, targetSource, leaseLive = liveState, liveRaw, 'live', true
      compKind, compClock, compSeq = liveKind, liveClock, liveSeq
    elseif retainedState and retainedState.phase.type == 'cancelling' then
      target, targetRaw, targetSource, leaseLive = retainedState, retainedRaw, 'retained', false
      compKind, compClock, compSeq = retKind, retClock, retSeq
    elseif liveState then
      target, targetRaw, targetSource, leaseLive = liveState, liveRaw, 'live', true
      compKind, compClock, compSeq = liveKind, liveClock, liveSeq
    else
      target, targetRaw, targetSource, leaseLive = retainedState, retainedRaw, 'retained', false
      compKind, compClock, compSeq = retKind, retClock, retSeq
    end
    if prevClock and compKind then
      if compKind == 'p' then
        if compareDecimal(compClock, prevClock) <= 0 then
          companionCorrupt('VersionRegression', phaseSeq, 'provisional turnClock=' .. compClock .. ' regressed behind ' .. prevClock)
        end
      else
        local clockCmp = compareDecimal(compClock, prevClock)
        if clockCmp < 0 or (clockCmp == 0 and compareDecimal(compSeq, prevSeq) < 0) then
          companionCorrupt('VersionRegression', phaseSeq, 'issued version regressed behind ' .. previousConfirmed)
        end
      end
    end
    if expectedLeaseId ~= '' and target.leaseId ~= expectedLeaseId then
      return {'REJECTED', 'LEASE_MISMATCH', rawCompanion or '', targetSource}
    end
    if isParkedStopLease(target.leaseId) then
      return {'REJECTED', 'PARKED_STOP', '', targetSource}
    end
    if not compKind then
      return {'REJECTED', 'UNBOUND', '', targetSource}
    end
    if compClock ~= expectedTurnClock then
      return {'REJECTED', 'TURN_CLOCK_MISMATCH', rawCompanion, targetSource}
    end
    local cancelling = target.phase.type == 'cancelling'
    if not cancelling then
      if pgTurnOpen ~= '1' then
        return {'REJECTED', 'TURN_NOT_OPEN', rawCompanion, targetSource}
      end
      if not leaseLive then
        return {'REJECTED', 'LEASE_EXPIRED', rawCompanion, targetSource}
      end
    end
    if compKind == 'i' then
      return {'ALREADY_ISSUED', rawCompanion, targetRaw, targetSource}
    end
    local issued = 'i:' .. expectedTurnClock .. ':0'
    redis.call('HSET', phaseSeq, member, issued)
    redis.call('PUBLISH', turnEvents, 'changed')
    redis.call('PUBLISH', activeTurnsEvents, member)
    return {'CONFIRMED', issued, targetRaw, targetSource}
""".trimIndent())

internal val LUA_SIGNAL_CANCEL = turnScript("""
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(sealedStream, 'hash', 'sealed_stream')
    local raw = liveTurn()
    if not raw then return {'NoActiveLease', ''} end
    local state = decodeLease(raw, turn)
    if isParkedStopLease(state.leaseId) then return {'LeaseChanged', ''} end
    if state.leaseId ~= ARGV[7] then return {'LeaseChanged', ''} end
    local rawCompanion = redis.call('HGET', phaseSeq, member)
    local compKind, compClock, compSeq = validateCompanionForState(state, rawCompanion, turn)
    if state.phase.type == 'cancelling' then return {'AlreadyRequested', rawCompanion or ''} end
    local reason = decodeRecord(ARGV[8], turn)
    local nextCompanion = nil
    local updateCompanion = false
    local finalCompanion = rawCompanion or ''
    if compKind == 'i' then
      if compSeq == '$MAX_ACTIVE_SEQ_DECIMAL' then
        companionExhausted(phaseSeq, compClock)
      end
      nextCompanion = 'i:' .. compClock .. ':' .. incrementDecimalString(compSeq)
      updateCompanion = true
      finalCompanion = nextCompanion
    end
    state.phase = {type = 'cancelling', reason = reason}
    revokeSealed()
    saveState(cjson.encode(state), nextCompanion, updateCompanion)
    return {'Requested', finalCompanion}
""")

private fun releaseTurnScript(
    streamRetentionMs: Long? = null,
    managedVersionGuard: Boolean = false,
): RedisLuaScript {
    val idleVersionCheck = if (managedVersionGuard) {
        """
        local ver = readControlsVersionForRead()
        if not isCanonicalControlsVersion(ARGV[9]) then return 'PENDING_WORK' end
        if compareDecimal(ver or '0', ARGV[9]) ~= 0 then return 'PENDING_WORK' end
        """.trimIndent()
    } else {
        "if (redis.call('GET', version) or '0') ~= ARGV[9] then return 'PENDING_WORK' end"
    }
    return turnScript(
        """
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(controls, 'list', 'controls')
    assertKeyType(version, 'string', 'controls_ver')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(claims, 'hash', 'claims')
    assertKeyType(queued, 'string', 'queued')
    assertKeyType(stream, 'stream', 'wakeup_stream')
    assertKeyType(sealedStream, 'hash', 'sealed_stream')
    local state = ownedTurn(ARGV[7])
    if not state then return 'INVALID_TURN' end
    validateCompanionForState(state, redis.call('HGET', phaseSeq, member), turn)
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
      $idleVersionCheck
      finishSealed(ARGV[10] == '1')
      redis.call('DEL', turn)
      disarm()
      redis.call('PUBLISH', turnEvents, 'changed')
      publishSharedWakeup()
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
    publishSharedWakeup()
    if cancelling then return 'OK_CANCELLING' end
    return 'OK_ACTIVE'
    """,
        streamRetentionMs = streamRetentionMs,
        managedVersionGuard = managedVersionGuard,
    )
}

internal val LUA_RELEASE_TURN = releaseTurnScript()
internal val LUA_RELEASE_TURN_MANAGED = releaseTurnScript(
    streamRetentionMs = RedisTurnWakeups.DEFAULT_STREAM_RETENTION_MS,
    managedVersionGuard = true,
)

private fun enqueueControlScript(
    streamRetentionMs: Long? = null,
    managedVersionGuard: Boolean = false,
    managedColdTicket: Boolean = false,
): RedisLuaScript = turnScript(
    """
    local admissionResult = appendUnseen(ARGV[7], ARGV[8], ARGV[9], ARGV[10], ARGV[11])
    if admissionResult ~= 'Accepted' then return admissionResult end
    -- Never clear unprocessed expired states or active Watchdog claims; only queue work.
    if not liveTurn()
        and redis.call('EXISTS', turn) == 0
        and redis.call('HEXISTS', states, member) == 0
        and redis.call('HEXISTS', claims, member) == 0
        and redis.call('LLEN', controls) > 0 then
      redis.call('ZADD', watchdog, 'NX', now + tonumber(claimTtl), member)
      queueWakeup()
    end
    return 'Accepted'
    """,
    streamRetentionMs = streamRetentionMs,
    managedVersionGuard = managedVersionGuard,
    managedColdTicket = managedColdTicket,
)

internal val LUA_ENQUEUE_CONTROL = enqueueControlScript()
internal val LUA_ENQUEUE_CONTROL_MANAGED = enqueueControlScript(
    streamRetentionMs = RedisTurnWakeups.DEFAULT_STREAM_RETENTION_MS,
    managedVersionGuard = true,
    managedColdTicket = true,
)

internal val LUA_CURRENT_TIME_MS = RedisLuaScript("""
    $CLOCK
    return nowMs(ARGV[1])
""".trimIndent())

internal val LUA_INSPECT_TURN_RECOVERY_STATE = turnScript("""
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(claims, 'hash', 'claims')
    local rawLive = liveTurn()
    local livePresent = rawLive and '1' or '0'
    local live = rawLive or ''
    local liveDeadline = ''
    if rawLive then
      local score = redis.call('ZSCORE', watchdog, member)
      if score then liveDeadline = string.format('%.0f', tonumber(score)) end
    end
    local rawRetained = redis.call('HGET', states, member)
    local retainedPresent = rawRetained and '1' or '0'
    local retained = rawRetained or ''
    local claimed = redis.call('HEXISTS', claims, member) == 1 and '1' or '0'
    local rawCompanion = redis.call('HGET', phaseSeq, member)
    local companionPresent = rawCompanion and '1' or '0'
    local companion = rawCompanion or ''
    local rawTurn = redis.call('GET', turn)
    local rawTurnPresent = rawTurn and '1' or '0'
    local rawTurnVal = rawTurn or ''
    return {live, retained, claimed, companion, liveDeadline, nowText, companionPresent, livePresent, retainedPresent, rawTurnPresent, rawTurnVal}
""")

// Atomic bounded full-set discovery over `watchdog:turn_states` (§3.3): validates Hash type and
// checks `HLEN <= limit` before running `HKEYS`, tripping the observation circuit breaker without
// returning a truncated set when over limit. Read-only; never restricts business Turn admission.
internal val LUA_LIST_RETAINED_TURN_CANDIDATES = RedisLuaScript("""
    $CLOCK
    local states = KEYS[1]
    local now = nowMs(ARGV[1])
    local nowText = ARGV[1] ~= '' and ARGV[1] or string.format('%.0f', now)
    local limit = tonumber(ARGV[2])
    if not limit or limit < 1 or limit > $LiveDiscoveryMaxRetainedCandidates or math.floor(limit) ~= limit then
      error('$COMPANION_ARGUMENT_ERROR: LUA_LIST_RETAINED_TURN_CANDIDATES requires integer limit in 1..$LiveDiscoveryMaxRetainedCandidates')
    end
    local statesType = redis.call('TYPE', states).ok
    if statesType ~= 'none' and statesType ~= 'hash' then
      return {'KEY_TYPE_MISMATCH', nowText, statesType}
    end
    if statesType == 'none' then
      return {'OK', nowText, '0'}
    end
    local count = redis.call('HLEN', states)
    local countText = string.format('%.0f', count)
    if count > limit then
      return {'OVERFLOW', nowText, countText}
    end
    local members = redis.call('HKEYS', states)
    local result = {'OK', nowText, countText}
    for i = 1, #members do
      result[#result + 1] = members[i]
    end
    return result
""".trimIndent())

// Atomic bounded batch inspection (<= 128 candidates) of live turn, lease deadline, retained state,
// active Watchdog claim, raw `watchdog:turn_phase_seq` companion (with explicit presence flags so
// empty-byte values never silently become absent), and Redis server clock in one Lua call (§3.3).
internal val LUA_INSPECT_LIVE_TURN_OBSERVATIONS_BATCH = RedisLuaScript("""
    $CLOCK
    local watchdog, states, claims, phaseSeq = KEYS[1], KEYS[2], KEYS[3], KEYS[4]
    local now = nowMs(ARGV[1])
    local nowText = ARGV[1] ~= '' and ARGV[1] or string.format('%.0f', now)
    local count = #ARGV - 1
    if count < 0 or count > $LiveDiscoveryMaxBatchSize or #KEYS ~= 4 + count then
      error('$COMPANION_ARGUMENT_ERROR: LUA_INSPECT_LIVE_TURN_OBSERVATIONS_BATCH keys/args mismatch or batch exceeds $LiveDiscoveryMaxBatchSize')
    end
    local watchdogType = redis.call('TYPE', watchdog).ok
    local statesType = redis.call('TYPE', states).ok
    local claimsType = redis.call('TYPE', claims).ok
    local phaseSeqType = redis.call('TYPE', phaseSeq).ok
    if (watchdogType ~= 'none' and watchdogType ~= 'zset')
        or (statesType ~= 'none' and statesType ~= 'hash')
        or (claimsType ~= 'none' and claimsType ~= 'hash')
        or (phaseSeqType ~= 'none' and phaseSeqType ~= 'hash') then
      return {'KEY_TYPE_MISMATCH', nowText}
    end
    local result = {'OK', nowText}
    for i = 1, count do
      local turnKey = KEYS[4 + i]
      local member = ARGV[1 + i]
      local turnType = redis.call('TYPE', turnKey).ok
      if turnType ~= 'none' and turnType ~= 'string' then
        result[#result + 1] = '1'
        result[#result + 1] = '0'
        result[#result + 1] = ''
        result[#result + 1] = ''
        result[#result + 1] = '0'
        result[#result + 1] = ''
        result[#result + 1] = '0'
        result[#result + 1] = '0'
        result[#result + 1] = ''
      else
        local rawLive = nil
        local liveDeadline = ''
        if turnType == 'string' then
          local raw = redis.call('GET', turnKey)
          if raw then
            local score = redis.call('ZSCORE', watchdog, member)
            if score and tonumber(score) > now then
              rawLive = raw
              liveDeadline = string.format('%.0f', tonumber(score))
            end
          end
        end
        local livePresent = rawLive and '1' or '0'
        local live = rawLive or ''
        local rawRetained = statesType == 'hash' and redis.call('HGET', states, member) or false
        local retainedPresent = rawRetained and '1' or '0'
        local retained = rawRetained or ''
        local claimed = (claimsType == 'hash' and redis.call('HEXISTS', claims, member) == 1) and '1' or '0'
        local rawCompanion = phaseSeqType == 'hash' and redis.call('HGET', phaseSeq, member) or false
        local companionPresent = rawCompanion and '1' or '0'
        local companion = rawCompanion or ''
        result[#result + 1] = '0'
        result[#result + 1] = livePresent
        result[#result + 1] = live
        result[#result + 1] = liveDeadline
        result[#result + 1] = retainedPresent
        result[#result + 1] = retained
        result[#result + 1] = claimed
        result[#result + 1] = companionPresent
        result[#result + 1] = companion
      end
    end
    return result
""".trimIndent())

private fun ackControlScript(managedVersionGuard: Boolean): RedisLuaScript {
    val versionCheck = if (managedVersionGuard) {
        """
        local ver = requireControlsVersionForMutation(false)
        if ARGV[8] ~= '' then
          if not isCanonicalControlsVersion(ARGV[8]) or compareDecimal(ver, ARGV[8]) ~= 0 then return 0 end
        end
        """.trimIndent()
    } else {
        "if ARGV[8] ~= '' and (redis.call('GET', version) or '0') ~= ARGV[8] then return 0 end"
    }
    val indexGuard = if (managedVersionGuard) {
        "if (index ~= '0' and index:match('^[1-9][0-9]*$') == nil) or redis.call('LINDEX', controls, index) ~= raw then return 0 end"
    } else {
        "if index:sub(1,1) == '-' or redis.call('LINDEX', controls, index) ~= raw then return 0 end"
    }
    return turnScript(
        """
    if not ownedTurn(ARGV[7]) then return -1 end
    $versionCheck
    local index, raw = ARGV[9], ARGV[10]
    if index == '' then
      if redis.call('LREM', controls, 1, raw) == 0 then return 0 end
    else
      $indexGuard
      local marker = 'ack:' .. index
      while redis.call('LPOS', controls, marker) do marker = marker .. ':' end
      redis.call('LSET', controls, index, marker)
      redis.call('LREM', controls, 1, marker)
    end
    controlsChanged()
    return 1
    """,
        managedVersionGuard = managedVersionGuard,
    )
}

internal val LUA_ACK_CONTROL = ackControlScript(managedVersionGuard = false)
internal val LUA_ACK_CONTROL_MANAGED = ackControlScript(managedVersionGuard = true)

internal val LUA_LIST_CONTROLS = turnScript("""
    local result = {redis.call('GET', version) or '0'}
    for _, raw in ipairs(redis.call('LRANGE', controls, 0, -1)) do result[#result + 1] = raw end
    return result
""")

// In managed mode, missing version with non-empty queue or corrupt version fails before returning.
// Missing version with empty queue returns '' so Kotlin can verify physical Agent existence.
internal val LUA_LIST_CONTROLS_MANAGED = turnScript(
    """
    local ver = readControlsVersionForRead()
    local result = {ver or ''}
    for _, raw in ipairs(redis.call('LRANGE', controls, 0, -1)) do result[#result + 1] = raw end
    return result
    """,
    managedVersionGuard = true,
)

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
private fun pruneControlsScript(managedVersionGuard: Boolean): RedisLuaScript {
    val versionCheck = if (managedVersionGuard) {
        """
        local ver = requireControlsVersionForMutation(false)
        if not isCanonicalControlsVersion(ARGV[7]) or compareDecimal(ver, ARGV[7]) ~= 0 then return 0 end
        """.trimIndent()
    } else {
        "if (redis.call('GET', version) or '0') ~= ARGV[7] then return 0 end"
    }
    return turnScript(
        """
    $versionCheck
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
    """,
        managedVersionGuard = managedVersionGuard,
    )
}

internal val LUA_PRUNE_CONTROLS = pruneControlsScript(managedVersionGuard = false)
internal val LUA_PRUNE_CONTROLS_MANAGED = pruneControlsScript(managedVersionGuard = true)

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

// Managed cold-publish fence reusing COLD_TICKET_HELPERS: hot writes stay single-RTT;
// cold first-writes require a fresh ticket, PG physical existence check, and ticket-gated commit.
internal val LUA_PUBLISH_HEAD_MANAGED = RedisLuaScript("""
    $COMPARE_CLOCKS
    $COLD_TICKET_HELPERS
    local function isCanonicalHeadPart(raw)
      if type(raw) ~= 'string' or raw == '' then return false end
      if raw == '0' then return true end
      if raw:match('^[1-9][0-9]*$') == nil then return false end
      return compareDecimal(raw, '$MAX_CONTROLS_VER_DECIMAL') <= 0
    end
    local function isStrictlyNewer(previous, nextClock, nextIndex)
      local clock, index = previous:match('^(.-):(.*)$')
      if not isCanonicalHeadPart(clock) or not isCanonicalHeadPart(index) then
        error('$HEAD_INVALID_ERROR key ' .. KEYS[1] .. ': malformed stored head')
      end
      local order = compareDecimal(nextClock, clock)
      return order > 0 or (order == 0 and compareDecimal(nextIndex, index) > 0)
    end
    local headKey, headChannel, coldTickets = KEYS[1], KEYS[2], KEYS[3]
    local nextClock, nextIndex, coldPhase, ticketId = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
    if not isCanonicalHeadPart(nextClock) or not isCanonicalHeadPart(nextIndex) then
      error('$HEAD_INVALID_ERROR key ' .. headKey .. ': non-canonical head arguments')
    end
    local previous = redis.call('GET', headKey)
    if coldPhase == 'commit' and ticketId ~= '' then
      if previous then
        local newer = isStrictlyNewer(previous, nextClock, nextIndex)
        consumeColdTicket(coldTickets, ticketId)
        if not newer then return '$HEAD_SKIPPED' end
      else
        if not consumeColdTicket(coldTickets, ticketId) then return '$COLD_TICKET_LOST' end
      end
    elseif previous then
      if not isStrictlyNewer(previous, nextClock, nextIndex) then return '$HEAD_SKIPPED' end
    else
      if coldPhase == 'prepare' then
        return issueColdTicket(coldTickets, ticketId)
      end
      error('ERR Invalid cold head publish phase: ' .. tostring(coldPhase))
    end
    redis.call('SET', headKey, nextClock .. ':' .. nextIndex)
    redis.call('PUBLISH', headChannel, 'changed')
    return '$HEAD_PUBLISHED'
""".trimIndent())

internal val LUA_CLAIM_EXPIRED_WATCHDOG = RedisLuaScript("""
    $CLOCK
    $COMPARE_CLOCKS
    $COMPANION_HELPERS
    local watchdog, states, claims = KEYS[1], KEYS[2], KEYS[3]
    local activeTurnsEvents = KEYS[4]
    local phaseSeq = KEYS[5]
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(claims, 'hash', 'claims')
    local wakeMembers = {}
    local now = nowMs(ARGV[1])
    local deadline = now + tonumber(ARGV[2])
    local expired = redis.call('ZRANGEBYSCORE', watchdog, '-inf', now, 'LIMIT', 0, ARGV[3])
    for _, member in ipairs(expired) do
      local base = ARGV[4] .. ':{' .. member .. '}'
      assertKeyType(base .. ':turn', 'string', 'turn')
      assertKeyType(base .. ':sealed_stream', 'hash', 'sealed_stream')
    end
    local result = {string.format('%.0f', deadline)}
    for _, member in ipairs(expired) do
      local base = ARGV[4] .. ':{' .. member .. '}'
      local turnKey = base .. ':turn'
      local previous = redis.call('HGET', states, member)
      if not previous then
        local rawTurn = redis.call('GET', turnKey)
        if rawTurn then
          previous = rawTurn
          redis.call('HSET', states, member, rawTurn)
        end
      end
      local companion = redis.call('HGET', phaseSeq, member)
      local firstEviction = redis.call('HEXISTS', claims, member) == 0
      redis.call('DEL', turnKey)
      redis.call('ZADD', watchdog, deadline, member)
      redis.call('HSET', claims, member, ARGV[5])
      if firstEviction then
        wakeMembers[#wakeMembers + 1] = member
      end
      if previous and firstEviction then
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
      result[#result + 1] = companion or ''
    end
    if activeTurnsEvents and activeTurnsEvents ~= '' then
      if #wakeMembers > 256 then
        redis.call('PUBLISH', activeTurnsEvents, '*')
      elseif #wakeMembers > 0 then
        redis.call('PUBLISH', activeTurnsEvents, table.concat(wakeMembers, ','))
      end
    end
    return result
""".trimIndent())

// Targeted single-agent Watchdog claim matching strict (expectedLeaseId, expectedTurnClock)
// without scanning other members (§3.4–3.5). Prevalidates key types and companion integrity
// before mutating core keys; mirrors LUA_CLAIM_EXPIRED_WATCHDOG eviction and notification rules.
internal val LUA_CLAIM_EXPIRED_WATCHDOG_FOR_AGENT = turnScript(
    """
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(claims, 'hash', 'claims')
    assertKeyType(sealedStream, 'hash', 'sealed_stream')
    local claimId = ARGV[7]
    local expectState = ARGV[8]
    local expectedLeaseId = ARGV[9]
    local expectedClock = ARGV[10]
    if type(claimId) ~= 'string' or claimId == '' then
      companionArgError('LUA_CLAIM_EXPIRED_WATCHDOG_FOR_AGENT requires a non-empty claimId')
    end
    if expectState ~= '0' and expectState ~= '1' then
      companionArgError('LUA_CLAIM_EXPIRED_WATCHDOG_FOR_AGENT requires expectState flag (0 or 1)')
    end
    if expectState == '1' then
      if type(expectedLeaseId) ~= 'string' or expectedLeaseId == '' then
        companionArgError('LUA_CLAIM_EXPIRED_WATCHDOG_FOR_AGENT requires expectedLeaseId when expectState=1')
      end
      if expectedClock ~= '' and not isCanonicalPositiveInt64(expectedClock) then
        companionArgError('LUA_CLAIM_EXPIRED_WATCHDOG_FOR_AGENT requires empty or canonical positive expectedTurnClock')
      end
    elseif expectedLeaseId ~= '' or expectedClock ~= '' then
      companionArgError('LUA_CLAIM_EXPIRED_WATCHDOG_FOR_AGENT forbids expectedLeaseId/expectedTurnClock when expectState=0')
    end

    local score = redis.call('ZSCORE', watchdog, member)
    if not score or tonumber(score) > now then
      return {'0', '', '0', '', ''}
    end

    local rawTurn = redis.call('GET', turn)
    local previous = redis.call('HGET', states, member)
    local rawCompanion = redis.call('HGET', phaseSeq, member)
    local turnState = rawTurn and decodeLease(rawTurn, turn) or nil
    local prevState = previous and decodeLease(previous, states) or nil
    if turnState then
      validateCompanionForState(turnState, rawCompanion, turn)
    end
    if prevState then
      validateCompanionForState(prevState, rawCompanion, states)
    end
    if not turnState and not prevState then
      validateCompanionForState(nil, rawCompanion, states)
    end

    local function matchesExpected(state)
      if state.leaseId ~= expectedLeaseId then return false end
      local actualClock = extractBoundTurnClock(state)
      if expectedClock == '' then
        return actualClock == nil
      end
      return actualClock == expectedClock
    end

    if expectState == '0' then
      if prevState or turnState then
        return {'0', '', '0', '', ''}
      end
    else
      if not prevState or not matchesExpected(prevState) then
        return {'0', '', '0', '', ''}
      end
      if turnState and not matchesExpected(turnState) then
        return {'0', '', '0', '', ''}
      end
    end

    local deadline = now + tonumber(claimTtl)
    local firstEviction = redis.call('HEXISTS', claims, member) == 0
    redis.call('DEL', turn)
    redis.call('ZADD', watchdog, deadline, member)
    redis.call('HSET', claims, member, claimId)
    if previous and firstEviction then
      revokeSealed()
      redis.call('PUBLISH', turnEvents, 'changed')
    end
    if firstEviction then
      publishSharedWakeup()
    end
    return {'1', string.format('%.0f', deadline), previous and '1' or '0', previous or '', rawCompanion or ''}
    """,
)

private fun wakeWatchdogScript(
    streamRetentionMs: Long? = null,
    managedVersionGuard: Boolean = false,
): RedisLuaScript = turnScript(
    """
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(controls, 'list', 'controls')
    assertKeyType(version, 'string', 'controls_ver')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(claims, 'hash', 'claims')
    assertKeyType(queued, 'string', 'queued')
    assertKeyType(stream, 'stream', 'wakeup_stream')
    assertKeyType(admission, 'string', 'admission')
    assertKeyType(coldTickets, 'set', 'cold_tickets')
    if not currentClaim(ARGV[7], ARGV[8]) then return 0 end
    local previousRaw = redis.call('HGET', states, member)
    local prevState = previousRaw and decodeLease(previousRaw, states) or nil
    local stopped = prevState ~= nil and prevState.phase.type == 'cancelling'
    if stopped then
      validateCompanionForState(prevState, redis.call('HGET', phaseSeq, member), states)
    end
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
    local clearedRetained = false
    if not stopped then
      local delState = redis.call('HDEL', states, member)
      local delCompanion = redis.call('HDEL', phaseSeq, member)
      clearedRetained = delState == 1 or delCompanion == 1
    end
    redis.call('HDEL', claims, member)
    redis.call('ZADD', watchdog, now + tonumber(claimTtl), member)
    redis.call('DEL', queued)
    queueWakeup()
    if clearedRetained then
      redis.call('PUBLISH', turnEvents, 'changed')
    end
    publishSharedWakeup()
    return 1
    """,
    streamRetentionMs = streamRetentionMs,
    managedVersionGuard = managedVersionGuard,
)

internal val LUA_WAKE_WATCHDOG = wakeWatchdogScript()
internal val LUA_WAKE_WATCHDOG_MANAGED = wakeWatchdogScript(
    streamRetentionMs = RedisTurnWakeups.DEFAULT_STREAM_RETENTION_MS,
    managedVersionGuard = true,
)

private fun resolveWatchdogScript(managedVersionGuard: Boolean): RedisLuaScript {
    val discardGuard = if (managedVersionGuard) {
        """
        if redis.call('LLEN', controls) > 0 then
          requireControlsVersionForMutation(false)
        else
          readControlsVersionForRead()
        end
        """.trimIndent()
    } else {
        ""
    }
    return turnScript(
        """
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(controls, 'list', 'controls')
    assertKeyType(version, 'string', 'controls_ver')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(claims, 'hash', 'claims')
    assertKeyType(queued, 'string', 'queued')
    if not currentClaim(ARGV[7], ARGV[8]) then return 0 end
    local hadState = redis.call('HEXISTS', states, member) == 1
    local hadCompanion = redis.call('HEXISTS', phaseSeq, member) == 1
    if ARGV[9] == 'discard' then
      $discardGuard
      if redis.call('DEL', controls) == 1 then controlsChanged() end
    elseif wasStopped() or redis.call('LLEN', controls) > 0 then
      return 0
    end
    disarm()
    if hadState or hadCompanion then
      redis.call('PUBLISH', turnEvents, 'changed')
    end
    publishSharedWakeup()
    return 1
    """,
        managedVersionGuard = managedVersionGuard,
    )
}

internal val LUA_RESOLVE_WATCHDOG = resolveWatchdogScript(managedVersionGuard = false)
internal val LUA_RESOLVE_WATCHDOG_MANAGED = resolveWatchdogScript(managedVersionGuard = true)

private fun clearDeletedAgentWorkScript(managedVersionGuard: Boolean): RedisLuaScript {
    val versionGuard = if (managedVersionGuard) {
        """
        if redis.call('LLEN', controls) > 0 then
          requireControlsVersionForMutation(false)
        else
          readControlsVersionForRead()
        end
        """.trimIndent()
    } else {
        ""
    }
    val revokeColdTickets = if (managedVersionGuard) {
        "if coldTickets and coldTickets ~= '' then redis.call('DEL', coldTickets) end"
    } else {
        ""
    }
    return turnScript(
        """
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(controls, 'list', 'controls')
    assertKeyType(version, 'string', 'controls_ver')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(claims, 'hash', 'claims')
    assertKeyType(queued, 'string', 'queued')
    assertKeyType(sealedStream, 'hash', 'sealed_stream')
    assertKeyType(coldTickets, 'set', 'cold_tickets')
    assertKeyType(leaseStart, 'string', 'lease_start')
    $versionGuard
    $revokeColdTickets
    local hadLiveOrRetained = liveTurn() ~= nil
        or redis.call('HEXISTS', states, member) == 1
        or redis.call('HEXISTS', phaseSeq, member) == 1
    local hadClaim = redis.call('HEXISTS', claims, member) == 1
    revokeSealed()
    if leaseStart and leaseStart ~= '' then redis.call('DEL', leaseStart) end
    if redis.call('DEL', controls) == 1 then controlsChanged() end
    redis.call('DEL', turn)
    disarm()
    if hadLiveOrRetained then
      redis.call('PUBLISH', turnEvents, 'changed')
    end
    if hadLiveOrRetained or hadClaim then
      publishSharedWakeup()
    end
    return 1
    """,
        managedVersionGuard = managedVersionGuard,
    )
}

internal val LUA_CLEAR_DELETED_AGENT_WORK = clearDeletedAgentWorkScript(managedVersionGuard = false)
internal val LUA_CLEAR_DELETED_AGENT_WORK_MANAGED = clearDeletedAgentWorkScript(managedVersionGuard = true)

// Atomic single-agent conditional cleanup for stale execution matched strictly by
// (expectedLeaseId, expectedTurnClock) (§3.4–3.5). Never scans other members, never mutates
// :controls/:controls_ver/:admission/:cold_tickets/:lease_start, and refuses Cancelling entries
// unless allowOlderCancelling == '1' with a canonical positive expectedTurnClock.
private fun clearStaleExecutionScript(
    streamRetentionMs: Long? = null,
): RedisLuaScript = turnScript(
    """
    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(controls, 'list', 'controls')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(claims, 'hash', 'claims')
    assertKeyType(queued, 'string', 'queued')
    assertKeyType(stream, 'stream', 'wakeup_stream')
    assertKeyType(sealedStream, 'hash', 'sealed_stream')
    local expectedLeaseId = ARGV[7]
    local expectedClock = ARGV[8]
    local allowOlderCancelling = ARGV[9]
    if type(expectedLeaseId) ~= 'string' or expectedLeaseId == '' then
      companionArgError('LUA_CLEAR_STALE_EXECUTION requires a non-empty expectedLeaseId')
    end
    if expectedClock ~= '' and not isCanonicalPositiveInt64(expectedClock) then
      companionArgError('LUA_CLEAR_STALE_EXECUTION requires empty or canonical positive expectedTurnClock')
    end
    if allowOlderCancelling ~= '0' and allowOlderCancelling ~= '1' then
      companionArgError('LUA_CLEAR_STALE_EXECUTION requires allowOlderCancelling flag (0 or 1)')
    end
    if allowOlderCancelling == '1' and expectedClock == '' then
      companionArgError('LUA_CLEAR_STALE_EXECUTION forbids allowOlderCancelling without positive expectedTurnClock')
    end

    local rawTurn = redis.call('GET', turn)
    local rawRetained = redis.call('HGET', states, member)
    local rawCompanion = redis.call('HGET', phaseSeq, member)
    if not rawTurn and not rawRetained then
      validateCompanionForState(nil, rawCompanion, states)
      return 'NOT_MATCHED'
    end
    local turnState = rawTurn and decodeLease(rawTurn, turn) or nil
    local retainedState = rawRetained and decodeLease(rawRetained, states) or nil
    if turnState then
      validateCompanionForState(turnState, rawCompanion, turn)
    end
    if retainedState then
      validateCompanionForState(retainedState, rawCompanion, states)
    end

    local function matchesExpected(state)
      if state.leaseId ~= expectedLeaseId then return false end
      local actualClock = extractBoundTurnClock(state)
      if expectedClock == '' then
        return actualClock == nil
      end
      return actualClock == expectedClock
    end

    if turnState and not matchesExpected(turnState) then
      return 'NOT_MATCHED'
    end
    if retainedState and not matchesExpected(retainedState) then
      return 'NOT_MATCHED'
    end

    local isCancelling = (turnState ~= nil and turnState.phase.type == 'cancelling')
        or (retainedState ~= nil and retainedState.phase.type == 'cancelling')
    if isCancelling and (allowOlderCancelling ~= '1' or expectedClock == '') then
      return 'PROTECTED_CANCELLING'
    end

    revokeSealed('', expectedLeaseId)
    redis.call('DEL', turn)
    disarm()
    if redis.call('LLEN', controls) > 0 then
      redis.call('ZADD', watchdog, now + tonumber(claimTtl), member)
      queueWakeup()
    end
    redis.call('PUBLISH', turnEvents, 'changed')
    publishSharedWakeup()
    return 'CLEARED'
    """,
    streamRetentionMs = streamRetentionMs,
    managedVersionGuard = false,
)

internal val LUA_CLEAR_STALE_EXECUTION = clearStaleExecutionScript()
internal val LUA_CLEAR_STALE_EXECUTION_MANAGED = clearStaleExecutionScript(
    streamRetentionMs = RedisTurnWakeups.DEFAULT_STREAM_RETENTION_MS,
)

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
    $COMPARE_CLOCKS
    local turn, watchdog, states, turnEvents, streamKey, wakeupChannel, sealedStream, phaseSeq, activeTurnsEvents = unpack(KEYS, 1, 9)
    local now = nowMs(ARGV[1])
    local member, expectedLeaseId, expectedStateRaw, nextStateRaw = ARGV[2], ARGV[3], ARGV[4], ARGV[5]
    local revertClock, turnClock, flowId, mainTrackIndex = ARGV[6], ARGV[7], ARGV[8], ARGV[9]
    local commitIndex, sealedThrough, confirmedOffset, publicChangedArg = ARGV[10], ARGV[11], ARGV[12], ARGV[13]
    $LEASE_HELPERS
    $COMPANION_HELPERS
    $STREAM_MATCH

    requirePhaseSeqKey(phaseSeq)
    assertKeyType(turn, 'string', 'turn')
    assertKeyType(watchdog, 'zset', 'watchdog')
    assertKeyType(states, 'hash', 'states')
    assertKeyType(streamKey, 'stream', 'turn_stream')
    assertKeyType(sealedStream, 'hash', 'sealed_stream')
    if type(activeTurnsEvents) ~= 'string' or activeTurnsEvents == '' then
      companionArgError('LUA_SEAL_TURN_STREAM requires activeTurnsEvents key at KEYS[9]')
    end
    if publicChangedArg ~= '0' and publicChangedArg ~= '1' then
      companionArgError('LUA_SEAL_TURN_STREAM requires publicChanged flag (0 or 1) at ARGV[13]')
    end
    local publicChanged = publicChangedArg == '1'

    local function saveState(raw, nextCompanion, updateCompanion)
      redis.call('SET', turn, raw, 'KEEPTTL')
      redis.call('HSET', states, member, raw)
      if updateCompanion then
        if nextCompanion then
          redis.call('HSET', phaseSeq, member, nextCompanion)
        else
          redis.call('HDEL', phaseSeq, member)
        end
      end
      redis.call('PUBLISH', turnEvents, 'changed')
      redis.call('PUBLISH', activeTurnsEvents, member)
    end

    local expectedTail = '1-' .. confirmedOffset
    local current = liveTurn()
    if current == expectedStateRaw then
      local state = decodeLease(current, turn)
      if state.leaseId ~= expectedLeaseId or state.phase.type == 'cancelling' then return {'FENCED', ''} end
      if not matchesStream(state, flowId) then return {'CHANGED', ''} end
      local nextState = decodeLease(nextStateRaw, turn)
      if nextState.leaseId ~= expectedLeaseId or nextState.phase.type == 'cancelling' then return {'FENCED', ''} end
      local tail = redis.call('XREVRANGE', streamKey, '+', '-', 'COUNT', 1)[1]
      local pttl = redis.call('PTTL', streamKey)
      if not tail or pttl == -2 then return {'MISSING', ''} end
      if tail[1] ~= expectedTail then return {'CONFLICT', ''} end
      local rawCompanion = redis.call('HGET', phaseSeq, member)
      local compKind, compClock, compSeq = validateCompanionForState(state, rawCompanion, turn)
      local nextClock = extractBoundTurnClock(nextState)
      if nextClock == false or (compClock and nextClock ~= compClock) or (not compClock and nextClock) then
        companionCorrupt('TurnClockMismatch', turn, 'sealed stream nextState turnClock disagrees with expected state')
      end
      if compClock and turnClock ~= compClock then
        companionCorrupt('TurnClockMismatch', turn, 'sealed stream turnClock arg disagrees with bound turnClock')
      end
      local nextCompanion = nil
      local updateCompanion = false
      local finalCompanion = rawCompanion or ''
      if compKind == 'i' and publicChanged then
        if compSeq == '$MAX_ACTIVE_SEQ_DECIMAL' then
          companionExhausted(phaseSeq, compClock)
        end
        nextCompanion = 'i:' .. compClock .. ':' .. incrementDecimalString(compSeq)
        updateCompanion = true
        finalCompanion = nextCompanion
      end
      local oldWakeup = redis.call('HGET', sealedStream, 'wakeupChannel')
      saveState(nextStateRaw, nextCompanion, updateCompanion)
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
      return {'SEALED', finalCompanion}
    end

    local f = redis.call('HMGET', sealedStream, 'revertClock', 'turnClock', 'flowId', 'mainTrackIndex', 'commitIndex', 'sealedThrough', 'wakeupChannel', 'leaseId')
    if f[1] and f[1] == revertClock and f[2] == turnClock and f[3] == flowId and f[4] == mainTrackIndex
        and f[5] == commitIndex and f[6] == sealedThrough and f[7] == wakeupChannel then
      local tail = redis.call('XREVRANGE', streamKey, '+', '-', 'COUNT', 1)[1]
      if not tail or redis.call('PTTL', streamKey) == -2 then return {'MISSING', ''} end
      if tail[1] ~= expectedTail then return {'CONFLICT', ''} end
      if not f[8] or f[8] ~= expectedLeaseId then return {'FENCED', ''} end
      local st = ownedTurn(expectedLeaseId)
      if not st or st.phase.type == 'cancelling' then return {'FENCED', ''} end
      local rawCompanion = redis.call('HGET', phaseSeq, member)
      validateCompanionForState(st, rawCompanion, turn)
      redis.call('PUBLISH', wakeupChannel, '')
      return {'ALREADY_SEALED', rawCompanion or ''}
    end
    if not current then return {'FENCED', ''} end
    local state = decodeLease(current, turn)
    if state.leaseId ~= expectedLeaseId or state.phase.type == 'cancelling' then return {'FENCED', ''} end
    return {'CHANGED', ''}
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

private const val CANONICAL_CONTROLS_VER_CHECK = """
    local function isCanonicalControlsVersion(raw)
      if type(raw) ~= 'string' or raw == '' then return false end
      if raw == '0' then return true end
      if raw:match('^[1-9][0-9]*$') == nil then return false end
      return compareDecimal(raw, '$MAX_CONTROLS_VER_DECIMAL') <= 0
    end
"""

// Single-RTT managed-retention candidate inspection (real EXISTS turn, types, raw watermarks).
// Optional KEYS[8] accepts `watchdog:turn_phase_seq` to verify companion Hash key type.
internal val LUA_INSPECT_MANAGED_RETENTION = RedisLuaScript("""
    $COMPARE_CLOCKS
    $CANONICAL_CONTROLS_VER_CHECK
    local turn, controls, version, head, watchdog, states, claims = unpack(KEYS, 1, 7)
    local phaseSeq = KEYS[8]
    local member = ARGV[1]
    local hasTurn = redis.call('EXISTS', turn) == 1 and '1' or '0'
    local hasState = redis.call('HEXISTS', states, member) == 1 and '1' or '0'
    local hasClaim = redis.call('HEXISTS', claims, member) == 1 and '1' or '0'
    local hasWatchdog = redis.call('ZSCORE', watchdog, member) and '1' or '0'
    local controlsType = redis.call('TYPE', controls).ok
    local versionType = redis.call('TYPE', version).ok
    local headType = redis.call('TYPE', head).ok
    local phaseSeqType = (phaseSeq and phaseSeq ~= '') and redis.call('TYPE', phaseSeq).ok or 'none'
    local typeMismatch = (controlsType ~= 'none' and controlsType ~= 'list')
        or (versionType ~= 'none' and versionType ~= 'string')
        or (headType ~= 'none' and headType ~= 'string')
        or (phaseSeqType ~= 'none' and phaseSeqType ~= 'hash')
    if typeMismatch then
      return {'1', hasTurn, hasState, hasClaim, hasWatchdog, '0', '0', '', '0', '0', ''}
    end
    local controlsLen = controlsType == 'list' and redis.call('LLEN', controls) or 0
    local versionPresent = '0'
    local versionVal = ''
    local versionCorrupt = '0'
    if versionType == 'string' then
      local rawVer = redis.call('GET', version)
      if rawVer then
        versionPresent = '1'
        versionVal = rawVer
        if not isCanonicalControlsVersion(rawVer) then versionCorrupt = '1' end
      end
    end
    local headPresent = '0'
    local headVal = ''
    if headType == 'string' then
      local rawHead = redis.call('GET', head)
      if rawHead then
        headPresent = '1'
        headVal = rawHead
      end
    end
    return {'0', hasTurn, hasState, hasClaim, hasWatchdog, string.format('%.0f', controlsLen), versionPresent, versionVal, versionCorrupt, headPresent, headVal}
""".trimIndent())

// Bounded, version-checked slice over :controls (limit clamped to 1..64 by caller and script).
internal val LUA_SLICE_MANAGED_CONTROLS = RedisLuaScript("""
    $COMPARE_CLOCKS
    $CANONICAL_CONTROLS_VER_CHECK
    local controls, version = KEYS[1], KEYS[2]
    local expectedVersion, offsetArg, limitArg = ARGV[1], tonumber(ARGV[2]), tonumber(ARGV[3])
    local controlsType = redis.call('TYPE', controls).ok
    local versionType = redis.call('TYPE', version).ok
    if (controlsType ~= 'none' and controlsType ~= 'list')
        or (versionType ~= 'none' and versionType ~= 'string') then
      return {'TYPE_MISMATCH', '0', '', '0'}
    end
    local totalLen = controlsType == 'list' and redis.call('LLEN', controls) or 0
    local versionPresent = '0'
    local versionVal = ''
    local rawVer = versionType == 'string' and redis.call('GET', version) or nil
    if rawVer then
      versionPresent = '1'
      versionVal = rawVer
      if not isCanonicalControlsVersion(rawVer) then
        return {'VERSION_CORRUPT', '1', rawVer, string.format('%.0f', totalLen)}
      end
    end
    if expectedVersion ~= '' then
      if not rawVer or not isCanonicalControlsVersion(expectedVersion) or compareDecimal(rawVer, expectedVersion) ~= 0 then
        return {'VERSION_CHANGED', versionPresent, versionVal, string.format('%.0f', totalLen)}
      end
    end
    local offset = math.max(0, math.floor(offsetArg or 0))
    local limit = math.min(64, math.max(1, math.floor(limitArg or 64)))
    local result = {'OK', versionPresent, versionVal, string.format('%.0f', totalLen)}
    if controlsType == 'list' and offset < totalLen then
      local stop = offset + limit - 1
      for _, raw in ipairs(redis.call('LRANGE', controls, offset, stop)) do
        result[#result + 1] = raw
      end
    end
    return result
""".trimIndent())

// Atomically schedules an orphaned non-empty queue into Watchdog (ZADD NX now) without
// mutating controls, watermarks, or synthesizing business commands. Optional KEYS[7] accepts
// `watchdog:turn_phase_seq` to verify companion Hash key type and absence before waking.
internal val LUA_WAKE_ORPHANED_CONTROLS = RedisLuaScript("""
    $CLOCK
    $COMPARE_CLOCKS
    $CANONICAL_CONTROLS_VER_CHECK
    local turn, controls, version, watchdog, states, claims = unpack(KEYS, 1, 6)
    local phaseSeq = KEYS[7]
    local now = nowMs(ARGV[1])
    local member, expectedVersion = ARGV[2], ARGV[3]
    local controlsType = redis.call('TYPE', controls).ok
    local versionType = redis.call('TYPE', version).ok
    local phaseSeqType = (phaseSeq and phaseSeq ~= '') and redis.call('TYPE', phaseSeq).ok or 'none'
    if (controlsType ~= 'none' and controlsType ~= 'list')
        or (versionType ~= 'none' and versionType ~= 'string')
        or (phaseSeqType ~= 'none' and phaseSeqType ~= 'hash') then
      return 'TYPE_OR_VERSION_ERROR'
    end
    if expectedVersion == '' or not isCanonicalControlsVersion(expectedVersion) then
      return 'TYPE_OR_VERSION_ERROR'
    end
    local rawVer = versionType == 'string' and redis.call('GET', version) or nil
    if rawVer and not isCanonicalControlsVersion(rawVer) then
      return 'TYPE_OR_VERSION_ERROR'
    end
    if redis.call('EXISTS', turn) ~= 0
        or redis.call('HEXISTS', states, member) ~= 0
        or redis.call('HEXISTS', claims, member) ~= 0
        or (phaseSeqType == 'hash' and redis.call('HEXISTS', phaseSeq, member) ~= 0)
        or redis.call('ZSCORE', watchdog, member) then
      return 'SKIPPED'
    end
    if controlsType ~= 'list' or redis.call('LLEN', controls) == 0 then
      return 'SKIPPED'
    end
    if not rawVer then
      return 'TYPE_OR_VERSION_ERROR'
    end
    if compareDecimal(rawVer, expectedVersion) ~= 0 then
      return 'VERSION_CHANGED'
    end
    local added = redis.call('ZADD', watchdog, 'NX', now, member)
    return added == 1 and 'WOKEN' or 'SKIPPED'
""".trimIndent())

// Atomically verifies real turn/handoff absence, empty queue, valid key types, canonical
// controls_ver (when present), and unchanged raw controls_ver/head values, then revokes
// cold_tickets, retires both watermarks, and publishes existing invalidations without touching
// :admission. Optional KEYS[11] accepts the shared activeTurnsEvents channel so deleting
// controls_ver wakes A52 detail observers while staying compatible with 10-key callers (§4.4),
// and optional KEYS[12] accepts `watchdog:turn_phase_seq` to verify companion type and absence.
internal val LUA_RETIRE_DELETED_WATERMARKS = RedisLuaScript("""
    $COMPARE_CLOCKS
    $CANONICAL_CONTROLS_VER_CHECK
    local turn, controls, version, head, coldTickets, watchdog, states, claims, headChannel, controlEvents = unpack(KEYS, 1, 10)
    local activeTurnsEvents = KEYS[11]
    local phaseSeq = KEYS[12]
    local member, expectedVerPresent, expectedVer, expectedHeadPresent, expectedHead = unpack(ARGV, 1, 5)
    local controlsType = redis.call('TYPE', controls).ok
    local versionType = redis.call('TYPE', version).ok
    local headType = redis.call('TYPE', head).ok
    local coldTicketsType = redis.call('TYPE', coldTickets).ok
    local phaseSeqType = (phaseSeq and phaseSeq ~= '') and redis.call('TYPE', phaseSeq).ok or 'none'
    if (controlsType ~= 'none' and controlsType ~= 'list')
        or (versionType ~= 'none' and versionType ~= 'string')
        or (headType ~= 'none' and headType ~= 'string')
        or (coldTicketsType ~= 'none' and coldTicketsType ~= 'set')
        or (phaseSeqType ~= 'none' and phaseSeqType ~= 'hash') then
      return 'TYPE_OR_VERSION_ERROR'
    end
    if redis.call('EXISTS', turn) ~= 0
        or redis.call('HEXISTS', states, member) ~= 0
        or redis.call('HEXISTS', claims, member) ~= 0
        or (phaseSeqType == 'hash' and redis.call('HEXISTS', phaseSeq, member) ~= 0)
        or redis.call('ZSCORE', watchdog, member) then
      return 'SKIPPED'
    end
    if controlsType == 'list' and redis.call('LLEN', controls) > 0 then
      return 'SKIPPED'
    end
    local rawVer = versionType == 'string' and redis.call('GET', version) or nil
    if rawVer and not isCanonicalControlsVersion(rawVer) then
      return 'TYPE_OR_VERSION_ERROR'
    end
    if expectedVerPresent == '1' then
      if not isCanonicalControlsVersion(expectedVer) then return 'TYPE_OR_VERSION_ERROR' end
      if not rawVer or rawVer ~= expectedVer then return 'VALUE_CHANGED' end
    elseif rawVer then
      return 'VALUE_CHANGED'
    end
    local rawHead = headType == 'string' and redis.call('GET', head) or nil
    if expectedHeadPresent == '1' then
      if not rawHead or rawHead ~= expectedHead then return 'VALUE_CHANGED' end
    elseif rawHead then
      return 'VALUE_CHANGED'
    end
    local revokedTickets = coldTicketsType == 'set' and redis.call('DEL', coldTickets) or 0
    local deletedVer = versionType == 'string' and redis.call('DEL', version) or 0
    local deletedHead = headType == 'string' and redis.call('DEL', head) or 0
    if deletedHead == 1 then
      redis.call('PUBLISH', headChannel, 'changed')
    end
    if deletedVer == 1 then
      redis.call('PUBLISH', controlEvents, 'changed')
      if activeTurnsEvents and activeTurnsEvents ~= '' then
        redis.call('PUBLISH', activeTurnsEvents, member)
      end
    end
    if revokedTickets == 0 and deletedVer == 0 and deletedHead == 0 then
      return 'SKIPPED'
    end
    return 'RETIRED'
""".trimIndent())
