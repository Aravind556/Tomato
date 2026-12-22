#!/usr/bin/env bash
# Sign and send one payment webhook to a locally running app.
#
#   scripts/sign_webhook.sh <order_id> <amount> [event_id] [base_url] [flags]
#
# Flags (anywhere after the first two arguments):
#   --forged        sign with a wrong secret            -> expect 401 INVALID_SIGNATURE
#   --stale         timestamp 1 hour in the past        -> expect 401 STALE_WEBHOOK
#   --malformed     send a header without v1            -> expect 400 MALFORMED_SIGNATURE
#   --no-signature  send no X-Signature header at all   -> expect 400 MALFORMED_SIGNATURE
#   --twice         send the same request twice         -> 200 duplicate:false, then 200 duplicate:true
#   --type <t>      event type (default payment.succeeded; try payment.failed)
#
# D15, same event id: a rejected amount does not consume the id, an applied id is a duplicate for any amount:
#   sign_webhook.sh <order_id> 1.00 evt_demo      -> 422 AMOUNT_MISMATCH (order stays PENDING, id not consumed)
#   sign_webhook.sh <order_id> <total> evt_demo   -> 200 duplicate:false (order PAID, id applied)
#   sign_webhook.sh <order_id> 1.00 evt_demo      -> 200 duplicate:true (no change)
#
# Defaults: event_id = evt_<random>, base_url = http://localhost:8080 (or $BASE),
# secret = $PAYMENT_WEBHOOK_SECRET or whsec_aiopen_r2_test (the local default).
# Needs curl and openssl (no xxd). The secret is never printed and never appears in a process argument list;
# the signature is only printed inside the header actually sent.
set -euo pipefail

usage() { sed -n '2,22p' "$0" | sed 's/^# \{0,1\}//' >&2; exit 2; }
[ $# -ge 2 ] || usage

ORDER_ID="$1"; AMOUNT="$2"; shift 2
EVENT_ID=""; BASE_URL="${BASE:-http://localhost:8080}"
MODE=valid; TWICE=0; TYPE="payment.succeeded"
POS=0
while [ $# -gt 0 ]; do
  case "$1" in
    --forged) MODE=forged ;;
    --stale) MODE=stale ;;
    --malformed) MODE=malformed ;;
    --no-signature) MODE=none ;;
    --twice) TWICE=1 ;;
    --type) shift; TYPE="${1:?--type needs a value}" ;;
    -h|--help) usage ;;
    -*) echo "unknown flag: $1" >&2; usage ;;
    *) POS=$((POS + 1)); if [ "$POS" -eq 1 ]; then EVENT_ID="$1"; else BASE_URL="$1"; fi ;;
  esac
  shift
done
EVENT_ID="${EVENT_ID:-evt_$(openssl rand -hex 6)}"
SECRET="${PAYMENT_WEBHOOK_SECRET:-whsec_aiopen_r2_test}"

BODY=$(printf '{"id":"%s","type":"%s","data":{"order_id":"%s","amount":%s}}' "$EVENT_ID" "$TYPE" "$ORDER_ID" "$AMOUNT")

T=$(date +%s)
[ "$MODE" = stale ] && T=$((T - 3600))
SIGN_SECRET="$SECRET"
[ "$MODE" = forged ] && SIGN_SECRET="not-the-secret"
# The secret must not appear in any process's argument list (`ps` shows argv to every local user), so
# `openssl dgst -hmac KEY` and `-macopt hexkey:KEY` are both out. HMAC is built from plain SHA-256 instead
# (RFC 2104): H((K^opad) || H((K^ipad) || msg)). Only bash builtins (printf) ever see the key; openssl
# and od get it on stdin. Works with stock openssl, no xxd needed.
hex_of() { od -An -v -tx1 | tr -d ' \n'; }
# hex string -> raw bytes on stdout (printf is a builtin: no exec, nothing in the process list)
bin_of() { local h="$1" i; for ((i = 0; i < ${#h}; i += 2)); do printf "\\x${h:i:2}"; done; }
xor_pad() { # <hex key, 128 chars> <byte as 2 hex digits>
  local k="$1" pad="$2" out="" i
  for ((i = 0; i < ${#k}; i += 2)); do out+=$(printf '%02x' $((0x${k:i:2} ^ 0x$pad))); done
  printf %s "$out"
}
hmac_sha256_hex() { # <secret> <message>; prints 64 lower-case hex chars
  local LC_ALL=C key_hex ipad opad inner # byte (not character) lengths
  if [ "${#1}" -gt 64 ]; then # keys longer than the 64-byte block are hashed first
    key_hex=$(printf %s "$1" | openssl dgst -sha256 -binary | hex_of)
  else
    key_hex=$(printf %s "$1" | hex_of)
  fi
  while [ "${#key_hex}" -lt 128 ]; do key_hex+="00"; done
  ipad=$(xor_pad "$key_hex" 36)
  opad=$(xor_pad "$key_hex" 5c)
  inner=$({ bin_of "$ipad"; printf %s "$2"; } | openssl dgst -sha256 -binary | hex_of)
  { bin_of "$opad"; bin_of "$inner"; } | openssl dgst -sha256 -r | cut -d' ' -f1
}
# HMAC-SHA256(secret, "<t>.<raw body>"), hex. printf %s keeps the body byte-exact (no trailing newline).
SIG=$(hmac_sha256_hex "$SIGN_SECRET" "$T.$BODY")
[[ "$SIG" =~ ^[0-9a-f]{64}$ ]] || { echo "signing failed: expected 64 lower-case hex chars" >&2; exit 1; }

ARGS=(-sS -X POST "$BASE_URL/api/payments/webhook" -H 'Content-Type: application/json')
case "$MODE" in
  none) ;;
  malformed) ARGS+=(-H "X-Signature: t=$T") ;;
  *) ARGS+=(-H "X-Signature: t=$T,v1=$SIG") ;;
esac

send() {
  # --data-binary sends the body bytes exactly as signed
  curl "${ARGS[@]}" --data-binary "$BODY" -w '\nHTTP %{http_code}\n'
}

echo "POST $BASE_URL/api/payments/webhook  mode=$MODE event_id=$EVENT_ID"
echo "body: $BODY"
send
if [ "$TWICE" -eq 1 ]; then
  echo "--- same request again"
  send
fi
