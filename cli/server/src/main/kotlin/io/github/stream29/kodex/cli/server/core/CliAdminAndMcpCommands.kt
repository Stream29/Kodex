@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package io.github.stream29.kodex.cli.server.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.contract.AgentAccessReviewer
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.CliOperationErrorDetail
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.usage.contract.CliHookSection
import io.github.stream29.kodex.cli.usage.contract.CliScope
import io.github.stream29.kodex.cli.server.contract.CliContract
import io.github.stream29.kodex.cli.server.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.server.contract.formatCliArg
import io.github.stream29.kodex.cli.server.contract.formatMcpManagementCommand
import io.github.stream29.kodex.cli.server.contract.isDynamicCandidate
import io.github.stream29.kodex.cli.server.contract.singleLineCliSummary
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.mcp.contract.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.*
import io.ktor.http.HttpStatusCode
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*

private val acpCliCommandLogger = KotlinLogging.logger {}

private val AcpCliJson = Json(CliJson) {
    encodeDefaults = true
    namingStrategy = JsonNamingStrategy.SnakeCase
}

internal fun registerCliCoreCommands(registry: CliHandlers, backend: CliCoreBackend) {
    registry.registerCoreSessionAndAgentCommands(backend)
    registry.registerShellCommands(backend)
    registry.registerAcpCommands(backend)
    registry.registerMcpCommands(backend)
    registry.registerProviderCommands(backend)
    registry.registerSettingsCommands(backend)
    registry.registerHookCommands(backend)
}

public fun createCliCoreEngine(
    backend: CliCoreBackend,
    reviewer: AgentAccessReviewer,
    media: CliMediaGateway = CliMediaGateway(backend),
    configureStreaming: CliHandlers.() -> Unit = {},
): CliEngine {
    val registry = CliHandlers(reviewer)
    registerCliCoreCommands(registry, backend)
    registry.configureStreaming()
    val dynamic = CliDynamicMcpCommands(backend, media, reviewer)
    return CliEngine(registry, dynamic, media)
}

// --- ACP ---

private fun CliHandlers.registerAcpCommands(backend: CliResourceBackend) {

    command(CliCommandId.AcpEnvs) {
        val owners = backend.getEnvironments().associateBy { it.displayName }
        cliOperationItems(JsonArray(backend.listAcpEnvironments().mapNotNull { env ->
            val target = owners[env.environmentName] ?: return@mapNotNull null
            AcpCliJson.encodeToJsonElement(AcpEnvironmentSummary.serializer(), env).withOwner(target.owner.cliOwner())
        }))
    }

    command(CliCommandId.AcpClientList) {
        val configs = backend.listAcpClientConfigs()
        cliOperationItems(JsonArray(configs.map { config ->
            AcpCliJson.encodeToJsonElement(AcpClientConfig.serializer(), config).withOwner(config.owner.cliOwner())
        }))
    }

    command(CliCommandId.AcpClientAdd) { args ->
        val id = args.option("--id")?.also { if (it.isBlank()) cliUsage("ACP client profile ID must not be blank.") }
        val name = args.option("--name")!!.also { if (it.isBlank()) cliUsage("Client profile name must not be blank.") }
        val envSelector = args.option("--env")!!.also { if (it.isBlank()) cliUsage("Environment name must not be blank.") }
        val command = args.option("--command")!!.also {
            if (it.isBlank() || '\u0000' in it) cliUsage("Command must not be blank or contain NUL bytes.")
        }
        val execArgs = args.values("--arg").also { list ->
            if (list.any { '\u0000' in it }) cliUsage("Arguments must not contain NUL bytes.")
        }
        val defaults = args.values("--default").associate(::parseKeyValueOption)
        val envId = try {
            resolveEnvironmentByName(backend.getEnvironments(), envSelector).environmentId.value
        } catch (rejected: CliOperationRejected) {
            return@command operationFailure(rejected.code, rejected.diagnostic, "resolve_environment", CliOperationOutcome.Rejected)
        }
        val created = backend.upsertAcpClientConfig(
            id = id,
            name = name,
            environmentId = envId,
            command = command,
            args = execArgs,
            defaults = defaults,
            scope = args.writeScope,
        )
        val profile = if (args.flag("--probe")) {
            val probeDetails = listOf(
                CliOperationErrorDetail(
                    type = "acp_probe",
                    data = buildJsonObject {
                        put("client_id", created.id)
                        put("saved", true)
                    },
                ),
            )
            try {
                withCliRejections { backend.probeAcpClientConfigOptions(created.id, scope = args.writeScope) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: BusinessRejected) {
                val detail = formatCliBusinessDiagnostic(failure, describe = describe)
                val suffix = detail?.let { ": $it" }.orEmpty()
                val outcome = if (failure.effect == BusinessEffect.NotApplied || failure.effect == BusinessEffect.Partial) {
                    CliOperationOutcome.Failed
                } else {
                    CliOperationOutcome.Unknown
                }
                return@command operationFailure(
                    code = failure.code.cliOperationErrorCode(),
                    message = "ACP client '${created.id}' was saved, but probing failed$suffix",
                    phase = "probe",
                    outcome = outcome,
                    details = probeDetails,
                    status = HttpStatusCode.fromValue(failure.code.status),
                )
            } catch (file: CliMediaFailure) {
                throw file
            } catch (usage: CliUsageException) {
                throw usage
            } catch (failure: Exception) {
                acpCliCommandLogger.error(forLog(failure)) {
                    "Unexpected ACP client probe failure after saving client '${created.id}'."
                }
                return@command operationFailure(
                    code = "internal",
                    message = "ACP client '${created.id}' was saved, but probing failed: ${describe(failure)}",
                    phase = "probe",
                    outcome = CliOperationOutcome.Unknown,
                    details = probeDetails,
                    status = HttpStatusCode.InternalServerError,
                )
            }
        } else created
        cliOperationSuccess(AcpCliJson.encodeToJsonElement(AcpClientConfig.serializer(), profile).withOwner(profile.owner.cliOwner()))
    }

    command(CliCommandId.AcpClientProbe) { args ->
        val id = args.option("--id")!!.also { if (it.isBlank()) cliUsage("ACP client profile ID must not be blank.") }
        val cwd = args.option("--cwd")?.also {
            if (it.isBlank() || '\u0000' in it) cliUsage("Working directory must not be blank or contain NUL bytes.")
        }
        val probed = backend.probeAcpClientConfigOptions(id, cwd, args.writeScope)
        cliOperationSuccess(AcpCliJson.encodeToJsonElement(AcpClientConfig.serializer(), probed).withOwner(probed.owner.cliOwner()))
    }

    command(CliCommandId.AcpClientUsage) { args ->
        val id = args.positionals.single().takeIf(String::isNotBlank) ?: cliUsage("ACP client ID must not be blank.")
        val cached = args.flag("--cached")
        val maxAge = args.option("--max-age")?.let {
            it.toLongOrNull()?.takeIf { seconds -> seconds >= 0 } ?: cliUsage("--max-age must be non-negative integer seconds.")
        }
        val config = backend.listAcpClientConfigs().singleOrNull { it.id == id }
            ?: rejectBusiness(BusinessErrorCode.ACP_CLIENT_NOT_FOUND)
        if (cached && args.flag("--scope") && config.owner.cliOwner() != args.option("--scope")) {
            rejectBusiness(BusinessErrorCode.ACP_CLIENT_NOT_FOUND)
        }
        val state = try {
            withCliRejections {
                if (cached) backend.getAcpClientAccountUsage(id) else backend.refreshAcpClientAccountUsage(id, maxAge, args.writeScope)
            }
        } catch (failure: BusinessRejected) {
            if (failure.code != BusinessErrorCode.ACP_CLIENT_NOT_FOUND) throw failure
            return@command cliOperationBusinessFailure(
                failure,
                phase = "usage",
                fallbackDiagnostic = "ACP client profile '$id' was not found.",
                describe = describe,
            )
        }
        val ok = state is AcpAccountUsageState.Available || (cached && state == AcpAccountUsageState.Idle)
        val output = CliJson.encodeToJsonElement(AcpAccountUsageState.serializer(), state).withOwner(config.owner.cliOwner())
        if (ok) {
            cliOperationSuccess(output)
        } else {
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
            operationFailure(
                code = code,
                message = message,
                phase = "usage",
                outcome = CliOperationOutcome.Failed,
                details = listOf(CliOperationErrorDetail("acp_usage", output)),
                status = HttpStatusCode.OK,
            )
        }
    }

    command(CliCommandId.AcpClientDelete) { args ->
        val id = args.option("--id")!!.also { if (it.isBlank()) cliUsage("ACP client profile ID must not be blank.") }
        val deleted = backend.deleteAcpClientConfig(id, args.writeScope)
        cliOperationSuccess(buildJsonObject {
            put("id", id)
            put("deleted", deleted)
        })
    }

    command(CliCommandId.AcpClientTransferScope) { args ->
        val id = args.option("--id")!!.also { if (it.isBlank()) cliUsage("ACP client profile ID must not be blank.") }
        val targetScope = args.requireParsed<ParsedStaticArgs.TargetScope>().value
        val ref = ResourceRef.AcpClient(id)
        val owner = backend.transferResourceScope(ref, targetScope)
        cliOperationSuccess(CliResourceScopeTransferOutput.serializer(), CliResourceScopeTransferOutput(ref, owner))
    }
}

// --- MCP (non-OAuth; T17b registers `mcp login` and OAuth `mcp add --oauth`) ---

private fun CliHandlers.registerMcpCommands(backend: CliResourceBackend) {

    command(CliCommandId.McpList) {
        val summaries = backend.getMcpServers().map { state ->
            val owner = state.owner.cliOwner()
            CliMcpServerSummary(
                state = state.copy(owner = null),
                owner = owner,
                reservedNameConflict = state.serverName in CliContract.reservedTopLevelNames,
            )
        }
        cliOperationItems(CliMcpServerSummary.serializer(), summaries)
    }

    command(CliCommandId.McpStatus) { args ->
        val serverName = args.mcpServerNameOperand()
        val state = backend.getMcpServers().firstOrNull { it.serverName == serverName }
            ?: rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)
        val tools = backend.mcpClient(serverName)?.listTools().orEmpty().map { tool ->
            McpCatalogTool(
                serverName = tool.serverName,
                serverInstructions = tool.serverInstructions,
                toolName = tool.toolName,
                description = tool.description,
                inputSchema = tool.inputSchema,
                outputSchema = tool.outputSchema,
            )
        }
        val owner = state.owner.cliOwner()
        cliOperationSuccess(
            CliMcpServerDetail.serializer(),
            CliMcpServerDetail(
                state = state.copy(owner = null),
                owner = owner,
                reservedNameConflict = state.serverName in CliContract.reservedTopLevelNames,
                tools = tools,
            ),
        )
    }

    command(CliCommandId.McpAdd) { args ->
        val url = args.option("--url")
        val headersRaw = args.values("--header")

        if (url == null && headersRaw.isNotEmpty()) cliUsage("--header is only valid with --url (Streamable HTTP).")

        var resolvedEnvName: String? = null
        val draft: McpServerDraft = if (url != null) {
            args.mcpHttpDraft(url, parseMcpHeaders(headersRaw), oauth = null)
        } else {
            val envName = args.option("--env")
            val command = args.option("--command")
            val target = try {
                resolveEnvironmentByName(backend.getEnvironments(), envName!!)
            } catch (rejected: CliOperationRejected) {
                return@command operationFailure(rejected.code, rejected.diagnostic, "resolve_environment", CliOperationOutcome.Rejected)
            }
            resolvedEnvName = target.displayName
            McpServerDraft.Stdio(
                serverName = args.positionals.single(),
                enabled = !args.flag("--disabled"),
                description = args.option("--description") ?: "",
                configuration = try {
                    McpStdioDraft(command = command!!, environmentId = target.environmentId.value)
                } catch (invalid: IllegalArgumentException) {
                    cliUsage(invalid.message ?: "Invalid MCP server configuration.")
                },
            )
        }

        val name = submitNewMcpServer(draft, args.writeScope, backend::saveMcpServer)
        val transport = when (draft) {
            is McpServerDraft.StreamableHttp -> "streamable_http"
            is McpServerDraft.Stdio -> "stdio"
        }
        cliOperationSuccess(
            CliMcpAddOutput.serializer(),
            CliMcpAddOutput(
                name = name,
                transport = transport,
                enabled = draft.enabled,
                envName = resolvedEnvName,
                oauthEnabled = if (draft is McpServerDraft.StreamableHttp) draft.configuration.oauth != null else null,
            ),
        )
    }

    command(CliCommandId.McpRemove) { args ->
        val name = args.mcpServerNameOperand()
        backend.deleteMcpServer(name, args.writeScope)
        cliOperationSuccess(CliMcpRemoveOutput.serializer(), CliMcpRemoveOutput(name = name, removed = true))
    }

    command(CliCommandId.McpReconnect) { args ->
        val name = args.mcpServerNameOperand()
        backend.reconnectMcpServer(name, args.writeScope)
        val state = backend.getMcpServers().firstOrNull { it.serverName == name }
            ?: rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)
        cliOperationSuccess(CliJson.encodeToJsonElement(McpManagedServerState.serializer(), state).withOwner(state.owner.cliOwner()))
    }

    command(CliCommandId.McpEnable) { args ->
        val name = args.mcpServerNameOperand()
        val state = backend.setMcpServerEnabled(name, enabled = true, scope = args.writeScope)
        cliOperationSuccess(CliJson.encodeToJsonElement(McpManagedServerState.serializer(), state).withOwner(state.owner.cliOwner()))
    }

    command(CliCommandId.McpDisable) { args ->
        val name = args.mcpServerNameOperand()
        val state = backend.setMcpServerEnabled(name, enabled = false, scope = args.writeScope)
        cliOperationSuccess(CliJson.encodeToJsonElement(McpManagedServerState.serializer(), state).withOwner(state.owner.cliOwner()))
    }

    command(CliCommandId.McpLogout) { args ->
        val name = args.mcpServerNameOperand()
        backend.logoutMcpServer(name, args.writeScope)
        cliOperationSuccess(CliMcpLogoutOutput.serializer(), CliMcpLogoutOutput(name = name, loggedOut = true))
    }

    command(CliCommandId.McpTransferScope) { args ->
        val name = args.mcpServerNameOperand()
        val targetScope = args.requireParsed<ParsedStaticArgs.TargetScope>().value
        val ref = ResourceRef.McpServer(name)
        val owner = backend.transferResourceScope(ref, targetScope)
        cliOperationSuccess(CliResourceScopeTransferOutput.serializer(), CliResourceScopeTransferOutput(ref, owner))
    }
}

internal fun parseMcpHeaders(entries: List<String>): Map<String, McpSecretDraft> = buildMap {
    for (entry in entries) {
        val eq = entry.indexOf('=')
        if (eq <= 0) cliUsage("Invalid --header format: expected NAME=VALUE with a non-blank header name.")
        val name = entry.substring(0, eq).trim()
        if (name.isEmpty()) cliUsage("Invalid --header format: header name must not be blank.")
        if (name in this) cliUsage("Duplicate HTTP header name '$name'.")
        put(name, McpSecretDraft.Replace(entry.substring(eq + 1)))
    }
}

internal fun CliArguments.mcpHttpDraft(
    url: String,
    headers: Map<String, McpSecretDraft>,
    oauth: McpOAuthDraft?,
): McpServerDraft.StreamableHttp = McpServerDraft.StreamableHttp(
    serverName = positionals.single(),
    enabled = !flag("--disabled"),
    description = option("--description") ?: "",
    configuration = McpStreamableHttpDraft(url = url, headers = headers, oauth = oauth),
)

internal suspend fun submitNewMcpServer(
    draft: McpServerDraft,
    scope: ResourceScope,
    save: suspend (SaveMcpServerRequest) -> Unit,
): String {
    val name = try {
        draft.validatedName()
    } catch (invalid: IllegalArgumentException) {
        cliUsage(invalid.message ?: "Invalid MCP server name.")
    }
    try {
        draft.toConfiguration(existing = null, preserveOAuth = false)
    } catch (invalid: IllegalArgumentException) {
        cliUsage(invalid.message ?: "Invalid MCP server configuration.")
    }
    save(SaveMcpServerRequest(draft, scope = scope))
    return name
}

// --- Provider (non-OAuth; masked summaries only) ---

private fun CliHandlers.registerProviderCommands(backend: CliResourceBackend) {

    command(CliCommandId.ProviderList) {
        val settings = backend.getSharedSettings().effective
        val defaultProviderId = when (val runner = (settings.defaultRunner as? SettingChoice.Set)?.value) {
            is Recorded.Current -> (runner.value as? LlmConfig.Structured)?.providerId
            is Recorded.Legacy -> runner.value.providerId
            null -> null
        }
        cliOperationSuccess(
            CliProviderListOutput.serializer(),
            CliProviderListOutput(
                toolRouting = settings.routing(),
                defaultProviderId = defaultProviderId,
                items = backend.listProviders().map { provider ->
                    CliJson.encodeToJsonElement(ProviderSummary.serializer(), provider).withOwner(provider.owner.cliOwner())
                },
            ),
        )
    }

    fun addApiKeyProvider(protocol: ProviderProtocol): CliHandler = { args ->
        if (args.values("--custom-model").isNotEmpty()) {
            cliUsage(
                "--custom-model has been retired. Use --extra-model <ID> to add catalog model IDs " +
                    "and --model-override '<PATTERN>:ctx=...,pct=...,auto_compact=...' (or --model-override-json <JSON>) to override model limits.",
            )
        }
        val label = args.option("--label")?.trim()?.takeIf { it.isNotEmpty() } ?: cliUsage("Missing or blank --label.")
        val baseUrl = args.option("--base-url")?.trim()
        if ((baseUrl ?: protocol.defaultBaseUrl).isNullOrBlank()) cliUsage("Missing or blank --base-url.")
        val capabilities = args.values("--capability").map(::parseProviderCapability).toSet().ifEmpty { setOf(ProviderCapability.Llm) }
        val strategy = parseCompactionStrategy(args.option("--compaction"), args.option("--summary-model"))
            ?: ProviderCompactionStrategy.LocalSummary()
        val extraModelIds = parseExtraModelIdsOption(args.values("--extra-model"))
        val modelOverrides = parseModelOverridesArgs(args) ?: emptyList()
        val imageModel = args.option("--image-model")?.trim()?.takeIf { it.isNotEmpty() }
        try {
            protocol.validateConfiguration(capabilities, strategy, imageModel, extraModelIds, modelOverrides)
        } catch (invalid: IllegalArgumentException) {
            cliUsage(invalid.message ?: "Invalid provider configuration.")
        }
        val secret = when (protocol) {
            ProviderProtocol.CodexApi -> checkNotNull(args.textInput("--api-key")).trim()
            else -> checkNotNull(args.readFile()).trim()
        }
        if (secret.isEmpty()) cliUsage("API key must not be blank.")
        val request = try {
            UpsertApiKeyProviderRequest(
                scope = args.writeScope,
                protocol = protocol,
                id = null,
                label = label,
                baseUrl = baseUrl,
                apiKey = secret,
                capabilities = capabilities,
                compactionStrategy = strategy,
                imageModel = imageModel,
                extraModelIds = extraModelIds,
                modelOverrides = modelOverrides,
            )
        } catch (invalid: IllegalArgumentException) {
            cliUsage(invalid.message ?: "Invalid provider configuration.")
        }
        val created = backend.upsertApiKeyProvider(request)
        cliOperationSuccess(CliJson.encodeToJsonElement(ProviderSummary.serializer(), created).withOwner(created.owner.cliOwner()))
    }
    command(CliCommandId.ProviderAddCodexApi, addApiKeyProvider(ProviderProtocol.CodexApi))
    command(CliCommandId.ProviderAddDeepSeekResponses, addApiKeyProvider(ProviderProtocol.DeepSeekResponses))
    command(CliCommandId.ProviderAddGeminiInteractions) { args ->
        val label = args.option("--label")?.trim()?.takeIf { it.isNotEmpty() } ?: cliUsage("Missing or blank --label.")
        val store = args.option("--store")?.let { it.toBooleanStrictOrNull() ?: cliUsage("--store must be true or false.") }
        val extraModelIds = parseExtraModelIdsOption(args.values("--extra-model"))
        val modelOverrides = parseModelOverridesArgs(args) ?: emptyList()
        try {
            ProviderProtocol.GeminiInteractions.validateConfiguration(
                capabilities = setOf(ProviderCapability.Llm),
                strategy = ProviderCompactionStrategy.Disabled,
                imageModel = null,
                extraModelIds = extraModelIds,
                modelOverrides = modelOverrides,
            )
        } catch (invalid: IllegalArgumentException) {
            cliUsage(invalid.message ?: "Invalid Gemini provider configuration.")
        }
        val secret = checkNotNull(args.readFile()).trim().takeIf { it.isNotEmpty() }
            ?: cliUsage("API key must not be blank.")
        val request = try {
            UpsertApiKeyProviderRequest(
                scope = args.writeScope,
                label = label,
                protocol = ProviderProtocol.GeminiInteractions,
                apiKey = secret,
                extraModelIds = extraModelIds,
                modelOverrides = modelOverrides,
                geminiStore = store,
            )
        } catch (invalid: IllegalArgumentException) {
            cliUsage(invalid.message ?: "Invalid provider configuration.")
        }
        val created = backend.upsertApiKeyProvider(request)
        cliOperationSuccess(CliJson.encodeToJsonElement(ProviderSummary.serializer(), created).withOwner(created.owner.cliOwner()))
    }

    command(CliCommandId.ProviderUpdate) { args ->
        if (args.values("--custom-model").isNotEmpty()) {
            cliUsage(
                "--custom-model has been retired. Use --extra-model <ID> to add catalog model IDs " +
                    "and --model-override '<PATTERN>:ctx=...,pct=...,auto_compact=...' (or --model-override-json <JSON>) to override model limits.",
            )
        }
        if (args.flag("--clear-custom-models")) {
            cliUsage("--clear-custom-models has been retired. Use --clear-extra-models and/or --clear-model-overrides instead.")
        }
        val providerId = args.positionals.single().trim().also { if (it.isEmpty()) cliUsage("Provider ID must not be blank.") }
        val inlineKey = args.option("--api-key")
        if (inlineKey != null && inlineKey.isBlank()) cliUsage("API key must not be blank.")
        val imageModel = args.option("--image-model")
        val clearImageModel = args.flag("--clear-image-model")
        val extraModelValues = args.values("--extra-model")
        val clearExtraModels = args.flag("--clear-extra-models")
        val overrideValues = args.values("--model-override")
        val overrideJson = args.option("--model-override-json")
        val clearModelOverrides = args.flag("--clear-model-overrides")
        val compactionRaw = args.option("--compaction")
        val strategy = parseCompactionStrategy(compactionRaw, args.option("--summary-model"))
        val label = args.option("--label")?.trim()?.also { if (it.isEmpty()) cliUsage("Provider label must not be blank.") }
        val baseUrl = args.option("--base-url")?.trim()?.also { if (it.isEmpty()) cliUsage("Base URL must not be blank.") }
        val capabilities = args.values("--capability").takeIf { it.isNotEmpty() }?.map(::parseProviderCapability)?.toSet()
        val imageModelPatch = when {
            clearImageModel -> ProviderImageModelPatch(null)
            imageModel != null -> ProviderImageModelPatch(
                imageModel.trim().also { if (it.isEmpty()) cliUsage("Image model must not be blank.") },
            )
            else -> null
        }
        val extraModelIds = when {
            clearExtraModels -> emptyList()
            extraModelValues.isNotEmpty() -> parseExtraModelIdsOption(extraModelValues)
            else -> null
        }
        val modelOverrides = if (clearModelOverrides) emptyList() else parseModelOverridesArgs(args)
        val geminiStore = args.option("--store")?.let {
            it.toBooleanStrictOrNull() ?: cliUsage("--store must be true or false.")
        }
        val secret = args.textInput("--api-key")?.trim()?.also {
            if (it.isEmpty()) cliUsage("API key must not be blank.")
        }
        val updated = backend.updateProvider(
            UpdateProviderRequest(
                scope = args.writeScope,
                id = providerId,
                label = label,
                baseUrl = baseUrl,
                apiKey = secret,
                capabilities = capabilities,
                compactionStrategy = strategy,
                imageModel = imageModelPatch,
                extraModelIds = extraModelIds,
                modelOverrides = modelOverrides,
                geminiStore = geminiStore,
            ),
        )
        cliOperationSuccess(CliJson.encodeToJsonElement(ProviderSummary.serializer(), updated).withOwner(updated.owner.cliOwner()))
    }

    command(CliCommandId.ProviderDelete) { args ->
        val providerId = args.positionals.single().trim().also { if (it.isEmpty()) cliUsage("Provider ID must not be blank.") }
        val deleted = backend.deleteProvider(providerId, args.writeScope)
        cliOperationSuccess(CliProviderDeleteOutput.serializer(), CliProviderDeleteOutput(providerId = providerId, deleted = deleted))
    }

    command(CliCommandId.ProviderTransferScope) { args ->
        val providerId = args.positionals.single().trim().also { if (it.isEmpty()) cliUsage("Provider ID must not be blank.") }
        val targetScope = args.requireParsed<ParsedStaticArgs.TargetScope>().value
        val ref = ResourceRef.Provider(providerId)
        val owner = backend.transferResourceScope(ref, targetScope)
        cliOperationSuccess(CliResourceScopeTransferOutput.serializer(), CliResourceScopeTransferOutput(ref, owner))
    }

    command(CliCommandId.ProviderTest) { args ->
        val providerId = args.positionals.single().trim().also { if (it.isEmpty()) cliUsage("Provider ID must not be blank.") }
        val result = backend.testProviderConnection(providerId, args.writeScope)
        val data = JsonObject(CliJson.encodeToJsonElement(TestProviderConnectionResult.serializer(), result).jsonObject - "ok")
        if (result.ok) {
            cliOperationSuccess(data)
        } else {
            operationFailure(
                code = "provider_test_failed",
                message = result.message?.trim()?.takeIf(String::isNotEmpty) ?: "Provider connection test failed.",
                phase = "test",
                outcome = CliOperationOutcome.Failed,
                details = listOf(CliOperationErrorDetail("provider_test", data)),
                status = HttpStatusCode.OK,
            )
        }
    }

    command(CliCommandId.ProviderRouting) { args ->
        val webSearch = args.option("--web-search")
        val image = args.option("--image")
        val current = backend.getSharedSettings()
        if (webSearch == null && image == null && !args.flag("--scope")) {
            return@command cliOperationSuccess(ToolRoutingSettings.serializer(), current.effective.routing())
        }
        val scope = args.writeScope
        val patch = if (scope == ResourceScope.User) current.userPatch else current.tenantPatch
        fun resolveValue(raw: String?, previous: SettingChoice<String>): SettingChoice<String> = when {
            raw == null -> previous
            raw.isBlank() -> cliUsage("Provider ID must not be blank.")
            raw.trim().equals("none", ignoreCase = true) -> SettingChoice.Unset
            raw.trim().equals("default", ignoreCase = true) -> SettingChoice.Default
            else -> SettingChoice.Set(raw.trim())
        }
        val next = patch.copy(
            webSearchProvider = resolveValue(webSearch, patch.webSearchProvider),
            imageProvider = resolveValue(image, patch.imageProvider),
        )
        if (webSearch != null || image != null) {
            when (scope) {
                ResourceScope.User -> backend.compareAndSetUserSettings(current.userRequest().copy(patch = next))
                ResourceScope.Tenant -> backend.compareAndSetTenantSettings(current.tenantRequest().copy(patch = next))
            } ?: return@command settingsConflict()
        }
        cliOperationSuccess(buildJsonObject {
            put("webSearchProvider", CliJson.encodeToJsonElement(next.webSearchProvider))
            put("imageProvider", CliJson.encodeToJsonElement(next.imageProvider))
        })
    }

    command(CliCommandId.ProviderModelsList) { args ->
        val providerId = args.positionals.single().trim().also { if (it.isEmpty()) cliUsage("Provider ID must not be blank.") }
        val entry = backend.getProviderCatalogs().firstOrNull { it.provider.id == providerId }
            ?: rejectBusiness(BusinessErrorCode.CREDENTIAL_NOT_FOUND)
        val owner = entry.provider.owner.cliOwner()
        val encoded = CliJson.encodeToJsonElement(ProviderCatalogEntry.serializer(), entry).jsonObject
        val projectedProvider = encoded.getValue("provider").withOwner(owner)
        cliOperationSuccess(JsonObject(encoded + ("provider" to projectedProvider)).withOwner(owner))
    }

    command(CliCommandId.ProviderModelsRefresh) { args ->
        val providerId = args.positionals.single().trim().also { if (it.isEmpty()) cliUsage("Provider ID must not be blank.") }
        cliOperationSuccess(ModelCatalogRefreshResult.serializer(), backend.refreshProviderModelCatalog(providerId, args.writeScope))
    }
}

private fun parseProviderCapability(raw: String): ProviderCapability = when (raw.trim().lowercase()) {
    "llm" -> ProviderCapability.Llm
    "web_search", "web-search", "websearch" -> ProviderCapability.WebSearch
    "image" -> ProviderCapability.Image
    else -> cliUsage("Unknown capability '$raw'; expected llm, web_search, or image.")
}

private fun parseCompactionStrategy(mode: String?, retiredModel: String?): ProviderCompactionStrategy? {
    if (retiredModel != null) cliUsage("--summary-model has been retired. Remove it; local_summary now uses local Handoff.")
    val normalized = mode?.trim()?.lowercase() ?: return null
    return when (normalized) {
        "remote_v2", "remote-v2", "remotev2" -> {
            ProviderCompactionStrategy.RemoteV2
        }
        "local_summary", "local-summary", "localsummary" ->
            ProviderCompactionStrategy.LocalSummary()
        "disabled" -> {
            ProviderCompactionStrategy.Disabled
        }
        else -> cliUsage("Unknown compaction strategy '$mode'; expected remote_v2, local_summary, or disabled.")
    }
}

private fun parseExtraModelIdsOption(rawValues: List<String>): List<OpenAiModelId> {
    val ids = rawValues.map { raw ->
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) cliUsage("Extra model ID must not be blank.")
        OpenAiModelId(trimmed)
    }
    try {
        validateExtraModelIds(ids)
    } catch (invalid: IllegalArgumentException) {
        cliUsage(invalid.message ?: "Invalid --extra-model list.")
    }
    return ids
}

private fun parseModelOverridesArgs(args: CliArguments): List<ProviderModelOverrideRule>? {
    val overrideValues = args.values("--model-override")
    val overrideJson = args.option("--model-override-json")
    if (overrideValues.isNotEmpty() && overrideJson != null) {
        cliUsage("Cannot combine --model-override with --model-override-json.")
    }
    return when {
        overrideJson != null -> parseModelOverridesJson(overrideJson)
        overrideValues.isNotEmpty() -> parseModelOverridesOption(overrideValues)
        else -> null
    }
}

private fun parseModelOverridesOption(rawValues: List<String>): List<ProviderModelOverrideRule> {
    val rules = rawValues.map(::parseModelOverrideRuleSpec)
    try {
        validateModelOverrideRules(rules)
    } catch (invalid: IllegalArgumentException) {
        cliUsage(invalid.message ?: "Invalid --model-override rules.")
    }
    return rules
}

private fun parseModelOverrideRuleSpec(raw: String): ProviderModelOverrideRule {
    val colon = raw.lastIndexOf(':')
    if (colon <= 0 || colon == raw.lastIndex) {
        cliUsage("Invalid --model-override '$raw': expected '<PATTERN>:ctx=...,pct=...,auto_compact=...'.")
    }
    val pattern = raw.substring(0, colon).trim()
    if (pattern.isEmpty()) {
        cliUsage("Invalid --model-override '$raw': pattern must not be blank.")
    }
    val specPart = raw.substring(colon + 1).trim()
    if (specPart.isEmpty()) {
        cliUsage("Invalid --model-override '$raw': at least one field (ctx, pct, auto_compact) is required.")
    }
    var contextWindow: Long? = null
    var effectivePercent: Long? = null
    var autoCompactionLimit: Long? = null
    for (entry in specPart.split(',')) {
        val trimmedEntry = entry.trim()
        if (trimmedEntry.isEmpty()) cliUsage("Invalid --model-override '$raw': empty field entry.")
        val eq = trimmedEntry.indexOf('=')
        if (eq <= 0 || eq == trimmedEntry.lastIndex) {
            cliUsage("Invalid --model-override field '$trimmedEntry': expected key=value.")
        }
        val key = trimmedEntry.substring(0, eq).trim().lowercase()
        val value = trimmedEntry.substring(eq + 1).trim()
        when (key) {
            "ctx", "context_window", "contextwindow" -> {
                if (contextWindow != null) cliUsage("Duplicate ctx field in --model-override '$raw'.")
                contextWindow = parseHumanTokenCount(value)
                    ?: cliUsage("Invalid ctx token count '$value' in --model-override '$raw'.")
            }
            "pct", "effective_context_window_percent", "usable_pct" -> {
                if (effectivePercent != null) cliUsage("Duplicate pct field in --model-override '$raw'.")
                effectivePercent = parseEffectiveContextWindowPercent(value)
                    ?: cliUsage(
                        "Invalid pct '$value' in --model-override '$raw': expected integer " +
                            "$MinEffectiveContextWindowPercent..$MaxEffectiveContextWindowPercent.",
                    )
            }
            "auto_compact", "auto-compact", "auto_compaction_token_limit", "autocompact" -> {
                if (autoCompactionLimit != null) cliUsage("Duplicate auto_compact field in --model-override '$raw'.")
                autoCompactionLimit = parseHumanTokenCount(value)
                    ?: cliUsage("Invalid auto_compact token count '$value' in --model-override '$raw'.")
            }
            else -> cliUsage("Unknown --model-override field '$key' in '$raw'; expected ctx, pct, or auto_compact.")
        }
    }
    return try {
        ProviderModelOverrideRule(
            pattern = pattern,
            contextWindow = contextWindow,
            effectiveContextWindowPercent = effectivePercent,
            autoCompactionTokenLimit = autoCompactionLimit,
        )
    } catch (invalid: IllegalArgumentException) {
        cliUsage(invalid.message ?: "Invalid --model-override '$raw'.")
    }
}

private fun parseModelOverridesJson(rawJson: String): List<ProviderModelOverrideRule> {
    val trimmed = rawJson.trim()
    val rules = if (trimmed.startsWith('{')) {
        listOf(decodeSettingsRequest(ProviderModelOverrideRule.serializer(), trimmed, "Invalid --model-override-json object."))
    } else {
        decodeSettingsRequest(
            ListSerializer(ProviderModelOverrideRule.serializer()),
            trimmed,
            "Invalid --model-override-json array.",
        )
    }
    try {
        validateModelOverrideRules(rules)
    } catch (invalid: IllegalArgumentException) {
        cliUsage(invalid.message ?: "Invalid --model-override-json rules.")
    }
    return rules
}

// --- Settings ---

private fun EffectiveSharedSettings.routing(): ToolRoutingSettings = ToolRoutingSettings(
    webSearchProviderId = (webSearchProvider as? SettingChoice.Set)?.value,
    imageProviderId = (imageProvider as? SettingChoice.Set)?.value,
)

private fun SharedSettingsSnapshot.userRequest() = CompareAndSetUserSettingsRequest(
    userRevision, userPatch, rejectedTenantContextDirs, userCustomContextDirs,
)

private fun SharedSettingsSnapshot.tenantRequest() = CompareAndSetTenantSettingsRequest(
    tenantRevision, tenantPatch, tenantContextDirs,
)

private fun settingsConflict() = operationFailure(
    code = "settings_conflict",
    message = "Settings changed. Read the layer again before retrying.",
    phase = "settings",
    outcome = CliOperationOutcome.Rejected,
    status = HttpStatusCode.Conflict,
)

private fun CliHandlers.registerSettingsCommands(backend: CliResourceBackend) {

    command(CliCommandId.SettingsGet) { args ->
        val snapshot = backend.getSharedSettings()
        val environments = backend.getEnvironmentsForCwdDisplay()
        when (checkNotNull(CliScope.parse(args.option("--scope"), settingsRead = true))) {
            CliScope.User -> cliOperationSuccess(
                CliUserSettingsDocument.serializer(),
                projectUserSettings(snapshot, environments),
            )
            CliScope.Tenant -> cliOperationSuccess(
                CliTenantSettingsDocument.serializer(),
                projectTenantSettings(snapshot, environments),
            )
            CliScope.Effective -> cliOperationSuccess(
                CliEffectiveSettingsDocument.serializer(),
                projectEffectiveSettings(snapshot, environments),
            )
        }
    }

    command(CliCommandId.SettingsSet) { args ->
        val scope = args.writeScope
        if (scope == ResourceScope.Tenant &&
            !ResourceOwner.Tenant(identity.user.tenantId).canWriteBy(identity.user)
        ) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN_SCOPE)
        }
        val raw = checkNotNull(args.textInput("--json"))
        val saved = try {
            when (scope) {
                ResourceScope.User -> {
                    val request = decodeSettingsRequest(
                        CliUserSettingsDocument.serializer(),
                        raw,
                        "Invalid user settings JSON.",
                    )
                    if (request.expectedRevision < 0L) cliUsage("expectedRevision must be non-negative.")
                    val current = backend.getSharedSettings()
                    if (request.expectedRevision != current.userRevision) return@command settingsConflict()
                    val environments = backend.getEnvironmentsForCwdDisplay()
                    val resolved = resolveUserSettingsUpdate(request, current, environments)
                        ?: return@command settingsConflict()
                    backend.compareAndSetUserSettings(resolved)
                }
                ResourceScope.Tenant -> {
                    val request = decodeSettingsRequest(
                        CliTenantSettingsDocument.serializer(),
                        raw,
                        "Invalid tenant settings JSON.",
                    )
                    if (request.expectedRevision < 0L) cliUsage("expectedRevision must be non-negative.")
                    val current = backend.getSharedSettings()
                    if (request.expectedRevision != current.tenantRevision) return@command settingsConflict()
                    val environments = backend.getEnvironmentsForCwdDisplay()
                    val resolved = resolveTenantSettingsUpdate(request, current, environments)
                        ?: return@command settingsConflict()
                    backend.compareAndSetTenantSettings(resolved)
                }
            }
        } catch (rejected: CliSettingsEditRejected) {
            return@command operationFailure(
                code = rejected.code,
                message = rejected.message,
                phase = "settings",
                outcome = CliOperationOutcome.Rejected,
                status = rejected.status,
            )
        }
        saved ?: return@command settingsConflict()
        cliOperationSuccess()
    }
}

// --- Hooks ---

private fun CliHandlers.registerHookCommands(backend: CliResourceBackend) {

    command(CliCommandId.HookList) { args ->
        val sections = args.requireParsed<ParsedStaticArgs.HookList>().sections
        val envsById = backend.getEnvironments().associateBy { it.environmentId.value }
        val rows = buildList {
            for (section in sections) {
                backend.listUserNotificationHooks(section.kind).forEach { add(it.toCliRow(section.token, envsById)) }
            }
        }
        cliOperationItems(CliHookRow.serializer(), rows)
    }

    command(CliCommandId.HookAdd) { args ->
        val trimmedName = args.option("--name")!!.trim().takeIf { it.isNotEmpty() } ?: cliUsage("Hook name must not be blank.")
        val envName = args.option("--env")!!.takeIf { it.isNotBlank() } ?: cliUsage("--env must not be blank.")
        val command = args.option("--command")!!.takeIf { it.isNotBlank() } ?: cliUsage("Hook command must not be blank.")
        val section = args.requireParsed<ParsedStaticArgs.HookWrite>().section
        val target = try {
            resolveEnvironmentByName(backend.getEnvironments(), envName)
        } catch (rejected: CliOperationRejected) {
            return@command operationFailure(rejected.code, rejected.diagnostic, "resolve_environment", CliOperationOutcome.Rejected)
        }
        backend.saveUserNotificationHook(
            SaveUserNotificationHookRequest(section.kind, trimmedName, target.environmentId.value, command, enabled = true),
        )
        cliOperationSuccess(
            CliHookMutationResult.serializer(),
            CliHookMutationResult(scope = section.token, name = trimmedName, envName = target.displayName),
        )
    }

    command(CliCommandId.HookRemove) { args ->
        val trimmedName = args.option("--name")!!.trim().takeIf { it.isNotEmpty() } ?: cliUsage("Hook name must not be blank.")
        val section = args.requireParsed<ParsedStaticArgs.HookWrite>().section
        val hook = backend.listUserNotificationHooks(section.kind).singleOrNull { it.name == trimmedName }
        if (hook == null || !backend.deleteUserNotificationHook(hook.hookId)) {
            return@command operationFailure(
                code = "hook_not_found",
                message = "No ${section.token} hook named '$trimmedName' was found.",
                phase = "remove",
                outcome = CliOperationOutcome.Rejected,
            )
        }
        cliOperationSuccess(
            CliHookMutationResult.serializer(),
            CliHookMutationResult(scope = section.token, name = trimmedName, removed = true),
        )
    }
}

private val CliHookSection.kind: UserNotificationHookKind
    get() = when (this) {
        CliHookSection.Backend -> UserNotificationHookKind.Notification
        CliHookSection.Frontend -> UserNotificationHookKind.TuiLocalError
    }

private fun UserNotificationHook.toCliRow(scope: String, environmentsById: Map<String, EnvironmentDescriptor>): CliHookRow {
    val env = environmentsById[environmentId]
    return CliHookRow(
        scope = scope,
        name = name,
        envName = env?.displayName,
        envStatus = env?.status?.wireName() ?: "unknown",
        enabled = enabled,
        command = command,
    )
}

// --- Dynamic MCP discovery and tool invocation ---

internal fun McpManagedServerState.toolListSummary(): String {
    val cleaned = description.singleLineCliSummary()
    if (cleaned.isNotBlank()) return cleaned
    val status = if (!enabled) {
        "disabled"
    } else {
        when (val state = connection) {
            null -> "not yet connected"
            McpClientState.Initializing -> "initializing"
            McpClientState.Connecting -> "connecting"
            McpClientState.AuthenticationBlocked -> "authentication required"
            McpClientState.Healthy -> "connected"
            McpClientState.Closed -> "closed"
            is McpClientState.Failed -> when (state.reason) {
                McpClientFailureReason.EnvironmentOffline -> "environment offline"
                else -> "connection failed: ${state.reason}"
            }
        }
    }
    val target = stdioEnvironmentId?.let { "; ${stdioTargetForCli()}" }.orEmpty()
    return "MCP server ($status$target).".singleLineCliSummary()
}

internal fun McpManagedServerState?.isStarting(): Boolean =
    this != null && enabled &&
        (connection == null || connection == McpClientState.Initializing || connection == McpClientState.Connecting)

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

internal fun formatUnavailableMcpServerDiagnostic(
    serverName: String,
    state: McpManagedServerState?,
    allServers: List<McpManagedServerState>,
    mcpConnectTimeout: Duration,
): String {
    val formattedName = formatCliArg(serverName)
    if (state == null) {
        val available = allServers.map { it.serverName }.filter(::isDynamicCandidate)
        return if (available.isNotEmpty()) {
            "MCP server $formattedName is not configured. Mountable MCP servers: " +
                "${available.joinToString(", ", transform = ::formatCliArg)}. " +
                "Run 'kodex mcp list' or 'kodex --help' for available commands."
        } else {
            "MCP server $formattedName is not configured. No mountable MCP servers are available as CLI commands; " +
                "run 'kodex mcp list' to inspect configured servers or 'kodex --help' for built-in commands."
        }
    }
    fun writeCommand(action: String) = formatMcpManagementCommand(
        if (state.owner is ResourceOwner.Tenant) "$action --scope tenant" else action, serverName,
    )
    if (!state.enabled) {
        return "MCP server $formattedName is disabled. Enable it with:\n" +
            writeCommand("enable")
    }
    return when (val connection = state.connection) {
        McpClientState.AuthenticationBlocked ->
            "MCP server $formattedName requires authentication (${state.authentication.describeForCli()}). Inspect it with:\n" +
                formatMcpManagementCommand("status", serverName)
        null, McpClientState.Connecting, McpClientState.Initializing -> {
            val status = if (connection == McpClientState.Initializing) {
                "still initializing on ${state.stdioTargetForCli()}"
            } else {
                "still connecting"
            }
            "MCP server $formattedName is $status and did not become ready within $mcpConnectTimeout. Inspect it with:\n" +
                formatMcpManagementCommand("status", serverName)
        }
        is McpClientState.Failed -> when (connection.reason) {
            McpClientFailureReason.EnvironmentOffline ->
                "MCP server $formattedName is unavailable: ${state.stdioTargetForCli()} is offline. " +
                    "Start its daemon with 'kodex daemon run' or select an online environment in backend settings."
            else ->
                "MCP server $formattedName failed to connect (${connection.reason}). Inspect or reconnect it with:\n" +
                    "${formatMcpManagementCommand("status", serverName)}\n" +
                    writeCommand("reconnect")
        }
        McpClientState.Closed ->
            "MCP server $formattedName is closed and unavailable. Inspect or reconnect it with:\n" +
                "${formatMcpManagementCommand("status", serverName)}\n" +
                writeCommand("reconnect")
        McpClientState.Healthy ->
            "MCP server $formattedName is connected but publishes no tools."
    }
}
