package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.core.BaseCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option

public const val KodexBackendUrlEnvironmentVariable: String = "KODEX_BACKEND_URL"
public const val KodexBackendTokenEnvironmentVariable: String = "KODEX_BACKEND_TOKEN"

internal fun validateBackendTokenValue(value: String): String {
    require(value.isNotBlank() && value.none { it <= ' ' || it == '\u007f' }) {
        "Backend token must be non-blank and must not contain whitespace or control characters."
    }
    return value
}

/** Explicit Cloud Backend connection overrides (`--backend-url` / `--token`). */
public data class CliBackendTarget(
    public val backendUrl: String? = null,
    public val token: String? = null,
) {
    init {
        require(backendUrl != null || token != null)
        if (backendUrl != null) parseCloudBackendUrl(backendUrl)
        if (token != null) validateBackendTokenValue(token)
    }

    override fun toString(): String =
        "CliBackendTarget(backendUrl=$backendUrl, token=${if (token != null) "<redacted>" else "null"})"
}

/** Validates and normalizes a Cloud Backend HTTP(S) base URL. */
public expect fun parseCloudBackendUrl(value: String): String

public sealed class KodexCliCommand(name: String, public val summary: String) :
    BaseCliktCommand<KodexCliCommand>(name) {
    override fun help(context: Context): String = summary
}

public abstract class KodexGroupCommand(
    name: String,
    summary: String,
    vararg children: KodexCliCommand,
) : KodexCliCommand(name, summary) {
    override val invokeWithoutSubcommand: Boolean = false
    override val printHelpOnEmptyArgs: Boolean = true

    init {
        if (children.isNotEmpty()) subcommands(*children)
    }
}

public sealed class KodexLeafCommand(name: String, summary: String) : KodexCliCommand(name, summary) {
    public open fun validate(): Unit = Unit
}

public class CloudBackendOptions : OptionGroup() {
    public val backendUrl: String? by option(
        "--backend-url",
        metavar = "URL",
        help = "Cloud backend base URL (defaults to $KodexBackendUrlEnvironmentVariable or ~/.kodex/auth.yml).",
    ).convert { parseCloudBackendUrl(it) }

    public val token: String? by option(
        "--token",
        metavar = "TOKEN",
        help = "Device Bearer token (defaults to $KodexBackendTokenEnvironmentVariable or ~/.kodex/auth.yml).",
    ).convert { validateBackendTokenValue(it) }

    public fun resolve(): CliBackendTarget? =
        if (backendUrl == null && token == null) null else CliBackendTarget(backendUrl, token)
}

/** The local host command tree only. The backend owns help and parsing for business commands. */
public class KodexCommand : KodexGroupCommand(
    "kodex",
    "Kodex CLI. Local commands launch the UI, configure login, or manage the daemon. " +
        "Use 'kodex --help' or 'kodex tool list' to discover backend commands.",
    TuiCommand(),
    WebCommand(),
    AppCommand(),
    ConfigCommand(),
    DaemonCommand(),
) {
    init {
        context { helpOptionNames = setOf("-h", "--help") }
    }
}

public class TuiCommand : KodexLeafCommand("tui", "Open the terminal user interface against a Kodex Cloud Backend.") {
    public val backend: CloudBackendOptions by CloudBackendOptions()
}

public class WebCommand : KodexLeafCommand(
    "web",
    "Serve the embedded Web UI on loopback and open the system browser against a Kodex Cloud Backend.",
) {
    public val backend: CloudBackendOptions by CloudBackendOptions()

    override fun validate(): Unit = backend.requireDesktopTokenEndpoint()
}

public enum class CliAppEngine { Default, Chrome, System }

public class AppCommand : KodexLeafCommand(
    "app",
    "Open the embedded desktop application window against a Kodex Cloud Backend.",
) {
    public val engine: CliAppEngine by option(
        "--engine",
        metavar = "default|chrome|system",
        help = "Choose default, chrome (Linux only), or system platform WebView.",
    ).convert {
        when (it) {
            "default" -> CliAppEngine.Default
            "chrome" -> CliAppEngine.Chrome
            "system" -> CliAppEngine.System
            else -> fail("Choose default, chrome, or system.")
        }
    }.default(CliAppEngine.Default)

    public val backend: CloudBackendOptions by CloudBackendOptions()

    override fun validate(): Unit = backend.requireDesktopTokenEndpoint()
}

private fun CloudBackendOptions.requireDesktopTokenEndpoint() {
    if (token != null && backendUrl == null) throw UsageError("--token requires --backend-url.")
}
