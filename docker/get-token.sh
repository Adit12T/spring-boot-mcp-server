#!/usr/bin/env sh
# Prints an access token from the local Keycloak in docker-compose.yml.
#   ./docker/get-token.sh engineering            edi:read logs:read source:read
#   ./docker/get-token.sh orders                 orders:read
#   ./docker/get-token.sh orders payments:refund orders:read + payments:refund
#   ./docker/get-token.sh approver               payments:approve (a person approving refunds)
set -eu
# Client secrets come from .env, created by ./docker/init-secrets.sh (or from the environment).
env_file="$(dirname "$0")/../.env"
[ -f "$env_file" ] && . "$env_file"
case "${1:-engineering}" in
  engineering) id=mcp-engineering-agent; secret=${MCP_ENGINEERING_AGENT_SECRET:-} ;;
  orders)      id=mcp-orders-agent;      secret=${MCP_ORDERS_AGENT_SECRET:-} ;;
  approver)    id=mcp-refund-approver;   secret=${MCP_REFUND_APPROVER_SECRET:-} ;;
  *) echo "usage: $0 engineering|orders|approver [extra-scope]" >&2; exit 2 ;;
esac
[ -n "$secret" ] || { echo "No client secret: run ./docker/init-secrets.sh first" >&2; exit 1; }
extra=""
[ -n "${2:-}" ] && extra="--data-urlencode scope=$2"
# shellcheck disable=SC2086
token=$(curl -fsS "${KEYCLOAK_URL:-http://localhost:8081}/realms/mcp-realm/protocol/openid-connect/token" \
  -d grant_type=client_credentials -d client_id="$id" -d client_secret="$secret" $extra \
  | sed -n 's/.*"access_token" *: *"\([^"]*\)".*/\1/p')
[ -n "$token" ] || { echo "No access token returned; is Keycloak up (docker compose ps)?" >&2; exit 1; }
echo "$token"
