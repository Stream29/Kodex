# Kodex Web — local browser entry

- This Compose Wasm frontend connects directly to a local Kodex backend when opened by the single-file CLI.
- It consumes the shared Application, ViewModels and page composition. Static hosting does not proxy business RPC or own backend work.
- This is a same-machine entry, not cloud authentication or a hosted remote service.
- Source, installed executable and published release are separate checkpoints; earlier visual/browser results alone do not establish capability parity.

## Single-file local entry

These commands belong to the current source build; source delivery does not update an installed binary or publish a release.

```sh
cd /path/to/project
kodex web
# Or open a desktop app window:
kodex app
```

- Upgrading across the business-protocol checkpoint requires a compatible backend and newly started frontend servers. Finish active work, close the old `web`/`app` servers, explicitly stop the old backend with `kodex backend stop`, wait for `kodex backend status` to report `not_running`, then launch the new entry. Refreshing a tab still served by an old server does not replace its embedded website. The installer does not stop user processes.

- Both reuse the existing compatible backend or start it independently. The caller's absolute directory is validated and canonicalized by the backend. No static-server command, connection-file picker, Node or JDK is needed at runtime.
- The `web` process owns a separate loopback frontend server for static resources and connection bootstrap, and stays in the foreground until Ctrl+C/SIGTERM. Opening the default browser is only a launcher handoff, not proof that the page loaded. Closing the tab does not terminate this server.
- `app` owns the same listener plus one Kauri native window. Window close or a cooperative process signal releases these frontend resources and revokes browser admission; it does not stop the backend or accepted work. The backend never owns the website or opens the window.
- The executable embeds the same production website described below, including fonts and notices. It serves resources directly from bounded readers, without extracting an adjacent website directory.
- `app` requires a display and a browser engine. Linux defaults to a separate Chrome application window; the system WebView can be selected explicitly. macOS and Windows default to the system WebView. Browser engines are not embedded; Linux loads GTK/WebKit only for the system WebView.
- Launch handoff uses a single-use `/launch?ticket=...` exchange to issue an `HttpOnly; SameSite=Strict` session cookie (the legacy URL-fragment launch-ticket bootstrap has been removed).
- Initial directory binding is not a filesystem sandbox. This trusts the local OS and listener.

Build the matching Native executable using the verified toolchain, for example `:app-cli:linkReleaseExecutableLinuxX64`. Its task graph builds the production website, packs it and links the target resource object. `kodex.nodeCommand` and `kodex.assetClang` select the build-time Node/Clang executables; these are not product runtime requirements.

## Build and distribute

Use the repository's verified JDK/Gradle Daemon and toolchain conventions:

```sh
./gradlew :app-web:webArchive :app-web:checkSpecApiModule
```

- Website: `app/web/build/dist/wasmJs/productionExecutable/`.
- Archive: `app/web/build/distributions/kodex-web-<application-version>.zip`.
- The archive contains `version.txt` and a `SHA256SUMS` manifest covering every website file. After extraction, `sha256sum -c SHA256SUMS` verifies completeness, not publisher identity.
- Serve the entire extracted tree, including packaged fonts/resources. Do not copy only the `.wasm` file.
- Keep the asset tree intact; do not mix releases. A standalone copy can display launch instructions but cannot attach to a backend. Run `kodex web` or `kodex app` from the desired launch directory. `web --origin`, `host`, and `backend start --web-origin` are no longer supported.

## Trust and execution environments

- Trust the Web package and the local OS/listener. The scoped grant gives access to the selected backend; loopback HTTP does not protect against a compromised OS and is not a cloud login/session protocol.
- Directory browsing and Context path evaluation use the backend's actual OS/Home and captured initial base, for both TUI and Wasm. They reuse the same picker/Context ViewModels; path queries do not grant filesystem authority or move Context files.
- OpenAI/MCP callback listeners, PKCE validation, exchange and credential persistence are backend-owned. The frontend can present the authorization URL; the frontend server does not execute OAuth callbacks or arbitrary URL-open or HTTP-forward requests.
- The existing trusted `BackendSettings`/CAS business contract includes embedded MCP credentials in its private frontend adapter baseline. This is not a secret-free Wasm boundary. Management credentials and OpenAI tokens must not enter the page; MCP secrets must not enter bootstrap, rendered state or diagnostics. Redesigning the older settings contract requires a separate protocol decision.
- Frontend errors are reported over a restricted RPC; the backend runs the configured Hook in backend Home. The frontend does not send a command, working directory or environment to execute. Backend business Hooks remain a single backend consumer.
- Directory, Context, provider login and frontend error Hook availability follow backend connection state. Missing credentials, lack of a selected Session, cancellation and provider/filesystem failures remain legitimate business conditions.
- Frontend disposal does not cancel an accepted backend exchange or frontend error Hook. Explicit user Cancel is bound to the original login operation. Streaming observations can recover on the same instance; one-shot writes and OAuth operations are not replayed.
- Initial directory validation is not a filesystem sandbox or backend authorization boundary. Model/tool execution and storage still belong to the backend.
- History prose and URLs are selectable plain text; images use safe references/placeholders rather than inline previews. This migration does not add a rich-media renderer.
- The [pinned Wasm UI binary](../../dependency-fix/compose-ui/README.md) repairs Compose popup-owner restoration, disabled AX mapping, stale click dispatch and explicit control role/state mapping. Normal builds resolve the immutable GitHub package, not a source composite; the official UI root and other variants remain unchanged. The original strict browser assertions remain enabled; this is not complete accessibility conformance or acceptance on untested platforms.

## Validation boundaries

- Tests below have different boundaries. Source preparation, compilation, offscreen rendering and real browser runs are separate results; none updates an installed executable.

- Sensitive-response scanner unit tests: `node --test app/web/scripts/test-sensitive-response-scanner.mjs`, without a browser or backend.
- Protocol/admission and original Native paths: `:app-rpc-protocol:linuxX64Test`, `:app-cli:linuxX64Test`.
- Connection routing/recovery: `:rpc-browser-client:wasmJsBrowserTest`, with a headless browser only as the batch test runtime.
- Shared pages/capability degradation: renderer test-support's raster/offscreen suite, not repeated full business-browser sessions.
- Framework compatibility: the independent producer's `binary-probe` build exercises raster owners and their DOM listener against staged Maven binaries, including pre-mirror dispatch and layout reuse. The publication workflow requires all four strict regressions and checks official-root/fork-leaf selection.
- Headless Chrome can retain a hidden document with animation frames paused after unfreeze. Focus/visibility restoration in a diagnostic is not proof of normal background-tab renewal.
- To inspect that host behavior without Wasm, a backend or credentials, run `node app/web/scripts/check-lifecycle-host.mjs`. It prints visibility, focus, animation-frame and ordinary DOM-click observations; it is diagnostic, not product acceptance.
- Expected fetch rejection is contained in connection recovery; cancellation still releases the connection owner. Runtime exceptions remain a strict failure, not an expected result to filter out.

## Historical platform evidence — before frontend-host decoupling

- The results below apply to the preceding Daemon-hosted implementation. They are not acceptance of the new resource/bootstrap ownership or scoped admission. MD3, HTML editing and Kauri implementation are preserved by this refactor, but their integrated behavior still needs a matching rebuild and isolated execution.

- Historical Linux single-file CLI: copied executable in a temporary Home, no adjacent assets, automatic backend reuse/start, cookie-authenticated original RPC, reload and independent browser/backend exit. Runtime Node/Java commands were blocked by the test launcher. Real `xdg-open` was separately checked with an isolated MIME default and owned Sway Chrome, not the daily browser.
- Linux WebKitGTK 2.52.6 in embedded Sway: automatic full-root connection, native Fcitx Pinyin/commit and composition Enter protection, native clipboard roundtrip, settings focus return, window close and cooperative SIGTERM. The final window cleanup no longer emits the reproduced disconnected-signal criticals. This does not establish a minimum WebKitGTK version.
- Linux Chrome 156 headless: optimized product/root integration, exact-instance restart, independent renewal, frozen-page idle expiry and explicit recovery; 900×700 and 1280×1000 desktop geometry samples.
- Linux Chrome 155 in embedded Sway: real Fcitx Pinyin/commit and Enter guard, native clipboard roundtrip, root focus return and actual read-only History copy.
- These checks do not establish a minimum supported browser version, mobile support, Firefox/Safari coverage, macOS/Windows acceptance or complete accessibility conformance. Keep those targets explicit when expanding support.
