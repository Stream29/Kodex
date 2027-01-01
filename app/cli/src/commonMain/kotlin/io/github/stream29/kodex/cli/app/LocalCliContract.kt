package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.core.BaseCliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.output.HelpFormatter.ParameterHelp
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parsers.CommandInvocation
import com.github.ajalt.clikt.parsers.CommandLineParser
import com.github.ajalt.clikt.parsers.flatten
import io.github.stream29.kodex.cli.contract.CliContract
import io.github.stream29.kodex.cli.usage.contract.CliCommandOutputMode
import io.github.stream29.kodex.cli.usage.contract.CliScope
import io.github.stream29.kodex.cli.usage.contract.LocalCliCommandId
import io.github.stream29.kodex.cli.usage.contract.LocalCliCommandId.*
import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateHandoffFlag
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.models.parseLoginIdentity

internal class LocalCliArguments(
    private val options: Map<String, List<String>>,
) {
    fun option(name: String): String? = values(name).singleOrNull()
    fun flag(name: String): Boolean = name in options
    fun values(name: String): List<String> = options[name].orEmpty()

    fun requestedScope(): ResourceScope? = option("--scope")?.let {
        CliScope.parse(it)?.owner ?: throw UsageError("Choose user or tenant for --scope.")
    }
}

internal data class LocalCliCommand(
    val id: LocalCliCommandId,
    val arguments: LocalCliArguments,
)

internal fun LocalCliCommandId.outputMode(
    json: Boolean = false,
    foreground: Boolean = false,
): CliCommandOutputMode = when (this) {
    Launcher, DaemonRegister -> CliCommandOutputMode.Content
    Tui, DaemonRun -> CliCommandOutputMode.Stream
    ConfigLogin, ConfigStatus, ConfigLogout -> CliCommandOutputMode.NativeResult
    DaemonStatus -> if (json) CliCommandOutputMode.NativeResult else CliCommandOutputMode.Content
    DaemonEnroll -> if (foreground) CliCommandOutputMode.Stream else CliCommandOutputMode.Content
}

internal sealed interface LocalCliParseResult {
    data class Help(val text: String) : LocalCliParseResult
    data class UsageError(val text: String, val exitCode: Int = 2) : LocalCliParseResult
    data class ParsedCommand(val command: LocalCliCommand) : LocalCliParseResult
}

internal object LocalCliContract {
    fun parse(args: List<String>): LocalCliParseResult {
        val root = localCliTree()
        return try {
            val lastInvocation = CommandLineParser.parse(root, args).invocation.flatten().use { it.last() }
            val node = lastInvocation.command
            try {
                if (node.group) {
                    return LocalCliParseResult.Help(
                        root.getFormattedHelp(PrintHelpMessage(node.currentContext)).orEmpty(),
                    )
                }
                val arguments = lastInvocation.projectArguments()
                val leaf = checkNotNull(node.leaf)
                leaf.validate(arguments)
                LocalCliParseResult.ParsedCommand(LocalCliCommand(leaf.id, arguments))
            } catch (error: UsageError) {
                if (error.context == null) error.context = node.currentContext
                throw error
            }
        } catch (error: PrintHelpMessage) {
            LocalCliParseResult.Help(root.getFormattedHelp(error).orEmpty())
        } catch (error: CliktError) {
            LocalCliParseResult.UsageError(root.getFormattedHelp(error).orEmpty())
        }
    }

    fun renderLocalCommands(): String =
        LocalCliCommandId.entries.joinToString("\n", prefix = "Local commands:\n") { "  ${it.commandLine}" }

    fun renderOfflineRootHelp(): String =
        "${CliContract.renderRootHelp(dynamicCommands = null).trimEnd()}\n\n${renderLocalCommands()}"
}

private data class LocalCliOption(
    val name: String,
    val value: String? = null,
    val description: String,
)

private data class LocalCliLeaf(
    val id: LocalCliCommandId,
    val summary: String,
    val options: List<LocalCliOption> = emptyList(),
    val validate: LocalCliArguments.() -> Unit = {},
)

private class LocalCliSyntax(
    name: String,
    private val summary: String,
    val leaf: LocalCliLeaf? = null,
    children: List<LocalCliSyntax> = emptyList(),
) : BaseCliktCommand<LocalCliSyntax>(name) {
    val optionSpecs: List<LocalCliOption> = leaf?.options.orEmpty()
    val group: Boolean = leaf == null
    override val invokeWithoutSubcommand: Boolean = true

    init {
        context {
            helpOptionNames = listOf("-h", "--help")
            allowInterspersedArgs = !group
            readArgumentFile = null
            autoEnvvarPrefix = null
            readEnvvar = { null }
            printExtraMessages = false
        }
        if (children.isNotEmpty()) subcommands(*children.toTypedArray())
        for (definition in optionSpecs) {
            val opt = option(
                definition.name,
                help = definition.description,
                metavar = definition.value,
            )
            if (definition.value == null) registerOption(opt.flag()) else registerOption(opt)
        }
    }

    override fun help(context: Context): String = summary

    override fun allHelpParams(): List<ParameterHelp> {
        val params = super.allHelpParams()
        if (!group) return params
        val path = currentContext.commandNameWithParents().drop(1)
        return params.filterNot { it is ParameterHelp.Subcommand } + LocalCliCommandId.entries
            .filter { it.path.take(path.size) == path }
            .map { ParameterHelp.Subcommand(it.commandLine, "", emptyMap()) }
    }
}

private const val LocalRootSummary: String =
    "Common forms only. Run 'kodex <command> --help' for all options and requirements."

private val localGroupHelp: Map<List<String>, String> = mapOf(
    listOf("config") to "Manage persistent Cloud Backend client credentials (~/.kodex/auth.yml).",
    listOf("daemon") to "Register, enroll, run, or inspect the local Client Agent execution daemon (~/.kodex/auth.yml).",
)

private val clientBackendUrlOption = LocalCliOption(
    "--backend-url",
    "URL",
    "Cloud Backend base URL (defaults to KODEX_BACKEND_URL or ~/.kodex/auth.yml). For local HTTP development, set KODEX_ALLOW_INSECURE_LOOPBACK=1.",
)
private val daemonBackendUrlOption = LocalCliOption(
    "--backend-url",
    "URL",
    "Cloud Backend base URL (defaults to KODEX_AGENT_BACKEND_URL). Managed daemon runs must match this installation's bound release origin (--backend-url does not rebind). For local HTTP/WS loopback development, pass --allow-insecure-local or set KODEX_ALLOW_INSECURE_LOOPBACK=1.",
)
private val enrollBackendUrlOption = LocalCliOption(
    "--backend-url",
    "URL",
    "Cloud Backend base URL (required; must match this installation's bound release origin and does not rebind). For local HTTP/WS loopback development, pass --allow-insecure-local or set KODEX_ALLOW_INSECURE_LOOPBACK=1.",
)
private val tokenOption = LocalCliOption(
    "--token",
    "TOKEN",
    "Bearer token to save without interactive sign-in.",
)
private val enrollTokenOption = LocalCliOption(
    "--token",
    "TOKEN",
    "Single-use connect token from the Cloud Backend (required).",
)
private val configOption = LocalCliOption(
    "--config",
    "PATH",
    "Path to auth.yml (defaults to KODEX_AUTH_CONFIG or ~/.kodex/auth.yml).",
)
private val environmentNameOption = LocalCliOption("--name", "NAME", "Human-readable environment display name.")
private val hostnameOption = LocalCliOption("--hostname", "HOST", "Override reported hostname.")
private val foregroundOption = LocalCliOption(
    "--foreground",
    description = "Run in the foreground via the verified installed binary and saved configuration instead of installing a background service (ignores --kodex-bin).",
)
private val allowInsecureLocalOption = LocalCliOption(
    "--allow-insecure-local",
    description = "Allow ws:// or http:// on loopback hosts (equivalent to KODEX_ALLOW_INSECURE_LOOPBACK=1).",
)
private val daemonAutoUpdateHandoffOption = LocalCliOption(
    DaemonAutoUpdateHandoffFlag,
    description = "Syntax-compatibility flag retained for existing scripts and service definitions; managed single-binary daemon runs always auto-update and hand off after drain, and this flag is never treated as supervisor evidence.",
)
private val loginOptions = listOf(
    LocalCliOption("--password", description = "Sign in by entering a password with terminal echo disabled (mutually exclusive with --file, --stdin, and --token)."),
    LocalCliOption("--file", "PATH", "Read the password from a local regular file (requires --login; mutually exclusive with --password, --stdin, and --token)."),
    LocalCliOption("--stdin", description = "Read the UTF-8 password from standard input once to EOF (maximum 64 KiB; strips one trailing LF or CRLF; requires --login; mutually exclusive with --password, --file, and --token; '-' is not an alias)."),
    LocalCliOption("--login", "USERNAME_OR_EMAIL", "Username or email address for password sign-in (mutually exclusive with --token)."),
)
private val daemonOptions = listOf(
    LocalCliOption("--env-id", "ID", "Registered environment identifier."),
    environmentNameOption,
    LocalCliOption("--backend-id", "ID", "Expected backend instance ID."),
    hostnameOption,
    configOption,
    allowInsecureLocalOption,
    LocalCliOption("--reconnect-delay-ms", "MS", "Reconnect backoff delay in milliseconds."),
)

private val localLeaves: List<LocalCliLeaf> = listOf(
    LocalCliLeaf(Launcher, "Inspect, manually update, clean, or migrate volume binding for this single-binary Kodex installation (status, update, clean, bind-volume)."),
    LocalCliLeaf(Tui, "Open the terminal user interface against a Kodex Cloud Backend."),
    LocalCliLeaf(
        ConfigLogin,
        "Sign in and save Cloud Backend client credentials to ~/.kodex/auth.yml (0600).",
        options = listOf(clientBackendUrlOption, tokenOption) + loginOptions + configOption +
            LocalCliOption("--no-verify", description = "Skip live authentication verification before saving."),
    ) {
        validateBootstrapBackend()
        validateLogin()
        nonBlank("--config")
    },
    LocalCliLeaf(
        ConfigStatus,
        "Show the configured backend, credential source and authenticated user, tenant and role.",
        options = listOf(configOption),
    ) { nonBlank("--config") },
    LocalCliLeaf(
        ConfigLogout,
        "Clear saved client credentials from ~/.kodex/auth.yml (removing the file if no daemon section exists). Offline logout does not delete shared local history cache partitions.",
        options = listOf(configOption),
    ) { nonBlank("--config") },
    LocalCliLeaf(
        DaemonRegister,
        "Register this environment with an existing token or by signing in, and save to ~/.kodex/auth.yml (0600).",
        options = listOf(
            daemonBackendUrlOption, tokenOption,
            LocalCliOption("--scope", "user|tenant", "Owner of an existing environment for password login, or a hint for browser approval."),
        ) + daemonOptions + loginOptions,
    ) {
        validateBootstrapBackend()
        validateLogin()
        validateDaemonOptions()
        requestedScope()
        exclusive("--token", "--scope")
    },
    LocalCliLeaf(
        DaemonRun,
        "Run the Client Agent outbound WebSocket daemon against this installation's bound Kodex Cloud Backend (managed single-binary auto-updates are always enabled).",
        options = daemonOptions + daemonAutoUpdateHandoffOption,
    ) { validateDaemonOptions() },
    LocalCliLeaf(
        DaemonStatus,
        "Inspect daemon configuration, local instance, service, and log paths offline (does not infer the running version from the entry or lock). For remote status use 'kodex environment list'.",
        options = listOf(configOption, LocalCliOption("--json", description = "Print a single JSON status document.")),
    ) { nonBlank("--config") },
    LocalCliLeaf(
        DaemonEnroll,
        "Check for a bound-origin update before redemption (at most once; failures do not redeem), redeem a single-use connect token once, save ~/.kodex/auth.yml, and start the daemon.",
        options = listOf(
            enrollBackendUrlOption,
            enrollTokenOption,
            LocalCliOption("--scope", "user|tenant", "Assert the owner already bound to the connect token."),
            environmentNameOption,
            hostnameOption,
            configOption,
            LocalCliOption("--kodex-bin", "PATH", "Explicit executable or wrapper path for background service auto-start (ignored with --foreground; foreground always launches the verified installed binary)."),
            foregroundOption,
            allowInsecureLocalOption,
        ),
    ) {
        validateBootstrapBackend()
        requestedScope()
        requireSyntax(option("--backend-url") != null && option("--token") != null) {
            "--backend-url and --token are required."
        }
        listOf("--name", "--hostname", "--config", "--kodex-bin").forEach(::nonBlank)
    },
).also { leaves ->
    check(leaves.map { it.id }.sorted() == LocalCliCommandId.entries.sorted()) {
        "The local CLI contract must declare each local command exactly once."
    }
    check(leaves.none {
        it.id.outputMode() == CliCommandOutputMode.Operation ||
            it.id.outputMode(json = true, foreground = true) == CliCommandOutputMode.Operation
    }) {
        "Local CLI commands must not use the remote operation envelope."
    }
}

private class LocalStaticNode(
    val name: String,
    val summary: String,
    val leaf: LocalCliLeaf?,
    val children: List<LocalStaticNode>,
)

private val localLeavesByPath: Map<List<String>, LocalCliLeaf> = localLeaves.associateBy { it.id.path }
private val localChildrenByParent: Map<List<String>, List<List<String>>> = localLeaves
    .flatMap { leaf -> leaf.id.path.indices.map { leaf.id.path.take(it + 1) } }
    .distinct()
    .groupBy { it.dropLast(1) }
    .mapValues { (_, paths) -> paths.sortedBy { it.last() } }

private fun localStaticNode(path: List<String>): LocalStaticNode {
    val leaf = localLeavesByPath[path]
    return LocalStaticNode(
        name = path.last(),
        summary = leaf?.summary ?: checkNotNull(localGroupHelp[path]),
        leaf = leaf,
        children = localChildrenByParent[path].orEmpty().map(::localStaticNode),
    )
}

private val localRootNodes: List<LocalStaticNode> =
    localChildrenByParent[emptyList()].orEmpty().map(::localStaticNode)

private fun localCliTree(): LocalCliSyntax {
    fun instantiate(spec: LocalStaticNode): LocalCliSyntax = LocalCliSyntax(
        name = spec.name,
        summary = spec.summary,
        leaf = spec.leaf,
        children = spec.children.map(::instantiate),
    )
    return LocalCliSyntax(
        name = "kodex",
        summary = LocalRootSummary,
        children = localRootNodes.map(::instantiate),
    )
}

private fun CommandInvocation<LocalCliSyntax>.projectArguments(): LocalCliArguments {
    val byName = optionInvocations.entries.associateBy { (option, _) ->
        option.names.firstOrNull { it.startsWith("--") }
    }
    val values = buildMap {
        for (option in command.optionSpecs) {
            val uses = byName[option.name]?.value ?: continue
            requireSyntax(uses.size == 1) { "${option.name} cannot be repeated." }
            put(option.name, if (option.value == null) listOf("") else uses.flatMap { it.values })
        }
    }
    return LocalCliArguments(values)
}

private inline fun requireSyntax(condition: Boolean, message: () -> String) {
    if (!condition) throw UsageError(message())
}

private fun LocalCliArguments.exclusive(vararg options: String) {
    requireSyntax(options.count(::flag) <= 1) { "${options.joinToString(", ")} are mutually exclusive." }
}

private fun LocalCliArguments.nonBlank(option: String) {
    requireSyntax(this.option(option)?.isNotBlank() != false) { "$option must not be blank." }
}

private fun LocalCliArguments.validateBootstrapBackend() {
    nonBlank("--backend-url")
    option("--token")?.let { token ->
        requireSyntax(token.isNotBlank() && token.none { it <= ' ' || it == '\u007f' }) {
            "--token must be non-blank and must not contain whitespace or control characters."
        }
    }
}

private fun LocalCliArguments.validateLogin() {
    exclusive("--password", "--file", "--stdin")
    option("--login")?.let {
        requireSyntax(parseLoginIdentity(it) != null) { "Invalid --login. Enter a valid username or email address." }
    }
    nonBlank("--file")
    requireSyntax(!flag("--file") || option("--login") != null) { "--file requires --login." }
    requireSyntax(!flag("--stdin") || option("--login") != null) { "--stdin requires --login." }
    requireSyntax(!flag("--token") || !(flag("--password") || flag("--file") || flag("--stdin") || flag("--login"))) {
        "Password options cannot be combined with --token."
    }
}

private fun LocalCliArguments.validateDaemonOptions() {
    nonBlank("--config")
    option("--reconnect-delay-ms")?.let { value ->
        requireSyntax(value.toLongOrNull()?.let { it > 0 } == true) { "Reconnect delay must be positive." }
    }
}
