@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.cli.contract.CLI_CWD_USAGE
import io.github.stream29.kodex.cli.contract.CliArguments
import io.github.stream29.kodex.cli.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.contract.hasValidCliCwdSyntax
import io.github.stream29.kodex.cli.contract.normalizeCliSingleLineAgentName
import io.github.stream29.kodex.cli.contract.parseCliServiceTier
import io.github.stream29.kodex.cli.contract.parseKeyValuePair
import io.github.stream29.kodex.cli.contract.parseKnownReasoningEffort
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.AgentScheduleListQuery
import io.github.stream29.kodex.rpc.models.CliRunnerInput
import io.github.stream29.kodex.rpc.models.CliWorkspaceInput
import io.github.stream29.kodex.rpc.models.CreateScheduleRequest
import io.github.stream29.kodex.rpc.models.OrchestratedSpawnMode
import io.github.stream29.kodex.rpc.models.OrchestratedSpawnRequest
import io.github.stream29.kodex.rpc.models.OrchestratedSpawnResult
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.rpc.models.RootSpawnOutcome
import io.github.stream29.kodex.rpc.models.RootSpawnStage
import io.github.stream29.kodex.rpc.models.SessionSummaryListQuery
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import kotlin.time.Instant

/**
 * Native CLI shared-business leaves for the `session` (5 remaining commands; `SessionArchive` is
 * registered in `CliInitialBusinessLeaves.kt`) and `schedule` (4 commands) domains.
 *
 * Uses only `GlobalBusiness` and `AgentBusiness` ports per R5, reuses delivered local projections
 * ([CliLocalOutput]) and text-slot resolution ([CliBusinessLeafContext.resolveTextSlotForCommand]),
 * preserves caller hints/authorization, and never falls back to legacy `POST /api/cli` or replays
 * unconfirmed writes.
 */
internal fun CliBusinessLeafRegistryBuilder.registerSessionsLeaves() {
    command(CliCommandId.SessionList) { context, arguments ->
        context.operationPhase = "list"
        val items = context.global.listSessionSummaries(
            SessionSummaryListQuery(includeArchived = arguments.flag("--include-archived")),
        )
        CliLocalOutput.sessionList(items)
    }

    command(CliCommandId.SessionSpawn) { context, arguments ->
        context.operationPhase = "spawn"
        val options = parseSessionSpawnOptions(arguments)
        val resolved = context.resolveTextSlotForCommand(CliCommandId.SessionSpawn, arguments)
        val initialMessage: String?
        val initialMessageFile: RemoteFileRef?
        when (val slot = resolved.slot) {
            CliResolvedTextSlot.Absent -> {
                initialMessage = null
                initialMessageFile = null
            }
            is CliResolvedTextSlot.InlineText -> {
                if (slot.text.isEmpty()) {
                    throw CliBusinessUsageException("Initial message must not be empty.")
                }
                initialMessage = slot.text
                initialMessageFile = null
            }
            is CliResolvedTextSlot.RemoteFileRef -> {
                initialMessage = null
                initialMessageFile = context.validatedRemoteFileRef(slot.rawPath)
            }
        }
        val result = context.global.orchestratedSpawn(
            OrchestratedSpawnRequest(
                mode = OrchestratedSpawnMode.Root,
                callerHint = context.callerHintOrNull,
                name = options.name,
                cwd = options.cwd,
                runner = options.runner,
                initialMessage = initialMessage,
                initialMessageFile = initialMessageFile,
            ),
        )
        when (result) {
            is OrchestratedSpawnResult.Root -> {
                when (val outcome = result.outcome) {
                    is RootSpawnOutcome.Created -> context.activeRootAgentId = outcome.rootAgentId
                    is RootSpawnOutcome.Partial -> {
                        context.activeRootAgentId = outcome.rootAgentId
                        context.operationPhase = when (outcome.stage) {
                            RootSpawnStage.Spawn -> "spawn"
                            RootSpawnStage.Submit -> "submit"
                        }
                    }
                    is RootSpawnOutcome.Rejected -> Unit
                }
                CliLocalOutput.rootSpawnOutcome(result.outcome)
            }
            is OrchestratedSpawnResult.Subagent -> {
                val (agentId, rootAgentId, parentAgentId) = when (val sub = result.result) {
                    is SubagentSpawnResult.Created -> Triple(sub.agentId, sub.rootAgentId, sub.parentAgentId)
                    is SubagentSpawnResult.Partial -> Triple(sub.agentId, sub.rootAgentId, sub.parentAgentId)
                    is SubagentSpawnResult.Rejected -> Triple(null, null, null)
                }
                CliLocalOutput.operationFailure(
                    code = "unconfirmed",
                    message = "Backend returned a subagent result for 'session spawn'; outcome is unknown. Do not replay spawn.",
                    phase = "spawn",
                    outcome = CliOperationOutcome.Unknown,
                    agentId = agentId,
                    rootAgentId = rootAgentId,
                    parentAgentId = parentAgentId,
                    statusCode = 500,
                )
            }
        }
    }

    command(CliCommandId.SessionRename) { context, arguments ->
        val rootId = arguments.requiredSessionRootId()
        val canonicalName = (arguments.parsed as? ParsedStaticArgs.Name)?.value
            ?: arguments.option("--name")?.let(::normalizeCliSingleLineAgentName)
            ?: throw CliBusinessUsageException("Name must be non-blank single-line text.")
        context.operationPhase = "rename"
        context.activeRootAgentId = rootId
        context.agent.renameSession(rootId, canonicalName)
        CliLocalOutput.sessionRename(rootId, canonicalName)
    }

    command(CliCommandId.SessionUnarchive) { context, arguments ->
        val rootId = arguments.requiredSessionRootId()
        context.operationPhase = "unarchive"
        context.activeRootAgentId = rootId
        val receipt = context.global.unarchiveSession(rootId)
        CliLocalOutput.sessionUnarchive(receipt)
    }

    command(CliCommandId.SessionDelete) { context, arguments ->
        val rootId = arguments.requiredSessionRootId()
        context.operationPhase = "delete"
        context.activeRootAgentId = rootId
        val deleted = context.global.deleteSession(rootId)
        CliLocalOutput.sessionDelete(rootId, deleted)
    }

    command(CliCommandId.ScheduleCreate) { context, arguments ->
        val description = arguments.option("--description")?.takeIf(String::isNotBlank)
            ?: throw CliBusinessUsageException("--description must not be blank.")
        val parsed = arguments.requireScheduleParsed()
        val trigger = parseScheduleTrigger(arguments, parsed.cron)
            ?: throw CliBusinessUsageException("Specify exactly one of --delay-seconds, --at, --cron.")
        val resolved = context.resolveTextSlotForCommand(CliCommandId.ScheduleCreate, arguments)
        val message: String?
        val messageFile: RemoteFileRef?
        when (val slot = resolved.slot) {
            CliResolvedTextSlot.Absent ->
                throw CliBusinessUsageException("Specify exactly one of --message, --file, --stdin.")
            is CliResolvedTextSlot.InlineText -> {
                if (slot.text.isBlank()) {
                    throw CliBusinessUsageException("Schedule message must not be blank.")
                }
                message = slot.text
                messageFile = null
            }
            is CliResolvedTextSlot.RemoteFileRef -> {
                message = null
                messageFile = context.validatedRemoteFileRef(slot.rawPath)
            }
        }
        val created = context.global.createSchedule(
            CreateScheduleRequest(
                trigger = trigger,
                description = description,
                message = message,
                messageFile = messageFile,
                rootAgentId = arguments.explicitAgentId?.let(::AgentId),
                callerHint = context.callerHintOrNull,
            ),
        )
        CliLocalOutput.scheduleRecord(created)
    }

    command(CliCommandId.ScheduleList) { context, arguments ->
        val all = arguments.flag("--all")
        val explicitRootId = arguments.explicitAgentId?.let(::AgentId)
        if (all && explicitRootId != null) {
            throw CliBusinessUsageException("--agent, --all are mutually exclusive.")
        }
        if (all) {
            val entries = context.global.listAllSchedules().sortedBy { it.record.scheduleId }
            CliLocalOutput.scheduleListAll(entries)
        } else {
            val records = context.global.listAgentSchedules(
                AgentScheduleListQuery(
                    rootAgentId = explicitRootId,
                    callerHint = context.callerHintOrNull,
                ),
            )
            CliLocalOutput.scheduleList(records)
        }
    }

    command(CliCommandId.ScheduleUpdate) { context, arguments ->
        val scheduleId = arguments.requiredScheduleId()
        val parsed = arguments.requireScheduleParsed()
        val description = arguments.option("--description")?.also {
            if (it.isBlank()) throw CliBusinessUsageException("--description must not be blank.")
        }
        val enabled = parsed.enabled
        val trigger = parseScheduleTrigger(arguments, parsed.cron)
        val resolved = context.resolveTextSlotForCommand(CliCommandId.ScheduleUpdate, arguments)
        val message: String?
        val messageFile: RemoteFileRef?
        when (val slot = resolved.slot) {
            CliResolvedTextSlot.Absent -> {
                message = null
                messageFile = null
            }
            is CliResolvedTextSlot.InlineText -> {
                if (slot.text.isBlank()) {
                    throw CliBusinessUsageException("Schedule message must not be blank.")
                }
                message = slot.text
                messageFile = null
            }
            is CliResolvedTextSlot.RemoteFileRef -> {
                message = null
                messageFile = context.validatedRemoteFileRef(slot.rawPath)
            }
        }
        if (description == null && enabled == null && trigger == null && message == null && messageFile == null) {
            throw CliBusinessUsageException("Specify --description, --message, --file, --stdin, --enabled or a trigger.")
        }
        val updated = context.global.updateScheduleRequest(
            BusinessRequests.UpdateSchedule(
                scheduleId = scheduleId,
                trigger = trigger,
                description = description,
                message = message,
                enabled = enabled,
                messageFile = messageFile,
                callerHint = context.callerHintOrNull,
            ),
        )
        CliLocalOutput.scheduleRecord(updated)
    }

    command(CliCommandId.ScheduleDelete) { context, arguments ->
        val scheduleId = arguments.requiredScheduleId()
        val deleted = context.global.deleteSchedule(scheduleId)
        CliLocalOutput.scheduleDelete(scheduleId = scheduleId, deleted = deleted)
    }
}

private data class ParsedSessionSpawnOptions(
    val name: String?,
    val cwd: CliWorkspaceInput?,
    val runner: CliRunnerInput?,
)

private fun parseSessionSpawnOptions(arguments: CliArguments): ParsedSessionSpawnOptions {
    val name = arguments.option("--name")?.let { raw ->
        normalizeCliSingleLineAgentName(raw)
            ?: throw CliBusinessUsageException("Name must be non-blank single-line text.")
    }
    val cwd = arguments.option("--cwd")?.let { raw ->
        if (raw.isBlank()) throw CliBusinessUsageException("Working directory must not be blank.")
        if ('\u0000' in raw) throw CliBusinessUsageException("Working directory must not contain NUL bytes.")
        if (!hasValidCliCwdSyntax(raw)) throw CliBusinessUsageException(CLI_CWD_USAGE)
        CliWorkspaceInput.Raw(raw)
    }
    val providerId = arguments.option("--provider")?.trim()?.also {
        if (it.isEmpty()) throw CliBusinessUsageException("Provider ID must not be blank.")
    }
    val acpClientId = arguments.option("--acp-client")?.trim()?.also {
        if (it.isEmpty()) throw CliBusinessUsageException("ACP client profile ID must not be blank.")
    }
    val acpPairs = (arguments.parsed as? ParsedStaticArgs.AcpOverrides)?.entries
        ?: arguments.values("--acp-config").map { raw ->
            parseKeyValuePair(raw)
                ?: throw CliBusinessUsageException("--acp-config requires KEY=VALUE with a non-blank key.")
        }
    val acpOverrides = buildMap {
        for ((key, value) in acpPairs) {
            if (key.isBlank()) {
                throw CliBusinessUsageException("--acp-config requires KEY=VALUE with a non-blank key.")
            }
            if (key in this) throw CliBusinessUsageException("Duplicate --acp-config key '$key'.")
            put(key, value)
        }
    }
    val model = arguments.option("--model")?.let { raw ->
        if (raw.isBlank()) throw CliBusinessUsageException("Model must not be blank.")
        OpenAiModelId(raw)
    }
    val effort = arguments.option("--reasoning-effort")?.let { raw ->
        if (raw == "default") {
            throw CliBusinessUsageException(
                "--reasoning-effort default is not allowed; omit it only for Gemini server default.",
            )
        }
        if (raw.isBlank()) throw CliBusinessUsageException("Reasoning effort must not be blank.")
        parseKnownReasoningEffort(raw)
            ?: throw CliBusinessUsageException(
                "Invalid --reasoning-effort '$raw'; expected one of none, minimal, low, medium, high, xhigh, max, auto.",
            )
    }
    val tier = arguments.option("--service-tier")?.let { raw ->
        if (raw == "default") {
            throw CliBusinessUsageException(
                "--service-tier default is not allowed; omit --service-tier for standard routing.",
            )
        }
        parseCliServiceTier(raw)
            ?: throw CliBusinessUsageException("Invalid --service-tier '$raw'; expected priority, flex, or ultrafast.")
    }

    val hasProviderOptions = providerId != null || model != null || effort != null || tier != null
    val hasAcpOptions = acpClientId != null || acpOverrides.isNotEmpty()
    if (hasProviderOptions && hasAcpOptions) {
        throw CliBusinessUsageException("Provider and model options cannot be used with ACP options.")
    }
    if (hasAcpOptions && acpClientId == null) {
        throw CliBusinessUsageException("--acp-client is required when specifying --acp-config.")
    }
    if (hasProviderOptions) {
        if (providerId == null) {
            throw CliBusinessUsageException("--provider is required when specifying model options.")
        }
        if (model == null) {
            throw CliBusinessUsageException("--model is required when specifying --provider.")
        }
    }

    val runner: CliRunnerInput? = when {
        hasAcpOptions -> CliRunnerInput.Resolved(
            LlmConfig.Acp(clientConfigId = checkNotNull(acpClientId), overrides = acpOverrides),
        )
        hasProviderOptions -> CliRunnerInput.UnresolvedProvider(
            providerId = checkNotNull(providerId),
            model = checkNotNull(model),
            effort = effort,
            tier = tier,
        )
        else -> null
    }
    return ParsedSessionSpawnOptions(name = name, cwd = cwd, runner = runner)
}

private fun CliArguments.requiredSessionRootId(): AgentId =
    AgentId(checkNotNull(explicitAgentId) { "Missing validated Agent ID." })

private fun CliArguments.requiredScheduleId(): Long =
    positionals.singleOrNull()?.toLongOrNull() ?: throw CliBusinessUsageException("Invalid schedule-id.")

private fun CliArguments.requireScheduleParsed(): ParsedStaticArgs.Schedule =
    parsed as? ParsedStaticArgs.Schedule
        ?: error("Unexpected parsed arguments ${parsed::class.simpleName} for Schedule command.")

private fun CliBusinessLeafContext.validatedRemoteFileRef(rawPath: String): RemoteFileRef {
    if (rawPath.isBlank() || '\u0000' in rawPath) {
        throw CliBusinessUsageException("Invalid --file path.")
    }
    return remoteFileRef(rawPath)
}

private fun parseScheduleTrigger(
    arguments: CliArguments,
    normalizedCron: String?,
): ScheduleTriggerSpec? {
    val delayRaw = arguments.option("--delay-seconds")
    val atRaw = arguments.option("--at")
    val selected = (if (delayRaw != null) 1 else 0) +
        (if (atRaw != null) 1 else 0) +
        (if (normalizedCron != null) 1 else 0)
    if (selected > 1) {
        throw CliBusinessUsageException("--delay-seconds, --at, --cron are mutually exclusive.")
    }
    return when {
        delayRaw != null -> {
            val seconds = delayRaw.toLongOrNull()?.takeIf { it > 0L }
                ?: throw CliBusinessUsageException("Schedule delay seconds must be positive.")
            ScheduleTriggerSpec.DelaySeconds(seconds)
        }
        atRaw != null -> {
            val instant = try {
                Instant.parse(atRaw)
            } catch (_: IllegalArgumentException) {
                throw CliBusinessUsageException("Invalid ISO-8601 instant for --at.")
            }
            ScheduleTriggerSpec.At(instant)
        }
        normalizedCron != null -> ScheduleTriggerSpec.Cron(normalizedCron)
        else -> null
    }
}
