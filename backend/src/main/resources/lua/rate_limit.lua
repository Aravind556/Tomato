-- Takes one token from a caller's bucket (PRD §3.9). token_bucket.lua is prepended (take_token).
-- KEYS[1] rl:{limit}:{subject}   ARGV[1] tokens per second   ARGV[2] burst
-- Returns {allowed (1|0), tokens left, ms until the next token}
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local allowed, remaining, retry_ms = take_token(KEYS[1], tonumber(ARGV[1]), tonumber(ARGV[2]), now)
return { allowed and 1 or 0, remaining, retry_ms }
