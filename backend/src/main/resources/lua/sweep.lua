-- Offline sweep, atomically (PRD §3.4): finds riders whose riders:last_seen score is older than the offline
-- window and removes them from riders:last_seen and riders:geo in the same script, so a ping can never be
-- wiped out: a ping is either before the script (fresh score, not selected) or after it (re-added, and
-- riders:came_online gets the id).
-- The swept ids are also removed from riders:came_online: an entry still queued there (its flush delayed for
-- longer than the offline window, e.g. by a DB outage with requeues) must not mark a swept rider online again.
-- A ping after this script SADDs the id again, so nothing live is lost.
--
-- Never-pinged eval riders (D19): seed_riders.lua scores them with a shifted liveness deadline, so this range
-- query needs no special case (and never stalls on them). Their score is therefore NOT a last-seen time: for each
-- swept id the script also reports whether the rider ever pinged (its rider:{id} hash has ts, written only by
-- ping.lua) and its seeded_at (written only by seed_riders.lua), read in the same atomic step. The caller reports
-- seeded_at as the last-seen time of a never-pinged rider.
-- The rider hashes are read by name (ARGV[3] .. id) because their ids are only known inside the script; this
-- is fine on a single Redis (no cluster), which is the deployment (CONTEXT.md §1).
--
-- KEYS[1] riders:last_seen   KEYS[2] riders:geo   KEYS[3] riders:came_online
-- ARGV[1] offline window (ms)   ARGV[2] max riders per call   ARGV[3] rider hash key prefix (rider:{id} minus id)
-- Returns {redis_now_ms, id, score_ms, pinged (1|0), seeded_at_ms or '', id, score_ms, pinged, seeded_at, ...}

local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local cutoff = now - tonumber(ARGV[1])

-- strictly older than now - window
local stale = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', string.format('(%d', cutoff),
    'WITHSCORES', 'LIMIT', 0, tonumber(ARGV[2]))

local out = { now }
local ids = {}
for i = 1, #stale, 2 do
    local id = stale[i]
    -- pcall: a member that is not a rider id (junk) must not fail the sweep with WRONGTYPE on some other key
    local h = redis.pcall('HMGET', ARGV[3] .. id, 'ts', 'seeded_at')
    if type(h) ~= 'table' or h.err then h = { false, false } end
    ids[#ids + 1] = id
    out[#out + 1] = id
    out[#out + 1] = stale[i + 1]
    out[#out + 1] = h[1] and 1 or 0
    out[#out + 1] = h[2] or ''
end
-- Removed in chunks: unpack() pushes every element on the Lua C stack, which fails at about 8000 elements
-- (LUAI_MAXCSTACK). batch-size is capped at 5000 in AppProperties, and the chunking keeps any LIMIT safe.
local CHUNK = 1000
for from = 1, #ids, CHUNK do
    local to = math.min(from + CHUNK - 1, #ids)
    redis.call('ZREM', KEYS[1], unpack(ids, from, to))
    redis.call('ZREM', KEYS[2], unpack(ids, from, to))
    redis.call('SREM', KEYS[3], unpack(ids, from, to))
end
return out
