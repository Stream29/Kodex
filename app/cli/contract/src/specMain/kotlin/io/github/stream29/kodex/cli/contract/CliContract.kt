package io.github.stream29.kodex.cli.contract

/** Pure syntax shared by the native CLI and cloud backend. Each parse uses a fresh command tree. */
public object CliContract {
    public val reservedTopLevelNames: Set<String> = staticTopLevelNames
    public val staticCommands: List<CliCommandSummary> = staticCommandSummaries

    /**
     * A null [dynamicCommands] permits offline parsing of an unknown top-level name as an MCP server.
     * A non-null list is authoritative, including an empty list.
     */
    public fun parse(args: List<String>, dynamicCommands: List<DynamicMcpCommand>? = null): CliParseResult =
        parseCliContract(args, dynamicCommands)

    public fun renderRootHelp(dynamicCommands: List<DynamicMcpCommand>? = null): String =
        (parse(emptyList(), dynamicCommands) as CliParseResult.Help).text

    public fun renderDynamicMcpServerHelp(
        server: String,
        summary: String,
        tools: List<DynamicMcpTool>,
    ): String = renderDynamicServerHelp(server, summary, tools)

    public fun renderDynamicMcpToolHelp(
        server: String,
        tool: DynamicMcpTool,
    ): String = renderDynamicToolHelp(server, tool)
}

internal expect fun parseCliContract(args: List<String>, dynamicCommands: List<DynamicMcpCommand>?): CliParseResult
internal expect fun renderDynamicServerHelp(server: String, summary: String, tools: List<DynamicMcpTool>): String
internal expect fun renderDynamicToolHelp(server: String, tool: DynamicMcpTool): String

public const val MaxCliStdinBytes: Int = 1024 * 1024

public data class StdinSpec(public val maxBytes: Int, public val secret: Boolean) {
    init {
        require(maxBytes in 1..MaxCliStdinBytes)
    }
}

public data class DynamicMcpCommand(public val name: String, public val summary: String)

public data class DynamicMcpTool(
    public val name: String,
    public val summary: String,
    public val inputSchemaJson: String? = null,
)

public data class CliCommandSummary(public val id: CliCommandId, public val summary: String)

public enum class CliNamespace { Launcher, Local, RemoteStatic, DynamicMcp }

public enum class CliCommandId(public val namespace: CliNamespace, vararg words: String) {
    Launcher(CliNamespace.Launcher, "launcher"),
    Tui(CliNamespace.Local, "tui"),
    ConfigLogin(CliNamespace.Local, "config", "login"),
    ConfigStatus(CliNamespace.Local, "config", "status"),
    ConfigLogout(CliNamespace.Local, "config", "logout"),
    DaemonRegister(CliNamespace.Local, "daemon", "register"),
    DaemonRun(CliNamespace.Local, "daemon", "run"),
    DaemonEnroll(CliNamespace.Local, "daemon", "enroll"),
    AcpEnvs("acp", "envs"),
    AcpClientList("acp", "client", "list"),
    AcpClientAdd("acp", "client", "add"),
    AcpClientProbe("acp", "client", "probe"),
    AcpClientUsage("acp", "client", "usage"),
    AcpClientDelete("acp", "client", "delete"),
    AgentSpawn("agent", "spawn"),
    AgentList("agent", "list"),
    AgentRead("agent", "read"),
    AgentRename("agent", "rename"),
    AgentStatus("agent", "status"),
    AgentConfigGet("agent", "config", "get"),
    AgentConfigSet("agent", "config", "set"),
    AgentCommit("agent", "commit"),
    AgentSubmit("agent", "submit"),
    AgentResume("agent", "resume"),
    AgentStop("agent", "stop"),
    AgentThrow("agent", "throw"),
    AgentFork("agent", "fork"),
    AgentCompact("agent", "compact"),
    AgentClearPending("agent", "clear-pending"),
    AgentRevert("agent", "revert"),
    AgentSql("agent", "sql"),
    AskCreate("ask", "create"),
    AskList("ask", "list"),
    AskGet("ask", "get"),
    AskAnswer("ask", "answer"),
    AskWait("ask", "wait"),
    EnvironmentList("environment", "list"),
    EnvironmentConnect("environment", "connect"),
    EnvironmentRename("environment", "rename"),
    EnvironmentRemove("environment", "remove"),
    EventAwait("event", "await"),
    HookList("hook", "list"),
    HookAdd("hook", "add"),
    HookRemove("hook", "remove"),
    Image("image"),
    McpList("mcp", "list"),
    McpStatus("mcp", "status"),
    McpAdd("mcp", "add"),
    McpRemove("mcp", "remove"),
    McpReconnect("mcp", "reconnect"),
    McpEnable("mcp", "enable"),
    McpDisable("mcp", "disable"),
    McpLogout("mcp", "logout"),
    McpLogin("mcp", "login"),
    ProviderList("provider", "list"),
    ProviderAddCodexApi("provider", "add-codex-api"),
    ProviderAddDeepSeekResponses("provider", "add-deepseek-responses"),
    ProviderAddGeminiInteractions("provider", "add-gemini-interactions"),
    ProviderUpdate("provider", "update"),
    ProviderDelete("provider", "delete"),
    ProviderTest("provider", "test"),
    ProviderRouting("provider", "routing"),
    ProviderModelsRefresh("provider", "models", "refresh"),
    ProviderLogin("provider", "login"),
    ScheduleCreate("schedule", "create"),
    ScheduleList("schedule", "list"),
    ScheduleUpdate("schedule", "update"),
    ScheduleDelete("schedule", "delete"),
    Search("search"),
    SessionList("session", "list"),
    SessionSpawn("session", "spawn"),
    SessionRename("session", "rename"),
    SessionArchive("session", "archive"),
    SessionUnarchive("session", "unarchive"),
    SessionDelete("session", "delete"),
    SettingsGet("settings", "get"),
    SettingsSet("settings", "set"),
    ShellList("shell", "list"),
    ShellRefresh("shell", "refresh"),
    ShellAdd("shell", "add"),
    ShellUpdate("shell", "update"),
    ShellRemove("shell", "remove"),
    ShellSetDefault("shell", "set-default"),
    TerminalSpawn("terminal", "spawn"),
    TerminalList("terminal", "list"),
    TerminalDetails("terminal", "details"),
    TerminalRead("terminal", "read"),
    TerminalWrite("terminal", "write"),
    TerminalKill("terminal", "kill"),
    ToolList("tool", "list"),
    ;

    private constructor(vararg words: String) : this(CliNamespace.RemoteStatic, *words)

    public val path: List<String> = words.toList()
}

public sealed interface CliCommand {
    public val namespace: CliNamespace

    public data class Static(public val id: CliCommandId) : CliCommand {
        override val namespace: CliNamespace get() = id.namespace
    }

    public data class DynamicMcp(public val server: String, public val tool: String?) : CliCommand {
        override val namespace: CliNamespace get() = CliNamespace.DynamicMcp
    }
}

/** The connection overrides are never included in the remote argv or rendered in logs. */
public class CliBackendOptions(public val backendUrl: String?, public val token: String?) {
    override fun toString(): String =
        "CliBackendOptions(hasBackendUrl=${backendUrl != null}, hasToken=${token != null})"
}

public class CliArguments internal constructor(
    public val positionals: List<String>,
    private val options: Map<String, List<String>>,
) {
    public fun option(name: String): String? = values(name).singleOrNull()
    public fun flag(name: String): Boolean = name in options
    public fun values(name: String): List<String> = options[name].orEmpty()
    public fun typeFilter(): Set<String>? =
        options["--types"]?.flatMap { it.split(',') }?.toSet()
}

public sealed interface CliParseResult {
    public data class Help(
        public val text: String,
        public val isRoot: Boolean,
        public val backend: CliBackendOptions? = null,
        public val dynamicTarget: CliCommand.DynamicMcp? = null,
    ) : CliParseResult

    public data class UsageError(
        public val text: String,
        public val namespace: CliNamespace?,
        public val exitCode: Int = 2,
        public val backend: CliBackendOptions? = null,
    ) : CliParseResult

    public class ParsedCommand(
        public val command: CliCommand,
        public val arguments: CliArguments,
        public val backend: CliBackendOptions?,
        public val stdinSpec: StdinSpec?,
        public val remoteArgs: List<String>,
    ) : CliParseResult
}
