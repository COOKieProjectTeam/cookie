-- One persistent, pre-provisioned key per egress group. Losing it fails closed.
-- A single SET commits the entire transition, even under noeviction pressure.
local raw = redis.call('GET',KEYS[1])
if not raw then return -2 end
local all = raw == 'v1' and {version=1} or cjson.decode(raw)
if all.version ~= 1 then return -2 end
local action,owner,delay,limit,jitter,source,flight = unpack(ARGV)
local state = all[source] or {calls={},pause=0,failures=0}
local clock = redis.call('TIME')
local now = clock[1]*1000 + math.floor(clock[2]/1000)
if now < (all.last or 0) then return -2 end
local calls,slots,busy = {},0,false
for _,call in ipairs(state.calls) do
  if call.time > now - 60000 then
    if call.owner == owner then call.lease = 0 end
    if call.lease > now then
      slots = slots + 1
      if call.flight == flight then busy = true end
    end
    table.insert(calls,call)
  end
end
local result = 0
if action == 'reserve' then
  if busy then return -1 end
  if state.pause > now then
    return state.limited and math.ceil((state.pause-now)/1000) or -2
  end
  if #calls >= tonumber(limit) then return math.ceil((calls[1].time+60000-now)/1000) end
  if slots >= (state.failures > 0 and 1 or 2) then return 1 end
  table.insert(calls,{time=now,owner=owner,lease=now+9000,flight=flight})
elseif action == 'success' then
  if state.pause <= now then state.failures = 0 end
else
  state.failures = state.failures + 1
  result = math.max(tonumber(delay)*1000,math.min(60000,tonumber(jitter)*2^math.min(state.failures-1,5)))
  if now+result > state.pause then
    state.pause = now+result
    state.limited = action == 'limited'
  end
end
state.calls = calls
all[source] = state
all.last = now
redis.call('SET',KEYS[1],cjson.encode(all))
return result
