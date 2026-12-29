# Secure Spring Boot MCP Server

[![CI](https://github.com/Adit12T/spring-boot-mcp-server/actions/workflows/ci.yml/badge.svg)](https://github.com/Adit12T/spring-boot-mcp-server/actions/workflows/ci.yml)
[![License: Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

A reference **Model Context Protocol (MCP) Server** showing production security and resilience patterns, built with **Spring Boot 4.1**, **Spring AI**, **Spring Security OAuth 2.1**, **Redis Idempotency**, and **Resilience4j Bulkheads**.

> **Scope.** This is a demo. It contains no employer code or data. The order and refund domain is an in-memory stub, and the EDI files, logs and `sample-app` are synthetic.

## Architecture Overview

1. **Layer 1: Edge & Transport Boundary** — Streamable HTTP (`/mcp`) protected by `McpServerOAuth2Configurer` with RFC 9728 Protected Resource Metadata (`/.well-known/oauth-protected-resource`).
2. **Layer 2: Session & Protocol Engine** — Java 21 Virtual Threads (`spring.threads.virtual.enabled=true`) with `McpSyncServer`.
3. **Layer 3: Capability & Guardrail Layer** — Declarative `@McpTool` and `@McpResource` components with `@PreAuthorize` scope verification, semantic validation, and a Resilience4j bulkhead for concurrency limits.
4. **Layer 4: Domain & Infrastructure** — Clean domain services backed by Redis atomic idempotency locks (`SET NX EX`).

## How a tool call is handled

```mermaid
flowchart LR
    A[MCP client / agent] -->|Streamable HTTP + Bearer JWT| B[OAuth2 resource server<br/>signature, issuer, audience]
    B --> C[ToolCallAspect<br/>rate limit, audit, metric]
    C --> D[Method security<br/>one scope per tool]
    D --> E[Tool<br/>input guardrails]
    E --> F[Domain code<br/>EDI, logs, source, refunds]
    E -.->|PII masked,<br/>structured errors| A
```

## Production controls

| Control | What it does | Where |
|---|---|---|
| Authentication | Every MCP request needs a signed JWT from the configured issuer | `McpSecurityConfig` |
| Audience validation | Tokens issued for another resource are rejected, as the MCP authorization spec requires | `McpSecurityConfig` (`mcp.security.validate-audience`) |
| Scoped access | Each tool needs its own scope; a logs token cannot issue refunds | `@PreAuthorize` on each tool |
| Tenant isolation | The tenant comes from the token, never from tool arguments | `CallerContext` |
| Audit logging | One JSON line per tool call: who, tenant, client, tool, outcome, duration, correlation id, and a hash of the arguments instead of their values. Denied and rate-limited calls are logged too | `ToolCallAspect`, `Slf4jAuditSink` |
| Rate limiting | Per tenant and per tool (default 60 calls a minute) | `ToolCallAspect`, `ResilienceConfig` |
| Metrics | `mcp.tool.calls` timer tagged by tool and outcome, exposed at `/actuator/prometheus` | `ToolCallAspect` |
| Input validation | Order ids, idempotency keys, line-of-business names and class names are checked before use | each tool |
| PII masking | Emails and long numbers in log text are masked before the text reaches the model | `PiiMasker` |
| Idempotency | A refund key is locked in Redis, marked completed on success, released on failure, and rejected if reused for a different refund | `ProductionPaymentMcpTools` |
| Concurrency limit | The refund tool has a bulkhead with a structured "busy" fallback | `ResilienceConfig`, `ProductionPaymentMcpTools` |
| Human approval | Refunds above a threshold (100.00 by default) move no money until a person approves them. Approval is a REST API that needs `payments:approve`, a scope no agent client has, and the requester can never approve their own request | `RefundApprovalService`, `RefundApprovalController` |
| Tool hints | Every tool declares `readOnlyHint`, `destructiveHint`, `idempotentHint` and `openWorldHint`, so clients can ask for confirmation before the refund tool | `@McpTool(annotations = ...)` |
| Structured errors | Tools return an error code, message and recovery hint, so the agent knows whether to retry | DTOs in `dto/` |
| No stack traces | A bad MCP request gets a short JSON-RPC error. The MCP Java SDK sends the whole exception by default | `McpErrorConfig` |

A sample audit line:

```json
{"event":"mcp_tool_call","correlationId":"6f0c...","tool":"compare_edi_environments","subject":"agent-1","tenantId":"tenant-1","clientId":"claude-agent","argumentsHash":"9b1d5c0e7a44f210","outcome":"SUCCESS","durationMs":12}
```

Outcomes are `SUCCESS`, `TOOL_ERROR` (handled error returned to the agent), `DENIED` (missing scope),
`RATE_LIMITED` and `EXCEPTION`.

## Tools

| Tool | Required scope | What it does |
|---|---|---|
| `get_order_status` | `orders:read` | Returns the status of an order for the authenticated tenant |
| `issue_customer_refund` | `payments:refund` | Issues a refund up to $500, with an idempotency key and a concurrency limit. Above the approval threshold it returns `APPROVAL_REQUIRED` and an `approvalId` |
| `get_refund_approval` | `payments:refund` | Read-only status of a refund waiting for approval: PENDING, APPROVED (with refund id), REJECTED (with reason) or EXPIRED |
| `compare_edi_environments` | `edi:read` | Compares EDI files between two environments for a line of business and returns missing, extra, duplicate and changed members with likely causes |
| `analyze_error_logs` | `logs:read` | Groups errors from the logs and returns class and line, root cause, suggested fix, a regression test draft, and whether the error still occurs after the fix |
| `get_java_source` | `source:read` | Returns the lines around a line of an application class |

The three engineering tools are read-only and run on the sample data in `sample-data/` and `sample-app/`.
Their logic is the same code as my two agent demos, packaged under `com.example.mcp.agents`:
the EDI reconciliation agent and the Java debugging agent.

## Human approval for refunds

```mermaid
sequenceDiagram
    participant A as Agent (payments:refund)
    participant S as MCP server
    participant P as Person (payments:approve)
    A->>S: issue_customer_refund(key, ORD-123456, 250.00)
    S-->>A: APPROVAL_REQUIRED, approvalId APR-…  (no money moved)
    P->>S: GET /approvals/refunds
    P->>S: POST /approvals/refunds/APR-…/approve
    S-->>P: APPROVED, refundId REF-…
    A->>S: issue_customer_refund(same key, same order, same amount)
    S-->>A: refund REF-… (idempotent: never paid twice)
```

- **The agent can only ask.** Approving is a REST endpoint, not an MCP tool, so it never appears in `tools/list`.
  It needs `payments:approve`, which only the approver client gets.
- **Separation of duties.** The subject that requested a refund gets `403 ERR_SELF_APPROVAL`, even with the approver scope.
- **Same key, same request.** Retries with the same idempotency key return the same pending request. Once the request
  is approved they return the issued refund. A key reused for another order or amount is refused.
- **Expiry.** Requests not decided within 24 hours expire; a later retry opens a new request.
- **Audited.** Every approve and reject is an audit event (`approve_refund`, `reject_refund`), including refused attempts.

Try it with the Docker stack: `./docker/smoke-test.sh` runs the whole flow with real Keycloak tokens, and
`./docker/get-token.sh approver` gives you an approver token for `curl`:

```bash
curl -s -H "Authorization: Bearer $(./docker/get-token.sh approver)" http://localhost:8080/approvals/refunds
curl -s -X POST -H "Authorization: Bearer $(./docker/get-token.sh approver)" http://localhost:8080/approvals/refunds/APR-XXXXXXXX/approve
curl -s -X POST -H "Authorization: Bearer $(./docker/get-token.sh approver)" -H 'Content-Type: application/json' \
  -d '{"reason":"duplicate claim"}' http://localhost:8080/approvals/refunds/APR-XXXXXXXX/reject
```

## Prompts

| Prompt | Argument | What it gives the agent |
|---|---|---|
| `investigate_production_errors` | `focus` (optional) | A workflow for diagnosing the errors in the logs with `analyze_error_logs` and `get_java_source`, grounded in tool output |
| `reconcile_edi_release` | `lineOfBusiness` | A release-readiness check built on `compare_edi_environments` |

### Guardrails on the engineering tools

- **One scope per tool.** A token that can read logs cannot issue refunds.
- **Inputs that reach the file system are validated.** `lineOfBusiness` must be a plain lower-case name, and
  `get_java_source` only accepts class names inside the configured application package, so neither tool can be
  steered to other files.
- **Errors are structured.** Each tool returns an error code, a message and a recovery hint instead of a stack trace,
  so the agent knows whether to retry.

## Quick Start

### Option A: everything in Docker (recommended)

Needs only Docker. One command builds the server and starts Redis and Keycloak, with the realm,
clients, scopes and audience mappers already loaded from `docker/keycloak/mcp-realm.json`.

```bash
./docker/init-secrets.sh        # once: random client secrets and admin password in .env (git-ignored)
docker compose up -d --build --wait
./docker/smoke-test.sh          # anonymous call rejected, scoped tool allowed, wrong scope denied
```

| Service | URL on this machine | Notes |
|---|---|---|
| MCP server | `http://localhost:8080/mcp` | Streamable HTTP; health at `/actuator/health` |
| Keycloak | `http://localhost:8081` | Admin console: `admin` / `KC_ADMIN_PASSWORD` from `.env` (local only) |
| Redis | `localhost:6379` | Idempotency locks for refunds |

Two demo clients show scoping:

| Client | Token scopes | Get a token |
|---|---|---|
| `mcp-engineering-agent` | `edi:read logs:read source:read` | `./docker/get-token.sh engineering` |
| `mcp-orders-agent` | `orders:read`, plus `payments:refund` only when asked for | `./docker/get-token.sh orders` or `./docker/get-token.sh orders payments:refund` |
| `mcp-refund-approver` | `payments:approve` (stands in for a back-office person; use a real user login in production) | `./docker/get-token.sh approver` |

Every token carries `tenant_id=tenant-demo` and the audience `http://localhost:8080/mcp`, so
audience validation stays on. Ports are published on `127.0.0.1` only, and the server runs as a
non-root user. No secret is stored in this repository: `init-secrets.sh` generates the client secrets
and the admin password on your machine, and Keycloak reads them from the environment when it imports
the realm (placeholders such as `${MCP_ORDERS_AGENT_SECRET}` in `docker/keycloak/mcp-realm.json`).
Docker Compose refuses to start until `.env` exists.

**MCP Inspector:** `npx @modelcontextprotocol/inspector`, transport `Streamable HTTP`,
URL `http://localhost:8080/mcp`, and paste `Bearer $(./docker/get-token.sh engineering)` as the
Authorization header. Tokens name the issuer `http://keycloak:8081/...` (the address the server
uses inside Docker). Fetching tokens with the script works as is; for a browser-based OAuth
flow, add `127.0.0.1 keycloak` to your hosts file.

`docker compose down` stops the stack; `-v` also removes volumes.

### Option B: server on your machine, Redis and Keycloak in Docker

```bash
docker compose up -d --wait redis keycloak
echo "127.0.0.1 keycloak" | sudo tee -a /etc/hosts      # once: the issuer is http://keycloak:8081
OAUTH2_ISSUER_URI=http://keycloak:8081/realms/mcp-realm mvn spring-boot:run
```

Then use `./docker/get-token.sh` as in option A. To use your own identity provider instead, point
`OAUTH2_ISSUER_URI` at it; it needs the scopes listed under Tools and an audience mapper that puts
`http://localhost:8080/mcp` in the token's `aud` claim (or start with `MCP_VALIDATE_AUDIENCE=false`
for a quick local experiment).

## Tests

```bash
mvn test
```

No Redis or Keycloak is needed to run the tests.

| Test class | What it proves |
|---|---|
| `McpServerSecurityIntegrationTests` | Starts the whole server against a stand-in identity provider and sends real signed tokens: anonymous calls get 401 with a pointer to the resource metadata, a token for another audience is rejected, a token for this server is accepted, a tool is denied without its scope (and the denial is recorded), and bad requests get a short error with no stack trace |
| `ToolCallAspectTests` | Audit events never contain argument values, outcomes are classified correctly, and the rate limit is per tool |
| `ProductionPaymentMcpToolsTests` | Refund input guardrails, the idempotency lock's life cycle, rejection of a reused key, and refunds above the threshold held without touching Redis |
| `RefundApprovalServiceTests` | Separation of duties, same request on retry, the refund returned after approval, tenant isolation, rejection, expiry |
| `McpServerSecurityIntegrationTests` (approval cases) | With real signed tokens: an agent token gets 403 on approve, the requester gets `ERR_SELF_APPROVAL`, an approver lists and approves, a second approval gets 409 |
| `EngineeringMcpToolsTests` | The three engineering tools on the sample data, including path guardrails |
| `PiiMaskerTests` | Emails and long numbers are masked; ordinary technical text is left alone |

## Threat model

| Risk | Mitigation here |
|---|---|
| Token issued for another service is replayed against this server | Audience validation on every request |
| Token passthrough to downstream systems | The server never forwards the caller's token; tools use only local data |
| Over-broad access by one agent | One scope per tool, checked on every call |
| Cross-tenant access through crafted arguments | Tenant taken from the token only |
| Prompt injection steering a tool to other files | Allow-list patterns on every argument that reaches the file system |
| Sensitive data leaking to the model through logs | PII masking of log text; arguments hashed in the audit trail |
| Duplicate money movement on retries | Redis idempotency lock with completed and released states |
| An agent talked into a large refund (prompt injection) | Amounts above the threshold wait for a person; approval needs a scope agents never get, and self-approval is refused |
| A runaway agent looping on a tool | Per-tenant, per-tool rate limit and a bulkhead on refunds |
| No record of what an agent did | Audit line for every call, including denied ones |

## Limitations

This is a demo, and these gaps are deliberate:

- The refund and order domain is an in-memory stub. No payment system is called.
- Rate limits are held in memory per server instance. A multi-instance deployment needs a shared store such as Redis.
- Audit events go to the application log. A real deployment would ship them to tamper-evident storage.
- Approval requests are held in memory per instance; a real deployment would store them with the payment ledger.
  The approver here is a client-credentials client standing in for a person; production would use a user login (authorization code + MFA).
- Approval runs outside the MCP session (REST), so it works with any client. MCP elicitation, where the server
  asks the user in the client's own UI, is not used.
- The Keycloak setup in `docker/` is for local use: `start-dev`, plain HTTP, client-credentials clients standing in for people.
- Tool descriptions are checked by [ai-eval](https://github.com/Adit12T/ai-eval) (`suites/mcp-server.yaml`: protocol, the full
  scope matrix, guardrails, idempotency, approval); whether an agent picks the right tool from them has not been scored yet.

## Versions

Spring Boot 4.2.1, Spring AI 2.1.1 (MCP annotations now part of Spring AI), `mcp-server-security` 0.1.15, Resilience4j 2.4 core modules, Java 21.
Transport: Streamable HTTP with sessions. The smoke test and ai-eval initialise with protocol version `2025-06-18`.
The stateless MCP revision `2026-07-28` is not adopted here yet.

## Configuration

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `mcp.security.validate-audience` | `MCP_VALIDATE_AUDIENCE` | `true` | Reject tokens whose audience is not this server |
| `tool-resilience.calls-per-minute` | `MCP_TOOL_CALLS_PER_MINUTE` | `60` | Calls per tenant per tool per minute |
| `mcp.refunds.approval-threshold` | `MCP_REFUND_APPROVAL_THRESHOLD` | `100.00` | Refunds above this amount wait for a human approver |
| `mcp.refunds.approval-ttl` | `MCP_REFUND_APPROVAL_TTL` | `24h` | How long a request may wait before it expires |
| `spring.security.oauth2.resourceserver.jwt.issuer-uri` | `OAUTH2_ISSUER_URI` | local Keycloak | Token issuer |

The engineering tools read their data locations from `application.yml` (`demo.edi.*`, `demo.logs.*`, `demo.source.*`).
Each can be overridden with an environment variable, for example `EDI_CANDIDATE_DIR`.

## Project layout

```
src/main/java/com/example/mcp/
├── tools/      MCP tools, resources and prompts (what agents see)
├── web/        REST endpoints for people (refund approval)
├── service/    domain services: payments, refund approvals
├── agents/     EDI reconciliation and log-debugging logic (same code as the two agent demos)
├── security/   caller identity from the JWT, PII masking
├── audit/      audit events, rate limit and metrics around every tool call
├── config/     Spring Security (OAuth 2.1) and Resilience4j configuration
└── dto/        tool and API results, including structured errors
docker/         Keycloak realm, token helper, end-to-end smoke test
sample-data/    synthetic EDI files and logs for the engineering tools
sample-app/     small Java app with deliberate bugs (read by the debugging tools)
```

## License

Apache License 2.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE). Copyright © 2026 Aditya Tripathi. Security reports: see [SECURITY.md](SECURITY.md).
