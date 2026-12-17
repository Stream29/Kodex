package io.github.stream29.kodex.agentturn.redis

private fun acpScript(body: String) = turnScript("""
    local function same(a,b)
      return a and b and a.leaseId == b.leaseId and a.turnClock == b.turnClock and a.promptSeq == b.promptSeq
        and a.invocationId == b.invocationId and a.attachmentGeneration == b.attachmentGeneration and a.epoch == b.epoch
    end
    local function active(p)
      local state = ownedTurn(p.leaseId)
      return state and state.turnClock == p.turnClock and state.promptSeq == p.promptSeq
        and state.phase.type ~= 'cancelling'
    end
    local function readWait(id)
      local raw = redis.call('HGET', waits, id)
      if raw then return decodeRecord(raw, waits) end
    end
    local function saveWait(w)
      redis.call('HSET', waits, w.awaitId, cjson.encode(w))
    end
    local function live(w)
      return w.status == 'live' and compareDecimal(nowText, w.activeUntilMs) <= 0
    end
    local function eachWait(p, visit)
      for _, raw in ipairs(redis.call('HVALS', waits)) do
        local w = decodeRecord(raw, waits)
        if same(w.p,p) then visit(w) end
      end
    end
    local function saveScope(s)
      redis.call('SET', acpScope, cjson.encode(s))
    end
    local function decide(s, status, winner)
      s.status, s.winnerAwaitId = status, winner
      if status ~= 'winner' then s.winnerRaw,s.winnerAwaitId = nil,nil end
      eachWait(s.p, function(w)
        w.status = w.awaitId == winner and 'winner' or 'revoked'
        w.activeUntilMs = nil
        saveWait(w)
      end)
      saveScope(s)
    end
    local function sealedWinner(p)
      for _, raw in ipairs(redis.call('LRANGE', controls, 0, -1)) do
        local c, proof = tryDecodeRoutingControl(raw)
        if same(proof,p) then return c.await_id,c.commandId end
      end
    end
    local rawScope = redis.call('GET', acpScope)
    local s = rawScope and decodeRecord(rawScope, acpScope) or nil
    $body
""")

internal val LUA_OPEN_ACP = acpScript("""
    local function incrementDecimal(text)
      for i = #text,1,-1 do
        local digit = text:byte(i)
        if digit < 57 then return text:sub(1,i-1)..string.char(digit+1)..string.rep('0',#text-i) end
      end
      return '1'..string.rep('0',#text)
    end
    local p = cjson.decode(ARGV[7])
    local state = ownedTurn(p.leaseId)
    if not state or state.turnClock ~= p.turnClock or state.phase.type ~= 'request_llm'
        or (state.promptSeq or '0') ~= ARGV[8] or (redis.call('GET',version) or '0') ~= ARGV[9]
        or (s and s.status ~= 'sealed_empty' and s.status ~= 'sealed_winner') then return 0 end
    local nextSeq = incrementDecimal(ARGV[8])
    if nextSeq ~= p.promptSeq or not positiveId(nextSeq) then return 0 end
    -- Keep the exact Kotlin encoding for subsequent full-state transition CAS, including stream clocks.
    local current = liveTurn()
    if current ~= ARGV[10] and current ~= ARGV[12] then return 0 end
    saveState(ARGV[11])
    saveScope({p=p,status='open'})
    return 1
""")

internal val LUA_ACP_TICKET = acpScript("""
    local action,p,id,v,seq,h,remaining = ARGV[7],cjson.decode(ARGV[8]),ARGV[9],ARGV[10],ARGV[11],ARGV[12],ARGV[13]
    local w = readWait(id)
    local current = s and same(s.p,p)
    local winner = (current and s.status == 'winner' and s.winnerAwaitId == id)
      or ((not current or s.status == 'sealed_winner') and sealedWinner(p) == id)
    if action == 'revoke' then
      if winner then return 'ProtectedWinner' end
      if w then
        if not same(w.p,p)
          or (v ~= '' and compareDecimal(w.attachVersion,v) > 0)
          or (seq ~= '' and compareDecimal(w.attachSeq,seq) > 0) then
          return 'NotMatched'
        end
      elseif current and s.status == 'open' then
        w = {p=p,awaitId=id,attachVersion=v,attachSeq=seq}
      else return 'NotMatched' end
      w.status,w.activeUntilMs = 'revoked',nil
      saveWait(w)
      return 'Revoked'
    end
    if winner then return action == 'arm' and 'RejectedWinner' or 'AlreadyWinner' end
    local exact = w and same(w.p,p) and w.attachVersion == v and w.attachSeq == seq and w.attachHandle == h
    if action == 'pause' then
      if not current then return 'ScopeInactive' end
      if s.status ~= 'open' or (w and w.status == 'revoked') then return 'AlreadySealedOrRevoked' end
      if not w then
        saveWait({p=p,awaitId=id,attachVersion=v,attachSeq=seq,attachHandle=h,status='paused'})
        return 'Paused'
      end
      if not same(w.p,p) then return 'ScopeInactive' end
      if not exact then
        if live(w) or compareDecimal(w.attachVersion,v) > 0 or compareDecimal(w.attachSeq,seq) > 0 then
          return 'Superseded'
        end
        w.attachVersion,w.attachSeq,w.attachHandle = v,seq,h
      end
      w.status,w.activeUntilMs = 'paused',nil
      saveWait(w)
      return 'Paused'
    end
    if not current or not active(p) or (w and not same(w.p,p)) then return 'RejectedScopeInactive' end
    if action == 'arm' and w and w.status == 'revoked' then return 'RejectedRevoked' end
    if s.status ~= 'open' then return 'RejectedScopeInactive' end
    if action == 'heartbeat' then
      if not exact or w.status ~= 'live' then return 'RejectedNotLive' end
    elseif w then
      if exact and w.status == 'live' then return 'AlreadyLiveSameTicket' end
      if compareDecimal(seq,w.attachSeq) <= 0 or compareDecimal(v,w.attachVersion) < 0 then return 'RejectedStaleTicket' end
    end
    local function addMs(a,b)
      local out,carry = '',0
      for i=1,math.max(#a,#b) do
        local sum = carry + (a:byte(-i) or 48) + (b:byte(-i) or 48) - 96
        out = string.char(48 + sum%10)..out
        carry = math.floor(sum/10)
      end
      if carry > 0 then out = '1'..out end
      if compareDecimal(out,'9223372036854775807') > 0 then return '9223372036854775807' end
      return out
    end
    local notify = not w or not live(w) or action == 'arm'
    saveWait({p=p,awaitId=id,attachVersion=v,attachSeq=seq,attachHandle=h,status='live',activeUntilMs=addMs(nowText,remaining)})
    if notify then redis.call('PUBLISH', controlEvents, 'live') end
    return action == 'arm' and 'Armed' or 'Renewed'
""")

internal val LUA_ENQUEUE_ACP = acpScript("""
    return appendUnseen(ARGV[7], ARGV[8], ARGV[9], false, function(c)
      if not s or s.status ~= 'open' or not matchesPrompt(c,s.p) or not active(s.p) then return 'RevokedOrScopeClosed' end
      local w = readWait(c.await_id)
      if not w then return 'Unarmed' end
      if not same(w.p,s.p) or w.status == 'revoked' or w.status == 'winner' then return 'RevokedOrScopeClosed' end
      if not live(w) then return 'PausedOrActiveExpired' end
    end)
""")

internal val LUA_INSPECT_ACP = acpScript("""
    local p = cjson.decode(ARGV[7])
    local ids = {}
    local current = s and same(s.p,p)
    if current and s.status == 'open' then
      eachWait(p,function(w) if live(w) then ids[#ids+1] = w.awaitId end end)
    end
    local id,command
    if current and s.status == 'winner' then
      local c = decodeRoutingControl(s.winnerRaw)
      id,command = c.await_id,c.commandId
    elseif not current or s.status == 'sealed_winner' then
      id,command = sealedWinner(p)
    end
    local result = {redis.call('GET',version) or '0',current and s.status or '',id or '',command or '',tostring(#ids)}
    for _,id in ipairs(ids) do result[#result+1] = id end
    for _,raw in ipairs(redis.call('LRANGE',controls,0,-1)) do result[#result+1] = raw end
    return result
""")

internal val LUA_CLAIM_ACP = acpScript("""
    local p,id = cjson.decode(ARGV[7]),ARGV[8]
    if not s or not same(s.p,p) or not active(p) then return 'inactive' end
    if s.status == 'winner' and s.winnerAwaitId == id then return 'AlreadyWinner' end
    if s.status ~= 'open' then return 'closed' end
    local raw = ARGV[11]
    if (redis.call('GET',version) or '0') ~= ARGV[9] or ARGV[10]:sub(1,1) == '-'
        or redis.call('LINDEX',controls,ARGV[10]) ~= raw then return 'changed' end
    local c,proof = tryDecodeRoutingControl(raw)
    if proof or not matchesPrompt(c,p) or c.commandId ~= ARGV[12] or c.await_id ~= id then return 'mismatch' end
    local w = readWait(id)
    if not w or not same(w.p,p) or not live(w) then return 'not_live' end
    for i=13,#ARGV do
      local preceding = readWait(ARGV[i])
      if preceding and same(preceding.p,p) and live(preceding) then return 'preceding_wait_became_live' end
    end
    s.winnerRaw = raw
    decide(s,'winner',id)
    return 'Won'
""")

internal val LUA_CHECK_ACP = acpScript("""
    local p = cjson.decode(ARGV[7])
    return s and same(s.p,p) and s.status == 'winner' and s.winnerAwaitId == ARGV[8] and active(p) and 1 or 0
""")

internal val LUA_ARBITRATE_ACP = acpScript("""
    local mode = ARGV[7]
    local p = ARGV[8] ~= '' and cjson.decode(ARGV[8]) or (s and s.p)
    if not p then return {'empty',''} end
    local current = s and same(s.p,p)
    local winner = sealedWinner(p)
    local valid = current and (s.status == 'open' or s.status == 'winner') and active(p)
    if not winner and mode == 'recover' and valid then return {'active'} end
    local wrapIndex,wrapped
    if not winner and mode == 'winner' then
      local id = ARGV[9]
      local w = readWait(id)
      if not valid or s.status ~= 'winner' or s.winnerAwaitId ~= id or not w or not same(w.p,p)
          or w.status ~= 'winner' then return {'rejected','inactive'} end
      for i,elemRaw in ipairs(redis.call('LRANGE',controls,0,-1)) do
        if elemRaw == s.winnerRaw then
          local c,proof = tryDecodeRoutingControl(elemRaw)
          if not proof and matchesPrompt(c,p) and c.await_id == id and c.commandId == ARGV[10] then
            winner,wrapIndex = id,i-1
            wrapped = '{"type":"sealed_winner","p":'..cjson.encode(p)..',"raw":'..cjson.encode(elemRaw)..'}'
            break
          end
        end
      end
      if not winner then return {'rejected','missing_control'} end
    end
    local result = {winner and 'winner' or 'empty',winner or '',cjson.encode(p)}
    local seen = {}
    local function loser(id)
      if id ~= winner and not seen[id] then result[#result+1],seen[id] = id,true end
    end
    eachWait(p,function(w) loser(w.awaitId) end)
    for i=11,#ARGV do
      local w = readWait(ARGV[i])
      if not w or same(w.p,p) then loser(ARGV[i]) end
    end
    if wrapIndex then
      redis.call('LSET',controls,wrapIndex,wrapped)
      controlsChanged()
    end
    if current then decide(s,winner and 'sealed_winner' or 'sealed_empty',winner) end
    return result
""")

// Pairs arrive in descending index order, so removing a later item never shifts an earlier one.
internal val LUA_ACK_CONTROL = acpScript("""
    if not ownedTurn(ARGV[7]) then return -1 end
    if ARGV[8] ~= '' and (redis.call('GET',version) or '0') ~= ARGV[8] then return 0 end
    for i=9,#ARGV,2 do
      local index,raw = ARGV[i],ARGV[i+1]
      if index ~= '' and (index:sub(1,1) == '-' or redis.call('LINDEX',controls,index) ~= raw) then return 0 end
    end
    local removed = 0
    for i=9,#ARGV,2 do
      local index,raw = ARGV[i],ARGV[i+1]
      if index == '' then
        if redis.call('LREM',controls,1,raw) == 0 then return 0 end
      elseif index == '0' then
        redis.call('LPOP',controls)
      else
        local marker = 'ack:'..redis.sha1hex(raw)..':'..index
        while redis.call('LPOS',controls,marker) do marker = marker..':' end
        redis.call('LSET',controls,index,marker)
        redis.call('LREM',controls,1,marker)
      end
      local c,proof = tryDecodeRoutingControl(raw)
      if c and c.type == 'acp_await_event' then
        redis.call('HDEL',waits,c.await_id)
        if proof and s and same(s.p,proof) then
          saveScope({p=proof,status='sealed_empty'})
        end
      end
      controlsChanged()
      removed = removed + 1
    end
    return removed
""")

internal val LUA_CLEAN_ACP = acpScript("""
    local targets = {}
    for i=7,#ARGV,2 do
      local id = ARGV[i]
      local p = cjson.decode(ARGV[i+1])
      local w = readWait(id)
      if not w or same(w.p,p) then
        targets[id] = p
        if w and (w.status ~= 'revoked' or not s or not same(s.p,p) or s.status ~= 'open') then
          redis.call('HDEL',waits,id)
        end
      end
    end
    local keep,removed = {},0
    for _,raw in ipairs(redis.call('LRANGE',controls,0,-1)) do
      local c,proof = tryDecodeRoutingControl(raw)
      local target = c and c.type == 'acp_await_event' and targets[c.await_id]
      if target and not proof and matchesPrompt(c,target) then removed = removed + 1
      else keep[#keep+1] = raw end
    end
    if removed > 0 then
      redis.call('DEL',controls)
      for _,raw in ipairs(keep) do redis.call('RPUSH',controls,raw) end
      controlsChanged()
    end
    return removed
""")
