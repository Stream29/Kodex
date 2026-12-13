package io.github.stream29.kodex.cli.contract

import io.github.stream29.kodex.cli.contract.CliCommandId.*

private val config = CliOption("--config", "PATH", "Path to auth.yml (defaults to KODEX_AUTH_CONFIG or ~/.kodex/auth.yml).")
private val environmentName = CliOption("--name", "NAME", "Human-readable environment display name.")
private val hostname = CliOption("--hostname", "HOST", "Override reported hostname.")
private val foreground = CliOption("--foreground", description = "Run in the foreground instead of installing a background service.")
private val allowInsecureLocal = CliOption("--allow-insecure-local", description = "Allow ws:// or http:// on loopback hosts.")
private val loginOptions = listOf(
    CliOption("--password", description = "Sign in by entering a password with terminal echo disabled."),
    CliOption("--stdin", description = "Read the password from standard input (requires --username)."),
    CliOption("--username", "USERNAME", "Administrator username for password sign-in."),
)
private val daemonOptions = listOf(
    CliOption("--env-id", "ID", "Registered environment identifier."),
    environmentName,
    CliOption("--backend-id", "ID", "Expected backend instance ID."),
    hostname,
    config,
    allowInsecureLocal,
    CliOption("--reconnect-delay-ms", "MS", "Reconnect backoff delay in milliseconds."),
)

private val passwordStdin = StdinSpec(64 * 1024, secret = true)

internal val localCliLeaves: List<CliLeaf> = listOf(
    CliLeaf(Launcher, "Inspect or manage the native launcher and its cached Kodex executable."),
    CliLeaf(Tui, "Open the terminal user interface against a Kodex Cloud Backend."),
    CliLeaf(Web, "Serve the embedded Web UI on loopback and open the system browser against a Kodex Cloud Backend.") {
        requireDesktopTarget(it)
    },
    CliLeaf(
        App, "Open the embedded desktop application window against a Kodex Cloud Backend.",
        options = listOf(CliOption("--engine", "default|chrome|system", "Choose default, chrome (Linux only), or system platform WebView.")),
    ) {
        requireDesktopTarget(it)
        requireSyntax(option("--engine") == null || option("--engine") in setOf("default", "chrome", "system")) {
            "Choose default, chrome, or system for --engine."
        }
    },
    CliLeaf(
        ConfigLogin, "Sign in and save Cloud Backend client credentials to ~/.kodex/auth.yml (0600).",
        options = loginOptions + config + CliOption("--no-verify", description = "Skip live authentication verification before saving."),
        stdin = passwordStdin,
    ) {
        validateLogin(it)
        nonBlank("--config")
    },
    CliLeaf(
        ConfigStatus, "Show effective Cloud Backend client configuration source and file state without revealing tokens.",
        options = listOf(config),
    ) { nonBlank("--config") },
    CliLeaf(
        ConfigLogout, "Clear saved client credentials from ~/.kodex/auth.yml (removing the file if no daemon section exists).",
        options = listOf(config),
    ) { nonBlank("--config") },
    CliLeaf(
        DaemonRegister, "Register this environment with an existing token or by signing in, and save to ~/.kodex/auth.yml (0600).",
        options = daemonOptions + loginOptions,
        stdin = passwordStdin,
    ) {
        validateLogin(it)
        validateDaemonOptions()
    },
    CliLeaf(
        DaemonRun, "Run the Client Agent outbound WebSocket daemon against a Kodex Cloud Backend.",
        options = daemonOptions,
    ) { validateDaemonOptions() },
    CliLeaf(
        DaemonEnroll, "Redeem a single-use connect token, save ~/.kodex/auth.yml, and start the daemon service.",
        options = listOf(environmentName, hostname, config, CliOption("--kodex-bin", "PATH", "Executable path for background service auto-start."), foreground, allowInsecureLocal),
    ) {
        requireSyntax(it?.backendUrl != null && it.token != null) { "--backend-url and --token are required." }
        listOf("--name", "--hostname", "--config", "--kodex-bin").forEach { nonBlank(it) }
    },
)

private fun requireDesktopTarget(backend: CliBackendOptions?) {
    requireSyntax(backend?.token == null || backend.backendUrl != null) { "--token requires --backend-url." }
}

private fun CliArguments.validateLogin(backend: CliBackendOptions?) {
    exclusive("--password", "--stdin")
    nonBlank("--username")
    requireSyntax(!flag("--stdin") || option("--username") != null) { "--stdin requires --username." }
    requireSyntax(backend?.token == null || !(flag("--password") || flag("--stdin") || flag("--username"))) {
        "Password options cannot be combined with --token."
    }
}

private fun CliArguments.validateDaemonOptions() {
    nonBlank("--config")
    option("--reconnect-delay-ms")?.let { value ->
        requireSyntax(value.toLongOrNull()?.let { it > 0 } == true) { "Reconnect delay must be positive." }
    }
}
