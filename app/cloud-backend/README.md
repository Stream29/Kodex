# Kodex Cloud JVM Backend — Deployment & Connection Runbook

This guide covers building, deploying, migrating, and connecting clients to the **Kodex Cloud JVM Backend** (`kodex-cloud-backend`), a Ktor Netty service hosting:

- Direct TLS HTTPS/WSS or reverse-proxy-terminated HTTP/WS
- Pre-compressed same-origin Wasm Web UI (`static/web` stored as `.gz` with streaming identity fallback)
- PostgreSQL 17 persistence (read/write `kodex_app` + read-only `kodex_sql_ro`)
- Redis 7 (`RedisTurnStore` Turn leases, per-Agent control queues, and Redis Streams `kodex:turn:wakeups` competing workers)
- `TurnWatchdog` background reconciliation (expired lease recovery + undelivered `ask_user` PostgreSQL fallback)
- Outbound-only WebSocket Environment Agent hub (`/agent/v1/connect`)
- Authenticated kRPC frontend gateway (`/rpc/v1`)

> **Candidate status:** This runbook describes an undeployed local candidate (`version.txt`: `0.21.2`, pending same-version bump before cutover; PostgreSQL schema `v32` via offline `v29 → v30 → v31 → v32` for email verification & SMTP, SQL query model `v4`). The dual-track compaction write gate has been removed in this local candidate; all providers unconditionally write the new `window_state` format while preserving read compatibility for historical rows. No production rollout or production verification conclusions apply.

---

## 1. Prerequisites

- **Java 25** runtime (or Eclipse Temurin 25 JRE via Docker)
- **PostgreSQL 17** with two least-privilege roles:
  - `kodex_app`: owns schema and application tables
  - `kodex_sql_ro`: strictly read-only role (`default_transaction_read_only = on`) for `kodex agent sql`
- **Redis 7** with **AOF persistence enabled (`--appendonly yes`)** and **`maxmemory-policy noeviction`** (required so per-Agent control queues, wakeup streams, and active Turn leases are never silently evicted)

### Docker Compose Quickstart

From `Kodex/app/cloud-backend/`:

1. Build the runnable Fat JAR first from the `Kodex/` repository root:
   ```bash
   ./gradlew :app-cloud-backend:cloudBackendFatJar
   ```
2. Review and override default credentials in `docker/init-postgres-roles.sql` and environment variables (`KODEX_PG_SUPERUSER_PASSWORD`, `KODEX_PG_PASSWORD`, `KODEX_PG_RO_PASSWORD`).
3. Start PostgreSQL 17, Redis 7, and `cloud-backend`:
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

- **Production Cloud Backend Fat JAR** (includes embedded pre-compressed Wasm UI under `static/web/` and all-platform native CLI archives + `SHA256SUMS.txt` under `static/cli/`):
  ```bash
  ./gradlew :app-cloud-backend:cloudBackendFatJar
  # Output: app/cloud-backend/build/libs/kodex-cloud-backend-<version>-all.jar
  ```
- **Bare Development Cloud Backend Fat JAR** (backend JVM code + version metadata only, no Wasm UI or CLI archives):
  ```bash
  ./gradlew :app-cloud-backend:cloudBackendDevFatJar
  # Output: app/cloud-backend/build/libs/kodex-cloud-backend-<version>-dev.jar
  ```
- **Unified Native Client & Daemon (`kodex`)**:
  ```bash
  # Replace <Target> with LinuxX64, LinuxArm64, MacosArm64, or MingwX64
  ./gradlew :app-cli:linkReleaseExecutableLinuxX64
  # Output: app/cli/build/bin/linuxX64/releaseExecutable/kodex-cli.kexe
  ```

---

## 3. Starting `kodex-cloud-backend serve`

The server refuses to start without either Direct TLS, an explicit `--trusted-proxies` CIDR allowlist, or `--insecure-http` (loopback testing only).

`kodex-cloud-backend` is a control plane, not an execution host. It does not need
the native `kodex` binary or a workspace mount. Remove the former `--working-directory`
flag and `KODEX_WORKING_DIRECTORY` setting when upgrading. An execution machine
must run its own registered native daemon, including when it shares the backend host.
Existing session bindings are preserved. If any historical sessions referenced the
retired built-in environment, bind them to the appropriate daemon before expecting
those sessions to execute; the backend does not infer or rewrite their bindings.

### SSE stream limits

| `serve` option | Environment variable | Default |
| --- | --- | ---: |
| `--sse-max-per-credential` | `KODEX_SSE_MAX_PER_CREDENTIAL` | 192 |
| `--sse-max-per-instance` | `KODEX_SSE_MAX_PER_INSTANCE` | 512 |

- These startup settings count HTTP SSE streams, not TCP connections. They must satisfy
  `0 < per-credential <= per-instance`. A stream takes a slot before its authorization recheck
  and holds it until cleanup. Full quotas return the existing `429 BUSY` before SSE headers,
  without queuing, evicting existing streams, or limiting ordinary requests.
- Jetty allows 256 streams per HTTP/2 connection and retains a separate rate limit on
  unexpected frames and resets. The independent 128 MiB budget
  covers reserved encoded frames, not heap, temporary serialization, or transport buffers.
  The default slow-write timeout is still 15 seconds.
- Business logs distinguish `CredentialFull`, `InstanceFull`, `FrameBudget`, and `SlowWriter`
  via `sseLimit`. With `KODEX_LOG_LEVEL=DEBUG`, the periodic capacity snapshot reports current
  pending/first-frame-written streams and reserved bytes, plus lifetime high-water marks.
  It contains no credential or resource IDs. If both stream quotas are full, the reason is
  `InstanceFull`.
- To revert an explicit limit change, restore the previous values (or remove both overrides
  to restore `192/512`; set `64/256` explicitly for the former limits) on the next authorized restart. Budget for client reconnects during restart.

The opt-in Gradle task `:app-cloud-backend:localSseCapacity` compares `64/256` with `96/320`
over direct TLS on ephemeral loopback ports. For a fresh JVM per case, pass
`--args='HTTP_2 96/320'` (protocol: `HTTP_1_1` or `HTTP_2`, limits: `64/256` or `96/320`).
It does not connect to PostgreSQL, Redis, or an upstream service. Its short, synthetic
load does not establish capacity through a production proxy or browser.

### Optional Email Verification & SMTP

`api` and `all` roles load an instance-level JSON config from `--smtp-config` or `KODEX_SMTP_CONFIG` (`worker` ignores the flag; never mount it on `worker`, `admin`, or `migrate`):

- Explicit Disabled mode: when both `--smtp-config` and `KODEX_SMTP_CONFIG` are absent, `CloudBackendAssembly` selects `EmailVerificationMode.Disabled`. `AU14` previews and `G147` report unavailable; `AU17`, `G148`, `G149`, and email-carrying `AU15` reject with `EMAIL_VERIFICATION_DISABLED` (`409`); email-less `AU15` remains permitted when upstream allows it and never drops a supplied email. Login, unrelated profile edits, password, and Passkey are unaffected. Runtime SMTP failures do not switch modes, and valid issued codes stay submittable.
- Permissions and validation (`SmtpConfig.kt`): specify a strict UTF-8 regular file (max `16 KiB`, `ignoreUnknownKeys = false`, `isLenient = false`) inside a trusted directory — service-account `0400`/`0600`, or a read-only k3s Secret file owned by `root:<non-root-group>` at `0440` matching process primary or supplementary groups (symlinks up to 16 hops staying within the resolved mount directory are allowed). Directory hops must be owned by `root` or the service account, never world-writable, and any group-writable bit must match `root`, the file group, or process groups. Loads re-check `fileKey`, `uid`, `gid`, `mode`, and size with `NOFOLLOW_LINKS`. Missing, unsafe-mode, or invalid files reject startup; startup logs record only `smtpConfigured=<true|false>`. Keep credentials out of argv, ConfigMaps, environment values, config echoes, PG, Redis, logs, exceptions, telemetry, SQL diagnostics, and the admin API.

```json
{
  "host": "<smtp-host>",
  "port": 587,
  "from": "<sender@example.invalid>",
  "username": "<smtp-username>",
  "password": "<smtp-password>",
  "macKey": "<base64-32-byte-random-mac-key>"
}
```

- Transport and limits (`SmtpDelivery.kt`): `macKey` is canonical standard Base64 (44 printable ASCII chars, non-zero) of an independent random 32-byte key. Forced STARTTLS only (system default trust store, `HTTPS` hostname check, SNI for non-IP hosts, `TLSv1.3`/`TLSv1.2` only, AUTH after upgrade; verifies `isSSL`, `AUTH` extension, and `235` reply; `Submitted` requires `250` while not aborted). Plaintext, trust-all certificates, SASL, protocol debug, and automatic retries are forbidden. Each replica caps in-flight deliveries at 4 (`kodex-smtp-*` daemon pool, queue 4, 5s connect/read/write, 15s total wait, direct socket reset on deadline without blocking on `Transport.close()`, slot released only after worker thread exit). During shutdown, `drainApi` stops new reservations and waits up to 15s, aborts active sockets on timeout (unstarted slots return `DeliveryRejected`), waits up to 2s grace, and shuts down executors once drained. Client wait for the two invite writes matches `W` at 30s (`invitationWriteTimeoutMs = 30_000`).
- Consistency, rotation, and recovery: all API replicas must share identical SMTP config, `macKey`, and Redis `commandAdmissionNamespace` / `turnKeyPrefix`. Stop traffic to switch configs or rotate keys; rotating `macKey` clears `email_challenges` without clearing `email_send_limits`. `DeliveryUnknown`, crashes, and drain timeouts never auto-resend: reconcile `AU15` via session probe, login, or invitation recheck, and account binding via `GET /api/access/email`. To disable SMTP after writes resume on `v32`, remove `--smtp-config` and `KODEX_SMTP_CONFIG` from **all** API replicas together under stopped traffic and verify `Disabled` mode (do not mix modes or downgrade the database).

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
  --redis-uri redis://127.0.0.1:6379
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
  --redis-uri redis://127.0.0.1:6379
```

Ensure your reverse proxy forwards `X-Forwarded-Proto`, `X-Forwarded-Host`, and WebSocket upgrade headers (`Upgrade`, `Connection`) for `/rpc/v1` and `/agent/v1/connect`.

### Distributed Turn Control & Multi-Instance Architecture

`kodex-cloud-backend serve` runs statelessly across multiple backend instances backed by PostgreSQL 17 + Redis 7:

- **Pure-Redis Turn Leases (`RedisTurnStore`)**: Exclusive per-Agent Turn ownership (`TurnLeaseState(turnId, cancelling)`), replayable streaming buffers, and cooperative `stop()` (`signalCancel`) live in Redis Lua scripts under `--turn-key-prefix` (default `kodex:turn`, env `KODEX_TURN_KEY_PREFIX`). Configure lease/claim TTLs with `--turn-lease-ttl-ms` (`5000`) and `--turn-claim-ttl-ms` (`10000`).
- **Per-Agent Control Queue (`kodex:turn:{<agentId>}:controls`)**: Pending steers (`TurnControl.Steer`) and `TurnControl.Resume` commands are queued durably in Redis rather than PostgreSQL (`steer_snapshot` is not written to PG). Steer events are committed to PostgreSQL first and acknowledged from Redis only after the PG commit succeeds; `revertTo` fences writes with PG `expectedRevertClock` and atomically prunes prior-revert-clock controls via `pruneControls`.
- **Redis Streams Competing Workers (`<turn-key-prefix>:wakeups`)**: Every backend instance runs a `TurnWakeupWorker` consuming lightweight `agent_id` notifications via `XREADGROUP` / `XAUTOCLAIM` with configurable concurrency (`--turn-wakeup-prefetch`, default `8`). Any instance can accept `submit()`, `submitAskUserAnswer()`, `cancelRunningTurn()`, or observe `getRunningTurn()` / `getPendingSteer()` / `runningGroups` without holding a local resident session. Crash-leftover non-await `PendingToolCall`s are never auto-re-executed on `Steer`; only explicit `Resume` clears them.
- **Background `TurnWatchdog`**: Each instance runs `TurnWatchdog` every `--turn-watchdog-interval-ms` (default `1000`) using pure-read PostgreSQL inspection (`inspectPostgresAgentSnapshot`, zero resident session loading):
  - **Expired Lease Recovery**: Claims expired ZSET lease entries, conditionally removes legally parked idle Agents, and atomically enqueues idle `TurnControl.Resume` + Redis Stream wakeup for crashed mid-run Agents.
  - **`AskUser` PostgreSQL Fallback**: Sweeps answered `AskUserSnapshot` entries in PostgreSQL that have no corresponding `event_ask_user` commit yet and idempotently re-enqueues `StableAskUserEvent` into Redis (atomically emitting a wakeup if idle) so answers survive Redis outages.
- **Redis Persistence Requirement**: Production deployments MUST configure Redis 7 with `--appendonly yes` (AOF) and `maxmemory-policy noeviction`.
- **Candidate Redis Key Prefixes**: This candidate namespaces ephemeral spaces with `v30`: `${turnKeyPrefix}:env-terminal:v30`, `kodex:env-connect:<namespace>:v30`, `<namespace>:agent-cli:v30:`, and `<namespace>:env:v30`. Drain old ephemeral credentials, leases, and connect grants and switch senders and receivers together; do not `FLUSH` Redis.

### Offline Schema Migration (`v29 → v30 → v31 → v32`)

Empty schemas initialize directly to `v32` via `kodex-cloud-backend migrate`, and re-running `migrate` on `v32` is verify-only. Automatic upgrade of any non-empty older schema (including `v31` and offline intermediate `v30`) is disabled. Historical migration files (`v22–v28`, including the early `v22 → v23` planning draft) are retained unchanged in `scripts/maintenance/`.

Stop writes, drain in-flight work (including API SMTP delivery slots), back up the database with an authorized `BYPASSRLS`/superuser role (`FORCE RLS` rejects an ordinary owner without `BYPASSRLS`), verify an isolated restore, and run sequential offline upgrades with the matching release tree (never copy a single script out of the repo tree):

1. **`v29 → v30` (system UUID `tenant_id`/`user_id`, `username`, optional `email`, validated `display_name`)** — see `scripts/maintenance/v29-to-v30.md`. Covers 27 identity FKs (including v27 `catalog_owner_revision`) and 30 mandatory tables plus optional `subagent_directory`:
   ```bash
   psql "$OWNER_DSN" -X -v ON_ERROR_STOP=1 -1 \
     -v target_schema=public \
     -v app_role=kodex_app \
     -v read_only_role=kodex_sql_ro \
     -f scripts/maintenance/v29-to-v30.sql
   ```
   Pass optional `-v login_map_json='[...]'` when defaults (lowercased trimmed old `user_id`, `email = NULL`, existing valid `display_name` or `username`) conflict or need emails; it must cover every row including `deleting_at IS NOT NULL` and accepts no new UUIDs. Re-running on `v30` is verify-only.
2. **`v30 → v31` (revert clock key rename across history, `agent_frozen_outcomes`, `pending_events`, and unclaimed `pg_wakeup_outbox`)** — see `scripts/maintenance/v30-to-v31.md` (Python 3.9+ stdlib + `psql`, no third-party dependencies):
   ```bash
   # Read-only preflight (always rolls back; exit 2 blocks on claimed outbox or unquarantined recoverable dead letters)
   python3 scripts/maintenance/v30-to-v31.py \
     --target-database "$DB" \
     --target-schema "$SCHEMA" \
     --pg-host "$PGHOST" --pg-port "$PGPORT" --pg-user "$OWNER_USER" \
     --redis-now-ms "$STOPPED_REDIS_MS" \
     --report-json "$REPORT_DIR/v31-preflight.json"

   # Single-transaction apply (add --quarantine-dead-letter-ids only after manual review)
   python3 scripts/maintenance/v30-to-v31.py \
     --target-database "$DB" \
     --target-schema "$SCHEMA" \
     --pg-host "$PGHOST" --pg-port "$PGPORT" --pg-user "$OWNER_USER" \
     --redis-now-ms "$STOPPED_REDIS_MS" \
     --batch-size 200 \
     --lock-timeout 30s \
     --statement-timeout 420s \
     --idle-in-tx-timeout 120s \
     --apply \
     --report-json "$REPORT_DIR/v31-apply.json"
   ```
   Exit `3` indicates `outcome_unknown`: keep writes stopped, check `schema_version` on a fresh connection, and do not blindly rerun. When chaining to `v32`, do not start `v31` services here.
3. **`v31 → v32` (email verification timestamp, challenges, send limits, private-table isolation)** — see `scripts/maintenance/v31-to-v32.md`. Adds nullable `users.email_verified_at`, private `email_challenges`, and private `email_send_limits` (revoked from `PUBLIC` and `kodex_sql_ro`, excluded from `--schema`; `app_role` gets `SELECT, UPDATE` on `users.email_verified_at` and `SELECT, INSERT, UPDATE, DELETE` on both new tables; Worker/All `PostgresAuthTokenStore.runExpiryCleanup` cleans expired rows every 5 minutes in batches of 500 up to 100 batches per tick). Run with the full release tree so `\ir` resolves `cloud-v29-isolation.sql`, `cloud-v29-verify.sql`, and `cloud-v32.sql`:
   ```bash
   psql "$OWNER_DSN" -X -v ON_ERROR_STOP=1 -1 \
     -v target_schema=<schema> \
     -v app_role=<app-role> \
     -v read_only_role=<ro-role> \
     -v lock_timeout='30s' \
     -v statement_timeout='420s' \
     -f scripts/maintenance/v31-to-v32.sql
   ```
   Pass `-v app_role=` for owner-only deployments (`read_only_role` defaults to empty; `kodex_sql_ro` is always revoked and verified if present). Re-running on `v32` is strictly verify-only. If the result is unknown after a disconnect, keep writes stopped, verify the original transaction ended, and inspect `schema_version` on a fresh connection before acting. Run target `v32` `kodex-cloud-backend migrate` (verify-only) and verify SQL model `v4` plus denial of `email_challenges`, `email_send_limits`, and `users.email_verified_at` for `kodex_sql_ro`. Before writes resume, roll back only by restoring the verified backup from the original stopped source point together with matching previous workloads; after writes resume, do not downgrade `schema_version` — fix forward on `v32`.

---

## 4. Issuing & Revoking Tokens and Environments

All token/environment commands connect directly to PostgreSQL (pass `--pg-*` flags or set `KODEX_PG_*` env vars). Plaintext secrets are printed **once** at creation time and stored only as SHA-256 hashes.

### Frontend Client Tokens (`--role frontend`)

Used by Native `kodex` CLI (`Authorization: Bearer`) and Browser login (`POST /api/v1/auth/login`):

```bash
java -jar kodex-cloud-backend-all.jar token create \
  --login alice \
  --label "laptop-cli" \
  --role frontend \
  --expires-days 90
```

### Environment Agent Tokens (`--role agent`)

Strictly bound to one `environment_id` and permitted **only** on `/agent/v1/connect`:

```bash
java -jar kodex-cloud-backend-all.jar token create \
  --login alice \
  --label "workstation-linux" \
  --role agent \
  --environment-id env-workstation-linux
```

Use an existing environment owned by this user. For a tenant environment, specify `--scope tenant` and a tenant Owner's `--login` (username or email). Register a new environment through device approval or a connect command.

### Inspect & Revoke

```bash
# List token metadata (never prints secrets or hashes)
java -jar kodex-cloud-backend-all.jar token list --login alice

# Revoke a device token (immediately invalidates Bearer access and derived browser cookies)
java -jar kodex-cloud-backend-all.jar token revoke --login alice --id <token_id>

# List registered execution environments (owner prints scope: user|tenant|platform)
java -jar kodex-cloud-backend-all.jar env list --login alice

# Revoke an execution environment in PostgreSQL (bounded detection by running backend via periodic PG re-verification)
java -jar kodex-cloud-backend-all.jar env revoke --login alice --id <environment_id>
```

Authenticated `FrontendClient` operators inspect and manage environments over `/rpc/v1` (`GlobalRpc`):
- `GlobalRpc.getEnvironments` / `GlobalRpc.getEnvironmentsFlow` — registered daemon environments and their live status; inventory can be empty.
- `GlobalRpc.revokeEnvironment(environmentId)` — **immediate live disconnect** of the active agent socket, immediate revocation of in-memory `AgentCli` credentials bound to that environment, and persistent revocation in PostgreSQL.
- Admin CLI `env revoke` / `token revoke` writes directly to PostgreSQL; active persistent frontend and daemon sockets are detected and disconnected on the running backend's bounded periodic PG re-verification interval (default `5s`).

---

## 6. Connecting Clients

### A. Native Client Agent Daemon (`kodex daemon`)

On each machine hosting local workspace execution (outbound-only WSS; no inbound ports required on the workstation):

```bash
# Approve registration in a browser and save the `daemon` section to ~/.kodex/auth.yml (0600).
# Use --login USERNAME_OR_EMAIL --password for a hidden terminal prompt,
# --login USERNAME_OR_EMAIL --file <path> for a regular password file,
# or --token for a preissued environment token.
kodex daemon register \
  --backend-url https://kodex.example.com:8443 \
  --env-id env-workstation-linux \
  --name "Linux Workstation" \
  --backend-id "<backend_instance_id from /healthz>"

# Start outbound daemon (reads ~/.kodex/auth.yml, KODEX_AUTH_CONFIG / --config, or KODEX_AGENT_* env vars)
kodex daemon run
```

Or run directly without a config file using environment variables for connection credentials:
```bash
export KODEX_AGENT_BACKEND_URL="https://kodex.example.com:8443"
export KODEX_AGENT_TOKEN="$ENV_AGENT_TOKEN"
kodex daemon run \
  --env-id env-workstation-linux \
  --name "Linux Workstation" \
  --backend-id "<backend_instance_id>"
```

### B. Native CLI (`kodex`)

Sign in from a terminal or desktop device to obtain a `FrontendClient` token. `config login` accepts browser approval, a hidden password prompt (`--login <USERNAME_OR_EMAIL> --password`), a regular password file (`--login <USERNAME_OR_EMAIL> --file <path>`), or a preissued `--token` (mutually exclusive with `--login`, `--password`, and `--file`). `config status` displays `display_name`, `username`, `tenant_name`, and `role` without printing tokens or internal UUIDs. Auth endpoints enforce `X-Kodex-Protocol`; version mismatches fail with HTTP `426` and an upgrade message without replaying writes. Runtime CLI commands resolve credentials from environment variables (`KODEX_BACKEND_URL` / `KODEX_BACKEND_TOKEN`) or saved `~/.kodex/auth.yml` (`--config` / `KODEX_AUTH_CONFIG`), with tokens scoped to their backend URL.

```bash
# Sign in via browser approval, or use a hidden password prompt on a headless terminal.
kodex config login --backend-url https://kodex.example.com:8443
# Alternatively:
kodex config login --backend-url https://kodex.example.com:8443 --login alice --password

# Client credentials are saved to ~/.kodex/auth.yml (0600).
kodex config status

# Run CLI commands using saved auth.yml (open the backend URL in a browser for interactive sessions)
kodex session list

# Clear saved client credentials (retains any daemon registration in auth.yml)
kodex config logout

# Or configure via environment variables without writing auth.yml:
export KODEX_BACKEND_URL="https://kodex.example.com:8443"
export KODEX_BACKEND_TOKEN="$FRONTEND_TOKEN"
kodex session list
```

Run `kodex config login` to obtain or refresh CLI credentials; full-screen `kodex tui` has been retired (exit `2`). Password and device authorization require HTTPS except for an explicitly local loopback backend.

Inside daemon `spawn_terminal` shells, Kodex automatically injects `KODEX_BACKEND_URL`, `KODEX_BACKEND_ID`, `KODEX_AGENT_ID`, `KODEX_INVOCATION_ID`, and a connection-bound in-memory `KODEX_BACKEND_TOKEN` (`AgentCli`, prefix `kdx_cli_`, zero PG token churn, immediately revoked on host/session close, session delete, environment revocation, or connection generation supersession). `AgentCli` access is governed by the authorization matrix. Agent-scoped operations use the bound `(agentId, invocationId)`; `kodex agent sql` instead uses the public read-only query model. For ACP session history onboarding, use `kodex agent sql` to read `agent_timeline_preview_view`.

### C. Browser Same-Origin Wasm UI

1. Before serving public traffic, provision a tenant and its first Owner via the email-less path: `kodex-cloud-backend user init --tenant-name <tenant-name> --username <username> --display-name <display-name>` (plus `--pg-*` or `KODEX_PG_*`; `UserInitCommand` accepts no `--email` and passes `email = null`). Both `tenant_id` and `user_id` are assigned as lowercase canonical UUIDs by the database; users bind and verify an email address later under account settings (`G147–G149`) once SMTP is enabled. The command prompts for a hidden password or reads one line with `--password-stdin`. `PostgresAdminStore.kt` likewise omits `email`.
2. Open `https://kodex.example.com:8443/` in a modern browser with WebAssembly support. Sign in with your username (or email, if configured) and invite other members from tenant settings. Invite links open `/invite` with the token in the URL fragment:
   - `AU14` (`POST /api/v1/auth/invitations/lookup`, `Origin` required) returns `tenantName`, `role`, `expiresAt`, and `emailVerificationEnabled` (no tenant or user IDs).
   - `AU17` (`POST /api/v1/auth/invitations/email-code`, `Origin` required, `W`/`NeverReplay`, `X-Kodex-Command-Nonce`, rejects any explicit `Authorization` header or active session) requests a verification code for a pending invitation and target email (`EMAIL_VERIFICATION_DISABLED` / `409` when SMTP is disabled).
   - `AU15` (`POST /api/v1/auth/invitations/accept`, `Origin` required, `W`/`NeverReplay`, `X-Kodex-Command-Nonce`, rejects any explicit `Authorization` header or active session) accepts `token`, `username`, optional `email` + required-when-email-set `emailCode`, `displayName`, and `password`, creating the account and browser session in a single transaction.
   - `AU01–AU17` enforce a unique `X-Kodex-Protocol` before reading the request body or authenticating; missing, duplicate, or mismatched versions return `426 UPGRADE_REQUIRED`. `AU17` and `AU15` validate `X-Kodex-Protocol` → `Origin` → no `Authorization` / no active session → bounded body read → `admitFirstCommand` (`X-Kodex-Command-Nonce`), and execute with `admission.runAnonymous(cancelWithCaller = false)` so caller disconnect cancels only the wait.
   - Account email routes `G147–G149` (`GET /api/access/email`, `POST /api/access/email/code`, `POST /api/access/email/confirm`) are explicitly approved account-security exceptions: `OperatorCookie`/`OperatorBearer` only, rejecting `AgentCli` and `EnvironmentAgent`, excluded from `/api/cli`, enforcing `X-Kodex-Protocol`, Cookie same-origin/CSRF, `requiresExpectedSubject`, and `W`/`NeverReplay` on the two writes.
3. Browser password, invitation acceptance, and fallback `FrontendClient` token login all set an `HttpOnly; SameSite=Strict` cookie (`kodex_session`, also `Secure` on HTTPS). The backend verifies `Origin` before upgrading cookie-authenticated `/rpc/v1` WebSockets.
4. Browser sessions have full operator Web workbench access, but browser cookies cannot call the read-only SQL operations `queryAgentSql` (`G46`) and `getAgentSqlSchema` (`G47`). Both operations accept operator `FrontendClient` bearer tokens and active `AgentCli` bearer tokens.
5. `kodex-cloud-backend user reset-password --login alice` (username or email, plus `--pg-*` or `KODEX_PG_*`) replaces that user's password and revokes only their browser sessions. It does not revoke CLI or daemon device tokens.
6. Register a passkey under **Settings → Access / Security** while connected directly to the backend in a browser. Existing credentials retain their stored handle bytes; new registrations advertise `name = username` and `displayName = display_name` with an opaque handle. Passkeys use the public hostname as their RP ID, so configure `--public-base-url` when serving through a reverse proxy and use the same hostname for subsequent sign-in.

Device authorization uses a five-minute approval code. Compare it with the code shown by the client and approve only sign-ins you initiated. The credential is minted on the first successful poll after approval; an approval that expires unclaimed leaves no active token.

---

## 7. Security Notes & Cross-Device `4-06` Acceptance Handoff

### Security Guarantees & Operator Risks

- **Strict Role Separation & Default-Deny kRPC**: `EnvironmentAgent` tokens are rejected (`403`) on `/rpc/v1`, `/api/v1/auth/login`, and `/api/v1/auth/session`. `AgentCli` credentials are rejected (`403`) on `/agent/v1/connect`, `/api/v1/auth/login`, and `/api/v1/auth/session`, and are strictly confined by the default-deny kRPC matrix on `/rpc/v1`. `FrontendClient` tokens are rejected (`403`) on `/agent/v1/connect`.
- **No Silent Failover or Auto-Replay**: Each session is bound to one `environment_id`. If an agent drops mid-call, the backend returns `FAILED_DISCONNECTED_UNKNOWN_OUTCOME` (`sideEffectsPossible = true`) and never replays the call on reconnect or fails over to another environment.
- **Credential Hygiene**: Always replace default passwords in `docker/init-postgres-roles.sql` and `docker-compose.yml` before exposing the service beyond loopback. Protect `~/.kodex/auth.yml` (`0600`) and TLS private keys.
- **Trusted Proxies**: Restrict `--trusted-proxies` strictly to your actual ingress proxy IP/CIDR; otherwise spoofed `X-Forwarded-*` headers could affect OAuth callback URLs or cookie `Secure` flags.
- **Database Transport**: For non-loopback PostgreSQL deployments, enable `--pg-ssl-mode verify-full` with `--pg-ssl-root-cert`.

### Cross-Device `4-06` Handoff Notice

> **Important:** Automated integration tests in this repository (`CloudBackendEndToEndTest`, `CloudRemoteDispatchIntegrationTest`, `CloudOrchestrationEndToEndTest`) verify the real Ktor Netty server, real PostgreSQL 17, Redis 7, RabbitMQ 4, and dual `ClientAgentDaemon` nodes on loopback/local Docker. **Simulated/loopback tests do NOT substitute for physical cross-device acceptance (`4-06`).**

Before marking cross-device acceptance complete, verify on **at least two physical devices** across a real network boundary:

1. Deploy `kodex-cloud-backend` over real HTTPS/WSS with a public CA certificate (for example via Caddy reverse proxy forwarding `X-Forwarded-Proto: https` with `--trusted-proxies` and `--public-base-url https://...`, or Direct TLS).
2. Connect physical **Device A** (`kodex daemon run`) and physical **Device B** (`kodex daemon run`) and verify both appear `Online` via `GlobalRpc.getEnvironments` with distinct hostnames, workspaces, and context files.
3. Open the Browser Wasm UI from two browsers or devices simultaneously (and run ordinary `kodex` CLI commands from a terminal); verify session persistence continuity and independence when one frontend disconnects.
4. Exercise real shell execution, file patching, media read, host-bound `AgentCli` subagent/ask/schedule/MCP CLI commands, cancellation (`CancelCall`), mid-command network drop (no failover / no auto-replay), and live environment revocation (`GlobalRpc.revokeEnvironment`).
