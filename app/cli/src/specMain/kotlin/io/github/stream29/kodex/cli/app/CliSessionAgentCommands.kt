package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ParameterHolder
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.check
import com.github.ajalt.clikt.parameters.arguments.convert
import com.github.ajalt.clikt.parameters.arguments.validate
import com.github.ajalt.clikt.parameters.groups.MutuallyExclusiveOptions
import com.github.ajalt.clikt.parameters.groups.mutuallyExclusiveOptions
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.groups.required
import com.github.ajalt.clikt.parameters.groups.single
import com.github.ajalt.clikt.parameters.options.check
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.options.switch
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.env.workspace.parseQualifiedCwd
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortSerializer
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

public class EnvironmentCommand : KodexGroupCommand(
    "environment", "Inspect, connect, rename, or remove execution environments registered on the backend.",
    EnvironmentListCommand(),
    EnvironmentConnectCommand(),
    EnvironmentRenameCommand(),
    EnvironmentRemoveCommand(),
    isToolGroup = true,
)

public class EnvironmentListCommand : KodexToolLeafCommand(
    "list", "List registered execution environments and their status as JSON.",
)

public class EnvironmentConnectCommand : KodexToolLeafCommand(
    "connect",
    "Generate a one-time onboarding command to install kodex and connect a new remote environment.",
) {
    public val displayName: String? by option(
        "--name",
        metavar = "NAME",
        help = "Optional initial display name for the newly connected environment.",
    ).convert {
        try {
            requireNotNull(normalizeOptionalEnvironmentDisplayName(it))
        } catch (invalid: IllegalArgumentException) {
            fail(invalid.message ?: "Invalid environment name.")
        }
    }

    public val foreground: Boolean by option(
        "--foreground",
        help = "Run the remote daemon in the foreground instead of installing a background service.",
    ).flag(default = false)
}

public class EnvironmentRenameCommand : KodexToolLeafCommand(
    "rename", "Rename an active execution environment identified by its current env_name.",
) {
    public val currentName: String by argument(
        "name",
        help = "Current execution environment display name.",
    ).validate {
        if (it.isBlank()) fail("Environment name must not be blank.")
    }

    public val newName: String by argument(
        "new_name",
        help = "New execution environment display name.",
    ).convert {
        try {
            requireNotNull(normalizeOptionalEnvironmentDisplayName(it))
        } catch (invalid: IllegalArgumentException) {
            fail(invalid.message ?: "Invalid environment name.")
        }
    }
}

public class EnvironmentRemoveCommand : KodexToolLeafCommand(
    "remove", "Revoke and remove an execution environment identified by its env_name.",
) {
    public val targetName: String by argument(
        "name",
        help = "Execution environment display name to remove.",
    ).validate {
        if (it.isBlank()) fail("Environment name must not be blank.")
    }
}

@Serializable
public data class CliEnvironmentConnectOutput(
    @SerialName("unix_command") public val unixCommand: String,
    @SerialName("windows_command") public val windowsCommand: String,
    @SerialName("expires_at") public val expiresAt: String,
    @SerialName("display_name") public val displayName: String? = null,
    public val foreground: Boolean = false,
) {
    override fun toString(): String =
        "CliEnvironmentConnectOutput(unixCommand=<redacted>, windowsCommand=<redacted>, expiresAt=$expiresAt, displayName=$displayName, foreground=$foreground)"
}

@Serializable
public data class CliEnvironmentRenameOutput(
    @SerialName("env_name") public val envName: String,
    public val status: String,
)

@Serializable
public data class CliEnvironmentRemoveOutput(
    @SerialName("env_name") public val envName: String,
    public val removed: Boolean,
)

public class SessionCommand : KodexGroupCommand(
    "session", "List and manage independent Sessions.",
    SessionListCommand(), SessionSpawnCommand(),
    SessionRenameCommand(), SessionArchiveCommand(), SessionUnarchiveCommand(), SessionDeleteCommand(),
    isToolGroup = true,
)

public class AgentCommand : KodexGroupCommand(
    "agent", "Inspect and control a specific Agent.",
    AgentSpawnCommand(),
    AgentStatusCommand(), AgentSubmitCommand(), AgentResumeCommand(), AgentStopCommand(), AgentCompleteCommand(),
    AgentForkCommand(), AgentCompactCommand(), AgentClearPendingCommand(),
    AgentHistoryCommand(), AgentSqlCommand(),
    isToolGroup = true,
)

/** Session/Agent operations report a single JSON receipt after parsing succeeds. */
public sealed class SessionAgentOperation(name: String, summary: String) : KodexToolLeafCommand(name, summary)

public class SessionListCommand : SessionAgentOperation("list", "List the backend's Session catalog.") {
    public val includeArchived: Boolean by option("--include-archived", help = "Include archived Sessions.").flag()
}

public sealed class ExplicitAgentOperation(name: String, summary: String) : SessionAgentOperation(name, summary) {
    public val agentId: AgentId by option("--agent", "-a", metavar = "ID", help = "Required target Agent ID.")
        .int().convert { if (it < 0) fail("Agent ID must be non-negative.") else AgentId(it) }.required()
}

public class AgentStatusCommand : ExplicitAgentOperation(
    "status", "Read UTC time, Agent state, and remaining context-window budget.",
)

public sealed class SpawnOperation(summary: String) : SessionAgentOperation("spawn", summary) {
    public val cwd: String? by option(
        "--cwd",
        metavar = "ENV:DIR",
        help = "Initial workspace <env_name>:<path>, or a path on the inherited/default environment. " +
            "Examples: thinkpad:/repo or 'win11:C:\\repo'. Use an absolute path or ~ across environments. Omit to inherit the workspace.",
    ).convert {
        if (it.isBlank()) fail("Working directory must not be blank.")
        if ('\u0000' in it) fail("Working directory must not contain NUL bytes.")
        if (!canBeUnqualifiedCwd(it) && parseQualifiedCwd(it) == null) {
            fail("Expected <env_name>:<path> or a nonblank path.")
        }
        it
    }
    public val providerId: String? by option("--provider", metavar = "ID", help = "Select a specific LLM provider ID for a built-in Responses session.")
        .convert { it.trim().also { v -> require(v.isNotEmpty()) { "Provider ID must not be blank." } } }
    public val acpClientConfigId: String? by option("--acp-client", metavar = "ID", help = "Select an ACP client profile ID.")
        .convert { it.trim().also { v -> require(v.isNotEmpty()) { "ACP client profile ID must not be blank." } } }
    public val acpConfigOverrides: List<Pair<String, String>> by option(
        "--acp-config",
        metavar = "KEY=VALUE",
        help = "Override an ACP config option (repeatable). Uses the inherited ACP profile unless --acp-client is set.",
    ).convert {
        val sep = it.indexOf('=')
        if (sep < 1 || it.substring(0, sep).isBlank()) fail("Expected KEY=VALUE with a nonblank key.")
        it.substring(0, sep) to it.substring(sep + 1)
    }.multiple()
    public val model: OpenAiModelId? by option("--model", metavar = "MODEL", help = "Override the initial model.")
        .convert { require(it.isNotBlank()) { "Model must not be blank." }; OpenAiModelId(it) }
    public val reasoningEffort: ReasoningEffort? by option("--reasoning-effort", metavar = "EFFORT", help = "Override the initial reasoning effort.")
        .convert {
            require(it.isNotBlank()) { "Reasoning effort must not be blank." }
            CliToolJson.decodeFromJsonElement(ReasoningEffortSerializer, JsonPrimitive(it))
        }
    public val serviceTier: ServiceTier? by option("--service-tier", metavar = "TIER", help = "Override the initial service tier.")
        .convert { ServiceTier.entries.firstOrNull { tier -> tier.requestValue == it } ?: error("Invalid service tier.") }
    public val requestUserInputMode: RequestUserInputMode? by option(
        "--request-user-input-mode", metavar = "MODE",
        help = "Override the initial question mode: ask_user or no_question. Omit to inherit the caller's mode or use the backend default.",
    ).convert { CliToolJson.decodeFromJsonElement(RequestUserInputMode.serializer(), JsonPrimitive(it)) }
    internal val hasResponsesOptions: Boolean
        get() = providerId != null || model != null || reasoningEffort != null || serviceTier != null
    internal val hasAcpOptions: Boolean
        get() = acpClientConfigId != null || acpConfigOverrides.isNotEmpty()

    override fun validate() {
        if (hasResponsesOptions && hasAcpOptions) {
            throw UsageError("Responses options (--provider, --model, --reasoning-effort, --service-tier) " +
                "cannot be used with ACP options (--acp-client, --acp-config).")
        }
    }
}

public class AgentSpawnCommand : SpawnOperation("Delegate one task as a new child of the calling Agent.") {
    public val name: String by option("--name", metavar = "NAME", help = "Child name shown in the parent's history.").required()
    public val message: CliPayloadInput<String> by textOperationInput("--message", "Self-contained task text.").required()

    override fun validate() {
        super.validate()
        if (name.isBlank() || name.any { it.isISOControl() }) {
            throw UsageError("Name must not be blank single-line text.", paramName = "--name")
        }
        if ((message as? CliPayloadInput.Inline)?.value?.isBlank() == true) {
            throw UsageError("Task text must not be blank.", paramName = "--message")
        }
    }
}

public class SessionSpawnCommand : SpawnOperation("Create an independent Session, optionally submitting its first message.") {
    override fun help(context: Context): String =
        super.help(context) + "\n\nDelegate subtasks with `kodex agent spawn`. " +
            "Do not use `kodex session spawn` as a fallback for subagent delegation. " +
            "Create an independent Session only when the user explicitly requests one.\n\n" +
            "For a temporary independent Session, keep the returned `root_agent_id`. " +
            "After accepting the result, archive the Session with `kodex session archive --agent <root_agent_id>`."

    public val message: CliPayloadInput<String>? by textOperationInput("--message", "Initial message text.")
}

internal fun canBeUnqualifiedCwd(raw: String): Boolean {
    val colon = raw.indexOf(':')
    if (colon < 0 || raw.take(colon).any { it == '/' || it == '\\' }) return true
    // A drive-qualified path is also valid when no environment matches the prefix.
    val firstPathChar = raw.getOrNull(2)
    return colon == 1 && raw[0].isLetter() && (firstPathChar == '/' || firstPathChar == '\\')
}

public class AgentSubmitCommand : ExplicitAgentOperation("submit", "Submit one text message; return when the backend accepts it.") {
    public val message: CliPayloadInput<String> by textOperationInput("--message", "Message text.").required()
}

public class AgentHistoryCommand : SessionAgentOperation("history", "Read a bounded page of the persisted Agent timeline.") {
    public val agentId: AgentId? by option("--agent", "-a", metavar = "ID", help = "Target Agent; defaults to KODEX_AGENT_ID.")
        .int().convert { if (it < 0) fail("Agent ID must be non-negative.") else AgentId(it) }
    public val limit: Int? by option("--limit", help = "Maximum commit indices per page (1–100; default 24).")
        .int().check("Use a limit from 1 to 100.") { it in 1..100 }
    public val before: Int? by option("--before", help = "Read backward from this exclusive commit index.")
        .int().check("Commit index must be non-negative.") { it >= 0 }
    public val after: Int? by option("--after", help = "Read forward from this exclusive commit index (-1 starts at the beginning).")
        .int().check("Commit index must be at least -1.") { it >= -1 }
    public val cacheNonce: Long? by option("--cache-nonce", help = "Require the cacheNonce returned by an earlier page.").long()

    override fun validate() {
        super.validate()
        if (before != null && after != null) throw UsageError("Use either --before or --after, not both.")
    }
}

public class AgentResumeCommand : ExplicitAgentOperation("resume", "Continue without a new message; return on admission.")

public class AgentStopCommand : ExplicitAgentOperation("stop", "Request cancellation of only the currently running turn.")

public class AgentForkCommand : ExplicitAgentOperation("fork", "Copy the Agent's current effective history into a new independent Session.")

public class AgentCompleteCommand : SessionAgentOperation("complete", "Complete a child or archive a root Session without stopping it.") {
    public val agentId: AgentId? by option("--agent", "-a", metavar = "ID", help = "Target Agent ID; omit to complete the calling Agent.")
        .int().convert { if (it < 0) fail("Agent ID must be non-negative.") else AgentId(it) }
}

public class AgentCompactCommand : ExplicitAgentOperation("compact", "Compact the Agent's context and return its committed index.")

public class AgentClearPendingCommand : ExplicitAgentOperation(
    "clear-pending", "Resolve pending tool calls as interrupted without clearing messages or resuming.",
)

internal const val LegacySessionOptionError: String =
    "Option --session has been removed; Session ID is now unified with root Agent ID. Use --agent <root-agent-id> instead."

public sealed class ExplicitSessionOperation(name: String, summary: String) : SessionAgentOperation(name, summary) {
    @Suppress("unused")
    private val legacySessionId: Unit? by option("--session", hidden = true).convert {
        throw UsageError(LegacySessionOptionError, paramName = "--session")
    }

    public val rootAgentId: AgentId by option("--agent", "-a", metavar = "ID", help = "Required target root Agent ID.")
        .int().convert { if (it < 0) fail("Agent ID must be non-negative.") else AgentId(it) }.required()
}

public class SessionRenameCommand : ExplicitSessionOperation("rename", "Update only the Session's title.") {
    public val name: String by option("--name", metavar = "TEXT", help = "New Session title.")
        .convert { it.trim().also { name -> require(name.isNotEmpty()) { "Session title must not be blank." } } }.required()
}

public class SessionArchiveCommand : ExplicitSessionOperation(
    "archive", "Archive the Session while preserving its history. Any running turn continues.",
)

public class SessionUnarchiveCommand : ExplicitSessionOperation("unarchive", "Remove the Session's archived flag.")

public class SessionDeleteCommand : ExplicitSessionOperation("delete", "Close and permanently delete the specified Session.")

public class AskAnswerCommand : SessionAgentOperation("answer", "Submit a structured answer to an Agent question.") {
    public val agentId: AgentId? by option("--agent", "-a", metavar = "ID", help = "Target Agent ID (defaults to KODEX_AGENT_ID).")
        .int().convert { if (it < 0) fail("Agent ID must be non-negative.") else AgentId(it) }
    public val askId: AskId by argument("ask-id", help = "1-based local ask ID.")
        .int().convert { if (it <= 0) fail("Ask ID must be positive.") else AskId(it) }
    public val response: CliPayloadInput<String> by textOperationInput(
        "--json", "Answer JSON object ({\"answers\":{\"q1\":{\"answers\":[\"value\"]}}}).",
    ).required()
}

private fun ParameterHolder.textOperationInput(
    optionName: String, optionHelp: String,
): MutuallyExclusiveOptions<CliPayloadInput<String>, CliPayloadInput<String>?> = mutuallyExclusiveOptions(
    option(optionName, help = optionHelp).convert {
        require(it.isNotEmpty()) { "Input must not be empty." }
        CliPayloadInput.Inline(it)
    },
    option(help = "Read raw UTF-8 from standard input.").switch("--stdin" to CliPayloadInput.Stdin),
).single()

@Serializable
public data class CliSessionCatalogOutput(public val sessions: List<CliSessionCatalogRow>)

@Serializable
public data class CliSessionCatalogRow(
    @SerialName("root_agent_id") public val rootAgentId: AgentId,
    public val name: String?,
    public val archived: Boolean,
    public val running: Boolean,
    @SerialName("is_active") public val isActive: Boolean,
    @SerialName("created_at") public val createdAt: String?,
    @SerialName("updated_at") public val updatedAt: String?,
)

@Serializable
public data class CliEnvironmentListRow(
    @SerialName("env_name") public val envName: String?,
    public val status: String,
    @SerialName("cwd_unusable_reason") public val cwdUnusableReason: String? = null,
)

@Serializable
public data class CliOperationEnvelope(
    public val ok: Boolean,
    public val result: JsonElement? = null,
    public val error: CliOperationFailure? = null,
)

@Serializable
public data class CliOperationFailure(
    public val code: String,
    public val message: String,
    public val phase: String,
    public val outcome: CliOperationOutcome,
    @SerialName("root_agent_id") public val rootAgentId: AgentId? = null,
    @SerialName("agent_id") public val agentId: AgentId? = null,
    @SerialName("parent_agent_id") public val parentAgentId: AgentId? = null,
)

@Serializable
public enum class CliOperationOutcome {
    @SerialName("rejected") Rejected,
    @SerialName("failed") Failed,
    @SerialName("unknown") Unknown,
}
