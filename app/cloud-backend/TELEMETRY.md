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
- Spans and failed runs do not publish `kodex.diagnostic.id` as a write receipt.
  An authorized operator locates local JSONL records under
  `~/.kodex/otel-diagnostics/` (override with `KODEX_OTEL_DIAGNOSTIC_DIR`) by
  `trace_id`/`span_id` or `agent_id`/`turn_id` (each local record still retains
  a `diagnostic_id` field) while the record has not yet been rotated out. If
  `sampled` is false, or the trace was dropped, the local record is still useful
  without a complete Tempo trace.
- Local diagnostics use a fixed single writer slot (`N = 1`: `slot-0.lock`,
  `failure-slot-0.jsonl`, and `failure-slot-0.jsonl.previous`), bounded to
  4 MiB per file and 8 MiB total across restarts to keep recent coverage with no
  minimum retention-days guarantee. The directory must be owner-only (0700);
  files are created with 0600 without following symlinks and must not be
  forwarded. Dropped local diagnostics are counted via
  `kodex.telemetry.dropped{signal="diagnostics"}`.
- Legacy `failure-<uuid>.jsonl` and `failure-<uuid>.jsonl.previous` files from
  prior releases do not count toward the 8 MiB cap and are kept by default
  without automatic deletion at startup or runtime; clean them up separately
  only after confirming old processes are retired and obtaining explicit
  authorization.
- For an isolated trial, inspect the trace of an ordinary request at the
  configured receiver. A fully unavailable receiver cannot show the SDK
  drop counter until export resumes.
- To roll back instrumentation, unset `KODEX_OTEL_ENABLED` or set it to
  `false` at the next authorized restart. Existing logs, health checks,
  queue receipts, and retry policy do not depend on the exporter.
