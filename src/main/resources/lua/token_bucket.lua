-- Token Bucket Rate Limiter
-- KEYS[1]  = bucket key
-- ARGV[1]  = capacity   (max tokens)
-- ARGV[2]  = window_ms  (full refill window in milliseconds)
-- ARGV[3]  = needed     (tokens to consume)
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

-- Refill rate: capacity tokens per window_ms milliseconds
local refill_per_ms = capacity / window_ms

local data   = redis.call('HMGET', key, 'tokens', 'ts')
local tokens = tonumber(data[1])
local ts     = tonumber(data[2])

if tokens == nil then
    tokens = capacity
    ts     = now_ms
end

-- Refill based on elapsed time
local elapsed = math.max(0, now_ms - ts)
tokens = math.min(capacity, tokens + elapsed * refill_per_ms)

local allowed, remaining, retry_after_ms

if tokens >= needed then
    allowed        = 1
    remaining      = math.floor(tokens - needed)
    retry_after_ms = 0
    if dry_run == 0 then
        redis.call('HSET', key, 'tokens', tokens - needed, 'ts', now_ms)
        redis.call('EXPIRE', key, ttl_s)
    end
else
    allowed        = 0
    remaining      = 0
    local deficit  = needed - tokens
    retry_after_ms = math.ceil(deficit / refill_per_ms)
end

return {allowed, remaining, retry_after_ms}
