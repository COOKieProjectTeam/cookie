-- Persistent initialization marker is installed by the operator after an idle window.
-- KEYS: marker, rolling window, concurrent calls, cooldown, single flight, failure count.
if redis.call('GET',KEYS[1]) ~= 'v1' then return -2 end
local clock = redis.call('TIME')
local now = clock[1]*1000 + math.floor(clock[2]/1000)
local action,owner,delay,limit,jitter = unpack(ARGV)
if action == 'reserve' then
  if redis.call('EXISTS',KEYS[5]) == 1 then return -1 end
  local pause = redis.call('PTTL',KEYS[4])
  if pause > 0 then
    if redis.call('GET',KEYS[4]) == 'limited' then return math.ceil(pause/1000) end
    return -2
  end
  redis.call('ZREMRANGEBYSCORE',KEYS[2],'-inf',now-60000)
  redis.call('ZREMRANGEBYSCORE',KEYS[3],'-inf',now)
  if redis.call('ZCARD',KEYS[2]) >= tonumber(limit) then
    local oldest = redis.call('ZRANGE',KEYS[2],0,0,'WITHSCORES')
    return math.max(1,math.ceil((oldest[2]+60000-now)/1000))
  end
  local slots = redis.call('EXISTS',KEYS[6]) == 1 and 1 or 2
  if redis.call('ZCARD',KEYS[3]) >= slots then return 1 end
  redis.call('ZADD',KEYS[2],now,owner)
  redis.call('ZADD',KEYS[3],now+9000,owner)
  redis.call('SET',KEYS[5],owner,'PX',9000)
  return 0
end
redis.call('ZREM',KEYS[3],owner)
if redis.call('GET',KEYS[5]) == owner then redis.call('DEL',KEYS[5]) end
if action == 'success' then
  if redis.call('EXISTS',KEYS[4]) == 0 then redis.call('DEL',KEYS[6]) end
  return 0
end
local failures = redis.call('INCR',KEYS[6])
local wait = math.max(tonumber(delay)*1000,math.min(60000,tonumber(jitter)*2^math.min(failures-1,5)))
if wait > redis.call('PTTL',KEYS[4]) then redis.call('SET',KEYS[4],action,'PX',wait) end
return wait
