#!/usr/bin/env bash
# Step 7 (bonus: rate limiting, order batching, surge pricing) walkthrough against a locally running app.
# Self-checking: exits 1 if any check fails. Takes about 20 s (surge cells are recomputed every 10 s).
#
#   docker compose up -d
#   (cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=local)   # eval hooks on, DB wiped on start
#   scripts/step7_bonus.sh
#
# Every run uses its own random "city". Payments go through scripts/sign_webhook.sh. Needs curl and jq. Admin login uses
# ADMIN_EMAIL / ADMIN_PASSWORD (defaults: the local profile's). Override BASE if the app is not on
# http://localhost:8080. Assumes the default limits (pings: burst 20, 2/s; orders: burst 300, 10/s).
set -euo pipefail
cd "$(dirname "$0")/.."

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

read -r LAT LNG < <(awk -v s="$RANDOM$$" 'BEGIN { srand(s); printf "%.5f %.5f\n", -40 + rand() * 80, -160 + rand() * 130 }')
LAT2=$(awk -v l="$LAT" 'BEGIN { printf "%.5f", l + 1 }')   # a second city about 111 km away

# actors LAT RIDERS
actors() {
  call 200 POST /api/eval/actors "" \
    "{\"riders\":$2,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":$1,\"lng\":$LNG},\"rider_capacity\":2}"
}

# ready_order CUST_TOKEN REST_ID REST_TOKEN [EXTRA_JSON]: create -> signed webhook -> ACCEPTED -> READY; prints the order
ready_order() {
  local res oid out
  res=$(call 201 POST /api/orders "$1" "{\"restaurant_id\":\"$2\"${4:-}}" -H "Idempotency-Key: step7-$RANDOM$RANDOM")
  oid=$(jq -r '.id // empty' <<<"$res")
  out=$(scripts/sign_webhook.sh "$oid" "$(jq -r '.total' <<<"$res")" "" "$BASE" 2>&1) || true
  grep -q 'HTTP 200' <<<"$out" || fail "payment webhook for $oid: $(tail -n 2 <<<"$out" | tr '\n' ' ')"
  call 200 POST "/api/orders/$oid/status" "$3" '{"status":"ACCEPTED"}' >/dev/null
  call 200 POST "/api/orders/$oid/status" "$3" '{"status":"READY"}' >/dev/null
  echo "$res"
}

# await_offer RIDER_ID TOKEN ORDER_ID: prints the rider's offer for the order, or {} after 5 s
await_offer() {
  local o i
  for (( i = 0; i < 50; i++ )); do
    o=$(curl -sS "$BASE/api/riders/$1/offers" -H "Authorization: Bearer $2" \
      | jq -c --arg o "$3" '[(.offers // [])[] | select(.order_id == $o)][0] // empty')
    if [[ -n "$o" ]]; then echo "$o"; return 0; fi
    sleep 0.1
  done
  fail "no offer for order $3 within 5 s"
  echo '{}'
}

say "actors and admin login"
A=$(actors "$LAT" 3)
RA=$(jq -r '.riders[0].id' <<<"$A"); RA_TOK=$(jq -r '.riders[0].token' <<<"$A")
RB=$(jq -r '.riders[1].id' <<<"$A"); RB_TOK=$(jq -r '.riders[1].token' <<<"$A")
RC=$(jq -r '.riders[2].id' <<<"$A"); RC_TOK=$(jq -r '.riders[2].token' <<<"$A")
REST_ID=$(jq -r '.restaurants[0].id' <<<"$A"); REST=$(jq -r '.restaurants[0].token' <<<"$A")
CUST=$(jq -r '.customers[0].token' <<<"$A")
( umask 077; jq -cn --arg e "$ADMIN_EMAIL" --arg p "$ADMIN_PASSWORD" '{email:$e, password:$p}' > "$TMP/login.json" )
ADMIN=$(call 200 POST /api/auth/login "" "" -H "Content-Type: application/json" --data-binary @"$TMP/login.json" \
  | jq -r '.token // empty')
[[ -n "$ADMIN" ]] || { fail "admin login returned no token (set ADMIN_EMAIL / ADMIN_PASSWORD)"; ADMIN=none; }

# ------------------------------------------------------------------ batching

say "BATCHING: rider A takes a first order"
call 202 POST "/api/riders/$RA/location" "$RA_TOK" "{\"lat\":$LAT,\"lng\":$LNG}" >/dev/null
FIRST=$(ready_order "$CUST" "$REST_ID" "$REST"); FIRST_ID=$(jq -r '.id' <<<"$FIRST")
OFFER=$(await_offer "$RA" "$RA_TOK" "$FIRST_ID")
call 200 POST "/api/riders/$RA/offers/$(jq -r '.offer_id' <<<"$OFFER")/accept" "$RA_TOK" >/dev/null
PLAT=$(jq -r '.pickup.lat // 0' <<<"$OFFER"); PLNG=$(jq -r '.pickup.lng // 0' <<<"$OFFER")

say "BATCHING: rider B stands at the restaurant, A 300 m away; a second order to the same address goes to A"
call 202 POST "/api/riders/$RB/location" "$RB_TOK" "{\"lat\":$PLAT,\"lng\":$PLNG}" >/dev/null
call 202 POST "/api/riders/$RA/location" "$RA_TOK" \
  "{\"lat\":$(awk -v l="$PLAT" 'BEGIN { printf "%.6f", l + 0.0027 }'),\"lng\":$PLNG}" >/dev/null
SECOND=$(ready_order "$CUST" "$REST_ID" "$REST" ",\"delivery\":$(jq -c '.dropoff' <<<"$FIRST")")
SECOND_ID=$(jq -r '.id' <<<"$SECOND")
OFFER=$(await_offer "$RA" "$RA_TOK" "$SECOND_ID")
check "offer: batched, batch_with = the first order" "$OFFER" ".batched==true and .batch_with==\"$FIRST_ID\""
call 200 POST "/api/riders/$RA/offers/$(jq -r '.offer_id' <<<"$OFFER")/accept" "$RA_TOK" >/dev/null
R=$(call 200 GET "/api/orders/$SECOND_ID" "$CUST")
check "order JSON: batched, batch_with" "$R" ".batched==true and .batch_with==\"$FIRST_ID\" and .rider_id==\"$RA\""

# ------------------------------------------------------------------ surge

say "SURGE: 4 READY orders in a city without riders; the next refresh (within 10 s) makes the area hot"
B=$(actors "$LAT2" 0)
S_REST_ID=$(jq -r '.restaurants[0].id' <<<"$B"); S_REST=$(jq -r '.restaurants[0].token' <<<"$B")
S_CUST=$(jq -r '.customers[0].token' <<<"$B")
WAITING=()
for _ in 1 2 3 4; do WAITING+=("$(ready_order "$S_CUST" "$S_REST_ID" "$S_REST" | jq -r '.id')"); done
for _ in $(seq 1 30); do
  R=$(curl -sS "$BASE/api/admin/surge" -H "Authorization: Bearer $ADMIN")
  HOT=$(jq -c --argjson lat "$LAT2" --argjson lng "$LNG" \
    '[(.cells // [])[] | select(((.lat-$lat)|fabs) < 0.1 and ((.lng-$lng)|fabs) < 0.1
      and .waiting_orders == 4)]' <<<"$R")
  [[ "$HOT" == "[]" ]] || break
  sleep 0.5
done
check "GET /api/admin/surge lists the area: 4 waiting orders, 0 riders, multiplier 1.5" "$HOT" \
  'any(.[]; .waiting_orders==4 and .available_riders==0 and .multiplier==1.5)'
SURGED=$(call 201 POST /api/orders "$S_CUST" "{\"restaurant_id\":\"$S_REST_ID\"}" \
  -H "Idempotency-Key: step7-$RANDOM$RANDOM")
info "$(jq -c '{subtotal, delivery_fee, surge_multiplier, total}' <<<"$SURGED")"
check "a new order has surge_multiplier 1.5, already part of total" "$SURGED" \
  '.surge_multiplier==1.5 and ((.total - .subtotal - .delivery_fee*1.5)|fabs) < 0.011'
for o in "${WAITING[@]}"; do
  call 200 POST "/api/orders/$o/status" "$ADMIN" '{"status":"CANCELLED","reason":"step7 demo"}' >/dev/null
done

# ------------------------------------------------------------------ rate limiting (last: it empties the buckets)

say "RATE LIMIT: 60 quick pings by one rider (burst 20, then 2 per second)"
# prints "<202s or 2xx> <429s> <others>"
tally() { awk '/^2/ {ok++} /^429/ {no++} !/^2/ && !/^429/ {x++} END {print ok+0, no+0, x+0}'; }
read -r OK NO OTHER < <(seq 60 | xargs -P 10 -I{} curl -sS -o /dev/null -w '%{http_code}\n' -X POST \
  "$BASE/api/riders/$RC/location" -H "Authorization: Bearer $RC_TOK" -H "Content-Type: application/json" \
  --data-raw "{\"lat\":$LAT,\"lng\":$LNG}" | tally)
info "$OK stored, $NO refused with 429, $OTHER other"
(( OK >= 20 && NO > 0 && OTHER == 0 )) || fail "expected at least 20 stored, some 429 and nothing else"

say "RATE LIMIT: 600 quick order requests by one customer (burst 300, then 10 per second), all with one Idempotency-Key"
KEY="step7-burst-$RANDOM$RANDOM"
read -r OK NO OTHER < <(seq 600 | xargs -P 20 -I{} curl -sS -o /dev/null -w '%{http_code}\n' -X POST \
  "$BASE/api/orders" -H "Authorization: Bearer $S_CUST" -H "Content-Type: application/json" \
  -H "Idempotency-Key: $KEY" --data-raw "{\"restaurant_id\":\"$S_REST_ID\"}" | tally)
info "$OK accepted, $NO refused with 429, $OTHER other"
(( OK >= 250 && NO > 0 && OTHER == 0 )) || fail "expected about 300 accepted, some 429 and nothing else"
# one token comes back every 100 ms, so a single request may still get through: take the first refusal
R='{}'
for _ in $(seq 1 50); do
  CODE=$(curl -sS -o "$TMP/body" -D "$TMP/headers" -w '%{http_code}' -X POST "$BASE/api/orders" \
    -H "Authorization: Bearer $S_CUST" -H "Content-Type: application/json" -H "Idempotency-Key: $KEY" \
    --data-raw "{\"restaurant_id\":\"$S_REST_ID\"}")
  if [[ "$CODE" == 429 ]]; then R=$(cat "$TMP/body"); break; fi
done
grep -qiE '^retry-after: *[0-9]+' "$TMP/headers" || fail "429 without a Retry-After header"
grep -iE '^(x-ratelimit-|retry-after)' "$TMP/headers" | tr -d '\r' | sed 's/^/   /' >&2 || true
check "429 RATE_LIMITED in the standard envelope" "$R" \
  '.error.code=="RATE_LIMITED" and (.error|keys)==["code","details","message","request_id"]'

say "invariants still 0 / 0"
R=$(call 200 GET /api/admin/invariants "$ADMIN")
check "0 / 0" "$R" '.double_assigned_orders==0 and .riders_over_capacity==0'

echo >&2
if [[ -s "$TMP/fails" ]]; then
  printf '\033[31m%s check(s) FAILED:\033[0m\n' "$(wc -l < "$TMP/fails" | tr -d ' ')" >&2
  sed 's/^/  - /' "$TMP/fails" >&2
  exit 1
fi
printf '\033[32mAll step 7 checks passed.\033[0m\n' >&2
