# Kodex Single-Node k3s Deployment (`xiaoxin-ubuntu`)

Declarative Kubernetes manifests for running `kodex-l7`, `kodex-api` (×2), `kodex-worker`, PostgreSQL 17, Redis 8, and the five-component OpenTelemetry observability stack on `xiaoxin-ubuntu` (`linux/amd64`).

These are final-state templates, not a batch apply. Follow the [staged L7 procedure](#staged-l7-procedure) before changing ingress, API proxy trust or the probe. This is a single node and a single proxy, not HA.

## Resource and Connection Budget

| Workload | Replicas | CPU req / lim | Memory req / lim | Key runtime settings |
| --- | --- | --- | --- | --- |
| `kodex-l7` | 1 | `100m / 500m` | `64Mi / 128Mi` | NodePort `30443`, Service `8443` → HTTPS `9443`, `GOMEMLIMIT=96MiB` (soft) |
| `kodex-api` | 2 | `250m / 3` | `640Mi / 1152Mi` | `--role api`, Hikari primary 8 / read-only 8, headless discovery, HTTPS `8443` |
| `kodex-worker` | 1 | `500m / 3` | `2Gi / 4Gi` | `--role worker`, `-Xmx3072m`, `Recreate`, Hikari primary 8 / read-only 0, probe `8081` |
| `postgres` | 1 | `500m / 3` | `768Mi / 1536Mi` | PG 17, `shared_buffers=384MB`, `work_mem=2MB`, `max_connections=80`, 64 GiB PVC |
| `redis` | 1 | `100m / 1` | `128Mi / 768Mi` | Redis 8, `maxmemory 256mb`, `noeviction`, AOF everysec, 8 GiB PVC |
| OTel 5 components | 1 each | `50m / 500m` | `128/256`, `192/512`, `128/384`, `96/256`, `96/192 Mi` | Collector `memory_limiter` 180/48 MiB, JVM `:probe` (`96/192 Mi`), `service.role`-split alerts |

CPU limit profile comparison (per API replica / Worker / PG, plus Redis `1`, L7 and five OTel components `0.5` each; 11 steady-state Pods total `1.95 CPU` requests):

| Profile (API/Worker/PG) | Steady-state CPU limits | With +1 API replica | Notes |
| --- | ---: | ---: | --- |
| `2/3/3` | `14` | `16` | Dropping `-XX:ActiveProcessorCount=2` alone still caps API at 2 CPUs |
| `3/3/3` | `16` | `19` | Current default; both API and Worker auto-detect 3 CPUs, Worker and PG unchanged |
| `4/6/4` | `22` | `26` | Exceeds 16 logical CPUs in steady state, raises API request pool to 4/32, and requires PG changes |

- CPU limits are burst ceilings, not exclusive reservations. Removing `-XX:ActiveProcessorCount=2` lets the JVM derive parallelism from container CPU limits on `kodex-api` (3) and `kodex-worker` (3). Schema migration and verification run directly via `:ops:run --args='sql ...'` / `verify-db` rather than a retired `kodex-migrate` Job. The third API replica reflects the current `maxSurge: 1` rollout case, not an absolute overlap ceiling.
- Memory requests/limits (MiB): direct `4864/10304`, with L7 `4928/10432`. If PG moves to `2Gi/4Gi`, the latter becomes `6208/12992`. An extra L7 adds `64/128` and `0.1/0.5 CPU` (`13120 MiB`, `16.5 CPU` limits with larger PG). Each extra API, including Terminating, adds `640/1152` and `0.25/3 CPU`. With larger PG and one L7, one/two residual APIs bring limits to `14144/15296 MiB`. Neither `maxSurge: 0` nor the `20s` preStop prevents overlap.
- Recalculate both columns after every merge. The optional trace overlay changes **no resource requests or limits**: Collector stays at `128/256 MiB`, Tempo at `128/384 MiB` (each `50m/500m` CPU), `kodex-probe` (JVM `:probe:shadowJar`) is `96/192 MiB`, and the five OTel workloads total `640/1600 MiB` (count once in the baseline). With larger PG (`+1280/2560 MiB`), one L7 proxy (`+64/128 MiB`, `100m/500m`), zero OTel increment and the `1088 MiB` safety margin, steady state is `6208/12992 MiB`, `1.95/16 CPU` and `14080 MiB` with margin (`256 MiB` left on a nominal `14 GiB` node; `14208 MiB` stress case if a `128 MiB` OTel increase is counted). Actual memory use can still rise; replace estimates with measured deltas, count concurrent jobs separately (not ECS), and do not assume ordinary rolling updates fit.
- Before writing repository manifests and again before production, require separate authorization and two consecutive 5-minute windows sampled every 10s. At each sample add to `MemAvailable` only this stack's resident anon/shmem not already available, from disjoint cgroups (no parents, file or swap). The minimum must cover every stage's limits plus `1088 MiB`. Check all requests and overhead against Allocatable, other host loads, eviction headroom, MemoryPressure, sustained PSI full, CPU starvation/throttling and live DB slots. Stop on pressure, uncertainty or shortfall; do not reclaim desktop processes to pass. For the separately gated ZD36 serial rolling upgrade flow only (never simultaneous Worker + API surge), see the [ZD36 two-peak budget and measured capacity gate](#serial-cross-version-rolling-upgrade-zd36-2a--2b).
- The API uses `-Xms256m -Xmx640m -XX:+UseG1GC -XX:+UseCompressedOops` (`512 MiB` off-heap headroom on API). The worker appends `-Xmx3072m` in `KODEX_EXTRA_JAVA_OPTS` for concurrent history recovery, leaving `1024 MiB` (`1 GiB`) of its container limit for memory outside the Java heap.
- PostgreSQL connection limits are counted across all live (including terminating) processes: `8+8` per API replica and `8` for the worker, totaling `40` steady-state (2 API) and `56` with one extra API replica, leaving a nominal `24` within `max_connections=80`. Four `3`-CPU APIs with one L7 mean `22 CPU`, `12736 MiB` (`15296 MiB` with larger PG), and `72` pooled connections. The remaining `8` are nominal: check reserved slots, admin, replication and other clients; no dedicated PostgreSQL listener borrows remain. Run migrations separately with application workloads stopped.

## Host Prerequisites on `xiaoxin-ubuntu`

- Install k3s with `--kubelet-arg=fail-swap-on=false` and Pod `NoSwap` so host `ZSWAP + /swapfile` stays active for desktop cold pages without counting toward service capacity.
- Run headless `mihomo` under `systemd` with explicit HTTP/SOCKS proxy listening on the Flannel bridge address only (never enable host global TUN, which breaks Flannel and `100.64.0.0/10` Tailscale return routing).
- Verify existing host firewall and Tailscale ACL restrict TCP `30443` to `tailscale0` and the approved edge sources below. `externalTrafficPolicy: Local` preserves the peer; it does not restrict interfaces. Stop on mismatch; do not change the host or ACL as part of this procedure.
- Prepare NVMe directories with matching UID ownership (and place `otel-tempo` on a dedicated hard-quota mount):

```sh
sudo install -d -o 999 -g 999 -m 0700 /var/lib/kodex-k3s/postgres
sudo install -d -o 999 -g 999 -m 0750 /var/lib/kodex-k3s/redis
sudo install -d -o 65534 -g 65534 -m 0755 /var/lib/kodex-k3s/otel-prometheus
sudo install -d -o 10001 -g 10001 -m 0755 /var/lib/kodex-k3s/otel-tempo
sudo install -d -o 472 -g 472 -m 0755 /var/lib/kodex-k3s/otel-grafana
```

## Optional browser Web Push

The API or Worker that creates a root question makes one best-effort attempt per eligible binding. Missed and uncertain sends are not replayed. Both manifests reference the same optional `kodex-app-secrets` keys: `KODEX_VAPID_PUBLIC_KEY`, `KODEX_VAPID_PRIVATE_KEY`, `KODEX_VAPID_SUBJECT`. With separate approval, provision a stable P-256 pair out of band (65-byte uncompressed public point, 32-byte private scalar, unpadded base64url) and a `mailto:` or HTTPS contact. Merge only those three keys through a protected channel without whitespace, trailing newlines, command-line values or plaintext exports. Do not regenerate keys on release.

Both manifests map `KODEX_WEB_PUSH_PROXY_URL` to the required `HTTPS_PROXY` key of `kodex-runtime-config`. Use canonical `http://IPv4:port` only: unicast, no loopback or link-local address, port 1–65535, no leading zeroes, credentials or path. General proxy variables, JVM proxy settings, `NO_PROXY` and ingress trust do not select the route. Verify that the proxy allows this traffic only to `fcm.googleapis.com`, `updates.push.services.mozilla.com` and `web.push.apple.com` on port 443, resolves only public destinations and does not intercept TLS. Otherwise leave VAPID absent.

Check `Web Push:` at startup on every pod. All VAPID keys absent means `disabled`; partial, empty or invalid VAPID, or an invalid explicit proxy with VAPID configured, means `invalid`. Neither starts a sender; existing registrations can still be disabled. Valid VAPID without the dedicated variable selects `direct` (not expected here); `proxy` never falls back to direct.

1. Obtain separate approvals for live changes. Update `kodex-otel-collector-config` and recreate the Collector first (`subPath`); check readiness and existing signals. Follow schema, protocol and drain requirements below. Image-only rollout does not update environment references.
2. Verify the approved new image digest on both roles **before** exposing keys to either. Never give old images keys that could bypass the proxy. With manifest changes approved, merge the references, preserve unrelated settings and recreate Worker then API serially. Verify image IDs, readiness, matching configuration revision and `proxy` on every pod before testing.
3. Only with separate approval, use a dedicated account and supported browsers to check explicit enablement, API and Worker root questions, private lock-screen reminders, correct click routing and disablement. Check [Web Push events](../otel/README.md#web-push-events) by role; disable test bindings afterwards.
4. On failure stop rollout, remove VAPID injection from **both** roles first, recreate and verify `disabled` before any compatible rollback. Never remove just the proxy. Preserve bindings and unrelated keys. Rotation requires separate approval: stop all senders, switch both roles together and have users explicitly re-enable. Restoring an old key does not restore replaced browser subscriptions.

## Optional Email Verification (SMTP)

`kodex-cloud-backend` reads an instance-level JSON file from `--smtp-config` or `KODEX_SMTP_CONFIG` on `api` / `all` only (`worker` ignores the flag, and `kodex-worker` and `kodex-admin` must never mount it). `deploy/helm/kodex-app` leaves SMTP unmounted and disabled by default; enable the Secret volume/mount and `KODEX_SMTP_CONFIG` in Helm values when enabling email verification.

- Explicit Disabled mode: omitting both `--smtp-config` and `KODEX_SMTP_CONFIG` enters `EmailVerificationMode.Disabled`. `AU14` previews and `G147` report unavailable; `AU17`, `G148`, `G149`, and email-carrying `AU15` fail with `EMAIL_VERIFICATION_DISABLED` (`409`); email-less `AU15` remains allowed when upstream permits and never silently discards a supplied email. Login, unrelated profile edits, password, and Passkey keep working. Runtime delivery failures do not switch modes, and valid issued codes remain submittable.
- Email-less provisioning: create tenants and the first Owner without an email address (`user init --tenant-name <tenant-name> --username <username> --display-name <display-name>`; `UserInitCommand` has no `--email` option and hardcodes `email = null`), then let users bind an email via `G147–G149` once SMTP is enabled. `PostgresAdminStore.kt` likewise omits `email`.
- File and Secret permissions (`SmtpConfig.kt`): point `KODEX_SMTP_CONFIG` at a strict UTF-8 regular file (max `16 KiB`, `ignoreUnknownKeys = false`, `isLenient = false`) inside a trusted directory — service-account `0400`/`0600`, or a read-only k3s Secret projection owned by `root:<non-root-group>` with mode `0440` where the group matches the process primary or supplementary groups (symlinks up to 16 hops staying within the resolved mount directory are allowed). Every directory hop must be owned by `root` or the service account, never world-writable, and any group-writable bit must match `root`, the file group, or the process groups. Loads re-check `fileKey`, `uid`, `gid`, `mode`, and size under `NOFOLLOW_LINKS`. Missing, unsafe-mode, or invalid files reject startup; startup logs print only `smtpConfigured=<true|false>`. For `kodex-api` (`runAsUser: 10001`, `runAsGroup: 10001`, `fsGroup: 10001`), create the Secret out of band without real values in Git or argv, mount it `readOnly: true` with `defaultMode: 0440` (e.g. `/run/secrets/smtp/smtp.json`), and set `KODEX_SMTP_CONFIG` to that file path (not the file contents):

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

- Transport and credential hygiene (`SmtpDelivery.kt`): `macKey` is canonical standard Base64 (44 printable ASCII chars, non-zero) for an independent random 32-byte key. Forced STARTTLS only (system default trust store, `HTTPS` hostname verification, SNI for non-IP hosts, `TLSv1.3`/`TLSv1.2` only, AUTH only after upgrade; verifies `isSSL`, `AUTH` extension, and `235` reply; `sendMessage` requires `250` while not aborted for `Submitted`). No plaintext, trust-all, SASL, protocol debug, or automatic retry. Never put credentials in argv, ConfigMaps, environment values, PostgreSQL, Redis, logs, exceptions, telemetry, SQL diagnostics, or the admin API.
- Multi-replica consistency, drain, rotation, and recovery: every `kodex-api` replica must share the exact same SMTP config, `macKey`, and Redis `commandAdmissionNamespace` / `turnKeyPrefix`. Stop traffic before switching configs or rotating keys; never mix enabled and disabled replicas or different keys. Rotating `macKey` requires clearing `email_challenges` while keeping `email_send_limits` intact. Each replica caps in-flight deliveries at 4 (5s connect/read/write, 15s total wait, direct socket reset on deadline without blocking on `Transport.close()`, slot released only after worker thread exit). During shutdown, `drainApi` stops new reservations and waits up to 15s; on timeout it aborts active sockets (blocking unstarted reservations as `DeliveryRejected`), waits up to 2s grace, and shuts down executors once drained. `DeliveryUnknown`, crashes, and drain timeouts never auto-resend. To turn off SMTP after writes resume on `v32`, stop traffic, remove `--smtp-config` and `KODEX_SMTP_CONFIG` from **all** `kodex-api` replicas together, restart, and verify Disabled mode without rolling back the database.

## Secrets and OTel ConfigMaps (Out-of-Band)

**Hold Redis and probe changes.** Before the first install or any update, follow the
[Redis gates](#redis-gates). The generic apply order below is not an upgrade procedure.
Redis requires the probe ACL Secret even before sampling is enabled. Do not sync the
new monitoring files or apply `deploy/helm/kodex-infra` observability changes until A passes.

For a new cluster, create only the Namespace document from `namespace.yaml` first. Create secrets outside Git before applying workloads. Defer the runtime ConfigMap until isolation is verified. Do not recreate live secrets on upgrade.

```sh
kubectl -n kodex create secret generic kodex-postgres-secret \
  --from-literal=POSTGRES_DB=kodex \
  --from-literal=POSTGRES_USER=kodex_app \
  --from-file=POSTGRES_PASSWORD="$SECRET_DIR/pg-password"

kubectl -n kodex create secret generic kodex-app-secrets \
  --from-file=KODEX_PG_PASSWORD="$SECRET_DIR/pg-password" \
  --from-file=KODEX_PG_RO_PASSWORD="$SECRET_DIR/pg-ro-password" \
  --from-file=KODEX_REDIS_PASSWORD="$SECRET_DIR/redis-password"

kubectl -n kodex create secret tls kodex-tailnet-tls \
  --cert="$SECRET_DIR/tailnet.crt" \
  --key="$SECRET_DIR/tailnet.key"

kubectl -n kodex create secret generic kodex-otel-secrets \
  --from-file=otlp_token="$SECRET_DIR/otlp-token" \
  --from-file=otlp_cert="$SECRET_DIR/otlp.crt" \
  --from-file=otlp_key="$SECRET_DIR/otlp.key"

kubectl -n kodex create secret generic kodex-otel-grafana-secret \
  --from-file=grafana_password="$SECRET_DIR/grafana-password"
```

### Optional trace sampling (isolated first install only)

Keep the shared Collector configuration and API/Worker root sampling ratio (`1.0`) unchanged. For an isolated comparison, render `deploy/helm/kodex-infra` with trace sampling values enabled in a private scratch directory and compare the `Deployment/otel-collector` diff against the live object before applying.

Collector Contrib `0.132.0` reads the mounted file first, then `env:KODEX_TRACE_OVERLAY`. Use default list replacement, **not** list append. Verify the merged trace chain is `memory_limiter → filter/kodex → transform/allowlist → tail_sampling → batch` exactly once. Metrics bypass sampling. Keep the receivers, authentication, exporters and queues unchanged.

The decision window starts at the first received span, not the start of the request. After about `10s`, keep traces seen by any policy: OTel `ERROR`, `kodex.outcome` of `error`, `timeout` or `slowwriter`, any non-`SERVER` span, or a trace duration of at least `1000 ms` (earliest start to latest end, including gaps). The remaining traces are sampled at about `10%` by trace ID, not 10% of all traffic. Normal asynchronous chains can qualify in full. Late errors can inherit an earlier drop; eviction can split a trace, restarts can lose buffered spans, and exemplars can point to missing traces.

`64` new traces/s is a sizing hint, not a rate limit. At that rate `12s` of arrivals (including `2s` of jitter) account for `768` of `1024` trace slots. Decided IDs also occupy slots; the count is not a byte bound. Validate the combined configuration and actual startup with the pinned Collector before sending isolated traffic. Check memory, queues, loss and full metric delivery under load; a local render alone does not qualify the overlay for deployment.

### Shared OTel configuration

The nine shared Phase 1 OTel files (`otel-collector-config.yaml`, `prometheus.yml`, `alerts/kodex-alerts.yml`, `tempo.yaml`, Grafana provisioning and dashboard JSON) and the two optional capacity rule files live solely under `deploy/helm/kodex-infra/files/` and are rendered directly into their ConfigMaps by the `kodex-infra` Helm release (never sync them out-of-band via `kubectl create configmap` bypassing Helm ownership):

```sh
./gradlew :ops:run --args="apply --mode roll --release kodex-infra --chart deploy/helm/kodex-infra \
  --kubeconfig <KC> --context <CTX> --namespace <NS> \
  --env-values deploy/helm/environments/production/infra/values-prod.yaml \
  --current-values <CURRENT-infra.yaml> --deployment otel-collector"
```

`kodex-probe` runs the JVM `:probe:shadowJar` image (`96Mi / 192Mi`) managed by `deploy/helm/kodex-infra`.

The [shared-disk and PostgreSQL guard](capacity/README.md) is optional and off by default.
Its rules and Helm value overrides are **not** part of the base install. On an opted-in stack, preserve
the extra Grafana provisioning file during every sync and recheck the affected Deployments
after applying base Helm values. Missing measurements are not a safe capacity reading.

## Replacing PostgreSQL notifications

- No schema change for removing PostgreSQL notifications. Neither role holds a PostgreSQL listener: all eight primary slots per Pod are available for short borrows instead of six. This does not lower pool maxima or reserve capacity for migration (10 primary connections, applications stopped). Keep the same command admission namespace, database and schema across Pods. Redis Pub/Sub hints are lossy; verify authoritative rereads and pool usage, not just message counts.
- Keep one `Recreate` Worker and `expected_jvms` at API 2 / Worker 1. A second Worker (even during rollout) adds 4096 MiB, 3 CPU limit and eight connections. With PG 4 GiB, L7 128 MiB, JVM `kodex-probe` `192 MiB`, two TLS jobs totaling 128 MiB and 1088 MiB safety allowance, the illustrative budget is 14208 MiB for one Worker vs 18304 for two, before any other increases. Check actual headroom including terminating processes. Neither leases nor readiness fence late external writes or ACKs; do not shrink heaps or use overlapping Workers.
- For this transition obtain a separate maintenance window. Isolate ingress, stop admission and consumers, drain in-flight work with renewals (90s default, then cancellation). A 2s preStop and 120s grace period do not prove exit. Confirm old API and Worker processes, transactions, leases and ACP bridges are gone or fenced, and reconcile pending outbox rows and uncertain external receipts before starting matching images. No mixed versions or automatic rolling switch. Expect downtime with no duration guarantee.
- Restore traffic only after readiness, recovery and cross-Pod checks. On failure stop the new group and reconcile outcomes. With separate approval only, restore the whole compatible predecessor group (which resumes PostgreSQL listeners). Never rewind the database or flush Redis. Stay isolated if uncertain.

## Apply Order and Operational Switches

1. On a fresh install, apply `deploy/k8s/namespace.yaml` and manage storage, PostgreSQL, Redis, and OTel via `deploy/helm/kodex-infra` (and workloads via `deploy/helm/kodex-app`) using `./gradlew :ops:run --args="apply ..."`.
2. Run schema maintenance scripts directly via `./gradlew :ops:run --args="sql ..."` (keeping `psql -f` relative `\ir` includes under `scripts/maintenance/`) and verify the target schema via `./gradlew :ops:run --args="verify-db ..."` (using `migrate --verify-only --pg-pool-max-size 2`). Historical pre-v33 procedures remain in Git history and `scripts/maintenance/*.md`.
3. Routine application releases must not reapply `kodex-infra` observability unless explicitly approved; do not combine ingress changes with schema, image, Worker, or observability changes.
   - To roll back the isolated trace-sampling run, stop isolated input, wait for pending decisions and exporter queues to drain, restore the saved original Deployment and verify one Ready Collector before resuming input. Recheck full trace and metric delivery. A single `Recreate` replica and `subPath` mounts do not provide a lossless live switch. Rollback cannot recover lost data. Do not patch a running production stack or split traces randomly across replicas.
4. Rollout verification and rollback:
   - Pin deployments to an immutable image digest (`@sha256:...`). Recalculate the resource table against the merged Helm manifests and live host headroom before rollout, retain the previous compatible image and values, and serialize schema migration and workload upgrades.
   - After rollout, verify each Pod's `imageID`, container CPU quota, JVM effective CPU count, API/Worker threads and memory usage, readiness probes, restart counts, and Worker history recovery.
   - Stop on anomaly. Never roll back directly across incompatible protocol or schema changes.
5. **Separate, approved RDB import only**, never rollback: on a quiescent import target set `KODEX_REDIS_APPENDONLY=no` before loading the imported `dump.rdb`, verify keys, expiries and Streams, run `CONFIG SET appendonly yes` and wait for successful rewrite, then restore `KODEX_REDIS_APPENDONLY=yes` and restart to verify recovery.

## Staged L7 procedure

### Render and qualify offline

- Split YAML by `(kind, metadata.name)`; diff against live objects, not `latest` or Git defaults. Preserve unowned fields, API CPU and the approved PG rollout strategy. Pin current API/Worker digests and protocol. Keep the `kodex-api` Service UID, ClusterIP, Local policy, `30443`, `8443` and named `https` target. Only its selector changes. On first install create it with a reserved nonmatching selector, then read its ClusterIP. Render that IP in `kodex-probe.spec.template.spec.hostAliases` (`10.43.247.201` is illustrative). Keep the HTTPS name for SNI and verification; never map a Pod IP.
- Confirm ECS still dials `https://100.88.223.104:30443`. Both edges must verify the chain and `xiaoxin-ubuntu.tailb2d261.ts.net` and rebuild one canonical XFF from the actual client, without SNAT. Admit ECS `100.81.135.60/32`; keep MacBook `100.78.192.58/32` only while the separately managed compatibility forwarder is confirmed active. After retirement remove its `ipBlock`, trusted proxy, `@compat` matcher and handle together. Do not overlap with Daemon migration.
- Recompute `KODEX_TRUSTED_PROXIES` from this node's actual allocatable Pod IPs only. The sample covers `10.42.0.2` through `.254`; remove any other reservations, gateways or node IPs and verify exact set equality. Do not trust the node, Tailnet or cluster range. This is **not identity**: reserve the L7 label and control Pod creation, labels, exec, policy and TLS writes. Verify CoreDNS labels, DNS service translation and the policy union. Require enforced, spoof-resistant isolation before any API can listen and continuously through Ready, restart, old H2 connections and IP reuse. Node/kubelet exceptions must not become trusted. If the CNI cannot prove this, stop.
- Verify the official `linux/amd64` manifest digest in `deploy/helm/kodex-app` values. Use `caddy validate --adapter caddyfile` (via `:integration-test:static2A`) against the rendered Caddyfile and disposable matching chain. Run as UID/GID 10001 with all capabilities dropped and read-only root.
- Each edge has its own request round robin over IPv4 Ready answers, not an SSE quota scheduler. DNS reordering and mixed traffic can skew shares. A stream stays on its original API. Preserve HTTP/1.1 upgrade, H2 connection expansion, immediate SSE flush and cancellation; no compression, global negative flush interval, body buffering, short total timeout or application retry. Never replay a write with unknown outcome.

### Cut over under a separate maintenance approval

Require the resource gate, successful isolated rehearsal including reversal from every stage, an independent rescue console, and approval for downtime, stream breaks and probe alarms. Freeze releases, ordinary automatic rolling updates and concurrent image changes. Save restricted rollback objects, redacted versions, DNS, policy, traffic and alert baselines. Check UID/resourceVersion at each write. On lost acknowledgement read back first, complete only missing steps and stop on drift.

1. Stage `kodex-api-headless` and `kodex-l7` ConfigMap, L7 policy and Deployment with **zero replicas**. Reuse matching pre-existing resources, recording ownership. Do not install `kodex-api-from-l7` while old APIs serve. Pause external traffic, change only the existing Service selector to a reserved unmatched value, and confirm no endpoints. Scale API to zero; wait for all old processes, direct connections and resources to disappear. Stop on timeout; a selector change alone does not kill H2.
2. Install `kodex-api-from-l7`. Verify both policies in the data plane before loading trust. Only same-namespace L7 may reach API TCP 8443 apart from local node probes; only active edge /32s and same-namespace probe may reach L7 TCP 9443 apart from kubelet. L7 egress is CoreDNS TCP/UDP 53 and API TCP 8443 only. Check denial continuously from ordinary Pods in both namespaces, a foreign same-label Pod, probe and reused addresses. A single rejected request is not proof.
3. Merge only the two rendered ConfigMap keys (full runtime config on fresh install). Install the new API template at zero replicas with `20s` preStop inside `120s` grace. After dependencies are ready, start L7 and restore API one at a time to two Ready. Check actual environment on **new** Pods, Headless EndpointSlices, verified Pod-IP TLS with explicit SNI, kubelet direct API probes and the denial matrix. Verify L7 TCP liveness and HTTPS `/readyz` without SNI; preflight both GETs from the authorized probe path using the L7 Pod address with the certificate name, not a temporary Service.
4. Recreate `kodex-probe` with its rendered alias and URL. Switch only `kodex-api`'s selector to `app.kubernetes.io/name: kodex-l7`; verify UID, ClusterIP, endpoints on 9443 and that both probe GETs validate TLS through the Service. Check both active edges, setup 404, identities, distinct real client rate buckets, reconnections and alerts before reopening traffic. Record Recreate and outage gaps, the 45s alert and recovery.

### Reverse or rotate

- On any failure stop admission. Before disconnecting the Service, only remove newly staged resources. Afterwards reselect no endpoints, stop L7 and verify zero proxy connections. Stop all new APIs and wait for exit **before** reverting isolation. Restore the previous policies, actual trusted peers, runtime keys, API template and probe; recreate environment consumers, verify old APIs one at a time and restore the original Service selector last. Verify original routing, client identity and probes, then remove only newly owned discovery and L7 objects. On fresh install remain disconnected. On isolation or rollback failure stay offline and escalate; never roll back the database or mix old and new trust.
- Static TLS only: before expiry verify new key match, SAN, chain and validity and retain the previous valid pair securely. In a separately approved window update `kodex-tailnet-tls`, verify projection and restart API and L7 in separate batches within capacity. Verify serials on fresh handshakes to each API and through each edge to L7, plus both probe responses; mounted files alone do not reload. On mismatch restore the valid pair, repeat and recheck before reopening. Do not roll if overlap is unsafe; drain to zero under downtime approval. If automated certificate loading is adopted, reconcile its image, policy and probe first; do not overwrite it with this static procedure.

### Isolated acceptance before use

Use the same two API images with independent PG/Redis, test certificates and both proxy hops. Compare against direct transport. Keep only redacted observations.

- Confirm Cookie, Origin/CSRF and compatibility-token behavior, unchanged `X-Kodex-Expected-Subject` without logging, shared backend identity and stable per-client Redis buckets across APIs from two public exits. Test forged and repeated forwarding fields, exact probe GETs only, blocked bypasses and wrong certificates/SNI.
- On one edge→L7 H2 connection require 40–60% per API by instance completion deltas (exclude probes) in each of two 5-minute windows of ≥1000 like RPCs, then by first frames and active leases for 140 SSE. Check 14 SSE plus RPCs, CLI POST streaming, WSS 101 with 16 MiB frames both ways and heartbeats, terminal reports and file hashes. Check stream reset vs connection cancellation, unaffected sibling streams and lease/frame release within 15s.
- Keep defaults: pending + open per process `512`, per credential `192`, shared business frame pool `128 MiB`, Jetty `256` streams/connection and rate window `320`. Two replicas give at most `1024/384`, not guaranteed. Inspect SETTINGS and pool expansion at 192/250/251/256/257/512 streams plus RPC on one Ready API. Check BUSY separately at credential 193, total 513 and pre-commit pool exhaustion. Check slow writes (15s/block, 60s/frame), oversize, partial frames, revocation, expiration and role changes. Repeat at 1024 total with two APIs plus WSS/files/RPC. Require peak ≤90% of each memory limit, no new max/OOM events, growth, unexpected BUSY or restarts, and ≤20% first-frame/RPC p95 regression. Record GC, heap and RSS; stop rather than raise limits.
- Exercise 2→1→2, scale, DNS loss/empty answers and L7 restart. Under continuous load trace readiness failures, EndpointSlice, positive/negative DNS caching, demand refresh and actual dispatch. Require last new assignment within 15s of NotReady/deletion and first within 15s of Ready. One API failure must not remove L7; no fallback to the Service. Rehearse `0/1` API rollout only in isolation, below measured single-API capacity including reconnects (≤512/192). Wait for actual traffic on the replacement before continuing. Require zero short-RPC failures during planned API drain with stable L7; record cutover/proxy interruption separately. Check cursor resume, fresh snapshots, Daemon reconnect, explicit interruption of finite/CLI streams, OAuth exit after five consecutive failures, no duplicate writes and alert recovery.

## Serial Cross-Version Rolling Upgrade (ZD36 §2A + §2B)

Applies **only** to planned cross-version upgrades on a healthy single node where every precondition below is verified. Never mix this flow with schema migrations, pool/heap increases, permanent dual Workers, or simultaneous Worker + API surge. Preserve the legacy `Recreate` Worker source and stop-the-world cutover path when any condition is unmet.

### Strict Preconditions and Mixed-Version Matrix

1. **Version & schema invariants**: Require `V(T) > V(S)` (single product/business protocol version from `Kodex/version.txt`, formal `X.Y.Z`), exact same PostgreSQL schema version, zero pending maintenance actions, and verified bidirectional mixed-version compatibility across all pairs: `S API ↔ S/T Worker`, `S/T API ↔ T Worker`, `S Worker ↔ T Worker`, and `S API ↔ T API` (PostgreSQL tables/JSON/events/jobs/outbox, Redis keys/Lua/TTL/controls/dedup/pub-sub/streams, environment commands/files/terminals/bridges, auth/sessions/nonces, OAuth, `AgentCli` injection, tools, and Admin). Lock the exact effective config generation, endpoints, namespace, wakeup stream, retention mode, and secret identities (without reading secret values or relying on name-only references). Stop on any no-mix clause or missing evidence.
2. **Serial execution & Helm steps**: Execute each approved single-step revision via `deploy/helm/kodex-app` and `./gradlew :ops:run --args="apply ..."`. Maintain independent SSH rescue, freeze non-target values, inspect `helm template` diff before each apply, and never auto-rollback or blindly retry after an unknown write outcome.
3. **Artifacts and external client cutover**: Pre-stage target `T` OSS hashed web assets and versioned client binaries while keeping `S` artifacts intact; never advertise `T` in managed update manifests before versioned entrypoints are open. Never serve different bytes under a reused content fingerprint.

### Two-Peak Serial Resource Budget and Capacity Gate

Retain existing container limits, heaps (`API -Xmx640m`, `Worker -Xmx3072m`), and Hikari pools (`API 8+8`, `Worker 8+0`), plus `Worker preStop 2s`, `API/Bridge preStop 20s`, and `terminationGracePeriodSeconds: 120`:

| Stage Window | Running API/Bridge | Running Worker | Stack Mem req / lim (MiB) | Stack CPU limits | Live PG Pools | Notes |
| --- | --- | --- | --- | ---: | ---: | --- |
| Steady state (with L7) | `A × 2` | `W × 1` | `4928 / 10432` | `16` | `40` | Baseline (incl. JVM probe `96/192 Mi`); add `+1280 / +2560 MiB` if PG is `2Gi / 4Gi` |
| Peak 1: Worker `1 → 2 → 1` | `A × 2` (`S`) | `W × 2` (`S + T`) | `6976 / 14528` | `19` | `48` | Serial Worker overlap only; wait for old Worker exit + connection release before API |
| Peak 2: API `2 → 3 → 2` via `B` | `A × 2 + B × 1` (or `A1S + A1T + B1S`) | `W × 1` (`T`) | `5568 / 11584` | `19` | `56` | `B = kodex-bridge × 1` prevents `A2` automatic surge to 4 API processes (`72` PG pools) |

- **PG connection ceiling**: `max_connections=80` still subtracts reserved slots, admin, replication, residual connections, and other clients; count Terminating Pods until real exit and connection release.
- **Measured capacity gate (pending explicit approval, scoped strictly to this serial flow)**: Collect two consecutive 5-minute windows sampled every `10s`. The minimum `MemAvailable` across both windows must cover the worst-case proven full-stack additional resident memory relative to the sampling baseline for each stage (including dual-active overlap, history recovery, client reconnects, Caddy reload, and teardown) plus other growth/node overhead plus `1088 MiB` — disjoint cgroups must not be double-counted, never add back the sampling baseline, and never count Swap. Measured residency is not a hard ceiling; stop on any shortfall or uncertainty across requests/Allocatable, eviction headroom, MemoryPressure, sustained PSI, OOM, CPU throttling, live DB slots, or capacity. Both pre-manifest-write and pre-production host measurements remain explicit unverified gates.
- **Observability, capacity guard, and optional TLS probe**:
  - Keep `kodex-infra` `expected_jvms` at `API 2 / Worker 1` (temporary excess during serial overlap only flags; 1m/5m equal-count windows may invalidate).
  - Keep the optional [capacity guard](capacity/README.md) single fresh Worker UUID rule in `kodex-expected-capacity.yml` unchanged. When enabled, obtain explicit approval for the Worker `1 → 2 → 1` overlap + `60s` tail `PG unknown/blocked` critical alert window, keep alerts active, wait for single valid fresh Worker recovery before entering the API stages, and stop on real critical readings, abnormal gaps, or timeout.
  - `kodex-probe` (JVM `:probe:shadowJar`) monitors through L7 only (legacy `--tls-direct` mode is retired).

### Serial Execution Stages (`A = kodex-api`, `B = kodex-bridge`, `W = kodex-worker`)

| # | Stage | Key Actions & Verification Gates |
| --- | --- | --- |
| 1 | `W` strategy-only | Patch **only** `Deployment/kodex-worker` `spec.strategy` from `Recreate` to `RollingUpdate(maxSurge=1, maxUnavailable=0)` without changing `spec.template`. Confirm zero Pod churn. |
| 2 | `W` `1 → 2 → 1` (`S → T`) | Roll `kodex-worker` to immutable target digest `T` (`T` requires Slice 1, `S` requires Slice 1B; only the `0.23.9` first hop may carry a separately approved exception using actual digest identity where old private `/readyz` omits `business_protocol`). Verify generation, ReplicaSet, all Pod UIDs including Terminating, real process exit + connection release, single Ready `T` Worker with zero restarts, and capacity guard single-UUID recovery (if enabled). `rollout status` alone is insufficient. Restore `Recreate` strategy once `W` settles (or per approved ops finalization). |
| 3 | `A2S → A2S + B1S` | Verify `NetworkPolicy/kodex-bridge-from-l7` and `NetworkPolicy/kodex-l7` egress to `kodex-bridge:8443` (rendered by `deploy/helm/kodex-app`) in the data plane **first**. Stage `Service/kodex-bridge-headless` (`publishNotReadyAddresses: false`) and temporary `Deployment/kodex-bridge` (`replicas: 1`, `strategy: Recreate`, derived from source `kodex-api` `S` template, pinned to immutable `S` digest). Verify Pod TLS/V/dependencies, Ready EndpointSlice, and DNS. |
| 4 | L7 `B-only` | Pre-validate rendered `b-only` Caddyfile via `:integration-test:static2A`. Update `ConfigMap/kodex-l7`; verify restricted internal `GET /healthz` & `/readyz` return `X-Kodex-L7-Stage: b-only` + matching `X-Kodex-L7-Generation`, stable L7 Pod UID, and actual dispatch to `B`. |
| 5 | `A2S → A1S` | Scale `Deployment/kodex-api` from `2` to `1` (`S`). Wait for the terminated `A` Pod to exit completely (zero Terminating Pods and drained connections; old H2 relies on bounded termination + client reconnect). |
| 6 | `A1` `1/0` roll (`S → T`) | Roll `Deployment/kodex-api` (`replicas: 1`, `maxSurge=1, maxUnavailable=0`) to immutable digest `T` (`A1S + A1T → A1T`, keeping total API/Bridge Pods ≤ 3). Wait for old `A1S` full exit and verify new `A1T` TLS, `business_protocol = T`, dependencies, and EndpointSlice. |
| 7 | `A1T → A2T` | Scale `Deployment/kodex-api` from `1` to `2` (`T`). Verify both `A2T` Pods are Ready, pass per-Pod TLS/V/dependency checks, and appear in `kodex-api-headless` EndpointSlice/DNS. |
| 8 | L7 `dual-route` (`+600s` UTC) | **Only after `A2T` is Ready**: freeze `bridgeDeadlineEpoch = now_utc + 600` before first submission, pre-validate `dual-route` via `:integration-test:static2A`, update `ConfigMap/kodex-l7`, and verify internal probe headers (`X-Kodex-L7-Stage: dual-route`, exact generation/versions/deadline), L7 Pod UID, and actual `A`/`B` split dispatch. |
| 9 | L7 `A-only` | At or after the fixed UTC deadline (Caddy CEL `int({time.now.unix}) < bridgeDeadlineEpoch` already stops selecting `B` automatically), pre-validate `a-only` via `:integration-test:static2A`, update `ConfigMap/kodex-l7`, and verify internal probe headers (`X-Kodex-L7-Stage: a-only`) and actual dispatch exclusively to `A`. |
| 10 | Drain & delete `B` | Confirm zero new L7 dispatch to `B`, delete `Deployment/kodex-bridge`, wait for zero `kodex-bridge` Pods (including Terminating) and zero open connections, then delete `Service/kodex-bridge-headless`. Verify final topology: `A2T`, `W1T`, matching public artifacts, and zero residual old connections/processes. |

### L7 `caddy run --watch` and Dual-Route Contract (§2B)

- `kodex-l7` keeps NodePort `30443` unchanged, `admin off`, zero `exec`, trusted edge `100.81.135.60/32` & `100.78.192.58/32`, XFF/Host sanitization, TLS/SNI, H1/H2, `dynamic a ... 8443 refresh 1s`, `round_robin`, and **zero cross-slot retries**.
- `Deployment/kodex-l7` mounts `ConfigMap/kodex-l7` as a single-file directory projection (`items: [{key: Caddyfile, path: Caddyfile}]`, never `subPath`) and runs `caddy run --config /etc/caddy/Caddyfile --adapter caddyfile --watch`. Because Caddy `--watch` can exit on read errors and does not retry identical content after an apply failure, never treat ConfigMap projection as proof of reload; always confirm restricted internal probe `X-Kodex-L7-*` headers, Pod UID, and live dispatch.
- Exact L7 Caddyfile template lives in `deploy/helm/kodex-app/templates/kodex-l7-configmap.yaml`:
  - `/api` and `/api/*` (auth, redeem, Push, JSON, files, SSE, unmatched paths): exact single merged `X-Kodex-Protocol == S` before UTC deadline → `B`; everything else (`T`, missing, empty, duplicate, comma-list, unknown, post-deadline) → `A` untouched (`A` returns `426 UPGRADE_REQUIRED` before auth/body read).
  - `/agent/v1/connect` WS and public `/healthz`: exact single merged `S` **or** truly absent header (`header !X-Kodex-Protocol`) before UTC deadline → `B`; everything else → `A`.
  - `/agent/v1/file-transfers*`, `/agent/v1/terminals/*/report/v2`, `/agent/v1/terminals/*/report`, `/auth/device`, `/oauth/mcp/callback`, `/`, SPA, SW, `/asset-manifest.json`, `/version.txt`, `/connect.sh`, `/connect.ps1`, `/downloads/cli/manifest.json`, `/downloads/cli/*`, public `/readyz`, and internal `@probe` (`GET /healthz`, `GET /readyz`) → **`A`**.
  - On reload mismatch, drift, or clock anomaly: alert immediately, preserve both slots, lock the release ticket, prioritize closing the old route to `B` on clock faults, and recover only from verified configuration under separate approval.

## Redis gates

Draft only, not rehearsed or approved for rollout. First rehearse A → B → C and their
failure paths on isolated copies with synthetic data and disposable credentials. Record
versions, sanitized inputs, before/after readings, timings, recovery and blind spots;
dispose of the copies and credentials. Stop at the first failure or drift. Recheck image
digests, exact fields, access and automatic rollout controls before integrating. Serialize
with PG, L7, TLS and OTel changes. No new workloads or quota increases.

### A — persistence and probe identity

1. Obtain separate approval for credentials. Outside Git and shell history, provision
   Secret `kodex-redis-probe` in `kodex` with exactly two file keys: `password` (independent
   strong random ASCII, no newline, at most 512 bytes) and `user.conf` (one Redis directive
   `user kodex_probe reset on #<64 lowercase hex SHA-256 of the exact password bytes> +ping +info`,
   replacing the placeholder including brackets). No plaintext in the directive, no
   application password for the probe, no credentials in logs or command arguments.
   Check each read-only projection has just its key, mode 0440, Redis group 999 and
   probe group 10001. Keep `requirepass`; do not switch to `aclfile`. Restrict access
   to trusted cluster clients: INFO exposes instance metadata. Verify default auth,
   probe PING/INFO and denial of business reads, writes and channels.
2. For **each** A and C outage obtain a separate window, independent rescue console,
   approved encrypted export destination and emergency recovery scope. Set an outage
   deadline and rollback reserve from rehearsal; abort before consuming the reserve.
   Reconfirm instance, DB, writers, rollback point, Redis 8 image digest (no upgrade),
   effective args, env overrides and CONFIG, PVC path, shared disk and node/COW headroom,
   shutdown and probe timeouts. Close ingress, drain turns and side effects, stop all
   writers and automatic restarts. Require healthy `INFO persistence`, AOF enabled,
   successful writes and rewrites, no pending fsync, save or rewrite. Stop if uncertain.
3. Before the first shutdown protect the existing standalone dump: exclude concurrent
   snapshots, export it encrypted from the running container, verify or record absence.
   With authorization temporarily clear `save`, read back and check no save in flight;
   restore the original policy on abort. Scale Redis to zero and confirm clean exit.
   Only at zero, temporarily adapt the same StatefulSet for a time-limited maintenance
   command (same digest and limits, PVC read-only, no probes or serving, remain unready).
   Use one replica, never attach the local RWO volume concurrently or modify the host.
   Via approved exec stream the **entire** AOF directory, independent dump and configuration
   to encrypted restricted storage. Verify checksums, scale to zero, restore the template.
   Require successful isolated restoration with the same digest before proceeding.
4. Recreate Redis explicitly (`subPath` does not refresh). Keep clients fenced and
   `KODEX_REDIS_APPENDONLY=yes`. AOF startup does not fall back to `dump.rdb`; an empty
   directory can start empty. Reject missing segments, truncation or load warnings.
   Never delete old dumps or manifest-referenced BASE/INCR files. Confirm empty `save`,
   AOF everysec, RDB preamble, 100%/64mb rewrite thresholds, 256mb/noeviction. Compare
   key families, versions, non-expiring samples, absolute expiries, Streams, groups, PEL
   and PG consistency. In isolation cross former save thresholds without scheduled RDB
   saves, rewrite and restart with BASE plus incremental writes. Rewrites still fork;
   RDB-formatted BASE is not a second snapshot. Everysec may lose a second or more.
5. After release check readiness, subscriptions, turn and queue recovery. On failure
   fence again, restore prior config and Secret references and recreate with the latest
   healthy AOF. If data is suspect preserve evidence and remain fenced; reconcile PG and
   new writes on a restored copy, then obtain separate cutback approval. Never overwrite
   intervening writes with an old volume.

### B — monitoring after A succeeds

- Capture existing org 1 Grafana UIDs and back up provisioning. Stop on collision.
  Sync only `kodex-otel-alerts`, `kodex-otel-grafana-alerting`
  (preserving optional `kodex-capacity.yaml` if opted in) and the `kodex-expected-jvms` topology; apply the probe change and explicitly recreate
  affected probe, Prometheus and Grafana workloads. Verify loaded files, rules, expected
  marker = 1 and samples. Keep HTTP checks, host aliases and scrape settings unchanged.
  Only k3s enables `--redis`; Compose omits both the flag and expectation.
- A single thread samples every 15s with a 2s budget including DNS (late DNS is discarded).
  A failed round leaves only `kodex_redis_up 0`; after 30s no Redis samples remain.
  At most 11 Redis + 8 HTTP (+5 with optional `--capacity`) samples use the `kodex-probe` limit of 100, not the Collector's
  25000. Compare equal-load RSS, peaks and scrape duration. Require margin within existing
  limits including probe 192Mi and Prometheus 512Mi; stop if unproven.
- In isolation verify both sides and recovery: memory 60%/5m warning and 80%/1m critical;
  separate positive 5m increases for refused connections, evictions and OOM errors
  (exercise `noeviction` write rejection separately); main-thread CPU ≥0.8 core over 5m
  or PING RTT ≥50ms for 2m. RTT excludes connection setup, not a command percentile.
  Use `kodex:redis_commands:rate5m` for context. Restarts and sampling gaps can hide
  increments. Check counter resets, disabled errorstats, bad auth, outage, expiry, failed
  scrape, missing target, marker off/on and 1m blindness alarm while HTTP still works.
  Never reset statistics. Record actual notification paths, not delivery without a receiver.
- Rehearse partial install, rollback and re-upgrade on the same Grafana database. To undo B
  without restarting Redis, compare with the pre-change inventory. Remove new provisioning
  entries and temporarily provision `deleteRules` only for actually added org 1 UIDs
  `kodex-redis-{memory-warning,memory-critical,rejected,evicted,oom,cpu,ping,missing}`
  (expand individually). Reload and verify removal, then remove `deleteRules`, undo Redis
  Prometheus rules, marker, sampler, flag and probe projection; recreate and verify.
  Keep the Secret. Account removal needs a separate A window to remove the Redis include
  and mount, recreate and verify; delete the Secret only after the rollback window.

### C — evidence-bound cleanup, never a prefix sweep

1. Inventory needs its own approval. On the authorized instance and DB, rate-limit SCAN
   through cursor zero and deduplicate raw bytes. Record type, PTTL, size, provenance,
   readers/writers, rollback clients, migration tools, groups, pending and unread work.
   Historical counts are not a target. Protect all current namespaces including v7,
   default, auth, frontend command admission and environment connect; older deployments
   can still use `kodex:turn` and `kodex:streaming:v1`. Channels are not keys. Preserve
   all ACP owners including retiring ones; reconcile bridge, generation, lease, process
   and termination receipts via the existing protocol. Do not change TTLs or lease checks.
2. Admit only proven obsolete exact keys with no users, rollback need, pending work or TTL.
   Skip uncertainty, conflicting evidence, field expiry, grouped Streams and DUMPs above
   1 MiB or of unbounded cost. Keep encrypted restricted inventory off-repo. Bind approval
   to instance, DB, exact bytes, type, no expiry and canonical logical digest: length-frame
   raw bytes, preserve lists, sort sets and hash fields, include sorted-set scores and
   ordered Stream entries plus generation/deletion watermarks. Skip incomplete encodings.
   Rehearse DUMP/RESTORE first, then obtain deletion and emergency recovery grants for that
   exact inventory. Report only sanitized totals and fingerprint.
3. Repeat A's outage and backup gates. Restart fenced, rescan and reconcile **all** approved
   digests. DUMP encoding may change across restarts. Pin this `run_id`, capture fresh
   complete recovery DUMPs, keep writers stopped even for identical-value recreation.
   Start at ≤10 keys/s. For each key use a short atomic Lua comparison of type, PTTL = −1
   and same-process DUMP bytes before UNLINK. Watch latency, memory, lazy-free backlog,
   AOF health and business sentinels. On drift, error or unknown receipt stop and reconcile;
   never replay blindly. For authorized recovery RESTORE only still-missing keys with
   original DB and TTL, never replace; escalate conflicts.
4. After every delete or recovery batch require `WAITAOF 1 0 5000` on the **same write
   connection**, local count 1 and healthy persistence. On timeout, restart or disconnect
   keep isolation and reconcile durable copy and actual results; no substitute connection.
   Rescan and account for matches, skips, exceptions and unchanged non-targets before
   releasing traffic. Observe natural AOF rewrite; do not force it or require shrinkage.
