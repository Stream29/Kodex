import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { setImmediate as settle } from "node:timers/promises";

const base = "https://example.test/kodex/";
const source = readFileSync(new URL("../../wasmJsMain/resources/browser-auth.js", import.meta.url), "utf8")
    .replace("import.meta.url", JSON.stringify(`${base}browser-auth.js?h=123`));
const A = "a".repeat(64);
const B = "b".repeat(64);
const key = "kodex:web:auto-reload:/kodex/";
const json = (body, status = 200, release) => Response.json(body, {
    status, headers: release ? { "X-Kodex-Web-Release": release } : {},
});
const ready = (release, protocol = "v1") => json({ status: "ready", business_protocol: protocol }, 200, release);
const session = (release = A) => json({ authenticated: true, business_protocol: "v1" }, 200, release);
const saved = { confirmed: true };

function clock() {
    let now = 0;
    const timers = new Set();
    return {
        now: () => now,
        set(fn, delay) {
            const timer = { fn, at: now + delay };
            timers.add(timer);
            return timer;
        },
        clear: timer => timers.delete(timer),
        async tick(ms) {
            const end = now + ms;
            await settle();
            for (;;) {
                const next = [...timers].sort((a, b) => a.at - b.at)[0];
                if (!next || next.at > end) break;
                now = next.at;
                timers.delete(next);
                next.fn();
                await settle();
            }
            now = end;
        },
    };
}

function node() {
    const listeners = new Map();
    return {
        hidden: true, dataset: {}, setAttribute() {}, replaceChildren() {}, append() {},
        querySelectorAll: () => [],
        addEventListener(type, fn) {
            if (!listeners.has(type)) listeners.set(type, new Set());
            listeners.get(type).add(fn);
        },
        removeEventListener: (type, fn) => listeners.get(type)?.delete(fn),
        fire(type, event = {}) {
            for (const listener of [...listeners.get(type) ?? []]) listener(event);
        },
    };
}

async function shell({ dev = false, query = "", storage = new Map(), sw, auth = session,
    readiness = () => ready(B), manifest = () => json({ release: B }) } = {}) {
    const time = clock();
    const nodes = new Map();
    const get = id => {
        if (!nodes.has(id)) nodes.set(id, node());
        return nodes.get(id);
    };
    const select = selector => get(selector.slice(1));
    get("kodex-gate-template").content = {
        firstElementChild: { cloneNode: () => ({ ...node(), querySelector: select }) },
    };
    get("kodex-shell-manifest").textContent = dev ? "{}" :
        JSON.stringify({ release: A, model: { schema: 1, protocol: "v1", assets: [] } });
    const document = {
        ...node(), visibilityState: "visible", getElementById: get, querySelector: select,
        documentElement: { dataset: { assetMode: dev ? "development" : "production" } },
    };
    const requests = [];
    const actions = [];
    const controller = sw && {
        scriptURL: `${base}sw.js`,
        postMessage(message, ports) {
            if (message.type !== "revalidate-release") return;
            actions.push("sw");
            sw(ports[0], message);
        },
    };
    const world = {
        ...node(), document, URL, TextDecoder, AbortController, AbortSignal, Date: { now: time.now },
        setTimeout: time.set, clearTimeout: time.clear, navigator: { serviceWorker: { controller } },
        MessageChannel: class {
            port1 = { close() {} };
            port2 = { postMessage: data => queueMicrotask(() => this.port1.onmessage({ data })) };
        },
        location: {
            href: base + query, reload: () => actions.push("reload"), replace: () => actions.push("replace"),
        },
        __kodexBootGuard: { recoverOnce() { actions.push("recover"); return true; } },
        sessionStorage: {
            getItem: k => storage.get(k) ?? null,
            setItem(k, v) { actions.push("write"); storage.set(k, v); },
        },
        async fetch(url, options) {
            requests.push({ href: url.href, options, at: time.now() });
            switch (url.pathname) {
                case "/kodex/api/v1/auth/session": return auth();
                case "/kodex/readyz": return readiness(options);
                case "/kodex/asset-manifest.json": return manifest();
                default: throw new Error(`Unexpected request: ${url.href}`);
            }
        },
    };
    runInNewContext(source, world, { filename: "browser-auth.js" });
    const api = world.kodexBrowserAuth;
    api.registerAppMount(() => {});
    await settle();
    return {
        api, world, get, actions, storage, requests, tick: time.tick,
        probes: () => requests.filter(r => r.href === `${base}readyz`),
        visible(value) {
            document.visibilityState = value ? "visible" : "hidden";
            document.fire("visibilitychange");
        },
        activate(flushPersistence = () => saved) { api.setWorkspaceLifecycle(true, { flushPersistence }); },
    };
}

test("boot 426 waits for draining, old instance and finally a different release", async () => {
    const replies = [json({}, 503), json({}, 503), ready(A), ready(B)];
    const s = await shell({ auth: () => json({}, 426), readiness: () => replies.shift() });
    assert.equal(s.get("auth-retry").textContent, "Reload page");
    await s.tick(6_999);
    assert.deepEqual(s.actions, []);
    await s.tick(1);
    assert.deepEqual(s.probes().map(p => p.at), [0, 1000, 3000, 7000]);
    assert.deepEqual(s.actions, ["write", "reload"]);
});

test("same protocol proves the new release via uncached scoped manifest, without page query", async () => {
    const s = await shell({ query: "?other=1", readiness: () => ready() });
    s.visible(true);
    await settle();
    const proof = s.requests.slice(1);
    assert.deepEqual(proof.map(r => r.href), [`${base}readyz`, `${base}asset-manifest.json`]);
    for (const { options } of proof) {
        assert.equal(options.mode, "same-origin");
        assert.equal(options.cache, "no-store");
        assert.ok(options.signal instanceof AbortSignal);
    }
    assert.deepEqual(s.actions, ["write", "reload"]);
    assert.deepEqual(JSON.parse(s.storage.get(key)), [{
        sourceRelease: A, sourceProtocol: "v1", targetRelease: B, targetProtocol: "v1",
    }]);
});

test("development waits for Wasm baseline and never requests a manifest", async () => {
    const s = await shell({ dev: true, readiness: () => ready(null, "v2") });
    s.api.requestUpdateCheck(true);
    await settle();
    assert.deepEqual(s.actions, []);
    s.api.registerProtocol("v1");
    await settle();
    assert.deepEqual(s.actions, ["write", "reload"]);
    assert.equal(JSON.parse(s.storage.get(key))[0].targetProtocol, "v2");
    assert.equal(s.requests.some(r => r.href.endsWith("asset-manifest.json")), false);
});

test("foreground and temporary outage stop on healthy same-version response", async () => {
    let outage = false;
    const s = await shell({ auth: () => outage ? json({}, 503) : session(), readiness: () => ready(A) });
    s.visible(true);
    await s.tick(130_000);
    assert.equal(s.probes().length, 1);
    outage = true;
    assert.equal((await s.api.workspaceSession()).transientUnavailable, true);
    await s.tick(130_000);
    assert.equal(s.probes().length, 2);
    assert.deepEqual(s.actions, []);
});

test("workspace 426 strengthens a pending online probe; foreground wakes only a sleeping check", async () => {
    const pending = Promise.withResolvers();
    let conflict = false;
    const s = await shell({
        auth: () => conflict ? json({}, 426) : session(),
        readiness: () => conflict ? ready(B) : pending.promise,
    });
    s.world.fire("online");
    conflict = true;
    assert.equal((await s.api.workspaceSession()).protocolMismatch, true);
    s.visible(true);
    s.world.fire("online");
    assert.equal(s.probes().length, 1);
    pending.resolve(ready(A));
    await settle();
    s.world.fire("online");
    assert.equal(s.probes().length, 2);
    await settle();
    assert.deepEqual(s.actions, ["write", "reload"]);
});

test("session release and protocol conflicts both require fresh readiness proof", async () => {
    for (const conflict of [session(B), json({ authenticated: true, business_protocol: "v2" }, 200, A)]) {
        const replies = [session(), conflict];
        const probes = [ready(A), ready(null, "v2")];
        const s = await shell({ auth: () => replies.shift(), readiness: () => probes.shift() });
        const result = await s.api.workspaceSession();
        assert.ok(result.protocolMismatch || result.releaseMismatch);
        await s.tick(999);
        assert.deepEqual(s.actions, []);
        await s.tick(1);
        assert.deepEqual(s.actions, ["write", "reload"]);
        assert.equal(s.requests.some(r => r.href.endsWith("asset-manifest.json")), false);
    }
});

test("503 retries are bounded even with continuing failure signals", async () => {
    const s = await shell({ readiness: () => json({}, 503) });
    for (let i = 0; i < 140; i++) {
        s.api.requestUpdateCheck(false);
        await s.tick(1000);
    }
    assert.deepEqual(s.probes().map(p => p.at / 1000), [0, 1, 3, 7, 15, 30, 45, 60, 75, 90, 105]);
    assert.deepEqual(s.actions, []);
});

test("timeout aborts the readiness request; hidden pages only use fresh evidence on return", async () => {
    const s = await shell({ readiness: ({ signal }) => new Promise((resolve, reject) => {
        signal.addEventListener("abort", () => reject(signal.reason));
    }) });
    s.api.requestUpdateCheck(true);
    await s.tick(5000);
    assert.equal(s.probes()[0].options.signal.aborted, true);
    await s.tick(1000);
    s.visible(false);
    assert.equal(s.probes()[1].options.signal.aborted, true);
    await s.tick(10000);
    assert.equal(s.probes().length, 2);
    s.visible(true);
    assert.equal(s.probes().length, 3);
});

test("invalid readiness, draining and failed release proof cannot authorize navigation", async () => {
    const sequence = [
        json({ status: "not_ready", business_protocol: "v2" }, 200, B),
        json({ status: "ready", business_protocol: " " }, 200, B),
        json({ status: "ready", business_protocol: "v2" }, 202, B),
    ];
    const s = await shell({ readiness: () => sequence.shift() ?? ready(), manifest: () => json({ release: "invalid" }) });
    s.api.requestUpdateCheck(true);
    await s.tick(125_000);
    assert.ok(s.requests.some(r => r.href.endsWith("asset-manifest.json")));
    assert.equal(s.get("kodex-update-banner").hidden, false);
    assert.deepEqual(s.actions, []);
});

test("only strict, timely workspace receipts authorize reload; late success is inert", async () => {
    for (const outcome of [saved, { confirmed: 1 }, { confirmed: false }, null, "timeout", "reject"]) {
        const pending = Promise.withResolvers();
        const s = await shell();
        s.activate(outcome === null ? null : force => {
            s.actions.push(force ? "verify" : "flush");
            return pending.promise;
        });
        s.api.requestUpdateCheck(true);
        await settle();
        if (outcome === "timeout") await s.tick(3000);
        if (outcome === "reject") pending.reject(new Error("write failed"));
        else pending.resolve(outcome === "timeout" ? saved : outcome);
        await settle();
        assert.deepEqual(s.actions, outcome === saved ? ["verify", "write", "reload"] : outcome ? ["verify"] : []);
        if (outcome !== saved) assert.equal(s.get("kodex-update-banner").hidden, false);
    }
});

test("ReloadRequired inherits only the departing owner's real pre-close receipt", async () => {
    for (const outcome of [saved, { confirmed: false }, "timeout", "missing", "stale"]) {
        const s = await shell();
        const pending = Promise.withResolvers();
        s.activate(force => { s.actions.push(force ? "verify" : "flush"); return pending.promise; });
        if (outcome !== "missing") {
            const closing = s.api.saveBeforeWorkspaceExit();
            if (outcome === "stale") s.activate();
            if (outcome === "timeout") await s.tick(3000);
            pending.resolve(typeof outcome === "string" ? saved : outcome);
            await closing;
        }
        s.api.setWorkspaceLifecycle(false, null);
        s.api.onSessionRevoked();
        s.api.requestUpdateCheck(true);
        await settle();
        assert.deepEqual(s.actions, outcome === saved ? ["verify", "write", "reload"] :
            outcome === "missing" ? [] : ["verify"]);
    }
});

test("SW receipt must prove a revoked, absent or already updated pointer after save", async () => {
    for (const [reply, ok] of [
        [{ revoked: true, previousRelease: A, serverRelease: B }, true],
        [{ revoked: false, reason: "no-current" }, true],
        [{ revoked: false, reason: "no-cache" }, true],
        [{ revoked: false, serverRelease: B }, true],
        [{ revoked: false, serverRelease: A }, false],
        [{ revoked: false, reason: "fetch-failed" }, false],
        [{ revoked: false, reason: "manifest-invalid" }, false],
        [{ revoked: false, reason: "no-webcrypto" }, false],
        [{ type: "other", revoked: true }, false],
        [null, false],
    ]) {
        const s = await shell({ sw: port => reply && port.postMessage({ type: "revalidate-release-result", ...reply }) });
        s.activate(() => { s.actions.push("save"); return saved; });
        s.api.requestUpdateCheck(true);
        await s.tick(2000);
        assert.deepEqual(s.actions, ok ? ["save", "sw", "write", "reload"] : ["save", "sw"]);
        assert.equal(s.get("kodex-app").inert, false);
        if (!ok) assert.equal(s.get("kodex-update-banner").hidden, false);
    }
});

test("hiding during SW revalidation discards late replies and restores input", async () => {
    let port;
    const s = await shell({ sw: channel => { port = channel; } });
    s.activate();
    s.api.requestUpdateCheck(true);
    await settle();
    assert.equal(s.get("kodex-app").inert, true);
    s.visible(false);
    port.postMessage({ type: "revalidate-release-result", revoked: true });
    await settle();
    assert.equal(s.get("kodex-app").inert, false);
    assert.deepEqual(s.actions, ["sw"]);
});

test("a stale document cannot loop; manual reload remains available even with broken storage", async () => {
    const first = await shell();
    first.api.requestUpdateCheck(true);
    await settle();
    assert.deepEqual(first.actions, ["write", "reload"]);
    for (const storage of [first.storage, null, { get() {}, set() {} }, new Map([[key, "{"]])]) {
        const s = await shell({ storage });
        s.api.requestUpdateCheck(true);
        await settle();
        assert.equal(s.actions.includes("reload"), false);
        assert.equal(s.get("kodex-update-banner").hidden, false);
        s.get("update-banner-reload").fire("click");
        assert.equal(s.actions.at(-1), "reload");
    }
});

test("pagehide, owner replacement, logout and terminal WebGL failure invalidate awaiting saves", async () => {
    for (const event of ["pagehide", "owner", "logout", "renderer", "hidden"]) {
        const pending = Promise.withResolvers();
        const s = await shell();
        s.activate(() => { s.actions.push("saving"); return pending.promise; });
        s.api.requestUpdateCheck(true);
        await settle();
        assert.deepEqual(s.actions, ["saving"]);
        if (event === "owner") s.activate();
        if (event === "pagehide") s.world.fire("pagehide");
        if (event === "logout") s.api.onSignOutStarted();
        if (event === "hidden") s.visible(false);
        if (event === "renderer") {
            const app = s.get("kodex-app");
            app.fire("compose-web-renderer-failed", { composedPath: () => [{ tagName: "CANVAS" }, app] });
            assert.equal(s.api.isRendererUnrecoverable(), true);
            assert.equal(s.get("renderer-recovery-reload").disabled, false);
        }
        pending.resolve(saved);
        await settle();
        assert.deepEqual(s.actions, ["saving"]);
        if (event === "hidden") {
            s.visible(true);
            await settle();
            assert.equal(s.probes().length, 2);
            assert.equal(s.actions.at(-1), "reload");
        }
    }
});

test("BFCache session recheck takes precedence even through a temporary outage", async () => {
    const replies = [session(), json({}, 503), session(B)];
    const s = await shell({ auth: () => replies.shift() });
    s.activate();
    s.world.fire("pagehide");
    s.world.fire("pageshow", { persisted: true });
    s.visible(true);
    await settle();
    assert.equal(s.probes().length, 0);
    await s.tick(1000);
    assert.equal(s.probes().length, 1);
    assert.deepEqual(s.actions, ["write", "reload"]);
});

test("device authorization, invalid device parameters and recovery documents never auto-reload", async () => {
    for (const query of ["?device=ABCD-1234", "?device=", "?kodex-recover=1"]) {
        const s = await shell({ query, auth: () => json({}, 426) });
        s.api.requestUpdateCheck(true);
        s.world.fire("online");
        s.visible(true);
        await settle();
        assert.equal(s.probes().length, 0);
        assert.deepEqual(s.actions, []);
    }
});

test("authentication and ordinary application errors are not update triggers", async () => {
    for (const status of [401, 403, 409, 429, 500]) {
        const s = await shell({ auth: () => json({}, status) });
        await s.api.workspaceSession();
        await settle();
        assert.equal(s.probes().length, 0);
        assert.deepEqual(s.actions, []);
    }
});

test("valid backend_instance_id flows through handoff and workspaceSession, while missing or invalid fails closed to null", async () => {
    const validId = "550e8400-e29b-41d4-a716-446655440000";
    const replies = [
        json({ authenticated: true, business_protocol: "v1", backend_instance_id: validId }, 200, A),
        json({ authenticated: true, business_protocol: "v1", backend_instance_id: "bad/id" }, 200, A),
        json({ authenticated: true, business_protocol: "v1", backend_instance_id: "   " }, 200, A),
        json({ authenticated: true, business_protocol: "v1" }, 200, A),
        json({ authenticated: true, business_protocol: "v1", backend_instance_id: 12345 }, 200, A),
    ];
    const s = await shell({ auth: () => replies.shift() });
    const handoff = s.api.takeHandoffSession();
    assert.equal(handoff.authenticated, true);
    assert.equal(handoff.backendInstanceId, validId);

    const invalidChar = await s.api.workspaceSession();
    assert.equal(invalidChar.authenticated, true);
    assert.equal(invalidChar.backendInstanceId, null);

    const blank = await s.api.workspaceSession();
    assert.equal(blank.authenticated, true);
    assert.equal(blank.backendInstanceId, null);

    const missing = await s.api.workspaceSession();
    assert.equal(missing.authenticated, true);
    assert.equal(missing.backendInstanceId, null);

    const wrongType = await s.api.workspaceSession();
    assert.equal(wrongType.authenticated, false);
    assert.equal(wrongType.backendInstanceId, null);
    assert.match(wrongType.failure, /backend_instance_id/);
});

test("BFCache recheck expires active workspace if backend_instance_id changes", async () => {
    const replies = [
        json({ authenticated: true, business_protocol: "v1", backend_instance_id: "backend-one" }, 200, A),
        json({ authenticated: true, business_protocol: "v1", backend_instance_id: "backend-two" }, 200, A),
    ];
    const s = await shell({ auth: () => replies.shift() });
    const handoff = s.api.takeHandoffSession();
    assert.equal(handoff.backendInstanceId, "backend-one");
    let expiredReason = null;
    s.api.setWorkspaceLifecycle(true, {
        onBfCacheExpire: (reason) => { expiredReason = reason; },
        flushPersistence: () => saved,
    });
    s.world.fire("pagehide");
    s.world.fire("pageshow", { persisted: true });
    await settle();
    assert.equal(expiredReason, "Cloud backend instance changed.");
});
