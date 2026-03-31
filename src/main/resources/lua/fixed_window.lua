-- Fixed Window Rate Limiter
-- KEYS[1]  = window key  (includes window-start epoch in the key — auto-rotates)
-- ARGV[1]  = limit       (max requests in window)
-- ARGV[2]  = needed      (tokens to consume)
-- ARGV[3]  = window_s    (window duration in seconds — used for TTL and retry hint)
-- ARGV[4]  = dry_run     (1 = evaluate without consuming, 0 = normal)
--
-- Returns: {allowed (0|1), remaining (long), retry_after_ms (long)}

local key      = KEYS[1]
local limit    = tonumber(ARGV[1])
local needed   = tonumber(ARGV[2])
local window_s = tonumber(ARGV[3])
local dry_run  = tonumber(ARGV[4])

local current  = tonumber(redis.call('GET', key)) or 0

if current + needed <= limit then
    local remaining = limit - current - needed
    if dry_run == 0 then
        local new_count = tonumber(redis.call('INCRBY', key, needed))
        -- Set TTL on first write (when old count was 0)
        if new_count == needed then
            redis.call('EXPIRE', key, window_s * 2)
        end
    end
    return {1, remaining, 0}
else
    local ttl = redis.call('TTL', key)
    if ttl < 0 then ttl = window_s end
    return {0, 0, ttl * 1000}
end
