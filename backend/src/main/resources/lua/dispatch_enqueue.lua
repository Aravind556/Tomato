-- Enqueues dispatch jobs (step 5): one XADD per order plus the order's "recently enqueued" marker, in ONE round
-- trip, so a whole expiry batch costs one call and the marker exists exactly when the XADD happened. The reconciler
-- skips an order while its marker lives (it adds at most one job per order per reconcile-min-age).
-- KEYS[1] dispatch:jobs   KEYS[2..n+1] dispatch:enqueued:{order id}, aligned with the order ids below
-- ARGV[1] approximate MAXLEN   ARGV[2] job field "order id"   ARGV[3] job field "reason"   ARGV[4] reason value
-- ARGV[5] marker TTL in ms   ARGV[6..n+5] order ids
-- Returns the number of jobs added.
local n = 0
for i = 2, #KEYS do
  redis.call('XADD', KEYS[1], 'MAXLEN', '~', ARGV[1], '*', ARGV[2], ARGV[i + 4], ARGV[3], ARGV[4])
  redis.call('SET', KEYS[i], '1', 'PX', ARGV[5])
  n = n + 1
end
return n
