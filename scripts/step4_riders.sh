#!/usr/bin/env bash
# Step 4 (rider locations, batched presence D17, Redis circuit breaker D18) walkthrough against a locally running
# app. Self-checking: every call states the HTTP status it expects, key fields are checked with jq, and the script
# exits 1 if anything differs.
#
#   docker compose up -d
#   (cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=local)   # eval hooks on, DB wiped on start
#   scripts/step4_riders.sh              # contract checks only (Redis untouched)
#   scripts/step4_riders.sh --outage     # also pauses the compose Redis for 10 s (CLIENT PAUSE) and checks that
#                                        # pings get 503 SERVICE_UNAVAILABLE + Retry-After in [1, 5], then recover
#
# Needs curl and jq; --outage also needs `docker compose` (service `redis`). Admin login uses ADMIN_EMAIL /
# ADMIN_PASSWORD (defaults: the local profile's admin@tomato.local / admin123; the password is never printed).
# Override BASE if the app is not on http://localhost:8080.
set -euo pipefail
cd "$(dirname "$0")/.."   # docker compose needs the repo root

OUTAGE=0
for arg in "$@"; do
  case "$arg" in
    --outage) OUTAGE=1 ;;
    -h|--help) sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//' >&2; exit 0 ;;
    *) echo "unknown argument: $arg (try --help)" >&2; exit 2 ;;
  esac
done

BASE="${BASE:-http://localhost:8080}"
ADMIN_EMAIL="${ADMIN_EMAIL:-admin@tomato.local}"
ADMIN_PASSWORD="${ADMIN_PASSWORD:-admin123}"
NEAR_LAT=12.9716
NEAR_LNG=77.5946

command -v jq >/dev/null || { echo "jq is required" >&2; exit 2; }
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
: > "$TMP/fails"

say() { printf '\n\033[1m== %s\033[0m\n' "$*" >&2; }
fail() { printf '   \033[31mFAIL: %s\033[0m\n' "$*" >&2; echo "$*" >> "$TMP/fails"; }

# call EXPECTED_STATUS METHOD PATH TOKEN [BODY] [extra curl args...]
# Status and interesting headers go to stderr, the JSON body to stdout. Headers of the last call stay in
# $TMP/headers. Works inside $(...) because failures are recorded in a file, not a variable.
call() {
  local expect="$1" method="$2" path="$3" token="$4" body="${5:-}"
  shift $(( $# < 5 ? $# : 5 ))
  local args=(-sS -o "$TMP/body" -D "$TMP/headers" -w '%{http_code}' -X "$method" "$BASE$path")
  if [[ -n "$body" ]]; then args+=(-H "Content-Type: application/json" --data-raw "$body"); fi
  if [[ -n "$token" ]]; then args+=(-H "Authorization: Bearer $token"); fi
  local code
  if ! code=$(curl "${args[@]}" "$@"); then
    echo "curl failed for $method $path: is the app running at $BASE?" >&2
    exit 2
  fi
  grep -iE '^retry-after:' "$TMP/headers" | tr -d '\r' | sed 's/^/   /' >&2 || true
  if [[ "$code" == "$expect" ]]; then
    printf '   HTTP %s (expected)\n' "$code" >&2
  else
    fail "$method $path: HTTP $code, expected $expect: $(head -c 300 "$TMP/body")"
  fi
  cat "$TMP/body"
}

# check DESCRIPTION JSON JQ_FILTER: the filter must evaluate to true
check() {
  if jq -e "$3" >/dev/null 2>&1 <<<"$2"; then
    printf '   ok: %s\n' "$1" >&2
  else
    fail "$1 (jq: $3)"
  fi
}

ENVELOPE='(.error|keys)==["code","details","message","request_id"]'

say "eval actors: 2 riders (capacity 2), 1 customer near Bengaluru"
ACTORS=$(call 200 POST /api/eval/actors "" \
  "{\"riders\":2,\"restaurants\":0,\"customers\":1,\"near\":{\"lat\":$NEAR_LAT,\"lng\":$NEAR_LNG},\"rider_capacity\":2}")
check "frozen eval shape" "$ACTORS" \
  '(keys==["customers","restaurants","riders"]) and ([.riders[]|keys]|all(.==["capacity","id","token"])) and (.riders|length)==2'
R1_ID=$(jq -r '.riders[0].id' <<<"$ACTORS");  R1=$(jq -r '.riders[0].token' <<<"$ACTORS")
R2_ID=$(jq -r '.riders[1].id' <<<"$ACTORS");  R2=$(jq -r '.riders[1].token' <<<"$ACTORS")
CUST=$(jq -r '.customers[0].token' <<<"$ACTORS")
echo "   rider 1: $R1_ID" >&2
echo "   rider 2: $R2_ID" >&2

say "admin login"
# body from a 0600 file, so the password never appears in a process argument list
( umask 077; jq -cn --arg e "$ADMIN_EMAIL" --arg p "$ADMIN_PASSWORD" '{email:$e, password:$p}' > "$TMP/login.json" )
ADMIN=$(call 200 POST /api/auth/login "" "" -H "Content-Type: application/json" --data-binary @"$TMP/login.json" \
  | jq -r '.token // empty')
[[ -n "$ADMIN" ]] || fail "admin login returned no token (set ADMIN_EMAIL / ADMIN_PASSWORD)"

say "eval riders are live right away: both within 2 km in the GEO index (admin nearby, radius 2100 m)"
R=$(call 200 GET "/api/admin/riders/nearby?lat=$NEAR_LAT&lng=$NEAR_LNG&radius_m=2100&limit=500" "$ADMIN")
check "both eval riders found, each {id, distance_m}" "$R" \
  "([.riders[].id] | index(\"$R1_ID\") != null and index(\"$R2_ID\") != null) and ([.riders[]|keys]|all(.==[\"distance_m\",\"id\"]))"

say "rider 1 pings at the 'near' point with ts = now (expect 202 {\"stored\":true})"
NOW_MS=$(( $(date +%s) * 1000 ))
R=$(call 202 POST "/api/riders/$R1_ID/location" "$R1" \
  "{\"lat\":$NEAR_LAT,\"lng\":$NEAR_LNG,\"heading\":90,\"speed\":5.5,\"ts\":$NOW_MS}")
jq -c . <<<"$R" >&2
check "body is exactly {stored:true}" "$R" '(keys==["stored"]) and .stored==true'

say "an older ts (epoch seconds 1000) is ignored but still a sign of life (expect 202 {\"stored\":false})"
R=$(call 202 POST "/api/riders/$R1_ID/location" "$R1" "{\"lat\":$NEAR_LAT,\"lng\":77.6,\"ts\":1000}")
check "stored:false" "$R" '.stored==false'

say "aliases latitude / longitude / timestamp (ISO) and unknown fields (expect 202 stored:true)"
ISO=$(date -u -d "@$(( NOW_MS / 1000 + 5 ))" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null \
  || date -u -r "$(( NOW_MS / 1000 + 5 ))" +%Y-%m-%dT%H:%M:%SZ)
R=$(call 202 POST "/api/riders/$R1_ID/location" "$R1" \
  "{\"latitude\":$NEAR_LAT,\"longitude\":$NEAR_LNG,\"timestamp\":\"$ISO\",\"accuracy\":5}")
check "stored:true" "$R" '.stored==true'

say "nearest first: rider 1 is now at the search point (expect it first, distance < 5 m)"
# A rider 1 from a run less than ~60 s ago is still live at the same point: a tie at < 5 m may come first.
R=$(call 200 GET "/api/admin/riders/nearby?lat=$NEAR_LAT&lng=$NEAR_LNG&radius_m=3000" "$ADMIN")
check "rider 1 first (ties at the same point allowed), closest first" "$R" \
  "([.riders[].id] | index(\"$R1_ID\")) as \$i | \$i != null and .riders[\$i].distance_m < 5
   and all(.riders[:\$i][]; .distance_m < 5) and ([.riders[].distance_m] == ([.riders[].distance_m]|sort))"

say "ownership: rider 2's token on rider 1's route, a customer token, no token (expect 403, 403, 401)"
R=$(call 403 POST "/api/riders/$R1_ID/location" "$R2" "{\"lat\":$NEAR_LAT,\"lng\":$NEAR_LNG}")
check "403 FORBIDDEN envelope" "$R" ".error.code==\"FORBIDDEN\" and $ENVELOPE"
R=$(call 403 POST "/api/riders/$R1_ID/location" "$CUST" "{\"lat\":$NEAR_LAT,\"lng\":$NEAR_LNG}")
check "403 FORBIDDEN for a customer" "$R" '.error.code=="FORBIDDEN"'
R=$(call 401 POST "/api/riders/$R1_ID/location" "" "{\"lat\":$NEAR_LAT,\"lng\":$NEAR_LNG}")
check "401 UNAUTHENTICATED" "$R" '.error.code=="UNAUTHENTICATED"'

say "validation (expect 400 VALIDATION_FAILED with the field named)"
R=$(call 400 POST "/api/riders/$R1_ID/location" "$R1" '{"lat":91,"lng":0}')
check "lat out of range" "$R" ".error.code==\"VALIDATION_FAILED\" and $ENVELOPE and ([.error.details.fields[].field]|index(\"lat\")!=null)"
R=$(call 400 POST "/api/riders/$R1_ID/location" "$R1" '{"lat":0,"lng":0,"ts":"next tuesday"}')
check "unparseable ts" "$R" '[.error.details.fields[].field]|index("ts")!=null'
R=$(call 400 POST "/api/riders/$R1_ID/location" "$R1" '{"lat":0,"lng":0,"speed":-1}')
check "negative speed" "$R" '[.error.details.fields[].field]|index("speed")!=null'
R=$(call 400 POST "/api/riders/$R1_ID/location" "$R1" '{"lng":0}')
check "missing lat" "$R" '[.error.details.fields[].field]|index("lat")!=null'

say "admin metrics: db_pool, redis_breaker, rider_presence (+ dispatch since step 5)"
R=$(call 200 GET /api/admin/metrics "$ADMIN")
jq -c '{redis_breaker, rider_presence}' <<<"$R" >&2
check "four sections" "$R" 'keys==["db_pool","dispatch","redis_breaker","rider_presence"]'
check "breaker fields, CLOSED" "$R" \
  '(.redis_breaker|keys)==["calls_shed","consecutive_failures","failures","opens","pings_shed","probes","recovery_grace","state"] and .redis_breaker.state=="CLOSED"'
check "presence counters are integers" "$R" \
  '(.rider_presence|keys)==["came_online_flush_failures","came_online_flushed","came_online_updates","reconcile_fixes","rider_went_offline_events","swept_offline"] and ([.rider_presence[]]|all(type=="number" and .==floor))'
R=$(call 403 GET /api/admin/metrics "$R1")
check "metrics are admin-only" "$R" '.error.code=="FORBIDDEN"'

if [[ "$OUTAGE" == 1 ]]; then
  command -v docker >/dev/null || { echo "--outage needs docker compose" >&2; exit 2; }
  say "OUTAGE: CLIENT PAUSE 10000 ALL on the compose Redis (pings must get 503 + Retry-After 1..5, never 500)"
  docker compose exec -T redis redis-cli CLIENT PAUSE 10000 ALL >/dev/null
  PAUSED_AT=$(date +%s)
  FAST=0
  for i in 1 2 3 4 5 6 7 8 9 10; do
    T=$(curl -sS -o "$TMP/body" -D "$TMP/headers" -w '%{http_code} %{time_total}' -X POST \
      "$BASE/api/riders/$R1_ID/location" -H "Authorization: Bearer $R1" -H "Content-Type: application/json" \
      --data-raw "{\"lat\":$NEAR_LAT,\"lng\":$NEAR_LNG}") || { echo "curl failed: is the app running?" >&2; exit 2; }
    CODE=${T%% *}; SECS=${T#* }
    RA=$(grep -iE '^retry-after:' "$TMP/headers" | tr -d '\r' | awk '{print $2}' || true)
    printf '   ping %2d: HTTP %s in %ss, Retry-After: %s\n' "$i" "$CODE" "$SECS" "${RA:-none}" >&2
    if [[ "$CODE" != 503 ]]; then fail "outage ping $i: HTTP $CODE, expected 503: $(head -c 200 "$TMP/body")"; continue; fi
    if ! [[ "$RA" =~ ^[0-9]+$ ]] || (( RA < 1 || RA > 5 )); then fail "outage ping $i: Retry-After '$RA' not in [1, 5]"; fi
    check "ping $i: SERVICE_UNAVAILABLE envelope, details.retry_after_s == Retry-After" "$(cat "$TMP/body")" \
      ".error.code==\"SERVICE_UNAVAILABLE\" and $ENVELOPE and .error.details.retry_after_s==${RA:-0}"
    if awk -v s="$SECS" 'BEGIN { exit !(s < 0.25) }'; then FAST=$((FAST + 1)); fi
  done
  (( FAST >= 1 )) || fail "no ping was shed fast (< 250 ms): the breaker never opened?"
  printf '   %d of 10 pings shed in < 250 ms (the first ones wait for the 300 ms Redis timeout)\n' "$FAST" >&2

  R=$(call 200 GET /api/admin/metrics "$ADMIN")
  jq -c '.redis_breaker' <<<"$R" >&2
  check "metrics answer during the outage; breaker OPEN/HALF_OPEN with pings shed" "$R" \
    '(.redis_breaker.state=="OPEN" or .redis_breaker.state=="HALF_OPEN") and .redis_breaker.pings_shed >= 1'

  say "recovery: after the pause and the 5 s cool-down a half-open probe closes the breaker (polling up to 40 s)"
  RECOVERED=0
  for _ in $(seq 1 80); do
    CODE=$(curl -sS -o "$TMP/body" -w '%{http_code}' -X POST "$BASE/api/riders/$R1_ID/location" \
      -H "Authorization: Bearer $R1" -H "Content-Type: application/json" \
      --data-raw "{\"lat\":$NEAR_LAT,\"lng\":$NEAR_LNG}") || true
    if [[ "$CODE" == 202 ]]; then RECOVERED=1; break; fi
    sleep 0.5
  done
  if [[ "$RECOVERED" == 1 ]]; then
    printf '   ping accepted again %ss after the pause started\n' "$(( $(date +%s) - PAUSED_AT ))" >&2
  else
    fail "pings did not recover within 40 s"
  fi
  R=$(call 200 GET /api/admin/metrics "$ADMIN")
  check "breaker CLOSED, recovery grace on (no rider marked offline for one offline window)" "$R" \
    '.redis_breaker.state=="CLOSED" and .redis_breaker.recovery_grace==true'
fi

say "look inside (copy-paste; read-only)"
cat >&2 <<EOF
   docker compose exec -T postgres psql -U tomato -d tomato -c "SELECT id, online, last_seen_at, capacity FROM riders WHERE id IN ('$R1_ID','$R2_ID')"
   docker compose exec -T postgres psql -U tomato -d tomato -c "SELECT type, payload FROM order_events WHERE type = 'RIDER_WENT_OFFLINE' ORDER BY at DESC LIMIT 5"
   docker compose exec redis redis-cli HGETALL rider:$R1_ID
   docker compose exec redis redis-cli ZSCORE riders:last_seen $R1_ID
   docker compose exec redis redis-cli GEOPOS riders:geo $R1_ID $R2_ID
   docker compose exec redis redis-cli GEOSEARCH riders:geo FROMLONLAT $NEAR_LNG $NEAR_LAT BYRADIUS 3 km ASC WITHDIST
   docker compose exec redis redis-cli SMEMBERS riders:came_online
   # rider 2 never pings (D19): it stays online ~10 min after the eval seed (HGETALL rider:$R2_ID shows seeded_at
   # and no ts; its riders:last_seen score is the seed time + 540000), then it is swept with never_pinged=true.
   # Rider 1, which pinged, is swept ~60-65 s after its last ping. Within 60 s of app start or of a Redis
   # recovery (--outage) the sweep waits (D18 grace).
EOF

echo >&2
if [[ -s "$TMP/fails" ]]; then
  printf '\033[31m%s check(s) FAILED:\033[0m\n' "$(wc -l < "$TMP/fails" | tr -d ' ')" >&2
  sed 's/^/  - /' "$TMP/fails" >&2
  exit 1
fi
printf '\033[32mAll step 4 checks passed.\033[0m\n' >&2
