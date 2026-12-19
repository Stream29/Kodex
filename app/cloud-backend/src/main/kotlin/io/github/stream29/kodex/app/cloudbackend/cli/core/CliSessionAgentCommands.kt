@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.stream29.kodex.auth.CallerIdentity

import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.cli.contract.CliAskAddress
import io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.contract.formatZonedCron
import io.github.stream29.kodex.agentschedule.contract.parseZonedCron
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.env.protocol.CwdEnvironmentMatch
import io.github.stream29.kodex.env.protocol.QualifiedCwd
import io.github.stream29.kodex.env.protocol.isCwdEnvironmentName
import io.github.stream29.kodex.env.protocol.matchCwdEnvironment
import io.github.stream29.kodex.env.protocol.parseQualifiedCwd
import io.github.stream29.kodex.cli.contract.CliContract
import io.github.stream29.kodex.cli.contract.CliNamespace
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.normalizeEffort
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortSerializer
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchQuery
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnStage
import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
import io.github.stream29.kodex.utils.rpcexception.SessionHasSchedules
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.time.Instant

internal fun CliHandlers.registerCoreSessionAndAgentCommands(backend: CliCoreBackend) {
    registerToolCommands(backend)
    registerEnvironmentCommands(backend)
    registerTerminalCommands(backend)
    registerAskCommands(backend)
    registerScheduleCommands(backend)
    registerSessionCommands(backend)
    registerAgentCommands(backend)
    registerSearchCommands(backend)
}

private fun CliHandlers.registerToolCommands(backend: CliCoreBackend) {
    command(CliCommandId.ToolList) { args ->
        args.operands(0)
        val lines = buildList {
            CliContract.staticCommands.asSequence()
                .filter { it.id.namespace == CliNamespace.RemoteStatic }
                .sortedBy { it.id.path.joinToString(" ") }
                .forEach { add("kodex ${it.id.path.joinToString(" ")}\t${it.summary}") }
            backend.discoverCliMcpCommands().forEach { add("kodex ${it.name}\t${it.summary}") }
        }
        CliResult.Text(if (lines.isEmpty()) "" else lines.joinToString("\n", postfix = "\n"))
    }
}

private fun CliHandlers.registerEnvironmentCommands(backend: CliCoreBackend) {

    command(CliCommandId.EnvironmentList) { args ->
        args.operands(0)
        val rows = projectCliEnvironments(backend.getEnvironments())
        cliJson(ListSerializer(CliEnvironmentListRow.serializer()), rows)
    }

    command(CliCommandId.EnvironmentConnect) { args ->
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

    command(CliCommandId.EnvironmentRename) { args ->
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

    command(CliCommandId.EnvironmentRemove) { args ->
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

private fun CliHandlers.registerTerminalCommands(backend: CliCoreBackend) {

    command(CliCommandId.TerminalSpawn) { args ->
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

    command(CliCommandId.TerminalList) { args ->
        args.operands(0)
        val terminals = backend.listEnvironmentTerminals(args.option("--env"))
        cliJson(ListSerializer(EnvironmentTerminalSummary.serializer()), terminals)
    }

    command(CliCommandId.TerminalDetails) { args ->
        args.operands(1)
        val ref = parseTerminalRef(args.operand(0, "terminal-id"))
        cliJson(EnvironmentTerminalDetails.serializer(), backend.getEnvironmentTerminalDetails(ref))
    }

    command(CliCommandId.TerminalRead) { args ->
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

    command(CliCommandId.TerminalWrite) { args ->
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

    command(CliCommandId.TerminalKill) { args ->
        args.operands(1)
        val ref = parseTerminalRef(args.operand(0, "terminal-id"))
        backend.killEnvironmentTerminal(host, ref)
        cliJson(CliEnvironmentTerminalKillOutput.serializer(), CliEnvironmentTerminalKillOutput(ref = ref, terminated = true))
    }
}

private fun CliHandlers.registerAskCommands(backend: CliCoreBackend) {

    command(CliCommandId.AskCreate) { args ->
        args.operands(0)
        val target = agentOrDefaultTarget(args)
        val payload = requireJsonObject(args)
        val parsed = decodeStrictJson(RequestUserInputArgs.serializer(), payload, "Invalid AskUser question JSON.")
        val (created, epoch) = backend.createAskUserWithEpoch(target, parsed, AskUserDeliveryMode.SteerTurn)
        cliJson(projectAskUserEntryJson(target, created, epoch))
    }

    command(CliCommandId.AskList) { args ->
        args.operands(0)
        val entries = backend.listAskUsers(args.option("--agent")?.let { args.requiredAgentId() })
        cliJson(JsonArray(entries.map { projectAskUserEntryJson(it.agentId, it.entry, it.epoch) }))
    }

    command(CliCommandId.AskGet) { args ->
        args.operands(1)
        val (target, askId) = parseAskAddress(args.operand(0, "ask-id"))
        val (entry, epoch) = backend.readAskUserAtCurrentEpoch(target, askId)
            ?: rejectBusiness(BusinessErrorCode.ASK_NOT_FOUND)
        cliJson(projectAskUserEntryJson(target, entry, epoch))
    }

    command(CliCommandId.AskAnswer) { args ->
        args.operands(1)
        val (target, askId) = parseAskAddress(args.operand(0, "ask-id"))
        val rawEpoch = args.option("--expected-epoch") ?: cliUsage("Missing required --expected-epoch.")
        val expectedEpochValue = rawEpoch.toLongOrNull()?.takeIf { it >= 0L }
            ?: cliUsage("--expected-epoch must be a non-negative integer.")
        val expectedEpoch = RevertClock(expectedEpochValue)
        val payload = requireJsonObject(args)
        val response = decodeStrictJson(RequestUserInputResponse.serializer(), payload, "Invalid AskUser answer JSON.")
        executeSessionAgentEnvelope(agentId = target, initialPhase = "answer") {
            val answered = backend.submitAskUserAnswer(target, askId, expectedEpoch, response)
            val resolvedEventId = answered.answer?.resolvedEpoch?.let {
                DynamicEventId.Resolved(target, it, answered.askId).encode()
            }
            buildJsonObject {
                put("agent_id", target.value)
                put("ask_id", CliAskAddress(target.value, answered.askId.value).toString())
                put("expected_epoch", expectedEpoch.value)
                if (resolvedEventId == null) put("resolved_event_id", JsonNull) else put("resolved_event_id", resolvedEventId)
                put("entry", projectAskUserEntryJson(target, answered, expectedEpoch))
            }
        }
    }
}

private fun projectAskUserEntryJson(
    agentId: AgentId,
    entry: AskUserEntry,
    currentRevertClock: RevertClock,
): JsonObject {
    val base = CliJson.encodeToJsonElement(AskUserEntry.serializer(), entry).jsonObject
    val resolvedEventId: String? = when {
        entry.isPending -> DynamicEventId.Resolved(agentId, currentRevertClock, entry.askId).encode()
        entry.answer != null -> entry.answer?.resolvedEpoch?.let {
            DynamicEventId.Resolved(agentId, it, entry.askId).encode()
        }
        entry.cancelled != null -> entry.cancelled?.resolvedEpoch?.let {
            DynamicEventId.Resolved(agentId, it, entry.askId).encode()
        }
        else -> null
    }
    return buildJsonObject {
        for ((key, value) in base) put(key, value)
        put("ask_id", CliAskAddress(agentId.value, entry.askId.value).toString())
        put("expected_epoch", currentRevertClock.value)
        if (resolvedEventId != null) put("resolved_event_id", resolvedEventId) else put("resolved_event_id", JsonNull)
    }
}

private fun CliHandlers.registerScheduleCommands(backend: CliCoreBackend) {

    command(CliCommandId.ScheduleCreate) { args ->
        args.operands(0)
        val description = args.scheduleDescription() ?: cliUsage("Missing required --description.")
        val message = args.scheduleMessage() ?: cliUsage("Specify --message or --stdin.")
        val trigger = parseScheduleTrigger(args) ?: cliUsage("Specify --delay-seconds, --at or --cron.")
        val target = agentOrDefaultTarget(args)
        val created = withRootScheduleTarget(target) {
            backend.createSchedule(target, trigger, description, message)
        }
        cliJson(ScheduleRecord.serializer(), created)
    }

    command(CliCommandId.ScheduleList) { args ->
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

    command(CliCommandId.ScheduleUpdate) { args ->
        args.operands(1)
        val scheduleId = args.operand(0, "schedule-id").toLongOrNull() ?: cliUsage("Invalid schedule-id.")
        val description = args.scheduleDescription()
        val message = args.scheduleMessage()
        val enabled = args.option("--enabled")?.let {
            it.toBooleanStrictOrNull() ?: cliUsage("--enabled must be true or false.")
        }
        val trigger = parseScheduleTrigger(args)
        if (description == null && message == null && enabled == null && trigger == null) {
            cliUsage("Specify --description, --message, --stdin, --enabled or a trigger.")
        }
        cliJson(ScheduleRecord.serializer(), backend.updateSchedule(scheduleId, trigger, description, message, enabled))
    }

    command(CliCommandId.ScheduleDelete) { args ->
        args.operands(1)
        val scheduleId = args.operand(0, "schedule-id").toLongOrNull() ?: cliUsage("Invalid schedule-id.")
        val deleted = backend.deleteSchedule(scheduleId)
        if (!deleted) rejectBusiness(BusinessErrorCode.SCHEDULE_NOT_FOUND)
        cliJson(CliScheduleDeleteOutput.serializer(), CliScheduleDeleteOutput(scheduleId = scheduleId, deleted = true))
    }
}

private fun CliHandlers.registerSearchCommands(backend: CliCoreBackend) {
    command(CliCommandId.Search) { args ->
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

internal data class ParsedSpawnArgs(
    val cwd: String?,
    val providerId: String?,
    val acpClientConfigId: String?,
    val acpConfigOverrides: List<Pair<String, String>>,
    val model: OpenAiModelId?,
    val reasoningEffort: ReasoningEffort?,
    val serviceTier: ServiceTier?,
) {
    val hasProviderOptions: Boolean
        get() = providerId != null || model != null || reasoningEffort != null || serviceTier != null
    val hasAcpOptions: Boolean
        get() = acpClientConfigId != null || acpConfigOverrides.isNotEmpty()
}

internal fun parseSpawnArguments(args: CliArguments): ParsedSpawnArgs {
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
        // Reject values unknown to every protocol, retaining the original spelling until selection.
        if (OpenAiResponsesProtocol.entries.none { it.normalizeEffort(decoded) is ReasoningEffort.Known }) {
            cliUsage("Invalid --reasoning-effort '$raw'.")
        }
        decoded
    }
    val tier = args.option("--service-tier")?.let { raw ->
        ServiceTier.entries.firstOrNull { it.requestValue == raw } ?: cliUsage("Invalid --service-tier '$raw'.")
    }
    val parsed = ParsedSpawnArgs(cwd, providerId, acpClientId, acpOverrides, model, effort, tier)
    if (parsed.hasProviderOptions && parsed.hasAcpOptions) {
        cliUsage(
            "Provider and model options (--provider, --model, --reasoning-effort, --service-tier) " +
                "cannot be used with ACP options (--acp-client, --acp-config).",
        )
    }
    return parsed
}

internal suspend fun foldSpawnOptions(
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
    if (!spawn.hasProviderOptions && !spawn.hasAcpOptions) return cwd to null

    setPhase("resolve_configuration")
    suspend fun baseProvider(): AgentProviderSelection =
        if (source == null) loadDefaults().providerConfig else when (val config = loadCaller(source).runner.providerConfig) {
            is AgentProviderConfig.Responses -> config.toSelection()
            is AgentProviderConfig.Gemini -> config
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
        val inherited = baseProvider()
        val base = if (inherited is AgentProviderConfig.Acp) loadDefaults().providerConfig else inherited
        val providerId = spawn.providerId ?: when (base) {
            is AgentProviderConfig.Acp -> null
            is AgentProviderConfig.Gemini -> base.providerId
            is AgentProviderSelection.Responses -> base.providerId
        }
        val entry = backend.getProviderCatalogs().firstOrNull {
            val matches = if (providerId != null) it.provider.id == providerId
                else base !is AgentProviderSelection.Responses || it.provider.protocol.responsesProtocol != null
            matches && ProviderCapability.Llm in it.provider.capabilities
        } ?: throw CliOperationRejected(
            "provider_unavailable",
            providerId?.let { "Provider '$it' is unavailable or has LLM disabled." }
                ?: "No matching LLM provider is available.",
        )
        if (entry.provider.protocol == ProviderProtocol.GeminiInteractions) {
            if (spawn.reasoningEffort != null || spawn.serviceTier != null) {
                throw CliOperationRejected(
                    "invalid_configuration",
                    "Gemini Interactions does not support --reasoning-effort or --service-tier.",
                )
            }
            val inheritedModel = (base as? AgentProviderConfig.Gemini)
                ?.takeIf { it.providerId == entry.provider.id }?.model
            entry.chooseGemini(spawn.model ?: inheritedModel)
                ?: throw CliOperationRejected("invalid_configuration", "Unsupported model for '${entry.provider.id}'.")
        } else {
            entry.chooseResponses(base as? AgentProviderSelection.Responses, spawn.model, spawn.reasoningEffort, spawn.serviceTier)
                ?: throw CliOperationRejected("invalid_configuration", "Unsupported model, reasoning effort or service tier for '${entry.provider.id}'.")
        }
    }
    return cwd to provider
}

internal fun CliContext.callerSourceOrNull(): SessionSpawnSource? = when (identity) {
    is CallerIdentity.AgentCli -> SessionSpawnSource(identity.host.agentId, identity.host.invocationId)
    is CallerIdentity.OperatorBearer -> {
        val id = agentId
        val inv = invocationId
        if (id != null && inv != null) SessionSpawnSource(AgentId(id), inv) else null
    }
}

internal fun parseTerminalRef(raw: String): EnvironmentTerminalRef =
    runCatching { EnvironmentTerminalRef(raw) }
        .getOrElse { cliUsage("Invalid terminal-id '$raw': expected AGENT:LOCAL, cli:LOCAL, or an existing opaque reference.") }

internal fun parseAskAddress(raw: String): Pair<AgentId, AskId> {
    val address = CliAskAddress.parse(raw) ?: cliUsage("ASK-ID must have the form AGENT:LOCAL.")
    return AgentId(address.agent) to AskId(address.local)
}

private fun CliArguments.scheduleDescription(): String? = option("--description")?.also {
    if (it.isBlank()) cliUsage("--description must not be blank.")
}

private fun CliArguments.scheduleMessage(): String? = textInput(required = false)?.also {
    if (it.isBlank()) cliUsage("Schedule message must not be blank.")
}

private fun parseScheduleTrigger(args: CliArguments): ScheduleTriggerSpec? {
    val delayRaw = args.option("--delay-seconds")
    val atRaw = args.option("--at")
    val cronRaw = args.option("--cron")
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
        cronRaw != null -> {
            val parsed = try {
                parseZonedCron(cronRaw)
            } catch (invalid: IllegalArgumentException) {
                cliUsage("Invalid --cron: ${invalid.message}")
            }
            ScheduleTriggerSpec.Cron(formatZonedCron(parsed.zoneId, parsed.cron.value))
        }
        else -> null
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

private suspend inline fun <T> withRootScheduleTarget(agentId: AgentId, call: () -> T): T = try {
    call()
} catch (failure: IllegalArgumentException) {
    if (generateSequence<Throwable>(failure) { it.cause }.any { it is NonRootScheduleTargetException }) {
        rejectBusiness(BusinessErrorCode.INVALID_SCHEDULE)
    }
    throw failure
}

internal class CliSubagentPartialException(val partial: SubagentSpawnResult.Partial) : Exception()

internal class SessionAgentOperation(var phase: String, var rootAgentId: AgentId?)

internal suspend fun executeSessionAgentEnvelope(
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
    } catch (rejected: AgentOperationRejected) {
        operationFailure(
            rejected.code.name.lowercase(),
            rejected.message ?: "Operation rejected (${rejected.code.name}).",
            phase,
            CliOperationOutcome.Rejected,
            agentId,
            rootAgentId,
            status = HttpStatusCode.fromValue(rejected.code.status),
        )
    } catch (_: AgentNotActive) {
        operationFailure("agent_not_active", "The target Agent is not active.", phase, CliOperationOutcome.Rejected, agentId, rootAgentId)
    } catch (_: SessionHasRunningSubagents) {
        operationFailure("running_subagents", "The Session still has running subagents.", phase, CliOperationOutcome.Rejected, agentId, rootAgentId)
    } catch (_: SessionHasSchedules) {
        operationFailure(
            "session_has_schedules",
            "The Session still has active schedules.",
            phase,
            CliOperationOutcome.Rejected,
            agentId,
            rootAgentId,
            status = HttpStatusCode.Conflict,
        )
    } catch (ask: AskAnswerRejected) {
        val (code, msg, status) = when {
            ask.alreadyAnswered -> Triple("already_answered", "The question has already been answered.", HttpStatusCode.Conflict)
            ask.alreadyCancelled -> Triple("already_cancelled", "The question has already been cancelled.", HttpStatusCode.Conflict)
            else -> Triple("ask_not_found", "The question does not exist on the target Agent.", HttpStatusCode.NotFound)
        }
        operationFailure(code, msg, phase, CliOperationOutcome.Rejected, agentId, rootAgentId, status = status)
    } catch (_: AskUserAlreadyAnswered) {
        operationFailure("already_answered", "The question has already been answered.", phase, CliOperationOutcome.Rejected, agentId, rootAgentId, status = HttpStatusCode.Conflict)
    } catch (_: AskUserAlreadyCancelled) {
        operationFailure("already_cancelled", "The question has already been cancelled.", phase, CliOperationOutcome.Rejected, agentId, rootAgentId, status = HttpStatusCode.Conflict)
    } catch (_: AskUserEntryNotFound) {
        operationFailure("ask_not_found", "The question does not exist on the target Agent.", phase, CliOperationOutcome.Rejected, agentId, rootAgentId, status = HttpStatusCode.NotFound)
    } catch (_: RevertClockMismatchException) {
        operationFailure(
            "revert_clock_mismatch",
            "The Agent timeline changed. Run `kodex agent status --agent $agentId` to check the current revert_clock.",
            phase,
            CliOperationOutcome.Rejected,
            agentId,
            rootAgentId,
            status = HttpStatusCode.Conflict,
        )
    } catch (eventFailure: DynamicEventException) {
        if (eventFailure.code == DynamicEventErrorCode.GenerationExhausted) {
            operationFailure(
                "generation_exhausted",
                eventFailure.message ?: "Generation counter exhausted.",
                phase,
                CliOperationOutcome.Rejected,
                agentId,
                rootAgentId,
                status = HttpStatusCode.Conflict,
            )
        } else {
            throw eventFailure
        }
    } catch (business: BusinessRejected) {
        if (!submittingToCreatedRoot() &&
            (business.code == BusinessErrorCode.FORBIDDEN || business.code == BusinessErrorCode.UNAUTHENTICATED)
        ) {
            throw business
        }
        operationFailure(
            business.code.name.lowercase(),
            formatCliBusinessDiagnostic(business) ?: "Operation rejected (${business.code.name}).",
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

internal fun mapSessionSpawnRejection(reason: SessionSpawnRejection): CliOperationRejected = when (reason) {
    SessionSpawnRejection.InvalidSource -> CliOperationRejected("invalid_source", "The calling Agent is not live on the selected backend.")
    SessionSpawnRejection.InvalidDirectory -> CliOperationRejected("invalid_directory", "The working directory is not a valid directory.")
    SessionSpawnRejection.InvalidConfiguration -> CliOperationRejected("invalid_configuration", "The requested model or runner configuration is invalid.")
    SessionSpawnRejection.EnvironmentRequired -> CliOperationRejected("environment_required", "An online execution environment is required.")
    SessionSpawnRejection.UnknownEnvironment -> CliOperationRejected("unknown_environment", "The selected environment is not registered.")
    SessionSpawnRejection.EnvironmentOffline -> CliOperationRejected("environment_offline", "The selected environment is offline.")
    SessionSpawnRejection.EnvironmentRevoked -> CliOperationRejected("environment_revoked", "The selected environment has been revoked.")
    SessionSpawnRejection.ProviderUnavailable -> CliOperationRejected("provider_unavailable", "No usable provider matches the request.")
}

internal fun mapSubagentSpawnRejection(reason: SubagentSpawnRejection): CliOperationRejected = when (reason) {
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
