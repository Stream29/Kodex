@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.progressNoteProblem

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.toAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.admit
import io.github.stream29.kodex.app.settings.contract.admitLegacyResponses
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.server.contract.ParsedStaticArgs
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.resolveAgentCwdPrefix
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.CompactResultStatus
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.SwitchResultStatus
import io.ktor.http.HttpStatusCode
import kotlin.uuid.Uuid
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*

internal fun CliHandlers.registerAgentCommands(backend: CliCoreBackend) {

    command(CliCommandId.AgentSpawn) { args ->
        val source = callerSourceOrNull(args)
        if (args.flag("--root") || source == null) return@command spawnRootSession(backend, args, source)
        val name = args.option("--name") ?: cliUsage("Missing required --name.")
        val spawn = parseSpawnArguments(args, args.requireParsed<ParsedStaticArgs.AcpOverrides>().entries)
        val message = args.textInput("--message") ?: cliUsage("Specify --message or --file.")
        if (message.isBlank()) cliUsage("Task text must not be blank.")
        executeSessionAgentEnvelope(initialPhase = "spawn") {
            val (cwd, provider, conditions) = foldSpawnOptions(backend, spawn, source) { phase = it }
            phase = "spawn"
            when (val reply = backend.spawnSubagent(
                SubagentSpawnRequest(
                    source = source,
                    name = name,
                    message = message,
                    cwd = cwd,
                    providerConfig = provider,
                ),
                conditions,
            )) {
                is SubagentSpawnResult.Created -> buildJsonObject {
                    put("root_agent_id", reply.rootAgentId.value)
                    put("parent_agent_id", reply.parentAgentId.value)
                    put("agent_id", reply.agentId.value)
                    put("session_type", AgentSessionType.Subagent.wireName)
                    put("submitted", true)
                    put("completion_event_id", reply.completionEventId ?: DynamicEventId.Completed(reply.agentId).encode())
                }
                is SubagentSpawnResult.Rejected -> throw mapSubagentSpawnRejection(reply.reason)
                is SubagentSpawnResult.Partial -> throw CliSubagentPartialException(reply)
            }
        }
    }

    command(CliCommandId.AgentList) { args ->
        val parsed = args.requireParsed<ParsedStaticArgs.AgentList>()
        val query = AgentCatalogQuery(
            parentAgentId = args.target,
            sessionTypes = parsed.sessionTypes,
            offset = parsed.offset,
            limit = parsed.limit,
        )
        executeSessionAgentEnvelope(initialPhase = "list") {
            val page = backend.listAgents(query)
            val environments = if (page.items.isEmpty()) emptyList() else backend.getEnvironmentsForCwdDisplay()
            val environmentPrefixes = mutableMapOf<String, String>()
            buildJsonObject {
                put("has_more", page.hasMore)
                put("items", JsonArray(page.items.map { item ->
                    val prefix = environmentPrefixes.getOrPut(item.cwd.environmentId) {
                        resolveAgentCwdPrefix(environments, item.cwd.environmentId)
                    }
                    buildJsonObject {
                        put("agent_id", item.agentId.value)
                        put("root_agent_id", item.rootAgentId.value)
                        put("parent_agent_id", item.parentAgentId?.value)
                        put("session_type", item.sessionType)
                        put("name", item.name)
                        put("state", CliJson.encodeToJsonElement(AgentStateValue.serializer(), item.state.toAgentStateValue()))
                        put("running", item.running)
                        put("cwd", "$prefix:${item.cwd.path}")
                        put("created_at", item.createdAt?.toString())
                        put("updated_at", item.updatedAt?.toString())
                    }
                }))
            }
        }
    }

    command(CliCommandId.AgentRead) { args ->
        val target = args.requiredAgentId()
        val parsed = args.requireParsed<ParsedStaticArgs.AgentRead>()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "read") {
            val page = backend.readAgentCommits(
                target, parsed.types, from = parsed.from, to = parsed.to,
                first = parsed.first, last = parsed.last,
            )
            buildJsonObject {
                put("agent_id", target.value)
                put("revert_clock", page.head.revertClock.value)
                put("head_index", page.head.headIndex)
                put("from", page.range.first)
                put("to", page.range.last)
                put("has_more", page.hasMore)
                put("groups", JsonArray(page.groups.map { group ->
                    buildJsonObject {
                        put("commit_index", group.first().commitIndex)
                        put("created_at", group.first().createdAt.toString())
                        put("commits", JsonArray(group.map { row ->
                            buildJsonObject {
                                put("part_index", row.partIndex)
                                put("commit_type", row.commit.commitType.wireName)
                                put("payload", row.commit.encodePayloadJsonElement())
                            }
                        }))
                    }
                }))
            }
        }
    }

    command(CliCommandId.AgentRename) { args ->
        val target = args.requiredAgentId()
        val name = args.requireParsed<ParsedStaticArgs.Name>().value
        executeSessionAgentEnvelope(agentId = target, initialPhase = "rename") {
            val writtenName = backend.renameAgent(target, name)
            buildJsonObject {
                put("agent_id", target.value)
                put("name", writtenName)
            }
        }
    }

    command(CliCommandId.AgentStatus) { args ->
        val target = args.requiredAgentId()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "status") {
            args.option("--compact-command")?.let { commandId ->
                if (commandId.isBlank() || '\u0000' in commandId) {
                    cliUsage("--compact-command must not be blank or contain NUL.")
                }
                val targetRevertClock = args.option("--revert-clock")?.let { raw ->
                    raw.toLongOrNull()?.takeIf { it >= 0L }?.let(::RevertClock)
                        ?: cliUsage("--revert-clock must be a non-negative integer.")
                }
                val result = backend.readCompactionStatus(target, commandId, targetRevertClock).result
                return@executeSessionAgentEnvelope buildJsonObject {
                    put("agent_id", target.value)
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
            }
            val status = buildAgentStatus(backend, target)
            val encoded = CliJson.encodeToJsonElement(CliAgentStatusOutput.serializer(), status).jsonObject
            JsonObject(encoded.filterKeys { it != "lifecycle" || status.lifecycle != null })
        }
    }

    command(CliCommandId.AgentConfigGet) { args ->
        val target = agentOrDefaultTarget(args)
        executeSessionAgentEnvelope(agentId = target, initialPhase = "config_get") {
            args.option("--command-id")?.let { commandId ->
                if (commandId.isBlank() || '\u0000' in commandId) {
                    cliUsage("--command-id must not be blank or contain NUL.")
                }
                val result = backend.readAgentSwitchResult(target, commandId)
                return@executeSessionAgentEnvelope buildJsonObject {
                    put("agent_id", target.value)
                    put("command_id", result.commandId)
                    put("revert_clock", result.revertClock.value)
                    put("status", CliJson.encodeToJsonElement(SwitchResultStatus.serializer(), result.status))
                    put("compacted", result.compacted)
                    put("blocked", result.blocked)
                    when (result.status) {
                        SwitchResultStatus.Applied,
                        SwitchResultStatus.Unchanged,
                        -> {
                            result.settingsIndex?.let { put("settings_index", it) }
                            result.settings?.let { putAgentConfigFields(backend, it) }
                        }
                        SwitchResultStatus.Rejected -> {
                            result.rejectionCode
                                ?.takeIf { it.isNotBlank() && '\u0000' !in it }
                                ?.let { put("rejection_code", it) }
                        }
                        SwitchResultStatus.Unknown -> Unit
                    }
                }
            }
            val settings = backend.readAgentSnapshot(target).settings
            buildJsonObject {
                put("agent_id", target.value)
                putAgentConfigFields(backend, settings)
            }
        }
    }
    command(CliCommandId.AgentConfigSet) { args ->
        val target = agentOrDefaultTarget(args)
        val parsedStatic = args.requireParsed<ParsedStaticArgs.ConfigSet>()
        val parsed = parseSpawnArguments(args, parsedStatic.acpOverrides)
        if (parsed.cwd == null && !parsed.hasProviderOptions && !parsed.hasAcpOptions) {
            cliUsage("Provide --cwd or a complete model/ACP configuration.")
        }
        executeSessionAgentEnvelope(agentId = target, initialPhase = "preflight", successStatus = HttpStatusCode.Accepted) {
            val providerConfig: LlmConfig? = when {
                parsed.hasAcpOptions -> {
                    val clientId = parsed.acpClientConfigId
                        ?: cliUsage("--acp-client is required when specifying --acp-config.")
                    LlmConfig.Acp(clientId, parsed.acpConfigOverrides)
                }
                parsed.hasProviderOptions -> {
                    val providerId = parsed.providerId ?: cliUsage("--provider is required when specifying model options.")
                    val model = parsed.model ?: cliUsage("--model is required when specifying --provider.")
                    val explicitKind = parsed.llmKind
                    if (explicitKind != null) {
                        buildStructuredConfigForKind(explicitKind, providerId, model, parsed.reasoningEffort, parsed.serviceTier)
                    } else {
                        val entry = backend.getProviderCatalogs().firstOrNull { it.provider.id == providerId }
                            ?: throw CliOperationRejected(
                                "invalid_configuration",
                                "Provider '$providerId' is not visible in your catalog. Specify --llm-kind codex|deepseek|gemini when targeting another user's private provider.",
                            )
                        if (ProviderCapability.Llm !in entry.provider.capabilities) {
                            throw CliOperationRejected(
                                "provider_unavailable",
                                "Provider '$providerId' has LLM disabled.",
                            )
                        }
                        buildStructuredConfig(entry.provider.protocol, entry.provider.id, model, parsed.reasoningEffort, parsed.serviceTier)
                    }
                }
                else -> null
            }
            val receipt = backend.setAgentConfig(target, Uuid.generateV7().toString(), parsed.cwd, providerConfig, parsedStatic.resume)
            buildJsonObject {
                put("agent_id", target.value)
                put("command_id", receipt.commandId)
                put("accepted", true)
            }
        }
    }

    command(CliCommandId.AgentCommit) { args ->
        val target = agentOrDefaultTarget(args)
        val message = args.option("--message")!!
        progressNoteProblem(message)?.let { cliUsage(it) }
        executeSessionAgentEnvelope(agentId = target, initialPhase = "commit", successStatus = HttpStatusCode.Accepted) {
            val accepted = backend.commitProgress(target, Uuid.generateV7().toString(), message)
            buildJsonObject {
                put("agent_id", target.value)
                put("command_id", accepted.commandId)
                put("accepted", true)
            }
        }
    }

    command(CliCommandId.AgentSubmit) { args ->
        val target = args.requiredAgentId()
        val message = checkNotNull(args.textInput("--message"))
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

    command(CliCommandId.AgentResume) { args ->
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

    command(CliCommandId.AgentStop) { args ->
        val target = args.requiredAgentId()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "stop") {
            val lease = backend.getActiveTurnLeaseId(target)
            val request = if (lease != null) {
                AgentControlStopRequest(expectedLeaseId = lease)
            } else {
                val snapshot = backend.readAgentSnapshot(target)
                when {
                    snapshot.state is AgentStateValue.Running ->
                        throw CliOperationRejected(
                            "stop_target_changed",
                            "The Agent started a running turn before Stop was applied.",
                        )

                    snapshot.state is AgentStateValue.AwaitPending &&
                        snapshot.pendingSnapshotIndex != null &&
                        snapshot.pendingSnapshotIndex > 0L
                    -> AgentControlStopRequest(
                        revertClock = snapshot.revertClock,
                        pendingSnapshotIndex = snapshot.pendingSnapshotIndex,
                    )

                    else ->
                        throw CliOperationRejected(
                            "no_active_work",
                            "The Agent has no active turn or stoppable parked wait.",
                        )
                }
            }
            when (val result = backend.stopAgentTurn(target, request)) {
                StopResult.Requested,
                StopResult.AlreadyRequested,
                StopResult.SettledParked,
                -> buildJsonObject {
                    put("agent_id", target.value)
                    put("status", result.name)
                }

                StopResult.LeaseChanged ->
                    throw CliOperationRejected(
                        "stop_target_changed",
                        "The running turn changed before Stop was applied.",
                    )

                StopResult.TargetChanged ->
                    throw CliOperationRejected(
                        "stop_target_changed",
                        "The parked wait target changed before Stop was applied.",
                    )

                StopResult.NoActiveLease ->
                    throw CliOperationRejected(
                        "no_active_work",
                        "The running turn had already ended before Stop was applied.",
                    )

                StopResult.NoActiveWork ->
                    throw CliOperationRejected(
                        "no_active_work",
                        "The Agent has no active turn or stoppable parked wait.",
                    )
            }
        }
    }

    command(CliCommandId.AgentThrow) { args ->
        val inlineMessage = args.option("--message")
        if (inlineMessage != null && (inlineMessage.isBlank() || '\u0000' in inlineMessage)) {
            cliUsage("Failure message must not be blank or contain NUL.")
        }
        val target = args.target
        executeSessionAgentEnvelope(agentId = target, initialPhase = "throw") {
            val caller = target
                ?: throw CliOperationRejected("invalid_source", "Throw requires the calling Agent's own invocation.")
            val lease = backend.getActiveTurnLeaseId(caller)
                ?: throw CliOperationRejected("no_active_turn", "The calling Agent has no active turn.")
            val message = inlineMessage ?: checkNotNull(args.readFile())
            if (message.isBlank() || '\u0000' in message) cliUsage("Failure message must not be blank or contain NUL.")
            val result = backend.throwAgentTurn(caller, lease, message)
            when (result) {
                StopResult.Requested, StopResult.AlreadyRequested -> Unit
                StopResult.NoActiveLease,
                StopResult.LeaseChanged,
                StopResult.SettledParked,
                StopResult.TargetChanged,
                StopResult.NoActiveWork,
                -> throw CliOperationRejected("stop_target_changed", "The running turn changed before Throw was applied.")
            }
            buildJsonObject {
                put("agent_id", caller.value)
                put("status", result.name)
            }
        }
    }

    command(CliCommandId.AgentFork) { args ->
        val target = args.requiredAgentId()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "fork") {
            val forked = backend.forkAgent(target)
            buildJsonObject { put("root_agent_id", forked.value) }
        }
    }

    command(CliCommandId.AgentCompact) { args ->
        val target = args.requiredAgentId()
        val resume = args.requireParsed<ParsedStaticArgs.Resume>().value
        executeSessionAgentEnvelope(agentId = target, initialPhase = "compact", successStatus = HttpStatusCode.Accepted) {
            val accepted = backend.compactAgent(target, Uuid.generateV7().toString(), resume)
            buildJsonObject {
                put("agent_id", target.value)
                put("command_id", accepted.commandId)
                put("accepted", true)
            }
        }
    }

    command(CliCommandId.AgentRevert) { args ->
        val target = args.requiredAgentId()
        val parsed = args.requireParsed<ParsedStaticArgs.AgentRevert>()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "revert", successStatus = HttpStatusCode.Accepted) {
            val accepted = backend.revertAgent(target, Uuid.generateV7().toString(), parsed.untilExclusive, parsed.resume)
            buildJsonObject {
                put("agent_id", target.value)
                put("command_id", accepted.commandId)
                put("accepted", true)
            }
        }
    }
}

private val RecordedLlmConfigJsonSerializer =
    Recorded.serializer(LlmConfig.serializer(), FixedLegacyResponses.serializer())

private suspend fun buildAgentStatus(backend: CliCoreBackend, agentId: AgentId): CliAgentStatusOutput {
    val snapshot = backend.readAgentStatusSnapshot(agentId)
    val settings = snapshot.settings
    val recorded = settings.runner.providerConfig
    val (providerId, model, isResponses) = when (recorded) {
        is Recorded.Current -> when (val config = recorded.value) {
            is LlmConfig.Codex -> Triple(config.providerId, config.model, true)
            is LlmConfig.DeepSeek -> Triple(config.providerId, config.model, true)
            is LlmConfig.Gemini -> Triple(config.providerId, config.model, false)
            is LlmConfig.Acp -> Triple(null, null, false)
        }
        is Recorded.Legacy -> Triple(recorded.value.providerId, recorded.value.model, true)
    }
    val contextWindow = if (providerId != null && model != null) {
        val catalogs = backend.getProviderCatalogs()
        val admission = when (recorded) {
            is Recorded.Current -> catalogs.admit(recorded.value)
            is Recorded.Legacy -> catalogs.admitLegacyResponses(recorded.value)
        }
        val modelInfo = (admission as? LlmAdmission.Ready)?.row?.model
        val effective = modelInfo?.effectiveContextWindow()?.takeIf { it > 0L }
        val threshold = modelInfo?.compactionThreshold()
        val used = snapshot.tokenMeta?.totalTokens
        val remaining = if (threshold != null && used != null) {
            if (used >= threshold) 0L else threshold - used
        } else null
        when {
            effective != null -> CliContextWindowSummary(
                effectiveWindowTokens = effective,
                usedTokens = used,
                remainingTokens = remaining,
                remainingPercent = remaining?.let {
                    (it.toBigInteger() * 100.toBigInteger() / effective.toBigInteger()).toInt().coerceIn(0, 100)
                },
            )
            isResponses && used != null -> CliContextWindowSummary(
                effectiveWindowTokens = null,
                usedTokens = used,
                remainingTokens = remaining,
                remainingPercent = null,
            )
            else -> null
        }
    } else null
    return CliAgentStatusOutput(
        agentId = agentId,
        sessionType = snapshot.sessionType,
        name = settings.name,
        cwd = displayAgentCwd(backend.getEnvironmentsForCwdDisplay(), settings.cwd),
        runnerKind = settings.runner.wireKind,
        llmConfig = recorded,
        state = snapshot.state,
        turnClock = snapshot.turnClock,
        currentStopEventId = snapshot.currentStopEventId,
        lastStopEventId = snapshot.lastStopEventId,
        nextStopEventId = snapshot.nextStopEventId,
        completionEventId = snapshot.completionEventId,
        lifecycle = snapshot.lifecycle,
        latestIndex = snapshot.latestIndex,
        revertClock = snapshot.revertClock.value,
        now = backend.clock.now().toString(),
        contextWindow = contextWindow,
    )
}

private suspend fun JsonObjectBuilder.putAgentConfigFields(backend: CliCoreBackend, settings: KodexAgentSettings) {
    val cwd = displayAgentCwd(backend.getEnvironmentsForCwdDisplay(), settings.cwd)
    val runner = settings.runner
    put("cwd", cwd)
    put("runner_kind", runner.wireKind)
    put("llm_config", CliJson.encodeToJsonElement(RecordedLlmConfigJsonSerializer, runner.providerConfig))
    if (runner is AgentRunnerSettings.Acp) {
        runner.frozenDefaultModel?.let { put("frozen_default_model", it) }
        if (runner.lastKnownConfigOptions.isNotEmpty()) {
            put("config_options", CliJson.encodeToJsonElement(ListSerializer(AcpConfigOption.serializer()), runner.lastKnownConfigOptions))
        }
    }
}

private fun displayAgentCwd(environments: List<EnvironmentDescriptor>, cwd: AgentCwd): String =
    "${resolveAgentCwdPrefix(environments, cwd.environmentId)}:${cwd.path}"
