-- Acknowledges handled dispatch jobs and deletes them from the stream (step 5), in one round trip, so XLEN is the
-- backlog (unread + pending) rather than history. Redis 7 has no XACKDEL.
-- KEYS[1] dispatch:jobs   ARGV[1] consumer group   ARGV[2..n] entry ids
-- Returns the number of entries acknowledged.
local ids = {}
for i = 2, #ARGV do
  ids[#ids + 1] = ARGV[i]
end
if #ids == 0 then
  return 0
end
local acked = redis.call('XACK', KEYS[1], ARGV[1], unpack(ids))
redis.call('XDEL', KEYS[1], unpack(ids))
return acked
