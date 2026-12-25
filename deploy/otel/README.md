# Kodex Phase 1 observability

This stack is for isolated verification. It does not install or change the backend, Postgres, Redis, production listeners, or the daily report. Do not launch it against production without separate authorization. Put it on a host other than the app host so the probe can still report an application-host failure.

## Versions and limits

| Service | Image | Starting limit |
| --- | --- | --- |
| OpenTelemetry Collector Contrib | `otel/opentelemetry-collector-contrib:0.132.0` | 256 MiB container; 180 MiB limiter, 16 trace export batches, 3 s per export |
| Prometheus | `prom/prometheus:v3.5.3` | 30 days or 2 GB of TSDB blocks, whichever is reached first; 10,000 exemplars in memory |
| Tempo | `grafana/tempo:2.9.2` | 7 days, subject to a separate hard filesystem quota; start with 4 GiB for blocks and WAL combined |
| Grafana | `grafana/grafana:12.3.6` | Provisioned dashboards, datasources and alert rules; no plugin downloads needed |
| Independent probe | `python:3.13.12-alpine3.23` | Every 10 s, at most 3 s per endpoint; stale results omitted after 30 s |

Tempo's time retention does not enforce a byte cap. Place the entire `/var/tempo` mount on a dedicated **quota-backed** directory or filesystem (see below). When the cap is reached, retention may fall short of 7 days or writes may fail; do not use an unbounded shared directory. Prometheus's size cap is not a filesystem quota: reserve additional space for its active head, WAL and compaction, and monitor the backing filesystem. Neither service ever writes telemetry to the application's databases.

## Launch the isolated stack

1. Use Docker Engine **28 or later** with Compose v2+ on a private node. Use the dedicated Compose bridge only for this stack; do not attach unrelated containers, enable direct routing, or add any wildcard/public port publishes. Host ports are fixed to `127.0.0.1`: OTLP gRPC `4317`, OTLP HTTP `4318`, Prometheus `19090`, Tempo `13200` and Grafana `13000`. Collector internal metrics `8888`, application scrape `9464`, probe scrape `9115`, and Tempo's ingest listener are bridge-only. Do not put any of these behind a public reverse proxy. Only OTLP is exposed to application senders, through a private tunnel.
2. Reserve quota-backed storage and give Tempo UID/GID `10001:10001` write access. For an **isolated Linux node with rootful Docker**, one option is a loop-mounted ext4 image. The following commands create a new filesystem; choose unused, telemetry-only paths. They are not needed if a quota-backed directory already exists.

   ```sh
   # Run only on the authorized observability node; these paths must be new.
   (
     set -eu
     sudo install -d -m 0700 /srv/kodex-otel
     sudo mkdir -m 0700 /srv/kodex-otel/tempo
     sudo test ! -e /srv/kodex-otel/tempo.img
     sudo fallocate -l 4G /srv/kodex-otel/tempo.img
     sudo mkfs.ext4 -q /srv/kodex-otel/tempo.img
     sudo mount -o loop,nodev,nosuid,noexec /srv/kodex-otel/tempo.img /srv/kodex-otel/tempo
     sudo mountpoint -q /srv/kodex-otel/tempo
     sudo install -d -o 10001 -g 10001 -m 0700 /srv/kodex-otel/tempo/data
   )
   ```

   The `data` directory exists only within the mounted filesystem; Compose must fail if the mount is missing. Mount before each launch or arrange mount ordering through the node's existing service manager. If using Docker user namespaces, apply the host-mapped ownership instead.
3. Create a private secret directory (`.secrets/` beside Compose by default). Install `otlp.crt` (server certificate and any intermediate chain), `otlp.key`, `otlp-token` (a random single-line bearer token, e.g. `openssl rand -hex 32`), and `grafana-password` (a different random password). The certificate's SAN must match the endpoint host name/IP the JVM uses. The directories must not be shared. On rootful Linux give `10001` read access to the Collector files and `472` read access to the Grafana password. Compose file secrets are read-only bind mounts; do not rely on Compose `uid`/`mode` overrides for file-backed secrets. Grafana reads the admin password on first initialization, not on change to an existing database.
4. From this directory, set the nonsecret values in `.env` or the environment. The probe origin must route **from the probe container on the other host** to the isolated application's health endpoint; `127.0.0.1` inside the probe is not the app host. Use HTTPS with a trusted CA where appropriate and no credentials or origin path. Then check and launch:

   ```sh
   export KODEX_TEMPO_DATA_DIR=/srv/kodex-otel/tempo/data
   export KODEX_PROBE_BASE_URL=https://isolated-app.private.example
   docker compose config --quiet
   docker compose up -d
   docker compose ps
   curl -fsS http://127.0.0.1:19090/-/ready
   curl -fsS http://127.0.0.1:13200/ready
   curl -fsS http://127.0.0.1:13000/api/health
   ```

   In Prometheus **Status → Targets**, expect `kodex-otel`, `kodex-collector`, `kodex-probe` and `prometheus` up. Check the two endpoint metrics separately. For a full-stack outage, run the same `python3 scripts/probe-kodex.py --base-url …` from a second private node if needed; its default scrape bind is `127.0.0.1:9115`. Prometheus and Grafana cannot notify on their own simultaneous disappearance.
5. From the app host, use a private SSH tunnel with explicit local and destination loopback bindings; use an authorized reachable SSH host alias. Set the app environment only on the authorized isolated process, place the OTLP token in the existing service secret mechanism, and trust the private CA using the JVM's JSSE truststore. Do not disable TLS verification.

   ```sh
   ssh -NT -o ExitOnForwardFailure=yes -L 127.0.0.1:4318:127.0.0.1:4318 otel-private
   ```

   ```sh
   export KODEX_OTEL_ENABLED=true
   export KODEX_OTEL_EXPORTER_OTLP_ENDPOINT=https://127.0.0.1:4318
   export KODEX_DEPLOYMENT_ENVIRONMENT=isolated
   # Inject KODEX_OTEL_EXPORTER_OTLP_BEARER_TOKEN from the same protected token.
   # Alternative: KODEX_OTEL_EXPORTER_OTLP_HEADERS='authorization=Bearer%20...'
   ```

   Supply the OTLP base endpoint, not `/v1/traces` or `/v1/metrics`; the JVM exporter appends the paths. The deployed Collector rejects unauthenticated OTLP and requires TLS even on loopback. The JVM's `http://127.0.0.1:4318` allowance is for a separate plaintext development/mock receiver only. From an operator workstation use a separate authenticated SSH forward for Grafana, then sign in to `http://127.0.0.1:13000/`. Tempo and Prometheus have no public authentication layer; leave them loopback-only.

## Metric and resource contract

All histogram units are seconds; Prometheus exposes classic `_bucket`, `_sum` and `_count` series for the bases below. Counter units in braces are OTLP annotations, not Prometheus name suffixes. Roll up physical attempts separately from logical calls and final turns.

| JVM OTLP instrument | Prometheus counter / histogram base | Dimensions (`.` becomes `_` in Prometheus) |
| --- | --- | --- |
| `kodex.provider.attempt.duration` (`s`) | `kodex_provider_attempt_duration_seconds` | Same as below; histogram carries trace exemplars |
| `kodex.provider.attempts` (`{attempt}`) | `kodex_provider_attempts_total` | `provider`, `model`, `operation` (`responses` / `compaction`), `outcome` (`success`, `http_error`, `transport_error`, `stream_error`, `cancelled`, `response_error`), `stage` (`send`, `response_headers`, `first_valid_event`, `termination`), optional `http.status_code` and `error.code` |
| `kodex.model.calls` (`{call}`) | `kodex_model_calls_total` | `operation`, `outcome`; `failure` is the logical-call failure selector |
| `kodex.turns` (`{turn}`) | `kodex_turns_total` | `outcome`; `failure` is the final-turn failure selector, not a failed attempt |
| `kodex.telemetry.dropped` (`{item}`) | `kodex_telemetry_dropped_total` | `signal` |
| `kodex.http.server.completions` (`{request}`) | `kodex_http_server_completions_total` | `request_class` (`terminal_report`, `file_transfer`, `probe`, `static`, `business`, `other`); zero-initialized at startup for all six classes, authoritative source for HTTP completion rates |
| `kodex.agents.running` (`{agent}`) | `kodex_agents_running` | Resource labels only; paired snapshot from `TurnStore.listActiveAgents(null)` via `Meter.batchCallback` (omitted until first successful read) |
| `kodex.agents.observed_at` (`s`) | `kodex_agents_observed_at_seconds` | Resource labels only; Unix seconds (`epochMs / 1000.0`) of the paired `kodex.agents.running` snapshot |
| `kodex.telemetry.heartbeat` (`s`) | `kodex_telemetry_heartbeat_seconds` | Resource labels only; JVM Unix seconds recorded every SDK collection cycle, independent of agent sampling |
| `kodex.http.server.requests` (`{request}`) | `kodex_http_server_requests_total` | `route` (template), `method`, `status_code`, `outcome` (`success`, `client_error`, `server_error`, `cancelled`); business-route diagnostics only, excluded from HTTP completion totals |
| `kodex.sse.handshake_to_first_business_frame` (`s`) | `kodex_sse_handshake_to_first_business_frame_seconds` | `route`, `outcome` (`first_frame`, `terminated_before_first_frame`) |
| `kodex.sse.connection.duration` (`s`) | `kodex_sse_connection_duration_seconds` | `route`, `termination_reason` (`completed`, `error`, `cancelled`, `revoked`, `expired`, `timeout`, `unknown`) |
| `kodex.turn.enqueue.wait` (`s`) | `kodex_turn_enqueue_wait_seconds` | `outcome` (`claimed`, `cancelled`, `expired`, `unknown`) |
| `kodex.turn.execution.duration` (`s`) | `kodex_turn_execution_duration_seconds` | `stage` (`execution`, `model`, `other`), `outcome` (`success`, `failure`, `cancelled`) |

Resource attributes: `service.name=kodex-cloud-backend`, `service.instance.id` (hostname-free process UUID), `service.version` (build), and `deployment.environment.name`. `target_info` supplies the deployment annotations; they show when a version's telemetry first appeared, not when it was deployed. Keep provider, model, error, route and operation values bounded at source. Request/session/trace/upstream IDs are not metric labels; `trace_id` and `span_id` are exemplar metadata, not series dimensions. Allowlisted upstream correlation metadata belongs only on spans, and only when received.

The Collector limits ingress payloads, rejects over-budget work, removes unapproved resource, scope, span, event and metric attributes, and clears span status messages. It accepts no logs pipeline. This is defense in depth: a key allowlist cannot sanitize arbitrary values under approved fields, span names or other trace metadata. The authenticated JVM sender must only record controlled fields, route templates and safe names. Do not export prompts, thoughts, replies, tool payloads, paths, request/response bodies, headers, credentials, cookies, full URLs or exception messages.

Probe metrics share the fixed `endpoint` label (`/healthz`, `/readyz`):
`kodex_probe_up`, `kodex_probe_http_status_code`, `kodex_probe_ttfb_seconds`, `kodex_probe_last_attempt_timestamp_seconds`.
A fresh 503 is `kodex_probe_up=0`, with status and TTFB; a fresh network failure has status `0` and no TTFB. A stopped or stale probe has no endpoint samples (also check the scrape metric `up{job="kodex-probe"}`). This probe measures first response byte from the observation node, not user first paint.

## Verify queries, exemplar drilldown and alert recovery

1. In the isolated backends, send one entry validation 400 and use a mock provider to produce an upstream 400, a 200-then-stream failure and a success. Include an upstream 400 with no error detail. Use multiple scrape intervals and sampling enabled for this run. Confirm entry `status_code="400"` and upstream `http_status_code="400"` are separate, and that one failed and one successful attempt in the same successful final turn do not become a failed turn.
2. In Grafana **Explore → Kodex Tempo**, run `{ resource.service.name = "kodex-cloud-backend" && status = error }` and open the trace by the local diagnostic `trace_id`. Check that A's enqueue span and B's consumer and outbound spans have the same trace ID, distinct `service.instance.id`, and that the consumer's parent span ID equals the enqueue span ID. Confirm the relevant request ran once and that authorization, raw bodies, cookies, URLs and exception messages are absent. Confirm missing optional provider fields stay missing.
3. In **Kodex → Kodex | Phase 1 observability**, zoom to the mock request, select a marker in **Provider failed attempt latency and trace exemplars**, and follow the `trace_id` link into **Kodex Tempo**. Confirm it opens the same failed attempt, not just a nearby trace. The two Provider rate panels also request exemplars. If no marker shows up, verify Prometheus Targets, the OTLP histogram exemplar and its OpenMetrics negotiation, then query Prometheus directly:

   ```sh
   curl -fsSG http://127.0.0.1:19090/api/v1/query_exemplars \
     --data-urlencode 'query=kodex_provider_attempt_duration_seconds_bucket{http_status_code="400"}' \
     --data-urlencode "start=$(($(date +%s)-900))" \
     --data-urlencode "end=$(date +%s)"
   curl -fsSG http://127.0.0.1:13200/api/search \
     --data-urlencode 'q={ resource.service.name = "kodex-cloud-backend" && status = error }'
   ```

   Exemplars are bounded, sparse and require a sampled context; if the trace has expired or export failed, use the retained local diagnostic rather than guessing.
4. Verify both Prometheus `/alerts` and Grafana **Alerting → Alert rules**. Only Grafana is provisioned for native alerting here; Prometheus evaluates equivalent rules with no notification receiver configured. Keep notification routing off for isolated checks; configure one authorized receiver only after operational approval.

   | Alert | Isolated trigger | Recovery |
   | --- | --- | --- |
   | Provider 400 | First verify one 400 does not fire. Over a 5m window accumulate at least 20 attempts and at least 3 HTTP 400s at >10% per provider/model/environment; keep that state for 2m. | Return to successes until the rate is ≤10%, or either volume gate clears. |
   | Turn failure | >5% of at least 10 finished turns in 10m, sustained 5m. | Final successes lower the rate to ≤5%, or volume falls below 10. |
   | SSE disconnect | >5% of at least 10 SSE terminations per route in 10m are `error`/`timeout`, sustained 5m. | The rate falls to ≤5% or volume falls below 10. Unknown and cancelled are separate. |
   | Telemetry loss | Make the isolated Tempo sink slow/unavailable while sending spans until queue/refusal/final-send failures rise. A positive 5m rate for a minute fires. | Restore the sink and wait for the 5m loss slope to reach zero. Use the separate Collector scrape rule if the Collector itself is missing. |
   | Probe unavailable | Return 503 from `/readyz` for at least 45s while `/healthz` remains 200. Unreachable app with a live probe is another valid trigger. | Return a fresh HTTP 2xx from the affected endpoint. |
   | Probe missing | `docker compose stop probe` for at least 45s; do not mistake missing endpoint samples for fresh failures. | `docker compose start probe`; confirm the scrape and both endpoint samples return, regardless of HTTP status. |
   | Collector scrape missing | Stop only the isolated Collector until either scrape has been absent or failing for 1m. | Restart it and confirm both scrapes are `up=1`. |
   | Instances missing | Fewer than `kodex:expected_jvms` fresh (`0 ≤ now - heartbeat < 60s`) six-class-complete UUIDs for 1m (or `kodex:expected_jvms` absent). Overlap (`> N`) and window warm-up do not trigger this alert. Grafana sets `noDataState: Alerting`. | Restore all `N` instances with fresh heartbeats and all six `request_class` series. |
   | Agent snapshot missing | No valid, fresh, paired, non-conflicting `kodex_agents_running` snapshot for 1m (or `kodex:expected_jvms` absent). Grafana sets `noDataState: Alerting`. | Restore a fresh paired snapshot whose `observed_at` is within `[0, 60s)`. |

   Allow one or two additional evaluation intervals for scrape and scheduler lag. For counters, let Prometheus scrape a baseline before generating the burst, and generate comfortably more than the minimum to account for scrape alignment. For loss, inspect the source in `kodex:telemetry_loss_per_second:rate5m` and queue pressure (`otelcol_exporter_queue_size` / `otelcol_exporter_queue_capacity`). Do not add rates across boundaries. If telemetry cannot be sent at all, the SDK drop metric cannot report that outage until a path returns; consult the local diagnostic and independent probe.

## Capacity gate: Xiaoxin or a dedicated node

- Run the same isolated peak waveform with OTel off and on. Record completed turns/second, entry and turn p95, SSE first-frame and connection behavior, app CPU/RSS, and independent probe availability/TTFB. Confirm an absent Collector does not change readiness, completion, SSE delivery, or bounded shutdown.
- Record accepted spans and metric points per second at sustained peak and bursts; correlate CPU, RSS, queue depth and failed sends per service. Query `prometheus_tsdb_head_series{job="prometheus"}`, series growth, and scrape sample counts/limits. Break down the largest cohorts by version, process and histogram dimensions.
- Measure Tempo block/WAL growth and Prometheus TSDB head/WAL/block growth on disk under representative traffic **and** an Explore query. Project 7d/30d with peak and compaction headroom; test the isolated hard cap and recovery, not on a shared disk. Record host uptime, restarts, network loss, tunnel recovery, disk contention and the effect on the user's development work.
- Prefer Xiaoxin only if measured headroom, availability and the agreed app-overhead thresholds hold together at peak without competing with shared work. Otherwise put the stack on a dedicated always-on private node. Use the measurements to confirm retention, sampling and alert thresholds before any production decision.

## Roll back without changing app behavior

1. Set **`KODEX_OTEL_ENABLED=false`** (or unset it) in the **authorized** app service environment. Use the existing graceful restart mechanism only for affected instances; settings are read at process startup. Leave the app routing, Postgres/Redis wiring, `/healthz`, `/readyz`, local logs and daily report collector/job unchanged. Roll one isolated instance at a time if others are still serving verification work.
2. Confirm business traffic, SSE, both health checks, existing structured logs and the scheduled daily report still work. Verify the restarted app stops sending new OTLP; earlier points/spans can remain until retention. Empty dashboards after disabling export are expected, not evidence of zero failures. Remove the app's OTLP credentials/tunnel only after confirming the app is on the disabled configuration.
3. If no longer needed, stop the isolated telemetry services with `docker compose down` (preserves stored data). Keep the independent probe running if it is still the active health monitor; `down` stops it too. Do not use `down -v`, delete the Tempo data, unmount shared storage, or change production without separate authorization. For a disposable isolated validation project you own, remove its volumes and temporary files after confirming nothing uses them.

## Production override (same Docker engine)

For production deployments sharing the existing Docker engine, layer `docker-compose.prod.yml` onto `docker-compose.yml` with the Phase A-verified Docker context and explicit project name `-p kodex-otel-prod`. This stack manages only `collector`, `prometheus`, `tempo`, `grafana`, and `probe` with CPU, memory, and log limits (`local`, `max-size: 10m`, `max-file: 3`), a dedicated bridge network, and loopback-only query ports (access remotely via an authorized tunnel). When `probe` shares the backend host, it cannot detect whole-host loss; container `127.0.0.1` is not the host, so point `KODEX_PROBE_BASE_URL` at a reachable private host/gateway name (e.g. `host.docker.internal`) with valid TLS verification (if a private CA is required, mount it read-only and set `SSL_CERT_FILE`).

Required production setup before starting (after Phase D passes and Phase E authorization is granted):

1. Copy `alerts/kodex-expected-jvms.yml.example` outside version control and set `kodex:expected_jvms` for `deployment_environment_name="production"` to the exact JVM count `N` verified from the service manager or deployment manifest in Phase A.2. Export `KODEX_EXPECTED_JVMS_FILE` to that path (the override fails closed if unset).
2. Export `KODEX_TEMPO_DATA_DIR`, `KODEX_PROBE_BASE_URL`, `KODEX_OTEL_SECRET_DIR`, and any Phase D-adjusted `KODEX_OTEL_*_CPUS` / `KODEX_OTEL_*_MEM_LIMIT` / `KODEX_PROMETHEUS_RETENTION_*` values. Check config before starting:

   ```sh
   docker --context <CONTEXT> compose -p kodex-otel-prod \
     -f docker-compose.yml -f docker-compose.prod.yml config --quiet
   ```

3. On the target JVM(s) (controlled switch in Phase E only, after confirming the TLS chain/SAN against the JVM truststore without disabling verification or overwriting global truststores), inject:
   - `KODEX_OTEL_ENABLED=true`
   - `KODEX_OTEL_EXPORTER_OTLP_ENDPOINT=https://<verified-host>:4318` (base URL without `/v1/*`)
   - `KODEX_OTEL_EXPORTER_OTLP_BEARER_TOKEN` (from protected deployment secret storage)
   - `KODEX_DEPLOYMENT_ENVIRONMENT=production`
   - `KODEX_OTEL_ROOT_SAMPLE_RATIO=<approved-ratio>`
4. **Expected Prometheus names** (`UnderscoreEscapingWithSuffixes`, to be confirmed against Phase D real samples): `kodex_http_server_completions_total`, `kodex_agents_running`, `kodex_agents_observed_at_seconds`, and `kodex_telemetry_heartbeat_seconds`. All coverage and window-validity rules run in the `kodex-coverage` group of `alerts/kodex-alerts.yml`; both `KodexInstancesMissing` and `KodexAgentSnapshotMissing` are separated from Collector/drop alerts, handle empty vectors explicitly, and use `noDataState: Alerting` in Grafana (only Grafana dispatches notifications to approved recipients).
5. **Executor coverage note**: `kodex_provider_attempts_total`, `kodex_provider_attempt_duration_seconds`, and `kodex_model_calls_total` cover JVM `OpenAiClient` HTTP / WS v2 Responses and compaction calls; external ACP subprocess executions are not covered by provider attempt metrics.
6. **Rollback**: restore the backend's disabled OTel config and restart only the affected backend service using its normal service manager; stop only the five services in `-p kodex-otel-prod` without `-v` and never touch or rebuild unrelated containers.
