# Optional single-node capacity guard

Off in base Kubernetes and Compose. This is an alarm, not a quota or an automatic
write gate. It neither shrinks history nor bounds future growth. Do not apply this
directory recursively. Rehearse only in an approved, disposable PG17/Redis/OTel
stack with synthetic data, dedicated credentials, isolated storage and no external
notifications. Live adoption and interruption budgets require separate approval.

## Preconditions

- One Worker, one independent probe, one Collector target, one environment. The
  [rules](kodex-expected-capacity.yml) target `production`, matching the shipped
  runtime label, **not** a cluster selector. In an isolated copy set every
  `deployment_environment_name` selector to the exact lab label and verify the
  actual Worker resource. Leave `kodex-expected-jvms.yml` intact.
- Verify the device IDs, mounts, tablespaces, quotas and effective free bytes and
  inodes independently for kubelet disk-backed emptyDir, PGDATA and all five
  Local PVs (PostgreSQL, Redis, Prometheus, Tempo, Grafana). Repeat for the actual
  read-only `/capacity` mount before trusting it, after recreation, relocation
  or mount changes, and on a documented inspection schedule. The probe checks for
  a mount, not equivalence. A PVC size, container root or `total - used` is not
  evidence. Different devices, reservations or quotas, stale proof, wrong labels,
  unverified rules or a broken notification path mean **unknown**, even on green
  dashboards. Keep an independent operator check: a stopped stack cannot alert.
- Keep the existing limits. The probe adds five samples (HTTP ≤8, with a separate
  Redis extension ≤24 total; scrape cap 100). Check actual Collector headroom
  against 25,000, including stale instances. Compare CPU/RSS, scrape latency,
  pool waits, request and Turn latency and failures before/after at equal load.
  Stop on any repeatable regression, leaks or missing evidence.

## Staged installation

Run from the repository root against a verified isolated context and namespace.
Use a private copy of the files adjusted as above. Save the previous workload,
image and ConfigMap revisions first. Keep manual coverage throughout each restart.
Use one change set; wait for each rollout and inspect loaded files, not just objects.

1. Install monitoring **before** enabling either sampler. Use a separate volume
   for the existing Prometheus `/etc/prometheus/kodex-expected-*.yml` glob.

   ```sh
   cap=deploy/k8s/capacity
   : "${LAB_CONTEXT:?}" "${LAB_NAMESPACE:?}"
   k() { kubectl --context "$LAB_CONTEXT" -n "$LAB_NAMESPACE" "$@"; }
   k create configmap kodex-expected-capacity --from-file="$cap/kodex-expected-capacity.yml" \
     --dry-run=client -o yaml | k apply -f -
   k patch deployment prometheus --type=strategic --patch-file "$cap/prometheus.patch.yaml"
   k rollout status deployment/prometheus
   k create configmap kodex-otel-grafana-alerting \
     --from-file=deploy/otel/grafana/provisioning/alerting \
     --from-file=kodex-capacity.yaml="$cap/grafana.yaml" \
     --dry-run=client -o yaml | k apply -f -
   k rollout restart deployment/grafana
   k rollout status deployment/grafana
   ```

   Check `/api/v1/rules` for `kodex-capacity` at 15s, recent successful evaluations
   and two `kodex:capacity:expected` values of 1. Verify both domains report
   unknown and blocked after 1m and all four Grafana UIDs are active. Exercise
   rule loss and evaluation failure: each Grafana block must independently alert
   on no data and errors. Check synchronized clocks and the isolated receiver.
   For subsequent `subPath` updates restart Prometheus even if its spec is unchanged.

2. Update the Collector and probe script using the [base ConfigMap sources](../README.md).
   Deploy the matching Worker build with OTel enabled, using the approved image
   procedure. Apply these strategic patches only to the named Deployments.
   The shipped probe uses `command` without `args`; if another change added arguments,
   preserve them and append `--capacity` once instead of replacing that array.

   ```sh
   k create configmap kodex-otel-collector-config --from-file=deploy/otel/otel-collector-config.yaml \
     --dry-run=client -o yaml | k apply -f -
   k rollout restart deployment/otel-collector
   k rollout status deployment/otel-collector
   k create configmap kodex-otel-probe-script --from-file=deploy/otel/scripts/probe-kodex.py \
     --dry-run=client -o yaml | k apply -f -
   k patch deployment kodex-probe --type=strategic --patch-file "$cap/probe.patch.yaml"
   k rollout status deployment/kodex-probe
   k patch deployment kodex-worker --type=strategic --patch-file "$cap/worker.patch.yaml"
   k rollout status deployment/kodex-worker
   ```

   Recreate the probe if its `subPath` changed without a spec change. Verify the
   effective command, script, image and Collector filter. Check HTTP and any Redis
   metrics still arrive on failure of either capacity sampler. Reconfirm device
   evidence, raw samples and their advancing timestamps over multiple rounds;
   only then confirm recovery in both alert engines.

## Readings and action

- `kodex-probe`: `kodex_capacity_fs_{total_bytes,available_bytes,total_inodes,available_inodes,observed_at_seconds}`.
  One background `statvfs` every 30s after completion; byte counts use `f_frsize`
  and availability uses `f_bavail` and `f_favail`. No refresh on error or ≥5s.
  A blocked syscall may delay shutdown. No hostPath or data volume is mounted.
- `kodex-otel`: only role `worker` with OTel and `KODEX_PG_CAPACITY_ENABLED=true`.
  The same callback exports `kodex.capacity.{database,agent_commits}` (`By`) and
  `kodex.capacity.observed_at` (`s`); verify `kodex_capacity_database_bytes`,
  `kodex_capacity_agent_commits_bytes`, `kodex_capacity_observed_at_seconds`.
  Check that added datapoint attributes and unlisted names do not pass. Counts
  are global physical sizes; the table includes TOAST and indexes and is already
  in the database. Do not add these to disk use or sum cached Worker instances.
  One read-only transaction every 60s after completion, one of eight primary
  connections, 1s lock/2s statement limits, 5s cooperative deadline including
  pool checkout. Cleanup can take longer (default checkout 10s, socket 30s).
  Both samplers try immediately: ≤1,440 PG and ≤2,880 disk attempts per steady
  day, plus restarts. No immediate retries or catch-up.
- Match a complete group on one successful scrape and identity. Require exactly
  one Worker heartbeat younger than 60s; overlapping UUIDs are unknown, not a
  reason to use the previous Worker during the 3m exporter cache. Disk age ≥90s,
  PG age ≥180s, future, inconsistent, missing or invalid samples are unknown.
  Inspect `kodex:capacity:{warning,critical,unknown,blocked}` by `domain=fs|pg`.
- **ZD36 serial Worker rollout alert window**: Do **not** relax the single fresh
  Worker UUID rule in `kodex-expected-capacity.yml` or disable alerts during a
  ZD36 `1->2->1` Worker overlap. While two Worker UUIDs overlap and during the
  trailing `60s` heartbeat window after the old Worker exits, `domain=pg` will
  report `unknown` and fire `KodexCapacityUnknown` / `KodexCapacityBlocked`
  critical alerts. When this optional guard is enabled, obtain explicit approval
  for that alert window beforehand, keep all alerts active, wait until a single
  valid fresh Worker UUID recovers clean `domain=pg` readings before advancing
  to API rollout, and halt immediately on any real critical reading, abnormal
  missing sample, or recovery timeout.

| Signal | Available bytes | Available inodes | Database |
| --- | --- | --- | --- |
| Warning (5m) | ≤ max(20%, 64 GiB) | ≤20% | ≥48 GiB |
| Critical | ≤ max(10%, 32 GiB) | ≤10% | ≥60 GiB |

Any warning freezes new heavy maintenance. Attribute the last 24h/7d of growth
to individual volumes. On **critical or unknown**, pause growth and migrations
immediately and escalate; do not wait for paging. Each domain blocks after 1m
continuous critical **or** unknown, without resetting on a transition; unknown
also alerts separately at 1m. Require fresh readings outside the relevant limit
and manual revalidation to release a block. Never delete data or silence loss by
disabling sampling.

With stable positive net consumption `g`, estimate `(F - R - P) / g` separately
for bytes and inodes. Reserve `R` at least the warning threshold and eviction
reserve. Bound extra peak `P` including retained WAL, temporary files, concurrent
copies, other volumes and release overlap. Unknown peaks or `F <= R + P` forbid
admission. The historical 229 GiB example cannot cover even 176 GiB of PG stress
plus 64 GiB reserve. Bursts can outrun alarms. See [synthetic cost accounting](cost.md).

## Withdrawal

Assign manual monitoring first. Keep both expectations and alert engines active.
Remove the Worker flag and probe argument/mount/volume, restore prior image,
script and Collector revisions without reverting unrelated changes, recreate
affected pods and verify original behavior, including independent probes. Confirm
loss reports as unknown. Only then restore the original Prometheus mount list,
restart and verify retained JVM rules, and retire the capacity ConfigMap.
Remove the optional Grafana file and provision `deleteRules` entries (`orgId: 1`)
for `kodex-capacity-{fs-blocked,pg-blocked,unknown,warning}` (expand to four UIDs).
Restart Grafana, verify deletion in persisted state, remove the deletion file and
verify again. Keep manual coverage until handoff is confirmed.
