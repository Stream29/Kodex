# Responses `parallel_tool_calls` Standalone JVM Wire Smoke

Standalone, reusable JVM wire smoke harness for PT31 (`Responses` `parallel_tool_calls` default alignment). Lives outside Gradle test source sets and does not modify any `build.gradle.kts`, production code, or database/stack infrastructure.

## What It Verifies

1. **Settings snapshot decoding & re-encoding via `OpenAiJsonCodec`**:
   - Legacy snapshot carrying `"parallelToolCalls": false` (both current `family: "codex"` and pre-0.24.0 `Recorded.Legacy` shapes) decodes to `AgentRunnerSettings.Responses.parallelToolCalls == true`.
   - New snapshot carrying `"allowParallelToolCalls": false` decodes to `AgentRunnerSettings.Responses.parallelToolCalls == false`.
   - Re-encoding writes only `"allowParallelToolCalls"` and never re-emits `"parallelToolCalls"`.
2. **Live production wire path (`createLlmProvider().openTurn` -> `sampleOnce` / `compactWindowOnce` -> real `OpenAiClient`)**:
   - Non-empty production tool specs (`visibleToolSpecs(emptyList())`), stable non-blank `privateBindingGeneration`, readable closed prefix with closed tool output, and sufficient context budget (`128_000` tokens).
   - Local JDK `com.sun.net.httpserver.HttpServer` bound strictly to `127.0.0.1:0` emulating `codex_api` (`POST /v1/responses`), strictly parsing incoming request JSON bodies and distinguishing ordinary sampling from RemoteV2 (`x-codex-beta-features: remote_compaction_v2` + trailing `compaction_trigger`).
   - Asserts exact wire JSON boolean `"parallel_tool_calls": true` on both ordinary sampling and RemoteV2 compaction for the legacy-false snapshot, and `"parallel_tool_calls": false` on both for the explicit-false snapshot.
   - Returns valid SSE streams for ordinary sampling and short non-empty `compaction` output for RemoteV2, asserting both succeed and post-compaction `LlmTurn.price(...)` replay cost is strictly smaller than pre-compaction cost.
3. **Isolation & teardown**:
   - Zero real credentials (loopback-only synthetic bearer token), zero external network, zero database, 60-second timeout (internal coroutine `withTimeout` + external POSIX shell watchdog).
   - `finally` closes `LlmTurn`, retires `LlmProvider`, cancels `CoroutineScope`, closes `OpenAiClient`, stops `HttpServer`, shuts down its daemon executor, and removes temporary build files.

## How to Run

From the `Kodex` repository root (requires JDK 25+):

```sh
./scripts/responses-wire-smoke/run.sh
```

`run.sh` resolves `:provider-llm:jvmJar`, `:provider-llm:jvmRuntimeClasspath`, and the project's matching `kotlin-compiler-embeddable` strictly offline using the locally cached Gradle distribution matching `gradle/wrapper/gradle-wrapper.properties` (never triggering wrapper downloads or external network/credential resolution; passes `--offline` and strips proxy/GitHub credential env vars), compiles `ResponsesWireSmoke.kt` into a temporary jar with `K2JVMCompiler`, runs `ResponsesWireSmoke` in a standalone JDK 25 JVM process bounded by a 60-second watchdog, and terminates/reaps both child processes and deletes all temporary files on normal exit or `INT`/`TERM`.

### Optional Environment Variables

- `KODEX_SMOKE_JAVA_HOME`: Explicit JDK 25+ home directory (otherwise auto-detected from `JAVA_HOME`, macOS `/usr/libexec/java_home -v 25`, `PATH`, or standard JVM directories).
- `KODEX_SMOKE_TIMEOUT_SEC`: Hard timeout in seconds (default: `60`).
- `KODEX_SMOKE_RUNTIME_CP` and `KODEX_SMOKE_COMPILER_CP`: When both are set, skips `./gradlew` and compiles/runs directly against the supplied classpaths.

## Verification Boundaries

- Exercises only the local loopback `codex_api` stub (`127.0.0.1:0`).
- Does **not** verify real external upstream gateway acceptance, proxy forwarding, or whether a remote model chooses to emit multiple tool calls in a single response.
