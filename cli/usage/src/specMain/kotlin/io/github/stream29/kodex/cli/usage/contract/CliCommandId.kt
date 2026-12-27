package io.github.stream29.kodex.cli.usage.contract

import io.github.stream29.kodex.identity.ResourceScope

private const val messageInput = "--message TEXT | --file PATH"
private const val jsonInput = "--json JSON | --file PATH"
private const val sessionStart = "[--name NAME] [$messageInput]"
private const val triggerChoice = "--delay-seconds SECONDS | --at INSTANT | --cron EXPR"

public enum class CliNamespace { Launcher, Local, RemoteStatic, DynamicMcp }

/** A null result is invalid input. Only an effective settings read has no resource owner. */
public enum class CliScope(public val owner: ResourceScope?) {
    User(ResourceScope.User), Tenant(ResourceScope.Tenant), Effective(null);

    public companion object {
        public fun parse(value: String?, settingsRead: Boolean = false): CliScope? = when (value) {
            null -> if (settingsRead) Effective else User
            "user" -> User
            "tenant" -> Tenant
            "effective" -> Effective.takeIf { settingsRead }
            else -> null
        }
    }
}

/** Remote static CLI commands known to the server. Local commands live in [LocalCliCommandId]. */
public enum class CliCommandId(
    command: String,
    synopsis: String = "",
) {
    AcpEnvs("acp envs"),
    AcpClientList("acp client list"),
    AcpClientAdd("acp client add", "[--id ID] --name NAME --env ENV_NAME --command CMD [--arg ARG]... [--probe]"),
    AcpClientProbe("acp client probe", "--id ID [--cwd DIR]"),
    AcpClientUsage("acp client usage", "ID [--cached | --max-age SECONDS]"),
    AcpClientDelete("acp client delete", "--id ID"),
    AcpClientTransferScope("acp client transfer-scope", "--id ID --target-scope user|tenant"),
    AgentSpawn("agent spawn", "[--root] $sessionStart"),
    AgentList("agent list", "[--parent ID] [--types TYPE[,TYPE...]]... [--offset N] [--limit N]"),
    AgentRead("agent read", "--agent ID [--types TYPE,...] [--from INDEX] [--to INDEX] [--first N | --last N] [--expected-epoch EPOCH]"),
    AgentRename("agent rename", "--agent ID --name TEXT"),
    AgentStatus("agent status", "--agent ID [--compact-command ID]"),
    AgentConfigGet("agent config get", "[--agent ID]"),
    AgentConfigSet("agent config set", "[--agent ID] --resume true|false [--cwd ENV:DIR] [--model MODEL | --acp-client ID]"),
    AgentCommit("agent commit", "[--agent ID] --message TEXT"),
    AgentSubmit("agent submit", "--agent ID ($messageInput)"),
    AgentResume("agent resume", "--agent ID"),
    AgentStop("agent stop", "--agent ID"),
    AgentThrow("agent throw", "($messageInput)"),
    AgentFork("agent fork", "--agent ID"),
    AgentCompact("agent compact", "--agent ID --resume true|false"),
    AgentRevert("agent revert", "--agent ID --until-exclusive INDEX --expected-epoch EPOCH --resume true|false"),
    AgentSql("agent sql", "(--query SQL | --file PATH | --schema)"),
    AskCreate("ask create", "[--agent ID] ($jsonInput) [--wait]"),
    AskList("ask list", "[--agent ID]"),
    AskGet("ask get", "ASK-ID"),
    AskAnswer("ask answer", "CHILD:LOCAL ($jsonInput) [--expected-revert-clock CLOCK]"),
    AskWait("ask wait", "ASK-ID"),
    EnvironmentList("environment list"),
    EnvironmentConnect("environment connect", "[--name NAME] [--foreground]"),
    EnvironmentRename("environment rename", "NAME NEW-NAME"),
    EnvironmentRemove("environment remove", "NAME"),
    EnvironmentTransferScope("environment transfer-scope", "NAME --target-scope user|tenant"),
    EventAwait("event await", "(--event ID... [--timeout SEC] | --timeout SEC) [--message TEXT]"),
    HookList("hook list", "[--scope all|backend|frontend]"),
    HookAdd("hook add", "--name NAME --env ENV_NAME --command COMMAND [--scope backend|frontend]"),
    HookRemove("hook remove", "--name NAME [--scope backend|frontend]"),
    Image("image", "--prompt PROMPT [--image PATH]... [--env ENV_NAME] [--agent ID] [--gif]"),
    McpList("mcp list"),
    McpStatus("mcp status", "SERVER"),
    McpAdd("mcp add", "SERVER (--url URL [--oauth [--oauth-scope SCOPE]...] | --env ENV_NAME --command COMMAND) [--disabled]"),
    McpRemove("mcp remove", "SERVER"),
    McpReconnect("mcp reconnect", "SERVER"),
    McpEnable("mcp enable", "SERVER"),
    McpDisable("mcp disable", "SERVER"),
    McpLogout("mcp logout", "SERVER"),
    McpLogin("mcp login", "SERVER"),
    McpTransferScope("mcp transfer-scope", "SERVER --target-scope user|tenant"),
    ProviderList("provider list"),
    ProviderAddCodexApi("provider add-codex-api", "--label LABEL --base-url URL (--api-key KEY | --file PATH) [--capability CAP]..."),
    ProviderAddDeepSeekResponses("provider add-deepseek-responses", "--label LABEL --file PATH [--base-url URL] [--capability CAP]..."),
    ProviderAddGeminiInteractions("provider add-gemini-interactions", "--label LABEL --file PATH [--store true|false]"),
    ProviderUpdate("provider update", "ID [--label LABEL] [--base-url URL] [--api-key KEY | --file PATH] [--capability CAP]..."),
    ProviderDelete("provider delete", "ID"),
    ProviderTest("provider test", "ID"),
    ProviderRouting("provider routing", "[--web-search ID|none|default] [--image ID|none|default]"),
    ProviderModelsList("provider models list", "ID"),
    ProviderModelsRefresh("provider models refresh", "ID"),
    ProviderLogin("provider login", "[--label LABEL | --relogin ID]"),
    ProviderTransferScope("provider transfer-scope", "ID --target-scope user|tenant"),
    ScheduleCreate("schedule create", "[--agent ID] --description TEXT ($messageInput) ($triggerChoice)"),
    ScheduleList("schedule list", "[--agent ID | --all]"),
    ScheduleUpdate("schedule update", "SCHEDULE-ID [--description TEXT] [$messageInput] [--enabled true|false] [$triggerChoice]"),
    ScheduleDelete("schedule delete", "SCHEDULE-ID"),
    Search("search", "[--agent ID] (--query QUERY [--domain DOMAIN]... [--recency DAYS] | $jsonInput)"),
    SessionList("session list", "[--include-archived]"),
    SessionSpawn("session spawn", sessionStart),
    SessionRename("session rename", "--agent ID --name TEXT"),
    SessionArchive("session archive", "--agent ID"),
    SessionUnarchive("session unarchive", "--agent ID"),
    SessionDelete("session delete", "--agent ID"),
    SettingsGet("settings get", "[--scope user|tenant|effective]"),
    SettingsSet("settings set", "($jsonInput)"),
    ShellList("shell list", "[--env ENV_NAME]"),
    ShellRefresh("shell refresh", "[--env ENV_NAME]"),
    ShellAdd("shell add", "NAME [--env ENV_NAME] --base DIRECT_SHELL (--script SCRIPT | --file PATH) [--description TEXT]"),
    ShellUpdate("shell update", "NAME [--env ENV_NAME] [--base DIRECT_SHELL] [--script SCRIPT | --file PATH] [--description TEXT]"),
    ShellRemove("shell remove", "NAME [--env ENV_NAME]"),
    TerminalSpawn("terminal spawn", "[--env ENV_NAME] [--cwd DIR] [--shell SHELL] [--timeout SECONDS] (COMMAND | --file PATH)"),
    TerminalList("terminal list", "[--env ENV_NAME]"),
    TerminalDetails("terminal details", "TERMINAL-ID"),
    TerminalRead("terminal read", "TERMINAL-ID [--offset BYTES] [--limit BYTES | --follow]"),
    TerminalWrite("terminal write", "TERMINAL-ID [CHARS | --file PATH] [--eof]"),
    TerminalKill("terminal kill", "TERMINAL-ID"),
    ToolList("tool list"),
    ;

    public val path: List<String> = command.split(' ')
    public val acceptsWriteScope: Boolean get() = when (this) {
        AcpClientAdd, AcpClientProbe, AcpClientUsage, AcpClientDelete,
        EnvironmentConnect, EnvironmentRename, EnvironmentRemove,
        McpAdd, McpRemove, McpReconnect, McpEnable, McpDisable, McpLogout, McpLogin,
        ProviderAddCodexApi, ProviderAddDeepSeekResponses, ProviderAddGeminiInteractions,
        ProviderUpdate, ProviderDelete, ProviderTest, ProviderRouting, ProviderModelsRefresh, ProviderLogin,
        SettingsSet, ShellRefresh, ShellAdd, ShellUpdate, ShellRemove -> true
        else -> false
    }
    private val baseCommandLine = "kodex $command $synopsis".trimEnd()
    public val commandLine: String get() = baseCommandLine +
        if (acceptsWriteScope) " [--scope user|tenant]" else ""
}

/** Built-in top-level CLI domain ownership derived from [LocalCliCommandId] and [CliCommandId]. */
public val cliTopLevelNamespaces: Map<String, CliNamespace> = buildCliTopLevelNamespaces(
    localCommands = LocalCliCommandId.entries,
    remoteCommands = CliCommandId.entries,
)

private fun buildCliTopLevelNamespaces(
    localCommands: List<LocalCliCommandId>,
    remoteCommands: List<CliCommandId>,
): Map<String, CliNamespace> = buildMap {
    val fullPaths = mutableSetOf<List<String>>()
    fun register(path: List<String>, namespace: CliNamespace, command: Any) {
        check(path.isNotEmpty() && path.none(String::isBlank)) {
            "CLI command path must be non-empty and non-blank: $command"
        }
        check(fullPaths.add(path)) {
            "Duplicate CLI command path: ${path.joinToString(" ")}"
        }
        val top = path.first()
        val existing = put(top, namespace)
        check(existing == null || existing == namespace) {
            "Conflicting CLI top-level namespace for '$top': $existing vs $namespace"
        }
    }
    for (command in localCommands) {
        val namespace = if (command == LocalCliCommandId.Launcher) CliNamespace.Launcher else CliNamespace.Local
        register(command.path, namespace, command)
    }
    for (command in remoteCommands) {
        register(command.path, CliNamespace.RemoteStatic, command)
    }
}
