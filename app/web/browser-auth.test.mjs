// Standalone integration test. Run with `node --test app/web/browser-auth.test.mjs`.
// Requires playwright-core (can be supplied via NODE_PATH) and Chromium (CHROME_BIN).
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFile } from "node:fs/promises";
import { createServer } from "node:http";
import { createRequire } from "node:module";
import { after, before, test } from "node:test";

const { chromium } = createRequire(import.meta.url)("playwright-core");
const prefix = "/gateway/kodex/";
const assets = new URL("./src/wasmJsMain/resources/", import.meta.url);
const challenge = Buffer.alloc(32, 255).toString("base64url");
const password = "fixture password only";
const protocol = "0.14.2";
const engineBody = "globalThis.engineExecuted = true;";
const engineHash = createHash("sha256").update(engineBody).digest("hex");
const engineAsset = {
    role: "mermaid-engine", path: "kodex-mermaid.js", url: `kodex-mermaid.js?h=${engineHash}`,
    bytes: Buffer.byteLength(engineBody), sha256: engineHash, mime: "text/javascript", policy: "immutable-sw-startup",
};
const releaseA = "a".repeat(64);
const releaseB = "b".repeat(64);
let browser;

before(async () => {
    browser = await chromium.launch({ executablePath: process.env.CHROME_BIN ?? "/usr/bin/google-chrome" });
});
after(async () => browser?.close());

function buildProductionManifest(release = releaseA, proto = protocol) {
    return JSON.stringify({
        release,
        model: {
            schema: 1,
            rendererVersion: "1",
            protocol: proto,
            templateHash: "c".repeat(64),
            workerHash: "d".repeat(64),
            assets: [
                {
                    role: "app-script",
                    path: "kodex-web.js",
                    url: `kodex-web.js?h=${"1".repeat(64)}`,
                    sha256: "1".repeat(64),
                    bytes: 128,
                    mime: "text/javascript",
                    policy: "immutable-sw-startup",
                },
            ],
        },
    });
}

const defaultAppScript = `
globalThis.kodexBrowserAuth.registerAppMount(() => {
    globalThis.testAppMounts = (globalThis.testAppMounts ?? 0) + 1;
    globalThis.testFirstTake = globalThis.kodexBrowserAuth.takeHandoffSession();
    globalThis.testSecondTake = globalThis.kodexBrowserAuth.takeHandoffSession();
});
`;

async function fixture(t, {
    setup = false,
    passkeys = false,
    appScript = defaultAppScript,
    embeddedManifest = null,
    sessionReleaseHeader = null,
    manifestResponse = null,
    gateScriptStatus = 200,
    sessionOverride = null,
} = {}) {
    const calls = [];
    const manifestRequests = [];
    const engineRequests = [];
    let origin;
    let revoked = false;
    let allowCookie = true;
    let appRequests = 0;
    let error;
    let currentReleaseHeader = sessionReleaseHeader;
    let currentManifestResponse = manifestResponse;
    let currentGateScriptStatus = gateScriptStatus;
    let currentSessionOverride = sessionOverride;

    const server = createServer(async (request, response) => {
        const url = new URL(request.url, "http://localhost");
        const path = url.pathname.slice(prefix.length);
        const signedIn = !revoked && request.headers.cookie?.includes("stub_session=1") === true;
        const json = (status, body, extraHeaders = {}) => {
            response.writeHead(status, { "Content-Type": "application/json", ...extraHeaders }).end(JSON.stringify(body));
        };
        const authenticated = () => {
            if (allowCookie) {
                revoked = false;
                response.setHeader("Set-Cookie", `stub_session=1; Path=${prefix}; HttpOnly; SameSite=Strict`);
            }
            json(200, { authenticated: true });
        };
        try {
            if (!url.pathname.startsWith(prefix)) return response.writeHead(404).end();
            if (path === "kodex-mermaid.dev.json" || path === engineAsset.path) {
                engineRequests.push({ path, query: url.search, cookie: request.headers.cookie });
                if (path.endsWith(".json")) return json(200, { sha256: engineHash, bytes: engineAsset.bytes });
                return response.writeHead(200, { "Content-Type": "text/javascript" }).end(engineBody);
            }
            if (path === "kodex-web.js") {
                appRequests++;
                // Replace only the app bundle. The packaged HTML, CSS and auth module are real.
                return response.writeHead(200, { "Content-Type": "text/javascript" }).end(appScript);
            }
            if (path === "asset-manifest.json") {
                manifestRequests.push(url.search);
                if (!currentManifestResponse) return response.writeHead(404).end();
                return json(currentManifestResponse.status ?? 200, currentManifestResponse.body);
            }
            if (path === "browser-auth.js" && currentGateScriptStatus !== 200) {
                return response.writeHead(currentGateScriptStatus, { "Content-Type": "text/plain" }).end("missing gate script");
            }
            if (path === "" || path === "browser-auth.js" || path === "browser-auth.css") {
                const [file, type] = path === "" ? ["index.html", "text/html"]
                    : [path, path.endsWith(".css") ? "text/css" : "text/javascript"];
                let content = await readFile(new URL(file, assets), "utf8");
                if (file === "index.html" && embeddedManifest) {
                    content = content.replace('data-asset-mode="development"', 'data-asset-mode="production"');
                    content = content.replace(
                        '<script id="kodex-shell-manifest" type="application/json">{}</script>',
                        `<script id="kodex-shell-manifest" type="application/json">${embeddedManifest}</script>`,
                    );
                }
                return response.writeHead(200, { "Content-Type": type }).end(content);
            }
            if (path === "auth/device") {
                assert.equal(signedIn, true);
                assert.deepEqual([...url.searchParams], [["user_code", "2345-6789"]]);
                return response.writeHead(200, { "Content-Type": "text/html" }).end("<h1>Review device request</h1>");
            }
            if (path === "api/v1/auth/session") {
                calls.push(["session"]);
                if (currentSessionOverride) {
                    const custom = currentSessionOverride({ signedIn, calls });
                    if (custom) return json(custom.status, custom.body, custom.headers);
                }
                const headers = currentReleaseHeader != null ? { "X-Kodex-Web-Release": currentReleaseHeader } : {};
                return json(200, {
                    authenticated: signedIn,
                    setup_required: setup,
                    passkey_available: passkeys,
                    business_protocol: signedIn ? protocol : undefined,
                    token_label: signedIn ? "Browser session" : null,
                }, headers);
            }
            if (!path.startsWith("api/v1/auth/") || request.method !== "POST") return response.writeHead(404).end();

            assert.equal(request.headers.origin, origin);
            assert.equal(request.headers.referer, `${origin}/`);
            assert.equal(url.search, "");
            let raw = "";
            for await (const chunk of request) raw += chunk;
            const body = JSON.parse(raw);
            const route = path.slice("api/v1/auth/".length);
            calls.push([route, body]);
            switch (route) {
                case "setup":
                    assert.deepEqual(body, { bootstrap_code: "bootstrap fixture", username: "operator", password });
                    setup = false;
                    return json(201, { authenticated: false });
                case "login/password":
                    return body.username === "operator" && body.password === password ? authenticated()
                        : json(401, { error: "Invalid credentials", token: "redacted-response-marker" });
                case "login":
                    assert.deepEqual(body, { token: "token fixture" });
                    return authenticated();
                case "logout":
                    assert.equal(signedIn, true);
                    revoked = true;
                    return response.writeHead(204, { "Set-Cookie": `stub_session=; Max-Age=0; Path=${prefix}` }).end();
                case "passkey/register/options":
                    assert.equal(signedIn, true);
                    assert.deepEqual(body, { label: "Test passkey" });
                    return json(200, {
                        challenge, rp: { id: "localhost", name: "Kodex stub" },
                        user: { id: "____", name: "operator", displayName: "Operator" },
                        pubKeyCredParams: [{ type: "public-key", alg: -7 }], excludeCredentials: [],
                        attestation: "none", authenticatorSelection: { residentKey: "required", userVerification: "required" },
                    });
                case "passkey/login/options":
                    return json(200, { challenge, rpId: "localhost", userVerification: "required" });
                case "passkey/register/verify":
                case "passkey/login/verify": {
                    assert.equal(body.challenge, challenge);
                    const credential = body.credential;
                    assert.match(credential.rawId, /^[\w-]+$/);
                    assert.equal(credential.id, credential.rawId);
                    assert.equal(credential.type, "public-key");
                    assert.equal(typeof credential.clientExtensionResults, "object");
                    const clientData = JSON.parse(Buffer.from(credential.response.clientDataJSON, "base64url"));
                    assert.equal(clientData.challenge, challenge);
                    assert.equal(clientData.origin, origin);
                    if (route.includes("register")) {
                        assert.equal(signedIn, true);
                        assert.equal(clientData.type, "webauthn.create");
                        assert.match(credential.response.attestationObject, /^[\w-]+$/);
                        passkeys = true;
                        return json(201, { neverReturnThisToSettings: credential.id });
                    }
                    assert.equal(clientData.type, "webauthn.get");
                    assert.match(credential.response.authenticatorData, /^[\w-]+$/);
                    assert.match(credential.response.signature, /^[\w-]+$/);
                    assert.equal(credential.response.userHandle, "____");
                    return authenticated();
                }
                default:
                    return response.writeHead(404).end();
            }
        } catch (failure) {
            error = failure;
            response.writeHead(500).end();
        }
    });
    await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
    origin = `http://localhost:${server.address().port}`;
    const context = await browser.newContext();
    const page = await context.newPage();
    page.setDefaultTimeout(5000);
    t.after(async () => {
        await context.close();
        await new Promise((resolve) => server.close(resolve));
        if (error) throw error;
    });
    return {
        page, context, url: `${origin}${prefix}`, calls, manifestRequests, engineRequests,
        get appRequests() { return appRequests; },
        revoke: () => { revoked = true; },
        withholdCookie: () => { allowCookie = false; },
        setReleaseHeader: (value) => { currentReleaseHeader = value; },
        setManifestResponse: (value) => { currentManifestResponse = value; },
        setGateScriptStatus: (value) => { currentGateScriptStatus = value; },
        setSessionOverride: (fn) => { currentSessionOverride = fn; },
    };
}

async function fillPassword(page, text = password) {
    await page.locator("#password-login input[name=username]").fill("operator");
    await page.locator("#password-login input[name=password]").fill(text);
    await page.getByRole("button", { name: "Sign in", exact: true }).click();
}

test("password gate and repeat sign-in keep URLs clean, consume handoff once, and never reload Compose", async (t) => {
    const site = await fixture(t);
    const { page } = site;
    const entry = `${site.url}?redirect=https://not-kodex.invalid/&device=bad`;
    await page.goto(entry);
    await page.locator("#password-login").waitFor();
    assert.deepEqual(site.calls, [["session"]]);
    assert.equal(site.appRequests, 0);
    assert.equal(await page.locator("#kodex-boot-fallback").isVisible(), false);
    assert.equal(await page.locator("input[name=username]:visible").getAttribute("autocomplete"), "username webauthn");
    assert.equal(await page.locator("input[name=password]:visible").getAttribute("autocomplete"), "current-password");
    assert.equal(await page.locator("#token-fallback").evaluate((el) => el.open), false);

    await fillPassword(page, "wrong");
    const alert = page.locator("#auth-message[role=alert]");
    await alert.waitFor();
    const alertText = await alert.textContent();
    assert.match(alertText, /The username or password is incorrect\./);
    assert.match(alertText, /HTTP 401/);
    assert.match(alertText, /Invalid credentials/);
    assert.equal(alertText.includes("redacted-response-marker"), false);
    assert.equal(alertText.includes("wrong"), false);

    await fillPassword(page);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    assert.equal(await page.evaluate(() => globalThis.testFirstTake?.authenticated), true);
    assert.equal(await page.evaluate(() => globalThis.testFirstTake?.protocol), protocol);
    assert.equal(await page.evaluate(() => globalThis.testSecondTake), null);
    assert.equal(await page.locator("#kodex-gate form").count(), 0);
    assert.equal(page.url(), entry);
    assert.equal(await page.evaluate(() => kodexBrowserAuth.baseUrl), site.url.slice(0, -1));

    // Simulate Kotlin requesting the DOM gate once its RPC/session lifetime has closed.
    await page.evaluate(() => kodexBrowserAuth.signOut());
    await page.evaluate(() => {
        globalThis.resumes = 0;
        const pending = kodexBrowserAuth.waitForSignIn();
        if (kodexBrowserAuth.waitForSignIn() !== pending) throw new Error("Duplicated re-entry");
        void pending.then(() => globalThis.resumes++);
    });
    await page.locator("#password-login").waitFor();
    assert.equal(await page.locator("#kodex-app").isVisible(), false);
    assert.equal(await page.evaluate(() => typeof kodexRegisterPasskey), "undefined");
    await page.locator("#token-fallback summary").click();
    await page.locator("#token-login input").fill("  token fixture  ");
    await page.getByRole("button", { name: "Sign in with device token" }).click();
    await page.waitForFunction(() => globalThis.resumes === 1);
    assert.equal(site.appRequests, 1);
    assert.equal(page.url(), entry);
});

test("bootstrap setup signs in and hands off only to the prefixed device route", async (t) => {
    const site = await fixture(t, { setup: true });
    const { page } = site;
    await page.goto(`${site.url}?device=2345-6789&redirect=https://not-kodex.invalid/`);
    await page.locator("#admin-setup").waitFor();
    assert.equal(await page.locator("input[autocomplete=new-password]").isVisible(), true);
    await page.locator("#admin-setup input[name=bootstrap_code]").fill("bootstrap fixture");
    await page.locator("#admin-setup input[name=username]").fill("operator");
    await page.locator("#admin-setup input[name=password]").fill(password);
    await page.getByRole("button", { name: "Set up administrator" }).click();
    await page.getByRole("heading", { name: "Review device request" }).waitFor();
    assert.equal(page.url(), `${site.url}auth/device?user_code=2345-6789`);
    assert.deepEqual(site.calls.map(([route]) => route), ["session", "setup", "login/password", "session"]);
    assert.equal(site.appRequests, 0);
});

test("duplicate device parameters never hand off to auth/device and keep zero app requests before sign-in", async (t) => {
    const site = await fixture(t);
    const { page } = site;
    const duplicateEntry = `${site.url}?device=2345-6789&device=9876-5432`;
    await page.goto(duplicateEntry);
    await page.locator("#password-login").waitFor();
    assert.equal(site.appRequests, 0);
    await fillPassword(page);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    assert.equal(page.url(), duplicateEntry);
});

test("unconfirmed session cookie never starts the app or follows a device handoff", async (t) => {
    const site = await fixture(t);
    const { page } = site;
    site.withholdCookie();
    await page.goto(`${site.url}?device=2345-6789`);
    await fillPassword(page);
    await page.getByText(/Make sure cookies are enabled/).waitFor();
    assert.equal(page.url(), `${site.url}?device=2345-6789`);
    assert.equal(site.appRequests, 0);
});

test("conditional mediation is canceled by explicit passkey login; real WebAuthn verifies JSON framing", async (t) => {
    const site = await fixture(t);
    const { page, context } = site;
    const cdp = await context.newCDPSession(page);
    await cdp.send("WebAuthn.enable");
    await cdp.send("WebAuthn.addVirtualAuthenticator", {
        options: {
            protocol: "ctap2", transport: "internal", hasResidentKey: true, hasUserVerification: true,
            isUserVerified: true, automaticPresenceSimulation: true,
        },
    });
    // Mock only the browser-owned autofill chooser; create and manually get a real CTAP2 credential.
    // Exercise the binary/JSON fallbacks used when the browser lacks the modern convenience methods.
    await page.addInitScript(() => {
        Object.defineProperties(PublicKeyCredential, {
            isConditionalMediationAvailable: { value: async () => true },
            parseCreationOptionsFromJSON: { value: undefined },
            parseRequestOptionsFromJSON: { value: undefined },
        });
        Object.defineProperty(PublicKeyCredential.prototype, "toJSON", { value: undefined });
        const original = navigator.credentials.get.bind(navigator.credentials);
        navigator.credentials.get = (options) => {
            if (options.mediation !== "conditional") return original(options);
            globalThis.conditionalStarted = true;
            return new Promise((_, reject) => options.signal.addEventListener("abort", () => {
                globalThis.conditionalAborted = true;
                reject(new DOMException("Aborted", "AbortError"));
            }, { once: true }));
        };
    });
    await page.goto(site.url);
    await fillPassword(page);
    await page.waitForFunction(() => typeof kodexRegisterPasskey === "function");
    assert.equal(await page.evaluate(() => kodexRegisterPasskey("Test passkey")), undefined);
    site.revoke();
    await page.evaluate(() => { void kodexBrowserAuth.waitForSignIn(); });
    await page.waitForFunction(() => globalThis.conditionalStarted === true);
    await page.getByRole("button", { name: "Sign in with a passkey" }).click();
    await page.waitForFunction(() => document.querySelector("#kodex-gate").hidden);
    assert.equal(await page.evaluate(() => globalThis.conditionalAborted), true);
    assert.equal(site.calls.filter(([route]) => route === "passkey/login/verify").length, 1);
    assert.equal(site.appRequests, 1);
});

test("async app-web and awaitSkiko startup rejections surface recovery gate with diagnostics instead of blank screen", async (t) => {
    {
        const site = await fixture(t, {
            appScript: "globalThis['app-web'] = Promise.reject(new TypeError('Failed Wasm compile'));",
        });
        const { page } = site;
        await page.goto(site.url);
        await fillPassword(page);
        const alert = page.locator("#auth-message[role=alert]");
        await alert.waitFor();
        const text = await alert.textContent();
        assert.match(text, /Could not start Kodex Web\./);
        assert.match(text, /TypeError: Failed Wasm compile/);
        await page.getByRole("button", { name: "Reload page" }).waitFor();
        assert.equal(await page.locator("#kodex-app").isVisible(), false);
    }

    {
        const site = await fixture(t, {
            appScript: [
                "globalThis.kodexBrowserAuth.markAppAwaitingReady();",
                "Promise.reject(new WebAssembly.CompileError('Skiko Wasm failed')).catch((err) => globalThis.kodexBrowserAuth.reportModuleFailure(err));",
            ].join("\n"),
        });
        const { page } = site;
        await page.goto(site.url);
        await fillPassword(page);
        const alert = page.locator("#auth-message[role=alert]");
        await alert.waitFor();
        const text = await alert.textContent();
        assert.match(text, /Could not start Kodex Web\./);
        assert.match(text, /CompileError: Skiko Wasm failed/);
        await page.getByRole("button", { name: "Reload page" }).waitFor();
        assert.equal(await page.locator("#kodex-app").isVisible(), false);
    }
});

test("inline boot guard recovers once on missing gate script and stops with visible fallback on repeated failure", async (t) => {
    const site = await fixture(t, { gateScriptStatus: 404 });
    const { page } = site;
    await page.goto(site.url);
    await page.waitForFunction(() => new URL(location.href).searchParams.get("kodex-recover") === "1");
    const fallbackMessage = page.locator("#boot-fallback-message[role=alert]");
    await fallbackMessage.waitFor();
    assert.match(await fallbackMessage.textContent(), /Could not load Kodex Web/);
    assert.equal(await page.locator("#boot-fallback-reload").isVisible(), true);
    // Confirm the page does not enter a reload loop once kodex-recover=1 is present.
    assert.equal(page.url(), `${site.url}?kodex-recover=1`);
});

test("Mermaid development reads generated metadata; missing or tampered production metadata never downgrades to development", async (t) => {
    const dev = await fixture(t);
    await dev.page.goto(dev.url);
    await dev.page.locator("#password-login").waitFor();
    assert.deepEqual(dev.engineRequests, []);
    const bytes = await dev.page.evaluate(async () => (await kodexBrowserAuth.loadMermaidEngine()).byteLength);
    assert.equal(bytes, engineAsset.bytes);
    assert.deepEqual(dev.engineRequests.map((r) => r.path), ["kodex-mermaid.dev.json", engineAsset.path]);
    const invalid = JSON.parse(buildProductionManifest());
    invalid.model.assets.push(engineAsset);
    for (const embeddedManifest of ["{}", JSON.stringify(invalid)]) {
        const prod = await fixture(t, { embeddedManifest, sessionReleaseHeader: releaseA });
        await prod.page.goto(prod.url);
        await prod.page.waitForFunction(() => !!globalThis.kodexBrowserAuth);
        assert.equal(await prod.page.evaluate(() => kodexBrowserAuth.loadMermaidEngine().catch((e) => e.code)), "ASSET_UNAVAILABLE");
        assert.deepEqual(prod.engineRequests, []);
    }
});

test("Mermaid cache failure and reloadDirect use verified single-flight reads without invalidating the handoff", async (t) => {
    const { model } = JSON.parse(buildProductionManifest());
    model.assets.push(engineAsset);
    const release = createHash("sha256").update(JSON.stringify(model)).digest("hex");
    const site = await fixture(t, {
        embeddedManifest: JSON.stringify({ release, model }), sessionReleaseHeader: release,
        appScript: "kodexBrowserAuth.registerAppMount(() => { globalThis.testMounted = true; });",
    });
    const { page } = site;
    await page.addInitScript(() => {
        Object.defineProperty(navigator, "serviceWorker", { value: undefined });
    });
    await page.goto(site.url);
    await fillPassword(page);
    await page.waitForFunction(() => globalThis.testMounted);
    const result = await page.evaluate(async () => {
        const api = kodexBrowserAuth;
        const { url } = api.resolveAssetMeta("kodex-mermaid.js");
        const reads = [];
        const original = globalThis.fetch;
        globalThis.fetch = (input, options) => {
            if (input === url) reads.push([options.cache, options.mode, options.credentials, options.redirect]);
            return original(input, options);
        };
        caches.match = async () => { throw new Error("Cache unavailable"); };
        const pair = await Promise.all([api.loadMermaidEngine(), api.loadMermaidEngine()]);
        caches.match = async () => new Response("corrupt");
        const recovered = await api.loadMermaidEngine();
        const handoff = api.takeHandoffSession();
        globalThis.fetch = async () => new Response("bad reload");
        const code = await api.loadMermaidEngine().catch((e) => e.code);
        return {
            lengths: [...pair, recovered].map((b) => b.byteLength),
            reads, handoff: !!handoff, again: !!api.takeHandoffSession(), code, executed: !!globalThis.engineExecuted,
        };
    });
    assert.deepEqual(result, {
        lengths: Array(3).fill(engineAsset.bytes),
        reads: ["default", "reload"].map((cache) => [cache, "same-origin", "omit", "error"]),
        handoff: true, again: false, code: "INTEGRITY", executed: false,
    });
    assert.deepEqual(site.engineRequests, Array(2).fill({ path: engineAsset.path, query: `?h=${engineHash}`, cookie: undefined }));
});

test("production release verification uses X-Kodex-Web-Release with zero extra RTT and falls back to fresh asset-manifest.json when header is missing", async (t) => {
    // 1. Matching header -> zero asset-manifest.json fetch.
    {
        const site = await fixture(t, {
            embeddedManifest: buildProductionManifest(releaseA),
            sessionReleaseHeader: releaseA,
        });
        const { page } = site;
        await page.goto(site.url);
        await fillPassword(page);
        await page.waitForFunction(() => globalThis.testAppMounts === 1);
        assert.equal(site.manifestRequests.length, 0);
    }

    // 2. Missing header + matching fresh manifest -> hands off cleanly.
    {
        const site = await fixture(t, {
            embeddedManifest: buildProductionManifest(releaseA),
            sessionReleaseHeader: null,
            manifestResponse: { status: 200, body: { release: releaseA } },
        });
        const { page } = site;
        await page.goto(site.url);
        await fillPassword(page);
        await page.waitForFunction(() => globalThis.testAppMounts === 1);
        assert.equal(site.manifestRequests.length >= 1, true);
    }

    // 3. Mismatched release -> redirects once to ?kodex-recover=1, then stops with Reload gate if still mismatched.
    {
        const site = await fixture(t, {
            embeddedManifest: buildProductionManifest(releaseA),
            sessionReleaseHeader: releaseB,
        });
        const { page } = site;
        await page.goto(site.url);
        await page.waitForFunction(() => new URL(location.href).searchParams.get("kodex-recover") === "1");
        const alert = page.locator("#auth-message[role=alert]");
        await alert.waitFor();
        assert.match(await alert.textContent(), /newer Kodex Web release/i);
        await page.getByRole("button", { name: "Reload page" }).waitFor();
        assert.equal(site.appRequests, 0);
    }
});

test("recovery URL stays anonymous without preloading and strips kodex-recover only after sign-in succeeds", async (t) => {
    const site = await fixture(t, {
        embeddedManifest: buildProductionManifest(releaseA),
        sessionReleaseHeader: releaseA,
    });
    const { page } = site;
    await page.goto(`${site.url}?kodex-recover=1`);
    await page.locator("#password-login").waitFor();
    assert.equal(site.appRequests, 0);
    assert.equal(new URL(page.url()).searchParams.get("kodex-recover"), "1");

    await fillPassword(page);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
    assert.equal(new URL(page.url()).searchParams.has("kodex-recover"), false);
});

test("active workspace BFCache restore survives transient 503 via online recovery without expiring the workspace", async (t) => {
    const site = await fixture(t);
    const { page } = site;
    await page.goto(site.url);
    await fillPassword(page);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);

    await page.evaluate(() => {
        globalThis.bfExpired = 0;
        globalThis.bfResumed = [];
        globalThis.kodexBrowserAuth.setWorkspaceLifecycle(true, {
            onBfCacheExpire: () => { globalThis.bfExpired++; },
            onBfCacheResume: (state) => { globalThis.bfResumed.push(state); },
        });
    });

    site.setSessionOverride(() => ({ status: 503, body: { error: "Temporary outage during BFCache restore" } }));
    await page.evaluate(() => {
        window.dispatchEvent(new PageTransitionEvent("pagehide", { persisted: true }));
        window.dispatchEvent(new PageTransitionEvent("pageshow", { persisted: true }));
    });
    const veilAlert = page.locator("#bfcache-veil-message[role=alert]");
    await veilAlert.waitFor();
    assert.match(await veilAlert.textContent(), /HTTP 503[\s\S]*Temporary outage during BFCache restore/);
    assert.equal(await page.evaluate(() => globalThis.bfExpired), 0);

    site.setSessionOverride(null);
    await page.evaluate(() => window.dispatchEvent(new Event("online")));
    await page.waitForFunction(() => document.getElementById("kodex-bfcache-veil").hidden === true);
    assert.equal(await page.evaluate(() => globalThis.bfExpired), 0);
    assert.deepEqual(await page.evaluate(() => globalThis.bfResumed), ["ok"]);
});

test("renderer recovery card provides opaque fixed full-viewport coverage in light/dark schemes, restores inert, focuses heading, and scrolls on narrow viewports", async (t) => {
    const recoveryAppScript = `
globalThis.kodexBrowserAuth.registerAppMount(() => {
    const app = document.getElementById("kodex-app");
    const host = document.createElement("div");
    const shadow = host.attachShadow({ mode: "open" });
    const canvas = document.createElement("canvas");
    canvas.width = 200;
    canvas.height = 120;
    shadow.appendChild(canvas);
    app.appendChild(host);
    globalThis.__testCanvas = canvas;
    globalThis.__flushMode = "unconfirmed";
    globalThis.kodexBrowserAuth.setWorkspaceLifecycle(true, {
        onBfCacheExpire: () => {},
        flushPersistence: async (forceVerify) => {
            if (forceVerify && globalThis.__flushMode === "confirm-on-retry") {
                return { confirmed: true, reason: "confirmed" };
            }
            return { confirmed: false, reason: "in-memory" };
        },
    });
});
`;
    const site = await fixture(t, { appScript: recoveryAppScript });
    for (const colorScheme of ["light", "dark"]) {
        const context = await browser.newContext({
            colorScheme,
            viewport: { width: 320, height: 240 },
        });
        const page = await context.newPage();
        try {
            await page.goto(site.url);
            await fillPassword(page);
            await page.waitForFunction(() => Boolean(globalThis.__testCanvas));

            await page.evaluate(() => {
                globalThis.__testCanvas.dispatchEvent(new CustomEvent("compose-web-renderer-failed", {
                    bubbles: true,
                    composed: true,
                    detail: { generation: 1, reason: "context-timeout" },
                }));
            });

            const card = page.locator("#kodex-renderer-recovery");
            await card.waitFor({ state: "visible" });

            const metrics = await page.evaluate(() => {
                const el = document.getElementById("kodex-renderer-recovery");
                const style = getComputedStyle(el);
                const appEl = document.getElementById("kodex-app");
                return {
                    position: style.position,
                    overflowY: style.overflowY,
                    bg: style.backgroundColor,
                    rect: el.getBoundingClientRect().toJSON(),
                    appInert: appEl.hasAttribute("inert"),
                    activeId: document.activeElement?.id ?? null,
                    statusRole: document.getElementById("renderer-recovery-status")?.getAttribute("role"),
                    statusText: document.getElementById("renderer-recovery-status")?.textContent,
                    retryVisible: !document.getElementById("renderer-recovery-retry-save").hidden,
                    reloadAnywayVisible: !document.getElementById("renderer-recovery-reload-anyway").hidden,
                };
            });

            assert.equal(metrics.position, "fixed");
            assert.equal(metrics.overflowY, "auto");
            assert.equal(metrics.rect.width, 320);
            assert.equal(metrics.rect.height, 240);
            assert.equal(metrics.appInert, true);
            assert.equal(metrics.activeId, "renderer-recovery-title");
            assert.equal(metrics.statusRole, "alert");
            assert.match(metrics.statusText, /Drafts may not be saved/);
            assert.equal(metrics.retryVisible, true);
            assert.equal(metrics.reloadAnywayVisible, true);
            // Verify exact opaque light vs dark surface color (alpha === 1, never transparent!).
            if (colorScheme === "light") {
                assert.equal(metrics.bg, "rgb(249, 249, 255)");
            } else {
                assert.equal(metrics.bg, "rgb(17, 19, 24)");
            }

            // Retry save succeeds -> switches to status role + Reload button without auto-reloading.
            await page.evaluate(() => { globalThis.__flushMode = "confirm-on-retry"; });
            await page.click("#renderer-recovery-retry-save");
            await page.waitForFunction(() =>
                document.getElementById("renderer-recovery-status")?.getAttribute("role") === "status" &&
                document.getElementById("renderer-recovery-reload")?.hidden === false,
            );
            assert.match(await page.textContent("#renderer-recovery-status"), /Drafts saved/);
        } finally {
            await context.close();
        }
    }
});
