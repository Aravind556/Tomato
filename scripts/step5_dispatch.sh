#!/usr/bin/env bash
# Step 5 (dispatch: offers, accept / decline, expiry, D19(b) never-pinged fallback, invariants) walkthrough against a
# locally running app. Self-checking: every call states the HTTP status it expects, key fields are checked with jq,
# and the script exits 1 if anything differs.
#
#   docker compose up -d
#   (cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=local)   # eval hooks on, DB wiped on start
#   scripts/step5_dispatch.sh          # ~10 s: offer, ownership, decline -> next rider, accept + replay,
#                                      # pick-up / deliver, cancel with a live offer, invariants, metrics
#   scripts/step5_dispatch.sh --slow   # + ~40 s: D19(b) never-pinged fallback after 15 s, and a real 30 s offer
#                                      # expiry with a late accept (409 OFFER_EXPIRED) and the re-offer
#
# Every run uses its own random "city" (eval `near`), so riders left live by earlier runs never get these offers.
# Payments go through scripts/sign_webhook.sh (secret: $PAYMENT_WEBHOOK_SECRET or the local default). Needs curl
# and jq. Admin login uses ADMIN_EMAIL / ADMIN_PASSWORD (defaults: the local profile's admin@tomato.local /
# admin123; the password is never printed). Override BASE if the app is not on http://localhost:8080.
# Assumes the default dispatch settings (OFFER_TTL_SECONDS=30, unpinged-fallback-after 15 s).
set -euo pipefail
cd "$(dirname "$0")/.."

SLOW=0
for arg in "$@"; do
  case "$arg" in
    --slow) SLOW=1 ;;
    -h|--help) sed -n '2,19p' "$0" | sed 's/^# \{0,1\}//' >&2; exit 0 ;;
    *) echo "unknown argument: $arg (try --help)" >&2; exit 2 ;;
  esac
done

BASE="${BASE:-http://localhost:8080}"
ADMIN_EMAIL="${ADMIN_EMAIL:-admin@tomato.local}"
ADMIN_PASSWORD="${ADMIN_PASSWORD:-admin123}"
export BASE

command -v jq >/dev/null || { echo "jq is required" >&2; exit 2; }
[[ -x scripts/sign_webhook.sh ]] || { echo "scripts/sign_webhook.sh missing or not executable" >&2; exit 2; }
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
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

replayed_header() { grep -qiE '^idempotent-replayed: *true' "$TMP/headers"; }

now_ms() {
  local t
  t=$(date +%s%3N 2>/dev/null || true)
  if [[ "$t" =~ ^[0-9]+$ ]]; then echo "$t"; else perl -MTime::HiRes=time -e 'printf "%d\n", time() * 1000'; fi
}

ENVELOPE='(.error|keys)==["code","details","message","request_id"]'
OFFER_KEYS='["batch_with","batched","distance_m","dropoff","expires_at","offer_id","order_id","pickup"]'
ACCEPT_KEYS='["accepted_at","assigned_at","batch_with","batched","distance_m","dropoff","offer_id","order_id","order_status","pickup","rider_id","status"]'

# random city for this run (lat -40..40, lng -160..-30): far from Bengaluru and from earlier runs
read -r NEAR_LAT NEAR_LNG < <(awk -v s="$RANDOM$$" 'BEGIN { srand(s); printf "%.5f %.5f\n", -40 + rand() * 80, -160 + rand() * 130 }')

# ------------------------------------------------------------------ actors and helpers

say "eval actors: 3 riders (capacity 2), 1 restaurant, 1 customer near ($NEAR_LAT, $NEAR_LNG)"
ACTORS=$(call 200 POST /api/eval/actors "" \
  "{\"riders\":3,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":$NEAR_LAT,\"lng\":$NEAR_LNG},\"rider_capacity\":2}")
check "frozen eval shape" "$ACTORS" \
  '(keys==["customers","restaurants","riders"]) and (.riders|length)==3 and (.restaurants|length)==1'
RID=(); RTOK=()
for i in 0 1 2; do
  RID+=("$(jq -r ".riders[$i].id" <<<"$ACTORS")"); RTOK+=("$(jq -r ".riders[$i].token" <<<"$ACTORS")")
done
REST_ID=$(jq -r '.restaurants[0].id' <<<"$ACTORS"); REST=$(jq -r '.restaurants[0].token' <<<"$ACTORS")
CUST=$(jq -r '.customers[0].token' <<<"$ACTORS")
info "rider 1: ${RID[0]}   rider 2: ${RID[1]}   rider 3: ${RID[2]} (never pings)"

say "admin login"
( umask 077; jq -cn --arg e "$ADMIN_EMAIL" --arg p "$ADMIN_PASSWORD" '{email:$e, password:$p}' > "$TMP/login.json" )
ADMIN=$(call 200 POST /api/auth/login "" "" -H "Content-Type: application/json" --data-binary @"$TMP/login.json" \
  | jq -r '.token // empty')
[[ -n "$ADMIN" ]] || { fail "admin login returned no token (set ADMIN_EMAIL / ADMIN_PASSWORD)"; ADMIN=none; }

# ping INDEX LAT LNG (quiet; a failed ping is a failure)
ping_rider() {
  local code
  code=$(curl -sS -o /dev/null -w '%{http_code}' -X POST "$BASE/api/riders/${RID[$1]}/location" \
    -H "Authorization: Bearer ${RTOK[$1]}" -H "Content-Type: application/json" \
    --data-raw "{\"lat\":$2,\"lng\":$3}") || code=000
  [[ "$code" == 202 ]] || fail "ping of rider index $1: HTTP $code, expected 202"
}

# keep the riders that have pinged (indexes in KEEP, city 1) live: they are swept 60 s after their last ping.
# At most every 5 s. Only riders already in KEEP are pinged, so a never-pinged rider stays never-pinged (D19).
KEEP=()
LAST_KEEPALIVE=0
keepalive() {
  local now i; now=$(date +%s)
  if (( now - LAST_KEEPALIVE >= 5 )); then
    for i in "${KEEP[@]}"; do ping_rider "$i" "$NEAR_LAT" "$NEAR_LNG"; done
    LAST_KEEPALIVE=$now
  fi
}

# offers_of INDEX: the rider's GET /offers body (quiet)
offers_of() {
  curl -sS "$BASE/api/riders/${RID[$1]}/offers" -H "Authorization: Bearer ${RTOK[$1]}" || echo '{}'
}

# await_offer ORDER_ID TIMEOUT_MS INDEX...: prints "<index> <offer json>" of the first of these riders holding a
# live offer for the order, or nothing after the timeout. Keeps city 1 live while it waits.
await_offer() {
  local order="$1" timeout="$2"; shift 2
  local deadline=$(( $(now_ms) + timeout )) i o
  while (( $(now_ms) < deadline )); do
    for i in "$@"; do
      o=$(offers_of "$i" | jq -c --arg o "$order" '(.offers // [])[] | select(.order_id == $o)' 2>/dev/null | head -n1)
      if [[ -n "$o" ]]; then echo "$i $o"; return 0; fi
    done
    keepalive
    sleep 0.1
  done
  return 0
}

# new_ready_order CUST_TOKEN REST_ID REST_TOKEN: create (Idempotency-Key) -> signed webhook -> ACCEPTED -> READY.
# Prints the order id.
new_ready_order() {
  local cust="$1" rest_id="$2" rest="$3" res oid total out
  res=$(call 201 POST /api/orders "$cust" "{\"restaurant_id\":\"$rest_id\"}" -H "Idempotency-Key: step5-$RANDOM$RANDOM")
  oid=$(jq -r '.id // empty' <<<"$res"); total=$(jq -r '.total // empty' <<<"$res")
  check "order JSON has id, status PLACED, total; dispatch WAITING" "$res" \
    '.id and .status=="PLACED" and .total and .dispatch.state=="WAITING"'
  out=$(scripts/sign_webhook.sh "$oid" "$total" "" "$BASE" 2>&1) || true
  if grep -q 'HTTP 200' <<<"$out" && grep -q '"duplicate":false' <<<"$out"; then
    info "payment webhook: 200 duplicate:false"
  else
    fail "payment webhook for $oid: $(tail -n 2 <<<"$out" | tr '\n' ' ')"
  fi
  call 200 POST "/api/orders/$oid/status" "$rest" '{"status":"ACCEPTED"}' >/dev/null
  call 200 POST "/api/orders/$oid/status" "$rest" '{"status":"READY"}' >/dev/null
  echo "$oid"
}

admin_timeline() { curl -sS "$BASE/api/orders/$1" -H "Authorization: Bearer $ADMIN" | jq -c '.timeline // []'; }

# ------------------------------------------------------------------ offer

say "rider 1 pings at the city centre (riders 2 and 3 have never pinged: D19(b) fallback only)"
ping_rider 0 "$NEAR_LAT" "$NEAR_LNG"; KEEP=(0); LAST_KEEPALIVE=$(date +%s)

say "order A: create -> pay (signed webhook) -> ACCEPTED -> READY"
ORDER_A=$(new_ready_order "$CUST" "$REST_ID" "$REST")
T0=$(now_ms)

say "order A is offered to rider 1 (the only pinged rider) within 2 s"
FOUND=$(await_offer "$ORDER_A" 2000 0)
if [[ -z "$FOUND" ]]; then
  fail "no offer for order A within 2 s"; OFFER_A1=none
else
  info "offered after $(( $(now_ms) - T0 )) ms"
  OFFER_JSON=${FOUND#* }
  OFFER_A1=$(jq -r '.offer_id' <<<"$OFFER_JSON")
  check "offer shape {offer_id, order_id, expires_at, pickup{lat,lng}, dropoff{lat,lng}, distance_m, batched}" \
    "$OFFER_JSON" "keys==$OFFER_KEYS and (.pickup|keys)==[\"lat\",\"lng\"] and (.dropoff|keys)==[\"lat\",\"lng\"] and .batched==false"
fi
R=$(call 200 GET "/api/riders/${RID[0]}/offers" "${RTOK[0]}")
check "frozen list shape {\"offers\":[...]}" "$R" 'keys==["offers"] and (.offers|type)=="array"'
R=$(call 200 GET "/api/orders/$ORDER_A" "$CUST")
check "order A: dispatch OFFERED, attempt 1" "$R" '.dispatch.state=="OFFERED" and .dispatch.attempt==1'

say "ownership: another rider, a customer, no token (expect 403, 403, 401); another rider's offer is 404"
R=$(call 403 GET "/api/riders/${RID[0]}/offers" "${RTOK[2]}")
check "403 FORBIDDEN envelope" "$R" ".error.code==\"FORBIDDEN\" and $ENVELOPE"
R=$(call 403 GET "/api/riders/${RID[0]}/offers" "$CUST")
check "403 FORBIDDEN for a customer" "$R" '.error.code=="FORBIDDEN"'
R=$(call 401 GET "/api/riders/${RID[0]}/offers" "")
check "401 UNAUTHENTICATED" "$R" '.error.code=="UNAUTHENTICATED"'
R=$(call 404 POST "/api/riders/${RID[2]}/offers/$OFFER_A1/accept" "${RTOK[2]}")
check "rider 3 cannot accept rider 1's offer on its own path: 404 NOT_FOUND" "$R" ".error.code==\"NOT_FOUND\" and $ENVELOPE"
R=$(call 400 POST "/api/riders/${RID[0]}/offers/not-a-uuid/accept" "${RTOK[0]}")
check "bad offer id: 400 VALIDATION_FAILED" "$R" '.error.code=="VALIDATION_FAILED"'

# ------------------------------------------------------------------ decline -> next rider

say "rider 2 pings (now a pinged candidate); rider 1 declines: the order moves to rider 2 at once"
ping_rider 1 "$NEAR_LAT" "$NEAR_LNG"; KEEP=(0 1)
R=$(call 200 POST "/api/riders/${RID[0]}/offers/$OFFER_A1/decline" "${RTOK[0]}")
check "decline body {offer_id, order_id, status: DECLINED}" "$R" \
  "keys==[\"offer_id\",\"order_id\",\"status\"] and .status==\"DECLINED\" and .offer_id==\"$OFFER_A1\""
R=$(call 200 POST "/api/riders/${RID[0]}/offers/$OFFER_A1/decline" "${RTOK[0]}")
check "declining again is idempotent (same body)" "$R" '.status=="DECLINED"'
R=$(call 409 POST "/api/riders/${RID[0]}/offers/$OFFER_A1/accept" "${RTOK[0]}")
check "accepting the declined offer: 409 OFFER_NOT_PENDING" "$R" ".error.code==\"OFFER_NOT_PENDING\" and $ENVELOPE"
T1=$(now_ms)
FOUND=$(await_offer "$ORDER_A" 2000 1 0 2)
if [[ "${FOUND%% *}" != 1 ]]; then
  fail "order A was not re-offered to rider 2 within 2 s (got: ${FOUND:-nothing})"; OFFER_A2=none
else
  info "re-offered after $(( $(now_ms) - T1 )) ms"
  OFFER_A2=$(jq -r '.offer_id' <<<"${FOUND#* }")
fi

# ------------------------------------------------------------------ accept

say "rider 2 accepts (200), then accepts again (200 + Idempotent-Replayed: true, same body)"
ACC=$(call 200 POST "/api/riders/${RID[1]}/offers/$OFFER_A2/accept" "${RTOK[1]}")
replayed_header && fail "the first accept carried Idempotent-Replayed"
check "assignment body" "$ACC" \
  "keys==$ACCEPT_KEYS and .status==\"ACCEPTED\" and .order_status==\"READY\" and .rider_id==\"${RID[1]}\" and .order_id==\"$ORDER_A\""
AGAIN=$(call 200 POST "/api/riders/${RID[1]}/offers/$OFFER_A2/accept" "${RTOK[1]}")
replayed_header || fail "re-accept without Idempotent-Replayed: true"
[[ "$(jq -cS . <<<"$ACC")" == "$(jq -cS . <<<"$AGAIN")" ]] && info "ok: replay body identical" \
  || fail "replay body differs from the first accept"

R=$(call 200 GET "/api/orders/$ORDER_A" "$CUST")
check "order A: ASSIGNED to rider 2" "$R" ".dispatch.state==\"ASSIGNED\" and .rider_id==\"${RID[1]}\""
check "customer timeline hides rider 1's declined offer" "$R" "(.timeline|tostring|contains(\"${RID[0]}\"))|not"
check "customer timeline shows the assignment" "$R" '[.timeline[].type] | index("OFFER_ACCEPTED") != null and index("RIDER_ASSIGNED") != null'
TL=$(admin_timeline "$ORDER_A")
check "admin timeline: DISPATCH_STARTED, OFFER_CREATED x2, OFFER_DECLINED, OFFER_ACCEPTED, RIDER_ASSIGNED" "$TL" \
  '([.[].type]) as $t | ($t|index("DISPATCH_STARTED"))!=null and ([$t[]|select(.=="OFFER_CREATED")]|length)==2
   and ($t|index("OFFER_DECLINED"))!=null and ([$t[]|select(.=="OFFER_ACCEPTED")]|length)==1 and ($t|index("RIDER_ASSIGNED"))!=null'
check "OFFER_CREATED says the riders had pinged" "$TL" '[.[]|select(.type=="OFFER_CREATED")|.payload.rider_pinged]|all'

# ------------------------------------------------------------------ pick-up / deliver

say "only the assigned rider picks up and delivers (rider 1: 403); delivery frees the slot"
R=$(call 403 POST "/api/orders/$ORDER_A/status" "${RTOK[0]}" '{"status":"PICKED_UP"}')
check "403 FORBIDDEN for a rider that is not assigned" "$R" '.error.code=="FORBIDDEN"'
R=$(call 200 POST "/api/orders/$ORDER_A/status" "${RTOK[1]}" '{"status":"PICKED_UP"}')
check "PICKED_UP, no dispatch sub-state" "$R" '.status=="PICKED_UP" and .dispatch==null'
R=$(call 200 POST "/api/orders/$ORDER_A/status" "${RTOK[1]}" '{"status":"DELIVERED"}')
check "DELIVERED" "$R" '.status=="DELIVERED"'
TL=$(admin_timeline "$ORDER_A")
check "RIDER_RELEASED {rider_id, offer_id, reason: DELIVERED}" "$TL" \
  "[.[]|select(.type==\"RIDER_RELEASED\")] | length==1 and .[0].payload.reason==\"DELIVERED\" and .[0].payload.rider_id==\"${RID[1]}\""

# ------------------------------------------------------------------ cancel with a live offer

say "order B: offered, then cancelled by admin: the offer is CANCELLED and the slot comes back"
keepalive
ORDER_B=$(new_ready_order "$CUST" "$REST_ID" "$REST")
FOUND=$(await_offer "$ORDER_B" 2000 0 1)
if [[ -z "$FOUND" ]]; then
  fail "no offer for order B within 2 s"
else
  HOLDER=${FOUND%% *}; OFFER_B=$(jq -r '.offer_id' <<<"${FOUND#* }")
  info "held by rider $(( HOLDER + 1 ))"
  R=$(call 200 POST "/api/orders/$ORDER_B/status" "$ADMIN" '{"status":"CANCELLED","reason":"step5 demo"}')
  check "CANCELLED" "$R" '.status=="CANCELLED" and .dispatch==null'
  R=$(offers_of "$HOLDER")
  check "the offer is gone from GET /offers" "$R" "[.offers[]|select(.order_id==\"$ORDER_B\")]|length==0"
  R=$(call 409 POST "/api/riders/${RID[$HOLDER]}/offers/$OFFER_B/accept" "${RTOK[$HOLDER]}")
  check "accepting it: 409 ORDER_NOT_AVAILABLE" "$R" ".error.code==\"ORDER_NOT_AVAILABLE\" and $ENVELOPE"
  TL=$(admin_timeline "$ORDER_B")
  check "OFFER_CANCELLED logged" "$TL" "[.[]|select(.type==\"OFFER_CANCELLED\")]|length==1"
fi

# ------------------------------------------------------------------ slow part

if [[ "$SLOW" == 1 ]]; then
  NEAR2_LAT=$(awk -v l="$NEAR_LAT" 'BEGIN { printf "%.5f", l + 0.5 }')   # ~55 km away: its own city
  say "SLOW: city 2 at ($NEAR2_LAT, $NEAR_LNG) with 1 rider that NEVER pings"
  A2=$(call 200 POST /api/eval/actors "" \
    "{\"riders\":1,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":$NEAR2_LAT,\"lng\":$NEAR_LNG},\"rider_capacity\":2}")
  RID+=("$(jq -r '.riders[0].id' <<<"$A2")"); RTOK+=("$(jq -r '.riders[0].token' <<<"$A2")")
  REST2_ID=$(jq -r '.restaurants[0].id' <<<"$A2"); REST2=$(jq -r '.restaurants[0].token' <<<"$A2")
  CUST2=$(jq -r '.customers[0].token' <<<"$A2")

  say "SLOW: order C (city 2) and order D (city 1, its offer will be ignored until it expires)"
  keepalive
  ORDER_C=$(new_ready_order "$CUST2" "$REST2_ID" "$REST2"); TC=$(now_ms)
  ORDER_D=$(new_ready_order "$CUST" "$REST_ID" "$REST")
  FOUND=$(await_offer "$ORDER_D" 2000 0 1)
  if [[ -z "$FOUND" ]]; then
    fail "no offer for order D within 2 s"; HOLDER_D=0; OFFER_D=none; EXPIRES_D=""
  else
    HOLDER_D=${FOUND%% *}; OFFER_D=$(jq -r '.offer_id' <<<"${FOUND#* }")
    EXPIRES_D=$(jq -r '.expires_at' <<<"${FOUND#* }")
    info "order D offered to rider $(( HOLDER_D + 1 )), expires_at $EXPIRES_D (it will not answer)"
  fi

  say "SLOW D19(b): before 15 s the never-pinged rider gets nothing; the order waits UNPINGED_RIDERS_ONLY"
  sleep 3
  R=$(offers_of 3)
  check "no offer yet for the never-pinged rider" "$R" '(.offers|length)==0'
  R=$(call 200 GET "/api/orders/$ORDER_C" "$CUST2")
  check "order C is SEARCHING" "$R" '.dispatch.state=="SEARCHING"'
  TL=$(admin_timeline "$ORDER_C")
  check "DISPATCH_RETRY_SCHEDULED {reason: UNPINGED_RIDERS_ONLY}" "$TL" \
    '[.[]|select(.type=="DISPATCH_RETRY_SCHEDULED")|.payload.reason]|index("UNPINGED_RIDERS_ONLY")!=null'

  say "SLOW D19(b): after ~15 s READY the never-pinged rider is the fallback (polling up to 30 s)"
  FOUND=$(await_offer "$ORDER_C" 30000 3)
  ELAPSED=$(( $(now_ms) - TC ))
  if [[ -z "$FOUND" ]]; then
    fail "the never-pinged rider got no offer within 30 s"
  else
    info "offered ${ELAPSED} ms after READY"
    (( ELAPSED >= 14000 )) || fail "fallback offer after ${ELAPSED} ms: expected >= 15 s after READY"
    TL=$(admin_timeline "$ORDER_C")
    check "OFFER_CREATED {rider_pinged: false}" "$TL" \
      "[.[]|select(.type==\"OFFER_CREATED\")] | length==1 and .[0].payload.rider_pinged==false and .[0].payload.rider_id==\"${RID[3]}\""
    R=$(call 200 POST "/api/riders/${RID[3]}/offers/$(jq -r '.offer_id' <<<"${FOUND#* }")/accept" "${RTOK[3]}")
    check "the never-pinged rider can accept" "$R" '.status=="ACCEPTED"'
  fi

  say "SLOW expiry: order D's offer lapses after 30 s; the late accept is 409 and the order moves on"
  OTHER_D=$(( 1 - HOLDER_D ))
  DEADLINE=$(( $(now_ms) + 40000 )); GONE=0
  while (( $(now_ms) < DEADLINE )); do
    if offers_of "$HOLDER_D" | jq -e --arg o "$ORDER_D" '[.offers[]|select(.order_id==$o)]|length==0' >/dev/null; then
      GONE=1; break
    fi
    keepalive; sleep 0.5
  done
  if [[ "$GONE" == 1 ]]; then
    info "offer gone from GET /offers at $(date -u +%H:%M:%S) (expires_at $EXPIRES_D)"
  else
    fail "order D's offer was still listed 40 s later (expires_at $EXPIRES_D)"
  fi
  R=$(call 409 POST "/api/riders/${RID[$HOLDER_D]}/offers/$OFFER_D/accept" "${RTOK[$HOLDER_D]}")
  check "late accept: 409 OFFER_EXPIRED" "$R" ".error.code==\"OFFER_EXPIRED\" and $ENVELOPE"
  FOUND=$(await_offer "$ORDER_D" 5000 "$OTHER_D")
  if [[ -z "$FOUND" ]]; then
    fail "order D was not re-offered to rider $(( OTHER_D + 1 )) after the expiry"
  else
    R=$(call 200 POST "/api/riders/${RID[$OTHER_D]}/offers/$(jq -r '.offer_id' <<<"${FOUND#* }")/accept" "${RTOK[$OTHER_D]}")
    check "the next rider accepts order D" "$R" ".status==\"ACCEPTED\" and .rider_id==\"${RID[$OTHER_D]}\""
  fi
  TL=$(admin_timeline "$ORDER_D")
  check "OFFER_EXPIRED then OFFER_LATE_ACCEPT_REJECTED then a second OFFER_CREATED" "$TL" \
    '[.[].type] as $t | ($t|index("OFFER_EXPIRED"))!=null and ($t|index("OFFER_LATE_ACCEPT_REJECTED"))!=null
     and ([$t[]|select(.=="OFFER_CREATED")]|length)==2'
  call 200 POST "/api/orders/$ORDER_D/status" "$ADMIN" '{"status":"CANCELLED","reason":"step5 cleanup"}' >/dev/null
  TL=$(admin_timeline "$ORDER_D")
  check "cancel after assignment: RIDER_RELEASED {reason: CANCELLED}" "$TL" \
    '[.[]|select(.type=="RIDER_RELEASED")|.payload.reason]==["CANCELLED"]'
  call 200 POST "/api/orders/$ORDER_C/status" "$ADMIN" '{"status":"CANCELLED","reason":"step5 cleanup"}' >/dev/null
fi

# ------------------------------------------------------------------ invariants and metrics

say "invariants: exactly {\"double_assigned_orders\":0,\"riders_over_capacity\":0}"
R=$(call 200 GET /api/admin/invariants "$ADMIN")
jq -c . <<<"$R" >&2
check "0 / 0, exact shape" "$R" 'keys==["double_assigned_orders","riders_over_capacity"] and .double_assigned_orders==0 and .riders_over_capacity==0'

say "admin metrics: dispatch section"
R=$(call 200 GET /api/admin/metrics "$ADMIN")
jq -c '.dispatch' <<<"$R" >&2
check "four sections" "$R" 'keys==["db_pool","dispatch","redis_breaker","rider_presence"]'
check "dispatch keys" "$R" '(.dispatch|keys)==["delayed","job_failures","jobs_claimed","jobs_dead_lettered","jobs_handled","jobs_obsolete","late_accepts_rejected","offers_accepted","offers_cancelled","offers_declined","offers_expired","offers_made","pending_entries","queue_length","queue_sampled_at","reconciled_jobs","retries_moved","retries_scheduled","rider_orders_repaired","unpinged_fallback_offers"]'
check "counters moved: offers made >= 3, accepted >= 1, declined >= 1, cancelled >= 1" "$R" \
  '.dispatch.offers_made>=3 and .dispatch.offers_accepted>=1 and .dispatch.offers_declined>=1 and .dispatch.offers_cancelled>=1'
if [[ "$SLOW" == 1 ]]; then
  check "slow part: expired >= 1, late accepts >= 1, never-pinged fallback offers >= 1" "$R" \
    '.dispatch.offers_expired>=1 and .dispatch.late_accepts_rejected>=1 and .dispatch.unpinged_fallback_offers>=1'
fi
R=$(call 403 GET /api/admin/invariants "${RTOK[0]}")
check "invariants are admin-only" "$R" '.error.code=="FORBIDDEN"'

say "look inside (copy-paste; read-only)"
cat >&2 <<EOF
   docker compose exec -T postgres psql -U tomato -d tomato -c "SELECT id, active_load, pending_offers, capacity, online FROM riders WHERE id IN ('${RID[0]}','${RID[1]}','${RID[2]}')"
   docker compose exec -T postgres psql -U tomato -d tomato -c "SELECT order_id, rider_id, status, expires_at, responded_at FROM offers WHERE order_id = '$ORDER_A' ORDER BY created_at"
   docker compose exec -T postgres psql -U tomato -d tomato -c "SELECT type, payload FROM order_events WHERE order_id = '$ORDER_A' ORDER BY seq"
   docker compose exec redis redis-cli XINFO GROUPS dispatch:jobs
   docker compose exec redis redis-cli ZRANGE dispatch:delayed 0 -1 WITHSCORES
   docker compose exec redis redis-cli SMEMBERS rider:${RID[1]}:orders
EOF

echo >&2
if [[ -s "$TMP/fails" ]]; then
  printf '\033[31m%s check(s) FAILED:\033[0m\n' "$(wc -l < "$TMP/fails" | tr -d ' ')" >&2
  sed 's/^/  - /' "$TMP/fails" >&2
  exit 1
fi
printf '\033[32mAll step 5 checks passed.\033[0m\n' >&2
