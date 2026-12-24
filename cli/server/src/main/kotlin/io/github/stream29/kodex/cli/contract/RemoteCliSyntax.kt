package io.github.stream29.kodex.cli.contract

import com.github.ajalt.clikt.core.UsageError
import io.github.stream29.kodex.agentschedule.contract.parseZonedCron
import io.github.stream29.kodex.agentsession.contract.normalizeSingleLineAgentName
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.app.settings.contract.GeminiStorageDisclosure
import io.github.stream29.kodex.cli.contract.CliCommandId.*
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.rpc.models.MaxImageGifFrameCount
import io.github.stream29.kodex.rpc.models.MaxImageGifFrameDurationMs
import io.github.stream29.kodex.rpc.models.MaxImageReferenceImages
import io.github.stream29.kodex.rpc.models.MinImageGifFrameCount
import io.github.stream29.kodex.rpc.models.MinImageGifFrameDurationMs
import kotlinx.serialization.descriptors.elementNames
import kotlin.time.Duration.Companion.seconds

private val timeoutSeconds = Regex("^[1-9][0-9]*$")
private const val eventAwaitExamples =
    "Managed ACP (known target): kodex event await --timeout 60 --event agent:43:completed --message 'Waiting for a child'\n\n" +
        "Managed ACP (pure timed delay/recheck): kodex event await --timeout 60 --message 'Wait before rechecking status'\n\n" +
        "External script (replace the sample ID with yours):\n\n" +
        "kodex event await --event agent:43:completed"

private const val eventAwaitHelp =
    "Managed ACP always requires --timeout. Pass --event for known targets (direct subagent completion_event_id, " +
        "background terminal exited_event_id, asynchronous ask resolved_event_id, and cross-session events); " +
        "explicit --event targets do not block mailbox notifications and do not cause duplicate delivery. " +
        "Omit --event only for a pure timed delay/recheck or when waiting for unknown mailbox notifications. " +
        "A retained hit at startup, a new non-mailbox hit, or timeout returns JSON on stdout (exit 0); " +
        "continue in this prompt. A timeout includes --message if supplied. New mailbox notifications " +
        "trigger session/cancel and are delivered in the next prompt.\n\n" +
        "External scripts and spawned terminals require at least one --event. Omit --timeout to wait indefinitely. " +
        "Read the single JSON result even on exit 0: occurred, timed_out, retired or delivery_failed. " +
        "Retired is returned only for external CLI waits and means the target can no longer occur; inspect event_id and reason " +
        "(managed waits bound liveness via the required --timeout instead).\n\n" +
        "Copy IDs from command output:\n\n" +
        "terminal spawn/list/details: exited_event_id\n\n" +
        "agent spawn/status: completion_event_id\n\n" +
        "agent status: current_stop_event_id, last_stop_event_id or next_stop_event_id (one specific turn)\n\n" +
        "ask create/list/get: resolved_event_id (answer)\n\n" +
        "Schedules deliver messages directly to the root Agent and cannot be awaited manually.\n\n" +
        "After a disconnect, repeat the same --event IDs to read facts retained for 24 hours. " +
        "Do not poll with status, read or sleep, and do not create a kodex schedule for waiting or " +
        "delayed follow-up checks.\n\n$eventAwaitExamples"

private val askCreateHelp = """
    A root Agent asks the user; a subagent asks only its direct parent. An Agent invocation can only create on its own Agent.

    Provide one JSON object with either --json JSON or --file [ENV:]PATH, not both. The same input works with --wait.

    Required: questions is a non-empty array of objects with string fields id, header, and question. Use a distinct, non-blank id for each question; the answer uses it as a key. The question text must not be blank. No form string may contain NUL (\u0000).

    Optional per question: options is an array of objects with string fields label and description. Labels must be non-blank and distinct within each question. Omit options or set it to null or [] for free text. The host always provides Other when options is non-empty and Skip on every question, so do not add placeholder Other or Skip choices yourself. isOther, isSecret, and isMultiSelect are booleans and default to false. isOther is retained only for wire compatibility and round-trips old values; it does not enable or disable Other. isSecret masks free-form input and redacts non-skip answers in read-only history and index views. isMultiSelect allows selecting multiple choices and optionally attaching an Other note.

    Omit the optional top-level autoResolutionMs (nullable integer in the signed 64-bit range). It is accepted for compatibility but does not automatically answer a question.

    Example (see kodex ask answer --help for the matching answer):

    kodex ask create --json '{"questions":[{"id":"q","header":"Name","question":"Project name?"}]}'

    With --wait, creation precedes waiting. Only the answer is returned, not a receipt. On disconnect, cleanup attempts to withdraw the pending question; an answer may already have won.

    If the outcome is unknown, use kodex ask get AGENT:LOCAL if you have the address. Otherwise use kodex ask list --agent ID (the asking Agent sees its own history; users see only pending root questions). If you cannot identify the question, stop rather than creating a duplicate. Use kodex ask wait AGENT:LOCAL to observe an existing question.
""".trimIndent()

private val askAnswerHelp = """
    Only the user can answer a root Agent's question. Only a subagent's direct parent can answer its question.

    Use the full ASK-ID (AGENT:LOCAL) and the answer. To inspect the question, run kodex ask get AGENT:LOCAL. By default the first valid answer wins if the question is pending at write time, even after a revert since you read it. A separate get does not bind the answer to that version.

    Provide one JSON object with either --json JSON or --file [ENV:]PATH, not both. Its required answers object must contain exactly the question IDs (questions[].id) as keys, not ASK-ID. Each value is an object with a required answers array, optional user_note string (nullable; omitted when absent), and optional skipped boolean (default false).

    For an explicit skip, set skipped to true, keep answers as [], and omit user_note (or set it to null; even "" is rejected). Otherwise, answers must be non-empty and/or user_note must be non-null; every string in answers and any provided user_note must be non-blank and contain no NUL (\u0000). Multi-select answers may include both selected option labels in answers and an Other note in user_note. CLI free-text answers may still be sent directly as bare strings in answers with no prefix, even for questions with options.

    Examples for question id q (replace 3483:7 with the full ask_id):

    Option or bare CLI text:
    kodex ask answer 3483:7 --json '{"answers":{"q":{"answers":["Atlas"]}}}'

    Note only (Other or option-less free text):
    kodex ask answer 3483:7 --json '{"answers":{"q":{"answers":[],"user_note":"Atlas"}}}'

    Explicit skip:
    kodex ask answer 3483:7 --json '{"answers":{"q":{"answers":[],"skipped":true}}}'

    The Daemon reads a regular UTF-8 file. A user answering a root question can name an online environment and absolute path (without ENV, exactly one environment must be online; use an absolute path or ~/path):
    kodex ask answer 3483:7 --file dev:/work/answer.json
    A direct parent answering a child can use its working directory on the host environment:
    kodex ask answer 3484:2 --file answer.json

    Programs requiring the version shown must verify the backend, asking Agent, full ask_id, pending state and matching draft, then automatically pass that original receipt or list/get entry's revert_clock as --expected-revert-clock. Never fetch a replacement clock. Stop if the binding is missing or inconsistent. Freeze the JSON or keep the file unchanged until read.

    Success returns the actual resolved_revert_clock. On revert_clock_mismatch the answer was not written. On conflict or an unknown outcome, inspect kodex ask get AGENT:LOCAL. Never retry automatically or drop the condition. Stop if missing, answered or uncertain; if pending, confirm intent again because a revert can restore a previously answered question.
""".trimIndent()

internal val cliGroupHelp: Map<List<String>, String> = mapOf(
    listOf("acp") to "Manage ACP client profiles and discover ACP-capable environments.",
    listOf("acp", "client") to "Manage ACP client profiles.",
    listOf("agent") to "Inspect and control a specific Agent.",
    listOf("agent", "config") to "Read or change an Agent's execution configuration.",
    listOf("ask") to "Create, inspect, or answer structured user-input questions for an Agent.",
    listOf("environment") to "Inspect, connect, rename, or remove execution environments registered on the backend.",
    listOf("event") to "Wait for terminal exits, Agent events, question resolutions or a timeout.",
    listOf("hook") to "Manage notification hooks.",
    listOf("mcp") to "Inspect, configure, authenticate, or reconnect MCP servers.",
    listOf("provider") to "Manage configured LLM and tool Providers (ChatGPT OAuth, Codex API, DeepSeek Responses, and Gemini Interactions).",
    listOf("provider", "models") to "Manage per-provider model catalogs.",
    listOf("schedule") to "Create, list, update, or delete persisted one-shot and recurring cron schedules.",
    listOf("session") to "List and manage independent Sessions.",
    listOf("settings") to "Read or replace backend settings.",
    listOf("shell") to "Inspect, refresh, and configure per-environment shells.",
    listOf("terminal") to "Spawn, inspect, read, write to, or terminate environment shell sessions.",
    listOf("tool") to "Discover available Kodex CLI and MCP tool commands.",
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
    "Whether to continue inference after the operation succeeds (false stops the turn immediately).",
)
private val agent = opt("agent", "ID", "Target Agent ID. May be in another session. Does not change the caller.", "a")
private val agentOrCaller = agent.copy(description = "Target Agent ID, including other sessions. Defaults to the calling Agent.")
private val env = opt("env", "ENV_NAME", "Target environment name.", "e")
private val id = opt("id", "ID", "ACP client profile ID.")
private val server = operand("SERVER")
private val terminalId = listOf(CliOperand("TERMINAL-ID", help = "Terminal address AGENT:LOCAL or cli:LOCAL. Existing opaque references still work; use -- if one begins with '-'."))
private val askId = operand("ASK-ID")
private val providerId = operand("ID")
private val shellName = operand("NAME")
private val legacySession = opt("session", "ID", "Removed; use --agent <root-agent-id> instead.").copy(hidden = true)
private const val cwdSyntax =
    "Use <env_name>:<path> or a path. If both apply, the command rejects it. " +
        "Use :env:C:/repo for /repo on C or :path:C:/repo for the drive path."
private val cwd = opt("cwd", "WORKSPACE", "$cwdSyntax Paths use the inherited/default environment.")
private val provider = opt("provider", "ID", "Select a Responses or Gemini Interactions provider.")
private val acpClient = opt("acp-client", "ID", "Select an ACP client profile ID.")
private val acpConfig = opt("acp-config", "KEY=VALUE", "Override an ACP config option (repeatable).", repeat = true)
private val unsetAcpConfig = opt("unset-acp-config", "KEY", "Remove an ACP config override (repeatable).", repeat = true)
internal const val GeminiCandidateNotice =
    "The Gemini catalog does not verify tool round trips or conversation continuation. Requests may fail, incur charges or return unexpected content."
private val model = opt("model", "MODEL", "Select an exact slug from provider models list ID. Without an explicit or inherited model, Gemini requires Hydrogen to be available. $GeminiCandidateNotice")
private val effort = opt("reasoning-effort", "EFFORT", "Set reasoning effort. Gemini: see provider models list ID for supported levels. Use default for the server default; omission inherits only for the same provider and model.")
private val tier = opt("service-tier", "TIER", "Set the service tier (Responses only).")
private val providerOptions = listOf(provider, model, effort, tier)
private val spawn = listOf(cwd, provider, acpClient, acpConfig, model, effort, tier)
private val scheduleTrigger = listOf(
    opt("delay-seconds", "SECONDS", "One-shot delay in positive seconds."),
    opt("at", "INSTANT", "One-shot ISO-8601 trigger instant."),
    opt("cron", "EXPR", "Requires CRON_TZ=<IANA_ZONE> <5-field>, e.g. 'CRON_TZ=Asia/Shanghai 0 9 * * 1-5' or 'CRON_TZ=UTC 0 1 * * 1-5'."),
)
private val scheduleTarget = agent.copy(description = "Root Agent ID. Defaults to the calling Agent, which must be a root.")
private val scheduleText = listOf(
    opt("description", "TEXT", "Schedule description for the catalog.", "d"),
    message.copy(description = "Message to deliver when the schedule fires."),
    file.copy(description = "Read the message from a Daemon file ([<env>:]<path>) instead of --message."),
)
private val shellEnv = opt("env", "ENV_NAME", "Target environment name (defaults to current Agent environment or sole online environment).", "e")
private val shellUpsert = listOf(
    shellEnv,
    opt("base", "DIRECT_SHELL", "Auto-detected direct shell that executes the script."),
    opt("script", "SCRIPT", "Script to execute with the original command in KODEX_CMD."),
    file.copy(description = "Read the script from a Daemon file ([<env>:]<path>) instead of --script."),
    opt("description", "TEXT", "Optional human-readable description."),
)
private val providerModelOptions = listOf(
    opt("summary-model", "MODEL", "Retired: local Handoff does not call a model.").copy(hidden = true),
    opt("extra-model", "ID", "Extra catalog model ID (repeatable; no '*' wildcards).", repeat = true),
    opt("model-override", "PATTERN:SPEC", "Model override rule (repeatable), e.g. 'gpt-6*:ctx=256k,pct=95,auto_compact=200k'.", repeat = true),
    opt("model-override-json", "JSON", "JSON array of ProviderModelOverrideRule objects."),
    opt("custom-model", "SPEC", "Retired: use --extra-model and --model-override instead.", repeat = true).copy(hidden = true),
)
private val fullProviderModelOptions = providerModelOptions + listOf(
    opt("compaction", "MODE", "Compaction strategy: local_summary (local Handoff), remote_v2, or disabled (when supported)."),
    opt("image-model", "MODEL", "Optional image generation model slug."),
)
private val providerKeyFile = file.copy(description = "Read the API key secret from a Daemon file ([<env>:]<path>).")
private val providerSecretOptions = listOf(
    opt("api-key", "KEY", "API key secret. Prefer --file to avoid exposing it in process argv."),
    providerKeyFile,
)
private val mcpOAuthConfig = listOf(
    opt("client-id", "ID", "Optional pre-registered OAuth client ID (defaults to dynamic registration)."),
    opt("client-secret", "SECRET", "Optional pre-registered OAuth client secret (requires --client-id)."),
    opt("redirect-uri", "URI", "Optional OAuth redirect URI (defaults to '<backend-url>/oauth/mcp/callback' when available)."),
    opt("authorization-endpoint", "URL", "Optional explicit OAuth authorization endpoint URL."),
    opt("token-endpoint", "URL", "Optional explicit OAuth token endpoint URL."),
    opt("resource", "URI", "Optional explicit OAuth target resource URI."),
    opt("scope", "SCOPE", "Optional OAuth scope (repeatable or comma-separated).", repeat = true),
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
    },
    CliLeaf(AcpClientProbe, "Discover and cache an ACP client profile's config options.", listOf(
        id, opt("cwd", "DIR", "Working directory on the target environment."),
    )) { required("--id") },
    CliLeaf(AcpClientUsage, "Read an ACP client's account quota as JSON.", listOf(
        flag("cached", "Read cached usage without starting a refresh."),
        opt("max-age", "SECONDS", "Refresh only if the cached usage is at least this old."),
    ), operand("ID")) { exclusive("--cached", "--max-age") },
    CliLeaf(AcpClientDelete, "Delete an ACP client profile.", listOf(id)) { required("--id") },
    CliLeaf(AgentSpawn, "Create a child with a name and task, or an independent Session when called outside an Agent.", listOf(
        flag("root", "Create an independent root Session instead of a direct child of the calling Agent."),
        opt("name", "NAME", "Required for a child; optional for a root Session."), message, file,
    ) + spawn) {
        validateSpawnOptions()
        exclusive("--message", "--file")
    },
    CliLeaf(AgentList, "List Agents by latest activity. Defaults to unarchived roots.", listOf(
        opt("parent", "ID", "Select only direct children of this Agent."),
        opt("types", "TYPE[,TYPE...]", "Repeatable: ${AgentSessionType.entries.joinToString { it.wireName }}.", repeat = true),
        opt("offset", "N", "Skip N results (default 0)."),
        opt("limit", "N", "Return 1..200 results (default 20)."),
    )) {
        intRange("--parent", 0..Int.MAX_VALUE)
        intRange("--offset", 0..Int.MAX_VALUE)
        intRange("--limit", 1..200)
        typeFilter()?.forEach { type ->
            requireSyntax(AgentSessionType.entries.any { it.wireName == type }) { "Invalid session type '$type'." }
        }
    },
    CliLeaf(AgentRead, "Read whole commit groups in ascending order (default: --last 20).", listOf(
        agent,
        opt("types", "TYPE[,TYPE...]", "Repeatable commit types: ${CommitType.entries.joinToString { it.wireName }}.", repeat = true),
        opt("from", "INDEX", "Inclusive first index (default 1)."),
        opt("to", "INDEX", "Inclusive last index (default current head)."),
        opt("first", "N", "Select the earliest 1..200 matching groups."),
        opt("last", "N", "Select the latest 1..200 matching groups."),
        opt("expected-epoch", "EPOCH", "Require the revert_clock from agent status."),
    )) {
        required("--agent")
        exclusive("--first", "--last")
        intRange("--first", 1..200)
        intRange("--last", 1..200)
        val from = option("--from")?.let { it.toLongOrNull() ?: 0L } ?: 1L
        requireSyntax(from > 0L) { "--from must be a positive commit index." }
        option("--to")?.let { end ->
            requireSyntax(end.toLongOrNull()?.let { it >= from } == true) { "--to must be an index at or after --from." }
        }
        option("--expected-epoch")?.let { raw ->
            requireSyntax(raw.toLongOrNull()?.let { it >= 0 } == true) { "--expected-epoch must be a non-negative integer." }
        }
        typeFilter()?.forEach { type ->
            requireSyntax(CommitType.entries.any { it.wireName == type }) { "Invalid commit type '$type'." }
        }
    },
    CliLeaf(AgentRename, "Rename a root Agent or subagent.", listOf(agent, opt("name", "TEXT", "New Agent name."))) {
        required("--agent", "--name")
        validateAgentName()
    },
    CliLeaf(AgentStatus, "Read Agent status or look up a manual compaction by command ID. Remaining tokens measure distance to compaction; the percentage uses the current effective window.", listOf(
        agent, opt("compact-command", "ID", "Read only this compaction result. Unknown does not mean failed; do not resubmit."),
    )),
    CliLeaf(AgentConfigGet, "Read the current execution workspace and runner configuration. A null Gemini reasoning_effort uses the server default.", listOf(agentOrCaller)),
    CliLeaf(
        AgentConfigSet,
        "Validate and queue an execution configuration change.",
        listOf(agentOrCaller) +
            spawn.filterNot { it.name == cwd.name || it.name == effort.name } + resumeChoice +
            effort.copy(description = "Gemini: use a listed level or default to clear. With --provider (even the same ID), omission selects the server default. Without --provider, omission keeps the current level even on a model change.") +
            cwd.copy(description = "$cwdSyntax A name fixes the environment now; a path uses the target Agent's workspace when the change runs.") +
            unsetAcpConfig,
        epilog = "Accepted means queued, not applied. Check agent config get. Gemini --provider selects a complete target; without it, only supplied fields change on the latest Gemini configuration. An incompatible retained level is rejected; set a supported level or default. Changes preempt active work at a safepoint and start a new ACP session if the workspace or runner changes. Use --resume true to continue work or reply. An unchanged Gemini configuration with --resume false does not interrupt ongoing work.",
    ) {
        requireSyntax(option("--resume") in listOf("true", "false")) { "Specify --resume true or --resume false." }
        val hasRunner = validateRunnerOptions()
        requireSyntax(flag(cwd.name) || hasRunner) { "Provide at least one execution configuration change." }
    },
    CliLeaf(AgentCommit, "Record a progress note. Example: -m 'Done'", listOf(
        agent.copy(description = "Operators must specify a target. Agents may target only themselves (default)."),
        message.copy(aliases = listOf("-m"), description = "Required progress note (maximum 64 KiB UTF-8)."),
    )) {
        required("--message")
    },
    CliLeaf(AgentSubmit, "Submit one text message; return when the backend accepts it.", listOf(agent, message, file)) {
        required("--agent")
        either("--message", "--file")
    },
    CliLeaf(AgentResume, "Continue without a new message; return on admission.", listOf(agent)) { required("--agent") },
    CliLeaf(AgentStop, "Stop the currently running turn or a parked event wait (excluding pending questions).",
        listOf(agent)) { required("--agent") },
    CliLeaf(AgentThrow, "Fail the calling Agent's active turn with the supplied message.", listOf(message, file)) {
        either("--message", "--file")
    },
    CliLeaf(AgentFork, "Copy the Agent's current effective history into a new independent Session.",
        listOf(agent)) { required("--agent") },
    CliLeaf(AgentCompact, "Enqueue compaction. Check the receipt with agent status --agent ID --compact-command COMMAND_ID.",
        listOf(agent, resumeChoice)) {
        required("--agent")
        requireSyntax(option("--resume") in listOf("true", "false")) { "Specify --resume true or --resume false." }
    },
    CliLeaf(AgentRevert, "Enqueue a history truncation at the observed epoch.", listOf(
        agent, resumeChoice,
        opt("until-exclusive", "INDEX", "First commit index to exclude (must be >= 2)."),
        opt("expected-epoch", "EPOCH", "Use revert_clock from agent status."),
    )) {
        required("--agent", "--until-exclusive", "--expected-epoch")
        requireSyntax(option("--resume") in listOf("true", "false")) { "Specify --resume true or --resume false." }
        requireSyntax(option("--until-exclusive")?.toLongOrNull()?.let { it > 1L } == true) {
            "--until-exclusive must be >= 2 to preserve initialization at commit index 1."
        }
        requireSyntax(option("--expected-epoch")?.toLongOrNull()?.let { it >= 0L } == true) {
            "--expected-epoch must be a non-negative integer."
        }
    },
    CliLeaf(AgentSql, "Execute bounded read-only SQL or describe the public query model.", listOf(
        opt("query", "SQL", "Execute one inline UTF-8 SQL statement (maximum 64 KiB)."),
        file.copy(description = "Read one UTF-8 SQL statement from a Daemon file ([<env>:]<path>, maximum 64 KiB)."),
        flag("schema", "Print public relations, functions, and query examples without running a query."),
    )) { either("--query", "--file", "--schema") },
    CliLeaf(AskCreate, "Ask the user (root) or the direct parent (subagent). Return a receipt with resolved_event_id " +
        "and revert_clock unless --wait is set.", listOf(
        agent.copy(description = "Asking Agent ID. Defaults to the calling Agent; users may only select a root Agent."),
        json, file, flag("wait", "Wait synchronously and return the answer to this call instead " +
            "of notifying the Agent. Disconnecting triggers an attempt to withdraw the unanswered question. " +
            "For durable waits, create without --wait and use event await."),
    ), epilog = askCreateHelp) { either("--json", "--file") },
    CliLeaf(AskList, "List questions with each entry's full ask_id, revert_clock and resolved_event_id (when available).", listOf(
        agent.copy(description = "List pending questions for this root (user) or direct child (parent). " +
            "An Agent can list its own question history by naming itself. Defaults to pending questions from direct children. Required for users."),
    )),
    CliLeaf(AskGet, "Inspect AGENT:LOCAL with current revert_clock and resolved_event_id when available.", operands = askId,
        epilog = "Pending questions target the current revert_clock. Answered questions use answer.resolved_revert_clock, " +
            "which can differ after a revert. If absent on an answered question, resolved_event_id is null.") {
        validateAskId(positionals.single())
    },
    CliLeaf(
        AskAnswer,
        "Answer a pending root question as a user or a child's question as its direct parent.",
        listOf(
            opt("expected-revert-clock", "CLOCK", "Optional program check: require the original question entry's revert_clock."),
            json,
            file,
        ),
        askId,
        epilog = askAnswerHelp,
    ) {
        validateAskId(positionals.single())
        option("--expected-revert-clock")?.let { raw ->
            requireSyntax(raw.toLongOrNull()?.let { it >= 0L } == true) {
                "--expected-revert-clock must be a non-negative 64-bit signed integer."
            }
        }
        either("--json", "--file")
    },
    CliLeaf(AskWait, "Observe AGENT:LOCAL and return only the answer, or report ASK_UNAVAILABLE if missing or withdrawn.", operands = askId,
        epilog = "This observer does not take ownership or redirect notifications. " +
        "Disconnecting it never cancels the question. For a new synchronous question use kodex ask create --wait.") {
        validateAskId(positionals.single())
    },
    CliLeaf(EnvironmentList, "List registered execution environments and their status as JSON."),
    CliLeaf(EnvironmentConnect, "Generate a one-time onboarding command to install kodex and connect a new remote environment.", listOf(
        opt("name", "NAME", "Optional initial display name for the newly connected environment."),
        flag("foreground", "Run the remote daemon in the foreground instead of installing a background service."),
    )),
    CliLeaf(EnvironmentRename, "Rename an active execution environment identified by its current env_name.",
        operands = listOf(CliOperand("NAME"), CliOperand("NEW-NAME"))),
    CliLeaf(EnvironmentRemove, "Revoke and remove an execution environment identified by its env_name.", operands = operand("NAME")),
    CliLeaf(EventAwait, "Wait for any one event (ANY) or a timeout.", listOf(
        opt("event", "ID", "Event ID from command output. Repeat for distinct targets.", repeat = true),
        opt("timeout", "SEC", "Positive whole seconds. Required for managed ACP; optional for external scripts."),
        opt("message", "TEXT", "Optional single-line wait description."),
    ), epilog = eventAwaitHelp) {
        option("--timeout")?.let { raw ->
            requireSyntax(timeoutSeconds.matches(raw) && raw.toLongOrNull()?.seconds?.isFinite() == true) {
                "--timeout must be a positive, finite integer number of seconds."
            }
        }
        option("--message")?.let { text ->
            requireSyntax(text.isNotBlank() && '\n' !in text && '\r' !in text && '\u0000' !in text) {
                "--message must be a non-blank single line without NUL."
            }
        }
    },
    CliLeaf(HookList, "List configured notification hooks and their target environments as JSON.", listOf(
        opt("scope", "all|backend|frontend", "Which hook section to list (default: all)."),
    )),
    CliLeaf(HookAdd, "Add a notification hook bound to a registered client-agent environment by env_name.", listOf(
        opt("name", "NAME", "Unique hook name within the selected scope."),
        opt("env", "ENV_NAME", "Target client-agent environment name."),
        opt("command", "COMMAND", "Shell command executed on the target client-agent."),
        opt("type", "TYPE", "Notification event type (repeatable).", repeat = true),
        opt("scope", "backend|frontend", "Settings section to update (default: backend)."),
    )) {
        required("--name", "--env", "--command")
    },
    CliLeaf(HookRemove, "Remove a configured notification hook by name.", listOf(
        opt("name", "NAME", "Name of the hook to remove."),
        opt("scope", "backend|frontend", "Settings section to update (default: backend)."),
    )) { required("--name") },
    CliLeaf(Image, "Generate or edit a PNG or animated GIF image via the backend; no Agent required.", listOf(
        opt("prompt", "PROMPT", "Image generation or edit prompt.", "p"),
        opt("image", "PATH", "Daemon file path for a reference image (repeatable, at most $MaxImageReferenceImages; optional ENV:PATH override).", "i", repeat = true),
        env, agent,
        flag("gif", "Request looping animated GIF output ($MinImageGifFrameCount-$MaxImageGifFrameCount frames; defaults to 9 frames, 200 ms/frame)."),
        opt("frame-count", "N", "Animated GIF frame count ($MinImageGifFrameCount-$MaxImageGifFrameCount; requires --gif)."),
        opt("frame-duration-ms", "MS", "Animated GIF duration per frame in milliseconds ($MinImageGifFrameDurationMs-$MaxImageGifFrameDurationMs; requires --gif)."),
    )) {
        required("--prompt")
        nonBlank("--prompt")
        val imageCount = values("--image").size
        requireSyntax(imageCount <= MaxImageReferenceImages) {
            "At most $MaxImageReferenceImages reference images are supported (got $imageCount)."
        }
        requireSyntax(flag("--gif") || !(flag("--frame-count") || flag("--frame-duration-ms"))) {
            "--frame-count and --frame-duration-ms require --gif."
        }
        intRange("--frame-count", MinImageGifFrameCount..MaxImageGifFrameCount)
        intRange("--frame-duration-ms", MinImageGifFrameDurationMs..MaxImageGifFrameDurationMs)
    },
    CliLeaf(McpList, "List all configured MCP servers and their connection/auth states."),
    CliLeaf(McpStatus, "Show sanitized status and published tools for one configured MCP server.", operands = server),
    CliLeaf(McpAdd, "Add a Streamable HTTP or Stdio MCP server to backend settings, with optional OAuth for HTTP.", listOf(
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
    },
    CliLeaf(McpRemove, "Remove a configured MCP server and any embedded credentials from backend settings.", operands = server),
    CliLeaf(McpReconnect, "Reconnect an enabled MCP server and refresh its published tool catalog.", operands = server),
    CliLeaf(McpEnable, "Enable a configured MCP server in backend settings.", operands = server),
    CliLeaf(McpDisable, "Disable a configured MCP server in backend settings while retaining its credentials.", operands = server),
    CliLeaf(McpLogout, "Clear stored OAuth credentials from a configured MCP server and close its connection.", operands = server),
    CliLeaf(McpLogin, "Authenticate a configured Streamable HTTP MCP server using OAuth.", operands = server),
    CliLeaf(ProviderList, "List all configured Providers and current Tool Routing bindings."),
    CliLeaf(ProviderAddCodexApi, "Create a new Codex API / relay Provider using an API key and base URL.", listOf(
        opt("label", "LABEL", "Unique Provider label."),
        opt("base-url", "URL", "Base URL of the Codex API / relay endpoint."),
        opt("capability", "CAP", "Repeatable capability (llm, image). Defaults to llm.", repeat = true),
    ) + providerSecretOptions + fullProviderModelOptions,
    ) {
        required("--label", "--base-url")
        either("--api-key", "--file")
    },
    CliLeaf(ProviderAddDeepSeekResponses, "Create a DeepSeek Responses Provider using an API key from a Daemon file.", listOf(
        opt("label", "LABEL", "Unique Provider label."),
        opt("base-url", "URL", "Optional base URL for a DeepSeek Responses gateway. Defaults to the official endpoint."),
        opt("capability", "CAP", "Repeatable capability (llm, web_search). Defaults to llm.", repeat = true),
        opt("compaction", "MODE", "Compaction strategy: local_summary (local Handoff, default) or disabled."),
        providerKeyFile,
    ) + providerModelOptions) {
        required("--label", "--file")
        nonBlank("--base-url")
    },
    CliLeaf(ProviderAddGeminiInteractions, "Create a Gemini Interactions Provider using a Google API key from a Daemon file. Only the fixed Google endpoint is supported, not Vertex AI or proxies.", listOf(
        opt("label", "LABEL", "Unique Provider label."),
        opt("store", "true|false", "Whether Google stores Gemini interactions (default true)."),
        providerKeyFile,
    ), epilog = GeminiStorageDisclosure) {
        required("--label", "--file")
    },
    CliLeaf(ProviderUpdate, "Update Provider settings, capabilities, credentials, or model overrides.", listOf(
        opt("label", "LABEL", "New unique label."),
        opt("base-url", "URL", "New base URL for API key providers."),
        opt("capability", "CAP", "Replace enabled capabilities (repeatable: llm, web_search, image).", repeat = true),
        flag("clear-image-model", "Clear custom image model override."),
        flag("clear-extra-models", "Clear all extra catalog model IDs."),
        flag("clear-model-overrides", "Clear all model override rules."),
        opt("expected-generation", "GEN", "Expected provider generation for CAS (defaults to current generation)."),
        opt("store", "true|false", "Gemini Interactions only. Omit to keep the current setting. $GeminiStorageDisclosure"),
        flag("clear-custom-models", "Retired: use --clear-extra-models and/or --clear-model-overrides instead.").copy(hidden = true),
    ) + providerSecretOptions + fullProviderModelOptions, providerId,
    ) {
        exclusive("--api-key", "--file")
        exclusive("--image-model", "--clear-image-model")
        exclusive("--extra-model", "--clear-extra-models")
        exclusive("--model-override", "--model-override-json", "--clear-model-overrides")
    },
    CliLeaf(ProviderDelete, "Delete a stored Provider and reconcile settings references.", operands = providerId),
    CliLeaf(ProviderTest, "Test model list connectivity. Gemini triggers or joins a full refresh subject to cooldown. Success exits 0 and counts distinct candidates, possibly zero. Failure exits 1; zero then does not mean an empty catalog. Check catalogOutcome. This does not verify inference access.", operands = providerId),
    CliLeaf(ProviderRouting, "Inspect or update global Tool Routing bindings (Web Search and Image Generation providers).", listOf(
        opt("web-search", "ID|none", "Set Web Search provider ID, or 'none' to disable."),
        opt("image", "ID|none", "Set Image Generation provider ID, or 'none' to disable."),
    )),
    CliLeaf(ProviderModelsList, "Read one cached snapshot without refreshing: masked provider, overrides, base models and status. Gemini lists candidates, not recommendations. Choose by exact slug. If no reasoning levels are listed, only the server default is available. $GeminiCandidateNotice", operands = providerId),
    CliLeaf(ProviderModelsRefresh, "Refresh the cached model catalog. Check outcome even on exit 0. Gemini counts distinct candidates, not verified models. A successful empty list replaces the cache. On failure or cooldown the count reflects the cache, not new discoveries.", operands = providerId),
    CliLeaf(ProviderLogin, "Add a new ChatGPT OAuth Provider or re-login an existing one via Device Code Flow.", listOf(
        opt("label", "LABEL", "Optional unique label for a newly created ChatGPT OAuth Provider."),
        opt("relogin", "ID", "Re-authenticate an existing ChatGPT OAuth Provider ID instead of creating a new entry."),
    )) { exclusive("--label", "--relogin") },
    CliLeaf(ScheduleCreate, "Create a persisted scheduled task with --description, --message or --file, and one trigger (--cron, --at or --delay-seconds).",
        listOf(scheduleTarget) + scheduleText + scheduleTrigger,
        epilog = "Use only when the user wants a persisted scheduled task or timed reminder. " +
            "Do not use schedules for in-turn waiting, retry backoff, or delayed follow-up checks; " +
            "use the built-in await_event tool or kodex event await --timeout instead.") {
        required("--description")
        either("--message", "--file")
        either("--delay-seconds", "--at", "--cron")
        validateScheduleFields()
    },
    CliLeaf(ScheduleList, "List persisted schedules: enabled first by (trigger_at, schedule_id) ascending, then paused by schedule_id ascending.", listOf(
        scheduleTarget, flag("all", "List schedules across all root Agents instead of selecting one with --agent."),
    )) { exclusive("--agent", "--all") },
    CliLeaf(ScheduleUpdate, "Change a schedule's description, message, enabled state or trigger by ID.",
        scheduleText + opt("enabled", "true|false", "Resume (true) or pause (false) the schedule.") + scheduleTrigger,
        operand("SCHEDULE-ID")) {
        exclusive("--message", "--file")
        exclusive("--delay-seconds", "--at", "--cron")
        validateScheduleFields()
        boolOption("--enabled")
        requireSyntax(scheduleText.any { flag(it.name) } || flag("--enabled") || scheduleTrigger.any { flag(it.name) }) {
            "Specify --description, --message, --file, --enabled or a trigger."
        }
    },
    CliLeaf(ScheduleDelete, "Delete an enabled or paused schedule by ID.", operands = operand("SCHEDULE-ID")),
    CliLeaf(Search, buildString {
        append("Search the web or inspect pages; no Agent required. ")
        append("SearchCommands (--json or --file) accepts only ")
        val descriptor = SearchCommands.serializer().descriptor
        descriptor.elementNames.forEachIndexed { index, name ->
            if (index > 0) append(if (index == descriptor.elementsCount - 1) ", and " else ", ")
            append(name)
        }
        append('.')
    }, listOf(
        agent,
        opt("query", "QUERY", "Web search query (repeatable).", "q", repeat = true),
        opt("domain", "DOMAIN", "Domain filter for -q/--query (repeatable).", repeat = true),
        opt("recency", "DAYS", "Recency filter in days for -q/--query."),
        json, file,
    )) {
        either("--query", "--json", "--file")
        requireSyntax(flag("--query") || !(flag("--domain") || flag("--recency"))) { "--domain and --recency require --query." }
    },
    CliLeaf(SessionList, "List the backend's Session catalog.", listOf(flag("include-archived", "Include archived Sessions."))),
    CliLeaf(SessionSpawn, "Create an independent Session, optionally submitting its first message.",
        spawn + listOf(opt("name", "NAME", "Optional Session title."), message, file)) {
        validateSpawnOptions()
        exclusive("--message", "--file")
    },
    CliLeaf(SessionRename, "Update only the Session's title.", listOf(agent, legacySession, opt("name", "TEXT", "New Session title."))) {
        rejectLegacySession()
        required("--agent", "--name")
        validateAgentName()
    },
    CliLeaf(SessionArchive, "Archive the specified root Session without stopping any running turn.",
        listOf(agent, legacySession)) {
        rejectLegacySession()
        required("--agent")
    },
    CliLeaf(SessionUnarchive, "Restore an archived root Session to active visibility.",
        listOf(agent, legacySession)) {
        rejectLegacySession()
        required("--agent")
    },
    CliLeaf(SessionDelete, "Close and permanently delete the specified Session.", listOf(agent, legacySession)) {
        rejectLegacySession()
        required("--agent")
    },
    CliLeaf(SettingsGet, "Print the backend settings JSON."),
    CliLeaf(SettingsSet, "Replace the full backend settings snapshot if it has not changed since read.", listOf(
        opt("json", "JSON", "Complete BackendSettings JSON, not a partial update."),
        file.copy(description = "Read complete BackendSettings JSON from a Daemon file ([<env>:]<path>)."),
    )) { either("--json", "--file") },
    CliLeaf(ShellList, "List auto-detected and registered shells for an execution environment.", listOf(shellEnv)),
    CliLeaf(ShellRefresh, "Re-probe built-in shells on a live execution environment and update its catalog.", listOf(shellEnv)),
    CliLeaf(ShellAdd, "Register a derived shell with --base and either --script or --file.", shellUpsert, shellName) {
        required("--base")
        either("--script", "--file")
        nonBlank("--base")
        nonBlank("--script")
    },
    CliLeaf(ShellUpdate, "Update a derived shell, preserving omitted fields.", shellUpsert, shellName) {
        exclusive("--script", "--file")
        requireSyntax(flag("--base") || flag("--script") || flag("--file") || flag("--description")) {
            "Specify --base, --script, --file or --description."
        }
        nonBlank("--base")
        nonBlank("--script")
    },
    CliLeaf(ShellRemove, "Remove a derived shell from an execution environment.", listOf(shellEnv), shellName),
    CliLeaf(TerminalSpawn, "Execute a shell command on an environment and track its terminal.", listOf(
        env, opt("cwd", "DIR", "Working directory on the target environment (defaults to '~')."),
        opt("timeout", "SECONDS", "Seconds to wait for initial output (default 10; 0 returns immediately)."),
        opt("max-output-tokens", "TOKENS", "Optional output token cap for initial response."),
        opt("shell", "SHELL", "Shell name from the target environment's shell catalog (see 'kodex shell list')."),
        file.copy(description = "Read the shell command from a Daemon file ([<env>:]<path>)."),
        flag("no-tty", "Disable PTY allocation and run with piped stdio."),
        flag("no-login", "Disable login shell initialization."),
        flag("no-notify", "Do not notify the owning agent when the terminal exits."),
        opt("ttl", "SECONDS", "Optional maximum runtime lease before automatic termination."),
    ), operand("COMMAND", optional = true)) {
        requireSyntax(positionals.isNotEmpty() != flag("--file")) { "Specify either COMMAND or --file." }
        option("--timeout")?.let { raw -> requireSyntax(raw.toLongOrNull()?.let { it >= 0 } == true) { "--timeout must be non-negative." } }
        option("--ttl")?.let { raw -> requireSyntax(raw.toLongOrNull()?.let { it > 0 } == true) { "--ttl must be positive." } }
        option("--max-output-tokens")?.let { raw -> requireSyntax(raw.toUIntOrNull() != null) { "--max-output-tokens must be non-negative." } }
    },
    CliLeaf(TerminalList, "List active and recently retained environment terminals.", listOf(env)),
    CliLeaf(TerminalDetails, "Inspect metadata and lifecycle state for one environment terminal.", operands = terminalId),
    CliLeaf(TerminalRead, "Non-destructively read or follow buffered output from an environment terminal.", listOf(
        opt("offset", "BYTES", "Zero-based byte offset."),
        opt("limit", "BYTES", "Maximum bytes to return."),
        flag("follow", "Stream incremental UTF-8 chunks via SSE until the terminal exits or disconnects.", "f"),
    ), terminalId) { exclusive("--limit", "--follow") },
    CliLeaf(TerminalWrite, "Write UTF-8 text or file contents to a running environment terminal.", listOf(
        file.copy(description = "Read UTF-8 text to write from a Daemon file ([<env>:]<path>)."),
        flag("eof", "Close process stdin after writing."),
    ), terminalId + CliOperand("CHARS", optional = true)) {
        val chars = positionals.size == 2
        requireSyntax(!(chars && flag("--file"))) { "Cannot combine positional CHARS with --file." }
        requireSyntax(chars || flag("--file") || flag("--eof")) { "Provide CHARS, --file, or --eof." }
    },
    CliLeaf(TerminalKill, "Request termination of a background environment terminal.", operands = terminalId),
    CliLeaf(ToolList, "Print '<command>\\t<summary>' lines for built-in CLI tools and MCP servers."),
)

internal inline fun requireSyntax(condition: Boolean, message: () -> String) {
    if (!condition) throw UsageError(message())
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

private fun CliArguments.boolOption(name: String) {
    option(name)?.let { requireSyntax(it.toBooleanStrictOrNull() != null) { "$name must be true or false." } }
}

private fun CliArguments.validateScheduleFields() {
    nonBlank("--description")
    nonBlank("--message")
    option("--cron")?.let { raw ->
        try {
            parseZonedCron(raw)
        } catch (invalid: IllegalArgumentException) {
            throw UsageError("Invalid --cron: ${invalid.message}")
        }
    }
}

private fun CliArguments.intRange(option: String, range: IntRange) {
    this.option(option)?.let { raw ->
        requireSyntax(raw.trim().toIntOrNull()?.let { it in range } == true) {
            "$option must be an integer between ${range.first} and ${range.last}."
        }
    }
}

private fun CliArguments.rejectLegacySession() {
    requireSyntax(!flag("--session")) {
        "Option --session has been removed; Session ID is now unified with root Agent ID. Use --agent <root-agent-id> instead."
    }
}

private fun CliArguments.validateAgentName() {
    option("--name")?.let { text ->
        requireSyntax(normalizeSingleLineAgentName(text) != null) {
            "Name must be non-blank single-line text."
        }
    }
}

private fun CliArguments.validateRunnerOptions(): Boolean {
    val hasProvider = providerOptions.any { flag(it.name) }
    val hasAcp = flag(acpClient.name) || flag(acpConfig.name) || flag(unsetAcpConfig.name)
    requireSyntax(!(hasProvider && hasAcp)) { "Provider and model options cannot be used with ACP options." }
    return hasProvider || hasAcp
}

private fun CliArguments.validateSpawnOptions() {
    validateAgentName()
    validateRunnerOptions()
    nonBlank(cwd.name)
    providerOptions.forEach { nonBlank(it.name) }
    nonBlank(acpClient.name)
    values(acpConfig.name).forEach { value ->
        requireSyntax(value.contains('=') && value.substringBefore('=').isNotBlank()) { "--acp-config requires KEY=VALUE." }
    }
}

private fun validateAskId(raw: String) {
    requireSyntax(CliAskAddress.parse(raw) != null) { "ASK-ID must have the form AGENT:LOCAL." }
}
