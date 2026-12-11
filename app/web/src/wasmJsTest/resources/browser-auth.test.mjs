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
    const messages = [];
    const element = {
        hidden: true,
        append() {},
        replaceChildren() {},
        get textContent() { return messages.at(-1); },
        set textContent(text) { messages.push(text); },
        addEventListener() {},
    };
    const card = { querySelector: () => Object.create(element) };
    const template = { content: { firstElementChild: { cloneNode: () => card } } };
    const context = createContext({
        URL, TextDecoder, AbortSignal, AbortController, fetch, DOMException, atob, btoa,
        document: { querySelector: (selector) => selector === "#kodex-gate-template" ? template : element },
        location: { href: bindings.href },
        navigator: { credentials: { get: getCredential } },
        PublicKeyCredential: { parseRequestOptionsFromJSON: (options) => options },
    });
    // Exercise the production functions with a controlled browser environment and no automatic startup.
    const browser = runInContext(source.replace("void probe(true);", `
        ({ request: authRequest, getPasskey, probe, workspaceSession, activate: () => { browserAuthenticated = true; },
           signOut: globalThis.kodexBrowserAuth.signOut });
    `), context);
    return { ...browser, messages };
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
    assert.ok(browser.messages.some((message) =>
        /HTTP 503; requestId: req-0123[\s\S]*Session store unavailable[\s\S]*body-request-id/.test(message)));
});

test("the Wasm session bridge preserves the current host rejection and its request ID", async () => {
    const browser = fixture(async () => json(401, {
        hostManagedAuth: true,
        error: "The upstream token has been revoked; Authorization: Bearer fixture-private-token",
    }));
    const status = await browser.workspaceSession();
    assert.equal(status.hostManaged, true);
    assert.match(status.failure, /HTTP 401; requestId: req-0123[\s\S]*upstream token has been revoked/);
    assert.ok(!status.failure.includes("fixture-private-token"));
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
