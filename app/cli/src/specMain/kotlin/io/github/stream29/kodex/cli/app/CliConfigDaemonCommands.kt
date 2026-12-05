package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.check
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.long
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Environment variable overriding the default unified Kodex auth YAML path (`~/.kodex/auth.yml`). */
public const val KodexAuthConfigEnvironmentVariable: String = "KODEX_AUTH_CONFIG"

/** Default file name under Kodex Home for unified Cloud Backend client and daemon credentials (`~/.kodex/auth.yml`). */
public const val DefaultAuthConfigFileName: String = "auth.yml"

/** JSON receipt printed by `kodex config login`. Never includes the Bearer token. */
@Serializable
public data class CliConfigLoginOutput(
    public val status: String,
    @SerialName("backend_url")
    public val backendUrl: String,
    @SerialName("config_path")
    public val configPath: String,
    public val verified: Boolean,
)

/** JSON receipt printed by `kodex config status`. Never includes the Bearer token. */
@Serializable
public data class CliConfigStatusOutput(
    public val configured: Boolean,
    @SerialName("backend_url")
    public val backendUrl: String? = null,
    public val source: String,
    @SerialName("config_path")
    public val configPath: String,
    @SerialName("file_present")
    public val filePresent: Boolean,
)

/** JSON receipt printed by `kodex config logout`. */
@Serializable
public data class CliConfigLogoutOutput(
    public val status: String,
    public val removed: Boolean,
    @SerialName("config_path")
    public val configPath: String,
)

/** `kodex config (login | status | logout)` — persistent Cloud Backend client configuration domain. */
public class ConfigCommand : KodexGroupCommand(
    "config",
    "Manage persistent Cloud Backend client credentials (~/.kodex/auth.yml).",
    ConfigLoginCommand(),
    ConfigStatusCommand(),
    ConfigLogoutCommand(),
)

/** Base leaf command for `kodex config` subcommands sharing `--config`. */
public sealed class ConfigLeafCommand(
    name: String,
    summary: String,
) : KodexLeafCommand(name, summary, isToolCommand = false) {
    public val configPath: String? by option(
        "--config",
        metavar = "PATH",
        help = "Path to auth.yml configuration file (defaults to $KodexAuthConfigEnvironmentVariable or ~/.kodex/$DefaultAuthConfigFileName).",
    ).convert {
        val trimmed = it.trim()
        if (trimmed.isEmpty()) fail("Config path must not be blank.") else trimmed
    }
}

public class ConfigLoginCommand : ConfigLeafCommand(
    "login",
    "Sign in and save Cloud Backend client credentials to ~/.kodex/auth.yml (0600).",
) {
    public val backendUrl: String? by option(
        "--backend-url",
        metavar = "URL",
        help = "Cloud Backend base URL. Defaults to KODEX_BACKEND_URL or the saved backend URL.",
    ).convert { parseCloudBackendUrl(it) }

    public val token: String? by option(
        "--token",
        metavar = "TOKEN",
        help = "Existing device Bearer token. Omit to sign in via browser or password.",
    ).convert { validateBackendTokenValue(it) }

    public val login: CliDeviceLoginOptions by CliDeviceLoginOptions()

    public val noVerify: Boolean by option(
        "--no-verify",
        help = "Skip live authentication verification before saving.",
    ).flag(default = false)

    override fun validate(): Unit = login.validateWithToken(token)
}

/** Options for signing in to obtain a new device token. A password is never accepted as an argument. */
public class CliDeviceLoginOptions : OptionGroup() {
    public val password: Boolean by option(
        "--password",
        help = "Sign in by entering a password with terminal echo disabled.",
    ).flag()

    public val passwordStdin: Boolean by option(
        "--password-stdin",
        help = "Read the password from standard input without prompting (requires --username).",
    ).flag()

    public val username: String? by option(
        "--username",
        metavar = "USERNAME",
        help = "Administrator username for password sign-in.",
    ).convert {
        val username = it.trim()
        if (username.isEmpty()) fail("Username must not be blank.") else username
    }

    internal val requestsPassword: Boolean
        get() = password || passwordStdin || username != null

    internal fun validateWithToken(token: String?) {
        if (password && passwordStdin) throw UsageError("Use only one of --password and --password-stdin.")
        if (token != null && requestsPassword) throw UsageError("Password options cannot be combined with --token.")
        if (passwordStdin && username == null) throw UsageError("--password-stdin requires --username.")
    }
}

public class ConfigStatusCommand : ConfigLeafCommand(
    "status",
    "Show effective Cloud Backend client configuration source and file state without revealing tokens.",
)

public class ConfigLogoutCommand : ConfigLeafCommand(
    "logout",
    "Clear saved client credentials from ~/.kodex/auth.yml (removing the file if no daemon section exists).",
)

/** `kodex daemon (register | run | enroll)` — local Client Agent execution daemon domain. */
public class DaemonCommand : KodexGroupCommand(
    "daemon",
    "Register, enroll, or run the local Client Agent execution daemon (~/.kodex/auth.yml).",
    DaemonRegisterCommand(),
    DaemonRunCommand(),
    DaemonEnrollCommand(),
)

/** Options shared by `kodex daemon register` and `kodex daemon run`. */
public class DaemonCliOptions : OptionGroup() {
    public val backendUrl: String? by option(
        "--backend-url",
        metavar = "URL",
        help = "Cloud Backend URL (https:// or wss://; http:// or ws:// on loopback with --allow-insecure-local).",
    )

    public val token: String? by option(
        "--token",
        metavar = "TOKEN",
        help = "EnvironmentAgent Bearer token.",
    )

    public val envId: String? by option(
        "--env-id",
        metavar = "ID",
        help = "Registered environment identifier.",
    )

    public val displayName: String? by option(
        "--name",
        metavar = "NAME",
        help = "Human-readable environment display name.",
    )

    public val expectedBackendInstanceId: String? by option(
        "--backend-id",
        metavar = "ID",
        help = "Expected backend instance ID.",
    )

    public val hostname: String? by option(
        "--hostname",
        metavar = "HOST",
        help = "Override reported hostname.",
    )

    public val configPath: String? by option(
        "--config",
        metavar = "PATH",
        help = "Path to auth.yml configuration file (defaults to $KodexAuthConfigEnvironmentVariable or ~/.kodex/$DefaultAuthConfigFileName).",
    ).convert {
        val trimmed = it.trim()
        if (trimmed.isEmpty()) fail("Config path must not be blank.") else trimmed
    }

    public val allowInsecureLocal: Boolean by option(
        "--allow-insecure-local",
        help = "Allow ws:// or http:// on loopback hosts.",
    ).flag(default = false)

    public val reconnectDelayMillis: Long? by option(
        "--reconnect-delay-ms",
        metavar = "MS",
        help = "Reconnect backoff delay in milliseconds.",
    ).long().check("Reconnect delay must be positive.") { it > 0L }
}

/** Base leaf command for `kodex daemon` subcommands sharing [DaemonCliOptions]. */
public sealed class DaemonLeafCommand(
    name: String,
    summary: String,
) : KodexLeafCommand(name, summary, isToolCommand = false) {
    public val daemon: DaemonCliOptions by DaemonCliOptions()
}

public class DaemonRegisterCommand : DaemonLeafCommand(
    "register",
    "Register this environment with an existing token or by signing in, and save to ~/.kodex/auth.yml (0600).",
) {
    public val login: CliDeviceLoginOptions by CliDeviceLoginOptions()

    override fun validate(): Unit = login.validateWithToken(daemon.token)
}

public class DaemonRunCommand : DaemonLeafCommand(
    "run",
    "Run the Client Agent outbound WebSocket daemon against a Kodex Cloud Backend.",
)

public class DaemonEnrollCommand : KodexLeafCommand(
    "enroll",
    "Redeem a single-use connect token, save ~/.kodex/auth.yml, and start the daemon service.",
    isToolCommand = false,
) {
    public val backendUrl: String by option(
        "--backend-url",
        metavar = "URL",
        help = "Cloud Backend base URL.",
    ).convert {
        val trimmed = it.trim()
        if (trimmed.isEmpty()) fail("Backend URL must not be blank.") else trimmed
    }.required()

    public val token: String by option(
        "--token",
        metavar = "TOKEN",
        help = "Single-use environment enrollment token.",
    ).convert {
        try {
            validateBackendTokenValue(it)
        } catch (invalid: IllegalArgumentException) {
            fail(invalid.message ?: "Invalid enrollment token.")
        }
    }.required()

    public val displayName: String? by option(
        "--name",
        metavar = "NAME",
        help = "Optional environment display name override.",
    ).convert {
        val trimmed = it.trim()
        if (trimmed.isEmpty()) fail("Environment display name must not be blank.") else trimmed
    }

    public val hostname: String? by option(
        "--hostname",
        metavar = "HOST",
        help = "Override reported hostname.",
    ).convert {
        val trimmed = it.trim()
        if (trimmed.isEmpty()) fail("Hostname must not be blank.") else trimmed
    }

    public val configPath: String? by option(
        "--config",
        metavar = "PATH",
        help = "Path to auth.yml configuration file (defaults to $KodexAuthConfigEnvironmentVariable or ~/.kodex/$DefaultAuthConfigFileName).",
    ).convert {
        val trimmed = it.trim()
        if (trimmed.isEmpty()) fail("Config path must not be blank.") else trimmed
    }

    public val kodexBin: String? by option(
        "--kodex-bin",
        metavar = "PATH",
        help = "Executable path used when configuring background service auto-start.",
    ).convert {
        val trimmed = it.trim()
        if (trimmed.isEmpty()) fail("Kodex binary path must not be blank.") else trimmed
    }

    public val foreground: Boolean by option(
        "--foreground",
        help = "Run the daemon in the foreground instead of installing a background service.",
    ).flag(default = false)

    public val allowInsecureLocal: Boolean by option(
        "--allow-insecure-local",
        help = "Allow ws:// or http:// on loopback hosts.",
    ).flag(default = false)
}
