// Kodex Web Shell Service Worker (Step D).
// Sole writer for scoped static object cache O[u], immutable release snapshots C[r],
// and single release pointer `current`. Never caches API, auth, query navigations,
// SQLite bundles, or user data; never calls skipWaiting() or clients.claim().
const SHELL_SCHEMA_VERSION = 1;
const MAX_MANIFEST_BYTES = 262_144;
const MAX_INDEX_HTML_BYTES = 262_144;
const CLIENT_QUERY_TIMEOUT_MS = 1_500;
const HEX64_RE = /^[0-9a-f]{64}$/;

const scopeUrl = new URL("./", self.registration?.scope || self.location.href);
const scopeHref = scopeUrl.href;
const scopePath = scopeUrl.pathname;
const encodedScopeKey = encodeURIComponent(scopePath);
const OBJECTS_CACHE = `kodex-shell-v${SHELL_SCHEMA_VERSION}-obj:${encodedScopeKey}`;
const META_CACHE = `kodex-shell-v${SHELL_SCHEMA_VERSION}-meta:${encodedScopeKey}`;
const CURRENT_KEY = new URL("__kodex_shell__/current", scopeHref).href;
const SNAPSHOT_PREFIX = new URL("__kodex_shell__/snapshot/", scopeHref).href;

const snapshotMetaKey = (release) => `${SNAPSHOT_PREFIX}${release}/meta`;
const snapshotHtmlKey = (release) => `${SNAPSHOT_PREFIX}${release}/index.html`;

// In-memory coordination only; persisted CacheStorage entries are the sole commit authority.
let writeChain = Promise.resolve();
let activeStagingRelease = null;
const clientReleaseMap = new Map(); // clientId -> release
const inFlightUrls = new Set();
const repairedKeyBudget = new Set(); // `${release}:${url}` capped at 1 active repair per key
const forceReloadUrls = new Set(); // damaged/invalidated keys forced through cache: "reload" on next recovery fetch

function serializeWrite(task) {
    const next = writeChain.then(task, task);
    writeChain = next.catch(() => {});
    return next;
}

function hasWebCrypto() {
    return Boolean(globalThis.isSecureContext && globalThis.crypto?.subtle?.digest);
}

function isQuotaError(error) {
    return error?.name === "QuotaExceededError" ||
        error?.code === 22 ||
        /quota/i.test(String(error?.message || ""));
}

function compareUtf8(left, right) {
    const enc = new TextEncoder();
    const a = enc.encode(left);
    const b = enc.encode(right);
    const n = Math.min(a.length, b.length);
    for (let i = 0; i < n; i++) {
        if (a[i] !== b[i]) return a[i] - b[i];
    }
    return a.length - b.length;
}

async function sha256Hex(bufferOrBytes) {
    const digest = await crypto.subtle.digest("SHA-256", bufferOrBytes);
    const view = new Uint8Array(digest);
    let hex = "";
    for (let i = 0; i < view.length; i++) {
        hex += view[i].toString(16).padStart(2, "0");
    }
    return hex;
}

function encodeCanonicalModel(model) {
    return JSON.stringify({
        schema: model.schema,
        rendererVersion: model.rendererVersion,
        protocol: model.protocol,
        assets: model.assets.map((asset) => ({
            role: asset.role,
            path: asset.path,
            url: asset.url,
            sha256: asset.sha256,
            bytes: asset.bytes,
            mime: asset.mime,
            policy: asset.policy,
        })),
        templateHash: model.templateHash,
        workerHash: model.workerHash,
    });
}

function isSafeRelativePath(path) {
    if (typeof path !== "string" || !path || path.startsWith("/") || path.endsWith("/")) return false;
    if (path.includes("\\") || path.includes("?") || path.includes("#")) return false;
    const segments = path.split("/");
    return segments.every((seg) => seg.length > 0 && seg !== "." && seg !== "..");
}

function isStartupSwAsset(asset) {
    return asset?.policy === "immutable-sw-startup";
}

function isMermaidEngine(asset) {
    return isStartupSwAsset(asset) && asset.role === "mermaid-engine" &&
        asset.path === "kodex-mermaid.js" && asset.mime === "text/javascript" &&
        asset.url === `${asset.path}?h=${asset.sha256}`;
}

function isLazySwAsset(asset) {
    return asset?.policy === "immutable-sw-lazy";
}

function isSwCacheableAsset(asset) {
    return isStartupSwAsset(asset) || isLazySwAsset(asset);
}

function canonicalAssetUrl(asset) {
    if (!asset || typeof asset.url !== "string") return null;
    try {
        const resolved = new URL(asset.url, scopeHref);
        if (resolved.origin !== scopeUrl.origin || !resolved.href.startsWith(scopeHref)) return null;
        return resolved.href;
    } catch {
        return null;
    }
}

async function validateManifestRecord(manifest, { requireIndexSha = true } = {}) {
    if (!manifest || typeof manifest !== "object" || Array.isArray(manifest)) return null;
    if (typeof manifest.release !== "string" || !HEX64_RE.test(manifest.release)) return null;
    if (requireIndexSha && (typeof manifest.indexSha256 !== "string" || !HEX64_RE.test(manifest.indexSha256))) {
        return null;
    }
    const model = manifest.model;
    if (!model || typeof model !== "object" || Array.isArray(model)) return null;
    if (model.schema !== SHELL_SCHEMA_VERSION) return null;
    if (typeof model.rendererVersion !== "string" || !model.rendererVersion.trim()) return null;
    if (typeof model.protocol !== "string" || !model.protocol.trim()) return null;
    if (typeof model.templateHash !== "string" || !HEX64_RE.test(model.templateHash)) return null;
    if (typeof model.workerHash !== "string" || !HEX64_RE.test(model.workerHash)) return null;
    if (!Array.isArray(model.assets) || model.assets.length === 0) return null;

    const seenPaths = new Set();
    let prev = null;
    for (const asset of model.assets) {
        if (!asset || typeof asset !== "object") return null;
        if (typeof asset.role !== "string" || !asset.role) return null;
        if (!isSafeRelativePath(asset.path) || seenPaths.has(asset.path)) return null;
        seenPaths.add(asset.path);
        if (typeof asset.url !== "string" || !canonicalAssetUrl(asset)) return null;
        if (typeof asset.sha256 !== "string" || !HEX64_RE.test(asset.sha256)) return null;
        if (!Number.isInteger(asset.bytes) || asset.bytes <= 0) return null;
        if (typeof asset.mime !== "string" || !asset.mime) return null;
        if (typeof asset.policy !== "string" || !asset.policy) return null;
        if ((asset.role === "mermaid-engine" || asset.path === "kodex-mermaid.js") && !isMermaidEngine(asset)) return null;
        if (prev) {
            const roleCmp = compareUtf8(prev.role, asset.role);
            const pathCmp = roleCmp === 0 ? compareUtf8(prev.path, asset.path) : roleCmp;
            if (pathCmp >= 0) return null;
        }
        prev = asset;
    }

    if (!hasWebCrypto()) return null;
    const canonicalBytes = new TextEncoder().encode(encodeCanonicalModel(model));
    const computedRelease = await sha256Hex(canonicalBytes);
    if (computedRelease !== manifest.release) return null;

    const startupAssets = model.assets.filter(isStartupSwAsset);
    if (startupAssets.length === 0) return null;

    return {
        release: manifest.release,
        indexSha256: manifest.indexSha256 ?? null,
        model,
        startupAssets,
    };
}

function extractEmbeddedManifestRelease(htmlText) {
    const marker = '<script id="kodex-shell-manifest" type="application/json">';
    const start = htmlText.indexOf(marker);
    if (start < 0) return null;
    const end = htmlText.indexOf("</script>", start + marker.length);
    if (end <= start) return null;
    const raw = htmlText.slice(start + marker.length, end).trim();
    if (!raw || raw === "{}") return null;
    try {
        const parsed = JSON.parse(raw);
        if (typeof parsed?.release === "string" && HEX64_RE.test(parsed.release)) {
            return parsed.release;
        }
    } catch {
        // Malformed embedded manifest.
    }
    return null;
}

function mimeMatches(response, expectedMime) {
    const actual = (response.headers.get("Content-Type") || "").split(";")[0].trim().toLowerCase();
    const expected = expectedMime.toLowerCase();
    if (!actual) return false;
    if (actual === expected) return true;
    if (expected === "text/javascript" && actual === "application/javascript") return true;
    if (expected === "font/ttf" && (actual === "application/font-sfnt" || actual === "application/x-font-ttf")) return true;
    return false;
}

function clientIsInScope(source) {
    if (!source || typeof source.url !== "string") return false;
    try {
        const u = new URL(source.url);
        return u.origin === scopeUrl.origin && u.href.startsWith(scopeHref);
    } catch {
        return false;
    }
}

async function readBoundedBytes(response, maxBytes) {
    const reader = response.body?.getReader?.();
    if (!reader) {
        const buf = await response.arrayBuffer();
        if (buf.byteLength > maxBytes) throw new Error(`Response exceeds ${maxBytes} bytes`);
        return new Uint8Array(buf);
    }
    const chunks = [];
    let total = 0;
    try {
        while (true) {
            const { value, done } = await reader.read();
            if (done) break;
            if (!value || value.byteLength === 0) continue;
            total += value.byteLength;
            if (total > maxBytes) throw new Error(`Response exceeds ${maxBytes} bytes`);
            chunks.push(value);
        }
    } catch (error) {
        void reader.cancel().catch(() => {});
        throw error;
    } finally {
        reader.releaseLock();
    }
    const out = new Uint8Array(total);
    let offset = 0;
    for (const chunk of chunks) {
        out.set(chunk, offset);
        offset += chunk.byteLength;
    }
    return out;
}

async function fetchFreshManifest() {
    if (!hasWebCrypto()) return null;
    const manifestUrl = new URL("asset-manifest.json", scopeHref).href;
    const response = await fetch(manifestUrl, {
        method: "GET",
        mode: "same-origin",
        credentials: "omit",
        cache: "no-store",
        redirect: "error",
        referrerPolicy: "strict-origin",
        headers: { "Accept": "application/json" },
    });
    if (!response.ok || response.status !== 200 || response.redirected || response.type === "opaque") {
        return null;
    }
    const bytes = await readBoundedBytes(response, MAX_MANIFEST_BYTES);
    const parsed = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes));
    return validateManifestRecord(parsed, { requireIndexSha: true });
}

async function fetchVerifiedIndexHtml(expectedRelease, expectedIndexSha256) {
    if (!hasWebCrypto()) return null;
    const indexUrl = new URL("./", scopeHref).href;
    const response = await fetch(indexUrl, {
        method: "GET",
        mode: "same-origin",
        credentials: "omit",
        cache: "no-store",
        redirect: "error",
        referrerPolicy: "strict-origin",
        headers: { "Accept": "text/html" },
    });
    if (!response.ok || response.status !== 200 || response.redirected || response.type === "opaque") {
        return null;
    }
    if (!mimeMatches(response, "text/html")) return null;
    const htmlBytes = await readBoundedBytes(response, MAX_INDEX_HTML_BYTES);
    const actualSha = await sha256Hex(htmlBytes);
    if (actualSha !== expectedIndexSha256) return null;
    const htmlText = new TextDecoder("utf-8", { fatal: true }).decode(htmlBytes);
    if (extractEmbeddedManifestRelease(htmlText) !== expectedRelease) return null;
    return htmlBytes;
}

function freshJsonResponse(payload) {
    return new Response(JSON.stringify(payload), {
        status: 200,
        headers: {
            "Content-Type": "application/json; charset=utf-8",
            "Cache-Control": "no-store",
        },
    });
}

function freshHtmlResponse(htmlBytes, release) {
    return new Response(htmlBytes, {
        status: 200,
        headers: {
            "Content-Type": "text/html; charset=utf-8",
            "Cache-Control": "no-cache",
            "X-Kodex-Shell-Snapshot": release,
        },
    });
}

function offlineRetryPageResponse() {
    const html = `<!doctype html>
<html lang="en">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="color-scheme" content="light dark">
    <title>Kodex Web - Offline</title>
    <style>
        html, body { height: 100%; margin: 0; font: 1rem/1.5 system-ui, -apple-system, sans-serif; color-scheme: light dark; background: light-dark(#F9F9FF, #111318); color: light-dark(#191C20, #E1E2E9); display: grid; align-items: start; padding: 3rem 1rem; box-sizing: border-box; }
        .card { max-width: 26rem; width: 100%; margin: 0 auto; padding: 1.5rem; border-radius: 10px; border: 1px solid light-dark(#C4C6D0, #44474F); background: light-dark(#F3F3FA, #191C23); }
        h1 { margin: 0 0 .75rem; font-size: 1.35rem; }
        p { margin: 0 0 1rem; font-size: .925rem; color: light-dark(#44474E, #C4C6D0); }
        button { border: 1px solid transparent; border-radius: 6px; padding: .55rem .9rem; font: inherit; font-weight: 600; background: light-dark(#2E5DA8, #AEC6FF); color: light-dark(#FFFFFF, #002E69); cursor: pointer; }
    </style>
</head>
<body>
    <main class="card" role="alert">
        <h1>Kodex Web is offline</h1>
        <p id="offline-status">Cannot reach the Kodex server and no verified static shell snapshot is available yet.</p>
        <button id="offline-retry" type="button">Try again</button>
    </main>
    <script>
        document.getElementById("offline-retry").addEventListener("click", () => location.reload());
        window.addEventListener("online", () => location.reload(), { once: true });
    </script>
</body>
</html>`;
    return new Response(html, {
        status: 503,
        headers: {
            "Content-Type": "text/html; charset=utf-8",
            "Cache-Control": "no-store",
            "X-Kodex-Shell-Offline": "1",
        },
    });
}

async function openShellCachesIfExist() {
    if (typeof caches?.has !== "function") return null;
    const [hasMeta, hasObj] = await Promise.all([caches.has(META_CACHE), caches.has(OBJECTS_CACHE)]);
    if (!hasMeta || !hasObj) return null;
    const [metaCache, objCache] = await Promise.all([caches.open(META_CACHE), caches.open(OBJECTS_CACHE)]);
    return { metaCache, objCache };
}

async function openShellCachesForWrite() {
    const [metaCache, objCache] = await Promise.all([caches.open(META_CACHE), caches.open(OBJECTS_CACHE)]);
    return { metaCache, objCache };
}

async function readCurrentRelease(metaCache) {
    const resp = await metaCache.match(CURRENT_KEY);
    if (!resp) return null;
    try {
        const parsed = await resp.json();
        if (parsed?.schema === SHELL_SCHEMA_VERSION && typeof parsed?.release === "string" && HEX64_RE.test(parsed.release)) {
            return parsed.release;
        }
    } catch {
        // Corrupt current pointer treated as absent.
    }
    return null;
}

async function readSnapshotMeta(metaCache, release) {
    if (!HEX64_RE.test(release)) return null;
    const resp = await metaCache.match(snapshotMetaKey(release));
    if (!resp) return null;
    try {
        const parsed = await resp.json();
        if (parsed?.schema !== SHELL_SCHEMA_VERSION || parsed?.release !== release) return null;
        return await validateManifestRecord(parsed, { requireIndexSha: true });
    } catch {
        return null;
    }
}

async function listSnapshotReleases(metaCache) {
    const keys = await metaCache.keys();
    const releases = new Set();
    for (const req of keys) {
        if (!req.url.startsWith(SNAPSHOT_PREFIX)) continue;
        const rest = req.url.slice(SNAPSHOT_PREFIX.length);
        const slash = rest.indexOf("/");
        if (slash > 0) {
            const release = rest.slice(0, slash);
            if (HEX64_RE.test(release)) releases.add(release);
        }
    }
    return releases;
}

async function findAssetInSnapshots(canonicalUrl) {
    const opened = await openShellCachesIfExist();
    if (!opened) return null;
    const { metaCache } = opened;
    const current = await readCurrentRelease(metaCache);
    const ordered = [];
    if (current) ordered.push(current);
    if (activeStagingRelease && activeStagingRelease !== current) ordered.push(activeStagingRelease);
    for (const r of await listSnapshotReleases(metaCache)) {
        if (!ordered.includes(r)) ordered.push(r);
    }
    for (const release of ordered) {
        const snapshot = await readSnapshotMeta(metaCache, release);
        if (!snapshot) continue;
        for (const asset of snapshot.model.assets) {
            if (!isSwCacheableAsset(asset)) continue;
            if (canonicalAssetUrl(asset) === canonicalUrl) {
                return { release, asset, snapshot };
            }
        }
    }
    return null;
}

async function checkNavAdmissible(metaCache, objCache, release) {
    if (!hasWebCrypto()) return null;
    const snapshot = await readSnapshotMeta(metaCache, release);
    if (!snapshot) return null;
    const htmlResp = await metaCache.match(snapshotHtmlKey(release));
    if (!htmlResp) return null;
    const htmlBytes = new Uint8Array(await htmlResp.arrayBuffer());
    if ((await sha256Hex(htmlBytes)) !== snapshot.indexSha256) return null;
    const htmlText = new TextDecoder("utf-8", { fatal: true }).decode(htmlBytes);
    if (extractEmbeddedManifestRelease(htmlText) !== release) return null;

    const objKeys = new Set((await objCache.keys()).map((req) => req.url));
    for (const asset of snapshot.startupAssets) {
        const u = canonicalAssetUrl(asset);
        if (!u || !objKeys.has(u)) return null;
    }
    return { snapshot, htmlBytes };
}

async function hasStorageHeadroom(neededBytes) {
    if (!neededBytes || neededBytes <= 0) return true;
    try {
        const estimate = await navigator.storage?.estimate?.();
        if (estimate && typeof estimate.quota === "number" && estimate.quota > 0 && typeof estimate.usage === "number") {
            return (estimate.quota - estimate.usage) >= neededBytes;
        }
    } catch {
        // Storage estimate is advisory only.
    }
    return true;
}

async function queryClientRelease(client) {
    return new Promise((resolve) => {
        let settled = false;
        let channel;
        const finish = (value) => {
            if (settled) return;
            settled = true;
            clearTimeout(timer);
            channel?.port1.close();
            resolve(value);
        };
        const timer = setTimeout(() => finish({ timedOut: true, release: null }), CLIENT_QUERY_TIMEOUT_MS);
        try {
            channel = new MessageChannel();
            channel.port1.onmessage = (event) => {
                const rel = event?.data?.release;
                finish({
                    timedOut: false,
                    release: typeof rel === "string" && HEX64_RE.test(rel) ? rel : null,
                });
            };
            client.postMessage({ type: "query-active-release" }, [channel.port2]);
        } catch {
            finish({ timedOut: true, release: null });
        }
    });
}

async function runMarkAndSweepGc(extraPinnedReleases = []) {
    const opened = await openShellCachesIfExist();
    if (!opened) return { skipped: true };
    const { metaCache, objCache } = opened;
    const pinnedReleases = new Set(extraPinnedReleases.filter((r) => typeof r === "string" && HEX64_RE.test(r)));

    const current = await readCurrentRelease(metaCache);
    if (current) pinnedReleases.add(current);
    if (activeStagingRelease) pinnedReleases.add(activeStagingRelease);

    const windows = await self.clients.matchAll({ type: "window", includeUncontrolled: true });
    const liveClients = windows.filter((client) => {
        if (!clientIsInScope(client)) return false;
        const url = new URL(client.url);
        if (url.pathname !== scopePath && url.pathname !== `${scopePath}index.html`) return false;
        if (url.searchParams.has("device")) return false;
        return clientReleaseMap.has(client.id) || !url.search || url.search === "?kodex-recover=1";
    });
    const liveIds = new Set(liveClients.map((c) => c.id));
    for (const id of [...clientReleaseMap.keys()]) {
        if (!liveIds.has(id)) clientReleaseMap.delete(id);
    }

    let retainAllConservatively = false;
    const unknown = liveClients.filter((client) => {
        const known = clientReleaseMap.get(client.id);
        if (known) pinnedReleases.add(known);
        return !known;
    });
    const replies = await Promise.all(unknown.map(async (client) => ({
        id: client.id,
        reply: await queryClientRelease(client),
    })));
    let controlledIds;
    for (const { id, reply } of replies) {
        if (!reply.timedOut && reply.release) {
            clientReleaseMap.set(id, reply.release);
            pinnedReleases.add(reply.release);
        } else if (reply.timedOut) {
            const known = clientReleaseMap.get(id);
            if (known) {
                pinnedReleases.add(known);
            } else {
                controlledIds ??= new Set((await self.clients.matchAll({ type: "window" })).map((client) => client.id));
                // Conservative retention: never evict objects a frozen/unresponsive client may still need.
                if (controlledIds.has(id)) retainAllConservatively = true;
            }
        }
    }

    const allReleases = await listSnapshotReleases(metaCache);
    if (retainAllConservatively) {
        for (const r of allReleases) pinnedReleases.add(r);
    }

    const pinnedUrls = new Set(inFlightUrls);
    for (const r of pinnedReleases) {
        const snap = await readSnapshotMeta(metaCache, r);
        if (!snap) continue;
        for (const asset of snap.model.assets) {
            if (!isSwCacheableAsset(asset)) continue;
            const u = canonicalAssetUrl(asset);
            if (u) pinnedUrls.add(u);
        }
    }

    // Step 1: Delete unreferenced snapshots first.
    let removedSnapshots = 0;
    for (const r of allReleases) {
        if (pinnedReleases.has(r)) continue;
        await metaCache.delete(snapshotMetaKey(r));
        await metaCache.delete(snapshotHtmlKey(r));
        removedSnapshots++;
    }

    // Step 2: Delete orphaned static objects only after expired snapshots are removed.
    let removedObjects = 0;
    const objKeys = await objCache.keys();
    for (const req of objKeys) {
        if (!pinnedUrls.has(req.url)) {
            await objCache.delete(req);
            removedObjects++;
        }
    }

    return {
        skipped: false,
        retainAllConservatively,
        pinnedReleases: [...pinnedReleases],
        removedSnapshots,
        removedObjects,
    };
}

async function verifyResponseMatchesAsset(response, canonicalUrl, asset) {
    if (!hasWebCrypto()) return false;
    if (!response || !response.ok || response.status !== 200 || response.redirected) return false;
    if (response.type === "opaque" || response.type === "opaqueredirect") return false;
    if (response.url && response.url !== canonicalUrl) return false;
    if (!mimeMatches(response, asset.mime)) return false;
    const clone = response.clone();
    const buf = await clone.arrayBuffer();
    if (buf.byteLength !== asset.bytes) return false;
    const actualSha = await sha256Hex(buf);
    return actualSha === asset.sha256;
}

async function putObjectNative(objCache, canonicalUrl, response, pinnedReleases, allowQuotaRetry = true) {
    try {
        await objCache.put(canonicalUrl, response);
        return true;
    } catch (error) {
        if (allowQuotaRetry && isQuotaError(error)) {
            await runMarkAndSweepGc(pinnedReleases);
        }
        throw error;
    }
}

async function storeVerifiedFontBuffer(objCache, canonicalUrl, asset, rawBuffer, pinnedReleases) {
    // Font-only exception: strictly limited to verified startup font/ttf ArrayBuffers from the page.
    if (!hasWebCrypto()) return false;
    if (asset.mime !== "font/ttf" || !asset.role.startsWith("startup-font-")) return false;
    if (!(rawBuffer instanceof ArrayBuffer) || rawBuffer.byteLength !== asset.bytes) return false;
    const actualSha = await sha256Hex(rawBuffer);
    if (actualSha !== asset.sha256) return false;

    const makeResponse = () => new Response(rawBuffer.slice(0), {
        status: 200,
        headers: {
            "Content-Type": "font/ttf",
            "Content-Length": String(rawBuffer.byteLength),
            "Cache-Control": "public, max-age=31536000, immutable",
        },
    });
    try {
        await objCache.put(canonicalUrl, makeResponse());
        return true;
    } catch (error) {
        if (isQuotaError(error)) {
            await runMarkAndSweepGc(pinnedReleases);
            try {
                await objCache.put(canonicalUrl, makeResponse());
                return true;
            } catch {
                return false;
            }
        }
        return false;
    }
}

async function fillSingleStartupAsset(objCache, canonicalUrl, asset, {
    firstVisitUncontrolled = false,
    fontBuffers = null,
    cacheMode = "default",
    pinnedReleases = [],
}) {
    if (await objCache.match(canonicalUrl)) return true;

    if (fontBuffers && Object.prototype.hasOwnProperty.call(fontBuffers, canonicalUrl)) {
        const stored = await storeVerifiedFontBuffer(objCache, canonicalUrl, asset, fontBuffers[canonicalUrl], pinnedReleases);
        if (stored) return true;
    }

    // The engine alone has no corresponding page startup request to reuse on the first visit.
    const fetchOptions = {
        method: "GET", mode: "same-origin", credentials: "omit", redirect: "error",
        cache: firstVisitUncontrolled && !isMermaidEngine(asset) ? "only-if-cached" : cacheMode,
    };

    inFlightUrls.add(canonicalUrl);
    try {
        for (let attempt = 0; attempt < 2; attempt++) {
            let response;
            try {
                response = await fetch(canonicalUrl, fetchOptions);
            } catch {
                return false;
            }
            if (!(await verifyResponseMatchesAsset(response, canonicalUrl, asset))) {
                return false;
            }
            try {
                await putObjectNative(objCache, canonicalUrl, response, pinnedReleases, attempt === 0);
                return true;
            } catch (error) {
                if (attempt === 0 && isQuotaError(error)) {
                    // GC already ran inside putObjectNative; retry this asset at most once.
                    continue;
                }
                return false;
            }
        }
        return false;
    } finally {
        inFlightUrls.delete(canonicalUrl);
    }
}

async function tryCommitReleasePointer(metaCache, objCache, release) {
    const admissible = await checkNavAdmissible(metaCache, objCache, release);
    if (!admissible) return false;

    // Re-check authoritative network release before advancing `current` (handles rollback & concurrent deploy).
    const fresh = await fetchFreshManifest();
    if (!fresh || fresh.release !== release) return false;

    const putPointer = () => metaCache.put(
        CURRENT_KEY,
        freshJsonResponse({ schema: SHELL_SCHEMA_VERSION, release }),
    );
    try {
        await putPointer();
    } catch (error) {
        if (isQuotaError(error)) {
            await runMarkAndSweepGc([release]);
            await putPointer();
        } else {
            throw error;
        }
    }
    return true;
}

async function stageAndMaybeCommitRelease({ expectedRelease, expectedProtocol, firstVisitUncontrolled, fontBuffers }) {
    if (!hasWebCrypto()) return { ok: false, reason: "no-webcrypto" };
    if (expectedRelease && expectedProtocol) {
        const opened = await openShellCachesIfExist();
        if (opened) {
            const current = await readCurrentRelease(opened.metaCache);
            if (current === expectedRelease) {
                const admissible = await checkNavAdmissible(opened.metaCache, opened.objCache, expectedRelease);
                if (admissible && admissible.snapshot.model.protocol === expectedProtocol) {
                    return { ok: true, release: expectedRelease, committed: true, staged: false, alreadyCommitted: true };
                }
            }
        }
    }
    const fresh = await fetchFreshManifest();
    if (!fresh) return { ok: false, reason: "manifest-unavailable" };
    if (expectedRelease && fresh.release !== expectedRelease) {
        return { ok: false, reason: "release-changed", serverRelease: fresh.release };
    }
    if (expectedProtocol && fresh.model.protocol !== expectedProtocol) {
        return { ok: false, reason: "protocol-changed", serverRelease: fresh.release };
    }

    const release = fresh.release;
    activeStagingRelease = release;
    try {
        const htmlBytes = await fetchVerifiedIndexHtml(release, fresh.indexSha256);
        if (!htmlBytes) return { ok: false, reason: "index-verify-failed" };

        const { metaCache, objCache } = await openShellCachesForWrite();
        const existingKeys = new Set((await objCache.keys()).map((req) => req.url));
        const missingBytes = fresh.startupAssets.reduce((sum, asset) => {
            const u = canonicalAssetUrl(asset);
            return u && existingKeys.has(u) ? sum : sum + asset.bytes;
        }, 0);

        if (!(await hasStorageHeadroom(missingBytes + htmlBytes.byteLength))) {
            await runMarkAndSweepGc([release]);
            if (!(await hasStorageHeadroom(missingBytes + htmlBytes.byteLength))) {
                return { ok: false, reason: "quota-tight" };
            }
        }

        const writeSnapshot = async () => {
            await metaCache.put(snapshotMetaKey(release), freshJsonResponse({
                schema: SHELL_SCHEMA_VERSION,
                release,
                indexSha256: fresh.indexSha256,
                model: fresh.model,
            }));
            await metaCache.put(snapshotHtmlKey(release), freshHtmlResponse(htmlBytes, release));
        };
        try {
            await writeSnapshot();
        } catch (error) {
            if (isQuotaError(error)) {
                await runMarkAndSweepGc([release]);
                try {
                    await writeSnapshot();
                } catch {
                    return { ok: false, reason: "quota-exceeded" };
                }
            } else {
                return { ok: false, reason: "storage-error" };
            }
        }

        let allFilled = true;
        // Persist donated fonts and HTTP-cache hits before waiting on the deferred engine download.
        const ordered = [...fresh.startupAssets].sort((a, b) => Number(isMermaidEngine(a)) - Number(isMermaidEngine(b)));
        for (const asset of ordered) {
            const u = canonicalAssetUrl(asset);
            if (!u) {
                allFilled = false;
                continue;
            }
            const ok = await fillSingleStartupAsset(objCache, u, asset, {
                firstVisitUncontrolled,
                fontBuffers,
                cacheMode: "default",
                pinnedReleases: [release],
            });
            if (!ok) allFilled = false;
        }

        let committed = false;
        if (allFilled) {
            committed = await tryCommitReleasePointer(metaCache, objCache, release);
        }
        await runMarkAndSweepGc([release]);
        return { ok: true, release, committed, staged: !committed };
    } finally {
        if (activeStagingRelease === release) activeStagingRelease = null;
    }
}

async function handleRevalidateRelease() {
    if (!hasWebCrypto()) return { revoked: false, reason: "no-webcrypto" };
    const opened = await openShellCachesIfExist();
    if (!opened) return { revoked: false, reason: "no-cache" };
    const { metaCache } = opened;
    const current = await readCurrentRelease(metaCache);
    if (!current) return { revoked: false, reason: "no-current" };
    let fresh;
    try {
        fresh = await fetchFreshManifest();
    } catch {
        return { revoked: false, reason: "fetch-failed" };
    }
    if (!fresh) return { revoked: false, reason: "manifest-invalid" };
    if (fresh.release !== current) {
        // Immediately revoke stale pointer while keeping O[u] alive for active old tabs.
        await metaCache.delete(CURRENT_KEY);
        return { revoked: true, previousRelease: current, serverRelease: fresh.release };
    }
    return { revoked: false, serverRelease: fresh.release };
}

async function handleInvalidateAsset(rawUrl) {
    if (typeof rawUrl !== "string") return { ok: false, reason: "invalid-url" };
    let canonicalUrl;
    try {
        const parsed = new URL(rawUrl, scopeHref);
        if (parsed.origin !== scopeUrl.origin || !parsed.href.startsWith(scopeHref)) {
            return { ok: false, reason: "out-of-scope" };
        }
        canonicalUrl = parsed.href;
    } catch {
        return { ok: false, reason: "bad-url" };
    }

    const found = await findAssetInSnapshots(canonicalUrl);
    if (!found) return { ok: false, reason: "unknown-asset" };

    const opened = await openShellCachesIfExist();
    if (!opened) return { ok: true, deleted: false };
    const { metaCache, objCache } = opened;
    const deleted = await objCache.delete(canonicalUrl);
    forceReloadUrls.add(canonicalUrl);
    const current = await readCurrentRelease(metaCache);
    if (current) {
        const currentSnap = await readSnapshotMeta(metaCache, current);
        const inCurrentStartup = currentSnap?.startupAssets?.some((a) => canonicalAssetUrl(a) === canonicalUrl);
        if (inCurrentStartup) {
            await metaCache.delete(CURRENT_KEY);
        }
    }
    return { ok: true, deleted, url: canonicalUrl };
}

async function handleBoundedRepairAsset(rawUrl, requestedRelease) {
    if (!hasWebCrypto()) return { ok: false, repaired: false, reason: "no-webcrypto" };
    if (typeof rawUrl !== "string") return { ok: false, repaired: false, reason: "invalid-url" };
    let canonicalUrl;
    try {
        const parsed = new URL(rawUrl, scopeHref);
        if (parsed.origin !== scopeUrl.origin || !parsed.href.startsWith(scopeHref)) {
            return { ok: false, repaired: false, reason: "out-of-scope" };
        }
        canonicalUrl = parsed.href;
    } catch {
        return { ok: false, repaired: false, reason: "bad-url" };
    }

    const found = await findAssetInSnapshots(canonicalUrl);
    if (!found) return { ok: false, repaired: false, reason: "unknown-asset" };
    if (requestedRelease && found.release !== requestedRelease) {
        // Also check if requestedRelease itself owns this exact asset URL.
        const opened = await openShellCachesIfExist();
        const reqSnap = opened ? await readSnapshotMeta(opened.metaCache, requestedRelease) : null;
        const reqAsset = reqSnap?.model?.assets?.find((a) => isSwCacheableAsset(a) && canonicalAssetUrl(a) === canonicalUrl);
        if (!reqAsset) return { ok: false, repaired: false, reason: "release-mismatch" };
        found.release = requestedRelease;
        found.asset = reqAsset;
    }

    const budgetKey = `${found.release}:${canonicalUrl}`;
    if (repairedKeyBudget.has(budgetKey)) {
        return { ok: false, repaired: false, reason: "repair-budget-exhausted" };
    }
    repairedKeyBudget.add(budgetKey);

    const { metaCache, objCache } = await openShellCachesForWrite();
    await objCache.delete(canonicalUrl);
    const ok = await fillSingleStartupAsset(objCache, canonicalUrl, found.asset, {
        firstVisitUncontrolled: false,
        cacheMode: "reload",
        pinnedReleases: [found.release],
    });
    if (!ok) {
        const current = await readCurrentRelease(metaCache);
        if (current === found.release && isStartupSwAsset(found.asset)) {
            await metaCache.delete(CURRENT_KEY);
        }
        return { ok: false, repaired: false, reason: "reload-verify-failed" };
    }
    return { ok: true, repaired: true, url: canonicalUrl };
}

function isBypassPath(relPath) {
    if (relPath === "api" || relPath.startsWith("api/")) return true;
    if (relPath === "auth" || relPath.startsWith("auth/")) return true;
    if (relPath.startsWith("rpc/") || relPath.startsWith("agent/") || relPath.startsWith("downloads/") || relPath.startsWith("connect.")) {
        return true;
    }
    if (relPath === "sw.js" || relPath === "asset-manifest.json" || relPath === "version.txt") return true;
    if (relPath.startsWith("sqlite/") ||
        relPath === "kodex-sqlite-client.js" ||
        relPath === "kodex-sqlite.worker.js" ||
        relPath === "kodex-sqlite-runtime.js" ||
        relPath === "sqlite3.wasm") {
        return true;
    }
    if (relPath.startsWith("third-party/") || relPath.endsWith(".map") || relPath.endsWith(".LICENSE.txt")) {
        return true;
    }
    return false;
}

function isCandidateImmutableSwUrl(url, relPath) {
    if (url.search === "") {
        return !relPath.includes("/") && /^[0-9a-f]{64}\.wasm$/.test(relPath);
    }
    if (!/^\?h=[0-9a-f]{64}$/.test(url.search)) return false;
    return relPath === "browser-auth.js" ||
        relPath === "browser-auth.css" ||
        relPath === "kodex-web.js" ||
        relPath === "kodex-mermaid.js" ||
        (relPath.startsWith("composeResources/") && relPath.endsWith(".ttf"));
}

async function handleNavigationFetch(request) {
    try {
        const opened = await openShellCachesIfExist();
        if (opened) {
            const { metaCache, objCache } = opened;
            const current = await readCurrentRelease(metaCache);
            if (current) {
                const admissible = await checkNavAdmissible(metaCache, objCache, current);
                if (admissible) {
                    return freshHtmlResponse(admissible.htmlBytes, current);
                }
            }
        }
    } catch {
        // Fall through to network on any cache read or verification failure.
    }
    try {
        return await fetch(request);
    } catch {
        return offlineRetryPageResponse();
    }
}

async function handleImmutableAssetFetch(event, request, canonicalUrl) {
    const forcedReload = forceReloadUrls.has(canonicalUrl);
    const fromRecoveryDoc = typeof request.referrer === "string" && request.referrer.includes("kodex-recover=1");
    const bypassCache = request.cache === "reload" || forcedReload;
    if (!bypassCache) {
        try {
            const opened = await openShellCachesIfExist();
            if (opened) {
                const cached = await opened.objCache.match(canonicalUrl);
                if (cached) {
                    // Hot read path: return the native cached Response directly without full-body re-buffering.
                    return cached;
                }
            }
        } catch {
            // Fall through to network on CacheStorage error.
        }
    }

    const found = await findAssetInSnapshots(canonicalUrl).catch(() => null);
    if (!found) {
        // Never substitute across releases by logical name; pass straight to origin.
        // Recovery documents bypass potentially stale HTTP cache for keys unknown to this SW.
        if (bypassCache || fromRecoveryDoc) {
            return fetch(canonicalUrl, {
                method: "GET",
                mode: "same-origin",
                credentials: "omit",
                redirect: "error",
                cache: "reload",
            });
        }
        return fetch(request);
    }

    const networkResp = bypassCache
        ? await fetch(canonicalUrl, { method: "GET", mode: "same-origin", credentials: "omit", redirect: "error", cache: "reload" })
        : await fetch(request);
    if (!networkResp.ok || networkResp.status !== 200 || networkResp.redirected || networkResp.type === "opaque") {
        return networkResp;
    }
    if (!hasWebCrypto()) {
        return networkResp;
    }

    const valid = await verifyResponseMatchesAsset(networkResp, canonicalUrl, found.asset);
    if (!valid) {
        return new Response("Static asset integrity verification failed.", {
            status: 502,
            headers: { "Content-Type": "text/plain; charset=utf-8", "Cache-Control": "no-store" },
        });
    }

    forceReloadUrls.delete(canonicalUrl);
    const forPage = networkResp.clone();
    event.waitUntil(serializeWrite(async () => {
        try {
            const { metaCache, objCache } = await openShellCachesForWrite();
            await putObjectNative(objCache, canonicalUrl, networkResp, [found.release], true);
            if (isStartupSwAsset(found.asset)) {
                const current = await readCurrentRelease(metaCache);
                if (current !== found.release) {
                    await tryCommitReleasePointer(metaCache, objCache, found.release);
                }
            }
        } catch {
            // Write failure must never discard a valid network response already returned to the page.
        }
    }));
    return forPage;
}

self.addEventListener("install", () => {
    // Keep default lifecycle; never call skipWaiting() or download large bundles on install.
});

self.addEventListener("activate", (event) => {
    // Keep default lifecycle; never call clients.claim().
    // Remove only older schema-version caches belonging to this exact scope.
    event.waitUntil((async () => {
        if (typeof caches?.keys !== "function") return;
        const suffix = `:${encodedScopeKey}`;
        const names = await caches.keys();
        await Promise.all(
            names
                .filter((name) => name.startsWith("kodex-shell-v") && name.endsWith(suffix) && name !== OBJECTS_CACHE && name !== META_CACHE)
                .map((name) => caches.delete(name)),
        );
    })());
});

self.addEventListener("fetch", (event) => {
    const request = event.request;
    if (request.method !== "GET") return;
    if (request.headers.has("Authorization") || request.headers.has("Range")) return;

    let url;
    try {
        url = new URL(request.url);
    } catch {
        return;
    }
    if (url.origin !== scopeUrl.origin || !url.href.startsWith(scopeHref)) return;

    const relPath = url.pathname.slice(scopePath.length);
    if (isBypassPath(relPath)) return;

    if (request.mode === "navigate") {
        // Only canonical query-free root / or index.html may use the cached anonymous snapshot.
        if ((relPath === "" || relPath === "index.html") && url.search === "") {
            event.respondWith(handleNavigationFetch(request));
        }
        return;
    }

    if (isCandidateImmutableSwUrl(url, relPath)) {
        event.respondWith(handleImmutableAssetFetch(event, request, url.href));
    }
});

self.addEventListener("message", (event) => {
    const data = event?.data;
    if (!data || typeof data !== "object") return;
    if (!clientIsInScope(event.source)) return;

    const reply = (payload) => {
        const port = event.ports?.[0];
        if (port && typeof port.postMessage === "function") {
            port.postMessage(payload);
        } else if (event.source && typeof event.source.postMessage === "function") {
            event.source.postMessage(payload);
        }
    };

    switch (data.type) {
        case "ping-shell-schema":
            reply({ type: "shell-schema", schema: SHELL_SCHEMA_VERSION });
            return;

        case "register-client-release":
            if (typeof data.release === "string" && HEX64_RE.test(data.release) && event.source.id) {
                clientReleaseMap.set(event.source.id, data.release);
            }
            reply({ type: "register-client-release-result", ok: true });
            return;

        case "revalidate-release":
            event.waitUntil(serializeWrite(async () => {
                const result = await handleRevalidateRelease();
                reply({ type: "revalidate-release-result", ...result });
            }));
            return;

        case "warm-release": {
            const expectedRelease = typeof data.release === "string" && HEX64_RE.test(data.release) ? data.release : null;
            const expectedProtocol = typeof data.protocol === "string" && data.protocol.trim() ? data.protocol : null;
            if (!expectedRelease || !expectedProtocol) {
                reply({ type: "warm-release-result", ok: false, reason: "invalid-params" });
                return;
            }
            if (event.source.id) clientReleaseMap.set(event.source.id, expectedRelease);
            const firstVisitUncontrolled = data.firstVisitUncontrolled === true;
            const fontBuffers = data.fontBuffers && typeof data.fontBuffers === "object" ? data.fontBuffers : null;
            event.waitUntil(serializeWrite(async () => {
                const result = await stageAndMaybeCommitRelease({
                    expectedRelease,
                    expectedProtocol,
                    firstVisitUncontrolled,
                    fontBuffers,
                });
                reply({ type: "warm-release-result", ...result });
            }));
            return;
        }

        case "invalidate-asset":
            event.waitUntil(serializeWrite(async () => {
                const result = await handleInvalidateAsset(data.url);
                reply({ type: "invalidate-asset-result", ...result });
            }));
            return;

        case "repair-asset": {
            const reqRelease = typeof data.release === "string" && HEX64_RE.test(data.release) ? data.release : null;
            event.waitUntil(serializeWrite(async () => {
                const result = await handleBoundedRepairAsset(data.url, reqRelease);
                reply({ type: "repair-asset-result", ...result });
            }));
            return;
        }

        case "run-gc":
            event.waitUntil(serializeWrite(async () => {
                const result = await runMarkAndSweepGc();
                reply({ type: "run-gc-result", ...result });
            }));
            return;

        default:
            return;
    }
});
