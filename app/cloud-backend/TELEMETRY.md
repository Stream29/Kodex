# JVM telemetry verification and failure lookup

- Telemetry is off by default. Set `KODEX_OTEL_ENABLED=true`,
  `KODEX_OTEL_EXPORTER_OTLP_ENDPOINT` to the OTLP/HTTP base URL, and
  `KODEX_DEPLOYMENT_ENVIRONMENT` for an isolated trial. The SDK accepts cleartext
  OTLP only on loopback. `KODEX_OTEL_ROOT_SAMPLE_RATIO` controls root sampling;
  trusted queued parents retain their sampling decision. Do not enable telemetry
  on a production process as part of this verification.
- The ordinary business submit endpoint may return 204 before another process
  claims its command. Look for `command enqueue` → `command process` → `model
  responses` → `provider HTTP attempt`. Batches and recovery use span links
  rather than choosing one misleading remote parent. No context is sent to the
  Provider.
- An authorized operator can locate a short diagnostic ID shown with a failed
  run in the local JSONL files under `~/.kodex/otel-diagnostics/` (override with
  `KODEX_OTEL_DIAGNOSTIC_DIR`). That maps the failure to the exact trace/span
  and the local agent and execution lease. The directory must be owner-only
  (0700); files are created with 0600 and must not be forwarded. If `sampled`
  is false, or the trace was dropped, the local record is still useful without
  a complete Tempo trace. Apply local retention to files from retired processes.
- Run `:app-cloud-backend:test --tests '*cloudTelemetryProcessTest*'` with the
  isolated `KODEX_TEST_CLOUD_PG_*` and `KODEX_TEST_CLOUD_REDIS_URI` variables.
  The test spawns real backend JVMs, seeds a disposable PostgreSQL schema,
  scopes Redis keys, and decodes actual OTLP protobuf on loopback. It prints
  a small fresh-process on/off benchmark; it does not measure Collector or
  storage-node capacity. A fully unavailable receiver cannot show the SDK
  drop counter until export resumes.
- To roll back instrumentation, unset `KODEX_OTEL_ENABLED` or set it to
  `false` at the next authorized restart. Existing logs, health checks,
  queue receipts, and retry policy do not depend on the exporter.
