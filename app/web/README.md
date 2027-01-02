# Kodex — browser frontend

- This Compose Wasm frontend is served directly by `kodex-cloud-backend` over HTTPS and authenticates with same-origin browser cookies, passkeys, passwords, or device tokens.
- It consumes the shared Application, ViewModels and page composition.
- Connect directly in a browser for the interactive workbench (full-screen `kodex tui` is retired; ordinary CLI commands remain available via `kodex`).
- Source, installed executable and published release are separate checkpoints; earlier visual/browser results alone do not establish capability parity.

## Build and distribute

Use the repository's verified JDK/Gradle Daemon and toolchain conventions:

```sh
./gradlew :app-web:webArchive :app-web:checkSpecApiModule
```

- Website: `app/web/build/dist/wasmJs/productionExecutable/` (assembled by `assembleWebShell` from the raw Kotlin/Webpack output in `app/web/build/dist/wasmJs/productionExecutableRaw/` and verified by `verifyWebMathAssets`).
- Archive: `app/web/build/distributions/kodex-web-<application-version>.zip`.
- All browser entry scripts are compiled from Kotlin/JS modules rather than handwritten JS files in `app/web/src/wasmJsMain/resources/`: inline Boot guard (`:app-browser-boot` injected into `index.html`), sign-in/update gate (`:app-web-gate` → `browser-auth.js`), service worker (`:app-web-worker` → `sw.js`), dedicated SQLite worker (`:utils-sqlite-worker` → `kodex-sqlite.worker.js`), isolated Mermaid sandbox/viewer (`:app-web-diagram`), and synchronous HTML preview head-restore IIFE (`:app-web-preview-head`).
- The production distribution includes `asset-manifest.json`, `sw.js`, `version.txt`, content-hashed root Wasm binaries (`<64hex>.wasm`), query-fingerprinted `?h=<64hex>` gate/app/font URLs, and a grouped 3-file `sqlite/<group-hash>/` SQLite bundle (`kodex-sqlite.worker.js`, `kodex-sqlite-runtime.js`, `sqlite3.wasm`, with no duplicate SQLite files at the distribution root).
- **Development distribution / dev server:** Run from the Gradle development distribution (`./gradlew :app-web:wasmJsBrowserDevelopmentExecutableDistribution` → `app/web/build/dist/wasmJs/developmentExecutable/`) or the Gradle dev server. The bare source directory `app/web/src/wasmJsMain/resources/` is only a static fallback template and no longer contains `browser-auth.js`, `sw.js`, or the inlined Boot guard, so it cannot serve interactive sign-in directly.
- The archive additionally contains an outer `SHA256SUMS` manifest covering every website file. After extraction, `sha256sum -c SHA256SUMS` verifies completeness, not publisher identity.
- Serve the entire extracted tree, including packaged fonts/resources and `asset-manifest.json`. Do not copy only the `.wasm` file.
- When serving under a reverse-proxy path prefix, the prefix must end with a trailing `/` (for example `/gateway/kodex/`) so relative `./` module and Wasm URLs resolve cleanly.
- Keep the asset tree intact; do not mix releases. Serve the packaged assets from the matching `kodex-cloud-backend` release.

## Offline Mermaid diagrams

The release manifest lists `kodex-mermaid.js?h=<sha256>` as `mermaid-engine` with policy `immutable-sw-startup`. Keep this file and the notices in `third-party/mermaid/` in the distribution. The service worker prefetches the engine during post-authentication warm-up even on pages without diagrams. Only the isolated renderer executes it, on demand. The enlarged viewer receives sanitized SVG and never loads the engine.

- **Current page:** Once the verified engine is in the object cache, the open page can render diagrams from available Markdown offline, even before a service worker controls that page. The loader checks the byte count and SHA-256 before use. If it cannot recover a missing or corrupt engine, the source remains available.
- **Offline navigation:** A staged engine alone does not make the shell available for navigation. `committed: true` means the worker has verified all startup assets and committed the release. This does not provide offline authentication or access to uncached workspace files.

## Trust and execution environments

- Browser sessions authenticate directly against the same-origin `kodex-cloud-backend` using `HttpOnly; SameSite=Strict` cookies plus `Origin` and `X-Kodex-Protocol` CSRF verification.
- Directory browsing and Context path evaluation use the backend's actual OS/Home and captured initial base in Wasm. They reuse the shared picker/Context ViewModels; path queries do not grant filesystem authority or move Context files.
- OpenAI/MCP callback listeners, PKCE validation, exchange and credential persistence are backend-owned. The frontend can present the authorization URL; the frontend server does not execute OAuth callbacks or arbitrary URL-open or HTTP-forward requests.
- The existing trusted `BackendSettings`/CAS business contract includes embedded MCP credentials in its private frontend adapter baseline. This is not a secret-free Wasm boundary. Management credentials and OpenAI tokens must not enter the page; MCP secrets must not enter bootstrap, rendered state or diagnostics. Redesigning the older settings contract requires a separate protocol decision.
- Frontend errors are reported over a restricted RPC; the backend runs the configured Hook in backend Home. The frontend does not send a command, working directory or environment to execute. Backend business Hooks remain a single backend consumer.
- Directory, Context, provider login and frontend error Hook availability follow backend connection state. Missing credentials, lack of a selected Session, cancellation and provider/filesystem failures remain legitimate business conditions.
- Frontend disposal does not cancel an accepted backend exchange or frontend error Hook. Explicit user Cancel is bound to the original login operation. Streaming observations can recover on the same instance; one-shot writes and OAuth operations are not replayed.
- Initial directory validation is not a filesystem sandbox or backend authorization boundary. Model/tool execution and storage still belong to the backend.
- Rendered Markdown in assistant replies, reasoning, expanded subagent prompts and workspace previews turns closed, nonempty `mermaid` fences into diagrams. Switch to Source to select or copy the diagram text, or Enlarge to zoom and pan. Raw mode preserves the original Markdown. Ordinary image references remain placeholders.
- The [pinned Wasm UI binary](../../dependency-fix/compose-ui/README.md) repairs Compose popup-owner restoration, disabled AX mapping, stale click dispatch and explicit control role/state mapping. Normal builds resolve the immutable GitHub package, not a source composite; the official UI root and other variants remain unchanged. The original strict browser assertions remain enabled; this is not complete accessibility conformance or acceptance on untested platforms.

## Validation boundaries

- Tests below have different boundaries. Source preparation, compilation, offscreen rendering and real browser runs are separate results; none updates an installed executable.

- Shared Web shell pure-model, manifest/digest, receipt, push-target, and diagnostic redaction tests: `./gradlew :frontend-web-shell:jsNodeTest :auth-login:jvmTest :auth-login:jsNodeTest`, without a browser or backend.
- SQLite coordination and HTML preview prologue unit tests: `./gradlew :utils-sqlite:jvmTest :frontend-component-application-viewmodel:jvmTest`.
- Protocol/admission and original Native paths: `:rpc-protocol:linuxX64Test`, `:app-cli:linuxX64Test`.
- Connection routing/recovery: `:rpc-browser-client:wasmJsBrowserTest`, with a headless browser only as the batch test runtime.
- Shared pages/capability degradation: renderer test-support's raster/offscreen suite, not repeated full business-browser sessions.
- Framework compatibility: the independent producer's `binary-probe` build exercises raster owners and their DOM listener against staged Maven binaries, including pre-mirror dispatch and layout reuse. The publication workflow requires all four strict regressions and checks official-root/fork-leaf selection.
- Headless Chrome can retain a hidden document with animation frames paused after unfreeze. Focus/visibility restoration in a diagnostic is not proof of normal background-tab renewal.
- Expected fetch rejection is contained in connection recovery; cancellation still releases the connection owner. Runtime exceptions remain a strict failure, not an expected result to filter out.

## Historical browser evidence

- Linux Chrome 156 headless: optimized product/root integration, exact-instance restart, independent renewal, frozen-page idle expiry and explicit recovery; 900×700 and 1280×1000 viewport samples.
- Linux Chrome 155 in embedded Sway: real Fcitx Pinyin/commit and Enter guard, native clipboard roundtrip, root focus return and actual read-only History copy.
- These checks do not establish a minimum supported browser version, mobile support, Firefox/Safari coverage, macOS/Windows acceptance or complete accessibility conformance. Keep those targets explicit when expanding support.
