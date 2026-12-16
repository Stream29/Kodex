# Direct Jetty on macOS: v9 ingress is a cutover blocker

**Do not start the live window on the observed 0.14.4 deployment.** The
KeepAlive service `io.github.stream29.kodex.cloud-backend` owns `*:8443`
directly. No independent request gate was identified. Leave `close_ingress`
and `verify_closed` unconfigured so preflight refuses this site.

At `2ad3af421`, `CloudBackendServerImpl.kt:283` starts Jetty with HTTP/2,
and `:352` mounts CLI, RPC and environment WebSocket routes. An existing
TLS connection can carry another HTTP/2 stream or HTTP/1.1 keep-alive request.
Blocking new TCP connections, moving DNS or checking that a fresh connection
fails cannot establish request closure. Dropping established connections
also interrupts active transfers and environment control channels.
`CloudBackendMain.kt:495` ties admission to shutdown; the shutdown path
(`CloudBackendServerImpl.kt:480`) stops consumers, drains sessions, closes
the hub and stops Jetty. It is not a reversible request gate.

At `fbac0e98d`, `site-v11.py:80` needs an independent probe **before**
drain. `watch-v11.py:115` waits for drain before unloading writers; then
`site-v11.py:159` probes again, including before backup. A flag in the old
JVM alone cannot cover restart, rollback or the second probe. The schedules
lock only fences claims. A successful process exit, an absent listener, a
marker file or zero active leases is not proof of ingress closure.

## Isolated rehearsal only

`ingress-v11.conf` is a standalone macOS Apache 2.4 configuration, **not**
an include for the system service. It uses the event MPM, TLS with ALPN,
`mod_http2`, `mod_rewrite` and `mod_proxy_http` including WebSocket upgrades.
The only listener is a temporary `127.0.0.1` high port; the fixture backend
has only a private Unix socket. `GATE` is the private directory, `PORT` the
listener port and `MARK` a per-instance random response marker, not a secret.
Absent `GATE/open`, each request gets a local 503 with that marker and
`Cache-Control: no-store`. No restart or reload is needed to change state.

Run unprivileged from the checkout with Node 24, `/usr/sbin/httpd` and
`/opt/homebrew/opt/openssl@3/bin/openssl`. Only the drill needs the project's
`ws` dependency (`kotlin-js-store/yarn.lock`); for an existing Yarn v6 cache:

```sh
export NODE_PATH="$HOME/Library/Caches/Yarn/v6/npm-ws-8.21.0-012e413fc07429945121b0c153158c4343086951-integrity/node_modules"
node scripts/maintenance/ingress-v11-drill.mjs
```

The drill creates a temporary self-signed leaf certificate, trusts it only
in its own clients, starts a private backend and a foreground `httpd -X`
with its own PID/log paths, and removes them on exit. It first verifies
default denial, then opens its fixture once. A separate client holds an H2
event stream, an HTTP/1.1 keep-alive connection and a WSS echo session across
the two driver calls. It checks the same-session H2 and H1 denials, backend
request counts, stream completion, WSS echo after close, normal WSS shutdown
and a rejected new upgrade. It also tests closure across backend exit, proxy
restart and backend restart; no listener, a generic upstream error, a missing
receipt and a reopened gate must not pass `verify_closed`.

### Site argv contract for the isolated fixture

Use absolute paths to the Node executable, driver and the **same** private
fixture directory (not the supervisor's working directory). The following
is an argv shape, not a live site file. The drill constructs the paths itself.

```json
{
  "close_ingress": ["/absolute/bin/node", "/absolute/scripts/maintenance/ingress-v11.mjs", "close_ingress", "/tmp/kodex-ingress-EXAMPLE"],
  "verify_closed": ["/absolute/bin/node", "/absolute/scripts/maintenance/ingress-v11.mjs", "verify_closed", "/tmp/kodex-ingress-EXAMPLE"]
}
```

The directory must be owner-only and contain `endpoint.json` (`port` and
`mark`), `cert.pem`, `key.pem` and `backend.sock` as created by the drill.
The watcher supplies `FREEZE_ID` (32 lowercase hex characters). Serialize
these calls with one owner. `close_ingress` requires a working open baseline,
removes `open`, then verifies reused connections plus fresh connections.
Only success writes `closed`, bound to this freeze, marker and port.
`verify_closed` independently connects over TLS and checks marked 503s for
health, a POST probe and the agent path; neither the file nor a connection
failure suffices. A 503 may close HTTP/1.1 **after** the denied request.

For a verified closure, explicitly run the same argv with `reopen` and the
same `FREEZE_ID` only after the backend is approved. The driver checks the
private fixture's health, renames `closed` to `open`, then requires both
protocols to succeed. A failed probe restores the fence. Never invoke reopen
from a failure handler. On interruption, timeout (124), missing receipt or
other nonzero exit, do not proceed or manufacture a receipt: inspect actual
state outside the driver, discard the isolated fixture and repeat the drill.

### Isolated 0.14.4 release observation (2026-12-16)

The separate release checkout was at `2ad3af4218afc8c9359ee755bfb304e615bb45ae`.
The existing `kodex-cloud-backend-0.14.4-all.jar` had SHA-256
`8e0ca341d3443284c103ad816b566aa7622c52ee8a8b352a3f4a75d4f5f69f5e`.
Java 25 ran its normal `serve` command with empty temporary PG17 and Redis,
an isolated home, no inherited site settings and four ephemeral loopback
ports. PostgreSQL `public.schema_version` returned 9. `/readyz` reported
`business_protocol=0.14.4`, PostgreSQL, Redis and turn wakeup worker ready.

The v9 connector is TCP, not the fixture's Unix socket. The isolated run used
`--host 127.0.0.1 --port J --trusted-proxies 127.0.0.1/32 --public-base-url https://127.0.0.1:P`
with private Jetty port J and temporary Apache TLS port P. Only the temporary
copy of `ingress-v11.conf` changed: `ProxyPass` targeted `http://127.0.0.1:J/`
and Apache set `X-Forwarded-Proto=https`, `X-Forwarded-Host=127.0.0.1:P`,
`X-Forwarded-Port=P` and `X-Forwarded-For=127.0.0.1` for the local client.
These fixed values describe this isolated run only.

| Anonymous request through Apache | Open | Closed |
| --- | --- | --- |
| `GET /readyz` | 200 | marked 503 |
| `GET /api/v1/auth/session` | 200 | marked 503 |
| `GET /agent/v1/connect` | 401 | marked 503 |
| `GET /agent/v1/file-transfers/isolated` | 401 | marked 503 |

`close_ingress` checked the next H2 stream and reused H1 socket; separate
`verify_closed` processes succeeded with Jetty running and after it exited.
**Direct loopback `/readyz` still returned 200 while the gate was closed.**
This demonstrates independent closure at Apache and the remaining local
access path. It does not establish exclusive ingress. The socket-only `reopen`
operation, long streams and authenticated completion flows were not exercised
against this JAR. All four services and temporary files were removed.

### What this does not qualify

* The checked-in fixture uses a Unix socket. For v9 TCP, isolate the upstream
  from all other callers before trusting the proxy peer. An IP allowlist alone
  cannot distinguish local processes. In `TrustedProxy.kt:74,102,153,175,213`,
  the trusted peer supplies the observed scheme and authority; public base URL
  sets the expected origin, not the observed one. Replace forwarded values at
  the edge with the validated authority, scheme, port and actual client IP.
  Preserve Host, Origin, protocol/CSRF headers and Authorization.
  `CloudBusinessAuthentication.kt:75,130` separates bearer and cookie access
  and checks the browser origin and CSRF protocol. The anonymous results above
  do not verify cookie login, authenticated CLI/RPC, SSE, transfers or WSS.
* An existing `/agent/v1/connect` tunnel can exchange completion frames;
  Apache cannot classify messages inside it. The echo is not an authenticated
  AgentHello, heartbeat, tool completion or proof that only completions are
  possible. New connections, including reconnects, are denied.
* The fixture denies **all** new HTTP requests, including agent GET/PUT
  `/agent/v1/file-transfers/{transferId}` and POST
  `/agent/v1/terminals/{ref}/report`. In-flight work may need these paths.
  Before any live handoff, verify they cannot be needed or provide separately
  validated authenticated completion-only admission for preexisting work.
  Do not allowlist a path prefix as a substitute. The drill does not establish
  PG/Redis quiescence or authorize writer shutdown.

### Minimum drain boundary at `2ad3af421`

* `EnvironmentWebSocketSessionHandler.kt:867,921,951` handles heartbeats,
  results matched to a pending call and generation, MCP and ACP state pushes.
  The agent cannot submit a `DispatchCall` as a result. But
  `EnvironmentCallDispatcher.kt:48` can still dispatch **new** operations to a
  live session. Neither keeping a tunnel nor receiving `AgentDraining`
  restricts it to completions; the latter detaches the session.
* `CloudBackendAuthAndPlugins.kt:270` requires an active environment bearer.
  `FileTransferHub.kt:166,179` requires an existing, unexpired, single-claim
  slot for that environment and direction. A GET or PUT claims a slot; it
  cannot create one. `EnvironmentTerminalStore.kt:280,790` requires existing
  terminal state and matching environment, applies output/offset and exit
  semantics, and may renew a running lease. Exit can enqueue a terminal event
  for delivery (`:418`). Neither check binds the object to the freeze time.
* For strict completion-only drain, fence **creation** of new work at the
  owning backend before admitting completion requests. Account for requests
  already past the proxy, schedule claims, queued wakeups, live calls,
  transfer slots, terminal allocation and MCP/ACP operations. Keep serving
  heartbeats and matching completions, then wait for those owners and their
  outboxes to settle. If a running turn needs new child work, explicitly
  retain its pre-fence ownership or defer cutover; unrestricted dispatch is
  not a drain policy. Stop and recheck writers only after the existing PG and
  Redis drain checks also pass. `site-v11.py:88` at `aa687ef05` takes the
  schedule lock **after** closure and does not observe JVM-local slots.
* Unmodified v9 has no atomic admission fence or inventory covering those
  owners. Without an independently proven idle window and exclusive ingress,
  the minimum product change is a coordinated admission barrier and observable
  drain state in those owners, plus authenticated completion routing. A
  proxy-only switch cannot certify this condition. Keep production blocked.

## Minimum prerequisite for a later window

In a separately authorized preparation window, put a persistent, independently
managed TLS endpoint in front of v9. Make it the sole client-facing listener
and keep the backend private across v9, v11 and rollback. Retire **all** old
direct sessions before treating the gate as authoritative. This cannot be
retrofit onto existing direct TLS sessions by changing a route. If even this
one-time handover cannot be scheduled safely, defer the migration.

Use the endpoint's live **per-request** control for `close_ingress`, including
new streams on existing HTTP/2 connections. Reject new work and upgrades with
a distinct maintenance response. Preserve admitted requests, existing agent
WebSockets and the specific completion paths required by in-flight work.
Check that no retained bidirectional channel admits new business; if it
does, it also needs an application-level admission check. Keep the gate
closed across endpoint restarts. Reopen explicitly only after release or
rollback verification.

Before wiring absolute argv arrays into the site driver, rehearse with an
isolated backend and an independent client:

1. Before close, establish HTTP/2 and keep-alive HTTP/1.1 sessions. Confirm
   a harmless request through the business gate reaches the fixture. Hold
   an active stream and an environment completion channel open.
2. After close, require the maintenance response on a **new stream on that
   same HTTP/2 connection**, a second HTTP/1.1 request and fresh connections
   on every published address. Disable retries and reject reconnects as
   proof of reuse. Verify no new request reached the fixture and the held
   operations can finish. Keep a pre-close client alive across both driver
   commands; a separate fresh probe cannot prove this property.
3. Repeat `verify_closed` with writers absent and after backend restart.
   Require a response attributable to the still-running gate, no direct
   backend path, and independent confirmation of the closed policy.
   Timeouts, handshake failures, generic errors and missing observations
   must fail verification. Exercise explicit reopen against the fixture.
