@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome

import io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.wireKind
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.CallerIdentity
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.app.settings.contract.resolveModel
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.env.workspace.CwdEnvironmentMatch
import io.github.stream29.kodex.env.workspace.QualifiedCwd
import io.github.stream29.kodex.env.workspace.isCwdEnvironmentName
import io.github.stream29.kodex.env.workspace.matchCwdEnvironment
import io.github.stream29.kodex.env.workspace.parseQualifiedCwd
import io.github.stream29.kodex.mcp.contract.ReservedMcpServerNames
import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortSerializer
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchQuery
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.contextWindowTokenStatus
import io.github.stream29.kodex.openai.effectiveContextWindow
import io.github.stream29.kodex.openai.resolveModelInfo
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnStage
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentCompleted
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.github.stream29.kodex.utils.rpcexception.SubagentCompletionNoticeFailed
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Instant
import kotlin.uuid.Uuid

internal const val LegacySessionOptionError: String =
    "Option --session has been removed; Session ID is now unified with root Agent ID. Use --agent <root-agent-id> instead."

private val AgentOption = CliOption("--agent", "ID", "Target Agent ID (defaults to KODEX_AGENT_ID).", aliases = listOf("-a"))
private val EnvOption = CliOption("--env", "ENV", "Target environment name or ID.", aliases = listOf("-e"))
private val JsonOption = CliOption("--json", "JSON", "Inline JSON payload.")
private val StdinFlag = CliOption("--stdin", description = "Read payload from standard input.")
private val MessageOption = CliOption("--message", "TEXT", "Inline UTF-8 message text.")
private val LegacySessionOption = CliOption("--session", "ID", "Removed; use --agent <root-agent-id> instead.")

private val SpawnOptions = listOf(
    CliOption("--cwd", "ENV:DIR", "Initial workspace <env_name>:<path> or path on the inherited/default environment."),
    CliOption("--provider", "ID", "Select a specific LLM provider ID for a built-in Responses session."),
    CliOption("--acp-client", "ID", "Select an ACP client profile ID."),
    CliOption("--acp-config", "KEY=VALUE", "Override an ACP config option (repeatable).", repeatable = true),
    CliOption("--model", "MODEL", "Override the initial model."),
    CliOption("--reasoning-effort", "EFFORT", "Override the initial reasoning effort."),
    CliOption("--service-tier", "TIER", "Override the initial service tier."),
    CliOption("--request-user-input-mode", "MODE", "Override question mode: ask_user or no_question."),
)

private val ScheduleTriggerOptions = listOf(
    CliOption("--delay-seconds", "SECONDS", "One-shot delay in positive seconds."),
    CliOption("--at", "INSTANT", "One-shot ISO-8601 trigger instant."),
    CliOption("--cron", "EXPR", "Recurring 5-field cron expression in the backend time zone."),
)

internal fun CliCommandRegistry.registerCoreSessionAndAgentCommands(backend: CliCoreBackend) {
    registerToolCommands(backend)
    registerEnvironmentCommands(backend)
    registerTerminalCommands(backend)
    registerAskCommands(backend)
    registerScheduleCommands(backend)
    registerSessionCommands(backend)
    registerAgentCommands(backend)
    registerSearchCommands(backend)
}

private fun CliCommandRegistry.registerToolCommands(backend: CliCoreBackend) {
    group("tool", summary = "Discover available Kodex CLI and MCP tool commands.")
    command(
        "tool", "list",
        summary = "Print '<command>\\t<summary>' lines for built-in CLI tools and MCP servers.",
    ) { args ->
        args.operands(0)
        val lines = buildList {
            for ((name, child) in root.children.entries.sortedBy { it.key }) {
                add("kodex $name\t${child.summary}")
            }
            val builtIn = root.children.keys
            backend.getMcpServers().asSequence()
                .filterNot { it.serverName in ReservedMcpServerNames || it.serverName in builtIn }
                .sortedBy { it.serverName }
                .forEach { add("kodex ${it.serverName}\t${it.toolListSummary()}") }
        }
        CliResult.Text(if (lines.isEmpty()) "" else lines.joinToString("\n", postfix = "\n"))
    }
}

private fun CliCommandRegistry.registerEnvironmentCommands(backend: CliCoreBackend) {
    group("environment", summary = "Inspect, connect, rename, or remove execution environments registered on the backend.")

    command(
        "environment", "list",
        summary = "List registered execution environments and their status as JSON.",
    ) { args ->
        args.operands(0)
        val rows = projectCliEnvironments(backend.getEnvironments())
        cliJson(ListSerializer(CliEnvironmentListRow.serializer()), rows)
    }

    command(
        "environment", "connect",
        summary = "Generate a one-time onboarding command to install kodex and connect a new remote environment.",
        options = listOf(
            CliOption("--name", "NAME", "Optional initial display name for the newly connected environment."),
            CliOption("--foreground", description = "Run the remote daemon in the foreground instead of installing a background service."),
        ),
    ) { args ->
        args.operands(0)
        val displayName = args.option("--name")?.let { raw ->
            try {
                requireNotNull(normalizeOptionalEnvironmentDisplayName(raw))
            } catch (invalid: IllegalArgumentException) {
                cliUsage(invalid.message ?: "Invalid environment name.")
            }
        }
        val issued = backend.createEnvironmentConnectCommand(
            EnvironmentConnectRequest(displayName = displayName, foreground = args.flag("--foreground")),
        )
        cliJson(
            CliEnvironmentConnectOutput.serializer(),
            CliEnvironmentConnectOutput(
                unixCommand = issued.unixCommand,
                windowsCommand = issued.windowsCommand,
                expiresAt = issued.expiresAt.toString(),
                displayName = issued.displayName,
                foreground = issued.foreground,
            ),
        )
    }

    command(
        "environment", "rename",
        summary = "Rename an active execution environment identified by its current env_name.",
        usage = "<name> <new_name>",
    ) { args ->
        args.operands(2)
        val currentName = args.operand(0, "name").also { if (it.isBlank()) cliUsage("Environment name must not be blank.") }
        val newName = try {
            requireNotNull(normalizeOptionalEnvironmentDisplayName(args.operand(1, "new_name")))
        } catch (invalid: IllegalArgumentException) {
            cliUsage(invalid.message ?: "Invalid environment name.")
        }
        val target = try {
            resolveMutableEnvironmentByName(backend.getEnvironments(), currentName)
        } catch (rejected: CliOperationRejected) {
            return@command operationFailure(rejected.code, rejected.diagnostic, "resolve_environment", CliOperationOutcome.Rejected)
        }
        val updated = backend.renameEnvironment(target.environmentId, newName)
        cliJson(
            CliEnvironmentRenameOutput.serializer(),
            CliEnvironmentRenameOutput(envName = updated.displayName, status = updated.status.wireName()),
        )
    }

    command(
        "environment", "remove",
        summary = "Revoke and remove an execution environment identified by its env_name.",
        usage = "<name>",
    ) { args ->
        args.operands(1)
        val targetName = args.operand(0, "name").also { if (it.isBlank()) cliUsage("Environment name must not be blank.") }
        val target = try {
            resolveMutableEnvironmentByName(backend.getEnvironments(), targetName)
        } catch (rejected: CliOperationRejected) {
            return@command operationFailure(rejected.code, rejected.diagnostic, "resolve_environment", CliOperationOutcome.Rejected)
        }
        val removed = backend.revokeEnvironment(target.environmentId)
        cliJson(
            CliEnvironmentRemoveOutput.serializer(),
            CliEnvironmentRemoveOutput(envName = target.displayName, removed = removed),
        )
    }
}

private fun CliCommandRegistry.registerTerminalCommands(backend: CliCoreBackend) {
    group("terminal", summary = "Spawn, inspect, read, write to, or terminate environment shell sessions.")

    command(
        "terminal", "spawn",
        summary = "Execute a shell command on an environment and keep long-running commands alive as a tracked terminal.",
        usage = "[command]",
        options = listOf(
            EnvOption,
            CliOption("--cwd", "DIR", "Working directory on the target environment (defaults to '~')."),
            CliOption("--timeout", "SECONDS", "Seconds to wait for initial output before returning (default 10; 0 returns immediately)."),
            CliOption("--max-output-tokens", "TOKENS", "Optional output token cap for initial response."),
            CliOption("--shell", "SHELL", "Optional shell name from the target environment's shell catalog (see 'kodex shell list')."),
            StdinFlag,
            CliOption("--no-tty", description = "Disable PTY allocation and run with piped stdio."),
            CliOption("--no-login", description = "Disable login shell initialization."),
            CliOption("--no-notify", description = "Do not notify the owning agent when the terminal exits."),
            CliOption("--ttl", "SECONDS", "Optional maximum runtime lease in seconds before automatic termination."),
        ),
    ) { args ->
        args.operands(0, 1)
        val positional = args.positionals.getOrNull(0)
        val useStdin = args.flag("--stdin")
        if (positional != null && useStdin) cliUsage("Cannot combine positional command with --stdin.")
        val command = when {
            useStdin -> args.stdin ?: cliUsage("--stdin requires standard input.")
            positional != null -> positional
            else -> cliUsage("Provide a command argument or --stdin.")
        }
        if (command.isBlank()) cliUsage("Command must not be blank.")
        val timeoutSeconds = args.option("--timeout")?.let {
            it.toLongOrNull()?.takeIf { v -> v >= 0L } ?: cliUsage("timeout must be non-negative.")
        } ?: 10L
        val maxTokens = args.option("--max-output-tokens")?.let {
            it.toUIntOrNull() ?: cliUsage("Invalid --max-output-tokens value.")
        }
        val ttl = args.option("--ttl")?.let {
            it.toLongOrNull()?.takeIf { v -> v > 0L } ?: cliUsage("ttl must be positive.")
        }
        val result = backend.spawnEnvironmentTerminal(
            host,
            EnvironmentTerminalSpawnRequest(
                environmentName = args.option("--env"),
                command = command,
                cwd = args.option("--cwd") ?: "~",
                shell = args.option("--shell"),
                timeoutSeconds = timeoutSeconds,
                maxOutputTokens = maxTokens,
                tty = !args.flag("--no-tty"),
                login = !args.flag("--no-login"),
                ttlSeconds = ttl,
                notifyOnExit = !args.flag("--no-notify"),
            ),
        )
        cliJson(EnvironmentTerminalOutputResult.serializer(), result)
    }

    command(
        "terminal", "list",
        summary = "List active and recently retained environment terminals.",
        options = listOf(EnvOption),
    ) { args ->
        args.operands(0)
        val terminals = backend.listEnvironmentTerminals(args.option("--env"))
        cliJson(ListSerializer(EnvironmentTerminalSummary.serializer()), terminals)
    }

    command(
        "terminal", "details",
        summary = "Inspect metadata and lifecycle state for one environment terminal.",
        usage = "<terminal-id>",
    ) { args ->
        args.operands(1)
        val ref = parseTerminalRef(args.operand(0, "terminal-id"))
        cliJson(EnvironmentTerminalDetails.serializer(), backend.getEnvironmentTerminalDetails(ref))
    }

    command(
        "terminal", "read",
        summary = "Non-destructively read buffered output from an environment terminal.",
        usage = "<terminal-id>",
        options = listOf(
            CliOption("--offset", "BYTES", "Zero-based byte offset."),
            CliOption("--limit", "BYTES", "Maximum bytes to return."),
        ),
    ) { args ->
        args.operands(1)
        val ref = parseTerminalRef(args.operand(0, "terminal-id"))
        val offset = args.option("--offset")?.let {
            it.toULongOrNull() ?: cliUsage("Invalid --offset value.")
        } ?: 0uL
        val limit = args.option("--limit")?.let {
            it.toUIntOrNull() ?: cliUsage("Invalid --limit value.")
        } ?: UInt.MAX_VALUE
        cliJson(StdoutSlice.serializer(), backend.readEnvironmentTerminalOutput(ref, offset, limit))
    }

    command(
        "terminal", "write",
        summary = "Write UTF-8 text or stdin bytes to a running environment terminal.",
        usage = "<terminal-id> [chars]",
        options = listOf(
            StdinFlag,
            CliOption("--eof", description = "Close process stdin after writing."),
        ),
    ) { args ->
        args.operands(1, 2)
        val ref = parseTerminalRef(args.operand(0, "terminal-id"))
        val chars = args.positionals.getOrNull(1)
        val useStdin = args.flag("--stdin")
        val closeInput = args.flag("--eof")
        if (chars != null && useStdin) cliUsage("Cannot combine positional chars with --stdin.")
        if (chars == null && !useStdin && !closeInput) cliUsage("Provide positional chars, --stdin, or --eof.")
        val text = when {
            useStdin -> args.stdin ?: cliUsage("--stdin requires standard input.")
            chars != null -> chars
            else -> ""
        }
        val result = backend.writeEnvironmentTerminal(
            host,
            ref,
            EnvironmentTerminalWriteRequest(
                chars = text,
                closeInput = closeInput,
            ),
        )
        cliJson(EnvironmentTerminalOutputResult.serializer(), result)
    }

    command(
        "terminal", "kill",
        summary = "Request termination of a background environment terminal.",
        usage = "<terminal-id>",
    ) { args ->
        args.operands(1)
        val ref = parseTerminalRef(args.operand(0, "terminal-id"))
        backend.killEnvironmentTerminal(host, ref)
        cliJson(CliEnvironmentTerminalKillOutput.serializer(), CliEnvironmentTerminalKillOutput(ref = ref, terminated = true))
    }
}

private fun CliCommandRegistry.registerAskCommands(backend: CliCoreBackend) {
    group("ask", summary = "Create, inspect, or answer structured user-input questions for an Agent.")

    command(
        "ask", "create",
        summary = "Create a user-input prompt and return its receipt.",
        options = listOf(AgentOption, JsonOption, StdinFlag),
    ) { args ->
        args.operands(0)
        val target = selfOrOperatorTarget(args)
        val payload = requireJsonObject(args)
        val parsed = decodeStrictJson(RequestUserInputArgs.serializer(), payload, "Invalid AskUser question JSON.")
        val created = backend.createAskUser(target, parsed, AskUserDeliveryMode.SteerTurn)
        cliJson(AskUserEntry.serializer(), created)
    }

    command(
        "ask", "list",
        summary = "List all AskUserSnapshot entries for the target Agent.",
        options = listOf(AgentOption),
    ) { args ->
        args.operands(0)
        val target = agentOrDefaultTarget(args)
        cliJson(ListSerializer(AskUserEntry.serializer()), backend.listAskUsers(target))
    }

    command(
        "ask", "get",
        summary = "Get one AskUserSnapshot entry by its local ask-id.",
        usage = "<ask-id>",
        options = listOf(AgentOption),
    ) { args ->
        args.operands(1)
        val target = agentOrDefaultTarget(args)
        val askId = parseAskId(args.operand(0, "ask-id"))
        val entry = backend.listAskUsers(target).firstOrNull { it.askId == askId }
            ?: rejectBusiness(BusinessErrorCode.ASK_NOT_FOUND)
        cliJson(AskUserEntry.serializer(), entry)
    }

    command(
        "ask", "answer",
        summary = "Submit a structured answer to an Agent question.",
        usage = "<ask-id>",
        options = listOf(AgentOption, JsonOption, StdinFlag),
    ) { args ->
        args.operands(1)
        val target = agentOrDefaultTarget(args)
        val askId = parseAskId(args.operand(0, "ask-id"))
        val payload = requireJsonObject(args)
        val response = decodeStrictJson(RequestUserInputResponse.serializer(), payload, "Invalid AskUser answer JSON.")
        executeSessionAgentEnvelope(agentId = target, initialPhase = "answer") {
            val accepted = backend.submitAskUserAnswer(target, askId, Uuid.generateV7().toString(), response)
            buildJsonObject {
                put("agent_id", target.value)
                put("ask_id", askId.value)
                put("command_id", accepted.commandId)
                put("accepted", true)
            }
        }
    }
}

private fun CliCommandRegistry.registerScheduleCommands(backend: CliCoreBackend) {
    group("schedule", summary = "Create, list, update, or delete persisted one-shot and recurring cron schedules.")

    command(
        "schedule", "create",
        summary = "Create a persisted one-shot (--delay-seconds / --at) or recurring (--cron) schedule.",
        options = listOf(
            AgentOption,
            CliOption("--description", "TEXT", "Reminder description.", aliases = listOf("-d")),
        ) + ScheduleTriggerOptions,
    ) { args ->
        args.operands(0)
        val description = args.option("--description") ?: cliUsage("Missing required --description.")
        val trigger = parseScheduleTrigger(args, required = true)!!
        val target = agentOrDefaultTarget(args)
        val created = withRootScheduleTarget(target) {
            backend.createSchedule(target, trigger, description)
        }
        cliJson(ScheduleRecord.serializer(), created)
    }

    command(
        "schedule", "list",
        summary = "List active persisted schedules for an Agent.",
        options = listOf(
            AgentOption,
            CliOption("--all", description = "List the active schedule catalog."),
        ),
    ) { args ->
        args.operands(0)
        val all = args.flag("--all")
        if (all && args.option("--agent") != null) cliUsage("--all and --agent cannot be used together.")
        if (all) {
            val entries = backend.listAllSchedules().map {
                CliManagedScheduleEntry(it.record, it.rootAgentId, it.sessionName, it.cwd, it.environmentId)
            }
            cliJson(ListSerializer(CliManagedScheduleEntry.serializer()), entries)
        } else {
            val target = agentOrDefaultTarget(args)
            val records = withRootScheduleTarget(target) { backend.listSchedules(target) }
            cliJson(ListSerializer(ScheduleRecord.serializer()), records)
        }
    }

    command(
        "schedule", "update",
        summary = "Update a schedule's description or replace its one-shot/cron trigger by schedule ID.",
        usage = "<schedule-id>",
        options = listOf(
            CliOption("--description", "TEXT", "New reminder description.", aliases = listOf("-d")),
        ) + ScheduleTriggerOptions,
    ) { args ->
        args.operands(1)
        val scheduleId = args.operand(0, "schedule-id").toLongOrNull() ?: cliUsage("Invalid schedule-id.")
        val description = args.option("--description")
        val trigger = parseScheduleTrigger(args, required = false)
        if (description == null && trigger == null) {
            cliUsage("Provide --description or one of --delay-seconds, --at, and --cron.")
        }
        cliJson(ScheduleRecord.serializer(), backend.updateSchedule(scheduleId, trigger, description))
    }

    command(
        "schedule", "delete",
        summary = "Delete an active schedule by its schedule-id.",
        usage = "<schedule-id>",
    ) { args ->
        args.operands(1)
        val scheduleId = args.operand(0, "schedule-id").toLongOrNull() ?: cliUsage("Invalid schedule-id.")
        val deleted = backend.deleteSchedule(scheduleId)
        if (!deleted) rejectBusiness(BusinessErrorCode.SCHEDULE_NOT_FOUND)
        cliJson(CliScheduleDeleteOutput.serializer(), CliScheduleDeleteOutput(scheduleId = scheduleId, deleted = true))
    }
}

private fun CliCommandRegistry.registerSessionCommands(backend: CliCoreBackend) {
    group("session", summary = "List and manage independent Sessions.")

    command(
        "session", "list",
        summary = "List the backend's Session catalog.",
        options = listOf(CliOption("--include-archived", description = "Include archived Sessions.")),
    ) { args ->
        args.operands(0)
        executeSessionAgentEnvelope(initialPhase = "list") {
            val rows = backend.getSessionCatalog(args.flag("--include-archived")).map { entry ->
                CliSessionCatalogRow(
                    rootAgentId = entry.rootAgentId,
                    name = entry.name,
                    completionStatus = entry.completionStatus,
                    running = entry.running,
                    isActive = entry.isActive,
                    createdAt = entry.createdAt?.toString(),
                    updatedAt = entry.updatedAt?.toString(),
                )
            }
            CliJson.encodeToJsonElement(CliSessionCatalogOutput.serializer(), CliSessionCatalogOutput(rows))
        }
    }

    command(
        "session", "spawn",
        summary = "Create an independent Session, optionally submitting its first message.",
        options = SpawnOptions + listOf(MessageOption, StdinFlag),
    ) { args ->
        args.operands(0)
        val spawn = parseSpawnArguments(args)
        val initialMessage = args.textInput("--message", required = false)?.also {
            if (it.isEmpty()) cliUsage("Initial message must not be empty.")
        }
        val source = callerSourceOrNull()
        executeSessionAgentEnvelope(initialPhase = "spawn") {
            val (cwd, provider) = foldSpawnOptions(backend, spawn, source) { phase = it }
            phase = "spawn"
            when (val reply = backend.spawnSession(
                SessionSpawnRequest(
                    cwd = cwd,
                    providerConfig = provider,
                    requestUserInputMode = spawn.requestUserInputMode,
                    source = source,
                ),
            )) {
                is SessionSpawnResult.Created -> {
                    rootAgentId = reply.rootAgentId
                    if (initialMessage != null) {
                        phase = "submit"
                        backend.submitAgentMessage(
                            agentId = reply.rootAgentId,
                            commandId = Uuid.generateV7().toString(),
                            content = listOf(ContentItem.InputText(initialMessage)),
                            expectedInvocationId = reply.invocationId.takeIf { it.isNotEmpty() },
                        )
                    }
                    buildJsonObject {
                        put("root_agent_id", reply.rootAgentId.value)
                        put("submitted", initialMessage != null)
                    }
                }
                is SessionSpawnResult.Rejected -> throw mapSessionSpawnRejection(reply.reason)
            }
        }
    }

    command(
        "session", "rename",
        summary = "Update only the Session's title.",
        options = listOf(
            AgentOption,
            LegacySessionOption,
            CliOption("--name", "TEXT", "New Session title."),
        ),
    ) { args ->
        args.operands(0)
        rejectLegacySessionOption(args)
        val rootId = args.requiredAgentId()
        val name = args.option("--name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: cliUsage("Missing or blank --name.")
        executeSessionAgentEnvelope(initialRootAgentId = rootId, initialPhase = "rename") {
            if (!backend.isRootAgent(rootId)) throw CliOperationRejected("target_not_found", "The target does not exist.")
            backend.renameSession(rootId, name)
            buildJsonObject {
                put("root_agent_id", rootId.value)
                put("name", name)
            }
        }
    }

    command(
        "session", "delete",
        summary = "Close and permanently delete the specified Session.",
        options = listOf(AgentOption, LegacySessionOption),
    ) { args ->
        args.operands(0)
        rejectLegacySessionOption(args)
        val rootId = args.requiredAgentId()
        executeSessionAgentEnvelope(initialRootAgentId = rootId, initialPhase = "delete") {
            val deleted = backend.deleteSession(rootId)
            buildJsonObject {
                put("root_agent_id", rootId.value)
                put("deleted", deleted)
            }
        }
    }
}

private fun CliCommandRegistry.registerAgentCommands(backend: CliCoreBackend) {
    group("agent", summary = "Inspect and control a specific Agent.")

    command(
        "agent", "spawn",
        summary = "Delegate one task as a new child of the calling Agent.",
        options = listOf(
            CliOption("--name", "NAME", "Child name shown in the parent's history."),
            MessageOption,
            StdinFlag,
        ) + SpawnOptions,
    ) { args ->
        args.operands(0)
        val name = args.option("--name") ?: cliUsage("Missing required --name.")
        if (name.isBlank() || name.any { it.isISOControl() }) cliUsage("Name must be non-blank single-line text.")
        val spawn = parseSpawnArguments(args)
        val message = args.textInput("--message", required = true)!!
        if (message.isBlank()) cliUsage("Task text must not be blank.")
        executeSessionAgentEnvelope(initialPhase = "spawn") {
            val source = callerSourceOrNull()
                ?: throw CliOperationRejected("invalid_source", "Run this command from the calling Agent's tool context.")
            val (cwd, provider) = foldSpawnOptions(backend, spawn, source) { phase = it }
            phase = "spawn"
            when (val reply = backend.spawnSubagent(
                SubagentSpawnRequest(
                    source = source,
                    name = name,
                    message = message,
                    cwd = cwd,
                    providerConfig = provider,
                    requestUserInputMode = spawn.requestUserInputMode,
                ),
            )) {
                is SubagentSpawnResult.Created -> buildJsonObject {
                    put("root_agent_id", reply.rootAgentId.value)
                    put("parent_agent_id", reply.parentAgentId.value)
                    put("agent_id", reply.agentId.value)
                    put("submitted", true)
                }
                is SubagentSpawnResult.Rejected -> throw mapSubagentSpawnRejection(reply.reason)
                is SubagentSpawnResult.Partial -> throw CliSubagentPartialException(reply)
            }
        }
    }

    command(
        "agent", "status",
        summary = "Read UTC time, Agent state, and remaining context-window budget.",
        options = listOf(AgentOption),
    ) { args ->
        args.operands(0)
        val target = args.requiredAgentId()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "status") {
            val status = buildAgentStatus(backend, target)
            CliJson.encodeToJsonElement(CliAgentStatusOutput.serializer(), status)
        }
    }

    group("agent", "config", summary = "Read or change an Agent's execution configuration.")
    command(
        "agent", "config", "get",
        summary = "Read the current execution workspace and runner configuration.",
        options = listOf(AgentOption),
    ) { args ->
        args.operands(0)
        val target = agentOrDefaultTarget(args)
        val settings = backend.readAgentSnapshot(target).settings
        val cwd = displayAgentCwd(backend, settings.cwd)
        cliJson(JsonObject.serializer(), buildJsonObject {
            put("agent_id", target.value)
            put("cwd", cwd)
            put("runner_kind", settings.runner.wireKind)
            when (val runner = settings.runner) {
                is AgentRunnerSettings.Responses -> put("responses", buildJsonObject {
                    val config = runner.providerConfig
                    put("provider_id", config.providerId)
                    put("model", CliJson.encodeToJsonElement(OpenAiModelId.serializer(), config.model))
                    put("reasoning_effort", CliJson.encodeToJsonElement(ReasoningEffortSerializer, config.reasoningEffort))
                    put("service_tier", config.serviceTier.requestValue)
                })
                is AgentRunnerSettings.Acp -> put("acp", buildJsonObject {
                    put("client_config_id", runner.providerConfig.clientConfigId)
                    put("config_overrides", buildJsonObject {
                        runner.providerConfig.configOverrides.forEach { (key, value) -> put(key, value) }
                    })
                    if (runner.lastKnownConfigOptions.isNotEmpty()) {
                        put("config_options", CliJson.encodeToJsonElement(ListSerializer(AcpConfigOption.serializer()), runner.lastKnownConfigOptions))
                    }
                })
            }
        })
    }
    command(
        "agent", "config", "set",
        summary = "Validate and queue an execution configuration change.",
        options = listOf(AgentOption) + SpawnOptions.filterNot { it.name == "--request-user-input-mode" } +
            CliOption("--unset-acp-config", "KEY", "Remove an ACP config override (repeatable).", repeatable = true),
    ) { args ->
        args.operands(0)
        val target = agentOrDefaultTarget(args)
        requireAgentTarget(target.value)
        val parsed = parseSpawnArguments(args)
        val overrides = buildMap<String, String?> {
            for ((key, value) in parsed.acpConfigOverrides) put(key, value)
            for (key in args.values("--unset-acp-config")) {
                if (key.isBlank()) cliUsage("ACP config option ID must not be blank.")
                if (get(key) != null) cliUsage("Cannot set and unset the same ACP config option.")
                put(key, null)
            }
        }
        val change = CliAgentConfigChange(parsed.cwd, parsed.providerId, parsed.model, parsed.reasoningEffort,
            parsed.serviceTier, parsed.acpClientConfigId, overrides)
        if (change.hasAcpOptions && change.hasResponsesOptions) cliUsage("Responses and ACP options are mutually exclusive.")
        if (change.cwd == null && !change.hasAcpOptions && !change.hasResponsesOptions) {
            cliUsage("Provide at least one execution configuration change.")
        }
        executeSessionAgentEnvelope(agentId = target, initialPhase = "preflight", successStatus = HttpStatusCode.Accepted) {
            val receipt = backend.setAgentConfig(target, Uuid.generateV7().toString(), change)
            buildJsonObject {
                put("agent_id", target.value)
                put("command_id", receipt.commandId)
                put("accepted", true)
            }
        }
    }

    command(
        "agent", "commit",
        summary = "Append a display-only progress note to the Agent's timeline.",
        options = listOf(AgentOption, MessageOption.copy(aliases = listOf("-m")), StdinFlag),
    ) { args ->
        args.operands(0)
        val target = selfOrOperatorTarget(args)
        val message = args.textInput("--message", required = true)!!
        if (message.isBlank()) cliUsage("Message must not be blank.")
        if ('\u0000' in message) cliUsage("Message must not contain NUL bytes.")
        if (message.encodeToByteArray().size > 64 * 1024) cliUsage("Message must not exceed 64 KiB in UTF-8.")
        executeSessionAgentEnvelope(agentId = target, initialPhase = "commit") {
            val committed = backend.appendMessageCommit(target, message)
            buildJsonObject {
                put("agent_id", target.value)
                put("commit_index", committed.index)
                put("created_at", committed.createdAt.toString())
            }
        }
    }

    command(
        "agent", "submit",
        summary = "Submit one text message; return when the backend accepts it.",
        options = listOf(AgentOption, MessageOption, StdinFlag),
    ) { args ->
        args.operands(0)
        val target = args.requiredAgentId()
        val message = args.textInput("--message", required = true)!!
        if (message.isEmpty()) cliUsage("Message text must not be empty.")
        executeSessionAgentEnvelope(agentId = target, initialPhase = "submit", successStatus = HttpStatusCode.Accepted) {
            val accepted = backend.submitAgentMessage(
                agentId = target,
                commandId = Uuid.generateV7().toString(),
                content = listOf(ContentItem.InputText(message)),
            )
            buildJsonObject {
                put("agent_id", target.value)
                put("command_id", accepted.commandId)
                put("accepted", true)
            }
        }
    }

    command(
        "agent", "resume",
        summary = "Continue without a new message; return on admission.",
        options = listOf(AgentOption),
    ) { args ->
        args.operands(0)
        val target = args.requiredAgentId()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "resume", successStatus = HttpStatusCode.Accepted) {
            val accepted = backend.resumeAgent(target, Uuid.generateV7().toString())
            buildJsonObject {
                put("agent_id", target.value)
                put("command_id", accepted.commandId)
                put("accepted", true)
            }
        }
    }

    command(
        "agent", "stop",
        summary = "Request cancellation of only the currently running turn.",
        options = listOf(AgentOption),
    ) { args ->
        args.operands(0)
        val target = args.requiredAgentId()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "stop") {
            val lease = backend.getActiveTurnLeaseId(target)
            when (backend.stopAgentTurn(target, lease)) {
                StopResult.Requested, StopResult.AlreadyRequested, StopResult.NoActiveLease -> Unit
                StopResult.LeaseChanged ->
                    throw CliOperationRejected("stop_target_changed", "The running turn changed before Stop was applied.")
            }
            buildJsonObject { put("agent_id", target.value) }
        }
    }

    command(
        "agent", "complete",
        summary = "Complete an Agent with a success or failure outcome.",
        options = listOf(
            AgentOption, CliOption("--success", description = "Mark the Agent successful."),
            CliOption("--failure", description = "Mark the Agent failed."),
            CliOption("--reason", "TEXT", "Explain why the Agent failed."), StdinFlag,
        ),
    ) { args ->
        args.operands(0)
        val success = args.flag("--success")
        val failure = args.flag("--failure")
        if (success == failure) cliUsage("Provide exactly one of --success or --failure.")
        val outcome = if (success) AgentCompletionOutcome.Success else AgentCompletionOutcome.Failure
        val reasonText = args.option("--reason")
        val fromStdin = args.flag("--stdin")
        if (success && (reasonText != null || fromStdin)) cliUsage("A reason requires --failure.")
        if (reasonText != null && fromStdin) cliUsage("Provide either --reason or --stdin.")
        val reason = if (fromStdin) args.stdin ?: cliUsage("--stdin requires standard input.") else reasonText
        if (reason != null && '\u0000' in reason) cliUsage("Completion reason must not contain NUL.")
        val explicit = args.option("--agent")?.let { raw ->
            raw.toIntOrNull()?.takeIf { it >= 0 }?.let(::AgentId) ?: cliUsage("Invalid --agent ID.")
        }
        val selfSource = if (explicit == null) callerSourceOrNull() else null
        val target = explicit ?: selfSource?.agentId
        if (target == null) {
            return@command operationFailure(
                "invalid_source",
                "Complete requires a calling Agent context or --agent <id>.",
                "complete",
                CliOperationOutcome.Rejected,
            )
        }
        val expectedInvocation = when {
            selfSource != null -> selfSource.invocationId
            host?.agentId == target -> host.invocationId
            else -> null
        }
        executeSessionAgentEnvelope(agentId = target, initialPhase = "complete") {
            val receipt = backend.completeAgent(target, outcome, reason, expectedInvocation)
            buildJsonObject {
                put("agent_id", receipt.agentId.value)
                put("outcome", receipt.outcome.wireName)
            }
        }
    }

    command(
        "agent", "reopen",
        summary = "Reopen a completed Agent without starting a turn.",
        options = listOf(AgentOption),
    ) { args ->
        args.operands(0)
        val target = if (args.option("--agent") != null) args.requiredAgentId()
            else callerSourceOrNull()?.agentId ?: cliUsage("Reopen requires a calling Agent or --agent ID.")
        executeSessionAgentEnvelope(agentId = target, initialPhase = "reopen") {
            val receipt = backend.reopenAgent(target)
            buildJsonObject {
                put("agent_id", receipt.agentId.value)
                put("reopened", receipt.reopened)
            }
        }
    }

    command(
        "agent", "fork",
        summary = "Copy the Agent's current effective history into a new independent Session.",
        options = listOf(AgentOption),
    ) { args ->
        args.operands(0)
        val target = args.requiredAgentId()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "fork") {
            val forked = backend.forkAgent(target)
            buildJsonObject { put("root_agent_id", forked.value) }
        }
    }

    command(
        "agent", "compact",
        summary = "Enqueue context compaction and return its accepted command receipt.",
        options = listOf(AgentOption),
    ) { args ->
        args.operands(0)
        val target = args.requiredAgentId()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "compact", successStatus = HttpStatusCode.Accepted) {
            val accepted = backend.compactAgent(target, Uuid.generateV7().toString())
            buildJsonObject {
                put("agent_id", target.value)
                put("command_id", accepted.commandId)
                put("accepted", true)
            }
        }
    }

    command(
        "agent", "clear-pending",
        summary = "Enqueue interruption of pending tool calls and return its accepted command receipt.",
        options = listOf(AgentOption),
    ) { args ->
        args.operands(0)
        val target = args.requiredAgentId()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "clear_pending", successStatus = HttpStatusCode.Accepted) {
            val accepted = backend.clearPendingTools(target, Uuid.generateV7().toString())
            buildJsonObject {
                put("agent_id", target.value)
                put("command_id", accepted.commandId)
                put("accepted", true)
            }
        }
    }
}

private fun CliCommandRegistry.registerSearchCommands(backend: CliCoreBackend) {
    command(
        "search",
        summary = "Execute web search or page inspection via the backend; no Agent required.",
        options = listOf(
            AgentOption,
            CliOption("--query", "QUERY", "Web search query (repeatable).", aliases = listOf("-q"), repeatable = true),
            CliOption("--domain", "DOMAIN", "Domain filter for -q/--query (repeatable).", repeatable = true),
            CliOption("--recency", "DAYS", "Recency filter in days for -q/--query."),
            JsonOption,
            StdinFlag,
        ),
    ) { args ->
        args.operands(0)
        val queries = args.values("--query")
        val domains = args.values("--domain")
        val recency = args.option("--recency")?.let {
            it.toLongOrNull()?.takeIf { v -> v >= 0L } ?: cliUsage("Recency days must be non-negative.")
        }
        val rawPayload = args.textInput("--json", required = false)
        if ((domains.isNotEmpty() || recency != null) && queries.isEmpty()) {
            cliUsage("--domain and --recency require at least one -q/--query.")
        }
        if (queries.isNotEmpty() == (rawPayload != null)) {
            cliUsage("Provide either -q/--query or (--json / --stdin).")
        }
        val commands = if (rawPayload != null) {
            decodeStrictJson(SearchCommands.serializer(), rawPayload, "Invalid SearchCommands JSON.")
        } else {
            SearchCommands(searchQuery = queries.map { SearchQuery(q = it, recency = recency, domains = domains.ifEmpty { null }) })
        }
        val target = optionalAgentTarget(args)
        val response = backend.runWebSearch(target, commands)
        CliResult.Text(if (response.output.endsWith('\n')) response.output else response.output + "\n")
    }
}

// --- Shared parsing & projection helpers ---

private data class ParsedSpawnArgs(
    val cwd: String?,
    val providerId: String?,
    val acpClientConfigId: String?,
    val acpConfigOverrides: List<Pair<String, String>>,
    val model: OpenAiModelId?,
    val reasoningEffort: ReasoningEffort?,
    val serviceTier: ServiceTier?,
    val requestUserInputMode: RequestUserInputMode?,
) {
    val hasResponsesOptions: Boolean
        get() = providerId != null || model != null || reasoningEffort != null || serviceTier != null
    val hasAcpOptions: Boolean
        get() = acpClientConfigId != null || acpConfigOverrides.isNotEmpty()
}

private fun parseSpawnArguments(args: CliArguments): ParsedSpawnArgs {
    val cwd = args.option("--cwd")?.also { raw ->
        if (raw.isBlank()) cliUsage("Working directory must not be blank.")
        if ('\u0000' in raw) cliUsage("Working directory must not contain NUL bytes.")
        if (!canBeUnqualifiedCwd(raw) && parseQualifiedCwd(raw) == null) {
            cliUsage("Expected <env_name>:<path> or a nonblank path.")
        }
    }
    val providerId = args.option("--provider")?.trim()?.also {
        if (it.isEmpty()) cliUsage("Provider ID must not be blank.")
    }
    val acpClientId = args.option("--acp-client")?.trim()?.also {
        if (it.isEmpty()) cliUsage("ACP client profile ID must not be blank.")
    }
    val acpOverrides = args.values("--acp-config").map(::parseKeyValueOption)
    val model = args.option("--model")?.let { raw ->
        if (raw.isBlank()) cliUsage("Model must not be blank.")
        OpenAiModelId(raw)
    }
    val effort = args.option("--reasoning-effort")?.let { raw ->
        if (raw.isBlank()) cliUsage("Reasoning effort must not be blank.")
        val decoded = try {
            CliJson.decodeFromJsonElement(ReasoningEffortSerializer, JsonPrimitive(raw))
        } catch (_: IllegalArgumentException) {
            cliUsage("Invalid --reasoning-effort '$raw'.")
        }
        decoded as? ReasoningEffort.Known ?: cliUsage("Invalid --reasoning-effort '$raw'.")
    }
    val tier = args.option("--service-tier")?.let { raw ->
        ServiceTier.entries.firstOrNull { it.requestValue == raw } ?: cliUsage("Invalid --service-tier '$raw'.")
    }
    val askMode = args.option("--request-user-input-mode")?.let { raw ->
        try {
            CliJson.decodeFromJsonElement(RequestUserInputMode.serializer(), JsonPrimitive(raw))
        } catch (_: IllegalArgumentException) {
            cliUsage("Invalid --request-user-input-mode '$raw'.")
        }
    }
    val parsed = ParsedSpawnArgs(cwd, providerId, acpClientId, acpOverrides, model, effort, tier, askMode)
    if (parsed.hasResponsesOptions && parsed.hasAcpOptions) {
        cliUsage(
            "Responses options (--provider, --model, --reasoning-effort, --service-tier) " +
                "cannot be used with ACP options (--acp-client, --acp-config).",
        )
    }
    return parsed
}

private suspend fun foldSpawnOptions(
    backend: CliCoreBackend,
    spawn: ParsedSpawnArgs,
    source: SessionSpawnSource?,
    setPhase: (String) -> Unit,
): Pair<AgentCwd?, AgentProviderSelection?> {
    var environments: List<EnvironmentDescriptor>? = null
    suspend fun loadEnvironments(): List<EnvironmentDescriptor> =
        environments ?: backend.getEnvironments().also { environments = it }
    var defaults: KodexNewSessionSettings? = null
    suspend fun loadDefaults(): KodexNewSessionSettings =
        defaults ?: backend.getSettings().newSession.also { defaults = it }
    var callerSettings: KodexAgentSettings? = null
    suspend fun loadCaller(src: SessionSpawnSource): KodexAgentSettings =
        callerSettings ?: backend.readAgentSnapshot(src.agentId).settings.also { callerSettings = it }

    val cwd = spawn.cwd?.let { path ->
        setPhase("resolve_environment")
        val namedCwd = parseQualifiedCwd(path)?.let {
            resolveNamedSpawnCwd(it, loadEnvironments(), allowUnqualified = canBeUnqualifiedCwd(path))
        }
        namedCwd ?: run {
            val environmentId = if (source != null) {
                loadCaller(source).cwd.environmentId
            } else {
                loadDefaults().defaultEnvironmentId
                    ?: loadEnvironments().singleOrNull { it.status == EnvironmentStatus.Online }?.environmentId?.value
                    ?: throw CliOperationRejected(
                        "environment_required",
                        "An online Kodex daemon is required. Run `kodex environment list` and specify `--cwd <env_name>:<path>`.",
                    )
            }
            AgentCwd(environmentId, path)
        }
    }
    if (!spawn.hasResponsesOptions && !spawn.hasAcpOptions) return cwd to null

    setPhase("resolve_configuration")
    suspend fun baseProvider(): AgentProviderSelection =
        if (source == null) loadDefaults().providerConfig else when (val config = loadCaller(source).runner.providerConfig) {
            is AgentProviderConfig.Responses -> config.toSelection()
            is AgentProviderConfig.Acp -> config
        }

    val provider = if (spawn.hasAcpOptions) {
        val base = baseProvider() as? AgentProviderConfig.Acp
        val clientId = spawn.acpClientConfigId ?: base?.clientConfigId ?: throw CliOperationRejected(
            "invalid_configuration",
            "--acp-config requires an inherited ACP profile or --acp-client.",
        )
        val inherited = base?.takeIf { it.clientConfigId == clientId }?.configOverrides.orEmpty()
        AgentProviderConfig.Acp(clientId, inherited + spawn.acpConfigOverrides.toMap())
    } else {
        val base = if (spawn.providerId != null && spawn.model != null &&
            spawn.reasoningEffort != null && spawn.serviceTier != null
        ) null else baseProvider() as? AgentProviderSelection.Responses
            ?: loadDefaults().providerConfig as? AgentProviderSelection.Responses
            ?: KodexNewSessionSettings().providerConfig as AgentProviderSelection.Responses
        AgentProviderSelection.Responses(
            providerId = spawn.providerId,
            model = spawn.model ?: checkNotNull(base).model,
            reasoningEffort = spawn.reasoningEffort ?: checkNotNull(base).reasoningEffort,
            serviceTier = spawn.serviceTier ?: checkNotNull(base).serviceTier,
        )
    }
    return cwd to provider
}

private suspend fun buildAgentStatus(backend: CliCoreBackend, agentId: AgentId): CliAgentStatusOutput {
    val snapshot = backend.readAgentSnapshot(agentId)
    val settings = snapshot.settings
    val provider = settings.runner.providerConfig
    val contextWindow = when (provider) {
        is AgentProviderConfig.Responses -> {
            val catalogs = backend.getProviderCatalogs()
            val entry = catalogs.firstOrNull { it.provider.id == provider.providerId }
            val modelInfo = entry?.resolveModel(provider.model)
                ?: resolveModelInfo(BuiltInModelCatalog, provider.model)
            val effective = modelInfo.effectiveContextWindow()
            if (effective != null && effective > 0L) {
                val used = snapshot.tokenMeta?.totalTokens
                val remaining = used?.let {
                    modelInfo.contextWindowTokenStatus(it, settings.autoCompactionTokenLimit).tokensUntilCompaction
                }
                val percent = remaining?.let { ((it * 100L) / effective).toInt().coerceIn(0, 100) }
                CliContextWindowSummary(
                    effectiveWindowTokens = effective,
                    usedTokens = used,
                    remainingTokens = remaining,
                    remainingPercent = percent,
                )
            } else null
        }
        is AgentProviderConfig.Acp -> null
    }
    val responses = provider as? AgentProviderConfig.Responses
    val acp = provider as? AgentProviderConfig.Acp
    return CliAgentStatusOutput(
        agentId = agentId,
        name = settings.name,
        cwd = displayAgentCwd(backend, settings.cwd),
        runnerKind = settings.runner.wireKind,
        providerId = responses?.providerId,
        clientConfigId = acp?.clientConfigId,
        model = responses?.model,
        reasoningEffort = responses?.reasoningEffort,
        serviceTier = responses?.serviceTier,
        requestUserInputMode = settings.requestUserInputMode,
        running = snapshot.running,
        completionStatus = snapshot.completionStatus,
        latestIndex = snapshot.latestIndex,
        now = backend.clock.now().toString(),
        contextWindow = contextWindow,
    )
}

private suspend fun displayAgentCwd(backend: CliCoreBackend, cwd: AgentCwd): String {
    val name = backend.getEnvironments().singleOrNull { it.environmentId.value == cwd.environmentId && !isTombstoneEnvironment(it) }
        ?.displayName?.takeIf(::isCwdEnvironmentName)
    return "${name ?: "<unavailable environment>"}:${cwd.path}"
}

internal fun CliContext.callerSourceOrNull(): SessionSpawnSource? = when (identity) {
    is CallerIdentity.AgentCli -> SessionSpawnSource(identity.host.agentId, identity.host.invocationId)
    is CallerIdentity.OperatorBearer -> {
        val id = agentId
        val inv = invocationId
        if (id != null && inv != null) SessionSpawnSource(AgentId(id), inv) else null
    }
}

private fun parseTerminalRef(raw: String): EnvironmentTerminalRef =
    runCatching { EnvironmentTerminalRef(raw) }
        .getOrElse { cliUsage("Invalid terminal-id '$raw': expected 128-bit base64url reference.") }

private fun parseAskId(raw: String): AskId {
    val value = raw.toIntOrNull()?.takeIf { it > 0 } ?: cliUsage("ask-id must be a positive integer.")
    return AskId(value)
}

private fun parseScheduleTrigger(args: CliArguments, required: Boolean): ScheduleTriggerSpec? {
    val delayRaw = args.option("--delay-seconds")
    val atRaw = args.option("--at")
    val cronRaw = args.option("--cron")
    val count = listOf(delayRaw, atRaw, cronRaw).count { it != null }
    if (count > 1) cliUsage("--delay-seconds, --at, and --cron are mutually exclusive.")
    if (count == 0) {
        if (required) cliUsage("Specify one of --delay-seconds, --at, or --cron.")
        return null
    }
    return when {
        delayRaw != null -> {
            val seconds = delayRaw.toLongOrNull()?.takeIf { it > 0L }
                ?: cliUsage("Schedule delay seconds must be positive.")
            ScheduleTriggerSpec.DelaySeconds(seconds)
        }
        atRaw != null -> {
            val instant = try {
                Instant.parse(atRaw)
            } catch (_: IllegalArgumentException) {
                cliUsage("Invalid ISO-8601 instant for --at.")
            }
            ScheduleTriggerSpec.At(instant)
        }
        else -> {
            val expr = cronRaw!!.trim()
            if (expr.split(Regex("\\s+")).size != 5) {
                cliUsage("Cron expression must contain 5 space-separated fields.")
            }
            ScheduleTriggerSpec.Cron(expr)
        }
    }
}

internal fun parseKeyValueOption(raw: String): Pair<String, String> {
    val separator = raw.indexOf('=')
    if (separator < 1 || raw.substring(0, separator).isBlank()) {
        cliUsage("Expected KEY=VALUE with a nonblank key.")
    }
    return raw.substring(0, separator) to raw.substring(separator + 1)
}

internal fun requireJsonObject(args: CliArguments): JsonObject {
    val element = args.jsonInput(required = true)!!
    return element as? JsonObject ?: cliUsage("Expected a JSON object.")
}

internal fun <T> decodeStrictJson(
    serializer: kotlinx.serialization.DeserializationStrategy<T>,
    raw: String,
    message: String,
): T = try {
    CliJson.decodeFromString(serializer, raw)
} catch (_: IllegalArgumentException) {
    cliUsage(message)
}

internal fun <T> decodeStrictJson(
    serializer: kotlinx.serialization.DeserializationStrategy<T>,
    element: JsonElement,
    message: String,
): T = try {
    CliJson.decodeFromJsonElement(serializer, element)
} catch (_: IllegalArgumentException) {
    cliUsage(message)
}

private fun rejectLegacySessionOption(args: CliArguments) {
    if (args.option("--session") != null) cliUsage(LegacySessionOptionError)
}

private suspend inline fun <T> withRootScheduleTarget(agentId: AgentId, call: () -> T): T = try {
    call()
} catch (_: NonRootScheduleTargetException) {
    rejectBusiness(BusinessErrorCode.INVALID_SCHEDULE)
}

private class CliSubagentPartialException(val partial: SubagentSpawnResult.Partial) : Exception()

private class SessionAgentOperation(var phase: String, var rootAgentId: AgentId?)

private suspend fun executeSessionAgentEnvelope(
    agentId: AgentId? = null,
    initialRootAgentId: AgentId? = null,
    initialPhase: String,
    successStatus: HttpStatusCode = HttpStatusCode.OK,
    block: suspend SessionAgentOperation.() -> JsonElement,
): CliResult.Text = with(SessionAgentOperation(initialPhase, initialRootAgentId)) {
    fun submittingToCreatedRoot(): Boolean = initialPhase == "spawn" && phase == "submit" && rootAgentId != null

    try {
        val result = block()
        cliJson(CliOperationEnvelope.serializer(), CliOperationEnvelope(ok = true, result = result), status = successStatus)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (usage: CliUsageException) {
        throw usage
    } catch (rejected: CliOperationRejected) {
        operationFailure(rejected.code, rejected.diagnostic, phase, CliOperationOutcome.Rejected, agentId, rootAgentId)
    } catch (partial: CliSubagentPartialException) {
        val stagePhase = when (partial.partial.stage) {
            SubagentSpawnStage.Record -> "record"
            SubagentSpawnStage.Submit -> "submit"
        }
        operationFailure(
            code = "subagent_partial",
            message = "The child exists, but the operation did not finish. Do not replay spawn.",
            phase = stagePhase,
            outcome = CliOperationOutcome.Failed,
            agentId = partial.partial.agentId,
            rootAgentId = partial.partial.rootAgentId,
            parentAgentId = partial.partial.parentAgentId,
        )
    } catch (_: AgentNotFound) {
        operationFailure("target_not_found", "The target Agent does not exist.", phase, CliOperationOutcome.Rejected, agentId, rootAgentId)
    } catch (_: SessionNotFound) {
        operationFailure("target_not_found", "The target Session does not exist.", phase, CliOperationOutcome.Rejected, agentId, rootAgentId)
    } catch (_: AgentCompleted) {
        operationFailure("agent_completed", "The target Agent has already completed.", phase, CliOperationOutcome.Rejected, agentId, rootAgentId)
    } catch (_: AgentNotActive) {
        operationFailure("agent_not_active", "The target Agent is not active.", phase, CliOperationOutcome.Rejected, agentId, rootAgentId)
    } catch (_: SessionHasRunningSubagents) {
        operationFailure("running_subagents", "The Session still has running subagents.", phase, CliOperationOutcome.Rejected, agentId, rootAgentId)
    } catch (ask: AskAnswerRejected) {
        val (code, msg) = if (ask.alreadyAnswered) {
            "already_answered" to "The question has already been answered."
        } else {
            "ask_not_found" to "The question does not exist on the target Agent."
        }
        operationFailure(code, msg, phase, CliOperationOutcome.Rejected, agentId, rootAgentId)
    } catch (_: SubagentCompletionNoticeFailed) {
        operationFailure(
            "completion_notice_failed",
            "Completion was recorded, but notifying the parent failed.",
            "notify",
            CliOperationOutcome.Failed,
            agentId,
            rootAgentId,
        )
    } catch (business: BusinessRejected) {
        if (!submittingToCreatedRoot() &&
            (business.code == BusinessErrorCode.FORBIDDEN || business.code == BusinessErrorCode.UNAUTHENTICATED)
        ) {
            throw business
        }
        operationFailure(
            business.code.name.lowercase(),
            "Operation rejected (${business.code.name}).",
            phase,
            CliOperationOutcome.Rejected,
            agentId,
            rootAgentId,
            status = HttpStatusCode.fromValue(business.code.status),
        )
    } catch (failure: Exception) {
        if (!submittingToCreatedRoot()) throw failure
        operationFailure(
            "internal",
            "The Session was created, but submission could not be confirmed. Do not replay spawn.",
            phase,
            CliOperationOutcome.Failed,
            agentId,
            rootAgentId,
            status = HttpStatusCode.InternalServerError,
        )
    }
}

internal fun operationFailure(
    code: String,
    message: String,
    phase: String,
    outcome: CliOperationOutcome,
    agentId: AgentId? = null,
    rootAgentId: AgentId? = null,
    parentAgentId: AgentId? = null,
    status: HttpStatusCode = HttpStatusCode.OK,
): CliResult.Text = cliJson(
    CliOperationEnvelope.serializer(),
    CliOperationEnvelope(
        ok = false,
        error = CliOperationFailure(
            code = code,
            message = message,
            phase = phase,
            outcome = outcome,
            rootAgentId = rootAgentId,
            agentId = agentId,
            parentAgentId = parentAgentId,
        ),
    ),
    status = status,
    exitCode = 1,
)

private fun mapSessionSpawnRejection(reason: SessionSpawnRejection): CliOperationRejected = when (reason) {
    SessionSpawnRejection.InvalidSource -> CliOperationRejected("invalid_source", "The calling Agent is not live on the selected backend.")
    SessionSpawnRejection.InvalidDirectory -> CliOperationRejected("invalid_directory", "The working directory is not a valid directory.")
    SessionSpawnRejection.InvalidConfiguration -> CliOperationRejected("invalid_configuration", "The requested model or runner configuration is invalid.")
    SessionSpawnRejection.EnvironmentRequired -> CliOperationRejected("environment_required", "An online execution environment is required.")
    SessionSpawnRejection.UnknownEnvironment -> CliOperationRejected("unknown_environment", "The selected environment is not registered.")
    SessionSpawnRejection.EnvironmentOffline -> CliOperationRejected("environment_offline", "The selected environment is offline.")
    SessionSpawnRejection.EnvironmentRevoked -> CliOperationRejected("environment_revoked", "The selected environment has been revoked.")
    SessionSpawnRejection.ProviderUnavailable -> CliOperationRejected("provider_unavailable", "No usable provider matches the request.")
}

private fun mapSubagentSpawnRejection(reason: SubagentSpawnRejection): CliOperationRejected = when (reason) {
    SubagentSpawnRejection.InvalidSource -> CliOperationRejected("invalid_source", "The calling Agent is not live on the selected backend.")
    SubagentSpawnRejection.CreationRejected -> CliOperationRejected("creation_rejected", "The calling Agent's settings do not allow creating children.")
    SubagentSpawnRejection.InvalidDirectory -> CliOperationRejected("invalid_directory", "The child's working directory is not a valid directory.")
    SubagentSpawnRejection.InvalidConfiguration -> CliOperationRejected("invalid_configuration", "The child's name or model configuration is invalid.")
    SubagentSpawnRejection.ProviderUnavailable -> CliOperationRejected("provider_unavailable", "No usable Responses provider matches the request.")
    SubagentSpawnRejection.InvalidMessage -> CliOperationRejected("invalid_message", "A nonblank task is required.")
    SubagentSpawnRejection.UnknownEnvironment -> CliOperationRejected("unknown_environment", "The selected daemon is not registered.")
    SubagentSpawnRejection.EnvironmentOffline -> CliOperationRejected("environment_offline", "The selected daemon is offline.")
    SubagentSpawnRejection.EnvironmentRevoked -> CliOperationRejected("environment_revoked", "The selected daemon has been revoked.")
}

internal fun canBeUnqualifiedCwd(raw: String): Boolean {
    val colon = raw.indexOf(':')
    if (colon < 0 || raw.take(colon).any { it == '/' || it == '\\' }) return true
    val firstPathChar = raw.getOrNull(2)
    return colon == 1 && raw[0].isLetter() && (firstPathChar == '/' || firstPathChar == '\\')
}

internal fun isTombstoneEnvironment(descriptor: EnvironmentDescriptor): Boolean =
    descriptor.status == EnvironmentStatus.Revoked && descriptor.displayName == descriptor.environmentId.value

internal fun EnvironmentStatus.wireName(): String = when (this) {
    EnvironmentStatus.Online -> "online"
    EnvironmentStatus.Offline -> "offline"
    EnvironmentStatus.Revoked -> "revoked"
}

internal fun projectCliEnvironments(environments: List<EnvironmentDescriptor>): List<CliEnvironmentListRow> {
    val publicNames = environments.map { env ->
        if (isTombstoneEnvironment(env) || env.displayName.isBlank()) null else env.displayName
    }
    val counts = publicNames.filterNotNull().groupingBy { it }.eachCount()
    return environments.mapIndexed { index, env ->
        val publicName = publicNames[index]
        val reason = when {
            publicName == null -> "name_unavailable"
            !isCwdEnvironmentName(publicName) -> "name_contains_colon"
            (counts[publicName] ?: 0) > 1 -> "ambiguous_name"
            else -> null
        }
        CliEnvironmentListRow(
            envName = publicName,
            status = env.status.wireName(),
            cwdUnusableReason = reason,
        )
    }
}

internal fun resolveMutableEnvironmentByName(
    environments: List<EnvironmentDescriptor>,
    requestedName: String,
): EnvironmentDescriptor {
    val active = environments.filter { !isTombstoneEnvironment(it) && it.status != EnvironmentStatus.Revoked }
    val matches = active.filter { it.displayName == requestedName }
    return when {
        matches.isEmpty() -> throw CliOperationRejected(
            "unknown_environment",
            "Unknown execution environment '$requestedName'. Run `kodex environment list` to inspect available environments.",
        )
        matches.size > 1 -> throw CliOperationRejected(
            "ambiguous_environment",
            "Environment name '$requestedName' matches multiple environments; rename or remove duplicates in Settings first.",
        )
        else -> matches.single()
    }
}

private fun resolveNamedSpawnCwd(
    cwd: QualifiedCwd,
    inventory: List<EnvironmentDescriptor>,
    allowUnqualified: Boolean,
): AgentCwd? = when (val match = inventory.filterNot(::isTombstoneEnvironment)
    .matchCwdEnvironment(cwd.environmentName, EnvironmentDescriptor::displayName)) {
    CwdEnvironmentMatch.Unknown -> if (allowUnqualified) null else throw CliOperationRejected(
        "unknown_environment",
        "No environment is registered with that exact name. Run `kodex environment list` to view available environments.",
    )
    CwdEnvironmentMatch.Ambiguous -> throw CliOperationRejected(
        "ambiguous_environment",
        "Multiple registered environments share that name.",
    )
    is CwdEnvironmentMatch.Unique -> when (match.environment.status) {
        EnvironmentStatus.Online -> AgentCwd(match.environment.environmentId.value, cwd.path)
        EnvironmentStatus.Offline -> throw CliOperationRejected(
            "environment_offline",
            "The selected environment is offline. Start it or choose another online environment via `kodex environment list`.",
        )
        EnvironmentStatus.Revoked -> throw CliOperationRejected(
            "environment_revoked",
            "The selected environment has been revoked. Choose another online environment via `kodex environment list`.",
        )
    }
}
