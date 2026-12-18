@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.server.toAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.wireKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ManualCompactionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.app.settings.contract.resolveModel
import io.github.stream29.kodex.app.settings.contract.builtInModels
import io.github.stream29.kodex.env.workspace.isCwdEnvironmentName
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffortSerializer
import io.github.stream29.kodex.openai.contextWindowTokenStatus
import io.github.stream29.kodex.openai.effectiveContextWindow
import io.github.stream29.kodex.openai.resolveModelInfo
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid

internal fun CliHandlers.registerAgentCommands(backend: CliCoreBackend) {

    command(CliCommandId.AgentSpawn) { args ->
        val source = callerSourceOrNull()
        if (args.flag("--root") || source == null) return@command spawnRootSession(backend, args, source)
        args.operands(0)
        val name = args.option("--name") ?: cliUsage("Missing required --name.")
        if (name.isBlank() || name.any { it.isISOControl() }) cliUsage("Name must be non-blank single-line text.")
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
            val environments = if (page.items.isEmpty()) emptyList() else backend.getEnvironments()
            buildJsonObject {
                put("has_more", page.hasMore)
                put("items", JsonArray(page.items.map { item ->
                    buildJsonObject {
                        put("agent_id", item.agentId.value)
                        put("root_agent_id", item.rootAgentId.value)
                        put("parent_agent_id", item.parentAgentId?.value)
                        put("session_type", item.sessionType)
                        put("name", item.name)
                        put("state", CliJson.encodeToJsonElement(AgentStateValue.serializer(), item.state.toAgentStateValue()))
                        put("running", item.running)
                        put("cwd", displayAgentCwd(environments, item.cwd))
                        put("created_at", item.createdAt?.toString())
                        put("updated_at", item.updatedAt?.toString())
                    }
                }))
            }
        }
    }

    command(CliCommandId.AgentRead) { args ->
        val target = args.requiredAgentId()
        val types = args.typeFilter()?.mapTo(mutableSetOf(), AgentCommitType::fromWireName) ?: AgentCommitType.All
        executeSessionAgentEnvelope(agentId = target, initialPhase = "read") {
            val page = backend.readAgentCommits(
                target, types, from = args.intOption("--from") ?: 0, to = args.intOption("--to"),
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
                        put("commit_index", group.first().index)
                        put("created_at", group.first().createdAt.toString())
                        put("commits", JsonArray(group.map { row ->
                            buildJsonObject {
                                put("ordinal", row.ordinal)
                                put("type", row.commit.commitType.wireName)
                                put("payload", CliJson.parseToJsonElement(row.commit.encodePayloadJson()))
                            }
                        }))
                    }
                }))
            }
        }
    }

    command(CliCommandId.AgentRename) { args ->
        val target = args.requiredAgentId()
        val name = args.option("--name")?.trim() ?: cliUsage("Missing required --name.")
        executeSessionAgentEnvelope(agentId = target, initialPhase = "rename") {
            backend.renameAgent(target, name)
            buildJsonObject {
                put("agent_id", target.value)
                put("name", name)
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
                        val note = receipt.commit as StableMessageCommit
                        val compaction = checkNotNull(note.compaction)
                        put("status", CliJson.encodeToJsonElement(ManualCompactionResult.Status.serializer(), compaction.status))
                        put("message", note.message)
                        compaction.reason?.let { put("reason", it) }
                        if (compaction.status == ManualCompactionResult.Status.Committed) {
                            put("commit_index", receipt.index)
                        }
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
            when (backend.stopAgentTurn(target, lease)) {
                StopResult.Requested, StopResult.AlreadyRequested, StopResult.NoActiveLease -> Unit
                StopResult.LeaseChanged ->
                    throw CliOperationRejected("stop_target_changed", "The running turn changed before Stop was applied.")
            }
            buildJsonObject { put("agent_id", target.value) }
        }
    }

    command(CliCommandId.AgentThrow) { args ->
        args.operands(0)
        val target = callerSourceOrNull()?.agentId
            ?: throw CliOperationRejected("invalid_source", "Throw requires the calling Agent's own invocation.")
        val message = args.textInput("--message", required = true)!!
        if (message.isBlank() || '\u0000' in message) cliUsage("Failure message must not be blank or contain NUL.")
        executeSessionAgentEnvelope(agentId = target, initialPhase = "throw") {
            val lease = backend.getActiveTurnLeaseId(target)
                ?: throw CliOperationRejected("no_active_turn", "The calling Agent has no active turn.")
            val result = backend.throwAgentTurn(target, lease, message)
            when (result) {
                StopResult.Requested, StopResult.AlreadyRequested -> Unit
                StopResult.NoActiveLease, StopResult.LeaseChanged ->
                    throw CliOperationRejected("stop_target_changed", "The running turn changed before Throw was applied.")
            }
            buildJsonObject {
                put("agent_id", target.value)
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

    command(CliCommandId.AgentClearPending) { args ->
        args.operands(0)
        val target = args.requiredAgentId()
        val resume = args.option("--resume")?.toBooleanStrictOrNull() ?: cliUsage("Specify --resume true or --resume false.")
        val includeAwaits = args.option("--include-awaits")?.toBooleanStrictOrNull()
            ?: cliUsage("Specify --include-awaits true or --include-awaits false.")
        executeSessionAgentEnvelope(agentId = target, initialPhase = "clear_pending", successStatus = HttpStatusCode.Accepted) {
            val accepted = backend.clearPendingTools(target, Uuid.generateV7().toString(), includeAwaits, resume)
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
        val untilExclusive = args.option("--until-exclusive")?.toIntOrNull()?.takeIf { it >= 0 }
            ?: cliUsage("--until-exclusive must be a non-negative commit index.")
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
        val modelInfo = entry?.resolveModel(model)
            ?: backend.listProviders().firstOrNull { it.id == providerId }?.let {
                resolveModelInfo(it.protocol.builtInModels(), model, it.modelOverrides)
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
        reasoningEffort = responses?.reasoningEffort,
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

private fun displayAgentCwd(environments: List<EnvironmentDescriptor>, cwd: AgentCwd): String {
    val name = environments.singleOrNull { it.environmentId.value == cwd.environmentId && !isTombstoneEnvironment(it) }
        ?.displayName?.takeIf(::isCwdEnvironmentName)
    return "${name ?: "<unavailable environment>"}:${cwd.path}"
}
