@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.core.BaseCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.mcp.contract.ReservedMcpServerNames
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Environment variable supplying the default Cloud Backend base URL (`https://...` or `http://...`). */
public const val KodexBackendUrlEnvironmentVariable: String = "KODEX_BACKEND_URL"

/** Environment variable supplying the default Cloud Backend Bearer device token. */
public const val KodexBackendTokenEnvironmentVariable: String = "KODEX_BACKEND_TOKEN"

internal fun validateBackendTokenValue(value: String): String {
    require(value.isNotBlank() && value.none { it <= ' ' }) {
        "Backend token must be non-blank and must not contain whitespace."
    }
    return value
}

/** Explicit Cloud Backend connection overrides (`--backend-url` / `--token`). */
public data class CliBackendTarget(
    public val backendUrl: String? = null,
    public val token: String? = null,
) {
    init {
        require(backendUrl != null || token != null) {
            "CliBackendTarget requires at least a backendUrl or a token."
        }
        if (backendUrl != null) parseCloudBackendUrl(backendUrl)
        if (token != null) validateBackendTokenValue(token)
    }

    override fun toString(): String =
        "CliBackendTarget(backendUrl=$backendUrl, token=${if (token != null) "<redacted>" else "null"})"
}

/** Result payload returned by `kodex agent status --agent ID`. */
@Serializable
public data class CliAgentStatusOutput(
    @SerialName("agent_id")
    public val agentId: AgentId,
    public val name: String,
    public val cwd: String,
    @SerialName("runner_kind")
    public val runnerKind: String = "responses",
    @SerialName("provider_id")
    public val providerId: String? = null,
    @SerialName("client_config_id")
    public val clientConfigId: String? = null,
    public val model: OpenAiModelId? = null,
    @SerialName("reasoning_effort")
    public val reasoningEffort: ReasoningEffort? = null,
    @SerialName("service_tier")
    public val serviceTier: ServiceTier? = null,
    @SerialName("request_user_input_mode")
    public val requestUserInputMode: RequestUserInputMode,
    public val running: Boolean,
    @SerialName("latest_index")
    public val latestIndex: Int,
    public val now: String,
    @SerialName("context_window")
    public val contextWindow: CliContextWindowSummary? = null,
)

/** Context-window token budget snapshot included in [CliAgentStatusOutput]. */
@Serializable
public data class CliContextWindowSummary(
    @SerialName("effective_window_tokens")
    public val effectiveWindowTokens: Long,
    @SerialName("used_tokens")
    public val usedTokens: Long? = null,
    @SerialName("remaining_tokens")
    public val remainingTokens: Long? = null,
    @SerialName("remaining_percent")
    public val remainingPercent: Int? = null,
)

/** Strict JSON codec shared by CLI option/stdin payload decoding and JSON stdout formatting. */
public expect val CliToolJson: Json

/**
 * Validates and normalizes a Cloud Backend HTTP(S) base URL (`https://<host>[:port][/base]` or
 * `http://<host>[:port][/base]`), stripping any trailing slash from the base path.
 */
public expect fun parseCloudBackendUrl(value: String): String

/**
 * Parses [arguments] against [KodexCommand] (entering [withMcpDomains] only when [arguments]
 * targets a non-built-in top-level domain so callers can hold a single lexical RPC connection
 * across discovery and [execute]) and invokes [execute] on the resolved [KodexLeafCommand],
 * writing help or usage diagnostics via [output].
 */
public expect suspend fun dispatchCli(
    arguments: List<String>,
    output: (message: String, error: Boolean) -> Unit,
    withMcpDomains: suspend (
        target: CliBackendTarget?,
        block: suspend (List<McpServerDomainCommand>) -> Int,
    ) -> Int = { _, block -> block(emptyList()) },
    execute: suspend (KodexLeafCommand) -> Int,
): Int

/** Base node in the `kodex` Clikt command tree. */
public sealed class KodexCliCommand(
    name: String,
    public val summary: String,
) : BaseCliktCommand<KodexCliCommand>(name) {
    override fun help(context: Context): String = summary
}

/** Non-leaf command group that prints its help text when invoked without a subcommand. */
public abstract class KodexGroupCommand(
    name: String,
    summary: String,
    vararg children: KodexCliCommand,
    public val isToolGroup: Boolean = false,
) : KodexCliCommand(name, summary) {
    override val invokeWithoutSubcommand: Boolean = false
    override val printHelpOnEmptyArgs: Boolean = true

    init {
        if (children.isNotEmpty()) subcommands(*children)
    }
}

/** Executable leaf command; serves directly as the parsed command value passed to [dispatchCli]. */
public sealed class KodexLeafCommand(
    name: String,
    summary: String,
    public val isToolCommand: Boolean = false,
) : KodexCliCommand(name, summary) {
    public open fun validate(): Unit = Unit
}

/** Executable thin-client tool leaf command sharing [CloudBackendOptions]. */
public sealed class KodexToolLeafCommand(
    name: String,
    summary: String,
) : KodexLeafCommand(name, summary, isToolCommand = true) {
    public val backend: CloudBackendOptions by CloudBackendOptions()
}

/** Executable Agent-targeted thin-client tool command sharing [AgentTargetOptions] and [CloudBackendOptions]. */
public sealed class KodexAgentToolCommand(
    name: String,
    summary: String,
) : KodexToolLeafCommand(name, summary) {
    public val agent: AgentTargetOptions by AgentTargetOptions()
}

/** Cloud Backend connection options shared by `kodex tui` and all tool commands. */
public class CloudBackendOptions : OptionGroup() {
    public val backendUrl: String? by option(
        "--backend-url",
        metavar = "URL",
        help = "Cloud backend base URL (https://<host>[:port][/base] or http://...; defaults to $KodexBackendUrlEnvironmentVariable or ~/.kodex/auth.yml).",
    ).convert { parseCloudBackendUrl(it) }

    public val token: String? by option(
        "--token",
        metavar = "TOKEN",
        help = "Device Bearer token for the cloud backend (defaults to $KodexBackendTokenEnvironmentVariable or ~/.kodex/auth.yml).",
    ).convert { validateBackendTokenValue(it) }

    public fun resolve(): CliBackendTarget? {
        val url = backendUrl
        val bearer = token
        return if (url == null && bearer == null) null else CliBackendTarget(backendUrl = url, token = bearer)
    }
}

/** Agent session selection option (`--agent` / `-a`, defaulting to `KODEX_AGENT_ID` at runtime). */
public class AgentTargetOptions : OptionGroup() {
    public val agentId: AgentId? by option(
        "--agent",
        "-a",
        metavar = "AGENT_ID",
        help = "Target Agent ID (defaults to KODEX_AGENT_ID).",
    ).int().convert { if (it < 0) fail("Agent ID must be non-negative.") else AgentId(it) }
}

/**
 * Root `kodex` command tree.
 *
 * Built-in domains ([ReservedMcpServerNames]) are always registered first; dynamically discovered
 * [mcpDomains] with non-conflicting names mount alongside them as `kodex <server> <tool>`.
 */
public class KodexCommand(
    mcpDomains: List<McpServerDomainCommand> = emptyList(),
) : KodexGroupCommand(
    "kodex",
    "Kodex CLI: connect the terminal, desktop, or browser UI, run the local daemon, or invoke Agent and MCP tool commands against a Kodex Cloud Backend.",
    TuiCommand(),
    WebCommand(),
    AppCommand(),
    ConfigCommand(),
    DaemonCommand(),
    EnvironmentCommand(),
    TerminalCommand(),
    EventCommand(),
    AskCommand(),
    ScheduleCommand(),
    SessionCommand(),
    AgentCommand(),
    AcpCommand(),
    SearchCommand(),
    ImageCommand(),
    McpCommand(),
    HookCommand(),
    ProviderCommand(),
    SettingsCommand(),
    ToolCommand(),
    *mcpDomains.filter { it.commandName !in ReservedMcpServerNames }.toTypedArray(),
) {
    init {
        context { helpOptionNames = setOf("-h", "--help") }
    }
}

public class TuiCommand : KodexLeafCommand("tui", "Open the terminal user interface against a Kodex Cloud Backend.") {
    public val backend: CloudBackendOptions by CloudBackendOptions()
    override fun validate() {
        backend.resolve()
    }
}

public class WebCommand : KodexLeafCommand(
    "web",
    "Serve the embedded Web UI on loopback and open the system browser against a Kodex Cloud Backend.",
) {
    public val backend: CloudBackendOptions by CloudBackendOptions()
    override fun validate() {
        backend.resolve()
    }
}

/** Desktop window engine requested for `kodex app`. */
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
    override fun validate() {
        backend.resolve()
    }
}
