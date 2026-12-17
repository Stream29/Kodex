@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.cli.contract.CliContract
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.businessDiagnostic
import io.github.stream29.kodex.app.cloudbackend.forDiagnosticLog
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderImageModelPatch
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpSecretDraft
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.mcp.contract.McpStdioDraft
import io.github.stream29.kodex.mcp.contract.McpStreamableHttpDraft
import io.github.stream29.kodex.mcp.contract.toConfiguration
import io.github.stream29.kodex.mcp.contract.validatedName
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.parseHumanTokenCount
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateModelOverrideRules
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration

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

internal fun createCliCoreEngine(
    backend: CliCoreBackend,
    media: CliMediaGateway = CliMediaGateway(backend),
    configureStreaming: CliHandlers.() -> Unit = {},
): CliEngine {
    val registry = CliHandlers()
    registerCliCoreCommands(registry, backend)
    registry.configureStreaming()
    val dynamic = CliDynamicMcpCommands(backend, media)
    return CliEngine(registry, dynamic)
}

// --- ACP ---

private fun CliHandlers.registerAcpCommands(backend: CliCoreBackend) {

    command(CliCommandId.AcpEnvs) { args ->
        args.operands(0)
        val envs = backend.listAcpEnvironments()
        CliResult.Text(AcpCliJson.encodeToString(ListSerializer(AcpEnvironmentSummary.serializer()), envs) + "\n")
    }

    command(CliCommandId.AcpClientList) { args ->
        args.operands(0)
        val configs = backend.listAcpClientConfigs()
        CliResult.Text(AcpCliJson.encodeToString(ListSerializer(AcpClientConfig.serializer()), configs) + "\n")
    }

    command(CliCommandId.AcpClientAdd) { args ->
        args.operands(0)
        val id = args.option("--id")?.also { if (it.isBlank()) cliUsage("ACP client profile ID must not be blank.") }
        val name = args.option("--name")?.also { if (it.isBlank()) cliUsage("Client profile name must not be blank.") }
            ?: cliUsage("Missing required --name.")
        val envSelector = args.option("--env")?.also { if (it.isBlank()) cliUsage("Environment name or ID must not be blank.") }
            ?: cliUsage("Missing required --env.")
        val command = args.option("--command")?.also {
            if (it.isBlank() || '\u0000' in it) cliUsage("Command must not be blank or contain NUL bytes.")
        } ?: cliUsage("Missing required --command.")
        val execArgs = args.values("--arg").also { list ->
            if (list.any { '\u0000' in it }) cliUsage("Arguments must not contain NUL bytes.")
        }
        val defaults = args.values("--default").associate(::parseKeyValueOption)
        val envId = resolveAcpEnvironmentId(backend.getEnvironments(), envSelector)
        val created = backend.upsertAcpClientConfig(
            id = id,
            name = name,
            environmentId = envId,
            command = command,
            args = execArgs,
            defaults = defaults,
        )
        val profile = if (args.flag("--probe")) {
            try {
                backend.probeAcpClientConfigOptions(created.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: BusinessRejected) {
                val detail = formatCliBusinessDiagnostic(failure)
                val suffix = detail?.let { ": $it" }.orEmpty()
                return@command CliResult.Text(
                    body = "${failure.code.name} (HTTP ${failure.code.status}): ACP client '${created.id}' was saved, but probing failed$suffix\n",
                    exitCode = 1,
                    status = HttpStatusCode.fromValue(failure.code.status),
                )
            } catch (failure: Exception) {
                acpCliCommandLogger.error(failure.forDiagnosticLog()) {
                    "Unexpected ACP client probe failure after saving client '${created.id}'."
                }
                return@command CliResult.Text(
                    body = "${BusinessErrorCode.INTERNAL.name} (HTTP ${BusinessErrorCode.INTERNAL.status}): ACP client '${created.id}' was saved, but probing failed: ${failure.businessDiagnostic()}\n",
                    exitCode = 1,
                    status = HttpStatusCode.InternalServerError,
                )
            }
        } else created
        CliResult.Text(AcpCliJson.encodeToString(AcpClientConfig.serializer(), profile) + "\n")
    }

    command(CliCommandId.AcpClientProbe) { args ->
        args.operands(0)
        val id = args.option("--id")?.also { if (it.isBlank()) cliUsage("ACP client profile ID must not be blank.") }
            ?: cliUsage("Missing required --id.")
        val cwd = args.option("--cwd")?.also {
            if (it.isBlank() || '\u0000' in it) cliUsage("Working directory must not be blank or contain NUL bytes.")
        }
        val probed = backend.probeAcpClientConfigOptions(id, cwd)
        CliResult.Text(AcpCliJson.encodeToString(AcpClientConfig.serializer(), probed) + "\n")
    }

    command(CliCommandId.AcpClientUsage) { args ->
        args.operands(1)
        val id = args.positionals.single().takeIf(String::isNotBlank) ?: cliUsage("ACP client ID must not be blank.")
        val cached = args.flag("--cached")
        val maxAge = args.option("--max-age")?.let {
            if (cached) cliUsage("--cached and --max-age are mutually exclusive.")
            it.toLongOrNull()?.takeIf { seconds -> seconds >= 0 } ?: cliUsage("--max-age must be non-negative integer seconds.")
        }
        val state = try {
            if (!cached) backend.refreshAcpClientAccountUsage(id, maxAge)
            backend.getAcpClientAccountUsage(id)
        } catch (failure: BusinessRejected) {
            if (failure.code != BusinessErrorCode.ACP_CLIENT_NOT_FOUND) throw failure
            return@command cliBusinessFailure(failure, fallbackDiagnostic = "ACP client profile '$id' was not found.")
        }
        val ok = state is AcpAccountUsageState.Available || (cached && state == AcpAccountUsageState.Idle)
        cliJson(AcpAccountUsageState.serializer(), state, exitCode = if (ok) 0 else 1)
    }

    command(CliCommandId.AcpClientDelete) { args ->
        args.operands(0)
        val id = args.option("--id")?.also { if (it.isBlank()) cliUsage("ACP client profile ID must not be blank.") }
            ?: cliUsage("Missing required --id.")
        val deleted = backend.deleteAcpClientConfig(id)
        cliJson(buildJsonObject {
            put("id", id)
            put("deleted", deleted)
        })
    }
}

private fun resolveAcpEnvironmentId(environments: List<EnvironmentDescriptor>, selector: String): String {
    val active = environments.filter { it.status != EnvironmentStatus.Revoked }
    active.firstOrNull { it.environmentId.value == selector }?.let { return it.environmentId.value }
    val matches = active.filter { it.displayName == selector }
    if (matches.isEmpty()) cliUsage("Unknown execution environment '$selector'.")
    if (matches.size > 1) cliUsage("Environment name '$selector' matches multiple environments; specify an environment ID.")
    return matches.single().environmentId.value
}

// --- MCP (non-OAuth; T17b registers `mcp login` and OAuth `mcp add --oauth`) ---

private fun CliHandlers.registerMcpCommands(backend: CliCoreBackend) {

    command(CliCommandId.McpList) { args ->
        args.operands(0)
        val summaries = backend.getMcpServers().map { state ->
            CliMcpServerSummary(state = state, reservedNameConflict = state.serverName in CliContract.reservedTopLevelNames)
        }
        cliJson(ListSerializer(CliMcpServerSummary.serializer()), summaries)
    }

    command(CliCommandId.McpStatus) { args ->
        args.operands(1)
        val serverName = args.operand(0, "server").trim().also { if (it.isEmpty()) cliUsage("MCP server name must not be blank.") }
        val state = backend.getMcpServers().firstOrNull { it.serverName == serverName }
            ?: rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)
        val tools = backend.listMcpTools().filter { it.serverName == serverName }
        cliJson(
            CliMcpServerDetail.serializer(),
            CliMcpServerDetail(
                state = state,
                reservedNameConflict = state.serverName in CliContract.reservedTopLevelNames,
                tools = tools,
            ),
        )
    }

    command(CliCommandId.McpAdd) { args ->
        args.operands(1)
        val rawName = args.operand(0, "server")
        val url = args.option("--url")
        val envName = args.option("--env")
        val command = args.option("--command")
        val description = args.option("--description") ?: ""
        val disabled = args.flag("--disabled")
        val headersRaw = args.values("--header")

        val hasUrl = url != null
        val hasStdio = envName != null || command != null
        if (hasUrl && hasStdio) cliUsage("Specify either --url (Streamable HTTP) or --env and --command (Stdio), not both.")
        if (!hasUrl && !hasStdio) cliUsage("Specify --url for a Streamable HTTP server or --env and --command for a Stdio server.")
        if (!hasUrl && headersRaw.isNotEmpty()) cliUsage("--header is only valid with --url (Streamable HTTP).")

        var resolvedEnvName: String? = null
        val draft: McpServerDraft = if (hasUrl) {
            val headers = parseMcpHeaders(headersRaw)
            McpServerDraft.StreamableHttp(
                serverName = rawName,
                enabled = !disabled,
                description = description,
                configuration = McpStreamableHttpDraft(url = url, headers = headers, oauth = null),
            )
        } else {
            if (envName == null || command == null) cliUsage("Stdio MCP servers require both --env and --command.")
            val target = try {
                resolveMutableEnvironmentByName(backend.getEnvironments(), envName)
            } catch (rejected: CliOperationRejected) {
                return@command CliResult.Text("${rejected.diagnostic}\n", exitCode = 1)
            }
            resolvedEnvName = target.displayName
            McpServerDraft.Stdio(
                serverName = rawName,
                enabled = !disabled,
                description = description,
                configuration = McpStdioDraft(command = command, environmentId = target.environmentId.value),
            )
        }

        val name = try {
            draft.validatedName()
        } catch (invalid: IllegalArgumentException) {
            cliUsage(invalid.message ?: "Invalid MCP server name.")
        }
        val configuration = try {
            draft.toConfiguration(existing = null, preserveOAuth = false)
        } catch (invalid: IllegalArgumentException) {
            cliUsage(invalid.message ?: "Invalid MCP server configuration.")
        }
        val current = backend.getSettings()
        if (name in current.mcpServers) {
            return@command CliResult.Text("MCP server '$name' already exists.\n", exitCode = 1)
        }
        val updated = current.copy(mcpServers = current.mcpServers + (name to configuration))
        if (!backend.compareAndSetSettings(current, updated)) {
            return@command CliResult.Text("Settings conflict: settings changed concurrently; retry 'kodex mcp add'.\n", exitCode = 1)
        }
        val transport = when (configuration) {
            is McpServerConfiguration.StreamableHttp -> "streamable_http"
            is McpServerConfiguration.Stdio -> "stdio"
        }
        cliJson(
            CliMcpAddOutput.serializer(),
            CliMcpAddOutput(
                name = name,
                transport = transport,
                enabled = configuration.enabled,
                envName = resolvedEnvName,
                oauthEnabled = if (configuration is McpServerConfiguration.StreamableHttp) configuration.oauth != null else null,
            ),
        )
    }

    command(CliCommandId.McpRemove) { args ->
        args.operands(1)
        val name = args.operand(0, "server").trim().also { if (it.isEmpty()) cliUsage("An MCP server name must not be blank.") }
        val current = backend.getSettings()
        if (name !in current.mcpServers) rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)
        val updated = current.copy(mcpServers = current.mcpServers - name)
        if (!backend.compareAndSetSettings(current, updated)) {
            return@command CliResult.Text("Settings conflict: settings changed concurrently; retry 'kodex mcp remove'.\n", exitCode = 1)
        }
        cliJson(CliMcpRemoveOutput.serializer(), CliMcpRemoveOutput(name = name, removed = true))
    }

    command(CliCommandId.McpReconnect) { args ->
        args.operands(1)
        val name = args.operand(0, "server").trim().also { if (it.isEmpty()) cliUsage("An MCP server name must not be blank.") }
        backend.reconnectMcpServer(name)
        val state = backend.getMcpServers().firstOrNull { it.serverName == name }
            ?: rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)
        cliJson(McpManagedServerState.serializer(), state)
    }

    command(CliCommandId.McpEnable) { args ->
        args.operands(1)
        val name = args.operand(0, "server").trim().also { if (it.isEmpty()) cliUsage("An MCP server name must not be blank.") }
        val state = backend.setMcpServerEnabled(name, enabled = true)
        cliJson(McpManagedServerState.serializer(), state)
    }

    command(CliCommandId.McpDisable) { args ->
        args.operands(1)
        val name = args.operand(0, "server").trim().also { if (it.isEmpty()) cliUsage("An MCP server name must not be blank.") }
        val state = backend.setMcpServerEnabled(name, enabled = false)
        cliJson(McpManagedServerState.serializer(), state)
    }

    command(CliCommandId.McpLogout) { args ->
        args.operands(1)
        val name = args.operand(0, "server").trim().also { if (it.isEmpty()) cliUsage("An MCP server name must not be blank.") }
        backend.logoutMcpServer(name)
        cliJson(CliMcpLogoutOutput.serializer(), CliMcpLogoutOutput(name = name, loggedOut = true))
    }
}

private fun parseMcpHeaders(entries: List<String>): Map<String, McpSecretDraft> = buildMap {
    for (entry in entries) {
        val eq = entry.indexOf('=')
        if (eq <= 0) cliUsage("Invalid --header format: expected NAME=VALUE with a non-blank header name.")
        val name = entry.substring(0, eq).trim()
        if (name.isEmpty()) cliUsage("Invalid --header format: header name must not be blank.")
        if (name in this) cliUsage("Duplicate HTTP header name '$name'.")
        put(name, McpSecretDraft.Replace(entry.substring(eq + 1)))
    }
}

// --- Provider (non-OAuth; masked summaries only) ---

private fun CliHandlers.registerProviderCommands(backend: CliCoreBackend) {

    command(CliCommandId.ProviderList) { args ->
        args.operands(0)
        val settings = backend.getSettings()
        val providers = backend.listProviders()
        cliJson(
            CliProviderListOutput.serializer(),
            CliProviderListOutput(
                toolRouting = settings.toolRouting,
                defaultProviderId = when (val config = settings.newSession.providerConfig) {
                    is AgentProviderSelection.Responses -> config.providerId
                    is AgentProviderConfig.Gemini -> config.providerId
                    is AgentProviderConfig.Acp -> null
                },
                providers = providers,
            ),
        )
    }

    fun addApiKeyProvider(protocol: ProviderProtocol): CliHandler = { args ->
        args.operands(0)
        if (args.values("--custom-model").isNotEmpty()) {
            cliUsage(
                "--custom-model has been retired. Use --extra-model <ID> to add catalog model IDs " +
                    "and --model-override '<PATTERN>:ctx=...,pct=...,auto_compact=...' (or --model-override-json <JSON>) to override model limits.",
            )
        }
        val label = args.option("--label")?.trim()?.takeIf { it.isNotEmpty() } ?: cliUsage("Missing or blank --label.")
        val baseUrl = args.option("--base-url")?.trim()
        if ((baseUrl ?: protocol.defaultBaseUrl).isNullOrBlank()) cliUsage("Missing or blank --base-url.")
        val secret = checkNotNull(args.textInput("--api-key")).trim()
        if (secret.isEmpty()) cliUsage("API key must not be blank.")
        val capabilities = args.values("--capability").map(::parseProviderCapability).toSet().ifEmpty { setOf(ProviderCapability.Llm) }
        val summaryModel = args.option("--summary-model")?.trim()?.also {
            if (it.isEmpty()) cliUsage("Summary model must not be blank.")
        }?.let(::OpenAiModelId)
        val strategy = parseCompactionStrategy(args.option("--compaction"), summaryModel)
            ?: ProviderCompactionStrategy.LocalSummary(summaryModel)
        val extraModelIds = parseExtraModelIdsOption(args.values("--extra-model"))
        val overrideValues = args.values("--model-override")
        val overrideJson = args.option("--model-override-json")
        if (overrideValues.isNotEmpty() && overrideJson != null) {
            cliUsage("Cannot combine --model-override with --model-override-json.")
        }
        val modelOverrides = when {
            overrideJson != null -> parseModelOverridesJson(overrideJson)
            overrideValues.isNotEmpty() -> parseModelOverridesOption(overrideValues)
            else -> emptyList()
        }
        val request = try {
            UpsertApiKeyProviderRequest(
                protocol = protocol,
                id = null,
                expectedGeneration = null,
                label = label,
                baseUrl = baseUrl,
                apiKey = secret,
                capabilities = capabilities,
                compactionStrategy = strategy,
                imageModel = args.option("--image-model")?.trim()?.takeIf { it.isNotEmpty() },
                extraModelIds = extraModelIds,
                modelOverrides = modelOverrides,
            )
        } catch (invalid: IllegalArgumentException) {
            cliUsage(invalid.message ?: "Invalid provider configuration.")
        }
        cliJson(ProviderSummary.serializer(), backend.upsertApiKeyProvider(request))
    }
    command(CliCommandId.ProviderAddCodexApi, addApiKeyProvider(ProviderProtocol.CodexApi))
    command(CliCommandId.ProviderAddDeepSeekResponses, addApiKeyProvider(ProviderProtocol.DeepSeekResponses))
    command(CliCommandId.ProviderAddGeminiInteractions) { args ->
        args.operands(0)
        val label = args.option("--label")?.trim()?.takeIf { it.isNotEmpty() } ?: cliUsage("Missing or blank --label.")
        val secret = args.stdin?.trim()?.takeIf { it.isNotEmpty() } ?: cliUsage("API key must not be blank.")
        val store = args.option("--store")?.let { it.toBooleanStrictOrNull() ?: cliUsage("--store must be true or false.") }
        cliJson(ProviderSummary.serializer(), backend.upsertApiKeyProvider(
            UpsertApiKeyProviderRequest(
                label = label, protocol = ProviderProtocol.GeminiInteractions, apiKey = secret, geminiStore = store,
            ),
        ))
    }

    command(CliCommandId.ProviderUpdate) { args ->
        args.operands(1)
        if (args.values("--custom-model").isNotEmpty()) {
            cliUsage(
                "--custom-model has been retired. Use --extra-model <ID> to add catalog model IDs " +
                    "and --model-override '<PATTERN>:ctx=...,pct=...,auto_compact=...' (or --model-override-json <JSON>) to override model limits.",
            )
        }
        if (args.flag("--clear-custom-models")) {
            cliUsage("--clear-custom-models has been retired. Use --clear-extra-models and/or --clear-model-overrides instead.")
        }
        val providerId = args.operand(0, "id").trim().also { if (it.isEmpty()) cliUsage("Provider ID must not be blank.") }
        val inlineKey = args.option("--api-key")
        val stdinKey = args.flag("--stdin")
        if (inlineKey != null && stdinKey) cliUsage("Cannot combine --api-key with --stdin.")
        val imageModel = args.option("--image-model")
        val clearImageModel = args.flag("--clear-image-model")
        if (imageModel != null && clearImageModel) cliUsage("Cannot combine --image-model with --clear-image-model.")
        val extraModelValues = args.values("--extra-model")
        val clearExtraModels = args.flag("--clear-extra-models")
        if (extraModelValues.isNotEmpty() && clearExtraModels) {
            cliUsage("Cannot combine --extra-model with --clear-extra-models.")
        }
        val overrideValues = args.values("--model-override")
        val overrideJson = args.option("--model-override-json")
        val clearModelOverrides = args.flag("--clear-model-overrides")
        val overrideSources = listOf(overrideValues.isNotEmpty(), overrideJson != null, clearModelOverrides).count { it }
        if (overrideSources > 1) {
            cliUsage("Specify at most one of --model-override, --model-override-json, or --clear-model-overrides.")
        }
        val compactionRaw = args.option("--compaction")
        val summaryModel = args.option("--summary-model")?.trim()?.also {
            if (it.isEmpty()) cliUsage("Summary model must not be blank.")
        }?.let(::OpenAiModelId)
        if (compactionRaw == null && summaryModel != null) {
            cliUsage("--summary-model requires --compaction local_summary.")
        }
        val strategy = parseCompactionStrategy(compactionRaw, summaryModel)
        val secret = when {
            stdinKey -> (args.stdin ?: cliUsage("--stdin requires standard input.")).trim().also {
                if (it.isEmpty()) cliUsage("API key must not be blank.")
            }
            inlineKey != null -> inlineKey.trim().also { if (it.isEmpty()) cliUsage("API key must not be blank.") }
            else -> null
        }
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
        val modelOverrides = when {
            clearModelOverrides -> emptyList()
            overrideJson != null -> parseModelOverridesJson(overrideJson)
            overrideValues.isNotEmpty() -> parseModelOverridesOption(overrideValues)
            else -> null
        }
        val expectedGeneration = args.option("--expected-generation")?.let { raw ->
            raw.trim().toLongOrNull()?.takeIf { it >= 0L }
                ?: cliUsage("Invalid --expected-generation '$raw': expected a non-negative integer.")
        } ?: backend.listProviders().firstOrNull { it.id == providerId }?.generation
            ?: rejectBusiness(BusinessErrorCode.CREDENTIAL_NOT_FOUND)
        val updated = backend.updateProvider(
            UpdateProviderRequest(
                id = providerId,
                expectedGeneration = expectedGeneration,
                label = label,
                baseUrl = baseUrl,
                apiKey = secret,
                capabilities = capabilities,
                compactionStrategy = strategy,
                imageModel = imageModelPatch,
                extraModelIds = extraModelIds,
                modelOverrides = modelOverrides,
                geminiStore = args.option("--store")?.let {
                    it.toBooleanStrictOrNull() ?: cliUsage("--store must be true or false.")
                },
            ),
        )
        cliJson(ProviderSummary.serializer(), updated)
    }

    command(CliCommandId.ProviderDelete) { args ->
        args.operands(1)
        val providerId = args.operand(0, "id").trim().also { if (it.isEmpty()) cliUsage("Provider ID must not be blank.") }
        val deleted = backend.deleteProvider(providerId)
        cliJson(CliProviderDeleteOutput.serializer(), CliProviderDeleteOutput(providerId = providerId, deleted = deleted))
    }

    command(CliCommandId.ProviderTest) { args ->
        args.operands(1)
        val providerId = args.operand(0, "id").trim().also { if (it.isEmpty()) cliUsage("Provider ID must not be blank.") }
        val result = backend.testProviderConnection(providerId)
        cliJson(TestProviderConnectionResult.serializer(), result, exitCode = if (result.ok) 0 else 1)
    }

    command(CliCommandId.ProviderRouting) { args ->
        args.operands(0)
        val webSearch = args.option("--web-search")
        val image = args.option("--image")
        if (webSearch == null && image == null) {
            return@command cliJson(ToolRoutingSettings.serializer(), backend.getSettings().toolRouting)
        }
        fun resolveValue(raw: String?, fallback: String?): String? = when {
            raw == null -> fallback
            raw.trim().equals("none", ignoreCase = true) -> null
            else -> raw.trim().also { if (it.isEmpty()) cliUsage("Provider ID must not be blank.") }
        }
        var applied: ToolRoutingSettings? = null
        repeat(4) {
            if (applied != null) return@repeat
            val current = backend.getSettings()
            val next = ToolRoutingSettings(
                webSearchProviderId = resolveValue(webSearch, current.toolRouting.webSearchProviderId),
                imageProviderId = resolveValue(image, current.toolRouting.imageProviderId),
            )
            if (current.toolRouting == next || backend.compareAndSetSettings(current, current.copy(toolRouting = next))) {
                applied = next
            }
        }
        val finalRouting = applied
            ?: return@command CliResult.Text("Failed to update tool routing due to concurrent settings changes.\n", exitCode = 1)
        cliJson(ToolRoutingSettings.serializer(), finalRouting)
    }

    command(CliCommandId.ProviderModelsRefresh) { args ->
        args.operands(1)
        val providerId = args.operand(0, "id").trim().also { if (it.isEmpty()) cliUsage("Provider ID must not be blank.") }
        cliJson(ModelCatalogRefreshResult.serializer(), backend.refreshProviderModelCatalog(providerId))
    }
}

private fun parseProviderCapability(raw: String): ProviderCapability = when (raw.trim().lowercase()) {
    "llm" -> ProviderCapability.Llm
    "web_search", "web-search", "websearch" -> ProviderCapability.WebSearch
    "image" -> ProviderCapability.Image
    else -> cliUsage("Unknown capability '$raw'; expected llm, web_search, or image.")
}

private fun parseCompactionStrategy(mode: String?, summaryModel: OpenAiModelId?): ProviderCompactionStrategy? {
    val normalized = mode?.trim()?.lowercase() ?: return null
    return when (normalized) {
        "remote_v2", "remote-v2", "remotev2" -> {
            if (summaryModel != null) cliUsage("--summary-model is only valid with local_summary.")
            ProviderCompactionStrategy.RemoteV2
        }
        "local_summary", "local-summary", "localsummary" ->
            ProviderCompactionStrategy.LocalSummary(summaryModel = summaryModel)
        "disabled" -> {
            if (summaryModel != null) cliUsage("--summary-model is only valid with local_summary.")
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
                effectivePercent = value.removeSuffix("%").trim().toLongOrNull()?.takeIf { it in 1L..100L }
                    ?: cliUsage("Invalid pct '$value' in --model-override '$raw': expected integer 1..100.")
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
        listOf(decodeStrictJson(ProviderModelOverrideRule.serializer(), trimmed, "Invalid --model-override-json object."))
    } else {
        decodeStrictJson(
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

private fun CliHandlers.registerSettingsCommands(backend: CliCoreBackend) {

    command(CliCommandId.SettingsGet) { args ->
        args.operands(0)
        cliJson(BackendSettings.serializer(), backend.getSettings())
    }

    command(CliCommandId.SettingsSet) { args ->
        args.operands(0)
        val raw = args.textInput("--json", required = true)!!
        val update = decodeStrictJson(BackendSettings.serializer(), raw, "Invalid BackendSettings JSON.")
        val current = backend.getSettings()
        if (!backend.compareAndSetSettings(current, update)) {
            return@command CliResult.Text("Settings conflict: settings changed during this command; retry 'kodex settings set'.\n", exitCode = 1)
        }
        CliResult.Text("")
    }
}

// --- Hooks ---

private fun CliHandlers.registerHookCommands(backend: CliCoreBackend) {

    command(CliCommandId.HookList) { args ->
        args.operands(0)
        val scope = args.option("--scope") ?: "all"
        if (scope !in setOf("all", "backend", "frontend")) cliUsage("Choose all, backend, or frontend for --scope.")
        val envsById = backend.getEnvironments().associateBy { it.environmentId.value }
        val rows = buildList {
            if (scope == "all" || scope == "backend") {
                backend.getSettings().hooks.forEach { add(it.toCliRow("backend", envsById)) }
            }
            if (scope == "all" || scope == "frontend") {
                backend.getFrontendSettings().hooks.forEach { add(it.toCliRow("frontend", envsById)) }
            }
        }
        cliJson(ListSerializer(CliHookRow.serializer()), rows)
    }

    command(CliCommandId.HookAdd) { args ->
        args.operands(0)
        val trimmedName = args.option("--name")?.trim()?.takeIf { it.isNotEmpty() } ?: cliUsage("Hook name must not be blank.")
        val envName = args.option("--env")?.takeIf { it.isNotBlank() } ?: cliUsage("Missing required --env.")
        val command = args.option("--command")?.takeIf { it.isNotBlank() } ?: cliUsage("Hook command must not be blank.")
        val scope = args.option("--scope") ?: "backend"
        if (scope != "backend" && scope != "frontend") cliUsage("Choose backend or frontend for --scope.")
        val parsedTypes = args.values("--type").map(::parseHookType)
        val supported = if (scope == "backend") NotificationHookType.entries.toSet() else setOf(NotificationHookType.StopUnhandledError)
        val selected = if (parsedTypes.isEmpty()) supported else parsedTypes.toSet()
        if (!selected.all { it in supported }) {
            return@command CliResult.Text("Frontend hooks only support 'stop_unhandled_error'.\n", exitCode = 1)
        }
        val target = try {
            resolveMutableEnvironmentByName(backend.getEnvironments(), envName)
        } catch (rejected: CliOperationRejected) {
            return@command CliResult.Text("${rejected.diagnostic}\n", exitCode = 1)
        }
        val hook = NotificationHook(
            name = trimmedName,
            types = selected,
            command = command,
            environmentId = target.environmentId.value,
        )
        val applied = if (scope == "backend") {
            val current = backend.getSettings()
            if (current.hooks.any { it.name == trimmedName }) {
                return@command CliResult.Text("A backend hook named '$trimmedName' already exists.\n", exitCode = 1)
            }
            backend.compareAndSetSettings(current, current.copy(hooks = current.hooks + hook))
        } else {
            val current = backend.getFrontendSettings()
            if (current.hooks.any { it.name == trimmedName }) {
                return@command CliResult.Text("A frontend hook named '$trimmedName' already exists.\n", exitCode = 1)
            }
            backend.compareAndSetFrontendSettings(current, current.copy(hooks = current.hooks + hook))
        }
        if (!applied) {
            return@command CliResult.Text("Settings conflict: settings changed during this command; retry 'kodex hook add'.\n", exitCode = 1)
        }
        cliJson(
            CliHookMutationResult.serializer(),
            CliHookMutationResult(scope = scope, name = trimmedName, envName = target.displayName),
        )
    }

    command(CliCommandId.HookRemove) { args ->
        args.operands(0)
        val trimmedName = args.option("--name")?.trim()?.takeIf { it.isNotEmpty() } ?: cliUsage("Hook name must not be blank.")
        val scope = args.option("--scope") ?: "backend"
        if (scope != "backend" && scope != "frontend") cliUsage("Choose backend or frontend for --scope.")
        val applied = if (scope == "backend") {
            val current = backend.getSettings()
            val updated = current.hooks.filterNot { it.name == trimmedName }
            if (updated.size == current.hooks.size) {
                return@command CliResult.Text("No backend hook named '$trimmedName' was found.\n", exitCode = 1)
            }
            backend.compareAndSetSettings(current, current.copy(hooks = updated))
        } else {
            val current = backend.getFrontendSettings()
            val updated = current.hooks.filterNot { it.name == trimmedName }
            if (updated.size == current.hooks.size) {
                return@command CliResult.Text("No frontend hook named '$trimmedName' was found.\n", exitCode = 1)
            }
            backend.compareAndSetFrontendSettings(current, current.copy(hooks = updated))
        }
        if (!applied) {
            return@command CliResult.Text("Settings conflict: settings changed during this command; retry 'kodex hook remove'.\n", exitCode = 1)
        }
        cliJson(
            CliHookMutationResult.serializer(),
            CliHookMutationResult(scope = scope, name = trimmedName, removed = true),
        )
    }
}

private fun parseHookType(raw: String): NotificationHookType = when (raw) {
    "stop_assistant_message" -> NotificationHookType.StopAssistantMessage
    "ask_user_created" -> NotificationHookType.AskUserCreated
    "stop_unhandled_error" -> NotificationHookType.StopUnhandledError
    else -> cliUsage("Choose stop_assistant_message, ask_user_created, or stop_unhandled_error.")
}

private fun NotificationHook.toCliRow(scope: String, environmentsById: Map<String, EnvironmentDescriptor>): CliHookRow {
    val env = environmentsById[environmentId]
    return CliHookRow(
        scope = scope,
        name = name,
        envName = env?.displayName,
        envStatus = env?.status?.wireName() ?: "unknown",
        types = types.sortedBy { it.ordinal },
        command = command,
    )
}

// --- Dynamic MCP discovery and tool invocation ---

internal fun McpManagedServerState.toolListSummary(): String = description.ifBlank {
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
    "MCP server ($status$target)."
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
    if (state == null) {
        val available = allServers.map { it.serverName }.filter { it !in CliContract.reservedTopLevelNames }.sorted()
        return if (available.isNotEmpty()) {
            "MCP server '$serverName' is not configured. Configured MCP servers: ${available.joinToString(", ")}. " +
                "Run 'kodex mcp list' or 'kodex --help' for available commands."
        } else {
            "MCP server '$serverName' is not configured (no MCP servers are configured). " +
                "Run 'kodex --help' for built-in commands."
        }
    }
    if (!state.enabled) {
        return "MCP server '$serverName' is disabled. Run 'kodex mcp enable $serverName' to enable it."
    }
    return when (val connection = state.connection) {
        McpClientState.AuthenticationBlocked ->
            "MCP server '$serverName' requires authentication (${state.authentication.describeForCli()}). " +
                "Run 'kodex mcp status $serverName' to inspect it."
        null, McpClientState.Connecting, McpClientState.Initializing -> {
            val status = if (connection == McpClientState.Initializing) {
                "still initializing on ${state.stdioTargetForCli()}"
            } else {
                "still connecting"
            }
            "MCP server '$serverName' is $status and did not become ready within $mcpConnectTimeout. " +
                "Run 'kodex mcp status $serverName' to inspect it."
        }
        is McpClientState.Failed -> when (connection.reason) {
            McpClientFailureReason.EnvironmentOffline ->
                "MCP server '$serverName' is unavailable: ${state.stdioTargetForCli()} is offline. " +
                    "Start its daemon with 'kodex daemon run' or select an online environment in backend settings."
            else ->
                "MCP server '$serverName' failed to connect (${connection.reason}). " +
                    "Run 'kodex mcp status $serverName' or 'kodex mcp reconnect $serverName'."
        }
        McpClientState.Closed ->
            "MCP server '$serverName' is closed and unavailable. " +
                "Run 'kodex mcp status $serverName' or 'kodex mcp reconnect $serverName'."
        McpClientState.Healthy ->
            "MCP server '$serverName' is connected but publishes no tools."
    }
}
