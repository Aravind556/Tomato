-- The reconciler's enqueue (step 5, outbox): for each candidate order (READY, no rider, no PENDING offer, quiet in
-- Postgres) decide atomically whether it really lost its job:
--   * a retry is waiting in dispatch:delayed          -> skip ("scheduled")
--   * a job was XADDed less than reconcile-min-age ago -> skip ("recent"; it may still sit unacked in a PEL)
--   * otherwise                                        -> XADD a RECONCILE job and set the marker
-- KEYS[1] dispatch:jobs   KEYS[2] dispatch:delayed   KEYS[3..n+2] dispatch:enqueued:{order id}, aligned with ids
-- ARGV[1] approximate MAXLEN   ARGV[2] job field "order id"   ARGV[3] job field "reason"   ARGV[4] reason value
-- ARGV[5] marker TTL in ms   ARGV[6..n+5] order ids
-- Returns {enqueued, scheduled, recent}.
local enqueued, scheduled, recent = 0, 0, 0
for i = 3, #KEYS do
  local orderId = ARGV[i + 3]
  if redis.call('ZSCORE', KEYS[2], orderId) then
    scheduled = scheduled + 1
  elseif redis.call('EXISTS', KEYS[i]) == 1 then
    recent = recent + 1
  else
    redis.call('XADD', KEYS[1], 'MAXLEN', '~', ARGV[1], '*', ARGV[2], orderId, ARGV[3], ARGV[4])
    redis.call('SET', KEYS[i], '1', 'PX', ARGV[5])
    enqueued = enqueued + 1
  end
end
return {enqueued, scheduled, recent}
