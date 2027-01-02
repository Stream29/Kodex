package io.github.stream29.kodex.cli.usage.contract

import io.github.stream29.kodex.identity.ResourceScope

private const val messageInput = "--message TEXT | --file PATH | --stdin"
private const val jsonInput = "--json JSON | --file PATH | --stdin"
private const val codex = "--provider CODEX_ID --model MODEL --reasoning-effort EFFORT [--service-tier priority|flex|ultrafast]"
private const val deepSeek = "--provider DEEPSEEK_ID --model MODEL --reasoning-effort EFFORT"
private const val gemini = "--provider GEMINI_ID --model MODEL [--reasoning-effort LEVEL]"
private const val acp = "--acp-client ID [--acp-config KEY=VALUE]..."
private const val sessionStart = "[--name NAME] [$messageInput] [--cwd ENV:DIR] [$codex | $deepSeek | $gemini | $acp]"
private const val configTarget =
    "$codex [--llm-kind codex] | $deepSeek [--llm-kind deepseek] | $gemini [--llm-kind gemini] | $acp"
private const val triggerChoice = "--delay-seconds SECONDS | --at INSTANT | --cron EXPR"
private const val providerModelOverrides =
    "[--extra-model ID]... [--model-override PATTERN:SPEC... | --model-override-json JSON]"

public enum class CliNamespace { Launcher, Local, RemoteStatic, DynamicMcp }

/** Deliverable category for a remote static CLI command. Only [Operation] wraps stdout in an envelope. */
public enum class CliCommandOutputMode {
    Operation,
    Content,
    NativeResult,
    Stream,
}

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

/** Ordered CLI hook section tokens shared by command synopses, syntax parsing, and execution. */
public enum class CliHookSection(public val token: String) {
    Backend("backend"),
    Frontend("frontend"),
    ;

    public companion object {
        public const val allToken: String = "all"
        public val writeChoices: String = entries.joinToString("|", transform = CliHookSection::token)
        public val listChoices: String = "$allToken|$writeChoices"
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
    AgentRead("agent read", "--agent ID [--types TYPE,...] [--from INDEX] [--to INDEX] [--first N | --last N]"),
    AgentRename("agent rename", "--agent ID --name TEXT"),
    AgentStatus("agent status", "--agent ID [--compact-command ID [--revert-clock CLOCK]]"),
    AgentConfigGet("agent config get", "[--agent ID]"),
    AgentConfigSet("agent config set", "[--agent ID] [--resume true|false] (--cwd ENV:DIR | [--cwd ENV:DIR] ($configTarget))"),
    AgentCommit("agent commit", "[--agent ID] --message TEXT"),
    AgentSubmit("agent submit", "--agent ID ($messageInput)"),
    AgentResume("agent resume", "--agent ID"),
    AgentStop("agent stop", "--agent ID"),
    AgentThrow("agent throw", "($messageInput)"),
    AgentFork("agent fork", "--agent ID"),
    AgentCompact("agent compact", "--agent ID [--resume true|false]"),
    AgentRevert("agent revert", "--agent ID --until-exclusive INDEX --resume true|false"),
    AgentSql("agent sql", "(--query SQL | --file PATH | --stdin | --schema)"),
    AskCreate("ask create", "[--agent ID] ($jsonInput) [--wait]"),
    AskList("ask list", "[--agent ID]"),
    AskGet("ask get", "ASK-ID"),
    AskAnswer("ask answer", "CHILD:LOCAL ($jsonInput)"),
    AskWait("ask wait", "ASK-ID"),
    EnvironmentList("environment list"),
    EnvironmentConnect("environment connect", "[--name NAME] [--foreground]"),
    EnvironmentRename("environment rename", "NAME NEW-NAME"),
    EnvironmentRemove("environment remove", "NAME"),
    EnvironmentTransferScope("environment transfer-scope", "NAME --target-scope user|tenant"),
    EventAwait("event await", "(--event ID... [--timeout SEC] | --timeout SEC) [--message TEXT]"),
    HookList("hook list", "[--scope ${CliHookSection.listChoices}]"),
    HookAdd("hook add", "--name NAME --env ENV_NAME --command COMMAND [--scope ${CliHookSection.writeChoices}]"),
    HookRemove("hook remove", "--name NAME [--scope ${CliHookSection.writeChoices}]"),
    Image("image", "--prompt PROMPT [--image PATH]... [--env ENV_NAME] [--agent ID] [--gif]"),
    ProviderList("llm list"),
    ProviderAddCodexApi("llm add-codex-api", "--label LABEL --base-url URL (--api-key KEY | --file PATH | --stdin) [--capability CAP]... $providerModelOverrides"),
    ProviderAddDeepSeekResponses("llm add-deepseek-responses", "--label LABEL (--file PATH | --stdin) [--base-url URL] [--capability CAP]... $providerModelOverrides"),
    ProviderAddGeminiInteractions("llm add-gemini-interactions", "--label LABEL (--file PATH | --stdin) [--store true|false] $providerModelOverrides"),
    ProviderUpdate("llm update", "ID [--label LABEL] [--base-url URL] [--api-key KEY | --file PATH | --stdin] [--capability CAP]... [--extra-model ID... | --clear-extra-models] [--model-override PATTERN:SPEC... | --model-override-json JSON | --clear-model-overrides]"),
    ProviderDelete("llm delete", "ID"),
    ProviderTest("llm test", "ID"),
    ProviderRouting("llm routing", "[--web-search ID|none|default] [--image ID|none|default]"),
    ProviderModelsList("llm models list", "ID"),
    ProviderModelsRefresh("llm models refresh", "ID"),
    ProviderLogin("llm login", "[--label LABEL | --relogin ID]"),
    ProviderTransferScope("llm transfer-scope", "ID --target-scope user|tenant"),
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
    ScheduleCreate("schedule create", "[--agent ID] --description TEXT ($messageInput) ($triggerChoice)"),
    ScheduleList("schedule list", "[--agent ID | --all]"),
    ScheduleUpdate("schedule update", "SCHEDULE-ID [--description TEXT] [$messageInput] [--enabled true|false] [$triggerChoice]"),
    ScheduleDelete("schedule delete", "SCHEDULE-ID"),
    ScriptList("script list", "[--env ENV_NAME]"),
    ScriptRefresh("script refresh", "[--env ENV_NAME]"),
    ScriptAdd("script add", "NAME [--env ENV_NAME] --base BUILT_IN_INTERPRETER (--script SCRIPT | --file PATH | --stdin) [--description TEXT]"),
    ScriptUpdate("script update", "NAME [--env ENV_NAME] [--base BUILT_IN_INTERPRETER] [--script SCRIPT | --file PATH | --stdin] [--description TEXT]"),
    ScriptRemove("script remove", "NAME [--env ENV_NAME]"),
    ScriptSpawn("script spawn", "[--env ENV_NAME] [--cwd DIR] [--interpreter NAME] [--timeout SECONDS] (SCRIPT | --file PATH | --stdin)"),
    ScriptRuns("script runs", "[--env ENV_NAME]"),
    ScriptDetails("script details", "RUN-ID"),
    ScriptRead("script read", "RUN-ID [--offset BYTES] [--limit BYTES | --follow]"),
    ScriptWrite("script write", "RUN-ID [CHARS | --file PATH | --stdin] [--eof]"),
    ScriptKill("script kill", "RUN-ID"),
    Search("search", "[--agent ID] (--query QUERY [--domain DOMAIN]... [--recency DAYS] | $jsonInput)"),
    SessionList("session list", "[--include-archived]"),
    SessionSpawn("session spawn", sessionStart),
    SessionRename("session rename", "--agent ID --name TEXT"),
    SessionArchive("session archive", "--agent ID"),
    SessionUnarchive("session unarchive", "--agent ID"),
    SessionDelete("session delete", "--agent ID"),
    SettingsGet("settings get", "[--scope user|tenant|effective]"),
    SettingsSet("settings set", "($jsonInput)"),
    ToolList("tool list"),
    ;

    public val path: List<String> = command.split(' ')
    public val acceptsWriteScope: Boolean get() = when (this) {
        AcpClientAdd, AcpClientProbe, AcpClientUsage, AcpClientDelete,
        EnvironmentConnect, EnvironmentRename, EnvironmentRemove,
        McpAdd, McpRemove, McpReconnect, McpEnable, McpDisable, McpLogout, McpLogin,
        ProviderAddCodexApi, ProviderAddDeepSeekResponses, ProviderAddGeminiInteractions,
        ProviderUpdate, ProviderDelete, ProviderTest, ProviderRouting, ProviderModelsRefresh, ProviderLogin,
        SettingsSet, ScriptRefresh, ScriptAdd, ScriptUpdate, ScriptRemove -> true
        else -> false
    }
    public val defaultOutputMode: CliCommandOutputMode
        get() = when (this) {
            AcpEnvs, AcpClientList, AcpClientAdd, AcpClientProbe, AcpClientUsage, AcpClientDelete, AcpClientTransferScope,
            AgentSpawn, AgentList, AgentRead, AgentRename, AgentStatus, AgentConfigGet, AgentConfigSet,
            AgentCommit, AgentSubmit, AgentResume, AgentStop, AgentThrow, AgentFork, AgentCompact, AgentRevert, AgentSql,
            AskCreate, AskList, AskGet, AskAnswer,
            EnvironmentList, EnvironmentConnect, EnvironmentRename, EnvironmentRemove, EnvironmentTransferScope,
            HookList, HookAdd, HookRemove,
            McpList, McpStatus, McpAdd, McpRemove, McpReconnect, McpEnable, McpDisable, McpLogout, McpLogin, McpTransferScope,
            ProviderList, ProviderAddCodexApi, ProviderAddDeepSeekResponses, ProviderAddGeminiInteractions,
            ProviderUpdate, ProviderDelete, ProviderTest, ProviderRouting, ProviderModelsList, ProviderModelsRefresh,
            ProviderLogin, ProviderTransferScope,
            ScheduleCreate, ScheduleList, ScheduleUpdate, ScheduleDelete,
            SessionList, SessionSpawn, SessionRename, SessionArchive, SessionUnarchive, SessionDelete,
            SettingsGet, SettingsSet,
            ScriptList, ScriptRefresh, ScriptAdd, ScriptUpdate, ScriptRemove,
            ScriptSpawn, ScriptRuns, ScriptDetails, ScriptWrite, ScriptKill,
            -> CliCommandOutputMode.Operation

            Image, Search, ToolList, ScriptRead -> CliCommandOutputMode.Content

            AskWait, EventAwait -> CliCommandOutputMode.NativeResult
        }

    public fun outputMode(wait: Boolean = false, follow: Boolean = false): CliCommandOutputMode = when (this) {
        AskCreate -> if (wait) CliCommandOutputMode.NativeResult else CliCommandOutputMode.Operation
        ScriptRead -> if (follow) CliCommandOutputMode.Stream else CliCommandOutputMode.Content
        else -> defaultOutputMode
    }
    private val baseCommandLine = "kodex $command $synopsis".trimEnd()
    public val commandLine: String get() = baseCommandLine +
        if (acceptsWriteScope) " [--scope user|tenant]" else ""
}

/**
 * Built-in top-level CLI domain ownership derived from [LocalCliCommandId] and [CliCommandId].
 * On Wasm, eager construction of either derived index can read [CliCommandId.entries] during enum initialization.
 */
public val cliTopLevelNamespaces: Map<String, CliNamespace> by lazy {
    buildCliTopLevelNamespaces(
        localCommands = LocalCliCommandId.entries,
        remoteCommands = CliCommandId.entries,
    )
}

/** Retired top-level CLI names kept reserved so MCP servers cannot claim them or intercept legacy invocations. */
public val retiredCliTopLevelNames: Set<String> = setOf("shell", "terminal", "provider", "tui")

/** Active and retired top-level CLI names reserved against dynamic MCP mounting. */
public val cliReservedTopLevelNames: Set<String> by lazy {
    buildSet {
        addAll(cliTopLevelNamespaces.keys)
        for (retired in retiredCliTopLevelNames) {
            check(retired !in cliTopLevelNamespaces) {
                "Retired CLI top-level name '$retired' must not also be active."
            }
            add(retired)
        }
    }
}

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
