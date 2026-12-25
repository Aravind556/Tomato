-- Token bucket shared by rate_limit.lua and ping.lua: RedisScripts prepends this file to both, so a ping is limited
-- inside its own single round trip. The clock is the caller's Redis TIME, so every app instance agrees.
--
-- key    HASH tokens (float), at (epoch ms of the last refill); expires once the bucket would be full again
-- rate   tokens added per second (> 0)     burst  bucket size (>= 1)     now  epoch ms (Redis clock)
-- Returns allowed (boolean), whole tokens left, ms until the next token (0 when allowed)
local function take_token(key, rate, burst, now)
    local bucket = redis.call('HMGET', key, 'tokens', 'at')
    local tokens = tonumber(bucket[1]) or burst
    local at = tonumber(bucket[2]) or now
    if now > at then
        tokens = math.min(burst, tokens + (now - at) * rate / 1000)
        at = now
    end
    local retry_ms = 0
    -- the epsilon absorbs float rounding, so waiting exactly retry_ms is always enough
    local allowed = tokens + 1e-9 >= 1
    if allowed then
        tokens = math.max(0, tokens - 1)
    else
        retry_ms = math.ceil((1 - tokens) * 1000 / rate)
    end
    redis.call('HSET', key, 'tokens', string.format('%.17g', tokens), 'at', string.format('%d', at))
    redis.call('PEXPIRE', key, math.ceil(burst * 1000 / rate) + 1000)
    return allowed, math.floor(tokens + 1e-9), retry_ms
end
