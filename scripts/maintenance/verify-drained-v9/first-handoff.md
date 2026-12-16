# First handoff: stock 0.14.4 → maintenance 0.14.4

**Stock records alone cannot authorize this transition.** They can tell an
external operator what remains outstanding for known calls. They cannot prove
that every caller, including the old JVM itself, is represented or that no
further call can enter. This is a prerequisite to the [maintenance writer](README.md),
not a `verify_drained` override. Use an independent operator terminal outside
the Home being maintained. Keep all evidence private; identifiers and outcomes
suffice. Do not collect command bodies, tokens, terminal output or JVM dumps.

## Reconcile the five sources before retiring any connection

1. From the approved deployment inventory pin the five `expected_environments`
   to their stable environment IDs and device owners. Use the existing
   `kodex environment list` **before** closing admission and compare with the
   read-only inventory below. Match IDs, not just display names. Resolve
   missing, renamed, duplicate, unexpected or offline devices directly with
   their owners. An offline device can still own a process or a pending report.
   Account separately for other browser/CLI clients, local automation, and
   every backend replica; the five environments are not the client census.
2. For **each** of the five devices, have its operator pause new submissions
   and retries at their source (interactive clients, scripts, local schedulers
   and automatic reconnects). Keep the existing environment daemon and report
   path alive. Record the last accepted requests and outstanding terminal refs,
   file transfers, hooks and MCP/ACP operations from their original callers.
   Have each owner confirm what is prevented from restarting and how long that
   hold lasts. A device that cannot separate stopping submissions from killing
   in-flight work is a blocker. Do not stop the daemon as a drain command.
3. Require the independent ingress owner's evidence for **all** addresses,
   including loopback and old direct paths; see `../ingress-v11.md` in the
   ingress release. A new proxy cannot retroactively own established direct
   TLS sessions. Require per-request closure on reused H1 and H2 connections.
   For pre-gate direct sessions, account for the final requests/streams on
   both ends and voluntary retirement, including upgraded WebSockets. A
   socket inventory identifies possible survivors, not handler completion.
   Preserve matching file/report completions and WS replies until settled.
4. Use the normal v9 schedule lock and store checks described in the migration
   runbook. Keep v9 settlement workers available. Account separately for
   already claimed schedules, due timeouts, wakeups, watchdog, reaper and
   notification hooks. A schedule lock only prevents new claims. If a worker
   can still originate untracked activity, the first handoff cannot proceed.
   Do not start `watch-v11.py` against stock v9 to acquire its lock: that
   driver requires an already prepared writer generation.

Keep one row per source in the operator's existing record: environment ID,
owner, admission hold, old connection generation where observed, outstanding
IDs and final receipt references, last direct/WS retirement, and unresolved
items. Include each replaced generation. Record any unknown field as unknown;
never derive a missing generation from a heartbeat. Recheck the holds after
the last receipt. Any new work invalidates the affected accounting.

## Evidence available on the stock writer

With an already configured read-only PG connection, use the **actual** v9
schema (shown here as `public`). The first query lists registrations, not
active connections. The second identifies agents with history; neither
query exposes a complete dispatch list.

```sql
BEGIN READ ONLY;
SELECT environment_id, display_name, custom_display_name, revoked_at, last_heartbeat_at
FROM public.cloud_environments ORDER BY environment_id;
SELECT agent_id, max(commit_index) AS last_commit
FROM public.agent_commits GROUP BY agent_id ORDER BY agent_id;
SELECT count(*) AS outstanding_wakeups FROM public.pg_wakeup_outbox;
COMMIT;
```

Use the existing exporter for payload interpretation, due times, synchronous
asks, terminal state and Redis controls. A raw count includes future timeouts.
In stock `CloudBackendServerImpl.kt:180–190` the terminal prefix derives from
the configured turn prefix plus `:env-terminal`. Verify the actual prefix;
blindly using a different default can produce a misleading empty result.

| Owner | What can settle a known operation | What still needs independent evidence |
| --- | --- | --- |
| CLI, browser, agent or tool caller | Original final business reply or committed result for the same operation and target; correlate the agent, turn and tool call when present. | A submit receipt, HTTP success, latest commit or command nonce only covers its own stage. `CloudCommandAdmission.kt:24–31` stores an expiring reservation, not a result. Standalone commands need not be agent commits. |
| Environment terminal | From the pre-close inventory use `kodex terminal list` and `kodex terminal details <ref>`. Match ref, environment, exit status/code and accepted final report to the device owner's process outcome. Check leases, `meta:<ref>`, and `terminal-event-outbox` under the actual terminal prefix. | The list prunes expired entries; a lost spawn response can hide the ref. `CloudEnvironmentTerminalRoutes.kt:313–331` writes a killed tombstone before best-effort remote kill. Neither a missing lease nor `killed` alone proves exit. |
| File, stdio MCP, hook or ACP caller | Match dispatch ID and generation if available, terminal tool response and the original target's result. For a transfer reconcile the final HTTP receipt and WS result, byte count and digest. For ACP include outstanding requests and normal bridge closure. | `FileTransferHub.kt:159–177` removes slots in `finally`; absence does not prove success. The hub's pending and bridge maps are process-local; `EnvironmentConnectionHubImpl.kt:442–490` clears them on disconnect, including unknown outcomes. |
| Device daemon and existing WS | Retire voluntarily only after matching operations finish and final reports reach the backend. Confirm no reconnect and account for replacements. | `ClientAgentDaemonImpl.kt:601–635` cancels the calls scope **before** sending `AgentDraining`, then detaches MCP/ACP and clears calls. A normal close or offline descriptor cannot certify prior completion. |

For a missing response, inspect the **original** request at its caller and
the destination's durable effect or status, using the same operation ID.
An explicit not-dispatched result can settle non-execution; a timeout,
disconnect, cancellation or duplicate rejection cannot. Do not resubmit,
infer non-execution from silence, clear queues, or force-close a session to
make the inventory empty. Escalate an ambiguous effect to its owner. If it
cannot be resolved, keep the first handoff blocked.

## Decide whether to replace the writer

Even a fully matched list of known receipts lacks one fact: **completeness
of the admitted set under a continuous fence**. In `2ad3af421`,
`EnvironmentCallDispatcher.kt:68–145` can suspend before `pendingCalls`
registration, and an HTTP handler can be awaiting its body before any store
write. Stock v9 has no independent barrier for those owners and background
producers. Historical receipt matching cannot fill that gap retroactively.

Only a site that already has independent coverage of those admissions and
their settlements through shutdown can use a separately authorized outage
to retire stock v9, verify all old writers stay down, recheck both stores,
then start the prepared v9 writer behind the persistent gate. Use a fresh
generation and the ordinary guarded window for the subsequent migration.
Otherwise preserve v9 and reconcile outstanding work. A planned interruption
with unresolved effects would require a separate explicit recovery decision;
it cannot be recorded as a verified lossless handoff. Never install the
overlay by restarting merely to obtain its confirmation.

## Isolated stock observation

Java 25 ran the unmodified release JAR directly with `-jar`, SHA-256
`8e0ca341d3443284c103ad816b566aa7622c52ee8a8b352a3f4a75d4f5f69f5e`,
temporary PG17/Redis, loopback only, turn prefix `isolated:turn`. Before,
during and after a synthetic `POST /api/v1/auth/login`, `/readyz` reported
0.14.4 and all three dependencies ready. Each sample showed schema 9,
zero agents, commits, schedules, wakeup rows and other open PG transactions;
the only matching Redis key was `isolated:turn:wakeups`.

The middle sample was taken **after** Jetty returned `100 Continue` and
**before** sending the remaining request body. Completing it with an empty
synthetic token returned 400. A subsequent `GET /readyz` on the very same
HTTP/1.1 socket returned 200. Thus those idle-looking records cannot
distinguish an admitted request or prevent reuse. This was a stock HTTP
observation, not a five-device shutdown, a live tool run, or a claim that
the real deployment has independent admission coverage.
