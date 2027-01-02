# Kodex Phase 1 observability

Production uses the existing macOS Docker Desktop engine (`desktop-linux`), not a second host. The backend stays under `launchd`; PostgreSQL and Redis stay under Homebrew. This stack does not manage them or replace log monitoring. A same-host probe cannot detect loss of the whole host. Production is a separate, authorized operation; never point the isolated stack at production.

## Versions and limits

| Service | Image | Starting limit |
| --- | --- | --- |
| OpenTelemetry Collector Contrib | `otel/opentelemetry-collector-contrib:0.132.0` | 256 MiB container; 180 MiB limiter, 16 trace export batches, 3 s per export |
| Prometheus | `prom/prometheus:v3.5.3` | 30 days or 2 GB of TSDB blocks, whichever is reached first; 10,000 exemplars in memory |
| Tempo | `grafana/tempo:2.9.2` | 7 days, subject to a separate hard filesystem quota; start with 4 GiB for blocks and WAL combined |
| Grafana | `grafana/grafana:12.3.6` | Provisioned dashboards, datasources and alert rules; no plugin downloads needed |
| Independent probe | `eclipse-temurin:25-jre-noble` (arm64 digest) + `:probe:shadowJar` (`probe-all.jar`) | 192 MiB container (`-Xms16m -Xmx64m`); every 10 s, at most 3 s per endpoint; stale results omitted after 30 s |

The nine shared Phase 1 config/alert/dashboard files live solely under `../helm/kodex-infra/files/otel/` and are reverse-mounted by `docker-compose.yml` (no duplicate copies under `deploy/otel/`). Build `./gradlew :probe:shadowJar` (or set `KODEX_PROBE_JAR`) before starting Compose.

Tempo's time retention does not enforce a byte cap. Place the entire `/var/tempo` mount on a dedicated **quota-backed** directory or filesystem (see below). When the cap is reached, retention may fall short of 7 days or writes may fail; do not use an unbounded shared directory. Prometheus's size cap is not a filesystem quota: reserve additional space for its active head, WAL and compaction, and monitor the backing filesystem. Neither service ever writes telemetry to the application's databases.

## Optional JFR profiling (isolated rehearsal only)

JFR profiling is an opt-in overlay. The unchanged first-phase stack remains the
five services in `docker-compose.yml` plus `docker-compose.prod.yml`; do not add
the overlay unless the profiling budget and private certificates have been
approved.

Use the disposable project, `dc` function, private `$D`, probe trust mount and two synthetic JVMs from Phase D below. Reserve an unused loopback port, verify both image digests against the overlay and keep notifications disabled. Check the two configurations separately:

```bash
dc config --services  # five, without profile secrets
export KODEX_PYROSCOPE_DATA_DIR="$D/pyroscope" KODEX_PYROSCOPE_SECRET_DIR="$D/profile-secrets"
export KODEX_PYROSCOPE_PROXY_PORT=24040
jfrdc() { dc -f docker-compose.jfr.yml "$@"; }
jfrdc config --quiet
jfrdc config --services  # seven
```

The overlay adds only `grafana/pyroscope:2.5.1` and `nginx:1.27-alpine`.
Pyroscope has no published port and is reachable only from the profile network.
NGINX publishes the profile endpoint on `127.0.0.1:${KODEX_PYROSCOPE_PROXY_PORT:-14040}`
and is also reachable by Grafana on the telemetry network. JVM writes and the
two read roles use separate bearer files and separate client certificates. The
writer permits only `POST /push.v1.PusherService/Push`; Grafana permits only
`ProfileTypes` and `SelectMergeStacktraces`; the 1901 reader permits only
`SelectSeries` and `SelectMergeStacktraces`. TLS is required at the proxy,
request bodies are bounded, and proxy caching, retries, tenant headers and
request-body logging are disabled.

Verify a separate hard quota on the pre-created `/data` bind source (UID 10001 writable). Compose does not enforce a host quota. Never share a volume, client CA, token or proxy across environments. Use these files outside Git; grant only the required UIDs read access to file secrets:

- Proxy (101): `server.crt` with IP SAN `127.0.0.1` and DNS SAN `pyroscope-proxy`, `server.key`, `client-ca.pem` and all three token files. Use TLS 1.2+ and clientAuth certificates with the **entire** subject `CN=kodex-writer`, `CN=kodex-grafana` or `CN=kodex-1901`. Issue three independent random tokens, each 64 lowercase hex characters on one line: `writer.token`, `grafana.token`, `1901.token`. Never reuse OTLP credentials or dump the generated NGINX configuration.
- Grafana (472): only `grafana.token`, `grafana.crt`, `grafana.key` and `server-ca.pem` for this integration. Provisioning reads these files into secure fields. The telemetry network carries HTTPS; only the private proxy-to-Pyroscope hop uses HTTP.
- JVM and 1901 each need their own matching client chain/key, bearer and trust for `server-ca.pem`. Configure the writer's TLS identity on its HTTPS client (a private process keystore if using JSSE defaults); a bearer alone is insufficient. Verify CA and SAN without weakening global trust or changing OTLP credentials. 1901 separately reads coverage via the existing Prometheus `GET /api/v1/query_range`, not the profile proxy.

The backend-side contract remains independent of this Compose overlay:
`KODEX_JFR_PROFILING_ENABLED` defaults to false and is effective only with
`KODEX_OTEL_ENABLED=true`; `KODEX_PYROSCOPE_PUSH_ENDPOINT` is the HTTPS base
(`https://127.0.0.1:14040` at the default port, `https://127.0.0.1:24040` here) and the writer appends
`/push.v1.PusherService/Push`; `KODEX_PYROSCOPE_BEARER_TOKEN` is a distinct
secret. The default hard limits are 10 ms sampling, 512 allocation events/s,
60 s buckets with 10 s lateness, 4 active buckets, depth 64, 2048 unique
stacks, 1 MiB encoded profile, queue 8, one in-flight push, and 3 s connect /
5 s request / 64 KiB response HTTP budgets. Reconcile any overrides with the proxy (1536 KiB writes, 32 KiB reads), backend and capacity limits first.

`pyroscope.yaml` selects v2 filesystem storage, synchronous segment writes,
disabled self-profiling/analytics, and a non-zero `48h` retention period. The
profile endpoint is configured in `grafana/provisioning/datasources/kodex.yaml`
with UID `kodex-pyroscope`. Tempo correlations accept either the four core
Resource attributes (`service.name`, `deployment.environment.name`,
`service.instance.id`, `service.version`) or the five-attribute set that adds
`service.role` (`api`, `worker`, or `all`), extracting only the four core
attributes and span `startTime` in milliseconds. A valid link opens
`kodex-jfr-flamegraph` with `time.window=120000`; it never manufactures a
Pyroscope profile ID. The dashboard has separate execution and allocation
`queryType=profile` panels with exact equality matchers for all four labels.
The lower panels show source sample counts, allocation weight, active push states, cumulative drops, bucket age and queue depth at scrape time. They do not fill missing data with zeros. Tempo can retain a trace for seven days even after its 48-hour profiles expire.

### Acceptance, capacity and rollback

1. Record the five-service baseline. In the isolated overlay recreate Grafana with its optional mounts and add only `pyroscope` and `pyroscope-proxy`. Check role and method restrictions, certificate verification, absence of bodies and tenant headers in logs/upstream metadata, and no host Pyroscope port. Use `KODEX_JFR_PROFILING_ENABLED=true` only in the isolated JVMs with the writer settings above.
2. Run distinct execution and allocation hotspots across two JVMs, including concurrent background work and a restart. From **Explore → Kodex Tempo**, open a slow server span and follow **JFR | Same JVM around span start**. Verify all four labels, including the selected row's UUID, and start ±60 s by bucket start, not the full long span. Missing, conflicting or unknown identities must not broaden queries. Compare `jfr_exec:samples:count:events:count` counts and `jfr_alloc:space:bytes:events:count` estimated bytes with source buckets and 1901 readback. Allow settlement and scrape delay; check the following two minutes as well. Missing, sparse, stale or inconsistent evidence is not success. For a lost receipt, read back once visible; never replay a push.
3. Before comparing baseline, sampling and concurrent push/query loads, set numeric limits for throughput, p95, SSE first frame, CPU, RSS, GC, I/O, network and loss. Use the smaller remaining host/engine budget after reserves. Add 1.25 CPUs, 1152 MiB and up to 60 MiB rotated logs for both containers, plus N JVMs' sampling/queue costs, extra metrics, TSDB and query peaks. For N JVMs the encoded ceiling is `2 × N × 1 MiB/min` before framing. Size the hard quota from **measured peak on-disk growth/s × (172800 s + cleanup lag)** plus compaction copies, DLQ, metastore, Raft/WAL and safety reserve. Separately bound local JFR repository permissions, age, size and quota, including open chunks, concurrent recordings and crash residue.
4. Stop new writes at the agreed high-water mark. Rehearse saturation and restart only on disposable storage. Require eviction, free-space recovery and readable indexes before resuming new buckets; retain historical gaps. Missing measurements, leakage or exceeded limits block rollout.
5. Roll back by disabling only `KODEX_JFR_PROFILING_ENABLED` and restarting the identified test JVMs with OTel unchanged. Stop and remove only `pyroscope-proxy` and `pyroscope` with `jfrdc`; recreate Grafana using `dc` without the overlay. Check removal of the correlation, dashboard and prunable source, revoke profile credentials, and confirm no new writes or leaked resources. Verify traces, metrics, readiness, requests, SSE, log triage and watermarks. Retain redacted evidence and release only this run's fixtures; do not delete shared data or other recordings.

## Phase D: isolated Docker Desktop rehearsal

Use Engine **28 or later** and Compose v2+. Before starting, check the capacity gate below, the coordinator's build checks and the candidate JAR digest. Work in a clean Bash shell (no production credentials, JVM options, proxy settings or `.env`). Set `D` to a new private absolute directory outside Git, `JAVA_HOME` to the isolated JDK and `JAR` to the absolute path of the candidate with embedded web assets. Supply these isolated fixtures first:

- Dedicated empty PostgreSQL `127.0.0.1:25432` (database `kodex`, roles `kodex_app` and `kodex_sql_ro` initialized per the backend bootstrap) and Redis `127.0.0.1:26379`. Both JVMs share only these data stores. Put the respective single-line passwords in `$D/pg-password`, `$D/pg-ro-password`, `$D/redis-password`. Verify ownership of the listeners, not just their ports.
- `$D/tempo` on a separate hard-quota mount, writable by UID 10001. Verify the mount before launch. `$D/secrets/` must contain `otlp.crt` (chain, IP SAN `127.0.0.1`, trusted by the isolated JDK), `otlp.key`, `otlp-token` (random single-line token) and `grafana-password` (different random secret). Ensure the first three are readable by UID 10001 and the password by UID 472; Compose file secrets are bind mounts. Never print tokens or alter global trust stores.
- `$D/backend.crt` and `$D/backend.key` for both isolated JVMs (IP SAN `127.0.0.1`), `$D/backend-ca.pem` for the probe and curl. Verify Desktop can reach the host loopback listener; if it cannot, stop rather than exposing an isolated backend publicly.
- Reserve the ports below. Stop if any port, project, network or volume already exists. Use a fresh project per independent run and no notification receivers.

From `deploy/otel/`, configure the same two Compose files as production, with a temporary probe trust mount and `isolated` topology:

```bash
set -eu
umask 077
: "${D:?}" "${JAVA_HOME:?}" "${JAR:?}"
test -x "$JAVA_HOME/bin/java" && test -r "$JAR" || exit 1
P="kodex-otel-d-$(date +%s)-$$"
export KODEX_EXPECTED_JVMS_FILE="$D/expected.yml" KODEX_TEMPO_DATA_DIR="$D/tempo"
export KODEX_OTEL_SECRET_DIR="$D/secrets" KODEX_PROBE_BASE_URL=https://127.0.0.1:28443
export KODEX_OTEL_GRPC_PORT=24317 KODEX_OTEL_HTTP_PORT=24318
export KODEX_PROMETHEUS_PORT=29090 KODEX_TEMPO_PORT=23200 KODEX_GRAFANA_PORT=23000
sed -e 's/name: production/name: isolated/' -e 's/vector(1)/vector(2)/' \
  alerts/kodex-expected-jvms.yml.example > "$D/expected.yml"
chmod 644 "$D/expected.yml" "$D/backend-ca.pem"
cat > "$D/probe.yml" <<'YAML'
services:
  probe:
    environment:
      KODEX_PROBE_CA_FILE: /opt/backend-ca.pem
    volumes:
      - ${D}/backend-ca.pem:/opt/backend-ca.pem:ro
YAML
export D
: > "$D/empty.env"
dc() {
  [[ "$P" == kodex-otel-d-* ]] || return 1
  docker --context desktop-linux compose --env-file "$D/empty.env" -p "$P" \
    -f docker-compose.yml -f docker-compose.prod.yml -f "$D/probe.yml" "$@"
}
dc config --quiet
dc ps -a
docker --context desktop-linux network ls --filter "name=$P"
docker --context desktop-linux volume ls --filter "name=$P"
lsof -nP -iTCP -sTCP:LISTEN | grep -E ':(24317|24318|29090|23200|23000|28443|28444) ' && exit 1
```

Check the rules and start only after confirming no conflicts. Use a temporary, non-repository `promtool test rules` suite under `$D` referencing `/etc/prometheus/alerts/kodex-alerts.yml` and `/etc/prometheus/kodex-expected-jvms.yml`, with `evaluation_interval: 15s`. Include empty input, one missed scrape, a full 60s hole, four repeats of a frozen heartbeat, UUID overlap, a missing latest pair, and equal-time ties with equal and conflicting counts.

```bash
chmod 644 "$D/cases.yml"  # Synthetic data only; readable by the Prometheus image user.
dc run --rm --no-deps --entrypoint /bin/promtool prometheus check config /etc/prometheus/prometheus.yml
dc run --rm --no-deps --entrypoint /bin/promtool -v "$D/cases.yml:/tmp/cases.yml:ro" \
  prometheus test rules /tmp/cases.yml
dc up -d collector prometheus tempo grafana probe
dc ps
curl -fsS --retry 12 --retry-connrefused http://127.0.0.1:29090/-/ready
curl -fsS --retry 12 --retry-connrefused http://127.0.0.1:23200/ready
curl -fsS --retry 12 --retry-connrefused http://127.0.0.1:23000/api/health
```

Run both isolated JVMs, with secrets scoped to their subshells. Check the first startup log for schema initialization before starting the second. Do not send test traffic until baseline collection. The probe sends two background GETs to the first JVM per cycle; account for actual completions separately.

```bash
jvm() {
  local port=$1
  export HOME="$D/home-$port" KODEX_DEPLOYMENT_ENVIRONMENT=isolated
  mkdir -p "$HOME"
  cd "$HOME"
  export KODEX_PG_PASSWORD="$(cat "$D/pg-password")" KODEX_PG_RO_PASSWORD="$(cat "$D/pg-ro-password")"
  export KODEX_REDIS_PASSWORD="$(cat "$D/redis-password")"
  export KODEX_OTEL_ENABLED="$2" KODEX_OTEL_ROOT_SAMPLE_RATIO="$3"
  if [ "$2" = true ]; then
    export KODEX_OTEL_EXPORTER_OTLP_ENDPOINT=https://127.0.0.1:24318
    export KODEX_OTEL_EXPORTER_OTLP_BEARER_TOKEN="$(cat "$D/secrets/otlp-token")"
  fi
  exec "$JAVA_HOME/bin/java" -Duser.home="$HOME" -jar "$JAR" serve \
    --host 127.0.0.1 --port "$port" --tls-cert "$D/backend.crt" --tls-key "$D/backend.key" \
    --pg-host 127.0.0.1 --pg-port 25432 --pg-database kodex --pg-user kodex_app --pg-ro-user kodex_sql_ro \
    --redis-uri redis://127.0.0.1:26379 --turn-key-prefix "$P:turn"
}
jvm 28443 true 0 >"$D/a.log" 2>&1 & A=$!
curl -fsS --cacert "$D/backend-ca.pem" --retry 10 --retry-connrefused https://127.0.0.1:28443/readyz
jvm 28444 true 0 >"$D/b.log" 2>&1 & B=$!
curl -fsS --cacert "$D/backend-ca.pem" --retry 10 --retry-connrefused https://127.0.0.1:28444/readyz
query() { curl -fsSG http://127.0.0.1:29090/api/v1/query --data-urlencode "query=$1"; }
query 'kodex:expected_jvms{deployment_environment_name="isolated"}'
query 'kodex_http_server_completions_total{job="kodex-otel",deployment_environment_name="isolated"}'
query '{__name__=~"kodex_agents_running|kodex_agents_observed_at_seconds|kodex_telemetry_heartbeat_seconds",deployment_environment_name="isolated"}'
query 'kodex_probe_up{job="kodex-probe"}'
query '{__name__=~"kodex:http_server_completions:rate(1m|5m)_(total|by_class)|kodex:agents_running:current|kodex:agents_observed_at_seconds:current",deployment_environment_name="isolated"}'
```

Repeat the queries after scraping and window warm-up. Require two UUIDs, six cumulative series each (idle classes at zero), two fresh pairs and heartbeats, both probe endpoints up and all four targets healthy. Verify unauthenticated OTLP is rejected and authenticated exports reach both pipelines. Open `http://127.0.0.1:23000/d/kodex-phase1?var-environment=isolated`. Compare raw deltas, not extrapolated rates, for every class. Repeat with `true 1` for traces and `false 0` for the off baseline and rollback, stopping the identified test PIDs between runs. Record UUIDs, timestamps, load, resource usage and alert transitions before cleanup.

## Metric and resource contract

`request_class` follows the matched method and handler, including auth failures. `terminal_report` is the independent POST; `file_transfer` includes binary business reads/writes and independent transfers; `probe` includes readiness 503; `static` covers GET/HEAD hits including 304/406 but not 404; `business` includes business 404 and SSE; `other` includes unmatched calls, CLI 426 and WebSocket handshakes. SSE counts at termination, WebSocket at session entry or rejection, never per frame. Only the six cumulative completion series feed total QPS.

Every 15s, test source heartbeat age `[0,60s)` and six-class presence over the last 60s by environment and UUID. A window needs the same `N` fresh identities including the left baseline, all 5 or 21 readiness ticks, two or more raw points per class and an advancing source heartbeat inside that window. Rate each counter before summing. A missed scrape can pass; a stale cache cannot sustain coverage. Agent reads run every 10s with a 5s deadline. Failed reads preserve the previous value and time. Only the newest fresh, paired sample counts; tied counts must agree.

All histogram units are seconds; Prometheus exposes classic `_bucket`, `_sum` and `_count` series for the bases below. Counter units in braces are OTLP annotations, not Prometheus name suffixes. Roll up physical attempts separately from logical calls and final turns.

| JVM OTLP instrument | Prometheus counter / histogram base | Dimensions (`.` becomes `_` in Prometheus) |
| --- | --- | --- |
| `kodex.provider.attempt.duration` (`s`) | `kodex_provider_attempt_duration_seconds` | Same as below; histogram carries trace exemplars |
| `kodex.provider.attempts` (`{attempt}`) | `kodex_provider_attempts_total` | `provider`, `model`, `operation` (`responses` / `compaction`), `outcome` (`success`, `http_error`, `transport_error`, `stream_error`, `cancelled`, `response_error`), `stage` (`send`, `response_headers`, `first_valid_event`, `termination`), optional `http.status_code` and `error.code` |
| `kodex.model.calls` (`{call}`) | `kodex_model_calls_total` | `operation`, `outcome`; `failure` is the logical-call failure selector |
| `kodex.turns` (`{turn}`) | `kodex_turns_total` | `outcome`; `failure` is the final-turn failure selector, not a failed attempt |
| `kodex.web_push.events` (`{event}`) | `kodex_web_push_events_total` | `outcome` only, on `api`, `worker` and `all`, independent of HTTP metrics; see below |
| `kodex.telemetry.dropped` (`{item}`) | `kodex_telemetry_dropped_total` | `signal` |
| `kodex.http.server.completions` (`{request}`) | `kodex_http_server_completions_total` | `request_class` (`terminal_report`, `file_transfer`, `probe`, `static`, `business`, `other`); zero-initialized at startup for all six classes, authoritative source for HTTP completion rates |
| `kodex.agents.running` (`{agent}`) | `kodex_agents_running` | Resource labels only; paired snapshot from `TurnStore.listActiveAgents(null)` via `Meter.batchCallback` (omitted until first successful read) |
| `kodex.agents.observed_at` (`s`) | `kodex_agents_observed_at_seconds` | Resource labels only; Unix seconds (`epochMs / 1000.0`) of the paired `kodex.agents.running` snapshot |
| `kodex.telemetry.heartbeat` (`s`) | `kodex_telemetry_heartbeat_seconds` | Resource labels only; JVM Unix seconds recorded every SDK collection cycle, independent of agent sampling |
| `kodex.http.server.requests` (`{request}`) | `kodex_http_server_requests_total` | `route` (template), `method`, `status_code`, `outcome` (`success`, `client_error`, `server_error`, `cancelled`); business-route diagnostics only, excluded from HTTP completion totals |
| `kodex.sse.handshake_to_first_business_frame` (`s`) | `kodex_sse_handshake_to_first_business_frame_seconds` | `route`, `outcome` (`first_frame`, `terminated_before_first_frame`) |
| `kodex.sse.connection.duration` (`s`) | `kodex_sse_connection_duration_seconds` | `route`, `termination_reason` (`completed`, `stale_cursor`, `error`, `cancelled`, `revoked`, `expired`, `timeout`, `unknown`); `completed` marks normal completion, while `stale_cursor` marks an A53 `STREAM_NOT_CURRENT` error frame written locally after the handshake. |
| `kodex.turn.enqueue.wait` (`s`) | `kodex_turn_enqueue_wait_seconds` | `outcome` (`claimed`, `cancelled`, `expired`, `unknown`) |
| `kodex.turn.execution.duration` (`s`) | `kodex_turn_execution_duration_seconds` | `stage` (`execution`, `model`, `other`), `outcome` (`success`, `failure`, `cancelled`) |

Resource attributes: `service.name=kodex-cloud-backend`, `service.instance.id` (hostname-free process UUID), `service.version` (build), `service.role` (`api`, `worker`, or `all`; defaulted to `all` by the Collector when omitted by legacy senders), and `deployment.environment.name`. `target_info` supplies the deployment annotations; they show when a version's telemetry first appeared, not when it was deployed. Keep provider, model, error, route and operation values bounded at source. Request/session/trace/upstream IDs are not metric labels; `trace_id` and `span_id` are exemplar metadata, not series dimensions. Allowlisted upstream correlation metadata belongs only on spans, and only when received.

The Collector limits ingress payloads, rejects over-budget work, removes unapproved resource, scope, span, event and metric attributes, and clears span status messages. It accepts no logs pipeline. This is defense in depth: a key allowlist cannot sanitize arbitrary values under approved fields, span names or other trace metadata. The authenticated JVM sender must only record controlled fields, route templates and safe names. Do not export prompts, thoughts, replies, tool payloads, paths, request/response bodies, headers, credentials, cookies, full URLs or exception messages.

Probe metrics share the fixed `endpoint` label (`/healthz`, `/readyz`):
`kodex_probe_up`, `kodex_probe_http_status_code`, `kodex_probe_ttfb_seconds`, `kodex_probe_last_attempt_timestamp_seconds`.
A fresh 503 is `kodex_probe_up=0`, with status and TTFB; a fresh network failure has status `0` and no TTFB. A stopped or stale probe has no endpoint samples (also check the scrape metric `up{job="kodex-probe"}`). This probe measures first response byte from the observation node, not user first paint.

### Web Push events

The Collector drops points with a missing, non-string or unknown `outcome` and strips all other point attributes. Group by the resource label `service_role` and `outcome`. Never add endpoint, request, subscription, account or question identifiers.

- Each attempted binding has one result: `ok` (target 2xx, not proof of delivery), `http_404`, `http_410`, `http_4xx` (remaining client errors), `http_5xx`, `other_response` (including malformed status lines), `timeout`, `proxy_error`, `tls_error`, `network_error` or `local_error`. Only target 404/410 may expire the same binding version. CONNECT rejection is a proxy error.
- `queue_full`, `prepare_error` and `expire_error` are separate stage failures. An expiry write error does not replace the target result. Closed queues, cancelled work and normal eligibility skips are not delivery failures. Event totals are neither unique question counts nor evidence of per-device delivery.

## Verify queries, exemplar drilldown and alert recovery

1. In the isolated backends, send one entry validation 400 and use a mock provider to produce an upstream 400, a 200-then-stream failure and a success. Include an upstream 400 with no error detail. Use multiple scrape intervals and sampling enabled for this run. Confirm entry `status_code="400"` and upstream `http_status_code="400"` are separate, and that one failed and one successful attempt in the same successful final turn do not become a failed turn.
2. In Grafana **Explore → Kodex Tempo**, run `{ resource.service.name = "kodex-cloud-backend" && status = error }` and open the trace by the local diagnostic `trace_id`. Check that A's enqueue span and B's consumer and outbound spans have the same trace ID, distinct `service.instance.id`, and that the consumer's parent span ID equals the enqueue span ID. Confirm the relevant request ran once and that authorization, raw bodies, cookies, URLs and exception messages are absent. Confirm missing optional provider fields stay missing.
3. In **Kodex → Kodex | Phase 1 observability**, zoom to the mock request, select a marker in **Provider failed attempt latency and trace exemplars**, and follow the `trace_id` link into **Kodex Tempo**. Confirm it opens the same failed attempt, not just a nearby trace. The two Provider rate panels also request exemplars. If no marker shows up, verify Prometheus Targets, the OTLP histogram exemplar and its OpenMetrics negotiation, then query Prometheus directly:

   ```sh
   curl -fsSG http://127.0.0.1:29090/api/v1/query_exemplars \
     --data-urlencode 'query=kodex_provider_attempt_duration_seconds_bucket{deployment_environment_name="isolated",http_status_code="400"}' \
     --data-urlencode "start=$(($(date +%s)-900))" \
     --data-urlencode "end=$(date +%s)"
   curl -fsSG http://127.0.0.1:23200/api/search \
     --data-urlencode 'q={ resource.service.name = "kodex-cloud-backend" && resource.deployment.environment.name = "isolated" && status = error }'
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
   | Probe missing | `dc stop probe` for at least 45s; do not mistake missing endpoint samples for fresh failures. | `dc start probe`; confirm the scrape and both endpoint samples return, regardless of HTTP status. |
   | Collector scrape missing | Stop only the isolated Collector until either scrape has been absent or failing for 1m. | Restart it and confirm both scrapes are `up=1`. |
   | Instances missing | Fewer than `kodex:expected_jvms` fresh (`0 ≤ now - heartbeat < 60s`) six-class-complete UUIDs for 1m (or `kodex:expected_jvms` absent). Overlap (`> N`) and window warm-up do not trigger this alert. Grafana sets `noDataState: Alerting`. | Restore all `N` instances with fresh heartbeats and all six `request_class` series. |
   | Agent snapshot missing | No valid, fresh, paired, non-conflicting `kodex_agents_running` snapshot for 1m (or `kodex:expected_jvms` absent). Grafana sets `noDataState: Alerting`. | Restore a fresh paired snapshot whose `observed_at` is within `[0, 60s)`. |

   Allow one or two additional evaluation intervals for scrape and scheduler lag. For counters, let Prometheus scrape a baseline before generating the burst, and generate comfortably more than the minimum to account for scrape alignment. For loss, inspect the source in `kodex:telemetry_loss_per_second:rate5m` and queue pressure (`otelcol_exporter_queue_size` / `otelcol_exporter_queue_capacity`). Do not add rates across boundaries. If telemetry cannot be sent at all, the SDK drop metric cannot report that outage until a path returns; consult the local diagnostic and independent probe.

## Capacity gate: host and Docker Desktop

- Run the same isolated peak waveform with OTel off and on. Record completed turns/second, entry and turn p95, SSE first-frame and connection behavior, app CPU/RSS, and independent probe availability/TTFB. Confirm an absent Collector does not change readiness, completion, SSE delivery, or bounded shutdown.
- Record accepted spans and metric points per second at sustained peak and bursts; correlate CPU, RSS, queue depth and failed sends per service. Query `prometheus_tsdb_head_series{job="prometheus"}`, series growth, and scrape sample counts/limits. Break down the largest cohorts by version, process and histogram dimensions.
- Measure Tempo block/WAL growth and Prometheus TSDB head/WAL/block growth on disk under representative traffic **and** an Explore query. Project 7d/30d with peak and compaction headroom; test the isolated hard cap and recovery, not on a shared disk. Record host uptime, restarts, network loss, tunnel recovery, disk contention and the effect on the user's development work.
- For CPU, memory and disk, use the smaller of host and engine limits after subtracting measured peaks and agreed reserves. Defaults total 3.25 CPUs and 2368 MiB for the five containers, excluding Docker overhead, test JVMs, databases and disk caches. Missing measurements or insufficient budget block rollout. Reconfirm limits, retention, sampling and alert thresholds; do not relocate existing services.

## Roll back without changing app behavior

1. In D, verify the two test PIDs against ports and JAR, then `kill -TERM "$A" "$B"` and wait for exit. Restart the same artifact with `jvm 28443 false 0` and `jvm 28444 false 0` in the background as above. Never use these PIDs after a restart without rechecking them.
2. Verify business requests, SSE, health, readiness and logs, and no new exports. Earlier samples can remain until retention. Stop the identified test JVMs. After saving redacted evidence, check `dc ps -a` and the project labels; only for the newly created disposable `kodex-otel-d-*` project, run `dc down --volumes`. Release its test fixtures separately. Never use `down` in production.

## Production override (same Docker engine)

Use a clean production deployment environment, never the D shell. The only services are `collector prometheus tempo grafana probe`, with CPU, memory and log limits (`local`, 3 × 10 MiB per service), dedicated `kodex-otel-prod_telemetry` bridge and project volumes `prometheus-data` and `grafana-data`. Verify the project, network, volumes, dedicated quota-backed Tempo directory and ports are unused; stop on conflicts. Do not attach other workloads or enable direct routing. Publish only on `127.0.0.1`: OTLP gRPC `4317`, OTLP HTTP `4318`, Prometheus `19090`, Tempo `13200`, Grafana `13000`. Collector `8888`/`9464`, probe `9115` and Tempo ingest stay bridge-only. Access `http://127.0.0.1:13000/d/kodex-phase1?var-environment=production` remotely only via an authorized tunnel.

The `launchd` backend (`~/kodex-cloud/start-backend.sh`, HTTPS 8443) connects directly to loopback OTLP/HTTP; no SSH hop is needed. Use `https://127.0.0.1:4318` **only** with the matching IP SAN, or a verified DNS SAN resolving exclusively to loopback. Confirm the complete chain against the target JVM's existing trust anchors. If it needs a new private CA, stop for separately approved OTLP-only trust and recovery; never bypass verification or replace global trust. For `KODEX_PROBE_BASE_URL` use `https://<backend-certificate-DNS-name>:8443` without a path or credentials. `--desktop-host` connects to `host.docker.internal:8443` while verifying the configured name and sending that Host/SNI. Confirm the probe trusts the backend chain; if authorized, mount a probe-only CA bundle as in D. This checks one backend, not host availability.

Required production setup before starting (after Phase D passes and Phase E authorization is granted):

1. Copy `alerts/kodex-expected-jvms.yml.example` outside version control and set `kodex:expected_jvms` for `deployment_environment_name="production"` to the exact JVM count `N` verified from the service manager or deployment manifest in Phase A.2. Export `KODEX_EXPECTED_JVMS_FILE` to that path (the override fails closed if unset).
2. Export `KODEX_TEMPO_DATA_DIR`, `KODEX_PROBE_BASE_URL`, `KODEX_OTEL_SECRET_DIR`, and any Phase D-adjusted `KODEX_OTEL_*_CPUS` / `KODEX_OTEL_*_MEM_LIMIT` / `KODEX_PROMETHEUS_RETENTION_*` values. Check config before starting:

   ```sh
   docker --context desktop-linux compose -p kodex-otel-prod \
     -f docker-compose.yml -f docker-compose.prod.yml config --quiet
   ```

3. On the target JVM(s) (controlled switch in Phase E only, after confirming the TLS chain/SAN against the JVM truststore without disabling verification or overwriting global truststores), inject:
   - `KODEX_OTEL_ENABLED=true`
   - `KODEX_OTEL_EXPORTER_OTLP_ENDPOINT=https://<verified-host>:4318` (base URL without `/v1/*`)
   - `KODEX_OTEL_EXPORTER_OTLP_BEARER_TOKEN` (from protected deployment secret storage)
   - `KODEX_DEPLOYMENT_ENVIRONMENT=production`
   - `KODEX_OTEL_ROOT_SAMPLE_RATIO=<approved-ratio>`
4. **Expected Prometheus names** (`UnderscoreEscapingWithSuffixes`, to be confirmed against Phase D real samples): `kodex_http_server_completions_total`, `kodex_agents_running`, `kodex_agents_observed_at_seconds`, and `kodex_telemetry_heartbeat_seconds`. All coverage and window-validity rules run in the `kodex-coverage` group of `../helm/kodex-infra/files/otel/alerts/kodex-alerts.yml`; both `KodexInstancesMissing` and `KodexAgentSnapshotMissing` are separated from Collector/drop alerts, handle empty vectors explicitly, and use `noDataState: Alerting` in Grafana (only Grafana dispatches notifications to approved recipients).
5. **Executor coverage note**: `kodex_provider_attempts_total`, `kodex_provider_attempt_duration_seconds`, and `kodex_model_calls_total` cover JVM `OpenAiClient` HTTP / WS v2 Responses and compaction calls; external ACP subprocess executions are not covered by provider attempt metrics.
6. **Rollback**: save the previous configuration and other containers' IDs, start times and restart counts before switching. If export was switched, restore the previous disabled configuration and restart only the authorized `launchd` backend on the same artifact. Verify readiness, requests, SSE, logs and no new exports. If not switched, do not restart it. Stop only newly started services by name with the same context, project and files. Preserve data and recheck unrelated containers.
