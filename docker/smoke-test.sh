#!/usr/bin/env sh
# End-to-end check of the running stack (docker compose up -d --wait first):
# anonymous calls are rejected, the engineering token can call an EDI tool, the orders token cannot,
# and a refund above the approval threshold waits for a person: the agent cannot approve it, the approver can.
set -eu
MCP=${MCP_URL:-http://localhost:8080/mcp}
DIR=$(dirname "$0")
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
INIT='{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"smoke-test","version":"1"}}}'
CALL='{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"compare_edi_environments","arguments":{"lineOfBusiness":"medical"}}}'

post() { # token, body, [session]
  curl -sS -D "$TMP/headers" -o "$TMP/body" -w '%{http_code}' -X POST "$MCP" \
    -H "Authorization: Bearer $1" -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' ${3:+-H "Mcp-Session-Id: $3"} -d "$2"
}
session() { sed -n 's/^[Mm]cp-[Ss]ession-[Ii]d: *\([^[:space:]]*\).*/\1/p' "$TMP/headers"; }
call_tool() { # token, [call body] -> prints tool result body
  code=$(post "$1" "$INIT"); [ "$code" = 200 ] || { echo "initialize returned $code" >&2; cat "$TMP/body" >&2; exit 1; }
  sid=$(session)
  post "$1" '{"jsonrpc":"2.0","method":"notifications/initialized"}' "$sid" >/dev/null
  post "$1" "${2:-$CALL}" "$sid" >/dev/null
  cat "$TMP/body"
}
approvals() { # token, path -> HTTP status; body in $TMP/body
  curl -sS -o "$TMP/body" -w '%{http_code}' -X POST "${MCP%/mcp}/approvals/refunds/$2" -H "Authorization: Bearer $1"
}

code=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$MCP" -H 'Content-Type: application/json' -d "$INIT")
[ "$code" = 401 ] && echo "PASS anonymous call rejected (401)" || { echo "FAIL anonymous call returned $code"; exit 1; }

eng=$("$DIR/get-token.sh" engineering)
call_tool "$eng" | grep -q 'differencesFound' && echo "PASS engineering token ran compare_edi_environments" \
  || { echo "FAIL engineering token could not run the EDI tool"; cat "$TMP/body"; exit 1; }

orders=$("$DIR/get-token.sh" orders)
if call_tool "$orders" | grep -q '"differencesFound"'; then
  echo "FAIL orders token was allowed to run the EDI tool"; exit 1
fi
echo "PASS orders token denied the EDI tool (missing edi:read)"

# Refund above the approval threshold (100.00 by default): no money moves until a person approves.
refund=$("$DIR/get-token.sh" orders payments:refund)
KEY="smoke-$(date +%s)"
REFUND='{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"issue_customer_refund","arguments":{"idempotencyKey":"'$KEY'","orderId":"ORD-123456","amount":250.00}}}'
approval=$(call_tool "$refund" "$REFUND" | grep -o 'APR-[A-Z0-9]\{8\}' | head -1)
[ -n "$approval" ] && echo "PASS refund of 250.00 is waiting for approval ($approval)" \
  || { echo "FAIL refund above the threshold was not held for approval"; cat "$TMP/body"; exit 1; }

code=$(approvals "$refund" "$approval/approve")
[ "$code" = 403 ] && echo "PASS agent token cannot approve its own refund (403)" \
  || { echo "FAIL agent token approval returned $code"; exit 1; }

approver=$("$DIR/get-token.sh" approver)
code=$(approvals "$approver" "$approval/approve")
[ "$code" = 200 ] && grep -q '"APPROVED"' "$TMP/body" && echo "PASS approver approved $approval" \
  || { echo "FAIL approver got $code"; cat "$TMP/body"; exit 1; }

call_tool "$refund" "$REFUND" | grep -q 'REF-[A-Z0-9]\{8\}' && echo "PASS agent retry with the same key returns the issued refund" \
  || { echo "FAIL retry after approval did not return the refund"; cat "$TMP/body"; exit 1; }
