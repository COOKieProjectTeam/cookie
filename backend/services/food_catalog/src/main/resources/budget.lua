-- One persistent, pre-provisioned key per egress group. Losing it fails closed.
-- A single SET commits the entire transition, even under noeviction pressure.
local raw = redis.call('GET',KEYS[1])
if not raw then return -2 end
local all = raw == 'v1' and {version=1} or cjson.decode(raw)
if type(all) ~= 'table' or all.version ~= 1 then return -2 end
if raw ~= 'v1' and all.search == nil and all.product == nil then return -2 end
local action,owner,delay,limit,jitter,source = unpack(ARGV)
local clock = redis.call('TIME')
local now = clock[1]*1000 + math.floor(clock[2]/1000)
if all.last ~= nil and (type(all.last) ~= 'number' or now < all.last) then return -2 end

-- Only a missing endpoint is unused. A malformed record must never grant a fresh quota.
for _, endpoint in ipairs({'search','product'}) do
  local saved = all[endpoint]
  if saved ~= nil then
    if type(saved) ~= 'table' or type(saved.calls) ~= 'table' or #saved.calls == 0
       or type(saved.pause) ~= 'number' or type(saved.failures) ~= 'number'
       or (saved.limited ~= nil and type(saved.limited) ~= 'boolean') then return -2 end
    for _,call in ipairs(saved.calls) do
      if type(call) ~= 'table' or type(call.owner) ~= 'string' or type(call.time) ~= 'number'
         or type(call.lease) ~= 'number' or call.lease < 0 then return -2 end
      if action == 'probe' and call.lease > 0 and call.lease <= now then return -2 end
    end
  end
end
if action == 'probe' then return 1 end
local state = all[source] or {calls={},pause=0,failures=0}
-- A lease only bounds waiting. Expiry cannot prove the absence of Retry-After.
-- Serialize per endpoint until the previous outcome is durably recorded.
local calls,completed = {},false
for _,call in ipairs(state.calls) do
  if call.lease > 0 then
    if action ~= 'reserve' and call.owner == owner then
      -- Count the full minute after completion, including any pre-send cache wait.
      call.time = now
      call.lease = 0
      completed = true
    elseif call.lease <= now then
      return -2
    elseif action == 'reserve' then
      return -1
    end
  end
  if call.time > now - 60000 or call.lease > 0 then table.insert(calls,call) end
end
if action ~= 'reserve' and not completed then return -2 end
local result = 0
local windowWait = #calls >= tonumber(limit) and calls[1].time+60000-now or 0
if action == 'reserve' then
  local wait = math.ceil(math.max(windowWait, state.pause-now)/1000)
  -- Positive: quota delay. Below -2: known failure cooldown, encoded in seconds.
  if state.pause > now and not state.limited then return -2-wait end
  if wait > 0 then return wait end
  table.insert(calls,{time=now,owner=owner,lease=now+9000})
elseif action == 'success' then
  if state.pause <= now then state.failures = 0 end
else
  state.failures = state.failures + 1
  result = math.max(tonumber(delay)*1000,math.min(60000,tonumber(jitter)*2^math.min(state.failures-1,5)))
  if now+result > state.pause then
    state.pause = now+result
    state.limited = action == 'limited'
  end
  result = math.max(windowWait,state.pause-now)
end
state.calls = calls
all[source] = state
all.last = now
redis.call('SET',KEYS[1],cjson.encode(all))
return result
