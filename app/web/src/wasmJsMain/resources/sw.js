// Kodex Shell Service Worker (Step D).
// Sole writer for scoped static object cache O[u], immutable release snapshots C[r],
// and single release pointer `current`. Never caches API, auth, query navigations,
// SQLite bundles, or user data; never calls skipWaiting() or clients.claim().
const SHELL_SCHEMA_VERSION = 1;
const MAX_MANIFEST_BYTES = 262_144;
const MAX_INDEX_HTML_BYTES = 262_144;
const CLIENT_QUERY_TIMEOUT_MS = 1_500;
const MANIFEST_FETCH_TIMEOUT_MS = 8_000;
const HTML_FETCH_TIMEOUT_MS = 8_000;
const ASSET_FETCH_TIMEOUT_MS = 15_000;
const STAGE_ASSET_CONCURRENCY = 4;
const HEX64_RE = /^[0-9a-f]{64}$/;

const scopeUrl = new URL("./", self.registration?.scope || self.location.href);
const scopeHref = scopeUrl.href;
const scopePath = scopeUrl.pathname;
const encodedScopeKey = encodeURIComponent(scopePath);
const OBJECTS_CACHE = `kodex-shell-v${SHELL_SCHEMA_VERSION}-obj:${encodedScopeKey}`;
const META_CACHE = `kodex-shell-v${SHELL_SCHEMA_VERSION}-meta:${encodedScopeKey}`;
const CURRENT_KEY = new URL("__kodex_shell__/current", scopeHref).href;
const STATIC_ORIGIN_KEY = new URL("__kodex_shell__/static-origin", scopeHref).href;
const SNAPSHOT_PREFIX = new URL("__kodex_shell__/snapshot/", scopeHref).href;

const snapshotMetaKey = (release) => `${SNAPSHOT_PREFIX}${release}/meta`;
const snapshotHtmlKey = (release) => `${SNAPSHOT_PREFIX}${release}/index.html`;

// In-memory coordination only; persisted CacheStorage entries are the sole commit authority.
// pointerChain serializes only short critical sections: CURRENT_KEY read/write/delete,
// monotonic pointerEpoch bumps, snapshot metadata writes, and non-reentrant GC sweeps.
let pointerChain = Promise.resolve();
let pointerEpoch = 0;
const activeStagingReleases = new Map(); // release -> refCount
const inFlightStages = new Map(); // JSON.stringify([release, protocol, "u"|"f"]) -> StageEntry
const inFlightFetches = new Map(); // canonicalUrl -> Promise<boolean>
const activeAssetWriteUrls = new Map(); // canonicalUrl -> refCount (protects in-flight downloads & write-backs from GC)
const clientReleaseMap = new Map(); // clientId -> release
const repairedKeyBudget = new Set(); // `${release}:${url}` capped at 1 active repair per key
const forceReloadUrls = new Set(); // damaged/invalidated keys forced through cache: "reload" on next recovery fetch

function serializePointerWrite(task) {
    const next = pointerChain.then(task, task);
    pointerChain = next.catch(() => {});
    return next;
}

function retainStagingRelease(release) {
    activeStagingReleases.set(release, (activeStagingReleases.get(release) || 0) + 1);
}

function releaseStagingRelease(release) {
    const next = (activeStagingReleases.get(release) || 0) - 1;
    if (next <= 0) activeStagingReleases.delete(release);
    else activeStagingReleases.set(release, next);
}

function retainAssetWriteUrl(canonicalUrl) {
    activeAssetWriteUrls.set(canonicalUrl, (activeAssetWriteUrls.get(canonicalUrl) || 0) + 1);
}

function releaseAssetWriteUrl(canonicalUrl) {
    const next = (activeAssetWriteUrls.get(canonicalUrl) || 0) - 1;
    if (next <= 0) activeAssetWriteUrls.delete(canonicalUrl);
    else activeAssetWriteUrls.set(canonicalUrl, next);
}

async function withFetchTimeout(timeoutMs, fn) {
    if (typeof AbortSignal?.timeout === "function") {
        return await fn(AbortSignal.timeout(timeoutMs));
    }
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    try {
        return await fn(controller.signal);
    } finally {
        clearTimeout(timer);
    }
}

async function runWithConcurrency(items, limit, worker) {
    const results = new Array(items.length);
    if (items.length === 0) return results;
    let nextIndex = 0;
    const workers = Array.from({ length: Math.min(limit, items.length) }, async () => {
        while (nextIndex < items.length) {
            const index = nextIndex++;
            results[index] = await worker(items[index], index);
        }
    });
    await Promise.all(workers);
    return results;
}

async function writeCurrentPointerLocked(metaCache, release) {
    await metaCache.put(
        CURRENT_KEY,
        freshJsonResponse({ schema: SHELL_SCHEMA_VERSION, release }),
    );
    pointerEpoch++;
}

async function deleteCurrentPointerLocked(metaCache) {
    const deleted = await metaCache.delete(CURRENT_KEY);
    pointerEpoch++;
    return deleted;
}

function computePointerSafe(current, currentDocRelease, { revoked = false, noCacheOrCurrent = false } = {}) {
    const validDocRelease = typeof currentDocRelease === "string" && HEX64_RE.test(currentDocRelease)
        ? currentDocRelease : null;
    if (validDocRelease) {
        return current == null || (HEX64_RE.test(current) && current !== validDocRelease);
    }
    return noCacheOrCurrent || revoked === true;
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

function canonicalStaticOrigin(value) {
    if (!value) return null;
    try {
        const url = new URL(value);
        const host = url.hostname;
        const validHost = host.startsWith("[") || (host.length <= 253 && host.split(".").every(
            label => /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/.test(label)));
        return validHost && url.protocol === "https:" && url.origin === value && url.port !== "0" ? value : null;
    } catch {
        return null;
    }
}

// Independent of release identity. Serialize CacheStorage mutations and ignore late, older probes.
let staticOriginState;
let manifestSequence = 0;
let lastOriginSequence = 0;

function readStaticOrigin() {
    return staticOriginState ??= (async () => {
        const response = await caches.match(STATIC_ORIGIN_KEY, { cacheName: META_CACHE });
        return response ? canonicalStaticOrigin(await response.text()) : null;
    })().catch(() => null);
}

function updateStaticOrigin(sequence, value) {
    if (sequence < lastOriginSequence) return staticOriginState;
    lastOriginSequence = sequence;
    const origin = canonicalStaticOrigin(value);
    staticOriginState = Promise.resolve(staticOriginState).then(async () => {
        const meta = await caches.open(META_CACHE);
        if (origin) await meta.put(STATIC_ORIGIN_KEY, new Response(origin));
        else await meta.delete(STATIC_ORIGIN_KEY);
        return origin;
    }).catch(() => null);
    return staticOriginState;
}

async function fetchFreshManifest() {
    if (!hasWebCrypto()) return null;
    const sequence = ++manifestSequence;
    const manifestUrl = new URL("asset-manifest.json", scopeHref).href;
    return await withFetchTimeout(MANIFEST_FETCH_TIMEOUT_MS, async (signal) => {
        const response = await fetch(manifestUrl, {
            method: "GET",
            mode: "same-origin",
            credentials: "omit",
            cache: "no-store",
            redirect: "error",
            referrerPolicy: "strict-origin",
            headers: { "Accept": "application/json" },
            signal,
        });
        if (response.status !== 200 || response.redirected || response.type === "opaque" || response.url !== manifestUrl) {
            return null;
        }
        await updateStaticOrigin(sequence, response.headers.get("X-Kodex-Static-Origin"));
        const bytes = await readBoundedBytes(response, MAX_MANIFEST_BYTES);
        const parsed = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes));
        return validateManifestRecord(parsed, { requireIndexSha: true });
    });
}

async function fetchVerifiedIndexHtml(expectedRelease, expectedIndexSha256) {
    if (!hasWebCrypto()) return null;
    const indexUrl = new URL("./", scopeHref).href;
    return await withFetchTimeout(HTML_FETCH_TIMEOUT_MS, async (signal) => {
        const response = await fetch(indexUrl, {
            method: "GET",
            mode: "same-origin",
            credentials: "omit",
            cache: "no-store",
            redirect: "error",
            referrerPolicy: "strict-origin",
            headers: { "Accept": "text/html" },
            signal,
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
    });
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
    <title>Kodex - Offline</title>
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
        <h1>Kodex is offline</h1>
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
    for (const stagingRelease of activeStagingReleases.keys()) {
        if (!ordered.includes(stagingRelease)) ordered.push(stagingRelease);
    }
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

function isGcEntryWindow(client) {
    if (!clientIsInScope(client)) return false;
    try {
        const url = new URL(client.url);
        if (url.pathname !== scopePath && url.pathname !== `${scopePath}index.html`) return false;
        return !url.searchParams.has("device");
    } catch {
        return false;
    }
}

async function collectGcClientSnapshot() {
    const knownIdsBeforeMatch = new Set(clientReleaseMap.keys());
    const windows = await self.clients.matchAll({ type: "window", includeUncontrolled: true });
    const liveClients = windows.filter(isGcEntryWindow);
    const liveIds = new Set(liveClients.map((c) => c.id));
    const discoveredReleases = new Map();

    let retainAllConservatively = false;
    const unknown = liveClients.filter((client) => !clientReleaseMap.has(client.id));
    const replies = await Promise.all(unknown.map(async (client) => ({
        id: client.id,
        reply: await queryClientRelease(client),
    })));
    let controlledIds;
    for (const { id, reply } of replies) {
        if (!reply.timedOut && typeof reply.release === "string" && HEX64_RE.test(reply.release)) {
            discoveredReleases.set(id, reply.release);
        } else if (!clientReleaseMap.has(id)) {
            controlledIds ??= new Set((await self.clients.matchAll({ type: "window" })).map((client) => client.id));
            // Conservative retention: never evict objects a controlled client with an unknown release may still need.
            if (controlledIds.has(id)) retainAllConservatively = true;
        }
    }

    return {
        knownIdsBeforeMatch,
        liveIds,
        discoveredReleases,
        retainAllConservatively,
    };
}

async function runGcSweepLocked(snapshot, extraPinnedReleases = []) {
    const opened = await openShellCachesIfExist();
    if (!opened) return { skipped: true };
    const { metaCache, objCache } = opened;
    const pinnedReleases = new Set(extraPinnedReleases.filter((r) => typeof r === "string" && HEX64_RE.test(r)));

    const current = await readCurrentRelease(metaCache);
    if (current) pinnedReleases.add(current);
    for (const stagingRelease of activeStagingReleases.keys()) {
        pinnedReleases.add(stagingRelease);
    }

    let retainAllConservatively = false;
    if (snapshot) {
        for (const [id, rel] of snapshot.discoveredReleases.entries()) {
            if (!clientReleaseMap.has(id)) {
                clientReleaseMap.set(id, rel);
            }
        }
        for (const id of snapshot.knownIdsBeforeMatch) {
            if (!snapshot.liveIds.has(id)) {
                clientReleaseMap.delete(id);
            }
        }
        retainAllConservatively = snapshot.retainAllConservatively === true;
    } else {
        // Emergency in-lock sweep (e.g. QuotaExceededError inside pointerChain):
        // never wait on 1.5s queryClientRelease; conservatively retain snapshots if
        // any controlled in-scope window has an unknown release.
        const controlledWindows = await self.clients.matchAll({ type: "window" });
        for (const client of controlledWindows) {
            if (!isGcEntryWindow(client)) continue;
            if (!clientReleaseMap.has(client.id)) {
                retainAllConservatively = true;
                break;
            }
        }
    }

    for (const rel of clientReleaseMap.values()) {
        if (HEX64_RE.test(rel)) pinnedReleases.add(rel);
    }

    const allReleases = await listSnapshotReleases(metaCache);
    if (retainAllConservatively) {
        for (const r of allReleases) pinnedReleases.add(r);
    }

    const pinnedUrls = new Set([
        ...inFlightFetches.keys(),
        ...activeAssetWriteUrls.keys(),
    ]);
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

async function runMarkAndSweepGc(extraPinnedReleases = []) {
    const snapshot = await collectGcClientSnapshot();
    return serializePointerWrite(() => runGcSweepLocked(snapshot, extraPinnedReleases));
}

function isStaticObject(asset) {
    if (!isSwCacheableAsset(asset)) return false;
    if (asset.role === "app-wasm" || asset.role === "skiko-wasm") {
        return asset.mime === "application/wasm" && asset.path === `${asset.sha256}.wasm` && asset.url === asset.path;
    }
    if (asset.url !== `${asset.path}?h=${asset.sha256}`) return false;
    if (asset.role === "app-script") return asset.path === "kodex-web.js" && asset.mime === "text/javascript";
    if (isMermaidEngine(asset)) return true;
    return asset.mime === "font/ttf" && /^composeResources\/\w[\w.]*\/font\/[\w-]+\.ttf$/.test(asset.path) &&
        ["startup-font-sc", "startup-font-mono-regular", "startup-font-mono-bold",
            "math-font", "symbols-font", "symbols-2-font", "emoji-font", "katex-font"].includes(asset.role);
}

async function fetchVerifiedObject(canonicalUrl, asset, cacheMode, firstVisitUncontrolled = false) {
    const origin = isStaticObject(asset) && await readStaticOrigin();
    const download = (url, mode, cache, timeout = ASSET_FETCH_TIMEOUT_MS) => withFetchTimeout(timeout, async (signal) => {
        const response = await fetch(url, { mode, credentials: "omit", redirect: "error", cache, signal });
        if (response.status !== 200 || response.redirected || response.type === "opaque" ||
            response.type === "opaqueredirect" || response.url !== url || !mimeMatches(response, asset.mime)) {
            void response.body?.cancel().catch(() => {});
            throw new Error("Unexpected static asset response");
        }
        const bytes = await readBoundedBytes(response, asset.bytes);
        if (bytes.byteLength !== asset.bytes || await sha256Hex(bytes) !== asset.sha256) {
            throw new Error("Static asset integrity verification failed");
        }
        return bytes;
    });
    if (origin) {
        try {
            // Leave time for the origin fallback inside the sandbox's 10-second bootstrap.
            const timeout = isMermaidEngine(asset) ? 4_000 : ASSET_FETCH_TIMEOUT_MS;
            return await download(`${origin}/web/${asset.sha256}/${asset.path}`, "cors", cacheMode, timeout);
        } catch {
            // Only this exact release's logical URL may replace the failed object.
            return download(canonicalUrl, "same-origin", cacheMode);
        }
    }
    // Mermaid is not requested by the page at startup, so it needs a real network fetch.
    const cacheOnly = firstVisitUncontrolled && !isMermaidEngine(asset);
    return download(canonicalUrl, "same-origin", cacheOnly ? "only-if-cached" : cacheMode);
}

function verifiedObjectResponse(asset, bytes) {
    return new Response(bytes, { headers: {
        "Content-Type": asset.mime,
        "Content-Length": String(bytes.byteLength),
        "Cache-Control": "public, max-age=31536000, immutable",
    } });
}

async function putVerifiedObject(objCache, canonicalUrl, asset, bytes, pinnedReleases) {
    const put = () => objCache.put(canonicalUrl, verifiedObjectResponse(asset, bytes));
    try {
        await put();
    } catch (error) {
        if (!isQuotaError(error)) throw error;
        await runMarkAndSweepGc(pinnedReleases);
        await put();
    }
}

async function storeVerifiedFontBuffer(objCache, canonicalUrl, asset, rawBuffer, pinnedReleases) {
    // Font-only exception: strictly limited to verified startup font/ttf ArrayBuffers from the page.
    if (!hasWebCrypto()) return false;
    if (asset.mime !== "font/ttf" || !asset.role.startsWith("startup-font-")) return false;
    if (!(rawBuffer instanceof ArrayBuffer) || rawBuffer.byteLength !== asset.bytes) return false;
    const actualSha = await sha256Hex(rawBuffer);
    if (actualSha !== asset.sha256) return false;

    retainAssetWriteUrl(canonicalUrl);
    try {
        await putVerifiedObject(objCache, canonicalUrl, asset, rawBuffer, pinnedReleases);
        return true;
    } catch {
        return false;
    } finally {
        releaseAssetWriteUrl(canonicalUrl);
    }
}

function enqueueFontBuffers(entry, fontBuffers) {
    if (!entry || !entry.acceptingFonts || !fontBuffers || typeof fontBuffers !== "object") return;
    for (const url of Object.keys(fontBuffers)) {
        const buf = fontBuffers[url];
        if (!(buf instanceof ArrayBuffer)) continue;
        let list = entry.pendingFontBuffers.get(url);
        if (!list) {
            list = [];
            entry.pendingFontBuffers.set(url, list);
        }
        list.push(buf);
    }
}

function drainFontCandidates(entry, canonicalUrl) {
    if (!entry || !entry.pendingFontBuffers.has(canonicalUrl)) return [];
    const list = entry.pendingFontBuffers.get(canonicalUrl);
    entry.pendingFontBuffers.delete(canonicalUrl);
    return list;
}

function closeStageEntry(stageKey, entry) {
    if (!entry) return;
    entry.acceptingFonts = false;
    entry.pendingFontBuffers.clear();
    if (stageKey && inFlightStages.get(stageKey) === entry) {
        inFlightStages.delete(stageKey);
    }
}

async function allStartupAssetsPresent(objCache, startupAssets) {
    const existingKeys = new Set((await objCache.keys()).map((req) => req.url));
    for (const asset of startupAssets) {
        const u = canonicalAssetUrl(asset);
        if (!u || !existingKeys.has(u)) return false;
    }
    return true;
}

async function fillSingleStartupAsset(objCache, canonicalUrl, asset, {
    firstVisitUncontrolled = false,
    stageEntry = null,
    cacheMode = "default",
    pinnedReleases = [],
}) {
    if (await objCache.match(canonicalUrl)) {
        drainFontCandidates(stageEntry, canonicalUrl);
        return true;
    }

    const candidates = drainFontCandidates(stageEntry, canonicalUrl);
    for (const candidate of candidates) {
        const stored = await storeVerifiedFontBuffer(objCache, canonicalUrl, asset, candidate, pinnedReleases);
        if (stored) return true;
    }

    if (cacheMode !== "reload" && inFlightFetches.has(canonicalUrl)) {
        return await inFlightFetches.get(canonicalUrl);
    }

    const runFetch = (async () => {
        retainAssetWriteUrl(canonicalUrl);
        try {
            const bytes = await fetchVerifiedObject(canonicalUrl, asset, cacheMode, firstVisitUncontrolled);
            await putVerifiedObject(objCache, canonicalUrl, asset, bytes, pinnedReleases);
            return true;
        } catch {
            return false;
        } finally {
            releaseAssetWriteUrl(canonicalUrl);
        }
    })();

    if (cacheMode === "default" && !firstVisitUncontrolled) {
        inFlightFetches.set(canonicalUrl, runFetch);
        void runFetch.finally(() => {
            if (inFlightFetches.get(canonicalUrl) === runFetch) {
                inFlightFetches.delete(canonicalUrl);
            }
        });
    }
    return await runFetch;
}

async function tryCommitReleasePointer(metaCache, objCache, release) {
    const admissibleBefore = await checkNavAdmissible(metaCache, objCache, release);
    if (!admissibleBefore) return false;

    // Re-check authoritative network release before advancing `current` (handles rollback & concurrent deploy).
    const epochBefore = pointerEpoch;
    let fresh;
    try {
        fresh = await fetchFreshManifest();
    } catch {
        return false;
    }
    if (!fresh || fresh.release !== release) return false;

    return serializePointerWrite(async () => {
        if (pointerEpoch !== epochBefore) {
            const currentNow = await readCurrentRelease(metaCache);
            return currentNow === release && Boolean(await checkNavAdmissible(metaCache, objCache, release));
        }
        const admissibleNow = await checkNavAdmissible(metaCache, objCache, release);
        if (!admissibleNow) return false;
        try {
            await writeCurrentPointerLocked(metaCache, release);
            return true;
        } catch (error) {
            if (isQuotaError(error)) {
                await runGcSweepLocked(null, [release]);
                try {
                    await writeCurrentPointerLocked(metaCache, release);
                    return true;
                } catch {
                    return false;
                }
            }
            return false;
        }
    });
}

async function performStageAndMaybeCommitRelease({ expectedRelease, expectedProtocol, firstVisitUncontrolled, stageKey, stageEntry }) {
    let fresh;
    try {
        fresh = await fetchFreshManifest();
    } catch {
        return { ok: false, reason: "manifest-unavailable" };
    }
    if (!fresh) return { ok: false, reason: "manifest-unavailable" };
    if (expectedRelease && fresh.release !== expectedRelease) {
        return { ok: false, reason: "release-changed", serverRelease: fresh.release };
    }
    if (expectedProtocol && fresh.model.protocol !== expectedProtocol) {
        return { ok: false, reason: "protocol-changed", serverRelease: fresh.release };
    }

    const release = fresh.release;
    retainStagingRelease(release);
    try {
        let htmlBytes;
        try {
            htmlBytes = await fetchVerifiedIndexHtml(release, fresh.indexSha256);
        } catch {
            return { ok: false, reason: "index-verify-failed" };
        }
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
        const snapshotResult = await serializePointerWrite(async () => {
            try {
                await writeSnapshot();
                return { ok: true };
            } catch (error) {
                if (isQuotaError(error)) {
                    await runGcSweepLocked(null, [release]);
                    try {
                        await writeSnapshot();
                        return { ok: true };
                    } catch {
                        return { ok: false, reason: "quota-exceeded" };
                    }
                }
                return { ok: false, reason: "storage-error" };
            }
        });
        if (!snapshotResult.ok) return snapshotResult;

        // Persist donated fonts and HTTP-cache hits before waiting on the deferred engine download.
        const ordered = [...fresh.startupAssets].sort((a, b) => Number(isMermaidEngine(a)) - Number(isMermaidEngine(b)));
        const fillResults = await runWithConcurrency(ordered, STAGE_ASSET_CONCURRENCY, async (asset) => {
            const u = canonicalAssetUrl(asset);
            if (!u) return false;
            return await fillSingleStartupAsset(objCache, u, asset, {
                firstVisitUncontrolled,
                stageEntry,
                cacheMode: "default",
                pinnedReleases: [release],
            });
        });
        const allFilled = fillResults.every(Boolean);

        let committed = false;
        if (allFilled) {
            committed = await tryCommitReleasePointer(metaCache, objCache, release);
        }

        if (!committed && stageEntry && stageEntry.pendingFontBuffers.size > 0) {
            const startupFontByUrl = new Map();
            for (const asset of fresh.startupAssets) {
                if (asset.mime === "font/ttf" && asset.role.startsWith("startup-font-")) {
                    const u = canonicalAssetUrl(asset);
                    if (u) startupFontByUrl.set(u, asset);
                }
            }
            while (!committed && stageEntry.pendingFontBuffers.size > 0) {
                const pendingBatch = stageEntry.pendingFontBuffers;
                stageEntry.pendingFontBuffers = new Map();
                let wroteAny = false;
                for (const [url, candidates] of pendingBatch.entries()) {
                    const asset = startupFontByUrl.get(url);
                    if (!asset) continue;
                    if (await objCache.match(url)) continue;
                    for (const candidate of candidates) {
                        const stored = await storeVerifiedFontBuffer(objCache, url, asset, candidate, [release]);
                        if (stored) {
                            wroteAny = true;
                            break;
                        }
                    }
                }
                if (wroteAny || await allStartupAssetsPresent(objCache, fresh.startupAssets)) {
                    committed = await tryCommitReleasePointer(metaCache, objCache, release);
                }
            }
        }

        // Synchronously stop accepting late candidates before yielding the final stage result.
        closeStageEntry(stageKey, stageEntry);
        return { ok: true, release, committed, staged: !committed };
    } finally {
        releaseStagingRelease(release);
    }
}

async function awaitStageFinish(entry, deferGc) {
    const result = await entry.stagePromise;
    if (!deferGc && result?.ok && result?.release) {
        entry.gcPromise ??= runMarkAndSweepGc([result.release]).catch(() => {});
        await entry.gcPromise;
    }
    return result;
}

async function stageAndMaybeCommitRelease({ expectedRelease, expectedProtocol, firstVisitUncontrolled, fontBuffers, deferGc = false }) {
    if (!hasWebCrypto()) return { ok: false, reason: "no-webcrypto" };
    const stageKey = expectedRelease && expectedProtocol
        ? JSON.stringify([expectedRelease, expectedProtocol, firstVisitUncontrolled ? "u" : "f"])
        : null;

    if (stageKey) {
        const existing = inFlightStages.get(stageKey);
        if (existing && existing.acceptingFonts) {
            enqueueFontBuffers(existing, fontBuffers);
            return await awaitStageFinish(existing, deferGc);
        }
    }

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

    if (stageKey) {
        const existing = inFlightStages.get(stageKey);
        if (existing && existing.acceptingFonts) {
            enqueueFontBuffers(existing, fontBuffers);
            return await awaitStageFinish(existing, deferGc);
        }
    }

    const entry = {
        pendingFontBuffers: new Map(),
        acceptingFonts: true,
        stagePromise: null,
        gcPromise: null,
    };
    enqueueFontBuffers(entry, fontBuffers);
    if (stageKey) {
        inFlightStages.set(stageKey, entry);
    }
    entry.stagePromise = performStageAndMaybeCommitRelease({
        expectedRelease,
        expectedProtocol,
        firstVisitUncontrolled,
        stageKey,
        stageEntry: entry,
    }).finally(() => {
        closeStageEntry(stageKey, entry);
    });
    return await awaitStageFinish(entry, deferGc);
}

async function handleRevalidateRelease(currentDocRelease = null) {
    const validDocRelease = typeof currentDocRelease === "string" && HEX64_RE.test(currentDocRelease)
        ? currentDocRelease : null;
    if (!hasWebCrypto()) {
        return { revoked: false, pointerSafe: false, reason: "no-webcrypto" };
    }
    const opened = await openShellCachesIfExist();
    if (!opened) {
        return {
            revoked: false,
            currentRelease: null,
            pointerSafe: computePointerSafe(null, validDocRelease, { noCacheOrCurrent: true }),
            reason: "no-cache",
        };
    }
    const { metaCache } = opened;
    const currentBefore = await readCurrentRelease(metaCache);
    if (!currentBefore) {
        return {
            revoked: false,
            currentRelease: null,
            pointerSafe: computePointerSafe(null, validDocRelease, { noCacheOrCurrent: true }),
            reason: "no-current",
        };
    }
    const epochBefore = pointerEpoch;
    let fresh;
    try {
        fresh = await fetchFreshManifest();
    } catch {
        const currentNow = await readCurrentRelease(metaCache);
        return {
            revoked: false,
            currentRelease: currentNow,
            pointerSafe: computePointerSafe(currentNow, validDocRelease),
            reason: "fetch-failed",
        };
    }
    if (!fresh) {
        const currentNow = await readCurrentRelease(metaCache);
        return {
            revoked: false,
            currentRelease: currentNow,
            pointerSafe: computePointerSafe(currentNow, validDocRelease),
            reason: "manifest-invalid",
        };
    }
    return serializePointerWrite(async () => {
        const currentNow = await readCurrentRelease(metaCache);
        if (!currentNow) {
            return {
                revoked: false,
                serverRelease: fresh.release,
                currentRelease: null,
                pointerSafe: computePointerSafe(null, validDocRelease, { noCacheOrCurrent: true }),
                reason: "no-current",
            };
        }
        if (pointerEpoch === epochBefore && fresh.release !== currentNow) {
            // Immediately revoke stale pointer while keeping O[u] alive for active old tabs.
            await deleteCurrentPointerLocked(metaCache);
            return {
                revoked: true,
                previousRelease: currentNow,
                serverRelease: fresh.release,
                currentRelease: null,
                pointerSafe: computePointerSafe(null, validDocRelease, { revoked: true }),
            };
        }
        return {
            revoked: false,
            serverRelease: fresh.release,
            currentRelease: currentNow,
            pointerSafe: computePointerSafe(currentNow, validDocRelease),
        };
    });
}

async function handlePrepareUpdate({ release, protocol, currentRelease }) {
    if (!hasWebCrypto()) {
        return { ok: false, mode: "failed", committed: false, pointerSafe: false, reason: "no-webcrypto" };
    }
    const targetRelease = typeof release === "string" && HEX64_RE.test(release) ? release : null;
    const targetProtocol = typeof protocol === "string" && protocol.trim() ? protocol : null;
    const docRel = typeof currentRelease === "string" && HEX64_RE.test(currentRelease) ? currentRelease : null;
    if (!targetRelease || !docRel || targetRelease === docRel || !targetProtocol) {
        return { ok: false, mode: "rejected", committed: false, pointerSafe: false, reason: "same-or-invalid-release" };
    }

    const opened = await openShellCachesIfExist();
    if (opened) {
        const current = await readCurrentRelease(opened.metaCache);
        if (current === targetRelease) {
            const admissible = await checkNavAdmissible(opened.metaCache, opened.objCache, targetRelease);
            if (admissible && admissible.snapshot.model.protocol === targetProtocol) {
                return {
                    ok: true,
                    mode: "committed",
                    committed: true,
                    pointerSafe: true,
                    serverRelease: targetRelease,
                    protocol: targetProtocol,
                };
            }
        }
    }

    const staged = await stageAndMaybeCommitRelease({
        expectedRelease: targetRelease,
        expectedProtocol: targetProtocol,
        firstVisitUncontrolled: false,
        fontBuffers: null,
        deferGc: true,
    });
    if (staged?.ok && staged?.committed === true && staged.release === targetRelease) {
        return {
            ok: true,
            mode: "committed",
            committed: true,
            pointerSafe: true,
            serverRelease: targetRelease,
            protocol: targetProtocol,
        };
    }

    // Fallback: independently revalidate against caller's docRelease to ensure pointerSafe.
    const revalidated = await handleRevalidateRelease(docRel);
    return {
        ok: false,
        mode: revalidated.pointerSafe ? "revoked" : "failed",
        committed: false,
        pointerSafe: revalidated.pointerSafe === true,
        revoked: revalidated.revoked === true,
        currentRelease: revalidated.currentRelease ?? null,
        serverRelease: revalidated.serverRelease ?? staged?.serverRelease ?? null,
        reason: staged?.reason || revalidated.reason || "stage-not-committed",
    };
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

    return serializePointerWrite(async () => {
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
                await deleteCurrentPointerLocked(metaCache);
            }
        }
        return { ok: true, deleted, url: canonicalUrl };
    });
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
        await serializePointerWrite(async () => {
            const current = await readCurrentRelease(metaCache);
            if (current === found.release && isStartupSwAsset(found.asset)) {
                await deleteCurrentPointerLocked(metaCache);
            }
        });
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
    if (relPath === "sw.js" || relPath === "asset-manifest.json" || relPath === "version.txt" ||
        relPath === "readyz" || relPath === "healthz") return true;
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

    let bytes;
    try {
        bytes = await fetchVerifiedObject(canonicalUrl, found.asset, bypassCache ? "reload" : "default");
    } catch {
        return new Response("Static asset integrity verification failed.", {
            status: 502,
            headers: { "Content-Type": "text/plain; charset=utf-8", "Cache-Control": "no-store" },
        });
    }

    forceReloadUrls.delete(canonicalUrl);
    const forPage = verifiedObjectResponse(found.asset, bytes);
    event.waitUntil((async () => {
        retainAssetWriteUrl(canonicalUrl);
        try {
            const { metaCache, objCache } = await openShellCachesForWrite();
            await putVerifiedObject(objCache, canonicalUrl, found.asset, bytes, [found.release]);
            if (isStartupSwAsset(found.asset)) {
                const current = await readCurrentRelease(metaCache);
                if (current !== found.release) {
                    await tryCommitReleasePointer(metaCache, objCache, found.release);
                }
            }
        } catch {
            // Write failure must never discard a valid network response already returned to the page.
        } finally {
            releaseAssetWriteUrl(canonicalUrl);
        }
    })());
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

function questionTarget(data) {
    if (!Number.isInteger(data?.root) || data.root < 0 || data.root > 2147483647 ||
        typeof data.binding !== "string" || !/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/.test(data.binding) ||
        typeof data.version !== "string" || !/^[1-9][0-9]{0,18}$/.test(data.version)) return null;
    return { root: data.root, binding: data.binding, version: data.version };
}

self.addEventListener("push", (event) => {
    let payload;
    try { payload = event.data?.json(); } catch { return; }
    const target = questionTarget(payload);
    if (!target || payload.scope !== scopeHref) return;
    const hasContent = typeof payload.title === "string" && payload.title.trim() !== "" &&
        typeof payload.body === "string" && payload.body.trim() !== "";
    const title = hasContent ? payload.title : "Kodex";
    const body = hasContent ? payload.body : "A session needs your answer.";
    event.waitUntil(self.registration.showNotification(title, {
        body, data: target,
    }));
});

async function selectQuestionWindow(windows) {
    const clients = windows.filter((client) => isGcEntryWindow(client) && !new URL(client.url).search);
    if (!clients.length) return null;
    const ports = [];
    let timer;
    try {
        const deadline = new Promise((resolve) => {
            timer = setTimeout(() => resolve("deliver"), CLIENT_QUERY_TIMEOUT_MS);
        });
        const replies = clients.map((client) => new Promise((resolve) => {
            let channel;
            try {
                channel = new MessageChannel();
                ports.push(channel.port1);
                channel.port1.onmessage = ({ data }) => {
                    resolve(data === "skip" || data === "focus-only" ? data : "deliver");
                };
                channel.port1.onmessageerror = () => resolve("deliver");
                client.postMessage({ type: "query-question-window", scope: scopeHref }, [channel.port2]);
            } catch {
                channel?.port2.close();
                resolve("deliver");
            }
        }));
        // Ask in parallel, but only an explicit skip can yield this window's place.
        for (const [index, reply] of replies.entries()) {
            const action = await Promise.race([reply, deadline]);
            if (action !== "skip") return { client: clients[index], action };
        }
        return null;
    } finally {
        clearTimeout(timer);
        for (const port of ports) {
            port.onmessage = port.onmessageerror = null;
            port.close();
        }
    }
}

// Order delivery starts, not the window queries or completion of focus/openWindow.
let questionDelivery = Promise.resolve();
self.addEventListener("notificationclick", (event) => {
    event.notification.close();
    const target = questionTarget(event.notification.data);
    if (!target) return;
    const selection = self.clients.matchAll({ type: "window", includeUncontrolled: true }).then(selectQuestionWindow);
    const started = Promise.allSettled([questionDelivery, selection]).then(([, result]) => {
        if (result.status === "rejected") throw result.reason;
        const token = `${target.root}:${target.binding}:${target.version}`;
        if (result.value) {
            const { client, action } = result.value;
            if (action === "deliver") client.postMessage({ type: "kodex-question", scope: scopeHref, token });
            return { completion: client.focus() };
        }
        const entry = new URL("./", scopeHref);
        entry.hash = `kodex-question=${token}`;
        return { completion: self.clients.openWindow(entry.href) };
    });
    questionDelivery = started.then(() => {}, () => {});
    event.waitUntil(started.then(({ completion }) => completion));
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
        case "kodex-push-ready":
            reply({ type: "kodex-push-ready", scope: scopeHref });
            return;
        case "ping-shell-schema":
            reply({ type: "shell-schema", schema: SHELL_SCHEMA_VERSION, prepareUpdate: true });
            return;

        case "register-client-release":
            if (typeof data.release === "string" && HEX64_RE.test(data.release) && event.source.id) {
                clientReleaseMap.set(event.source.id, data.release);
            }
            reply({ type: "register-client-release-result", ok: true });
            return;

        case "revalidate-release":
            event.waitUntil((async () => {
                const result = await handleRevalidateRelease(data.currentRelease);
                reply({ type: "revalidate-release-result", ...result });
            })());
            return;

        case "prepare-update":
            event.waitUntil((async () => {
                const result = await handlePrepareUpdate({
                    release: data.release,
                    protocol: data.protocol,
                    currentRelease: data.currentRelease,
                });
                reply({ type: "prepare-update-result", ...result });
                if (result.committed && typeof data.release === "string" && HEX64_RE.test(data.release)) {
                    await runMarkAndSweepGc([data.release]).catch(() => {});
                }
            })());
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
            event.waitUntil((async () => {
                const result = await stageAndMaybeCommitRelease({
                    expectedRelease,
                    expectedProtocol,
                    firstVisitUncontrolled,
                    fontBuffers,
                });
                reply({ type: "warm-release-result", ...result });
            })());
            return;
        }

        case "invalidate-asset":
            event.waitUntil((async () => {
                const result = await handleInvalidateAsset(data.url);
                reply({ type: "invalidate-asset-result", ...result });
            })());
            return;

        case "repair-asset": {
            const reqRelease = typeof data.release === "string" && HEX64_RE.test(data.release) ? data.release : null;
            event.waitUntil((async () => {
                const result = await handleBoundedRepairAsset(data.url, reqRelease);
                reply({ type: "repair-asset-result", ...result });
            })());
            return;
        }

        case "run-gc":
            event.waitUntil((async () => {
                const result = await runMarkAndSweepGc();
                reply({ type: "run-gc-result", ...result });
            })());
            return;

        default:
            return;
    }
});
