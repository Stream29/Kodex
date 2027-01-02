# Kodex Native Helm Charts (`deploy/helm/`)

Two thin native Helm Charts (`kodex-infra` and `kodex-app`) for single-node k3s deployment and rolling upgrades. No external packager, whitelist staging, VAP shell, or Helm migration Job Chart.

## Directory Layout

| Path | Release | Contents |
| --- | --- | --- |
| `kodex-infra/` | `kodex-infra` | Retain StorageClass, 5 pre-bound PV/PVC pairs (`helm.sh/resource-policy: keep`), hardened PostgreSQL 17 (read-only root + socket/tmp/data mounts), Redis 8 (optional probe ACL), `kodex-runtime-config`, 5-component OTel stack + JVM `:probe` Deployment, and committed sole-original `files/` (9 base OTel + 2 optional capacity rule files). |
| `kodex-app/` | `kodex-app` | Per-role `kodex-api`, `kodex-worker`, optional `kodex-bridge` + guard Service/NetworkPolicy, optional `kodex-admin`, Caddy 2.11.7 `--watch` `kodex-l7` (`l7.tlsDir` directory projection without `subPath`), NodePort `30443` `Local` → L7, and per-role native JSON `kodex-migration-directive` ConfigMap + one-time `cp -L` bootstrap anchor `initContainer`. |
| `environments/{production,rehearsal}/` | Non-secret env baselines | Environment defaults (`values-prod.yaml`, `values-rehearsal.yaml`); all image digests and per-step inputs come from an explicit `CURRENT.yaml` overlay. |

## Invocation & Security Contract

- Always render/apply directly from the chart directory with explicit `-n <namespace>`, `-f <env-values>`, and `-f <current-values>`:
  ```sh
  helm upgrade --install kodex-infra ./deploy/helm/kodex-infra -n kodex \
    -f ./deploy/helm/environments/production/infra/values-prod.yaml -f CURRENT-infra.yaml --wait --timeout 5m
  helm upgrade --install kodex-app ./deploy/helm/kodex-app -n kodex \
    -f ./deploy/helm/environments/production/app/values-prod.yaml -f CURRENT-app.yaml --wait --timeout 5m
  ```
- **Fail-closed digests**: both `values.schema.json` files require `@sha256:<64-hex>` on every workload image and reject `:latest`; no third-party tag defaults or incomplete production values can deploy directly.
- **Hardened pods**: non-root, `allowPrivilegeEscalation: false`, `capabilities.drop: [ALL]`, `readOnlyRootFilesystem: true`, `serviceAccountName: default`, `automountServiceAccountToken: false`, credentials exclusively from external `Secret` references.
- **Static validation**: run `:integration-test:static2A` (`helm lint`, `helm template`, and `caddy validate` across `b-only`/`dual-route`/`a-only`/`maintenance` using private `.invalid` test values and a temporary `l7.tlsDir`).
