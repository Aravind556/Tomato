-- Removes this process' consumer from the dispatch group on a clean stop (step 5 review), but ONLY when it has no
-- pending entries: XGROUP DELCONSUMER drops the consumer's pending entries, which would lose jobs. Atomic, so no
-- entry can be delivered to it between the check and the delete. A consumer that still owns entries stays; its
-- entries are claimed (XAUTOCLAIM) by a live consumer, or by the same stable name after a restart.
-- KEYS[1] dispatch:jobs   ARGV[1] group   ARGV[2] consumer
-- Returns 1 when deleted, 0 when kept (it has pending entries), -1 when the stream or group does not exist.
local p = redis.pcall('XPENDING', KEYS[1], ARGV[1], '-', '+', 1, ARGV[2])
if type(p) == 'table' and p.err then
  return -1
end
if #p > 0 then
  return 0
end
local r = redis.pcall('XGROUP', 'DELCONSUMER', KEYS[1], ARGV[1], ARGV[2])
if type(r) == 'table' and r.err then
  return -1
end
return 1
