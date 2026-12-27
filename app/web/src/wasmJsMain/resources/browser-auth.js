// Resolve all public paths against this packaged asset, not against query parameters or <base>.
const base = new URL("./", import.meta.url);
let invitationToken = null;
if (location.pathname === new URL("invite", base).pathname) {
    invitationToken = /^#token=([A-Za-z0-9_-]{1,512})$/.exec(location.hash)?.[1] ?? "";
    history.replaceState(history.state, "", base.pathname);
}
const questionFragment = "#kodex-question=";
let pendingQuestion = null;
let pushListener = null;
if (location.hash.startsWith(questionFragment)) {
    const token = location.hash.slice(questionFragment.length);
    history.replaceState(history.state, "", location.pathname + location.search);
    if (location.href === base.href) pendingQuestion = parseQuestionTarget(token);
}

function parseQuestionTarget(token) {
    if (typeof token !== "string" || token.length > 68) return null;
    const match = /^(0|[1-9][0-9]{0,9}):([0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}):([1-9][0-9]{0,18})$/.exec(token);
    if (!match || Number(match[1]) > 2147483647) return null;
    return { root: Number(match[1]), binding: match[2], version: match[3] };
}
const shell = document.querySelector("#kodex-gate");
const template = document.querySelector("#kodex-gate-template");
const app = document.querySelector("#kodex-app");
const recoveryCard = document.getElementById?.("kodex-renderer-recovery") ?? null;
const recoveryTitle = document.getElementById?.("renderer-recovery-title") ?? null;
const recoveryDetail = document.getElementById?.("renderer-recovery-detail") ?? null;
const recoveryStatus = document.getElementById?.("renderer-recovery-status") ?? null;
const recoveryReloadBtn = document.getElementById?.("renderer-recovery-reload") ?? null;
const recoveryRetrySaveBtn = document.getElementById?.("renderer-recovery-retry-save") ?? null;
const recoveryReloadAnywayBtn = document.getElementById?.("renderer-recovery-reload-anyway") ?? null;
const veil = document.getElementById?.("kodex-bfcache-veil") ?? null;
const veilMessage = document.getElementById?.("bfcache-veil-message") ?? null;
const veilRetry = document.getElementById?.("bfcache-veil-retry") ?? null;
const updateBanner = document.getElementById?.("kodex-update-banner") ?? null;
const updateBannerMessage = document.getElementById?.("update-banner-message") ?? null;
const updateBannerRetrySave = document.getElementById?.("update-banner-retry-save") ?? null;
const updateBannerReload = document.getElementById?.("update-banner-reload") ?? null;
const bootGuard = globalThis.__kodexBootGuard ?? null;

bootGuard?.markGateReady?.();

const pageUrl = new URL(location.href);
const hasAnyQuery = pageUrl.search.length > 0;
const hasDeviceParam = pageUrl.searchParams.has("device");
const isRecoveringEntry = pageUrl.searchParams.get("kodex-recover") === "1";
const requestedCodes = pageUrl.searchParams.getAll("device");
const deviceCode = requestedCodes.length === 1 &&
    /^[A-Z0-9]{4}-[A-Z0-9]{4}$/.test(requestedCodes[0])
    ? requestedCodes[0] : null;

const SHELL_SCHEMA_VERSION = 1;
const hex64Pattern = /^[0-9a-f]{64}$/;
const backendInstanceIdPattern = /^[a-zA-Z0-9._-]{1,128}$/;

function parseBackendInstanceId(raw) {
    return typeof raw === "string" && backendInstanceIdPattern.test(raw) ? raw : null;
}
const maxAuthResponseBytes = 65_536;
const maxManifestResponseBytes = 262_144;
const documentId = globalThis.crypto?.randomUUID?.() ?? `doc-${Date.now()}-${Math.random().toString(36).slice(2)}`;
const swScriptUrl = new URL("sw.js", base).href;
const encodedScopeKey = encodeURIComponent(base.pathname);
const shellCacheNames = Object.freeze({
    objects: `kodex-shell-v${SHELL_SCHEMA_VERSION}-obj:${encodedScopeKey}`,
    meta: `kodex-shell-v${SHELL_SCHEMA_VERSION}-meta:${encodedScopeKey}`,
});
const initiallyControlled = Boolean(
    navigator?.serviceWorker?.controller &&
    navigator.serviceWorker.controller.scriptURL === swScriptUrl,
);

function loadEmbeddedShellManifest() {
    const node = document.getElementById?.("kodex-shell-manifest") ?? null;
    const raw = node?.textContent?.trim() ?? "";
    if (!raw || raw === "{}") {
        return { isProduction: false, corrupted: false, release: null, protocol: null, assetsByPath: new Map(), assetsByRole: new Map(), model: null };
    }
    try {
        const parsed = JSON.parse(raw);
        if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
            return { isProduction: false, corrupted: true, release: null, protocol: null, assetsByPath: new Map(), assetsByRole: new Map(), model: null };
        }
        const release = typeof parsed.release === "string" && hex64Pattern.test(parsed.release) ? parsed.release : null;
        const model = parsed.model && typeof parsed.model === "object" && !Array.isArray(parsed.model) ? parsed.model : null;
        const protocol = typeof model?.protocol === "string" && model.protocol.trim() ? model.protocol : null;
        const assets = Array.isArray(model?.assets) ? model.assets : null;
        if (!release || !model || model.schema !== 1 || !protocol || !assets) {
            return { isProduction: false, corrupted: true, release: null, protocol: null, assetsByPath: new Map(), assetsByRole: new Map(), model: null };
        }
        const assetsByPath = new Map();
        const assetsByRole = new Map();
        for (const asset of assets) {
            if (!asset || typeof asset.path !== "string" || typeof asset.url !== "string" || typeof asset.role !== "string") continue;
            const frozen = Object.freeze({ ...asset });
            assetsByPath.set(frozen.path, frozen);
            const list = assetsByRole.get(frozen.role) ?? [];
            list.push(frozen);
            assetsByRole.set(frozen.role, list);
        }
        return { isProduction: true, corrupted: false, release, protocol, assetsByPath, assetsByRole, model };
    } catch {
        return { isProduction: false, corrupted: true, release: null, protocol: null, assetsByPath: new Map(), assetsByRole: new Map(), model: null };
    }
}

const shellManifest = loadEmbeddedShellManifest();
const assetMode = document.documentElement?.dataset?.assetMode;
const isProductionManifest = shellManifest.isProduction;
const docRelease = shellManifest.release;
const docProtocol = shellManifest.protocol;

function resolveAssetUrl(path) {
    return resolveAssetMeta(path)?.url ?? null;
}

function resolveAssetMeta(path) {
    if (!isProductionManifest || typeof path !== "string") return null;
    const normalized = path.replace(/^\.\//, "").replace(/^\/+/, "");
    const asset = shellManifest.assetsByPath.get(normalized);
    if (!asset) return null;
    const resolved = new URL(asset.url, base);
    if (resolved.origin !== base.origin || !resolved.href.startsWith(base.href)) return null;
    return Object.freeze({
        path: asset.path,
        url: resolved.href,
        sha256: asset.sha256,
        bytes: asset.bytes,
        role: asset.role,
        mime: asset.mime,
    });
}

function resolveCanonicalAssetUrl(pathOrUrl) {
    if (!isProductionManifest || typeof pathOrUrl !== "string") return null;
    const direct = resolveAssetUrl(pathOrUrl);
    if (direct) return direct;
    try {
        const parsed = new URL(pathOrUrl, base);
        if (parsed.origin !== base.origin || !parsed.href.startsWith(base.href)) return null;
        for (const asset of shellManifest.assetsByPath.values()) {
            if (new URL(asset.url, base).href === parsed.href) return parsed.href;
        }
    } catch {
        // Invalid URL input.
    }
    return null;
}

function isControlledByOwnScope() {
    const controller = navigator?.serviceWorker?.controller;
    return Boolean(controller && typeof controller.scriptURL === "string" && controller.scriptURL === swScriptUrl);
}

function canUseShellSw() {
    return Boolean(
        isProductionManifest &&
        globalThis.isSecureContext === true &&
        typeof navigator?.serviceWorker?.register === "function" &&
        typeof globalThis.caches?.has === "function" &&
        typeof globalThis.crypto?.subtle?.digest === "function",
    );
}

// Document-level static preparation state (d, r): survives auth generation changes and BFCache.
let appLoad;
let appAwaitingReady = false;
let registeredMount = null;
let appMounted = false;
let moduleFailure = null;
let staticOrigin = null;
let embeddedModelDigest;
let swRegistrationPromise = null;
let swWarmPromise = null;
let fontDonationEpoch = 0;
let swWarmForceUpdatePending = false;
let swWarmGeneralPending = false;
let mermaidLoad = null;
let swRegisteredController = null;
let recoveredFromRecoveryUrl = false;
const submittedFontBuffers = new Map(); // canonicalUrl -> ArrayBuffer
const repairedAssetUrls = new Set(); // bounded 1 active repair per key per document

function recoveryBootPending() {
    return isRecoveringEntry && !recoveredFromRecoveryUrl;
}

function isRecoveryQueryPresent() {
    try {
        return new URL(location.href).searchParams.get("kodex-recover") === "1";
    } catch {
        return false;
    }
}

// Session authorization & ownership state (d, e, r, v): invalidated on generation change, logout, or pagehide.
let authGeneration = 0;
let lastIssuedGeneration = 0;
let pendingHandoff = null;
let activeIdentity = null;

function sessionIdentity(result) {
    if (!result.authenticated) return null;
    const backendInstanceId = parseBackendInstanceId(result.backend_instance_id);
    const { user_id: userId, display_name: displayName, tenant_id: tenantId, tenant_name: tenantName, role } = result;
    if (!backendInstanceId || typeof userId !== "string" || !userId || userId.length > 128 || /[\s\p{Cc}]/u.test(userId) ||
        typeof displayName !== "string" || typeof tenantId !== "string" || !tenantId.trim() ||
        typeof tenantName !== "string" || !tenantName.trim() || !["owner", "admin", "member"].includes(role)) {
        throw new DisplayError("Invalid account identity in the session response.");
    }
    return Object.freeze({ backendInstanceId, userId, displayName, tenantId, tenantName, role });
}

function sameIdentity(a, b) {
    return a != null && b != null && a.backendInstanceId === b.backendInstanceId && a.userId === b.userId &&
        a.tenantId === b.tenantId && a.role === b.role;
}

// Remember the first known owner only to reject a later change, never to grant admission.
function checkQuestionIdentity(identity) {
    if (!pendingQuestion) return;
    if (!identity || (pendingQuestion.identity && !sameIdentity(pendingQuestion.identity, identity))) {
        pendingQuestion = null;
    } else {
        pendingQuestion.identity ??= identity;
    }
}

let browserAuthenticated = false;
let passkeyRegistrationAllowed = false;
let authAdmitted = false;
let handedOffToKotlin = false;
let continueGatePending = false;
let workspaceActive = false;
let workspaceHooks = null;
let expiryCover = null; // Owned through application cleanup, then until a replacement UI commits.
let kotlinResumeHook = null;
let kotlinQuestionWindowAction = null;
let signInWaiter;
let view;
let registering = null;
let activeBfCacheRecheck = null;
let cancelBfCacheRetry = null;
let speculativeFontPreload = null;
let speculativePreloadCancel = null;

// Document-level terminal WebGL renderer failure projection (fourth plane G -> DOM projection only).
const RECOVERY_SAVE_WAIT_MS = 3_000;
const ALLOWED_RENDERER_FAILURE_REASONS = new Set([
    "context-timeout",
    "attach-failed",
    "frame-timeout",
    "context-unavailable",
]);
let rendererFailure = null; // { generation, reason } once terminal; never resurrected.
let rendererFailureListenerInstalled = false;
let appPreviousInert = null;
let pageActivationGeneration = 0;
let workspaceOwnerGeneration = 0;
let navLockEpoch = 0;
let activeReloadLock = null;
let currentSave = null;
let recoverySaveState = "idle"; // "idle" | "saving" | "saved" | "unconfirmed" | "no-workspace"

let updateCheck = null;
let developmentProtocol = null;
let workspaceUpgradeRequired = false;
let deferredSaveFailure = null;
let bannerSaveNotice = null;
let navFallbackTimer = null;
let navFrozeAppInert = false;
let navDispatched = false;
let pageHidden = false;
let signingOut = false;
const autoReloadKey = `kodex:web:auto-reload:${base.pathname}`;
const autoReloadAttemptTtlMs = 600_000;
const updateWindowMs = 120_000;
const updateExpiredCooldownMs = 30_000;
const swSchemaPingTimeoutMs = 500;
const prepareUpdateTimeoutMs = 12_000;
const revalidateReleaseTimeoutMs = 1_500;
const manualRevalidateTimeoutMs = 1_000;
const navFallbackTimeoutMs = 4_500;
const defaultUpdateBannerMessage =
    "A Kodex update is available. Save your work, then reload when ready.";
const draftRiskUpdateBannerMessage =
    "Drafts may not be saved. Check your work before reloading.";
const reloadTimeoutUpdateBannerMessage =
    "Reload did not complete. Click Reload to try again.";

class DisplayError extends Error {
    constructor(message, {
        httpStatus = null,
        requestId = null,
        release = null,
        protocol = null,
        releaseMismatch = false,
        protocolMismatch = false,
    } = {}) {
        super(message);
        this.httpStatus = httpStatus;
        this.requestId = requestId;
        this.release = release;
        this.protocol = protocol;
        this.releaseMismatch = releaseMismatch;
        this.protocolMismatch = protocolMismatch;
    }
}
class TemporarySessionError extends DisplayError {}

const temporarySessionStatus = (status) => status === 502 || status === 503 || status === 504;
const temporaryFetchError = (error) => ["TypeError", "TimeoutError", "AbortError"].includes(error?.name);

const secretFields = /^(?:authorization|proxy[-_]?authorization|(?:set[-_])?cookie|kodex_session|(?:[a-z]+[-_])*(?:password|token|secret)|(?:access|refresh|device|enrollment|client|id|bearer|api)token|(?:client|cookie)secret|api[-_]?key|(?:authorization|bootstrap|device|user)[-_]?code|(?:pkce[-_]?)?code[-_]?verifier|challenge|credential|rawId|clientDataJSON|attestationObject|authenticatorData|signature|userHandle)$/i;
const diagnosticFields = /^(?:error(?:_description)?|message|detail[s]?|cause|reason|code|type|status|route|path|request_?id|diagnostic_?id|line|column|position)$/i;

function secretValues(value, secrets, depth = 0) {
    if (!value || typeof value !== "object" || depth === 16) return;
    for (const [key, item] of Object.entries(value)) {
        if (secretFields.test(key)) {
            // A WebAuthn credential is nested; its type, transports and other metadata are not secrets.
            if (typeof item === "string" && item) secrets.add(item);
            else if (key === "credential" && item?.id) secrets.add(item.id);
        }
        secretValues(item, secrets, depth + 1);
    }
}

function diagnosticText(text, secrets = new Set()) {
    if (deviceCode) secrets = new Set([...secrets, deviceCode]);
    // Remove labeled credential values (including multiline quoted values), not ordinary auth-related words.
    const variants = new Set();
    for (const secret of secrets) {
        variants.add(secret);
        variants.add(JSON.stringify(secret).slice(1, -1));
        try { variants.add(encodeURIComponent(secret)); } catch { /* An unpaired surrogate is not valid URL text. */ }
    }
    return [...variants].filter(Boolean).sort((a, b) => b.length - a.length)
        .reduce((safe, secret) => safe.replaceAll(secret, "[redacted]"), text)
        .replace(/(\bhttps?:\/\/)[^/\s@]+@/gi, "$1[redacted]@")
        .replace(/(\b(?:proxy-authorization|authorization|set-cookie|cookie)\s*:\s*)[^\r\n]+/gi, "$1[redacted]")
        .replace(/(\b(?:Bearer|Basic)\s+)[A-Za-z0-9._~+\/=-]+/gi, "$1[redacted]")
        .replace(/\bkdx_(?:cli_)?[A-Za-z0-9_-]{43}(?![A-Za-z0-9_-])/g, "[redacted]")
        .replace(/([?&#](?:code|state|session_state|token|(?:access|refresh|id)_token|client_secret|code_verifier|device_code|user_code)=)[^&#\s"'<>]+/gi, "$1[redacted]")
        .replace(/(^|[^\w/-])("?(?:[\w-]+)"?|'[\w-]+')(\s*[:=]\s*)("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[^,;}\s&]+)/g,
            (match, before, label, assignment) => secretFields.test(label.replace(/["']/g, ""))
                ? `${before}${label}${assignment}[redacted]` : match);
}

function errorDiagnostic(error, secrets) {
    const parts = [];
    const seen = new Set();
    for (let reason = error; reason != null && !seen.has(reason); reason = reason?.cause) {
        seen.add(reason);
        const name = reason?.name ?? "Error";
        const text = typeof reason === "string" ? reason : reason?.message;
        parts.push(diagnosticText(text ? `${name}: ${text}` : name, secrets));
    }
    return parts.join("\nCaused by: ");
}

function withDiagnostic(title, error, secrets) {
    const meta = error instanceof DisplayError ? {
        httpStatus: error.httpStatus,
        requestId: error.requestId,
        release: error.release,
        protocol: error.protocol,
        releaseMismatch: error.releaseMismatch,
        protocolMismatch: error.protocolMismatch,
    } : undefined;
    return new DisplayError(
        `${title}\n${error instanceof DisplayError ? error.message : errorDiagnostic(error, secrets)}`,
        meta,
    );
}

function responseDiagnostic(value, secrets, depth = 0) {
    if (typeof value === "string") return diagnosticText(value, secrets);
    if (typeof value === "number" || typeof value === "boolean") return String(value);
    if (value == null) return "";
    if (depth === 16) return "Response diagnostic nesting exceeds the 16-level limit.";
    if (Array.isArray(value)) return value.map((item) => responseDiagnostic(item, secrets, depth + 1)).filter(Boolean).join("\n");
    return Object.entries(value).filter(([key]) => diagnosticFields.test(key) || depth > 0 && !secretFields.test(key)).flatMap(([key, item]) => {
        const detail = responseDiagnostic(item, secrets, depth + 1);
        return detail ? [`${diagnosticText(key, secrets)}: ${detail}`] : [];
    }).join("\n");
}

async function readBoundedJson(response, maxBytes, { sampleProxy = false, label = "Auth" } = {}) {
    const reader = response.body?.getReader();
    const decoder = new TextDecoder("utf-8", { fatal: true });
    let text = "";
    let size = 0;
    if (reader) {
        try {
            while (true) {
                const { value, done } = await reader.read();
                if (done) break;
                size += value.byteLength;
                if (size > maxBytes) throw new DisplayError(`${label} response exceeds ${maxBytes} bytes.`);
                text += decoder.decode(value, { stream: true });
            }
            text += decoder.decode();
        } catch (error) {
            void reader.cancel().catch(() => {});
            throw error;
        } finally {
            reader.releaseLock();
        }
    }
    if (!text.trim()) {
        if (response.ok) throw new DisplayError("Expected a JSON response, but the body was empty.");
        return null;
    }
    try {
        return JSON.parse(text);
    } catch (error) {
        const sample = sampleProxy && /^(text\/html|text\/plain)(?:;|$)/i.test(response.headers.get("Content-Type") || "") &&
            !/\b(?:authorization|bearer|cookie|kodex_session|password|token|secret|verifier|api[_-]?key)\b|\bkdx_|\bsk-/i.test(text)
            ? `\n${text.slice(0, 512)}` : "";
        // Some browser parsers include a verbatim source excerpt in SyntaxError.message.
        // Preserve grammar/position information, not the potentially credential-bearing excerpt.
        const reason = error.message.split(/,? (?:["'`]|.*? is not valid JSON)/)[0];
        const location = error.message.match(/\b(?:at position \d+(?: \(line \d+ column \d+\))?|(?:at )?line \d+ column \d+)\b/)?.[0];
        const grammar = /^(?:JSON\.parse:|Unexpected|Expected|Unterminated|No number|Bad|Missing|End of data)\b/i.test(reason)
            ? reason : "Invalid JSON";
        throw new DisplayError(`${error.name}: ${grammar}${location && !grammar.includes(location) ? ` (${location})` : ""}${sample}`);
    }
}

async function readAuthJson(response, sampleProxy = false) {
    return readBoundedJson(response, maxAuthResponseBytes, { sampleProxy, label: "Auth" });
}

function postSwMessageWithReply(target, message, timeoutMs = 2_000, signal) {
    if (!target || typeof target.postMessage !== "function") return Promise.resolve(null);
    if (signal?.aborted) return Promise.resolve(null);
    if (typeof globalThis.MessageChannel !== "function") {
        try {
            target.postMessage(message);
        } catch {
            // Ignore postMessage failure.
        }
        return Promise.resolve(null);
    }
    return new Promise((resolve) => {
        let settled = false;
        let channel;
        const abort = () => finish(null);
        const finish = (value) => {
            if (settled) return;
            settled = true;
            clearTimeout(timer);
            signal?.removeEventListener("abort", abort);
            channel?.port1.close?.();
            resolve(value);
        };
        const timer = setTimeout(() => finish(null), timeoutMs);
        signal?.addEventListener("abort", abort, { once: true });
        try {
            channel = new MessageChannel();
            channel.port1.onmessage = (event) => finish(event?.data ?? null);
            target.postMessage(message, [channel.port2]);
        } catch {
            finish(null);
        }
    });
}

function ensureSwRegistration() {
    if (!canUseShellSw() || hasDeviceParam || deviceCode || isRecoveryQueryPresent()) return null;
    swRegistrationPromise ??= navigator.serviceWorker
        .register(swScriptUrl, { scope: base.href, updateViaCache: "none" })
        .catch(() => {
            swRegistrationPromise = null;
            return null;
        });
    return swRegistrationPromise;
}

function registerClientReleaseWithSw() {
    if (!isProductionManifest || !isControlledByOwnScope()) return;
    const controller = navigator.serviceWorker.controller;
    if (swRegisteredController === controller) return;
    swRegisteredController = controller;
    try {
        controller.postMessage({
            type: "register-client-release",
            release: docRelease,
        });
    } catch {
        if (swRegisteredController === controller) swRegisteredController = null;
    }
}

navigator?.serviceWorker?.addEventListener?.("controllerchange", () => {
    swRegisteredController = null;
    if (isProductionManifest && !hasDeviceParam && !deviceCode) {
        registerClientReleaseWithSw();
    }
});

function questionWindowAction() {
    if (signingOut || expiryCover) return "focus-only";
    const action = kotlinQuestionWindowAction?.();
    if (action === "focus-only") return action;
    if (rendererFailure || moduleFailure || shellManifest.corrupted || workspaceUpgradeRequired ||
        deviceCode || invitationToken !== null || view?.reloadOnly || action === "skip") return "skip";
    return "deliver";
}

navigator?.serviceWorker?.addEventListener?.("message", (event) => {
    if (event.data?.type === "query-question-window" && event.data.scope === base.href &&
        event.source?.scriptURL === swScriptUrl) {
        const port = event.ports?.[0];
        if (!port) return;
        try {
            port.postMessage(questionWindowAction());
        } catch {
            // The worker may already have selected an earlier window.
        } finally {
            port.close();
        }
        return;
    }
    if (event.data?.type === "kodex-question" && event.data.scope === base.href &&
        event.source?.scriptURL === swScriptUrl && !signingOut && !expiryCover) {
        const target = parseQuestionTarget(event.data.token);
        if (target) {
            target.identity = activeIdentity ?? pendingHandoff?.identity;
            pendingQuestion = target;
            deliverQuestionTarget();
        }
        return;
    }
    if (event?.data?.type === "query-active-release" && isProductionManifest) {
        try {
            event.ports?.[0]?.postMessage?.({ release: docRelease });
        } catch {
            // Ignore closed MessagePort.
        }
    }
});

function isFirstVisitFontDonationEligible() {
    return !initiallyControlled && !isRecoveringEntry && !recoveredFromRecoveryUrl;
}

function canSendShellWarmUp() {
    return canUseShellSw() &&
        !hasDeviceParam &&
        !deviceCode &&
        !isRecoveryQueryPresent() &&
        isAuthenticatedForPrewarm() &&
        !signingOut;
}

function isOwnShellServiceWorker(registration) {
    const active = registration?.active;
    if (!active || typeof active.scriptURL !== "string" || typeof registration?.scope !== "string") {
        return false;
    }
    try {
        const activeUrl = new URL(active.scriptURL);
        const scopeUrl = new URL(registration.scope);
        return activeUrl.origin === base.origin &&
            scopeUrl.origin === base.origin &&
            activeUrl.href === swScriptUrl &&
            scopeUrl.href === base.href;
    } catch {
        return false;
    }
}

function runOrQueueShellWarmUp({ forceUpdate = false, general = false } = {}) {
    if (!canSendShellWarmUp()) return;
    if (forceUpdate) swWarmForceUpdatePending = true;
    if (general) swWarmGeneralPending = true;
    if (swWarmPromise) return swWarmPromise;

    let finished = false;
    let run;
    run = (async () => {
        try {
            while (true) {
                const runForceUpdate = swWarmForceUpdatePending;
                const runGeneral = swWarmGeneralPending;
                swWarmForceUpdatePending = false;
                swWarmGeneralPending = false;

                if (!canSendShellWarmUp()) return;
                const reg = (await ensureSwRegistration()) ?? (await navigator.serviceWorker.ready);
                if (!canSendShellWarmUp()) return;
                if (runForceUpdate && typeof reg?.update === "function" && typeof reg?.scope === "string") {
                    try {
                        const regScopeUrl = new URL(reg.scope);
                        if (regScopeUrl.origin === base.origin && regScopeUrl.href === base.href) {
                            await reg.update().catch(() => {});
                        }
                    } catch {
                        // Ignore malformed registration scope.
                    }
                }
                if (!canSendShellWarmUp()) return;
                const readyReg = await navigator.serviceWorker.ready;
                if (!canSendShellWarmUp() || !isOwnShellServiceWorker(readyReg)) return;

                const firstVisitUncontrolled = isFirstVisitFontDonationEligible();
                const runGeneralNow = runGeneral || swWarmGeneralPending;
                swWarmGeneralPending = false;
                if (!runGeneralNow && !runForceUpdate && (!firstVisitUncontrolled || submittedFontBuffers.size === 0)) {
                    return;
                }

                const snapshotEpoch = fontDonationEpoch;
                let sentEntries = [];
                let donatedBuffers = null;
                if (firstVisitUncontrolled && submittedFontBuffers.size > 0) {
                    sentEntries = [...submittedFontBuffers.entries()];
                    donatedBuffers = {};
                    for (const [url, buf] of sentEntries) {
                        donatedBuffers[url] = buf.slice(0);
                    }
                }

                const reply = await postSwMessageWithReply(readyReg.active, {
                    type: "warm-release",
                    release: docRelease,
                    protocol: docProtocol,
                    firstVisitUncontrolled,
                    fontBuffers: donatedBuffers,
                }, 15_000);

                const committedMatch = reply?.type === "warm-release-result" &&
                    reply?.ok === true &&
                    reply?.committed === true &&
                    reply?.release === docRelease;
                if (committedMatch) {
                    for (const [url, sentBuf] of sentEntries) {
                        if (submittedFontBuffers.get(url) === sentBuf) {
                            submittedFontBuffers.delete(url);
                        }
                    }
                    swWarmGeneralPending = false;
                }

                const hasNewFonts = fontDonationEpoch !== snapshotEpoch &&
                    isFirstVisitFontDonationEligible() &&
                    submittedFontBuffers.size > 0;
                if (!swWarmForceUpdatePending && !swWarmGeneralPending && !hasNewFonts) {
                    return reply;
                }
            }
        } catch {
            // SW warm-up is strictly best-effort and never blocks the app.
        } finally {
            finished = true;
            swWarmForceUpdatePending = false;
            swWarmGeneralPending = false;
            if (swWarmPromise === run) {
                swWarmPromise = null;
            }
        }
    })();

    if (!finished) {
        swWarmPromise = run;
    }
    return run;
}

function schedulePostAuthWarmUp(forceUpdate = false) {
    if (!canSendShellWarmUp()) return;
    return runOrQueueShellWarmUp({ forceUpdate: Boolean(forceUpdate), general: true });
}

function submitStartupFontBuffer(pathOrUrl, buffer) {
    if (!isProductionManifest || !(buffer instanceof ArrayBuffer)) return false;
    if (!canUseShellSw() || hasDeviceParam || deviceCode || !isFirstVisitFontDonationEligible()) return false;
    const canonicalUrl = resolveCanonicalAssetUrl(pathOrUrl);
    if (!canonicalUrl) return false;
    const asset = [...shellManifest.assetsByPath.values()].find(
        (item) => new URL(item.url, base).href === canonicalUrl,
    );
    if (!asset || asset.mime !== "font/ttf" || !asset.role.startsWith("startup-font-")) return false;
    if (buffer.byteLength !== asset.bytes) return false;
    const copy = buffer.slice(0);
    submittedFontBuffers.set(canonicalUrl, copy);
    fontDonationEpoch++;
    if (canSendShellWarmUp()) {
        void runOrQueueShellWarmUp({ forceUpdate: false, general: false });
    }
    return true;
}

function cancelSpeculativeFonts() {
    speculativePreloadCancel?.();
    speculativePreloadCancel = null;
    speculativeFontPreload = null;
}

function takeSpeculativeStartupFonts() {
    const slot = speculativeFontPreload;
    speculativeFontPreload = null;
    speculativePreloadCancel = null;
    if (!slot || slot.canceled || slot.generation !== authGeneration) return null;
    slot.buffers = null;
    return slot.promise;
}

function takeSpeculativeStartupFontsState() {
    const slot = speculativeFontPreload;
    speculativeFontPreload = null;
    speculativePreloadCancel = null;
    if (!slot || slot.canceled || slot.generation !== authGeneration) return null;
    if (slot.ready && slot.buffers) {
        const buffers = slot.buffers;
        slot.buffers = null;
        return { ready: true, buffers, promise: null };
    }
    return { ready: false, buffers: null, promise: slot.promise };
}

function onFontLoadFailed() {
    invalidateHandoff();
    cancelSpeculativeFonts();
}

function startHotSpeculation(gen) {
    cancelSpeculativeFonts();
    // Strict synchronous gate: controlled by our exact SW scope + zero query string + production manifest.
    if (!isProductionManifest || hasAnyQuery || hasDeviceParam) return false;
    if (!isControlledByOwnScope() || typeof globalThis.caches?.has !== "function") return false;

    const entry = { generation: gen, canceled: false, ready: false, buffers: null, promise: null };
    speculativePreloadCancel = () => {
        entry.canceled = true;
        entry.ready = false;
        entry.buffers = null;
        if (speculativeFontPreload === entry) speculativeFontPreload = null;
    };

    entry.promise = (async () => {
        const [hasMeta, hasObj] = await Promise.all([
            globalThis.caches.has(shellCacheNames.meta),
            globalThis.caches.has(shellCacheNames.objects),
        ]);
        if (entry.canceled || gen !== authGeneration || !hasMeta || !hasObj) return null;

        const [metaCache, objCache] = await Promise.all([
            globalThis.caches.open(shellCacheNames.meta),
            globalThis.caches.open(shellCacheNames.objects),
        ]);
        if (entry.canceled || gen !== authGeneration) return null;

        const currentResp = await metaCache.match(new URL("__kodex_shell__/current", base).href);
        if (!currentResp) return null;
        const currentMeta = await currentResp.json().catch(() => null);
        if (currentMeta?.schema !== SHELL_SCHEMA_VERSION || currentMeta?.release !== docRelease) return null;

        const [snapMetaResp, snapHtmlResp] = await Promise.all([
            metaCache.match(new URL(`__kodex_shell__/snapshot/${docRelease}/meta`, base).href),
            metaCache.match(new URL(`__kodex_shell__/snapshot/${docRelease}/index.html`, base).href),
        ]);
        if (!snapMetaResp || !snapHtmlResp) return null;
        const snapMeta = await snapMetaResp.json().catch(() => null);
        if (snapMeta?.schema !== SHELL_SCHEMA_VERSION || snapMeta?.release !== docRelease) return null;

        const startupAssets = shellManifest.model.assets.filter((asset) => asset.policy === "immutable-sw-startup");
        if (startupAssets.length === 0) return null;
        const cachedKeySet = new Set((await objCache.keys()).map((req) => req.url));
        for (const asset of startupAssets) {
            if (!cachedKeySet.has(new URL(asset.url, base).href)) return null;
        }
        if (entry.canceled || gen !== authGeneration) return null;

        // Hot gate passed: start document-level module import and read-only cached 3-font read concurrently with auth1.
        void ensureAppLoaded();

        const startupFontRoles = ["startup-font-sc", "startup-font-mono-regular", "startup-font-mono-bold"];
        const fontAssets = startupFontRoles
            .map((role) => shellManifest.assetsByRole.get(role)?.[0])
            .filter(Boolean);
        const buffers = {};
        await Promise.all(fontAssets.map(async (asset) => {
            const url = new URL(asset.url, base).href;
            // Read strictly from CacheStorage; never trigger network font fetches before authorization.
            const resp = await objCache.match(url);
            if (!resp) throw new Error(`Missing cached startup font: ${asset.path}`);
            const buf = await resp.arrayBuffer();
            if (buf.byteLength !== asset.bytes) {
                throw new Error(`Cached startup font length mismatch for ${asset.path}`);
            }
            buffers[asset.path] = buf;
        }));
        if (entry.canceled || gen !== authGeneration) return null;
        entry.ready = true;
        entry.buffers = buffers;
        return buffers;
    })().catch(() => {
        entry.ready = false;
        entry.buffers = null;
        if (speculativeFontPreload === entry) speculativeFontPreload = null;
        return null;
    });

    speculativeFontPreload = entry;
    return true;
}

async function repairAsset(pathOrUrl) {
    invalidateHandoff();
    // Uncontrolled theme fonts have already exhausted their verified network fallback.
    if (staticOrigin && !isControlledByOwnScope()) {
        return { ok: false, repaired: false, reason: "no-controlled-cache" };
    }
    return requestAssetRepair(pathOrUrl);
}

async function waitBriefly(promise) {
    let timer;
    try {
        return await Promise.race([promise, new Promise((resolve) => {
            timer = setTimeout(() => resolve(null), 350);
        })]);
    } catch {
        return null;
    } finally {
        clearTimeout(timer);
    }
}

async function requestAssetRepair(pathOrUrl) {
    const canonicalUrl = resolveCanonicalAssetUrl(pathOrUrl);
    if (!canonicalUrl) return { ok: false, repaired: false, reason: "unknown-asset" };
    if (repairedAssetUrls.has(canonicalUrl)) {
        return { ok: false, repaired: false, reason: "repair-budget-exhausted" };
    }
    repairedAssetUrls.add(canonicalUrl);
    let worker = isControlledByOwnScope() ? navigator.serviceWorker.controller : null;
    if (!worker && navigator.serviceWorker) {
        const registration = await waitBriefly(navigator.serviceWorker.ready);
        if (registration?.scope === base.href && registration.active?.scriptURL === swScriptUrl) {
            worker = registration.active;
        }
    }
    if (worker) {
        const result = await postSwMessageWithReply(worker, {
            type: "repair-asset",
            url: canonicalUrl,
            release: docRelease,
        }, 10_000);
        return result ?? { ok: false, repaired: false, reason: "sw-no-reply" };
    }
    return { ok: true, repaired: false, reloadDirect: true, url: canonicalUrl };
}

const mermaidPath = "kodex-mermaid.js";
const staticFetchOptions = { mode: "same-origin", credentials: "omit", redirect: "error" };

async function sha256Hex(bytes) {
    const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
    return Array.from(digest, (value) => value.toString(16).padStart(2, "0")).join("");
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

async function verifiedModel() {
    if (!isProductionManifest || shellManifest.model.assets.length !== shellManifest.assetsByPath.size) return false;
    embeddedModelDigest ??= sha256Hex(new TextEncoder().encode(JSON.stringify(shellManifest.model)));
    return await embeddedModelDigest === docRelease;
}

function isStartupWasm(asset) {
    return (asset?.role === "app-wasm" || asset?.role === "skiko-wasm") &&
        asset.policy === "immutable-sw-startup" && asset.mime === "application/wasm" &&
        asset.path === `${asset.sha256}.wasm` && asset.url === asset.path;
}

function isPageStaticObject(asset) {
    if (!asset || !Number.isSafeInteger(asset.bytes) || asset.bytes <= 0 || !hex64Pattern.test(asset.sha256) ||
        shellManifest.assetsByRole.get(asset.role)?.length !== 1) return false;
    if (isStartupWasm(asset)) return true;
    if (asset.url !== `${asset.path}?h=${asset.sha256}`) return false;
    if (asset.mime === "text/javascript" && asset.policy === "immutable-sw-startup") {
        return (asset.role === "app-script" && asset.path === "kodex-web.js") ||
            (asset.role === "mermaid-engine" && asset.path === mermaidPath);
    }
    return asset.mime === "font/ttf" && /^composeResources\/\w[\w.]*\/font\/[\w-]+\.ttf$/.test(asset.path) &&
        (asset.policy === "immutable-sw-startup" || asset.policy === "immutable-sw-lazy") &&
        ["startup-font-sc", "startup-font-mono-regular", "startup-font-mono-bold",
            "math-font", "symbols-font", "symbols-2-font", "emoji-font"].includes(asset.role);
}

async function readVerifiedBytes(response, asset, onReceivedBytes) {
    const reader = response.body.getReader();
    const bytes = new Uint8Array(asset.bytes);
    let received = 0;
    try {
        while (true) {
            const { done, value } = await reader.read();
            if (done) break;
            if (received + value.byteLength > bytes.length) throw new RangeError("Oversized static asset");
            bytes.set(value, received);
            received += value.byteLength;
            onReceivedBytes?.(received);
        }
    } catch (error) {
        void reader.cancel().catch(() => {});
        throw error;
    } finally {
        reader.releaseLock();
    }
    if (received !== asset.bytes || await sha256Hex(bytes) !== asset.sha256) {
        throw Object.assign(new Error(`Integrity check failed: ${asset.path}`), { code: "INTEGRITY" });
    }
    return bytes.buffer;
}

// Accept only the document's logical URL. The caller never chooses a host, key, digest or headers.
async function fetchVerifiedAssetBytes(url, { cache = "default", signal, onReceivedBytes } = {}) {
    const asset = [...shellManifest.assetsByPath.values()].find(item => new URL(item.url, base).href === url);
    if (!isPageStaticObject(asset) || !await verifiedModel()) throw new Error("Invalid static asset metadata");
    const download = async (target, timeout) => {
        const deadline = AbortSignal.timeout?.(timeout);
        const response = await fetch(target, {
            mode: "cors", credentials: "omit", redirect: "error", cache, referrerPolicy: "strict-origin",
            signal: signal && deadline && AbortSignal.any ? AbortSignal.any([signal, deadline]) : signal ?? deadline,
        });
        const mime = response.headers.get("Content-Type")?.split(";")[0].trim().toLowerCase();
        if (response.status !== 200 || response.redirected || response.type === "opaque" ||
            response.type === "opaqueredirect" || response.url !== target || !response.body ||
            !(mime === asset.mime || (asset.mime === "text/javascript" && mime === "application/javascript") ||
                (asset.mime === "font/ttf" && ["application/font-sfnt", "application/x-font-ttf"].includes(mime)))) {
            void response.body?.cancel().catch(() => {});
            throw new Error(`Unexpected ${asset.path} response (HTTP ${response.status})`);
        }
        const bytes = await readVerifiedBytes(response, asset, onReceivedBytes);
        signal?.throwIfAborted();
        return bytes;
    };
    const mermaid = asset.role === "mermaid-engine";
    if (staticOrigin && !isControlledByOwnScope()) {
        try {
            return await download(`${staticOrigin}/web/${asset.sha256}/${asset.path}`, mermaid ? 4_000 : 30_000);
        } catch (error) {
            if (signal?.aborted) throw error;
            onReceivedBytes?.(0);
        }
    }
    return download(url, mermaid ? 10_000 : 60_000);
}

async function mermaidAsset() {
    if (!globalThis.crypto?.subtle?.digest) return null;
    if (assetMode === "development" && !isProductionManifest && !shellManifest.corrupted) {
        const response = await fetch(new URL("kodex-mermaid.dev.json", base), { ...staticFetchOptions, cache: "no-store" });
        if (!response.ok) return null;
        const { bytes, sha256 } = await response.json();
        if (!Number.isSafeInteger(bytes) || bytes <= 0 || !hex64Pattern.test(sha256)) return null;
        return { url: new URL(mermaidPath, base).href, bytes, sha256 };
    }
    if (assetMode !== "production" || !isProductionManifest) return null;
    const entry = shellManifest.assetsByPath.get(mermaidPath);
    if (!isPageStaticObject(entry) || !await verifiedModel()) return null;
    return resolveAssetMeta(mermaidPath);
}

async function cachedMermaidBytes(url) {
    if (!isProductionManifest) return null;
    try {
        const response = await globalThis.caches?.match(url, { cacheName: shellCacheNames.objects });
        return response?.status === 200 ? await response.arrayBuffer() : null;
    } catch {
        // CacheStorage may be unavailable even when the same-origin HTTP resource is readable.
        return null;
    }
}

async function fetchMermaidBytes(asset, cache) {
    const { url, bytes, sha256 } = asset;
    if (isProductionManifest) return fetchVerifiedAssetBytes(url, { cache });
    const response = await fetch(url, { ...staticFetchOptions, cache, signal: AbortSignal.timeout?.(10_000) });
    if (response.status !== 200) throw new Error(`Mermaid HTTP ${response.status}`);
    return readVerifiedBytes(response, { path: mermaidPath, bytes, sha256 });
}

async function readMermaidEngine() {
    const asset = await mermaidAsset();
    if (!asset) throw new Error("Missing or invalid Mermaid asset metadata");
    const { url, bytes, sha256 } = asset;
    const valid = async (buffer) => buffer.byteLength === bytes && await sha256Hex(buffer) === sha256;
    let buffer = await cachedMermaidBytes(url);
    if (!buffer && swWarmPromise) {
        await waitBriefly(swWarmPromise);
        buffer = await cachedMermaidBytes(url);
    }
    if (!buffer) return fetchMermaidBytes(asset, "default");
    if (await valid(buffer)) return buffer;

    const result = await requestAssetRepair(url);
    if (result.repaired && !result.reloadDirect) {
        buffer = await cachedMermaidBytes(url);
        if (!buffer) return fetchMermaidBytes(asset, "default");
    } else {
        return fetchMermaidBytes(asset, "reload");
    }
    if (!await valid(buffer)) throw Object.assign(new Error("Mermaid integrity check failed"), { code: "INTEGRITY" });
    return buffer;
}

// One read per concurrent batch. Each sandbox owns its transfer; no detached buffers are retained.
async function loadMermaidEngine() {
    mermaidLoad ??= readMermaidEngine().finally(() => { mermaidLoad = null; });
    try {
        return (await mermaidLoad).slice(0);
    } catch (cause) {
        if (cause?.code === "INTEGRITY") throw cause;
        throw Object.assign(new Error("Mermaid engine unavailable", { cause }), { code: "ASSET_UNAVAILABLE" });
    }
}

// Verify X-Kodex-Web-Release on production 200 session and readiness responses.
// Only when the header is missing or malformed on a production 200 response do we
// perform a single fresh asset-manifest.json proof request.
async function verifyProductionRelease(response, signal) {
    if (!isProductionManifest || response.status !== 200) {
        return { state: "not-applicable", release: null, diagnostic: null };
    }
    const headerValue = response.headers?.get?.("X-Kodex-Web-Release")?.trim() ?? "";
    if (hex64Pattern.test(headerValue)) {
        if (headerValue === docRelease) {
            return { state: "matched", release: headerValue, diagnostic: null };
        }
        return {
            state: "mismatch",
            release: headerValue,
            diagnostic: "A newer Kodex release is active on the server. Reload to continue.",
        };
    }

    const manifestUrl = new URL("asset-manifest.json", base);
    try {
        const manifestResponse = await fetch(manifestUrl, {
            method: "GET",
            mode: "same-origin",
            credentials: "omit",
            cache: "no-store",
            redirect: "error",
            referrerPolicy: "strict-origin",
            headers: { "Accept": "application/json" },
            signal: signal ?? AbortSignal.timeout?.(10_000),
        });
        if (manifestResponse.status !== 200 || signal?.aborted) {
            void manifestResponse.body?.cancel?.().catch(() => {});
            return {
                state: "proof-failed",
                release: null,
                diagnostic: `${manifestUrl.pathname}: HTTP ${manifestResponse.status}; could not verify Kodex release after missing X-Kodex-Web-Release header.`,
            };
        }
        const manifest = await readBoundedJson(manifestResponse, maxManifestResponseBytes, { label: "Manifest" });
        const freshRelease = typeof manifest?.release === "string" && hex64Pattern.test(manifest.release)
            ? manifest.release : null;
        if (!freshRelease) {
            return {
                state: "proof-failed",
                release: null,
                diagnostic: `${manifestUrl.pathname}: invalid release identity while verifying Kodex release.`,
            };
        }
        if (freshRelease === docRelease) {
            return { state: "matched", release: freshRelease, diagnostic: null };
        }
        return {
            state: "mismatch",
            release: freshRelease,
            diagnostic: "A newer Kodex release is active on the server. Reload to continue.",
        };
    } catch (error) {
        return {
            state: "proof-failed",
            release: null,
            diagnostic: withDiagnostic("Could not verify Kodex release from asset-manifest.json.", error).message,
        };
    }
}

async function authRequest(path, body, failureMessage, { readJson = true, sessionProbe = false, workspace = false, signal } = {}) {
    const url = new URL(`api/v1/auth/${path}`, base);
    const post = body !== undefined;
    const secrets = new Set();
    secretValues(body, secrets);
    const timeout = AbortSignal.timeout?.(sessionProbe ? 15_000 : 10_000);
    const headers = { "Accept": "application/json" };
    if (post) headers["Content-Type"] = "application/json";
    const protocol = docProtocol ?? developmentProtocol;
    if (post && protocol) headers["X-Kodex-Protocol"] = protocol;
    let response;
    try {
        response = await fetch(url, {
            method: post ? "POST" : "GET",
            mode: "same-origin",
            credentials: "same-origin",
            cache: "no-store",
            redirect: "error",
            // Send the same-origin POST Origin header, without disclosing the page path or device code.
            referrerPolicy: "strict-origin",
            headers,
            body: post ? JSON.stringify(body) : undefined,
            signal: signal && timeout && AbortSignal.any ? AbortSignal.any([signal, timeout]) : signal ?? timeout,
        });
    } catch (error) {
        const diagnostic = withDiagnostic(`${failureMessage()}\n${url.pathname}: request failed`, error, secrets);
        if (sessionProbe && temporaryFetchError(error)) throw new TemporarySessionError(diagnostic.message);
        throw diagnostic;
    }

    if (sessionProbe && response.status === 200 && !isControlledByOwnScope()) {
        staticOrigin = !response.redirected && response.url === url.href
            ? canonicalStaticOrigin(response.headers.get("X-Kodex-Static-Origin")) : null;
    }
    if (response.ok && !readJson && !sessionProbe) {
        // The response has no result the caller needs, but release the body.
        void response.body?.cancel().catch(() => {});
        return;
    }
    const requestId = response.headers.get("X-Request-Id");
    const errorMeta = { httpStatus: response.status, requestId };
    const describe = (result) => {
        const title = response.status === 429 ? "Too many attempts. Try again later." : failureMessage(response.status);
        const context = diagnosticText(`${url.pathname}: HTTP ${response.status}${requestId ? `; requestId: ${requestId}` : ""}`, secrets);
        return [title, context, result].filter(Boolean).join("\n");
    };
    let result;
    try {
        result = await readAuthJson(response, sessionProbe && temporarySessionStatus(response.status));
    } catch (error) {
        const diagnostic = describe(error instanceof DisplayError ? error.message : errorDiagnostic(error, secrets));
        if (sessionProbe && response.status === 401) {
            return {
                authenticated: false,
                httpStatus: 401,
                protocol: "",
                tokenLabel: null,
                backendInstanceId: null,
                release: null,
                releaseState: "not-applicable",
                releaseMismatch: false,
                releaseDiagnostic: null,
                protocolMismatch: false,
                protocolDiagnostic: null,
                diagnostic,
            };
        }
        if (sessionProbe && (temporarySessionStatus(response.status) || (response.ok && temporaryFetchError(error)))) {
            throw new TemporarySessionError(diagnostic, errorMeta);
        }
        throw new DisplayError(diagnostic, { ...errorMeta, protocolMismatch: response.status === 426 });
    }
    secretValues(result, secrets);
    const detail = result == null ? "" : typeof result === "object" && !Array.isArray(result)
        ? responseDiagnostic(result, secrets) : "Expected a JSON object in the auth response.";
    if (sessionProbe) {
        if (response.status === 401) {
            return {
                ...result,
                authenticated: false,
                httpStatus: 401,
                protocol: "",
                tokenLabel: null,
                backendInstanceId: null,
                release: null,
                releaseState: "not-applicable",
                releaseMismatch: false,
                releaseDiagnostic: null,
                protocolMismatch: false,
                protocolDiagnostic: null,
                diagnostic: describe(detail),
            };
        }
        if (response.ok && typeof result?.authenticated === "boolean") {
            if (workspace && result.authenticated &&
                (typeof result.business_protocol !== "string" || !result.business_protocol.trim())) {
                throw new DisplayError(
                    describe("Invalid session response: 'business_protocol' must be a non-empty string."),
                    errorMeta,
                );
            }
            if (workspace && result.authenticated && result.token_label != null && typeof result.token_label !== "string") {
                throw new DisplayError(
                    describe("Invalid session response: 'token_label' must be a string or null."),
                    errorMeta,
                );
            }
            if (workspace && result.authenticated && result.backend_instance_id != null &&
                typeof result.backend_instance_id !== "string") {
                throw new DisplayError(
                    describe("Invalid session response: 'backend_instance_id' must be a string or null."),
                    errorMeta,
                );
            }
            const releaseCheck = await verifyProductionRelease(response);
            const protocol = result.authenticated ? (result.business_protocol ?? "") : "";
            const identity = sessionIdentity(result);
            const protocolMismatch = isProductionManifest && result.authenticated &&
                Boolean(docProtocol) && protocol !== docProtocol;
            const protocolDiagnostic = protocolMismatch
                ? `Cloud backend business protocol (${protocol}) is incompatible with this Web client (${docProtocol}).`
                : null;
            return {
                ...result,
                authenticated: result.authenticated,
                httpStatus: response.status,
                protocol,
                tokenLabel: result.authenticated ? (result.token_label ?? null) : null,
                identity,
                backendInstanceId: identity?.backendInstanceId ?? null,
                release: releaseCheck.release,
                releaseState: releaseCheck.state,
                releaseMismatch: releaseCheck.state === "mismatch",
                releaseDiagnostic: releaseCheck.diagnostic,
                protocolMismatch,
                protocolDiagnostic,
                diagnostic: result.authenticated ? result.diagnostic
                    : detail ? describe(detail) : undefined,
            };
        }
        if (response.ok) {
            throw new DisplayError(describe("Invalid session response: 'authenticated' must be a boolean."), errorMeta);
        }
    } else if (response.ok) {
        if ((path === "login/password" || path === "passkey/login/verify") &&
            result?.authenticated !== true) {
            throw new DisplayError(
                describe(["Sign-in response did not confirm authentication.", detail].filter(Boolean).join("\n")),
                errorMeta,
            );
        }
        return result;
    }
    if (sessionProbe && temporarySessionStatus(response.status)) {
        throw new TemporarySessionError(describe(detail), errorMeta);
    }
    throw new DisplayError(describe(detail), { ...errorMeta, protocolMismatch: response.status === 426 });
}

function session(workspace = true) {
    return authRequest("session", undefined, () => "Could not check the Kodex session.", { sessionProbe: true, workspace });
}

function invalidateHandoff() {
    pendingHandoff = null;
}

function revokePasskeyAndSlot() {
    registering?.abort();
    registering = null;
    pendingHandoff = null;
    passkeyRegistrationAllowed = false;
    delete globalThis.kodexRegisterPasskey;
}

function revokeSessionUi({ keepQuestion = false } = {}) {
    if (!keepQuestion) pendingQuestion = null;
    if (bannerSaveNotice) hideUpdateBanner();
    revokeWorkspaceFrame();
    revokePasskeyAndSlot();
    activeIdentity = null;
    browserAuthenticated = false;
    authAdmitted = false;
    invalidateNavigationLock();
}

function takeHandoffSession() {
    // Synchronously clear the private slot BEFORE returning in the same JS task.
    const slot = pendingHandoff;
    pendingHandoff = null;
    if (!slot) return null;
    if (slot.documentId !== documentId || slot.generation !== authGeneration) return null;
    if (isProductionManifest && slot.release !== docRelease) return null;
    checkQuestionIdentity(slot.identity);
    activeIdentity = slot.identity;
    return {
        authenticated: true,
        protocol: slot.protocol,
        tokenLabel: slot.tokenLabel,
        ...slot.identity,
        generation: slot.generation,
        release: slot.release,
        httpStatus: slot.httpStatus,
        transientUnavailable: false,
        releaseMismatch: false,
        protocolMismatch: false,
        failure: null,
    };
}

async function workspaceSession() {
    const gen = advanceAuthGeneration();
    pendingHandoff = null;
    try {
        const status = await session(true);
        if (status.releaseMismatch || status.releaseState === "proof-failed") {
            if (gen === authGeneration) {
                revokeSessionUi();
                requestUpdateCheck(status.releaseMismatch || status.protocolMismatch);
            }
            return {
                authenticated: false,
                protocol: status.protocol,
                tokenLabel: null,
                backendInstanceId: null,
                generation: gen,
                release: status.release,
                httpStatus: status.httpStatus,
                transientUnavailable: false,
                releaseMismatch: true,
                protocolMismatch: false,
                failure: status.releaseDiagnostic || "A newer Kodex release is active on the server. Reload to continue.",
            };
        }
        if (status.protocolMismatch) {
            if (gen === authGeneration) {
                revokeSessionUi();
                requestUpdateCheck(true);
            }
            return {
                authenticated: false,
                protocol: status.protocol,
                tokenLabel: null,
                backendInstanceId: null,
                generation: gen,
                release: status.release,
                httpStatus: status.httpStatus,
                transientUnavailable: false,
                releaseMismatch: false,
                protocolMismatch: true,
                failure: status.protocolDiagnostic || "Cloud backend protocol is incompatible with this Web client.",
            };
        }
        if (gen === authGeneration && updateCheck?.expired) cancelUpdateCheck();
        if (gen === authGeneration) {
            checkQuestionIdentity(status.authenticated ? status.identity : null);
            activeIdentity = status.identity ?? null;
        }
        return {
            authenticated: status.authenticated,
            protocol: status.authenticated ? status.protocol : "",
            tokenLabel: status.authenticated ? status.tokenLabel : null,
            ...(status.identity ?? { backendInstanceId: null, userId: null, displayName: null, tenantId: null, tenantName: null, role: null }),
            generation: gen,
            release: status.release,
            httpStatus: status.httpStatus,
            transientUnavailable: false,
            releaseMismatch: false,
            protocolMismatch: false,
            failure: null,
        };
    } catch (error) {
        const protocolConflict = error?.protocolMismatch === true || error?.httpStatus === 426;
        if (gen === authGeneration && protocolConflict) {
            revokeSessionUi();
            requestUpdateCheck(true);
        } else if (gen === authGeneration && error instanceof TemporarySessionError) {
            requestUpdateCheck();
        } else if (gen === authGeneration) {
            pendingQuestion = null;
        }
        return {
            authenticated: false,
            protocol: "",
            tokenLabel: null,
            backendInstanceId: null,
            generation: gen,
            release: error?.release ?? null,
            httpStatus: error?.httpStatus ?? 0,
            transientUnavailable: error instanceof TemporarySessionError,
            releaseMismatch: error?.releaseMismatch === true,
            protocolMismatch: protocolConflict,
            failure: error instanceof DisplayError ? error.message : errorDiagnostic(error),
        };
    }
}

function post(path, body, failureMessage, options) {
    return authRequest(path, body, failureMessage, options);
}

function supportedPasskeys() {
    return globalThis.isSecureContext && typeof globalThis.PublicKeyCredential === "function" &&
        !!navigator.credentials;
}

function decodeBase64Url(text) {
    const base64 = text.replace(/-/g, "+").replace(/_/g, "/");
    return Uint8Array.from(atob(base64), (c) => c.charCodeAt(0));
}

function encodeBase64Url(buffer) {
    let binary = "";
    for (const byte of new Uint8Array(buffer)) binary += String.fromCharCode(byte);
    return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function pushAdmitted() {
    return workspaceActive && authAdmitted && !pageHidden && !signingOut && !expiryCover && !activeBfCacheRecheck &&
        (!veil || veil.hidden) && !rendererFailure && !workspaceUpgradeRequired;
}

function deliverQuestionTarget() {
    if (!pendingQuestion || !pushListener || !pushAdmitted()) return;
    const target = pendingQuestion;
    const listener = pushListener;
    const generation = authGeneration;
    listener.open(target,
        () => pendingQuestion === target && pushListener === listener && authGeneration === generation,
        () => {
            if (pendingQuestion !== target) return false;
            pendingQuestion = null;
            return true;
        });
}

function watchBrowserPush(open, refresh) {
    const listener = { open, refresh };
    pushListener = listener;
    deliverQuestionTarget();
    return () => { if (pushListener === listener) pushListener = null; };
}

async function pushManagerOrCheck() {
    const registration = await ensureSwRegistration();
    const manager = registration?.pushManager;
    if (!manager) return "Updating";
    const worker = registration.active;
    if (!worker) {
        const candidate = registration.waiting ?? registration.installing;
        return registration.scope === base.href && candidate?.scriptURL === swScriptUrl && candidate.state !== "redundant"
            ? "NotReady" : "Updating";
    }
    if (!isOwnShellServiceWorker(registration)) return "Updating";
    if (worker.state === "activating") return "NotReady";
    if (worker.state !== "activated") return "Updating";
    const reply = await postSwMessageWithReply(worker, { type: "kodex-push-ready" });
    return reply?.type === "kodex-push-ready" && reply.scope === base.href && registration.active === worker
        ? manager : "Updating";
}

function pushMaterial(subscription, publicKey) {
    const p256dh = subscription.getKey("p256dh");
    const auth = subscription.getKey("auth");
    if (!p256dh || !auth || !subscription.endpoint) throw new Error("Incomplete subscription");
    return { endpoint: new URL(subscription.endpoint).href, p256dh: encodeBase64Url(p256dh), auth: encodeBase64Url(auth), publicKey };
}

async function inspectBrowserPush(publicKey, fingerprint) {
    if (!canUseShellSw() || !globalThis.PushManager || !globalThis.Notification?.requestPermission) return "Unsupported";
    const manager = await pushManagerOrCheck();
    if (typeof manager === "string") return manager;
    if (Notification.permission === "denied") return "Denied";
    if (!fingerprint) return "Ready";
    const sub = await manager.getSubscription();
    if (!sub || Notification.permission !== "granted" ||
        encodeBase64Url(sub.options.applicationServerKey) !== publicKey ||
        (sub.expirationTime != null && sub.expirationTime <= Date.now())) return "Ready";
    const material = pushMaterial(sub, publicKey);
    const input = [material.endpoint, material.p256dh, material.auth].join("\n");
    const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(input));
    return encodeBase64Url(digest) === fingerprint ? "Matched" : "Ready";
}

async function subscribeBrowserPush(publicKey) {
    const gen = authGeneration;
    const owner = workspaceOwnerGeneration;
    const current = () => gen === authGeneration && owner === workspaceOwnerGeneration && pushAdmitted();
    if (!current()) throw new Error("Workspace changed");
    // No await before requestPermission: this is reached only from the settings gesture.
    const permission = Notification.permission === "default" ? await Notification.requestPermission() : Notification.permission;
    if (permission !== "granted" || !current()) throw new Error("Notifications unavailable");
    const manager = await pushManagerOrCheck();
    if (typeof manager === "string" || !current()) throw new Error("Worker unavailable");
    let sub = await manager.getSubscription();
    if (!current()) throw new Error("Workspace changed");
    // Only replace obsolete local material during explicit enable. A late disable must never unsubscribe.
    if (sub && (encodeBase64Url(sub.options.applicationServerKey) !== publicKey ||
        (sub.expirationTime != null && sub.expirationTime <= Date.now()))) {
        await sub.unsubscribe();
        sub = null;
    }
    if (!current()) throw new Error("Workspace changed");
    sub ??= await manager.subscribe({ userVisibleOnly: true, applicationServerKey: decodeBase64Url(publicKey) });
    if (!current() || encodeBase64Url(sub.options.applicationServerKey) !== publicKey) throw new Error("Subscription changed");
    return JSON.stringify(pushMaterial(sub, publicKey));
}

function credentialOptions(options, registration) {
    const pk = globalThis.PublicKeyCredential;
    const parse = registration ? pk.parseCreationOptionsFromJSON : pk.parseRequestOptionsFromJSON;
    if (parse) return parse.call(pk, options);

    // Safari and other older implementations still accept BufferSources in these fields.
    const result = { ...options, challenge: decodeBase64Url(options.challenge) };
    if (registration) result.user = { ...options.user, id: decodeBase64Url(options.user.id) };
    for (const key of ["allowCredentials", "excludeCredentials"]) {
        if (options[key]) result[key] = options[key].map((item) => ({ ...item, id: decodeBase64Url(item.id) }));
    }
    return result;
}

function credentialJson(credential) {
    if (typeof credential.toJSON === "function") return credential.toJSON();
    const source = credential.response;
    const response = { clientDataJSON: encodeBase64Url(source.clientDataJSON) };
    if (source.attestationObject) {
        response.attestationObject = encodeBase64Url(source.attestationObject);
        response.transports = source.getTransports?.() ?? [];
    } else {
        response.authenticatorData = encodeBase64Url(source.authenticatorData);
        response.signature = encodeBase64Url(source.signature);
        response.userHandle = source.userHandle === null ? null : encodeBase64Url(source.userHandle);
    }
    return {
        id: credential.id,
        rawId: encodeBase64Url(credential.rawId),
        type: credential.type,
        authenticatorAttachment: credential.authenticatorAttachment,
        response,
        clientExtensionResults: credential.getClientExtensionResults(),
    };
}

async function registerPasskey(label) {
    if (!browserAuthenticated || !passkeyRegistrationAllowed) {
        throw new DisplayError("Sign in to this browser before registering a passkey.");
    }
    if (!supportedPasskeys()) throw new DisplayError("Passkeys are unavailable in this browser or on this origin.");
    if (typeof label !== "string" || !label.trim() || label.trim().length > 128) {
        throw new DisplayError("Use a passkey label of 1–128 characters.");
    }
    if (registering) throw new DisplayError("Passkey registration is already in progress.");
    const failureMessage = (status) => ({
        401: "Your session expired. Sign in again before registering a passkey.",
        403: "This origin or session is not allowed to register passkeys.",
        409: "Could not register this passkey. Try another passkey.",
    }[status] ?? "Could not register a passkey.");
    const controller = registering = new AbortController();
    const { signal } = controller;
    let options;
    try {
        options = await post("passkey/register/options", { label: label.trim() }, failureMessage, { signal });
        if (signal.aborted) throw new DisplayError("Session changed.");
        const credential = await navigator.credentials.create({ publicKey: credentialOptions(options, true), signal });
        if (signal.aborted) throw new DisplayError("Session changed.");
        if (!credential) throw new DisplayError("No passkey was created.");
        await post("passkey/register/verify", { challenge: options.challenge, credential: credentialJson(credential) },
            failureMessage, { readJson: false, signal });
    } catch (error) {
        if (error instanceof DisplayError) throw error;
        const secrets = new Set();
        secretValues(options, secrets);
        throw withDiagnostic(error?.name === "NotAllowedError" ? "Passkey registration was canceled or timed out."
            : "Could not register a passkey.", error, secrets);
    } finally {
        if (registering === controller) registering = null;
        if (updateCheck?.paused || workspaceUpgradeRequired) {
            reconcileUpdate({ wake: true });
        }
    }
}

function isConstrainedNetwork() {
    const conn = navigator?.connection;
    if (!conn) return false;
    return conn.saveData === true || conn.effectiveType === "slow-2g" || conn.effectiveType === "2g";
}

// The manifest describes decoded bytes, as does the stream consumed by WebAssembly.
// Content-Length can instead be the compressed size, or absent altogether.
const startupWasms = new Map();
for (const role of ["app-wasm", "skiko-wasm"]) {
    const asset = shellManifest.assetsByRole.get(role)?.[0];
    if (isStartupWasm(asset) && isPageStaticObject(asset)) {
        startupWasms.set(new URL(asset.url, base).href, { bytes: asset.bytes, loaded: 0, download: null });
    }
}

function showWasmProgress() {
    if (!authAdmitted || appMounted || moduleFailure || startupWasms.size !== 2) return;
    let loaded = 0;
    let total = 0;
    for (const asset of startupWasms.values()) {
        loaded += asset.loaded;
        total += asset.bytes;
    }
    bootGuard?.showDownload?.(loaded, total);
}

function startupWasmBytes(url, asset) {
    return asset.download ??= fetchVerifiedAssetBytes(url, {
        cache: isRecoveringEntry ? "reload" : "default",
        onReceivedBytes: received => {
            asset.loaded = received;
            showWasmProgress();
        },
    });
}

function fetchStartupAsset(resource, options) {
    if (startupWasms.size !== 2 || (options?.method ?? resource?.method ?? "GET") !== "GET") {
        return fetch(resource, options);
    }
    const raw = typeof resource === "string" ? resource : resource?.href ?? resource?.url;
    let url;
    try {
        url = new URL(raw, base).href;
    } catch {
        return fetch(resource, options);
    }
    const asset = startupWasms.get(url);
    if (!asset) return fetch(resource, options);
    if (asset.download || !isControlledByOwnScope()) {
        // Each instantiation gets a fresh body, including Skiko's fallback after streaming compilation.
        return startupWasmBytes(url, asset).then(bytes => new Response(bytes, {
            headers: { "Content-Type": "application/wasm" },
        }));
    }
    const response = fetch(resource, { ...options, credentials: "omit", redirect: "error" });
    if (typeof TransformStream !== "function") return response;
    // Streaming compilation may fall back to another read. Count only the current
    // attempt for this URL and ignore any late chunks from the superseded stream.
    const attempt = { bytes: asset.bytes, loaded: 0 };
    startupWasms.set(url, attempt);
    showWasmProgress();
    return response.then(result => {
        if (!result.ok || !result.body || typeof result.body.pipeThrough !== "function") return result;
        const stream = result.body.pipeThrough(new TransformStream({
            transform(chunk, controller) {
                controller.enqueue(chunk);
                if (startupWasms.get(url) !== attempt) return;
                attempt.loaded += chunk.byteLength;
                showWasmProgress();
            },
        }));
        return new Response(stream, result);
    });
}

async function importAppModule() {
    const url = new URL(app.dataset.module, base).href;
    if (!isProductionManifest || isControlledByOwnScope()) return import(url);
    if (startupWasms.size !== 2 || url !== resolveAssetUrl("kodex-web.js")) {
        throw new Error("Invalid Kodex startup assets");
    }
    // Uncontrolled imports start after session admission. Overlap both downloads with the script.
    if (!isConstrainedNetwork()) {
        for (const [key, asset] of startupWasms) {
            // The loader consumes the original promise, including any verification failure.
            void startupWasmBytes(key, asset).catch(() => {});
        }
    }
    const bytes = await fetchVerifiedAssetBytes(url, { cache: isRecoveringEntry ? "reload" : "default" });
    const blobUrl = URL.createObjectURL(new Blob([bytes], { type: "text/javascript" }));
    try {
        return await import(blobUrl);
    } finally {
        URL.revokeObjectURL(blobUrl);
    }
}

function showUpdateBanner(message, { preserveExisting = false, saveNotice = null } = {}) {
    if (!updateBanner) return;
    if (rendererFailure || signingOut || expiryCover || (veil && !veil.hidden)) return;
    if (preserveExisting && !updateBanner.hidden && updateBannerMessage?.textContent?.trim()) return;
    bannerSaveNotice = saveNotice;
    if (updateBannerMessage && message) updateBannerMessage.textContent = message;
    updateBanner.hidden = false;
    updateBannerControls();
}

function showSaveNotice(saveNotice) {
    if (saveNotice.owner !== workspaceOwnerGeneration || !workspaceActive) {
        return showUpdateBanner(defaultUpdateBannerMessage, { preserveExisting: true });
    }
    showUpdateBanner(saveNotice.confirmed
        ? "Save check complete. Reload when ready."
        : draftRiskUpdateBannerMessage, { saveNotice });
}

function canRetryBannerSave() {
    return bannerSaveNotice?.owner === workspaceOwnerGeneration && !bannerSaveNotice.confirmed &&
        workspaceActive && typeof workspaceHooks?.flushPersistence === "function";
}

function updateBannerControls() {
    if (updateBannerRetrySave) {
        updateBannerRetrySave.hidden = !canRetryBannerSave();
        updateBannerRetrySave.disabled = activeReloadLock !== null;
    }
    if (updateBannerReload) updateBannerReload.disabled = activeReloadLock !== null;
}

function hideUpdateBanner() {
    bannerSaveNotice = null;
    if (updateBanner) updateBanner.hidden = true;
    updateBannerControls();
}

function revalidatedPointerSafe(reply) {
    if (!reply || typeof reply !== "object" || reply.type !== "revalidate-release-result") {
        return false;
    }
    if (Object.prototype.hasOwnProperty.call(reply, "pointerSafe")) {
        return reply.pointerSafe === true;
    }
    if (reply.revoked === true) return true;
    if (reply.revoked !== false) return false;
    if (reply.reason === "no-cache" || reply.reason === "no-current") return true;
    if (reply.reason === undefined &&
        isProductionManifest &&
        typeof docRelease === "string" &&
        hex64Pattern.test(docRelease) &&
        typeof reply.serverRelease === "string" &&
        hex64Pattern.test(reply.serverRelease) &&
        reply.serverRelease !== docRelease) {
        return true;
    }
    return false;
}

function dispatchCommittedNavigation(lockId, navigateFn, { transferTask = null } = {}) {
    if (activeReloadLock !== lockId) return false;
    clearTimeout(navFallbackTimer);
    navFallbackTimer = null;
    if (transferTask) {
        if (transferTask.frozeInput) {
            navFrozeAppInert = true;
            transferTask.frozeInput = false;
        }
        if (transferTask.lock === lockId) {
            transferTask.lock = null;
        }
    }
    navDispatched = true;
    navFallbackTimer = setTimeout(() => {
        navFallbackTimer = null;
        if (activeReloadLock !== lockId) return;
        activeReloadLock = null;
        navDispatched = false;
        updateRecoveryCardControls();
        showUpdateBanner(reloadTimeoutUpdateBannerMessage);
    }, navFallbackTimeoutMs);
    try {
        navigateFn();
        return true;
    } catch {
        clearTimeout(navFallbackTimer);
        navFallbackTimer = null;
        if (activeReloadLock === lockId) {
            activeReloadLock = null;
            navDispatched = false;
            updateRecoveryCardControls();
            showUpdateBanner(reloadTimeoutUpdateBannerMessage);
        }
        return false;
    }
}

function manualReloadBypassingStaleShell() {
    const canManualReload = () =>
        !expiryCover &&
        !isRecoveryCardAllowed() &&
        !signingOut &&
        !pageHidden &&
        document.visibilityState === "visible" &&
        (!veil || veil.hidden);
    if (activeReloadLock !== null || !canManualReload()) return Promise.resolve();
    cancelUpdateCheck();
    if (activeReloadLock !== null || !canManualReload()) return Promise.resolve();
    const myLock = activeReloadLock = ++navLockEpoch;
    updateRecoveryCardControls();
    view?.conditional?.abort();

    const url = new URL(location.href);
    if (!isControlledByOwnScope() || url.search !== "") {
        dispatchCommittedNavigation(myLock, () => location.reload());
        return Promise.resolve();
    }

    const worker = navigator.serviceWorker.controller;
    return (async () => {
        let dispatched = false;
        try {
            let safeToReload = false;
            try {
                const reply = await postSwMessageWithReply(worker, {
                    type: "revalidate-release",
                    currentRelease: docRelease,
                }, manualRevalidateTimeoutMs);
                if (activeReloadLock !== myLock || !canManualReload()) return;
                if (navigator.serviceWorker.controller === worker && revalidatedPointerSafe(reply)) {
                    safeToReload = true;
                }
            } catch {
                if (activeReloadLock !== myLock || !canManualReload()) return;
            }
            if (activeReloadLock !== myLock || !canManualReload()) return;
            if (safeToReload) {
                dispatched = dispatchCommittedNavigation(myLock, () => location.reload());
            } else {
                const recovery = new URL(location.href);
                recovery.searchParams.set("kodex-recover", "1");
                dispatched = dispatchCommittedNavigation(myLock, () => location.replace(recovery.href));
            }
        } finally {
            if (!dispatched && activeReloadLock === myLock) {
                activeReloadLock = null;
                updateRecoveryCardControls();
            }
        }
    })();
}

if (updateBannerReload) {
    updateBannerReload.addEventListener("click", () => {
        void manualReloadBypassingStaleShell();
    });
}

function gateHasUnsavedInput() {
    if (!view?.card) return false;
    const inputs = view.card.querySelectorAll?.("input, textarea") ?? [];
    for (const input of inputs) {
        if (typeof input?.value === "string" && input.value.length > 0) return true;
    }
    return false;
}

function isAuthenticatedForPrewarm() {
    return Boolean(workspaceActive || authAdmitted || browserAuthenticated);
}

function updateAllowed() {
    return !hasDeviceParam && !recoveryBootPending() && !shellManifest.corrupted && !moduleFailure &&
        !expiryCover && !rendererFailure && !pageHidden && !signingOut && !registering && !view?.busy &&
        !gateHasUnsavedInput() &&
        document.visibilityState === "visible" && (!veil || veil.hidden);
}

function cancelUpdateCheck(keepIntent = false) {
    const task = updateCheck;
    if (!task) return;
    updateCheck = keepIntent ? { conflict: task.conflict, paused: true } : null;
    clearTimeout(task.timer);
    clearTimeout(task.timeout);
    task.controller?.abort();
    if (task.frozeInput) {
        task.frozeInput = false;
        if (app && !navFrozeAppInert) app.inert = false;
    }
    if (task.lock != null && activeReloadLock === task.lock) {
        task.lock = null;
        invalidateNavigationLock({ releaseCommittedInert: false });
    }
}

function updateTargetKey(target) {
    if (!target) return null;
    if (isProductionManifest) {
        return typeof target.release === "string" && hex64Pattern.test(target.release)
            ? target.release
            : (typeof target.protocol === "string" && target.protocol ? target.protocol : null);
    }
    return typeof target.protocol === "string" && target.protocol ? target.protocol : null;
}

function projectMandatoryUpdateBanner() {
    if (!workspaceUpgradeRequired) return;
    if (deferredSaveFailure !== null) {
        showSaveNotice(deferredSaveFailure);
        return;
    }
    showUpdateBanner(defaultUpdateBannerMessage, { preserveExisting: true });
}

function acceptWorkspaceUpgrade() {
    if (!workspaceActive || expiryCover) return false;
    pendingQuestion = null;
    const newlyRequired = !workspaceUpgradeRequired;
    workspaceUpgradeRequired = true;
    try {
        reconcileUpdate({ conflict: true, wake: newlyRequired });
    } catch {
        projectMandatoryUpdateBanner();
    }
    return true;
}

// Foreground, online, and first-conflict signals can wake a sleeping check. Repeated
// transport errors or repeated conflicts cannot reset backoff into permanent 1s polling.
function reconcileUpdate({ conflict = false, wake = false } = {}) {
    const effectiveConflict = conflict || workspaceUpgradeRequired;
    const previous = updateCheck;

    // Bucket 1: High-priority terminal / overlay / sign-out states.
    if (rendererFailure || signingOut || expiryCover || (veil && !veil.hidden)) {
        hideUpdateBanner();
        if (effectiveConflict) {
            if (previous) previous.conflict ||= effectiveConflict;
            else if (workspaceUpgradeRequired) updateCheck = { conflict: true, paused: true };
        }
        return;
    }

    // Bucket 2: Transient states with deterministic wake sources.
    if (pageHidden || document.visibilityState !== "visible" || registering || recoveryBootPending() || activeReloadLock !== null) {
        if (previous) {
            previous.conflict ||= effectiveConflict;
        } else if (workspaceUpgradeRequired || (!pageHidden && !hasDeviceParam)) {
            updateCheck = { conflict: effectiveConflict, paused: true };
        }
        return;
    }

    // Bucket 3: Executable or no-auto-recovery-source states.
    const stronger = effectiveConflict && !previous?.conflict;
    if (previous) previous.conflict ||= effectiveConflict;

    const protocolAvailable = Boolean(docProtocol ?? developmentProtocol);
    if (!updateAllowed() || !protocolAvailable) {
        if (!hasDeviceParam && !previous && (effectiveConflict || view?.busy || gateHasUnsavedInput())) {
            updateCheck = { conflict: effectiveConflict, paused: true };
        }
        if (workspaceUpgradeRequired) {
            projectMandatoryUpdateBanner();
        }
        return;
    }

    const now = Date.now();
    const cooldownPassed = Boolean(
        previous?.expired &&
        typeof previous.expiredAt === "number" &&
        (now - previous.expiredAt) >= updateExpiredCooldownMs,
    );
    if (previous?.expired && !wake && !stronger && !cooldownPassed) {
        if (workspaceUpgradeRequired) {
            projectMandatoryUpdateBanner();
        }
        return;
    }

    if (workspaceUpgradeRequired && deferredSaveFailure !== null) {
        showSaveNotice(deferredSaveFailure);
    }

    if (!previous || previous.paused || previous.expired) {
        updateCheck = {
            conflict: previous?.conflict || effectiveConflict,
            deadline: now + updateWindowMs,
            delay: 1_000,
            lock: null,
            phase: "probing",
            recheckOnSettle: false,
        };
    } else {
        if (previous.phase === "preparing" || previous.phase === "committing") return;
        if (stronger) {
            previous.delay = 1_000;
            previous.deadline = now + updateWindowMs;
        }
        if (previous.controller) {
            if (stronger || wake) previous.recheckOnSettle = true;
            return;
        }
        if (!wake && !stronger) return;
        clearTimeout(previous.timer);
        previous.timer = null;
    }
    void runUpdateCheck(updateCheck);
}

function requestUpdateCheck(conflict = false, wake = false) {
    reconcileUpdate({ conflict, wake });
}

function currentUpdate(task) {
    return updateCheck === task && activeReloadLock === task.lock && updateAllowed() &&
        task.activation === pageActivationGeneration && task.owner === workspaceOwnerGeneration;
}

async function runUpdateCheck(task) {
    if (task !== updateCheck) return;
    const remaining = task.deadline - Date.now();
    if (remaining <= 0) {
        task.expired = true;
        task.expiredAt = Date.now();
        task.controller = null;
        task.timer = null;
        if (workspaceUpgradeRequired) projectMandatoryUpdateBanner();
        return;
    }
    task.phase = "probing";
    task.activation = pageActivationGeneration;
    task.owner = workspaceOwnerGeneration;
    if (!currentUpdate(task)) return cancelUpdateCheck(true);
    const controller = task.controller = new AbortController();
    task.timeout = setTimeout(() => controller.abort(), Math.min(remaining, 5_000));
    let result;
    try {
        result = await probeReadyUpdate(task, controller.signal);
    } catch {
        // An outage, timeout or malformed readiness body is not version evidence.
    } finally {
        clearTimeout(task.timeout);
    }
    if (task !== updateCheck) return;
    if (!currentUpdate(task)) return cancelUpdateCheck(true);
    if (!controller.signal.aborted && result?.state === "mismatch") {
        task.conflict = true;
        try {
            await reloadForUpdate(task, result);
        } finally {
            if (task === updateCheck) cancelUpdateCheck(Boolean(task.keepIntent));
        }
        return;
    }
    if (!controller.signal.aborted && result?.state === "matched" && !task.conflict) {
        cancelUpdateCheck();
        return;
    }
    if (result?.state === "proof-failed") showUpdateBanner(result.diagnostic);
    task.controller = null;
    if (task.recheckOnSettle) {
        task.recheckOnSettle = false;
        void runUpdateCheck(task);
        return;
    }
    const remainingAfter = task.deadline - Date.now();
    if (remainingAfter <= 0) {
        task.expired = true;
        task.expiredAt = Date.now();
        if (workspaceUpgradeRequired) projectMandatoryUpdateBanner();
        return;
    }
    task.timer = setTimeout(() => void runUpdateCheck(task), Math.min(task.delay, remainingAfter));
    task.delay = Math.min(15_000, task.delay * 2);
}

async function probeReadyUpdate(task, signal) {
    const response = await fetch(new URL("readyz", base), {
        ...staticFetchOptions, cache: "no-store", referrerPolicy: "strict-origin",
        headers: { Accept: "application/json" }, signal,
    });
    if (signal.aborted || !currentUpdate(task) || response.status !== 200) {
        void response.body?.cancel().catch(() => {});
        return;
    }
    const body = await readBoundedJson(response, maxAuthResponseBytes, { label: "Readiness" });
    const protocol = body?.business_protocol;
    if (signal.aborted || !currentUpdate(task) || body?.status !== "ready" ||
        typeof protocol !== "string" || !protocol.trim()) return;
    if (!isProductionManifest) {
        return protocol !== developmentProtocol
            ? { state: "mismatch", protocol, release: null }
            : { state: "matched", protocol, release: null };
    }
    const releaseCheck = await verifyProductionRelease(response, signal);
    if (signal.aborted || !currentUpdate(task)) return;
    if (releaseCheck.state === "mismatch") {
        return { state: "mismatch", protocol, release: releaseCheck.release };
    }
    if (releaseCheck.state === "proof-failed") {
        return { state: "proof-failed", protocol, release: null, diagnostic: releaseCheck.diagnostic };
    }
    if (protocol !== docProtocol && releaseCheck.state === "matched") {
        return {
            state: "proof-failed",
            protocol,
            release: releaseCheck.release,
            diagnostic: `Server protocol (${protocol}) changed while static web release is still ${docRelease.slice(0, 12)}. Waiting for web assets to synchronize.`,
        };
    }
    return { state: "matched", protocol, release: releaseCheck.release };
}

function untriedUpdates(target) {
    const raw = sessionStorage.getItem(autoReloadKey);
    const parsed = raw === null ? [] : JSON.parse(raw);
    if (!Array.isArray(parsed)) return null;
    const now = Date.now();
    const attempts = [];
    for (const entry of parsed) {
        if (!entry || typeof entry.targetProtocol !== "string") return null;
        if (typeof entry.ts === "number" && Number.isFinite(entry.ts) && (now - entry.ts) > autoReloadAttemptTtlMs) {
            continue;
        }
        attempts.push(entry);
    }
    const alreadyTried = attempts.some((entry) => (
        isProductionManifest
            ? (entry.targetRelease ? entry.targetRelease === target.release : entry.targetProtocol === target.protocol)
            : entry.targetProtocol === target.protocol
    ));
    return alreadyTried ? null : attempts;
}

function handleInterruptedUpdate(task, manual) {
    if (task !== updateCheck || rendererFailure || signingOut || (veil && !veil.hidden) || hasDeviceParam) return;
    if (task.conflict || workspaceUpgradeRequired) {
        task.keepIntent = true;
        if (gateHasUnsavedInput() || view?.busy) {
            showUpdateBanner(manual);
        }
    }
}

async function reloadForUpdate(task, target) {
    const manual = defaultUpdateBannerMessage;
    try {
        const targetKey = updateTargetKey(target);
        if (targetKey !== null && deferredSaveFailure?.targetKey === targetKey) {
            return showSaveNotice(deferredSaveFailure);
        }
        if (!untriedUpdates(target)) return showUpdateBanner(manual);

        // Phase 1 (Preparing): keep UI readable and interactive while SW prewarms or revokes pointer.
        task.phase = "preparing";
        if (isControlledByOwnScope()) {
            const worker = navigator.serviceWorker.controller;
            let pointerSafe = false;
            if (isProductionManifest && target.release && isAuthenticatedForPrewarm()) {
                const pingReply = await postSwMessageWithReply(worker, {
                    type: "ping-shell-schema",
                }, swSchemaPingTimeoutMs, task.controller.signal);
                if (!currentUpdate(task)) {
                    handleInterruptedUpdate(task, manual);
                    return;
                }
                if (navigator.serviceWorker.controller !== worker) {
                    return showUpdateBanner(manual);
                }
                const supportsPrepareUpdate =
                    pingReply?.type === "shell-schema" &&
                    pingReply.schema === SHELL_SCHEMA_VERSION &&
                    pingReply.prepareUpdate === true;
                if (supportsPrepareUpdate) {
                    const prepReply = await postSwMessageWithReply(worker, {
                        type: "prepare-update",
                        release: target.release,
                        protocol: target.protocol,
                        currentRelease: docRelease,
                    }, prepareUpdateTimeoutMs, task.controller.signal);
                    if (!currentUpdate(task)) {
                        handleInterruptedUpdate(task, manual);
                        return;
                    }
                    if (navigator.serviceWorker.controller !== worker) {
                        return showUpdateBanner(manual);
                    }
                    if (prepReply?.type === "prepare-update-result" && prepReply?.pointerSafe === true) {
                        pointerSafe = true;
                    }
                }
            }
            if (!pointerSafe) {
                const revalReply = await postSwMessageWithReply(worker, {
                    type: "revalidate-release",
                    currentRelease: docRelease,
                }, revalidateReleaseTimeoutMs, task.controller.signal);
                if (!currentUpdate(task)) {
                    handleInterruptedUpdate(task, manual);
                    return;
                }
                if (navigator.serviceWorker.controller !== worker || !revalidatedPointerSafe(revalReply)) {
                    return showUpdateBanner(manual);
                }
            }
        }

        // Phase 2 (Committing): acquire navigation lock, briefly freeze input, confirm persistence, and reload.
        if (!currentUpdate(task) || activeReloadLock !== null) {
            handleInterruptedUpdate(task, manual);
            return;
        }
        task.phase = "committing";
        task.lock = activeReloadLock = ++navLockEpoch;
        updateRecoveryCardControls();

        if (workspaceActive) {
            task.frozeInput = !app.inert;
            if (task.frozeInput) app.inert = true;
            const saved = await waitForWorkspaceSaveWithCap({
                intent: true, timeoutMs: 3_000, signal: task.controller.signal,
            });
            if (!currentUpdate(task)) {
                handleInterruptedUpdate(task, manual);
                return;
            }
            if (saved.confirmed !== true || !saved.current?.()) {
                const notice = { targetKey, owner: task.owner, confirmed: false };
                if (targetKey !== null) deferredSaveFailure = notice;
                return showSaveNotice(notice);
            }
        }

        const attempts = untriedUpdates(target);
        if (!attempts) return showUpdateBanner(manual);
        attempts.push({
            sourceRelease: docRelease,
            sourceProtocol: docProtocol ?? developmentProtocol,
            targetRelease: target.release,
            targetProtocol: target.protocol,
            ts: Date.now(),
        });
        const encoded = JSON.stringify(attempts);
        sessionStorage.setItem(autoReloadKey, encoded);
        if (sessionStorage.getItem(autoReloadKey) !== encoded) return showUpdateBanner(manual);
        view?.conditional?.abort();
        dispatchCommittedNavigation(task.lock, () => location.reload(), { transferTask: task });
    } catch {
        if (currentUpdate(task)) showUpdateBanner(manual);
    }
}

function invalidateNavigationLock({ releaseCommittedInert = true } = {}) {
    clearTimeout(navFallbackTimer);
    navFallbackTimer = null;
    navDispatched = false;
    if (releaseCommittedInert && navFrozeAppInert) {
        navFrozeAppInert = false;
        if (app) app.inert = false;
    }
    navLockEpoch++;
    activeReloadLock = null;
    updateRecoveryCardControls();
}

function isRecoveryCardAllowed() {
    if (!rendererFailure || !recoveryCard || expiryCover) return false;
    if (veil && !veil.hidden) return false;
    if ((shell && !shell.hidden) || view) return false;
    return true;
}

function isCanvasEventOwnedByApp(event) {
    if (!app) return false;
    const path = typeof event?.composedPath === "function" ? event.composedPath() : [event?.target].filter(Boolean);
    if (!Array.isArray(path) || path.length === 0) return false;
    const originTarget = path[0];
    if (String(originTarget?.tagName ?? "").toUpperCase() !== "CANVAS") return false;
    if (path.includes(app)) return true;
    if (typeof app.contains === "function" && app.contains(originTarget)) return true;
    for (const node of path) {
        const host = node?.host;
        if (host && (host === app || (typeof app.contains === "function" && app.contains(host)))) {
            return true;
        }
    }
    return false;
}

function setAppInertForRecovery(shouldBeInert) {
    if (!app) return;
    if (shouldBeInert) {
        if (appPreviousInert === null) {
            appPreviousInert = Boolean(app.hasAttribute?.("inert") || app.inert === true);
        }
        app.setAttribute?.("inert", "");
        app.inert = true;
    } else if (appPreviousInert !== null) {
        const restore = appPreviousInert;
        appPreviousInert = null;
        if (restore) {
            app.setAttribute?.("inert", "");
            app.inert = true;
        } else {
            app.removeAttribute?.("inert");
            app.inert = false;
        }
    }
}

function updateRecoveryCardControls() {
    updateBannerControls();
    if (!recoveryCard) return;
    const locked = activeReloadLock !== null;
    const unconfirmed = recoverySaveState === "unconfirmed";
    if (recoveryStatus) {
        if (recoverySaveState === "saving") {
            recoveryStatus.setAttribute?.("role", "status");
            recoveryStatus.textContent = "Saving drafts…";
        } else if (recoverySaveState === "saved") {
            recoveryStatus.setAttribute?.("role", "status");
            recoveryStatus.textContent = "Save check complete. Reload to restore the display.";
        } else if (recoverySaveState === "no-workspace") {
            recoveryStatus.setAttribute?.("role", "status");
            recoveryStatus.textContent = "No unsaved workspace drafts need to be saved.";
        } else if (unconfirmed) {
            recoveryStatus.setAttribute?.("role", "alert");
            recoveryStatus.textContent = "Drafts may not be saved. You can retry saving or reload anyway.";
        } else {
            recoveryStatus.setAttribute?.("role", "status");
            recoveryStatus.textContent = "";
        }
    }
    if (recoveryDetail) {
        recoveryDetail.textContent = rendererFailure?.reason === "context-unavailable"
            ? "WebGL graphics are unavailable in this browser session. Reload to try again."
            : "The browser graphics surface could not be restored. Reload this page to continue.";
    }
    if (recoveryReloadBtn) {
        recoveryReloadBtn.hidden = unconfirmed;
        recoveryReloadBtn.disabled = locked;
    }
    if (recoveryRetrySaveBtn) {
        recoveryRetrySaveBtn.hidden = !unconfirmed;
        recoveryRetrySaveBtn.disabled = locked;
    }
    if (recoveryReloadAnywayBtn) {
        recoveryReloadAnywayBtn.hidden = !unconfirmed;
        recoveryReloadAnywayBtn.disabled = locked;
    }
}

function projectRendererRecovery() {
    const allowed = isRecoveryCardAllowed();
    setAppInertForRecovery(allowed || expiryCover != null);
    if (!recoveryCard) return;
    updateRecoveryCardControls();
    if (allowed) {
        const wasHidden = Boolean(recoveryCard.hidden);
        recoveryCard.hidden = false;
        if (wasHidden) {
            recoveryTitle?.focus?.();
        }
    } else {
        if (!recoveryCard.hidden) {
            recoveryCard.hidden = true;
        }
    }
}

function invalidateWorkspaceSave() {
    currentSave = null;
    recoverySaveState = "idle";
    updateRecoveryCardControls();
}

function advanceAuthGeneration({ retainWorkspace = false } = {}) {
    authGeneration++;
    revokeWorkspaceFrame(retainWorkspace);
    if (currentSave) {
        invalidateWorkspaceSave();
        if (rendererFailure && !navDispatched && activeReloadLock !== null) invalidateNavigationLock();
    }
    return authGeneration;
}

function startWorkspaceSave(intent) {
    if (intent === false && currentSave?.promise && currentSave.current()) return currentSave;
    const doc = documentId;
    const auth = authGeneration;
    const activation = pageActivationGeneration;
    const ownerGen = workspaceOwnerGeneration;
    const current = () => currentSave === entry && doc === documentId && auth === authGeneration &&
        activation === pageActivationGeneration && ownerGen === workspaceOwnerGeneration && !pageHidden && workspaceActive;
    const entry = { current, promise: null };
    currentSave = entry;
    entry.promise = flushWorkspaceSave(intent, current).then((outcome) => {
        if (!current()) return { confirmed: false, reason: "save-superseded" };
        entry.promise = null;
        // Late success after a timeout updates status only; NEVER auto-navigates.
        if (rendererFailure) {
            recoverySaveState = outcome.confirmed ? "saved" : "unconfirmed";
            projectRendererRecovery();
        }
        return outcome;
    });
    return entry;
}

function flushWorkspaceSave(intent, current) {
    if (!workspaceActive) {
        recoverySaveState = "no-workspace";
        projectRendererRecovery();
        return Promise.resolve({ confirmed: true, reason: "no-workspace" });
    }
    if (typeof workspaceHooks?.flushPersistence !== "function") {
        recoverySaveState = "unconfirmed";
        projectRendererRecovery();
        return Promise.resolve({ confirmed: false, reason: "persistence-unregistered" });
    }
    recoverySaveState = "saving";
    projectRendererRecovery();
    let rawPromise;
    try {
        rawPromise = Promise.resolve(workspaceHooks.flushPersistence(intent, current));
    } catch {
        rawPromise = Promise.resolve({ confirmed: false, reason: "flush-threw" });
    }
    return rawPromise.then(
        (res) => {
            const confirmed = Boolean(res && res.confirmed === true);
            const reason = typeof res?.reason === "string" ? res.reason : (confirmed ? "confirmed" : "unconfirmed");
            return { confirmed, reason };
        },
        () => ({ confirmed: false, reason: "flush-rejected" }),
    );
}

function waitForWorkspaceSaveWithCap({ intent = false, timeoutMs = RECOVERY_SAVE_WAIT_MS, signal } = {}) {
    const { promise: savePromise, current } = startWorkspaceSave(intent);
    return new Promise((resolve) => {
        let settled = false;
        const abort = () => finish({ confirmed: false, reason: "cancelled" });
        const finish = (value) => {
            if (settled) return;
            settled = true;
            clearTimeout(timer);
            signal?.removeEventListener("abort", abort);
            if (value.timedOut && current() && rendererFailure) {
                recoverySaveState = "unconfirmed";
                projectRendererRecovery();
            }
            resolve({ ...value, current });
        };
        const timer = setTimeout(() => finish({ confirmed: false, reason: "save-wait-timeout", timedOut: true }), timeoutMs);
        signal?.addEventListener("abort", abort, { once: true });
        savePromise.then(finish, () => finish({ confirmed: false, reason: "save-failed" }));
    });
}

function bannerRetryAllowed(notice) {
    return notice === bannerSaveNotice && canRetryBannerSave() && updateBanner?.hidden === false &&
        updateBannerRetrySave?.hidden === false && !rendererFailure && !view && (!shell || shell.hidden) &&
        (!veil || veil.hidden) && !signingOut && !pageHidden && document.visibilityState === "visible";
}

async function retryWorkspaceSave(notice) {
    if (activeReloadLock !== null || signingOut || pageHidden || !workspaceActive) return;
    if (notice) {
        if (!bannerRetryAllowed(notice)) return;
        cancelUpdateCheck(true);
        if (activeReloadLock !== null || !bannerRetryAllowed(notice)) return;
    } else if (!isRecoveryCardAllowed() || recoveryCard.hidden || recoverySaveState !== "unconfirmed") {
        return;
    }
    const lockId = activeReloadLock = ++navLockEpoch;
    updateRecoveryCardControls();
    try {
        const outcome = await waitForWorkspaceSaveWithCap({ intent: "retry-save" });
        if (notice && activeReloadLock === lockId && outcome.current() && bannerRetryAllowed(notice)) {
            notice.confirmed = outcome.confirmed;
            showSaveNotice(notice);
        }
    } finally {
        if (activeReloadLock === lockId) {
            activeReloadLock = null;
            updateRecoveryCardControls();
        }
    }
}

function handleRecoveryAction(mode) {
    if (!rendererFailure || activeReloadLock !== null || !isRecoveryCardAllowed()) return;
    const lockId = ++navLockEpoch;
    activeReloadLock = lockId;
    const snapshot = {
        docId: documentId,
        authGen: authGeneration,
        ownerGen: workspaceOwnerGeneration,
        activationGen: pageActivationGeneration,
        lockId,
    };
    const isStillValid = () => (
        snapshot.docId === documentId &&
        snapshot.authGen === authGeneration &&
        snapshot.ownerGen === workspaceOwnerGeneration &&
        snapshot.activationGen === pageActivationGeneration &&
        snapshot.lockId === navLockEpoch &&
        activeReloadLock === lockId &&
        isRecoveryCardAllowed()
    );
    updateRecoveryCardControls();

    if (mode === "reload-anyway") {
        if (isStillValid()) {
            dispatchCommittedNavigation(lockId, () => location.reload());
        }
        return;
    }

    // mode === "reload"
    if (!workspaceActive) {
        if (isStillValid()) {
            dispatchCommittedNavigation(lockId, () => location.reload());
        }
        return;
    }

    void waitForWorkspaceSaveWithCap({ intent: true }).then((outcome) => {
        if (!isStillValid() || !outcome.current()) return;
        if (outcome.confirmed) {
            dispatchCommittedNavigation(lockId, () => location.reload());
            return;
        }
        recoverySaveState = "unconfirmed";
        activeReloadLock = null;
        projectRendererRecovery();
    });
}

function recordRendererFailure(generation, rawReason) {
    const normalizedGen = Number.isFinite(Number(generation)) ? Number(generation) : 0;
    if (rendererFailure) return false;
    const reason = typeof rawReason === "string" && ALLOWED_RENDERER_FAILURE_REASONS.has(rawReason)
        ? rawReason
        : "renderer-failed";
    rendererFailure = Object.freeze({ generation: normalizedGen, reason });
    pendingQuestion = null;
    revokeWorkspaceFrame();
    cancelUpdateCheck();
    hideUpdateBanner();
    invalidateNavigationLock();
    // Revoke any unadmitted session handoff & speculative fonts so late async awaits never launch a zombie workspace.
    invalidateHandoff();
    cancelSpeculativeFonts();
    if (workspaceActive && !expiryCover) {
        void waitForWorkspaceSaveWithCap({ intent: false });
    } else {
        recoverySaveState = "no-workspace";
    }
    releaseExpiryCoverIfRendererFailed();
    projectRendererRecovery();
    return true;
}

function onRendererFailedEvent(event) {
    if (!isCanvasEventOwnedByApp(event)) return;
    const detail = event?.detail ?? {};
    recordRendererFailure(detail.generation, detail.reason);
}

function ensureRendererFailureListener() {
    if (rendererFailureListenerInstalled || !app?.addEventListener) return;
    rendererFailureListenerInstalled = true;
    app.addEventListener("compose-web-renderer-failed", onRendererFailedEvent);
}

ensureRendererFailureListener();

// Only a live workspace activation can authorize a copy. Session probes and
// renderer recovery may invalidate a frame, but cannot grant that authority.
let frameOwner = false;
let frameHost = null;
let surface = null;

function isMainCanvas(canvas) {
    if (!app || !canvas?.isConnected) return false;
    const root = canvas.getRootNode();
    return root.host?.parentElement?.parentElement === app && root.host.shadowRoot === root &&
        root.querySelector("canvas") === canvas;
}

function dropShot(target) {
    const shot = target.shot;
    if (!shot) return;
    target.shot = null;
    shot.remove();
    shot.width = shot.height = 0;
}

function maskCanvas(target) {
    if (!target || !frameHost || target.opacity != null) return;
    target.opacity = target.canvas.style.opacity;
    target.canvas.style.opacity = "0";
}

function revealCanvas(target) {
    if (target.opacity == null) return;
    target.canvas.style.opacity = target.opacity;
    target.opacity = null;
}

function cancelFrame(target) {
    target.capturable = false;
    const pending = target.pending;
    if (!pending) return;
    target.pending = null;
    if (pending.raf != null) cancelAnimationFrame(pending.raf);
    pending.resize?.disconnect();
    if (pending.installed) setFrameCallback(pending.host, null);
}

function revokeWorkspaceFrame(retainWorkspace = false) {
    if (!retainWorkspace) {
        if (workspaceActive || frameOwner) maskCanvas(surface);
        frameOwner = false;
    }
    if (!surface) return;
    cancelFrame(surface);
    dropShot(surface);
    requestFrame();
}

function setFrameCallback(host, callback) {
    try {
        host.setter(callback);
    } catch (error) {
        // A missing draw observer must never leave the application invisible.
        console.warn("Workspace frame observer unavailable", error);
        if (frameHost === host) unregisterFrameHost(host);
    }
}

function unregisterFrameHost(host) {
    if (frameHost !== host) return;
    frameHost = null;
    if (!surface) return;
    cancelFrame(surface);
    dropShot(surface);
    revealCanvas(surface);
}

function registerWorkspaceFrame(setter) {
    if (frameHost) unregisterFrameHost(frameHost);
    const host = frameHost = { setter };
    if (surface?.awaitingReattach) maskCanvas(surface);
    requestFrame();
    return () => unregisterFrameHost(host);
}

function drawable(target) {
    return appMounted && !app.hidden && !view && !pageHidden && !moduleFailure && !rendererFailure &&
        !target.awaitingReattach && isMainCanvas(target.canvas) && !target.gl.isContextLost();
}

function matchesLayout(canvas) {
    const width = app.clientWidth;
    const height = app.clientHeight;
    const dpr = Math.fround(devicePixelRatio);
    const backing = css => Math.trunc(Math.fround(css * dpr));
    return width > 0 && height > 0 && canvas.width > 0 && canvas.height > 0 &&
        canvas.style.width === `${width}px` && canvas.style.height === `${height}px` &&
        canvas.width === backing(width) && canvas.height === backing(height);
}

function requestFrame() {
    const target = surface;
    if (!target || !frameHost || target.pending || pageHidden || rendererFailure || moduleFailure ||
        (target.opacity == null && (!frameOwner || signingOut || target.capturable))) return;
    const pending = target.pending = { host: frameHost };
    const auth = authGeneration;
    const owner = workspaceOwnerGeneration;
    const activation = pageActivationGeneration;
    const current = () => target === surface && target.pending === pending && pending.host === frameHost &&
        auth === authGeneration && owner === workspaceOwnerGeneration && activation === pageActivationGeneration;
    const visible = () => document.visibilityState === "visible" && drawable(target);

    // Activation precedes the Kotlin state assignment; a gate may also hide
    // the app later in this same stack. Never install a request for either old view.
    queueMicrotask(() => {
        if (!current()) return;
        if (!visible()) return cancelFrame(target);
        pending.installed = true;
        setFrameCallback(pending.host, isWorkspace => {
            if (!current() || pending.raf != null || isWorkspace !== workspaceActive) return;
            if (pending.resize && !matchesLayout(target.canvas)) return;
            const { canvas } = target;
            const { width, height } = canvas;
            // The root draw precedes Skiko's flush. Confirm on the next frame,
            // not from inside drawContent or from a context-restored event.
            function confirm(retry) {
                if (!current()) return;
                pending.raf = null;
                if (!visible() || isWorkspace !== workspaceActive) return cancelFrame(target);
                const sameBacking = width > 0 && height > 0 && width === canvas.width && height === canvas.height;
                if (!sameBacking || !matchesLayout(canvas)) {
                    if (retry && app.clientWidth > 0 && app.clientHeight > 0) {
                        pending.raf = requestAnimationFrame(() => confirm(false));
                        return;
                    }
                    // Layout can bounce without a Skiko reattach. Keep the shot
                    // and wait for layout or a new draw, never poll for a resize.
                    if (sameBacking) {
                        revealCanvas(target);
                        if (!isWorkspace) return cancelFrame(target);
                    }
                    if (!pending.resize && typeof ResizeObserver === "function") {
                        pending.resize = new ResizeObserver(() => {
                            if (current() && pending.raf == null && matchesLayout(canvas)) {
                                cancelFrame(target);
                                requestFrame();
                            }
                        });
                        pending.resize.observe(app);
                    }
                    return;
                }
                dropShot(target);
                revealCanvas(target);
                cancelFrame(target);
                target.capturable = isWorkspace && frameOwner && !signingOut && frameHost === pending.host;
            }
            pending.raf = requestAnimationFrame(() => confirm(true));
        });
    });
}

function captureHiddenFrame() {
    const target = surface;
    if (!target) return;
    const capture = target.capturable && frameOwner && workspaceActive && !signingOut && !target.shot &&
        document.visibilityState === "hidden" && (!veil || veil.hidden) && (!shell || shell.hidden) &&
        drawable(target) && matchesLayout(target.canvas);
    cancelFrame(target);
    if (!capture) return;
    try {
        const shot = target.shot = document.createElement("canvas");
        shot.id = "kodex-frame-snapshot";
        shot.setAttribute("aria-hidden", "true");
        shot.width = target.canvas.width;
        shot.height = target.canvas.height;
        const context = shot.getContext("2d");
        context.drawImage(target.canvas, 0, 0);
        if (context.isContextLost?.() || target.gl.isContextLost()) return dropShot(target);
        app.prepend(shot);
    } catch (error) {
        dropShot(target);
        console.warn("Workspace frame copy unavailable", error);
    }
}

function detachSurface() {
    const target = surface;
    if (!target) return;
    surface = null;
    target.canvas.removeEventListener("webglcontextlost", target.invalidate);
    target.canvas.removeEventListener("webglcontextrestored", target.invalidate);
    cancelFrame(target);
    dropShot(target);
    revealCanvas(target);
}

function attachSurface(canvas, gl) {
    if (surface && (surface.canvas !== canvas || surface.gl !== gl)) detachSurface();
    if (gl.isContextLost()) {
        surface?.invalidate();
        return;
    }
    if (!gl.getContextAttributes()?.preserveDrawingBuffer) {
        detachSurface();
        console.warn("Workspace drawing buffer not preserved");
        return;
    }
    if (!surface) {
        const target = surface = { canvas, gl };
        target.invalidate = () => {
            target.awaitingReattach = true;
            cancelFrame(target);
            maskCanvas(target);
        };
        canvas.addEventListener("webglcontextlost", target.invalidate);
        canvas.addEventListener("webglcontextrestored", target.invalidate);
    }
    cancelFrame(surface);
    surface.awaitingReattach = false;
    requestFrame();
}

// Intercept only Skiko's parameterized creation, not its instance forwarding
// or subsequent getContext("webgl2") lookups. The original call owns failures.
try {
    const prototype = HTMLCanvasElement.prototype;
    const original = prototype.getContext;
    prototype.getContext = function (...args) {
        if (args[0] !== "webgl2" || !args[1] || !isMainCanvas(this) || args[1].majorVersion !== 2 ||
            moduleFailure || rendererFailure) return Reflect.apply(original, this, args);
        let gl;
        try {
            const options = { ...args[1], preserveDrawingBuffer: true };
            gl = Reflect.apply(original, this, [args[0], options, ...args.slice(2)]);
        } catch {
            // Retry once below with the exact original arguments.
        }
        gl ??= Reflect.apply(original, this, args);
        try {
            if (gl) attachSurface(this, gl);
            else if (surface?.canvas === this) surface.invalidate();
            else detachSurface();
        } catch (error) {
            detachSurface();
            console.warn("Workspace surface unavailable", error);
        }
        return gl;
    };
} catch (error) {
    console.warn("Workspace canvas observation unavailable", error);
}

recoveryReloadBtn?.addEventListener?.("click", () => handleRecoveryAction("reload"));
recoveryRetrySaveBtn?.addEventListener?.("click", () => retryWorkspaceSave(null));
updateBannerRetrySave?.addEventListener?.("click", () => {
    if (bannerSaveNotice) void retryWorkspaceSave(bannerSaveNotice);
});
recoveryReloadAnywayBtn?.addEventListener?.("click", () => handleRecoveryAction("reload-anyway"));

function showBfCacheVeil(message, { isError = false, showRetry = false, onRetry = null } = {}) {
    if (!veil) return;
    hideUpdateBanner();
    invalidateNavigationLock();
    if (veilMessage) {
        veilMessage.setAttribute("role", isError ? "alert" : "status");
        veilMessage.textContent = message;
    }
    if (veilRetry) {
        veilRetry.hidden = !showRetry;
        veilRetry.onclick = onRetry;
    }
    veil.hidden = false;
    projectRendererRecovery();
}

function hideBfCacheVeil({ admit = true } = {}) {
    cancelBfCacheRetry?.();
    cancelBfCacheRetry = null;
    if (veil) veil.hidden = true;
    if (veilRetry) {
        veilRetry.hidden = true;
        veilRetry.onclick = null;
    }
    projectRendererRecovery();
    if (admit && veil) signalAppAdmission();
}

function revokeActiveWorkspace() {
    if (expiryCover) return;
    expiryCover = { waitingForUi: false };
    workspaceHooks = null;
    activeBfCacheRecheck = null;
    cancelBfCacheRetry?.();
    cancelBfCacheRetry = null;
    cancelUpdateCheck();
    workspaceUpgradeRequired = false;
    deferredSaveFailure = null;
    invalidateWorkspaceSave();
    revokeSessionUi();
    hideUpdateBanner();
    projectRendererRecovery();
    showBfCacheVeil("Session expired. Sign in again.");
}

function releaseExpiryCover() {
    if (!expiryCover || workspaceHooks) return;
    expiryCover = null;
    hideBfCacheVeil({ admit: false });
}

function commitNonWorkspaceUi() {
    if (expiryCover?.waitingForUi) releaseExpiryCover();
}

function releaseExpiryCoverIfRendererFailed() {
    // A terminal renderer cannot produce a Compose SideEffect. Either event can arrive first.
    if (rendererFailure) commitNonWorkspaceUi();
}

function captureWorkspaceExit() {
    const cover = expiryCover;
    if (!cover || workspaceHooks) return null;
    return (cancelled) => {
        if (cover !== expiryCover || workspaceHooks) return;
        if (cancelled) return releaseExpiryCover();
        cover.waitingForUi = true;
        releaseExpiryCoverIfRendererFailed();
    };
}

function signalAppAdmission() {
    if (appMounted && !app.hidden && !moduleFailure && !expiryCover) {
        globalThis.dispatchEvent?.(new Event("kodex-app-admitted"));
    }
}

function removeGate() {
    view?.cancelSessionRetry?.();
    view?.conditional?.abort();
    view = undefined;
    continueGatePending = false;
    shell.replaceChildren();
    shell.hidden = true;
}

function handleVersionOrReleaseConflict(diagnostic, conflict = true) {
    revokeSessionUi();
    cancelSpeculativeFonts();
    if (workspaceActive) {
        showUpdateBanner(diagnostic);
    } else {
        const gate = renderGate(null, diagnostic, {
            isError: true,
            retry: () => manualReloadBypassingStaleShell(),
            retryLabel: "Reload page",
        });
        gate.reloadOnly = true;
    }
    requestUpdateCheck(conflict);
}

function surfaceModuleFailure(error) {
    detachSurface();
    revokeSessionUi();
    cancelSpeculativeFonts();
    app.hidden = true;
    app.replaceChildren();
    const diagnostic = withDiagnostic("Could not start Kodex.", error).message;
    bootGuard?.markModuleFailure?.(diagnostic);
    if (isProductionManifest && !hasDeviceParam && !deviceCode && !workspaceActive && !isRecoveringEntry) {
        const badUrls = ["app-script", "app-wasm", "skiko-wasm"]
            .map((role) => shellManifest.assetsByRole.get(role)?.[0])
            .filter(Boolean)
            .map((asset) => new URL(asset.url, base).href);
        if (isControlledByOwnScope() && badUrls.length > 0) {
            void Promise.all(
                badUrls.map((url) => postSwMessageWithReply(navigator.serviceWorker.controller, {
                    type: "invalidate-asset",
                    url,
                    release: docRelease,
                }, 400)),
            ).finally(() => {
                if (!bootGuard?.recoverOnce?.("module-failure", diagnostic)) {
                    renderGate(null, diagnostic, {
                        isError: true,
                        retry: () => location.reload(),
                        retryLabel: "Reload page",
                    });
                }
            });
            return;
        }
        if (bootGuard?.recoverOnce?.("module-failure", diagnostic)) {
            return;
        }
    }
    renderGate(null, diagnostic, {
        isError: true,
        retry: () => location.reload(),
        retryLabel: "Reload page",
    });
}

function onAppMountedSuccessfully() {
    requestFrame();
    startupWasms.clear();
    bootGuard?.markAppMounted?.();
    signalAppAdmission();
    const wasRecoveringBoot = recoveryBootPending();
    if (wasRecoveringBoot) {
        recoveredFromRecoveryUrl = true;
        try {
            const clean = new URL(location.href);
            clean.searchParams.delete("kodex-recover");
            globalThis.history?.replaceState?.(null, "", clean.href);
        } catch {
            // Ignore history restrictions.
        }
    }
    if (!moduleFailure && !isRecoveryQueryPresent()) {
        schedulePostAuthWarmUp(wasRecoveringBoot);
    }
    if (updateCheck?.paused || workspaceUpgradeRequired) {
        reconcileUpdate({ wake: wasRecoveringBoot });
    }
}

function ensureAppLoaded() {
    appLoad ??= importAppModule().then(async (module) => {
        const entry = module?.["app-web"] ?? module?.default ?? globalThis["app-web"];
        if (entry && typeof entry.then === "function") await entry;
        if (moduleFailure) return;
        if (registeredMount) {
            tryCompleteAdmission();
        } else if (appAwaitingReady) {
            // Real :app-web runtime is asynchronously awaiting Skiko readiness and will call
            // either registerAppMount(...) or reportModuleFailure(...).
        } else if (authAdmitted && !appMounted) {
            // Compatibility path for lightweight test modules that run directly without registerAppMount.
            appMounted = true;
            handedOffToKotlin = true;
            removeGate();
            browserAuthenticated = true;
            passkeyRegistrationAllowed = true;
            globalThis.kodexRegisterPasskey = registerPasskey;
            app.hidden = false;
            onAppMountedSuccessfully();
        }
    }).catch((error) => {
        reportModuleFailure(error);
    });
    return appLoad;
}

function tryCompleteAdmission() {
    if (!authAdmitted) return;
    if (rendererFailure) {
        pendingHandoff = null;
        cancelSpeculativeFonts();
        signInWaiter = undefined;
        workspaceActive = false;
        workspaceHooks = null;
        workspaceUpgradeRequired = false;
        deferredSaveFailure = null;
        authAdmitted = false;
        removeGate();
        app.hidden = true;
        recoverySaveState = "no-workspace";
        projectRendererRecovery();
        return;
    }
    if (moduleFailure) {
        surfaceModuleFailure(moduleFailure);
        return;
    }
    if (signInWaiter) {
        const waiter = signInWaiter;
        signInWaiter = undefined;
        removeGate();
        browserAuthenticated = true;
        passkeyRegistrationAllowed = true;
        globalThis.kodexRegisterPasskey = registerPasskey;
        maskCanvas(surface);
        app.hidden = false;
        onAppMountedSuccessfully();
        waiter.resolve(null);
        return;
    }
    if (appMounted) return;
    if (registeredMount) {
        appMounted = true;
        handedOffToKotlin = true;
        removeGate();
        browserAuthenticated = true;
        passkeyRegistrationAllowed = true;
        globalThis.kodexRegisterPasskey = registerPasskey;
        app.hidden = false;
        const mount = registeredMount;
        try {
            mount();
        } catch (error) {
            appMounted = false;
            reportModuleFailure(error);
            return;
        }
        onAppMountedSuccessfully();
        return;
    }
    void ensureAppLoaded();
}

function registerAppMount(mountFn) {
    if (typeof mountFn !== "function") return false;
    if (!registeredMount) registeredMount = mountFn;
    tryCompleteAdmission();
    return true;
}

function reportModuleFailure(error) {
    startupWasms.clear();
    if (!moduleFailure) moduleFailure = error ?? new Error("Kodex runtime failed to initialize.");
    if (authAdmitted) {
        surfaceModuleFailure(moduleFailure);
    }
}

function issueHandoffAndAdmit(gen, status) {
    if (gen !== authGeneration) return;
    removeGate();
    if (deviceCode) {
        cancelUpdateCheck();
        pendingHandoff = null;
        cancelSpeculativeFonts();
        void reviewDevice(gen, status.identity);
        return;
    }
    if (rendererFailure) {
        // Hard rule on terminal Unrecoverable document re-login:
        // NEVER issue handoff slot, NEVER resolve signInWaiter, NEVER mount a zombie workspace/SSE.
        pendingHandoff = null;
        cancelSpeculativeFonts();
        signInWaiter = undefined;
        workspaceActive = false;
        workspaceHooks = null;
        workspaceUpgradeRequired = false;
        deferredSaveFailure = null;
        browserAuthenticated = true;
        authAdmitted = false;
        app.hidden = true;
        recoverySaveState = "no-workspace";
        projectRendererRecovery();
        return;
    }
    if (lastIssuedGeneration !== gen) {
        lastIssuedGeneration = gen;
        pendingHandoff = Object.freeze({
            documentId,
            generation: gen,
            release: status.release ?? docRelease,
            protocol: status.protocol,
            tokenLabel: status.tokenLabel ?? null,
            identity: status.identity,
            httpStatus: status.httpStatus ?? 200,
            authenticated: true,
        });
    }
    authAdmitted = true;
    // Start a fresh wait after interactive sign-in, even if the renderer can mount immediately.
    bootGuard?.showLoading?.(appAwaitingReady ? "Initializing renderer…" : "Loading Kodex…");
    if ([...startupWasms.values()].some(asset => asset.loaded > 0)) showWasmProgress();
    tryCompleteAdmission();
}

function setGateMessage(gate, text, isError = false) {
    gate.message.setAttribute("role", isError ? "alert" : "status");
    gate.message.textContent = text;
}

function submitWith(gate, operation, pendingMessage = "") {
    if (gate.busy) return;
    gate.busy = true;
    gate.conditional?.abort();
    setGateMessage(gate, pendingMessage);
    const buttons = gate.card.querySelectorAll("button");
    buttons.forEach((button) => { button.disabled = true; });
    return (async () => {
        try {
            await operation();
        } catch (error) {
            if (gate === view) {
                setGateMessage(gate, error instanceof DisplayError ? error.message
                    : withDiagnostic("Could not sign in. Try again.", error).message, true);
            }
        } finally {
            gate.busy = false;
            buttons.forEach((button) => { button.disabled = false; });
            if (updateCheck?.paused || workspaceUpgradeRequired) {
                reconcileUpdate({ wake: true });
            }
        }
    })();
}

async function reviewDevice(gen, identity) {
    const gate = renderGate(null, "Checking device request…");
    const failure = () => "Could not confirm this device request. Check the code and try again.";
    const current = () => gen === authGeneration && view === gate;
    await submitWith(gate, async () => {
        const target = await post("device/pending", { user_code: deviceCode }, failure);
        if (!current()) return;
        const agent = target?.role === "EnvironmentAgent";
        if (!target || (!agent && target.role !== "FrontendClient") || (agent && !target.environmentId)) {
            throw new DisplayError("This request is no longer pending or cannot be approved here.");
        }
        const chooseOwner = agent && (identity.role === "owner" || identity.role === "admin");
        const form = gate.card.querySelector("#device-approval");
        gate.card.querySelector("#auth-title").textContent = "Authorize device";
        gate.card.querySelector("#device-target").textContent = [
            `Code: ${deviceCode}`,
            `Account: ${identity.userId}`,
            `Tenant: ${identity.tenantName}`,
            `Device: ${target.label}`, `Role: ${target.role}`,
            agent ? `Environment ID: ${target.environmentId}` : null,
            chooseOwner ? null : "Owner: User (private)",
        ].filter(Boolean).join("\n");
        form.querySelector("#device-owner").hidden = !chooseOwner;
        form.elements.namedItem("scope").value = "user";
        form.hidden = false;
        setGateMessage(gate, "");
        form.addEventListener("submit", (event) => {
            event.preventDefault();
            if (!current() || !event.submitter) return;
            const approved = event.submitter.value === "approve";
            const decision = { user_code: deviceCode, approved };
            if (approved && agent) {
                decision.scope = chooseOwner && form.elements.namedItem("scope").value === "tenant" ? "tenant" : "user";
            }
            void submitWith(gate, async () => {
                const latest = await session();
                if (!current()) return;
                if (!sameIdentity(identity, latest.identity)) return probe(false, "Account changed. Review the request again.");
                const decided = await post("device/decide", decision, failure);
                if (!current()) return;
                if (decided !== true) throw new DisplayError("This request is no longer pending.");
                history.replaceState(history.state, "", base.pathname);
                renderGate(null, approved ? "Device approved. Return to your client." : "Device denied.", {
                    retryLabel: "Open Kodex", retry: () => location.replace(base),
                });
            }, approved ? "Approving device…" : "Denying device…");
        });
    }, "Checking device request…");
}

async function showInvitation(gen, status) {
    const invalid = () => "This invitation is invalid, expired, or already used.";
    const leave = () => { invitationToken = null; return probe(true); };
    if (!invitationToken) {
        renderGate(null, invalid(), { isError: true, retry: leave, retryLabel: "Open Kodex" });
        return;
    }
    const preview = await post("invitations/lookup", { token: invitationToken }, invalid);
    if (gen !== authGeneration) return;
    if (!preview?.tenantId || !["owner", "admin", "member"].includes(preview.role)) throw new DisplayError(invalid());
    const details = `Tenant: ${preview.tenantId} · Role: ${preview.role}\nExpires: ${preview.expiresAt}`;
    if (status.authenticated) {
        renderGate(null, `${details}\nSign out of ${status.identity.userId} to create a new account.`, {
            retryLabel: "Sign out and continue",
            retry: async () => {
                await logout();
                return probe(true);
            },
        });
        return;
    }
    const gate = renderGate(null, details, { retry: leave, retryLabel: "Back to sign in" });
    gate.card.querySelector("#auth-title").textContent = "Join Kodex";
    const form = gate.card.querySelector("#invite-registration");
    form.hidden = false;
    form.addEventListener("submit", (event) => {
        event.preventDefault();
        if (view !== gate || gen !== authGeneration || !invitationToken) return;
        void submitWith(gate, async () => {
            // AcceptTenantInvitationRequest uses the model's property names, unlike PasswordLoginRequest.
            const { user_id: userId, display_name: displayName, password } = Object.fromEntries(new FormData(form));
            await post("invitations/accept", { token: invitationToken, userId, displayName, password },
                () => "Could not join. Check your invitation, user ID and password.", { readJson: false });
            invitationToken = null;
            form.reset();
            if (view !== gate || gen !== authGeneration) return;
            return probe(false, "Account created. Sign in to continue.");
        });
    });
}

async function confirmedLogin(result) {
    if (result?.authenticated !== true) throw new DisplayError("Sign-in response did not confirm authentication.");
    pendingQuestion = null;
    announceSessionChange();
    const gen = advanceAuthGeneration();
    pendingHandoff = null;
    cancelSpeculativeFonts();
    let status;
    try {
        status = await session(true);
    } catch (error) {
        if (gen !== authGeneration) return;
        if (error?.httpStatus === 426) return handleVersionOrReleaseConflict(error.message);
        if (error instanceof TemporarySessionError) requestUpdateCheck();
        throw error;
    }
    if (gen !== authGeneration) return;
    checkQuestionIdentity(status.authenticated ? status.identity : null);
    if (status.releaseMismatch || status.releaseState === "proof-failed") {
        handleVersionOrReleaseConflict(status.releaseDiagnostic, status.releaseMismatch || status.protocolMismatch);
        return;
    }
    if (!status.authenticated) {
        throw new DisplayError([
            "Sign-in could not be confirmed. Make sure cookies are enabled and try again.",
            status.diagnostic,
        ].filter(Boolean).join("\n"));
    }
    if (!sameIdentity(status.identity, sessionIdentity(result))) {
        pendingQuestion = null;
        return probe(false, "The signed-in account changed. Check your account before continuing.");
    }
    if (status.protocolMismatch) {
        handleVersionOrReleaseConflict(status.protocolDiagnostic);
        return;
    }
    issueHandoffAndAdmit(gen, status);
}

const passwordFailure = (status) => status === 401 ? "The user ID or password is incorrect."
    : status === 503 ? "Authentication service is busy. Try again shortly."
    : "Password sign-in failed.";
const passkeyFailure = () => "Passkey sign-in failed. Try again or use your password.";

async function getPasskey({ mediation, signal } = {}) {
    const options = await post("passkey/login/options", {}, passkeyFailure);
    if (signal?.aborted) return null;
    try {
        const publicKey = credentialOptions({ ...options, allowCredentials: [] }, false);
        const credential = await navigator.credentials.get({ publicKey, mediation, signal });
        return credential ? { challenge: options.challenge, credential: credentialJson(credential) } : null;
    } catch (error) {
        const secrets = new Set();
        secretValues(options, secrets);
        throw withDiagnostic(error?.name === "NotAllowedError" ? "Passkey sign-in was canceled or timed out."
            : passkeyFailure(), error, secrets);
    }
}

async function verifyPasskey(assertion) {
    await confirmedLogin(await post("passkey/login/verify", assertion, passkeyFailure));
}

async function conditionalPasskey(loginView) {
    const abort = new AbortController();
    loginView.conditional = abort;
    try {
        const available = await PublicKeyCredential.isConditionalMediationAvailable?.();
        if (!available || abort.signal.aborted) return;
        const assertion = await getPasskey({ mediation: "conditional", signal: abort.signal });
        if (assertion && !abort.signal.aborted && loginView === view) {
            await submitWith(loginView, () => verifyPasskey(assertion));
        }
    } catch (error) {
        // Show genuine failures without interrupting password sign-in or reporting our own cancellation.
        if (!abort.signal.aborted && loginView === view && !loginView.busy && !loginView.message.textContent) {
            setGateMessage(loginView, error instanceof DisplayError ? error.message : withDiagnostic(passkeyFailure(), error).message, true);
        }
    } finally {
        if (loginView.conditional === abort) loginView.conditional = null;
    }
}

function renderGate(status, message = "", {
    isError = false,
    retry = () => probe(true),
    retryLabel = "Check session again",
    continuePending = false,
    keepQuestion = false,
} = {}) {
    removeGate();
    revokeSessionUi({ keepQuestion });
    hideUpdateBanner();
    continueGatePending = continuePending;
    app.hidden = true;
    const card = template.content.firstElementChild.cloneNode(true);
    const find = (id) => card.querySelector(`#${id}`);
    const gate = view = { card, message: find("auth-message"), busy: false };
    if (!status || status.authenticated) find("auth-title").textContent = "Kodex";
    setGateMessage(gate, message, isError);
    find("device-note").hidden = !deviceCode || !status || status.authenticated;
    const retryButton = find("auth-retry");
    retryButton.hidden = !retry;
    retryButton.textContent = retryLabel;
    retryButton.addEventListener("click", () => {
        gate.cancelSessionRetry?.();
        return submitWith(gate, retry);
    });

    if (status && !status.authenticated) {
        const password = find("password-login");
        const passkey = find("passkey-login");
        password.hidden = false;
        passkey.hidden = status.passkey_available !== true || !supportedPasskeys();

        password.addEventListener("submit", (event) => {
            event.preventDefault();
            const body = Object.fromEntries(new FormData(password));
            void submitWith(gate, async () => confirmedLogin(await post("login/password", body, passwordFailure)));
        });
        passkey.addEventListener("click", () => submitWith(gate, async () => {
            const assertion = await getPasskey();
            if (!assertion) throw new DisplayError("No passkey was selected.");
            await verifyPasskey(assertion);
        }));
    }
    shell.append(card);
    shell.hidden = false;
    invalidateNavigationLock();
    projectRendererRecovery();
    bootGuard?.markGateVisible?.();
    if (!find("passkey-login").hidden) void conditionalPasskey(gate);
    return gate;
}

async function probe(useExistingSession, notice, isError = false, retryDelay = 1_000) {
    if (shellManifest.corrupted) {
        const diagnostic = "Kodex shell manifest is invalid. Reload to continue.";
        if (!bootGuard?.recoverOnce?.("corrupted-manifest", diagnostic)) {
            handleVersionOrReleaseConflict(diagnostic);
        }
        return;
    }
    const gen = advanceAuthGeneration();
    pendingHandoff = null;
    cancelSpeculativeFonts();
    if (view) view.reloadOnly = false;
    view?.cancelSessionRetry?.();
    view?.conditional?.abort();
    if (isProductionManifest && !hasDeviceParam && !deviceCode) {
        registerClientReleaseWithSw();
        if (!isRecoveryQueryPresent()) {
            void ensureSwRegistration();
        }
    }
    if (useExistingSession && invitationToken === null) startHotSpeculation(gen);
    try {
        const status = await session(true);
        if (gen !== authGeneration) return;
        checkQuestionIdentity(status.authenticated ? status.identity : null);
        if (status.releaseMismatch || status.releaseState === "proof-failed") {
            handleVersionOrReleaseConflict(status.releaseDiagnostic, status.releaseMismatch || status.protocolMismatch);
            return;
        }
        if (status.authenticated && status.protocolMismatch) {
            handleVersionOrReleaseConflict(status.protocolDiagnostic);
            return;
        }
        if (invitationToken !== null) {
            await showInvitation(gen, status);
        } else if (status.authenticated && useExistingSession) {
            issueHandoffAndAdmit(gen, status);
        } else if (status.authenticated) {
            cancelSpeculativeFonts();
            renderGate(status, notice || "A browser session is available.", {
                isError,
                retry: () => probe(true),
                retryLabel: "Continue to Kodex",
                continuePending: true,
                keepQuestion: true,
            });
        } else {
            cancelSpeculativeFonts();
            renderGate(status, [notice, status.diagnostic].filter(Boolean).join("\n"), { isError });
        }
    } catch (error) {
        if (gen !== authGeneration) return;
        cancelSpeculativeFonts();
        if (error?.httpStatus === 426) {
            handleVersionOrReleaseConflict([notice, error.message].filter(Boolean).join("\n"));
            return;
        }
        const gate = renderGate(null, [notice, error instanceof DisplayError ? error.message
            : withDiagnostic("Could not reach the Kodex backend.", error).message].filter(Boolean).join("\n"), {
            isError: true,
            retry: () => probe(useExistingSession, notice, isError),
            keepQuestion: error instanceof TemporarySessionError,
        });
        if (error instanceof TemporarySessionError) {
            requestUpdateCheck();
            const wake = () => {
                gate.cancelSessionRetry?.();
                if (view === gate && gen === authGeneration) {
                    void submitWith(gate, () =>
                        probe(useExistingSession, notice, isError, Math.min(retryDelay * 2, 15_000)));
                }
            };
            const timer = setTimeout(wake, retryDelay);
            globalThis.addEventListener?.("online", wake);
            gate.cancelSessionRetry = () => {
                clearTimeout(timer);
                globalThis.removeEventListener?.("online", wake);
            };
        }
    }
}

// The cookie is shared by tabs. Publish only an invalidation, never credentials or account data.
let authChannel;
try {
    authChannel = new BroadcastChannel(`kodex-auth:${encodedScopeKey}`);
    authChannel.onmessage = () => invalidateWorkspaceIdentity("Browser session changed in another tab.");
} catch {
    // Storage-restricted browsers still recheck the session when the document becomes visible.
}

function announceSessionChange() {
    authChannel?.postMessage("changed");
}

async function logout() {
    await post("logout", {}, () => "Sign-out request failed.", { readJson: false });
    announceSessionChange();
}

function invalidateWorkspaceIdentity(diagnostic) {
    pendingQuestion = null;
    if (signingOut || expiryCover) return;
    const notify = workspaceHooks?.onBfCacheSession;
    if (!notify && !activeIdentity && !pendingHandoff) return;
    advanceAuthGeneration();
    if (notify) {
        try { revokeActiveWorkspace(); } finally { notify(diagnostic, "identity-changed"); }
    } else {
        invalidateHandoff();
    }
}

function recheckActiveWorkspaceAfterBfCache(retryDelay = 1_000) {
    const hooks = workspaceHooks;
    if (!workspaceActive || !hooks || activeBfCacheRecheck) return activeBfCacheRecheck;
    cancelBfCacheRetry?.();
    cancelBfCacheRetry = null;
    const gen = advanceAuthGeneration({ retainWorkspace: true });
    const current = () => workspaceActive && workspaceHooks === hooks && gen === authGeneration;
    const retry = (delay) => {
        if (current()) void recheckActiveWorkspaceAfterBfCache(delay);
    };
    const manualRetry = () => retry(1_000);
    pendingHandoff = null;
    showBfCacheVeil("Checking Kodex session…", { isError: false, showRetry: false });
    const run = (async () => {
        try {
            const status = await session(true);
            if (!current()) return;
            const identityChanged = status.authenticated && !sameIdentity(status.identity, activeIdentity);
            const conflict = status.releaseMismatch || status.releaseState === "proof-failed" || status.protocolMismatch;
            if (!status.authenticated || identityChanged) {
                const notify = hooks.onBfCacheSession;
                try {
                    revokeActiveWorkspace();
                } finally {
                    notify?.(identityChanged ? "Account, role or backend changed." : status.diagnostic || "Session expired.",
                        identityChanged ? "identity-changed" : "unauthenticated");
                }
                return;
            }
            hideBfCacheVeil();
            if (!current()) return;
            if (!conflict) {
                hooks.onBfCacheResume?.("ok");
                reconcileUpdate({ wake: true });
                return;
            }
            if (!status.protocolMismatch) {
                showUpdateBanner(status.releaseDiagnostic ||
                    "A newer version of Kodex is available. Save or finish editing, then reload when ready.");
                reconcileUpdate({ conflict: status.releaseMismatch, wake: true });
                hooks.onBfCacheResume?.("release-mismatch");
                return;
            }
            revokePasskeyAndSlot();
            showUpdateBanner(status.protocolDiagnostic ||
                "Cloud backend protocol changed. Save or finish editing, then reload when ready.");
            reconcileUpdate({ conflict: true, wake: true });
            hooks.onBfCacheResume?.("protocol-mismatch");
        } catch (error) {
            if (!current()) return;
            const text = error instanceof DisplayError ? error.message
                : withDiagnostic("Could not reach the Kodex backend.", error).message;
            if (error instanceof TemporarySessionError) {
                // Keep the active workspace and unsaved drafts alive across transient outages.
                requestUpdateCheck();
                const wake = () => retry(Math.min(retryDelay * 2, 15_000));
                const timer = setTimeout(wake, retryDelay);
                globalThis.addEventListener?.("online", wake);
                cancelBfCacheRetry = () => {
                    clearTimeout(timer);
                    globalThis.removeEventListener?.("online", wake);
                };
                showBfCacheVeil(text, {
                    isError: true,
                    showRetry: true,
                    onRetry: manualRetry,
                });
                return;
            }
            pendingQuestion = null;
            if (error?.httpStatus === 426) {
                hideBfCacheVeil();
                if (!current()) return;
                revokePasskeyAndSlot();
                showUpdateBanner(text);
                reconcileUpdate({ conflict: true, wake: true });
                return;
            }
            showBfCacheVeil(text, {
                isError: true,
                showRetry: true,
                onRetry: manualRetry,
            });
        } finally {
            if (activeBfCacheRecheck === run) {
                activeBfCacheRecheck = null;
                if (pushAdmitted()) {
                    pushListener?.refresh();
                    deliverQuestionTarget();
                }
            }
        }
    })();
    activeBfCacheRecheck = run;
    return run;
}

function handlePageHide() {
    pageHidden = true;
    cancelUpdateCheck();
    pageActivationGeneration++;
    // Keep automatic reload suppressed for this target, but never reuse a pre-hide save check.
    if (deferredSaveFailure) deferredSaveFailure.confirmed = false;
    if (bannerSaveNotice?.confirmed) {
        bannerSaveNotice.confirmed = false;
    }
    if (bannerSaveNotice) showSaveNotice(bannerSaveNotice);
    invalidateNavigationLock();
    pendingHandoff = null;
    advanceAuthGeneration({ retainWorkspace: true });
    cancelSpeculativeFonts();
    view?.cancelSessionRetry?.();
    view?.conditional?.abort();
    cancelBfCacheRetry?.();
    cancelBfCacheRetry = null;
    activeBfCacheRecheck = null;
    if (workspaceActive && !expiryCover) {
        showBfCacheVeil("Checking Kodex session…", { isError: false, showRetry: false });
    }
}

function handlePageShow(event) {
    if (!event?.persisted) return;
    pageActivationGeneration++;
    invalidateWorkspaceSave();
    pageHidden = false;
    requestFrame();
    if (expiryCover) return;
    if (workspaceActive) {
        void recheckActiveWorkspaceAfterBfCache(1_000);
        return;
    }
    if (rendererFailure && !(shell && !shell.hidden)) {
        projectRendererRecovery();
        return;
    }
    if (handedOffToKotlin) {
        if (signInWaiter) {
            void probe(false);
        } else {
            kotlinResumeHook?.();
            reconcileUpdate({ wake: true });
        }
        return;
    }
    void probe(!continueGatePending);
}

globalThis.addEventListener?.("pagehide", handlePageHide);
globalThis.addEventListener?.("authRevocation", () => invalidateWorkspaceIdentity("Session revoked."));
globalThis.addEventListener?.("pageshow", handlePageShow);
globalThis.addEventListener?.("online", () => reconcileUpdate({ wake: true }));
document.addEventListener?.("visibilitychange", () => {
    if (document.visibilityState === "visible") {
        if (!pageHidden && workspaceActive && !signingOut && !expiryCover) void recheckActiveWorkspaceAfterBfCache();
        if (pushAdmitted()) pushListener?.refresh();
        requestFrame();
        reconcileUpdate({ wake: true });
    } else {
        captureHiddenFrame();
        cancelUpdateCheck(true);
        if (!navDispatched && activeReloadLock !== null && !isRecoveryCardAllowed()) {
            invalidateNavigationLock({ releaseCommittedInert: false });
        }
    }
});

// Sign-in resumes the loaded app after an intentional session check. Only a separately
// proven server update can automatically replace this document.
globalThis.kodexBrowserAuth = {
    registerQuestionWindowAction: (read) => {
        kotlinQuestionWindowAction = read;
        return () => { if (kotlinQuestionWindowAction === read) kotlinQuestionWindowAction = null; };
    },
    watchBrowserPush,
    inspectBrowserPush,
    subscribeBrowserPush,
    pushAdmitted,
    registerWorkspaceFrame,
    registerProtocol: (protocol) => {
        if (isProductionManifest || typeof protocol !== "string" || !protocol.trim()) return;
        developmentProtocol = protocol;
        if (updateCheck?.paused || workspaceUpgradeRequired) reconcileUpdate({ wake: true });
    },
    requestUpdateCheck: (conflict) => requestUpdateCheck(conflict === true),
    acceptWorkspaceUpgrade,
    reloadForUpdateNow: manualReloadBypassingStaleShell,
    fetchStartupAsset,
    fetchVerifiedAssetBytes,
    baseUrl: base.href.slice(0, -1),
    manifest: isProductionManifest ? Object.freeze({ release: docRelease, protocol: docProtocol, isProduction: true }) : null,
    shellCacheNames: isProductionManifest ? shellCacheNames : null,
    isControlledByShellSw: isControlledByOwnScope,
    resolveAssetUrl,
    resolveAssetMeta,
    loadMermaidEngine,
    diagnosticText,
    takeHandoffSession,
    invalidateHandoff,
    onFontLoadFailed,
    takeSpeculativeStartupFonts,
    takeSpeculativeStartupFontsState,
    submitStartupFontBuffer,
    repairAsset,
    workspaceSession,
    isAuthAdmitted: () => authAdmitted,
    isRendererUnrecoverable: () => Boolean(rendererFailure),
    rendererFailureState: () => rendererFailure,
    ensureRendererFailureListener,
    currentGeneration: () => authGeneration,
    isCurrentGeneration: (generation) => generation === authGeneration,
    markAppAwaitingReady: () => {
        appAwaitingReady = true;
        if (authAdmitted && ![...startupWasms.values()].some(asset => asset.loaded > 0)) {
            bootGuard?.showLoading?.("Initializing renderer…");
        }
    },
    registerAppMount,
    reportModuleFailure,
    onSignOutStarted: () => {
        pendingQuestion = null;
        signingOut = true;
        revokeWorkspaceFrame(true);
        cancelUpdateCheck(true);
        invalidateNavigationLock();
        hideUpdateBanner();
        revokePasskeyAndSlot();
    },
    onSessionRevoked: (interruptedBeforeMount = false) => {
        if (workspaceActive) revokeActiveWorkspace();
        else revokeSessionUi({ keepQuestion: interruptedBeforeMount });
    },
    captureWorkspaceExit,
    commitNonWorkspaceUi,
    setWorkspaceLifecycle: (active, hooks = null) => {
        const nextActive = Boolean(active);
        if (nextActive) commitNonWorkspaceUi();
        const wasActive = workspaceActive;
        if (wasActive && !nextActive) pendingQuestion = null;
        if (nextActive !== wasActive || hooks !== workspaceHooks) {
            if (bannerSaveNotice) hideUpdateBanner();
            const mountedTransition = !wasActive && nextActive;
            workspaceOwnerGeneration++;
            revokeWorkspaceFrame();
            frameOwner = nextActive && !rendererFailure && !moduleFailure;
            invalidateWorkspaceSave();
            if (mountedTransition && updateCheck && !updateCheck.paused && !updateCheck.expired &&
                (updateCheck.phase === "probing" || updateCheck.phase === "preparing")) {
                updateCheck.owner = workspaceOwnerGeneration;
            } else {
                cancelUpdateCheck(nextActive);
                invalidateNavigationLock();
            }
        }
        workspaceActive = nextActive;
        workspaceHooks = nextActive ? hooks : null;
        requestFrame();
        if (!workspaceActive) {
            workspaceUpgradeRequired = false;
            deferredSaveFailure = null;
            signingOut = false;
            if (!expiryCover) hideBfCacheVeil();
            if (rendererFailure) {
                recoverySaveState = "no-workspace";
            }
        }
        projectRendererRecovery();
        if (workspaceActive && (updateCheck?.paused || workspaceUpgradeRequired)) {
            reconcileUpdate({ wake: true });
        }
    },
    setKotlinResumeHook: (hook) => {
        kotlinResumeHook = typeof hook === "function" ? hook : null;
    },
    showUpdateNotice: (message) => {
        showUpdateBanner(message);
    },
    signOut: async () => {
        if (!browserAuthenticated && !workspaceActive) throw new DisplayError("Browser sign-out is unavailable.");
        signingOut = true;
        revokeWorkspaceFrame(true);
        cancelUpdateCheck(true);
        invalidateNavigationLock();
        hideUpdateBanner();
        try {
            const identity = activeIdentity;
            if (!sameIdentity(identity, (await session()).identity)) {
                throw new DisplayError("Browser session changed. The new account was not signed out.");
            }
            await logout();
        } finally {
            if (!workspaceActive) {
                signingOut = false;
            }
        }
    },
    signOutDiagnostic: async () => {
        try {
            await globalThis.kodexBrowserAuth.signOut();
            return null;
        } catch (error) {
            return error instanceof DisplayError ? error.message : errorDiagnostic(error);
        }
    },
    waitForSignIn: (reason) => {
        if (!signInWaiter) {
            cancelUpdateCheck();
            invalidateNavigationLock();
            hideUpdateBanner();
            let resolve;
            const promise = new Promise((continueApp) => { resolve = continueApp; });
            signInWaiter = { resolve, promise };
            workspaceActive = false;
            workspaceHooks = null;
            workspaceUpgradeRequired = false;
            deferredSaveFailure = null;
            signingOut = false;
            renderGate(null, "Checking Kodex session…", { retry: null, keepQuestion: true });
            if (expiryCover) releaseExpiryCover();
            else hideBfCacheVeil({ admit: false });
            void probe(false, reason || "", Boolean(reason));
        }
        return signInWaiter.promise;
    },
};

bootGuard?.showLoading?.("Checking Kodex session…");
void probe(true);
