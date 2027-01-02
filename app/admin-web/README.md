# Kodex — Admin Console frontend

- Internal-only Compose Wasm Admin Console (`kodex-admin-web.js`) packaged and served by `kodex-admin-backend` under `static/admin/`.
- Its synchronous classic bootstrap script `admin-boot.js` is compiled from Kotlin/JS (`:app-browser-boot`) and wired into `wasmJsProcessResources` via `browserBootAssets` rather than checked in under `app/admin-web/src/wasmJsMain/resources/`.

## Build and development

```sh
./gradlew :app-admin-web:wasmJsBrowserDistribution :app-admin-web:checkSpecApiModule
```

- Production output: `app/admin-web/build/dist/wasmJs/productionExecutable/` (consumed by `:app-admin-backend:precompressAdminWebResources`).
- Development distribution: `./gradlew :app-admin-web:wasmJsBrowserDevelopmentExecutableDistribution` → `app/admin-web/build/dist/wasmJs/developmentExecutable/` (or run via the Gradle dev server). The bare source directory `app/admin-web/src/wasmJsMain/resources/` does not include compiled `admin-boot.js` or `kodex-admin-web.js` and cannot be served directly.
