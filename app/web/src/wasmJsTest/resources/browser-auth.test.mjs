// Run with node --test app/web/src/wasmJsTest/resources/browser-auth.test.mjs.
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { test } from "node:test";
import { createContext, runInContext } from "node:vm";

const entry = new URL("../../wasmJsMain/resources/browser-auth.js", import.meta.url);
const asset = "https://kodex.example/gateway/browser-auth.js";
const bindings = new URL(asset);
const source = (await readFile(entry, "utf8")).replace("import.meta.url", JSON.stringify(asset));

const sampleRelease = "a".repeat(64);
const nextRelease = "b".repeat(64);
const sampleProtocol = "0.14.2";

function sampleManifestJson(release = sampleRelease, protocol = sampleProtocol) {
    return JSON.stringify({
        release,
        model: {
            schema: 1,
            rendererVersion: "1",
            protocol,
            templateHash: "c".repeat(64),
            workerHash: "d".repeat(64),
            assets: [
                {
                    role: "app-wasm",
                    path: `${"1".repeat(64)}.wasm`,
                    url: `${"1".repeat(64)}.wasm`,
                    sha256: "1".repeat(64),
                    bytes: 1000,
                    mime: "application/wasm",
                    policy: "immutable-sw-startup",
                },
                {
                    role: "skiko-wasm",
                    path: `${"2".repeat(64)}.wasm`,
                    url: `${"2".repeat(64)}.wasm`,
                    sha256: "2".repeat(64),
                    bytes: 1000,
                    mime: "application/wasm",
                    policy: "immutable-sw-startup",
                },
                {
                    role: "startup-font-sc",
                    path: "composeResources/io.github.stream29.kodex.app.ui.browser.resources/font/noto_sans_sc.ttf",
                    url: `composeResources/io.github.stream29.kodex.app.ui.browser.resources/font/noto_sans_sc.ttf?h=${"3".repeat(64)}`,
                    sha256: "3".repeat(64),
                    bytes: 17772300,
                    mime: "font/ttf",
                    policy: "immutable-sw-startup",
                },
                {
                    role: "katex-font",
                    path: "composeResources/com.hrm.latex.fonts.katex.resources/font/katex_ams_regular.ttf",
                    url: `composeResources/com.hrm.latex.fonts.katex.resources/font/katex_ams_regular.ttf?h=${"4".repeat(64)}`,
                    sha256: "4".repeat(64),
                    bytes: 63632,
                    mime: "font/ttf",
                    policy: "immutable-sw-lazy",
                },
            ],
        },
    });
}

function fixture(fetch, getCredential, {
    href = bindings.href,
    manifestText = "{}",
    swMessages = [],
    recoverOnceResult = false,
} = {}) {
    const cards = [];
    const timers = new Map();
    const listeners = new Map();
    const guardEvents = [];
    const reloads = [];
    const replacedUrls = [];
    let nextTimer = 0;

    const element = (initialHidden = true, tagName = "DIV") => {
        const messages = [];
        const attributes = {};
        const handlers = new Map();
        const node = {
            tagName,
            hidden: initialHidden,
            disabled: false,
            inert: false,
            focusedCount: 0,
            dataset: { module: "./kodex-web.js" },
            append() {},
            replaceChildren() {},
            contains() { return false; },
            focus() { this.focusedCount++; },
            get textContent() { return messages.at(-1) ?? ""; },
            set textContent(text) { messages.push(text); },
            attributes,
            hasAttribute(name) { return Object.prototype.hasOwnProperty.call(attributes, name); },
            getAttribute(name) { return attributes[name] ?? null; },
            setAttribute(name, value) { attributes[name] = value; },
            removeAttribute(name) { delete attributes[name]; },
            addEventListener(type, fn) {
                const list = handlers.get(type) ?? [];
                list.push(fn);
                handlers.set(type, list);
            },
            removeEventListener(type, fn) {
                const list = handlers.get(type);
                if (!list) return;
                const idx = list.indexOf(fn);
                if (idx >= 0) list.splice(idx, 1);
            },
            dispatchEvent(event) {
                for (const fn of [...(handlers.get(event.type) ?? [])]) fn(event);
            },
            click() {
                if (this.disabled) return;
                this.onclick?.();
                for (const fn of [...(handlers.get("click") ?? [])]) fn();
            },
        };
        return node;
    };

    const shell = element(true);
    const app = element(true);
    const recoveryCard = element(true, "SECTION");
    const recoveryTitle = element(false, "H1");
    const recoveryDetail = element(false, "P");
    const recoveryStatus = element(false, "P");
    const recoveryReloadBtn = element(false, "BUTTON");
    const recoveryRetrySaveBtn = element(true, "BUTTON");
    const recoveryReloadAnywayBtn = element(true, "BUTTON");
    const veil = element(true);
    const veilMessage = element(false);
    const veilRetry = element(true);
    const updateBanner = element(true);
    const updateBannerMessage = element(false);
    const updateBannerReload = element(false);
    const manifestNode = { textContent: manifestText };
    const byId = new Map([
        ["kodex-gate", shell],
        ["kodex-app", app],
        ["kodex-renderer-recovery", recoveryCard],
        ["renderer-recovery-title", recoveryTitle],
        ["renderer-recovery-detail", recoveryDetail],
        ["renderer-recovery-status", recoveryStatus],
        ["renderer-recovery-reload", recoveryReloadBtn],
        ["renderer-recovery-retry-save", recoveryRetrySaveBtn],
        ["renderer-recovery-reload-anyway", recoveryReloadAnywayBtn],
        ["kodex-bfcache-veil", veil],
        ["bfcache-veil-message", veilMessage],
        ["bfcache-veil-retry", veilRetry],
        ["kodex-update-banner", updateBanner],
        ["update-banner-message", updateBannerMessage],
        ["update-banner-reload", updateBannerReload],
        ["kodex-shell-manifest", manifestNode],
    ]);

    const template = {
        content: {
            firstElementChild: {
                cloneNode: () => {
                    const nodes = new Map();
                    const card = {
                        querySelector(selector) {
                            const id = selector.slice(1);
                            if (!nodes.has(id)) nodes.set(id, element());
                            return nodes.get(id);
                        },
                        querySelectorAll: () => [],
                    };
                    cards.push(card);
                    return card;
                },
            },
        },
    };

    const bootGuard = {
        markGateReady: () => guardEvents.push(["gateReady"]),
        markGateVisible: () => guardEvents.push(["gateVisible"]),
        markAppMounted: () => guardEvents.push(["appMounted"]),
        markModuleFailure: (diagnostic) => guardEvents.push(["moduleFailure", diagnostic]),
        recoverOnce: (reason, diagnostic) => {
            guardEvents.push(["recoverOnce", reason, diagnostic]);
            return recoverOnceResult;
        },
    };

    const context = createContext({
        URL, TextDecoder, AbortSignal, AbortController, fetch, DOMException, atob, btoa,
        __kodexBootGuard: bootGuard,
        setTimeout: (callback, delay) => { const id = ++nextTimer; timers.set(id, { callback, delay }); return id; },
        clearTimeout: (id) => timers.delete(id),
        addEventListener: (event, handler) => listeners.set(event, handler),
        removeEventListener: (event, handler) => { if (listeners.get(event) === handler) listeners.delete(event); },
        document: {
            getElementById: (id) => byId.get(id) ?? null,
            querySelector: (selector) => selector === "#kodex-gate-template" ? template
                : selector === "#kodex-app" ? app
                : selector === "#kodex-gate" ? shell : null,
        },
        location: {
            href,
            reload: () => reloads.push(href),
            replace: (target) => replacedUrls.push(String(target)),
        },
        navigator: {
            credentials: { get: getCredential },
            serviceWorker: {
                controller: {
                    postMessage: (msg) => swMessages.push(msg),
                },
            },
        },
        PublicKeyCredential: { parseRequestOptionsFromJSON: (options) => options },
    });

    // Exercise the production functions with a controlled browser environment and no automatic startup.
    const browser = runInContext(source.replace("void probe(true);", `
        ({
            request: authRequest, getPasskey, probe, confirmedLogin, renderGate, submitWith, workspaceSession,
            currentView: () => view,
            activate: () => { browserAuthenticated = true; passkeyRegistrationAllowed = true; globalThis.kodexRegisterPasskey = registerPasskey; },
            setHandedOff: (value) => { handedOffToKotlin = Boolean(value); },
            auth: globalThis.kodexBrowserAuth,
            hasPasskeyHook: () => typeof globalThis.kodexRegisterPasskey === "function",
            signOut: globalThis.kodexBrowserAuth.signOut,
        });
    `), context);

    return {
        ...browser,
        timers,
        listeners,
        guardEvents,
        reloads,
        replacedUrls,
        swMessages,
        app,
        shell,
        recoveryCard,
        recoveryTitle,
        recoveryDetail,
        recoveryStatus,
        recoveryReloadBtn,
        recoveryRetrySaveBtn,
        recoveryReloadAnywayBtn,
        veil,
        veilMessage,
        veilRetry,
        updateBanner,
        updateBannerMessage,
        gate: () => cards.at(-1)?.querySelector("#auth-message"),
        gateRetry: () => cards.at(-1)?.querySelector("#auth-retry"),
    };
}

const json = (status, body, extraHeaders = {}) => Response.json(body, {
    status,
    headers: { "X-Request-Id": "req-0123", ...extraHeaders },
});

test("sign-in rejection preserves status, request ID, details and cause, not credentials", async () => {
    const password = 'fixture password with "quotes"';
    const token = "fixture-token-material";
    const cookie = "fixture-cookie-material";
    const { request } = fixture(async (url, options) => {
        assert.equal(url.pathname, "/gateway/api/v1/auth/login/password");
        assert.equal(JSON.parse(options.body).password, password);
        return json(403, {
            error: "Authentication rejected for this origin",
            details: { upstream: "No forwarded origin", token },
            cause: `policy denied ${password}; token=${token}\nCookie: kodex_session=${cookie}`,
            password,
        });
    });
    await assert.rejects(request("login/password", { password }, () => "Sign-in failed."), (failure) => {
        assert.equal(failure.httpStatus, 403);
        assert.match(failure.message, /HTTP 403; requestId: req-0123/);
        assert.match(failure.message, /Authentication rejected for this origin/);
        assert.match(failure.message, /No forwarded origin/);
        assert.match(failure.message, /policy denied/);
        assert.ok(![password, token, cookie].some((secret) => failure.message.includes(secret)));
        return true;
    });
});

test("session probe displays non-401 rejection instead of treating it as unauthenticated", async () => {
    const browser = fixture(async () => json(503, { error: "Session store unavailable", requestId: "body-request-id" }));
    await browser.probe(true);
    assert.match(browser.gate().textContent,
        /HTTP 503; requestId: req-0123[\s\S]*Session store unavailable[\s\S]*body-request-id/);
    assert.equal(browser.gate().attributes.role, "alert");
});

test("neutral gate status stays a status while a session probe error is announced as an alert", async () => {
    const neutral = fixture(async () => json(200, { authenticated: false }));
    await neutral.probe(true);
    assert.equal(neutral.gate().attributes.role, "status");

    const failure = fixture(async () => {
        throw new TypeError("Could not connect", { cause: new Error("connection reset by peer") });
    });
    await failure.probe(true);
    assert.equal(failure.gate().attributes.role, "alert");
    assert.match(failure.gate().textContent, /TypeError: Could not connect[\s\S]*Caused by: Error: connection reset by peer/);

    const login = fixture(async () => json(200, { authenticated: false }));
    login.renderGate({ authenticated: false }, "");
    const gate = login.currentView();
    await login.submitWith(gate, async () => { throw new Error("Password login was rejected."); });
    assert.equal(login.gate().attributes.role, "alert");
    assert.match(login.gate().textContent, /Password login was rejected\./);
});

test("workspace session distinguishes browser sign-in handoff, transient outages, 426, and invalid responses", async () => {
    const unauthenticated = fixture(async () => json(401, {
        error: "Session expired; Authorization: Bearer fixture-private-token",
    }));
    const unauthenticatedStatus = await unauthenticated.workspaceSession();
    assert.equal(unauthenticatedStatus.authenticated, false);
    assert.equal(unauthenticatedStatus.httpStatus, 401);
    assert.equal(unauthenticatedStatus.transientUnavailable, false);
    assert.equal(unauthenticatedStatus.protocolMismatch, false);
    assert.equal(unauthenticatedStatus.failure, null);

    const signedOut = fixture(async () => json(200, { authenticated: false }));
    const signedOutStatus = await signedOut.workspaceSession();
    assert.equal(signedOutStatus.authenticated, false);
    assert.equal(signedOutStatus.httpStatus, 200);
    assert.equal(signedOutStatus.transientUnavailable, false);
    assert.equal(signedOutStatus.failure, null);

    const transient = fixture(async () => json(503, {
        error: "Session service is temporarily unavailable; Authorization: Bearer fixture-private-token",
    }));
    const transientStatus = await transient.workspaceSession();
    assert.equal(transientStatus.authenticated, false);
    assert.equal(transientStatus.httpStatus, 503);
    assert.equal(transientStatus.transientUnavailable, true);
    assert.match(transientStatus.failure, /HTTP 503; requestId: req-0123[\s\S]*temporarily unavailable/);
    assert.ok(!transientStatus.failure.includes("fixture-private-token"));

    const upgradeRequired = fixture(async () => json(426, { error: "Upgrade required" }));
    upgradeRequired.activate();
    const upgradeStatus = await upgradeRequired.workspaceSession();
    assert.equal(upgradeStatus.authenticated, false);
    assert.equal(upgradeStatus.httpStatus, 426);
    assert.equal(upgradeStatus.protocolMismatch, true);
    assert.equal(upgradeStatus.transientUnavailable, false);
    assert.equal(upgradeRequired.hasPasskeyHook(), false);

    const invalidProtocol = fixture(async () => json(200, { authenticated: true }));
    const protocolStatus = await invalidProtocol.workspaceSession();
    assert.equal(protocolStatus.authenticated, false);
    assert.equal(protocolStatus.transientUnavailable, false);
    assert.match(protocolStatus.failure, /Invalid session response.*business_protocol/);

    const active = fixture(async () => json(200, {
        authenticated: true, business_protocol: "kodex-business-v1", token_label: "Browser session",
    }));
    const activeStatus = await active.workspaceSession();
    assert.deepEqual({ ...activeStatus }, {
        authenticated: true,
        protocol: "kodex-business-v1",
        tokenLabel: "Browser session",
        generation: active.auth.currentGeneration(),
        release: null,
        httpStatus: 200,
        transientUnavailable: false,
        releaseMismatch: false,
        protocolMismatch: false,
        failure: null,
    });
});

test("session gate retries a proxy outage on timer and online, then stops on authoritative status", async () => {
    for (const status of [401, 403, 426]) {
        let calls = 0;
        const browser = fixture(async () => ++calls <= 2
            ? new Response("gateway unavailable", { status: 503, headers: {
                "X-Request-Id": "proxy-request", "Content-Type": "text/plain",
            } })
            : json(status, { authenticated: false, error: "authoritative response" }));
        await browser.probe(true);
        assert.match(browser.gate().textContent, /HTTP 503; requestId: proxy-request[\s\S]*gateway unavailable/);
        const first = [...browser.timers.values()][0];
        assert.equal(first.delay, 1000);
        first.callback();
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(calls, 2);
        assert.equal([...browser.timers.values()][0].delay, 2000);
        browser.listeners.get("online")();
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(calls, 3);
        assert.equal(browser.timers.size, 0);
        assert.equal(browser.listeners.has("online"), false);
    }
});

test("auth parse errors retain status and position, not the raw response", async () => {
    const secret = "fixture-raw-body-token";
    const browser = fixture(async () => new Response(`{"token":"${secret}",`, { status: 502 }));
    await assert.rejects(browser.request("session", undefined, () => "Session failed."), (failure) => {
        assert.match(failure.message, /HTTP 502[\s\S]*SyntaxError/);
        assert.ok(!failure.message.includes(secret));
        return true;
    });
});

test("WebAuthn preserves browser error name and reason without its challenge", async () => {
    const challenge = "fixture-challenge-value";
    const browser = fixture(async () => json(200, { challenge }), async () => {
        throw new DOMException(`The operation timed out for ${challenge}`, "NotAllowedError");
    });
    await assert.rejects(browser.getPasskey(), (failure) => {
        assert.match(failure.message, /NotAllowedError: The operation timed out/);
        assert.ok(!failure.message.includes(challenge));
        return true;
    });
});

test("sign-out retains the network error chain without leaking an authorization code and supports retry after revocation", async () => {
    const browser = fixture(async () => {
        throw new TypeError("Fetch failed", { cause: new Error("connection reset https://example.test/callback?code=private-code") });
    });
    browser.activate();
    browser.auth.onSignOutStarted();
    assert.equal(browser.hasPasskeyHook(), false);
    // Starting sign-out revokes passkey registration immediately but still permits logout POST and retries.
    await assert.rejects(browser.signOut(), (failure) => {
        assert.match(failure.message, /Sign-out request failed[\s\S]*TypeError: Fetch failed[\s\S]*Caused by: Error: connection reset/);
        assert.ok(!failure.message.includes("private-code"));
        return true;
    });
});

test("production manifest resolves same-origin absolute URLs and single-use handoff clears synchronously", async () => {
    const requests = [];
    const browser = fixture(async (url) => {
        requests.push(url.pathname);
        return json(200, {
            authenticated: true,
            business_protocol: sampleProtocol,
            token_label: "Desktop Chrome",
        }, { "X-Kodex-Web-Release": sampleRelease });
    }, undefined, { manifestText: sampleManifestJson() });

    assert.equal(
        browser.auth.resolveAssetUrl("./composeResources/io.github.stream29.kodex.app.ui.browser.resources/font/noto_sans_sc.ttf"),
        `https://kodex.example/gateway/composeResources/io.github.stream29.kodex.app.ui.browser.resources/font/noto_sans_sc.ttf?h=${"3".repeat(64)}`,
    );
    assert.equal(
        browser.auth.resolveAssetUrl("/composeResources/com.hrm.latex.fonts.katex.resources/font/katex_ams_regular.ttf"),
        `https://kodex.example/gateway/composeResources/com.hrm.latex.fonts.katex.resources/font/katex_ams_regular.ttf?h=${"4".repeat(64)}`,
    );
    assert.equal(browser.auth.resolveAssetUrl("composeResources/unknown.ttf"), null);

    let mounts = 0;
    let firstTake;
    let secondTake;
    browser.auth.registerAppMount(() => {
        mounts++;
        firstTake = browser.auth.takeHandoffSession();
        secondTake = browser.auth.takeHandoffSession();
    });
    // Must not mount before authorization passes.
    assert.equal(mounts, 0);
    assert.equal(browser.hasPasskeyHook(), false);

    await browser.probe(true);
    assert.deepEqual(requests, ["/gateway/api/v1/auth/session"]);
    assert.equal(mounts, 1);
    assert.equal(browser.hasPasskeyHook(), true);
    assert.equal(firstTake.authenticated, true);
    assert.equal(firstTake.protocol, sampleProtocol);
    assert.equal(firstTake.tokenLabel, "Desktop Chrome");
    assert.equal(firstTake.release, sampleRelease);
    assert.equal(firstTake.httpStatus, 200);
    assert.equal(secondTake, null);
});

test("production 200 missing or invalid X-Kodex-Web-Release verifies via fresh asset-manifest.json once, while 401/403/426 never do", async () => {
    // Missing header + matching manifest -> succeeds without error.
    {
        const urls = [];
        const browser = fixture(async (url) => {
            urls.push(url.pathname);
            if (url.pathname.endsWith("/asset-manifest.json")) {
                return json(200, { release: sampleRelease });
            }
            return json(200, { authenticated: true, business_protocol: sampleProtocol });
        }, undefined, { manifestText: sampleManifestJson() });

        let mounts = 0;
        browser.auth.registerAppMount(() => { mounts++; });
        await browser.probe(true);
        assert.deepEqual(urls, ["/gateway/api/v1/auth/session", "/gateway/asset-manifest.json"]);
        assert.equal(mounts, 1);
    }

    // Bad header + changed manifest (even when authenticated: false) -> notifies SW revalidate-release and recovers once.
    {
        const urls = [];
        const browser = fixture(async (url) => {
            urls.push(url.pathname);
            if (url.pathname.endsWith("/asset-manifest.json")) {
                return json(200, { release: nextRelease });
            }
            return json(200, { authenticated: false }, { "X-Kodex-Web-Release": "not-a-sha256" });
        }, undefined, { manifestText: sampleManifestJson(), recoverOnceResult: true });

        await browser.probe(true);
        assert.deepEqual(urls, ["/gateway/api/v1/auth/session", "/gateway/asset-manifest.json"]);
        assert.equal(browser.swMessages.length, 1);
        assert.equal(browser.swMessages[0].type, "revalidate-release");
        assert.equal(browser.swMessages[0].observedRelease, nextRelease);
        assert.ok(browser.guardEvents.some(([kind, reason]) => kind === "recoverOnce" && reason === "release-mismatch"));
        assert.equal(browser.auth.takeHandoffSession(), null);
    }

    // Authoritative 401/403/426 must NEVER fetch asset-manifest.json.
    for (const status of [401, 403, 426]) {
        const urls = [];
        const browser = fixture(async (url) => {
            urls.push(url.pathname);
            return json(status, { error: "authoritative" });
        }, undefined, { manifestText: sampleManifestJson() });

        await browser.probe(true);
        assert.deepEqual(urls, ["/gateway/api/v1/auth/session"]);
    }
});

test("document-level mount latch survives auth failure and awaitSkiko rejection stays silent until authorized", async () => {
    // 1. Registered mount before auth1=false mounts cleanly after later sign-in (generation e+1).
    {
        let signedIn = false;
        const browser = fixture(async () => json(200, {
            authenticated: signedIn,
            business_protocol: sampleProtocol,
        }));
        let mounts = 0;
        browser.auth.registerAppMount(() => { mounts++; });
        await browser.probe(true);
        assert.equal(mounts, 0);
        assert.equal(browser.hasPasskeyHook(), false);

        signedIn = true;
        await browser.confirmedLogin({ authenticated: true });
        assert.equal(mounts, 1);
        assert.equal(browser.hasPasskeyHook(), true);
    }

    // 2. Module/awaitSkiko failure before auth stays silent on gate; after auth surfaces error + Reload.
    {
        let signedIn = false;
        const browser = fixture(async () => json(200, {
            authenticated: signedIn,
            business_protocol: sampleProtocol,
        }));
        await browser.probe(true);
        browser.auth.reportModuleFailure(new TypeError("Skiko compile rejected"));
        assert.equal(browser.gate().attributes.role, "status");

        signedIn = true;
        await browser.confirmedLogin({ authenticated: true });
        assert.equal(browser.gate().attributes.role, "alert");
        assert.match(browser.gate().textContent, /Could not start Kodex Web\.[\s\S]*TypeError: Skiko compile rejected/);
        assert.equal(browser.gateRetry().textContent, "Reload page");
        assert.equal(browser.hasPasskeyHook(), false);
    }
});

test("BFCache dispatches by owner: Continue gate preserves intent, Kotlin pre-workspace avoids double probe, active workspace survives transient error", async () => {
    // 1. Continue gate (probe(false)) preserves Continue intent on pageshow(persisted=true) instead of auto-mounting.
    {
        let calls = 0;
        const browser = fixture(async () => {
            calls++;
            return json(200, { authenticated: true, business_protocol: sampleProtocol });
        });
        let mounts = 0;
        browser.auth.registerAppMount(() => { mounts++; });
        await browser.probe(false);
        assert.equal(mounts, 0);
        assert.equal(browser.gateRetry().textContent, "Continue to Kodex");

        browser.listeners.get("pagehide")();
        browser.listeners.get("pageshow")({ persisted: true });
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(calls, 2);
        assert.equal(mounts, 0);
        assert.equal(browser.gateRetry().textContent, "Continue to Kodex");
    }

    // 2. Handed off to Kotlin without active workspace (e.g., loading fonts / Unavailable):
    // JS must NOT fire probe(true); delegates to kotlinResumeHook instead.
    {
        let calls = 0;
        const browser = fixture(async () => {
            calls++;
            return json(200, { authenticated: true, business_protocol: sampleProtocol });
        });
        browser.setHandedOff(true);
        let kotlinResumes = 0;
        browser.auth.setKotlinResumeHook(() => { kotlinResumes++; });

        browser.listeners.get("pagehide")();
        browser.listeners.get("pageshow")({ persisted: true });
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(calls, 0);
        assert.equal(kotlinResumes, 1);
    }

    // 3. Active workspace: transient 503 keeps workspace alive (no 401 expiry) and recovers on online;
    // release mismatch keeps workspace alive and shows update banner; 401 triggers expire callback.
    {
        let mode = "transient";
        const browser = fixture(async () => {
            if (mode === "transient") return json(503, { error: "Temporary gateway outage" });
            if (mode === "ok") return json(200, { authenticated: true, business_protocol: sampleProtocol }, { "X-Kodex-Web-Release": sampleRelease });
            if (mode === "release") return json(200, { authenticated: true, business_protocol: sampleProtocol }, { "X-Kodex-Web-Release": nextRelease });
            return json(401, { error: "Session revoked" });
        }, undefined, { manifestText: sampleManifestJson() });

        let expires = 0;
        let resumes = [];
        browser.activate();
        browser.auth.setWorkspaceLifecycle(true, {
            onBfCacheExpire: () => { expires++; },
            onBfCacheResume: (state) => { resumes.push(state); },
        });

        browser.listeners.get("pagehide")();
        assert.equal(browser.veil.hidden, false);

        browser.listeners.get("pageshow")({ persisted: true });
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(expires, 0);
        assert.equal(browser.veil.hidden, false);
        assert.equal(browser.veilMessage.attributes.role, "alert");
        assert.equal(browser.veilRetry.hidden, false);
        assert.equal(browser.listeners.has("online"), true);

        mode = "ok";
        browser.listeners.get("online")();
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(expires, 0);
        assert.equal(browser.veil.hidden, true);
        assert.deepEqual(resumes, ["ok"]);

        // Release mismatch only -> keep workspace alive, show update banner, notify SW.
        mode = "release";
        browser.listeners.get("pagehide")();
        browser.listeners.get("pageshow")({ persisted: true });
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(expires, 0);
        assert.equal(browser.veil.hidden, true);
        assert.equal(browser.updateBanner.hidden, false);
        assert.ok(browser.swMessages.some((m) => m.type === "revalidate-release"));

        // 401 -> expire callback triggers shutdown barrier -> login gate.
        mode = "expired";
        browser.listeners.get("pagehide")();
        browser.listeners.get("pageshow")({ persisted: true });
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(expires, 1);
        assert.equal(browser.hasPasskeyHook(), false);
    }
});

test("renderer failure projects opaque recovery card, respects gate/veil precedence, enforces terminal re-login hard rule, and guards single-navigation lock", async () => {
    // 1. Rejects non-canvas or unrelated events; accepts open-shadow canvas event inside #kodex-app,
    // keeps active workspace alive for flush, deduplicates double-clicks, never consumes bootGuard.recoverOnce.
    {
        const browser = fixture(async () => json(200, { authenticated: true, business_protocol: sampleProtocol }), undefined, {
            manifestText: sampleManifestJson(),
        });
        let flushCalls = [];
        let resolveFlush;
        browser.activate();
        browser.auth.setWorkspaceLifecycle(true, {
            onBfCacheExpire: () => {},
            flushPersistence: (forceVerify) => {
                flushCalls.push(forceVerify);
                return new Promise((r) => { resolveFlush = r; });
            },
        });

        // Unrelated non-canvas event must be ignored.
        browser.app.dispatchEvent({
            type: "compose-web-renderer-failed",
            detail: { generation: 1, reason: "context-timeout" },
            composedPath: () => [{ tagName: "DIV" }, browser.app],
        });
        assert.equal(browser.auth.isRendererUnrecoverable(), false);
        assert.equal(browser.recoveryCard.hidden, true);

        // Open shadow root canvas hosted inside #kodex-app is accepted.
        const fakeCanvas = { tagName: "CANVAS" };
        const fakeShadow = { host: browser.app };
        browser.app.dispatchEvent({
            type: "compose-web-renderer-failed",
            detail: { generation: 3, reason: "context-timeout" },
            composedPath: () => [fakeCanvas, fakeShadow, browser.app],
        });
        assert.equal(browser.auth.isRendererUnrecoverable(), true);
        assert.deepEqual({ ...browser.auth.rendererFailureState() }, { generation: 3, reason: "context-timeout" });
        assert.equal(browser.recoveryCard.hidden, false);
        assert.equal(browser.app.hasAttribute("inert"), true);
        assert.equal(browser.recoveryTitle.focusedCount, 1);
        assert.equal(browser.recoveryStatus.attributes.role, "status");
        assert.match(browser.recoveryStatus.textContent, /Saving drafts/);
        assert.deepEqual(flushCalls, [false]);
        assert.equal(browser.guardEvents.some(([k]) => k === "recoverOnce"), false);
        assert.equal(browser.swMessages.length, 0);

        // Duplicate event with different generation/reason is ignored (terminal & idempotent).
        browser.app.dispatchEvent({
            type: "compose-web-renderer-failed",
            detail: { generation: 4, reason: "attach-failed" },
            composedPath: () => [fakeCanvas, fakeShadow, browser.app],
        });
        assert.deepEqual({ ...browser.auth.rendererFailureState() }, { generation: 3, reason: "context-timeout" });

        // Clicking Reload twice while flush is in flight shares the single-navigation lock and reloads ONCE upon confirm.
        browser.recoveryReloadBtn.click();
        browser.recoveryReloadBtn.click();
        assert.equal(browser.reloads.length, 0);
        resolveFlush({ confirmed: true, reason: "confirmed" });
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(browser.reloads.length, 1);
    }

    // 2. 3s waiting-side timeout does NOT cancel underlying save; late success updates status WITHOUT auto-reloading;
    // unregistered controller reports unconfirmed; pagehide invalidates pending nav lock.
    {
        const browser = fixture(async () => json(200, { authenticated: true, business_protocol: sampleProtocol }));
        let resolveSlowFlush;
        let retryCalls = 0;
        browser.activate();
        browser.auth.setWorkspaceLifecycle(true, {
            onBfCacheExpire: () => {},
            flushPersistence: (forceVerify) => {
                if (forceVerify) {
                    retryCalls++;
                    return Promise.resolve({ confirmed: false, reason: "in-memory" });
                }
                return new Promise((r) => { resolveSlowFlush = r; });
            },
        });
        browser.app.dispatchEvent({
            type: "compose-web-renderer-failed",
            detail: { generation: 1, reason: "frame-timeout" },
            composedPath: () => [{ tagName: "CANVAS" }, browser.app],
        });
        browser.recoveryReloadBtn.click();
        // Fire the 3000ms wait timer in VM timers map!
        for (const [id, entry] of [...browser.timers.entries()]) {
            browser.timers.delete(id);
            entry.callback();
        }
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(browser.reloads.length, 0);
        assert.equal(browser.recoveryStatus.attributes.role, "alert");
        assert.match(browser.recoveryStatus.textContent, /Drafts may not be saved/);
        assert.equal(browser.recoveryRetrySaveBtn.hidden, false);
        assert.equal(browser.recoveryReloadAnywayBtn.hidden, false);

        // Late save success after timeout updates status ONLY — MUST NOT auto-reload!
        resolveSlowFlush({ confirmed: true, reason: "confirmed" });
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(browser.reloads.length, 0);
        assert.equal(browser.recoveryStatus.attributes.role, "status");
        assert.match(browser.recoveryStatus.textContent, /Drafts saved/);

        // Trigger unconfirmed Retry save, then start Reload -> pagehide invalidates nav lock so Reload cannot fire.
        browser.auth.setWorkspaceLifecycle(true, {
            onBfCacheExpire: () => {},
            flushPersistence: null, // unregistered controller
        });
        browser.recoveryReloadBtn.click();
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(browser.reloads.length, 0);
        assert.equal(browser.recoveryStatus.attributes.role, "alert");
        assert.equal(browser.recoveryRetrySaveBtn.hidden, false);

        // BFCache veil precedence on pagehide hides recovery card and restores #kodex-app inert state.
        browser.listeners.get("pagehide")();
        assert.equal(browser.veil.hidden, false);
        assert.equal(browser.recoveryCard.hidden, true);
        assert.equal(browser.app.hasAttribute("inert"), false);

        // Reload anyway shares navigation lock and works once recovery card is allowed again.
        browser.auth.setWorkspaceLifecycle(false, null);
        assert.equal(browser.veil.hidden, true);
        assert.equal(browser.recoveryCard.hidden, false);
        assert.equal(browser.recoveryReloadBtn.hidden, false);
        browser.recoveryReloadBtn.click();
        assert.equal(browser.reloads.length, 1);
    }

    // 3. Hard terminal re-login rule: after 401 close barrier -> #kodex-gate -> re-login,
    // NEVER resolve signInWaiter, NEVER issue pendingHandoff, NEVER mount zombie workspace; project recovery card directly!
    {
        const browser = fixture(async () => json(200, { authenticated: true, business_protocol: sampleProtocol }));
        let mounts = 0;
        browser.auth.registerAppMount(() => { mounts++; });
        await browser.probe(true);
        assert.equal(mounts, 1);

        browser.auth.setWorkspaceLifecycle(true, {
            onBfCacheExpire: () => {},
            flushPersistence: () => Promise.resolve({ confirmed: true, reason: "confirmed" }),
        });
        browser.app.dispatchEvent({
            type: "compose-web-renderer-failed",
            detail: { generation: 2, reason: "context-timeout" },
            composedPath: () => [{ tagName: "CANVAS" }, browser.app],
        });
        assert.equal(browser.recoveryCard.hidden, false);

        // 401 close barrier closes workspace and opens login gate (#kodex-gate takes precedence over recovery card).
        browser.auth.setWorkspaceLifecycle(false, null);
        browser.auth.onSessionRevoked();
        let signInResolved = false;
        void browser.auth.waitForSignIn("Session expired").then(() => { signInResolved = true; });
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(browser.shell.hidden, false);
        assert.equal(browser.recoveryCard.hidden, true);

        // User completes login on #kodex-gate: must NOT resolve signInWaiter, must NOT issue handoff, must NOT remount!
        await browser.confirmedLogin({ authenticated: true });
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(signInResolved, false, "Terminal Unrecoverable re-login must NEVER resolve signInWaiter.");
        assert.equal(browser.auth.takeHandoffSession(), null, "Terminal Unrecoverable re-login must NEVER issue handoff slot.");
        assert.equal(mounts, 1, "Terminal Unrecoverable re-login must NEVER mount a zombie workspace.");
        assert.equal(browser.shell.hidden, true);
        assert.equal(browser.recoveryCard.hidden, false);
        assert.match(browser.recoveryStatus.textContent, /No unsaved workspace drafts/);
    }
});
