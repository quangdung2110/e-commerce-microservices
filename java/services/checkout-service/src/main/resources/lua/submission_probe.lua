-- A proven Order receipt is represented by the presence of order_probe_at.
-- ACQUIRE returns the absolute next probe time, negative if another request already reserved it.
-- It returns 0 after expiry, a terminal transition or for a token with no receipt.
local state = redis.call('HGET', KEYS[1], 'state')
if state ~= 'SUBMITTING' and state ~= 'RETRYABLE' then
  return 0
end
if redis.call('HGET', KEYS[1], 'user_id') ~= ARGV[1] then
  return 0
end
if ARGV[2] == 'REMEMBER' then
  return redis.call('HSETNX', KEYS[1], 'order_probe_at', ARGV[3])
end

local nextAt = tonumber(redis.call('HGET', KEYS[1], 'order_probe_at') or '')
if not nextAt then
  return 0
end
local now = tonumber(ARGV[3])
if now < nextAt then
  return -nextAt
end
local step = tonumber(redis.call('HGET', KEYS[1], 'order_probe_step') or '0')
local interval = math.min(tonumber(ARGV[5]), tonumber(ARGV[4]) * 2 ^ step)
local reservedUntil = now + math.max(interval, tonumber(ARGV[6]))
redis.call('HSET', KEYS[1], 'order_probe_at', string.format('%.0f', reservedUntil),
  'order_probe_step', math.min(step + 1, 3))
return reservedUntil
