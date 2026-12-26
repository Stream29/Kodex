# Kodex Single-Node k3s Deployment (`xiaoxin-ubuntu`)

Declarative Kubernetes manifests for running `kodex-api` (×2), `kodex-worker` (×1), PostgreSQL 17, Redis 7, and the five-component OpenTelemetry observability stack on `xiaoxin-ubuntu` (`linux/amd64`).

## Resource and Connection Budget

| Workload | Replicas | CPU req / lim | Memory req / lim | Key runtime settings |
| --- | --- | --- | --- | --- |
| `kodex-api` | 2 | `250m / 3` | `640Mi / 1152Mi` | `--role api`, Hikari primary 8 / read-only 8, NodePort `30443 -> 8443` |
| `kodex-worker` | 1 | `500m / 3` | `2Gi / 4Gi` | `--role worker`, `-Xmx3072m`, `Recreate`, Hikari primary 8 / read-only 0, probe `8081` |
| `postgres` | 1 | `500m / 3` | `768Mi / 1536Mi` | PG 17, `shared_buffers=384MB`, `work_mem=2MB`, `max_connections=80`, 64 GiB PVC |
| `redis` | 1 | `100m / 1` | `128Mi / 768Mi` | Redis 7, `maxmemory 256mb`, `noeviction`, toggleable `appendonly`, 8 GiB PVC |
| OTel 5 components | 1 each | `50m / 500m` | `128/256`, `192/512`, `128/384`, `96/256`, `32/64 Mi` | Collector `memory_limiter` 180/48 MiB, `service.role`-split alerts |

CPU limit profile comparison (per API replica / Worker / PG, plus Redis `1` and five OTel components `0.5` each; 10 steady-state Pods total `1.85 CPU` requests):

| Profile (API/Worker/PG) | Steady-state CPU limits | With +1 API replica | Notes |
| --- | ---: | ---: | --- |
| `2/3/3` | `13.5` | `15.5` | Dropping `-XX:ActiveProcessorCount=2` alone still caps API at 2 CPUs |
| `3/3/3` | `15.5` | `18.5` | Current default; both API and Worker auto-detect 3 CPUs, Worker and PG unchanged |
| `4/6/4` | `21.5` | `25.5` | Exceeds 16 logical CPUs in steady state, raises API request pool to 4/32, and requires PG changes |

- CPU limits are burst ceilings, not exclusive reservations. Removing `-XX:ActiveProcessorCount=2` lets the JVM derive parallelism from container CPU limits on `kodex-api` (3), `kodex-worker` (3), and one-shot `kodex-migrate` (1 CPU / `768Mi`, same image and `640 MiB` default heap, leaving `128 MiB` off-heap). The third API replica reflects the current `maxSurge: 1` rollout case, not an absolute overlap ceiling.
- Current baseline memory limits total `10176 MiB` steady-state and `11328 MiB` with one extra API replica. The historical `12.125 GiB` host RAM gate (excluding swap, including the prior safety margin) applies only to this baseline manifest set; if less host RAM is available for this baseline, switch `kodex-api` to `maxSurge: 0, maxUnavailable: 1` before rollout.
- Merged-stack budget check: if later changes raise PostgreSQL to `4Gi` (`+2560 MiB`) and add an in-node L7 proxy (tentatively `128 MiB`), memory limits reach `12864 MiB` steady-state and `14016 MiB` with one extra API replica before counting any OTel Collector/Tempo increase. Against ~`14 GiB` available RAM, only `1472 MiB` / `320 MiB` remains, which is not safe. Likewise, steady-state CPU limits are already `15.5`, so adding more than `0.5 CPU` from L7 or observability pushes steady-state limits above 16 logical CPUs.
- Any follow-up manifest change (such as PG memory/NVMe tuning and `maxSurge: 0`, in-node API L7 proxy, OTel sampling/resource updates, or Redis quota changes; ECS-side components excluded) must preserve prior edits and recalculate both requests and limits in this table. Account for terminating Pods (do not treat `maxSurge: 0` as a zero-overlap guarantee), OS, desktop, k3s, other host workloads, and reservations, excluding swap. Check node allocatable capacity, eviction thresholds, and CPU pressure: compare full stack totals on an idle host, or compare only incremental delta against current available memory on a running host so already-used memory is not deducted twice. Pause rollout if headroom is insufficient or unverified; do not clear host processes to force headroom.
- The API and AOT training use `-Xms256m -Xmx640m -XX:+UseG1GC -XX:+UseCompressedOops` (`512 MiB` off-heap headroom on API). The worker appends `-Xmx3072m` in `KODEX_EXTRA_JAVA_OPTS` for concurrent history recovery, leaving `1024 MiB` (`1 GiB`) of its container limit for memory outside the Java heap.
- PostgreSQL connection limits are counted across all live (including terminating) processes: `8+8` per API replica and `8` for the worker, totaling `40` steady-state (2 API) and `56` with one extra API replica, leaving `24` within `max_connections=80` for replication, LISTEN, admin, and `kodex-migrate`. If four `3`-CPU API replicas ever overlap simultaneously, totals rise to `21.5 CPU`, `12480 MiB` on the current manifests (`15168 MiB` with PG `4Gi` + `128 MiB` L7), and `72` pooled connections (leaving only a nominal `8` before reserved, LISTEN, admin, and migration connections); do not assume the node can absorb four concurrent API Pods.

## Host Prerequisites on `xiaoxin-ubuntu`

- Install k3s with `--kubelet-arg=fail-swap-on=false` and Pod `NoSwap` so host `ZSWAP + /swapfile` stays active for desktop cold pages without counting toward service capacity.
- Run headless `mihomo` under `systemd` with explicit HTTP/SOCKS proxy listening on the Flannel bridge address only (never enable host global TUN, which breaks Flannel and `100.64.0.0/10` Tailscale return routing).
- Restrict host firewall and Tailscale ACL on TCP `30443` to `tailscale0` and the `aliyun-ecs` Tailscale source IP so same-LAN hosts cannot bypass Caddy.
- Prepare NVMe directories with matching UID ownership (and place `otel-tempo` on a dedicated hard-quota mount):

```sh
sudo install -d -o 999 -g 999 -m 0700 /var/lib/kodex-k3s/postgres
sudo install -d -o 999 -g 999 -m 0750 /var/lib/kodex-k3s/redis
sudo install -d -o 65534 -g 65534 -m 0755 /var/lib/kodex-k3s/otel-prometheus
sudo install -d -o 10001 -g 10001 -m 0755 /var/lib/kodex-k3s/otel-tempo
sudo install -d -o 472 -g 472 -m 0755 /var/lib/kodex-k3s/otel-grafana
```

## Secrets and OTel ConfigMaps (Out-of-Band)

Create secrets outside Git before applying workloads:

```sh
kubectl apply -f deploy/k8s/namespace.yaml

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

Sync single-source OTel files from `deploy/otel/` into ConfigMaps:

```sh
kubectl -n kodex create configmap kodex-otel-collector-config \
  --from-file=otel-collector-config.yaml=deploy/otel/otel-collector-config.yaml \
  --dry-run=client -o yaml | kubectl apply -f -

kubectl -n kodex create configmap kodex-otel-prometheus-config \
  --from-file=prometheus.yml=deploy/otel/prometheus.yml \
  --dry-run=client -o yaml | kubectl apply -f -

kubectl -n kodex create configmap kodex-otel-alerts \
  --from-file=kodex-alerts.yml=deploy/otel/alerts/kodex-alerts.yml \
  --dry-run=client -o yaml | kubectl apply -f -

kubectl -n kodex create configmap kodex-otel-tempo-config \
  --from-file=tempo.yaml=deploy/otel/tempo.yaml \
  --dry-run=client -o yaml | kubectl apply -f -

kubectl -n kodex create configmap kodex-otel-probe-script \
  --from-file=probe-kodex.py=deploy/otel/scripts/probe-kodex.py \
  --dry-run=client -o yaml | kubectl apply -f -

kubectl -n kodex create configmap kodex-otel-grafana-alerting \
  --from-file=deploy/otel/grafana/provisioning/alerting \
  --dry-run=client -o yaml | kubectl apply -f -

kubectl -n kodex create configmap kodex-otel-grafana-dashboards-prov \
  --from-file=deploy/otel/grafana/provisioning/dashboards \
  --dry-run=client -o yaml | kubectl apply -f -

kubectl -n kodex create configmap kodex-otel-grafana-datasources \
  --from-file=prometheus.yaml=deploy/otel/grafana/provisioning/datasources/prometheus.yaml \
  --from-file=tempo.yaml=deploy/otel/grafana/provisioning/datasources/tempo.yaml \
  --dry-run=client -o yaml | kubectl apply -f -

kubectl -n kodex create configmap kodex-otel-grafana-dashboard-json \
  --from-file=kodex-phase1.json=deploy/otel/grafana/dashboards/kodex-phase1.json \
  --dry-run=client -o yaml | kubectl apply -f -
```

## Apply Order and Operational Switches

1. Apply storage and stateful services:
   `kubectl apply -f deploy/k8s/storage.yaml -f deploy/k8s/postgres.yaml -f deploy/k8s/redis.yaml`
2. Run one-shot schema migration before first startup or on cross-protocol upgrades (after scaling `kodex-api` and `kodex-worker` to 0):
   `kubectl apply -f deploy/k8s/kodex-migrate-job.yaml && kubectl -n kodex wait --for=condition=complete job/kodex-migrate --timeout=600s`
3. Apply application workloads and OTel stack:
   `kubectl apply -f deploy/k8s/kodex-api.yaml -f deploy/k8s/kodex-worker.yaml -f deploy/k8s/otel-stack.yaml`
4. AOT diagnostics and acceptance:
   - Setting `KODEX_AOT_LOG=true` enables `-Xlog:cds=info,class+load=info` to verify shared application class hits (such as `io.github.stream29.kodex`), but do not assume `cds=info` prints archived-heap or full AOT mapping details.
   - For full AOT cache and container-CPU acceptance (verifying `ActiveProcessorCount=-1` auto-detection, effective CPU matching the container limit, G1 selection, `app.aot` read/write and read-only mappings, full module graph, and non-empty archived heap without rejection or fallback), keep `KODEX_AOT_LOG=false` and pass `-XshowSettings:system -Xlog:os+container=trace,aot=info,cds=info,class+load=info -XX:+PrintFlagsFinal` once via `KODEX_EXTRA_JAVA_OPTS`. Remove all temporary diagnostic flags and return `KODEX_AOT_LOG` to `false` after verification.
5. Rollout verification and rollback:
   - Pin deployments to an immutable image digest (never assume `:latest`, a version tag, or a matching JAR implies the same AOT cache; any retrained image must be re-verified under its new digest). Recalculate the resource table against the merged manifests and live host headroom before rollout, retain the previous compatible image and manifests, and serialize AOT training, schema migration, and workload upgrades.
   - After rollout, verify each Pod's `imageID`, container CPU quota, JVM effective CPU count, API/Worker threads and memory usage, AOT shared-class hits, readiness probes, restart counts, and Worker history recovery.
   - Stop on anomaly. For an AOT-cache-only fault, set `KODEX_AOT_MODE=off` as a temporary bypass (note that `off` does not revert container CPU limits) and re-verify `on` after rebuilding. For full rollback, revert to the previous compatible image and the `kodex-api` CPU limit change while preserving unrelated merged manifest changes; never roll back directly across incompatible protocol or schema changes.
6. Quiescent Redis RDB cutover: set `KODEX_REDIS_APPENDONLY=no` in `kodex-runtime-config` before starting `redis` over an imported `dump.rdb`, verify keys and Streams, run `CONFIG SET appendonly yes` and wait for rewrite, then restore `KODEX_REDIS_APPENDONLY=yes` and restart.
