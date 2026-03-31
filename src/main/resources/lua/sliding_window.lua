-- Sliding Window Rate Limiter (two-window weighted approximation)
-- KEYS[1]  = current window counter key
-- KEYS[2]  = previous window counter key
-- ARGV[1]  = limit          (max requests in window)
-- ARGV[2]  = needed         (tokens to consume)
-- ARGV[3]  = window_s       (window duration in seconds)
-- ARGV[4]  = elapsed_ms     (milliseconds elapsed inside the current window)
-- ARGV[5]  = dry_run        (1 = evaluate without consuming, 0 = normal)
--
-- estimate = prev * (1 - elapsed_fraction) + current
-- Returns: {allowed (0|1), remaining (long), retry_after_ms (long)}

local limit      = tonumber(ARGV[1])
local needed     = tonumber(ARGV[2])
local window_s   = tonumber(ARGV[3])
local elapsed_ms = tonumber(ARGV[4])
local dry_run    = tonumber(ARGV[5])

local window_ms  = window_s * 1000.0
local fraction   = elapsed_ms / window_ms

local prev_count = tonumber(redis.call('GET', KEYS[2])) or 0
local curr_count = tonumber(redis.call('GET', KEYS[1])) or 0

local estimate   = prev_count * (1.0 - fraction) + curr_count

if estimate + needed <= limit then
    local remaining = math.max(0, math.floor(limit - estimate - needed))
    if dry_run == 0 then
        local new_count = tonumber(redis.call('INCRBY', KEYS[1], needed))
        if new_count == needed then
            redis.call('EXPIRE', KEYS[1], window_s * 2)
        end
    end
    return {1, remaining, 0}
else
    local ttl = redis.call('TTL', KEYS[1])
    if ttl < 0 then ttl = window_s end
    return {0, 0, ttl * 1000}
end
