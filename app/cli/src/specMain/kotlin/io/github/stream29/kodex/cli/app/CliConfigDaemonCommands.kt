package io.github.stream29.kodex.cli.app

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

/** Environment variable overriding the default persistent client YAML configuration path (`~/.kodex/client.yml`). */
public const val KodexClientConfigEnvironmentVariable: String = "KODEX_CLIENT_CONFIG"

/** Default file name under Kodex Home for persistent Cloud Backend client credentials (`~/.kodex/client.yml`). */
public const val DefaultClientConfigFileName: String = "client.yml"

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
    "Manage persistent Cloud Backend client configuration (~/.kodex/client.yml).",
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
        help = "Path to client.yml configuration file (defaults to $KodexClientConfigEnvironmentVariable or ~/.kodex/$DefaultClientConfigFileName).",
    ).convert {
        val trimmed = it.trim()
        if (trimmed.isEmpty()) fail("Config path must not be blank.") else trimmed
    }
}

public class ConfigLoginCommand : ConfigLeafCommand(
    "login",
    "Verify and save Cloud Backend URL and Bearer token to ~/.kodex/client.yml (0600).",
) {
    public val backendUrl: String by option(
        "--backend-url",
        metavar = "URL",
        help = "Cloud backend base URL (https://<host>[:port][/base] or http://...).",
    ).convert { parseCloudBackendUrl(it) }.required()

    public val token: String by option(
        "--token",
        metavar = "TOKEN",
        help = "Device Bearer token for the cloud backend.",
    ).convert { validateBackendTokenValue(it) }.required()

    public val noVerify: Boolean by option(
        "--no-verify",
        help = "Skip live /rpc/v1 authentication verification before saving.",
    ).flag(default = false)
}

public class ConfigStatusCommand : ConfigLeafCommand(
    "status",
    "Show effective Cloud Backend client configuration source and file state without revealing tokens.",
)

public class ConfigLogoutCommand : ConfigLeafCommand(
    "logout",
    "Remove the saved Cloud Backend client configuration file (~/.kodex/client.yml).",
)

/** `kodex daemon (register | run)` — local Client Agent execution daemon domain. */
public class DaemonCommand : KodexGroupCommand(
    "daemon",
    "Register or run the local Client Agent execution daemon (~/.kodex/daemon.yml).",
    DaemonRegisterCommand(),
    DaemonRunCommand(),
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
        help = "Path to daemon.yml configuration file (defaults to KODEX_DAEMON_CONFIG or ~/.kodex/daemon.yml).",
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
    "Save Client Agent daemon registration configuration to ~/.kodex/daemon.yml (0600).",
)

public class DaemonRunCommand : DaemonLeafCommand(
    "run",
    "Run the Client Agent outbound WebSocket daemon against a Kodex Cloud Backend.",
)
