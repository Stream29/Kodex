@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderImageModelPatch
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpSecretDraft
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.mcp.contract.McpStdioDraft
import io.github.stream29.kodex.mcp.contract.McpStreamableHttpDraft
import io.github.stream29.kodex.mcp.contract.ReservedMcpServerNames
import io.github.stream29.kodex.mcp.contract.toConfiguration
import io.github.stream29.kodex.mcp.contract.validatedName
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.parseHumanTokenCount
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateModelOverrideRules
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration

private val AcpCliJson = Json(CliJson) {
    encodeDefaults = true
    namingStrategy = JsonNamingStrategy.SnakeCase
}

internal fun registerCliCoreCommands(registry: CliCommandRegistry, backend: CliCoreBackend) {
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
    configureStreaming: CliCommandRegistry.() -> Unit = {},
): CliEngine {
    val registry = CliCommandRegistry()
    registerCliCoreCommands(registry, backend)
    registry.configureStreaming()
    val dynamic = CliDynamicMcpCommands(backend, registry)
    return CliEngine(registry, dynamic)
}

// --- ACP ---

private fun CliCommandRegistry.registerAcpCommands(backend: CliCoreBackend) {
    group("acp", summary = "Manage ACP client profiles and discover ACP-capable environments.")
    group("acp", "client", summary = "Manage ACP client profiles.")

    command("acp", "envs", summary = "Discover online environments for ACP client profiles.") { args ->
        args.operands(0)
        val envs = backend.listAcpEnvironments()
        CliResult.Text(AcpCliJson.encodeToString(ListSerializer(AcpEnvironmentSummary.serializer()), envs) + "\n")
    }

    command("acp", "client", "list", summary = "List ACP client profiles.") { args ->
        args.operands(0)
        val configs = backend.listAcpClientConfigs()
        CliResult.Text(AcpCliJson.encodeToString(ListSerializer(AcpClientConfig.serializer()), configs) + "\n")
    }

    command(
        "acp", "client", "add",
        summary = "Create or update an ACP client profile.",
        options = listOf(
            CliOption("--id", "ID", "Update an existing profile ID. Omit to create a new profile."),
            CliOption("--name", "NAME", "Client profile name."),
            CliOption("--env", "ENV", "Target environment name or ID."),
            CliOption("--command", "CMD", "ACP client executable."),
            CliOption("--arg", "ARG", "Executable argument (repeatable).", repeatable = true),
            CliOption("--default", "KEY=VALUE", "Default config option (repeatable).", repeatable = true),
            CliOption("--probe", description = "Probe the saved profile and return its discovered config options."),
        ),
    ) { args ->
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
        val profile = if (args.flag("--probe")) backend.probeAcpClientConfigOptions(created.id) else created
        CliResult.Text(AcpCliJson.encodeToString(AcpClientConfig.serializer(), profile) + "\n")
    }

    command(
        "acp", "client", "probe",
        summary = "Discover and cache an ACP client profile's config options.",
        options = listOf(
            CliOption("--id", "ID", "ACP client profile ID."),
            CliOption("--cwd", "DIR", "Working directory on the target environment."),
        ),
    ) { args ->
        args.operands(0)
        val id = args.option("--id")?.also { if (it.isBlank()) cliUsage("ACP client profile ID must not be blank.") }
            ?: cliUsage("Missing required --id.")
        val cwd = args.option("--cwd")?.also {
            if (it.isBlank() || '\u0000' in it) cliUsage("Working directory must not be blank or contain NUL bytes.")
        }
        val probed = backend.probeAcpClientConfigOptions(id, cwd)
        CliResult.Text(AcpCliJson.encodeToString(AcpClientConfig.serializer(), probed) + "\n")
    }

    command(
        "acp", "client", "usage",
        summary = "Read an ACP client's account quota as JSON.",
        usage = "<id> [--cached | --max-age <seconds>]",
        options = listOf(
            CliOption("--cached", description = "Read cached usage without starting a refresh."),
            CliOption("--max-age", "SECONDS", "Refresh only if the cached usage is at least this old."),
        ),
    ) { args ->
        requireOperator()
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
            val diagnostic = failure.cause?.message ?: failure.message ?: "ACP client profile '$id' was not found."
            return@command cliBusinessFailure(failure.code).copy(
                body = "${failure.code.name} (HTTP ${failure.code.status}): $diagnostic\n",
            )
        }
        val ok = state is AcpAccountUsageState.Available || (cached && state == AcpAccountUsageState.Idle)
        cliJson(AcpAccountUsageState.serializer(), state, exitCode = if (ok) 0 else 1)
    }

    command(
        "acp", "client", "delete",
        summary = "Delete an ACP client profile.",
        options = listOf(CliOption("--id", "ID", "ACP client profile ID.")),
    ) { args ->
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

private fun CliCommandRegistry.registerMcpCommands(backend: CliCoreBackend) {
    group("mcp", summary = "Inspect, configure, or reconnect MCP servers.")

    command("mcp", "list", summary = "List all configured MCP servers and their connection/auth states.") { args ->
        args.operands(0)
        val summaries = backend.getMcpServers().map { state ->
            CliMcpServerSummary(state = state, reservedNameConflict = state.serverName in ReservedMcpServerNames)
        }
        cliJson(ListSerializer(CliMcpServerSummary.serializer()), summaries)
    }

    command(
        "mcp", "status",
        summary = "Show sanitized status and published tools for one configured MCP server.",
        usage = "<server>",
    ) { args ->
        args.operands(1)
        val serverName = args.operand(0, "server").trim().also { if (it.isEmpty()) cliUsage("MCP server name must not be blank.") }
        val state = backend.getMcpServers().firstOrNull { it.serverName == serverName }
            ?: rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)
        val tools = backend.listMcpTools().filter { it.serverName == serverName }
        cliJson(
            CliMcpServerDetail.serializer(),
            CliMcpServerDetail(
                state = state,
                reservedNameConflict = state.serverName in ReservedMcpServerNames,
                tools = tools,
            ),
        )
    }

    command(
        "mcp", "add",
        summary = "Add a non-OAuth Streamable HTTP or Stdio MCP server to backend settings.",
        usage = "<server>",
        options = listOf(
            CliOption("--url", "URL", "Streamable HTTP MCP endpoint URL."),
            CliOption("--env", "ENV_NAME", "Target client-agent environment name for a Stdio MCP server."),
            CliOption("--command", "COMMAND", "Single-line shell command launching a Stdio MCP server."),
            CliOption("--description", "TEXT", "Optional user-facing summary."),
            CliOption("--disabled", description = "Add the server disabled instead of connecting immediately."),
            CliOption("--header", "NAME=VALUE", "HTTP header for Streamable HTTP transport (repeatable).", repeatable = true),
        ),
    ) { args ->
        requireOperator()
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

    command(
        "mcp", "remove",
        summary = "Remove a configured MCP server and any embedded credentials from backend settings.",
        usage = "<server>",
    ) { args ->
        requireOperator()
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

    command(
        "mcp", "reconnect",
        summary = "Reconnect an enabled MCP server and refresh its published tool catalog.",
        usage = "<server>",
    ) { args ->
        args.operands(1)
        val name = args.operand(0, "server").trim().also { if (it.isEmpty()) cliUsage("An MCP server name must not be blank.") }
        backend.reconnectMcpServer(name)
        val state = backend.getMcpServers().firstOrNull { it.serverName == name }
            ?: rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)
        cliJson(McpManagedServerState.serializer(), state)
    }

    command(
        "mcp", "enable",
        summary = "Enable a configured MCP server in backend settings.",
        usage = "<server>",
    ) { args ->
        args.operands(1)
        val name = args.operand(0, "server").trim().also { if (it.isEmpty()) cliUsage("An MCP server name must not be blank.") }
        val state = backend.setMcpServerEnabled(name, enabled = true)
        cliJson(McpManagedServerState.serializer(), state)
    }

    command(
        "mcp", "disable",
        summary = "Disable a configured MCP server in backend settings while retaining its credentials.",
        usage = "<server>",
    ) { args ->
        args.operands(1)
        val name = args.operand(0, "server").trim().also { if (it.isEmpty()) cliUsage("An MCP server name must not be blank.") }
        val state = backend.setMcpServerEnabled(name, enabled = false)
        cliJson(McpManagedServerState.serializer(), state)
    }

    command(
        "mcp", "logout",
        summary = "Clear stored OAuth credentials from a configured MCP server and close its connection.",
        usage = "<server>",
    ) { args ->
        requireOperator()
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

// --- Provider (non-OAuth; operator-only; masked summaries only) ---

private fun CliCommandRegistry.registerProviderCommands(backend: CliCoreBackend) {
    group("provider", summary = "Manage configured LLM and tool Providers (ChatGPT OAuth and Codex API relays).")
    group("provider", "models", summary = "Manage per-provider model catalogs.")

    command("provider", "list", summary = "List all configured Providers and current Tool Routing bindings.") { args ->
        requireOperator()
        args.operands(0)
        val settings = backend.getSettings()
        val providers = backend.listProviders()
        cliJson(
            CliProviderListOutput.serializer(),
            CliProviderListOutput(
                toolRouting = settings.toolRouting,
                defaultProviderId = (settings.newSession.providerConfig as? AgentProviderSelection.Responses)?.providerId,
                providers = providers,
            ),
        )
    }

    command(
        "provider", "add-codex-api",
        summary = "Create a new Codex API / relay Provider using an API key and base URL.",
        options = listOf(
            CliOption("--label", "LABEL", "Unique Provider label."),
            CliOption("--base-url", "URL", "Base URL of the Codex API / relay endpoint."),
            CliOption("--api-key", "KEY", "API key secret (or pass --api-key-stdin)."),
            CliOption("--api-key-stdin", description = "Read the API key secret from standard input."),
            CliOption("--capability", "CAP", "Repeatable capability (llm, image). Defaults to llm.", repeatable = true),
            CliOption("--compaction", "MODE", "Compaction strategy: local_summary (default), remote_v2, or disabled."),
            CliOption("--summary-model", "MODEL", "Optional summary model slug for local_summary compaction."),
            CliOption("--image-model", "MODEL", "Optional image generation model slug for this provider."),
            CliOption("--extra-model", "ID", "Repeatable extra catalog model ID (no '*' wildcards).", repeatable = true),
            CliOption("--model-override", "PATTERN:SPEC", "Repeatable model override rule, e.g. 'gpt-6*:ctx=256k,pct=95,auto_compact=200k'.", repeatable = true),
            CliOption("--model-override-json", "JSON", "JSON array of ProviderModelOverrideRule objects."),
            CliOption("--custom-model", "SPEC", "Retired: use --extra-model and --model-override instead.", repeatable = true),
        ),
    ) { args ->
        requireOperator()
        args.operands(0)
        if (args.values("--custom-model").isNotEmpty()) {
            cliUsage(
                "--custom-model has been retired. Use --extra-model <ID> to add catalog model IDs " +
                    "and --model-override '<PATTERN>:ctx=...,pct=...,auto_compact=...' (or --model-override-json <JSON>) to override model limits.",
            )
        }
        val label = args.option("--label")?.trim()?.takeIf { it.isNotEmpty() } ?: cliUsage("Missing or blank --label.")
        val baseUrl = args.option("--base-url")?.trim()?.takeIf { it.isNotEmpty() } ?: cliUsage("Missing or blank --base-url.")
        val inlineKey = args.option("--api-key")
        val stdinKey = args.flag("--api-key-stdin")
        if ((inlineKey == null) == !stdinKey) cliUsage("Provide exactly one of --api-key or --api-key-stdin.")
        val secret = (if (stdinKey) args.stdin ?: cliUsage("--api-key-stdin requires standard input.") else inlineKey!!).trim()
        if (secret.isEmpty()) cliUsage("API key must not be blank.")
        val capabilities = args.values("--capability").map(::parseProviderCapability).toSet().ifEmpty { setOf(ProviderCapability.Llm) }
        val summaryModel = args.option("--summary-model")?.trim()?.also {
            if (it.isEmpty()) cliUsage("Summary model must not be blank.")
        }?.let(::OpenAiModelId)
        val strategy = parseCompactionStrategy(args.option("--compaction"), summaryModel)
            ?: ProviderCompactionStrategy.LocalSummary()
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
        val created = backend.upsertCodexApiProvider(
            UpsertCodexApiProviderRequest(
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
            ),
        )
        cliJson(ProviderSummary.serializer(), created)
    }

    command(
        "provider", "update",
        summary = "Update an existing Provider's label, capabilities, compaction strategy, endpoint, API key, extra models, or model overrides.",
        usage = "<id>",
        options = listOf(
            CliOption("--label", "LABEL", "New unique label."),
            CliOption("--base-url", "URL", "New base URL (Codex API providers only)."),
            CliOption("--api-key", "KEY", "New API key secret (Codex API providers only)."),
            CliOption("--api-key-stdin", description = "Read the replacement API key from standard input."),
            CliOption("--capability", "CAP", "Replace enabled capabilities (repeatable: llm, web_search, image).", repeatable = true),
            CliOption("--compaction", "MODE", "Compaction strategy: local_summary, remote_v2, or disabled."),
            CliOption("--summary-model", "MODEL", "Summary model slug when --compaction local_summary is specified."),
            CliOption("--image-model", "MODEL", "Set image generation model slug."),
            CliOption("--clear-image-model", description = "Clear custom image model override."),
            CliOption("--extra-model", "ID", "Replace extra catalog model IDs (repeatable, no '*' wildcards).", repeatable = true),
            CliOption("--clear-extra-models", description = "Clear all extra catalog model IDs."),
            CliOption("--model-override", "PATTERN:SPEC", "Replace model override rules (repeatable, e.g. 'gpt-6*:ctx=256k,pct=95,auto_compact=200k').", repeatable = true),
            CliOption("--model-override-json", "JSON", "Replace model override rules with a JSON array of ProviderModelOverrideRule objects."),
            CliOption("--clear-model-overrides", description = "Clear all model override rules."),
            CliOption("--expected-generation", "GEN", "Expected provider generation for CAS (defaults to current generation)."),
            CliOption("--custom-model", "SPEC", "Retired: use --extra-model and --model-override instead.", repeatable = true),
            CliOption("--clear-custom-models", description = "Retired: use --clear-extra-models and/or --clear-model-overrides instead."),
        ),
    ) { args ->
        requireOperator()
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
        val stdinKey = args.flag("--api-key-stdin")
        if (inlineKey != null && stdinKey) cliUsage("Cannot combine --api-key with --api-key-stdin.")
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
            stdinKey -> (args.stdin ?: cliUsage("--api-key-stdin requires standard input.")).trim().also {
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
            ),
        )
        cliJson(ProviderSummary.serializer(), updated)
    }

    command(
        "provider", "delete",
        summary = "Delete a stored Provider and reconcile settings references.",
        usage = "<id>",
    ) { args ->
        requireOperator()
        args.operands(1)
        val providerId = args.operand(0, "id").trim().also { if (it.isEmpty()) cliUsage("Provider ID must not be blank.") }
        val deleted = backend.deleteProvider(providerId)
        cliJson(CliProviderDeleteOutput.serializer(), CliProviderDeleteOutput(providerId = providerId, deleted = deleted))
    }

    command(
        "provider", "test",
        summary = "Test connectivity and /models availability for a configured Provider.",
        usage = "<id>",
    ) { args ->
        requireOperator()
        args.operands(1)
        val providerId = args.operand(0, "id").trim().also { if (it.isEmpty()) cliUsage("Provider ID must not be blank.") }
        val result = backend.testProviderConnection(providerId)
        cliJson(TestProviderConnectionResult.serializer(), result, exitCode = if (result.ok) 0 else 1)
    }

    command(
        "provider", "routing",
        summary = "Inspect or update global Tool Routing bindings (Web Search and Image Generation providers).",
        options = listOf(
            CliOption("--web-search", "ID|none", "Set Web Search provider ID, or 'none' to disable."),
            CliOption("--image", "ID|none", "Set Image Generation provider ID, or 'none' to disable."),
        ),
    ) { args ->
        requireOperator()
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

    command(
        "provider", "models", "refresh",
        summary = "Refresh the cached model catalog for a specific Provider.",
        usage = "<id>",
    ) { args ->
        requireOperator()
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

// --- Settings (operator-only) ---

private fun CliCommandRegistry.registerSettingsCommands(backend: CliCoreBackend) {
    group("settings", summary = "Read or replace backend settings.")

    command("settings", "get", summary = "Print the backend settings JSON.") { args ->
        requireOperator()
        args.operands(0)
        cliJson(BackendSettings.serializer(), backend.getSettings())
    }

    command(
        "settings", "set",
        summary = "Replace the full backend settings snapshot if it has not changed since read.",
        options = listOf(
            CliOption("--json", "JSON", "Complete BackendSettings JSON, not a partial update."),
            CliOption("--stdin", description = "Read complete BackendSettings JSON from standard input."),
        ),
    ) { args ->
        requireOperator()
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

// --- Hooks (operator-only) ---

private fun CliCommandRegistry.registerHookCommands(backend: CliCoreBackend) {
    group("hook", summary = "Manage notification hooks bound to client-agent environments.")

    command(
        "hook", "list",
        summary = "List configured notification hooks and their target environments as JSON.",
        options = listOf(CliOption("--scope", "all|backend|frontend", "Which hook section to list (default: all).")),
    ) { args ->
        requireOperator()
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

    command(
        "hook", "add",
        summary = "Add a notification hook bound to a registered client-agent environment by env_name.",
        options = listOf(
            CliOption("--name", "NAME", "Unique hook name within the selected scope."),
            CliOption("--env", "ENV_NAME", "Target client-agent environment name."),
            CliOption("--command", "COMMAND", "Shell command executed on the target client-agent."),
            CliOption("--type", "TYPE", "Notification event type (repeatable).", repeatable = true),
            CliOption("--scope", "backend|frontend", "Settings section to update (default: backend)."),
        ),
    ) { args ->
        requireOperator()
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

    command(
        "hook", "remove",
        summary = "Remove a configured notification hook by name.",
        options = listOf(
            CliOption("--name", "NAME", "Name of the hook to remove."),
            CliOption("--scope", "backend|frontend", "Settings section to update (default: backend)."),
        ),
    ) { args ->
        requireOperator()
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

private val DynamicMcpToolOptions: Map<String, CliOption> = linkedMapOf(
    "--json" to CliOption("--json", "JSON", "Tool arguments JSON object matching the input schema (defaults to {})."),
    "--stdin" to CliOption("--stdin", description = "Read JSON arguments object from standard input."),
)

internal class CliDynamicMcpCommands(
    private val backend: CliCoreBackend,
    private val registry: CliCommandRegistry,
) : CliDynamicCommands {
    override suspend fun discover(context: CliContext): List<Pair<String, String>> {
        val builtIn = registry.root.children.keys
        return backend.getMcpServers().asSequence()
            .filterNot { it.serverName in ReservedMcpServerNames || it.serverName in builtIn }
            .sortedBy { it.serverName }
            .map { it.serverName to it.toolListSummary() }
            .toList()
    }

    override suspend fun execute(context: CliContext): CliResult {
        val args = context.request.args
        val serverName = args.firstOrNull() ?: cliUsage("Unknown command.")
        if (serverName in ReservedMcpServerNames || serverName in registry.root.children) {
            return CliResult.Text("Unknown command '$serverName'. Run 'kodex --help' for built-in commands.\n", exitCode = 2)
        }

        val resolved = resolveHealthyServer(serverName)
        if (resolved !is ResolvedMcpServer.Ready) {
            return CliResult.Text((resolved as ResolvedMcpServer.Unavailable).diagnostic + "\n", exitCode = 1)
        }

        val serverNode = buildServerNode(serverName, resolved.tools)
        val rest = args.drop(1)
        if (rest.isEmpty() || rest.first() == "-h" || rest.first() == "--help") {
            return CliResult.Text(renderHelp(serverNode, listOf(serverName)))
        }

        val toolName = rest.first()
        val tool = resolved.tools.firstOrNull { it.toolName == toolName }
        if (tool == null) {
            return CliResult.Text(
                "Unknown tool '$toolName' on MCP server '$serverName'.\n${renderHelp(serverNode, listOf(serverName))}",
                exitCode = 2,
            )
        }

        val toolNode = buildToolNode(tool)
        val toolPath = listOf(serverName, toolName)
        val parsed = try {
            parseCliArguments(rest.drop(1), DynamicMcpToolOptions, context.request.stdin)
        } catch (usage: CliUsageException) {
            return CliResult.Text("${usage.message}\n${renderHelp(toolNode, toolPath)}", exitCode = 2)
        }
        if (parsed == null) {
            return CliResult.Text(renderHelp(toolNode, toolPath))
        }
        if (parsed.positionals.isNotEmpty()) {
            return CliResult.Text(
                "Unexpected positional argument(s).\n${renderHelp(toolNode, toolPath)}",
                exitCode = 2,
            )
        }
        val arguments = try {
            val raw = parsed.jsonInput(required = false)
            when (raw) {
                null -> JsonObject(emptyMap())
                is JsonObject -> raw
                else -> cliUsage("Tool arguments must be a JSON object.")
            }
        } catch (usage: CliUsageException) {
            return CliResult.Text("${usage.message}\n${renderHelp(toolNode, toolPath)}", exitCode = 2)
        }
        val result = backend.callMcpTool(serverName, toolName, arguments)
        return cliJson(CallToolResult.serializer(), result)
    }

    private sealed interface ResolvedMcpServer {
        data class Ready(val tools: List<McpCatalogTool>) : ResolvedMcpServer
        data class Unavailable(val diagnostic: String) : ResolvedMcpServer
    }

    private suspend fun resolveHealthyServer(serverName: String): ResolvedMcpServer {
        var servers = backend.getMcpServers()
        var state = servers.firstOrNull { it.serverName == serverName }
        if (state.isStarting()) {
            withTimeoutOrNull(backend.mcpConnectTimeout) {
                backend.observeMcpServers().firstOrNull { snapshot ->
                    servers = snapshot
                    state = snapshot.firstOrNull { it.serverName == serverName }
                    !state.isStarting()
                }
            }
        }
        if (state?.let { it.enabled && it.connection == McpClientState.Healthy } == true) {
            val tools = backend.listMcpTools().filter { it.serverName == serverName }
            if (tools.isNotEmpty()) return ResolvedMcpServer.Ready(tools)
        }
        return ResolvedMcpServer.Unavailable(
            formatUnavailableMcpServerDiagnostic(serverName, state, servers, backend.mcpConnectTimeout),
        )
    }

    private fun buildServerNode(serverName: String, tools: List<McpCatalogTool>): CliCommandNode = CliCommandNode().apply {
        summary = tools.first().serverInstructions.ifBlank { "Invoke tools published by MCP server '$serverName'." }
        for (tool in tools) {
            children[tool.toolName] = buildToolNode(tool)
        }
    }

    private fun buildToolNode(tool: McpCatalogTool): CliCommandNode = CliCommandNode().apply {
        summary = tool.description.ifBlank { "Invoke MCP tool '${tool.toolName}' on '${tool.serverName}'." }
        options.putAll(DynamicMcpToolOptions)
        epilog = "Input JSON Schema:\n" + CliJson.encodeToString(ObjectPropertyDefinition.serializer(), tool.inputSchema)
    }
}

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
                McpClientFailureReason.EnvironmentUnsupported -> "environment does not support stdio MCP"
                else -> "connection failed: ${state.reason}"
            }
        }
    }
    val target = stdioEnvironmentId?.let { "; ${stdioTargetForCli()}" }.orEmpty()
    "MCP server ($status$target)."
}

private fun McpManagedServerState?.isStarting(): Boolean =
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

private fun formatUnavailableMcpServerDiagnostic(
    serverName: String,
    state: McpManagedServerState?,
    allServers: List<McpManagedServerState>,
    mcpConnectTimeout: Duration,
): String {
    if (state == null) {
        val available = allServers.map { it.serverName }.filter { it !in ReservedMcpServerNames }.sorted()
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
            McpClientFailureReason.EnvironmentUnsupported ->
                "MCP server '$serverName' is unavailable: ${state.stdioTargetForCli()} does not support stdio MCP. " +
                    "Upgrade its daemon or select an environment that supports stdio MCP in backend settings."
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
