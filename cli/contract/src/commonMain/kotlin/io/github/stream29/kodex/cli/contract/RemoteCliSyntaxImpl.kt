package io.github.stream29.kodex.cli.contract

import com.github.ajalt.clikt.core.UsageError
import io.github.stream29.kodex.agentschedule.contract.formatZonedCron
import io.github.stream29.kodex.agentschedule.contract.parseZonedCron
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.app.settings.contract.GeminiStorageDisclosure
import io.github.stream29.kodex.cli.usage.contract.CliCommandId.*
import io.github.stream29.kodex.cli.usage.contract.CliHookSection
import io.github.stream29.kodex.cli.usage.contract.CliScope
import io.github.stream29.kodex.cli.usage.contract.normalizeSingleLineAgentName
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentNameMatch
import io.github.stream29.kodex.env.protocol.QualifiedCwd
import io.github.stream29.kodex.env.protocol.matchEnvironmentName
import io.github.stream29.kodex.env.protocol.parseQualifiedCwd
import io.github.stream29.kodex.openai.KnownReasoningEffortSerializer
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.MaxImageGifFrameCount
import io.github.stream29.kodex.rpc.models.MaxImageGifFrameDurationMs
import io.github.stream29.kodex.rpc.models.MaxImageReferenceImages
import io.github.stream29.kodex.rpc.models.MinImageGifFrameCount
import io.github.stream29.kodex.rpc.models.MinImageGifFrameDurationMs
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val timeoutSeconds = Regex("^[1-9][0-9]*$")

private const val eventAwaitHelp =
    "Use `kodex event await` to wait for any listed event or `--timeout` to arrive. " +
        "Managed ACP always requires `--timeout`; pass `--event` for known targets—a child's `completion_event_id`, " +
        "a script run's `exited_event_id`, a question's `resolved_event_id`, or a cross-session event. " +
        "Explicit `--event` targets do not block other events; omit `--event` only for a pure timed wait. " +
        "A hit or timeout returns JSON on stdout (exit 0) and continues this prompt; other events trigger " +
        "session/cancel and arrive next prompt.\n\n" +
        "External scripts and script runs require at least one `--event` and may omit `--timeout` to wait indefinitely. " +
        "Inspect the JSON result even on exit 0 (`retired` is external-only and means the target can no longer occur). " +
        "After a disconnect, rerun with the same `--event` IDs. Do not poll, use `sleep`, or create a `kodex schedule` " +
        "to wait; schedules deliver messages directly and cannot be awaited."

private fun askCreateHelp(allowStdin: Boolean): String {
    val inputRule = if (allowStdin) {
        "Provide one JSON object via exactly one of --json, --file [ENV:]PATH, or --stdin."
    } else {
        "Provide one JSON object via --json or --file [ENV:]PATH (not both)."
    }
    return """
    A root Agent asks the user; a subagent asks only its direct parent. A caller can create only for itself.
    $inputRule Required: questions is a non-empty array of objects with non-blank string fields id, header, and question; ids must be distinct and no value may contain NUL (\u0000). Optional per question: options as {label, description} objects with distinct non-blank labels (the host adds Other and Skip automatically; do not add placeholders). Optional booleans (default false): isSecret masks and redacts non-skip answers; isMultiSelect allows multiple choices plus an optional Other note. Omit autoResolutionMs.

    Returns a receipt with resolved_event_id and revert_clock unless --wait is set. With --wait, only the answer is returned; disconnect attempts to withdraw the question, though an answer may already have won. For durable waits, create without --wait and pass resolved_event_id to await_event (Built-in) or kodex event await --timeout (managed ACP). On an unknown outcome, inspect kodex ask get AGENT:LOCAL or kodex ask list --agent ID; use kodex ask wait AGENT:LOCAL to observe, and stop rather than duplicating an unidentifiable question.
""".trimIndent()
}

private fun askAnswerHelp(allowStdin: Boolean): String {
    val inputRule = if (allowStdin) {
        "Use the full ASK-ID (AGENT:LOCAL) and one JSON object via exactly one of --json, --file [ENV:]PATH, or --stdin."
    } else {
        "Use the full ASK-ID (AGENT:LOCAL) and one JSON object via --json or --file [ENV:]PATH (not both)."
    }
    return """
    Only the user can answer a root Agent's question; only a subagent's direct parent can answer its question.
    $inputRule The required answers object uses question IDs (questions[].id, not ASK-ID) as keys. Each value has a required answers array of non-blank strings (bare CLI free text allowed), optional nullable user_note, and optional skipped boolean (default false). For a skip, set skipped=true, answers=[], and omit or null user_note (even "" is rejected); otherwise at least one of answers or user_note must be non-empty, with no NUL (\u0000). --file reads a regular UTF-8 file; a user answering a root can use an online environment and absolute path (or ~/path), and a parent answering a child can use a path relative to its host cwd.

    The first valid answer wins if the question is pending under the write lock, even after a revert. Each command binds independently without a clock flag; success returns the actual resolved_revert_clock. On an unknown outcome, inspect kodex ask get AGENT:LOCAL; never retry automatically. Stop if missing, answered, or uncertain; if pending, reconfirm intent because a revert can restore an old answer.
""".trimIndent()
}

private const val scriptReadHelp =
    "Without --follow, reads once non-destructively and prints only UTF-8 text. Whitespace, newlines, " +
        "an unterminated final line and control characters are preserved; an empty slice prints nothing. " +
        "Pipeline example: kodex script read ID | tail -n 100.\n\n" +
        "--offset and --limit address raw source bytes (not characters); the omission marker does not " +
        "count toward --limit. A short --limit or an --offset inside a multi-byte UTF-8 character can " +
        "return fewer characters or nothing; re-read from the same requested offset with a wider limit " +
        "(at least 4 bytes for an incomplete character) or wait for more output (a final incomplete " +
        "character may be counted as omitted). Invalid UTF-8 in the returned slice becomes U+FFFD. If " +
        "bytes between retained head and tail were dropped, the literal marker " +
        "\"\\n... N bytes omitted ...\\n\" is inserted in place, even when head or tail is empty. The same " +
        "marker can occur as literal output.\n\n" +
        "One-shot text has no offset, cursor, next byte position, status, total size or structured gap; " +
        "do not derive a byte cursor or a read receipt from it. script details gives a total at a " +
        "separate time. With --follow (-f; incompatible with --limit, accepts --offset), stdout is JSON " +
        "lines with status, text and byte positions; progress may advance with empty text. Follow waits " +
        "and ends only when the script run is non-running and rendered output reaches totalByteCount, not " +
        "at the first terminal-status line; disconnects resume from the last checkpoint for a bounded " +
        "window, otherwise the outcome is unknown. Exit 0 means the read or follow operation succeeded, " +
        "not the target's exit code or that a downstream pipe consumed the output."

internal val cliGroupHelp: Map<List<String>, String> = mapOf(
    listOf("acp") to "Manage ACP client profiles and discover ACP environments.",
    listOf("acp", "client") to "Manage ACP client profiles.",
    listOf("agent") to "Inspect and control an Agent.",
    listOf("agent", "config") to "Read or change an Agent's execution configuration.",
    listOf("ask") to "Create, inspect, and answer structured questions.",
    listOf("environment") to "Manage execution environments.",
    listOf("event") to "Wait for events or a timeout.",
    listOf("hook") to "Manage notification hooks.",
    listOf("llm") to "Manage LLM and tool providers.",
    listOf("llm", "models") to "Manage provider model catalogs.",
    listOf("mcp") to "Manage MCP servers.",
    listOf("schedule") to "Manage persisted schedules.",
    listOf("script") to "Manage interpreters, custom scripts, and script runs.",
    listOf("session") to "List and manage independent sessions.",
    listOf("settings") to "Read or replace backend settings.",
    listOf("tool") to "Discover CLI and MCP tool commands.",
)

private fun opt(name: String, value: String, help: String, short: String? = null, repeat: Boolean = false) =
    CliOption("--$name", value, help, listOfNotNull(short?.let { "-$it" }), repeat)

private fun flag(name: String, help: String, short: String? = null) =
    CliOption("--$name", description = help, aliases = listOfNotNull(short?.let { "-$it" }))

private fun operand(name: String, optional: Boolean = false) = listOf(CliOperand(name, optional))

private val file = opt("file", "[ENV:]PATH", "Read the payload from a Daemon file ([<env>:]<path>).")
private val json = opt("json", "JSON", "Inline JSON payload.")
private val message = opt("message", "TEXT", "Inline UTF-8 message text.")
private val stdinText = flag(
    "stdin",
    "Read UTF-8 text from standard input once to EOF (maximum 1 MiB, not trimmed; '-' is not an alias).",
)
private val stdinJson = flag(
    "stdin",
    "Read JSON payload from standard input once to EOF (maximum 1 MiB UTF-8; '-' is not an alias).",
)
private val stdinSql = flag(
    "stdin",
    "Read one UTF-8 SQL statement from standard input once to EOF (maximum 64 KiB; '-' is not an alias).",
)
private val stdinSecret = flag(
    "stdin",
    "Read the API key from standard input once to EOF (maximum 1 MiB UTF-8; '-' is not an alias).",
)
private val resumeChoice = opt(
    "resume",
    "true|false",
    "Continue inference after success (false stops the turn immediately).",
)
private val optionalResumeChoice = opt(
    "resume",
    "true|false",
    "Execution intent after settlement: true resumes when legally supported, false parks without dropping unfinished work, omit to preserve current execution intent.",
)
private val agent = opt("agent", "ID", "Target Agent ID (may be in another session); does not change the caller.", "a")
private val requiredAgent = agent.copy(description = "Required target Agent ID (may be in another session); does not change the caller.")
private val agentOrCaller = agent.copy(description = "Target Agent ID. Defaults to the calling Agent.")
private val env = opt("env", "ENV_NAME", "Target environment name.", "e")
private val id = opt("id", "ID", "ACP client profile ID.")
private val server = listOf(CliOperand("SERVER", help = "Exact MCP server name; place options before -- if it starts with '-'."))
private val runId = listOf(CliOperand("RUN-ID", help = "Script run ref AGENT:LOCAL, cli:LOCAL, or an existing opaque ref; use -- if it starts with '-'."))
private val askId = operand("ASK-ID")
private val providerId = operand("ID")
private val targetScopeOption = opt("target-scope", "user|tenant", "Target ownership scope (user or tenant).")
private val defaultWriteHookSection: CliHookSection = CliHookSection.Backend
private val hookWriteScopeOption = opt(
    "scope",
    CliHookSection.writeChoices,
    "Settings section to update (default: ${defaultWriteHookSection.token}).",
)
private val shellName = operand("NAME")
private val legacySession = opt("session", "ID", "Removed; use --agent <root-agent-id> instead.").copy(hidden = true)
private const val cwdSyntax =
    "Use <env_name>:<path> or a path (not both); disambiguate drive letters with :env:C:/repo or :path:C:/repo."
private val cwd = opt("cwd", "WORKSPACE", "$cwdSyntax Uses the inherited/default environment when no env is named.")
private val provider = opt("provider", "ID", "Select a Codex, DeepSeek Responses, or Gemini Interactions provider.")
private val llmKind = opt(
    "llm-kind",
    "codex|deepseek|gemini",
    "Explicit LlmConfig branch for delegated agent config set when the provider ID is not visible in the caller's catalog (must match the provider protocol).",
)
private val acpClient = opt("acp-client", "ID", "Select an ACP client profile ID.")
private val acpConfig = opt(
    "acp-config",
    "KEY=VALUE",
    "Complete ACP config override set (repeatable; duplicate keys rejected; omit all for an empty map).",
    repeat = true,
)
private val model = opt(
    "model",
    "MODEL",
    "Exact eligible model slug from llm models list ID (remote baseModels filtered by API/text capability and reasoning options, or effectiveExtraModelIds). Configured extra IDs are unverified and may fail or incur billing.",
)
private val effort = opt(
    "reasoning-effort",
    "EFFORT",
    "Known reasoning effort (none, minimal, low, medium, high, xhigh, max, or auto). Required for Codex and DeepSeek; optional for Gemini (omit for server default). Rejects 'default'.",
)
private val tier = opt(
    "service-tier",
    "TIER",
    "Special Codex service tier: priority, flex, or ultrafast. Omit for standard routing; rejects 'default'. Not supported by DeepSeek or Gemini.",
)
private val providerOptions = listOf(provider, model, effort, tier)
private val spawn = listOf(cwd, provider, acpClient, acpConfig, model, effort, tier)
private val scheduleTrigger = listOf(
    opt("delay-seconds", "SECONDS", "One-shot delay in positive seconds."),
    opt("at", "INSTANT", "One-shot ISO-8601 trigger instant."),
    opt("cron", "EXPR", "Requires CRON_TZ=<IANA_ZONE> <5-field>, e.g. 'CRON_TZ=Asia/Shanghai 0 9 * * 1-5'."),
)
private val scheduleTarget = agent.copy(description = "Root Agent ID. Defaults to the calling Agent (must be root).")
private val scheduleText = listOf(
    opt("description", "TEXT", "Schedule description for the catalog.", "d"),
    message.copy(description = "Message to deliver when the schedule fires."),
    file.copy(description = "Read the message from a Daemon file ([<env>:]<path>)."),
)
private val shellEnv = opt("env", "ENV_NAME", "Target environment (defaults to current Agent or sole online environment).", "e")
private val shellUpsert = listOf(
    shellEnv,
    opt("base", "BUILT_IN_INTERPRETER", "Auto-detected built-in interpreter that executes the script."),
    opt("script", "SCRIPT", "Script to execute with the original script text in KODEX_CMD."),
    file.copy(description = "Read the script from a Daemon file ([<env>:]<path>)."),
    opt("description", "TEXT", "Optional human-readable description."),
)
private val extraModelOption = opt(
    "extra-model",
    "ID",
    "Extra catalog model ID (repeatable; no '*' wildcards). Configured extra IDs are unverified, not proven supported, and may fail or incur billing.",
    repeat = true,
)
private val providerOverrideOptions = listOf(
    extraModelOption,
    opt(
        "model-override",
        "PATTERN:SPEC",
        "Model override rule (repeatable; mutually exclusive with --model-override-json). Supports ctx, pct, auto_compact shorthand, e.g. 'gpt-6*:ctx=256k,pct=95,auto_compact=200k'. Unverified overrides may fail or incur billing.",
        repeat = true,
    ),
    opt(
        "model-override-json",
        "JSON",
        "Strict JSON object or array of ProviderModelOverrideRule objects (mutually exclusive with --model-override; duplicate keys rejected). Supports literal selectors, budget/capability/clear actions, empty sets, and member disable/allow (allow is Gemini only). Unverified overrides may fail or incur billing.",
    ),
)
private val providerModelOptions = listOf(
    opt("summary-model", "MODEL", "Retired: local Handoff does not call a model.").copy(hidden = true),
) + providerOverrideOptions + listOf(
    opt("custom-model", "SPEC", "Retired: use --extra-model and --model-override instead.", repeat = true).copy(hidden = true),
)
private val fullProviderModelOptions = providerModelOptions + listOf(
    opt("compaction", "MODE", "Compaction strategy: local_summary (local Handoff), remote_v2, or disabled (when supported)."),
    opt("image-model", "MODEL", "Image generation model slug."),
)
private val providerKeyFile = file.copy(description = "Read the API key from a Daemon file ([<env>:]<path>).")
private fun providerSecretOptions(allowStdin: Boolean): List<CliOption> = listOf(
    opt(
        "api-key",
        "KEY",
        if (allowStdin) "Prefer --file or --stdin to keep the secret out of process argv."
        else "Prefer --file to keep the secret out of process argv.",
    ),
    providerKeyFile,
)
private val mcpOAuthConfig = listOf(
    opt("client-id", "ID", "Pre-registered OAuth client ID (default: dynamic registration)."),
    opt("client-secret", "SECRET", "Pre-registered OAuth client secret (requires --client-id)."),
    opt("redirect-uri", "URI", "OAuth redirect URI (default: '<backend-url>/oauth/mcp/callback' when available)."),
    opt("authorization-endpoint", "URL", "Explicit OAuth authorization endpoint URL."),
    opt("token-endpoint", "URL", "Explicit OAuth token endpoint URL."),
    opt("resource", "URI", "Explicit OAuth target resource URI."),
    opt("oauth-scope", "SCOPE", "OAuth scope (repeatable or comma-separated).", repeat = true),
)

private fun maybeStdin(allowStdin: Boolean, option: CliOption): List<CliOption> =
    if (allowStdin) listOf(option) else emptyList()

private fun buildRemoteCliLeaves(allowStdin: Boolean): List<CliLeaf> = listOf(
    CliLeaf(AcpEnvs, "Discover online environments for ACP client profiles."),
    CliLeaf(AcpClientList, "List ACP client profiles."),
    CliLeaf(AcpClientAdd, "Create or update an ACP client profile.", listOf(
        opt("id", "ID", "Update an existing profile ID. Omit to create a new profile."),
        opt("name", "NAME", "Client profile name."),
        opt("env", "ENV_NAME", "Target environment name."),
        opt("command", "CMD", "ACP client executable."),
        opt("arg", "ARG", "Executable argument (repeatable).", repeat = true),
        opt("default", "KEY=VALUE", "Default config option (repeatable).", repeat = true),
        flag("probe", "Probe the saved profile and return its discovered config options."),
    )) {
        required("--name", "--env", "--command")
        ParsedStaticArgs.None
    },
    CliLeaf(AcpClientProbe, "Discover and cache an ACP profile's config options.", listOf(
        id, opt("cwd", "DIR", "Working directory on the target environment."),
    )) {
        required("--id")
        ParsedStaticArgs.None
    },
    CliLeaf(AcpClientUsage, "Read an ACP client's account quota as JSON.", listOf(
        flag("cached", "Read cached usage without starting a refresh."),
        opt("max-age", "SECONDS", "Refresh only if the cached usage is at least this old."),
    ), operand("ID")) {
        exclusive("--cached", "--max-age")
        ParsedStaticArgs.None
    },
    CliLeaf(AcpClientDelete, "Delete an ACP client profile.", listOf(id)) {
        required("--id")
        ParsedStaticArgs.None
    },
    CliLeaf(AcpClientTransferScope, "Transfer an ACP client profile between private and tenant scopes.", listOf(id, targetScopeOption)) {
        required("--id")
        parseTargetScope()
    },
    CliLeaf(
        AgentSpawn,
        "Create a child agent or a new session.",
        listOf(
            flag("root", "Create an independent root Session instead of a direct child of the calling Agent."),
            opt("name", "NAME", "Required for a child; optional for a root Session."), message, file,
        ) + maybeStdin(allowStdin, stdinText) + spawn,
        epilog = (if (allowStdin) {
            "With a calling Agent invocation (and no --root), creates a child: --name and exactly one of --message, --file, or --stdin is required (task text must not be blank). " +
                "With --root or no calling Agent invocation, creates a root Session: --name and initial input (--message, --file, or --stdin, mutually exclusive; empty string rejected when provided) are optional. "
        } else {
            "With a calling Agent invocation (and no --root), creates a child: --name and exactly one of --message or --file are required (task text must not be blank). " +
                "With --root or no calling Agent invocation, creates a root Session: --name and initial input (--message or --file, mutually exclusive; empty string rejected when provided) are optional. "
        }) +
            "Omit all model and ACP options to inherit the complete configuration from the source Agent or effective default; otherwise supply a complete group (Codex/DeepSeek: --provider, --model, --reasoning-effort, optional Codex --service-tier priority|flex|ultrafast; Gemini: --provider, --model, optional --reasoning-effort; ACP: --acp-client with the full --acp-config set). Mixing, partial groups, duplicate --acp-config keys, and 'default' placeholders are rejected.",
        stdinSpec = CliStdinSpec(CliStdinKind.Text),
    ) {
        val acpOverrides = validateSpawnOptions()
        if (allowStdin) exclusive("--message", "--file", "--stdin") else exclusive("--message", "--file")
        ParsedStaticArgs.AcpOverrides(acpOverrides)
    },
    CliLeaf(
        AgentList,
        "List agents by recent activity.",
        listOf(
            opt("parent", "ID", "Select only direct children of this Agent."),
            opt("types", "TYPE[,TYPE...]", "Repeatable: ${AgentSessionType.entries.joinToString { it.wireName }}.", repeat = true),
            opt("offset", "N", "Skip N results (default 0)."),
            opt("limit", "N", "Return 1..200 results (default 20)."),
        ),
        epilog = "Defaults to unarchived root Agents.",
    ) {
        val parentAgentId = intRange("--parent", 0..Int.MAX_VALUE)
        val offset = intRange("--offset", 0..Int.MAX_VALUE) ?: 0
        val limit = intRange("--limit", 1..200) ?: 20
        val sessionTypes = typeFilter()?.also { types ->
            types.forEach { type ->
                requireSyntax(AgentSessionType.entries.any { it.wireName == type }) { "Invalid session type '$type'." }
            }
        }
        ParsedStaticArgs.AgentList(parentAgentId, sessionTypes, offset, limit)
    },
    CliLeaf(AgentRead, "Read agent history commit groups.", listOf(
        requiredAgent,
        opt("types", "TYPE[,TYPE...]", "Repeatable commit types: ${CommitType.entries.joinToString { it.wireName }}.", repeat = true),
        opt("from", "INDEX", "Inclusive first index (default 1)."),
        opt("to", "INDEX", "Inclusive last index (default current head)."),
        opt("first", "N", "Select the earliest 1..200 matching groups."),
        opt("last", "N", "Select the latest 1..200 matching groups."),
    ), epilog = "Returns whole commit groups ascending; defaults to the last 20.") {
        required("--agent")
        exclusive("--first", "--last")
        val first = intRange("--first", 1..200)
        val last = intRange("--last", 1..200)
        val from = option("--from")?.let { it.toLongOrNull() ?: 0L } ?: 1L
        requireSyntax(from > 0L) { "--from must be a positive commit index." }
        val to = option("--to")?.let { end ->
            end.toLongOrNull()?.takeIf { it >= from }
                ?: throw UsageError("--to must be an index at or after --from.")
        }
        val types = typeFilter()?.mapTo(mutableSetOf()) { type ->
            CommitType.entries.firstOrNull { it.wireName == type }
                ?: throw UsageError("Invalid commit type '$type'.")
        } ?: CommitType.entries.toSet()
        ParsedStaticArgs.AgentRead(types, from, to, first, last)
    },
    CliLeaf(AgentRename, "Rename a root Agent or subagent.", listOf(requiredAgent, opt("name", "TEXT", "New Agent name."))) {
        required("--agent", "--name")
        ParsedStaticArgs.Name(checkNotNull(validateAgentName()))
    },
    CliLeaf(
        AgentStatus,
        "Show agent status, configuration, and context budget.",
        listOf(
            requiredAgent,
            opt("compact-command", "ID", "Read only this compaction result. Unknown does not mean failed; do not resubmit."),
            opt("revert-clock", "CLOCK", "Optional target revert_clock for --compact-command; distinguishes superseded generations."),
        ),
        epilog = "Reports runner_kind and a single tagged llm_config object (current or legacy). " +
            "In context_window, effective_window_tokens is usable capacity. " +
            "remaining_tokens = max(compaction threshold - used_tokens, 0). " +
            "remaining_percent = floor(100 * remaining_tokens / effective_window_tokens). " +
            "Zero does not guarantee compaction. Null means unavailable. Without known capacity, Responses can still " +
            "report usage and remaining_tokens, but Gemini returns a null context_window. ACP always returns null for context_window. " +
            "With --compact-command, reports compacted, unchanged (with reason), queued, superseded (when --revert-clock differs from current head without a receipt), rejected, or unknown.",
    ) {
        required("--agent")
        option("--compact-command")?.let { raw ->
            requireSyntax(raw.isNotBlank() && '\u0000' !in raw) {
                "--compact-command must not be blank or contain NUL."
            }
        }
        option("--revert-clock")?.let { raw ->
            requireSyntax(flag("--compact-command")) { "--revert-clock requires --compact-command." }
            requireSyntax(raw.toLongOrNull()?.let { it >= 0L } == true) {
                "--revert-clock must be a non-negative integer."
            }
        }
        ParsedStaticArgs.None
    },
    CliLeaf(
        AgentConfigGet,
        "Show the agent's current workspace and runner configuration.",
        listOf(agentOrCaller),
        epilog = "Returns runner_kind and a single tagged llm_config object (current or legacy), plus read-only ACP runtime state when applicable. " +
            "A null Gemini thinkingLevel uses the server default; a null Codex tier uses standard routing.",
    ) {
        ParsedStaticArgs.None
    },
    CliLeaf(
        AgentConfigSet,
        "Validate and queue an execution configuration change.",
        listOf(agentOrCaller) +
            spawn.filterNot { it.name == cwd.name } +
            listOf(
                llmKind,
                optionalResumeChoice,
                cwd.copy(description = "$cwdSyntax A name fixes the environment now; a path uses the target Agent's workspace when the change runs."),
            ),
        epilog = "Requires --cwd or a complete model/ACP configuration group, with optional --resume true|false (omit to preserve current execution intent). --cwd alone keeps the current configuration. " +
            "Built-in groups require --provider and --model; Codex and DeepSeek also require --reasoning-effort (only Codex allows --service-tier priority|flex|ultrafast; omit for standard routing); Gemini allows omitting --reasoning-effort for server default. " +
            "ACP requires --acp-client and the complete --acp-config set (may be empty; duplicate keys rejected; --unset-acp-config is removed). 'default' placeholders, partial groups, and mixing built-in with ACP options are rejected. " +
            "For delegated edits when the provider ID is not visible in the caller's catalog, pass --llm-kind codex|deepseek|gemini; protocol is never guessed and the target owner independently revalidates at the safepoint. " +
            "Accepted means queued, not applied. Use agent status or agent config get to see the current configuration. Changes preempt active work and restart ACP when workspace or runner changes; omitting --resume preserves execution intent, --resume true continues when legally supported, and --resume false parks after settlement.",
    ) {
        val resume = optionalResume()
        val acpOverrides = validateConfigSetOptions()
        requireSyntax(flag(cwd.name) || hasModelOrAcpOptions(allowLlmKind = true)) {
            "Provide --cwd or a complete model/ACP configuration."
        }
        ParsedStaticArgs.ConfigSet(resume, acpOverrides)
    },
    CliLeaf(AgentCommit, "Record a progress note.", listOf(
        agent.copy(description = "Operators must specify a target. Agents may target only themselves (default)."),
        message.copy(aliases = listOf("-m"), description = "Required progress note (maximum 64 KiB UTF-8)."),
    )) {
        required("--message")
        ParsedStaticArgs.None
    },
    CliLeaf(
        AgentSubmit,
        "Submit a message to an agent.",
        listOf(requiredAgent, message, file) + maybeStdin(allowStdin, stdinText),
        epilog = if (allowStdin) {
            "Specify exactly one of --message, --file, or --stdin. Returns when accepted; acceptance does not mean completion."
        } else {
            "Returns when accepted; acceptance does not mean completion."
        },
        stdinSpec = CliStdinSpec(CliStdinKind.Text),
    ) {
        required("--agent")
        if (allowStdin) either("--message", "--file", "--stdin") else either("--message", "--file")
        ParsedStaticArgs.None
    },
    CliLeaf(AgentResume, "Continue without a new message; return on admission.", listOf(requiredAgent)) {
        required("--agent")
        ParsedStaticArgs.None
    },
    CliLeaf(
        AgentStop,
        "Stop a running turn or parked event wait.",
        listOf(requiredAgent),
        epilog = "Does not settle pending questions.",
    ) {
        required("--agent")
        ParsedStaticArgs.None
    },
    CliLeaf(
        AgentThrow,
        "Fail the calling Agent's active turn with the supplied message.",
        listOf(message, file) + maybeStdin(allowStdin, stdinText),
        epilog = if (allowStdin) "Specify exactly one of --message, --file, or --stdin." else "",
        stdinSpec = CliStdinSpec(CliStdinKind.Text),
    ) {
        if (allowStdin) either("--message", "--file", "--stdin") else either("--message", "--file")
        ParsedStaticArgs.None
    },
    CliLeaf(
        AgentFork,
        "Copy the Agent's current effective history into a new independent Session.",
        listOf(requiredAgent),
    ) {
        required("--agent")
        ParsedStaticArgs.None
    },
    CliLeaf(
        AgentCompact,
        "Enqueue a manual compaction.",
        listOf(requiredAgent, optionalResumeChoice),
        epilog = "Binds to the Agent's current revert_clock on admission. Omit --resume to preserve execution intent, or pass true/false to override. Check the receipt with kodex agent status --agent ID --compact-command COMMAND_ID [--revert-clock CLOCK].",
    ) {
        required("--agent")
        ParsedStaticArgs.Resume(optionalResume())
    },
    CliLeaf(AgentRevert, "Enqueue a history truncation at the current revert_clock.", listOf(
        requiredAgent, resumeChoice,
        opt("until-exclusive", "INDEX", "First commit index to exclude (must be >= 2)."),
    )) {
        required("--agent", "--until-exclusive")
        val resume = requireResume()
        val untilExclusive = option("--until-exclusive")?.toLongOrNull()?.takeIf { it > 1L }
            ?: throw UsageError("--until-exclusive must be >= 2 to preserve initialization at commit index 1.")
        ParsedStaticArgs.AgentRevert(resume, untilExclusive)
    },
    CliLeaf(
        AgentSql,
        "Execute bounded read-only SQL or describe the public query model.",
        listOf(
            opt("query", "SQL", "Execute one inline UTF-8 SQL statement (maximum 64 KiB)."),
            file.copy(description = "Read one UTF-8 SQL statement from a Daemon file ([<env>:]<path>, maximum 64 KiB)."),
        ) + maybeStdin(allowStdin, stdinSql) + listOf(
            flag("schema", "Print public relations, functions, and query examples without running a query."),
        ),
        epilog = if (allowStdin) {
            "Specify exactly one of --query, --file, --stdin (maximum 64 KiB UTF-8), or --schema."
        } else {
            ""
        },
        stdinSpec = CliStdinSpec(CliStdinKind.Sql, maxBytes = CliStdinSlot.SqlMaxBytes),
    ) {
        if (allowStdin) either("--query", "--file", "--stdin", "--schema") else either("--query", "--file", "--schema")
        ParsedStaticArgs.None
    },
    CliLeaf(
        AskCreate,
        "Ask the user or parent for structured input.",
        listOf(
            agent.copy(description = "Asking Agent ID. Defaults to the calling Agent; users may only select a root Agent."),
            json,
            file,
        ) + maybeStdin(allowStdin, stdinJson) + listOf(
            flag(
                "wait",
                "Wait synchronously and return the answer to this call instead " +
                    "of notifying the Agent. Disconnecting triggers an attempt to withdraw the unanswered question. " +
                    "For durable waits, create without --wait and wait with await_event (Built-in) or " +
                    "kodex event await --timeout (managed ACP) using its resolved_event_id.",
            ),
        ),
        epilog = askCreateHelp(allowStdin),
        stdinSpec = CliStdinSpec(CliStdinKind.Json),
    ) {
        if (allowStdin) either("--json", "--file", "--stdin") else either("--json", "--file")
        ParsedStaticArgs.None
    },
    CliLeaf(
        AskList,
        "List questions for a root or agent.",
        listOf(
            agent.copy(
                description = "Target root or agent. Defaults to pending questions from direct children; " +
                    "agents can list their own history by ID. Users must specify an Agent.",
            ),
        ),
        epilog = "Each entry includes its full ask_id, revert_clock, and resolved_event_id when available.",
    ),
    CliLeaf(
        AskGet,
        "Show one question by AGENT:LOCAL.",
        operands = askId,
        epilog = "Pending questions target the current revert_clock. Answered questions use answer.resolved_revert_clock, " +
            "which can differ after a revert. If absent on an answered question, resolved_event_id is null.",
    ) {
        ParsedStaticArgs.Ask(validateAskId(positionals.single()))
    },
    CliLeaf(
        AskAnswer,
        "Answer a question as the user or direct parent.",
        listOf(json, file) + maybeStdin(allowStdin, stdinJson),
        askId,
        epilog = askAnswerHelp(allowStdin),
        stdinSpec = CliStdinSpec(CliStdinKind.Json),
    ) {
        val address = validateAskId(positionals.single())
        if (allowStdin) either("--json", "--file", "--stdin") else either("--json", "--file")
        ParsedStaticArgs.Ask(address)
    },
    CliLeaf(
        AskWait,
        "Wait for an existing question's answer.",
        operands = askId,
        epilog = "Returns only the answer, or ASK_UNAVAILABLE if missing or withdrawn. " +
            "This observer does not take ownership or redirect notifications; disconnecting never cancels the question. " +
            "Use kodex ask create --wait for a new synchronous question.",
    ) {
        ParsedStaticArgs.Ask(validateAskId(positionals.single()))
    },
    CliLeaf(EnvironmentList, "List execution environments and their status."),
    CliLeaf(EnvironmentConnect, "Generate a one-time onboarding command for a new environment.", listOf(
        opt("name", "NAME", "Optional initial display name for the newly connected environment."),
        flag("foreground", "Run the remote daemon in the foreground instead of installing a background service."),
    )),
    CliLeaf(
        EnvironmentRename,
        "Rename an active execution environment.",
        operands = listOf(CliOperand("NAME"), CliOperand("NEW-NAME")),
    ),
    CliLeaf(EnvironmentRemove, "Revoke and remove an execution environment.", operands = operand("NAME")),
    CliLeaf(
        EnvironmentTransferScope,
        "Transfer an execution environment between private and tenant scopes.",
        listOf(targetScopeOption),
        operand("NAME"),
    ) {
        parseTargetScope()
    },
    CliLeaf(EventAwait, "Wait for an event or timeout.", listOf(
        opt("event", "ID", "Event ID from command output. Repeat for distinct targets; required for external waits.", repeat = true),
        opt("timeout", "SEC", "Positive whole seconds. Required for managed ACP; optional for external scripts."),
        opt("message", "TEXT", "Optional single-line wait description."),
    ), epilog = eventAwaitHelp) {
        val timeout = option("--timeout")?.let { raw ->
            raw.takeIf(timeoutSeconds::matches)?.toLongOrNull()?.seconds?.takeIf(Duration::isFinite)
                ?: throw UsageError("--timeout must be a positive, finite integer number of seconds.")
        }
        option("--message")?.let { text ->
            requireSyntax(text.isNotBlank() && '\n' !in text && '\r' !in text && '\u0000' !in text) {
                "--message must be a non-blank single line without NUL."
            }
        }
        ParsedStaticArgs.EventAwait(timeout)
    },
    CliLeaf(HookList, "List notification hooks and their target environments as JSON.", listOf(
        opt("scope", CliHookSection.listChoices, "Which hook section to list (default: ${CliHookSection.allToken})."),
    )) { parseHookSection(list = true) },
    CliLeaf(HookAdd, "Add a personal hook. Filter events in the command.", listOf(
        opt("name", "NAME", "Unique hook name within the selected scope."),
        opt("env", "ENV_NAME", "Target client-agent environment name."),
        opt("command", "COMMAND", "Shell command executed on the target client-agent."),
        hookWriteScopeOption,
    )) {
        required("--name", "--env", "--command")
        parseHookSection()
    },
    CliLeaf(HookRemove, "Remove a configured notification hook by name.", listOf(
        opt("name", "NAME", "Name of the hook to remove."),
        hookWriteScopeOption,
    )) {
        required("--name")
        parseHookSection()
    },
    CliLeaf(Image, "Generate or edit a PNG or animated GIF image.", listOf(
        opt("prompt", "PROMPT", "Image generation or edit prompt.", "p"),
        opt("image", "PATH", "Daemon file path for a reference image (repeatable, at most $MaxImageReferenceImages; optional ENV:PATH override).", "i", repeat = true),
        env, agent,
        flag("gif", "Request looping animated GIF output ($MinImageGifFrameCount-$MaxImageGifFrameCount frames; defaults to 9 frames, 200 ms/frame)."),
        opt("frame-count", "N", "Animated GIF frame count ($MinImageGifFrameCount-$MaxImageGifFrameCount; requires --gif)."),
        opt("frame-duration-ms", "MS", "Animated GIF duration per frame in milliseconds ($MinImageGifFrameDurationMs-$MaxImageGifFrameDurationMs; requires --gif)."),
    )) {
        required("--prompt")
        val prompt = option("--prompt")!!.trim().takeIf(String::isNotEmpty)
            ?: throw UsageError("--prompt must not be blank.")
        val imageCount = values("--image").size
        requireSyntax(imageCount <= MaxImageReferenceImages) {
            "At most $MaxImageReferenceImages reference images are supported (got $imageCount)."
        }
        requireSyntax(flag("--gif") || !(flag("--frame-count") || flag("--frame-duration-ms"))) {
            "--frame-count and --frame-duration-ms require --gif."
        }
        val frameCount = intRange("--frame-count", MinImageGifFrameCount..MaxImageGifFrameCount)
        val frameDurationMs = intRange("--frame-duration-ms", MinImageGifFrameDurationMs..MaxImageGifFrameDurationMs)
        ParsedStaticArgs.Image(prompt, frameCount, frameDurationMs)
    },
    CliLeaf(McpList, "List MCP servers and their connection and auth states."),
    CliLeaf(McpStatus, "Show one MCP server's status and tools.", operands = server),
    CliLeaf(McpAdd, "Add a Streamable HTTP or Stdio MCP server.", listOf(
        opt("url", "URL", "Streamable HTTP MCP endpoint URL."),
        opt("env", "ENV_NAME", "Target client-agent environment name for a Stdio MCP server."),
        opt("command", "COMMAND", "Single-line shell command launching a Stdio MCP server."),
        opt("description", "TEXT", "Optional user-facing summary."),
        flag("disabled", "Add the server disabled instead of connecting immediately."),
        opt("header", "NAME=VALUE", "HTTP header for Streamable HTTP transport (repeatable).", repeat = true),
        flag("oauth", "Enable OAuth on a Streamable HTTP server and complete OAuth sign-in."),
    ) + mcpOAuthConfig, server) {
        val stdio = flag("--env") || flag("--command")
        requireSyntax(stdio != flag("--url")) { "Specify --url or both --env and --command." }
        if (stdio) required("--env", "--command")
        if (flag("--oauth")) required("--url")
        else requireSyntax(mcpOAuthConfig.none { flag(it.name) }) { "OAuth options require --oauth." }
        ParsedStaticArgs.None
    },
    CliLeaf(McpRemove, "Remove an MCP server and its stored credentials.", operands = server),
    CliLeaf(McpReconnect, "Reconnect an MCP server and refresh its tools.", operands = server),
    CliLeaf(McpEnable, "Enable a configured MCP server.", operands = server),
    CliLeaf(McpDisable, "Disable an MCP server while retaining its credentials.", operands = server),
    CliLeaf(McpLogout, "Clear MCP OAuth credentials and close the connection.", operands = server),
    CliLeaf(McpLogin, "Authenticate a Streamable HTTP MCP server with OAuth.", operands = server),
    CliLeaf(
        McpTransferScope,
        "Transfer an MCP server between private and tenant scopes.",
        listOf(targetScopeOption),
        server,
    ) {
        parseTargetScope()
    },
    CliLeaf(ProviderList, "List configured providers and tool routing bindings."),
    CliLeaf(
        ProviderAddCodexApi,
        "Create a Codex API or relay provider.",
        listOf(
            opt("label", "LABEL", "Unique Provider label."),
            opt("base-url", "URL", "Base URL of the Codex API / relay endpoint."),
            opt("capability", "CAP", "Repeatable capability (llm, image). Defaults to llm.", repeat = true),
        ) + providerSecretOptions(allowStdin) + maybeStdin(allowStdin, stdinSecret) + fullProviderModelOptions,
        epilog = (if (allowStdin) "Provide the API key via exactly one of --api-key, --file, or --stdin. " else "") +
            "Use either --model-override (ctx/pct/auto_compact shorthand) or strict --model-override-json (object or array; duplicate keys rejected). " +
            "Extra IDs and overrides are unverified and may fail or incur billing. If creation outcome is unconfirmed, inspect 'llm list' in the same scope before creating again; do not blindly retry.",
        stdinSpec = CliStdinSpec(CliStdinKind.Secret),
    ) {
        required("--label", "--base-url")
        if (allowStdin) either("--api-key", "--file", "--stdin") else either("--api-key", "--file")
        exclusive("--model-override", "--model-override-json")
        ParsedStaticArgs.None
    },
    CliLeaf(
        ProviderAddDeepSeekResponses,
        "Create a DeepSeek Responses provider.",
        listOf(
            opt("label", "LABEL", "Unique Provider label."),
            opt("base-url", "URL", "Optional base URL for a DeepSeek Responses gateway. Defaults to the official endpoint."),
            opt("capability", "CAP", "Repeatable capability (llm, web_search). Defaults to llm.", repeat = true),
            opt("compaction", "MODE", "Compaction strategy: local_summary (local Handoff, default) or disabled."),
            providerKeyFile,
        ) + maybeStdin(allowStdin, stdinSecret) + providerModelOptions,
        epilog = (if (allowStdin) "Provide the API key via exactly one of --file or --stdin (--api-key is not accepted). " else "") +
            "Use either --model-override (ctx/pct/auto_compact shorthand) or strict --model-override-json (object or array; duplicate keys rejected). " +
            "Extra IDs and overrides are unverified and may fail or incur billing. If creation outcome is unconfirmed, inspect 'llm list' in the same scope before creating again; do not blindly retry.",
        stdinSpec = CliStdinSpec(CliStdinKind.Secret),
    ) {
        if (allowStdin) {
            required("--label")
            either("--file", "--stdin")
        } else {
            required("--label", "--file")
        }
        nonBlank("--base-url")
        exclusive("--model-override", "--model-override-json")
        ParsedStaticArgs.None
    },
    CliLeaf(
        ProviderAddGeminiInteractions,
        "Create a Gemini Interactions provider.",
        listOf(
            opt("label", "LABEL", "Unique Provider label."),
            opt("store", "true|false", "Whether Google stores Gemini interactions (default true)."),
            providerKeyFile,
        ) + maybeStdin(allowStdin, stdinSecret) + providerOverrideOptions,
        epilog = (if (allowStdin) {
            "Uses a Google API key from --file or --stdin (mutually exclusive; --api-key is not accepted); only the fixed Google endpoint is supported (not Vertex AI or proxies). "
        } else {
            "Uses a Google API key from --file; only the fixed Google endpoint is supported (not Vertex AI or proxies). "
        }) +
            "Configured --extra-model IDs and Gemini member override selectors must be exact single-segment model slugs (no 'models/' or '/'). " +
            "Use either --model-override (ctx/pct/auto_compact shorthand) or strict --model-override-json (object or array; duplicate keys rejected; supports member disable/allow). " +
            "Extras and overrides are unverified, allow the server default or a listed thinking level, and may fail or incur billing. " +
            "If creation outcome is unconfirmed, inspect 'llm list' in the same scope before creating again; do not blindly retry.\n\n$GeminiStorageDisclosure",
        stdinSpec = CliStdinSpec(CliStdinKind.Secret),
    ) {
        if (allowStdin) {
            required("--label")
            either("--file", "--stdin")
        } else {
            required("--label", "--file")
        }
        exclusive("--model-override", "--model-override-json")
        ParsedStaticArgs.None
    },
    CliLeaf(
        ProviderUpdate,
        "Update provider settings, capabilities, credentials, or model overrides.",
        listOf(
            opt("label", "LABEL", "New unique label."),
            opt("base-url", "URL", "New base URL for API key providers."),
            opt("capability", "CAP", "Replace enabled capabilities (repeatable: llm, web_search, image).", repeat = true),
            flag("clear-image-model", "Clear custom image model override."),
            flag("clear-extra-models", "Clear all extra catalog model IDs."),
            flag("clear-model-overrides", "Clear all model override rules."),
            opt("store", "true|false", "Gemini only; omit to keep current. $GeminiStorageDisclosure"),
            flag("clear-custom-models", "Retired: use --clear-extra-models and/or --clear-model-overrides instead.").copy(hidden = true),
        ) + providerSecretOptions(allowStdin) + maybeStdin(allowStdin, stdinSecret) + fullProviderModelOptions,
        providerId,
        epilog = (if (allowStdin) "Credential updates accept at most one of --api-key, --file, or --stdin. " else "") +
            "Each supplied list replaces the entire stored column; omit to keep current, or use --clear-extra-models / --clear-model-overrides to empty it. " +
            "Use either --model-override (ctx/pct/auto_compact shorthand) or strict --model-override-json (object or array; duplicate keys rejected). " +
            "Overrides and extra IDs are shared, unverified, and may fail or incur billing. " +
            "If an update outcome is unconfirmed, inspect 'llm list' and 'llm models list ID' in the same scope without assuming the current value proves the receipt; do not blindly retry.",
        stdinSpec = CliStdinSpec(CliStdinKind.Secret),
    ) {
        if (allowStdin) exclusive("--api-key", "--file", "--stdin") else exclusive("--api-key", "--file")
        exclusive("--image-model", "--clear-image-model")
        exclusive("--extra-model", "--clear-extra-models")
        exclusive("--model-override", "--model-override-json", "--clear-model-overrides")
        ParsedStaticArgs.None
    },
    CliLeaf(ProviderDelete, "Delete a stored provider.", operands = providerId),
    CliLeaf(
        ProviderTransferScope,
        "Transfer a provider between private and tenant scopes.",
        listOf(targetScopeOption),
        providerId,
    ) {
        parseTargetScope()
    },
    CliLeaf(
        ProviderTest,
        "Test a provider's model-list connectivity.",
        operands = providerId,
        epilog = "Gemini may trigger or join a catalog refresh subject to cooldown. A Responses check does not populate the catalog or verify Web Search access. Success exits 0 with the remote list count (distinct candidates for Gemini, listed remote rows for Responses; may be zero); failure exits 1. Check catalogOutcome; this does not verify inference access.",
    ),
    CliLeaf(ProviderRouting, "Show effective tool routing or update a settings layer.", listOf(
        opt("web-search", "ID|none|default", "Set a search provider, disable with 'none', or inherit with 'default'."),
        opt("image", "ID|none|default", "Set an image provider, disable with 'none', or inherit with 'default'."),
    )),
    CliLeaf(
        ProviderModelsList,
        "Read the cached model catalog without refreshing.",
        operands = providerId,
        epilog = "Returns ProviderCatalogEntry. webSearchModel comes only from the original remote list, not proof of access. OAuth uses the first text-compatible row without explicit effort. Search-only providers have empty baseModels but modelCount counts remote rows. LLM baseModels contains remote members before user overrides, including ineligible rows. " +
            "A null auto_compact_token_limit means the model declares no explicit limit. A threshold can still be derived from the context window. " +
            "Missing budgets and reasoning options may come from models.dev or exact built-in data by exact model name (official openai/google/deepseek partitions take precedence). effectiveExtraModelIds lists active configured extras (absent without a live LLM catalog); extraModelMetadata contains only online fields used for those IDs (plus optional effortBlocked when upstream disables thinking), not built-ins. Extras never supply search candidates. Supplemental data, extra IDs, and override rules are unverified; requests may fail or incur billing. Choose by exact slug.",
    ),
    CliLeaf(
        ProviderModelsRefresh,
        "Refresh the provider model catalog.",
        operands = providerId,
        epilog = "Check outcome even on exit 0. Refresh also works for search-only providers, whose catalogs load on demand. This receipt describes the attempt; use 'llm models list ID' for the current backend's cached candidate and diagnostics. modelCount counts remote rows, excluding configured extras. Gemini counts distinct remote candidates, not verified models. An empty success replaces the cache; failure or cooldown retains the last complete list.",
    ),
    CliLeaf(ProviderLogin, "Add or re-authenticate a ChatGPT OAuth provider.", listOf(
        opt("label", "LABEL", "Optional unique label for a newly created ChatGPT OAuth Provider."),
        opt("relogin", "ID", "Re-authenticate an existing ChatGPT OAuth Provider ID instead of creating a new entry."),
    )) {
        exclusive("--label", "--relogin")
        ParsedStaticArgs.None
    },
    CliLeaf(
        ScheduleCreate,
        "Schedule a one-time or recurring message to a root session.",
        listOf(scheduleTarget) + scheduleText + maybeStdin(allowStdin, stdinText) + scheduleTrigger,
        epilog = (if (allowStdin) {
            "Requires --description, a message (exactly one of --message, --file, or --stdin), and exactly one trigger. "
        } else {
            "Requires --description, a message (--message or --file), and exactly one trigger. "
        }) +
            "Messages go to the root session and cannot be awaited. Use only for user-requested persisted tasks or " +
            "reminders, not in-turn waiting, retry backoff, or delayed checks. Built-in agents use await_event; " +
            "managed ACP agents use kodex event await --timeout.",
        stdinSpec = CliStdinSpec(CliStdinKind.Text),
    ) {
        required("--description")
        if (allowStdin) either("--message", "--file", "--stdin") else either("--message", "--file")
        either("--delay-seconds", "--at", "--cron")
        ParsedStaticArgs.Schedule(validateScheduleFields())
    },
    CliLeaf(
        ScheduleList,
        "List persisted schedules.",
        listOf(scheduleTarget, flag("all", "List schedules across your root Agents.")),
        epilog = "Enabled schedules first by trigger time and ID, then paused by ID. --all cannot combine with --agent.",
    ) {
        exclusive("--agent", "--all")
        ParsedStaticArgs.None
    },
    CliLeaf(
        ScheduleUpdate,
        "Update a schedule's description, message, state, or trigger.",
        scheduleText + maybeStdin(allowStdin, stdinText) + opt("enabled", "true|false", "Resume (true) or pause (false) the schedule.") + scheduleTrigger,
        operand("SCHEDULE-ID"),
        epilog = if (allowStdin) {
            "Specify at least one field to update. --message, --file, and --stdin are mutually exclusive; --delay-seconds, --at, and --cron are mutually exclusive."
        } else {
            ""
        },
        stdinSpec = CliStdinSpec(CliStdinKind.Text),
    ) {
        if (allowStdin) exclusive("--message", "--file", "--stdin") else exclusive("--message", "--file")
        exclusive("--delay-seconds", "--at", "--cron")
        val cron = validateScheduleFields()
        val enabled = boolOption("--enabled")
        requireSyntax(
            scheduleText.any { flag(it.name) } ||
                (allowStdin && flag("--stdin")) ||
                flag("--enabled") ||
                scheduleTrigger.any { flag(it.name) },
        ) {
            if (allowStdin) "Specify --description, --message, --file, --stdin, --enabled or a trigger."
            else "Specify --description, --message, --file, --enabled or a trigger."
        }
        ParsedStaticArgs.Schedule(cron, enabled)
    },
    CliLeaf(ScheduleDelete, "Delete a schedule by ID.", operands = operand("SCHEDULE-ID")),
    CliLeaf(
        Search,
        "Search the web or inspect pages.",
        listOf(
            agent,
            opt("query", "QUERY", "Web search query (repeatable).", "q", repeat = true),
            opt("domain", "DOMAIN", "Domain filter for -q/--query (repeatable).", repeat = true),
            opt("recency", "DAYS", "Recency filter in days for -q/--query."),
            json,
            file,
        ) + maybeStdin(allowStdin, stdinJson),
        epilog = buildString {
            if (allowStdin) {
                append("Specify exactly one of --query, --json, --file, or --stdin (--domain and --recency require --query). ")
                append("SearchCommands (--json, --file, or --stdin) accepts only ")
            } else {
                append("SearchCommands (--json or --file) accepts only ")
            }
            val descriptor = SearchCommands.serializer().descriptor
            descriptor.elementNames.forEachIndexed { index, name ->
                if (index > 0) append(if (index == descriptor.elementsCount - 1) ", and " else ", ")
                append(name)
            }
            append(". Uses the global Web Search provider, not the session model. Search-only catalogs load on first use or expiry. OAuth search access is unverified and requests may incur charges. Do not resubmit an unknown outcome.")
        },
        stdinSpec = CliStdinSpec(CliStdinKind.Json),
    ) {
        if (allowStdin) either("--query", "--json", "--file", "--stdin") else either("--query", "--json", "--file")
        requireSyntax(flag("--query") || !(flag("--domain") || flag("--recency"))) { "--domain and --recency require --query." }
        ParsedStaticArgs.None
    },
    CliLeaf(SessionList, "List the backend's session catalog.", listOf(flag("include-archived", "Include archived Sessions."))),
    CliLeaf(
        SessionSpawn,
        "Create an independent session, optionally with a first message.",
        spawn + listOf(opt("name", "NAME", "Optional Session title."), message, file) + maybeStdin(allowStdin, stdinText),
        epilog = (if (allowStdin) {
            "Creates an independent root Session. --name and initial input (--message, --file, or --stdin, mutually exclusive; empty string rejected when provided) are optional. "
        } else {
            "Creates an independent root Session. --name and initial input (--message or --file, mutually exclusive; empty string rejected when provided) are optional. "
        }) +
            "Omit all model and ACP options to inherit the complete configuration from the source Agent or effective default; otherwise supply a complete group (Codex/DeepSeek: --provider, --model, --reasoning-effort, optional Codex --service-tier priority|flex|ultrafast; Gemini: --provider, --model, optional --reasoning-effort; ACP: --acp-client with the full --acp-config set). Mixing, partial groups, duplicate --acp-config keys, and 'default' placeholders are rejected.",
        stdinSpec = CliStdinSpec(CliStdinKind.Text),
    ) {
        val acpOverrides = validateSpawnOptions()
        if (allowStdin) exclusive("--message", "--file", "--stdin") else exclusive("--message", "--file")
        ParsedStaticArgs.AcpOverrides(acpOverrides)
    },
    CliLeaf(SessionRename, "Rename a session.", listOf(requiredAgent, legacySession, opt("name", "TEXT", "New Session title."))) {
        rejectLegacySession()
        required("--agent", "--name")
        ParsedStaticArgs.Name(checkNotNull(validateAgentName()))
    },
    CliLeaf(
        SessionArchive,
        "Archive a root session without stopping its turn.",
        listOf(requiredAgent, legacySession),
    ) {
        rejectLegacySession()
        required("--agent")
        ParsedStaticArgs.None
    },
    CliLeaf(
        SessionUnarchive,
        "Restore an archived root session.",
        listOf(requiredAgent, legacySession),
    ) {
        rejectLegacySession()
        required("--agent")
        ParsedStaticArgs.None
    },
    CliLeaf(
        SessionDelete,
        "Permanently delete a root session.",
        listOf(requiredAgent, legacySession),
    ) {
        rejectLegacySession()
        required("--agent")
        ParsedStaticArgs.None
    },
    CliLeaf(
        SettingsGet,
        "Print read-only effective settings or an editable layer with environment names and position refs.",
        epilog = "Effective output is read-only. Editable layers (--scope user or tenant) emit expectedRevision and attach ref {revision, field[, index]} to each existing directory entry (list fields include 0-based index; defaultWorkspace omits index). " +
            "Directories use separate env_name and path fields (never internal IDs). env_name is null when the environment is unavailable, tombstoned, or unnamed; effective entries may include cwd_unusable_reason. " +
            "Raw paths (including trailing spaces and explicit '~') are preserved verbatim.",
    ),
    CliLeaf(
        SettingsSet,
        "Replace one layer using expectedRevision and position refs from settings get --scope user or tenant.",
        listOf(
            opt("json", "JSON", "Complete layer JSON with expectedRevision, patch, and that layer's directory lists."),
            file.copy(description = "Read the layer JSON from a Daemon file ([<env>:]<path>)."),
        ) + maybeStdin(allowStdin, stdinJson),
        epilog = (if (allowStdin) "Provide the layer JSON via exactly one of --json, --file, or --stdin. " else "") +
            "Pass --scope user (default) or --scope tenant; effective is read-only. Do not mix fields from another layer or borrow refs across layers or fields. " +
            "Each directory entry accepts: (1) {\"ref\": ...} alone to keep the baseline entry losslessly (including renamed, ambiguous, revoked, or unavailable targets), " +
            "(2) {\"ref\": ..., \"env_name\": ..., \"path\": ...} to keep it only if both display fields still match the current baseline projection (re-read or remove ref to replace), or " +
            "(3) {\"env_name\": ..., \"path\": ...} without ref to add or explicitly replace using a unique active environment name and an absolute or '~' path (blank, NUL, and relative paths are rejected). " +
            "List entries may be deleted or reordered by moving their refs. Stale expectedRevision or ref.revision is rejected with exit 1. " +
            "Missing patch keys mean 'default'; directory lists are required.",
        stdinSpec = CliStdinSpec(CliStdinKind.Json),
    ) {
        if (allowStdin) either("--json", "--file", "--stdin") else either("--json", "--file")
        ParsedStaticArgs.None
    },
    CliLeaf(ScriptList, "List built-in interpreters and custom scripts for an execution environment.", listOf(shellEnv)),
    CliLeaf(ScriptRefresh, "Re-probe built-in interpreters on a live execution environment and update its catalog.", listOf(shellEnv)),
    CliLeaf(
        ScriptAdd,
        if (allowStdin) {
            "Register a custom script with --base and --script, --file, or --stdin."
        } else {
            "Register a custom script with --base and either --script or --file."
        },
        shellUpsert + maybeStdin(allowStdin, stdinText),
        shellName,
        epilog = if (allowStdin) "Requires --base and exactly one of --script, --file, or --stdin." else "",
        stdinSpec = CliStdinSpec(CliStdinKind.Text),
    ) {
        required("--base")
        if (allowStdin) either("--script", "--file", "--stdin") else either("--script", "--file")
        nonBlank("--base")
        nonBlank("--script")
        ParsedStaticArgs.None
    },
    CliLeaf(
        ScriptUpdate,
        "Update a custom script, preserving omitted fields.",
        shellUpsert + maybeStdin(allowStdin, stdinText),
        shellName,
        epilog = if (allowStdin) {
            "Specify at least one of --base, --script, --file, --stdin, or --description. --script, --file, and --stdin are mutually exclusive."
        } else {
            ""
        },
        stdinSpec = CliStdinSpec(CliStdinKind.Text),
    ) {
        if (allowStdin) exclusive("--script", "--file", "--stdin") else exclusive("--script", "--file")
        requireSyntax(
            flag("--base") ||
                flag("--script") ||
                flag("--file") ||
                (allowStdin && flag("--stdin")) ||
                flag("--description"),
        ) {
            if (allowStdin) "Specify --base, --script, --file, --stdin or --description."
            else "Specify --base, --script, --file or --description."
        }
        nonBlank("--base")
        nonBlank("--script")
        ParsedStaticArgs.None
    },
    CliLeaf(ScriptRemove, "Remove a custom script from an execution environment.", listOf(shellEnv), shellName),
    CliLeaf(
        ScriptSpawn,
        "Execute a script on an environment and track its run.",
        listOf(
            env, opt("cwd", "DIR", "Working directory on the target environment (defaults to '~')."),
            opt("timeout", "SECONDS", "Seconds to wait for initial output (default 10; 0 returns immediately)."),
            opt("max-output-tokens", "TOKENS", "Optional output token cap for initial response."),
            opt("interpreter", "NAME", "Built-in interpreter or custom script name from the target environment's catalog (see 'kodex script list')."),
            file.copy(
                description = if (allowStdin) {
                    "Read the script from a Daemon file ([<env>:]<path>; mutually exclusive with SCRIPT and --stdin)."
                } else {
                    "Read the script from a Daemon file ([<env>:]<path>; mutually exclusive with SCRIPT)."
                },
            ),
        ) + maybeStdin(allowStdin, stdinText) + listOf(
            flag("no-tty", "Disable PTY allocation and run with piped stdio."),
            flag("no-login", "Disable login interpreter initialization."),
            flag("no-notify", "Do not notify the owning agent when the script run exits."),
            opt("ttl", "SECONDS", "Optional maximum runtime lease before automatic termination."),
        ),
        listOf(
            CliOperand(
                "SCRIPT",
                optional = true,
                help = if (allowStdin) {
                    "Script text to run (mutually exclusive with --file and --stdin)."
                } else {
                    "Script text to run (mutually exclusive with --file)."
                },
            ),
        ),
        epilog = if (allowStdin) "Specify exactly one of SCRIPT, --file, or --stdin." else "Specify either SCRIPT or --file.",
        stdinSpec = CliStdinSpec(CliStdinKind.Text),
    ) {
        if (allowStdin) {
            val sources = (if (positionals.isNotEmpty()) 1 else 0) +
                (if (flag("--file")) 1 else 0) +
                (if (flag("--stdin")) 1 else 0)
            requireSyntax(sources == 1) { "Specify exactly one of SCRIPT, --file, --stdin." }
        } else {
            requireSyntax(positionals.isNotEmpty() != flag("--file")) { "Specify either SCRIPT or --file." }
        }
        val timeoutSeconds = option("--timeout")?.let { raw ->
            raw.toLongOrNull()?.takeIf { it >= 0L } ?: throw UsageError("--timeout must be non-negative.")
        } ?: 10L
        val ttlSeconds = option("--ttl")?.let { raw ->
            raw.toLongOrNull()?.takeIf { it > 0L } ?: throw UsageError("--ttl must be positive.")
        }
        val maxOutputTokens = option("--max-output-tokens")?.let { raw ->
            raw.toUIntOrNull() ?: throw UsageError("--max-output-tokens must be non-negative.")
        }
        ParsedStaticArgs.TerminalSpawn(timeoutSeconds, maxOutputTokens, ttlSeconds)
    },
    CliLeaf(ScriptRuns, "List active and recent script runs.", listOf(env)),
    CliLeaf(ScriptDetails, "Show one script run's metadata and lifecycle state.", operands = runId),
    CliLeaf(
        ScriptRead,
        "Non-destructively print buffered output as UTF-8 text once, or stream JSON lines with --follow.",
        listOf(
            opt("offset", "BYTES", "Zero-based raw source byte offset (default 0); may land inside a UTF-8 character."),
            opt("limit", "BYTES", "Maximum source bytes to return (default all); the omission marker does not count."),
            flag(
                "follow",
                "Stream status, text and byte positions as JSON lines until the script run is non-running and output is drained.",
                "f",
            ),
        ),
        runId,
        epilog = scriptReadHelp,
    ) {
        exclusive("--limit", "--follow")
        ParsedStaticArgs.None
    },
    CliLeaf(
        ScriptWrite,
        if (allowStdin) {
            "Write text, file contents, or standard input to a script run."
        } else {
            "Write text or file contents to a script run."
        },
        listOf(
            file.copy(
                description = if (allowStdin) {
                    "Read UTF-8 text to write from a Daemon file ([<env>:]<path>; mutually exclusive with CHARS and --stdin)."
                } else {
                    "Read UTF-8 text to write from a Daemon file ([<env>:]<path>; mutually exclusive with CHARS)."
                },
            ),
        ) + maybeStdin(allowStdin, stdinText) + listOf(
            flag(
                "eof",
                if (allowStdin) {
                    "Close the script run's stdin after writing (independent of local CLI stdin EOF)."
                } else {
                    "Close process stdin after writing."
                },
            ),
        ),
        runId + CliOperand(
            "CHARS",
            optional = true,
            help = if (allowStdin) {
                "Text to write (mutually exclusive with --file and --stdin)."
            } else {
                "Text to write (mutually exclusive with --file)."
            },
        ),
        epilog = if (allowStdin) {
            "Provide CHARS, --file, or --stdin (mutually exclusive), optionally with --eof; or pass --eof alone. Local CLI stdin EOF does not close the remote script run's stdin."
        } else {
            "Provide CHARS or --file (mutually exclusive), optionally with --eof; or pass --eof alone."
        },
        stdinSpec = CliStdinSpec(CliStdinKind.Text),
    ) {
        val chars = positionals.size == 2
        if (allowStdin) {
            val sources = (if (chars) 1 else 0) +
                (if (flag("--file")) 1 else 0) +
                (if (flag("--stdin")) 1 else 0)
            requireSyntax(sources <= 1) { "CHARS, --file, --stdin are mutually exclusive." }
            requireSyntax(sources == 1 || flag("--eof")) { "Provide CHARS, --file, --stdin, or --eof." }
        } else {
            requireSyntax(!(chars && flag("--file"))) { "Cannot combine positional CHARS with --file." }
            requireSyntax(chars || flag("--file") || flag("--eof")) { "Provide CHARS, --file, or --eof." }
        }
        ParsedStaticArgs.None
    },
    CliLeaf(ScriptKill, "Request termination of a background script run.", operands = runId),
    CliLeaf(
        ToolList,
        "Print '<command>\\t<summary>' lines for built-in CLI tools and MCP servers.",
        epilog = "Each line contains one TAB and one LF: remote static commands sorted by path, then mountable MCP servers sorted by raw name (local commands are omitted). " +
            "Command arguments use Bash syntax: tokens matching [A-Za-z0-9_./:@%+=,-]+ stay unquoted; all others use Bash \$'...' quoting (escaping \\\\, ', ISO controls, and U+2028/U+2029 as UTF-8 byte octal escapes). " +
            "Summaries are single-line display text (ISO controls and U+2028/U+2029 become spaces). " +
            "Non-Bash callers must pass the raw server name as a single argv element instead of evaluating the quoted text, and must never execute summaries.",
    ),
).map { leaf ->
    val read = leaf.id == SettingsGet
    if (!read && !leaf.id.acceptsWriteScope) return@map leaf
    val scope = if (read) opt("scope", "user|tenant|effective", "Settings layer (default: effective).")
    else opt("scope", "user|tenant", "Resource owner (default: user). Tenant writes require an Owner or Admin.")
    leaf.copy(options = leaf.options + scope) {
        requireSyntax(CliScope.parse(option("--scope"), read) != null) { "Invalid --scope. Choose ${scope.value}." }
        leaf.validate(this)
    }
}

internal val remoteCliLeavesNoStdin: List<CliLeaf> = buildRemoteCliLeaves(allowStdin = false)
internal val remoteCliLeavesWithStdin: List<CliLeaf> = buildRemoteCliLeaves(allowStdin = true)

internal inline fun requireSyntax(condition: Boolean, message: () -> String) {
    if (!condition) throw UsageError(message())
}

private fun CliArguments.parseHookSection(list: Boolean = false): ParsedStaticArgs {
    val raw = option("--scope") ?: if (list) CliHookSection.allToken else defaultWriteHookSection.token
    if (list && raw == CliHookSection.allToken) {
        return ParsedStaticArgs.HookList(CliHookSection.entries)
    }
    val section = CliHookSection.entries.firstOrNull { it.token == raw }
        ?: throw UsageError(
            CliHookSection.entries.joinToString(" or ", transform = CliHookSection::token).let { choices ->
                if (list) "Choose ${CliHookSection.allToken}, $choices for --scope." else "Choose $choices for --scope."
            },
        )
    return if (list) ParsedStaticArgs.HookList(listOf(section)) else ParsedStaticArgs.HookWrite(section)
}

internal fun CliArguments.exclusive(vararg options: String) {
    requireSyntax(options.count(::flag) <= 1) { "${options.joinToString(", ")} are mutually exclusive." }
}

private fun CliArguments.either(vararg options: String) {
    requireSyntax(options.count(::flag) == 1) { "Specify exactly one of ${options.joinToString(", ")}." }
}

private fun CliArguments.required(vararg options: String) {
    options.forEach { requireSyntax(flag(it)) { "$it is required." } }
}

internal fun CliArguments.nonBlank(option: String) {
    requireSyntax(this.option(option)?.isNotBlank() != false) { "$option must not be blank." }
}

private fun CliArguments.boolOption(name: String): Boolean? =
    option(name)?.let { it.toBooleanStrictOrNull() ?: throw UsageError("$name must be true or false.") }

private fun CliArguments.optionalResume(): Boolean? {
    if (!flag("--resume")) return null
    return requireResume()
}

private fun CliArguments.requireResume(): Boolean =
    when (option("--resume")) {
        "true" -> true
        "false" -> false
        else -> throw UsageError("Specify --resume true or --resume false.")
    }

private fun CliArguments.validateScheduleFields(): String? {
    nonBlank("--description")
    nonBlank("--message")
    return option("--cron")?.let { raw ->
        try {
            val parsed = parseZonedCron(raw)
            formatZonedCron(parsed.zoneId, parsed.cron.value)
        } catch (invalid: IllegalArgumentException) {
            throw UsageError("Invalid --cron: ${invalid.message}")
        }
    }
}

private fun CliArguments.intRange(option: String, range: IntRange): Int? =
    this.option(option)?.let { raw ->
        raw.trim().toIntOrNull()?.takeIf { it in range }
            ?: throw UsageError("$option must be an integer between ${range.first} and ${range.last}.")
    }

private fun CliArguments.rejectLegacySession() {
    requireSyntax(!flag("--session")) {
        "Option --session has been removed; Session ID is now unified with root Agent ID. Use --agent <root-agent-id> instead."
    }
}

private fun CliArguments.validateAgentName(): String? =
    option("--name")?.let { text ->
        normalizeCliSingleLineAgentName(text) ?: throw UsageError("Name must be non-blank single-line text.")
    }

public actual fun normalizeCliSingleLineAgentName(raw: String): String? =
    normalizeSingleLineAgentName(raw)

public actual fun parseCliLlmKind(raw: String): CliLlmKind? =
    CliLlmKind.entries.firstOrNull { it.wireName == raw }

public actual fun parseKnownReasoningEffort(raw: String): ReasoningEffort.Known? = try {
    Json.decodeFromJsonElement(KnownReasoningEffortSerializer, JsonPrimitive(raw))
} catch (_: IllegalArgumentException) {
    null
}

public actual fun parseCliServiceTier(raw: String): ServiceTier? =
    ServiceTier.entries.firstOrNull { it.requestValue == raw }

private fun CliArguments.hasModelOrAcpOptions(allowLlmKind: Boolean): Boolean =
    providerOptions.any { flag(it.name) } ||
        (allowLlmKind && flag(llmKind.name)) ||
        flag(acpClient.name) ||
        flag(acpConfig.name)

public actual fun parseKeyValuePair(raw: String): Pair<String, String>? {
    val separator = raw.indexOf('=')
    if (separator < 1 || raw.substring(0, separator).isBlank()) return null
    return raw.substring(0, separator) to raw.substring(separator + 1)
}

private fun CliArguments.parseUniqueAcpConfigPairs(): List<Pair<String, String>> {
    val seen = mutableSetOf<String>()
    return values(acpConfig.name).map { value ->
        val pair = parseKeyValuePair(value)
            ?: throw UsageError("--acp-config requires KEY=VALUE with a non-blank key.")
        requireSyntax(seen.add(pair.first)) { "Duplicate --acp-config key '${pair.first}'." }
        pair
    }
}

private fun CliArguments.validateRunnerGroup(allowLlmKind: Boolean): List<Pair<String, String>> {
    val hasProvider = providerOptions.any { flag(it.name) }
    val hasLlmKind = allowLlmKind && flag(llmKind.name)
    val hasAcp = flag(acpClient.name) || flag(acpConfig.name)
    requireSyntax(!((hasProvider || hasLlmKind) && hasAcp)) {
        "Provider and model options cannot be used with ACP options."
    }
    return when {
        hasAcp -> {
            requireSyntax(flag(acpClient.name)) { "--acp-client is required when specifying --acp-config." }
            nonBlank(acpClient.name)
            parseUniqueAcpConfigPairs()
        }
        hasProvider || hasLlmKind -> {
            requireSyntax(flag(provider.name)) { "--provider is required when specifying model options." }
            requireSyntax(flag(model.name)) { "--model is required when specifying --provider." }
            providerOptions.forEach { nonBlank(it.name) }
            option(effort.name)?.let { raw ->
                requireSyntax(parseKnownReasoningEffort(raw) != null) {
                    if (raw == "default") "--reasoning-effort default is not allowed; omit it only for Gemini server default."
                    else "Invalid --reasoning-effort '$raw'; expected one of none, minimal, low, medium, high, xhigh, max, auto."
                }
            }
            option(tier.name)?.let { raw ->
                requireSyntax(parseCliServiceTier(raw) != null) {
                    if (raw == "default") "--service-tier default is not allowed; omit --service-tier for standard routing."
                    else "Invalid --service-tier '$raw'; expected priority, flex, or ultrafast."
                }
            }
            if (hasLlmKind) {
                val rawKind = option(llmKind.name)!!
                val kind = parseCliLlmKind(rawKind)
                    ?: throw UsageError("Invalid --llm-kind '$rawKind'; expected codex, deepseek, or gemini.")
                when (kind) {
                    CliLlmKind.Codex -> requireSyntax(flag(effort.name)) {
                        "--reasoning-effort is required for --llm-kind codex."
                    }
                    CliLlmKind.DeepSeek -> {
                        requireSyntax(flag(effort.name)) {
                            "--reasoning-effort is required for --llm-kind deepseek."
                        }
                        requireSyntax(!flag(tier.name)) {
                            "--service-tier is not supported for --llm-kind deepseek."
                        }
                    }
                    CliLlmKind.Gemini -> requireSyntax(!flag(tier.name)) {
                        "--service-tier is not supported for --llm-kind gemini."
                    }
                }
            }
            emptyList()
        }
        else -> emptyList()
    }
}

private fun CliArguments.validateSpawnOptions(): List<Pair<String, String>> {
    validateAgentName()
    nonBlank(cwd.name)
    return validateRunnerGroup(allowLlmKind = false)
}

private fun CliArguments.validateConfigSetOptions(): List<Pair<String, String>> {
    nonBlank(cwd.name)
    return validateRunnerGroup(allowLlmKind = true)
}

private fun CliArguments.parseTargetScope(): ParsedStaticArgs.TargetScope {
    required(targetScopeOption.name)
    val owner = CliScope.parse(option(targetScopeOption.name), settingsRead = false)?.owner
        ?: throw UsageError("${targetScopeOption.name} must be user or tenant.")
    return ParsedStaticArgs.TargetScope(owner)
}

private fun validateAskId(raw: String): CliAskAddress =
    CliAskAddress.parse(raw) ?: throw UsageError("ASK-ID must have the form AGENT:LOCAL.")

private data class CwdCandidates(val path: String?, val named: QualifiedCwd?)

private fun parseCliCwdCandidates(raw: String): CwdCandidates? {
    if (raw.isBlank() || '\u0000' in raw) return null
    if (raw.startsWith(":env:")) {
        return parseQualifiedCwd(raw.removePrefix(":env:"))?.let { CwdCandidates(null, it) }
    }
    if (raw.startsWith(":path:")) {
        val path = raw.removePrefix(":path:")
        return if (path.isNotBlank() && canBeUnqualifiedCwd(path)) CwdCandidates(path, null) else null
    }
    val path = raw.takeIf(::canBeUnqualifiedCwd)
    val named = parseQualifiedCwd(raw)
    return if (path == null && named == null) null else CwdCandidates(path, named)
}

public actual fun canBeUnqualifiedCwd(raw: String): Boolean {
    val colon = raw.indexOf(':')
    if (colon < 0 || raw.take(colon).any { it == '/' || it == '\\' }) return true
    val firstPathChar = raw.getOrNull(2)
    return colon == 1 && raw[0].isLetter() && (firstPathChar == '/' || firstPathChar == '\\')
}

public actual fun hasValidCliCwdSyntax(raw: String): Boolean = parseCliCwdCandidates(raw) != null

public actual suspend fun resolveCliCwd(
    raw: String,
    loadEnvironments: suspend () -> List<EnvironmentDescriptor>,
): CliCwd? {
    val (path, named) = parseCliCwdCandidates(raw) ?: return null
    if (named == null) return CliCwd.Path(requireNotNull(path))
    val match = loadEnvironments().matchEnvironmentName(named.environmentName)
    if (path != null) {
        when (match) {
            EnvironmentNameMatch.Unknown -> return CliCwd.Path(path)
            is EnvironmentNameMatch.Unique -> return CliCwd.Collision(raw)
            EnvironmentNameMatch.Ambiguous, EnvironmentNameMatch.Revoked -> Unit
        }
    }
    return CliCwd.Named(named, match)
}
