// Standalone real-Service-Worker shell integration test matrix (Step D).
// Run with `node --test app/web/browser-shell.test.mjs`.
// Requires playwright-core (can be supplied via NODE_PATH) and Chromium (CHROME_BIN).
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { existsSync } from "node:fs";
import { readFile } from "node:fs/promises";
import { createServer } from "node:http";
import { createRequire } from "node:module";
import { join, resolve } from "node:path";
import { after, before, test } from "node:test";
import { fileURLToPath } from "node:url";
import { inflateSync } from "node:zlib";

const { chromium } = createRequire(import.meta.url)("playwright-core");
const prefix = "/gateway/kodex/";
const resourcesDir = new URL("./src/wasmJsMain/resources/", import.meta.url);
const password = "shell-fixture-password";
const protocol = "0.14.2";
const themeFontBase = "composeResources/io.github.stream29.kodex.app.ui.browser.resources/font";
const katexFontBase = "composeResources/com.hrm.latex.fonts.katex.resources/font";

const rawIndexHtml = await readFile(new URL("index.html", resourcesDir), "utf8");
const rawGateJs = await readFile(new URL("browser-auth.js", resourcesDir));
const rawGateCss = await readFile(new URL("browser-auth.css", resourcesDir));
const rawSwJs = await readFile(new URL("sw.js", resourcesDir));

let browser;

before(async () => {
    browser = await chromium.launch({
        executablePath: process.env.CHROME_BIN ?? "/usr/bin/google-chrome",
        args: [
            "--use-gl=angle",
            "--use-angle=swiftshader",
            "--enable-unsafe-swiftshader",
        ],
    });
});
after(async () => browser?.close());

function sha256Hex(buf) {
    return createHash("sha256").update(buf).digest("hex");
}

function sriSha256(buf) {
    return `sha256-${createHash("sha256").update(buf).digest("base64")}`;
}

function compareUtf8(a, b) {
    const ba = Buffer.from(a, "utf8");
    const bb = Buffer.from(b, "utf8");
    return Buffer.compare(ba, bb);
}

function escapeForHtmlScript(json) {
    return json
        .replace(/</g, "\\u003c")
        .replace(/>/g, "\\u003e")
        .replace(/&/g, "\\u0026")
        .replace(/\u2028/g, "\\u2028")
        .replace(/\u2029/g, "\\u2029");
}

function fakeWasmBytes(tag) {
    // Minimal valid WebAssembly module header + deterministic padding bytes.
    return Buffer.concat([Buffer.from([0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00]), Buffer.from(tag, "utf8")]);
}

function defaultShellAppScript(releaseTag, appWasmFile, skikoWasmFile, {
    fetchWasms = true,
    donateFonts = true,
} = {}) {
    return `
globalThis.shellModuleEvaluations = (globalThis.shellModuleEvaluations ?? 0) + 1;
globalThis.kodexBrowserAuth.markAppAwaitingReady();
const baseDir = new URL("./", import.meta.url);
const readyPromise = (async () => {
    if (${fetchWasms}) {
        const [a, s] = await Promise.all([
            fetch(new URL(${JSON.stringify(appWasmFile)}, baseDir).href).then((r) => {
                if (!r.ok) throw new Error("app-wasm HTTP " + r.status);
                return r.arrayBuffer();
            }),
            fetch(new URL(${JSON.stringify(skikoWasmFile)}, baseDir).href).then((r) => {
                if (!r.ok) throw new Error("skiko-wasm HTTP " + r.status);
                return r.arrayBuffer();
            }),
        ]);
        globalThis.loadedWasmSizes = { app: a.byteLength, skiko: s.byteLength };
    }
})();
readyPromise.then(() => {
    globalThis.kodexBrowserAuth.registerAppMount(() => {
        globalThis.testAppMounts = (globalThis.testAppMounts ?? 0) + 1;
        globalThis.testReleaseTag = ${JSON.stringify(releaseTag)};
        globalThis.testHandoff = globalThis.kodexBrowserAuth.takeHandoffSession();
        globalThis.testMountDone = (async () => {
            const specPromise = globalThis.kodexBrowserAuth.takeSpeculativeStartupFonts();
            const specBuffers = specPromise ? await specPromise : null;
            globalThis.testUsedSpeculativeFonts = Boolean(specBuffers && Object.keys(specBuffers).length === 3);
            const fontPaths = [
                "${themeFontBase}/noto_sans_sc.ttf",
                "${themeFontBase}/jetbrains_mono_regular.ttf",
                "${themeFontBase}/jetbrains_mono_bold.ttf",
            ];
            if (!globalThis.testUsedSpeculativeFonts) {
                for (const path of fontPaths) {
                    const url = globalThis.kodexBrowserAuth.resolveAssetUrl(path);
                    const resp = await fetch(url);
                    if (!resp.ok) throw new Error("Font HTTP " + resp.status);
                    const buf = await resp.arrayBuffer();
                    if (${donateFonts}) {
                        globalThis.kodexBrowserAuth.submitStartupFontBuffer(path, buf);
                    }
                }
            }
            return true;
        })();
    });
}, (err) => {
    globalThis.kodexBrowserAuth.reportModuleFailure(err);
});
`;
}

function buildRelease({
    tag = "A",
    sharedScBytes = Buffer.from("NOTO-SANS-SC-SHARED-FONT-BYTES-v1".repeat(128)),
    monoRegBytes = Buffer.from("JB-MONO-REG-FONT-BYTES-v1".repeat(32)),
    monoBoldBytes = Buffer.from("JB-MONO-BOLD-FONT-BYTES-v1".repeat(32)),
    mathBytes = Buffer.from("NOTO-MATH-FONT-BYTES-v1".repeat(32)),
    katexAmsBytes = Buffer.from(`KATEX-AMS-${tag}`.repeat(32)),
    engineBytes = Buffer.from("globalThis.engineExecuted = true;"),
    appWasmTag = `app-wasm-${tag}`,
    skikoWasmTag = `skiko-wasm-${tag}`,
    customAppScript = null,
    swBytes = rawSwJs,
    proto = protocol,
    fetchWasms = true,
    donateFonts = true,
} = {}) {
    const appWasmBuf = fakeWasmBytes(appWasmTag);
    const skikoWasmBuf = fakeWasmBytes(skikoWasmTag);
    const appWasmSha = sha256Hex(appWasmBuf);
    const skikoWasmSha = sha256Hex(skikoWasmBuf);
    const appWasmPath = `${appWasmSha}.wasm`;
    const skikoWasmPath = `${skikoWasmSha}.wasm`;

    const appJsBuf = Buffer.from(
        customAppScript ?? defaultShellAppScript(tag, appWasmPath, skikoWasmPath, { fetchWasms, donateFonts }),
        "utf8",
    );

    const sqliteFiles = {
        "kodex-sqlite-client.js": Buffer.from("export function createSqliteClient() { return {}; }\n"),
        "kodex-sqlite-runtime.js": Buffer.from("export default function init() { return new URL('sqlite3.wasm', import.meta.url); }\n"),
        "kodex-sqlite.worker.js": Buffer.from("import init from './kodex-sqlite-runtime.js'; void init;\n"),
        "sqlite3.wasm": fakeWasmBytes(`sqlite3-${tag}`),
    };
    const sqliteNames = Object.keys(sqliteFiles).sort(compareUtf8);
    const sqliteGroupHash = sha256Hex(
        Buffer.from(sqliteNames.map((n) => `${n}:${sha256Hex(sqliteFiles[n])}`).join("\n") + "\n", "utf8"),
    );

    const rawEntries = [
        { role: "gate-script", path: "browser-auth.js", bytes: rawGateJs, mime: "text/javascript", policy: "immutable-sw-startup", queryHash: true },
        { role: "gate-style", path: "browser-auth.css", bytes: rawGateCss, mime: "text/css", policy: "immutable-sw-startup", queryHash: true },
        { role: "app-script", path: "kodex-web.js", bytes: appJsBuf, mime: "text/javascript", policy: "immutable-sw-startup", queryHash: true },
        { role: "mermaid-engine", path: "kodex-mermaid.js", bytes: engineBytes, mime: "text/javascript", policy: "immutable-sw-startup", queryHash: true },
        { role: "app-wasm", path: appWasmPath, bytes: appWasmBuf, mime: "application/wasm", policy: "immutable-sw-startup", queryHash: false },
        { role: "skiko-wasm", path: skikoWasmPath, bytes: skikoWasmBuf, mime: "application/wasm", policy: "immutable-sw-startup", queryHash: false },
        { role: "startup-font-sc", path: `${themeFontBase}/noto_sans_sc.ttf`, bytes: sharedScBytes, mime: "font/ttf", policy: "immutable-sw-startup", queryHash: true },
        { role: "startup-font-mono-regular", path: `${themeFontBase}/jetbrains_mono_regular.ttf`, bytes: monoRegBytes, mime: "font/ttf", policy: "immutable-sw-startup", queryHash: true },
        { role: "startup-font-mono-bold", path: `${themeFontBase}/jetbrains_mono_bold.ttf`, bytes: monoBoldBytes, mime: "font/ttf", policy: "immutable-sw-startup", queryHash: true },
        { role: "math-font", path: `${themeFontBase}/noto_sans_math.ttf`, bytes: mathBytes, mime: "font/ttf", policy: "immutable-sw-lazy", queryHash: true },
        { role: "katex-font", path: `${katexFontBase}/katex_ams_regular.ttf`, bytes: katexAmsBytes, mime: "font/ttf", policy: "immutable-sw-lazy", queryHash: true },
        { role: "service-worker", path: "sw.js", bytes: swBytes, mime: "text/javascript", policy: "entry", queryHash: false },
        { role: "sqlite-client", path: `sqlite/${sqliteGroupHash}/kodex-sqlite-client.js`, bytes: sqliteFiles["kodex-sqlite-client.js"], mime: "text/javascript", policy: "immutable-http", queryHash: false },
        { role: "sqlite-runtime", path: `sqlite/${sqliteGroupHash}/kodex-sqlite-runtime.js`, bytes: sqliteFiles["kodex-sqlite-runtime.js"], mime: "text/javascript", policy: "immutable-http", queryHash: false },
        { role: "sqlite-worker", path: `sqlite/${sqliteGroupHash}/kodex-sqlite.worker.js`, bytes: sqliteFiles["kodex-sqlite.worker.js"], mime: "text/javascript", policy: "immutable-http", queryHash: false },
        { role: "sqlite-wasm", path: `sqlite/${sqliteGroupHash}/sqlite3.wasm`, bytes: sqliteFiles["sqlite3.wasm"], mime: "application/wasm", policy: "immutable-http", queryHash: false },
    ];

    const filesByPath = new Map();
    const assets = rawEntries.map((entry) => {
        const sha = sha256Hex(entry.bytes);
        const url = entry.queryHash ? `${entry.path}?h=${sha}` : entry.path;
        const record = {
            role: entry.role,
            path: entry.path,
            url,
            sha256: sha,
            bytes: entry.bytes.byteLength,
            mime: entry.mime,
            policy: entry.policy,
        };
        filesByPath.set(entry.path, { ...record, buffer: entry.bytes });
        return record;
    }).sort((a, b) => compareUtf8(a.role, b.role) || compareUtf8(a.path, b.path));

    const model = {
        schema: 1,
        rendererVersion: "1",
        protocol: proto,
        assets,
        templateHash: sha256Hex(Buffer.from(rawIndexHtml, "utf8")),
        workerHash: sha256Hex(swBytes),
    };
    const canonicalModelJson = JSON.stringify(model);
    const release = sha256Hex(Buffer.from(canonicalModelJson, "utf8"));
    const byRole = (role) => assets.find((a) => a.role === role);

    const embedded = JSON.stringify({ release, model });
    let indexHtml = rawIndexHtml
        .replace('data-asset-mode="development"', 'data-asset-mode="production"')
        .replace(
            '<link rel="stylesheet" href="./browser-auth.css">',
            `<link rel="stylesheet" href="./${byRole("gate-style").url}" integrity="${sriSha256(rawGateCss)}" crossorigin="anonymous">`,
        )
        .replace(
            '<script id="kodex-shell-manifest" type="application/json">{}</script>',
            `<script id="kodex-shell-manifest" type="application/json">${escapeForHtmlScript(embedded)}</script>`,
        )
        .replace(
            '<div id="kodex-app" hidden data-module="./kodex-web.js"></div>',
            `<div id="kodex-app" hidden data-module="./${byRole("app-script").url}" data-sqlite-client="./${byRole("sqlite-client").url}"></div>`,
        )
        .replace(
            '<script id="kodex-gate-script" type="module" src="./browser-auth.js"></script>',
            `<script id="kodex-gate-script" type="module" src="./${byRole("gate-script").url}" integrity="${sriSha256(rawGateJs)}" crossorigin="anonymous"></script>`,
        );
    const indexBytes = Buffer.from(indexHtml, "utf8");
    const indexSha256 = sha256Hex(indexBytes);
    const manifestJson = JSON.stringify({ release, model, indexSha256 });

    return {
        tag,
        release,
        model,
        assets,
        byRole,
        filesByPath,
        indexHtml,
        indexBytes,
        indexSha256,
        manifestJson,
        startupUrls: (originUrl) => assets
            .filter((a) => a.policy === "immutable-sw-startup")
            .map((a) => new URL(a.url, originUrl).href),
    };
}

async function createShellSite(t, initialRelease, {
    authenticatedInitially = false,
    failAssetPath = null,
    sessionStatusOverride = null,
} = {}) {
    let activeRelease = initialRelease;
    let signedInCookieActive = authenticatedInitially;
    let currentFailAssetPath = failAssetPath;
    let currentSessionOverride = sessionStatusOverride;
    let originOffline = false;
    let rollbackOnProof = null;
    const requests = [];
    let origin;
    let serverError;

    const server = createServer(async (req, res) => {
        if (originOffline) return req.socket.destroy();
        const url = new URL(req.url, "http://localhost");
        const relPath = url.pathname.startsWith(prefix) ? url.pathname.slice(prefix.length) : null;
        requests.push({
            method: req.method,
            path: relPath,
            search: url.search,
            full: `${relPath ?? url.pathname}${url.search}`,
            headers: req.headers,
            release: activeRelease.release,
        });

        try {
            if (relPath === null) return res.writeHead(404, { "Cache-Control": "no-store" }).end();
            if (relPath === "unrelated.html") return res.writeHead(200, { "Content-Type": "text/html" }).end("<title>Other</title>");
            const hasCookie = req.headers.cookie?.includes("shell_session=1") === true;
            const signedIn = signedInCookieActive || hasCookie;

            if (relPath === "api/v1/auth/session") {
                if (currentSessionOverride) {
                    const custom = currentSessionOverride({ signedIn, req, activeRelease });
                    if (custom) {
                        return res.writeHead(custom.status, {
                            "Content-Type": "application/json",
                            "Cache-Control": "no-store",
                            ...(custom.headers ?? {}),
                        }).end(JSON.stringify(custom.body));
                    }
                }
                return res.writeHead(200, {
                    "Content-Type": "application/json",
                    "Cache-Control": "no-store",
                    "X-Kodex-Web-Release": activeRelease.release,
                }).end(JSON.stringify({
                    authenticated: signedIn,
                    setup_required: false,
                    passkey_available: false,
                    business_protocol: signedIn ? activeRelease.model.protocol : undefined,
                    token_label: signedIn ? "Shell fixture" : null,
                }));
            }

            if (relPath === "api/v1/auth/login/password" && req.method === "POST") {
                let raw = "";
                for await (const chunk of req) raw += chunk;
                const body = JSON.parse(raw);
                if (body.username === "operator" && body.password === password) {
                    res.setHeader("Set-Cookie", `shell_session=1; Path=${prefix}; HttpOnly; SameSite=Strict`);
                    return res.writeHead(200, { "Content-Type": "application/json", "Cache-Control": "no-store" })
                        .end(JSON.stringify({ authenticated: true }));
                }
                return res.writeHead(401, { "Content-Type": "application/json", "Cache-Control": "no-store" })
                    .end(JSON.stringify({ error: "Invalid credentials" }));
            }

            if (relPath === "api/v1/auth/logout" && req.method === "POST") {
                signedInCookieActive = false;
                res.setHeader("Set-Cookie", `shell_session=; Max-Age=0; Path=${prefix}`);
                return res.writeHead(204, { "Cache-Control": "no-store" }).end();
            }

            if (relPath === "" || relPath === "index.html") {
                const cacheControl = url.search ? "no-store" : "no-cache";
                return res.writeHead(200, {
                    "Content-Type": "text/html; charset=utf-8",
                    "Cache-Control": cacheControl,
                }).end(activeRelease.indexBytes);
            }

            if (relPath === "asset-manifest.json") {
                if (rollbackOnProof && ++rollbackOnProof.reads === 2) {
                    activeRelease = rollbackOnProof.previous;
                    rollbackOnProof = null;
                }
                return res.writeHead(200, {
                    "Content-Type": "application/json; charset=utf-8",
                    "Cache-Control": "no-cache",
                }).end(activeRelease.manifestJson);
            }

            if (currentFailAssetPath && relPath === currentFailAssetPath) {
                return res.writeHead(500, { "Content-Type": "text/plain", "Cache-Control": "no-store" }).end("injected fault");
            }

            const file = activeRelease.filesByPath.get(relPath);
            if (!file) {
                return res.writeHead(404, { "Content-Type": "text/plain", "Cache-Control": "no-store" }).end("not found");
            }

            // Enforce strict ?h= validation matching backend contract.
            if (url.searchParams.has("h")) {
                const vals = url.searchParams.getAll("h");
                const keys = [...url.searchParams.keys()];
                if (keys.length !== 1 || vals.length !== 1 || vals[0] !== file.sha256) {
                    return res.writeHead(404, { "Content-Type": "text/plain", "Cache-Control": "no-store" }).end("hash mismatch");
                }
                return res.writeHead(200, {
                    "Content-Type": file.mime,
                    "Cache-Control": "public, max-age=31536000, immutable",
                }).end(file.buffer);
            }

            const isPathImmutable = file.policy.startsWith("immutable") && !file.url.includes("?h=");
            if (isPathImmutable && url.search) {
                return res.writeHead(404, { "Content-Type": "text/plain", "Cache-Control": "no-store" }).end("unexpected query");
            }

            return res.writeHead(200, {
                "Content-Type": file.mime,
                "Cache-Control": isPathImmutable ? "public, max-age=31536000, immutable" : "no-cache",
            }).end(file.buffer);
        } catch (err) {
            serverError = err;
            res.writeHead(500).end();
        }
    });

    await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
    origin = `http://localhost:${server.address().port}`;
    const context = await browser.newContext();
    const page = await context.newPage();
    page.setDefaultTimeout(10_000);

    t.after(async () => {
        await context.close();
        await new Promise((resolve) => server.close(resolve));
        if (serverError) throw serverError;
    });

    return {
        origin,
        url: `${origin}${prefix}`,
        context,
        page,
        requests,
        clearRequests: () => { requests.length = 0; },
        setRelease: (next) => { activeRelease = next; },
        getRelease: () => activeRelease,
        setFailAssetPath: (p) => { currentFailAssetPath = p; },
        setSessionOverride: (fn) => { currentSessionOverride = fn; },
        setAuthenticated: (value) => { signedInCookieActive = value; },
        setOriginOffline: (value) => { originOffline = value; },
        stageThenRollback: (next) => {
            rollbackOnProof = { reads: 0, previous: activeRelease };
            activeRelease = next;
        },
    };
}

async function signIn(page) {
    await page.locator("#password-login input[name=username]").fill("operator");
    await page.locator("#password-login input[name=password]").fill(password);
    await page.getByRole("button", { name: "Sign in", exact: true }).click();
}

async function readShellCacheState(page) {
    return page.evaluate(async () => {
        const names = globalThis.kodexBrowserAuth?.shellCacheNames;
        if (!names) return null;
        const [hasMeta, hasObj] = await Promise.all([caches.has(names.meta), caches.has(names.objects)]);
        let current = null;
        let metaKeys = [];
        let objectKeys = [];
        if (hasMeta) {
            const mc = await caches.open(names.meta);
            metaKeys = (await mc.keys()).map((r) => r.url);
            const cur = await mc.match(new URL("__kodex_shell__/current", new URL("./", location.href)).href);
            current = cur ? await cur.json() : null;
        }
        if (hasObj) {
            const oc = await caches.open(names.objects);
            objectKeys = (await oc.keys()).map((r) => r.url).sort();
        }
        return { names, hasMeta, hasObj, current, metaKeys: metaKeys.sort(), objectKeys };
    });
}

async function waitForCommittedRelease(page, expectedRelease) {
    await page.waitForFunction(async (target) => {
        const names = globalThis.kodexBrowserAuth?.shellCacheNames;
        if (!names || !(await caches.has(names.meta))) return false;
        const mc = await caches.open(names.meta);
        const cur = await mc.match(new URL("__kodex_shell__/current", new URL("./", location.href)).href);
        if (!cur) return false;
        const parsed = await cur.json();
        return parsed?.schema === 1 && parsed?.release === target;
    }, expectedRelease);
}

// Observe the original warm operation even if the caller's reply deadline expires.
async function observeWarm(page) {
    await page.addInitScript(() => {
        globalThis.warmResults = [];
        const send = ServiceWorker.prototype.postMessage;
        ServiceWorker.prototype.postMessage = function (msg, ports) {
            if (msg.type !== "warm-release" || !ports?.length) return send.apply(this, arguments);
            const channel = new MessageChannel();
            const start = performance.now();
            channel.port1.onmessage = ({ data }) => {
                globalThis.warmResults.push({ ...data, elapsed: performance.now() - start });
                ports[0].postMessage(data);
                ports[0].close();
                channel.port1.close();
            };
            send.call(this, msg, [channel.port2]);
        };
    });
}

async function runGc(page) {
    return page.evaluate(async () => {
        const { active } = await navigator.serviceWorker.ready;
        return new Promise((resolve, reject) => {
            const ch = new MessageChannel();
            const timeout = setTimeout(() => { ch.port1.close(); reject(new Error("GC did not reply")); }, 10_000);
            ch.port1.onmessage = (e) => { clearTimeout(timeout); ch.port1.close(); resolve(e.data); };
            active.postMessage({ type: "run-gc" }, [ch.port2]);
        });
    });
}

test("uncontrolled first visit avoids duplicate big-asset downloads, commits via controlled visit, and hot open serves K_r with zero origin fetches", async (t) => {
    const releaseA = buildRelease({ tag: "A", engineBytes: Buffer.from("globalThis.engineExecuted = 'cold-start';") });
    const site = await createShellSite(t, releaseA);
    const { page } = site;

    // 1. Cold uncontrolled first visit.
    await observeWarm(page);
    await page.goto(site.url);
    await page.locator("#password-login").waitFor();
    assert.equal(await page.evaluate(() => globalThis.kodexBrowserAuth.isControlledByShellSw()), false);
    assert.equal((await readShellCacheState(page)).hasObj, false);
    assert.equal(site.requests.filter((r) => r.path === "kodex-web.js").length, 0);

    await signIn(page);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await page.evaluate(() => globalThis.testMountDone);
    await page.waitForFunction(() => warmResults.some((r) => r.ok));
    await runGc(page);
    await page.waitForFunction(async ([font, engine]) => {
        const cacheName = kodexBrowserAuth.shellCacheNames.objects;
        return !!(await caches.match(engine, { cacheName })) && !!(await caches.match(font, { cacheName }));
    }, ["startup-font-sc", "mermaid-engine"].map((role) => new URL(releaseA.byRole(role).url, site.url).href));
    const engine = releaseA.byRole("mermaid-engine");
    assert.deepEqual(site.requests.filter((r) => r.path === engine.path).map((r) => r.full), [engine.url]);
    t.diagnostic(`Uncontrolled warm: ${JSON.stringify(await page.evaluate(() => warmResults[0]))}`);
    assert.equal(await page.evaluate(() => globalThis.engineExecuted), undefined);

    // Uncontrolled first visit MUST NOT trigger duplicate network downloads of app JS, Wasms, or fonts.
    assert.equal(site.requests.filter((r) => r.path === "kodex-web.js").length, 1);
    assert.equal(site.requests.filter((r) => r.path === releaseA.byRole("app-wasm").path).length, 1);
    assert.equal(site.requests.filter((r) => r.path === releaseA.byRole("skiko-wasm").path).length, 1);
    assert.equal(site.requests.filter((r) => r.path === releaseA.byRole("startup-font-sc").path).length, 1);

    // Verify donated startup font stored in O[u] has clean uncompressed headers (no Content-Encoding).
    const fontHeaderCheck = await page.evaluate(async (scUrl) => {
        const names = globalThis.kodexBrowserAuth.shellCacheNames;
        if (!(await caches.has(names.objects))) return null;
        const oc = await caches.open(names.objects);
        const resp = await oc.match(scUrl);
        if (!resp) return null;
        return {
            contentType: resp.headers.get("Content-Type"),
            contentEncoding: resp.headers.get("Content-Encoding"),
            size: (await resp.arrayBuffer()).byteLength,
        };
    }, new URL(releaseA.byRole("startup-font-sc").url, site.url).href);
    assert.ok(fontHeaderCheck, "Expected startup SC font verified and stored in O[u]");
    assert.equal(fontHeaderCheck.contentType, "font/ttf");
    assert.equal(fontHeaderCheck.contentEncoding, null);
    assert.equal(fontHeaderCheck.size, releaseA.byRole("startup-font-sc").bytes);

    // 2. Second visit (now controlled by SW): ensures any missing K_r item is filled and current = A commits.
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await page.evaluate(() => globalThis.testMountDone);
    await waitForCommittedRelease(page, releaseA.release);
    await page.waitForFunction(() => warmResults.some((result) => result.committed));
    t.diagnostic(`Controlled warm: ${JSON.stringify(await page.evaluate(() => warmResults[0]))}`);
    assert.equal(await page.evaluate(() => globalThis.kodexBrowserAuth.isControlledByShellSw()), true);

    // 3. Hot open: clear server request log and verify ZERO origin hits for all K_r + HTML, 1 auth GET.
    site.clearRequests();
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await page.evaluate(() => globalThis.testMountDone);
    assert.equal(await page.evaluate(() => globalThis.testUsedSpeculativeFonts), true);
    assert.equal(await page.evaluate(() => globalThis.engineExecuted), undefined);

    const startupPaths = new Set([
        "",
        "index.html",
        ...releaseA.assets.filter((a) => a.policy === "immutable-sw-startup").map((a) => a.path),
    ]);
    const originStartupHits = site.requests.filter((r) => startupPaths.has(r.path));
    assert.deepEqual(originStartupHits, [], `Expected zero origin fetches for K_r on hot open, got: ${JSON.stringify(originStartupHits)}`);
    assert.equal(site.requests.filter((r) => r.path === "api/v1/auth/session").length, 1);

    const cacheState = await readShellCacheState(page);
    assert.equal(cacheState.current?.release, releaseA.release);
    for (const expectedUrl of releaseA.startupUrls(site.url)) {
        assert.ok(cacheState.objectKeys.includes(expectedUrl), `Missing K_r key in O[u]: ${expectedUrl}`);
    }
});

test("Mermaid staged without other startup objects survives GC and is readable offline in the first uncontrolled tab", async (t) => {
    const release = buildRelease({
        customAppScript: "kodexBrowserAuth.registerAppMount(() => { globalThis.testAppMounts = 1; });",
    });
    const site = await createShellSite(t, release, { authenticatedInitially: true });
    const { page, context } = site;
    const unrelated = await context.newPage();
    await unrelated.goto(`${site.url}unrelated.html`);
    // Keep the page's own Wasm preload out of the SW-only network assertion below.
    await page.addInitScript(() => {
        Object.defineProperty(navigator, "connection", { value: { saveData: true } });
    });
    await observeWarm(page);
    await page.goto(site.url);
    await page.waitForFunction(() => warmResults.length > 0);
    const [warm] = await page.evaluate(() => warmResults);
    assert.equal(warm.staged, true);
    assert.equal(warm.committed, false);
    const engine = release.byRole("mermaid-engine");
    const gc = await runGc(page);
    assert.equal(gc.retainAllConservatively, false);
    assert.ok(gc.pinnedReleases.includes(release.release));
    const state = await readShellCacheState(page);
    assert.equal(state.current, null);
    assert.ok(state.objectKeys.includes(new URL(engine.url, site.url).href));
    assert.equal(site.requests.filter((r) => r.path === release.byRole("app-wasm").path).length, 0);
    await context.setOffline(true);
    const result = await page.evaluate(async () => {
        const api = kodexBrowserAuth;
        const [one, two] = await Promise.all([api.loadMermaidEngine(), api.loadMermaidEngine()]);
        structuredClone(one, { transfer: [one] });
        const again = await api.loadMermaidEngine();
        return [api.isControlledByShellSw(), one.byteLength, two.byteLength, again.byteLength, !!globalThis.engineExecuted];
    });
    assert.deepEqual(result, [false, 0, engine.bytes, engine.bytes, false]);
    t.diagnostic(`Staged warm: ${JSON.stringify(warm)}`);
});

test("Mermaid overlaps warm on a cold visit, repairs a damaged object through ready.active, then reloads once on exhausted repair", async (t) => {
    const release = buildRelease({
        customAppScript: "kodexBrowserAuth.registerAppMount(() => { globalThis.firstDiagram = kodexBrowserAuth.loadMermaidEngine(); });",
    });
    const site = await createShellSite(t, release, { authenticatedInitially: true });
    const { page } = site;
    await observeWarm(page);
    await page.goto(site.url);
    await page.waitForFunction(() => warmResults.length > 0 && globalThis.firstDiagram);
    const engine = release.byRole("mermaid-engine");
    assert.equal(await page.evaluate(async () => (await firstDiagram).byteLength), engine.bytes);
    assert.equal(site.requests.filter((r) => r.full === engine.url).length, 1);
    const result = await page.evaluate(async () => {
        const api = kodexBrowserAuth;
        const { url, bytes } = api.resolveAssetMeta("kodex-mermaid.js");
        const objects = await caches.open(api.shellCacheNames.objects);
        const damage = () => objects.put(url, new Response(new Uint8Array(bytes)));
        const reads = [];
        const originalFetch = globalThis.fetch;
        globalThis.fetch = (input, options) => {
            if (input === url) reads.push(options.cache);
            return originalFetch(input, options);
        };
        await damage();
        const restored = await api.loadMermaidEngine();
        const cached = await (await objects.match(url)).text();
        await damage();
        const reloaded = await api.loadMermaidEngine();
        return [api.isControlledByShellSw(), restored.byteLength, cached, reloaded.byteLength, reads];
    });
    assert.deepEqual(result, [false, engine.bytes, release.filesByPath.get(engine.path).buffer.toString(), engine.bytes, ["reload"]]);
});

test("Mermaid warm cannot commit a complete snapshot after the authoritative release changed", async (t) => {
    const release = buildRelease({ tag: "A" });
    const next = buildRelease({ tag: "B" });
    const site = await createShellSite(t, release, { authenticatedInitially: true });
    const { page } = site;
    await page.goto(site.url);
    await page.waitForFunction(() => !!globalThis.testMountDone);
    await page.evaluate(() => globalThis.testMountDone);
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await page.evaluate(() => globalThis.testMountDone);
    await waitForCommittedRelease(page, release.release);
    await runGc(page);
    // For the new release, serve its manifest once, then revert before the commit-time proof.
    site.stageThenRollback(next);
    const result = await page.evaluate(({ release, protocol }) => new Promise((resolve) => {
        const ch = new MessageChannel();
        ch.port1.onmessage = ({ data }) => { ch.port1.close(); resolve(data); };
        navigator.serviceWorker.controller.postMessage({ type: "warm-release", release, protocol }, [ch.port2]);
    }), { release: next.release, protocol });
    assert.equal(result.staged, true, JSON.stringify(result));
    assert.equal(site.getRelease().release, release.release);
    assert.equal(result.committed, false);
    const state = await readShellCacheState(page);
    assert.equal(state.current.release, release.release);
    for (const url of next.startupUrls(site.url)) assert.ok(state.objectKeys.includes(url), url);
});

test("Shift-Reload and uncontrolled residual cache never speculate or fetch app assets while unauthenticated", async (t) => {
    const releaseA = buildRelease({ tag: "A" });
    const site = await createShellSite(t, releaseA);
    const { page, context } = site;

    // Seed committed cache first.
    await page.goto(site.url);
    await signIn(page);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await waitForCommittedRelease(page, releaseA.release);

    // Revoke session and open a new page simulating Shift-Reload (controller === null while residual cache exists).
    await page.evaluate(() => globalThis.kodexBrowserAuth.signOut());
    const shiftReloadPage = await context.newPage();
    await shiftReloadPage.addInitScript(() => {
        Object.defineProperty(navigator.serviceWorker, "controller", { get: () => null, configurable: true });
    });
    site.clearRequests();
    await shiftReloadPage.goto(site.url);
    await shiftReloadPage.locator("#password-login").waitFor();

    assert.equal(site.requests.filter((r) => r.path === "kodex-web.js").length, 0);
    assert.equal(site.requests.filter((r) => r.path === releaseA.byRole("startup-font-sc").path).length, 0);
    assert.equal(await shiftReloadPage.evaluate(() => globalThis.shellModuleEvaluations ?? 0), 0);
    assert.equal(await shiftReloadPage.evaluate(() => globalThis.kodexBrowserAuth.takeSpeculativeStartupFonts()), null);
    await shiftReloadPage.close();
});

test("speculative auth1=false and 401 clear font preload slot while preserving document mountFn for e+1 login without deadlock", async (t) => {
    const releaseA = buildRelease({ tag: "A" });
    const site = await createShellSite(t, releaseA);
    const { page } = site;

    // Commit hot cache first.
    await page.goto(site.url);
    await signIn(page);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await waitForCommittedRelease(page, releaseA.release);
    await page.evaluate(() => globalThis.kodexBrowserAuth.signOut());

    // 1. Hot page with auth1 = false: speculation evaluates module once, clears font preload slot, does not mount.
    await page.goto(site.url);
    await page.locator("#password-login").waitFor();
    assert.equal(await page.evaluate(() => globalThis.testAppMounts ?? 0), 0);
    assert.equal(await page.evaluate(() => typeof globalThis.kodexRegisterPasskey), "undefined");
    assert.equal(await page.evaluate(() => globalThis.kodexBrowserAuth.takeSpeculativeStartupFonts()), null);

    // Now sign in at generation e+1: parked document-level mountFn must mount once without reloading module.
    await signIn(page);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await page.evaluate(() => globalThis.testMountDone);
    assert.equal(await page.evaluate(() => globalThis.shellModuleEvaluations), 1);
    assert.equal(await page.evaluate(() => typeof globalThis.kodexRegisterPasskey), "function");

    // 2. Hot page with HTTP 401 -> same clean recovery on subsequent sign-in.
    await page.evaluate(() => globalThis.kodexBrowserAuth.signOut());
    site.setSessionOverride(({ signedIn }) => signedIn ? null : ({ status: 401, body: { error: "Unauthenticated" } }));
    await page.goto(site.url);
    await page.locator("#password-login").waitFor();
    assert.equal(await page.evaluate(() => globalThis.testAppMounts ?? 0), 0);
    assert.equal(await page.evaluate(() => globalThis.kodexBrowserAuth.takeSpeculativeStartupFonts()), null);

    site.setSessionOverride(null);
    await signIn(page);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await page.evaluate(() => globalThis.testMountDone);

    // 3. pagehide clears speculative slot and probe(false) Continue gate mounts cleanly on explicit click.
    await page.evaluate(() => {
        globalThis.resumedFromContinue = 0;
        const waiter = globalThis.kodexBrowserAuth.waitForSignIn();
        void waiter.then(() => { globalThis.resumedFromContinue++; });
    });
    await page.getByRole("button", { name: "Continue to Kodex" }).waitFor();
    await page.evaluate(() => {
        window.dispatchEvent(new PageTransitionEvent("pagehide", { persisted: true }));
        window.dispatchEvent(new PageTransitionEvent("pageshow", { persisted: true }));
    });
    await page.getByRole("button", { name: "Continue to Kodex" }).waitFor();
    assert.equal(await page.evaluate(() => globalThis.resumedFromContinue), 0);
    await page.getByRole("button", { name: "Continue to Kodex" }).click();
    await page.waitForFunction(() => globalThis.resumedFromContinue === 1);
    assert.equal(await page.evaluate(() => globalThis.shellModuleEvaluations), 1);
});

test("multi-tab A->B->A: anonymous revalidate-release revokes stale current, shared SC font has 0 re-downloads, rollback follows server, and old tab lazy 404 is not substituted", async (t) => {
    const sharedScBytes = Buffer.from("SHARED-CHINESE-FONT-BYTES-IDENTICAL-IN-A-AND-B".repeat(128));
    const releaseA = buildRelease({ tag: "A", sharedScBytes });
    const releaseB = buildRelease({ tag: "B", sharedScBytes });
    const site = await createShellSite(t, releaseA);
    const { page: tab1, context } = site;

    // Tab 1 signs in and commits release A.
    await tab1.goto(site.url);
    await signIn(tab1);
    await tab1.waitForFunction(() => globalThis.testAppMounts === 1);
    await tab1.goto(site.url);
    await tab1.waitForFunction(() => globalThis.testAppMounts === 1);
    await waitForCommittedRelease(tab1, releaseA.release);

    // Switch server to release B and open Tab 2 anonymously (with session temporarily cleared via override).
    site.setRelease(releaseB);
    let anonymousCheck = true;
    site.setSessionOverride(({ req }) => {
        if (!anonymousCheck) return null;
        return {
            status: 200,
            headers: { "X-Kodex-Web-Release": releaseB.release },
            body: { authenticated: false, setup_required: false, passkey_available: false },
        };
    });

    site.clearRequests();
    const tab2 = await context.newPage();
    await tab2.goto(site.url);
    // Tab 2 starts on cached release A, observes X-Kodex-Web-Release: B even anonymously,
    // sends revalidate-release (revoking current), and recovers once via ?kodex-recover=1.
    await tab2.waitForFunction(() => new URL(location.href).searchParams.get("kodex-recover") === "1");
    await tab2.locator("#password-login").waitFor();

    // Anonymous recovery must have revoked stale `current` and MUST NOT preload release B's app script.
    const afterRevoke = await readShellCacheState(tab2);
    assert.equal(afterRevoke.current, null);
    assert.equal(site.requests.filter((r) => r.path === "kodex-web.js").length, 0);

    // Now allow auth on Tab 2: recovery URL strips ?kodex-recover=1 and warms release B with ZERO SC font re-download.
    anonymousCheck = false;
    site.clearRequests();
    await signIn(tab2);
    await tab2.waitForFunction(() => globalThis.testAppMounts === 1 && globalThis.testReleaseTag === "B");
    await tab2.evaluate(() => globalThis.testMountDone);
    await waitForCommittedRelease(tab2, releaseB.release);
    assert.equal(new URL(tab2.url()).searchParams.has("kodex-recover"), false);
    assert.equal(
        site.requests.filter((r) => r.path === releaseB.byRole("startup-font-sc").path).length,
        0,
        "Shared SC font hash must be reused from O[u] with zero origin re-download on upgrade A->B",
    );

    // Tab 1 (still on release A) requests uncached release-A lazy KaTeX font -> must receive real 404 (no cross-release substitution).
    assert.equal(site.requests.filter((r) => r.path === releaseB.byRole("mermaid-engine").path).length, 0);
    const oldKatexStatus = await tab1.evaluate(async (oldKatexUrl) => {
        const resp = await fetch(oldKatexUrl);
        return resp.status;
    }, new URL(releaseA.byRole("katex-font").url, site.url).href);
    assert.equal(oldKatexStatus, 404);

    // Roll back server from B -> A and verify SW follows server's current identity back to A.
    site.setRelease(releaseA);
    await tab2.goto(site.url);
    await tab2.waitForFunction(() => globalThis.testReleaseTag === "A" && globalThis.testAppMounts === 1);
    await waitForCommittedRelease(tab2, releaseA.release);
    assert.equal(site.requests.filter((r) => r.path === releaseA.byRole("mermaid-engine").path).length, 0);
    await tab2.close();
});

test("broken gate script in O[u] triggers inline boot guard single-shot ?kodex-recover=1 recovery", async (t) => {
    const releaseA = buildRelease({ tag: "A" });
    const site = await createShellSite(t, releaseA);
    const { page } = site;

    await page.goto(site.url);
    await signIn(page);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await waitForCommittedRelease(page, releaseA.release);

    // Corrupt cached browser-auth.js in O[u] so SRI fails on next load.
    const gateJsUrl = new URL(releaseA.byRole("gate-script").url, site.url).href;
    await page.evaluate(async (url) => {
        const names = globalThis.kodexBrowserAuth.shellCacheNames;
        const oc = await caches.open(names.objects);
        await oc.put(url, new Response("/* corrupted gate */", { status: 200, headers: { "Content-Type": "text/javascript" } }));
    }, gateJsUrl);

    await page.goto(site.url);
    // Inline boot guard detects SRI/script error, invalidates bad key, navigates once to ?kodex-recover=1,
    // fetches healthy browser-auth.js, signs in via existing cookie, and strips ?kodex-recover=1.
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    assert.equal(new URL(page.url()).searchParams.has("kodex-recover"), false);
});

test("rejected module graph recovers via new ?kodex-recover=1 document while font corruption uses bounded 1-per-key in-place repair", async (t) => {
    const releaseA = buildRelease({ tag: "A" });
    const site = await createShellSite(t, releaseA);
    const { page } = site;

    await page.goto(site.url);
    await signIn(page);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await waitForCommittedRelease(page, releaseA.release);

    // 1. Corrupt kodex-web.js in O[u] so module evaluation rejects -> must navigate ONCE to ?kodex-recover=1 and recover.
    const appJsUrl = new URL(releaseA.byRole("app-script").url, site.url).href;
    await page.evaluate(async (url) => {
        const names = globalThis.kodexBrowserAuth.shellCacheNames;
        const oc = await caches.open(names.objects);
        await oc.put(url, new Response("throw new TypeError('Corrupted cached module');", {
            status: 200,
            headers: { "Content-Type": "text/javascript" },
        }));
    }, appJsUrl);

    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await page.evaluate(() => globalThis.testMountDone);
    assert.equal(new URL(page.url()).searchParams.has("kodex-recover"), false);

    // 2. Corrupt cached startup SC font with truncated bytes -> bounded 1-per-key active repair succeeds in place,
    // and a second repair attempt on the same key hits the per-key cap.
    const scPath = releaseA.byRole("startup-font-sc").path;
    const scUrl = new URL(releaseA.byRole("startup-font-sc").url, site.url).href;
    await page.evaluate(async (url) => {
        const names = globalThis.kodexBrowserAuth.shellCacheNames;
        const oc = await caches.open(names.objects);
        await oc.put(url, new Response(new Uint8Array([1, 2, 3, 4]), {
            status: 200,
            headers: { "Content-Type": "font/ttf" },
        }));
    }, scUrl);

    const repairOutcome = await page.evaluate(async ({ path, url }) => {
        const broken = await (await fetch(url)).arrayBuffer();
        const first = await globalThis.kodexBrowserAuth.repairAsset(path);
        const healed = await (await fetch(url)).arrayBuffer();
        const second = await globalThis.kodexBrowserAuth.repairAsset(path);
        return {
            brokenBytes: broken.byteLength,
            first,
            healedBytes: healed.byteLength,
            second,
        };
    }, { path: scPath, url: scUrl });

    assert.equal(repairOutcome.brokenBytes, 4);
    assert.equal(repairOutcome.first.ok, true);
    assert.equal(repairOutcome.first.repaired, true);
    assert.equal(repairOutcome.healedBytes, releaseA.byRole("startup-font-sc").bytes);
    assert.equal(repairOutcome.second.ok, false);
    assert.equal(repairOutcome.second.reason, "repair-budget-exhausted");
});

test("SW strictly bypasses API, SQLite group, query navigations, Range, Authorization, and unfingerprinted entries", async (t) => {
    const releaseA = buildRelease({ tag: "A" });
    const site = await createShellSite(t, releaseA);
    const { page } = site;

    await page.goto(site.url);
    await signIn(page);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await waitForCommittedRelease(page, releaseA.release);

    site.clearRequests();
    const sqliteClientPath = releaseA.byRole("sqlite-client").path;
    const sqliteWasmPath = releaseA.byRole("sqlite-wasm").path;
    await page.evaluate(async ({ sqliteClientPath, sqliteWasmPath }) => {
        await fetch(new URL(sqliteClientPath, location.href));
        await fetch(new URL(sqliteWasmPath, location.href));
        await fetch(new URL("sw.js", location.href));
        await fetch(new URL("asset-manifest.json", location.href));
        await fetch(new URL("kodex-web.js?v=0.10.1", location.href));
        await fetch(new URL("api/v1/auth/session", location.href));
        await fetch(new URL(sqliteClientPath, location.href), { headers: { Range: "bytes=0-3" } });
        await fetch(new URL(sqliteClientPath, location.href), { headers: { Authorization: "Bearer test" } });
    }, { sqliteClientPath, sqliteWasmPath });

    assert.ok(site.requests.some((r) => r.path === sqliteClientPath));
    assert.ok(site.requests.some((r) => r.path === sqliteWasmPath));
    assert.ok(site.requests.some((r) => r.path === "sw.js"));
    assert.ok(site.requests.some((r) => r.path === "asset-manifest.json"));
    assert.ok(site.requests.some((r) => r.full === "kodex-web.js?v=0.10.1"));

    const cacheState = await readShellCacheState(page);
    assert.ok(cacheState.objectKeys.every((u) => !u.includes("/sqlite/")));
    assert.ok(cacheState.objectKeys.every((u) => !u.includes("/api/")));
    assert.ok(cacheState.objectKeys.every((u) => !u.includes("sw.js")));
    assert.ok(cacheState.objectKeys.every((u) => !u.includes("asset-manifest.json")));
    assert.ok(cacheState.objectKeys.every((u) => !u.includes("v=0.10.1")));

    // When SW is unavailable and module load fails on a recovery document, stop at manual Reload endpoint.
    const noSwBrokenRelease = buildRelease({
        tag: "BROKEN",
        customAppScript: "throw new TypeError('Unrecoverable broken module without SW');",
    });
    const noSwSite = await createShellSite(t, noSwBrokenRelease, { authenticatedInitially: true });
    await noSwSite.page.addInitScript(() => {
        Object.defineProperty(navigator, "serviceWorker", { get: () => undefined, configurable: true });
    });
    await noSwSite.page.goto(noSwSite.url);
    await noSwSite.page.waitForFunction(() => new URL(location.href).searchParams.get("kodex-recover") === "1");
    const alert = noSwSite.page.locator("#auth-message[role=alert]");
    await alert.waitFor();
    assert.match(await alert.textContent(), /Could not start Kodex Web\.[\s\S]*Unrecoverable broken module without SW/);
    await noSwSite.page.getByRole("button", { name: "Reload page" }).waitFor();
});

test("interrupted commit never advances current, and GC conservatively retains snapshots for unresponsive frozen clients", async (t) => {
    const releaseA = buildRelease({ tag: "A" });
    const releaseB = buildRelease({ tag: "B" });
    const site = await createShellSite(t, releaseA);
    const { page: tab1, context } = site;

    // 1. Interrupted commit: make mono-bold font fail during staging -> current must remain null.
    site.setFailAssetPath(releaseA.byRole("startup-font-mono-bold").path);
    await tab1.goto(site.url);
    await signIn(tab1);
    await tab1.waitForFunction(() => globalThis.testAppMounts === 1);
    await tab1.goto(site.url);
    await tab1.waitForFunction(() => globalThis.testAppMounts === 1);
    await tab1.waitForTimeout(300);
    const interruptedState = await readShellCacheState(tab1);
    assert.equal(interruptedState.current, null);

    // Fix fault and commit release A.
    site.setFailAssetPath(null);
    await tab1.goto(site.url);
    await tab1.waitForFunction(() => globalThis.testAppMounts === 1);
    await tab1.evaluate(() => globalThis.testMountDone);
    await waitForCommittedRelease(tab1, releaseA.release);

    // 2. Open Tab 2 on release A that does NOT answer SW query-active-release (simulates frozen client).
    const frozenTab = await context.newPage();
    await frozenTab.addInitScript(() => {
        const origAdd = navigator.serviceWorker.addEventListener.bind(navigator.serviceWorker);
        navigator.serviceWorker.addEventListener = (type, listener, opts) => {
            if (type === "message") return; // Suppress replies to simulate frozen client timeout.
            return origAdd(type, listener, opts);
        };
    });
    await frozenTab.goto(site.url);
    await frozenTab.waitForFunction(() => globalThis.testAppMounts === 1);

    // Upgrade to release B on Tab 1 and run GC: because frozenTab timed out, release A snapshot & objects stay retained.
    site.setRelease(releaseB);
    await tab1.goto(`${site.url}?kodex-recover=1`);
    await tab1.waitForFunction(() => globalThis.testAppMounts === 1 && globalThis.testReleaseTag === "B");
    await waitForCommittedRelease(tab1, releaseB.release);

    const gcResult = await tab1.evaluate(async () => new Promise((resolve) => {
        const ch = new MessageChannel();
        ch.port1.onmessage = (e) => resolve(e.data);
        navigator.serviceWorker.controller.postMessage({ type: "run-gc" }, [ch.port2]);
    }));
    assert.ok(gcResult.pinnedReleases.includes(releaseA.release), "GC must retain release A while frozen tab is open");
    assert.ok(gcResult.pinnedReleases.includes(releaseB.release));
    await frozenTab.close();

    // 3. Quota-tight staging abandons the new candidate without corrupting existing current or touching OPFS.
    const tightSwBytes = Buffer.from(
        `Object.defineProperty(navigator, "storage", { value: { estimate: async () => ({ quota: 1024, usage: 1020 }) }, configurable: true });\n${rawSwJs.toString("utf8")}`,
        "utf8",
    );
    const quotaRelease = buildRelease({ tag: "QUOTA", swBytes: tightSwBytes });
    const quotaSite = await createShellSite(t, quotaRelease, { authenticatedInitially: true });
    await quotaSite.page.goto(quotaSite.url);
    await quotaSite.page.waitForFunction(() => globalThis.testAppMounts === 1);
    await quotaSite.page.waitForFunction(async () => Boolean((await navigator.serviceWorker.ready)?.active));
    const warmReply = await quotaSite.page.evaluate(async ({ release, proto }) => {
        const reg = await navigator.serviceWorker.ready;
        return new Promise((resolve) => {
            const ch = new MessageChannel();
            ch.port1.onmessage = (e) => resolve(e.data);
            reg.active.postMessage({
                type: "warm-release",
                release,
                protocol: proto,
                firstVisitUncontrolled: false,
            }, [ch.port2]);
        });
    }, { release: quotaRelease.release, proto: protocol });
    assert.equal(warmReply.ok, false);
    assert.equal(warmReply.reason, "quota-tight");
    const quotaCacheState = await readShellCacheState(quotaSite.page);
    assert.equal(quotaCacheState.current, null);
    assert.equal(quotaSite.requests.filter((r) => r.path === "kodex-mermaid.js").length, 0);
});

test("missing WebCrypto degrades cleanly to HTTP, and installed SW with no valid snapshot serves minimal business-data-free offline retry page", async (t) => {
    const releaseA = buildRelease({ tag: "A" });
    const site = await createShellSite(t, releaseA);
    const { page, context } = site;

    // 1. Degrade gracefully when WebCrypto is unavailable.
    const noCryptoPage = await context.newPage();
    await noCryptoPage.addInitScript(() => {
        Object.defineProperty(globalThis.crypto, "subtle", { get: () => undefined, configurable: true });
    });
    await noCryptoPage.goto(site.url);
    await signIn(noCryptoPage);
    await noCryptoPage.waitForFunction(() => globalThis.testAppMounts === 1);
    await noCryptoPage.close();

    // 2. Installed SW controlling scope, but with no valid snapshot -> offline returns minimal business-data-free retry page.
    await observeWarm(page);
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    await page.waitForFunction(async () => Boolean((await navigator.serviceWorker.ready)?.active));
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.kodexBrowserAuth.isControlledByShellSw() === true);
    await page.waitForFunction(() => warmResults.some((r) => r.committed));
    await page.evaluate(() => globalThis.testMountDone);
    await runGc(page); // Drain prior serialized SW writes before removing the snapshot.

    // Clear all shell caches so SW has NO valid snapshot.
    await page.evaluate(async () => {
        const names = globalThis.kodexBrowserAuth.shellCacheNames;
        await caches.delete(names.meta);
        await caches.delete(names.objects);
    });

    const cleared = await readShellCacheState(page);
    assert.equal(cleared.hasMeta || cleared.hasObj, false);
    // Playwright's page offline emulation does not consistently cover a separate worker target.
    site.setOriginOffline(true);
    await context.setOffline(true);
    const offline = await page.goto(site.url, { waitUntil: "domcontentloaded" });
    assert.equal(offline.status(), 503);
    assert.equal(offline.headers()["x-kodex-shell-offline"], "1");
    await page.getByRole("heading", { name: "Kodex Web is offline" }).waitFor();
    await page.locator("#offline-retry").waitFor();
    const offlineBody = await page.textContent("body");
    assert.equal(offlineBody.includes("Shell fixture"), false);
    assert.equal(offlineBody.includes(password), false);

    // Clicking Try again while still offline reloads into a fresh minimal offline page.
    await page.evaluate(() => { globalThis.__beforeOfflineRetryReload = true; });
    await page.locator("#offline-retry").click();
    await page.waitForFunction(() => globalThis.__beforeOfflineRetryReload === undefined);
    await page.getByRole("heading", { name: "Kodex Web is offline" }).waitFor();

    // Come back online -> the offline page auto-reloads on the browser `online` event and mounts the real app.
    site.setOriginOffline(false);
    await context.setOffline(false);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
});

test("Step F preload handoff exposes asset metadata, synchronous ready state, and invalidates unconsumed handoff on font failure", async (t) => {
    const releaseA = buildRelease({
        tag: "A",
        customAppScript: `
globalThis.kodexBrowserAuth.markAppAwaitingReady();
globalThis.kodexBrowserAuth.registerAppMount(() => {
    globalThis.stepFMounts = (globalThis.stepFMounts ?? 0) + 1;
    const scPath = "${themeFontBase}/noto_sans_sc.ttf";
    globalThis.stepFScMeta = globalThis.kodexBrowserAuth.resolveAssetMeta(scPath);
    globalThis.stepFSpecStateFirst = globalThis.kodexBrowserAuth.takeSpeculativeStartupFontsState();
    globalThis.stepFSpecStateSecond = globalThis.kodexBrowserAuth.takeSpeculativeStartupFontsState();
    if (globalThis.stepFSimulateFontFailure) {
        globalThis.kodexBrowserAuth.onFontLoadFailed();
        globalThis.stepFHandoffAfterFontFailure = globalThis.kodexBrowserAuth.takeHandoffSession();
        globalThis.stepFFreshSessionPromise = globalThis.kodexBrowserAuth.workspaceSession();
    } else {
        globalThis.stepFHandoffNormal = globalThis.kodexBrowserAuth.takeHandoffSession();
    }
});
`,
    });
    const site = await createShellSite(t, releaseA, { authenticatedInitially: true });
    const { page } = site;

    // 1. Commit release A so hot speculation is active on subsequent visits.
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.stepFMounts === 1);
    await page.waitForFunction(async () => Boolean((await navigator.serviceWorker.ready)?.active));
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.stepFMounts === 1);
    await waitForCommittedRelease(page, releaseA.release);
    await runGc(page);
    const committed = await readShellCacheState(page);
    for (const key of releaseA.startupUrls(site.url)) assert.ok(committed.objectKeys.includes(key), key);

    // 2. Hold the real auth response until all three speculative font reads complete.
    // A fast loopback response can otherwise mount before even the current snapshot is read.
    await page.addInitScript(() => {
        const originalFetch = globalThis.fetch;
        const fonts = Promise.withResolvers();
        const read = Response.prototype.arrayBuffer;
        let count = 0;
        Response.prototype.arrayBuffer = async function () {
            const bytes = await read.call(this);
            if (this.headers.get("Content-Type") === "font/ttf" && ++count === 3) fonts.resolve();
            return bytes;
        };
        globalThis.fetch = async (...args) => {
            const response = await originalFetch(...args);
            if (response.url.endsWith("/api/v1/auth/session") && !globalThis.stepFSimulateFontFailure) {
                await fonts.promise;
            }
            return response;
        };
    });
    site.setSessionOverride(({ activeRelease }) => ({
        status: 200,
        headers: { "X-Kodex-Web-Release": activeRelease.release },
        body: {
            authenticated: true,
            setup_required: false,
            passkey_available: false,
            business_protocol: activeRelease.model.protocol,
            token_label: "Hot Sync Fixture",
        },
    }));
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.stepFMounts === 1);
    const hotCheck = await page.evaluate(async () => {
        const meta = globalThis.stepFScMeta;
        const first = globalThis.stepFSpecStateFirst;
        let buffers = first?.ready ? first.buffers : (first?.promise ? await first.promise : null);
        return {
            hasMeta: Boolean(meta && meta.sha256 && meta.bytes > 0 && meta.url),
            metaBytes: meta?.bytes ?? 0,
            firstPresent: Boolean(first),
            ready: first?.ready,
            secondIsNull: globalThis.stepFSpecStateSecond === null,
            bufferKeys: buffers ? Object.keys(buffers).sort() : [],
            handoffAuthenticated: globalThis.stepFHandoffNormal?.authenticated === true,
        };
    });
    assert.equal(hotCheck.hasMeta, true);
    assert.equal(hotCheck.metaBytes, releaseA.byRole("startup-font-sc").bytes);
    assert.equal(hotCheck.firstPresent, true);
    assert.equal(hotCheck.ready, true);
    assert.equal(hotCheck.secondIsNull, true);
    assert.equal(hotCheck.bufferKeys.length, 3);
    assert.equal(hotCheck.handoffAuthenticated, true);

    // 3. Simulate font load failure BEFORE consuming auth handoff slot:
    // onFontLoadFailed() must invalidate pendingHandoff (take=0) so retry performs a fresh workspaceSession() (acceptedProof=1).
    site.clearRequests();
    await page.addInitScript(() => {
        globalThis.stepFSimulateFontFailure = true;
    });
    await page.goto(site.url);
    await page.waitForFunction(() => globalThis.stepFMounts === 1);
    const failureCheck = await page.evaluate(async () => {
        const fresh = await globalThis.stepFFreshSessionPromise;
        return {
            handoffWasNull: globalThis.stepFHandoffAfterFontFailure === null,
            freshAuthenticated: fresh?.authenticated === true,
            freshProtocol: fresh?.protocol ?? "",
        };
    });
    assert.equal(failureCheck.handoffWasNull, true);
    assert.equal(failureCheck.freshAuthenticated, true);
    assert.equal(failureCheck.freshProtocol, protocol);
    assert.equal(
        site.requests.filter((r) => r.path === "api/v1/auth/session").length,
        2,
        "Expected initial auth1 GET plus one fresh workspaceSession() GET after font failure invalidated handoff.",
    );
});

async function createRealDistSite(t, distDir, { failRole = null } = {}) {
    const manifestRaw = await readFile(join(distDir, "asset-manifest.json"), "utf8");
    const manifest = JSON.parse(manifestRaw);
    const byPath = new Map(manifest.model.assets.map((asset) => [asset.path, asset]));
    const failPath = failRole ? manifest.model.assets.find((asset) => asset.role === failRole)?.path ?? null : null;
    const requests = [];
    let serverError;

    const server = createServer(async (req, res) => {
        const url = new URL(req.url, "http://localhost");
        const relPath = url.pathname.startsWith(prefix) ? url.pathname.slice(prefix.length) : null;
        requests.push({ method: req.method, path: relPath, search: url.search });
        try {
            if (relPath === null) return res.writeHead(404, { "Cache-Control": "no-store" }).end();
            if (relPath === "api/v1/auth/session") {
                return res.writeHead(200, {
                    "Content-Type": "application/json",
                    "Cache-Control": "no-store",
                    "X-Kodex-Web-Release": manifest.release,
                }).end(JSON.stringify({
                    authenticated: true,
                    setup_required: false,
                    passkey_available: false,
                    business_protocol: manifest.model.protocol,
                    token_label: "Real Dist Fixture",
                }));
            }
            if (relPath === "" || relPath === "index.html") {
                const buf = await readFile(join(distDir, "index.html"));
                return res.writeHead(200, {
                    "Content-Type": "text/html; charset=utf-8",
                    "Cache-Control": url.search ? "no-store" : "no-cache",
                }).end(buf);
            }
            if (relPath === "asset-manifest.json") {
                return res.writeHead(200, {
                    "Content-Type": "application/json; charset=utf-8",
                    "Cache-Control": "no-cache",
                }).end(manifestRaw);
            }
            if (failPath && relPath === failPath) {
                return res.writeHead(500, {
                    "Content-Type": "text/plain",
                    "Cache-Control": "no-store",
                }).end(`Injected failure for ${failRole}`);
            }
            const asset = byPath.get(relPath);
            if (!asset) return res.writeHead(404, { "Cache-Control": "no-store" }).end("not found");
            const buf = await readFile(join(distDir, asset.path));
            return res.writeHead(200, {
                "Content-Type": asset.mime,
                "Cache-Control": asset.policy.startsWith("immutable") ? "public, max-age=31536000, immutable" : "no-cache",
            }).end(buf);
        } catch (err) {
            serverError = err;
            res.writeHead(500).end();
        }
    });

    await new Promise((resolveListen) => server.listen(0, "127.0.0.1", resolveListen));
    const origin = `http://localhost:${server.address().port}`;
    const context = await browser.newContext();
    const page = await context.newPage();
    page.setDefaultTimeout(20_000);
    t.after(async () => {
        await context.close();
        await new Promise((resolveClose) => server.close(resolveClose));
        if (serverError) throw serverError;
    });
    return { origin, url: `${origin}${prefix}`, page, requests, manifest };
}

test("Step F real optimized production bundle verifies single Skiko instance, dual-Wasm failure propagation, and compose-ui-text notices", async (t) => {
    const defaultDistDir = fileURLToPath(new URL("./build/dist/wasmJs/productionExecutable", import.meta.url));
    const distDir = process.env.KODEX_WEB_DIST_DIR ? resolve(process.env.KODEX_WEB_DIST_DIR) : defaultDistDir;
    const manifestPath = join(distDir, "asset-manifest.json");
    if (!existsSync(manifestPath)) {
        if (process.env.KODEX_REQUIRE_PROD_DIST === "1") {
            assert.fail(`Expected production dist manifest at ${manifestPath}`);
        }
        t.skip(`Production distribution not built at ${distDir}; build :app-web:wasmJsBrowserDistribution first.`);
        return;
    }

    const manifest = JSON.parse(await readFile(manifestPath, "utf8"));
    const assetPaths = new Set(manifest.model.assets.map((a) => a.path));
    assert.ok(assetPaths.has("third-party/compose-ui/LICENSE.txt"));
    assert.ok(assetPaths.has("third-party/compose-ui/NOTICE.md"));
    assert.ok(assetPaths.has("third-party/compose-ui-text/LICENSE.txt"));
    assert.ok(assetPaths.has("third-party/compose-ui-text/NOTICE.md"));
    assert.ok(assetPaths.has("third-party/mermaid/mermaid-LICENSE.txt"));
    assert.ok(assetPaths.has("third-party/mermaid/dompurify-LICENSE.txt"));
    const engine = manifest.model.assets.find((a) => a.role === "mermaid-engine");
    assert.equal(engine?.bytes, 2_780_292);
    assert.equal(engine.sha256, "2414f23911f25527109f3a0282b9c2fa0704a909d99048fcd5e830ea19f4c430");

    const skikoWasmPath = manifest.model.assets.find((a) => a.role === "skiko-wasm")?.path;
    const appWasmPath = manifest.model.assets.find((a) => a.role === "app-wasm")?.path;
    assert.ok(skikoWasmPath && appWasmPath);
    const kodexJsText = await readFile(join(distDir, "kodex-web.js"), "utf8");
    assert.equal(
        kodexJsText.split(skikoWasmPath).length - 1,
        1,
        "Optimized kodex-web.js must bundle a single shared Skiko Wasm module across :app-web and :app-web-theme.",
    );

    // 1. Real skiko-wasm rejection propagation: app-wasm succeeds -> Main.kt observes awaitSkiko rejection ->
    // bounded single-shot ?kodex-recover=1 -> surfaces alert + Reload page without hanging.
    {
        const site = await createRealDistSite(t, distDir, { failRole: "skiko-wasm" });
        await site.page.addInitScript(() => {
            Object.defineProperty(navigator, "serviceWorker", { get: () => undefined, configurable: true });
        });
        await site.page.goto(site.url);
        const alert = site.page.locator("#auth-message[role=alert]");
        await alert.waitFor({ timeout: 20_000 });
        assert.match(await alert.textContent(), /Could not start Kodex Web\./);
        await site.page.getByRole("button", { name: "Reload page" }).waitFor();
        assert.ok(
            site.requests.some((r) => r.path === appWasmPath),
            "Expected real app-wasm to load before awaitSkiko rejection propagated.",
        );
        assert.ok(
            site.requests.some((r) => r.path === skikoWasmPath),
            "Expected real skiko-wasm fetch to be attempted.",
        );
    }

    // 2. Real app-wasm rejection propagation -> single-shot recovery -> visible alert + Reload page.
    {
        const site = await createRealDistSite(t, distDir, { failRole: "app-wasm" });
        await site.page.addInitScript(() => {
            Object.defineProperty(navigator, "serviceWorker", { get: () => undefined, configurable: true });
        });
        await site.page.goto(site.url);
        const alert = site.page.locator("#auth-message[role=alert]");
        await alert.waitFor({ timeout: 20_000 });
        assert.match(await alert.textContent(), /Could not start Kodex Web\./);
        await site.page.getByRole("button", { name: "Reload page" }).waitFor();
    }

    // 3. Real optimized bundle mounts cleanly using ONE shared Skiko instance (skiko-wasm fetched once,
    // all 3 startup fonts loaded, and DOM FontFace registration dispatches kodex-dom-fonts-updated).
    {
        const site = await createRealDistSite(t, distDir);
        await site.page.addInitScript(() => {
            globalThis.__domFontEvents = [];
            window.addEventListener("kodex-dom-fonts-updated", (event) => {
                globalThis.__domFontEvents.push(event?.detail?.family ?? "unknown");
            });
            Object.defineProperty(navigator, "serviceWorker", { get: () => undefined, configurable: true });
        });
        await site.page.goto(site.url);
        await site.page.waitForFunction(() => globalThis.__kodexBootGuard?.state?.().appMounted === true, null, { timeout: 20_000 });
        await site.page.waitForFunction(() => Array.isArray(globalThis.__domFontEvents) && globalThis.__domFontEvents.includes("Kodex Browser SC"), null, { timeout: 20_000 });

        const skikoFetches = site.requests.filter((r) => r.path === skikoWasmPath);
        assert.equal(site.requests.filter((r) => r.path === engine.path).length, 0);
        assert.equal(await site.page.evaluate(() => Boolean(globalThis.mermaid || globalThis.DOMPurify)), false);
        assert.equal(skikoFetches.length, 1, `Expected a single shared Skiko Wasm fetch, got ${skikoFetches.length}`);
        const appFetches = site.requests.filter((r) => r.path === appWasmPath);
        assert.equal(appFetches.length, 1, `Expected a single App Wasm fetch, got ${appFetches.length}`);
    }
});

function decodePngPixels(pngBuf) {
    assert.equal(pngBuf.subarray(0, 8).toString("hex"), "89504e470d0a1a0a", "Expected valid PNG signature");
    let width = 0;
    let height = 0;
    let colorType = 0;
    const idatChunks = [];
    let offset = 8;
    while (offset < pngBuf.length) {
        const length = pngBuf.readUInt32BE(offset);
        const type = pngBuf.subarray(offset + 4, offset + 8).toString("ascii");
        const data = pngBuf.subarray(offset + 8, offset + 8 + length);
        if (type === "IHDR") {
            width = data.readUInt32BE(0);
            height = data.readUInt32BE(4);
            colorType = data[9];
        } else if (type === "IDAT") {
            idatChunks.push(data);
        } else if (type === "IEND") {
            break;
        }
        offset += 12 + length;
    }
    const bpp = colorType === 6 ? 4 : colorType === 2 ? 3 : 0;
    assert.ok(bpp === 3 || bpp === 4, `Unsupported PNG colorType=${colorType}`);
    const raw = inflateSync(Buffer.concat(idatChunks));
    const stride = width * bpp;
    const pixels = Buffer.alloc(height * stride);
    for (let y = 0; y < height; y++) {
        const filter = raw[y * (stride + 1)];
        const rowStart = y * (stride + 1) + 1;
        const outStart = y * stride;
        for (let x = 0; x < stride; x++) {
            const val = raw[rowStart + x];
            const a = x >= bpp ? pixels[outStart + x - bpp] : 0;
            const b = y > 0 ? pixels[outStart - stride + x] : 0;
            const c = y > 0 && x >= bpp ? pixels[outStart - stride + x - bpp] : 0;
            let recon;
            if (filter === 0) recon = val;
            else if (filter === 1) recon = (val + a) & 0xff;
            else if (filter === 2) recon = (val + b) & 0xff;
            else if (filter === 3) recon = (val + ((a + b) >> 1)) & 0xff;
            else {
                const p = a + b - c;
                const pa = Math.abs(p - a);
                const pb = Math.abs(p - b);
                const pc = Math.abs(p - c);
                recon = (val + (pa <= pb && pa <= pc ? a : pb <= pc ? b : c)) & 0xff;
            }
            pixels[outStart + x] = recon;
        }
    }
    return { width, height, bpp, pixels };
}

function analyzeCompositorPixels(pngBuf) {
    const { width, height, bpp, pixels } = decodePngPixels(pngBuf);
    let total = 0;
    let pureWhite = 0;
    let nonWhite = 0;
    const distinctColors = new Set();
    for (let y = 0; y < height; y++) {
        for (let x = 0; x < width; x++) {
            const idx = (y * width + x) * bpp;
            const r = pixels[idx];
            const g = pixels[idx + 1];
            const b = pixels[idx + 2];
            total++;
            if (r >= 252 && g >= 252 && b >= 252) pureWhite++;
            else nonWhite++;
            if (distinctColors.size < 512) {
                distinctColors.add((r << 16) | (g << 8) | b);
            }
        }
    }
    return { width, height, total, pureWhite, nonWhite, whiteRatio: pureWhite / Math.max(1, total), distinctColors: distinctColors.size };
}

function comparePngPixels(bufA, bufB) {
    const a = decodePngPixels(bufA);
    const b = decodePngPixels(bufB);
    assert.equal(a.width, b.width);
    assert.equal(a.height, b.height);
    let differing = 0;
    const total = a.width * a.height;
    for (let i = 0; i < total; i++) {
        const ia = i * a.bpp;
        const ib = i * b.bpp;
        if (
            Math.abs(a.pixels[ia] - b.pixels[ib]) > 4 ||
            Math.abs(a.pixels[ia + 1] - b.pixels[ib + 1]) > 4 ||
            Math.abs(a.pixels[ia + 2] - b.pixels[ib + 2]) > 4
        ) {
            differing++;
        }
    }
    return { total, differing, diffRatio: differing / Math.max(1, total) };
}

test("Step D real optimized production bundle recovers WebGL2 compositor pixels in-place without resize and preserves intermediate frames during ResizeObserver drag", async (t) => {
    const defaultDistDir = fileURLToPath(new URL("./build/dist/wasmJs/productionExecutable", import.meta.url));
    const distDir = process.env.KODEX_WEB_DIST_DIR ? resolve(process.env.KODEX_WEB_DIST_DIR) : defaultDistDir;
    const manifestPath = join(distDir, "asset-manifest.json");
    if (!existsSync(manifestPath)) {
        if (process.env.KODEX_REQUIRE_PROD_DIST === "1") {
            assert.fail(`Expected production dist manifest at ${manifestPath}`);
        }
        t.skip(`Production distribution not built at ${distDir}; build :app-web:wasmJsBrowserDistribution first.`);
        return;
    }

    const site = await createRealDistSite(t, distDir);
    const pageErrors = [];
    site.page.on("pageerror", (err) => pageErrors.push(String(err)));
    await site.page.setViewportSize({ width: 960, height: 640 });
    await site.page.emulateMedia({ colorScheme: "dark" });
    await site.page.addInitScript(() => {
        Object.defineProperty(navigator, "serviceWorker", { get: () => undefined, configurable: true });
        globalThis.__capturedWebGl2 = null;
        const origGetContext = HTMLCanvasElement.prototype.getContext;
        HTMLCanvasElement.prototype.getContext = function (type, attrs) {
            const ctx = origGetContext.call(this, type, attrs);
            if (type === "webgl2" && ctx && !globalThis.__capturedWebGl2) {
                globalThis.__capturedWebGl2 = ctx;
            }
            return ctx;
        };
    });
    await site.page.goto(site.url);
    await site.page.waitForFunction(
        () => globalThis.__kodexBootGuard?.state?.().appMounted === true && Boolean(globalThis.__capturedWebGl2),
        null,
        { timeout: 25_000 },
    );
    // Let initial Compose frame settle onto the compositor.
    await site.page.waitForTimeout(600);

    const clip = { x: 40, y: 40, width: 420, height: 280 };
    const baselinePng = await site.page.screenshot({ clip });
    const baselineStats = analyzeCompositorPixels(baselinePng);
    assert.ok(
        baselineStats.whiteRatio < 0.5 && baselineStats.nonWhite > 10_000,
        `Expected dark non-white baseline compositor frame, got ${JSON.stringify(baselineStats)}`,
    );

    // 1. Continuous ResizeObserver-only container drag (intermediate compositor frames must stay non-white, no flash-to-white!).
    for (const width of [920, 880, 840, 880, 920, 960]) {
        await site.page.evaluate((w) => {
            const app = document.getElementById("kodex-app");
            app.style.width = `${w}px`;
        }, width);
        await site.page.waitForTimeout(80);
        const midPng = await site.page.screenshot({ clip });
        const midStats = analyzeCompositorPixels(midPng);
        assert.ok(
            midStats.whiteRatio < 0.5 && midStats.nonWhite > 10_000,
            `Intermediate ResizeObserver frame at width=${width} flashed white: ${JSON.stringify(midStats)}`,
        );
    }

    // 2. Real WEBGL_lose_context -> restoreContext WITHOUT any input or resize: compositor pixels must recover to baseline!
    const hadExtension = await site.page.evaluate(() => {
        const gl = globalThis.__capturedWebGl2;
        const ext = gl?.getExtension("WEBGL_lose_context");
        if (!ext) return false;
        globalThis.__loseExt = ext;
        ext.loseContext();
        return true;
    });
    assert.equal(hadExtension, true, "SwiftShader Chromium must expose WEBGL_lose_context.");
    await site.page.waitForFunction(() => globalThis.__capturedWebGl2.isContextLost() === true, null, { timeout: 5_000 });
    await site.page.evaluate(() => { globalThis.__loseExt.restoreContext(); });
    await site.page.waitForFunction(() => globalThis.__capturedWebGl2.isContextLost() === false, null, { timeout: 5_000 });
    await site.page.waitForTimeout(500);

    const recoveredPng = await site.page.screenshot({ clip });
    const recoveredStats = analyzeCompositorPixels(recoveredPng);
    assert.ok(
        recoveredStats.whiteRatio < 0.5 && recoveredStats.nonWhite > 10_000,
        `Recovered compositor frame remained white after same-size restore: ${JSON.stringify(recoveredStats)}`,
    );
    const diff = comparePngPixels(baselinePng, recoveredPng);
    assert.ok(
        diff.diffRatio < 0.05,
        `Recovered compositor pixels diverged from baseline (diffRatio=${diff.diffRatio.toFixed(4)}, ${diff.differing}/${diff.total})`,
    );
    assert.equal(
        await site.page.evaluate(() => document.getElementById("kodex-renderer-recovery").hidden),
        true,
        "Recovery card must remain hidden after successful in-place WebGL recovery.",
    );

    // 3. Unrecovered context loss -> 5s watchdog -> opaque DOM recovery card projects over #kodex-app without page errors.
    await site.page.evaluate(() => { globalThis.__loseExt.loseContext(); });
    await site.page.locator("#kodex-renderer-recovery").waitFor({ state: "visible", timeout: 10_000 });
    assert.equal(await site.page.evaluate(() => document.getElementById("kodex-app").hasAttribute("inert")), true);
    assert.deepEqual(pageErrors, [], `Unexpected page errors during WebGL recovery lifecycle: ${pageErrors}`);
});
