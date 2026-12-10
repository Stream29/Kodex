package io.github.stream29.kodex.cli.settings

import com.charleskorn.kaml.PolymorphismStyle
import com.charleskorn.kaml.SingleLineStringStyle
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.CliSidebarSettings
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.utils.shellclient.Shell
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Read only known keys, resolving missing nested fields over the owner's defaults.
 * An explicit YAML null is still decoded and checked, rather than confused with
 * absence. Only nullable domain fields (such as session_title.model) accept null.
 * File codecs retain snake_case names; RPC serializers are not changed.
 */
internal fun decodeBackendSettingsFile(root: YamlMap, defaults: BackendSettings): BackendSettings {
    return BackendSettings(
        toolRouting = root.get<YamlMap>("tool_routing")?.let { routing ->
            val base = defaults.toolRouting
            ToolRoutingSettings(
                webSearchProviderId = routing.value("web_search_provider_id", base.webSearchProviderId),
                imageProviderId = routing.value("image_provider_id", base.imageProviderId),
            )
        } ?: defaults.toolRouting,
        shell = root.value("shell", defaults.shell),
        contextSources = root.get<YamlMap>("context_sources")?.let { sources ->
            val base = defaults.contextSources
            AgentContextSourceSettings(
                agentsHomeEnabled = sources.value("agents_home", base.agentsHomeEnabled),
                kodexHomeEnabled = sources.value("kodex_home", base.kodexHomeEnabled),
                codexHomeEnabled = sources.value("codex_home", base.codexHomeEnabled),
                gitRootEnabled = sources.value("git_root", base.gitRootEnabled),
                workingDirectoryEnabled = sources.value("working_directory", base.workingDirectoryEnabled),
                customSources = sources.value("custom_sources", base.customSources),
            )
        } ?: defaults.contextSources,
        newSession = root.get<YamlMap>("new_session")?.let { session ->
            val base = defaults.newSession
            KodexNewSessionSettings(
                defaultEnvironmentId = session.value("default_environment_id", base.defaultEnvironmentId),
                providerConfig = session.newSessionProvider(base.providerConfig),
                requestUserInputMode = session.value("request_user_input_mode", base.requestUserInputMode),
            )
        } ?: defaults.newSession,
        sessionTitle = root.get<YamlMap>("session_title")?.let { title ->
            val base = defaults.sessionTitle
            SessionTitleSettings(
                enabled = title.value("enabled", base.enabled),
                providerId = title.value("provider_id", base.providerId),
                model = title.value("model", base.model?.value)?.let(::OpenAiModelId),
                reasoningEffort = title.reasoningEffort(base.reasoningEffort),
            )
        } ?: defaults.sessionTitle,
        mcpServers = root.value("mcp_servers", defaults.mcpServers),
        hooks = root.value("hooks", defaults.hooks),
    )
}

internal fun decodeCliFrontendSettingsFile(root: YamlMap, defaults: CliFrontendSettings): CliFrontendSettings {
    return CliFrontendSettings(
        newLineKey = root.value("new_line_key", defaults.newLineKey),
        sidebars = root.get<YamlMap>("sidebars")?.let { sidebars ->
            CliSidebarSettings(
                activeLeft = sidebars.value("active_left", defaults.sidebars.activeLeft),
                activeRight = sidebars.recentHomeRightTool(defaults.sidebars.activeRight),
            )
        } ?: defaults.sidebars,
        hooks = root.value("hooks", defaults.hooks),
    )
}

internal fun encodeBackendSettingsFile(value: BackendSettings): String =
    SplitSettingsYaml.encodeToString(
        BackendFile.serializer(),
        BackendFile(
            toolRouting = ToolRoutingFile(
                webSearchProviderId = value.toolRouting.webSearchProviderId,
                imageProviderId = value.toolRouting.imageProviderId,
            ),
            shell = value.shell,
            contextSources = ContextSourcesFile(
                agentsHome = value.contextSources.agentsHomeEnabled,
                kodexHome = value.contextSources.kodexHomeEnabled,
                codexHome = value.contextSources.codexHomeEnabled,
                gitRoot = value.contextSources.gitRootEnabled,
                workingDirectory = value.contextSources.workingDirectoryEnabled,
                customSources = value.contextSources.customSources,
            ),
            newSession = NewSessionDefaultsFile(
                defaultEnvironmentId = value.newSession.defaultEnvironmentId,
                providerConfig = value.newSession.providerConfig,
                requestUserInputMode = value.newSession.requestUserInputMode,
            ),
            sessionTitle = TitleDefaultsFile(
                enabled = value.sessionTitle.enabled,
                providerId = value.sessionTitle.providerId,
                model = value.sessionTitle.model?.value,
                reasoningEffort = value.sessionTitle.reasoningEffort,
            ),
            mcpServers = value.mcpServers,
            hooks = value.hooks,
        ),
    )

internal fun encodeCliFrontendSettingsFile(value: CliFrontendSettings): String =
    SplitSettingsYaml.encodeToString(
        FrontendFile.serializer(),
        FrontendFile(value.newLineKey, SidebarFile(value.sidebars.activeLeft, value.sidebars.activeRight), value.hooks),
    )

private fun YamlMap.reasoningEffort(default: ReasoningEffort): ReasoningEffort {
    val node = get<YamlNode>("reasoning_effort") ?: return default
    // The recent Home format accepted the provider's `ultra` alias.
    return SplitSettingsYaml.decodeFromYamlNode<ReasoningEffort>(node)
}

private fun YamlMap.newSessionProvider(default: AgentProviderSelection): AgentProviderSelection {
    if (get<YamlNode>("provider_config") != null) return value("provider_config", default)
    // Read pre-Stage-3 Home files without rewriting them. New writes use the discriminated config.
    if (listOf("provider_id", "model", "reasoning_effort", "service_tier").none { get<YamlNode>(it) != null }) return default
    val base = default as? AgentProviderSelection.Responses
        ?: KodexNewSessionSettings().providerConfig as AgentProviderSelection.Responses
    return base.copy(
        providerId = value("provider_id", base.providerId),
        model = OpenAiModelId(value("model", base.model.value)),
        reasoningEffort = reasoningEffort(base.reasoningEffort),
        serviceTier = decodeServiceTier(value("service_tier", base.serviceTier.requestValue)),
    )
}

private fun YamlMap.recentHomeRightTool(default: ToolWindowId?): ToolWindowId? {
    if (get<YamlNode>("active_right") != null) return value("active_right", default)
    val left = get<YamlNode>("left")
    val right = get<YamlNode>("right")
    if (left == null && right == null) return default

    // Both former tools now share the right slot. Prefer the former right
    // choice when both were open, without rewriting the user's settings file.
    val leftTool = left?.let(::decodeRecentSidebar)
    val rightTool = right?.let(::decodeRecentSidebar)
    return rightTool ?: leftTool
}

private fun decodeRecentSidebar(node: YamlNode): ToolWindowId? =
    when (val value = SplitSettingsYaml.decodeFromYamlNode<String>(node)) {
        "none" -> null
        "history_index" -> ToolWindowId.HistoryIndex
        "terminal_sessions" -> ToolWindowId.TerminalSessions
        else -> throw IllegalArgumentException("Unsupported recent Home sidebar '$value'.")
    }

private inline fun <reified T> YamlMap.value(name: String, default: T): T {
    val node = get<YamlNode>(name) ?: return default
    return SplitSettingsYaml.decodeFromYamlNode<T>(node)
}

private fun decodeServiceTier(value: String): ServiceTier = when (value) {
    "default" -> ServiceTier.Default
    "priority", "fast" -> ServiceTier.Fast
    "flex" -> ServiceTier.Flex
    "ultrafast" -> ServiceTier.Ultrafast
    else -> throw IllegalArgumentException("Unsupported service tier '$value'.")
}

@Serializable
private data class BackendFile(
    @SerialName("tool_routing") val toolRouting: ToolRoutingFile = ToolRoutingFile(),
    val shell: Shell,
    @SerialName("context_sources") val contextSources: ContextSourcesFile,
    @SerialName("new_session") val newSession: NewSessionDefaultsFile,
    @SerialName("session_title") val sessionTitle: TitleDefaultsFile,
    @SerialName("mcp_servers") val mcpServers: Map<String, McpServerConfiguration>,
    val hooks: List<NotificationHook> = emptyList(),
)

@Serializable
private data class ToolRoutingFile(
    @SerialName("web_search_provider_id") val webSearchProviderId: String? = null,
    @SerialName("image_provider_id") val imageProviderId: String? = null,
)

@Serializable
private data class ContextSourcesFile(
    @SerialName("agents_home") val agentsHome: Boolean,
    @SerialName("kodex_home") val kodexHome: Boolean,
    @SerialName("codex_home") val codexHome: Boolean,
    @SerialName("git_root") val gitRoot: Boolean,
    @SerialName("working_directory") val workingDirectory: Boolean,
    @SerialName("custom_sources") val customSources: List<AgentContextCustomSource>,
)

@Serializable
private data class NewSessionDefaultsFile(
    @SerialName("default_environment_id") val defaultEnvironmentId: String?,
    @SerialName("provider_config") val providerConfig: AgentProviderSelection,
    @SerialName("request_user_input_mode") val requestUserInputMode: RequestUserInputMode,
)

/** Null model selects the built-in title generator model, even with non-null owner defaults. */
@Serializable
private data class TitleDefaultsFile(
    val enabled: Boolean,
    @SerialName("provider_id") val providerId: String? = null,
    val model: String?,
    @SerialName("reasoning_effort") val reasoningEffort: ReasoningEffort,
)

@Serializable
private data class FrontendFile(
    @SerialName("new_line_key") val newLineKey: NewLineKey,
    val sidebars: SidebarFile,
    val hooks: List<NotificationHook>,
)

@Serializable
private data class SidebarFile(
    @SerialName("active_left") val activeLeft: ToolWindowId?,
    @SerialName("active_right") val activeRight: ToolWindowId?,
)

private val SplitSettingsYaml = Yaml(
    configuration = YamlConfiguration(
        encodeDefaults = true,
        strictMode = false,
        polymorphismStyle = PolymorphismStyle.Property,
        polymorphismPropertyName = "type",
        singleLineStringStyle = SingleLineStringStyle.PlainExceptAmbiguous,
    ),
)
