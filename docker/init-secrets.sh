#!/usr/bin/env sh
# Creates .env (git-ignored) with random Keycloak client secrets and admin password for the local stack.
# Run once before `docker compose up`. Existing values are kept, so tokens and the admin login stay valid.
set -eu
cd "$(dirname "$0")/.."
touch .env
chmod 600 .env
rand() { head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n'; }
for name in MCP_ENGINEERING_AGENT_SECRET MCP_ORDERS_AGENT_SECRET MCP_REFUND_APPROVER_SECRET KC_ADMIN_PASSWORD; do
  grep -q "^$name=" .env || echo "$name=$(rand)" >> .env
done
echo "Secrets are in .env (not committed). Keycloak admin: admin / value of KC_ADMIN_PASSWORD in .env"
