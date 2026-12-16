# One-shot 0.14.4 JVM handoff

This is a **preparation for a new v9 process**. The verifier cannot certify an
already running stock JVM. The external gate, schedule lock, PG/Redis checks,
and launchd writer identity checks in `site-v11.py` are still required.

At `2ad3af421`, `EnvironmentCallDispatcher.kt:68–145` can suspend on outbound
capacity before registering a `PendingCallHandle`. A thread sample need not show
suspended coroutines. Even a complete count of handles and `FileTransferSlot`
objects cannot exclude work before registration or prevent future dispatch.
`CloudBackendMain.kt:439–446` ties admission closure to shutdown;
`CloudBackendServerImpl.kt:479–509` cancels workers and executions, closes
sessions, then stops Jetty with a timeout. Neither the stock health response
nor a normal exit attests that those owners finished naturally.

## First handoff from stock v9

Use a separately authorized maintenance window with an external operator.
Require a single writer, a persistent exclusive gate and independently tracked
completion of the work admitted by **the stock process**. Retire direct client
sessions and stop creation of new work at every source, including schedulers,
workers and retained channels. Settle terminal reports and remote outcomes
with their owners before retiring environment connections. Preserve the
original service and reconcile any ambiguous dispatch before replacing it.
If that independent accounting is unavailable, there is no proven lossless
first hop from stock v9. Defer the migration; do not restart just to install
this overlay. A new process cannot witness what the old one lost.

## Prepare the maintenance writer

From a checkout containing the pinned release commit, use Java 25 and the
project's cached Kotlin 2.4.20 compiler and JetBrains annotations 23.0.0.
`prepare.sh` checks the release digest, extracts seven files into a temporary
directory, applies `v9.patch` there and compiles those files with `DrainV9.kt`
against the unchanged all-in-one JAR. Use a new, protected output location.

```sh
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
base="$PWD/scripts/maintenance/verify-drained-v9"
bash "$base/prepare.sh" "$V9_JAR" "$NEW_CLASSES"
```

The **maintenance-only** writer must use a fresh, absolute mode-0700 directory
owned by the supervisor user. Keep the full path to `proof.sock` short enough
for a macOS Unix socket. Pin the checked classes, JAR and verifier. Pass the
usual v9 `serve` arguments and run Java directly as the launchd writer:

```sh
export KODEX_V9_DRAIN_DIR="$NEW_PRIVATE_DIR"
exec "$JAVA_HOME/bin/java" -cp "$NEW_CLASSES:$V9_JAR" \
    io.github.stream29.kodex.app.cloudbackend.CloudBackendMainKt serve "$@"
```

Never put the overlay on a v11 or recovery classpath. Stage a separate clean
restart plist for the supervisor's bootstrap. Keep old jobs from relaunching.
The writer exclusively creates `instance` (`generation`, space, decimal PID,
newline) before opening stores. A restart using the same directory fails before
serving. Check readiness, the executable and the launchd PID, then pin this
generation in the site JSON:

```json
{"verify_drained":["/absolute/python3","/absolute/verify-drained-v9/verify-drained-v9.py","/absolute/private-dir","32-lowercase-hex-generation"]}
```

## What the confirmation covers

After closing ingress, verifying it independently, locking schedules and
checking the stores, the driver publishes exactly the 32 ASCII bytes of
`FREEZE_ID` in `request`. Never replace it. The writer rejects new business
requests and upgrades, including on reused connections. During drain only
the existing v9 agent transfer and terminal report subtrees can still reach
their authenticated handlers. The gate must preserve matching completions
and block independent work. Already admitted requests, turns and hooks may
need nested dispatch to finish. The writer stops the turn consumers, joins
handed-off turns and accounts for each dispatch from entry, before capacity
waits, including terminal and stdio MCP operations. It accounts for transfer
slots through removal, hook queue ownership, ACP opens, HTTP handlers and
the full agent WebSocket lifetime.

Gracefully retire each environment channel **after** its work finishes.
An idle but connected environment still blocks the handoff. Never drop
connections to force this step. Losing a dispatched call or an open ACP
bridge on disconnect leaves the instance ineligible (`unresolved`). This
proof does not establish that an offline daemon or an external side effect
was reconciled. Account for those separately, including hard-deadline kills
and any missing terminal acknowledgements.

Only when no owners or live sessions remain does the writer permanently seal
admission under the same locks, unwind the v9 service and close its stores.
The stopped service's JVM stays alive to answer fresh Unix socket reads until
bootout. The verifier compares the instance, PID, freeze and exact reply;
on macOS it checks the kernel peer PID too. It waits under the supervisor
deadline. `--once` is for immediate diagnosis. A stale path, absent process,
wrong generation or missing proof never authorizes bootout. On failure keep
ingress closed and reconcile externally. The site must recheck the gate,
stores and launchd identity before unloading the waiting writer.

## Isolated observation

With a fresh loopback PG17 database (`schema_version=9`), Redis and Java 25,
the original `0.14.4-all.jar` plus the overlay reported `/readyz` 200 with all
dependencies ready. An incomplete synthetic login POST got `100 Continue`.
After `request`, new reads got 503 and `--once` failed. Sending the remaining
body let the original request return its normal 400. The same JVM then gave
two positive confirmations with Jetty no longer accepting traffic. Missing
request, wrong generation, wrong freeze and the stale socket after exit were
rejected. This observed the HTTP and handoff path, not a live remote tool,
an external gate, launchd bootout or the first stock-to-overlay transition.
