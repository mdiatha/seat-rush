-- Join an event's waiting room. Idempotent per holder: joining twice keeps your place.
-- KEYS[1] = queue (sorted set: ticket -> arrival number)
-- KEYS[2] = arrival counter
-- KEYS[3] = holder -> ticket
-- KEYS[4] = ticket -> holder (for the new ticket)
-- ARGV[1] = new ticket id, ARGV[2] = holder id, ARGV[3] = ticket lifetime in ms
-- Returns {ticket, 1 if newly joined else 0}
local existing = redis.call('GET', KEYS[3])
if existing then
  return {existing, 0}
end
local arrival = redis.call('INCR', KEYS[2])
redis.call('ZADD', KEYS[1], arrival, ARGV[1])
redis.call('SET', KEYS[3], ARGV[1], 'PX', ARGV[3])
redis.call('SET', KEYS[4], ARGV[2], 'PX', ARGV[3])
return {ARGV[1], 1}
