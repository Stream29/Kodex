# Kauri primitives for Kodex

- Imported from the user's `Kauri/framework` at commit `5829d2c9eceee05f3fa36eb896fc3dd8acb3f7d1`, with the resource packer/tests from that repository's `scripts/`.
- This is `utils/kauri` (`:utils-kauri`), not the Kauri demo application. It owns resource reading and one system WebView window; callers own static serving, authentication, typed RPC, backend work and shutdown.
- Exported contracts/KDoc are in `src/specMain`; Native implementations retain the `dev.kauri.framework` namespace and original native ownership/callback policies.
- `openEmbeddedResource` reads the linked pack with independent, bounded `Source` readers. The final executable must link the object produced from its own frontend distribution; framework tests do not need application assets.
- `WebViewWindow` constructs without native GUI resources. Its main-thread `run()` is single-use and returns after native cleanup; `requestClose()` does not stop a server or backend.

## Window geometry

- `WebViewWindow(url, title)` still works and starts with a `1180 × 860` normal frame. To restore a saved placement, pass `initialPlacement`, optionally `minSize`, and an `onPlacementChange` callback. The app owns storage; Kauri never reads or writes a placement file.
- Placement keeps the normal frame and the restore mode (`Normal` or `Maximized`) separately. Sizes and positions are in logical desktop units. `(0, 0)` and negative coordinates are valid; `null` lets the platform choose the location. A saved frame is fitted to the surviving work area it overlaps most, or centered on the primary work area if its monitor is gone.
- macOS measures the outer window frame, centers a first launch and supports the native minimize button and Zoom. Windows keeps system DPI virtualization and translates Win32 placement from workspace to screen coordinates. GTK3 uses its window geometry APIs without counting invisible CSD shadows; X11 can restore position, while Wayland restores size and mode and always reports a null position.
- The main-thread callback reports stable normal geometry after a 250 ms debounce, with any pending change flushed before close. Minimized, fullscreen and GTK tiled frames do not replace normal bounds. Keep the callback nonblocking and perform any storage I/O outside it.

## Platform adaptations

- Linux declarations retain only ABI types. GTK3/WebKitGTK4.1 function addresses are resolved at first actual window run, not linked as mandatory startup dependencies. Successful handles and initialization failure remain cached for process lifetime; callback code is never unloaded.
- Linux cleanup checks whether each signal handler remains connected before disconnecting it; GTK destruction may already have removed those handlers. Native object references remain held until callback cleanup finishes.
- Linux fills unhandled Ctrl+Z, Ctrl+Shift+Z and Ctrl+Y at the window boundary using WebKit's native Undo/Redo commands. The after-handler respects GTK/input-method handling, WebView focus and EditorState availability; it does not inject JavaScript or implement a second undo stack.
- macOS retains AppKit/WKWebView. Windows retains the upstream trusted-path WebView2 Runtime discovery, COM callback ownership and five-argument internal compatibility entry. Runtime availability and target execution require separate verification.
- System WebView engines are not bundled. A resource pack or successful link is not proof of Wasm/GUI runtime support.
- The CLI consumes these primitives for `web`/`app`; it owns Daemon bootstrap and launch authorization. Closing the window does not stop that independent Daemon.

## Validation

- `node --test utils/kauri/scripts/test-embedding.mjs` checks deterministic packing, unsupported paths, symlinks, missing index and source-map exclusion.
- `:utils-kauri:linuxX64Test` covers real linked fixture resources, parsing/readers and non-GUI window lifetime/thread guards. Set `-Pkodex.assetClang=/absolute/path/to/clang` when the verified compiler is not `/usr/bin/clang`; `kodex.nodeCommand` selects the NVM-managed Node. These are ordinary Native tests, not full browser sessions.
- Inspect the final test/executable dependency table to verify absence of mandatory GTK/WebKit entries; merely having libraries installed locally is not a headless compatibility test.
- `WindowGeometryTest` exercises work-area fitting, coordinate conversions, and the debounced placement lifecycle without opening a window. Cross-compilation and these tests do not verify compositor behavior.
- Linux shortcut mapping tests cover lock modifiers, both redo chords and unrelated-key rejection without loading GTK. Owned WebKit execution separately checks native copy/paste, cut, undo/redo and read-only protection; a DOM editing command is not proof that an OS shortcut works.
- Real window execution, callback cleanup and Wasm frontend integration need owned graphical runners. Record target results separately; no imported upstream GUI result counts as Kodex acceptance.

## Attribution

- Original reference: [Kauri](https://github.com/Stream29/kauri-demo), with current-versus-historical validation maintained in that repository.
- Microsoft WebView2 SDK `1.0.3650.58` declaration headers are preserved verbatim. The accompanying redistribution notice is [LICENSE-WebView2-SDK.txt](LICENSE-WebView2-SDK.txt); include it with final binary notices.
- The Web distribution and embedded resource pack contain the stable [NOTICE.md](NOTICE.md) and SDK notice, rather than this development guide.
- Local changes include spec/actual exports, Kodex build wiring, portable resource tests, lazy Linux runtime binding, GTK editing shortcuts, and native window geometry. No Kauri source repository, application service, frontend or release pipeline is modified.
