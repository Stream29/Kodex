package io.github.stream29.kodex.cli.server.contract

import com.github.ajalt.clikt.core.UsageError
import io.github.stream29.kodex.agentschedule.contract.formatZonedCron
import io.github.stream29.kodex.agentschedule.contract.parseZonedCron
import io.github.stream29.kodex.agentsession.contract.normalizeSingleLineAgentName
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.app.settings.contract.GeminiStorageDisclosure
import io.github.stream29.kodex.cli.usage.contract.CliCommandId.*
import io.github.stream29.kodex.cli.usage.contract.CliScope
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.rpc.models.MaxImageGifFrameCount
import io.github.stream29.kodex.rpc.models.MaxImageGifFrameDurationMs
import io.github.stream29.kodex.rpc.models.MaxImageReferenceImages
import io.github.stream29.kodex.rpc.models.MinImageGifFrameCount
import io.github.stream29.kodex.rpc.models.MinImageGifFrameDurationMs
import kotlinx.serialization.descriptors.elementNames
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val timeoutSeconds = Regex("^[1-9][0-9]*$")

private const val eventAwaitHelp =
    "Use `kodex event await` to wait for any listed event or `--timeout` to arrive. " +
        "Managed ACP always requires `--timeout`; pass `--event` for known targets—a child's `completion_event_id`, " +
        "a terminal's `exited_event_id`, a question's `resolved_event_id`, or a cross-session event. " +
        "Explicit `--event` targets do not block other events; omit `--event` only for a pure timed wait. " +
        "A hit or timeout returns JSON on stdout (exit 0) and continues this prompt; other events trigger " +
        "session/cancel and arrive next prompt.\n\n" +
        "External scripts and terminals require at least one `--event` and may omit `--timeout` to wait indefinitely. " +
        "Inspect the JSON result even on exit 0 (`retired` is external-only and means the target can no longer occur). " +
        "After a disconnect, rerun with the same `--event` IDs. Do not poll, use `sleep`, or create a `kodex schedule` " +
        "to wait; schedules deliver messages directly and cannot be awaited."

private val askCreateHelp = """
    A root Agent asks the user; a subagent asks only its direct parent. A caller can create only for itself.
    Provide one JSON object via --json or --file [ENV:]PATH (not both). Required: questions is a non-empty array of objects with non-blank string fields id, header, and question; ids must be distinct and no value may contain NUL (\u0000). Optional per question: options as {label, description} objects with distinct non-blank labels (the host adds Other and Skip automatically; do not add placeholders). Optional booleans (default false): isSecret masks and redacts non-skip answers; isMultiSelect allows multiple choices plus an optional Other note. Omit autoResolutionMs.

    Returns a receipt with resolved_event_id and revert_clock unless --wait is set. With --wait, only the answer is returned; disconnect attempts to withdraw the question, though an answer may already have won. For durable waits, create without --wait and pass resolved_event_id to await_event (Built-in) or kodex event await --timeout (managed ACP). On an unknown outcome, inspect kodex ask get AGENT:LOCAL or kodex ask list --agent ID; use kodex ask wait AGENT:LOCAL to observe, and stop rather than duplicating an unidentifiable question.
""".trimIndent()

private val askAnswerHelp = """
    Only the user can answer a root Agent's question; only a subagent's direct parent can answer its question.
    Use the full ASK-ID (AGENT:LOCAL) and one JSON object via --json or --file [ENV:]PATH (not both). The required answers object uses question IDs (questions[].id, not ASK-ID) as keys. Each value has a required answers array of non-blank strings (bare CLI free text allowed), optional nullable user_note, and optional skipped boolean (default false). For a skip, set skipped=true, answers=[], and omit or null user_note (even "" is rejected); otherwise at least one of answers or user_note must be non-empty, with no NUL (\u0000). --file reads a regular UTF-8 file; a user answering a root can use an online environment and absolute path (or ~/path), and a parent answering a child can use a path relative to its host cwd.

    The first valid answer wins if the question is pending at write time, even after a revert. Programs may pass the original receipt or list/get entry's revert_clock to --expected-revert-clock (never fetch a replacement clock). Success returns the actual resolved_revert_clock; revert_clock_mismatch writes nothing. On conflict or an unknown outcome, inspect kodex ask get AGENT:LOCAL; never retry automatically or drop the condition. Stop if missing, answered, or uncertain; if pending, reconfirm intent because a revert can restore an old answer.
""".trimIndent()

private const val terminalReadHelp =
    "Without --follow, reads once non-destructively and prints only UTF-8 text. Whitespace, newlines, " +
        "an unterminated final line and control characters are preserved; an empty slice prints nothing. " +
        "Pipeline example: kodex terminal read ID | tail -n 100.\n\n" +
        "--offset and --limit address raw source bytes (not characters); the omission marker does not " +
        "count toward --limit. A short --limit or an --offset inside a multi-byte UTF-8 character can " +
        "return fewer characters or nothing; re-read from the same requested offset with a wider limit " +
        "(at least 4 bytes for an incomplete character) or wait for more output (a final incomplete " +
        "character may be counted as omitted). Invalid UTF-8 in the returned slice becomes U+FFFD. If " +
        "bytes between retained head and tail were dropped, the literal marker " +
        "\"\\n... N bytes omitted ...\\n\" is inserted in place, even when head or tail is empty. The same " +
        "marker can occur as literal output.\n\n" +
        "One-shot text has no offset, cursor, next byte position, status, total size or structured gap; " +
        "do not derive a byte cursor or a read receipt from it. terminal details gives a total at a " +
        "separate time. With --follow (-f; incompatible with --limit, accepts --offset), stdout is JSON " +
        "lines with status, text and byte positions; progress may advance with empty text. Follow waits " +
        "and ends only when the terminal is non-running and rendered output reaches totalByteCount, not " +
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
    listOf("mcp") to "Manage MCP servers.",
    listOf("provider") to "Manage LLM and tool providers.",
    listOf("provider", "models") to "Manage provider model catalogs.",
    listOf("schedule") to "Manage persisted schedules.",
    listOf("session") to "List and manage independent sessions.",
    listOf("settings") to "Read or replace backend settings.",
    listOf("shell") to "Manage per-environment shells.",
    listOf("terminal") to "Manage environment terminals.",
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
private val resumeChoice = opt(
    "resume",
    "true|false",
    "Continue inference after success (false stops the turn immediately).",
)
private val agent = opt("agent", "ID", "Target Agent ID (may be in another session); does not change the caller.", "a")
private val requiredAgent = agent.copy(description = "Required target Agent ID (may be in another session); does not change the caller.")
private val agentOrCaller = agent.copy(description = "Target Agent ID. Defaults to the calling Agent.")
private val env = opt("env", "ENV_NAME", "Target environment name.", "e")
private val id = opt("id", "ID", "ACP client profile ID.")
private val server = listOf(CliOperand("SERVER", help = "Exact MCP server name; place options before -- if it starts with '-'."))
private val terminalId = listOf(CliOperand("TERMINAL-ID", help = "Terminal ref AGENT:LOCAL, cli:LOCAL, or an existing opaque ref; use -- if it starts with '-'."))
private val askId = operand("ASK-ID")
private val providerId = operand("ID")
private val targetScopeOption = opt("target-scope", "user|tenant", "Target ownership scope (user or tenant).")
private val shellName = operand("NAME")
private val legacySession = opt("session", "ID", "Removed; use --agent <root-agent-id> instead.").copy(hidden = true)
private const val cwdSyntax =
    "Use <env_name>:<path> or a path (not both); disambiguate drive letters with :env:C:/repo or :path:C:/repo."
private val cwd = opt("cwd", "WORKSPACE", "$cwdSyntax Uses the inherited/default environment when no env is named.")
private val provider = opt("provider", "ID", "Select a Responses or Gemini Interactions provider.")
private val acpClient = opt("acp-client", "ID", "Select an ACP client profile ID.")
private val acpConfig = opt("acp-config", "KEY=VALUE", "Override an ACP config option (repeatable).", repeat = true)
private val unsetAcpConfig = opt("unset-acp-config", "KEY", "Remove an ACP config override (repeatable).", repeat = true)
private val model = opt(
    "model",
    "MODEL",
    "Exact eligible model slug from provider models list ID (remote baseModels filtered by API/text capability and reasoning options, or effectiveExtraModelIds). Configured extra IDs are unverified and may fail or incur billing. Gemini requires a remote Hydrogen candidate when no model is explicit or inherited.",
)
private val effort = opt(
    "reasoning-effort",
    "EFFORT",
    "Reasoning effort. Use the provider's current catalog. Configured extra IDs: ChatGPT OAuth/Codex API allow medium plus supplemental levels; DeepSeek requires an explicit known level (no none/auto); Gemini allows server default or a supplemental level. Gemini omission inherits only for the same provider and model.",
)
private val tier = opt("service-tier", "TIER", "Set the service tier (Responses only).")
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
    opt("base", "DIRECT_SHELL", "Auto-detected direct shell that executes the script."),
    opt("script", "SCRIPT", "Script to execute with the original command in KODEX_CMD."),
    file.copy(description = "Read the script from a Daemon file ([<env>:]<path>)."),
    opt("description", "TEXT", "Optional human-readable description."),
)
private val extraModelOption = opt(
    "extra-model",
    "ID",
    "Extra catalog model ID (repeatable; no '*' wildcards). Configured extra IDs are unverified, not proven supported, and may fail or incur billing.",
    repeat = true,
)
private val providerModelOptions = listOf(
    opt("summary-model", "MODEL", "Retired: local Handoff does not call a model.").copy(hidden = true),
    extraModelOption,
    opt("model-override", "PATTERN:SPEC", "Model override rule (repeatable), e.g. 'gpt-6*:ctx=256k,pct=95,auto_compact=200k'.", repeat = true),
    opt("model-override-json", "JSON", "JSON array of ProviderModelOverrideRule objects."),
    opt("custom-model", "SPEC", "Retired: use --extra-model and --model-override instead.", repeat = true).copy(hidden = true),
)
private val fullProviderModelOptions = providerModelOptions + listOf(
    opt("compaction", "MODE", "Compaction strategy: local_summary (local Handoff), remote_v2, or disabled (when supported)."),
    opt("image-model", "MODEL", "Image generation model slug."),
)
private val providerKeyFile = file.copy(description = "Read the API key from a Daemon file ([<env>:]<path>).")
private val providerSecretOptions = listOf(
    opt("api-key", "KEY", "Prefer --file to keep the secret out of process argv."),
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

internal val remoteCliLeaves: List<CliLeaf> = listOf(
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
        required("--id", "--target-scope")
        requireSyntax(CliScope.parse(option("--target-scope"), settingsRead = false) != null) {
            "--target-scope must be user or tenant."
        }
        ParsedStaticArgs.None
    },
    CliLeaf(
        AgentSpawn,
        "Create a child agent or a new session.",
        listOf(
            flag("root", "Create an independent root Session instead of a direct child of the calling Agent."),
            opt("name", "NAME", "Required for a child; optional for a root Session."), message, file,
        ) + spawn,
        epilog = "With a calling Agent invocation (and no --root), creates a child: --name and exactly one of --message or --file are required (task text must not be blank). " +
            "With --root or no calling Agent invocation, creates a root Session: --name and initial input (--message or --file, mutually exclusive; empty string rejected when provided) are optional.",
    ) {
        val acpOverrides = validateSpawnOptions()
        exclusive("--message", "--file")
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
        opt("expected-epoch", "EPOCH", "Require the revert_clock from agent status."),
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
        val expectedEpoch = option("--expected-epoch")?.let { raw ->
            raw.toLongOrNull()?.takeIf { it >= 0L }
                ?: throw UsageError("--expected-epoch must be a non-negative integer.")
        }
        val types = typeFilter()?.mapTo(mutableSetOf()) { type ->
            CommitType.entries.firstOrNull { it.wireName == type }
                ?: throw UsageError("Invalid commit type '$type'.")
        } ?: CommitType.entries.toSet()
        ParsedStaticArgs.AgentRead(types, from, to, first, last, expectedEpoch)
    },
    CliLeaf(AgentRename, "Rename a root Agent or subagent.", listOf(requiredAgent, opt("name", "TEXT", "New Agent name."))) {
        required("--agent", "--name")
        ParsedStaticArgs.Name(checkNotNull(validateAgentName()))
    },
    CliLeaf(
        AgentStatus,
        "Show agent status, configuration, and context budget.",
        listOf(requiredAgent, opt("compact-command", "ID", "Read only this compaction result. Unknown does not mean failed; do not resubmit.")),
        epilog = "In context_window, effective_window_tokens is usable capacity. " +
            "remaining_tokens = max(compaction threshold - used_tokens, 0). " +
            "remaining_percent = floor(100 * remaining_tokens / effective_window_tokens). " +
            "Zero does not guarantee compaction. Null means unavailable. Without known capacity, Responses can still " +
            "report usage and remaining_tokens, but Gemini returns a null context_window. ACP always returns null for context_window.",
    ) {
        required("--agent")
        ParsedStaticArgs.None
    },
    CliLeaf(
        AgentConfigGet,
        "Show the agent's workspace and runner configuration.",
        listOf(agentOrCaller),
        epilog = "A null Gemini reasoning_effort uses the server default.",
    ),
    CliLeaf(
        AgentConfigSet,
        "Validate and queue an execution configuration change.",
        listOf(agentOrCaller) +
            spawn.filterNot { it.name == cwd.name || it.name == effort.name } + resumeChoice +
            effort.copy(description = "Responses: supported level for the target model (incompatible retained effort/tier is rejected). Gemini: use a listed level or default to clear. With --provider (even the same ID), omission selects the server default. Without --provider, omission keeps the current level even on a model change.") +
            cwd.copy(description = "$cwdSyntax A name fixes the environment now; a path uses the target Agent's workspace when the change runs.") +
            unsetAcpConfig,
        epilog = "Requires --cwd or a runner option, plus --resume true|false. Accepted means queued, not applied; check agent config get. Responses targets are validated against the provider's latest catalog (API/text support, reasoning levels, and service tiers). Gemini --provider selects a complete target; otherwise only supplied fields change (incompatible retained levels are rejected; set a supported level or default). Changes preempt active work and restart ACP when workspace or runner changes; --resume true continues, while --resume false on an unchanged configuration does not interrupt ongoing work.",
    ) {
        val resume = requireResume()
        val hasRunner = validateRunnerOptions()
        requireSyntax(flag(cwd.name) || hasRunner) { "Provide at least one execution configuration change." }
        ParsedStaticArgs.Resume(resume)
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
        listOf(requiredAgent, message, file),
        epilog = "Returns when accepted; acceptance does not mean completion.",
    ) {
        required("--agent")
        either("--message", "--file")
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
    CliLeaf(AgentThrow, "Fail the calling Agent's active turn with the supplied message.", listOf(message, file)) {
        either("--message", "--file")
        ParsedStaticArgs.None
    },
    CliLeaf(AgentFork, "Copy the Agent's current effective history into a new independent Session.",
        listOf(requiredAgent)) {
        required("--agent")
        ParsedStaticArgs.None
    },
    CliLeaf(
        AgentCompact,
        "Enqueue a manual compaction.",
        listOf(requiredAgent, resumeChoice),
        epilog = "Check the receipt with kodex agent status --agent ID --compact-command COMMAND_ID.",
    ) {
        required("--agent")
        ParsedStaticArgs.Resume(requireResume())
    },
    CliLeaf(AgentRevert, "Enqueue a history truncation at the observed epoch.", listOf(
        requiredAgent, resumeChoice,
        opt("until-exclusive", "INDEX", "First commit index to exclude (must be >= 2)."),
        opt("expected-epoch", "EPOCH", "Use revert_clock from agent status."),
    )) {
        required("--agent", "--until-exclusive", "--expected-epoch")
        val resume = requireResume()
        val untilExclusive = option("--until-exclusive")?.toLongOrNull()?.takeIf { it > 1L }
            ?: throw UsageError("--until-exclusive must be >= 2 to preserve initialization at commit index 1.")
        val expectedEpoch = option("--expected-epoch")?.toLongOrNull()?.takeIf { it >= 0L }
            ?: throw UsageError("--expected-epoch must be a non-negative integer.")
        ParsedStaticArgs.AgentRevert(resume, untilExclusive, expectedEpoch)
    },
    CliLeaf(AgentSql, "Execute bounded read-only SQL or describe the public query model.", listOf(
        opt("query", "SQL", "Execute one inline UTF-8 SQL statement (maximum 64 KiB)."),
        file.copy(description = "Read one UTF-8 SQL statement from a Daemon file ([<env>:]<path>, maximum 64 KiB)."),
        flag("schema", "Print public relations, functions, and query examples without running a query."),
    )) {
        either("--query", "--file", "--schema")
        ParsedStaticArgs.None
    },
    CliLeaf(AskCreate, "Ask the user or parent for structured input.", listOf(
        agent.copy(description = "Asking Agent ID. Defaults to the calling Agent; users may only select a root Agent."),
        json, file, flag("wait", "Wait synchronously and return the answer to this call instead " +
            "of notifying the Agent. Disconnecting triggers an attempt to withdraw the unanswered question. " +
            "For durable waits, create without --wait and wait with await_event (Built-in) or " +
            "kodex event await --timeout (managed ACP) using its resolved_event_id."),
    ), epilog = askCreateHelp) {
        either("--json", "--file")
        ParsedStaticArgs.None
    },
    CliLeaf(
        AskList,
        "List questions for a root or agent.",
        listOf(agent.copy(description = "Target root or agent. Defaults to pending questions from direct children; " +
            "agents can list their own history by ID. Users must specify an Agent.")),
        epilog = "Each entry includes its full ask_id, revert_clock, and resolved_event_id when available.",
    ),
    CliLeaf(AskGet, "Show one question by AGENT:LOCAL.", operands = askId,
        epilog = "Pending questions target the current revert_clock. Answered questions use answer.resolved_revert_clock, " +
            "which can differ after a revert. If absent on an answered question, resolved_event_id is null.") {
        ParsedStaticArgs.Ask(validateAskId(positionals.single()))
    },
    CliLeaf(
        AskAnswer,
        "Answer a question as the user or direct parent.",
        listOf(
            opt("expected-revert-clock", "CLOCK", "Optional program check: require the original question entry's revert_clock."),
            json,
            file,
        ),
        askId,
        epilog = askAnswerHelp,
    ) {
        val address = validateAskId(positionals.single())
        val expectedRevertClock = option("--expected-revert-clock")?.let { raw ->
            raw.toLongOrNull()?.takeIf { it >= 0L }
                ?: throw UsageError("--expected-revert-clock must be a non-negative 64-bit signed integer.")
        }
        either("--json", "--file")
        ParsedStaticArgs.Ask(address, expectedRevertClock)
    },
    CliLeaf(AskWait, "Wait for an existing question's answer.", operands = askId,
        epilog = "Returns only the answer, or ASK_UNAVAILABLE if missing or withdrawn. " +
        "This observer does not take ownership or redirect notifications; disconnecting never cancels the question. " +
        "Use kodex ask create --wait for a new synchronous question.") {
        ParsedStaticArgs.Ask(validateAskId(positionals.single()))
    },
    CliLeaf(EnvironmentList, "List execution environments and their status."),
    CliLeaf(EnvironmentConnect, "Generate a one-time onboarding command for a new environment.", listOf(
        opt("name", "NAME", "Optional initial display name for the newly connected environment."),
        flag("foreground", "Run the remote daemon in the foreground instead of installing a background service."),
    )),
    CliLeaf(EnvironmentRename, "Rename an active execution environment.",
        operands = listOf(CliOperand("NAME"), CliOperand("NEW-NAME"))),
    CliLeaf(EnvironmentRemove, "Revoke and remove an execution environment.", operands = operand("NAME")),
    CliLeaf(EnvironmentTransferScope, "Transfer an execution environment between private and tenant scopes.",
        listOf(targetScopeOption), operand("NAME")) {
        required("--target-scope")
        requireSyntax(CliScope.parse(option("--target-scope"), settingsRead = false) != null) {
            "--target-scope must be user or tenant."
        }
        ParsedStaticArgs.None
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
        opt("scope", "all|backend|frontend", "Which hook section to list (default: all)."),
    )) { validateHookSection(list = true) },
    CliLeaf(HookAdd, "Add a personal hook. Filter events in the command.", listOf(
        opt("name", "NAME", "Unique hook name within the selected scope."),
        opt("env", "ENV_NAME", "Target client-agent environment name."),
        opt("command", "COMMAND", "Shell command executed on the target client-agent."),
        opt("scope", "backend|frontend", "Settings section to update (default: backend)."),
    )) {
        required("--name", "--env", "--command")
        validateHookSection()
    },
    CliLeaf(HookRemove, "Remove a configured notification hook by name.", listOf(
        opt("name", "NAME", "Name of the hook to remove."),
        opt("scope", "backend|frontend", "Settings section to update (default: backend)."),
    )) {
        required("--name")
        validateHookSection()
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
    CliLeaf(McpTransferScope, "Transfer an MCP server between private and tenant scopes.",
        listOf(targetScopeOption), server) {
        required("--target-scope")
        requireSyntax(CliScope.parse(option("--target-scope"), settingsRead = false) != null) {
            "--target-scope must be user or tenant."
        }
        ParsedStaticArgs.None
    },
    CliLeaf(ProviderList, "List configured providers and tool routing bindings."),
    CliLeaf(ProviderAddCodexApi, "Create a Codex API or relay provider.", listOf(
        opt("label", "LABEL", "Unique Provider label."),
        opt("base-url", "URL", "Base URL of the Codex API / relay endpoint."),
        opt("capability", "CAP", "Repeatable capability (llm, image). Defaults to llm.", repeat = true),
    ) + providerSecretOptions + fullProviderModelOptions,
    ) {
        required("--label", "--base-url")
        either("--api-key", "--file")
        ParsedStaticArgs.None
    },
    CliLeaf(ProviderAddDeepSeekResponses, "Create a DeepSeek Responses provider.", listOf(
        opt("label", "LABEL", "Unique Provider label."),
        opt("base-url", "URL", "Optional base URL for a DeepSeek Responses gateway. Defaults to the official endpoint."),
        opt("capability", "CAP", "Repeatable capability (llm, web_search). Defaults to llm.", repeat = true),
        opt("compaction", "MODE", "Compaction strategy: local_summary (local Handoff, default) or disabled."),
        providerKeyFile,
    ) + providerModelOptions) {
        required("--label", "--file")
        nonBlank("--base-url")
        ParsedStaticArgs.None
    },
    CliLeaf(ProviderAddGeminiInteractions, "Create a Gemini Interactions provider.", listOf(
        opt("label", "LABEL", "Unique Provider label."),
        opt("store", "true|false", "Whether Google stores Gemini interactions (default true)."),
        providerKeyFile,
        extraModelOption,
    ), epilog = "Uses a Google API key from --file; only the fixed Google endpoint is supported (not Vertex AI or proxies). " +
        "Configured --extra-model IDs must be exact single-segment model slugs (no 'models/' or '/'); they are unverified, " +
        "allow the server default or a listed thinking level, and may fail or incur billing.\n\n$GeminiStorageDisclosure") {
        required("--label", "--file")
        ParsedStaticArgs.None
    },
    CliLeaf(ProviderUpdate, "Update provider settings, capabilities, credentials, or model overrides.", listOf(
        opt("label", "LABEL", "New unique label."),
        opt("base-url", "URL", "New base URL for API key providers."),
        opt("capability", "CAP", "Replace enabled capabilities (repeatable: llm, web_search, image).", repeat = true),
        flag("clear-image-model", "Clear custom image model override."),
        flag("clear-extra-models", "Clear all extra catalog model IDs."),
        flag("clear-model-overrides", "Clear all model override rules."),
        opt("store", "true|false", "Gemini only; omit to keep current. $GeminiStorageDisclosure"),
        flag("clear-custom-models", "Retired: use --clear-extra-models and/or --clear-model-overrides instead.").copy(hidden = true),
    ) + providerSecretOptions + fullProviderModelOptions, providerId,
    ) {
        exclusive("--api-key", "--file")
        exclusive("--image-model", "--clear-image-model")
        exclusive("--extra-model", "--clear-extra-models")
        exclusive("--model-override", "--model-override-json", "--clear-model-overrides")
        ParsedStaticArgs.None
    },
    CliLeaf(ProviderDelete, "Delete a stored provider.", operands = providerId),
    CliLeaf(ProviderTransferScope, "Transfer a provider between private and tenant scopes.",
        listOf(targetScopeOption), providerId) {
        required("--target-scope")
        requireSyntax(CliScope.parse(option("--target-scope"), settingsRead = false) != null) {
            "--target-scope must be user or tenant."
        }
        ParsedStaticArgs.None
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
            "Missing budgets and reasoning options may come from models.dev or exact built-in data. effectiveExtraModelIds lists active configured extras (absent without a live LLM catalog); extraModelMetadata contains only online fields used for those IDs, not built-ins. Extras never supply search candidates. Supplemental data is unverified; requests may fail or incur billing. Choose by exact slug.",
    ),
    CliLeaf(
        ProviderModelsRefresh,
        "Refresh the provider model catalog.",
        operands = providerId,
        epilog = "Check outcome even on exit 0. Refresh also works for search-only providers, whose catalogs load on demand. This receipt describes the attempt; use 'provider models list ID' for the current backend's cached candidate and diagnostics. modelCount counts remote rows, excluding configured extras. Gemini counts distinct remote candidates, not verified models. An empty success replaces the cache; failure or cooldown retains the last complete list.",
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
        listOf(scheduleTarget) + scheduleText + scheduleTrigger,
        epilog = "Requires --description, a message (--message or --file), and exactly one trigger. " +
            "Messages go to the root session and cannot be awaited. Use only for user-requested persisted tasks or " +
            "reminders, not in-turn waiting, retry backoff, or delayed checks. Built-in agents use await_event; " +
            "managed ACP agents use kodex event await --timeout.",
    ) {
        required("--description")
        either("--message", "--file")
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
    CliLeaf(ScheduleUpdate, "Update a schedule's description, message, state, or trigger.",
        scheduleText + opt("enabled", "true|false", "Resume (true) or pause (false) the schedule.") + scheduleTrigger,
        operand("SCHEDULE-ID")) {
        exclusive("--message", "--file")
        exclusive("--delay-seconds", "--at", "--cron")
        val cron = validateScheduleFields()
        val enabled = boolOption("--enabled")
        requireSyntax(scheduleText.any { flag(it.name) } || flag("--enabled") || scheduleTrigger.any { flag(it.name) }) {
            "Specify --description, --message, --file, --enabled or a trigger."
        }
        ParsedStaticArgs.Schedule(cron, enabled)
    },
    CliLeaf(ScheduleDelete, "Delete a schedule by ID.", operands = operand("SCHEDULE-ID")),
    CliLeaf(Search, "Search the web or inspect pages.", listOf(
        agent,
        opt("query", "QUERY", "Web search query (repeatable).", "q", repeat = true),
        opt("domain", "DOMAIN", "Domain filter for -q/--query (repeatable).", repeat = true),
        opt("recency", "DAYS", "Recency filter in days for -q/--query."),
        json, file,
    ), epilog = buildString {
        append("SearchCommands (--json or --file) accepts only ")
        val descriptor = SearchCommands.serializer().descriptor
        descriptor.elementNames.forEachIndexed { index, name ->
            if (index > 0) append(if (index == descriptor.elementsCount - 1) ", and " else ", ")
            append(name)
        }
        append(". Uses the global Web Search provider, not the session model. Search-only catalogs load on first use or expiry. OAuth search access is unverified and requests may incur charges. Do not resubmit an unknown outcome.")
    }) {
        either("--query", "--json", "--file")
        requireSyntax(flag("--query") || !(flag("--domain") || flag("--recency"))) { "--domain and --recency require --query." }
        ParsedStaticArgs.None
    },
    CliLeaf(SessionList, "List the backend's session catalog.", listOf(flag("include-archived", "Include archived Sessions."))),
    CliLeaf(
        SessionSpawn,
        "Create an independent session, optionally with a first message.",
        spawn + listOf(opt("name", "NAME", "Optional Session title."), message, file),
        epilog = "Creates an independent root Session. --name and initial input (--message or --file, mutually exclusive; empty string rejected when provided) are optional.",
    ) {
        val acpOverrides = validateSpawnOptions()
        exclusive("--message", "--file")
        ParsedStaticArgs.AcpOverrides(acpOverrides)
    },
    CliLeaf(SessionRename, "Rename a session.", listOf(requiredAgent, legacySession, opt("name", "TEXT", "New Session title."))) {
        rejectLegacySession()
        required("--agent", "--name")
        ParsedStaticArgs.Name(checkNotNull(validateAgentName()))
    },
    CliLeaf(SessionArchive, "Archive a root session without stopping its turn.",
        listOf(requiredAgent, legacySession)) {
        rejectLegacySession()
        required("--agent")
        ParsedStaticArgs.None
    },
    CliLeaf(SessionUnarchive, "Restore an archived root session.",
        listOf(requiredAgent, legacySession)) {
        rejectLegacySession()
        required("--agent")
        ParsedStaticArgs.None
    },
    CliLeaf(SessionDelete, "Permanently delete a root session.",
        listOf(requiredAgent, legacySession)) {
        rejectLegacySession()
        required("--agent")
        ParsedStaticArgs.None
    },
    CliLeaf(SettingsGet, "Print effective settings or an editable layer with its revision."),
    CliLeaf(SettingsSet, "Replace one layer using the expectedRevision from settings get --scope user or tenant.", listOf(
        opt("json", "JSON", "Complete layer JSON with expectedRevision, patch and context directories."),
        file.copy(description = "Read the layer JSON from a Daemon file ([<env>:]<path>)."),
    )) {
        either("--json", "--file")
        ParsedStaticArgs.None
    },
    CliLeaf(ShellList, "List auto-detected and registered shells for an execution environment.", listOf(shellEnv)),
    CliLeaf(ShellRefresh, "Re-probe built-in shells on a live execution environment and update its catalog.", listOf(shellEnv)),
    CliLeaf(ShellAdd, "Register a derived shell with --base and either --script or --file.", shellUpsert, shellName) {
        required("--base")
        either("--script", "--file")
        nonBlank("--base")
        nonBlank("--script")
        ParsedStaticArgs.None
    },
    CliLeaf(ShellUpdate, "Update a derived shell, preserving omitted fields.", shellUpsert, shellName) {
        exclusive("--script", "--file")
        requireSyntax(flag("--base") || flag("--script") || flag("--file") || flag("--description")) {
            "Specify --base, --script, --file or --description."
        }
        nonBlank("--base")
        nonBlank("--script")
        ParsedStaticArgs.None
    },
    CliLeaf(ShellRemove, "Remove a derived shell from an execution environment.", listOf(shellEnv), shellName),
    CliLeaf(TerminalSpawn, "Execute a shell command on an environment and track its terminal.", listOf(
        env, opt("cwd", "DIR", "Working directory on the target environment (defaults to '~')."),
        opt("timeout", "SECONDS", "Seconds to wait for initial output (default 10; 0 returns immediately)."),
        opt("max-output-tokens", "TOKENS", "Optional output token cap for initial response."),
        opt("shell", "SHELL", "Shell name from the target environment's shell catalog (see 'kodex shell list')."),
        file.copy(description = "Read the shell command from a Daemon file ([<env>:]<path>; mutually exclusive with COMMAND)."),
        flag("no-tty", "Disable PTY allocation and run with piped stdio."),
        flag("no-login", "Disable login shell initialization."),
        flag("no-notify", "Do not notify the owning agent when the terminal exits."),
        opt("ttl", "SECONDS", "Optional maximum runtime lease before automatic termination."),
    ), listOf(CliOperand("COMMAND", optional = true, help = "Shell command to run (mutually exclusive with --file).")),
        epilog = "Specify either COMMAND or --file.") {
        requireSyntax(positionals.isNotEmpty() != flag("--file")) { "Specify either COMMAND or --file." }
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
    CliLeaf(TerminalList, "List active and recent terminals.", listOf(env)),
    CliLeaf(TerminalDetails, "Show one terminal's metadata and lifecycle state.", operands = terminalId),
    CliLeaf(
        TerminalRead,
        "Non-destructively print buffered output as UTF-8 text once, or stream JSON lines with --follow.",
        listOf(
            opt("offset", "BYTES", "Zero-based raw source byte offset (default 0); may land inside a UTF-8 character."),
            opt("limit", "BYTES", "Maximum source bytes to return (default all); the omission marker does not count."),
            flag(
                "follow",
                "Stream status, text and byte positions as JSON lines until the terminal is non-running and output is drained.",
                "f",
            ),
        ),
        terminalId,
        epilog = terminalReadHelp,
    ) {
        exclusive("--limit", "--follow")
        ParsedStaticArgs.None
    },
    CliLeaf(TerminalWrite, "Write text or file contents to a terminal.", listOf(
        file.copy(description = "Read UTF-8 text to write from a Daemon file ([<env>:]<path>; mutually exclusive with CHARS)."),
        flag("eof", "Close process stdin after writing."),
    ), terminalId + CliOperand("CHARS", optional = true, help = "Text to write (mutually exclusive with --file)."),
        epilog = "Provide CHARS or --file (mutually exclusive), optionally with --eof; or pass --eof alone.") {
        val chars = positionals.size == 2
        requireSyntax(!(chars && flag("--file"))) { "Cannot combine positional CHARS with --file." }
        requireSyntax(chars || flag("--file") || flag("--eof")) { "Provide CHARS, --file, or --eof." }
        ParsedStaticArgs.None
    },
    CliLeaf(TerminalKill, "Request termination of a background environment terminal.", operands = terminalId),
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

internal inline fun requireSyntax(condition: Boolean, message: () -> String) {
    if (!condition) throw UsageError(message())
}

private fun CliArguments.validateHookSection(list: Boolean = false): ParsedStaticArgs {
    val scope = option("--scope")
    requireSyntax(scope == null || scope == "backend" || scope == "frontend" || list && scope == "all") {
        if (list) "Choose all, backend or frontend for --scope." else "Choose backend or frontend for --scope."
    }
    return ParsedStaticArgs.None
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
        normalizeSingleLineAgentName(text) ?: throw UsageError("Name must be non-blank single-line text.")
    }

private fun CliArguments.validateRunnerOptions(): Boolean {
    val hasProvider = providerOptions.any { flag(it.name) }
    val hasAcp = flag(acpClient.name) || flag(acpConfig.name) || flag(unsetAcpConfig.name)
    requireSyntax(!(hasProvider && hasAcp)) { "Provider and model options cannot be used with ACP options." }
    return hasProvider || hasAcp
}

internal fun parseKeyValuePair(raw: String): Pair<String, String>? {
    val separator = raw.indexOf('=')
    if (separator < 1 || raw.substring(0, separator).isBlank()) return null
    return raw.substring(0, separator) to raw.substring(separator + 1)
}

private fun CliArguments.validateSpawnOptions(): List<Pair<String, String>> {
    validateAgentName()
    validateRunnerOptions()
    nonBlank(cwd.name)
    providerOptions.forEach { nonBlank(it.name) }
    nonBlank(acpClient.name)
    return values(acpConfig.name).map { value ->
        parseKeyValuePair(value) ?: throw UsageError("--acp-config requires KEY=VALUE.")
    }
}

private fun validateAskId(raw: String): CliAskAddress =
    CliAskAddress.parse(raw) ?: throw UsageError("ASK-ID must have the form AGENT:LOCAL.")
