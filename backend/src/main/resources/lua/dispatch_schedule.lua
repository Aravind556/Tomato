-- Schedules a delayed dispatch retry (step 5) on the Redis clock, so every instance agrees on "due".
-- ZADD LT: a retry already due earlier is kept (never pushed back); a new member is added.
-- KEYS[1] dispatch:delayed   ARGV[1] order id   ARGV[2] delay in ms
-- Returns the due time (epoch ms, Redis clock).
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local due = now + tonumber(ARGV[2])
redis.call('ZADD', KEYS[1], 'LT', due, ARGV[1])
return due
