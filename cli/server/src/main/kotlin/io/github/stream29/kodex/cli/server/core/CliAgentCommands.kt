@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.progressNoteProblem

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.contract.normalizeSingleLineAgentName
import io.github.stream29.kodex.agentsession.toAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.app.settings.contract.resolveModel
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.isCwdEnvironmentName
import io.github.stream29.kodex.env.protocol.isTombstoneEnvironment
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.ktor.http.HttpStatusCode
import kotlin.uuid.Uuid
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*

internal fun CliHandlers.registerAgentCommands(backend: CliCoreBackend) {

    command(CliCommandId.AgentSpawn) { args ->
        val source = callerSourceOrNull()
        if (args.flag("--root") || source == null) return@command spawnRootSession(backend, args, source)
        args.operands(0)
        val name = args.option("--name") ?: cliUsage("Missing required --name.")
        val spawn = parseSpawnArguments(args)
        val message = args.textInput("--message", required = true)!!
        if (message.isBlank()) cliUsage("Task text must not be blank.")
        executeSessionAgentEnvelope(initialPhase = "spawn") {
            val (cwd, provider) = foldSpawnOptions(backend, spawn, source) { phase = it }
            phase = "spawn"
            when (val reply = backend.spawnSubagent(
                SubagentSpawnRequest(
                    source = source,
                    name = name,
                    message = message,
                    cwd = cwd,
                    providerConfig = provider,
                ),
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
        val query = AgentCatalogQuery(
            parentAgentId = args.intOption("--parent")?.let(::AgentId),
            sessionTypes = args.typeFilter(),
            offset = args.intOption("--offset") ?: 0,
            limit = args.intOption("--limit") ?: 20,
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
        val types = args.typeFilter()?.mapTo(mutableSetOf(), CommitType::fromWireName) ?: CommitType.entries.toSet()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "read") {
            val page = backend.readAgentCommits(
                target, types, from = args.option("--from")?.toLong() ?: 1L, to = args.option("--to")?.toLong(),
                first = args.intOption("--first"), last = args.intOption("--last"),
                expectedEpoch = args.option("--expected-epoch")?.let { RevertClock(it.toLong()) },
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
        val rawName = args.option("--name") ?: cliUsage("Missing required --name.")
        val name = normalizeSingleLineAgentName(rawName) ?: cliUsage("Name must be non-blank single-line text.")
        executeSessionAgentEnvelope(agentId = target, initialPhase = "rename") {
            val writtenName = backend.renameAgent(target, name)
            buildJsonObject {
                put("agent_id", target.value)
                put("name", writtenName)
            }
        }
    }

    command(CliCommandId.AgentStatus) { args ->
        args.operands(0)
        val target = args.requiredAgentId()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "status") {
            args.option("--compact-command")?.let { commandId ->
                if (commandId.isBlank()) cliUsage("--compact-command requires a command ID.")
                val result = backend.readCompactionStatus(target, commandId)
                val receipt = result.receipt
                return@executeSessionAgentEnvelope buildJsonObject {
                    put("agent_id", target.value)
                    put("command_id", commandId)
                    if (receipt == null) {
                        put("status", if (result.queued) "queued" else "unknown")
                    } else {
                        val rejection = receipt.commit as? IndexEvent.NoSteer.CompactionRejected
                        val status = rejection?.compaction?.status ?: ManualCompactionResult.Status.Committed
                        put("status", CliJson.encodeToJsonElement(ManualCompactionResult.Status.serializer(), status))
                        put("message", rejection?.message ?: "Compaction committed.")
                        rejection?.compaction?.reason?.let { put("reason", it) }
                        if (receipt.commit is CompactionPoint) put("commit_index", receipt.commitIndex)
                    }
                }
            }
            val status = buildAgentStatus(backend, target)
            val encoded = CliJson.encodeToJsonElement(CliAgentStatusOutput.serializer(), status).jsonObject
            JsonObject(encoded.filterKeys { it != "lifecycle" || status.lifecycle != null })
        }
    }

    command(CliCommandId.AgentConfigGet) { args ->
        args.operands(0)
        val target = agentOrDefaultTarget(args)
        val settings = backend.readAgentSnapshot(target).settings
        val cwd = displayAgentCwd(backend.getEnvironments(), settings.cwd)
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
                is AgentRunnerSettings.Gemini -> put("gemini", buildJsonObject {
                    val config = runner.providerConfig
                    put("provider_id", config.providerId)
                    put("model", CliJson.encodeToJsonElement(OpenAiModelId.serializer(), config.model))
                    put("reasoning_effort", config.reasoningEffort?.wireName)
                })
                is AgentRunnerSettings.Acp -> put("acp", buildJsonObject {
                    put("client_config_id", runner.providerConfig.clientConfigId)
                    put("config_overrides", buildJsonObject {
                        runner.providerConfig.configOverrides.forEach { (key, value) -> put(key, value) }
                    })
                    runner.frozenDefaultModel?.let { put("frozen_default_model", it) }
                    if (runner.lastKnownConfigOptions.isNotEmpty()) {
                        put("config_options", CliJson.encodeToJsonElement(ListSerializer(AcpConfigOption.serializer()), runner.lastKnownConfigOptions))
                    }
                })
            }
        })
    }
    command(CliCommandId.AgentConfigSet) { args ->
        args.operands(0)
        val target = agentOrDefaultTarget(args)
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
        val resume = args.option("--resume")?.toBooleanStrictOrNull() ?: cliUsage("Specify --resume true or --resume false.")
        executeSessionAgentEnvelope(agentId = target, initialPhase = "preflight", successStatus = HttpStatusCode.Accepted) {
            val receipt = backend.setAgentConfig(target, Uuid.generateV7().toString(), change, resume)
            buildJsonObject {
                put("agent_id", target.value)
                put("command_id", receipt.commandId)
                put("accepted", true)
            }
        }
    }

    command(CliCommandId.AgentCommit) { args ->
        args.operands(0)
        val target = agentOrDefaultTarget(args)
        val callerAgentId = agentId
        if (callerAgentId != null && callerAgentId != target.value) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN, "An Agent can record progress only for itself.")
        }
        val message = args.option("--message") ?: cliUsage("Missing required --message TEXT.")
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

    command(CliCommandId.AgentResume) { args ->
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

    command(CliCommandId.AgentStop) { args ->
        args.operands(0)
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
                        epoch = snapshot.revertClock,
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
        args.operands(0)
        val inlineMessage = args.option("--message")
        if (inlineMessage != null && args.hasFile) cliUsage("--message and --file are mutually exclusive.")
        if (inlineMessage == null && !args.hasFile) cliUsage("Specify --message or --file.")
        if (inlineMessage != null && (inlineMessage.isBlank() || '\u0000' in inlineMessage)) {
            cliUsage("Failure message must not be blank or contain NUL.")
        }
        val target = callerSourceOrNull()?.agentId
        executeSessionAgentEnvelope(agentId = target, initialPhase = "throw") {
            val caller = target
                ?: throw CliOperationRejected("invalid_source", "Throw requires the calling Agent's own invocation.")
            val lease = backend.getActiveTurnLeaseId(caller)
                ?: throw CliOperationRejected("no_active_turn", "The calling Agent has no active turn.")
            val message = inlineMessage ?: args.readFile()!!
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
        args.operands(0)
        val target = args.requiredAgentId()
        executeSessionAgentEnvelope(agentId = target, initialPhase = "fork") {
            val forked = backend.forkAgent(target)
            buildJsonObject { put("root_agent_id", forked.value) }
        }
    }

    command(CliCommandId.AgentCompact) { args ->
        args.operands(0)
        val target = args.requiredAgentId()
        val resume = args.option("--resume")?.toBooleanStrictOrNull() ?: cliUsage("Specify --resume true or --resume false.")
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
        args.operands(0)
        val target = args.requiredAgentId()
        val resume = args.option("--resume")?.toBooleanStrictOrNull() ?: cliUsage("Specify --resume true or --resume false.")
        val untilExclusive = args.option("--until-exclusive")?.toLongOrNull()?.takeIf { it > 1L }
            ?: cliUsage("--until-exclusive must be >= 2 to preserve initialization at commit index 1.")
        val epoch = args.option("--expected-epoch")?.toLongOrNull()?.takeIf { it >= 0L }
            ?: cliUsage("--expected-epoch must be a non-negative integer.")
        executeSessionAgentEnvelope(agentId = target, initialPhase = "revert", successStatus = HttpStatusCode.Accepted) {
            val accepted = backend.revertAgent(target, Uuid.generateV7().toString(), RevertClock(epoch), untilExclusive, resume)
            buildJsonObject {
                put("agent_id", target.value)
                put("command_id", accepted.commandId)
                put("accepted", true)
            }
        }
    }
}

private suspend fun buildAgentStatus(backend: CliCoreBackend, agentId: AgentId): CliAgentStatusOutput {
    val snapshot = backend.readAgentSnapshot(agentId)
    val settings = snapshot.settings
    val provider = settings.runner.providerConfig
    val responses = provider as? AgentProviderConfig.Responses
    val gemini = provider as? AgentProviderConfig.Gemini
    val acp = provider as? AgentProviderConfig.Acp
    val providerId = responses?.providerId ?: gemini?.providerId
    val model = responses?.model ?: gemini?.model
    val contextWindow = if (providerId != null && model != null) {
        val entry = backend.getProviderCatalogs().firstOrNull { it.provider.id == providerId }
        val modelInfo = when {
            entry == null -> null
            gemini == null -> entry.resolveModel(model)
            entry.provider.protocol != ProviderProtocol.GeminiInteractions ||
                ProviderCapability.Llm !in entry.provider.capabilities -> null
            else -> exactModelOrNull(entry.baseModels, model, entry.provider.modelOverrides)
        }
        val effective = modelInfo?.effectiveContextWindow()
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
    } else null
    return CliAgentStatusOutput(
        agentId = agentId,
        sessionType = snapshot.sessionType,
        name = settings.name,
        cwd = displayAgentCwd(backend.getEnvironments(), settings.cwd),
        runnerKind = settings.runner.wireKind,
        providerId = providerId,
        clientConfigId = acp?.clientConfigId,
        model = model,
        reasoningEffort = responses?.reasoningEffort ?: gemini?.reasoningEffort,
        serviceTier = responses?.serviceTier,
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

private fun CliArguments.intOption(name: String): Int? = option(name)?.trim()?.toInt()

internal fun resolveAgentCwdPrefix(environments: List<EnvironmentDescriptor>, environmentId: String): String =
    environments.singleOrNull { it.environmentId.value == environmentId && !isTombstoneEnvironment(it) }
        ?.displayName?.takeIf(::isCwdEnvironmentName)
        ?: "<unavailable environment>"

private fun displayAgentCwd(environments: List<EnvironmentDescriptor>, cwd: AgentCwd): String =
    "${resolveAgentCwdPrefix(environments, cwd.environmentId)}:${cwd.path}"
