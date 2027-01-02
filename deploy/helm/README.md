# Kodex Helm Charts & Whitelist Packaging (`deploy/helm/`, HU39 R3)

Unified Helm deployment and migration Chart root (`kodex-infra`, `kodex-app`, and one-shot `kodex-migrate`) implementing HU39 R3 (`0.23.9 / PG33` live adoption → `0.23.10` JVM first rolling → `0.24.0+` unified rolling and migration engine).

## Directory Layout

| Path | Owner | Packaged into Chart `.tgz`? | Purpose |
| --- | --- | --- | --- |
| `kodex-infra/` | `kodex-infra` Release | Yes (whitelisted members + staged 14-file `files/`) | Retain StorageClass, 5 static PV/PVC pairs, PostgreSQL (with `postgres.probeDatabase: postgres`), Redis, shared `kodex-runtime-config`, and 5-component OTel observability stack. |
| `kodex-app/` | `kodex-app` Release | Yes (whitelisted members only) | Single-table `operation.phase` workloads (`kodex-api`, `kodex-worker`, temporary `kodex-bridge` + Headless/NetPol, optional `kodex-admin`, Caddy 2.11.7 `--watch` `kodex-l7` without Mac `:8443` compat, and `.10`/`.0` `kodex-migration-directive` preseal ConfigMap). |
| `kodex-migrate/` | One-shot `helm template` | Yes (whitelisted members incl. `driver/driver.sh`) | Unidirectional `sql` (`psql -X -qAt -v ON_ERROR_STOP=1`, termination log `<= 2 KiB`, `activeDeadlineSeconds <= 86400`) and `verify` (`migrate --verify-only --pg-pool-max-size 2`) Jobs with mandatory `schedulingGate` (`decision.sh` removed). |
| `environments/{production,rehearsal}/` | Non-secret env values | **Never** | Layer 2 environment baselines (`values-prod.yaml`, `values-rehearsal.yaml`); explicitly rejected from all `.tgz` archives. |
| `access/` | External cluster admin | **Never** | RBAC, ephemeral window grants (including Bridge B 3-object grant and single-Pod `schedulingGate` ungate template; zero `secrets` API or `pods/exec`), admission params, and `ValidatingAdmissionPolicy` manifests. |
| `package.py`, `whitelist.json`, `README.md` | Packaging entry point | **Never** | Pinned Helm 3.20.2 whitelist packager, archive auditor, OCI publisher, and anonymous read-back verifier. |

## Pinned Tooling & OCI Coordinates

- **Helm version**: `3.20.2` only (`HELM_DRIVER=configmap`, plugins disabled, zero `PATH` fallback).
- **Host-locked binary paths**:
  - MacBook (`darwin/arm64`): `/Users/stream/.local/lib/kodex-deploy/bin/helm-3.20.2`
  - Xiaoxin (`linux/amd64`): `/home/stream/.local/lib/kodex-deploy/bin/helm-3.20.2`
- **Official binary SHA-256 lock**: `whitelist.json` keeps `pinnedHelm.officialBinarySha256.{darwin/arm64,linux/amd64}` fail-closed `null` until verified out of band and locked per host.
- **Fixed OCI chart coordinates**:
  - Production (`mode=production`, `registry=ghcr.io/stream29`):
    - `oci://ghcr.io/stream29/charts/kodex-infra`
    - `oci://ghcr.io/stream29/charts/kodex-app`
    - `oci://ghcr.io/stream29/charts/kodex-migrate`
  - Rehearsal (`mode=rehearsal`): isolated pre-provisioned registry prefix only.

## Rejection & Integrity Guardrails

- **Closed whitelists**: `whitelist.json` enumerates exact chart files for `kodex-infra`, `kodex-app` (18 files incl. Bridge & Preseal templates), and `kodex-migrate` (9 files incl. `driver/driver.sh`, explicitly forbidding `decision.sh`).
- **Rejected paths & content**: `environments/`, `access/`, `charts/`, `decision.sh`, symlinks, pre-populated `kodex-infra/files/`, private values, secrets, `kind: Secret`, Helm hooks (`helm.sh/hook`), `lookup`/`tpl`, `ttlSecondsAfterFinished`, `pods/exec`, and retired `legacy0231`/`businessProtocol`/`compat` constructs.
