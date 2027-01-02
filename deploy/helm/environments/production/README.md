# Production Environment Baselines (`environments/production/`)

Non-secret defaults for the `xiaoxin-ubuntu` single-node k3s stack (`kodex-infra` and `kodex-app`). These files are intentionally incomplete: all workload images default to `null` and MUST be supplied as verified `linux/amd64` `@sha256:<64-hex>` digests in `CURRENT.yaml`.

- **`infra/values-prod.yaml`**: sets node affinity, 5 local PV hostPaths/capacities, production URLs, and baseline resources/probes. Supply approved upstream digests (Postgres, Redis, OTel Collector, Prometheus, Tempo, Grafana), the U3 read-back `:probe` digest, and live-verified `trustedProxies`/`probeBaseUrl`/`hostAliases`/ACL/capacity toggles in `CURRENT.yaml`.
- **`app/values-prod.yaml`**: sets Service/NodePort `30443 Local`, pool/resource defaults, and JVM flags. Supply per-role pinned `@sha256` images, versions, replicas, `worker.strategy`, `bridge.{enabled,guardEnabled}`, `l7.{image,stage,sourceVersion,targetVersion,generation,bridgeDeadlineEpoch,defaultSni,probeHost,edges.ecs}`, and optional `.10` preseal / `.0` target-migration native JSON payloads in `CURRENT.yaml`.
