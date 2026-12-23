-- Claims dispatch jobs left pending by a dead or failing consumer (step 5): XAUTOCLAIM entries idle for at least
-- min-idle to this consumer, and reports each entry's delivery count (XPENDING, read after the claim, so it already
-- includes this delivery). The consumer dead-letters an entry delivered more than max-deliveries times (poison job).
-- Flattened so the Java side gets plain strings.
-- KEYS[1] dispatch:jobs
-- ARGV[1] group   ARGV[2] consumer   ARGV[3] min idle ms   ARGV[4] start cursor   ARGV[5] count
-- ARGV[6] job field "order id"   ARGV[7] job field "reason"
-- Returns {next cursor, id1, order_id1, reason1, deliveries1, id2, ...}; a deleted (trimmed) entry has empty order
-- id and reason.
local res = redis.call('XAUTOCLAIM', KEYS[1], ARGV[1], ARGV[2], ARGV[3], ARGV[4], 'COUNT', ARGV[5])
local out = {res[1]}
for _, entry in ipairs(res[2]) do
  if type(entry) == 'table' then
    local orderId, reason = '', ''
    local fields = entry[2]
    if type(fields) == 'table' then
      for i = 1, #fields, 2 do
        if fields[i] == ARGV[6] then
          orderId = fields[i + 1]
        elseif fields[i] == ARGV[7] then
          reason = fields[i + 1]
        end
      end
    end
    local deliveries = 0
    local p = redis.call('XPENDING', KEYS[1], ARGV[1], entry[1], entry[1], 1)
    if p[1] then
      deliveries = tonumber(p[1][4]) or 0
    end
    out[#out + 1] = entry[1]
    out[#out + 1] = orderId
    out[#out + 1] = reason
    out[#out + 1] = tostring(deliveries)
  end
end
return out
