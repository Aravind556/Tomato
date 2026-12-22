#!/usr/bin/env bash
# Step 2 (orders) walkthrough against a locally running app. Self-checking: every call states the HTTP
# status it expects, key fields are checked with jq, and the script exits 1 if anything differs.
#
#   docker compose up -d
#   (cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=local)   # eval hooks on, DB wiped on start
#   scripts/step2_orders.sh
#
# Needs curl and jq. Payments (step 3) and dispatch (step 5) do not exist yet, so two steps use a
# NATIVE HINT through `docker compose exec postgres psql` (compose service `postgres`, DB/user `tomato`;
# runs inside the container, so the 15432 host port does not matter): marking the order PAID and
# assigning a rider. Override BASE / PSQL if your setup differs.
set -euo pipefail
cd "$(dirname "$0")/.."   # docker compose needs the repo root

BASE="${BASE:-http://localhost:8080}"
PSQL="${PSQL:-docker compose exec -T postgres psql -U tomato -d tomato -qtAX -c}"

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
  grep -iE '^(location|idempotent-replayed):' "$TMP/headers" | tr -d '\r' | sed 's/^/   /' >&2 || true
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

# psql_hint SQL EXPECTED_OUTPUT
psql_hint() {
  local out
  if ! out=$($PSQL "$1"); then
    echo "psql failed: is the compose postgres running? (override PSQL=...)" >&2
    exit 2
  fi
  if [[ "$out" == "$2" ]]; then printf '   ok: %s\n' "$out" >&2; else fail "psql: got '$out', expected '$2'"; fi
}

say "eval actors: 2 riders, 1 restaurant, 2 customers near Bengaluru"
ACTORS=$(call 200 POST /api/eval/actors "" \
  '{"riders":2,"restaurants":1,"customers":2,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}')
jq -c '{riders: [.riders[].id], restaurants: [.restaurants[].id], customers: [.customers[].id]}' <<<"$ACTORS"
CUST=$(jq -r '.customers[0].token' <<<"$ACTORS")
CUST2=$(jq -r '.customers[1].token' <<<"$ACTORS")
REST_ID=$(jq -r '.restaurants[0].id' <<<"$ACTORS")
REST=$(jq -r '.restaurants[0].token' <<<"$ACTORS")
RIDER_ID=$(jq -r '.riders[0].id' <<<"$ACTORS")
RIDER=$(jq -r '.riders[0].token' <<<"$ACTORS")
RIDER2=$(jq -r '.riders[1].token' <<<"$ACTORS")
KEY="demo-$(date +%s)-$RANDOM"
BODY="{\"restaurant_id\":\"$REST_ID\",\"items\":[{\"name\":\"Masala Dosa\",\"qty\":2,\"price\":120}],\"delivery\":{\"lat\":12.99,\"lng\":77.60,\"address\":\"1 MG Road\"}}"

say "create (expect 201 + Location)"
ORDER=$(call 201 POST /api/orders "$CUST" "$BODY" -H "Idempotency-Key: $KEY")
jq '{id, status, total, subtotal, delivery_fee, surge_multiplier, payment_status, dispatch, dropoff, promised_at}' <<<"$ORDER"
ID=$(jq -r '.id' <<<"$ORDER")
check "id, status PLACED, numeric total, PENDING payment, WAITING" "$ORDER" \
  '(.id|type)=="string" and .status=="PLACED" and (.total|type)=="number" and .payment_status=="PENDING" and .dispatch.state=="WAITING"'
check "total == subtotal + delivery_fee x surge_multiplier" "$ORDER" \
  '((.subtotal + .delivery_fee * .surge_multiplier) * 100 | round) == (.total * 100 | round)'
check "timeline starts with ORDER_PLACED" "$ORDER" '[.timeline[].type] == ["ORDER_PLACED"]'
grep -qi '^location: .*/api/orders/'"$ID" "$TMP/headers" || fail "Location header missing or wrong"

say "replay: same key, same body with another field order and the price alias (expect 200 + Idempotent-Replayed: true, same id)"
REPLAY=$(call 200 POST /api/orders "$CUST" \
  "{\"delivery\":{\"lng\":77.6,\"lat\":12.990,\"address\":\"1 MG Road\"},\"items\":[{\"qty\":2,\"unit_price\":\"120.00\",\"name\":\"Masala Dosa\"}],\"restaurant_id\":\"$REST_ID\"}" \
  -H "Idempotency-Key: $KEY")
jq -c '{id, status, total}' <<<"$REPLAY"
replayed_header || fail "Idempotent-Replayed: true header missing on replay"
check "same id and total as the original" "$REPLAY" ".id==\"$ID\" and .total==$(jq '.total' <<<"$ORDER")"
check "one ORDER_CREATE_REPLAYED in the timeline" "$REPLAY" '[.timeline[].type] == ["ORDER_PLACED","ORDER_CREATE_REPLAYED"]'

say "same key, different body (expect 422 IDEMPOTENCY_KEY_REUSED)"
R=$(call 422 POST /api/orders "$CUST" "{\"restaurant_id\":\"$REST_ID\",\"items\":[{\"name\":\"Masala Dosa\",\"qty\":3}]}" \
  -H "Idempotency-Key: $KEY")
jq -c . <<<"$R"
check "error code IDEMPOTENCY_KEY_REUSED" "$R" '.error.code=="IDEMPOTENCY_KEY_REUSED" and (.error.request_id|length>0)'

say "same key from another customer (expect 201, a different order)"
R=$(call 201 POST /api/orders "$CUST2" "$BODY" -H "Idempotency-Key: $KEY")
jq -c '{id, customer_id, status}' <<<"$R"
check "a different order" "$R" ".id != \"$ID\""

say "lenient: only restaurant_id (default Meal, random dropoff 1-4 km) (expect 201)"
R=$(call 201 POST /api/orders "$CUST" "{\"restaurant_id\":\"$REST_ID\"}" -H "Idempotency-Key: $KEY-min")
jq -c '{id, items, dropoff, delivery_fee, total}' <<<"$R"
check "default item Meal x1 at 200.00" "$R" '.items == [{"name":"Meal","menu_item_id":null,"qty":1,"unit_price":200}]'

say "missing Idempotency-Key (expect 400 IDEMPOTENCY_KEY_MISSING)"
R=$(call 400 POST /api/orders "$CUST" "$BODY")
jq -c . <<<"$R"
check "error code IDEMPOTENCY_KEY_MISSING" "$R" '.error.code=="IDEMPOTENCY_KEY_MISSING"'

say "PRD step 2 checkpoint: 20 parallel POSTs with one Idempotency-Key (expect 1 x 201, 19 x 200, one order)"
PKEY="race-$(date +%s)-$RANDOM"
PBODY="{\"restaurant_id\":\"$REST_ID\",\"items\":[{\"name\":\"Thali\",\"qty\":1}]}"
for i in $(seq 1 20); do
  curl -sS -o "$TMP/p$i.json" -w '%{http_code}\n' -X POST "$BASE/api/orders" \
    -H "Authorization: Bearer $CUST" -H "Content-Type: application/json" -H "Idempotency-Key: $PKEY" \
    --data-raw "$PBODY" > "$TMP/p$i.code" &
done
wait
cat "$TMP"/p*.code | sort | uniq -c | sed 's/^/   /' >&2
N201=$(cat "$TMP"/p*.code | grep -c '^201$' || true)
N200=$(cat "$TMP"/p*.code | grep -c '^200$' || true)
NIDS=$( (jq -r '.id' "$TMP"/p*.json 2>/dev/null || true) | sort -u | wc -l | tr -d ' ')
[[ "$N201" == 1 && "$N200" == 19 && "$NIDS" == 1 ]] || fail "parallel same key: 201=$N201 200=$N200 distinct ids=$NIDS"
psql_hint "SELECT count(*) FROM orders WHERE idempotency_key = '$PKEY'" "1"
psql_hint "SELECT string_agg(type || '=' || n, ',' ORDER BY type) FROM (SELECT type, count(*) n FROM order_events e JOIN orders o ON o.id = e.order_id WHERE o.idempotency_key = '$PKEY' GROUP BY type) t" \
  "ORDER_CREATE_REPLAYED=19,ORDER_PLACED=1"

say "GET as owner customer (expect 200 with timeline)"
R=$(call 200 GET "/api/orders/$ID" "$CUST")
jq '{id, status, total, dispatch, timeline: [.timeline[] | {type, from_status, to_status, actor_role}]}' <<<"$R"

say "GET as another customer (expect 403 FORBIDDEN)"
R=$(call 403 GET "/api/orders/$ID" "$CUST2")
jq -c . <<<"$R"
check "error code FORBIDDEN" "$R" '.error.code=="FORBIDDEN"'

say "ACCEPTED while unpaid (expect 409 PAYMENT_REQUIRED)"
R=$(call 409 POST "/api/orders/$ID/status" "$REST" '{"status":"ACCEPTED"}')
jq -c . <<<"$R"
check "error code PAYMENT_REQUIRED" "$R" '.error.code=="PAYMENT_REQUIRED"'

say "NATIVE HINT (step 3 webhook not built yet): payment_status = PAID"
psql_hint "UPDATE orders SET payment_status = 'PAID' WHERE id = '$ID' RETURNING payment_status" "PAID"

say "customer tries ACCEPTED (expect 403 FORBIDDEN)"
R=$(call 403 POST "/api/orders/$ID/status" "$CUST" '{"status":"ACCEPTED"}')
jq -c . <<<"$R"

say "restaurant ACCEPTED (expect 200)"
R=$(call 200 POST "/api/orders/$ID/status" "$REST" '{"status":"ACCEPTED"}')
jq -c '{status, payment_status, dispatch}' <<<"$R"
check "ACCEPTED, PAID" "$R" '.status=="ACCEPTED" and .payment_status=="PAID"'

say "restaurant ACCEPTED again (expect 409 ILLEGAL_TRANSITION)"
R=$(call 409 POST "/api/orders/$ID/status" "$REST" '{"status":"ACCEPTED"}')
jq -c . <<<"$R"
check "error code ILLEGAL_TRANSITION" "$R" '.error.code=="ILLEGAL_TRANSITION"'

say "restaurant READY (expect 200, dispatch.state SEARCHING)"
R=$(call 200 POST "/api/orders/$ID/status" "$REST" '{"status":"READY"}')
jq -c '{status, dispatch}' <<<"$R"
check "READY / SEARCHING" "$R" '.status=="READY" and .dispatch.state=="SEARCHING"'

say "NATIVE HINT (step 5 dispatch not built yet): assign rider $RIDER_ID"
psql_hint "UPDATE orders SET rider_id = '$RIDER_ID', assigned_at = now() WHERE id = '$ID' RETURNING rider_id" "$RIDER_ID"

say "other rider PICKED_UP (expect 403 FORBIDDEN)"
R=$(call 403 POST "/api/orders/$ID/status" "$RIDER2" '{"status":"PICKED_UP"}')
jq -c . <<<"$R"

say "assigned rider PICKED_UP then DELIVERED (expect 200, 200)"
R=$(call 200 POST "/api/orders/$ID/status" "$RIDER" '{"status":"PICKED_UP"}')
jq -c '{status, rider_id, dispatch}' <<<"$R"
check "PICKED_UP, dispatch null" "$R" ".status==\"PICKED_UP\" and .rider_id==\"$RIDER_ID\" and .dispatch==null"
R=$(call 200 POST "/api/orders/$ID/status" "$RIDER" '{"status":"DELIVERED"}')
jq -c '{status}' <<<"$R"
check "DELIVERED" "$R" '.status=="DELIVERED"'

say "cancel after delivery (expect 409 ILLEGAL_TRANSITION)"
R=$(call 409 POST "/api/orders/$ID/status" "$CUST" '{"status":"CANCELLED","reason":"too late"}')
jq -c . <<<"$R"

say "final timeline"
R=$(call 200 GET "/api/orders/$ID" "$CUST")
jq -c '.timeline[] | {type, from_status, to_status, actor_role, at}' <<<"$R"
check "timeline = placed, replayed, 4 status changes in order" "$R" \
  '[.timeline[] | .type + ":" + (.to_status // "-")] == ["ORDER_PLACED:PLACED","ORDER_CREATE_REPLAYED:-","STATUS_CHANGED:ACCEPTED","STATUS_CHANGED:READY","STATUS_CHANGED:PICKED_UP","STATUS_CHANGED:DELIVERED"]'
check "every STATUS_CHANGED payload has from, to, actor_id, actor_role" "$R" \
  '[.timeline[] | select(.type=="STATUS_CHANGED") | .payload | has("from") and has("to") and has("actor_id") and has("actor_role")] | all'

say "customer cancels a fresh PLACED order with a reason (expect 200, cancel_reason set)"
FRESH=$(call 201 POST /api/orders "$CUST" "{\"restaurant_id\":\"$REST_ID\"}" -H "Idempotency-Key: $KEY-cancel" | jq -r .id)
R=$(call 200 POST "/api/orders/$FRESH/status" "$CUST" '{"status":"CANCELLED","reason":"changed my mind"}')
jq -c '{status, cancel_reason, dispatch}' <<<"$R"
check "CANCELLED with reason, dispatch null" "$R" '.status=="CANCELLED" and .cancel_reason=="changed my mind" and .dispatch==null'

echo >&2
if [[ -s "$TMP/fails" ]]; then
  printf '\033[31m%s check(s) FAILED:\033[0m\n' "$(wc -l < "$TMP/fails" | tr -d ' ')" >&2
  sed 's/^/  - /' "$TMP/fails" >&2
  exit 1
fi
printf '\033[32mAll step 2 checks passed.\033[0m\n' >&2
