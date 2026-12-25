#!/usr/bin/env bash
# Step 6 (live tracking: SSE /api/orders/{id}/track, Redis Pub/Sub, ETA) walkthrough against a locally running app.
# Self-checking: every call states the HTTP status it expects, every SSE event is awaited and checked with jq, and the
# script exits 1 if anything differs.
#
#   docker compose up -d
#   (cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=local)   # eval hooks on, DB wiped on start
#   scripts/step6_tracking.sh          # ~10 s: 401 / 403 / 404, snapshot, status, assigned, location, eta,
#                                      # reconnect, stream end on DELIVERED and CANCELLED, 429 above 20 streams
#   scripts/step6_tracking.sh --slow   # + up to 20 s: the heartbeat comment on an idle stream (every 15 s)
#
# Streams are plain `curl -N` processes writing to temp files; all are stopped on exit. Every run uses its own random
# "city" (eval `near`). Payments go through scripts/sign_webhook.sh (secret: $PAYMENT_WEBHOOK_SECRET or the local
# default). Needs curl and jq. Admin login uses ADMIN_EMAIL / ADMIN_PASSWORD (defaults: the local profile's
# admin@tomato.local / admin123; the password is never printed). Override BASE if the app is not on
# http://localhost:8080. Assumes the default tracking settings (max-subscribers-per-order 20, heartbeat 15 s).
set -euo pipefail
cd "$(dirname "$0")/.."

SLOW=0
for arg in "$@"; do
  case "$arg" in
    --slow) SLOW=1 ;;
    -h|--help) sed -n '2,17p' "$0" | sed 's/^# \{0,1\}//' >&2; exit 0 ;;
    *) echo "unknown argument: $arg (try --help)" >&2; exit 2 ;;
  esac
done

BASE="${BASE:-http://localhost:8080}"
ADMIN_EMAIL="${ADMIN_EMAIL:-admin@tomato.local}"
ADMIN_PASSWORD="${ADMIN_PASSWORD:-admin123}"
MAX_STREAMS=20
export BASE

command -v jq >/dev/null || { echo "jq is required" >&2; exit 2; }
[[ -x scripts/sign_webhook.sh ]] || { echo "scripts/sign_webhook.sh missing or not executable" >&2; exit 2; }
TMP=$(mktemp -d)
STREAM_PIDS=()
cleanup() {
  local p
  for p in "${STREAM_PIDS[@]}"; do kill "$p" 2>/dev/null || true; done
  rm -rf "$TMP"
}
trap cleanup EXIT
: > "$TMP/fails"

say() { printf '\n\033[1m== %s\033[0m\n' "$*" >&2; }
fail() { printf '   \033[31mFAIL: %s\033[0m\n' "$*" >&2; echo "$*" >> "$TMP/fails"; }
info() { printf '   %s\n' "$*" >&2; }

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
  grep -iE '^idempotent-replayed:' "$TMP/headers" | tr -d '\r' | sed 's/^/   /' >&2 || true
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

now_ms() {
  local t
  t=$(date +%s%3N 2>/dev/null || true)
  if [[ "$t" =~ ^[0-9]+$ ]]; then echo "$t"; else perl -MTime::HiRes=time -e 'printf "%d\n", time() * 1000'; fi
}

ENVELOPE='(.error|keys)==["code","details","message","request_id"]'

# ------------------------------------------------------------------ SSE helpers

# open_stream NAME ORDER_ID TOKEN: background `curl -N` into $TMP/NAME.sse (headers in NAME.hdr). The token goes in
# ?access_token=, as a browser's EventSource must do. Sets STREAM_PID.
open_stream() {
  : > "$TMP/$1.sse"
  curl -sSN -D "$TMP/$1.hdr" -H 'Accept: text/event-stream' "$BASE/api/orders/$2/track?access_token=$3" \
    > "$TMP/$1.sse" 2>/dev/null &
  STREAM_PID=$!
  STREAM_PIDS+=("$STREAM_PID")
}

# sse_data NAME EVENT N: the data of the Nth (1 = first) complete EVENT of the stream, or nothing
sse_data() {
  tr -d '\r' < "$TMP/$1.sse" | awk -v want="$2" -v n="$3" '
    /^event:/ { name = substr($0, 7); sub(/^ /, "", name); next }
    /^data:/  { data = substr($0, 6); sub(/^ /, "", data); next }
    /^$/      { if (name == want && data != "" && ++seen == n) print data; name = ""; data = "" }'
}

# event names of the stream so far, in order, on one line
sse_names() { tr -d '\r' < "$TMP/$1.sse" | sed -n 's/^event: \{0,1\}//p' | tr '\n' ' '; }
sse_count() { tr -d '\r' < "$TMP/$1.sse" | grep -cE "^event: ?$2\$" || true; }

# await_event NAME EVENT N [TIMEOUT_MS]: prints the data of the Nth EVENT; records a failure when it does not arrive
await_event() {
  local deadline=$(( $(now_ms) + ${4:-3000} )) d
  while :; do
    d=$(sse_data "$1" "$2" "$3")
    if [[ -n "$d" ]]; then printf '   %s <- event:%s %s\n' "$1" "$2" "$d" >&2; echo "$d"; return 0; fi
    (( $(now_ms) < deadline )) || break
    sleep 0.05
  done
  fail "stream $1: no '$2' event #$3 within ${4:-3000} ms (events so far: $(sse_names "$1"))"
  echo '{}'
}

# await_end NAME PID: the SERVER closes the stream (curl exits 0 by itself) within 3 s
await_end() {
  local deadline=$(( $(now_ms) + 3000 )) rc=0
  while kill -0 "$2" 2>/dev/null; do
    if (( $(now_ms) >= deadline )); then fail "stream $1 is still open after 3 s"; return 0; fi
    sleep 0.05
  done
  wait "$2" || rc=$?
  if [[ "$rc" == 0 ]]; then info "ok: stream $1 closed by the server"; else fail "stream $1 broke (curl exit $rc)"; fi
}

# random city for this run (lat -40..40, lng -160..-30): far from Bengaluru and from earlier runs
read -r NEAR_LAT NEAR_LNG < <(awk -v s="$RANDOM$$" 'BEGIN { srand(s); printf "%.5f %.5f\n", -40 + rand() * 80, -160 + rand() * 130 }')

# ------------------------------------------------------------------ actors and orders

say "eval actors: 2 riders, 1 restaurant, 2 customers near ($NEAR_LAT, $NEAR_LNG)"
ACTORS=$(call 200 POST /api/eval/actors "" \
  "{\"riders\":2,\"restaurants\":1,\"customers\":2,\"near\":{\"lat\":$NEAR_LAT,\"lng\":$NEAR_LNG},\"rider_capacity\":2}")
RIDER_ID=$(jq -r '.riders[0].id' <<<"$ACTORS"); RIDER=$(jq -r '.riders[0].token' <<<"$ACTORS")
RIDER2=$(jq -r '.riders[1].token' <<<"$ACTORS")
REST_ID=$(jq -r '.restaurants[0].id' <<<"$ACTORS"); REST=$(jq -r '.restaurants[0].token' <<<"$ACTORS")
CUST=$(jq -r '.customers[0].token' <<<"$ACTORS"); CUST2=$(jq -r '.customers[1].token' <<<"$ACTORS")
info "rider 1: $RIDER_ID"

say "admin login"
( umask 077; jq -cn --arg e "$ADMIN_EMAIL" --arg p "$ADMIN_PASSWORD" '{email:$e, password:$p}' > "$TMP/login.json" )
ADMIN=$(call 200 POST /api/auth/login "" "" -H "Content-Type: application/json" --data-binary @"$TMP/login.json" \
  | jq -r '.token // empty')
[[ -n "$ADMIN" ]] || { fail "admin login returned no token (set ADMIN_EMAIL / ADMIN_PASSWORD)"; ADMIN=none; }

# ping LAT LNG [EXTRA_JSON]: rider 1's position (EXTRA_JSON e.g. ',"heading":90'). Pings below send the default speed
# (20 km/h = 5.5556 m/s), so the speed average, and with it the ETA, does not change between them.
ping() {
  call 202 POST "/api/riders/$RIDER_ID/location" "$RIDER" "{\"lat\":$1,\"lng\":$2${3:-}}"
}

new_order() { # prints "<id> <total>"
  call 201 POST /api/orders "$CUST" "{\"restaurant_id\":\"$REST_ID\"}" -H "Idempotency-Key: step6-$RANDOM$RANDOM" \
    | jq -r '"\(.id) \(.total)"'
}

say "order A (PLACED)"
read -r ORDER TOTAL < <(new_order)
info "order A: $ORDER"

# ------------------------------------------------------------------ access

say "who may watch: no token / bad token 401, another customer / an unassigned rider 403, unknown order 404"
R=$(call 401 GET "/api/orders/$ORDER/track" "")
check "401 UNAUTHENTICATED envelope" "$R" ".error.code==\"UNAUTHENTICATED\" and $ENVELOPE"
R=$(call 401 GET "/api/orders/$ORDER/track?access_token=garbage" "")
check "401 for a bad ?access_token=" "$R" '.error.code=="UNAUTHENTICATED"'
R=$(call 403 GET "/api/orders/$ORDER/track" "$CUST2" "" -H 'Accept: text/event-stream')
check "403 FORBIDDEN envelope for another customer (JSON, also for an SSE client)" "$R" \
  ".error.code==\"FORBIDDEN\" and $ENVELOPE"
R=$(call 403 GET "/api/orders/$ORDER/track" "$RIDER2")
check "403 FORBIDDEN for a rider that is not assigned" "$R" '.error.code=="FORBIDDEN"'
R=$(call 404 GET "/api/orders/00000000-0000-4000-8000-000000000000/track" "$ADMIN")
check "404 NOT_FOUND" "$R" '.error.code=="NOT_FOUND"'

# ------------------------------------------------------------------ snapshot, status, assigned

say "the customer opens the stream (curl -N, ?access_token=): snapshot first"
open_stream live "$ORDER" "$CUST"; LIVE_PID=$STREAM_PID
S=$(await_event live snapshot 1)
check "snapshot: PLACED, no rider, no ETA, pickup / dropoff / promised_at present" "$S" \
  ".order_id==\"$ORDER\" and .status==\"PLACED\" and .rider_id==null and .rider==null and .eta_seconds==null
   and (.pickup|keys)==[\"lat\",\"lng\"] and (.dropoff|keys)==[\"lat\",\"lng\"] and .promised_at!=null"
grep -qiE '^content-type: *text/event-stream' "$TMP/live.hdr" && info "ok: Content-Type text/event-stream" \
  || fail "stream Content-Type is not text/event-stream"
PICK_LAT=$(jq -r '.pickup.lat // 0' <<<"$S"); PICK_LNG=$(jq -r '.pickup.lng // 0' <<<"$S")
DROP_LAT=$(jq -r '.dropoff.lat // 0' <<<"$S"); DROP_LNG=$(jq -r '.dropoff.lng // 0' <<<"$S")

say "rider 1 pings at the restaurant (so dispatch picks it); payment, ACCEPTED, READY"
ping "$PICK_LAT" "$PICK_LNG" >/dev/null
OUT=$(scripts/sign_webhook.sh "$ORDER" "$TOTAL" "" "$BASE" 2>&1) || true
grep -q 'HTTP 200' <<<"$OUT" && info "payment webhook: 200" || fail "payment webhook: $(tail -n 2 <<<"$OUT" | tr '\n' ' ')"
call 200 POST "/api/orders/$ORDER/status" "$REST" '{"status":"ACCEPTED"}' >/dev/null
E1=$(await_event live status 1)
check "status PLACED -> ACCEPTED" "$E1" ".order_id==\"$ORDER\" and .from==\"PLACED\" and .status==\"ACCEPTED\""
call 200 POST "/api/orders/$ORDER/status" "$REST" '{"status":"READY"}' >/dev/null
E1=$(await_event live status 2)
check "status ACCEPTED -> READY" "$E1" '.from=="ACCEPTED" and .status=="READY"'

say "rider 1 accepts the offer: assigned"
OFFER=""; DEADLINE=$(( $(now_ms) + 3000 ))
while [[ -z "$OFFER" ]] && (( $(now_ms) < DEADLINE )); do
  OFFER=$(curl -sS "$BASE/api/riders/$RIDER_ID/offers" -H "Authorization: Bearer $RIDER" \
    | jq -r --arg o "$ORDER" '[(.offers // [])[] | select(.order_id == $o) | .offer_id][0] // empty')
  [[ -n "$OFFER" ]] || sleep 0.1
done
[[ -n "$OFFER" ]] || { fail "no offer for order A within 3 s"; OFFER=none; }
call 200 POST "/api/riders/$RIDER_ID/offers/$OFFER/accept" "$RIDER" >/dev/null
E1=$(await_event live assigned 1)
check "assigned {order_id, rider_id}" "$E1" \
  "keys==[\"order_id\",\"rider_id\"] and .order_id==\"$ORDER\" and .rider_id==\"$RIDER_ID\""

# ------------------------------------------------------------------ location and eta

say "a ping while READY: location, and eta TO_PICKUP (handover alone is 120 s)"
T0=$(now_ms)
ping "$PICK_LAT" "$PICK_LNG" ',"heading":90,"speed":5.5556' >/dev/null
E1=$(await_event live location 1)
info "ping -> event seen after $(( $(now_ms) - T0 )) ms (budget 1000 ms; includes curl and polling)"
check "location {order_id, rider_id, lat, lng, heading, ts}" "$E1" \
  ".order_id==\"$ORDER\" and .rider_id==\"$RIDER_ID\" and .heading==90 and (.ts|type)==\"number\"
   and ((.lat - ($PICK_LAT))|fabs)<0.000001 and ((.lng - ($PICK_LNG))|fabs)<0.000001"
E1=$(await_event live eta 1)
check "eta {order_id, eta_seconds, phase}: TO_PICKUP, > 120 s" "$E1" \
  'keys==["eta_seconds","order_id","phase"] and .phase=="TO_PICKUP" and .eta_seconds>120'

say "an out-of-order ping (ts one minute ago): stored=false, not streamed; the next one has no heading"
R=$(ping "$NEAR_LAT" "$NEAR_LNG" ",\"ts\":$(( $(now_ms) - 60000 ))")
check "stored is false" "$R" '.stored==false'
ping "$PICK_LAT" "$PICK_LNG" ',"speed":5.5556' >/dev/null
E1=$(await_event live location 2)
check "the second location is the new ping (restaurant), heading null" "$E1" \
  ".heading==null and ((.lat - ($PICK_LAT))|fabs)<0.000001 and ((.lng - ($PICK_LNG))|fabs)<0.000001"
[[ "$(sse_count live eta)" == 1 ]] && info "ok: same ETA (moved < 15 s), no second eta event" \
  || fail "an eta event was pushed although the ETA did not move by 15 s"

say "a reconnecting client (assigned rider's token) gets the current state in its snapshot"
open_stream again "$ORDER" "$RIDER"; AGAIN_PID=$STREAM_PID
S=$(await_event again snapshot 1)
check "snapshot: READY, rider position, ETA TO_PICKUP" "$S" \
  ".status==\"READY\" and .rider_id==\"$RIDER_ID\" and .rider.lat!=null and .eta_phase==\"TO_PICKUP\" and .eta_seconds>120"

S=$(call 200 GET "/api/orders/$ORDER" "$CUST")
check "GET order: eta_seconds is filled while the rider is on the way" "$S" '.status=="READY" and .eta_seconds>120'

# ------------------------------------------------------------------ picked up, delivered

say "PICKED_UP: status, and the next ping starts the TO_DROPOFF leg"
call 200 POST "/api/orders/$ORDER/status" "$RIDER" '{"status":"PICKED_UP"}' >/dev/null
E1=$(await_event live status 3)
check "status READY -> PICKED_UP" "$E1" '.from=="READY" and .status=="PICKED_UP"'
ping "$PICK_LAT" "$PICK_LNG" ',"speed":5.5556' >/dev/null
E1=$(await_event live eta 2)
check "eta TO_DROPOFF" "$E1" '.phase=="TO_DROPOFF" and .eta_seconds>=0'
ping "$DROP_LAT" "$DROP_LNG" ',"speed":5.5556' >/dev/null
E1=$(await_event live location 4)
check "location at the customer's door" "$E1" "((.lat - ($DROP_LAT))|fabs)<0.000001"

say "DELIVERED: last status event, then the server closes both streams"
call 200 POST "/api/orders/$ORDER/status" "$RIDER" '{"status":"DELIVERED"}' >/dev/null
E1=$(await_event live status 4)
check "status PICKED_UP -> DELIVERED" "$E1" '.from=="PICKED_UP" and .status=="DELIVERED"'
await_event again status 2 >/dev/null
await_end live "$LIVE_PID"
await_end again "$AGAIN_PID"
info "events of the whole stream: $(sse_names live)"

say "a finished order: snapshot, then the stream ends at once"
open_stream finished "$ORDER" "$CUST"; DONE_PID=$STREAM_PID
S=$(await_event finished snapshot 1)
check "snapshot DELIVERED" "$S" '.status=="DELIVERED"'
await_end finished "$DONE_PID"

# ------------------------------------------------------------------ limit and cancellation

say "order B: $MAX_STREAMS open streams are allowed, one more is 429; CANCELLED ends them all"
read -r ORDER_B _ < <(new_order)
B_PIDS=()
for (( i = 1; i <= MAX_STREAMS; i++ )); do open_stream "b$i" "$ORDER_B" "$CUST"; B_PIDS+=("$STREAM_PID"); done
for (( i = 1; i <= MAX_STREAMS; i++ )); do await_event "b$i" snapshot 1 5000 >/dev/null 2>>"$TMP/b.log"; done
R=$(call 429 GET "/api/orders/$ORDER_B/track" "$CUST" "" --max-time 5)
check "429 RATE_LIMITED envelope" "$R" ".error.code==\"RATE_LIMITED\" and $ENVELOPE"

if [[ "$SLOW" == 1 ]]; then
  say "SLOW: an idle stream gets a heartbeat comment within 15 s"
  DEADLINE=$(( $(now_ms) + 20000 ))
  until grep -q '^:' "$TMP/b1.sse" || (( $(now_ms) >= DEADLINE )); do sleep 0.5; done
  grep -q '^: *heartbeat' "$TMP/b1.sse" && info "ok: $(grep -m1 '^:' "$TMP/b1.sse")" || fail "no heartbeat within 20 s"
fi

call 200 POST "/api/orders/$ORDER_B/status" "$ADMIN" '{"status":"CANCELLED","reason":"step6 demo"}' >/dev/null
E1=$(await_event b1 status 1)
check "status PLACED -> CANCELLED" "$E1" '.from=="PLACED" and .status=="CANCELLED"'
for (( i = 1; i <= MAX_STREAMS; i++ )); do await_end "b$i" "${B_PIDS[i-1]}" 2>>"$TMP/b.log"; done
info "$MAX_STREAMS streams checked (problems, if any, are listed at the end)"

say "invariants still 0 / 0"
R=$(call 200 GET /api/admin/invariants "$ADMIN")
check "0 / 0" "$R" '.double_assigned_orders==0 and .riders_over_capacity==0'

say "watch it yourself (copy-paste)"
cat >&2 <<EOF
   curl -N "$BASE/api/orders/<order_id>/track?access_token=<customer token>"
   docker compose exec redis redis-cli PSUBSCRIBE 'order:*'      # the Pub/Sub messages behind the streams
   docker compose exec redis redis-cli HGETALL rider:$RIDER_ID   # the position used by snapshots
EOF

echo >&2
if [[ -s "$TMP/fails" ]]; then
  printf '\033[31m%s check(s) FAILED:\033[0m\n' "$(wc -l < "$TMP/fails" | tr -d ' ')" >&2
  sed 's/^/  - /' "$TMP/fails" >&2
  exit 1
fi
printf '\033[32mAll step 6 checks passed.\033[0m\n' >&2
