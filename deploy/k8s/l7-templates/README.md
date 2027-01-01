# Fixed ZD36 L7 Caddyfile Stage Templates (`caddy:2.11.7-alpine`)

Only these three audited templates may be rendered into `ConfigMap/kodex-l7` (`data.Caddyfile`)
during a ZD36 serial rolling upgrade. Do not hand-edit live `Caddyfile` fragments or invent
alternate matchers, protocol aliases, or cross-slot retries.

## Fixed Template Variables

Validate every variable before rendering and reject any unrendered `__...__` token:

| Placeholder | Templates | Strict format | Meaning |
| --- | --- | --- | --- |
| `__L7_GENERATION__` | `b-only`, `dual-route`, `a-only` | `^[A-Za-z0-9._-]{1,64}$` | Unique monotonic generation token for this release stage (e.g. `rel-0.23.10-dual-route`) |
| `__SOURCE_VERSION__` | `b-only`, `dual-route`, `a-only` | `^[0-9]+\.[0-9]+\.[0-9]+$` (or `none` in steady `a-only`) | Exact source release version `S` (`Kodex/version.txt`) |
| `__TARGET_VERSION__` | `b-only`, `dual-route`, `a-only` | `^[0-9]+\.[0-9]+\.[0-9]+$` (`T > S`) | Exact target release version `T` (`Kodex/version.txt`) |
| `__BRIDGE_DEADLINE_EPOCH__` | `dual-route` only | `^[1-9][0-9]{9,11}$` | Fixed UTC Unix epoch seconds (`now_utc + 600`) frozen **before** first submitting `dual-route` (includes kubelet projection time) |

## Stage Progression and Probe Contract

1. **`b-only.Caddyfile`**:
   - Active while slot `A` (`kodex-api`) drains `A2S -> A1S`, rolls `A1` (`maxSurge=1, maxUnavailable=0`) from `S -> T`, and scales to `A2T`.
   - Routes `@ecs`, `@compat`, and internal `@probe` exclusively to `kodex-bridge-headless` (`B`, running `S`), so `A` receives zero L7 traffic during rollout and L7 readiness tracks the sole active serving slot `B`.
2. **`dual-route.Caddyfile`** (activate **only** after `A2T` is Ready and verified per Pod):
   - Routes `@probe` (`GET /healthz`, `GET /readyz` from `kodex-probe` / kubelet) to `A` (`kodex-api-headless`).
   - Applies the exact §2B edge routing matrix for `@ecs` and `@compat`:
     - `/api` and `/api/*` (auth, redeem, Push, JSON, files, SSE, and unmatched `/api/*` paths): **only** when `int({time.now.unix}) < __BRIDGE_DEADLINE_EPOCH__` and the single merged `X-Kodex-Protocol` value equals exact `S` → `B`; all others (`T`, missing, empty, duplicate, comma-list, unknown, post-deadline) → `A` with original headers intact (`A`'s protocol gate rejects mismatches with `426 UPGRADE_REQUIRED` before auth/body read).
     - `/agent/v1/connect` (WebSocket upgrade) and public `/healthz`: when `int({time.now.unix}) < __BRIDGE_DEADLINE_EPOCH__` and either exact single merged `X-Kodex-Protocol == S` **or** truly absent header (`header !X-Kodex-Protocol`) → `B`; empty present header, `T`, duplicate, list, unknown, or post-deadline → `A`.
     - `/agent/v1/file-transfers*`, `/agent/v1/terminals/*/report/v2`, `/agent/v1/terminals/*/report`, `/auth/device`, `/oauth/mcp/callback`, `/`, SPA, SW, `/asset-manifest.json`, `/version.txt`, `/connect.sh`, `/connect.ps1`, `/downloads/cli/manifest.json`, `/downloads/cli/*`, and public `/readyz` → **always `A`**.
   - At and after `__BRIDGE_DEADLINE_EPOCH__`, CEL `int({time.now.unix}) < __BRIDGE_DEADLINE_EPOCH__` automatically stops selecting `B` and falls through to `A`.
3. **`a-only.Caddyfile`**:
   - Active after the dual-route deadline (and before retiring `B`) and as the steady-state profile embedded in `deploy/k8s/kodex-l7.yaml`.
   - Routes `@ecs`, `@compat`, and internal `@probe` exclusively to `A` (`kodex-api-headless`).

## Pre-Apply Validation and Live Verification Gate

- Keep `admin off` and zero `exec` in `kodex-l7`. `Deployment/kodex-l7` runs `caddy run --config /etc/caddy/Caddyfile --adapter caddyfile --watch` against a single-file directory ConfigMap projection (`items: [{key: Caddyfile, path: Caddyfile}]`, never `subPath`).
- Before writing any rendered stage to `ConfigMap/kodex-l7`, produce loadability evidence with the pinned `caddy:2.11.7-alpine` image digest from `deploy/k8s/kodex-l7.yaml` (offline `caddy adapt --config <rendered> --adapter caddyfile` and `caddy validate --config <rendered> --adapter caddyfile` using a disposable matching TLS pair).
- Never assume ConfigMap update or volume projection means Caddy applied the new stage. Caddy `--watch` can exit on read errors and does not retry identical bytes after an apply failure.
- After each ConfigMap update, query the restricted internal `GET /healthz` and `GET /readyz` probe endpoints (never exposed on `@ecs` or `@compat`) and verify all five headers match the newly submitted stage:
  - `X-Kodex-L7-Stage` (`b-only` | `dual-route` | `a-only`)
  - `X-Kodex-L7-Generation`
  - `X-Kodex-L7-Source-Version`
  - `X-Kodex-L7-Target-Version`
  - `X-Kodex-L7-Bridge-Deadline` (`0` outside `dual-route`, exact epoch in `dual-route`)
- Also confirm `kodex-l7` Pod UID stability and actual dispatch to the expected slot (`B` or `A`) before advancing. On mismatch, clock anomaly, or uncertain apply: raise alert, preserve both slots, lock the release ticket, prioritize closing the old route to `B` on clock fault, and recover only from verified configuration under separate approval.
- Reloading Caddy may disconnect active WebSockets; account for reconnects within `kodex-l7`'s `128Mi` memory limit and single-API reconnect budget.
