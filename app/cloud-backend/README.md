# Kodex Cloud JVM Backend — Deployment & Connection Runbook

This guide covers building, deploying, migrating, and connecting clients to the **Kodex Cloud JVM Backend** (`kodex-cloud-backend`), a Ktor Netty service hosting:

- Direct TLS HTTPS/WSS or reverse-proxy-terminated HTTP/WS
- Pre-compressed same-origin Wasm Web UI (`static/web` with `.br` and `.gz`)
- PostgreSQL 17 persistence (read/write `kodex_app` + read-only `kodex_sql_ro`)
- Redis 7 (`StreamService` + `RedisTurnStore` Turn leases & per-Agent control queues) and RabbitMQ 4 (`MqBroker` + `kodex.turn.wakeups` competing workers)
- `TurnWatchdog` background reconciliation (expired lease recovery + undelivered `ask_user` PostgreSQL fallback)
- Outbound-only WebSocket Environment Agent hub (`/agent/v1/connect`)
- Authenticated kRPC frontend gateway (`/rpc/v1`)

---

## 1. Prerequisites

- **Java 25** runtime (or Eclipse Temurin 25 JRE via Docker)
- **PostgreSQL 17** with two least-privilege roles:
  - `kodex_app`: owns schema and application tables
  - `kodex_sql_ro`: strictly read-only role (`default_transaction_read_only = on`) for `kodex agent sql`
- **Redis 7** with **AOF persistence enabled (`--appendonly yes`)** and **`maxmemory-policy noeviction`** (required so per-Agent control queues and active Turn leases are never silently evicted)
- **RabbitMQ 4**
- **Node.js** (build time only, for Brotli pre-compression of Wasm static assets)

### Docker Compose Quickstart

From `Kodex/app/cloud-backend/`:

1. Build the runnable Fat JAR first from the `Kodex/` repository root:
   ```bash
   ./gradlew :app-cloud-backend:cloudBackendFatJar
   ```
2. Review and override default credentials in `docker/init-postgres-roles.sql` and environment variables (`KODEX_PG_SUPERUSER_PASSWORD`, `KODEX_PG_PASSWORD`, `KODEX_PG_RO_PASSWORD`, `KODEX_RABBITMQ_PASSWORD`).
3. Start PostgreSQL 17, Redis 7, RabbitMQ 4, and `cloud-backend`:
   ```bash
   cd app/cloud-backend
   docker compose up -d --build
   ```
4. Verify health and readiness:
   ```bash
   curl -fsS http://127.0.0.1:8080/healthz
   curl -fsS http://127.0.0.1:8080/readyz
   ```

> **Note:** `docker-compose.yml` defaults to reverse-proxy mode (`KODEX_TRUSTED_PROXIES`). For direct TLS without an ingress proxy, mount your PEM cert/key and set `KODEX_TLS_CERT`, `KODEX_TLS_KEY`, `KODEX_PORT=8443`, and unset `KODEX_TRUSTED_PROXIES`.

---

## 2. Building Artifacts

Run from the `Kodex/` root directory:

- **Cloud Backend Fat JAR** (includes embedded pre-compressed Wasm UI):
  ```bash
  ./gradlew :app-cloud-backend:cloudBackendFatJar
  # Output: app/cloud-backend/build/libs/kodex-cloud-backend-<version>-all.jar
  ```
- **Native CLI/TUI Frontend (`kodex`)**:
  ```bash
  # Replace <Target> with LinuxX64, MacosArm64, MacosX64, or MingwX64
  ./gradlew :app-cli:linkReleaseExecutableLinuxX64
  # Output: app/cli/build/bin/linuxX64/releaseExecutable/kodex.kexe
  ```
- **Native Client Agent Daemon (`kodex-agent`)**:
  ```bash
  # Replace <Target> with LinuxX64, MacosArm64, MacosX64, or MingwX64
  ./gradlew :app-client-agent:linkReleaseExecutableLinuxX64
  # Output: app/client-agent/build/bin/linuxX64/releaseExecutable/kodex-agent.kexe
  ```

---

## 3. Starting `kodex-cloud-backend serve`

The server refuses to start without either Direct TLS, an explicit `--trusted-proxies` CIDR allowlist, or `--insecure-http` (loopback testing only).

### Option A: Direct TLS (HTTPS + WSS terminated by Netty)

```bash
java -jar kodex-cloud-backend-all.jar serve \
  --host 0.0.0.0 \
  --port 8443 \
  --tls-cert /etc/kodex/tls/fullchain.pem \
  --tls-key /etc/kodex/tls/privkey.pem \
  --public-base-url https://kodex.example.com:8443 \
  --pg-host 127.0.0.1 --pg-port 5432 --pg-database kodex \
  --pg-user kodex_app --pg-password "$KODEX_PG_PASSWORD" \
  --pg-ro-user kodex_sql_ro --pg-ro-password "$KODEX_PG_RO_PASSWORD" \
  --redis-uri redis://127.0.0.1:6379 \
  --rabbitmq-uri "amqp://kodex:${KODEX_RABBITMQ_PASSWORD}@127.0.0.1:5672/"
```

### Option B: Reverse Proxy (Nginx / Caddy / Envoy terminates TLS)

```bash
java -jar kodex-cloud-backend-all.jar serve \
  --host 127.0.0.1 \
  --port 8080 \
  --trusted-proxies 127.0.0.1/32 \
  --public-base-url https://kodex.example.com \
  --pg-host 127.0.0.1 --pg-port 5432 --pg-database kodex \
  --pg-user kodex_app --pg-password "$KODEX_PG_PASSWORD" \
  --pg-ro-user kodex_sql_ro --pg-ro-password "$KODEX_PG_RO_PASSWORD" \
  --redis-uri redis://127.0.0.1:6379 \
  --rabbitmq-uri "amqp://kodex:${KODEX_RABBITMQ_PASSWORD}@127.0.0.1:5672/"
```

Ensure your reverse proxy forwards `X-Forwarded-Proto`, `X-Forwarded-Host`, and WebSocket upgrade headers (`Upgrade`, `Connection`) for `/rpc/v1` and `/agent/v1/connect`.

### Distributed Turn Control & Multi-Instance Architecture

`kodex-cloud-backend serve` runs statelessly across multiple backend instances backed by PostgreSQL 17 + Redis 7 + RabbitMQ 4:

- **Pure-Redis Turn Leases (`RedisTurnStore`)**: Exclusive per-Agent Turn ownership, CAS `TurnState` transitions (`RequestLlm.Streaming`, `RequestLlm.Steered`, `ExecuteTool.*`, `Compacting.*`, `*Cancelling`), replayable streaming buffers, and cooperative `stop()` (`signalCancel`) live in Redis Lua scripts under `--turn-key-prefix` (default `kodex:turn`, env `KODEX_TURN_KEY_PREFIX`). Configure lease/claim TTLs with `--turn-lease-ttl-ms` (`5000`) and `--turn-claim-ttl-ms` (`10000`).
- **Per-Agent Control Queue (`kodex:turn:{<agentId>}:controls`)**: Pending steers (`TurnControl.Steer`), `Resume`, `ClearPending`, and `RevertTo` commands are queued durably in Redis rather than PostgreSQL (`steer_snapshot` is not written to PG). Steer events are committed to PostgreSQL first and acknowledged from Redis only after the PG commit succeeds; `RevertTo` fences writes with PG `revertIfAt` + `cache_nonce` and atomically prunes stale-epoch controls via `pruneControls`.
- **RabbitMQ Competing Workers (`kodex.turn.wakeups`)**: Every backend instance runs a `TurnWakeupWorker` consuming lightweight `TurnWakeupEvent(agentId)` notifications from `kodex.turn.wakeups` with configurable concurrency (`--turn-wakeup-prefetch`, default `8`). Any instance can accept `submit()`, `submitAskUserAnswer()`, `cancelRunningTurn()`, or observe `getRunningTurn()` / `getPendingSteer()` / `runningGroups` without holding a local resident session. Crash-leftover non-await `PendingToolCall`s are never auto-re-executed on `Steer`; only explicit `Resume` or `ClearPending` clears them.
- **Background `TurnWatchdog`**: Each instance runs `TurnWatchdog` every `--turn-watchdog-interval-ms` (default `1000`) using pure-read PostgreSQL inspection (`inspectPostgresAgentSnapshot`, zero resident session loading):
  - **Expired Lease Recovery**: Claims expired ZSET lease entries, conditionally removes legally parked idle Agents, and enqueues idle `TurnControl.Resume` + RabbitMQ wakeup for crashed mid-run Agents.
  - **`AskUser` PostgreSQL Fallback**: Sweeps answered `AskUserSnapshot` entries in PostgreSQL that have no corresponding `event_ask_user` commit yet and idempotently re-enqueues `StableAskUserEvent` into Redis + RabbitMQ so answers survive Redis/MQ outages.
- **Redis Persistence Requirement**: Production deployments MUST configure Redis 7 with `--appendonly yes` (AOF) and `maxmemory-policy noeviction`.

---

## 4. One-Shot `v0.9.x` SQLite Migration (`import-sqlite`)

To migrate an existing local `v0.9.x` SQLite v5 database into an **empty** PostgreSQL target:

```bash
java -jar kodex-cloud-backend-all.jar import-sqlite \
  --sqlite-db /path/to/legacy-kodex.db \
  --environment-id workstation-main \
  --pg-host 127.0.0.1 --pg-port 5432 --pg-database kodex \
  --pg-user kodex_app --pg-password "$KODEX_PG_PASSWORD"
```

- Opens the SQLite file read-only and commits atomically into PostgreSQL.
- Fails safely if the target PostgreSQL database already contains session data.
- Legacy `steer_snapshot` rows are not migrated into PostgreSQL (pending steers live exclusively in Redis control queues); the JSON import report records the count of skipped rows under `skipped_steer_rows`.
- Prints a JSON import report with migrated row counts (including `skipped_steer_rows`).

---

## 5. Issuing & Revoking Tokens and Environments

All token/environment commands connect directly to PostgreSQL (pass `--pg-*` flags or set `KODEX_PG_*` env vars). Plaintext secrets are printed **once** at creation time and stored only as SHA-256 hashes.

### Frontend Client Tokens (`--role frontend`)

Used by Native `kodex` CLI/TUI (`Authorization: Bearer`) and Browser login (`POST /api/v1/auth/login`):

```bash
java -jar kodex-cloud-backend-all.jar token create \
  --label "laptop-cli" \
  --role frontend \
  --expires-days 90
```

### Environment Agent Tokens (`--role agent`)

Strictly bound to one `environment_id` and permitted **only** on `/agent/v1/connect`:

```bash
java -jar kodex-cloud-backend-all.jar token create \
  --label "workstation-linux" \
  --role agent \
  --environment-id env-workstation-linux
```

*(Omit `--environment-id` to auto-generate a UUIDv4 environment ID.)*

### Inspect & Revoke

```bash
# List token metadata (never prints secrets or hashes)
java -jar kodex-cloud-backend-all.jar token list

# Revoke a device token (immediately invalidates Bearer access and derived browser cookies)
java -jar kodex-cloud-backend-all.jar token revoke --id <token_id>

# List registered execution environments
java -jar kodex-cloud-backend-all.jar env list

# Revoke an execution environment and all bound EnvironmentAgent / AgentCli tokens
java -jar kodex-cloud-backend-all.jar env revoke --id <environment_id>
```

Authenticated frontend clients can also inspect or revoke environments over HTTPS:
- `GET /api/v1/environments`
- `POST /api/v1/environments/<environment_id>/revoke` (immediately disconnects the live agent socket and prevents reconnection).

---

## 6. Connecting Clients

### A. Native Client Agent Daemon (`kodex-agent`)

On each machine hosting local workspace execution (outbound-only WSS; no inbound ports required on the workstation):

```bash
# Optional: persist registration to ~/.kodex-agent/agent.yml (0600 permissions)
kodex-agent register \
  --backend-url https://kodex.example.com:8443 \
  --token "$ENV_AGENT_TOKEN" \
  --env-id env-workstation-linux \
  --name "Linux Workstation" \
  --backend-id "<backend_instance_id from /healthz>"

# Start outbound daemon (reads saved agent.yml or explicit flags / KODEX_AGENT_* env vars)
kodex-agent run
```

Or run directly without a config file:
```bash
kodex-agent run \
  --backend-url https://kodex.example.com:8443 \
  --token "$ENV_AGENT_TOKEN" \
  --env-id env-workstation-linux \
  --name "Linux Workstation" \
  --backend-id "<backend_instance_id>"
```

### B. Native CLI / TUI & Desktop Kauri Frontend (`kodex`)

Connect from any terminal or desktop device using a `FrontendClient` token:

```bash
# Terminal UI
kodex tui \
  --backend-url https://kodex.example.com:8443 \
  --token "$FRONTEND_TOKEN"

# Desktop application window (Kauri WebView / Chrome app mode) or local browser loopback bridge
kodex app \
  --backend-url https://kodex.example.com:8443 \
  --token "$FRONTEND_TOKEN"
# Or open the embedded Wasm UI in the system browser via the main-process loopback bridge:
kodex web \
  --backend-url https://kodex.example.com:8443 \
  --token "$FRONTEND_TOKEN"

# Or export environment variables once:
export KODEX_BACKEND_URL="https://kodex.example.com:8443"
export KODEX_BACKEND_TOKEN="$FRONTEND_TOKEN"
kodex session list
```

In `kodex app` / `kodex web` mode, all external Cloud Backend networking, TLS, Bearer device tokens, and reconnection stay strictly inside the native main process; the embedded Wasm WebView only talks to a scoped `127.0.0.1` loopback kRPC bridge protected by a single-use launch ticket, `HttpOnly; SameSite=Strict` cookie, strict `Host`/`Origin` validation, and a loopback-only CSP (`connect-src 'self' ws://127.0.0.1:<port>`).

Inside remote shell commands executed on a Client Agent, the Cloud Backend automatically injects `KODEX_BACKEND_URL`, `KODEX_BACKEND_ID`, `KODEX_AGENT_ID`, and a short-lived `KODEX_BACKEND_TOKEN` (`AgentCliToken`), allowing `kodex agent sql` inside agent shells to query PostgreSQL via `kodex_sql_ro` without touching any local Home database.

### C. Browser Same-Origin Wasm UI

1. Open `https://kodex.example.com:8443/` in a modern browser with WebAssembly support.
2. Enter your `FrontendClient` token at the sign-in screen (`POST /api/v1/auth/login`).
3. The backend sets an `HttpOnly; Secure; SameSite=Lax` cookie (`kodex_session`) and upgrades same-origin `/rpc/v1` WebSocket connections after verifying the `Origin` header (CSWSH protection).
4. Browser sessions have full Session/TUI access; read-only SQL RPCs (`queryAgentSql`, `getAgentSqlSchema`) remain restricted to Bearer credentials (`FrontendClient` / `AgentCliToken`).

---

## 7. Security Notes & Cross-Device `4-06` Acceptance Handoff

### Security Guarantees & Operator Risks

- **Strict Role Separation**: `EnvironmentAgent` tokens are rejected (`403`) on `/rpc/v1`, `/api/v1/auth/login`, and `/api/v1/environments`. `FrontendClient` and `AgentCli` tokens are rejected (`403`) on `/agent/v1/connect`.
- **No Silent Failover or Auto-Replay**: Each session is bound to one `environment_id`. If an agent drops mid-call, the backend returns `FAILED_DISCONNECTED_UNKNOWN_OUTCOME` (`sideEffectsPossible = true`) and never replays the call on reconnect or fails over to another environment.
- **Credential Hygiene**: Always replace default passwords in `docker/init-postgres-roles.sql` and `docker-compose.yml` before exposing the service beyond loopback. Protect `agent.yml` (`0600`) and TLS private keys.
- **Trusted Proxies**: Restrict `--trusted-proxies` strictly to your actual ingress proxy IP/CIDR; otherwise spoofed `X-Forwarded-*` headers could affect OAuth callback URLs or cookie `Secure` flags.
- **Database Transport**: For non-loopback PostgreSQL deployments, enable `--pg-ssl-mode verify-full` with `--pg-ssl-root-cert`.

### Cross-Device `4-06` Handoff Notice

> **Important:** Automated integration tests in this repository (`CloudBackendEndToEndTest`, `CloudRemoteDispatchIntegrationTest`, `CloudOrchestrationEndToEndTest`) verify the real Ktor Netty server, real PostgreSQL 17, Redis 7, RabbitMQ 4, and dual `ClientAgentDaemon` nodes on loopback/local Docker. **Simulated/loopback tests do NOT substitute for physical cross-device acceptance (`4-06`).**

Before marking cross-device acceptance complete, verify on **at least two physical devices** across a real network boundary:

1. Deploy `kodex-cloud-backend` over real HTTPS/WSS with a public CA certificate (for example via Caddy reverse proxy forwarding `X-Forwarded-Proto: https` with `--trusted-proxies` and `--public-base-url https://...`, or Direct TLS).
2. Connect physical **Device A** (`kodex-agent run`) and physical **Device B** (`kodex-agent run`) and verify both appear `Online` in `GET /api/v1/environments` with distinct hostnames, workspaces, and context files.
3. Open the Browser Wasm UI from one device and Native `kodex tui` from another device simultaneously; verify session persistence continuity and independence when one frontend disconnects.
4. Exercise real shell execution, file patching, media read, `kodex agent sql` via injected `AgentCliToken`, cancellation (`CancelCall`), mid-command network drop (no failover / no auto-replay), and live environment revocation (`POST /api/v1/environments/<id>/revoke`).
