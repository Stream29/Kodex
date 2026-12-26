# Kodex Single-Node k3s Deployment (`xiaoxin-ubuntu`)

Declarative Kubernetes manifests for running `kodex-api` (×2), `kodex-worker` (×1), PostgreSQL 17, Redis 7, and the five-component OpenTelemetry observability stack on `xiaoxin-ubuntu` (`linux/amd64`).

## Resource and Connection Budget

| Workload | Replicas | CPU req / lim | Memory req / lim | Key runtime settings |
| --- | --- | --- | --- | --- |
| `kodex-api` | 2 | `250m / 2` | `640Mi / 1152Mi` | `--role api`, Hikari primary 8 / read-only 8, NodePort `30443 -> 8443` |
| `kodex-worker` | 1 | `500m / 3` | `2Gi / 4Gi` | `--role worker`, `-Xmx3072m`, `Recreate`, Hikari primary 8 / read-only 0, probe `8081` |
| `postgres` | 1 | `500m / 3` | `768Mi / 1536Mi` | PG 17, `shared_buffers=384MB`, `work_mem=2MB`, `max_connections=80`, 64 GiB PVC |
| `redis` | 1 | `100m / 1` | `128Mi / 768Mi` | Redis 7, `maxmemory 256mb`, `noeviction`, toggleable `appendonly`, 8 GiB PVC |
| OTel 5 components | 1 each | `50m / 500m` | `128/256`, `192/512`, `128/384`, `96/256`, `32/64 Mi` | Collector `memory_limiter` 180/48 MiB, `service.role`-split alerts |

- The steady-state memory limits total `10176 MiB`. With one extra API replica during rollout, they total `11328 MiB`. Allow `12.125 GiB` of host RAM for the stack including the existing safety margin, excluding swap. If less is available, set `maxSurge: 0, maxUnavailable: 1` on `kodex-api`.
- The API and AOT training use a 640 MiB maximum heap. The worker appends `-Xmx3072m` in `KODEX_EXTRA_JAVA_OPTS` for concurrent history recovery, leaving 1 GiB of its container limit for memory outside the Java heap.
- PostgreSQL connection sum: `2*(8+8) + 8 = 40` steady, `56` at API surge peak, leaving 24 connections within `max_connections=80` for replication, LISTEN, admin, and `kodex-migrate`.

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
4. Emergency AOT bypass: set `KODEX_AOT_MODE=off` on `kodex-api` or `kodex-worker`. For AOT acceptance logs, temporarily set `KODEX_AOT_LOG=true` (enables `-Xlog:cds=info,class+load=info`), inspect shared class hits, then reset to `false`.
5. Quiescent Redis RDB cutover: set `KODEX_REDIS_APPENDONLY=no` in `kodex-runtime-config` before starting `redis` over an imported `dump.rdb`, verify keys and Streams, run `CONFIG SET appendonly yes` and wait for rewrite, then restore `KODEX_REDIS_APPENDONLY=yes` and restart.
