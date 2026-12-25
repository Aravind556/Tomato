-- One rider location ping in ONE Redis round trip (PRD §3.4, CONTEXT.md D17). Never touches Postgres.
-- Liveness uses the Redis clock (TIME); the client ts only orders pings.
--
-- KEYS[1] riders:geo          (GEO)
-- KEYS[2] riders:last_seen    (ZSET id -> epoch ms, Redis clock)
-- KEYS[3] rider:{id}          (HASH lat, lng, heading, speed, ts, speed_ewma; seeded_at from the eval seed is
--                              left alone)
-- KEYS[4] rider:{id}:orders   (SET of active order ids)
-- KEYS[5] riders:came_online  (SET, flushed to Postgres in batches)
-- KEYS[6] rl:pings:{id}       (HASH, the rider's token bucket; token_bucket.lua is prepended to this script)
-- ARGV[1]  rider id
-- ARGV[2]  lat            ARGV[3] lng   (validated by the caller)
-- ARGV[4]  heading or ''  ARGV[5] speed m/s or ''
-- ARGV[6]  ts epoch ms or '' (missing -> Redis now)
-- ARGV[7]  EWMA alpha     ARGV[8] min sample m/s   ARGV[9] max sample m/s   ARGV[10] default m/s
-- ARGV[11] max gap (ms) between two pings for a speed derived from their distance
-- ARGV[12] max clock skew (ms): a ts further in the future is replaced by Redis now
-- ARGV[13] TTL (ms) of rider:{id}, refreshed by every ping (an abandoned hash, e.g. of a deleted rider, expires)
-- ARGV[14] Pub/Sub channel prefix for live tracking ('order:'); the channel of an order is prefix .. order_id
-- ARGV[15] suffix of an order's trail key (prefix .. order_id .. suffix, a STREAM)
-- ARGV[16] approximate MAXLEN of a trail   ARGV[17] TTL (ms) of a trail, refreshed by every stored ping
-- ARGV[18] rate limit, tokens per second (0 = not limited)   ARGV[19] burst
--
-- Returns {stored (1|0), redis_now_ms, came_online (1|0), allowed (1|0), tokens left, ms until the next token,
--          order_id, order_id, ...}
-- A ping over the rate limit (allowed = 0) changes nothing but its bucket: the pings that do get through keep the
-- rider live.
-- Rules (mirrored by SpeedModel.java, which the tests compare against):
--  * last_seen is refreshed for EVERY ping, also an out-of-order one: the rider is evidently alive.
--  * the position / hash / GEO change only when ts is newer than the stored ts (ties are ignored).
--  * speed sample = the sent speed, else distance / time since the previous stored ping (if 0 < gap <= max);
--    every sample is clamped to [min, max]; ewma = alpha * sample + (1 - alpha) * ewma (first sample = itself);
--    no sample and no ewma yet -> default.
--  * a rider absent from last_seen before this ping is added to riders:came_online.
--  * every ping (stored or not) refreshes the TTL of rider:{id}.
--  * D19: ts in the hash is the "has pinged" marker. An eval-seeded rider has no ts yet, so its first ping is
--    always stored and writes ts; its ZADD of now also replaces the shifted never-pinged deadline that
--    seed_riders.lua put in riders:last_seen, so from then on the normal offline window applies.

local id = ARGV[1]
local lat = tonumber(ARGV[2])
local lng = tonumber(ARGV[3])

local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

local remaining, retry_ms = 0, 0
local rate = tonumber(ARGV[18])
if rate > 0 then
    local allowed
    allowed, remaining, retry_ms = take_token(KEYS[6], rate, tonumber(ARGV[19]), now)
    if not allowed then
        return { 0, now, 0, 0, remaining, retry_ms }
    end
end

local ts = tonumber(ARGV[6])
if ts == nil or ts > now + tonumber(ARGV[12]) then
    ts = now
end

-- Redis GEO only indexes |lat| <= 85.05112878; the hash keeps the real value.
local function geo_lat(v)
    if v > 85.05112878 then return 85.05112878 end
    if v < -85.05112878 then return -85.05112878 end
    return v
end

local function haversine_m(lat1, lng1, lat2, lng2)
    local rad = math.pi / 180
    local dphi = (lat2 - lat1) * rad
    local dl = (lng2 - lng1) * rad
    local a = math.sin(dphi / 2) ^ 2 + math.cos(lat1 * rad) * math.cos(lat2 * rad) * math.sin(dl / 2) ^ 2
    if a > 1 then a = 1 end
    return 2 * 6371008.8 * math.asin(math.sqrt(a))
end

local prev = redis.call('HMGET', KEYS[3], 'ts', 'lat', 'lng', 'speed_ewma')
local prev_ts = tonumber(prev[1])
local prev_lat = tonumber(prev[2])
local prev_lng = tonumber(prev[3])
local was_live = redis.call('ZSCORE', KEYS[2], id)

redis.call('ZADD', KEYS[2], now, id)
local came_online = 0
if not was_live then
    redis.call('SADD', KEYS[5], id)
    came_online = 1
end

local stored = 0
if prev_ts == nil or ts > prev_ts then
    local sample = tonumber(ARGV[5])
    if sample == nil and prev_ts ~= nil and prev_lat ~= nil and prev_lng ~= nil then
        local gap = ts - prev_ts
        if gap > 0 and gap <= tonumber(ARGV[11]) then
            sample = haversine_m(prev_lat, prev_lng, lat, lng) / (gap / 1000)
        end
    end
    local ewma = tonumber(prev[4])
    if sample ~= nil then
        local lo = tonumber(ARGV[8])
        local hi = tonumber(ARGV[9])
        if sample < lo then sample = lo elseif sample > hi then sample = hi end
        if ewma == nil then
            ewma = sample
        else
            local alpha = tonumber(ARGV[7])
            ewma = alpha * sample + (1 - alpha) * ewma
        end
    elseif ewma == nil then
        ewma = tonumber(ARGV[10])
    end

    redis.call('GEOADD', KEYS[1], lng, geo_lat(lat), id)
    redis.call('HSET', KEYS[3], 'lat', ARGV[2], 'lng', ARGV[3], 'ts', string.format('%d', ts),
        'speed_ewma', string.format('%.17g', ewma))
    if ARGV[4] ~= '' then
        redis.call('HSET', KEYS[3], 'heading', ARGV[4])
    else
        redis.call('HDEL', KEYS[3], 'heading')
    end
    if ARGV[5] ~= '' then
        redis.call('HSET', KEYS[3], 'speed', ARGV[5])
    else
        redis.call('HDEL', KEYS[3], 'speed')
    end
    stored = 1
elseif not was_live and prev_lat ~= nil and prev_lng ~= nil then
    -- Back from offline with an out-of-order ping: keep GEO in step with last_seen, at the newest known position.
    redis.call('GEOADD', KEYS[1], prev_lng, geo_lat(prev_lat), id)
end

redis.call('PEXPIRE', KEYS[3], ARGV[13])

local out = { stored, now, came_online, 1, remaining, retry_ms }
local orders = redis.call('SMEMBERS', KEYS[4])
for i = 1, #orders do
    out[#out + 1] = orders[i]
end

-- ---------------------------------------------------------------- step 6: live tracking fan-out
-- Publish the new position to every active order of the rider and append it to the order's trail, in this same script
-- (one round trip). Only a STORED ping: an out-of-order one must not move the rider backwards on the customer's map.
-- Message fields: TrackingMessage.
if stored == 1 and #orders > 0 then
    local ewma = tonumber(redis.call('HGET', KEYS[3], 'speed_ewma'))
    for i = 1, #orders do
        redis.call('PUBLISH', ARGV[14] .. orders[i], cjson.encode({
            type = 'location',
            order_id = orders[i],
            rider_id = id,
            lat = lat,
            lng = lng,
            heading = tonumber(ARGV[4]), -- nil (absent from the JSON) when the ping had no heading
            speed_mps = ewma,
            ts = ts
        }))
        local trail = ARGV[14] .. orders[i] .. ARGV[15]
        redis.call('XADD', trail, 'MAXLEN', '~', ARGV[16], '*',
            'lat', ARGV[2], 'lng', ARGV[3], 'ts', string.format('%d', ts))
        redis.call('PEXPIRE', trail, ARGV[17])
    end
end

return out
