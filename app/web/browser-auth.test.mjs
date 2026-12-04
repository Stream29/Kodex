// Standalone integration test. Run with `node --test app/web/browser-auth.test.mjs`.
// Requires playwright-core (can be supplied via NODE_PATH) and Chromium (CHROME_BIN).
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { createServer } from "node:http";
import { createRequire } from "node:module";
import { after, before, test } from "node:test";

const { chromium } = createRequire(import.meta.url)("playwright-core");
const prefix = "/gateway/kodex/";
const assets = new URL("./src/wasmJsMain/resources/", import.meta.url);
const challenge = Buffer.alloc(32, 255).toString("base64url");
const password = "fixture password only";
let browser;

before(async () => {
    browser = await chromium.launch({ executablePath: process.env.CHROME_BIN ?? "/usr/bin/google-chrome" });
});
after(async () => browser?.close());

async function fixture(t, { setup = false, hostMarker, passkeys = false, appScript } = {}) {
    const calls = [];
    let origin;
    let revoked = false;
    let allowCookie = true;
    let appRequests = 0;
    let error;
    const server = createServer(async (request, response) => {
        const url = new URL(request.url, "http://localhost");
        const path = url.pathname.slice(prefix.length);
        const signedIn = !revoked && request.headers.cookie?.includes("stub_session=1") === true;
        const json = (status, body) => {
            response.writeHead(status, { "Content-Type": "application/json" }).end(JSON.stringify(body));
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
            if (path === "kodex-web.js") {
                appRequests++;
                // Replace only the app bundle. The packaged HTML, CSS and auth module are real.
                return response.writeHead(200, { "Content-Type": "text/javascript" }).end(
                    appScript ?? "globalThis.testAppMounts = (globalThis.testAppMounts ?? 0) + 1;",
                );
            }
            if (path === "" || path === "browser-auth.js" || path === "browser-auth.css") {
                const [file, type] = path === "" ? ["index.html", "text/html"]
                    : [path, path.endsWith(".css") ? "text/css" : "text/javascript"];
                return response.writeHead(200, { "Content-Type": type }).end(await readFile(new URL(file, assets)));
            }
            if (path === "auth/device") {
                assert.equal(signedIn, true);
                assert.deepEqual([...url.searchParams], [["user_code", "2345-6789"]]);
                return response.writeHead(200, { "Content-Type": "text/html" }).end("<h1>Review device request</h1>");
            }
            if (path === "api/v1/auth/session") {
                calls.push(["session"]);
                if (hostMarker) return json(401, { [hostMarker]: true, error: "Host credentials expired" });
                return json(200, { authenticated: signedIn, setup_required: setup, passkey_available: passkeys });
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
                        : json(401, { error: "redacted-response-marker" });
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
        page, context, url: `${origin}${prefix}`, calls, get appRequests() { return appRequests; },
        revoke: () => { revoked = true; },
        withholdCookie: () => { allowCookie = false; },
    };
}

async function fillPassword(page, text = password) {
    await page.locator("#password-login input[name=username]").fill("operator");
    await page.locator("#password-login input[name=password]").fill(text);
    await page.getByRole("button", { name: "Sign in", exact: true }).click();
}

test("password gate and repeat sign-in keep URLs clean and never reload Compose", async (t) => {
    const site = await fixture(t);
    const { page } = site;
    const entry = `${site.url}?redirect=https://not-kodex.invalid/&device=bad`;
    await page.goto(entry);
    await page.locator("#password-login").waitFor();
    assert.deepEqual(site.calls, [["session"]]);
    assert.equal(site.appRequests, 0);
    assert.equal(await page.locator("input[name=username]:visible").getAttribute("autocomplete"), "username webauthn");
    assert.equal(await page.locator("input[name=password]:visible").getAttribute("autocomplete"), "current-password");
    assert.equal(await page.locator("#token-fallback").evaluate((el) => el.open), false);
    await fillPassword(page, "wrong");
    await page.getByText("The username or password is incorrect.", { exact: true }).waitFor();
    assert.equal(await page.getByText("redacted-response-marker").count(), 0);
    await fillPassword(page);
    await page.waitForFunction(() => globalThis.testAppMounts === 1);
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

for (const hostMarker of ["hostManagedAuth", "host_managed_auth"]) {
    test(`host auth (${hostMarker}) bypasses forms and device handoff on HTTP 401`, async (t) => {
        const site = await fixture(t, { hostMarker });
        await site.page.goto(`${site.url}?device=2345-6789`);
        await site.page.waitForFunction(() => globalThis.testAppMounts === 1);
        assert.deepEqual(site.calls, [["session"]]);
        assert.equal(await site.page.locator("#kodex-gate form").count(), 0);
        assert.equal(await site.page.evaluate(() => kodexBrowserAuth.isHostManaged()), true);
        assert.equal(await site.page.evaluate(() => typeof kodexRegisterPasskey), "undefined");
    });
}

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

test("async app-web startup rejection surfaces recovery gate instead of blank screen", async (t) => {
    const site = await fixture(t, {
        appScript: "globalThis['app-web'] = Promise.reject(new TypeError('Failed Wasm compile'));",
    });
    const { page } = site;
    await page.goto(site.url);
    await fillPassword(page);
    await page.getByText("Could not start Kodex Web.", { exact: true }).waitFor();
    await page.getByRole("button", { name: "Reload page" }).waitFor();
    assert.equal(await page.locator("#kodex-app").isVisible(), false);
});
