@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.contract

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.AgentSqlError
import io.github.stream29.kodex.agentstorage.contract.AgentSqlQueryResult
import io.github.stream29.kodex.agentstorage.contract.AgentSqlResultJson
import io.github.stream29.kodex.agentstorage.contract.AgentSqlSchemaResult
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.admit
import io.github.stream29.kodex.app.settings.contract.admitLegacyResponses
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliOperationErrorDetail
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.backend.http.CliResultKind
import io.github.stream29.kodex.cli.usage.contract.CliHookSection
import io.github.stream29.kodex.cli.usage.contract.CliScope
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentNameMatch
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.isCwdEnvironmentName
import io.github.stream29.kodex.env.protocol.isTombstoneEnvironment
import io.github.stream29.kodex.env.protocol.matchEnvironmentName
import io.github.stream29.kodex.env.protocol.resolveAgentCwdPrefix
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.eventbus.contract.parseDynamicEventIdOrNull
import io.github.stream29.kodex.eventbus.contract.publicPayloadElement
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpCatalogSchemaSerializer
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.compactionThreshold
import io.github.stream29.kodex.openai.effectiveContextWindow
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.models.AgentCommitsPage
import io.github.stream29.kodex.rpc.models.AgentListPage
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaWireOutcome
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AgentStatusSnapshotProjection
import io.github.stream29.kodex.rpc.models.AskUserReceipt
import io.github.stream29.kodex.rpc.models.AwaitEventWaitResult
import io.github.stream29.kodex.rpc.models.CompactResult
import io.github.stream29.kodex.rpc.models.CompactResultStatus
import io.github.stream29.kodex.rpc.models.EffectiveSharedSettings
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentRevokeReceipt
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSpec
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.GenerateImageResult
import io.github.stream29.kodex.rpc.models.OrchestratedSpawnResult
import io.github.stream29.kodex.rpc.models.ResourceScopeTransferReceipt
import io.github.stream29.kodex.rpc.models.RootSpawnOutcome
import io.github.stream29.kodex.rpc.models.RootSpawnStage
import io.github.stream29.kodex.rpc.models.SaveUserNotificationHookReceipt
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSummaryItem
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnStage
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.rpc.models.effective
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.publicScriptEventId
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.renderedText
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration

public actual fun EnvironmentStatus.cliWireName(): String = when (this) {
    EnvironmentStatus.Online -> "online"
    EnvironmentStatus.Offline -> "offline"
    EnvironmentStatus.Revoked -> "revoked"
}

public actual fun projectCliEnvironments(environments: List<EnvironmentDescriptor>): List<CliEnvironmentListRow> {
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
            status = env.status.cliWireName(),
            cwdUnusableReason = reason,
        )
    }
}

public actual fun resolveCliEnvironmentByName(
    environments: List<EnvironmentDescriptor>,
    requestedName: String,
): EnvironmentDescriptor = resolveCliEnvironmentMatch(environments.matchEnvironmentName(requestedName), requestedName)

public actual fun resolveCliEnvironmentMatch(
    match: EnvironmentNameMatch,
    requestedName: String,
): EnvironmentDescriptor = when (match) {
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

public actual fun projectAcpEnvironmentsResult(environments: List<EnvironmentDescriptor>): JsonObject {
    val items = environments.mapNotNull { descriptor ->
        if (descriptor.status == EnvironmentStatus.Revoked || isTombstoneEnvironment(descriptor)) {
            return@mapNotNull null
        }
        val owner = when (descriptor.owner) {
            is ResourceOwner.User -> "user"
            is ResourceOwner.Tenant -> "tenant"
            ResourceOwner.Platform, null -> return@mapNotNull null
        }
        val summary = AcpEnvironmentSummary(
            environmentName = descriptor.displayName,
            online = descriptor.status == EnvironmentStatus.Online && descriptor.connectionGeneration != null,
        )
        AcpCliJson.encodeToJsonElement(AcpEnvironmentSummary.serializer(), summary).withCliOwner(owner)
    }
    return buildJsonObject { put("items", JsonArray(items)) }
}

public actual fun projectAcpEnvironmentsFromSummaries(
    summaries: List<AcpEnvironmentSummary>,
    environments: List<EnvironmentDescriptor>,
): JsonObject {
    val owners = environments.associateBy { it.displayName }
    val items = summaries.mapNotNull { env ->
        val target = owners[env.environmentName] ?: return@mapNotNull null
        AcpCliJson.encodeToJsonElement(AcpEnvironmentSummary.serializer(), env).withCliOwner(target.owner.cliOwner())
    }
    return buildJsonObject { put("items", JsonArray(items)) }
}

public actual fun projectAcpClientListResult(configs: List<AcpClientConfig>): JsonObject =
    buildJsonObject {
        put("items", JsonArray(configs.map(::projectAcpClientResult)))
    }

public actual fun projectAcpClientResult(config: AcpClientConfig): JsonObject =
    AcpCliJson.encodeToJsonElement(AcpClientConfig.serializer(), config).withCliOwner(config.owner.cliOwner())

public actual fun projectAcpClientDeleteResult(id: String, deleted: Boolean): JsonObject =
    buildJsonObject {
        put("id", id)
        put("deleted", deleted)
    }

public actual fun projectAcpClientUsageOutput(
    id: String,
    owner: String,
    state: AcpAccountUsageState,
    cached: Boolean,
): CliRenderedOutput {
    val ok = state is AcpAccountUsageState.Available || (cached && state == AcpAccountUsageState.Idle)
    val output = CliJson.encodeToJsonElement(AcpAccountUsageState.serializer(), state).withCliOwner(owner)
    if (ok) return cliOperationSuccessOutput(output)
    val (code, message) = when (state) {
        is AcpAccountUsageState.Loading ->
            "acp_usage_loading" to "ACP client '$id' account usage is still loading."
        is AcpAccountUsageState.Unavailable ->
            "acp_usage_unavailable" to (state.message ?: "ACP client '$id' account usage is unavailable (${state.reason}).")
        is AcpAccountUsageState.Failed ->
            "acp_usage_failed" to state.message
        AcpAccountUsageState.Idle ->
            "acp_usage_idle" to "ACP client '$id' account usage has not been fetched yet."
        is AcpAccountUsageState.Available -> error("Handled above.")
    }
    return cliOperationFailureOutput(
        code = code,
        message = message,
        phase = "usage",
        outcome = CliOperationOutcome.Failed,
        details = listOf(CliOperationErrorDetail("acp_usage", output)),
        statusCode = 200,
    )
}

public actual fun projectSessionArchiveResult(receipt: SessionArchiveReceipt): JsonObject =
    buildJsonObject {
        put("root_agent_id", receipt.rootAgentId.value)
        put("lifecycle", CliJson.encodeToJsonElement(SessionLifecycle.serializer(), receipt.lifecycle))
        put("changed", receipt.changed)
    }

public actual fun projectSessionDeleteResult(rootAgentId: AgentId, deleted: Boolean): JsonObject =
    buildJsonObject {
        put("root_agent_id", rootAgentId.value)
        put("deleted", deleted)
    }

public actual fun projectSessionRenameResult(rootAgentId: AgentId, name: String): JsonObject =
    buildJsonObject {
        put("root_agent_id", rootAgentId.value)
        put("name", name)
    }

public actual fun projectAgentRenameResult(agentId: AgentId, name: String): JsonObject =
    buildJsonObject {
        put("agent_id", agentId.value)
        put("name", name)
    }

public actual fun projectTurnControlAcceptedResult(agentId: AgentId, receipt: TurnControlAccepted): JsonObject =
    buildJsonObject {
        put("agent_id", agentId.value)
        put("command_id", receipt.commandId)
        put("accepted", true)
    }

public actual fun projectCompactionStatusResult(agentId: AgentId, result: CompactResult): JsonObject =
    buildJsonObject {
        put("agent_id", agentId.value)
        put("command_id", result.commandId)
        put("observed_revert_clock", result.observedRevertClock.value)
        result.targetRevertClock?.let { put("target_revert_clock", it.value) }
        result.executedRevertClock?.let { put("executed_revert_clock", it.value) }
        result.resumeIntent?.let { put("resume_intent", it.wireName) }
        result.executionFollowup?.let { put("execution_followup", it.wireName) }
        result.createdAt?.let { put("created_at", it.toString()) }
        val statusToken = when (result.status) {
            CompactResultStatus.Compacted -> "compacted"
            CompactResultStatus.Unchanged -> "unchanged"
            CompactResultStatus.Queued -> "queued"
            CompactResultStatus.Superseded -> "superseded"
            CompactResultStatus.Rejected -> "rejected"
            CompactResultStatus.Unknown -> "unknown"
        }
        put("status", statusToken)
        result.checkpointIndex?.let {
            put("checkpoint_index", it)
            put("commit_index", it)
        }
        result.reason?.let { put("reason", it) }
        put(
            "message",
            when (result.status) {
                CompactResultStatus.Compacted -> "Compaction committed."
                CompactResultStatus.Unchanged ->
                    result.reason?.let { "Compaction unchanged: $it" } ?: "Compaction unchanged."
                CompactResultStatus.Queued -> "Compaction is queued."
                CompactResultStatus.Superseded ->
                    "Compaction target revert_clock was superseded without a recorded receipt."
                CompactResultStatus.Rejected ->
                    result.reason?.let { "Compaction rejected: $it" } ?: "Compaction rejected."
                CompactResultStatus.Unknown -> "Compaction outcome is unknown."
            },
        )
    }

public actual fun projectAskUserEntryJson(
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
        put("ask_id", CliAskAddress(agentId.value, entry.askId.value).toString())
        put("revert_clock", currentRevertClock.value)
        if (resolvedEventId != null) put("resolved_event_id", resolvedEventId) else put("resolved_event_id", JsonNull)
    }
}

public actual fun projectProviderDeleteResult(providerId: String, deleted: Boolean): JsonObject =
    CliJson.encodeToJsonElement(
        CliProviderDeleteOutput.serializer(),
        CliProviderDeleteOutput(providerId = providerId, deleted = deleted),
    ).jsonObject

public actual fun projectProviderTestOutput(result: TestProviderConnectionResult): CliRenderedOutput {
    val data = JsonObject(CliJson.encodeToJsonElement(TestProviderConnectionResult.serializer(), result).jsonObject - "ok")
    return if (result.ok) {
        cliOperationSuccessOutput(data)
    } else {
        cliOperationFailureOutput(
            code = "provider_test_failed",
            message = result.message?.trim()?.takeIf(String::isNotEmpty) ?: "Provider connection test failed.",
            phase = "test",
            outcome = CliOperationOutcome.Failed,
            details = listOf(CliOperationErrorDetail("provider_test", data)),
            statusCode = 200,
        )
    }
}

public actual fun projectProviderModelsRefreshResult(result: ModelCatalogRefreshResult): JsonObject =
    CliJson.encodeToJsonElement(ModelCatalogRefreshResult.serializer(), result).jsonObject

public actual fun projectProviderCatalogEntryResult(entry: ProviderCatalogEntry): JsonObject {
    val owner = entry.provider.owner.cliOwner()
    val encoded = CliJson.encodeToJsonElement(ProviderCatalogEntry.serializer(), entry).jsonObject
    val projectedProvider = encoded.getValue("provider").withCliOwner(owner)
    return JsonObject(encoded + ("provider" to projectedProvider)).withCliOwner(owner)
}

public actual fun projectResourceScopeTransferResult(
    resource: ResourceRef,
    owner: ResourceOwner,
): JsonObject = CliJson.encodeToJsonElement(
    CliResourceScopeTransferOutput.serializer(),
    CliResourceScopeTransferOutput(resource = resource, owner = owner),
).jsonObject

public actual fun projectScheduleDeleteResult(scheduleId: Long, deleted: Boolean): JsonObject =
    CliJson.encodeToJsonElement(
        CliScheduleDeleteOutput.serializer(),
        CliScheduleDeleteOutput(scheduleId = scheduleId, deleted = deleted),
    ).jsonObject

public actual fun projectScriptKillResult(ref: ScriptRunRef, terminated: Boolean): JsonObject =
    CliJson.encodeToJsonElement(
        CliEnvironmentTerminalKillOutput.serializer(),
        CliEnvironmentTerminalKillOutput(ref = ref, terminated = terminated),
    ).jsonObject

public actual fun projectScriptRunOutputResult(result: EnvironmentTerminalOutputResult): JsonObject =
    CliJson.encodeToJsonElement(EnvironmentTerminalOutputResult.serializer(), result).jsonObject
        .projectScriptRunFields(result.exitedEventId)

public actual fun projectScriptRunSummary(summary: EnvironmentTerminalSummary): JsonObject =
    CliJson.encodeToJsonElement(EnvironmentTerminalSummary.serializer(), summary).jsonObject
        .projectScriptRunFields(summary.exitedEventId)

public actual fun projectScriptRunDetails(details: EnvironmentTerminalDetails): JsonObject =
    CliJson.encodeToJsonElement(EnvironmentTerminalDetails.serializer(), details).jsonObject
        .projectScriptRunFields(details.exitedEventId)

public actual fun projectScriptRunsResult(runs: List<EnvironmentTerminalSummary>): JsonObject =
    buildJsonObject {
        put("items", JsonArray(runs.map(::projectScriptRunSummary)))
    }

public actual fun projectEnvironmentShellCatalogResult(
    catalog: EnvironmentShellCatalog,
    owner: String,
): JsonObject {
    val encoded = CliJson.encodeToJsonElement(EnvironmentShellCatalog.serializer(), catalog).jsonObject
    return buildJsonObject {
        for ((key, value) in encoded) {
            when (key) {
                "defaultShell" -> put("defaultInterpreter", value)
                "shells" -> put("interpreters", JsonArray(catalog.shells.map { it.toCliJson() }))
                else -> put(key, value)
            }
        }
    }.withCliOwner(owner)
}

public actual fun renderUtf8SafeTerminalSlice(
    slice: StdoutSlice,
    terminalRunning: Boolean,
): RenderedTerminalSlice {
    val canHoldIncompleteTail = terminalRunning || slice.nextOffset < slice.totalByteCount
    val hasGap = slice.omittedByteCount > 0uL
    val trailingBytes = if (hasGap) {
        slice.tail
    } else if (slice.tail.isEmpty()) {
        slice.head
    } else {
        slice.head + slice.tail
    }
    val tailHold = if (canHoldIncompleteTail) incompleteTrailingUtf8Length(trailingBytes) else 0
    val tailEnd = trailingBytes.size - tailHold
    val trailingText = if (tailEnd > 0) {
        trailingBytes.decodeToString(startIndex = 0, endIndex = tailEnd, throwOnInvalidSequence = false)
    } else {
        ""
    }
    val text = if (hasGap) {
        buildString {
            if (slice.head.isNotEmpty()) {
                append(slice.head.decodeToString(throwOnInvalidSequence = false))
            }
            append("\n... ").append(slice.omittedByteCount).append(" bytes omitted ...\n")
            append(trailingText)
        }
    } else {
        trailingText
    }
    return RenderedTerminalSlice(
        offset = slice.offset,
        nextOffset = slice.nextOffset - tailHold.toULong(),
        text = text,
        pending = if (tailHold > 0) trailingBytes.copyOfRange(tailEnd, trailingBytes.size) else null,
    )
}

public actual fun formatCliTerminalFollowLine(
    frame: EnvironmentTerminalOutputFrame,
    rendered: RenderedTerminalSlice,
): String {
    val line = CliTerminalFollowLine(
        ref = frame.ref,
        status = when (frame.lifecycle) {
            TerminalLifecycle.Running -> "running"
            is TerminalLifecycle.Exited -> "exited"
            TerminalLifecycle.Killed -> "killed"
        },
        exitCode = (frame.lifecycle as? TerminalLifecycle.Exited)?.exitCode,
        offset = rendered.offset,
        nextOffset = rendered.nextOffset,
        totalByteCount = frame.slice.totalByteCount,
        text = rendered.text,
    )
    return CliJson.encodeToString(CliTerminalFollowLine.serializer(), line) + "\n"
}

private fun JsonObject.projectScriptRunFields(exitedEventId: String): JsonObject = buildJsonObject {
    for ((key, value) in this@projectScriptRunFields) {
        when (key) {
            "command" -> put("script", value)
            "shell" -> put("interpreter", value)
            "exited_event_id" -> put("exited_event_id", JsonPrimitive(publicScriptEventId(exitedEventId)))
            else -> put(key, value)
        }
    }
}

private fun EnvironmentShellDescriptor.toCliJson(): JsonObject {
    val encoded = CliJson.encodeToJsonElement(EnvironmentShellDescriptor.serializer(), this).jsonObject
    return buildJsonObject {
        for ((key, value) in encoded) {
            if (key == "spec") put("spec", spec.toCliJson()) else put(key, value)
        }
    }
}

private fun EnvironmentShellSpec.toCliJson(): JsonObject {
    val encoded = CliJson.encodeToJsonElement(EnvironmentShellSpec.serializer(), this).jsonObject
    val projectedType = when (this) {
        is EnvironmentShellSpec.Direct -> "built_in"
        is EnvironmentShellSpec.Derived -> "custom_script"
    }
    return buildJsonObject {
        for ((key, value) in encoded) {
            if (key == "type") put("type", JsonPrimitive(projectedType)) else put(key, value)
        }
    }
}

private fun isUtf8Continuation(byte: Byte): Boolean = (byte.toInt() and 0xC0) == 0x80

private fun incompleteTrailingUtf8Length(bytes: ByteArray): Int {
    if (bytes.isEmpty()) return 0
    var index = bytes.size - 1
    val earliest = maxOf(0, bytes.size - 4)
    while (index > earliest && isUtf8Continuation(bytes[index])) {
        index--
    }
    val lead = bytes[index].toInt() and 0xFF
    val expectedWidth = when (lead) {
        in 0xC2..0xDF -> 2
        in 0xE0..0xEF -> 3
        in 0xF0..0xF4 -> 4
        else -> return 0
    }
    val available = bytes.size - index
    if (available >= expectedWidth) return 0
    if (available >= 2) {
        val second = bytes[index + 1].toInt() and 0xFF
        val validSecond = when (lead) {
            0xE0 -> second in 0xA0..0xBF
            0xED -> second in 0x80..0x9F
            0xF0 -> second in 0x90..0xBF
            0xF4 -> second in 0x80..0x8F
            else -> true
        }
        if (!validSecond) return 0
    }
    return available
}

// --- Additional grounded business DTO projections shared by native CLI and server ---

private val RecordedLlmConfigJsonSerializer =
    Recorded.serializer(LlmConfig.serializer(), FixedLegacyResponses.serializer())

private val StringSettingChoiceSerializer =
    SettingChoice.serializer(String.serializer())

private fun RecordedLlmConfig.cliRunnerKind(): String = when (this) {
    is Recorded.Current -> when (value) {
        is LlmConfig.Codex, is LlmConfig.DeepSeek -> "responses"
        is LlmConfig.Gemini -> "gemini_interactions"
        is LlmConfig.Acp -> "acp"
    }
    is Recorded.Legacy -> "responses"
}

private fun remainingPercent(remaining: Long, effective: Long): Int {
    if (remaining <= 0L || effective <= 0L) return 0
    if (remaining >= effective) return 100
    val scaled = if (remaining <= Long.MAX_VALUE / 100L) {
        (remaining * 100L) / effective
    } else {
        ((remaining / effective) * 100L) + (((remaining % effective) / 100L) * 100L) / (effective / 100L).coerceAtLeast(1L)
    }
    return scaled.toInt().coerceIn(0, 100)
}

private fun EffectiveSharedSettings.cliRouting(): ToolRoutingSettings = ToolRoutingSettings(
    webSearchProviderId = (webSearchProvider as? SettingChoice.Set)?.value,
    imageProviderId = (imageProvider as? SettingChoice.Set)?.value,
)

public actual fun projectAcpAddProbeFailureOutput(
    savedClientId: String,
    code: String,
    detail: String?,
    outcome: CliOperationOutcome,
    statusCode: Int,
): CliRenderedOutput {
    val suffix = detail?.trim()?.takeIf(String::isNotEmpty)?.let { ": $it" }.orEmpty()
    val probeDetails = listOf(
        CliOperationErrorDetail(
            type = "acp_probe",
            data = buildJsonObject {
                put("client_id", savedClientId)
                put("saved", true)
            },
        ),
    )
    return cliOperationFailureOutput(
        code = code,
        message = "ACP client '$savedClientId' was saved, but probing failed$suffix",
        phase = "probe",
        outcome = outcome,
        details = probeDetails,
        statusCode = statusCode,
    )
}

public actual fun projectEnvironmentConnectResult(command: EnvironmentConnectCommand): JsonObject =
    CliJson.encodeToJsonElement(
        CliEnvironmentConnectOutput.serializer(),
        CliEnvironmentConnectOutput(
            unixCommand = command.unixCommand,
            windowsCommand = command.windowsCommand,
            expiresAt = command.expiresAt.toString(),
            displayName = command.displayName,
            foreground = command.foreground,
        ),
    ).jsonObject

public actual fun projectEnvironmentRenameResult(updated: EnvironmentDescriptor): JsonObject =
    CliJson.encodeToJsonElement(
        CliEnvironmentRenameOutput.serializer(),
        CliEnvironmentRenameOutput(
            envName = updated.displayName,
            status = updated.status.cliWireName(),
        ),
    ).jsonObject

public actual fun projectEnvironmentRemoveResult(envName: String, removed: Boolean): JsonObject =
    CliJson.encodeToJsonElement(
        CliEnvironmentRemoveOutput.serializer(),
        CliEnvironmentRemoveOutput(envName = envName, removed = removed),
    ).jsonObject

public actual fun projectEnvironmentRemoveReceiptResult(receipt: EnvironmentRevokeReceipt): JsonObject =
    projectEnvironmentRemoveResult(envName = receipt.displayName, removed = receipt.removed)

public actual fun projectResourceScopeTransferReceiptResult(receipt: ResourceScopeTransferReceipt): JsonObject {
    val base = projectResourceScopeTransferResult(receipt.resource, receipt.owner)
    val envName = receipt.selectedEnvironmentName ?: return base
    return JsonObject(base + ("env_name" to JsonPrimitive(envName)))
}

public actual fun projectSessionListResult(items: List<SessionSummaryItem>): JsonObject {
    val rows = items.map { summary ->
        CliSessionCatalogRow(
            rootAgentId = summary.rootAgentId,
            name = summary.name,
            lifecycle = summary.lifecycle,
            hasError = summary.hasError,
            running = summary.running,
            isActive = false,
            createdAt = summary.createdAt?.toString(),
            updatedAt = summary.updatedAt?.toString(),
        )
    }
    return CliJson.encodeToJsonElement(
        CliSessionCatalogOutput.serializer(),
        CliSessionCatalogOutput(rows),
    ).jsonObject
}

public actual fun projectSessionSpawnRejection(reason: SessionSpawnRejection): CliOperationRejected = when (reason) {
    SessionSpawnRejection.InvalidSource ->
        CliOperationRejected("invalid_source", "The calling Agent is not live on the selected backend.")
    SessionSpawnRejection.InvalidDirectory ->
        CliOperationRejected("invalid_directory", "The working directory is not a valid directory.")
    SessionSpawnRejection.InvalidConfiguration ->
        CliOperationRejected("invalid_configuration", "The requested model or runner configuration is invalid.")
    SessionSpawnRejection.EnvironmentRequired ->
        CliOperationRejected("environment_required", "An online execution environment is required.")
    SessionSpawnRejection.UnknownEnvironment ->
        CliOperationRejected("unknown_environment", "The selected environment is not registered.")
    SessionSpawnRejection.EnvironmentOffline ->
        CliOperationRejected("environment_offline", "The selected environment is offline.")
    SessionSpawnRejection.EnvironmentRevoked ->
        CliOperationRejected("environment_revoked", "The selected environment has been revoked.")
    SessionSpawnRejection.ProviderUnavailable ->
        CliOperationRejected("provider_unavailable", "No usable provider matches the request.")
}

public actual fun projectSubagentSpawnRejection(reason: SubagentSpawnRejection): CliOperationRejected = when (reason) {
    SubagentSpawnRejection.InvalidSource ->
        CliOperationRejected("invalid_source", "The calling Agent is not live on the selected backend.")
    SubagentSpawnRejection.CreationRejected ->
        CliOperationRejected("creation_rejected", "The calling Agent's settings do not allow creating children.")
    SubagentSpawnRejection.InvalidDirectory ->
        CliOperationRejected("invalid_directory", "The child's working directory is not a valid directory.")
    SubagentSpawnRejection.InvalidConfiguration ->
        CliOperationRejected("invalid_configuration", "The child's name or model configuration is invalid.")
    SubagentSpawnRejection.ProviderUnavailable ->
        CliOperationRejected("provider_unavailable", "No usable Responses provider matches the request.")
    SubagentSpawnRejection.InvalidMessage ->
        CliOperationRejected("invalid_message", "A nonblank task is required.")
    SubagentSpawnRejection.UnknownEnvironment ->
        CliOperationRejected("unknown_environment", "The selected daemon is not registered.")
    SubagentSpawnRejection.EnvironmentOffline ->
        CliOperationRejected("environment_offline", "The selected daemon is offline.")
    SubagentSpawnRejection.EnvironmentRevoked ->
        CliOperationRejected("environment_revoked", "The selected daemon has been revoked.")
}

public actual fun projectRootSpawnOutcomeOutput(outcome: RootSpawnOutcome): CliRenderedOutput = when (outcome) {
    is RootSpawnOutcome.Created -> cliOperationSuccessOutput(
        result = buildJsonObject {
            put("agent_id", outcome.rootAgentId.value)
            put("root_agent_id", outcome.rootAgentId.value)
            put("parent_agent_id", JsonNull)
            put("session_type", AgentSessionType.Active.wireName)
            put("submitted", outcome.submitted)
            put("completion_event_id", outcome.completionEventId ?: DynamicEventId.Completed(outcome.rootAgentId).encode())
        },
    )
    is RootSpawnOutcome.Rejected -> {
        val mapped = projectSessionSpawnRejection(outcome.reason)
        cliOperationFailureOutput(
            code = mapped.code,
            message = mapped.diagnostic,
            phase = "spawn",
            outcome = CliOperationOutcome.Rejected,
        )
    }
    is RootSpawnOutcome.Partial -> {
        val stagePhase = when (outcome.stage) {
            RootSpawnStage.Spawn -> "spawn"
            RootSpawnStage.Submit -> "submit"
        }
        val mappedOutcome = if (outcome.effect == BusinessEffect.NotApplied || outcome.effect == BusinessEffect.Partial) {
            CliOperationOutcome.Failed
        } else {
            CliOperationOutcome.Unknown
        }
        val (code, message) = if (mappedOutcome == CliOperationOutcome.Failed) {
            "session_submit_failed" to "The Session was created, but initial submission did not complete. Do not replay spawn."
        } else {
            "internal" to "The Session was created, but submission could not be confirmed. Do not replay spawn."
        }
        cliOperationFailureOutput(
            code = code,
            message = message,
            phase = stagePhase,
            outcome = mappedOutcome,
            rootAgentId = outcome.rootAgentId,
            statusCode = if (mappedOutcome == CliOperationOutcome.Unknown) 500 else 200,
        )
    }
}

public actual fun projectSubagentSpawnResultOutput(result: SubagentSpawnResult): CliRenderedOutput = when (result) {
    is SubagentSpawnResult.Created -> cliOperationSuccessOutput(
        result = buildJsonObject {
            put("root_agent_id", result.rootAgentId.value)
            put("parent_agent_id", result.parentAgentId.value)
            put("agent_id", result.agentId.value)
            put("session_type", AgentSessionType.Subagent.wireName)
            put("submitted", true)
            put("completion_event_id", result.completionEventId ?: DynamicEventId.Completed(result.agentId).encode())
        },
    )
    is SubagentSpawnResult.Rejected -> {
        val mapped = projectSubagentSpawnRejection(result.reason)
        cliOperationFailureOutput(
            code = mapped.code,
            message = mapped.diagnostic,
            phase = "spawn",
            outcome = CliOperationOutcome.Rejected,
        )
    }
    is SubagentSpawnResult.Partial -> {
        val stagePhase = when (result.stage) {
            SubagentSpawnStage.Record -> "record"
            SubagentSpawnStage.Submit -> "submit"
        }
        cliOperationFailureOutput(
            code = "subagent_partial",
            message = "The child exists, but the operation did not finish. Do not replay spawn.",
            phase = stagePhase,
            outcome = CliOperationOutcome.Failed,
            agentId = result.agentId,
            rootAgentId = result.rootAgentId,
            parentAgentId = result.parentAgentId,
        )
    }
}

public actual fun projectOrchestratedSpawnOutput(result: OrchestratedSpawnResult): CliRenderedOutput = when (result) {
    is OrchestratedSpawnResult.Root -> projectRootSpawnOutcomeOutput(result.outcome)
    is OrchestratedSpawnResult.Subagent -> projectSubagentSpawnResultOutput(result.result)
}

public actual fun projectAgentListResult(
    page: AgentListPage,
    environments: List<EnvironmentDescriptor>,
): JsonObject {
    val environmentPrefixes = mutableMapOf<String, String>()
    return buildJsonObject {
        put("has_more", page.hasMore)
        put(
            "items",
            JsonArray(
                page.items.map { item ->
                    val prefix = item.environmentName?.takeIf(String::isNotBlank)
                        ?: environmentPrefixes.getOrPut(item.cwd.environmentId) {
                            resolveAgentCwdPrefix(environments, item.cwd.environmentId)
                        }
                    buildJsonObject {
                        put("agent_id", item.agentId.value)
                        put("root_agent_id", item.rootAgentId.value)
                        put("parent_agent_id", item.parentAgentId?.value)
                        put("session_type", item.sessionType)
                        put("name", item.name)
                        put("state", CliJson.encodeToJsonElement(AgentStateValue.serializer(), item.state))
                        put("running", item.running)
                        put("cwd", "$prefix:${item.cwd.path}")
                        put("created_at", item.createdAt?.toString())
                        put("updated_at", item.updatedAt?.toString())
                    }
                },
            ),
        )
    }
}

public actual fun projectAgentReadResult(
    agentId: AgentId,
    page: AgentCommitsPage,
): JsonObject = buildJsonObject {
    put("agent_id", agentId.value)
    put("revert_clock", page.head.revertClock.value)
    put("head_index", page.head.headIndex)
    put("from", page.from)
    put("to", page.to)
    put("has_more", page.hasMore)
    put(
        "groups",
        JsonArray(
            page.groups.map { group ->
                buildJsonObject {
                    put("commit_index", group.commitIndex)
                    put("created_at", group.createdAt.toString())
                    put(
                        "commits",
                        JsonArray(
                            group.commits.map { part ->
                                buildJsonObject {
                                    put("part_index", part.partIndex)
                                    put("commit_type", part.commitType.wireName)
                                    put("payload", part.payload)
                                }
                            },
                        ),
                    )
                }
            },
        ),
    )
}

public actual fun projectAgentStatusResult(
    snapshot: AgentStatusSnapshotProjection,
    catalogs: List<ProviderCatalogEntry>,
    environments: List<EnvironmentDescriptor>,
): JsonObject {
    val recorded = snapshot.llmConfig
    val isResponses = when (recorded) {
        is Recorded.Current -> recorded.value is LlmConfig.Codex || recorded.value is LlmConfig.DeepSeek
        is Recorded.Legacy -> true
    }
    val hasModelTarget = when (recorded) {
        is Recorded.Current -> recorded.value !is LlmConfig.Acp
        is Recorded.Legacy -> true
    }
    val contextWindow = if (hasModelTarget) {
        val admission = if (catalogs.isNotEmpty()) {
            when (recorded) {
                is Recorded.Current -> catalogs.admit(recorded.value)
                is Recorded.Legacy -> catalogs.admitLegacyResponses(recorded.value)
            }
        } else {
            null
        }
        val modelInfo = (admission as? LlmAdmission.Ready)?.row?.model
        val effective = modelInfo?.effectiveContextWindow()?.takeIf { it > 0L }
        val threshold = modelInfo?.compactionThreshold()
        val used = snapshot.tokenMeta?.totalTokens
        val remaining = if (threshold != null && used != null) {
            if (used >= threshold) 0L else threshold - used
        } else {
            null
        }
        when {
            effective != null -> CliContextWindowSummary(
                effectiveWindowTokens = effective,
                usedTokens = used,
                remainingTokens = remaining,
                remainingPercent = remaining?.let { remainingPercent(it, effective) },
            )
            isResponses && used != null -> CliContextWindowSummary(
                effectiveWindowTokens = null,
                usedTokens = used,
                remainingTokens = remaining,
                remainingPercent = null,
            )
            else -> null
        }
    } else {
        null
    }
    val prefix = snapshot.environmentName?.takeIf(String::isNotBlank)
        ?: resolveAgentCwdPrefix(environments, snapshot.cwd.environmentId)
    val output = CliAgentStatusOutput(
        agentId = snapshot.agentId,
        sessionType = snapshot.sessionType,
        name = snapshot.name,
        cwd = "$prefix:${snapshot.cwd.path}",
        runnerKind = recorded.cliRunnerKind(),
        llmConfig = recorded,
        state = snapshot.state,
        turnClock = snapshot.turnClock,
        currentStopEventId = snapshot.currentStopEventId,
        lastStopEventId = snapshot.lastStopEventId,
        nextStopEventId = snapshot.nextStopEventId,
        completionEventId = snapshot.completionEventId,
        latestIndex = snapshot.latestIndex,
        revertClock = snapshot.revertClock.value,
        lifecycle = snapshot.lifecycle,
        now = snapshot.observedAt.toString(),
        contextWindow = contextWindow,
    )
    val encoded = CliJson.encodeToJsonElement(CliAgentStatusOutput.serializer(), output).jsonObject
    return JsonObject(encoded.filterKeys { it != "lifecycle" || output.lifecycle != null })
}

public actual fun projectAgentConfigGetResult(
    snapshot: AgentStatusSnapshotProjection,
    environments: List<EnvironmentDescriptor>,
    frozenDefaultModel: String?,
    configOptions: List<AcpConfigOption>,
): JsonObject {
    val prefix = snapshot.environmentName?.takeIf(String::isNotBlank)
        ?: resolveAgentCwdPrefix(environments, snapshot.cwd.environmentId)
    val runnerKind = snapshot.llmConfig.cliRunnerKind()
    return buildJsonObject {
        put("agent_id", snapshot.agentId.value)
        put("cwd", "$prefix:${snapshot.cwd.path}")
        put("runner_kind", runnerKind)
        put("llm_config", CliJson.encodeToJsonElement(RecordedLlmConfigJsonSerializer, snapshot.llmConfig))
        if (runnerKind == "acp") {
            frozenDefaultModel?.let { put("frozen_default_model", it) }
            if (configOptions.isNotEmpty()) {
                put("config_options", CliJson.encodeToJsonElement(ListSerializer(AcpConfigOption.serializer()), configOptions))
            }
        }
    }
}

public actual fun projectAgentStopOutput(
    agentId: AgentId,
    result: StopResult,
): CliRenderedOutput = when (result) {
    StopResult.Requested,
    StopResult.AlreadyRequested,
    StopResult.SettledParked,
    -> cliOperationSuccessOutput(
        result = buildJsonObject {
            put("agent_id", agentId.value)
            put("status", result.name)
        },
    )
    StopResult.LeaseChanged -> cliOperationFailureOutput(
        code = "stop_target_changed",
        message = "The running turn changed before Stop was applied.",
        phase = "stop",
        outcome = CliOperationOutcome.Rejected,
        agentId = agentId,
    )
    StopResult.TargetChanged -> cliOperationFailureOutput(
        code = "stop_target_changed",
        message = "The parked wait target changed before Stop was applied.",
        phase = "stop",
        outcome = CliOperationOutcome.Rejected,
        agentId = agentId,
    )
    StopResult.NoActiveLease -> cliOperationFailureOutput(
        code = "no_active_work",
        message = "The running turn had already ended before Stop was applied.",
        phase = "stop",
        outcome = CliOperationOutcome.Rejected,
        agentId = agentId,
    )
    StopResult.NoActiveWork -> cliOperationFailureOutput(
        code = "no_active_work",
        message = "The Agent has no active turn or stoppable parked wait.",
        phase = "stop",
        outcome = CliOperationOutcome.Rejected,
        agentId = agentId,
    )
}

public actual fun projectAgentThrowOutput(
    agentId: AgentId,
    result: StopResult,
): CliRenderedOutput = when (result) {
    StopResult.Requested,
    StopResult.AlreadyRequested,
    -> cliOperationSuccessOutput(
        result = buildJsonObject {
            put("agent_id", agentId.value)
            put("status", result.name)
        },
    )
    StopResult.NoActiveLease,
    StopResult.LeaseChanged,
    StopResult.SettledParked,
    StopResult.TargetChanged,
    StopResult.NoActiveWork,
    -> cliOperationFailureOutput(
        code = "stop_target_changed",
        message = "The running turn changed before Throw was applied.",
        phase = "throw",
        outcome = CliOperationOutcome.Rejected,
        agentId = agentId,
    )
}

public actual fun projectAgentForkResult(forkedRootAgentId: AgentId): JsonObject =
    buildJsonObject { put("root_agent_id", forkedRootAgentId.value) }

public actual fun projectAgentSqlSchemaOutput(outcome: AgentSqlSchemaWireOutcome): CliRenderedOutput = when (outcome) {
    is AgentSqlSchemaWireOutcome.Success -> cliOperationSuccessOutput(
        serializer = AgentSqlSchemaResult.serializer(),
        value = outcome.schema,
        json = AgentSqlResultJson,
    )
    is AgentSqlSchemaWireOutcome.Failure -> projectAgentSqlQueryOutput(
        result = outcome.result,
        phase = "schema",
        statusCode = null,
    )
}

public actual fun projectAgentSqlQueryOutput(
    result: AgentSqlQueryResult,
    phase: String,
    statusCode: Int?,
): CliRenderedOutput {
    val resolvedStatus = statusCode
        ?: if (result.error?.code == AgentSqlError.UNAVAILABLE) 503 else 200
    val encoded = AgentSqlResultJson.encodeToJsonElement(AgentSqlQueryResult.serializer(), result).jsonObject
    val diagnostic = result.error ?: return cliOperationSuccessOutput(encoded, statusCode = resolvedStatus)
    val outcome = when (diagnostic.code) {
        AgentSqlError.INVALID_INPUT,
        AgentSqlError.DENIED,
        -> CliOperationOutcome.Rejected
        AgentSqlError.TIMEOUT,
        AgentSqlError.VALUE_TOO_LARGE,
        AgentSqlError.UNAVAILABLE,
        AgentSqlError.QUERY_FAILED,
        -> CliOperationOutcome.Failed
    }
    return cliOperationFailureOutput(
        code = diagnostic.code.name,
        message = diagnostic.message.ifBlank { diagnostic.code.name },
        phase = phase,
        outcome = outcome,
        details = listOf(CliOperationErrorDetail("sql", JsonObject(encoded - "error"))),
        statusCode = resolvedStatus,
    )
}

public actual fun projectAskUserReceiptJson(receipt: AskUserReceipt): JsonObject =
    projectAskUserEntryJson(receipt.agentId, receipt.entry, receipt.revertClock)

public actual fun projectAskListOutput(receipts: List<AskUserReceipt>): CliRenderedOutput =
    cliOperationItemsOutput(JsonArray(receipts.map(::projectAskUserReceiptJson)))

public actual fun projectAskAnswerResult(
    agentId: AgentId,
    answered: AskUserEntry,
): JsonObject {
    val resolvedRevertClock = requireNotNull(answered.answer?.resolvedRevertClock) {
        "Answered AskUserEntry is missing resolvedRevertClock."
    }
    val entry = projectAskUserEntryJson(agentId, answered, resolvedRevertClock)
    return buildJsonObject {
        put("agent_id", agentId.value)
        put("ask_id", entry.getValue("ask_id"))
        put("resolved_revert_clock", entry.getValue("revert_clock"))
        put("resolved_event_id", entry.getValue("resolved_event_id"))
        put("entry", entry)
    }
}

public actual fun projectAskWaitOutput(response: RequestUserInputResponse): CliRenderedOutput =
    cliJsonOutput(RequestUserInputResponse.serializer(), response)

public actual fun projectEventOutcomeOutput(outcome: EventOutcome): CliRenderedOutput {
    val encoded = CliJson.encodeToJsonElement(EventOutcome.serializer(), outcome).jsonObject
    val publicEventId = when (outcome) {
        is EventOutcome.Occurred -> publicScriptEventId(outcome.eventId)
        is EventOutcome.TimedOut -> publicScriptEventId(outcome.eventId)
        is EventOutcome.Retired -> publicScriptEventId(outcome.eventId)
        is EventOutcome.DeliveryFailed -> null
    }
    val projected = if (publicEventId != null) {
        encoded + ("event_id" to JsonPrimitive(publicEventId))
    } else {
        encoded
    }
    if (outcome !is EventOutcome.Occurred) return cliJsonOutput(JsonObject(projected))
    val payload = outcome.publicPayloadElement().projectScriptExitPayloadIfKnown(outcome.eventId)
    return cliJsonOutput(JsonObject(projected - "payload_json" - "owner_agent_id" + ("payload" to payload)))
}

public actual fun projectEventAwaitOutput(result: AwaitEventWaitResult): CliRenderedOutput = when (result) {
    is AwaitEventWaitResult.Outcome -> projectEventOutcomeOutput(result.outcome)
    AwaitEventWaitResult.TurnEnded -> CliRenderedOutput(
        body = "",
        exitCode = 0,
        statusCode = 200,
        resultKind = CliResultKind.Raw,
    )
}

private fun JsonElement.projectScriptExitPayloadIfKnown(eventId: String): JsonElement {
    if (parseDynamicEventIdOrNull(eventId) !is DynamicEventId.Exited) return this
    val obj = this as? JsonObject ?: return this
    val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (type != "terminal_exited") return this
    return buildJsonObject {
        for ((key, value) in obj) {
            when (key) {
                "type" -> put("type", JsonPrimitive("script_run_exited"))
                "terminal_id" -> if ("run_id" !in obj) put("run_id", value) else put(key, value)
                "command" -> if ("script" !in obj) put("script", value) else put(key, value)
                else -> put(key, value)
            }
        }
    }
}

public actual fun projectHookListOutput(
    sectionHooks: List<Pair<CliHookSection, List<UserNotificationHook>>>,
    environments: List<EnvironmentDescriptor>,
): CliRenderedOutput {
    val envsById = environments.associateBy { it.environmentId.value }
    val rows = buildList {
        for ((section, hooks) in sectionHooks) {
            for (hook in hooks) {
                val env = envsById[hook.environmentId]
                add(
                    CliHookRow(
                        scope = section.token,
                        name = hook.name,
                        envName = env?.displayName,
                        envStatus = env?.status?.cliWireName() ?: "unknown",
                        enabled = hook.enabled,
                        command = hook.command,
                    ),
                )
            }
        }
    }
    return cliOperationItemsOutput(CliHookRow.serializer(), rows)
}

public actual fun projectHookAddResult(
    section: CliHookSection,
    name: String,
    envName: String?,
): JsonObject = CliJson.encodeToJsonElement(
    CliHookMutationResult.serializer(),
    CliHookMutationResult(scope = section.token, name = name, envName = envName),
).jsonObject

public actual fun projectHookAddReceiptResult(
    section: CliHookSection,
    receipt: SaveUserNotificationHookReceipt,
): JsonObject = projectHookAddResult(
    section = section,
    name = receipt.hook.name,
    envName = receipt.selectedEnvironmentName,
)

public actual fun projectHookRemoveOutput(
    section: CliHookSection,
    name: String,
    removed: Boolean,
): CliRenderedOutput = if (removed) {
    cliOperationSuccessOutput(
        CliHookMutationResult.serializer(),
        CliHookMutationResult(scope = section.token, name = name, removed = true),
    )
} else {
    cliOperationFailureOutput(
        code = "hook_not_found",
        message = "No ${section.token} hook named '$name' was found.",
        phase = "remove",
        outcome = CliOperationOutcome.Rejected,
    )
}

public actual fun projectGenerateImageOutput(result: GenerateImageResult): CliRenderedOutput =
    CliRenderedOutput(
        body = result.path.withFinalNewline(),
        exitCode = 0,
        statusCode = 200,
        resultKind = CliResultKind.Raw,
    )

public actual fun projectProviderSummaryResult(provider: ProviderSummary): JsonObject =
    CliJson.encodeToJsonElement(ProviderSummary.serializer(), provider).withCliOwner(provider.owner.cliOwner())

public actual fun projectProviderListResult(
    settings: SharedSettingsSnapshot,
    providers: List<ProviderSummary>,
): JsonObject {
    val effectiveSettings = settings.effective
    val defaultProviderId = when (val runner = (effectiveSettings.defaultRunner as? SettingChoice.Set)?.value) {
        is Recorded.Current -> (runner.value as? LlmConfig.Structured)?.providerId
        is Recorded.Legacy -> runner.value.providerId
        null -> null
    }
    return CliJson.encodeToJsonElement(
        CliProviderListOutput.serializer(),
        CliProviderListOutput(
            toolRouting = effectiveSettings.cliRouting(),
            defaultProviderId = defaultProviderId,
            items = providers.map(::projectProviderSummaryResult),
        ),
    ).jsonObject
}

public actual fun projectToolRoutingSettingsResult(settings: SharedSettingsSnapshot): JsonObject =
    CliJson.encodeToJsonElement(ToolRoutingSettings.serializer(), settings.effective.cliRouting()).jsonObject

public actual fun projectProviderRoutingPatchResult(
    webSearchProvider: SettingChoice<String>,
    imageProvider: SettingChoice<String>,
): JsonObject = buildJsonObject {
    put("webSearchProvider", CliJson.encodeToJsonElement(StringSettingChoiceSerializer, webSearchProvider))
    put("imageProvider", CliJson.encodeToJsonElement(StringSettingChoiceSerializer, imageProvider))
}

public actual fun projectProviderLoginResult(
    reloginProviderId: String?,
    status: String,
): JsonObject = CliJson.encodeToJsonElement(
    CliProviderLoginOutput.serializer(),
    CliProviderLoginOutput(status = status, reloginProviderId = reloginProviderId),
).jsonObject

public actual fun projectMcpListOutput(servers: List<McpManagedServerState>): CliRenderedOutput {
    val summaries = servers.map { state ->
        val owner = state.owner.cliOwner()
        CliMcpServerSummary(
            state = state.copy(owner = null),
            owner = owner,
            reservedNameConflict = state.serverName in CliContract.reservedTopLevelNames,
        )
    }
    return cliOperationItemsOutput(CliMcpServerSummary.serializer(), summaries)
}

public actual fun projectMcpStatusResult(
    state: McpManagedServerState,
    tools: List<McpCatalogTool>,
): JsonObject {
    val owner = state.owner.cliOwner()
    return CliJson.encodeToJsonElement(
        CliMcpServerDetail.serializer(),
        CliMcpServerDetail(
            state = state.copy(owner = null),
            owner = owner,
            reservedNameConflict = state.serverName in CliContract.reservedTopLevelNames,
            tools = tools,
        ),
    ).jsonObject
}

public actual fun projectMcpAddResult(
    name: String,
    transport: String,
    enabled: Boolean,
    envName: String?,
    oauthEnabled: Boolean?,
): JsonObject = CliJson.encodeToJsonElement(
    CliMcpAddOutput.serializer(),
    CliMcpAddOutput(
        name = name,
        transport = transport,
        enabled = enabled,
        envName = envName,
        oauthEnabled = oauthEnabled,
    ),
).jsonObject

public actual fun projectMcpRemoveResult(
    name: String,
    removed: Boolean,
): JsonObject = CliJson.encodeToJsonElement(
    CliMcpRemoveOutput.serializer(),
    CliMcpRemoveOutput(name = name, removed = removed),
).jsonObject

public actual fun projectMcpManagedServerStateResult(state: McpManagedServerState): JsonObject =
    CliJson.encodeToJsonElement(McpManagedServerState.serializer(), state).withCliOwner(state.owner.cliOwner())

public actual fun projectMcpLogoutResult(
    name: String,
    loggedOut: Boolean,
): JsonObject = CliJson.encodeToJsonElement(
    CliMcpLogoutOutput.serializer(),
    CliMcpLogoutOutput(name = name, loggedOut = loggedOut),
).jsonObject

public actual fun projectMcpLoginResult(
    name: String,
    status: String,
): JsonObject = CliJson.encodeToJsonElement(
    CliMcpLoginOutput.serializer(),
    CliMcpLoginOutput(name = name, status = status),
).jsonObject

public actual fun projectMcpAddOAuthFailureOutput(
    serverName: String,
    code: String,
    message: String,
    phase: String,
    outcome: CliOperationOutcome,
    statusCode: Int,
): CliRenderedOutput = cliOperationFailureOutput(
    code = code,
    message = message,
    phase = phase,
    outcome = outcome,
    details = listOf(
        CliOperationErrorDetail(
            type = "mcp_oauth",
            data = buildJsonObject {
                put("name", serverName)
                put("saved", true)
            },
        ),
    ),
    statusCode = statusCode,
)

public actual fun projectDynamicMcpServerHelpOutput(
    server: String,
    tools: List<McpCatalogTool>,
): CliRenderedOutput {
    val summary = tools.firstOrNull()?.serverInstructions.orEmpty()
        .ifBlank { "MCP tools on ${CliContract.formatCliArg(server)}." }
    val text = CliContract.renderDynamicMcpServerHelp(
        server = server,
        summary = summary,
        tools = tools.map { DynamicMcpTool(it.toolName, it.description) },
    )
    return CliRenderedOutput(
        body = text.withFinalNewline(),
        exitCode = 0,
        statusCode = 200,
        resultKind = CliResultKind.Raw,
    )
}

public actual fun projectDynamicMcpToolHelpOutput(
    server: String,
    tool: McpCatalogTool,
    options: CliParseOptions,
): CliRenderedOutput {
    val text = CliContract.renderDynamicMcpToolHelp(
        server = server,
        tool = DynamicMcpTool(
            name = tool.toolName,
            summary = tool.description,
            inputSchemaJson = CliJson.encodeToString(McpCatalogSchemaSerializer, tool.inputSchema),
        ),
        options = options,
    )
    return CliRenderedOutput(
        body = text.withFinalNewline(),
        exitCode = 0,
        statusCode = 200,
        resultKind = CliResultKind.Raw,
    )
}

public actual fun projectDynamicMcpCallOutput(result: CallToolResult): CliRenderedOutput =
    cliJsonOutput(CallToolResult.serializer(), result)

private fun McpManagedServerState.stdioTargetForCli(): String =
    stdioEnvironmentId?.let { "stdio environment '$it'" } ?: "the target environment"

private fun McpAuthenticationState.describeForCli(): String = when (this) {
    McpAuthenticationState.NotConfigured -> "not configured"
    McpAuthenticationState.LoginRequired -> "login required"
    McpAuthenticationState.ReauthorizationRequired -> "reauthorization required"
    McpAuthenticationState.Authorizing -> "authorizing"
    McpAuthenticationState.Authorized -> "authorized"
    McpAuthenticationState.Refreshing -> "refreshing"
    is McpAuthenticationState.Failed -> "failed: $message"
}

public actual fun formatUnavailableMcpServerDiagnostic(
    serverName: String,
    state: McpManagedServerState?,
    allServers: List<McpManagedServerState>,
    connectTimeout: Duration,
): String {
    val formattedName = CliContract.formatCliArg(serverName)
    if (state == null) {
        val available = allServers.map { it.serverName }.filter(CliContract::isDynamicCandidate)
        return if (available.isNotEmpty()) {
            "MCP server $formattedName is not configured. Mountable MCP servers: " +
                "${available.joinToString(", ", transform = CliContract::formatCliArg)}. " +
                "Run 'kodex mcp list' or 'kodex --help' for available commands."
        } else {
            "MCP server $formattedName is not configured. No mountable MCP servers are available as CLI commands; " +
                "run 'kodex mcp list' to inspect configured servers or 'kodex --help' for built-in commands."
        }
    }
    fun writeCommand(action: String) = CliContract.formatMcpManagementCommand(
        if (state.owner is ResourceOwner.Tenant) "$action --scope tenant" else action,
        serverName,
    )
    if (!state.enabled) {
        return "MCP server $formattedName is disabled. Enable it with:\n" +
            writeCommand("enable")
    }
    return when (val connection = state.connection) {
        McpClientState.AuthenticationBlocked ->
            "MCP server $formattedName requires authentication (${state.authentication.describeForCli()}). Inspect it with:\n" +
                CliContract.formatMcpManagementCommand("status", serverName)
        null, McpClientState.Connecting, McpClientState.Initializing -> {
            val status = if (connection == McpClientState.Initializing) {
                "still initializing on ${state.stdioTargetForCli()}"
            } else {
                "still connecting"
            }
            "MCP server $formattedName is $status and did not become ready within $connectTimeout. Inspect it with:\n" +
                CliContract.formatMcpManagementCommand("status", serverName)
        }
        is McpClientState.Failed -> when (connection.reason) {
            McpClientFailureReason.EnvironmentOffline ->
                "MCP server $formattedName is unavailable: ${state.stdioTargetForCli()} is offline. " +
                    "Start its daemon with 'kodex daemon run' or select an online environment in backend settings."
            else ->
                "MCP server $formattedName failed to connect (${connection.reason}). Inspect or reconnect it with:\n" +
                    "${CliContract.formatMcpManagementCommand("status", serverName)}\n" +
                    writeCommand("reconnect")
        }
        McpClientState.Closed ->
            "MCP server $formattedName is closed and unavailable. Inspect or reconnect it with:\n" +
                "${CliContract.formatMcpManagementCommand("status", serverName)}\n" +
                writeCommand("reconnect")
        McpClientState.Healthy ->
            "MCP server $formattedName is connected but publishes no tools."
    }
}

public actual fun projectScheduleRecordResult(record: ScheduleRecord): JsonObject =
    CliJson.encodeToJsonElement(ScheduleRecord.serializer(), record).jsonObject

public actual fun projectAgentSchedulesOutput(records: List<ScheduleRecord>): CliRenderedOutput =
    cliOperationItemsOutput(ScheduleRecord.serializer(), records)

public actual fun projectAllSchedulesOutput(entries: List<ManagedScheduleEntry>): CliRenderedOutput =
    cliOperationItemsOutput(
        CliManagedScheduleEntry.serializer(),
        entries.map {
            CliManagedScheduleEntry(
                record = it.record,
                rootAgentId = it.record.agentId,
                sessionName = it.sessionName,
                cwd = it.cwd,
                environmentId = it.environmentId,
            )
        },
    )

public actual fun projectScheduleDeleteOutput(
    scheduleId: Long,
    deleted: Boolean,
): CliRenderedOutput = if (deleted) {
    cliOperationSuccessOutput(projectScheduleDeleteResult(scheduleId = scheduleId, deleted = true))
} else {
    cliOperationBusinessFailureOutput(
        code = BusinessErrorCode.SCHEDULE_NOT_FOUND,
        phase = "delete",
        message = "Schedule $scheduleId was not found.",
        outcome = CliOperationOutcome.Rejected,
    )
}

public actual fun projectScriptReadOutput(slice: StdoutSlice): CliRenderedOutput =
    CliRenderedOutput(
        body = slice.renderedText(),
        exitCode = 0,
        statusCode = 200,
        resultKind = CliResultKind.Raw,
    )

public actual fun projectSearchOutput(response: SearchResponse): CliRenderedOutput =
    CliRenderedOutput(
        body = response.output.withFinalNewline(),
        exitCode = 0,
        statusCode = 200,
        resultKind = CliResultKind.Raw,
    )

public actual fun projectSettingsGetOutput(
    scope: CliScope,
    snapshot: SharedSettingsSnapshot,
    environments: List<EnvironmentDescriptor>,
): CliRenderedOutput = when (scope) {
    CliScope.User -> cliOperationSuccessOutput(
        CliUserSettingsDocument.serializer(),
        projectUserSettings(snapshot, environments),
    )
    CliScope.Tenant -> cliOperationSuccessOutput(
        CliTenantSettingsDocument.serializer(),
        projectTenantSettings(snapshot, environments),
    )
    CliScope.Effective -> cliOperationSuccessOutput(
        CliEffectiveSettingsDocument.serializer(),
        projectEffectiveSettings(snapshot, environments),
    )
}

public actual fun projectSettingsSetOutput(saved: SharedSettingsSnapshot?): CliRenderedOutput =
    if (saved != null) {
        cliOperationSuccessOutput()
    } else {
        cliOperationFailureOutput(
            code = "settings_conflict",
            message = "Settings changed. Read the layer again before retrying.",
            phase = "settings",
            outcome = CliOperationOutcome.Rejected,
            statusCode = 409,
        )
    }

public actual fun projectSettingsEditRejectedOutput(rejected: CliSettingsEditRejected): CliRenderedOutput =
    cliOperationFailureOutput(
        code = rejected.code,
        message = rejected.message,
        phase = "settings",
        outcome = CliOperationOutcome.Rejected,
        statusCode = rejected.statusCode,
    )

public actual fun projectToolListOutput(dynamicCommands: List<DynamicMcpCommand>): CliRenderedOutput =
    CliRenderedOutput(
        body = CliContract.renderToolList(dynamicCommands = dynamicCommands),
        exitCode = 0,
        statusCode = 200,
        resultKind = CliResultKind.Raw,
    )
