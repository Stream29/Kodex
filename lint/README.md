# Spec API lint

Run from the Kodex root with the project's JDK:

```shell
./gradlew :agent-core-context:checkSpecApiModule
./gradlew :agent-core-context:reportSpecApiModule
./gradlew :lint:test
```

- The lint tool and its tests still use a JVM; this does not add a JVM product target.
- `checkSpecApiModule` is strict and fails on findings. Existing APIs are not
  baselined.
- `reportSpecApiModule` writes findings without failing; success does not mean
  that the API boundary is clean.
- Each module writes reports under its own `build/reports/spec-api/`.
  `module.sarif` is the normalized non-strict report.

## Scope

Each KMP project checks its own real main-compilation source sets, excluding
`specMain`, in `checkSpecApiModuleAnalysis` and `reportSpecApiModuleAnalysis`.
Intermediate/platform layers and consumable main fixtures are included. Source
filters and generated-source producer dependencies are preserved; external fork
builds are excluded.

KMP modules apply `kodex.spec-api-module`; the `kodex.jvm` convention applies
it for JVM-only modules. JVM Spec API checks scan the Kotlin main compilation
for implementation imports but do not require an `expect`/`actual` API split.
There is no root gate or merged report; invoke the relevant modules explicitly.

`PublicApiOutsideSpec` checks explicit declaration markers, including implicit
public declarations, constructors, constructor properties and companion objects.
Non-exported containers and function/property bodies are not visited by the rule.
A non-actual exported container is reported once rather than per child member.

This is a structural guard, not type resolution. Actual/expect matching still
needs compilation. Inherited visibility, enum-entry correspondence, typealias
expansion, compiler-synthesized declarations and KDoc semantics are not verified.
Whether a spec body qualifies as a permitted short declarative inline extension
is a code-review decision, not an additional body-complexity check in this rule.
Overrides inside public actual types are conservatively checked for explicit
`actual`/`internal`/`private` markers; they are not blanket-exempted.

`CrossModuleImplImport` rejects direct imports with an `impl` package segment.
An exact Kotlin declaration (or its containing Kotlin class) indexed from the
same module remains importable. A matching package name alone does not prove
ownership, and `impl` wildcard imports are rejected because they can mix
declarations from different modules. This is a Kotlin source guard; it does not
resolve Java, binary dependencies or fully qualified references in bodies.

`ForbiddenTestBoundary` enforces the model-only testing boundary defined in
`checklist/testing-architecture.md` through the strict `checkTestBoundaryAnalysis`
task configured by `lint/detekt-test-boundary.yml`. Its inputs cover all
non-main Kotlin test sources in each module (`src/test` and every `src/*Test`
source set, such as `commonTest`, `jvmTest`, `wasmJsTest`, `mosaicTest`,
`nativeTest`, `macosArm64Test`, `linuxX64Test`, and `sqlx4kTest`). Modules
without test sources complete cleanly as `NO-SOURCE`. The rule rejects:

- Any test Kotlin file located directly under a module listed in
  `forbiddenTestModulePrefixes` in `lint/detekt-test-boundary.yml`.
- Imports, qualified references, type references, identifiers, and string tokens
  for forbidden E2E or external host entry points
  (`io.ktor.server.engine.embeddedServer`, `io.ktor.server.testing.testApplication`,
  `org.eclipse.jetty.*`, `java.net.ServerSocket`, `KODEX_TEST_PG_DATABASE`,
  `PostgresDatabase`, `PostgreSQLContainer`, `KODEX_TEST_REDIS`,
  `ComposeViewport`, `runComposeUiTest`, `kotlinx.browser.*`, `org.w3c.dom.*`,
  and `com.jakewharton.mosaic.testing.*`).
- Direct positive `kotlin.test` assertions (`assertEquals`, `assertContains`,
  `assertTrue` with `in`, `==` or `contains`) against selected literal wording
  from `CompactionPoint.Handoff.render`, `StableScriptRunExitedEvent.notice`,
  no-argument `AgentSummary.statusTokens()` or `BusinessCallException.message`.
  This PSI check looks for explicit imports or same-package names and direct
  constructors or explicitly typed function parameters. It does not trace
  variables, infer types, or reject negative leak checks or arbitrary strings.
  Review other wording dependencies, input passthrough and expected-value
  independence manually, including test helpers in main source sets.

Composition exemptions in `detekt.yml` name an exact source path and import,
with the reason next to the entry. `checkSpecApiModule` unconditionally depends
on `checkTestBoundaryAnalysis`, `checkSpecApiModuleAnalysis` and
`checkForbiddenInfraImport` for every KMP and JVM module.

`checkForbiddenInfraImport` separately scans production Kotlin, including
`specMain`, platform sources and `cliPackaging`. Only `directInfra` grants
source access. The PSI rule checks imports (including aliases and stars) and
explicit qualified names, not inferred types or data flow. Only the diagnostics
JVM `CredentialDiagnostics.kt` can inspect `SQLException` for SQL state and
the next exception. `architectureCheck` separately verifies resolved libraries.

## Runtime and performance

- Only the custom rules and their module declaration index are enabled, without product analysis classpaths or
  unrelated complexity/statistics processors.
- detekt's runtime and rule-build Kotlin versions are pinned together in
  `gradle/libs.versions.toml`, independently of the product compiler.
- Gradle's cacheable artifact transform gives changed plugin JARs new paths.
  This works around detekt alpha.6's path-keyed classloader cache, so rule edits
  are reloaded without restarting the shared daemon or forking every scan.
  Recheck rule reloads in the same warm daemon before removing this workaround
  on a detekt upgrade.
- Repository-relative source paths are an explicit task input: unchanged files
  moved between KMP modules can otherwise retain the same source-root-relative
  fingerprint and leave stale report locations. Recheck cross-module moves,
  restored-input cache hits and unchanged-task skips when changing source inputs.
- AST parsing is serial by default. To select parallel parsing:

  ```shell
  ./gradlew :agent-core-context:reportSpecApiModule -PspecApiParallel=true
  ```

- Unchanged module tasks can be `UP-TO-DATE`; after a source edit that module's
  task may scan its complete input set. This is not per-file incremental analysis.
