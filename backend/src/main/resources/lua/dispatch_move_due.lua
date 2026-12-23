-- Moves due retries from dispatch:delayed to the dispatch:jobs stream (step 5), atomically: a retry is never lost
-- between ZREM and XADD and never moved twice (two pollers serialize on the script). Each moved order also gets its
-- "recently enqueued" marker (see dispatch_enqueue.lua), so the reconciler does not add a duplicate meanwhile. Also
-- samples the queue sizes shown by GET /api/admin/metrics, so that endpoint never has to call Redis itself.
-- KEYS[1] dispatch:delayed   KEYS[2] dispatch:jobs
-- ARGV[1] max retries to move   ARGV[2] approximate MAXLEN of the stream   ARGV[3] consumer group
-- ARGV[4] job field "order id"   ARGV[5] job field "reason"   ARGV[6] reason value for a retry
-- ARGV[7] marker key prefix (RedisKeys.DISPATCH_ENQUEUED_PREFIX; the ids are only known here)   ARGV[8] marker TTL ms
-- Returns {moved, stream length, pending entries of the group, delayed retries left}.
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local due = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', now, 'LIMIT', 0, tonumber(ARGV[1]))
for _, id in ipairs(due) do
  redis.call('ZREM', KEYS[1], id)
  redis.call('XADD', KEYS[2], 'MAXLEN', '~', ARGV[2], '*', ARGV[4], id, ARGV[5], ARGV[6])
  redis.call('SET', ARGV[7] .. id, '1', 'PX', ARGV[8])
end
local pending = 0
local summary = redis.pcall('XPENDING', KEYS[2], ARGV[3])
if type(summary) == 'table' and not summary.err and summary[1] then
  pending = tonumber(summary[1]) or 0
end
return {#due, redis.call('XLEN', KEYS[2]), pending, redis.call('ZCARD', KEYS[1])}
