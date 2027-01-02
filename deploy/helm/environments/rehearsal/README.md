# Isolated Rehearsal & Static 2A Baselines (`environments/rehearsal/`)

Non-secret isolated defaults for disposable k3s rehearsal and offline `:integration-test:static2A` validation (`kodex-infra` and `kodex-app`). Never references production hosts, storage paths, domains, or `ghcr.io/stream29/*` images, and disables Web Push (`webPush.enabled: false`).

- **`infra/values-rehearsal.yaml`**: isolated `rehearsal-k3s-node`, `/var/lib/kodex-rehearsal-k3s/*`, `.invalid` origins, and `deploymentEnvironment: "rehearsal"`. Supply all 7 pinned `@sha256` digests in the rehearsal / 2A overlay.
- **`app/values-rehearsal.yaml`**: isolated app defaults; supply per-role `.invalid` test digests (or isolated rehearsal digests), versions, `l7.tlsDir` (temporary private cert directory for offline `caddy validate`), and L7 routing fields in the overlay.
