// Run with node --test app/web/src/wasmJsTest/resources/browser-auth.test.mjs.
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { test } from "node:test";
import { createContext, runInContext } from "node:vm";

const entry = new URL("../../wasmJsMain/resources/browser-auth.js", import.meta.url);
const asset = "https://kodex.example/gateway/browser-auth.js";
const bindings = new URL(asset);
const source = (await readFile(entry, "utf8")).replace("import.meta.url", JSON.stringify(asset));

function fixture(fetch, getCredential) {
    const cards = [];
    const timers = new Map();
    const listeners = new Map();
    let nextTimer = 0;
    const element = () => {
        const messages = [];
        const attributes = {};
        return {
        hidden: true,
        append() {},
        replaceChildren() {},
        get textContent() { return messages.at(-1); },
        set textContent(text) { messages.push(text); },
        attributes,
        setAttribute(name, value) { attributes[name] = value; },
        addEventListener() {},
        };
    };
    const shell = element();
    const app = element();
    const template = { content: { firstElementChild: { cloneNode: () => {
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
    } } } };
    const context = createContext({
        URL, TextDecoder, AbortSignal, AbortController, fetch, DOMException, atob, btoa,
        setTimeout: (callback, delay) => { const id = ++nextTimer; timers.set(id, { callback, delay }); return id; },
        clearTimeout: (id) => timers.delete(id),
        addEventListener: (event, handler) => listeners.set(event, handler),
        removeEventListener: (event, handler) => { if (listeners.get(event) === handler) listeners.delete(event); },
        document: { querySelector: (selector) => selector === "#kodex-gate-template" ? template
            : selector === "#kodex-app" ? app : shell },
        location: { href: bindings.href },
        navigator: { credentials: { get: getCredential } },
        PublicKeyCredential: { parseRequestOptionsFromJSON: (options) => options },
    });
    // Exercise the production functions with a controlled browser environment and no automatic startup.
    const browser = runInContext(source.replace("void probe(true);", `
        ({ request: authRequest, getPasskey, probe, renderGate, submitWith, workspaceSession, currentView: () => view,
           activate: () => { browserAuthenticated = true; },
           signOut: globalThis.kodexBrowserAuth.signOut });
    `), context);
    return { ...browser, timers, listeners, gate: () => cards.at(-1)?.querySelector("#auth-message") };
}

const json = (status, body) => Response.json(body, { status, headers: { "X-Request-Id": "req-0123" } });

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

test("workspace session distinguishes browser sign-in handoff, transient outages, and invalid responses", async () => {
    const unauthenticated = fixture(async () => json(401, {
        error: "Session expired; Authorization: Bearer fixture-private-token",
    }));
    const unauthenticatedStatus = await unauthenticated.workspaceSession();
    assert.equal(unauthenticatedStatus.authenticated, false);
    assert.equal(unauthenticatedStatus.transientUnavailable, false);
    assert.equal(unauthenticatedStatus.failure, null);

    const signedOut = fixture(async () => json(200, { authenticated: false }));
    const signedOutStatus = await signedOut.workspaceSession();
    assert.equal(signedOutStatus.authenticated, false);
    assert.equal(signedOutStatus.transientUnavailable, false);
    assert.equal(signedOutStatus.failure, null);

    const transient = fixture(async () => json(503, {
        error: "Session service is temporarily unavailable; Authorization: Bearer fixture-private-token",
    }));
    const transientStatus = await transient.workspaceSession();
    assert.equal(transientStatus.authenticated, false);
    assert.equal(transientStatus.transientUnavailable, true);
    assert.match(transientStatus.failure, /HTTP 503; requestId: req-0123[\s\S]*temporarily unavailable/);
    assert.ok(!transientStatus.failure.includes("fixture-private-token"));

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
        transientUnavailable: false,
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
        assert.equal(browser.listeners.size, 0);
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

test("sign-out retains the network error chain without leaking an authorization code", async () => {
    const browser = fixture(async () => {
        throw new TypeError("Fetch failed", { cause: new Error("connection reset https://example.test/callback?code=private-code") });
    });
    browser.activate();
    await assert.rejects(browser.signOut(), (failure) => {
        assert.match(failure.message, /Sign-out request failed[\s\S]*TypeError: Fetch failed[\s\S]*Caused by: Error: connection reset/);
        assert.ok(!failure.message.includes("private-code"));
        return true;
    });
});
