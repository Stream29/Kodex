package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import kotlinx.coroutines.CoroutineScope

/**
 * Main-process scoped loopback HTTP relay for the desktop/web host.
 *
 * All external Cloud Backend networking, TLS, and Bearer credentials stay exclusively inside the
 * native main process. Before launching the window/browser, the host preflights the upstream
 * `/api/v1/auth/session` endpoint to verify authentication and business protocol compatibility.
 * The loopback listener serves upstream web assets without credentials, using a local disk cache,
 * exchanges a single-use launch ticket for an `HttpOnly; SameSite=Strict` session cookie, enforces
 * strict `Host`/`Origin` and CSP (`connect-src 'self' ws://127.0.0.1:<port>`), proxies
 * `GET /api/v1/auth/session` with `hostManagedAuth = true` and the public backend URL for onboarding,
 * and forwards `/api` business HTTP/SSE operations with the host credential. `/api/v1/local-state`
 * serves only the local store, never the upstream. An injected store is owned by the caller.
 * The retired `/rpc/v1` endpoint returns HTTP 426.
 */
public expect suspend fun <R> withCloudDesktopFrontendHost(
    protocolVersion: String,
    backendUrl: String,
    token: String,
    backendLabel: String,
    newSecret: () -> String,
    localStore: ClientLocalStore? = null,
    block: suspend CoroutineScope.(privateLaunchUrl: String) -> R,
): R

/** Generates a 64-character lowercase hex secret from the OS CSPRNG (32 random bytes). */
public expect fun newDesktopSecret(): String

/** Installs process stop signal handlers (SIGINT/SIGTERM and Windows Ctrl+C/Break/Close). */
public expect fun installDesktopSignals()

/** Returns whether a stop signal has been observed since [installDesktopSignals]. */
public expect fun desktopStopSignalReceived(): Boolean

/** Available local application window engines; Chrome is supported only on Linux. */
public enum class LocalAppEngine { Default, Chrome, System }

/** Resolves the default or rejects an engine unavailable on this host before launching resources. */
public expect fun resolveLocalAppEngine(requested: LocalAppEngine): LocalAppEngine

/** Browser/window lifetime only. The caller owns signal installation; no remote Stop is sent. */
public expect suspend fun runLocalWebFrontend(
    url: String,
    window: Boolean,
    stopRequested: () -> Boolean,
    engine: LocalAppEngine = LocalAppEngine.Default,
): Int

/** Admits the window before preparing its URL and holds ownership through host cleanup. */
public expect suspend fun withLocalWebFrontend(
    window: Boolean,
    stopRequested: () -> Boolean,
    engine: LocalAppEngine,
    block: suspend (open: suspend (String) -> Int) -> Int,
): Int
