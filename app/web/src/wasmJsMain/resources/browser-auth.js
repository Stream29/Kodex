// Resolve all public paths against this packaged asset, not against query parameters or <base>.
const base = new URL("./", import.meta.url);
let invitationToken = null;
let invitationRecoveryEntry = false;
if (location.pathname === new URL("invite", base).pathname) {
    invitationRecoveryEntry = new URLSearchParams(location.search).get("kodex-recover") === "1";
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

function readRawServiceWorkerController() {
    return navigator?.serviceWorker?.controller ?? null;
}

function isExpectedShellController(controller) {
    return Boolean(controller && typeof controller.scriptURL === "string" && controller.scriptURL === swScriptUrl);
}

function isControlledByOwnScope() {
    return isExpectedShellController(readRawServiceWorkerController());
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

const canonicalUuidPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const usernamePattern = /^[a-z0-9][a-z0-9._-]{0,63}$/;
const emailLocalPartPattern = /^[a-z0-9_+%-]+(?:\.[a-z0-9_+%-]+)*$/;
const emailDomainLabelPattern = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/;
// Exact character table from scripts/maintenance/v21-to-v22.sql:77-78 and LoginIdentity.kt.
const displayNameWhitespaceSet = new Set(
    "\u0009\u000A\u000B\u000C\u000D\u001C\u001D\u001E\u001F\u0020\u00A0\u1680" +
    "\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200A\u2028\u2029\u202F\u205F\u3000",
);
const controlCharPattern = /[\u0000-\u001F\u007F-\u009F]/;
const anonymousSubjectFields = [
    "token_label",
    "backend_instance_id",
    "user_id",
    "username",
    "email",
    "display_name",
    "tenant_id",
    "tenant_name",
    "role",
];
const allowedBusinessEffects = new Set(["not_applied", "accepted", "partial", "unknown"]);
const allowedEmailDeliveries = new Set(["Submitted", "DeliveryRejected", "DeliveryUnknown"]);
const emailCodePattern = /^[0-9]{8}$/;
const commandNoncePattern = /^(?:0|[1-9][0-9]{0,18})\.[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
const invitationWriteTimeoutMs = 30_000;
const protocolVersionPattern = /^[^\s\p{Cc}]{1,128}$/u;

function generateUuidV4() {
    if (typeof globalThis.crypto?.randomUUID === "function") {
        return globalThis.crypto.randomUUID().toLowerCase();
    }
    if (typeof globalThis.crypto?.getRandomValues === "function") {
        const bytes = new Uint8Array(16);
        globalThis.crypto.getRandomValues(bytes);
        bytes[6] = (bytes[6] & 0x0f) | 0x40;
        bytes[8] = (bytes[8] & 0x3f) | 0x80;
        const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
        return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
    }
    throw new DisplayError("Secure random generation is unavailable in this browser.", {
        effect: "not_applied",
        notSent: true,
    });
}

function createCommandNonce() {
    const timestamp = Math.max(0, Math.floor(Date.now()));
    const nonce = `${timestamp}.${generateUuidV4()}`;
    if (!commandNoncePattern.test(nonce)) {
        throw new DisplayError("Could not generate a valid command nonce.", {
            effect: "not_applied",
            notSent: true,
        });
    }
    return nonce;
}

function isCanonicalUuid(value) {
    return typeof value === "string" && canonicalUuidPattern.test(value);
}

function trimOuterAsciiSpaces(input) {
    let start = 0;
    let end = input.length;
    while (start < end && input.charCodeAt(start) === 0x20) start++;
    while (end > start && input.charCodeAt(end - 1) === 0x20) end--;
    return input.slice(start, end);
}

function parseLoginIdentity(input) {
    if (typeof input !== "string") return null;
    const trimmed = trimOuterAsciiSpaces(input);
    if (trimmed.length < 1 || trimmed.length > 254) return null;
    for (let i = 0; i < trimmed.length; i++) {
        const code = trimmed.charCodeAt(i);
        if (code < 0x21 || code > 0x7e) return null;
    }
    const value = trimmed.toLowerCase();
    const at = value.indexOf("@");
    if (at < 0) {
        if (!usernamePattern.test(value) || canonicalUuidPattern.test(value)) return null;
        return { kind: "username", value };
    }
    if (at < 1 || at > 64 || at !== value.lastIndexOf("@")) return null;
    if (!emailLocalPartPattern.test(value.slice(0, at))) return null;
    const labels = value.slice(at + 1).split(".");
    if (labels.length < 2 || !labels.every((label) => emailDomainLabelPattern.test(label))) return null;
    return { kind: "email", value };
}

function parseOptionalEmail(input) {
    if (input == null) return { ok: true, value: null };
    if (typeof input !== "string") return { ok: false, value: null };
    if (trimOuterAsciiSpaces(input).length === 0) return { ok: true, value: null };
    const parsed = parseLoginIdentity(input);
    return parsed?.kind === "email" ? { ok: true, value: parsed.value } : { ok: false, value: null };
}

function normalizeDisplayName(raw) {
    if (typeof raw !== "string") return null;
    let start = 0;
    let end = raw.length;
    while (start < end && displayNameWhitespaceSet.has(raw[start])) start++;
    while (end > start && displayNameWhitespaceSet.has(raw[end - 1])) end--;
    const trimmed = raw.slice(start, end);
    if (!trimmed || controlCharPattern.test(trimmed)) return null;
    return trimmed;
}

function isValidNewPassword(password) {
    if (typeof password !== "string" || password.length < 12 || password.length > 1024) return false;
    for (let i = 0; i < password.length; i++) {
        if (!displayNameWhitespaceSet.has(password[i])) return true;
    }
    return false;
}

function formatAccountLabel(identity) {
    return `${identity.displayName} (${identity.username})`;
}

function validInvitationPreview(preview) {
    return preview != null &&
        typeof preview === "object" &&
        !Array.isArray(preview) &&
        typeof preview.tenantName === "string" &&
        preview.tenantName.trim().length > 0 &&
        ["owner", "admin", "member"].includes(preview.role) &&
        typeof preview.expiresAt === "string" &&
        preview.expiresAt.trim().length > 0 &&
        Number.isFinite(Date.parse(preview.expiresAt)) &&
        typeof preview.emailVerificationEnabled === "boolean";
}

function validEmailCodeResult(result) {
    if (!result || typeof result !== "object" || Array.isArray(result)) return false;
    const r = result.cooldownRemainingMillis;
    if (result.status === "Rejected") {
        return result.delivery == null &&
            result.cooldownSeconds == null &&
            result.expiresAt == null &&
            r == null;
    }
    if (!allowedEmailDeliveries.has(result.status)) return false;
    if (result.delivery !== result.status) return false;
    if (!Number.isInteger(result.cooldownSeconds) || result.cooldownSeconds <= 0) return false;
    if (!Number.isInteger(r) || r < 0 || r > 0x7fffffff || r > result.cooldownSeconds * 1000) return false;
    if (typeof result.expiresAt !== "string" || result.expiresAt.trim().length === 0) return false;
    return Number.isFinite(Date.parse(result.expiresAt));
}

function sessionIdentity(result) {
    if (!result.authenticated) {
        if (anonymousSubjectFields.some((key) => result[key] != null)) {
            throw new DisplayError("Anonymous session response must not include account identity fields.");
        }
        return null;
    }
    const backendInstanceId = parseBackendInstanceId(result.backend_instance_id);
    const {
        user_id: userId,
        username,
        email,
        display_name: displayName,
        tenant_id: tenantId,
        tenant_name: tenantName,
        role,
    } = result;
    const parsedUsername = typeof username === "string" ? parseLoginIdentity(username) : null;
    const validUsername = parsedUsername?.kind === "username" && parsedUsername.value === username;
    let normalizedEmail = null;
    if (email !== undefined && email !== null) {
        const parsedEmail = typeof email === "string" ? parseLoginIdentity(email) : null;
        if (parsedEmail?.kind !== "email" || parsedEmail.value !== email) {
            throw new DisplayError("Invalid account identity in the session response.");
        }
        normalizedEmail = parsedEmail.value;
    }
    const validDisplayName = typeof displayName === "string" && normalizeDisplayName(displayName) === displayName;
    if (!backendInstanceId || !isCanonicalUuid(userId) || !validUsername || !validDisplayName ||
        !isCanonicalUuid(tenantId) || typeof tenantName !== "string" || !tenantName.trim() ||
        !["owner", "admin", "member"].includes(role)) {
        throw new DisplayError("Invalid account identity in the session response.");
    }
    return Object.freeze({
        backendInstanceId,
        userId,
        username,
        email: normalizedEmail,
        displayName,
        tenantId,
        tenantName,
        role,
    });
}

function sameSubject(a, b) {
    return a != null && b != null && a.backendInstanceId === b.backendInstanceId && a.userId === b.userId &&
        a.tenantId === b.tenantId;
}

function sameIdentity(a, b) {
    return sameSubject(a, b) && a.role === b.role;
}

function parseWorkspaceExit(value) {
    if (!value || typeof value !== "object") return null;
    const { backendInstanceId, userId, tenantId, role, kind } = value;
    if (!parseBackendInstanceId(backendInstanceId) || !isCanonicalUuid(userId) || !isCanonicalUuid(tenantId) ||
        !["owner", "admin", "member"].includes(role) ||
        !["role-changed", "role-changed-cleared", "expired"].includes(kind)) return null;
    return { backendInstanceId, userId, tenantId, role, kind };
}

function workspaceRoleNotice(identity) {
    const exit = signInWaiter?.workspaceExit;
    if (pageHidden || !sameSubject(exit, identity)) return null;
    if (exit.kind === "expired" && exit.role === identity.role) return null;
    const interruption = exit.kind === "expired"
        ? "Your current role differs from the role checked when you opened this workspace."
        : "A change to your role interrupted access to this workspace.";
    const recovery = exit.kind === "role-changed"
        ? "Kodex didn’t automatically clear your saved drafts or tabs this time. If they’re still in this browser, " +
            "you may be able to restore them with your current permissions. Unsaved edits may be lost."
        : "Kodex tried to clear your saved drafts and tabs from this browser when the workspace closed. " +
            "Neither deletion nor recovery is guaranteed.";
    return `${interruption}\n${recovery}`;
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
let developmentProtocolPromise = null;
let invitationResultUnconfirmed = false;
let workspaceUpgradeRequired = false;
let deferredSaveFailure = null;
let bannerSaveNotice = null;
let navFallbackTimer = null;
let navFrozeAppInert = false;
let navDispatched = false;
let pageHidden = false;
let signingOut = false;
let versionPollTimer = null;
let versionPollController = null;
let versionPollEpoch = 0;
let provenUpdateTarget = null;
const autoReloadKey = `kodex:web:auto-reload:${base.pathname}`;
const autoReloadAttemptTtlMs = 600_000;
const updateWindowMs = 120_000;
const updateExpiredCooldownMs = 30_000;
const versionPollMinMs = 45_000;
const versionPollMaxMs = 75_000;
const versionPollTimeoutMs = 5_000;
const maxVersionTextBytes = 256;
const canonicalSemverPattern = /^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$/;
const swSchemaPingTimeoutMs = 500;
const prepareUpdateTimeoutMs = 12_000;
const revalidateReleaseTimeoutMs = 1_500;
const manualRevalidateTimeoutMs = 1_000;
const navFallbackTimeoutMs = 4_500;
const defaultUpdateBannerMessage =
    "A Kodex update is available. Save your work, then reload when ready.";
const quiescedUpdateBannerMessage =
    "This Kodex version is no longer accepted by the server. Stop writing, copy any unsaved content elsewhere, then click Reload when ready.";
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
        errorCode = null,
        effect = null,
        invalidResponse = false,
        transportFailure = false,
        notSent = false,
    } = {}) {
        super(message);
        this.httpStatus = httpStatus;
        this.requestId = requestId;
        this.release = release;
        this.protocol = protocol;
        this.releaseMismatch = releaseMismatch;
        this.protocolMismatch = protocolMismatch;
        this.errorCode = errorCode;
        this.effect = effect;
        this.invalidResponse = invalidResponse;
        this.transportFailure = transportFailure;
        this.notSent = notSent;
    }
}
class TemporarySessionError extends DisplayError {}

const temporarySessionStatus = (status) => status === 502 || status === 503 || status === 504;
const temporaryFetchError = (error) => ["TypeError", "TimeoutError", "AbortError"].includes(error?.name);

const secretFields = /^(?:authorization|proxy[-_]?authorization|(?:set[-_])?cookie|kodex_session|(?:[a-z]+[-_])*(?:password|token|secret)|smtp[-_]?password|mac[-_]?key|(?:email|verification)[-_]?code|email(?:[-_]?address)?|(?:access|refresh|device|enrollment|client|id|bearer|api)token|(?:client|cookie)secret|api[-_]?key|(?:authorization|bootstrap|device|user)[-_]?code|(?:pkce[-_]?)?code[-_]?verifier|challenge|credential|rawId|clientDataJSON|attestationObject|authenticatorData|signature|userHandle)$/i;
const diagnosticFields = /^(?:error(?:_description)?|message|detail[s]?|cause|reason|code|type|status|route|path|request_?id|diagnostic_?id|line|column|position)$/i;

function secretValues(value, secrets, depth = 0) {
    if (!value || typeof value !== "object" || depth === 16) return;
    for (const [key, item] of Object.entries(value)) {
        if (secretFields.test(key) || (key.toLowerCase() === "code" && typeof item === "string" && emailCodePattern.test(item))) {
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
        .replace(/([?&#](?:code|state|session_state|token|(?:access|refresh|id)_token|client_secret|code_verifier|device_code|user_code|email[-_]?code|verification[-_]?code|email)=)[^&#\s"'<>]+/gi, "$1[redacted]")
        .replace(/(^|[^\w/-])("?(?:[\w-]+)"?|'[\w-]+')(\s*[:=]\s*)("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[^,;}\s&]+)/g,
            (match, before, label, assignment, rawValue) => {
                const name = label.replace(/["']/g, "");
                const unquoted = rawValue.replace(/^["']|["']$/g, "");
                return secretFields.test(name) || (name.toLowerCase() === "code" && emailCodePattern.test(unquoted))
                    ? `${before}${label}${assignment}[redacted]` : match;
            })
        .replace(/\b[A-Za-z0-9_+%-]+(?:\.[A-Za-z0-9_+%-]+)*@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+\b/g, "[redacted]");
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

function withDiagnostic(title, error, secrets, extraMeta) {
    const meta = error instanceof DisplayError ? {
        httpStatus: error.httpStatus,
        requestId: error.requestId,
        release: error.release,
        protocol: error.protocol,
        releaseMismatch: error.releaseMismatch,
        protocolMismatch: error.protocolMismatch,
        errorCode: error.errorCode,
        effect: error.effect,
        invalidResponse: error.invalidResponse,
        transportFailure: error.transportFailure,
        notSent: error.notSent,
        ...extraMeta,
    } : extraMeta;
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
            !/\b(?:authorization|bearer|cookie|kodex_session|password|token|secret|verifier|api[_-]?key|email[_-]?code|verification[_-]?code|mac[_-]?key|smtp)\b|\bkdx_|\bsk-/i.test(text)
            ? `\n${diagnosticText(text.slice(0, 512))}` : "";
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

function parseCanonicalSemver(value) {
    if (typeof value !== "string") return null;
    const match = canonicalSemverPattern.exec(value);
    if (!match) return null;
    return [match[1], match[2], match[3]];
}

function compareDecimalSegment(left, right) {
    if (left.length !== right.length) return left.length < right.length ? -1 : 1;
    if (left === right) return 0;
    return left < right ? -1 : 1;
}

function compareCanonicalSemver(left, right) {
    const a = parseCanonicalSemver(left);
    const b = parseCanonicalSemver(right);
    if (!a || !b) return null;
    for (let i = 0; i < 3; i++) {
        const cmp = compareDecimalSegment(a[i], b[i]);
        if (cmp !== 0) return cmp;
    }
    return 0;
}

function parseVersionText(raw) {
    if (typeof raw !== "string" || !raw.endsWith("\n") || raw.includes("\r")) return null;
    const version = raw.slice(0, -1);
    if (!version || version.includes("\n") || !protocolVersionPattern.test(version)) return null;
    return version;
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

async function validateFreshProductionManifest(manifest) {
    if (!manifest || typeof manifest !== "object" || Array.isArray(manifest)) return null;
    if (typeof manifest.release !== "string" || !hex64Pattern.test(manifest.release)) return null;
    const model = manifest.model;
    if (!model || typeof model !== "object" || Array.isArray(model)) return null;
    if (model.schema !== SHELL_SCHEMA_VERSION) return null;
    if (typeof model.rendererVersion !== "string" || !model.rendererVersion.trim()) return null;
    if (typeof model.protocol !== "string" || !protocolVersionPattern.test(model.protocol)) return null;
    if (typeof model.templateHash !== "string" || !hex64Pattern.test(model.templateHash)) return null;
    if (typeof model.workerHash !== "string" || !hex64Pattern.test(model.workerHash)) return null;
    if (!Array.isArray(model.assets) || model.assets.length === 0) return null;
    const seenPaths = new Set();
    for (const asset of model.assets) {
        if (!asset || typeof asset !== "object" || Array.isArray(asset)) return null;
        if (typeof asset.role !== "string" || !asset.role) return null;
        if (typeof asset.path !== "string" || !asset.path || seenPaths.has(asset.path)) return null;
        seenPaths.add(asset.path);
        if (typeof asset.url !== "string" || !asset.url) return null;
        try {
            const resolved = new URL(asset.url, base);
            if (resolved.origin !== base.origin || !resolved.href.startsWith(base.href)) return null;
        } catch {
            return null;
        }
        if (typeof asset.sha256 !== "string" || !hex64Pattern.test(asset.sha256)) return null;
        if (!Number.isSafeInteger(asset.bytes) || asset.bytes <= 0) return null;
        if (typeof asset.mime !== "string" || !asset.mime) return null;
        if (typeof asset.policy !== "string" || !asset.policy) return null;
    }
    if (typeof globalThis.crypto?.subtle?.digest !== "function") return null;
    const computedRelease = await sha256Hex(new TextEncoder().encode(encodeCanonicalModel(model)));
    if (computedRelease !== manifest.release) return null;
    return {
        release: manifest.release,
        protocol: model.protocol,
        model,
    };
}

async function proveProductionCandidate(targetProtocol, headerReleaseRaw, signal) {
    const manifestUrl = new URL("asset-manifest.json", base);
    try {
        const manifestResponse = await fetch(manifestUrl, {
            ...staticFetchOptions,
            method: "GET",
            cache: "no-store",
            referrerPolicy: "strict-origin",
            headers: { Accept: "application/json" },
            signal,
        });
        if (signal?.aborted || manifestResponse.status !== 200 || manifestResponse.redirected ||
            manifestResponse.type === "opaque" || manifestResponse.type === "opaqueredirect") {
            void manifestResponse.body?.cancel?.().catch(() => {});
            return {
                state: "proof-failed",
                protocol: targetProtocol,
                release: null,
                diagnostic: `${manifestUrl.pathname}: HTTP ${manifestResponse.status}; could not prove Kodex web release.`,
            };
        }
        const manifest = await readBoundedJson(manifestResponse, maxManifestResponseBytes, { label: "Manifest" });
        if (signal?.aborted) return null;
        const validated = await validateFreshProductionManifest(manifest);
        if (signal?.aborted) return null;
        if (!validated) {
            return {
                state: "proof-failed",
                protocol: targetProtocol,
                release: null,
                diagnostic: `${manifestUrl.pathname}: invalid or mismatched canonical web manifest digest.`,
            };
        }
        const release = validated.release;
        const manifestProtocol = validated.protocol;
        if (manifestProtocol !== targetProtocol) {
            return {
                state: "prompt-only",
                reason: "protocol-manifest-mismatch",
                protocol: targetProtocol,
                release,
                diagnostic: `Server protocol (${targetProtocol}) does not match web manifest protocol (${manifestProtocol}). Reload when ready.`,
            };
        }
        const headerValue = typeof headerReleaseRaw === "string" ? headerReleaseRaw.trim() : "";
        if (hex64Pattern.test(headerValue) && headerValue !== release) {
            return {
                state: "prompt-only",
                reason: "header-manifest-mismatch",
                protocol: targetProtocol,
                release,
                diagnostic: "Server web release header does not match asset-manifest.json. Reload when ready.",
            };
        }
        if (targetProtocol === docProtocol && release === docRelease) {
            return { state: "matched", protocol: targetProtocol, release };
        }
        if (targetProtocol === docProtocol && release !== docRelease) {
            return {
                state: "prompt-only",
                reason: "same-version-different-release",
                protocol: targetProtocol,
                release,
                diagnostic: defaultUpdateBannerMessage,
            };
        }
        if (targetProtocol !== docProtocol && release === docRelease) {
            return {
                state: "prompt-only",
                reason: "protocol-without-release-change",
                protocol: targetProtocol,
                release,
                diagnostic: `Server protocol (${targetProtocol}) changed while static web release is still ${docRelease.slice(0, 12)}. Reload when ready.`,
            };
        }
        const versionCmp = compareCanonicalSemver(targetProtocol, docProtocol);
        if (versionCmp === 1) {
            return { state: "upgrade", protocol: targetProtocol, release };
        }
        return {
            state: "prompt-only",
            reason: versionCmp === -1 ? "downgrade" : "non-canonical-semver",
            protocol: targetProtocol,
            release,
            diagnostic: defaultUpdateBannerMessage,
        };
    } catch (error) {
        if (signal?.aborted) return null;
        return {
            state: "proof-failed",
            protocol: targetProtocol,
            release: null,
            diagnostic: withDiagnostic("Could not verify Kodex release from asset-manifest.json.", error).message,
        };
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

function parseBusinessErrorMeta(result) {
    if (!result || typeof result !== "object" || Array.isArray(result)) {
        return { errorCode: null, effect: null };
    }
    const errorCode = typeof result.code === "string" && /^[A-Z][A-Z0-9_]{0,63}$/.test(result.code)
        ? result.code : null;
    const effect = typeof result.effect === "string" && allowedBusinessEffects.has(result.effect)
        ? result.effect : null;
    return { errorCode, effect };
}

async function readBoundedText(response, maxBytes, label) {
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
    } else if (typeof response.arrayBuffer === "function") {
        const buffer = await response.arrayBuffer();
        if (buffer.byteLength > maxBytes) throw new DisplayError(`${label} response exceeds ${maxBytes} bytes.`);
        text = decoder.decode(buffer);
    } else if (typeof response.text === "function") {
        const raw = await response.text();
        if (new TextEncoder().encode(raw).byteLength > maxBytes) {
            throw new DisplayError(`${label} response exceeds ${maxBytes} bytes.`);
        }
        text = raw;
    }
    return text;
}

async function loadDevelopmentProtocol() {
    if (developmentProtocol) return developmentProtocol;
    if (!developmentProtocolPromise) {
        const versionUrl = new URL("version.txt", base);
        developmentProtocolPromise = (async () => {
            let response;
            try {
                response = await fetch(versionUrl, {
                    ...staticFetchOptions,
                    method: "GET",
                    cache: "no-store",
                    referrerPolicy: "strict-origin",
                    headers: { Accept: "text/plain" },
                    signal: AbortSignal.timeout?.(10_000),
                });
            } catch (error) {
                throw withDiagnostic(
                    "Could not load the development protocol version (version.txt). Rebuild or reload Kodex and try again.",
                    error,
                );
            }
            const mime = response.headers?.get?.("Content-Type")?.split(";")[0]?.trim()?.toLowerCase() ?? "";
            if (response.status !== 200 || response.redirected || response.type === "opaque" ||
                response.type === "opaqueredirect" || response.url !== versionUrl.href ||
                (mime && mime !== "text/plain")) {
                void response.body?.cancel?.().catch(() => {});
                throw new DisplayError(
                    `${versionUrl.pathname}: HTTP ${response.status}; could not load the development protocol version (version.txt).`,
                );
            }
            const raw = await readBoundedText(response, 256, "Version");
            const version = raw.replace(/\r?\n$/, "");
            if (!protocolVersionPattern.test(version)) {
                throw new DisplayError(
                    `${versionUrl.pathname}: invalid development protocol version in version.txt.`,
                );
            }
            if (developmentProtocol && developmentProtocol !== version) {
                throw new DisplayError("Development protocol version mismatch between version.txt and app bundle.");
            }
            developmentProtocol = version;
            if (updateCheck?.paused || workspaceUpgradeRequired) reconcileUpdate({ wake: true });
            return version;
        })().finally(() => {
            developmentProtocolPromise = null;
        });
    }
    return developmentProtocolPromise;
}

async function resolveProtocol(signal) {
    if (shellManifest.corrupted) {
        throw new DisplayError("Kodex shell manifest is invalid. Reload to continue.");
    }
    if (docProtocol) return docProtocol;
    if (assetMode === "development" && !isProductionManifest) {
        signal?.throwIfAborted?.();
        const version = await loadDevelopmentProtocol();
        signal?.throwIfAborted?.();
        return version;
    }
    throw new DisplayError("Kodex shell protocol metadata is missing. Reload to continue.");
}

async function authRequest(path, body, failureMessage, {
    method = "GET",
    readJson = true,
    sessionProbe = false,
    workspace = false,
    signal,
    timeoutMs = sessionProbe ? 15_000 : 10_000,
    commandNonce = null,
} = {}) {
    const url = new URL(`api/v1/auth/${path}`, base);
    const hasJsonBody = body !== undefined && body !== null;
    const secrets = new Set();
    secretValues(body, secrets);
    const timeout = AbortSignal.timeout?.(timeoutMs);
    const requestSignal = signal && timeout && AbortSignal.any ? AbortSignal.any([signal, timeout]) : signal ?? timeout;
    const headers = { "Accept": "application/json" };
    if (hasJsonBody) headers["Content-Type"] = "application/json";
    let protocol;
    try {
        protocol = await resolveProtocol(requestSignal);
    } catch (error) {
        if (error instanceof DisplayError) {
            throw new DisplayError(error.message, {
                httpStatus: error.httpStatus,
                requestId: error.requestId,
                release: error.release,
                protocol: error.protocol,
                releaseMismatch: error.releaseMismatch,
                protocolMismatch: error.protocolMismatch,
                errorCode: error.errorCode,
                effect: error.effect ?? "not_applied",
                invalidResponse: error.invalidResponse,
                transportFailure: error.transportFailure,
                notSent: true,
            });
        }
        throw withDiagnostic(`${failureMessage()}\nCould not load protocol version.`, error, secrets, {
            effect: "not_applied",
            notSent: true,
        });
    }
    headers["X-Kodex-Protocol"] = protocol;
    if (commandNonce !== null) {
        if (typeof commandNonce !== "string" || !commandNoncePattern.test(commandNonce)) {
            throw new DisplayError("Invalid command nonce.", { effect: "not_applied", notSent: true });
        }
        // Keep the caller's single nonce untouched so any transparent keep-alive replay carries the same header.
        headers["X-Kodex-Command-Nonce"] = commandNonce;
    }
    if (requestSignal?.aborted) {
        throw new DisplayError("Request was canceled before sending.", { effect: "not_applied", notSent: true });
    }
    let response;
    try {
        response = await fetch(url, {
            method,
            mode: "same-origin",
            credentials: "same-origin",
            cache: "no-store",
            redirect: "error",
            // Send the same-origin POST Origin header, without disclosing the page path or device code.
            referrerPolicy: "strict-origin",
            headers,
            body: hasJsonBody ? JSON.stringify(body) : undefined,
            signal: requestSignal,
        });
    } catch (error) {
        const diagnostic = withDiagnostic(
            `${failureMessage()}\n${url.pathname}: request failed`,
            error,
            secrets,
            { transportFailure: true },
        );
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
    const describe = (resultText, errorCode = null) => {
        const title = response.status === 429 && errorCode !== "BUSY"
            ? "Too many attempts. Try again later."
            : failureMessage(response.status, errorCode);
        const context = diagnosticText(`${url.pathname}: HTTP ${response.status}${requestId ? `; requestId: ${requestId}` : ""}`, secrets);
        return [title, context, resultText].filter(Boolean).join("\n");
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
        throw new DisplayError(diagnostic, {
            ...errorMeta,
            protocolMismatch: response.status === 426,
            invalidResponse: response.ok,
        });
    }
    secretValues(result, secrets);
    const { errorCode, effect } = response.ok ? { errorCode: null, effect: null } : parseBusinessErrorMeta(result);
    const fullErrorMeta = { ...errorMeta, errorCode, effect };
    const detail = result == null ? "" : typeof result === "object" && !Array.isArray(result)
        ? responseDiagnostic(result, secrets) : "Expected a JSON object in the auth response.";
    if (sessionProbe) {
        if (response.status === 401) {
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
                diagnostic: describe(detail),
            };
        }
        if (response.ok && typeof result?.authenticated === "boolean") {
            if (workspace && result.authenticated &&
                (typeof result.business_protocol !== "string" || !result.business_protocol.trim())) {
                throw new DisplayError(
                    describe("Invalid session response: 'business_protocol' must be a non-empty string."),
                    { ...errorMeta, invalidResponse: true },
                );
            }
            if (workspace && result.authenticated && result.token_label != null && typeof result.token_label !== "string") {
                throw new DisplayError(
                    describe("Invalid session response: 'token_label' must be a string or null."),
                    { ...errorMeta, invalidResponse: true },
                );
            }
            if (workspace && result.authenticated && result.backend_instance_id != null &&
                typeof result.backend_instance_id !== "string") {
                throw new DisplayError(
                    describe("Invalid session response: 'backend_instance_id' must be a string or null."),
                    { ...errorMeta, invalidResponse: true },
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
            throw new DisplayError(
                describe("Invalid session response: 'authenticated' must be a boolean."),
                { ...errorMeta, invalidResponse: true },
            );
        }
    } else if (response.ok) {
        if (path === "invitations/email-code") {
            if (!validEmailCodeResult(result)) {
                throw new DisplayError(
                    describe("Invalid verification code response."),
                    { ...errorMeta, invalidResponse: true },
                );
            }
            return result;
        }
        if (path === "invitations/accept") {
            if (!result || typeof result !== "object" || Array.isArray(result) ||
                (result.status !== "Accepted" && result.status !== "Rejected")) {
                throw new DisplayError(
                    describe("Invalid invitation acceptance response: 'status' must be 'Accepted' or 'Rejected'."),
                    { ...errorMeta, invalidResponse: true },
                );
            }
            if (result.status === "Rejected") {
                if (result.session !== null && result.session !== undefined) {
                    throw new DisplayError(
                        describe("Invalid invitation acceptance response: rejected status must not include a session."),
                        { ...errorMeta, invalidResponse: true },
                    );
                }
                return result;
            }
            if (!result.session || typeof result.session !== "object" || Array.isArray(result.session) ||
                result.session.authenticated !== true) {
                throw new DisplayError(
                    describe(["Invitation acceptance did not confirm authentication.", detail].filter(Boolean).join("\n")),
                    { ...errorMeta, invalidResponse: true },
                );
            }
            try {
                sessionIdentity(result.session);
            } catch (error) {
                throw new DisplayError(
                    describe(error instanceof DisplayError ? error.message : errorDiagnostic(error, secrets)),
                    { ...errorMeta, invalidResponse: true },
                );
            }
            return result;
        }
        if (path === "login/password" || path === "passkey/login/verify") {
            if (result?.authenticated !== true) {
                throw new DisplayError(
                    describe(["Sign-in response did not confirm authentication.", detail].filter(Boolean).join("\n")),
                    { ...errorMeta, invalidResponse: true },
                );
            }
            try {
                sessionIdentity(result);
            } catch (error) {
                throw new DisplayError(
                    describe(error instanceof DisplayError ? error.message : errorDiagnostic(error, secrets)),
                    { ...errorMeta, invalidResponse: true },
                );
            }
        }
        return result;
    }
    if (sessionProbe && temporarySessionStatus(response.status)) {
        throw new TemporarySessionError(describe(detail, errorCode), fullErrorMeta);
    }
    throw new DisplayError(describe(detail, errorCode), { ...fullErrorMeta, protocolMismatch: response.status === 426 });
}

function session(workspace = true) {
    return authRequest("session", undefined, () => "Could not check the Kodex session.", { method: "GET", sessionProbe: true, workspace });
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
    provenUpdateTarget = null;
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
            ...(status.identity ?? {
                backendInstanceId: null,
                userId: null,
                username: null,
                email: null,
                displayName: null,
                tenantId: null,
                tenantName: null,
                role: null,
            }),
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
    return authRequest(path, body, failureMessage, { ...options, method: "POST" });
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
        return showUpdateBanner(activeUpdateBannerMessage(defaultUpdateBannerMessage), { preserveExisting: true });
    }
    const message = saveNotice.confirmed
        ? (workspaceUpgradeRequired
            ? "Save check complete. This Kodex version is no longer accepted by the server; click Reload when ready."
            : "Save check complete. Reload when ready.")
        : (workspaceUpgradeRequired
            ? "This Kodex version is no longer accepted by the server. Drafts may not be saved; retry saving or copy unsaved content before reloading."
            : draftRiskUpdateBannerMessage);
    showUpdateBanner(message, { saveNotice });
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

function prepareUpdateCommittedForTarget(reply, target) {
    if (!reply || typeof reply !== "object" || reply.type !== "prepare-update-result") {
        return false;
    }
    if (reply.committed !== true || reply.pointerSafe !== true) return false;
    if (typeof target?.release !== "string" || !hex64Pattern.test(target.release)) return false;
    if (reply.serverRelease !== target.release) return false;
    if (reply.protocol !== undefined && reply.protocol !== target.protocol) return false;
    return true;
}

function revalidatedForAutoReload(reply, targetRelease) {
    if (!reply || typeof reply !== "object" || reply.type !== "revalidate-release-result") {
        return false;
    }
    if (reply.pointerSafe === false) return false;
    const validTarget = typeof targetRelease === "string" && hex64Pattern.test(targetRelease);
    const hasServerRelease = reply.serverRelease !== undefined && reply.serverRelease !== null;
    if (hasServerRelease && (!validTarget || typeof reply.serverRelease !== "string" || reply.serverRelease !== targetRelease)) {
        return false;
    }
    const hasCurrent = reply.currentRelease !== undefined && reply.currentRelease !== null;
    if (reply.revoked === true) {
        if (hasCurrent) return false;
        if (reply.reason !== undefined && reply.reason !== "revoked") return false;
        return true;
    }
    if (reply.revoked !== false) return false;
    if (reply.reason === "no-cache" || reply.reason === "no-current") {
        return !hasCurrent;
    }
    if (validTarget &&
        typeof reply.currentRelease === "string" &&
        reply.currentRelease === targetRelease &&
        (reply.reason === undefined || reply.reason === "already-current")) {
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
    cancelVersionPoll();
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
                scheduleVersionPoll();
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

function sameIdentityOrBothNull(a, b) {
    return (a == null && b == null) || sameIdentity(a, b);
}

function probeAllowed() {
    return !hasDeviceParam && !deviceCode && !recoveryBootPending() && !shellManifest.corrupted && !moduleFailure &&
        !expiryCover && !rendererFailure && !pageHidden && !signingOut && !registering &&
        !invitationResultUnconfirmed &&
        document.visibilityState === "visible" && navigator?.onLine !== false && (!veil || veil.hidden);
}

function updateAllowed() {
    return !hasDeviceParam && !deviceCode && !recoveryBootPending() && !shellManifest.corrupted && !moduleFailure &&
        !expiryCover && !rendererFailure && !pageHidden && !signingOut && !registering && !view?.busy && !view?.sendController &&
        !invitationResultUnconfirmed && !gateHasUnsavedInput() &&
        document.visibilityState === "visible" && navigator?.onLine !== false && (!veil || veil.hidden);
}

function queryWorkspaceSafety(options = {}) {
    if (!workspaceActive) {
        return { safe: true, reasons: [], saveFailure: false, retrySaveRequired: false };
    }
    const query = workspaceHooks?.queryAutoReloadSafety;
    if (typeof query !== "function") {
        return { safe: false, reasons: ["safety-query-missing"], saveFailure: false, retrySaveRequired: false };
    }
    try {
        const result = query(options);
        if (!result || typeof result !== "object" || result.safe !== true) {
            const saveFailure = result?.saveFailure === true;
            const retrySaveRequired = result?.retrySaveRequired === true;
            return {
                safe: false,
                reasons: Array.isArray(result?.reasons) ? result.reasons : ["workspace-unsafe"],
                saveFailure,
                retrySaveRequired: retrySaveRequired || saveFailure,
            };
        }
        return { safe: true, reasons: [], saveFailure: false, retrySaveRequired: false };
    } catch {
        return { safe: false, reasons: ["safety-query-threw"], saveFailure: false, retrySaveRequired: false };
    }
}

function noteDeferredSaveFailureIfNeeded(target, safety = null) {
    if (!workspaceActive || !target) return false;
    const autoEligible = target.state === "upgrade" ||
        (!isProductionManifest && target.state === "mismatch") ||
        target.autoEligible === true;
    if (!autoEligible) return false;
    const checked = safety ?? queryWorkspaceSafety();
    if (checked.saveFailure !== true && checked.retrySaveRequired !== true) return false;
    const targetKey = updateTargetKey(target);
    if (targetKey === null) return false;
    if (deferredSaveFailure?.targetKey !== targetKey ||
        deferredSaveFailure?.owner !== workspaceOwnerGeneration) {
        deferredSaveFailure = { targetKey, owner: workspaceOwnerGeneration, confirmed: false };
    } else {
        deferredSaveFailure.confirmed = false;
    }
    return true;
}

function autoNavigateAllowed(options = {}) {
    if (!updateAllowed()) return false;
    if (workspaceActive && !queryWorkspaceSafety(options).safe) return false;
    return true;
}

function currentProvenTarget() {
    if (!provenUpdateTarget) return null;
    if (provenUpdateTarget.documentId !== documentId || provenUpdateTarget.owner !== workspaceOwnerGeneration) {
        provenUpdateTarget = null;
        return null;
    }
    return provenUpdateTarget;
}

function versionPollAllowed() {
    return isProductionManifest &&
        Boolean(docProtocol) &&
        !shellManifest.corrupted &&
        !hasDeviceParam &&
        !deviceCode &&
        !recoveryBootPending() &&
        !moduleFailure &&
        !rendererFailure &&
        !expiryCover &&
        !signingOut &&
        !pageHidden &&
        document.visibilityState === "visible" &&
        navigator?.onLine !== false &&
        (!veil || veil.hidden) &&
        activeReloadLock === null;
}

function cancelVersionPoll() {
    versionPollEpoch++;
    clearTimeout(versionPollTimer);
    versionPollTimer = null;
    versionPollController?.abort();
    versionPollController = null;
}

function nextVersionPollDelayMs() {
    const span = versionPollMaxMs - versionPollMinMs;
    return versionPollMinMs + Math.floor(Math.random() * (span + 1));
}

function isUpdateCheckActiveOrInCooldown(now = Date.now()) {
    if (!updateCheck) return false;
    if (!updateCheck.paused && !updateCheck.expired) return true;
    return Boolean(
        updateCheck.expired &&
        typeof updateCheck.expiredAt === "number" &&
        (now - updateCheck.expiredAt) < updateExpiredCooldownMs,
    );
}

async function fetchVersionText(signal) {
    const url = new URL("version.txt", base);
    const response = await fetch(url, {
        ...staticFetchOptions,
        method: "GET",
        cache: "no-store",
        referrerPolicy: "strict-origin",
        headers: { Accept: "text/plain" },
        signal,
    });
    if (signal?.aborted || response.status !== 200 || response.redirected ||
        response.type === "opaque" || response.type === "opaqueredirect") {
        void response.body?.cancel?.().catch(() => {});
        return null;
    }
    const text = await readBoundedText(response, maxVersionTextBytes, "Version");
    return parseVersionText(text);
}

function scheduleVersionPoll() {
    if (!versionPollAllowed()) {
        cancelVersionPoll();
        return;
    }
    if (versionPollTimer !== null || versionPollController !== null) return;
    const epoch = versionPollEpoch;
    versionPollTimer = setTimeout(() => {
        versionPollTimer = null;
        if (epoch !== versionPollEpoch) return;
        void runVersionPollTick({ fromResume: false });
    }, nextVersionPollDelayMs());
}

function triggerVersionPollRecheck() {
    if (!versionPollAllowed()) {
        cancelVersionPoll();
        return;
    }
    cancelVersionPoll();
    void runVersionPollTick({ fromResume: true });
}

async function runVersionPollTick({ fromResume = false } = {}) {
    if (!versionPollAllowed()) {
        cancelVersionPoll();
        return;
    }
    const epoch = versionPollEpoch;
    if (isUpdateCheckActiveOrInCooldown()) {
        scheduleVersionPoll();
        return;
    }
    const controller = versionPollController = new AbortController();
    const timeout = setTimeout(() => controller.abort(), versionPollTimeoutMs);
    let polledVersion = null;
    try {
        polledVersion = await fetchVersionText(controller.signal);
    } catch {
        // Outage, timeout, or invalid version.txt is ignored until next scheduled tick.
    } finally {
        clearTimeout(timeout);
        if (versionPollController === controller) versionPollController = null;
    }
    if (epoch !== versionPollEpoch || !versionPollAllowed()) return;
    if (!isUpdateCheckActiveOrInCooldown() && polledVersion !== null) {
        const ownedProven = currentProvenTarget();
        if (polledVersion === docProtocol) {
            if (ownedProven && !workspaceUpgradeRequired) {
                provenUpdateTarget = null;
            }
        } else if (ownedProven && ownedProven.protocol === polledVersion) {
            const provenKey = updateTargetKey(ownedProven);
            const safety = workspaceActive
                ? queryWorkspaceSafety()
                : { safe: true, reasons: [], saveFailure: false, retrySaveRequired: false };
            const notedNewSaveFailure = noteDeferredSaveFailureIfNeeded(ownedProven, safety);
            const saveDeferredForTarget = notedNewSaveFailure || (provenKey !== null &&
                deferredSaveFailure?.targetKey === provenKey &&
                deferredSaveFailure?.owner === workspaceOwnerGeneration);
            if (saveDeferredForTarget) {
                if (deferredSaveFailure?.owner === workspaceOwnerGeneration &&
                    deferredSaveFailure?.confirmed === false &&
                    (notedNewSaveFailure ||
                        bannerSaveNotice !== deferredSaveFailure ||
                        updateBanner?.hidden !== false ||
                        updateBannerRetrySave?.hidden !== false)) {
                    showSaveNotice(deferredSaveFailure);
                }
            } else if (ownedProven.autoEligible && updateAllowed() && safety.safe) {
                provenUpdateTarget = null;
                reconcileUpdate({ conflict: false, wake: fromResume, fromVersionTick: true });
            }
            // Same V while busy, save-deferred, or non-auto-eligible: do not penetrate /readyz (PG/Redis).
        } else if (ownedProven) {
            const higherThanProven = compareCanonicalSemver(polledVersion, ownedProven.protocol) === 1;
            if (higherThanProven || autoNavigateAllowed()) {
                provenUpdateTarget = null;
                reconcileUpdate({ conflict: false, wake: fromResume, fromVersionTick: true });
            }
        } else {
            reconcileUpdate({ conflict: false, wake: fromResume, fromVersionTick: true });
        }
    }
    if (epoch === versionPollEpoch && versionPollAllowed()) {
        scheduleVersionPoll();
    }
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

function activeUpdateBannerMessage(fallback = defaultUpdateBannerMessage) {
    return workspaceUpgradeRequired ? quiescedUpdateBannerMessage : fallback;
}

function projectMandatoryUpdateBanner() {
    if (!workspaceUpgradeRequired) return;
    const safety = workspaceActive
        ? queryWorkspaceSafety()
        : { safe: true, reasons: [], saveFailure: false, retrySaveRequired: false };
    const saveFailedNow = safety.saveFailure === true || safety.retrySaveRequired === true;
    if (deferredSaveFailure !== null && deferredSaveFailure.owner === workspaceOwnerGeneration) {
        if (saveFailedNow) deferredSaveFailure.confirmed = false;
        showSaveNotice(deferredSaveFailure);
        return;
    }
    if (workspaceActive && saveFailedNow) {
        const notice = bannerSaveNotice?.owner === workspaceOwnerGeneration && !bannerSaveNotice.confirmed
            ? bannerSaveNotice
            : { targetKey: null, owner: workspaceOwnerGeneration, confirmed: false };
        showSaveNotice(notice);
        return;
    }
    showUpdateBanner(quiescedUpdateBannerMessage);
}

function acceptWorkspaceUpgrade() {
    if (!workspaceActive || expiryCover) return false;
    pendingQuestion = null;
    const newlyRequired = !workspaceUpgradeRequired;
    workspaceUpgradeRequired = true;
    projectMandatoryUpdateBanner();
    try {
        reconcileUpdate({ conflict: true, wake: newlyRequired });
    } catch {
        projectMandatoryUpdateBanner();
    }
    return true;
}

// Foreground, online, and first-conflict signals can wake a sleeping check. Repeated
// transport errors, repeated conflicts, or ordinary version ticks cannot reset backoff.
function reconcileUpdate({ conflict = false, wake = false, fromVersionTick = false } = {}) {
    const effectiveConflict = conflict || workspaceUpgradeRequired;
    const previous = updateCheck;

    // Bucket 1: High-priority terminal / overlay / sign-out states.
    if (rendererFailure || signingOut || expiryCover || (veil && !veil.hidden)) {
        cancelVersionPoll();
        hideUpdateBanner();
        if (effectiveConflict) {
            if (previous) previous.conflict ||= effectiveConflict;
            else if (workspaceUpgradeRequired) updateCheck = { conflict: true, paused: true };
        }
        return;
    }

    // Bucket 2: Transient states with deterministic wake sources.
    if (pageHidden || document.visibilityState !== "visible" || navigator?.onLine === false ||
        registering || recoveryBootPending() || activeReloadLock !== null) {
        if (previous) {
            previous.conflict ||= effectiveConflict;
        } else if (workspaceUpgradeRequired || (!pageHidden && !hasDeviceParam && !deviceCode)) {
            updateCheck = { conflict: effectiveConflict, paused: true };
        }
        return;
    }

    // Ordinary version.txt ticks share single-flight updateCheck and never preempt active checks
    // or reset the 5s timeout, 1-2-4-8-15s backoff, 120s window, or 30s cooldown.
    if (fromVersionTick && isUpdateCheckActiveOrInCooldown()) {
        return;
    }

    // Bucket 3: Executable or no-auto-recovery-source states.
    const stronger = effectiveConflict && !previous?.conflict;
    if (previous) previous.conflict ||= effectiveConflict;

    const protocolAvailable = Boolean(docProtocol ?? developmentProtocol);
    if (!probeAllowed() || !protocolAvailable) {
        if (!hasDeviceParam && !deviceCode && !previous && (effectiveConflict || view?.busy || gateHasUnsavedInput())) {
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

    if (workspaceUpgradeRequired) {
        projectMandatoryUpdateBanner();
    }

    if (!previous || previous.paused || previous.expired) {
        updateCheck = {
            conflict: previous?.conflict || effectiveConflict,
            deadline: now + updateWindowMs,
            delay: 1_000,
            lock: null,
            phase: "probing",
            recheckOnSettle: false,
            recheckOnContextChange: false,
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

function currentProbeUpdate(task) {
    return updateCheck === task && activeReloadLock === task.lock && probeAllowed() &&
        task.activation === pageActivationGeneration && task.owner === workspaceOwnerGeneration &&
        sameIdentityOrBothNull(activeIdentity, task.identity);
}

function currentUpdate(task) {
    return currentProbeUpdate(task) && autoNavigateAllowed();
}

function recordProvenTargetAndNotify(result, { safety = null } = {}) {
    const autoEligible = result.state === "upgrade" || (!isProductionManifest && result.state === "mismatch");
    provenUpdateTarget = Object.freeze({
        protocol: result.protocol,
        release: result.release ?? null,
        owner: workspaceOwnerGeneration,
        documentId,
        autoEligible,
        diagnostic: result.diagnostic ?? null,
    });
    if (autoEligible) {
        noteDeferredSaveFailureIfNeeded(result, safety);
    }
    const targetKey = updateTargetKey(result);
    if (autoEligible && targetKey !== null &&
        deferredSaveFailure?.targetKey === targetKey &&
        deferredSaveFailure?.owner === workspaceOwnerGeneration) {
        showSaveNotice(deferredSaveFailure);
    } else {
        showUpdateBanner(activeUpdateBannerMessage(result.diagnostic || defaultUpdateBannerMessage));
    }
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
        scheduleVersionPoll();
        return;
    }
    task.phase = "probing";
    task.activation = pageActivationGeneration;
    task.owner = workspaceOwnerGeneration;
    task.identity = activeIdentity;
    if (!currentProbeUpdate(task)) {
        cancelUpdateCheck(true);
        scheduleVersionPoll();
        return;
    }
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
    if (!currentProbeUpdate(task)) {
        cancelUpdateCheck(true);
        scheduleVersionPoll();
        return;
    }
    if (!controller.signal.aborted && (result?.state === "upgrade" || (!isProductionManifest && result?.state === "mismatch"))) {
        const safety = workspaceActive
            ? queryWorkspaceSafety()
            : { safe: true, reasons: [], saveFailure: false, retrySaveRequired: false };
        if (!updateAllowed() || !safety.safe) {
            recordProvenTargetAndNotify(result, { safety });
            cancelUpdateCheck(false);
            scheduleVersionPoll();
            return;
        }
        task.conflict = true;
        try {
            await reloadForUpdate(task, result);
        } finally {
            const shouldRecheck = task === updateCheck && task.recheckOnContextChange === true;
            const keepConflict = task.conflict;
            if (task === updateCheck) cancelUpdateCheck(Boolean(task.keepIntent));
            if (shouldRecheck) reconcileUpdate({ conflict: keepConflict, wake: true });
            scheduleVersionPoll();
        }
        return;
    }
    if (!controller.signal.aborted && result?.state === "prompt-only") {
        recordProvenTargetAndNotify(result);
        cancelUpdateCheck(false);
        scheduleVersionPoll();
        return;
    }
    if (!controller.signal.aborted && result?.state === "matched") {
        if (currentProvenTarget() && !workspaceUpgradeRequired) provenUpdateTarget = null;
        if (!task.conflict) {
            cancelUpdateCheck();
            scheduleVersionPoll();
            return;
        }
    }
    if (result?.state === "proof-failed") {
        showUpdateBanner(activeUpdateBannerMessage(result.diagnostic));
    }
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
        scheduleVersionPoll();
        return;
    }
    task.timer = setTimeout(() => void runUpdateCheck(task), Math.min(task.delay, remainingAfter));
    task.delay = Math.min(15_000, task.delay * 2);
}

async function probeReadyUpdate(task, signal, { allowWhilePreparing = false } = {}) {
    const stillValid = () => (allowWhilePreparing ? updateCheck === task && probeAllowed() : currentProbeUpdate(task));
    const response = await fetch(new URL("readyz", base), {
        ...staticFetchOptions, cache: "no-store", referrerPolicy: "strict-origin",
        headers: { Accept: "application/json" }, signal,
    });
    if (signal?.aborted || !stillValid() || response.status !== 200 || response.redirected ||
        response.type === "opaque" || response.type === "opaqueredirect") {
        void response.body?.cancel?.().catch(() => {});
        return;
    }
    const body = await readBoundedJson(response, maxAuthResponseBytes, { label: "Readiness" });
    const protocol = body?.business_protocol;
    if (signal?.aborted || !stillValid() || body?.status !== "ready" ||
        typeof protocol !== "string" || !protocol.trim()) return;
    if (!isProductionManifest) {
        const expectedProtocol = developmentProtocol;
        if (!expectedProtocol) return;
        return protocol !== expectedProtocol
            ? { state: "mismatch", protocol, release: null }
            : { state: "matched", protocol, release: null };
    }
    const headerRelease = response.headers?.get?.("X-Kodex-Web-Release") ?? null;
    const proof = await proveProductionCandidate(protocol, headerRelease, signal);
    if (signal?.aborted || !stillValid()) return;
    return proof;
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
    if (task !== updateCheck || rendererFailure || signingOut || (veil && !veil.hidden) || hasDeviceParam || deviceCode) return;
    if (task.conflict || workspaceUpgradeRequired) {
        task.keepIntent = true;
        if (gateHasUnsavedInput() || view?.busy || workspaceUpgradeRequired) {
            showUpdateBanner(activeUpdateBannerMessage(manual));
        }
    }
}

async function reloadForUpdate(task, target) {
    const manual = activeUpdateBannerMessage(defaultUpdateBannerMessage);
    const rawController = readRawServiceWorkerController();
    // Never fold an unexpected/foreign SW controller into null (truly uncontrolled): fall back to manual Reload.
    if (rawController !== null && !isExpectedShellController(rawController)) {
        recordProvenTargetAndNotify(target);
        return;
    }
    const startContext = {
        doc: documentId,
        auth: authGeneration,
        activation: pageActivationGeneration,
        owner: workspaceOwnerGeneration,
        identity: activeIdentity,
        controller: rawController,
        targetProtocol: target.protocol,
        targetRelease: target.release ?? null,
    };
    const sameContext = () => {
        const liveController = readRawServiceWorkerController();
        const controllerMatches = startContext.controller === null
            ? liveController === null
            : (liveController === startContext.controller && isExpectedShellController(liveController));
        return updateCheck === task &&
            activeReloadLock === task.lock &&
            documentId === startContext.doc &&
            authGeneration === startContext.auth &&
            pageActivationGeneration === startContext.activation &&
            workspaceOwnerGeneration === startContext.owner &&
            sameIdentityOrBothNull(activeIdentity, startContext.identity) &&
            controllerMatches;
    };
    const matchesTarget = (candidate) => (
        isProductionManifest
            ? candidate?.state === "upgrade" &&
                candidate.protocol === startContext.targetProtocol &&
                candidate.release === startContext.targetRelease
            : candidate?.state === "mismatch" &&
                candidate.protocol === startContext.targetProtocol
    );
    try {
        const targetKey = updateTargetKey(target);
        if (targetKey !== null &&
            deferredSaveFailure?.targetKey === targetKey &&
            deferredSaveFailure?.owner === startContext.owner) {
            recordProvenTargetAndNotify(target);
            return;
        }
        if (!untriedUpdates(target)) {
            recordProvenTargetAndNotify(target);
            return;
        }
        // Checkpoint 1 (Pre-Prepare synchronous check).
        if (!sameContext()) {
            task.recheckOnContextChange = true;
            return;
        }
        if (!autoNavigateAllowed()) {
            recordProvenTargetAndNotify(target);
            return;
        }

        // Phase 1 (Preparing): keep UI readable and interactive while SW prewarms or revokes pointer.
        task.phase = "preparing";
        if (startContext.controller !== null) {
            const worker = startContext.controller;
            let pointerSafe = false;
            if (isProductionManifest && target.release && isAuthenticatedForPrewarm()) {
                const pingReply = await postSwMessageWithReply(worker, {
                    type: "ping-shell-schema",
                }, swSchemaPingTimeoutMs, task.controller.signal);
                if (!sameContext()) {
                    task.recheckOnContextChange = true;
                    return;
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
                    if (!sameContext()) {
                        task.recheckOnContextChange = true;
                        return;
                    }
                    if (prepareUpdateCommittedForTarget(prepReply, target)) {
                        pointerSafe = true;
                    }
                }
            }
            if (!pointerSafe) {
                const revalReply = await postSwMessageWithReply(worker, {
                    type: "revalidate-release",
                    currentRelease: docRelease,
                }, revalidateReleaseTimeoutMs, task.controller.signal);
                if (!sameContext()) {
                    task.recheckOnContextChange = true;
                    return;
                }
                if (!revalidatedForAutoReload(revalReply, target.release)) {
                    recordProvenTargetAndNotify(target);
                    return;
                }
            }
        }

        // End-of-Prepare fresh network proof BEFORE acquiring the commit lock.
        if (!sameContext()) {
            task.recheckOnContextChange = true;
            return;
        }
        const reproofController = new AbortController();
        const abortReproof = () => reproofController.abort();
        task.controller.signal.addEventListener("abort", abortReproof, { once: true });
        const reproofTimeout = setTimeout(() => reproofController.abort(), 5_000);
        let reproved;
        try {
            reproved = await probeReadyUpdate(task, reproofController.signal, { allowWhilePreparing: true });
        } finally {
            clearTimeout(reproofTimeout);
            task.controller.signal.removeEventListener("abort", abortReproof);
        }
        if (!sameContext()) {
            task.recheckOnContextChange = true;
            return;
        }
        if (!matchesTarget(reproved)) {
            if (reproved?.state === "upgrade" || (!isProductionManifest && reproved?.state === "mismatch")) {
                task.recheckOnContextChange = true;
            } else if (reproved?.state === "prompt-only") {
                recordProvenTargetAndNotify(reproved);
            } else if (reproved?.state === "proof-failed") {
                showUpdateBanner(activeUpdateBannerMessage(reproved.diagnostic));
            }
            return;
        }

        // Checkpoint 2 (Pre-Lock synchronous check).
        if (!sameContext() || activeReloadLock !== null) {
            task.recheckOnContextChange = true;
            return;
        }
        if (!autoNavigateAllowed()) {
            recordProvenTargetAndNotify(target);
            return;
        }
        if (!untriedUpdates(target)) {
            recordProvenTargetAndNotify(target);
            return;
        }

        // Phase 2 (Committing): acquire navigation lock, briefly freeze input, confirm persistence, and reload.
        task.phase = "committing";
        task.lock = activeReloadLock = ++navLockEpoch;
        cancelVersionPoll();
        updateRecoveryCardControls();

        let confirmedSnapshotToken = null;
        if (workspaceActive) {
            task.frozeInput = !app.inert;
            if (task.frozeInput) app.inert = true;
            const saved = await waitForWorkspaceSaveWithCap({
                intent: true, timeoutMs: 3_000, signal: task.controller.signal,
            });
            if (!sameContext()) {
                handleInterruptedUpdate(task, manual);
                return;
            }
            if (saved.confirmed !== true || !saved.current?.()) {
                const notice = { targetKey, owner: startContext.owner, confirmed: false };
                if (targetKey !== null) deferredSaveFailure = notice;
                recordProvenTargetAndNotify(target);
                return;
            }
            confirmedSnapshotToken = typeof saved.snapshotToken === "string" && saved.snapshotToken.length > 0
                ? saved.snapshotToken : null;
        }

        // Checkpoint 3 (Pre-Dispatch synchronous check — ZERO async awaits after save confirmation).
        if (!sameContext()) {
            handleInterruptedUpdate(task, manual);
            return;
        }
        const finalSafetyOptions = workspaceActive
            ? { confirmedSnapshotToken }
            : {};
        if (!autoNavigateAllowed(finalSafetyOptions)) {
            if (workspaceActive) {
                const finalSafety = queryWorkspaceSafety(finalSafetyOptions);
                if (finalSafety.reasons.includes("confirmed-snapshot-drifted") ||
                    finalSafety.reasons.includes("invalid-snapshot-token")) {
                    const notice = { targetKey, owner: startContext.owner, confirmed: false };
                    if (targetKey !== null) deferredSaveFailure = notice;
                    recordProvenTargetAndNotify(target);
                    return;
                }
            }
            recordProvenTargetAndNotify(target);
            return;
        }

        const attempts = untriedUpdates(target);
        if (!attempts) {
            recordProvenTargetAndNotify(target);
            return;
        }
        attempts.push({
            sourceRelease: docRelease,
            sourceProtocol: docProtocol ?? developmentProtocol,
            targetRelease: target.release,
            targetProtocol: target.protocol,
            ts: Date.now(),
        });
        const encoded = JSON.stringify(attempts);
        sessionStorage.setItem(autoReloadKey, encoded);
        if (sessionStorage.getItem(autoReloadKey) !== encoded) {
            recordProvenTargetAndNotify(target);
            return;
        }
        view?.conditional?.abort();
        dispatchCommittedNavigation(task.lock, () => location.reload(), { transferTask: task });
    } catch {
        if (currentProbeUpdate(task)) recordProvenTargetAndNotify(target);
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
            const snapshotToken = typeof res?.snapshotToken === "string" && res.snapshotToken.length > 0
                ? res.snapshotToken : null;
            return { confirmed, reason, snapshotToken };
        },
        () => ({ confirmed: false, reason: "flush-rejected", snapshotToken: null }),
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
            scheduleVersionPoll();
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
    provenUpdateTarget = null;
    revokeWorkspaceFrame();
    cancelVersionPoll();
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
let surfaceAttachGeneration = 0;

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
    pending.waiting = false;
    pending.wakeQueued = false;
    pending.layoutListener = null;
    if (pending.raf != null) {
        cancelAnimationFrame(pending.raf);
        pending.raf = null;
    }
    if (pending.resize) {
        const resize = pending.resize;
        pending.resize = null;
        resize.disconnect();
    }
    if (pending.unsubscribeLayout) {
        const unsubscribe = pending.unsubscribeLayout;
        pending.unsubscribeLayout = null;
        try {
            unsubscribe();
        } catch {
            // Ignore cleanup failure from a released or degraded canvas observer.
        }
    }
    if (pending.installed) {
        pending.installed = false;
        setFrameCallback(pending.host, null);
    }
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

function hasAppBox() {
    if (app.clientWidth > 0 && app.clientHeight > 0) return true;
    const rect = app.getBoundingClientRect?.();
    return Boolean(rect && rect.width > 0 && rect.height > 0);
}

function matchesLayout(canvas) {
    if (!canvas || !Object.prototype.hasOwnProperty.call(canvas, "__kodexMatchesAttachedLayout")) {
        return false;
    }
    const check = canvas.__kodexMatchesAttachedLayout;
    if (typeof check !== "function") return false;
    try {
        return check.call(canvas) === true;
    } catch {
        return false;
    }
}

function subscribeLayoutChanged(canvas, listener) {
    if (!canvas || !Object.prototype.hasOwnProperty.call(canvas, "__kodexSubscribeLayoutChanged")) {
        return null;
    }
    const subscribe = canvas.__kodexSubscribeLayoutChanged;
    if (typeof subscribe !== "function") return null;
    try {
        const unsubscribe = subscribe.call(canvas, listener);
        return typeof unsubscribe === "function" ? unsubscribe : null;
    } catch {
        return null;
    }
}

function requestFrame() {
    const target = surface;
    if (!target || !frameHost || target.pending || pageHidden || rendererFailure || moduleFailure ||
        (target.opacity == null && (!frameOwner || signingOut || target.capturable))) return;
    const pending = target.pending = {
        host: frameHost,
        waiting: false,
        wakeQueued: false,
        expectedWorkspace: null,
        layoutListener: null,
        unsubscribeLayout: null,
        resize: null,
        raf: null,
        installed: false,
    };
    const auth = authGeneration;
    const owner = workspaceOwnerGeneration;
    const activation = pageActivationGeneration;
    const attach = target.attachGeneration;
    const current = () => target === surface && target.pending === pending && pending.host === frameHost &&
        auth === authGeneration && owner === workspaceOwnerGeneration && activation === pageActivationGeneration &&
        attach === target.attachGeneration;
    const visible = () => document.visibilityState === "visible" && drawable(target);

    function scheduleLayoutWake() {
        if (!current() || !pending.waiting || pending.wakeQueued) return;
        pending.wakeQueued = true;
        queueMicrotask(() => {
            pending.wakeQueued = false;
            if (!current() || !pending.waiting) return;
            if (!visible() || pending.expectedWorkspace !== workspaceActive) return cancelFrame(target);
            if (pending.raf != null || !matchesLayout(target.canvas)) return;
            cancelFrame(target);
            requestFrame();
        });
    }

    function armLayoutWait(isWorkspace) {
        pending.waiting = true;
        pending.expectedWorkspace = isWorkspace;
        if (!pending.unsubscribeLayout) {
            const onLayoutChanged = () => {
                if (pending.layoutListener === onLayoutChanged) scheduleLayoutWake();
            };
            pending.layoutListener = onLayoutChanged;
            const unsubscribe = subscribeLayoutChanged(target.canvas, onLayoutChanged);
            if (!current()) {
                if (pending.layoutListener === onLayoutChanged) pending.layoutListener = null;
                if (unsubscribe) {
                    try {
                        unsubscribe();
                    } catch {
                        // Ignore cleanup failure from a released or degraded canvas observer.
                    }
                }
                return;
            }
            if (unsubscribe) {
                pending.unsubscribeLayout = unsubscribe;
            } else if (pending.layoutListener === onLayoutChanged) {
                pending.layoutListener = null;
            }
        }
        // Re-observe app on every final mismatch so ResizeObserver delivers a fresh
        // initial report even for a same-frame A->B->A bounce unseen by the producer.
        if (pending.resize) {
            const previous = pending.resize;
            pending.resize = null;
            previous.disconnect();
        }
        if (typeof ResizeObserver === "function") {
            const observer = new ResizeObserver(() => {
                if (pending.resize === observer) scheduleLayoutWake();
            });
            pending.resize = observer;
            try {
                observer.observe(app);
            } catch {
                observer.disconnect();
                if (pending.resize === observer) pending.resize = null;
            }
        }
    }

    // Activation precedes the Kotlin state assignment; a gate may also hide
    // the app later in this same stack. Never install a request for either old view.
    queueMicrotask(() => {
        if (!current()) return;
        if (!visible()) return cancelFrame(target);
        pending.installed = true;
        setFrameCallback(pending.host, isWorkspace => {
            if (!current() || pending.raf != null || isWorkspace !== workspaceActive) return;
            if (pending.waiting && !matchesLayout(target.canvas)) return;
            const { canvas } = target;
            const { width, height } = canvas;
            let backingChanged = false;
            // The root draw precedes Skiko's flush. Confirm on the next frame,
            // not from inside drawContent or from a context-restored event.
            function confirm(retry) {
                if (!current()) return;
                pending.raf = null;
                if (!visible() || isWorkspace !== workspaceActive) return cancelFrame(target);
                const sameBacking = !backingChanged && width > 0 && height > 0 &&
                    width === canvas.width && height === canvas.height;
                if (!sameBacking) backingChanged = true;
                const matched = matchesLayout(canvas);
                if (sameBacking && matched) {
                    dropShot(target);
                    revealCanvas(target);
                    cancelFrame(target);
                    target.capturable = target === surface &&
                        frameHost === pending.host &&
                        auth === authGeneration &&
                        owner === workspaceOwnerGeneration &&
                        activation === pageActivationGeneration &&
                        attach === target.attachGeneration &&
                        isWorkspace === workspaceActive &&
                        isWorkspace &&
                        frameOwner &&
                        !signingOut &&
                        !rendererFailure &&
                        !moduleFailure &&
                        !pageHidden &&
                        !target.awaitingReattach;
                    return;
                }
                if (retry && hasAppBox()) {
                    pending.raf = requestAnimationFrame(() => confirm(false));
                    return;
                }
                if (matched) {
                    // Layout already matches, but backing changed after the observed root draw.
                    cancelFrame(target);
                    requestFrame();
                    return;
                }
                // Layout can bounce without a Skiko reattach. Keep the shot
                // and wait for layout or a new draw, never poll for a resize.
                if (sameBacking) {
                    revealCanvas(target);
                    if (!isWorkspace) return cancelFrame(target);
                }
                armLayoutWait(isWorkspace);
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
        drawable(target) && target.canvas.width > 0 && target.canvas.height > 0 && matchesLayout(target.canvas);
    cancelFrame(target);
    if (!capture || target !== surface || !frameOwner || !workspaceActive || signingOut || pageHidden) return;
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
    target.attachGeneration = ++surfaceAttachGeneration;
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
        const target = surface = { canvas, gl, attachGeneration: ++surfaceAttachGeneration };
        target.invalidate = () => {
            target.attachGeneration = ++surfaceAttachGeneration;
            target.awaitingReattach = true;
            cancelFrame(target);
            maskCanvas(target);
        };
        canvas.addEventListener("webglcontextlost", target.invalidate);
        canvas.addEventListener("webglcontextrestored", target.invalidate);
    } else {
        surface.attachGeneration = ++surfaceAttachGeneration;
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

function revokeActiveWorkspace(message = null) {
    const hasMessage = typeof message === "string" && message.length > 0;
    if (expiryCover) {
        if (hasMessage) showBfCacheVeil(message);
        return;
    }
    expiryCover = { waitingForUi: false };
    workspaceHooks = null;
    activeBfCacheRecheck = null;
    cancelBfCacheRetry?.();
    cancelBfCacheRetry = null;
    provenUpdateTarget = null;
    cancelVersionPoll();
    cancelUpdateCheck();
    workspaceUpgradeRequired = false;
    deferredSaveFailure = null;
    invalidateWorkspaceSave();
    revokeSessionUi();
    hideUpdateBanner();
    projectRendererRecovery();
    showBfCacheVeil(hasMessage ? message : "Workspace closed. Checking session…");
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
    view?.cleanup?.();
    view = undefined;
    continueGatePending = false;
    shell.replaceChildren();
    shell.hidden = true;
}

function handleVersionOrReleaseConflict(diagnostic, conflict = true) {
    invitationToken = null;
    invitationResultUnconfirmed = false;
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
    scheduleVersionPoll();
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
    if (signInWaiter) signInWaiter.workspaceExit = null;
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

function setGateMessage(gate, text, isError = false, roleNotice = false) {
    gate.showingRoleNotice = roleNotice;
    gate.message.setAttribute("role", isError ? "alert" : "status");
    gate.message.textContent = text;
}

function withdrawRoleNotice() {
    if (view?.showingRoleNotice) setGateMessage(view, "");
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
            if (gate === view) {
                gate.busy = false;
                buttons.forEach((button) => { button.disabled = false; });
                gate.syncControls?.();
                if (updateCheck?.paused || workspaceUpgradeRequired) {
                    reconcileUpdate({ wake: true });
                }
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
            `Account: ${formatAccountLabel(identity)}`,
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

function missingInvitationTokenMessage() {
    return invitationRecoveryEntry
        ? "The invitation token was lost during recovery. Reopen the original invite link to continue."
        : "This invitation link is missing a valid token. Reopen the original invite link to continue.";
}

function isConfirmedNotAppliedError(error) {
    return error instanceof DisplayError &&
        !error.transportFailure &&
        !error.invalidResponse &&
        error.httpStatus != null &&
        error.httpStatus >= 400 &&
        error.httpStatus < 500 &&
        error.effect === "not_applied";
}

function formatInvitationDetails(preview, emailVerificationEnabled) {
    const verificationLine = emailVerificationEnabled
        ? "Email verification: available"
        : "Email verification: unavailable (email registration is disabled)";
    return [
        `Tenant: ${preview.tenantName} · Role: ${preview.role}`,
        `Expires: ${preview.expiresAt}`,
        verificationLine,
    ].join("\n");
}

function invitationLookupFailure(status, errorCode = null) {
    if (errorCode === "INVALID_INVITATION") {
        return "This invitation is invalid, expired, or already used.";
    }
    if (status === 429) return "Too many attempts. Try again later.";
    if (status === 403) return "Could not verify the invitation request origin. Check the link and try again.";
    if (status === 426) return "A newer version of Kodex is required. Reload to continue.";
    if (temporarySessionStatus(status)) return "Invitation service is temporarily unavailable. Try again.";
    if (status >= 500) return "Could not check this invitation because the server encountered an error. Try again.";
    return "Could not check this invitation. Try again.";
}

function invitationEmailCodeFailure(status, errorCode = null) {
    if (errorCode === "EMAIL_VERIFICATION_DISABLED") {
        return "Email verification is unavailable.";
    }
    if (errorCode === "BUSY") {
        return "Verification code service is busy. Try again shortly.";
    }
    if (status === 429) return "Too many attempts. Try again later.";
    if (status === 403) return "This verification code request is not allowed. Check your browser session and origin, then try again.";
    if (status === 426) return "A newer version of Kodex is required. Reload to continue.";
    if (temporarySessionStatus(status)) return "Verification code service is temporarily unavailable.";
    if (status >= 500) return "Could not confirm whether a verification code was sent because the server encountered an error.";
    if (status == null) return "Could not confirm whether a verification code was sent due to a network or timeout error.";
    return "Could not confirm whether a verification code was sent.";
}

function invitationAcceptFailure(status, errorCode = null) {
    if (errorCode === "INVALID_INVITATION") {
        return "This invitation is invalid, expired, or already used.";
    }
    if (errorCode === "EMAIL_VERIFICATION_DISABLED") {
        return "Email verification is unavailable.";
    }
    if (errorCode === "BUSY") {
        return "Registration service is busy. Try again shortly.";
    }
    if (status === 429) return "Too many attempts. Try again later.";
    if (status === 403) return "This registration request is not allowed. Check your browser session and origin, then try again.";
    if (status === 426) return "A newer version of Kodex is required. Reload to continue.";
    if (temporarySessionStatus(status)) return "Registration service is temporarily unavailable. Check your session and invitation status before retrying.";
    if (status >= 500) return "Could not confirm registration because the server encountered an error. Check your session and invitation status before retrying.";
    if (status == null) return "Could not confirm registration due to a network or timeout error. Check your session and invitation status before retrying.";
    return "Could not complete registration. Check your session and invitation status before retrying.";
}

function emailCodeNotAppliedMessage(error) {
    if (error.errorCode === "EMAIL_VERIFICATION_DISABLED") {
        return "Email verification is unavailable. Clear the email field to register without an email address.";
    }
    if (error.errorCode === "RATE_LIMITED") {
        return "Too many verification code requests. Wait before trying again.";
    }
    if (error.errorCode === "BUSY") {
        return "Verification code service is busy. Try again shortly.";
    }
    if (error.errorCode === "INVALID_REQUEST") {
        return "Enter a valid email address and try again.";
    }
    if (error.errorCode === "FORBIDDEN") {
        return "This request is not allowed. Check your browser session and origin, then try again.";
    }
    return error.message;
}

function acceptNotAppliedMessage(error) {
    if (error.errorCode === "EMAIL_VERIFICATION_DISABLED") {
        return "Email verification is unavailable. Clear the email field to register without an email address.";
    }
    if (error.errorCode === "RESOURCE_NAME_CONFLICT") {
        return "The username or email address from your last registration attempt was not available. Choose another and try again.";
    }
    if (error.errorCode === "INVALID_REQUEST") {
        return "The details submitted in your last registration attempt were invalid. Check your username, optional email, verification code, display name, and password (12–1024 characters), then try again.";
    }
    if (error.errorCode === "RATE_LIMITED") {
        return "Too many attempts. Wait a moment and try again.";
    }
    if (error.errorCode === "BUSY") {
        return "Registration service is busy. Try again shortly.";
    }
    if (error.errorCode === "FORBIDDEN") {
        return "This request is not allowed. Check your browser session and origin, then try again.";
    }
    return error.message;
}

function renderSignedInInvitationGate(identity, preview, notice = "") {
    const leave = () => {
        invitationToken = null;
        invitationResultUnconfirmed = false;
        return probe(true);
    };
    const header = preview
        ? `${formatInvitationDetails(preview, preview.emailVerificationEnabled === true)}\n`
        : "";
    const message = `${header}${notice || `Sign out of ${formatAccountLabel(identity)} to create a new account.`}`;
    renderGate(null, message, {
        retryLabel: "Sign out and continue",
        retry: async () => {
            try {
                await logout();
            } catch (error) {
                if (error?.httpStatus === 426 || error?.protocolMismatch) {
                    handleVersionOrReleaseConflict(error.message);
                    return;
                }
                throw error;
            }
            return probe(true);
        },
        secondaryLabel: "Back to sign in",
        secondaryRetry: leave,
    });
}

function renderSessionConfirmationGate(identity, message, { allowSignOutAndCheckInvite = false } = {}) {
    const clearInviteAndSignIn = () => {
        invitationToken = null;
        invitationResultUnconfirmed = false;
        return probe(false);
    };
    const continueAsSession = () => {
        invitationToken = null;
        invitationResultUnconfirmed = false;
        return confirmSpecificIdentity(identity);
    };
    const secondaryAction = allowSignOutAndCheckInvite && invitationToken
        ? async () => {
            try {
                await logout();
            } catch (error) {
                if (error?.httpStatus === 426 || error?.protocolMismatch) {
                    handleVersionOrReleaseConflict(error.message);
                    return;
                }
                throw error;
            }
            return recheckUnconfirmedInvitation();
        }
        : async () => {
            try {
                await logout();
            } catch (error) {
                if (error?.httpStatus === 426 || error?.protocolMismatch) {
                    handleVersionOrReleaseConflict(error.message);
                    return;
                }
                throw error;
            }
            return clearInviteAndSignIn();
        };
    const gate = renderGate(null, message, {
        retryLabel: `Continue as ${formatAccountLabel(identity)}`,
        retry: continueAsSession,
        secondaryLabel: allowSignOutAndCheckInvite && invitationToken ? "Sign out and check invitation" : "Sign out and sign in",
        secondaryRetry: secondaryAction,
    });
    gate.card.querySelector("#auth-title").textContent = "Confirm account";
    return gate;
}

function renderUnconfirmedInviteGate(message, isError = true) {
    const goToSignIn = () => {
        invitationToken = null;
        invitationResultUnconfirmed = false;
        return probe(true);
    };
    const gate = renderGate(null, message, {
        isError,
        retryLabel: "Check session and invitation",
        retry: () => recheckUnconfirmedInvitation(),
        secondaryLabel: "Go to sign in",
        secondaryRetry: goToSignIn,
    });
    gate.card.querySelector("#auth-title").textContent = "Registration result unconfirmed";
    return gate;
}

async function confirmSpecificIdentity(expectedIdentity) {
    const gen = advanceAuthGeneration();
    pendingHandoff = null;
    cancelSpeculativeFonts();
    let status;
    try {
        status = await session(true);
    } catch (error) {
        if (gen !== authGeneration) return;
        if (error?.httpStatus === 426 || error?.protocolMismatch) {
            handleVersionOrReleaseConflict(error.message);
            return;
        }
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
        renderGate(status, "No browser session is active. Sign in to continue.");
        return;
    }
    if (status.protocolMismatch) {
        handleVersionOrReleaseConflict(status.protocolDiagnostic);
        return;
    }
    if (!sameIdentity(status.identity, expectedIdentity)) {
        pendingQuestion = null;
        renderSessionConfirmationGate(
            status.identity,
            `The active browser session changed to ${formatAccountLabel(status.identity)}. Confirm before continuing.`,
        );
        return;
    }
    issueHandoffAndAdmit(gen, status);
}

async function confirmAcceptedInvitation(confirmGate, acceptedResult, { announce = true } = {}) {
    const acceptedIdentity = sessionIdentity(acceptedResult);
    const goToSignIn = () => {
        invitationToken = null;
        invitationResultUnconfirmed = false;
        return probe(false);
    };
    const showConfirmFailure = (text) => {
        const nextGate = renderGate(null, text, {
            isError: true,
            retryLabel: "Check session again",
            retry: () => enterAcceptedConfirmation(acceptedResult, { announce: false }),
            secondaryLabel: "Go to sign in",
            secondaryRetry: goToSignIn,
        });
        nextGate.card.querySelector("#auth-title").textContent = "Account created";
    };
    try {
        await confirmedLogin(acceptedResult, {
            announce,
            onUnauthenticated: (status) => {
                if (view !== confirmGate) return;
                showConfirmFailure([
                    "Your account was created, but no browser session was confirmed. Make sure cookies are enabled, then sign in.",
                    status.diagnostic,
                ].filter(Boolean).join("\n"));
            },
            onMismatch: (status) => {
                if (view !== confirmGate) return;
                renderSessionConfirmationGate(
                    status.identity,
                    `Your account was created (${formatAccountLabel(acceptedIdentity)}), but the active browser session is ${formatAccountLabel(status.identity)}. Confirm which account to use before continuing.`,
                );
            },
            onTemporaryError: (error) => {
                if (view !== confirmGate) return;
                showConfirmFailure([
                    "Your account was created, but the session check temporarily failed. Check your session again or go to sign in.",
                    error.message,
                ].filter(Boolean).join("\n"));
            },
        });
    } catch (error) {
        if (view !== confirmGate) return;
        if (error?.httpStatus === 426 || error?.protocolMismatch) {
            handleVersionOrReleaseConflict(error.message);
            return;
        }
        showConfirmFailure([
            "Your account was created, but the session check failed.",
            error instanceof DisplayError ? error.message : withDiagnostic("Could not confirm your session.", error).message,
        ].filter(Boolean).join("\n"));
    }
}

function enterAcceptedConfirmation(acceptedResult, { announce = true } = {}) {
    invitationToken = null;
    invitationResultUnconfirmed = false;
    advanceAuthGeneration();
    const confirmGate = renderGate(null, "Account created. Confirming your session…", {
        retry: null,
    });
    confirmGate.card.querySelector("#auth-title").textContent = "Account created";
    void submitWith(
        confirmGate,
        () => confirmAcceptedInvitation(confirmGate, acceptedResult, { announce }),
        "Account created. Confirming your session…",
    );
}

async function recheckUnconfirmedInvitation() {
    const gen = advanceAuthGeneration();
    let status;
    try {
        status = await session(true);
    } catch (error) {
        if (gen !== authGeneration) return;
        if (error?.httpStatus === 426 || error?.protocolMismatch) {
            handleVersionOrReleaseConflict(error.message);
            return;
        }
        if (error instanceof TemporarySessionError) requestUpdateCheck();
        renderUnconfirmedInviteGate([
            "Could not check the current browser session. The registration result is still unconfirmed.",
            error instanceof DisplayError ? error.message : withDiagnostic("Could not reach the Kodex backend.", error).message,
        ].filter(Boolean).join("\n"));
        return;
    }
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
    if (status.authenticated) {
        renderSessionConfirmationGate(
            status.identity,
            `A browser session is active as ${formatAccountLabel(status.identity)}. This does not prove the invitation request created it. Confirm before continuing, or sign out to check the invitation.`,
            { allowSignOutAndCheckInvite: Boolean(invitationToken) },
        );
        return;
    }
    if (!invitationToken) {
        invitationResultUnconfirmed = false;
        renderGate(
            null,
            "No browser session is active, and the invitation token is no longer in memory. Reopen the original invite link, or sign in with the credentials you set.",
            { isError: true, retryLabel: "Go to sign in", retry: () => probe(true) },
        );
        return;
    }
    let preview;
    try {
        preview = await post("invitations/lookup", { token: invitationToken }, invitationLookupFailure);
    } catch (error) {
        if (gen !== authGeneration) return;
        if (error?.httpStatus === 426 || error?.protocolMismatch) {
            handleVersionOrReleaseConflict(error.message);
            return;
        }
        if (isConfirmedNotAppliedError(error) && error.errorCode === "INVALID_INVITATION") {
            invitationToken = null;
            invitationResultUnconfirmed = false;
            renderGate(
                null,
                "This invitation is no longer active (it may have been used, expired, or revoked). If you just created your account, sign in with the username or email you chose.",
                { isError: true, retryLabel: "Go to sign in", retry: () => probe(true) },
            );
            return;
        }
        renderUnconfirmedInviteGate([
            "No browser session is active, and the invitation status could not be confirmed. Do not resubmit blindly.",
            error instanceof DisplayError ? error.message : withDiagnostic("Could not check the invitation.", error).message,
        ].filter(Boolean).join("\n"));
        return;
    }
    if (gen !== authGeneration) return;
    if (!validInvitationPreview(preview)) {
        renderUnconfirmedInviteGate("No browser session is active, and the invitation lookup returned an invalid response. Do not resubmit blindly.");
        return;
    }
    invitationResultUnconfirmed = false;
    renderInvitationForm(
        gen,
        preview,
        "Session check returned signed out and the invitation is still pending. You can submit a new registration, or go back to sign in.",
    );
}

function bindInvitationFormFeedback(form, { isEmailVerificationEnabled, onEmailTargetChange }) {
    form.noValidate = true;
    const usernameInput = form.elements.namedItem("username");
    const emailInput = form.elements.namedItem("email");
    const emailCodeInput = form.elements.namedItem("email_code");
    const displayNameInput = form.elements.namedItem("display_name");
    const passwordInput = form.elements.namedItem("password");
    let lastEmailTarget = null;
    let codeEditRevision = 0;
    const setHint = (id, text) => {
        const el = form.querySelector(`#${id}`);
        if (el) el.textContent = text;
    };
    const clearEmailCode = () => {
        emailCodeInput.value = "";
        emailCodeInput.setCustomValidity("");
        emailCodeInput.removeAttribute("aria-invalid");
        setHint("invite-email-code-hint", "Enter the 8-digit code sent to this email address (including leading zeros).");
    };
    const syncEmailTarget = (nextTarget) => {
        if (nextTarget === lastEmailTarget) return false;
        const previousTarget = lastEmailTarget;
        lastEmailTarget = nextTarget;
        clearEmailCode();
        onEmailTargetChange?.(nextTarget, previousTarget);
        return true;
    };
    const currentNormalizedEmail = () => {
        const parsed = parseOptionalEmail(emailInput.value);
        return parsed.ok ? parsed.value : null;
    };
    const updateUsername = () => {
        const raw = usernameInput.value;
        if (!raw) {
            usernameInput.setCustomValidity("");
            usernameInput.removeAttribute("aria-invalid");
            setHint("invite-username-hint", "1–64 ASCII characters (a–z, 0–9, ., _, -), starting with a letter or digit; not a UUID. Outer spaces are trimmed.");
            return null;
        }
        const parsed = parseLoginIdentity(raw);
        if (parsed?.kind !== "username") {
            const msg = "Use a 1–64 character lowercase-compatible ASCII username (a–z, 0–9, ., _, -), starting with a letter or digit, not a UUID or email.";
            usernameInput.setCustomValidity(msg);
            usernameInput.setAttribute("aria-invalid", "true");
            setHint("invite-username-hint", msg);
            return null;
        }
        usernameInput.setCustomValidity("");
        usernameInput.removeAttribute("aria-invalid");
        setHint(
            "invite-username-hint",
            parsed.value !== raw ? `Will be saved as username: ${parsed.value}.` : "Valid username.",
        );
        return parsed.value;
    };
    const updateEmail = () => {
        const raw = emailInput.value;
        const enabled = isEmailVerificationEnabled();
        const parsed = parseOptionalEmail(raw);
        syncEmailTarget(parsed.ok ? parsed.value : null);
        if (!raw || (parsed.ok && parsed.value === null)) {
            emailInput.setCustomValidity("");
            emailInput.removeAttribute("aria-invalid");
            if (!enabled) {
                setHint(
                    "invite-email-hint",
                    "Email verification is unavailable. Leave email blank to register without an email address.",
                );
            } else {
                setHint(
                    "invite-email-hint",
                    raw
                        ? "Optional; will be left blank."
                        : "Optional, up to 254 characters. Outer spaces are trimmed. Verification code is required if provided.",
                );
            }
            return parsed;
        }
        if (!enabled) {
            const msg = "Email verification is unavailable. Clear the email field to register without an email address.";
            emailInput.setCustomValidity(msg);
            emailInput.setAttribute("aria-invalid", "true");
            setHint("invite-email-hint", msg);
            return parsed;
        }
        if (!parsed.ok) {
            const msg = "Enter a valid email address (up to 254 characters), or leave it blank.";
            emailInput.setCustomValidity(msg);
            emailInput.setAttribute("aria-invalid", "true");
            setHint("invite-email-hint", msg);
            return parsed;
        }
        emailInput.setCustomValidity("");
        emailInput.removeAttribute("aria-invalid");
        setHint(
            "invite-email-hint",
            parsed.value !== raw
                ? `Will be saved as email: ${parsed.value}. Verification code required.`
                : "Valid optional email. Verification code required.",
        );
        return parsed;
    };
    const updateEmailCode = () => {
        const raw = emailCodeInput.value;
        if (!raw) {
            emailCodeInput.setCustomValidity("");
            emailCodeInput.removeAttribute("aria-invalid");
            setHint("invite-email-code-hint", "Enter the 8-digit code sent to this email address (including leading zeros).");
            return null;
        }
        if (!emailCodePattern.test(raw)) {
            const msg = "Verification code must be exactly 8 digits (0–9, including leading zeros).";
            emailCodeInput.setCustomValidity(msg);
            emailCodeInput.setAttribute("aria-invalid", "true");
            setHint("invite-email-code-hint", msg);
            return null;
        }
        emailCodeInput.setCustomValidity("");
        emailCodeInput.removeAttribute("aria-invalid");
        setHint("invite-email-code-hint", "Valid 8-digit code format.");
        return raw;
    };
    const updateDisplayName = () => {
        const raw = displayNameInput.value;
        if (!raw) {
            displayNameInput.setCustomValidity("");
            displayNameInput.removeAttribute("aria-invalid");
            setHint("invite-display-name-hint", "Required. Outer whitespace is trimmed; control characters are not allowed.");
            return null;
        }
        const normalized = normalizeDisplayName(raw);
        if (normalized === null) {
            const msg = "Display name cannot be blank or contain control characters.";
            displayNameInput.setCustomValidity(msg);
            displayNameInput.setAttribute("aria-invalid", "true");
            setHint("invite-display-name-hint", msg);
            return null;
        }
        displayNameInput.setCustomValidity("");
        displayNameInput.removeAttribute("aria-invalid");
        setHint(
            "invite-display-name-hint",
            normalized !== raw ? "Outer whitespace will be trimmed." : "Valid display name.",
        );
        return normalized;
    };
    const updatePassword = () => {
        const raw = passwordInput.value;
        if (!raw) {
            passwordInput.setCustomValidity("");
            passwordInput.removeAttribute("aria-invalid");
            setHint("invite-password-hint", "12–1024 characters; not trimmed and not blank.");
            return false;
        }
        if (!isValidNewPassword(raw)) {
            const msg = "Password must be 12–1024 characters and not blank.";
            passwordInput.setCustomValidity(msg);
            passwordInput.setAttribute("aria-invalid", "true");
            setHint("invite-password-hint", msg);
            return false;
        }
        passwordInput.setCustomValidity("");
        passwordInput.removeAttribute("aria-invalid");
        setHint("invite-password-hint", `Length: ${raw.length} characters (not trimmed).`);
        return true;
    };
    usernameInput.addEventListener("input", updateUsername);
    emailInput.addEventListener("input", updateEmail);
    emailCodeInput.addEventListener("input", () => {
        codeEditRevision += 1;
        updateEmailCode();
    });
    displayNameInput.addEventListener("input", updateDisplayName);
    passwordInput.addEventListener("input", updatePassword);
    return {
        usernameInput,
        emailInput,
        emailCodeInput,
        displayNameInput,
        passwordInput,
        clearEmailCode,
        get codeEditRevision() {
            return codeEditRevision;
        },
        currentNormalizedEmail,
        updateUsername,
        updateEmail,
        updateEmailCode,
        updateDisplayName,
        updatePassword,
    };
}

function renderInvitationForm(gen, preview, notice = "") {
    const leave = () => {
        invitationToken = null;
        invitationResultUnconfirmed = false;
        return probe(true);
    };
    const gate = renderGate(null, notice, {
        retry: leave,
        retryLabel: "Back to sign in",
        secondaryLabel: "Check invitation",
        secondaryRetry: () => probe(true),
    });
    gate.card.querySelector("#auth-title").textContent = "Join Kodex";
    const form = gate.card.querySelector("#invite-registration");
    const previewMeta = form.querySelector("#invite-preview-meta");
    const emailLabelText = form.querySelector("#invite-email-label-text");
    const verificationBox = form.querySelector("#invite-email-verification");
    const inlineActionRow = form.querySelector(".inline-action-row");
    const sendCodeButton = form.querySelector("#invite-send-code");
    const countdownEl = form.querySelector("#invite-code-countdown");
    const codeStatusEl = form.querySelector("#invite-code-status");
    const emailCodeLabel = form.querySelector("#invite-email-code-label");
    const submitButton = form.querySelector('button[type="submit"]');
    form.hidden = false;

    const activeToken = invitationToken;
    gate.sendController = null;
    let emailVerificationEnabled = preview.emailVerificationEnabled === true;
    let lastSendFeedback = null;
    let cooldownTimer = null;
    let formDisposed = false;
    let invitationCooldownUntil = 0;

    const ownsForm = () => !formDisposed && view === gate && gen === authGeneration &&
        Boolean(invitationToken) && invitationToken === activeToken;

    const cancelSend = () => {
        const controller = gate.sendController;
        if (!controller) return;
        gate.sendController = null;
        controller.abort();
    };

    const setCodeStatus = (text, isError = false) => {
        const nextRole = isError ? "alert" : "status";
        if (!text) {
            if (!codeStatusEl.hidden || codeStatusEl.textContent !== "" || codeStatusEl.getAttribute("role") !== "status") {
                codeStatusEl.textContent = "";
                codeStatusEl.hidden = true;
                codeStatusEl.setAttribute("role", "status");
            }
            return;
        }
        if (codeStatusEl.getAttribute("role") !== nextRole) {
            codeStatusEl.setAttribute("role", nextRole);
        }
        if (codeStatusEl.textContent !== text) {
            codeStatusEl.textContent = text;
        }
        if (codeStatusEl.hidden) {
            codeStatusEl.hidden = false;
        }
    };

    const renderCodeStatus = (currentEmail) => {
        if (gate.sendController) {
            setCodeStatus("Processing the verification code request started when you clicked…", false);
            return;
        }
        if (!lastSendFeedback) {
            setCodeStatus("", false);
            return;
        }
        if (currentEmail !== null && currentEmail === lastSendFeedback.target) {
            setCodeStatus(lastSendFeedback.text, lastSendFeedback.kind !== "Submitted");
            return;
        }
        if (allowedEmailDeliveries.has(lastSendFeedback.kind)) {
            setCodeStatus(
                "A verification code was issued for another email address. Switch back to that address to view its details.",
                false,
            );
            return;
        }
        if (lastSendFeedback.kind === "Rejected") {
            setCodeStatus(
                "A verification code request for another email address was rejected. Switch back to that address to view its details.",
                true,
            );
            return;
        }
        if (lastSendFeedback.kind === "notSent") {
            setCodeStatus(
                "A verification code request for another email address was not sent. Switch back to that address to view its details.",
                true,
            );
            return;
        }
        if (lastSendFeedback.kind === "NotApplied") {
            setCodeStatus(
                "A verification code request for another email address was not applied. Switch back to that address to view its details.",
                true,
            );
            return;
        }
        setCodeStatus(
            "A verification code request for another email address could not be confirmed. Wait before requesting another code, and switch back to that address to view its details.",
            true,
        );
    };

    const remainingCooldownSeconds = (email) => {
        if (!email) return 0;
        return Math.max(0, Math.ceil((invitationCooldownUntil - Date.now()) / 1000));
    };

    const updatePreviewMeta = () => {
        previewMeta.textContent = formatInvitationDetails(preview, emailVerificationEnabled);
        previewMeta.hidden = false;
        if (emailLabelText) {
            emailLabelText.textContent = emailVerificationEnabled
                ? "Email (optional)"
                : "Email (optional — verification unavailable)";
        }
    };

    const stopCooldownTimer = () => {
        if (cooldownTimer !== null) {
            clearInterval(cooldownTimer);
            cooldownTimer = null;
        }
    };

    const renderSendTiming = (currentEmail, remaining) => {
        const sending = Boolean(gate.sendController);
        const resendEligible = currentEmail !== null &&
            lastSendFeedback !== null &&
            lastSendFeedback.target === currentEmail &&
            (allowedEmailDeliveries.has(lastSendFeedback.kind) || lastSendFeedback.kind === "Unconfirmed");
        const verb = resendEligible ? "Resend" : "Send";
        sendCodeButton.textContent = sending
            ? "Request pending…"
            : remaining > 0
                ? `${verb} in ${remaining}s`
                : `${verb} verification code`;
        countdownEl.hidden = !emailVerificationEnabled || remaining <= 0;
        countdownEl.textContent = remaining > 0 ? `Wait ${remaining}s before requesting a code.` : "";
    };

    const syncInvitationControls = () => {
        if (formDisposed) return;
        stopCooldownTimer();
        const rawEmail = fields.emailInput.value;
        const hasRawEmail = trimOuterAsciiSpaces(rawEmail).length > 0;
        const currentEmail = fields.currentNormalizedEmail();
        const remaining = emailVerificationEnabled ? remainingCooldownSeconds(currentEmail) : 0;
        const sending = Boolean(gate.sendController);
        const showStatusOnly = emailVerificationEnabled && currentEmail === null && (sending || lastSendFeedback !== null);
        verificationBox.hidden = !emailVerificationEnabled || (!hasRawEmail && !showStatusOnly);
        inlineActionRow.hidden = showStatusOnly;
        emailCodeLabel.hidden = !emailVerificationEnabled || !currentEmail;
        fields.emailCodeInput.disabled = !emailVerificationEnabled || !currentEmail;
        sendCodeButton.disabled = Boolean(gate.busy || sending || !emailVerificationEnabled || !currentEmail || remaining > 0);
        renderSendTiming(currentEmail, remaining);
        renderCodeStatus(currentEmail);
        submitButton.disabled = Boolean(gate.busy || sending);
        if (view !== gate || gen !== authGeneration || remaining <= 0) return;
        cooldownTimer = setInterval(() => {
            if (formDisposed || view !== gate || gen !== authGeneration) {
                stopCooldownTimer();
                return;
            }
            if (fields.emailInput.value !== rawEmail) {
                syncInvitationControls();
                return;
            }
            const nextRemaining = emailVerificationEnabled ? remainingCooldownSeconds(currentEmail) : 0;
            if (nextRemaining <= 0) {
                syncInvitationControls();
                return;
            }
            renderSendTiming(currentEmail, nextRemaining);
        }, 1000);
    };

    const clearFormValues = () => {
        fields.usernameInput.value = "";
        fields.emailInput.value = "";
        fields.clearEmailCode();
        fields.displayNameInput.value = "";
        fields.passwordInput.value = "";
        form.reset();
    };

    const fields = bindInvitationFormFeedback(form, {
        isEmailVerificationEnabled: () => emailVerificationEnabled,
        onEmailTargetChange: () => {
            syncInvitationControls();
        },
    });

    gate.syncControls = () => {
        if (formDisposed) return;
        syncInvitationControls();
        form.querySelectorAll("input").forEach((input) => {
            input.readOnly = gate.acceptInFlight === true;
        });
    };
    gate.cleanup = () => {
        if (formDisposed) return;
        formDisposed = true;
        cancelSend();
        stopCooldownTimer();
        invitationCooldownUntil = 0;
        lastSendFeedback = null;
        setCodeStatus("", false);
        clearFormValues();
    };
    gate.clearTransientInputs = () => {
        if (formDisposed || view !== gate) return;
        if (gate.acceptInFlight) {
            invitationResultUnconfirmed = true;
            removeGate();
            return;
        }
        gate.cleanup?.();
    };
    gate.onSessionChanged = (diagnostic) => {
        if (formDisposed || view !== gate) return;
        if (gate.acceptInFlight) {
            gate.cleanup?.();
            form.remove();
            invitationResultUnconfirmed = true;
            advanceAuthGeneration();
            renderUnconfirmedInviteGate(
                `${diagnostic}\nThe registration request may or may not have completed. Check your current session and invitation status before retrying.`,
            );
            return;
        }
        gate.cleanup?.();
        advanceAuthGeneration();
        void probe(true, diagnostic, true);
    };

    updatePreviewMeta();
    fields.updateEmail();
    fields.updateEmailCode();
    syncInvitationControls();

    sendCodeButton.addEventListener("click", () => {
        if (!ownsForm() || gate.busy || gate.sendController) return;
        if (!emailVerificationEnabled) {
            syncInvitationControls();
            setGateMessage(
                gate,
                "Email verification is unavailable. Clear the email field to register without an email address.",
                true,
            );
            fields.emailInput.focus();
            return;
        }
        const emailResult = fields.updateEmail();
        if (!emailResult.ok || emailResult.value === null) {
            syncInvitationControls();
            setCodeStatus("Enter a valid email address before requesting a verification code.", true);
            fields.emailInput.focus();
            return;
        }
        const targetEmail = emailResult.value;
        if (remainingCooldownSeconds(targetEmail) > 0) {
            syncInvitationControls();
            return;
        }

        // Generate exactly one nonce per explicit click; any transparent keep-alive replay reuses this header.
        let commandNonce;
        try {
            commandNonce = createCommandNonce();
        } catch (err) {
            lastSendFeedback = {
                target: targetEmail,
                kind: "notSent",
                text: err instanceof DisplayError ? err.message : "Could not prepare verification code request.",
            };
            syncInvitationControls();
            return;
        }

        const sendCodeEditRevision = fields.codeEditRevision;
        const controller = gate.sendController = new AbortController();
        lastSendFeedback = null;
        setGateMessage(gate, "");
        syncInvitationControls();

        void (async () => {
            const isCurrentSend = () => ownsForm() && gate.sendController === controller && !controller.signal.aborted;
            try {
                const result = await post(
                    "invitations/email-code",
                    { token: activeToken, email: targetEmail },
                    invitationEmailCodeFailure,
                    {
                        timeoutMs: invitationWriteTimeoutMs,
                        commandNonce,
                        signal: controller.signal,
                    },
                );
                if (!isCurrentSend()) return;
                if (result.status === "Rejected") {
                    lastSendFeedback = {
                        target: targetEmail,
                        kind: "Rejected",
                        text: "Could not send a verification code for this invitation and email address. Wait before trying again, check that the address is valid, or confirm the invitation is still active.",
                    };
                    return;
                }
                if (result.cooldownRemainingMillis > 0) {
                    invitationCooldownUntil = Date.now() + result.cooldownRemainingMillis;
                }
                let text;
                if (result.status === "Submitted") {
                    text = `Verification code submitted to the mail server (delivery is not guaranteed). Enter the 8-digit code when it arrives. Expires at ${result.expiresAt}.`;
                } else if (result.status === "DeliveryRejected") {
                    text = `A verification code was issued, but the email could not be sent. If this code arrives, you can enter it below (expires at ${result.expiresAt}). Wait for the cooldown to end before requesting a new code.`;
                } else {
                    text = `A verification code was issued, but mail delivery could not be confirmed. Check your inbox and enter the code if it arrives (expires at ${result.expiresAt}), or wait for the cooldown to resend.`;
                }
                lastSendFeedback = {
                    target: targetEmail,
                    kind: result.status,
                    text,
                };
                if (fields.currentNormalizedEmail() === targetEmail && fields.codeEditRevision === sendCodeEditRevision) {
                    fields.clearEmailCode();
                }
            } catch (error) {
                if (!isCurrentSend()) return;
                if (error?.httpStatus === 426 || error?.protocolMismatch) {
                    gate.cleanup?.();
                    form.remove();
                    handleVersionOrReleaseConflict(error.message);
                    return;
                }
                if (error?.notSent === true) {
                    lastSendFeedback = {
                        target: targetEmail,
                        kind: "notSent",
                        text: error.message,
                    };
                    return;
                }
                if (isConfirmedNotAppliedError(error)) {
                    if (error.errorCode === "EMAIL_VERIFICATION_DISABLED") {
                        emailVerificationEnabled = false;
                        lastSendFeedback = null;
                        fields.clearEmailCode();
                        updatePreviewMeta();
                        fields.updateEmail();
                        setCodeStatus("", false);
                        setGateMessage(
                            gate,
                            "Email verification is unavailable. Clear the email field to register without an email address.",
                            true,
                        );
                        return;
                    }
                    lastSendFeedback = {
                        target: targetEmail,
                        kind: "NotApplied",
                        text: emailCodeNotAppliedMessage(error),
                    };
                    return;
                }
                // Disconnect, timeout, 5xx, invalid 200, or unknown effect. Never auto-retry; keep code input usable.
                const diagnostic = error instanceof DisplayError ? error.message
                    : withDiagnostic("Could not confirm whether a verification code was sent.", error).message;
                lastSendFeedback = {
                    target: targetEmail,
                    kind: "Unconfirmed",
                    text: `${diagnostic}\nDo not resend immediately. If a code arrives, you can enter it below. Wait before manually requesting another code.`,
                };
            } finally {
                if (gate.sendController === controller) {
                    gate.sendController = null;
                    if (!formDisposed && view === gate) syncInvitationControls();
                }
            }
        })();
    });

    form.addEventListener("submit", (event) => {
        event.preventDefault();
        if (!ownsForm() || gate.busy || gate.sendController) return;

        const username = fields.updateUsername();
        if (!username) {
            setGateMessage(gate, "Enter a valid username (1–64 ASCII characters, not a UUID or email).", true);
            fields.usernameInput.focus();
            return;
        }
        const emailResult = fields.updateEmail();
        if (!emailResult.ok) {
            setGateMessage(gate, "Enter a valid email address (up to 254 characters), or leave it blank.", true);
            fields.emailInput.focus();
            return;
        }
        let emailCode = null;
        if (emailResult.value !== null) {
            if (!emailVerificationEnabled) {
                setGateMessage(
                    gate,
                    "Email verification is unavailable. Clear the email field to register without an email address.",
                    true,
                );
                fields.emailInput.focus();
                return;
            }
            emailCode = fields.updateEmailCode();
            if (!emailCode) {
                setGateMessage(
                    gate,
                    "Enter the 8-digit verification code sent to this email address (including leading zeros).",
                    true,
                );
                fields.emailCodeInput.focus();
                return;
            }
        } else {
            // Never carry a stale verification code when registering without an email address.
            fields.clearEmailCode();
        }
        const displayName = fields.updateDisplayName();
        if (displayName === null) {
            setGateMessage(gate, "Enter a valid display name without control characters.", true);
            fields.displayNameInput.focus();
            return;
        }
        const password = fields.passwordInput.value;
        if (!fields.updatePassword()) {
            setGateMessage(gate, "Password must be 12–1024 characters and not blank.", true);
            fields.passwordInput.focus();
            return;
        }

        const payload = { token: activeToken, username, displayName, password };
        if (emailResult.value !== null) {
            payload.email = emailResult.value;
            payload.emailCode = emailCode;
        }
        // Generate exactly one nonce per explicit submission; any transparent keep-alive replay reuses this header.
        let commandNonce;
        try {
            commandNonce = createCommandNonce();
        } catch (err) {
            setGateMessage(gate, err instanceof DisplayError ? err.message : "Could not prepare request.", true);
            return;
        }
        gate.acceptInFlight = true;

        void submitWith(gate, async () => {
            let accepted;
            try {
                gate.syncControls();
                accepted = await post(
                    "invitations/accept",
                    payload,
                    invitationAcceptFailure,
                    {
                        timeoutMs: invitationWriteTimeoutMs,
                        commandNonce,
                    },
                );
            } catch (error) {
                if (!ownsForm()) return;
                if (error?.httpStatus === 426 || error?.protocolMismatch) {
                    gate.cleanup?.();
                    form.remove();
                    handleVersionOrReleaseConflict(error.message);
                    return;
                }
                if (error?.notSent === true) {
                    throw error;
                }
                if (isConfirmedNotAppliedError(error)) {
                    if (error.errorCode === "EMAIL_VERIFICATION_DISABLED") {
                        emailVerificationEnabled = false;
                        lastSendFeedback = null;
                        fields.clearEmailCode();
                        updatePreviewMeta();
                        fields.updateEmail();
                        setCodeStatus("", false);
                        syncInvitationControls();
                        throw new DisplayError(acceptNotAppliedMessage(error), {
                            httpStatus: error.httpStatus,
                            requestId: error.requestId,
                            errorCode: error.errorCode,
                            effect: error.effect,
                        });
                    }
                    if (error.errorCode === "INVALID_INVITATION") {
                        invitationToken = null;
                        invitationResultUnconfirmed = false;
                        renderGate(null, "This invitation is invalid, expired, or already used.", {
                            isError: true,
                            retry: leave,
                            retryLabel: "Open Kodex",
                        });
                        return;
                    }
                    if (error.errorCode === "FORBIDDEN") {
                        let currentStatus;
                        try {
                            currentStatus = await session(true);
                        } catch (probeError) {
                            if (!ownsForm()) return;
                            if (probeError?.httpStatus === 426 || probeError?.protocolMismatch) {
                                gate.cleanup?.();
                                form.remove();
                                handleVersionOrReleaseConflict(probeError.message);
                                return;
                            }
                            throw error;
                        }
                        if (!ownsForm()) return;
                        if (currentStatus.releaseMismatch || currentStatus.releaseState === "proof-failed") {
                            gate.cleanup?.();
                            form.remove();
                            handleVersionOrReleaseConflict(
                                currentStatus.releaseDiagnostic,
                                currentStatus.releaseMismatch || currentStatus.protocolMismatch,
                            );
                            return;
                        }
                        if (currentStatus.authenticated) {
                            gate.cleanup?.();
                            form.remove();
                            if (currentStatus.protocolMismatch) {
                                handleVersionOrReleaseConflict(currentStatus.protocolDiagnostic);
                                return;
                            }
                            renderSignedInInvitationGate(currentStatus.identity, preview);
                            return;
                        }
                        throw new DisplayError(acceptNotAppliedMessage(error), {
                            httpStatus: error.httpStatus,
                            requestId: error.requestId,
                            errorCode: error.errorCode,
                            effect: error.effect,
                        });
                    }
                    throw new DisplayError(acceptNotAppliedMessage(error), {
                        httpStatus: error.httpStatus,
                        requestId: error.requestId,
                        errorCode: error.errorCode,
                        effect: error.effect,
                    });
                }
                // Case 3: disconnect, timeout, 5xx, bad 200, or unknown effect.
                // Immediately unmount form and wipe sensitive fields; retain token only in memory for explicit AU01+AU14 check.
                invitationResultUnconfirmed = true;
                advanceAuthGeneration();
                const diagnostic = error instanceof DisplayError ? error.message
                    : withDiagnostic("Could not confirm invitation registration.", error).message;
                renderUnconfirmedInviteGate([
                    diagnostic,
                    "The registration request may or may not have completed. Check your current session and invitation status before retrying, or try signing in with the username or email you chose.",
                ].filter(Boolean).join("\n"));
                return;
            } finally {
                gate.acceptInFlight = false;
            }
            if (!ownsForm()) return;
            if (accepted.status === "Rejected") {
                throw new DisplayError(
                    "The account could not be created from the details submitted in your last registration attempt. Check your username, email, verification code, display name, password, and invitation status, then try again.",
                    { httpStatus: 200, effect: "not_applied" },
                );
            }
            // Case 2: valid 200 Accepted with authenticated session. Immediately unmount form and wipe sensitive fields and token.
            enterAcceptedConfirmation(accepted.session);
        }, "Creating account…");
    });
}

async function showInvitation(gen, status) {
    const leave = () => {
        invitationToken = null;
        invitationResultUnconfirmed = false;
        return probe(true);
    };
    if (invitationResultUnconfirmed) {
        renderUnconfirmedInviteGate(
            "A previous registration attempt has an unconfirmed result. Check your current session and invitation status before retrying, or sign in with the username or email you chose.",
        );
        return;
    }
    if (!invitationToken) {
        renderGate(null, missingInvitationTokenMessage(), { isError: true, retry: leave, retryLabel: "Open Kodex" });
        return;
    }
    const preview = await post("invitations/lookup", { token: invitationToken }, invitationLookupFailure);
    if (gen !== authGeneration) return;
    if (!validInvitationPreview(preview)) {
        throw new DisplayError("The invitation lookup returned an invalid response.", { invalidResponse: true });
    }
    if (status.authenticated) {
        renderSignedInInvitationGate(status.identity, preview);
        return;
    }
    renderInvitationForm(gen, preview);
}

async function confirmedLogin(result, {
    announce = true,
    onUnauthenticated = null,
    onMismatch = null,
    onTemporaryError = null,
} = {}) {
    if (result?.authenticated !== true) throw new DisplayError("Sign-in response did not confirm authentication.");
    const expectedIdentity = sessionIdentity(result);
    pendingQuestion = null;
    if (announce) announceSessionChange();
    const gen = advanceAuthGeneration();
    pendingHandoff = null;
    cancelSpeculativeFonts();
    let status;
    try {
        status = await session(true);
    } catch (error) {
        if (gen !== authGeneration) return;
        if (error?.httpStatus === 426 || error?.protocolMismatch) {
            handleVersionOrReleaseConflict(error.message);
            return;
        }
        if (error instanceof TemporarySessionError) {
            requestUpdateCheck();
            if (onTemporaryError) {
                onTemporaryError(error, expectedIdentity);
                return;
            }
        }
        throw error;
    }
    if (gen !== authGeneration) return;
    checkQuestionIdentity(status.authenticated ? status.identity : null);
    if (status.releaseMismatch || status.releaseState === "proof-failed") {
        handleVersionOrReleaseConflict(status.releaseDiagnostic, status.releaseMismatch || status.protocolMismatch);
        return;
    }
    if (!status.authenticated) {
        if (onUnauthenticated) {
            onUnauthenticated(status, expectedIdentity);
            return;
        }
        throw new DisplayError([
            "Sign-in could not be confirmed. Make sure cookies are enabled and try again.",
            status.diagnostic,
        ].filter(Boolean).join("\n"));
    }
    if (!sameIdentity(status.identity, expectedIdentity)) {
        pendingQuestion = null;
        if (onMismatch) {
            onMismatch(status, expectedIdentity);
            return;
        }
        return probe(false, "The signed-in account changed. Check your account before continuing.");
    }
    if (status.protocolMismatch) {
        handleVersionOrReleaseConflict(status.protocolDiagnostic);
        return;
    }
    issueHandoffAndAdmit(gen, status);
}

const passwordFailure = (status) => status === 401 ? "The username, email, or password is incorrect."
    : status === 429 ? "Too many attempts. Try again later."
    : status === 503 ? "Authentication service is busy. Try again shortly."
    : "Password sign-in failed.";
const passkeyFailure = () => "Passkey sign-in failed. Try again or use your password.";

async function getPasskey({ mediation, signal } = {}) {
    const options = await post("passkey/login/options", undefined, passkeyFailure);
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
    roleNotice = false,
    retry = () => probe(true),
    retryLabel = "Check session again",
    secondaryRetry = null,
    secondaryLabel = null,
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
    setGateMessage(gate, message, isError, roleNotice);
    find("device-note").hidden = !deviceCode || !status || status.authenticated;
    const retryButton = find("auth-retry");
    retryButton.hidden = !retry;
    retryButton.textContent = retryLabel;
    retryButton.addEventListener("click", () => {
        gate.cancelSessionRetry?.();
        return submitWith(gate, retry);
    });
    if (secondaryRetry && secondaryLabel) {
        const secondaryButton = document.createElement("button");
        secondaryButton.type = "button";
        secondaryButton.textContent = secondaryLabel;
        secondaryButton.addEventListener("click", () => {
            gate.cancelSessionRetry?.();
            return submitWith(gate, secondaryRetry);
        });
        card.append(secondaryButton);
    }

    if (status && !status.authenticated) {
        const password = find("password-login");
        const passkey = find("passkey-login");
        password.hidden = false;
        passkey.hidden = status.passkey_available !== true || !supportedPasskeys();

        password.addEventListener("submit", (event) => {
            event.preventDefault();
            if (view !== gate || gate.busy) return;
            const loginInput = password.elements.namedItem("login");
            const passwordInput = password.elements.namedItem("password");
            const login = loginInput?.value ?? "";
            const secret = passwordInput?.value ?? "";
            if (trimOuterAsciiSpaces(login).length === 0) {
                setGateMessage(gate, "Enter your username or email address.", true);
                loginInput?.focus?.();
                return;
            }
            void submitWith(gate, async () => {
                try {
                    await confirmedLogin(await post("login/password", { login, password: secret }, passwordFailure));
                } catch (error) {
                    if (view === gate && (error?.httpStatus === 426 || error?.protocolMismatch)) {
                        handleVersionOrReleaseConflict(error.message);
                        return;
                    }
                    throw error;
                }
            });
        });
        passkey.addEventListener("click", () => submitWith(gate, async () => {
            try {
                const assertion = await getPasskey();
                if (!assertion) throw new DisplayError("No passkey was selected.");
                await verifyPasskey(assertion);
            } catch (error) {
                if (view === gate && (error?.httpStatus === 426 || error?.protocolMismatch)) {
                    handleVersionOrReleaseConflict(error.message);
                    return;
                }
                throw error;
            }
        }));
    }
    shell.append(card);
    shell.hidden = false;
    invalidateNavigationLock();
    projectRendererRecovery();
    bootGuard?.markGateVisible?.();
    scheduleVersionPoll();
    if (!find("passkey-login").hidden) void conditionalPasskey(gate);
    return gate;
}

async function probe(useExistingSession, notice, isError = false, retryDelay = 1_000, options = {}) {
    const {
        dropNoticeIfAuthenticated = false,
        announceIfUnauthenticated = false,
    } = options;
    if (shellManifest.corrupted) {
        const diagnostic = "Kodex shell manifest is invalid. Reload to continue.";
        if (!bootGuard?.recoverOnce?.("corrupted-manifest", diagnostic)) {
            handleVersionOrReleaseConflict(diagnostic);
        }
        return;
    }
    if (invitationResultUnconfirmed) {
        renderUnconfirmedInviteGate(
            [
                notice,
                "A previous registration attempt has an unconfirmed result. Check your current session and invitation status before retrying, or sign in with the username or email you chose.",
            ].filter(Boolean).join("\n"),
            true,
        );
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
        // Re-read the waiter after every probe. A revocation during the await may have detached its exit.
        if (signInWaiter?.workspaceExit && (!status.authenticated || !sameSubject(signInWaiter.workspaceExit, status.identity))) {
            signInWaiter.workspaceExit = null;
        }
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
            const roleNotice = workspaceRoleNotice(status.identity);
            const authenticatedNotice = dropNoticeIfAuthenticated
                ? "A browser session is available."
                : (notice || "A browser session is available.");
            renderGate(status, roleNotice ?? authenticatedNotice, {
                isError: roleNotice || dropNoticeIfAuthenticated ? false : isError,
                roleNotice: roleNotice !== null,
                retry: () => probe(true),
                retryLabel: "Continue to Kodex",
                continuePending: true,
                keepQuestion: true,
            });
        } else {
            cancelSpeculativeFonts();
            if (announceIfUnauthenticated) announceSessionChange();
            renderGate(status, [notice, status.diagnostic].filter(Boolean).join("\n"), { isError });
        }
    } catch (error) {
        if (gen !== authGeneration) return;
        cancelSpeculativeFonts();
        if (error?.httpStatus === 426 || error?.protocolMismatch) {
            handleVersionOrReleaseConflict([notice, error.message].filter(Boolean).join("\n"));
            return;
        }
        if (invitationToken !== null && isConfirmedNotAppliedError(error) && error.errorCode === "INVALID_INVITATION") {
            invitationToken = null;
            invitationResultUnconfirmed = false;
            renderGate(null, [notice, error.message].filter(Boolean).join("\n"), {
                isError: true,
                retry: () => probe(true),
                retryLabel: "Open Kodex",
            });
            return;
        }
        const gate = renderGate(null, [notice, error instanceof DisplayError ? error.message
            : withDiagnostic("Could not reach the Kodex backend.", error).message].filter(Boolean).join("\n"), {
            isError: true,
            retry: () => probe(useExistingSession, notice, isError, 1_000, options),
            keepQuestion: error instanceof TemporarySessionError,
        });
        if (error instanceof TemporarySessionError) {
            requestUpdateCheck();
            const wake = () => {
                gate.cancelSessionRetry?.();
                if (view === gate && gen === authGeneration) {
                    void submitWith(gate, () =>
                        probe(useExistingSession, notice, isError, Math.min(retryDelay * 2, 15_000), options));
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
    await post("logout", undefined, () => "Sign-out request failed.", { readJson: false });
    announceSessionChange();
}

function invalidateWorkspaceIdentity(diagnostic) {
    if (signInWaiter) signInWaiter.workspaceExit = null;
    withdrawRoleNotice();
    pendingQuestion = null;
    if (signingOut || expiryCover) return;
    if (view?.onSessionChanged) {
        view.onSessionChanged(diagnostic);
        return;
    }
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
                const roleChanged = identityChanged && !conflict && sameSubject(status.identity, activeIdentity);
                try {
                    revokeActiveWorkspace();
                } finally {
                    notify?.(identityChanged ? "Account, role or backend changed." : status.diagnostic || "Session expired.",
                        roleChanged ? "role-changed" : identityChanged ? "identity-changed" : "unauthenticated");
                }
                return;
            }
            hideBfCacheVeil();
            if (!current()) return;
            if (!conflict) {
                hooks.onBfCacheResume?.("ok");
                reconcileUpdate({ wake: true });
                triggerVersionPollRecheck();
                return;
            }
            if (!status.protocolMismatch) {
                showUpdateBanner(status.releaseDiagnostic ||
                    "A newer version of Kodex is available. Save or finish editing, then reload when ready.");
                reconcileUpdate({ conflict: status.releaseMismatch, wake: true });
                scheduleVersionPoll();
                hooks.onBfCacheResume?.("release-mismatch");
                return;
            }
            revokePasskeyAndSlot();
            if (acceptWorkspaceUpgrade()) {
                hooks.onWorkspaceUpgrade?.();
            } else {
                showUpdateBanner(status.protocolDiagnostic ||
                    "Cloud backend protocol changed. Save or finish editing, then reload when ready.");
                reconcileUpdate({ conflict: true, wake: true });
            }
            scheduleVersionPoll();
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
                if (acceptWorkspaceUpgrade()) {
                    hooks.onWorkspaceUpgrade?.();
                } else {
                    showUpdateBanner(text);
                    reconcileUpdate({ conflict: true, wake: true });
                }
                scheduleVersionPoll();
                hooks.onBfCacheResume?.("protocol-mismatch");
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
    withdrawRoleNotice();
    cancelVersionPoll();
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
    view?.clearTransientInputs?.();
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
    if (invitationResultUnconfirmed) {
        if (!view || view.busy || !view.card?.querySelector?.("#auth-retry") ||
            view.card.querySelector("#invite-registration")) {
            renderUnconfirmedInviteGate(
                "The registration request was interrupted before a result was confirmed. Check your current session and invitation status before retrying, or sign in with the username or email you chose.",
            );
        }
        return;
    }
    if (handedOffToKotlin) {
        if (signInWaiter) {
            void probe(false);
        } else {
            kotlinResumeHook?.();
            reconcileUpdate({ wake: true });
            triggerVersionPollRecheck();
        }
        return;
    }
    void probe(!continueGatePending);
}

globalThis.addEventListener?.("pagehide", handlePageHide);
globalThis.addEventListener?.("authRevocation", () => invalidateWorkspaceIdentity("Session revoked."));
globalThis.addEventListener?.("pageshow", handlePageShow);
globalThis.addEventListener?.("offline", () => {
    cancelVersionPoll();
    cancelUpdateCheck(true);
});
globalThis.addEventListener?.("online", () => {
    reconcileUpdate({ wake: true });
    triggerVersionPollRecheck();
});
document.addEventListener?.("visibilitychange", () => {
    if (document.visibilityState === "visible") {
        if (!pageHidden && workspaceActive && !signingOut && !expiryCover) {
            void recheckActiveWorkspaceAfterBfCache();
        } else if (!pageHidden && !signingOut && !expiryCover) {
            triggerVersionPollRecheck();
        }
        if (pushAdmitted()) pushListener?.refresh();
        requestFrame();
        reconcileUpdate({ wake: true });
    } else {
        captureHiddenFrame();
        cancelVersionPoll();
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
        if (isProductionManifest || typeof protocol !== "string") return;
        const trimmed = protocol.trim();
        if (!protocolVersionPattern.test(trimmed)) return;
        if (developmentProtocol && developmentProtocol !== trimmed) return;
        developmentProtocol = trimmed;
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
        provenUpdateTarget = null;
        signingOut = true;
        revokeWorkspaceFrame(true);
        cancelVersionPoll();
        cancelUpdateCheck(true);
        invalidateNavigationLock();
        hideUpdateBanner();
        revokePasskeyAndSlot();
    },
    onSessionRevoked: (interruptedBeforeMount = false, message = null) => {
        if (workspaceActive) revokeActiveWorkspace(message);
        else {
            if (expiryCover && typeof message === "string" && message.length > 0) {
                showBfCacheVeil(message);
            }
            revokeSessionUi({ keepQuestion: interruptedBeforeMount });
        }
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
            provenUpdateTarget = null;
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
            provenUpdateTarget = null;
            signingOut = false;
            if (!expiryCover) hideBfCacheVeil();
            if (rendererFailure) {
                recoverySaveState = "no-workspace";
            }
        }
        projectRendererRecovery();
        scheduleVersionPoll();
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
        provenUpdateTarget = null;
        revokeWorkspaceFrame(true);
        cancelVersionPoll();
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
    waitForSignIn: (reason, isError, clearNoticeIfAuthenticated = false, announceIfUnauthenticated = false, workspaceExit = null) => {
        if (!signInWaiter) {
            provenUpdateTarget = null;
            cancelVersionPoll();
            cancelUpdateCheck();
            invalidateNavigationLock();
            hideUpdateBanner();
            let resolve;
            const promise = new Promise((continueApp) => { resolve = continueApp; });
            signInWaiter = { resolve, promise, workspaceExit: parseWorkspaceExit(workspaceExit) };
            workspaceActive = false;
            workspaceHooks = null;
            workspaceUpgradeRequired = false;
            deferredSaveFailure = null;
            signingOut = false;
            renderGate(null, "Checking Kodex session…", { retry: null, keepQuestion: true });
            if (expiryCover) releaseExpiryCover();
            else hideBfCacheVeil({ admit: false });
            const alert = isError === undefined ? Boolean(reason) : Boolean(isError);
            void probe(false, reason || "", alert, 1_000, {
                dropNoticeIfAuthenticated: clearNoticeIfAuthenticated === true,
                announceIfUnauthenticated: announceIfUnauthenticated === true,
            });
        }
        return signInWaiter.promise;
    },
};

bootGuard?.showLoading?.("Checking Kodex session…");
void probe(true);
