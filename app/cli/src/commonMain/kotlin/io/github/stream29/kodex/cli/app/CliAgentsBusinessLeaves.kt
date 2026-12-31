@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.progressNoteProblem
import io.github.stream29.kodex.agentstorage.contract.AgentSqlDiagnostic
import io.github.stream29.kodex.agentstorage.contract.AgentSqlError
import io.github.stream29.kodex.agentstorage.contract.AgentSqlInputBytes
import io.github.stream29.kodex.agentstorage.contract.AgentSqlQueryResult
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.cli.contract.CLI_CWD_USAGE
import io.github.stream29.kodex.cli.contract.CliArguments
import io.github.stream29.kodex.cli.contract.CliLlmKind
import io.github.stream29.kodex.cli.contract.CliOperationRejected
import io.github.stream29.kodex.cli.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.contract.hasValidCliCwdSyntax
import io.github.stream29.kodex.cli.contract.normalizeCliSingleLineAgentName
import io.github.stream29.kodex.cli.contract.parseCliLlmKind
import io.github.stream29.kodex.cli.contract.parseCliServiceTier
import io.github.stream29.kodex.cli.contract.parseKnownReasoningEffort
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.contract.http.BusinessRejectionDetail
import io.github.stream29.kodex.rpc.contract.http.BusinessTargetRejectionReason
import io.github.stream29.kodex.rpc.models.AgentCommitsQuery
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentListQuery
import io.github.stream29.kodex.rpc.models.AgentSqlQueryRequest
import io.github.stream29.kodex.rpc.models.AgentStatusSnapshotProjection
import io.github.stream29.kodex.rpc.models.AgentStatusSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentTargetToken
import io.github.stream29.kodex.rpc.models.CliRunnerInput
import io.github.stream29.kodex.rpc.models.CliWorkspaceInput
import io.github.stream29.kodex.rpc.models.CommitProgressRequest
import io.github.stream29.kodex.rpc.models.CompactResultQuery
import io.github.stream29.kodex.rpc.models.OrchestratedSpawnMode
import io.github.stream29.kodex.rpc.models.OrchestratedSpawnRequest
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.rpc.models.ThrowTurnRequest
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlin.uuid.Uuid

private const val MissingAgentTargetUsage: String =
    "Specify --agent or use an Agent execution context."

/**
 * Registers the 15 remaining native CLI `agent` domain leaves (`AgentSubmit` is registered in
 * `CliInitialBusinessLeaves`) strictly over shared `GlobalBusiness` / `AgentBusiness` ports.
 */
internal fun CliBusinessLeafRegistryBuilder.registerAgentsLeaves() {
    // 1. agent spawn -> G151 (root via --root or no live source; direct child when invoked).
    command(CliCommandId.AgentSpawn) { context, arguments ->
        context.operationPhase = "spawn"
        val isRoot = arguments.flag("--root")
        val normalizedName = arguments.option("--name")?.let { raw ->
            normalizeCliSingleLineAgentName(raw)
                ?: throw CliBusinessUsageException("Name must be non-blank single-line text.")
        }
        val parsedAcpOverrides = arguments.requireParsed<ParsedStaticArgs.AcpOverrides>().entries
        val spawn = parseAgentSpawnOptions(arguments, parsedAcpOverrides, allowLlmKind = false)
        val hasCallerSource = context.callerAgentIdOrNull != null && context.callerInvocationIdOrNull != null
        val expectsSubagent = !isRoot && hasCallerSource
        if (expectsSubagent) {
            if (normalizedName == null) {
                throw CliBusinessUsageException("Missing required --name.")
            }
            if (arguments.option("--message") == null &&
                arguments.option("--file") == null &&
                !arguments.flag("--stdin")
            ) {
                throw CliBusinessUsageException("Specify --message, --file, or --stdin.")
            }
        }
        val resolvedText = context.resolveTextSlotForCommand(CliCommandId.AgentSpawn, arguments)
        val initialMessage: String?
        val initialMessageFile: RemoteFileRef?
        when (val slot = resolvedText.slot) {
            is CliResolvedTextSlot.InlineText -> {
                if (expectsSubagent) {
                    if (slot.text.isBlank()) {
                        throw CliBusinessUsageException("Task text must not be blank.")
                    }
                } else if (slot.text.isEmpty()) {
                    throw CliBusinessUsageException("Initial message must not be empty.")
                }
                initialMessage = slot.text
                initialMessageFile = null
            }
            is CliResolvedTextSlot.RemoteFileRef -> {
                initialMessage = null
                initialMessageFile = context.validatedRemoteFileRef(slot.rawPath)
            }
            CliResolvedTextSlot.Absent -> {
                initialMessage = null
                initialMessageFile = null
            }
        }
        val request = OrchestratedSpawnRequest(
            mode = if (isRoot) OrchestratedSpawnMode.Root else OrchestratedSpawnMode.DeriveIfInvoked,
            callerHint = context.callerHintOrNull,
            name = normalizedName,
            cwd = spawn.cwd?.let(CliWorkspaceInput::Raw),
            runner = spawn.toCliRunnerInput(),
            initialMessage = initialMessage,
            initialMessageFile = initialMessageFile,
        )
        val result = context.global.orchestratedSpawn(request)
        CliLocalOutput.orchestratedSpawn(result)
    }

    // 2. agent list -> G153 (filtered pagination with batch-projected environment names).
    command(CliCommandId.AgentList) { context, arguments ->
        context.operationPhase = "list"
        val parsed = arguments.requireParsed<ParsedStaticArgs.AgentList>()
        val page = context.global.listAgents(
            AgentListQuery(
                parentAgentId = parsed.parentAgentId?.let(::AgentId),
                sessionTypes = parsed.sessionTypes,
                offset = parsed.offset,
                limit = parsed.limit,
            ),
        )
        CliLocalOutput.agentList(page)
    }

    // 3. agent read -> A76 (filtered, grouped commit read with part_index preservation).
    command(CliCommandId.AgentRead) { context, arguments ->
        val target = arguments.requiredAgentId()
        val parsed = arguments.requireParsed<ParsedStaticArgs.AgentRead>()
        context.operationPhase = "read"
        context.activeAgentId = target
        val page = context.agent.readCommits(
            agentId = target,
            query = AgentCommitsQuery(
                types = parsed.types,
                from = parsed.from,
                to = parsed.to,
                first = parsed.first,
                last = parsed.last,
            ),
        )
        CliLocalOutput.agentRead(target, page)
    }

    // 4. agent rename -> A43 (204 write; projects shared canonical single-line name locally).
    command(CliCommandId.AgentRename) { context, arguments ->
        val target = arguments.requiredAgentId()
        val canonicalName = arguments.requireParsed<ParsedStaticArgs.Name>().value
        context.operationPhase = "rename"
        context.activeAgentId = target
        context.agent.renameAgent(target, canonicalName)
        CliLocalOutput.agentRename(target, canonicalName)
    }

    // 5. agent status -> A71 (--compact-command, never retired A70) or A77 (+ G95 when model budget applies).
    command(CliCommandId.AgentStatus) { context, arguments ->
        val target = arguments.requiredAgentId()
        context.operationPhase = "status"
        context.activeAgentId = target
        val compactCommandId = arguments.option("--compact-command")
        if (compactCommandId != null) {
            if (compactCommandId.isBlank() || '\u0000' in compactCommandId) {
                throw CliBusinessUsageException("--compact-command must not be blank or contain NUL.")
            }
            val targetRevertClock = arguments.option("--revert-clock")?.let { raw ->
                raw.toLongOrNull()?.takeIf { it >= 0L }?.let(::RevertClock)
                    ?: throw CliBusinessUsageException("--revert-clock must be a non-negative integer.")
            }
            val result = context.agent.compactResult(
                agentId = target,
                request = CompactResultQuery(
                    commandId = compactCommandId,
                    targetRevertClock = targetRevertClock,
                ),
            )
            return@command CliLocalOutput.agentCompactionStatus(target, result)
        }
        val snapshot = context.agent.statusSnapshot(
            AgentStatusSnapshotQuery(
                agentId = target,
                callerHint = context.callerHintOrNull,
                includeLiveLease = true,
            ),
        )
        val needsCatalogs = when (val recorded = snapshot.llmConfig) {
            is Recorded.Current -> recorded.value !is LlmConfig.Acp
            is Recorded.Legacy -> true
        }
        val catalogs = if (needsCatalogs) {
            context.global.getProviderCatalogsFlow().first()
        } else {
            emptyList()
        }
        CliLocalOutput.agentStatus(snapshot = snapshot, catalogs = catalogs)
    }

    // 6. agent config get -> A77 (includeLiveLease = false; forwards ACP frozen_default_model and config_options).
    command(CliCommandId.AgentConfigGet) { context, arguments ->
        context.operationPhase = "config_get"
        val explicitTarget = arguments.explicitAgentId?.let(::AgentId)
        context.activeAgentId = explicitTarget ?: context.callerAgentIdOrNull
        val snapshot = resolveTargetStatusSnapshot(
            context = context,
            explicitTarget = explicitTarget,
        )
        context.activeAgentId = snapshot.agentId
        CliLocalOutput.agentConfigGet(
            snapshot = snapshot,
            frozenDefaultModel = snapshot.acpFrozenDefaultModel,
            configOptions = snapshot.acpConfigOptions,
        )
    }

    // 7. agent config set -> A61 (atomic Current-head resolution, rawCwd, bare provider, same-head preflight, and self).
    command(CliCommandId.AgentConfigSet) { context, arguments ->
        context.operationPhase = "preflight"
        val parsedStatic = arguments.requireParsed<ParsedStaticArgs.ConfigSet>()
        val parsed = parseAgentSpawnOptions(arguments, parsedStatic.acpOverrides, allowLlmKind = true)
        if (parsed.cwd == null && !parsed.hasProviderOptions && !parsed.hasAcpOptions) {
            throw CliBusinessUsageException("Provide --cwd or a complete model/ACP configuration.")
        }
        val explicitTarget = arguments.explicitAgentId?.let(::AgentId)
        val targetToken: AgentTargetToken
        val resultAgentId: AgentId
        if (explicitTarget != null) {
            targetToken = AgentTargetToken.of(explicitTarget)
            resultAgentId = explicitTarget
        } else {
            targetToken = AgentTargetToken.Self
            resultAgentId = when {
                context.callerAgentIdOrNull != null -> context.callerAgentIdOrNull
                context.config.credentialSource !is CloudCredentialSource.Environment ->
                    throw CliBusinessUsageException(MissingAgentTargetUsage)
                else -> resolveTargetStatusSnapshot(context = context, explicitTarget = null).agentId
            }
        }
        context.activeAgentId = resultAgentId

        var explicitIntent: ExecutionConfigurationIntent? = null
        var unresolvedProvider: TurnControlRequests.UnresolvedProvider? = null
        when {
            parsed.hasAcpOptions -> {
                val clientId = parsed.acpClientConfigId
                    ?: throw CliBusinessUsageException("--acp-client is required when specifying --acp-config.")
                explicitIntent = ExecutionConfigurationIntent.Target(
                    cwd = null,
                    config = LlmConfig.Acp(clientId, parsed.acpConfigOverrides),
                )
            }
            parsed.hasProviderOptions -> {
                val providerId = parsed.providerId
                    ?: throw CliBusinessUsageException("--provider is required when specifying model options.")
                val model = parsed.model
                    ?: throw CliBusinessUsageException("--model is required when specifying --provider.")
                val explicitKind = parsed.llmKind
                if (explicitKind != null) {
                    val config = buildStructuredConfigForKind(
                        kind = explicitKind,
                        providerId = providerId,
                        model = model,
                        effort = parsed.reasoningEffort,
                        tier = parsed.serviceTier,
                    )
                    explicitIntent = ExecutionConfigurationIntent.Target(cwd = null, config = config)
                } else {
                    unresolvedProvider = TurnControlRequests.UnresolvedProvider(
                        providerId = providerId,
                        model = model,
                        effort = parsed.reasoningEffort,
                        tier = parsed.serviceTier,
                    )
                }
            }
        }

        val request = TurnControlRequests.SwitchLlm(
            commandId = Uuid.generateV7().toString(),
            targetRevertClock = null,
            intent = explicitIntent,
            resume = parsedStatic.resume,
            useCurrentRevertClock = true,
            rawCwd = parsed.cwd,
            unresolvedProvider = unresolvedProvider,
            callerHint = if (explicitTarget == null) context.turnControlCallerHintOrNull() else null,
        )
        val receipt = try {
            context.agent.switchLlmTarget(target = targetToken, request = request)
        } catch (failure: BusinessCallException) {
            if (explicitTarget == null && failure.isMissingTargetRejection()) {
                throw CliBusinessUsageException(MissingAgentTargetUsage)
            }
            throw failure
        }
        CliLocalOutput.agentConfigSet(resultAgentId, receipt)
    }

    // 8. agent commit -> A74 (-m/--message only; never accepts --stdin or --file).
    command(CliCommandId.AgentCommit) { context, arguments ->
        context.operationPhase = "commit"
        val message = arguments.option("--message")
            ?: throw CliBusinessUsageException("--message is required.")
        progressNoteProblem(message)?.let { throw CliBusinessUsageException(it) }
        val explicitTarget = arguments.explicitAgentId?.let(::AgentId)
        val resultAgentId = when {
            explicitTarget != null -> explicitTarget
            context.callerAgentIdOrNull != null -> context.callerAgentIdOrNull
            context.config.credentialSource !is CloudCredentialSource.Environment ->
                throw CliBusinessUsageException(MissingAgentTargetUsage)
            else -> resolveTargetStatusSnapshot(context = context, explicitTarget = null).agentId
        }
        context.activeAgentId = resultAgentId
        val accepted = try {
            context.agent.commitProgress(
                CommitProgressRequest(
                    commandId = Uuid.generateV7().toString(),
                    message = message,
                    targetAgentId = explicitTarget,
                    callerHint = context.callerHintOrNull,
                ),
            )
        } catch (failure: BusinessCallException) {
            if (failure.isMissingTargetRejection()) {
                throw CliBusinessUsageException(MissingAgentTargetUsage)
            }
            throw failure
        }
        CliLocalOutput.agentCommit(resultAgentId, accepted)
    }

    // 9. agent resume -> A59 (nullable targetRevertClock = null; 202 accepted).
    command(CliCommandId.AgentResume) { context, arguments ->
        val target = arguments.requiredAgentId()
        context.operationPhase = "resume"
        context.activeAgentId = target
        val accepted = context.agent.resume(
            agentId = target,
            request = TurnControlRequests.AtRevertClock(
                commandId = Uuid.generateV7().toString(),
                targetRevertClock = null,
            ),
        )
        CliLocalOutput.agentResume(target, accepted)
    }

    // 10. agent stop -> A65 (atomic single-selection Current stop for active lease or parked AwaitPending).
    command(CliCommandId.AgentStop) { context, arguments ->
        val target = arguments.requiredAgentId()
        context.operationPhase = "stop"
        context.activeAgentId = target
        val result = context.agent.stop(
            agentId = target,
            request = AgentControlStopRequest(selectCurrentTarget = true),
        )
        CliLocalOutput.agentStop(target, result)
    }

    // 11. agent throw -> A75 (only calling Agent's active invocation; fixes lease before VFS file read).
    command(CliCommandId.AgentThrow) { context, arguments ->
        context.operationPhase = "throw"
        val inlineOption = arguments.option("--message")
        if (inlineOption != null && (inlineOption.isBlank() || '\u0000' in inlineOption)) {
            throw CliBusinessUsageException("Failure message must not be blank or contain NUL.")
        }
        val knownAgentId = when {
            context.callerAgentIdOrNull != null -> context.callerAgentIdOrNull
            context.config.credentialSource is CloudCredentialSource.Environment -> try {
                context.agent.statusSnapshot(
                    AgentStatusSnapshotQuery(
                        agentId = null,
                        callerHint = null,
                        includeLiveLease = false,
                    ),
                ).agentId
            } catch (failure: BusinessCallException) {
                if (failure.isMissingTargetRejection()) {
                    throw CliOperationRejected(
                        "invalid_source",
                        "Throw requires the calling Agent's own invocation.",
                    )
                }
                throw failure
            }
            else -> null
        }
        context.activeAgentId = knownAgentId
        val resolvedText = context.resolveTextSlotForCommand(CliCommandId.AgentThrow, arguments)
        val request = when (val slot = resolvedText.slot) {
            is CliResolvedTextSlot.InlineText -> {
                if (slot.text.isBlank() || '\u0000' in slot.text) {
                    throw CliBusinessUsageException("Failure message must not be blank or contain NUL.")
                }
                ThrowTurnRequest(
                    message = slot.text,
                    callerHint = context.callerHintOrNull,
                )
            }
            is CliResolvedTextSlot.RemoteFileRef ->
                ThrowTurnRequest(
                    messageFile = context.validatedRemoteFileRef(slot.rawPath),
                    callerHint = context.callerHintOrNull,
                )
            CliResolvedTextSlot.Absent ->
                throw CliBusinessUsageException("Specify --message, --file, or --stdin.")
        }
        val result = context.agent.throwTurn(request)
        context.markWriteOrStreamStarted()
        val outputAgentId = knownAgentId
            ?: context.agent.statusSnapshot(
                AgentStatusSnapshotQuery(
                    agentId = null,
                    callerHint = context.callerHintOrNull,
                    includeLiveLease = false,
                ),
            ).agentId
        context.activeAgentId = outputAgentId
        CliLocalOutput.agentThrow(outputAgentId, result)
    }

    // 12. agent fork -> G56 (AgentForkSelection.Whole without fake indices).
    command(CliCommandId.AgentFork) { context, arguments ->
        val target = arguments.requiredAgentId()
        context.operationPhase = "fork"
        context.activeAgentId = target
        val forkedRootAgentId = context.global.forkAgent(target)
        CliLocalOutput.agentFork(forkedRootAgentId)
    }

    // 13. agent compact -> A60 (nullable targetRevertClock = null; preserves optional --resume intent; 202 accepted).
    command(CliCommandId.AgentCompact) { context, arguments ->
        val target = arguments.requiredAgentId()
        val resume = arguments.requireParsed<ParsedStaticArgs.Resume>().value
        context.operationPhase = "compact"
        context.activeAgentId = target
        val accepted = context.agent.compact(
            agentId = target,
            request = TurnControlRequests.Compact(
                commandId = Uuid.generateV7().toString(),
                targetRevertClock = null,
                resume = resume,
            ),
        )
        CliLocalOutput.agentCompact(target, accepted)
    }

    // 14. agent revert -> A62 (atomic Current revert_clock admission via revertAtCurrentClock; no A77 pre-read).
    command(CliCommandId.AgentRevert) { context, arguments ->
        val target = arguments.requiredAgentId()
        val parsed = arguments.requireParsed<ParsedStaticArgs.AgentRevert>()
        context.operationPhase = "revert"
        context.activeAgentId = target
        val accepted = context.agent.revertTo(
            agentId = target,
            request = TurnControlRequests.RevertTo(
                commandId = Uuid.generateV7().toString(),
                targetRevertClock = null,
                untilExclusive = parsed.untilExclusive,
                resume = parsed.resume,
                useCurrentRevertClock = true,
            ),
        )
        CliLocalOutput.agentRevert(target, accepted)
    }

    // 15. agent sql -> G164 (--schema) / G165 (--query | --file | --stdin; 64 KiB read-only budget).
    command(CliCommandId.AgentSql) { context, arguments ->
        val useSchema = arguments.flag("--schema")
        val phase = if (useSchema) "schema" else "query"
        context.operationPhase = phase
        if (useSchema) {
            return@command executeAgentSql(phase) {
                CliLocalOutput.agentSqlSchema(context.global.readAgentSqlSchema())
            }
        }
        val resolvedText = context.resolveTextSlotForCommand(CliCommandId.AgentSql, arguments)
        val request = when (val slot = resolvedText.slot) {
            is CliResolvedTextSlot.InlineText -> {
                val byteCount = try {
                    BusinessUtf8.byteCount(slot.text)
                } catch (_: IllegalArgumentException) {
                    throw CliBusinessUsageException("--query must contain valid UTF-8 text.")
                }
                if (byteCount > AgentSqlInputBytes.toUInt()) {
                    throw CliBusinessUsageException("--query exceeds $AgentSqlInputBytes UTF-8 bytes.")
                }
                AgentSqlQueryRequest(
                    query = slot.text,
                    callerHint = context.callerHintOrNull,
                )
            }
            is CliResolvedTextSlot.RemoteFileRef ->
                AgentSqlQueryRequest(
                    queryFile = context.validatedRemoteFileRef(slot.rawPath),
                    callerHint = context.callerHintOrNull,
                )
            CliResolvedTextSlot.Absent ->
                throw CliBusinessUsageException("Specify --query, --file, --stdin, or --schema.")
        }
        executeAgentSql(phase) {
            CliLocalOutput.agentSqlQuery(
                result = context.global.queryAgentSql(request),
                phase = phase,
            )
        }
    }
}

private data class ParsedAgentSpawnOptions(
    val cwd: String?,
    val providerId: String?,
    val llmKind: CliLlmKind?,
    val acpClientConfigId: String?,
    val acpConfigOverrides: Map<String, String>,
    val model: OpenAiModelId?,
    val reasoningEffort: ReasoningEffort.Known?,
    val serviceTier: ServiceTier?,
) {
    val hasProviderOptions: Boolean
        get() = providerId != null || llmKind != null || model != null || reasoningEffort != null || serviceTier != null

    val hasAcpOptions: Boolean
        get() = acpClientConfigId != null || acpConfigOverrides.isNotEmpty()

    fun toCliRunnerInput(): CliRunnerInput? = when {
        hasAcpOptions -> CliRunnerInput.Resolved(
            LlmConfig.Acp(
                clientConfigId = checkNotNull(acpClientConfigId) { "Missing validated ACP client profile ID." },
                overrides = acpConfigOverrides,
            ),
        )
        hasProviderOptions -> CliRunnerInput.UnresolvedProvider(
            providerId = checkNotNull(providerId) { "Missing validated provider ID." },
            model = checkNotNull(model) { "Missing validated model ID." },
            effort = reasoningEffort,
            tier = serviceTier,
        )
        else -> null
    }
}

private fun parseAgentSpawnOptions(
    arguments: CliArguments,
    validatedAcpOverrides: List<Pair<String, String>>,
    allowLlmKind: Boolean,
): ParsedAgentSpawnOptions {
    val cwd = arguments.option("--cwd")?.also { raw ->
        if (raw.isBlank()) throw CliBusinessUsageException("Working directory must not be blank.")
        if ('\u0000' in raw) throw CliBusinessUsageException("Working directory must not contain NUL bytes.")
        if (!hasValidCliCwdSyntax(raw)) throw CliBusinessUsageException(CLI_CWD_USAGE)
    }
    val providerId = arguments.option("--provider")?.trim()?.also {
        if (it.isEmpty()) throw CliBusinessUsageException("Provider ID must not be blank.")
    }
    val llmKind = arguments.option("--llm-kind")?.let { raw ->
        if (!allowLlmKind) {
            throw CliBusinessUsageException("--llm-kind is only supported by 'kodex agent config set'.")
        }
        parseCliLlmKind(raw)
            ?: throw CliBusinessUsageException("Invalid --llm-kind '$raw'; expected codex, deepseek, or gemini.")
    }
    val acpClientId = arguments.option("--acp-client")?.trim()?.also {
        if (it.isEmpty()) throw CliBusinessUsageException("ACP client profile ID must not be blank.")
    }
    val acpOverrides = buildMap {
        for ((key, value) in validatedAcpOverrides) {
            if (key.isBlank()) {
                throw CliBusinessUsageException("--acp-config requires KEY=VALUE with a non-blank key.")
            }
            if (key in this) {
                throw CliBusinessUsageException("Duplicate --acp-config key '$key'.")
            }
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
    val parsed = ParsedAgentSpawnOptions(
        cwd = cwd,
        providerId = providerId,
        llmKind = llmKind,
        acpClientConfigId = acpClientId,
        acpConfigOverrides = acpOverrides,
        model = model,
        reasoningEffort = effort,
        serviceTier = tier,
    )
    if (parsed.hasProviderOptions && parsed.hasAcpOptions) {
        throw CliBusinessUsageException("Provider and model options cannot be used with ACP options.")
    }
    if (parsed.hasAcpOptions && parsed.acpClientConfigId == null) {
        throw CliBusinessUsageException("--acp-client is required when specifying --acp-config.")
    }
    if (parsed.hasProviderOptions) {
        if (parsed.providerId == null) {
            throw CliBusinessUsageException("--provider is required when specifying model options.")
        }
        if (parsed.model == null) {
            throw CliBusinessUsageException("--model is required when specifying --provider.")
        }
    }
    return parsed
}

private fun buildStructuredConfigForKind(
    kind: CliLlmKind,
    providerId: String,
    model: OpenAiModelId,
    effort: ReasoningEffort.Known?,
    tier: ServiceTier?,
): LlmConfig.Structured = when (kind) {
    CliLlmKind.Codex -> {
        val resolvedEffort = effort
            ?: throw CliBusinessUsageException("--reasoning-effort is required for --llm-kind codex.")
        LlmConfig.Codex(providerId, model, resolvedEffort, tier)
    }
    CliLlmKind.DeepSeek -> {
        if (tier != null) {
            throw CliBusinessUsageException("--service-tier is not supported for --llm-kind deepseek.")
        }
        val resolvedEffort = effort
            ?: throw CliBusinessUsageException("--reasoning-effort is required for --llm-kind deepseek.")
        LlmConfig.DeepSeek(providerId, model, resolvedEffort)
    }
    CliLlmKind.Gemini -> {
        if (tier != null) {
            throw CliBusinessUsageException("--service-tier is not supported for --llm-kind gemini.")
        }
        LlmConfig.Gemini(providerId, model, thinkingLevel = effort)
    }
}

private fun CliBusinessLeafContext.validatedRemoteFileRef(rawPath: String): RemoteFileRef {
    if (rawPath.isBlank() || '\u0000' in rawPath) {
        throw CliBusinessUsageException("Invalid --file path.")
    }
    return remoteFileRef(rawPath)
}

private fun CliBusinessLeafContext.turnControlCallerHintOrNull(): TurnControlRequests.CallerHint? =
    callerHintOrNull?.let { hint ->
        TurnControlRequests.CallerHint(
            agentId = hint.agentId,
            invocationId = hint.invocationId,
        )
    }

private suspend fun resolveTargetStatusSnapshot(
    context: CliBusinessLeafContext,
    explicitTarget: AgentId?,
): AgentStatusSnapshotProjection {
    if (explicitTarget == null &&
        context.callerAgentIdOrNull == null &&
        context.config.credentialSource !is CloudCredentialSource.Environment
    ) {
        throw CliBusinessUsageException(MissingAgentTargetUsage)
    }
    return try {
        context.agent.statusSnapshot(
            AgentStatusSnapshotQuery(
                agentId = explicitTarget,
                callerHint = context.callerHintOrNull,
                includeLiveLease = false,
            ),
        )
    } catch (failure: BusinessCallException) {
        if (explicitTarget == null && failure.isMissingTargetRejection()) {
            throw CliBusinessUsageException(MissingAgentTargetUsage)
        }
        throw failure
    }
}

private suspend fun executeAgentSql(
    phase: String,
    block: suspend () -> CliBusinessOutput.Rendered,
): CliBusinessOutput.Rendered = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: BusinessCallException) {
    val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
        ?: throw failure
    when (reported.code) {
        BusinessErrorCode.UPGRADE_REQUIRED,
        BusinessErrorCode.UNAUTHENTICATED,
        BusinessErrorCode.INPUT_REJECTED,
        BusinessErrorCode.TARGET_REJECTED,
        BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
        -> throw failure

        BusinessErrorCode.FORBIDDEN ->
            agentSqlFailureOutput(
                code = AgentSqlError.DENIED,
                message = "Agent SQL is not permitted for this caller.",
                phase = phase,
                statusCode = reported.code.status,
            )

        else ->
            agentSqlFailureOutput(
                code = AgentSqlError.UNAVAILABLE,
                message = "Agent SQL request failed (${reported.code.name}).",
                phase = phase,
                statusCode = reported.code.status,
            )
    }
}

private fun agentSqlFailureOutput(
    code: AgentSqlError,
    message: String,
    phase: String,
    statusCode: Int,
): CliBusinessOutput.Rendered = CliLocalOutput.agentSqlQuery(
    result = AgentSqlQueryResult(
        elapsedMillis = 0L,
        error = AgentSqlDiagnostic(code = code, message = message),
    ),
    phase = phase,
    statusCode = statusCode,
)

private fun CliArguments.requiredAgentId(): AgentId =
    AgentId(checkNotNull(explicitAgentId) { "Missing validated Agent ID." })

private inline fun <reified T : ParsedStaticArgs> CliArguments.requireParsed(): T =
    parsed as? T ?: error("Unexpected parsed arguments ${parsed::class.simpleName} for ${T::class.simpleName}.")

private fun BusinessCallException.reportedOrNull(): BusinessError? =
    (failure as? BusinessCallFailure.Reported)?.error

private fun BusinessCallException.isMissingTargetRejection(): Boolean {
    val reported = reportedOrNull() ?: return false
    if (reported.code != BusinessErrorCode.TARGET_REJECTED) return false
    val raw = reported.details?.toString() ?: return false
    val detail = try {
        BusinessJson.decode(BusinessRejectionDetail.serializer(), raw)
    } catch (_: Exception) {
        return false
    }
    return (detail as? BusinessRejectionDetail.Target)?.reason == BusinessTargetRejectionReason.MissingTarget
}
