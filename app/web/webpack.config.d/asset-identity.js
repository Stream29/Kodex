// Production-only Webpack asset identity configuration.
// Emits SHA-256 content-addressed Wasm filenames and writes a build-time role map
// outside Webpack's output directory so assembleWebShell identifies app-wasm vs
// skiko-wasm from Webpack asset sources without polluting the website distribution.
if (config.mode === "production") {
    const crypto = require("crypto");
    const fs = require("fs");
    const path = require("path");

    config.output = config.output || {};
    config.output.hashFunction = "sha256";
    config.output.hashDigest = "hex";
    config.output.hashDigestLength = 64;
    delete config.output.hashSalt;
    config.output.assetModuleFilename = "[contenthash][ext]";
    config.output.publicPath = "./";

    const wasmRoleBySourceBasename = new Map([
        ["Kodex-app-web.wasm", "app-wasm"],
        ["skiko.wasm", "skiko-wasm"],
    ]);

    class KodexWasmAssetIdentityPlugin {
        apply(compiler) {
            // Both generated Wasm loaders call fetch directly. Bind their free identifier
            // inside the bundle, without replacing window.fetch or fetching a second copy.
            new compiler.webpack.DefinePlugin({
                fetch: "(globalThis.kodexBrowserAuth?.fetchStartupAsset ?? globalThis.fetch)",
            }).apply(compiler);
            compiler.hooks.afterEmit.tapPromise("KodexWasmAssetIdentityPlugin", async (compilation) => {
                if (compilation.errors && compilation.errors.length > 0) return;

                try {
                    const outputDir = compilation.outputOptions.path;
                    if (!outputDir) {
                        throw new Error("Webpack output path is missing for production Wasm identity verification.");
                    }

                    const moduleSourceByEmitted = new Map();
                    for (const mod of compilation.modules || []) {
                        if (mod.resource && path.basename(mod.resource.split("?")[0]) === "kodex-mermaid.js") {
                            throw new Error("The Mermaid engine must stay outside the application module graph.");
                        }
                        const emitted = mod?.buildInfo?.filename;
                        if (typeof emitted === "string" && emitted.endsWith(".wasm") && typeof mod.resource === "string") {
                            moduleSourceByEmitted.set(emitted, mod.resource);
                        }
                    }

                    const byRole = new Map();
                    const wasmAssets = compilation.getAssets().filter((asset) => asset.name.endsWith(".wasm"));
                    for (const asset of wasmAssets) {
                        const emittedName = asset.name;
                        if (!/^[0-9a-f]{64}\.wasm$/.test(emittedName)) {
                            throw new Error(
                                `Expected root-level 64-hex SHA-256 Wasm filename, got: ${emittedName}`,
                            );
                        }

                        const info = asset.info || compilation.assetsInfo?.get(emittedName) || {};
                        const rawSource = info.sourceFilename || moduleSourceByEmitted.get(emittedName);
                        if (typeof rawSource !== "string" || !rawSource.trim()) {
                            throw new Error(`Could not determine Webpack source filename for emitted Wasm: ${emittedName}`);
                        }

                        const normalizedSource = rawSource.replace(/\\/g, "/");
                        const basename = path.posix.basename(normalizedSource);
                        const role = wasmRoleBySourceBasename.get(basename);
                        if (!role) {
                            throw new Error(
                                `Unexpected Wasm asset source '${normalizedSource}' emitted as '${emittedName}'.`,
                            );
                        }
                        if (byRole.has(role)) {
                            throw new Error(`Duplicate Wasm asset emitted for role '${role}'.`);
                        }

                        const emittedFile = path.join(outputDir, emittedName);
                        const bytes = fs.readFileSync(emittedFile);
                        const sha256 = crypto.createHash("sha256").update(bytes).digest("hex");
                        if (emittedName !== `${sha256}.wasm`) {
                            throw new Error(
                                `Wasm content hash mismatch for ${role}: filename=${emittedName}, actual=${sha256}.wasm`,
                            );
                        }

                        byRole.set(role, {
                            role,
                            path: emittedName,
                            sha256,
                            bytes: bytes.byteLength,
                            sourceFilename: normalizedSource,
                        });
                    }

                    if (byRole.size !== 2 || !byRole.has("app-wasm") || !byRole.has("skiko-wasm")) {
                        const found = [...byRole.keys()].sort().join(", ") || "(none)";
                        throw new Error(`Expected exactly app-wasm and skiko-wasm assets, found: ${found}`);
                    }

                    const bundlePath = path.join(outputDir, "kodex-web.js");
                    if (!fs.existsSync(bundlePath)) {
                        throw new Error("Expected kodex-web.js in production Webpack output.");
                    }
                    const bundleText = fs.readFileSync(bundlePath, "utf8");
                    // Also check imports explicitly left external by Webpack, without banning loader strings.
                    const lexer = require("es-module-lexer");
                    await lexer.init;
                    const [imports] = lexer.parse(bundleText);
                    for (const { n } of imports) {
                        if (n && new URL(n, "https://kodex.invalid/").pathname.endsWith("/kodex-mermaid.js")) {
                            throw new Error("The application must not import the standalone Mermaid engine.");
                        }
                    }
                    for (const entry of byRole.values()) {
                        if (!bundleText.includes(entry.path)) {
                            throw new Error(`kodex-web.js does not reference emitted ${entry.role} (${entry.path}).`);
                        }
                    }

                    const mapPath = path.join(outputDir, "kodex-web.js.map");
                    if (!fs.existsSync(mapPath)) {
                        throw new Error("Expected kodex-web.js.map in production Webpack output.");
                    }
                    const parsedMap = JSON.parse(fs.readFileSync(mapPath, "utf8"));
                    if (parsedMap?.version !== 3 || parsedMap?.file !== "kodex-web.js") {
                        throw new Error("kodex-web.js.map does not describe a valid v3 source map for kodex-web.js.");
                    }

                    // Write intermediate role metadata outside Webpack's output directory so it is
                    // never copied into the raw or final website distribution.
                    const metaFile = path.resolve(
                        outputDir, "..", "..", "..",
                        "generated", "web-webpack-meta", "wasm-roles.json",
                    );
                    fs.mkdirSync(path.dirname(metaFile), { recursive: true });
                    const payload = {
                        schema: 1,
                        checkedBundleSha256: crypto.createHash("sha256").update(bundleText).digest("hex"),
                        assets: ["app-wasm", "skiko-wasm"].map((role) => byRole.get(role)),
                    };
                    fs.writeFileSync(metaFile, `${JSON.stringify(payload, null, 2)}\n`, "utf8");
                } catch (error) {
                    compilation.errors.push(error instanceof Error ? error : new Error(String(error)));
                }
            });
        }
    }

    config.plugins = config.plugins || [];
    config.plugins.push(new KodexWasmAssetIdentityPlugin());
}
