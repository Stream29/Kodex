@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef

import io.github.stream29.kodex.agentschedule.contract.*
import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.agentsession.CreationConditions
import io.github.stream29.kodex.agentsession.CreationDefaults
import io.github.stream29.kodex.agentsession.CreationFacts
import io.github.stream29.kodex.agentsession.CreationRunner
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentturn.contract.GeminiReasoningEffortChange
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.auth.CallerIdentity
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.normalizeRejection
import io.github.stream29.kodex.backend.http.toBusinessRejected
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.cli.server.contract.CliAskAddress
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.usage.contract.CliScope
import io.github.stream29.kodex.cli.server.contract.CliContract
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.cli.server.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.server.contract.formatCliArg
import io.github.stream29.kodex.cli.server.contract.parseKeyValuePair
import io.github.stream29.kodex.cli.server.contract.singleLineCliSummary
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.*
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import io.ktor.http.HttpStatusCode
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*

public fun CliHandlers.registerCoreSessionAndAgentCommands(backend: CliCoreBackend): Unit {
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
    command(CliCommandId.ToolList) {
        val lines = buildList {
            CliContract.staticCommands.forEach {
                add("kodex ${it.id.path.joinToString(" ", transform = ::formatCliArg)}\t${it.summary.singleLineCliSummary()}")
            }
            backend.discoverCliMcpCommands().forEach {
                add("kodex ${formatCliArg(it.name)}\t${it.summary.singleLineCliSummary()}")
            }
        }
        CliResult.Text(if (lines.isEmpty()) "" else lines.joinToString("\n", postfix = "\n"))
    }
}

private fun CliHandlers.registerEnvironmentCommands(backend: CliCoreBackend) {

    command(CliCommandId.EnvironmentList) {
        val rows = projectCliEnvironments(backend.getEnvironments())
        cliJson(ListSerializer(CliEnvironmentListRow.serializer()), rows)
    }

    command(CliCommandId.EnvironmentConnect) { args ->
        val displayName = args.option("--name")?.let { raw ->
            try {
                requireNotNull(normalizeOptionalEnvironmentDisplayName(raw))
            } catch (invalid: IllegalArgumentException) {
                cliUsage(invalid.message ?: "Invalid environment name.")
            }
        }
        val issued = backend.createEnvironmentConnectCommand(
            EnvironmentConnectRequest(displayName = displayName, foreground = args.flag("--foreground"), scope = args.writeScope),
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
        val currentName = args.positionals[0].also { if (it.isBlank()) cliUsage("Environment name must not be blank.") }
        val newName = try {
            requireNotNull(normalizeOptionalEnvironmentDisplayName(args.positionals[1]))
        } catch (invalid: IllegalArgumentException) {
            cliUsage(invalid.message ?: "Invalid environment name.")
        }
        val target = try {
            resolveEnvironmentByName(backend.getEnvironments(), currentName)
        } catch (rejected: CliOperationRejected) {
            return@command operationFailure(rejected.code, rejected.diagnostic, "resolve_environment", CliOperationOutcome.Rejected)
        }
        val updated = backend.renameEnvironment(target.environmentId, newName, args.writeScope)
        cliJson(
            CliEnvironmentRenameOutput.serializer(),
            CliEnvironmentRenameOutput(envName = updated.displayName, status = updated.status.wireName()),
        )
    }

    command(CliCommandId.EnvironmentRemove) { args ->
        val targetName = args.positionals.single().also { if (it.isBlank()) cliUsage("Environment name must not be blank.") }
        val target = try {
            resolveEnvironmentByName(backend.getEnvironments(), targetName)
        } catch (rejected: CliOperationRejected) {
            return@command operationFailure(rejected.code, rejected.diagnostic, "resolve_environment", CliOperationOutcome.Rejected)
        }
        val removed = backend.revokeEnvironment(target.environmentId, args.writeScope)
        cliJson(
            CliEnvironmentRemoveOutput.serializer(),
            CliEnvironmentRemoveOutput(envName = target.displayName, removed = removed),
        )
    }

    command(CliCommandId.EnvironmentTransferScope) { args ->
        val targetName = args.positionals.single().also { if (it.isBlank()) cliUsage("Environment name must not be blank.") }
        val targetScope = CliScope.parse(args.option("--target-scope"), settingsRead = false)?.owner
            ?: cliUsage("--target-scope must be user or tenant.")
        val target = try {
            resolveEnvironmentByName(backend.getEnvironments(), targetName)
        } catch (rejected: CliOperationRejected) {
            return@command operationFailure(rejected.code, rejected.diagnostic, "resolve_environment", CliOperationOutcome.Rejected)
        }
        val ref = ResourceRef.Environment(target.environmentId)
        val owner = backend.transferResourceScope(ref, targetScope)
        cliJson(CliResourceScopeTransferOutput.serializer(), CliResourceScopeTransferOutput(ref, owner))
    }
}

private fun CliHandlers.registerTerminalCommands(backend: CliCoreBackend) {

    command(CliCommandId.TerminalSpawn) { args ->
        val parsed = args.requireParsed<ParsedStaticArgs.TerminalSpawn>()
        val command = args.positionals.firstOrNull() ?: checkNotNull(args.readFile())
        if (command.isBlank()) cliUsage("Command must not be blank.")
        val result = backend.spawnEnvironmentTerminal(
            host,
            EnvironmentTerminalSpawnRequest(
                environmentName = args.option("--env"),
                command = command,
                cwd = args.option("--cwd") ?: "~",
                shell = args.option("--shell"),
                timeoutSeconds = parsed.timeoutSeconds,
                maxOutputTokens = parsed.maxOutputTokens,
                tty = !args.flag("--no-tty"),
                login = !args.flag("--no-login"),
                ttlSeconds = parsed.ttlSeconds,
                notifyOnExit = !args.flag("--no-notify"),
            ),
        )
        cliJson(EnvironmentTerminalOutputResult.serializer(), result)
    }

    command(CliCommandId.TerminalList) { args ->
        val terminals = backend.listEnvironmentTerminals(args.option("--env"))
        cliJson(ListSerializer(EnvironmentTerminalSummary.serializer()), terminals)
    }

    command(CliCommandId.TerminalDetails) { args ->
        val ref = parseTerminalRef(args.positionals.single())
        cliJson(EnvironmentTerminalDetails.serializer(), backend.getEnvironmentTerminalDetails(ref))
    }

    command(CliCommandId.TerminalRead) { args ->
        val ref = parseTerminalRef(args.positionals.single())
        val offset = args.parseTerminalOffset()
        val limit = args.option("--limit")?.let {
            it.toUIntOrNull() ?: cliUsage("Invalid --limit value.")
        } ?: UInt.MAX_VALUE
        val slice = backend.readEnvironmentTerminalOutput(ref, offset, limit)
        CliResult.Text(slice.renderedBytes().decodeToString())
    }

    command(CliCommandId.TerminalWrite) { args ->
        val ref = parseTerminalRef(args.positionals[0])
        val chars = args.positionals.getOrNull(1)
        val closeInput = args.flag("--eof")
        val text = chars ?: args.readFile() ?: ""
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
        val ref = parseTerminalRef(args.positionals.single())
        backend.killEnvironmentTerminal(host, ref)
        cliJson(CliEnvironmentTerminalKillOutput.serializer(), CliEnvironmentTerminalKillOutput(ref = ref, terminated = true))
    }
}

private fun CliHandlers.registerAskCommands(backend: CliCoreBackend) {

    command(CliCommandId.AskCreate) { args ->
        val target = agentOrDefaultTarget(args)
        if (host != null && target != host.agentId) {
            rejectBusiness(
                BusinessErrorCode.FORBIDDEN,
                "An Agent may only create questions for itself; users may only target a root Agent.",
            )
        }
        val payload = requireJsonObject(args)
        val parsed = decodeStrictJson(RequestUserInputArgs.serializer(), payload, "Invalid AskUser question JSON.")
        val (created, revertClock) = backend.createAskUserWithRevertClock(target, parsed, AskUserDeliveryMode.SteerTurn)
        cliJson(projectAskUserEntryJson(target, created, revertClock))
    }

    command(CliCommandId.AskList) { args ->
        val entries = backend.listAskUsers(args.explicitAgentId?.let(::AgentId))
        cliJson(JsonArray(entries.map { projectAskUserEntryJson(it.agentId, it.entry, it.revertClock) }))
    }

    command(CliCommandId.AskGet) { args ->
        val address = args.requireParsed<ParsedStaticArgs.Ask>().address
        val target = AgentId(address.agent)
        val askId = AskId(address.local)
        val (entry, revertClock) = backend.readAskUserAtCurrentRevertClock(target, askId)
            ?: rejectBusiness(BusinessErrorCode.ASK_UNAVAILABLE)
        cliJson(projectAskUserEntryJson(target, entry, revertClock))
    }

    command(CliCommandId.AskAnswer) { args ->
        val parsed = args.requireParsed<ParsedStaticArgs.Ask>()
        val target = AgentId(parsed.address.agent)
        val askId = AskId(parsed.address.local)
        val expectedRevertClock = parsed.expectedRevertClock?.let(::RevertClock)
        if (host != null && target == host.agentId) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN, "An Agent cannot answer its own question.")
        }
        val payload = requireJsonObject(args)
        val response = decodeStrictJson(RequestUserInputResponse.serializer(), payload, "Invalid AskUser answer JSON.")
        executeSessionAgentEnvelope(agentId = target, initialPhase = "answer") {
            val answered = backend.submitAskUserAnswer(target, askId, expectedRevertClock, response)
            val resolvedRevertClock = checkNotNull(answered.answer?.resolvedRevertClock)
            val entry = projectAskUserEntryJson(target, answered, resolvedRevertClock)
            buildJsonObject {
                put("agent_id", target.value)
                put("ask_id", entry.getValue("ask_id"))
                put("resolved_revert_clock", entry.getValue("revert_clock"))
                put("resolved_event_id", entry.getValue("resolved_event_id"))
                put("entry", entry)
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
    val eventClock = if (entry.isPending) currentRevertClock else entry.answer?.resolvedRevertClock
    val resolvedEventId = eventClock?.let {
        DynamicEventId.Resolved(agentId, it, entry.askId).encode()
    }
    return buildJsonObject {
        for ((key, value) in base) put(key, value)
        val answer = base["answer"] as? JsonObject
        answer?.get("resolved_epoch")?.let { clock ->
            put("answer", JsonObject(answer - "resolved_epoch" + ("resolved_revert_clock" to clock)))
        }
        put("ask_id", CliAskAddress(agentId.value, entry.askId.value).toString())
        put("revert_clock", currentRevertClock.value)
        if (resolvedEventId != null) put("resolved_event_id", resolvedEventId) else put("resolved_event_id", JsonNull)
    }
}

private fun CliHandlers.registerScheduleCommands(backend: CliCoreBackend) {

    command(CliCommandId.ScheduleCreate) { args ->
        val description = args.option("--description")!!
        val trigger = checkNotNull(parseScheduleTrigger(args, args.requireParsed<ParsedStaticArgs.Schedule>().cron))
        val target = agentOrDefaultTarget(args)
        val message = checkNotNull(args.scheduleMessage())
        val created = backend.createSchedule(target, trigger, description, message)
        cliJson(ScheduleRecord.serializer(), created)
    }

    command(CliCommandId.ScheduleList) { args ->
        val all = args.flag("--all")
        if (all) {
            val entries = backend.listAllSchedules().map {
                CliManagedScheduleEntry(it.record, it.record.agentId, it.sessionName, it.cwd, it.environmentId)
            }
            cliJson(ListSerializer(CliManagedScheduleEntry.serializer()), entries)
        } else {
            val target = agentOrDefaultTarget(args)
            val records = backend.listSchedules(target)
            cliJson(ListSerializer(ScheduleRecord.serializer()), records)
        }
    }

    command(CliCommandId.ScheduleUpdate) { args ->
        val scheduleId = args.positionals.single().toLongOrNull() ?: cliUsage("Invalid schedule-id.")
        val parsed = args.requireParsed<ParsedStaticArgs.Schedule>()
        val description = args.option("--description")
        val enabled = parsed.enabled
        val trigger = parseScheduleTrigger(args, parsed.cron)
        val message = args.scheduleMessage()
        cliJson(ScheduleRecord.serializer(), backend.updateSchedule(scheduleId, trigger, description, message, enabled))
    }

    command(CliCommandId.ScheduleDelete) { args ->
        val scheduleId = args.positionals.single().toLongOrNull() ?: cliUsage("Invalid schedule-id.")
        val deleted = backend.deleteSchedule(scheduleId)
        if (!deleted) rejectBusiness(BusinessErrorCode.SCHEDULE_NOT_FOUND)
        cliJson(CliScheduleDeleteOutput.serializer(), CliScheduleDeleteOutput(scheduleId = scheduleId, deleted = true))
    }
}

private fun CliHandlers.registerSearchCommands(backend: CliCoreBackend) {
    command(CliCommandId.Search) { args ->
        val queries = args.values("--query")
        val domains = args.values("--domain")
        val recencyError = "Recency days must be non-negative."
        val recency = args.option("--recency")?.let {
            it.toLongOrNull() ?: cliUsage(recencyError)
        }
        val target = optionalAgentTarget(args)
        val rawPayload = args.textInput("--json")
        val commands = if (rawPayload != null) {
            decodeStrictJson(SearchCommands.serializer(), rawPayload, "Invalid SearchCommands JSON.")
        } else {
            SearchCommands(searchQuery = queries.map { SearchQuery(q = it, recency = recency, domains = domains.ifEmpty { null }) })
        }
        commands.searchQuery?.forEach { query ->
            val days = query.recency
            if (days != null && days < 0L) cliUsage(recencyError)
        }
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
    val reasoningEffort: GeminiReasoningEffortChange?,
    val serviceTier: ServiceTier?,
) {
    val hasProviderOptions: Boolean
        get() = providerId != null || model != null || reasoningEffort != null || serviceTier != null
    val hasAcpOptions: Boolean
        get() = acpClientConfigId != null || acpConfigOverrides.isNotEmpty()
}

internal fun parseSpawnArguments(
    args: CliArguments,
    validatedAcpOverrides: List<Pair<String, String>>? = null,
): ParsedSpawnArgs {
    val cwd = args.option("--cwd")?.also { raw ->
        if (raw.isBlank()) cliUsage("Working directory must not be blank.")
        if ('\u0000' in raw) cliUsage("Working directory must not contain NUL bytes.")
        if (parseCliCwd(raw) == null) cliUsage(CLI_CWD_USAGE)
    }
    val providerId = args.option("--provider")?.trim()?.also {
        if (it.isEmpty()) cliUsage("Provider ID must not be blank.")
    }
    val acpClientId = args.option("--acp-client")?.trim()?.also {
        if (it.isEmpty()) cliUsage("ACP client profile ID must not be blank.")
    }
    val acpOverrides = validatedAcpOverrides ?: args.values("--acp-config").map(::parseKeyValueOption)
    val model = args.option("--model")?.let { raw ->
        if (raw.isBlank()) cliUsage("Model must not be blank.")
        OpenAiModelId(raw)
    }
    val effort = args.option("--reasoning-effort")?.let { raw ->
        if (raw == "default") return@let GeminiReasoningEffortChange.Clear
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
        GeminiReasoningEffortChange.Set(decoded)
    }
    val tier = args.option("--service-tier")?.let { raw ->
        ServiceTier.entries.firstOrNull { it.requestValue == raw } ?: cliUsage("Invalid --service-tier '$raw'.")
    }
    return ParsedSpawnArgs(cwd, providerId, acpClientId, acpOverrides, model, effort, tier)
}

internal data class FoldedSpawnOptions(
    val cwd: AgentCwd?,
    val provider: AgentProviderSelection?,
    val conditions: CreationConditions?,
)

private fun List<EnvironmentDescriptor>.onlyOnlineId(): String? =
    singleOrNull { it.status == EnvironmentStatus.Online }?.environmentId?.value

internal suspend fun foldSpawnOptions(
    backend: CliCoreBackend,
    spawn: ParsedSpawnArgs,
    source: SessionSpawnSource?,
    setPhase: (String) -> Unit,
): FoldedSpawnOptions {
    var environments: List<EnvironmentDescriptor>? = null
    suspend fun loadEnvironments(): List<EnvironmentDescriptor> =
        environments ?: backend.getEnvironments().also { environments = it }
    var defaults: CreationDefaults? = null
    suspend fun loadDefaults(): CreationDefaults =
        defaults ?: backend.getCreationDefaults().also { defaults = it }
    var caller: CreationFacts? = null
    suspend fun loadCaller(src: SessionSpawnSource): CreationFacts =
        caller ?: backend.readCreationFacts(src.agentId).also { caller = it }

    val cwd = spawn.cwd?.let { raw ->
        setPhase("resolve_environment")
        when (val resolved = resolveCliCwd(raw, ::loadEnvironments)) {
            null -> cliUsage(CLI_CWD_USAGE)
            is CliCwd.Collision -> throw CliOperationRejected("ambiguous_cwd", resolved.message)
            is CliCwd.Named -> resolveNamedSpawnCwd(resolved.cwd, resolved.match)
            is CliCwd.Path -> {
                val environmentId = if (source != null) {
                    loadCaller(source).cwd.environmentId
                } else {
                    loadDefaults().defaultEnvironmentId
                        ?: loadEnvironments().onlyOnlineId()
                        ?: throw CliOperationRejected(
                            "environment_required",
                            "An online Kodex daemon is required. Run `kodex environment list` and specify `--cwd :env:<env_name>:<path>`.",
                        )
                }
                AgentCwd(environmentId, resolved.path)
            }
        }
    }
    // Only a bare path could have loaded the caller or defaults before runner selection.
    val borrowedEnvironment = if (caller != null || defaults != null) cwd?.environmentId else null
    val usedOnlineFallback = borrowedEnvironment != null && defaults?.defaultEnvironmentId == null
    fun externalConditions(matches: ((CreationRunner) -> Boolean)? = null): CreationConditions =
        CreationConditions.forExternalRoot { current, visible ->
            if (borrowedEnvironment != null) {
                val expected = current.defaultEnvironmentId
                    ?: if (usedOnlineFallback) borrowedEnvironment else visible.onlyOnlineId()
                if (expected != borrowedEnvironment) return@forExternalRoot SessionSpawnRejection.InvalidDirectory
            }
            if (matches?.invoke(current.runner) == false) SessionSpawnRejection.InvalidConfiguration else null
        }
    if (!spawn.hasProviderOptions && !spawn.hasAcpOptions) {
        val conditions = when {
            borrowedEnvironment == null -> null
            source == null -> externalConditions()
            else -> CreationConditions(borrowedEnvironment)
        }
        return FoldedSpawnOptions(cwd, null, conditions)
    }

    setPhase("resolve_configuration")
    val original = source?.let { loadCaller(it).provider }
    val inherited = original?.asSpawnSelection() ?: loadDefaults().runner
    val fallback = if (!spawn.hasAcpOptions && inherited is CreationRunner.Selected && inherited.selection is AgentProviderConfig.Acp) {
        loadDefaults().runner
    } else null
    val catalogs = if (spawn.hasAcpOptions) emptyList() else backend.getProviderCatalogs()
    val automatic = backend.unboundResponsesMeansAutomatic
    val selected = selectSpawnProvider(spawn, inherited, fallback, catalogs, automatic)
    fun matchesSelection(current: CreationRunner, default: CreationRunner): Boolean = try {
        selectSpawnProvider(spawn, current, default, catalogs, automatic) == selected
    } catch (_: CliOperationRejected) {
        false
    }
    val conditions = if (original == null) {
        externalConditions { current -> matchesSelection(current, current) }
    } else {
        CreationConditions.forSource(borrowedEnvironment) { current, default ->
            current == original || matchesSelection(current.asSpawnSelection(), fallback ?: default)
        }
    }
    return FoldedSpawnOptions(cwd, selected, conditions)
}

private fun AgentProviderConfig.asSpawnSelection(): CreationRunner.Selected = CreationRunner.Selected(
    when (this) {
        is AgentProviderConfig.Responses -> toSelection()
        is AgentProviderConfig.Gemini -> this
        is AgentProviderConfig.Acp -> this
    },
)

private fun selectSpawnProvider(
    spawn: ParsedSpawnArgs,
    inherited: CreationRunner,
    fallback: CreationRunner?,
    catalogs: List<ProviderCatalogEntry>,
    unboundResponsesMeansAutomatic: Boolean,
): AgentProviderSelection {
    val inheritedAcp = (inherited as? CreationRunner.Selected)?.selection as? AgentProviderConfig.Acp
    return if (spawn.hasAcpOptions) {
        val base = inheritedAcp
        val clientId = spawn.acpClientConfigId ?: base?.clientConfigId ?: throw CliOperationRejected(
            "invalid_configuration",
            "--acp-config requires an inherited ACP profile or --acp-client.",
        )
        val overrides = base?.takeIf { it.clientConfigId == clientId }?.configOverrides.orEmpty()
        AgentProviderConfig.Acp(clientId, overrides + spawn.acpConfigOverrides.toMap())
    } else {
        val input = if (inheritedAcp != null) checkNotNull(fallback) else inherited
        val base = (input as? CreationRunner.Selected)?.selection
        val providerId = spawn.providerId ?: input.providerId
        val entry = catalogs.firstOrNull {
            val matches = when {
                providerId != null -> it.provider.id == providerId
                base is AgentProviderSelection.Responses ->
                    unboundResponsesMeansAutomatic && it.provider.protocol.responsesProtocol != null
                else -> true
            }
            matches && ProviderCapability.Llm in it.provider.capabilities
        } ?: throw CliOperationRejected(
            "provider_unavailable",
            providerId?.let { "Provider '$it' is unavailable or has LLM disabled." }
                ?: "No matching LLM provider is available.",
        )
        if (!entry.isLlmCatalogConnected) {
            throw CliOperationRejected(
                "provider_unavailable",
                "Provider '${entry.provider.id}' has no connected LLM catalog.",
            )
        }
        if (entry.provider.protocol == ProviderProtocol.GeminiInteractions &&
            (input !is CreationRunner.SharedResponses || spawn.providerId != null)
        ) {
            if (spawn.serviceTier != null) {
                throw CliOperationRejected(
                    "invalid_configuration",
                    "Gemini Interactions does not support --service-tier.",
                )
            }
            val inheritedGemini = (base as? AgentProviderConfig.Gemini)?.takeIf { it.providerId == entry.provider.id }
            val model = spawn.model ?: inheritedGemini?.model
            val effort = when (val option = spawn.reasoningEffort) {
                null -> inheritedGemini?.takeIf { it.model == model }?.reasoningEffort
                GeminiReasoningEffortChange.Clear -> null
                is GeminiReasoningEffortChange.Set -> option.value
            }
            entry.chooseGemini(model, effort) ?: throw CliOperationRejected(
                "invalid_configuration",
                "No matching Gemini model and reasoning effort. Check `kodex provider models list ${entry.provider.id}` and specify --model and a supported --reasoning-effort or default.",
            )
        } else {
            if (spawn.reasoningEffort == GeminiReasoningEffortChange.Clear) {
                throw CliOperationRejected("invalid_configuration", "--reasoning-effort default is only supported by Gemini Interactions.")
            }
            val old = (base as? AgentProviderSelection.Responses)?.let {
                if (providerId == null) it.copy(providerId = entry.provider.id) else it
            }
            val effort = (spawn.reasoningEffort as? GeminiReasoningEffortChange.Set)?.value
            val selected = when (input) {
                is CreationRunner.SharedResponses -> input.choose(entry, spawn.model, effort, spawn.serviceTier)
                is CreationRunner.Selected -> entry.chooseResponses(old, spawn.model, effort, spawn.serviceTier)
            }
            selected
                ?: throw CliOperationRejected(
                    "invalid_configuration",
                    "Ineligible or unsupported model, reasoning effort, or service tier for '${entry.provider.id}'. Check `kodex provider models list ${entry.provider.id}` for API/text capability and supported options (configured extra IDs are unverified; DeepSeek configured models also require --reasoning-effort).",
                )
        }
    }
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

internal fun CliArguments.parseTerminalOffset(): ULong = option("--offset")?.let {
    it.toULongOrNull() ?: cliUsage("Invalid --offset value.")
} ?: 0uL

private suspend fun CliArguments.scheduleMessage(): String? = textInput()?.also {
    if (it.isBlank()) cliUsage("Schedule message must not be blank.")
}

private fun parseScheduleTrigger(args: CliArguments, normalizedCron: String?): ScheduleTriggerSpec? {
    val delayRaw = args.option("--delay-seconds")
    val atRaw = args.option("--at")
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
        normalizedCron != null -> ScheduleTriggerSpec.Cron(normalizedCron)
        else -> null
    }
}

internal fun parseKeyValueOption(raw: String): Pair<String, String> =
    parseKeyValuePair(raw) ?: cliUsage("Expected KEY=VALUE with a nonblank key.")

internal suspend fun requireJsonObject(args: CliArguments): JsonObject {
    val element = checkNotNull(args.jsonInput())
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

internal class CliSubagentPartialException(val partial: SubagentSpawnResult.Partial) : Exception()

internal class SessionAgentOperation(var phase: String, var rootAgentId: AgentId?)

internal suspend fun CliContext.executeSessionAgentEnvelope(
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
    } catch (file: CliMediaFailure) {
        throw file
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
    } catch (failure: AgentOperationRejected) {
        val rejected = failure.toBusinessRejected()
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
    } catch (_: AskUserAlreadyAnswered) {
        operationFailure("already_answered", "The question has already been answered.", phase, CliOperationOutcome.Rejected, agentId, rootAgentId, status = HttpStatusCode.Conflict)
    } catch (_: AskUserUnavailable) {
        operationFailure("ask_unavailable", "Question unavailable.", phase, CliOperationOutcome.Rejected, agentId, rootAgentId, status = HttpStatusCode.NotFound)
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
    } catch (failure: Exception) {
        val business = failure.normalizeRejection() as? BusinessRejected ?: run {
            if (!submittingToCreatedRoot()) throw failure
            return@with operationFailure(
                "internal",
                "The Session was created, but submission could not be confirmed. Do not replay spawn.",
                phase,
                CliOperationOutcome.Failed,
                agentId,
                rootAgentId,
                status = HttpStatusCode.InternalServerError,
            )
        }
        if (!submittingToCreatedRoot() &&
            (business.code == BusinessErrorCode.FORBIDDEN || business.code == BusinessErrorCode.UNAUTHENTICATED)
        ) {
            throw business
        }
        operationFailure(
            business.code.name.lowercase(),
            formatCliBusinessDiagnostic(business, describe = describe) ?: "Operation rejected (${business.code.name}).",
            phase,
            CliOperationOutcome.Rejected,
            agentId,
            rootAgentId,
            status = HttpStatusCode.fromValue(business.code.status),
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

public const val CLI_CWD_USAGE: String =
    "Expected <env_name>:<path> or a path. To disambiguate, use :env:C:/repo or :path:C:/repo."

private data class CwdCandidates(val path: String?, val named: QualifiedCwd?)

private fun parseCliCwd(raw: String): CwdCandidates? {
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

public sealed interface CliCwd {
    public data class Path(public val path: String) : CliCwd
    public data class Named(public val cwd: QualifiedCwd, public val match: EnvironmentNameMatch) : CliCwd
    public class Collision(raw: String) : CliCwd {
        public val message: String =
            "Ambiguous --cwd '$raw'. Use ':env:$raw' to select the environment or ':path:$raw' to keep the whole path."
    }
}

/** Null denotes invalid syntax. Availability is checked by the command, not used to infer intent. */
public suspend fun resolveCliCwd(
    raw: String,
    loadEnvironments: suspend () -> List<EnvironmentDescriptor>,
): CliCwd? {
    val (path, named) = parseCliCwd(raw) ?: return null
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

public fun canBeUnqualifiedCwd(raw: String): Boolean {
    val colon = raw.indexOf(':')
    if (colon < 0 || raw.take(colon).any { it == '/' || it == '\\' }) return true
    val firstPathChar = raw.getOrNull(2)
    return colon == 1 && raw[0].isLetter() && (firstPathChar == '/' || firstPathChar == '\\')
}

internal fun EnvironmentStatus.wireName(): String = when (this) {
    EnvironmentStatus.Online -> "online"
    EnvironmentStatus.Offline -> "offline"
    EnvironmentStatus.Revoked -> "revoked"
}

internal fun projectCliEnvironments(environments: List<EnvironmentDescriptor>): List<CliEnvironmentListRow> {
    val activeCounts = environments
        .filter { it.status != EnvironmentStatus.Revoked && !isTombstoneEnvironment(it) && it.displayName.isNotBlank() }
        .groupingBy { it.displayName }
        .eachCount()
    return environments.map { env ->
        val publicName = if (isTombstoneEnvironment(env) || env.displayName.isBlank()) null else env.displayName
        val reason = when {
            publicName == null -> "name_unavailable"
            !isCwdEnvironmentName(publicName) -> "name_contains_colon"
            env.status != EnvironmentStatus.Revoked && (activeCounts[publicName] ?: 0) > 1 -> "ambiguous_name"
            else -> null
        }
        CliEnvironmentListRow(
            envName = publicName,
            owner = env.owner.cliOwner(),
            status = env.status.wireName(),
            cwdUnusableReason = reason,
        )
    }
}

internal fun resolveEnvironmentByName(
    environments: List<EnvironmentDescriptor>,
    requestedName: String,
): EnvironmentDescriptor = when (val match = environments.matchEnvironmentName(requestedName)) {
    is EnvironmentNameMatch.Unique -> match.environment
    EnvironmentNameMatch.Unknown -> throw CliOperationRejected(
        "unknown_environment",
        "Unknown execution environment '$requestedName'. Run `kodex environment list` to inspect available environments.",
    )
    EnvironmentNameMatch.Ambiguous -> throw CliOperationRejected(
        "ambiguous_environment",
        "Environment name '$requestedName' matches multiple environments; rename or remove duplicates in Settings first.",
    )
    EnvironmentNameMatch.Revoked -> throw CliOperationRejected(
        "environment_revoked",
        "Execution environment '$requestedName' has been revoked. Run `kodex environment list` to inspect available environments.",
    )
}

private fun resolveNamedSpawnCwd(
    cwd: QualifiedCwd,
    match: EnvironmentNameMatch,
): AgentCwd = when (match) {
    EnvironmentNameMatch.Unknown -> throw CliOperationRejected(
        "unknown_environment",
        "Unknown execution environment '${cwd.environmentName}'. Run `kodex environment list` to view available environments.",
    )
    EnvironmentNameMatch.Ambiguous -> throw CliOperationRejected(
        "ambiguous_environment",
        "Environment name '${cwd.environmentName}' matches multiple environments; rename or remove duplicates in Settings first.",
    )
    EnvironmentNameMatch.Revoked -> throw CliOperationRejected(
        "environment_revoked",
        "Execution environment '${cwd.environmentName}' has been revoked. Choose another online environment via `kodex environment list`.",
    )
    is EnvironmentNameMatch.Unique -> when (match.environment.status) {
        EnvironmentStatus.Online -> AgentCwd(match.environment.environmentId.value, cwd.path)
        EnvironmentStatus.Offline -> throw CliOperationRejected(
            "environment_offline",
            "Execution environment '${cwd.environmentName}' is offline. Start it or choose another online environment via `kodex environment list`.",
        )
        EnvironmentStatus.Revoked -> throw CliOperationRejected(
            "environment_revoked",
            "Execution environment '${cwd.environmentName}' has been revoked. Choose another online environment via `kodex environment list`.",
        )
    }
}
