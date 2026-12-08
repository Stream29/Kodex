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

async function authRequest(path, body, failureMessage, { readJson = true, sessionProbe = false } = {}) {
    const url = new URL(`api/v1/auth/${path}`, base);
    const post = body !== undefined;
    const response = await fetch(url, {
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
        signal: AbortSignal.timeout?.(10_000),
    });

    // The desktop host includes its auth marker even on rejected session probes.
    if (sessionProbe) {
        const status = await response.json().catch(() => null);
        if (status?.hostManagedAuth === true || status?.host_managed_auth === true) {
            return { hostManaged: true };
        }
        if (response.status === 401) return { ...status, authenticated: false };
        if (response.ok && typeof status?.authenticated === "boolean") return status;
    } else if (response.ok && readJson) {
        return await response.json();
    } else {
        await response.body?.cancel().catch(() => {});
        if (response.ok) return;
    }

    if (response.status === 429) throw new DisplayError("Too many attempts. Try again later.");
    throw new DisplayError(failureMessage(response.status));
}

function session() {
    return authRequest("session", undefined, () => "Could not check the Kodex session.", { sessionProbe: true });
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
    try {
        const options = await post("passkey/register/options", { label: label.trim() }, failureMessage);
        const credential = await navigator.credentials.create({ publicKey: credentialOptions(options, true) });
        if (!credential) throw new DisplayError("No passkey was created.");
        await post("passkey/register/verify", { challenge: options.challenge, credential: credentialJson(credential) },
            failureMessage, { readJson: false });
    } catch (error) {
        if (error instanceof DisplayError) throw error;
        throw new DisplayError(error?.name === "NotAllowedError" ? "Passkey registration was canceled or timed out."
            : "Could not register a passkey.");
    } finally {
        registering = false;
    }
}

function removeGate() {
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
    }).catch(() => {
        app.hidden = true;
        app.replaceChildren();
        renderGate(null, "Could not start Kodex Web.", () => location.reload(), "Reload page");
    });
}

function submitWith(gate, operation) {
    if (gate.busy) return;
    gate.busy = true;
    gate.conditional?.abort();
    gate.message.textContent = "";
    const buttons = gate.card.querySelectorAll("button");
    buttons.forEach((button) => { button.disabled = true; });
    return (async () => {
        try {
            await operation();
        } catch (error) {
            if (gate === view) {
                gate.message.textContent = error instanceof DisplayError ? error.message : "Could not sign in. Try again.";
            }
        } finally {
            gate.busy = false;
            buttons.forEach((button) => { button.disabled = false; });
        }
    })();
}

async function confirmedLogin(result) {
    if (result?.authenticated !== true) throw new DisplayError("Sign-in was not accepted.");
    const status = await session();
    if (!status.hostManaged && !status.authenticated) {
        throw new DisplayError("Sign-in could not be confirmed. Make sure cookies are enabled and try again.");
    }
    openApp(status);
}

const passwordFailure = (status) => status === 401 ? "The username or password is incorrect." : "Password sign-in failed.";
const passkeyFailure = () => "Passkey sign-in failed. Try again or use your password.";

async function getPasskey({ mediation, signal } = {}) {
    const options = await post("passkey/login/options", {}, passkeyFailure);
    if (signal?.aborted) return null;
    const credential = await navigator.credentials.get({ publicKey: credentialOptions(options, false), mediation, signal });
    return credential ? { challenge: options.challenge, credential: credentialJson(credential) } : null;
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
    } catch {
        // Conditional UI is opportunistic; it must not disrupt password sign-in or the manual button.
    }
}

function renderGate(status, message = "", retry = () => probe(true), retryLabel = "Check session again") {
    removeGate();
    browserAuthenticated = false;
    delete globalThis.kodexRegisterPasskey;
    app.hidden = true;
    const card = template.content.firstElementChild.cloneNode(true);
    const find = (id) => card.querySelector(`#${id}`);
    const gate = view = { card, message: find("auth-message"), busy: false };
    if (!status || status.authenticated) find("auth-title").textContent = "Kodex Web";
    gate.message.textContent = message;
    find("device-note").hidden = !deviceCode || !status || status.authenticated;
    const retryButton = find("auth-retry");
    retryButton.hidden = !retry;
    retryButton.textContent = retryLabel;
    retryButton.addEventListener("click", () => submitWith(gate, retry));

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
                    return probe(true, "Kodex is already set up. Sign in to continue.");
                }
                try {
                    await confirmedLogin(await post("login/password", { username, password }, passwordFailure));
                } catch {
                    await probe(true, "Setup completed. Sign in to continue.");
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
            try {
                const assertion = await getPasskey();
                if (!assertion) throw new DisplayError("No passkey was selected.");
                await verifyPasskey(assertion);
            } catch (error) {
                if (error instanceof DisplayError) throw error;
                throw new DisplayError(error?.name === "NotAllowedError" ? "Passkey sign-in was canceled or timed out."
                    : passkeyFailure());
            }
        }));
    }
    shell.append(card);
    shell.hidden = false;
    if (!find("passkey-login").hidden) void conditionalPasskey(gate);
}

async function probe(useExistingSession, notice) {
    try {
        const status = await session();
        if (status.hostManaged || (status.authenticated && useExistingSession)) openApp(status);
        else if (status.authenticated) renderGate(status, notice || "A browser session is available.", () => probe(true), "Continue to Kodex");
        else renderGate(status, notice);
    } catch (error) {
        renderGate(null, error instanceof DisplayError ? error.message : "Could not reach the Kodex backend.");
    }
}

// Kotlin awaits this on a confirmed browser sign-out or session rejection. Resume the already
// loaded app only once, after an intentional sign-in/session check; never automatically reload.
globalThis.kodexBrowserAuth = {
    baseUrl: base.href.slice(0, -1),
    isHostManaged: () => hostManaged,
    signOut: async () => {
        if (hostManaged || !browserAuthenticated) throw new DisplayError("Browser sign-out is unavailable.");
        await post("logout", {}, () => "Sign-out request failed.", { readJson: false });
    },
    waitForSignIn: (reason) => {
        if (hostManaged) return Promise.resolve(null);
        if (!signInWaiter) {
            let resolve;
            const promise = new Promise((continueApp) => { resolve = continueApp; });
            signInWaiter = { resolve, promise };
            renderGate(null, "Checking Kodex session…", null);
            void probe(false, reason || "");
        }
        return signInWaiter.promise;
    },
};

void probe(true);
