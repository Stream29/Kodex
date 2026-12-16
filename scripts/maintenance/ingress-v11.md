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
