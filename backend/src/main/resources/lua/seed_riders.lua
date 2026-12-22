-- Seeds new eval riders the way a first ping would (PRD §3.4): GEO position, a riders:last_seen entry, and the
-- rider hash with lat / lng / seeded_at only. No ts is stored, so the rider's first real ping is always
-- accepted whatever clock it carries, and "has pinged" (D19) stays exactly "the hash has ts".
-- Not added to riders:came_online: Postgres already has online = true.
--
-- Never-pinged window (D19): the riders:last_seen score is NOT the seed time but
--   seeded_at + (never-pinged-offline-after - offline window)
-- (computed by the caller), so the unchanged sweep (score < now - offline window) takes the rider out exactly
-- when it has been silent for never-pinged-offline-after since seeding. The ZSET stays ordered by liveness
-- deadline, so never-pinged riders never sit in front of riders that are really due (no sweep starvation).
-- The rider's first ping (ping.lua) overwrites the score with Redis now: from then on the normal window applies.
-- The real seed time is kept in the hash as seeded_at, so the sweep reports it instead of the shifted score.
--
-- KEYS[1] riders:geo   KEYS[2] riders:last_seen   KEYS[2 + i] rider:{id_i}
-- ARGV[1] seeded_at epoch ms (Redis clock; also Postgres riders.last_seen_at)
-- ARGV[2] riders:last_seen score (epoch ms, the shifted liveness deadline above)
-- ARGV[3] TTL (ms) of rider:{id}: at least never-pinged-offline-after + a margin, so the hash outlives the window
-- then for each rider i: id_i, lat_i, lng_i (from ARGV[4])
-- No unpack(): one command per rider, so the chunk size has no Lua stack limit (capped at 5000 anyway).
-- Returns the number of riders seeded.

local seeded_at = ARGV[1]
local score = ARGV[2]
local ttl = ARGV[3]
local n = 0
for i = 3, #KEYS do
    local base = 4 + (i - 3) * 3
    local id, lat, lng = ARGV[base], ARGV[base + 1], ARGV[base + 2]
    local glat = tonumber(lat)
    if glat > 85.05112878 then glat = 85.05112878 elseif glat < -85.05112878 then glat = -85.05112878 end
    redis.call('GEOADD', KEYS[1], lng, glat, id)
    redis.call('ZADD', KEYS[2], score, id)
    redis.call('HSET', KEYS[i], 'lat', lat, 'lng', lng, 'seeded_at', seeded_at)
    redis.call('PEXPIRE', KEYS[i], ttl)
    n = n + 1
end
return n
