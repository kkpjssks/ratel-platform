-- Leaky Bucket Rate Limiter (virtual drain model)
-- KEYS[1]  = bucket key
-- ARGV[1]  = capacity   (max bucket level)
-- ARGV[2]  = window_ms  (time in ms for bucket to fully drain)
-- ARGV[3]  = needed     (tokens to add)
-- ARGV[4]  = now_ms     (current wall-clock time in ms)
-- ARGV[5]  = ttl_s      (Redis key TTL in seconds)
-- ARGV[6]  = dry_run    (1 = evaluate without consuming, 0 = normal)
--
-- Returns: {allowed (0|1), remaining (long), retry_after_ms (long)}

local key       = KEYS[1]
local capacity  = tonumber(ARGV[1])
local window_ms = tonumber(ARGV[2])
local needed    = tonumber(ARGV[3])
local now_ms    = tonumber(ARGV[4])
local ttl_s     = tonumber(ARGV[5])
local dry_run   = tonumber(ARGV[6])

local leak_per_ms = capacity / window_ms

local data    = redis.call('HMGET', key, 'level', 'ts')
local level   = tonumber(data[1]) or 0
local ts      = tonumber(data[2]) or now_ms

-- Drain based on elapsed time
local elapsed = math.max(0, now_ms - ts)
level = math.max(0, level - elapsed * leak_per_ms)

local allowed, remaining, retry_after_ms

if level + needed <= capacity then
    allowed        = 1
    remaining      = math.max(0, math.floor(capacity - level - needed))
    retry_after_ms = 0
    if dry_run == 0 then
        redis.call('HSET', key, 'level', level + needed, 'ts', now_ms)
        redis.call('EXPIRE', key, ttl_s)
    end
else
    allowed        = 0
    remaining      = 0
    local excess   = (level + needed) - capacity
    retry_after_ms = math.ceil(excess / leak_per_ms)
end

return {allowed, remaining, retry_after_ms}
