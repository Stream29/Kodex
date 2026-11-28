package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.io.Source

/**
 * Main-process scoped loopback HTTP + WebSocket kRPC bridge for the desktop/web Kauri host.
 *
 * All external Cloud Backend networking, TLS, Bearer credentials, and upstream reconnection stay
 * exclusively inside the native main process ([connection]). The loopback listener serves embedded
 * Wasm assets, exchanges a single-use launch ticket for an `HttpOnly; SameSite=Strict` session
 * cookie, enforces strict `Host`/`Origin` and CSP (`connect-src 'self' ws://127.0.0.1:<port>`),
 * and proxies `/rpc/v1` over a local `KrpcServer` to [connection].
 */
public expect suspend fun <R> withCloudDesktopFrontendHost(
    connection: FrontendRpcConnection,
    workingDirectory: String,
    backendLabel: String,
    openResource: (String) -> Source?,
    newSecret: () -> String,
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
