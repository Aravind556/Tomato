-- Creates the dispatch consumer group (step 5), idempotently. Read from id 0 so jobs added before the group
-- existed (XADD creates the stream) are still delivered. BUSYGROUP (already exists) is success; it is handled here
-- because Lettuce maps any "BUSY..." reply to RedisBusyException, which the circuit breaker counts as an outage.
-- KEYS[1] dispatch:jobs   ARGV[1] group name
-- Returns 1 when created, 0 when it already existed.
local res = redis.pcall('XGROUP', 'CREATE', KEYS[1], ARGV[1], '0', 'MKSTREAM')
if type(res) == 'table' and res.err then
  if string.find(res.err, 'BUSYGROUP', 1, true) then
    return 0
  end
  return redis.error_reply(res.err)
end
return 1
