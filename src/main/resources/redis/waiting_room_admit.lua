-- Admit the next people in line, without exceeding the number allowed to shop at once.
-- KEYS[1] = queue (sorted set: ticket -> arrival number)
-- KEYS[2] = active shoppers (sorted set: ticket -> pass expiry, ms)
-- ARGV[1] = max active shoppers, ARGV[2] = max to admit this tick,
-- ARGV[3] = pass lifetime in ms, ARGV[4] = key prefix for this event, e.g. "wr:{42}:"
-- Returns {admitted this tick, active shoppers after}
-- All keys share the {eventId} hash tag, so they live on one Redis Cluster slot.
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

-- Shoppers whose pass expired no longer count against the cap.
redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
local active = redis.call('ZCARD', KEYS[2])
local room = math.min(tonumber(ARGV[2]), tonumber(ARGV[1]) - active)
if room <= 0 then
  return {0, active}
end

local popped = redis.call('ZPOPMIN', KEYS[1], room)
local admitted = 0
for i = 1, #popped, 2 do
  local ticket = popped[i]
  local holder = redis.call('GET', ARGV[4] .. 'ticket:' .. ticket)
  if holder then  -- skip tickets that expired while waiting
    redis.call('SET', ARGV[4] .. 'pass:' .. ticket, holder, 'PX', ARGV[3])
    redis.call('ZADD', KEYS[2], now + tonumber(ARGV[3]), ticket)
    admitted = admitted + 1
  end
end
return {admitted, active + admitted}
