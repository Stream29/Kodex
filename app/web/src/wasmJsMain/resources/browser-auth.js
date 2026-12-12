// Resolve all public paths against this packaged asset, not against query parameters or <base>.
const base = new URL("./", import.meta.url);
const shell = document.querySelector("#kodex-gate");
const template = document.querySelector("#kodex-gate-template");
const app = document.querySelector("#kodex-app");
const requestedCodes = new URL(location.href).searchParams.getAll("device");
const deviceCode = requestedCodes.length === 1 &&
    /^[A-Z0-9]{4}-[A-Z0-9]{4}$/.test(requestedCodes[0])
    ? requestedCodes[0] : null;

let hostManaged = false;
let browserAuthenticated = false;
let appLoad;
let signInWaiter;
let view;
let registering = false;

class DisplayError extends Error {}
class TemporarySessionError extends DisplayError {}

const temporarySessionStatus = (status) => status === 502 || status === 503 || status === 504;
const temporaryFetchError = (error) => ["TypeError", "TimeoutError", "AbortError"].includes(error?.name);

const maxAuthResponseBytes = 65_536;
const secretFields = /^(?:authorization|proxy[-_]?authorization|(?:set[-_])?cookie|kodex_(?:desktop_)?session|(?:[a-z]+[-_])*(?:password|token|secret)|(?:access|refresh|device|enrollment|client|id|bearer|api)token|(?:client|cookie)secret|api[-_]?key|(?:authorization|bootstrap|device|user)[-_]?code|(?:pkce[-_]?)?code[-_]?verifier|challenge|credential|rawId|clientDataJSON|attestationObject|authenticatorData|signature|userHandle)$/i;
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
    return new DisplayError(`${title}\n${error instanceof DisplayError ? error.message : errorDiagnostic(error, secrets)}`);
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

async function readAuthJson(response, sampleProxy = false) {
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
                if (size > maxAuthResponseBytes) throw new DisplayError(`Auth response exceeds ${maxAuthResponseBytes} bytes.`);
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

async function authRequest(path, body, failureMessage, { readJson = true, sessionProbe = false, workspace = false } = {}) {
    const url = new URL(`api/v1/auth/${path}`, base);
    const post = body !== undefined;
    const secrets = new Set();
    secretValues(body, secrets);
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
            headers: post ? { "Accept": "application/json", "Content-Type": "application/json" }
                : { "Accept": "application/json" },
            body: post ? JSON.stringify(body) : undefined,
            signal: AbortSignal.timeout?.(sessionProbe ? 15_000 : 10_000),
        });
    } catch (error) {
        const diagnostic = withDiagnostic(`${failureMessage()}\n${url.pathname}: request failed`, error, secrets);
        if (sessionProbe && temporaryFetchError(error)) throw new TemporarySessionError(diagnostic.message);
        throw diagnostic;
    }

    if (response.ok && !readJson && !sessionProbe) {
        // The response has no result the caller needs, but release the body.
        void response.body?.cancel().catch(() => {});
        return;
    }
    const requestId = response.headers.get("X-Request-Id");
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
            return { authenticated: false, hostAuthenticationRejected: hostManaged, diagnostic };
        }
        if (sessionProbe && (temporarySessionStatus(response.status) || (response.ok && temporaryFetchError(error)))) {
            throw new TemporarySessionError(diagnostic);
        }
        throw new DisplayError(diagnostic);
    }
    secretValues(result, secrets);
    const detail = result == null ? "" : typeof result === "object" && !Array.isArray(result)
        ? responseDiagnostic(result, secrets) : "Expected a JSON object in the auth response.";
    if (sessionProbe) {
        // Desktop owns reauthentication even when its session probe is rejected.
        const desktop = result?.hostManagedAuth === true || result?.host_managed_auth === true;
        if (desktop) {
            hostManaged = true;
            if (!workspace && response.ok) return { hostManaged: true };
        }
        if (response.status === 401) {
            return {
                ...result, authenticated: false,
                hostAuthenticationRejected: hostManaged,
                diagnostic: describe(detail),
            };
        }
        if (response.ok && typeof result?.authenticated === "boolean") {
            if (workspace && result.authenticated &&
                (typeof result.business_protocol !== "string" || !result.business_protocol.trim())) {
                throw new DisplayError(describe("Invalid session response: 'business_protocol' must be a non-empty string."));
            }
            if (workspace && result.authenticated && result.token_label != null && typeof result.token_label !== "string") {
                throw new DisplayError(describe("Invalid session response: 'token_label' must be a string or null."));
            }
            return {
                ...result,
                hostAuthenticationRejected: hostManaged && !result.authenticated,
                diagnostic: result.authenticated ? result.diagnostic
                    : hostManaged || detail ? describe(detail) : undefined,
            };
        }
        if (response.ok) throw new DisplayError(describe("Invalid session response: 'authenticated' must be a boolean."));
    } else if (response.ok) {
        if ((path === "login" || path === "login/password" || path === "passkey/login/verify") &&
            result?.authenticated !== true) {
            throw new DisplayError(describe(["Sign-in response did not confirm authentication.", detail].filter(Boolean).join("\n")));
        }
        return result;
    }
    if (sessionProbe && temporarySessionStatus(response.status)) throw new TemporarySessionError(describe(detail));
    throw new DisplayError(describe(detail));
}

function session(workspace = false) {
    return authRequest("session", undefined, () => "Could not check the Kodex session.", { sessionProbe: true, workspace });
}

function publicBackendUrl(value) {
    if (typeof value !== "string" || /[\u0000-\u0020\u007f?#@\\]/.test(value) || !/^https?:\/\//.test(value)) return null;
    try { return new URL(value).hostname ? value : null; } catch { return null; }
}

async function workspaceSession() {
    try {
        const status = await session(true);
        return {
            authenticated: status.authenticated,
            protocol: status.authenticated ? status.business_protocol : "",
            tokenLabel: status.authenticated ? (status.token_label ?? null) : null,
            hostManaged,
            transientUnavailable: false,
            hostAuthenticationRejected: status.hostAuthenticationRejected === true,
            backendUrl: hostManaged ? publicBackendUrl(status.backend_url) : null,
            failure: hostManaged && !status.authenticated ? status.diagnostic : null,
        };
    } catch (error) {
        return {
            authenticated: false, protocol: "", tokenLabel: null, backendUrl: null,
            hostManaged, hostAuthenticationRejected: false,
            transientUnavailable: error instanceof TemporarySessionError,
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
    if (!browserAuthenticated) throw new DisplayError("Sign in to this browser before registering a passkey.");
    if (!supportedPasskeys()) throw new DisplayError("Passkeys are unavailable in this browser or on this origin.");
    if (typeof label !== "string" || !label.trim() || label.trim().length > 128) {
        throw new DisplayError("Use a passkey label of 1–128 characters.");
    }
    if (registering) throw new DisplayError("Passkey registration is already in progress.");
    const failureMessage = (status) => ({
        401: "Your session expired. Sign in again before registering a passkey.",
        403: "This origin or session is not allowed to register passkeys.",
        409: "Set up the administrator account before registering a passkey.",
    }[status] ?? "Could not register a passkey.");
    registering = true;
    let options;
    try {
        options = await post("passkey/register/options", { label: label.trim() }, failureMessage);
        const credential = await navigator.credentials.create({ publicKey: credentialOptions(options, true) });
        if (!credential) throw new DisplayError("No passkey was created.");
        await post("passkey/register/verify", { challenge: options.challenge, credential: credentialJson(credential) },
            failureMessage, { readJson: false });
    } catch (error) {
        if (error instanceof DisplayError) throw error;
        const secrets = new Set();
        secretValues(options, secrets);
        throw withDiagnostic(error?.name === "NotAllowedError" ? "Passkey registration was canceled or timed out."
            : "Could not register a passkey.", error, secrets);
    } finally {
        registering = false;
    }
}

function removeGate() {
    view?.cancelSessionRetry?.();
    view?.conditional?.abort();
    view = undefined;
    shell.replaceChildren();
    shell.hidden = true;
}

function openApp(status) {
    hostManaged ||= status.hostManaged === true;
    removeGate();
    if (!hostManaged && deviceCode) {
        const approval = new URL("auth/device", base);
        approval.searchParams.set("user_code", deviceCode);
        location.replace(approval);
        return;
    }
    if (!hostManaged) {
        browserAuthenticated = true;
        globalThis.kodexRegisterPasskey = registerPasskey;
    }
    app.hidden = false;
    if (signInWaiter) {
        const waiter = signInWaiter;
        signInWaiter = undefined;
        waiter.resolve(null);
        return;
    }
    appLoad ??= import(new URL(app.dataset.module, base).href).then(async (module) => {
        const entry = module?.["app-web"] ?? module?.default ?? globalThis["app-web"];
        if (entry && typeof entry.then === "function") await entry;
    }).catch((error) => {
        app.hidden = true;
        app.replaceChildren();
        renderGate(null, withDiagnostic("Could not start Kodex Web.", error).message, {
            isError: true, retry: () => location.reload(), retryLabel: "Reload page",
        });
    });
}

function setGateMessage(gate, text, isError = false) {
    gate.message.setAttribute("role", isError ? "alert" : "status");
    gate.message.textContent = text;
}

function submitWith(gate, operation) {
    if (gate.busy) return;
    gate.busy = true;
    gate.conditional?.abort();
    setGateMessage(gate, "");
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
        }
    })();
}

async function confirmedLogin(result) {
    if (result?.authenticated !== true) throw new DisplayError("Sign-in response did not confirm authentication.");
    const status = await session();
    if (!status.hostManaged && !status.authenticated) {
        throw new DisplayError([
            "Sign-in could not be confirmed. Make sure cookies are enabled and try again.",
            status.diagnostic,
        ].filter(Boolean).join("\n"));
    }
    openApp(status);
}

const passwordFailure = (status) => status === 401 ? "The username or password is incorrect." : "Password sign-in failed.";
const passkeyFailure = () => "Passkey sign-in failed. Try again or use your password.";

async function getPasskey({ mediation, signal } = {}) {
    const options = await post("passkey/login/options", {}, passkeyFailure);
    if (signal?.aborted) return null;
    try {
        const credential = await navigator.credentials.get({ publicKey: credentialOptions(options, false), mediation, signal });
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
    }
}

function renderGate(status, message = "", { isError = false, retry = () => probe(true), retryLabel = "Check session again" } = {}) {
    removeGate();
    browserAuthenticated = false;
    delete globalThis.kodexRegisterPasskey;
    app.hidden = true;
    const card = template.content.firstElementChild.cloneNode(true);
    const find = (id) => card.querySelector(`#${id}`);
    const gate = view = { card, message: find("auth-message"), busy: false };
    if (!status || status.authenticated) find("auth-title").textContent = "Kodex Web";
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
        const setup = find("admin-setup");
        const token = find("token-login");
        const passkey = find("passkey-login");
        password.hidden = status.setup_required === true;
        setup.hidden = !password.hidden;
        find("token-fallback").hidden = false;
        passkey.hidden = password.hidden || status.passkey_available !== true || !supportedPasskeys();
        if (!setup.hidden) find("auth-title").textContent = "Set up Kodex";

        password.addEventListener("submit", (event) => {
            event.preventDefault();
            const body = Object.fromEntries(new FormData(password));
            void submitWith(gate, async () => confirmedLogin(await post("login/password", body, passwordFailure)));
        });
        setup.addEventListener("submit", (event) => {
            event.preventDefault();
            const { bootstrap_code, username, password } = Object.fromEntries(new FormData(setup));
            void submitWith(gate, async () => {
                let needsSignIn = false;
                try {
                    await post("setup", { bootstrap_code, username, password }, (status) => {
                        needsSignIn = status === 409;
                        return status === 401 ? "The bootstrap code was not accepted."
                            : "Could not set up Kodex. Use a username without spaces and a password of 12–1024 characters.";
                    }, { readJson: false });
                } catch (error) {
                    if (!needsSignIn) throw error;
                    return probe(true, withDiagnostic("Kodex is already set up. Sign in to continue.", error).message);
                }
                try {
                    await confirmedLogin(await post("login/password", { username, password }, passwordFailure));
                } catch (error) {
                    await probe(true, withDiagnostic("Setup completed. Sign in to continue.", error).message, true);
                }
            });
        });
        token.addEventListener("submit", (event) => {
            event.preventDefault();
            const value = token.elements.namedItem("token").value.trim();
            void submitWith(gate, async () => {
                if (!value) throw new DisplayError("Enter a device token.");
                await confirmedLogin(await post("login", { token: value }, () => "The device token was not accepted."));
            });
        });
        passkey.addEventListener("click", () => submitWith(gate, async () => {
            const assertion = await getPasskey();
            if (!assertion) throw new DisplayError("No passkey was selected.");
            await verifyPasskey(assertion);
        }));
    }
    shell.append(card);
    shell.hidden = false;
    if (!find("passkey-login").hidden) void conditionalPasskey(gate);
    return gate;
}

async function probe(useExistingSession, notice, isError = false, retryDelay = 1_000) {
    try {
        const status = await session();
        if (status.hostManaged || (status.authenticated && useExistingSession)) openApp(status);
        else if (status.authenticated) renderGate(status, notice || "A browser session is available.", {
            isError, retryLabel: "Continue to Kodex",
        });
        else renderGate(status, [notice, status.diagnostic].filter(Boolean).join("\n"), { isError });
    } catch (error) {
        const gate = renderGate(null, [notice, error instanceof DisplayError ? error.message
            : withDiagnostic("Could not reach the Kodex backend.", error).message].filter(Boolean).join("\n"), {
            isError: true, retry: () => probe(true, notice, isError),
        });
        if (error instanceof TemporarySessionError) {
            const wake = () => {
                gate.cancelSessionRetry();
                if (view === gate) void submitWith(gate, () =>
                    probe(useExistingSession, notice, isError, Math.min(retryDelay * 2, 15_000)));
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

// Kotlin awaits this on a confirmed browser sign-out or session rejection. Resume the already
// loaded app only once, after an intentional sign-in/session check; never automatically reload.
globalThis.kodexBrowserAuth = {
    baseUrl: base.href.slice(0, -1),
    isHostManaged: () => hostManaged,
    diagnosticText,
    workspaceSession,
    signOut: async () => {
        if (hostManaged || !browserAuthenticated) throw new DisplayError("Browser sign-out is unavailable.");
        await post("logout", {}, () => "Sign-out request failed.", { readJson: false });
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
        if (hostManaged) return Promise.resolve(null);
        if (!signInWaiter) {
            let resolve;
            const promise = new Promise((continueApp) => { resolve = continueApp; });
            signInWaiter = { resolve, promise };
            renderGate(null, "Checking Kodex session…", { retry: null });
            void probe(false, reason || "", Boolean(reason));
        }
        return signInWaiter.promise;
    },
};

void probe(true);
