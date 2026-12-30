package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationProviderOption
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.formatResponsesTriggerLabel
import io.github.stream29.kodex.app.runtimeconfiguration.projectLlmConfigMenuOptions
import io.github.stream29.kodex.app.runtimeconfiguration.toEntry
import io.github.stream29.kodex.app.runtimeconfiguration.toRuntimeProviderOption
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.env.protocol.formatEnvironmentDirectory
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.isDownwardClosedReference
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.rpc.models.LegacyRunnerRef
import io.github.stream29.kodex.rpc.models.LegacyServiceTier
import io.github.stream29.kodex.rpc.models.LegacyTitleRef
import io.github.stream29.kodex.rpc.models.RecordedRunnerSetting
import io.github.stream29.kodex.rpc.models.RecordedTitleSetting
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.evalSharedSettings
import io.github.stream29.kodex.rpc.models.overrideOr
import io.github.stream29.kodex.rpc.models.admit

internal const val DefaultWorkspaceFieldKey: String = "defaultWorkspace"
internal const val DefaultRunnerFieldKey: String = "defaultRunner"
internal const val SessionTitleFieldKey: String = "sessionTitle"

private data object SharedDefaultChoiceKey
private data object SharedUnsetChoiceKey

private val emptyPatch = SharedSettingsPatch()
private val system = evalSharedSettings(emptyPatch, emptyPatch)
private val switches = mapOf(true to "Enabled", false to "Disabled")
private val keys = mapOf(NewLineKey.ShiftEnter to "Shift+Enter", NewLineKey.Enter to "Enter")

public actual fun SharedPreferenceCascadeField.toMenuEntries(
    onSelectDefault: () -> Unit,
    onSelectUnset: () -> Unit,
    onSelectConfig: (LlmConfig) -> Unit,
): List<RuntimeMenuEntry> = buildList {
    add(
        RuntimeMenuEntry.Command(
            key = SharedDefaultChoiceKey,
            label = defaultLabel,
            selected = isDefaultSelected,
            enabled = true,
            onSelect = onSelectDefault,
            supportingText = defaultSource,
        ),
    )
    add(
        RuntimeMenuEntry.Command(
            key = SharedUnsetChoiceKey,
            label = "Unset",
            selected = isUnsetSelected,
            enabled = true,
            onSelect = onSelectUnset,
        ),
    )
    val labeledProviders = if (providerOrigins.isEmpty()) providerOptions else providerOptions.map { option ->
        val origin = providerOrigins[option.providerId]
        if (origin != null) option.copy(label = "${option.label} ($origin)") else option
    }
    val labeledClients = if (!supportsAcp) emptyList() else if (clientOrigins.isEmpty()) acpClients else acpClients.map { client ->
        val origin = clientOrigins[client.id]
        if (origin != null) client.copy(name = "${client.name} ($origin)") else client
    }
    projectLlmConfigMenuOptions(
        active = selectedConfig,
        providerOptions = labeledProviders,
        acpClients = labeledClients,
        allowOfflineAcp = supportsAcp,
    ).forEach { option ->
        add(
            option.toEntry(canApplyAndResume = false) { selection, _ ->
                if (selection is RuntimeMenuSelection.Configure) onSelectConfig(selection.config)
            },
        )
    }
}

internal data class SharedPreferenceHostRow(
    val id: String,
    val displayName: String,
    val owner: ResourceOwner,
    val status: EnvironmentStatus,
) {
    val online: Boolean get() = status == EnvironmentStatus.Online
    val selectable: Boolean get() = owner != ResourceOwner.Platform && status != EnvironmentStatus.Revoked
}

internal data class SharedPreferenceProjectionInput(
    val user: SharedPreferencesLayer,
    val tenant: SharedPreferencesLayer,
    val hosts: List<SharedPreferenceHostRow>,
    val providerCatalogs: List<ProviderCatalogEntry>,
    val acpClients: List<AcpClientConfig>,
)

internal fun List<EnvironmentDescriptor>.visibleForSettings(scope: SettingsScope): List<EnvironmentDescriptor> {
    val personal = scope == SettingsScope.User
    return filter { env ->
        val owner = env.owner ?: return@filter false
        owner != ResourceOwner.Platform &&
            env.status != EnvironmentStatus.Revoked &&
            (personal || owner !is ResourceOwner.User)
    }
}

// A CAS receipt and an SSE snapshot may arrive in either order, independently for each layer.
internal fun SharedPreferencesDependencies.projectionInput(
    state: SharedPreferencesState,
    snapshot: SharedSettingsSnapshot,
): SharedPreferenceProjectionInput {
    fun latest(incoming: SharedPreferencesLayer) = state.pages[incoming.scope]?.layer
        ?.takeIf { it.revision > incoming.revision } ?: incoming
    val user = latest(SharedPreferencesLayer(SettingsScope.User, snapshot.userRevision, snapshot.userPatch,
        snapshot.userCustomContextDirs, snapshot.rejectedTenantContextDirs))
    val tenant = latest(SharedPreferencesLayer(SettingsScope.Tenant, snapshot.tenantRevision, snapshot.tenantPatch,
        snapshot.tenantContextDirs))
    val hosts = environments.value.mapNotNull { env ->
        val owner = env.owner ?: return@mapNotNull null
        if (owner == ResourceOwner.Platform) return@mapNotNull null
        SharedPreferenceHostRow(env.environmentId.value, env.displayName, owner, env.status)
    }
    return SharedPreferenceProjectionInput(user, tenant, hosts, providerCatalogs.value, acpClients.value)
}

private fun isVisibleOwner(owner: ResourceOwner?, personal: Boolean): Boolean =
    owner != null && (personal || owner !is ResourceOwner.User)

private fun ResourceOwner?.originLabel(): String? = when (this) {
    is ResourceOwner.User -> "User"
    is ResourceOwner.Tenant -> "Tenant"
    ResourceOwner.Platform -> "Platform"
    null -> null
}

private fun List<ProviderCatalogEntry>.visibleCatalogs(personal: Boolean): List<ProviderCatalogEntry> =
    filter { isVisibleOwner(it.provider.owner, personal) }

internal fun SharedPreferencesDependencies.visibleLlmCatalogsFor(scope: SettingsScope): List<ProviderCatalogEntry> =
    providerCatalogs.value
        .visibleCatalogs(scope == SettingsScope.User)
        .filter { it.provider.health == ProviderHealth.Active && ProviderCapability.Llm in it.provider.capabilities }
        .distinctBy { it.provider.id }

internal fun SharedPreferencesDependencies.visibleAcpClientFor(
    clientId: String,
    scope: SettingsScope,
): AcpClientConfig? {
    val personal = scope == SettingsScope.User
    val client = acpClients.value.firstOrNull { it.id == clientId } ?: return null
    val env = environments.value.firstOrNull { it.environmentId.value == client.environmentId } ?: return null
    val hostOwner = env.owner ?: return null
    if (hostOwner == ResourceOwner.Platform || env.status == EnvironmentStatus.Revoked) return null
    if (!isVisibleOwner(hostOwner, personal)) return null
    val clientOwner = client.owner ?: return null
    if (!isVisibleOwner(clientOwner, personal) || !clientOwner.isDownwardClosedReference(hostOwner)) return null
    return if (env.status != EnvironmentStatus.Online && client.online) client.copy(online = false) else client
}

internal fun SharedPreferenceProjectionInput.buildPages(): Map<SettingsScope, SharedPreferencesPage> =
    mapOf(user.scope to page(user, tenant), tenant.scope to page(tenant, null))

private fun SharedPreferenceProjectionInput.page(
    layer: SharedPreferencesLayer,
    tenant: SharedPreferencesLayer?,
): SharedPreferencesPage {
    val personal = layer.scope == SettingsScope.User
    val patch = layer.patch
    val parent = tenant?.patch ?: emptyPatch
    // The RPC pool is already caller-visible. Tenant defaults must additionally exclude private resources.
    val visibleHostsById = hosts.filter { personal || it.owner !is ResourceOwner.User }.associateBy { it.id }
    val activeHostsById = visibleHostsById.filterValues { it.selectable }
    val clients = acpClients.mapNotNull { client ->
        val host = activeHostsById[client.environmentId] ?: return@mapNotNull null
        val owner = client.owner ?: return@mapNotNull null
        if (!isVisibleOwner(owner, personal) || !owner.isDownwardClosedReference(host.owner)) return@mapNotNull null
        if (!host.online && client.online) client.copy(online = false) else client
    }
    val visibleCatalogs = providerCatalogs.visibleCatalogs(personal)
    val visibleCatalogById = buildMap<String, ProviderCatalogEntry> {
        for (entry in visibleCatalogs) {
            val id = entry.provider.id
            val existing = get(id)
            if (existing == null ||
                (ProviderCapability.Llm !in existing.provider.capabilities &&
                    ProviderCapability.Llm in entry.provider.capabilities)
            ) {
                put(id, entry)
            }
        }
    }
    val catalogs = visibleCatalogs.filter { it.provider.health == ProviderHealth.Active }
    val llmCatalogs = catalogs
        .filter { ProviderCapability.Llm in it.provider.capabilities }
        .distinctBy { it.provider.id }
    val clientById = clients.associateBy { it.id }
    val owners = catalogs.associate { it.provider.id to it.provider.owner }
    val providerOrigins = buildMap {
        for ((id, entry) in visibleCatalogById) {
            entry.provider.owner.originLabel()?.let { put(id, it) }
        }
    }
    val clientOrigins = buildMap {
        for (client in clients) {
            client.owner.originLabel()?.let { put(client.id, it) }
        }
    }
    val runnerProviderOptions = llmCatalogs.map { it.toRuntimeProviderOption(forTitle = false) }
    val titleProviderOptions = llmCatalogs.map { it.toRuntimeProviderOption(forTitle = true) }

    fun providers(capability: ProviderCapability) = catalogs
        .filter { entry ->
            capability in entry.provider.capabilities &&
                (capability != ProviderCapability.WebSearch ||
                    entry.catalogStatus.source != ModelCatalogSource.Remote ||
                    entry.webSearchModel != null)
        }
        .associate { it.provider.id to it.provider.label }

    val sessions = listOf(
        SharedPreferenceEntry.Choice(
            patch.field("newLineKey", "New line key", patch.newLineKey, keys, parent.newLineKey, system.newLineKey) {
                copy(newLineKey = it)
            },
        ),
        SharedPreferenceEntry.Workspace(
            buildWorkspaceField(
                selected = patch.defaultWorkspace,
                parent = parent.defaultWorkspace,
                visibleHostsById = visibleHostsById,
            ),
        ),
        SharedPreferenceEntry.Cascade(
            buildRunnerCascadeField(
                selected = patch.defaultRunner,
                parent = parent.defaultRunner,
                visibleCatalogs = visibleCatalogs,
                visibleCatalogById = visibleCatalogById,
                providerOptions = runnerProviderOptions,
                providerOrigins = providerOrigins,
                clients = clients,
                clientById = clientById,
                clientOrigins = clientOrigins,
            ),
        ),
        SharedPreferenceEntry.Cascade(
            buildTitleCascadeField(
                selected = patch.sessionTitle,
                parent = parent.sessionTitle,
                visibleCatalogs = visibleCatalogs,
                visibleCatalogById = visibleCatalogById,
                providerOptions = titleProviderOptions,
                providerOrigins = providerOrigins,
            ),
        ),
    )
    val routing = listOf(
        SharedPreferenceEntry.Choice(
            patch.field("webSearchProvider", "Web search provider", patch.webSearchProvider, providers(ProviderCapability.WebSearch),
                parent.webSearchProvider, system.webSearchProvider, owner = owners::get) { copy(webSearchProvider = it) },
        ),
        SharedPreferenceEntry.Choice(
            patch.field("imageProvider", "Image generation provider", patch.imageProvider, providers(ProviderCapability.Image),
                parent.imageProvider, system.imageProvider, owner = owners::get) { copy(imageProvider = it) },
        ),
    )
    val context = listOf(
        SharedPreferenceEntry.Choice(
            patch.field("environmentAgentsHome", "Environment agents home (~/.agents/)", patch.environmentAgentsHome, switches,
                parent.environmentAgentsHome, system.environmentAgentsHome) { copy(environmentAgentsHome = it) },
        ),
        SharedPreferenceEntry.Choice(
            patch.field("gitRoot", "Git root (<git-root>/)", patch.gitRoot, switches, parent.gitRoot, system.gitRoot) {
                copy(gitRoot = it)
            },
        ),
    )
    val inheritedDirs = tenant?.directories.orEmpty()
    val rejectedSet = if (personal) layer.rejected.toSet() else emptySet()
    val directoryItems = layer.directories.map { formatDirectoryItem(it, visibleHostsById, rejected = false) }
    val inheritedDirectoryItems = inheritedDirs.map { formatDirectoryItem(it, visibleHostsById, rejected = it in rejectedSet) }
    val conflict = detectWorkspaceRunnerConflict(
        layer = layer,
        tenant = tenant,
        personal = personal,
        visibleHostsById = visibleHostsById,
        acpClients = acpClients,
    )
    return SharedPreferencesPage(
        layer = layer,
        sections = mapOf("Sessions & input" to sessions, "Provider preferences" to routing, "Context" to context),
        inheritedDirectories = inheritedDirs,
        directoryItems = directoryItems,
        inheritedDirectoryItems = inheritedDirectoryItems,
        workspaceRunnerConflict = conflict,
    )
}

internal fun SharedPreferencesPage.choiceField(fieldKey: String): SharedPreferenceField? =
    sections.values.firstNotNullOfOrNull { entries ->
        entries.firstNotNullOfOrNull { entry ->
            (entry as? SharedPreferenceEntry.Choice)?.field?.takeIf { it.key == fieldKey }
        }
    }

internal fun SharedPreferencesPage.cascadeField(fieldKey: String): SharedPreferenceCascadeField? =
    sections.values.firstNotNullOfOrNull { entries ->
        entries.firstNotNullOfOrNull { entry ->
            (entry as? SharedPreferenceEntry.Cascade)?.field?.takeIf { it.key == fieldKey }
        }
    }

internal fun SharedPreferencesPage.selectPatch(fieldKey: String, optionKey: String): SharedSettingsPatch? {
    val field = choiceField(fieldKey) ?: return null
    if (field.selectedKey == optionKey) return null
    val index = field.options.indexOfFirst { it.key == optionKey }
    if (index < 0) return null
    return (field.options as? SharedPreferenceOptions<*>)?.selectAt(index)
}

private fun formatDirectoryItem(
    cwd: AgentCwd,
    visibleHostsById: Map<String, SharedPreferenceHostRow>,
    rejected: Boolean = false,
): SharedDirectoryItem {
    val host = visibleHostsById[cwd.environmentId]
    val envName = host?.displayName?.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel
    val label = formatEnvironmentDirectory(envName, cwd.path)
    val (statusLabel, unavailable) = when (host?.status) {
        EnvironmentStatus.Online -> null to false
        EnvironmentStatus.Offline -> "Offline" to true
        EnvironmentStatus.Revoked -> "Revoked" to true
        null -> "Unavailable" to true
    }
    return SharedDirectoryItem(
        value = cwd,
        displayLabel = label,
        rejected = rejected,
        statusLabel = statusLabel,
        unavailable = unavailable,
    )
}

private fun formatEnvironmentLabel(host: SharedPreferenceHostRow?): String {
    if (host == null) return UnknownEnvironmentLabel
    val name = host.displayName.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel
    return when (host.status) {
        EnvironmentStatus.Online -> name
        EnvironmentStatus.Offline -> "$name (offline)"
        EnvironmentStatus.Revoked -> "$name (revoked)"
    }
}

private fun buildWorkspaceField(
    selected: SettingChoice<AgentCwd>,
    parent: SettingChoice<AgentCwd>,
    visibleHostsById: Map<String, SharedPreferenceHostRow>,
): SharedPreferenceWorkspaceField {
    val fallback = parent overrideOr system.defaultWorkspace
    val origin = if (parent == SettingChoice.Default) "System" else "Tenant"
    val fallbackItem = (fallback as? SettingChoice.Set)?.let { formatDirectoryItem(it.value, visibleHostsById) }
    val defaultLabel = when (fallback) {
        SettingChoice.Default -> "Default ($origin: Unset)"
        SettingChoice.Unset -> "Default ($origin: Unset)"
        is SettingChoice.Set -> "Default ($origin: ${checkNotNull(fallbackItem).displayLabel})"
    }
    val selectedItem = (selected as? SettingChoice.Set)?.let { formatDirectoryItem(it.value, visibleHostsById) }
    val selectedSource = (selected as? SettingChoice.Set)?.let { visibleHostsById[it.value.environmentId]?.owner.originLabel() }
    val triggerLabel = when (selected) {
        SettingChoice.Default -> defaultLabel
        SettingChoice.Unset -> "Unset"
        is SettingChoice.Set -> checkNotNull(selectedItem).displayLabel
    }
    val source = when (selected) {
        SettingChoice.Default -> origin
        SettingChoice.Unset -> null
        is SettingChoice.Set -> selectedSource
    }
    val statusLabel = when (selected) {
        SettingChoice.Default -> fallbackItem?.statusLabel
        SettingChoice.Unset -> null
        is SettingChoice.Set -> checkNotNull(selectedItem).statusLabel
    }
    val warning = when (selected) {
        SettingChoice.Default -> fallbackItem?.unavailable == true
        SettingChoice.Unset -> false
        is SettingChoice.Set -> checkNotNull(selectedItem).unavailable
    }
    return SharedPreferenceWorkspaceField(
        key = DefaultWorkspaceFieldKey,
        label = "Default workspace",
        triggerLabel = triggerLabel,
        source = source,
        statusLabel = statusLabel,
        warning = warning,
        defaultLabel = defaultLabel,
        defaultSource = origin,
        isDefaultSelected = selected == SettingChoice.Default,
        isUnsetSelected = selected == SettingChoice.Unset,
        selectedWorkspaceLabel = selectedItem?.let { item ->
            if (item.statusLabel != null) "${item.displayLabel} (${item.statusLabel})" else item.displayLabel
        },
    )
}

private fun detectWorkspaceRunnerConflict(
    layer: SharedPreferencesLayer,
    tenant: SharedPreferencesLayer?,
    personal: Boolean,
    visibleHostsById: Map<String, SharedPreferenceHostRow>,
    acpClients: List<AcpClientConfig>,
): SharedWorkspaceRunnerConflict? {
    val userPatch = if (personal) layer.patch else emptyPatch
    val tenantPatch = if (personal) (tenant?.patch ?: emptyPatch) else layer.patch
    val effective = evalSharedSettings(userPatch, tenantPatch)
    val workspaceCwd = (effective.defaultWorkspace as? SettingChoice.Set)?.value ?: return null
    val runnerConfig = ((effective.defaultRunner as? SettingChoice.Set)?.value as? Recorded.Current)?.value as? LlmConfig.Acp
        ?: return null
    val client = acpClients.firstOrNull { candidate ->
        if (candidate.id != runnerConfig.clientConfigId) return@firstOrNull false
        val host = visibleHostsById[candidate.environmentId] ?: return@firstOrNull false
        val owner = candidate.owner ?: return@firstOrNull false
        isVisibleOwner(owner, personal) && owner.isDownwardClosedReference(host.owner)
    } ?: return null
    if (client.environmentId == workspaceCwd.environmentId) return null
    val workspaceHost = visibleHostsById[workspaceCwd.environmentId]
    val runnerHost = visibleHostsById[client.environmentId]
    val workspaceSource = if (personal && userPatch.defaultWorkspace != SettingChoice.Default) "User" else "Tenant"
    val runnerSource = if (personal && userPatch.defaultRunner != SettingChoice.Default) "User" else "Tenant"
    val workspaceLabel = formatEnvironmentDirectory(
        workspaceHost?.displayName?.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel,
        workspaceCwd.path,
    )
    return SharedWorkspaceRunnerConflict(
        workspaceLabel = workspaceLabel,
        workspaceSource = workspaceSource,
        runnerLabel = formatAcpSummary(runnerConfig, client, unavailable = runnerHost?.selectable != true),
        runnerEnvironmentLabel = formatEnvironmentLabel(runnerHost),
        runnerSource = runnerSource,
    )
}

private data class ResolvedCascadeSummary(
    val label: String,
    val source: String?,
    val warning: Boolean,
    val isLegacy: Boolean,
    val selectedConfig: LlmConfig?,
)

private fun buildRunnerCascadeField(
    selected: SettingChoice<RecordedRunnerSetting>,
    parent: SettingChoice<RecordedRunnerSetting>,
    visibleCatalogs: List<ProviderCatalogEntry>,
    visibleCatalogById: Map<String, ProviderCatalogEntry>,
    providerOptions: List<RuntimeConfigurationProviderOption>,
    providerOrigins: Map<String, String>,
    clients: List<AcpClientConfig>,
    clientById: Map<String, AcpClientConfig>,
    clientOrigins: Map<String, String>,
): SharedPreferenceCascadeField {
    val fallback = parent overrideOr system.defaultRunner
    val origin = if (parent == SettingChoice.Default) "System" else "Tenant"
    val fallbackSummary = when (fallback) {
        is SettingChoice.Set -> summarizeRunner(
            fallback.value, visibleCatalogs, visibleCatalogById, providerOptions, providerOrigins, clientById, clientOrigins,
        )
        SettingChoice.Default, SettingChoice.Unset -> null
    }
    val defaultLabel = when (fallback) {
        SettingChoice.Default -> "Provider default"
        SettingChoice.Unset -> "Default ($origin: Unset)"
        is SettingChoice.Set -> "Default ($origin: ${checkNotNull(fallbackSummary).label})"
    }
    val activeSummary = when (selected) {
        SettingChoice.Default -> ResolvedCascadeSummary(
            label = defaultLabel,
            source = origin,
            warning = fallbackSummary?.warning == true,
            isLegacy = false,
            selectedConfig = null,
        )
        SettingChoice.Unset -> ResolvedCascadeSummary(
            label = "Unset",
            source = null,
            warning = false,
            isLegacy = false,
            selectedConfig = null,
        )
        is SettingChoice.Set -> summarizeRunner(
            selected.value, visibleCatalogs, visibleCatalogById, providerOptions, providerOrigins, clientById, clientOrigins,
        )
    }
    return SharedPreferenceCascadeField(
        key = DefaultRunnerFieldKey,
        label = "Default model",
        triggerLabel = activeSummary.label,
        source = activeSummary.source,
        warning = activeSummary.warning,
        isLegacy = activeSummary.isLegacy,
        defaultLabel = defaultLabel,
        defaultSource = origin,
        isDefaultSelected = selected == SettingChoice.Default,
        isUnsetSelected = selected == SettingChoice.Unset,
        selectedConfig = activeSummary.selectedConfig,
        providerOptions = providerOptions,
        acpClients = clients,
        providerOrigins = providerOrigins,
        clientOrigins = clientOrigins,
        supportsAcp = true,
    )
}

private fun buildTitleCascadeField(
    selected: SettingChoice<RecordedTitleSetting>,
    parent: SettingChoice<RecordedTitleSetting>,
    visibleCatalogs: List<ProviderCatalogEntry>,
    visibleCatalogById: Map<String, ProviderCatalogEntry>,
    providerOptions: List<RuntimeConfigurationProviderOption>,
    providerOrigins: Map<String, String>,
): SharedPreferenceCascadeField {
    val fallback = parent overrideOr system.sessionTitle
    val origin = if (parent == SettingChoice.Default) "System" else "Tenant"
    val fallbackSummary = when (fallback) {
        is SettingChoice.Set -> summarizeTitle(
            fallback.value, visibleCatalogs, visibleCatalogById, providerOptions, providerOrigins,
        )
        SettingChoice.Default, SettingChoice.Unset -> null
    }
    val defaultLabel = when (fallback) {
        SettingChoice.Default -> "Provider default"
        SettingChoice.Unset -> "Default ($origin: Unset)"
        is SettingChoice.Set -> "Default ($origin: ${checkNotNull(fallbackSummary).label})"
    }
    val activeSummary = when (selected) {
        SettingChoice.Default -> ResolvedCascadeSummary(
            label = defaultLabel,
            source = origin,
            warning = fallbackSummary?.warning == true,
            isLegacy = false,
            selectedConfig = null,
        )
        SettingChoice.Unset -> ResolvedCascadeSummary(
            label = "Unset",
            source = null,
            warning = false,
            isLegacy = false,
            selectedConfig = null,
        )
        is SettingChoice.Set -> summarizeTitle(
            selected.value, visibleCatalogs, visibleCatalogById, providerOptions, providerOrigins,
        )
    }
    return SharedPreferenceCascadeField(
        key = SessionTitleFieldKey,
        label = "Automatic session title",
        triggerLabel = activeSummary.label,
        source = activeSummary.source,
        warning = activeSummary.warning,
        isLegacy = activeSummary.isLegacy,
        defaultLabel = defaultLabel,
        defaultSource = origin,
        isDefaultSelected = selected == SettingChoice.Default,
        isUnsetSelected = selected == SettingChoice.Unset,
        selectedConfig = activeSummary.selectedConfig,
        providerOptions = providerOptions,
        acpClients = emptyList(),
        providerOrigins = providerOrigins,
        clientOrigins = emptyMap(),
        supportsAcp = false,
    )
}

private data class AdmissionDecoration(
    val prefix: String = "",
    val warning: Boolean = false,
)

private fun LlmAdmission<*>.toDecoration(): AdmissionDecoration = when (this) {
    is LlmAdmission.Ready -> AdmissionDecoration()
    LlmAdmission.Pending -> AdmissionDecoration(prefix = "目录加载中 / ", warning = false)
    LlmAdmission.Unknown -> AdmissionDecoration(prefix = "目录状态未知 / ", warning = true)
    is LlmAdmission.Blocked -> AdmissionDecoration(prefix = "${reason.shortLabel()} / ", warning = true)
}

private fun LlmBlockReason.shortLabel(): String = when (this) {
    LlmBlockReason.ProviderUnavailable -> "不可用"
    LlmBlockReason.LlmDisabled -> "已禁用"
    LlmBlockReason.CatalogDisconnected -> "目录未连接"
    LlmBlockReason.ProtocolMismatch -> "协议不符"
    LlmBlockReason.LegacyFieldUnset -> "旧设置未指定"
    LlmBlockReason.ModelMissing -> "模型缺失"
    LlmBlockReason.RowIneligible -> "模型不可用"
    LlmBlockReason.ParameterUnsupported -> "参数不支持"
}

private fun summarizeRunner(
    recorded: RecordedRunnerSetting,
    visibleCatalogs: List<ProviderCatalogEntry>,
    visibleCatalogById: Map<String, ProviderCatalogEntry>,
    providerOptions: List<RuntimeConfigurationProviderOption>,
    providerOrigins: Map<String, String>,
    clientById: Map<String, AcpClientConfig>,
    clientOrigins: Map<String, String>,
): ResolvedCascadeSummary = when (recorded) {
    is Recorded.Current -> when (val config = recorded.value) {
        is LlmConfig.Acp -> {
            val client = clientById[config.clientConfigId]
            val unavailable = client == null
            ResolvedCascadeSummary(
                label = formatAcpSummary(config, client, unavailable),
                source = clientOrigins[config.clientConfigId],
                warning = unavailable,
                isLegacy = false,
                selectedConfig = config,
            )
        }
        is LlmConfig.Structured -> {
            val decoration = visibleCatalogs.admit(config).toDecoration()
            ResolvedCascadeSummary(
                label = formatStructuredSummary(config, visibleCatalogById, providerOptions, decoration),
                source = providerOrigins[config.providerId],
                warning = decoration.warning,
                isLegacy = false,
                selectedConfig = config,
            )
        }
    }
    is Recorded.Legacy -> {
        val legacy = recorded.value
        val admission = legacy.admit(visibleCatalogs)
        val decoration = admission.toDecoration()
        val resolved = (admission as? LlmAdmission.Ready)?.config
        if (resolved != null) {
            ResolvedCascadeSummary(
                label = "${formatStructuredSummary(resolved, visibleCatalogById, providerOptions, decoration)} (legacy)",
                source = providerOrigins[legacy.providerId],
                warning = false,
                isLegacy = true,
                selectedConfig = resolved,
            )
        } else {
            ResolvedCascadeSummary(
                label = formatUnresolvedLegacyRunner(legacy, visibleCatalogById, providerOptions, decoration),
                source = providerOrigins[legacy.providerId],
                warning = decoration.warning,
                isLegacy = true,
                selectedConfig = null,
            )
        }
    }
}

private fun summarizeTitle(
    recorded: RecordedTitleSetting,
    visibleCatalogs: List<ProviderCatalogEntry>,
    visibleCatalogById: Map<String, ProviderCatalogEntry>,
    providerOptions: List<RuntimeConfigurationProviderOption>,
    providerOrigins: Map<String, String>,
): ResolvedCascadeSummary = when (recorded) {
    is Recorded.Current -> {
        val config = recorded.value
        val decoration = visibleCatalogs.admit(config).toDecoration()
        ResolvedCascadeSummary(
            label = formatStructuredSummary(config, visibleCatalogById, providerOptions, decoration),
            source = providerOrigins[config.providerId],
            warning = decoration.warning,
            isLegacy = false,
            selectedConfig = config,
        )
    }
    is Recorded.Legacy -> {
        val legacy = recorded.value
        val admission = legacy.admit(visibleCatalogs)
        val decoration = admission.toDecoration()
        val resolved = (admission as? LlmAdmission.Ready)?.config
        if (resolved != null) {
            ResolvedCascadeSummary(
                label = "${formatStructuredSummary(resolved, visibleCatalogById, providerOptions, decoration)} (legacy)",
                source = providerOrigins[legacy.providerId],
                warning = false,
                isLegacy = true,
                selectedConfig = resolved,
            )
        } else {
            ResolvedCascadeSummary(
                label = formatUnresolvedLegacyTitle(legacy, visibleCatalogById, providerOptions, decoration),
                source = providerOrigins[legacy.providerId],
                warning = decoration.warning,
                isLegacy = true,
                selectedConfig = null,
            )
        }
    }
}

private fun formatAcpSummary(
    config: LlmConfig.Acp,
    client: AcpClientConfig?,
    unavailable: Boolean,
): String {
    val name = when {
        unavailable || client == null -> "ACP ${config.clientConfigId} (unavailable)"
        client.online -> client.name
        else -> "${client.name} (offline)"
    }
    if (config.overrides.isEmpty()) return name
    val overrides = config.overrides.entries.sortedBy { it.key }.joinToString(", ") { "${it.key}=${it.value}" }
    return "$name / $overrides"
}

private fun formatStructuredSummary(
    config: LlmConfig.Structured,
    visibleCatalogById: Map<String, ProviderCatalogEntry>,
    providerOptions: List<RuntimeConfigurationProviderOption>,
    decoration: AdmissionDecoration,
): String {
    val provider = providerOptions.firstOrNull { it.providerId == config.providerId }
    val modelRow = provider?.models?.firstOrNull { it.model == config.model }
    val providerLabel = visibleCatalogById[config.providerId]?.provider?.label
        ?: provider?.label
        ?: config.providerId
    val modelLabel = modelRow?.label ?: config.model.value
    val effectiveProviderLabel = "${decoration.prefix}$providerLabel"
    return when (config) {
        is LlmConfig.Responses -> formatResponsesTriggerLabel(
            providerLabel = effectiveProviderLabel,
            showProviderPrefix = true,
            modelLabel = modelLabel,
            reasoning = config.effort,
            tier = (config as? LlmConfig.Codex)?.tier,
        )
        is LlmConfig.Gemini -> {
            val effortLabel = config.thinkingLevel?.wireName
                ?: modelRow?.serverDefaultHint?.let { "Server default (${it.wireName})" }
                ?: "Server default"
            "$effectiveProviderLabel / $modelLabel $effortLabel"
        }
    }
}

private fun formatLegacyEffort(choice: SettingChoice<ReasoningEffort>): String = when (choice) {
    SettingChoice.Default -> "default effort"
    SettingChoice.Unset -> "effort unset"
    is SettingChoice.Set -> choice.value.wireName
}

private fun formatLegacyTier(choice: SettingChoice<LegacyServiceTier>): String? = when (choice) {
    SettingChoice.Default -> null
    SettingChoice.Unset -> "tier unset"
    is SettingChoice.Set -> when (choice.value) {
        LegacyServiceTier.Default -> "default (legacy)"
        LegacyServiceTier.Fast -> "fast"
        LegacyServiceTier.Flex -> "flex"
        LegacyServiceTier.Ultrafast -> "ultrafast"
    }
}

private fun formatUnresolvedLegacyRunner(
    legacy: LegacyRunnerRef,
    visibleCatalogById: Map<String, ProviderCatalogEntry>,
    providerOptions: List<RuntimeConfigurationProviderOption>,
    decoration: AdmissionDecoration,
): String {
    val providerLabel = visibleCatalogById[legacy.providerId]?.provider?.label
        ?: providerOptions.firstOrNull { it.providerId == legacy.providerId }?.label
        ?: legacy.providerId
    val suffix = listOfNotNull(formatLegacyEffort(legacy.reasoningEffort), formatLegacyTier(legacy.serviceTier))
        .joinToString(" ")
    return "${decoration.prefix}$providerLabel / ${legacy.model.value} $suffix"
}

private fun formatUnresolvedLegacyTitle(
    legacy: LegacyTitleRef,
    visibleCatalogById: Map<String, ProviderCatalogEntry>,
    providerOptions: List<RuntimeConfigurationProviderOption>,
    decoration: AdmissionDecoration,
): String {
    val providerLabel = visibleCatalogById[legacy.providerId]?.provider?.label
        ?: providerOptions.firstOrNull { it.providerId == legacy.providerId }?.label
        ?: legacy.providerId
    return "${decoration.prefix}$providerLabel / ${legacy.model.value} ${formatLegacyEffort(legacy.reasoningEffort)}"
}

private fun valueKey(value: Any): String = value.toString()

private class SharedPreferenceOptions<T : Any>(
    private val items: List<SharedPreferenceOption>,
    private val values: List<T>,
    private val allowUnset: Boolean,
    private val replace: SharedSettingsPatch.(SettingChoice<T>) -> SharedSettingsPatch,
) : AbstractList<SharedPreferenceOption>() {
    override val size: Int get() = items.size
    override fun get(index: Int): SharedPreferenceOption = items[index]

    fun selectAt(index: Int): SharedSettingsPatch? {
        val base = items.getOrNull(index)?.patch ?: return null
        val prefix = if (allowUnset) 2 else 1
        val choice = when {
            index == 0 -> SettingChoice.Default
            allowUnset && index == 1 -> SettingChoice.Unset
            else -> {
                val value = values.getOrNull(index - prefix) ?: return null
                SettingChoice.Set(value)
            }
        }
        return base.replace(choice)
    }
}

private fun <T : Any> SharedSettingsPatch.field(
    key: String, label: String, selected: SettingChoice<T>, values: Map<T, String>,
    parent: SettingChoice<T> = SettingChoice.Default, systemValue: SettingChoice<T> = SettingChoice.Default,
    allowUnset: Boolean = true, owner: ((T) -> ResourceOwner?)? = null,
    replace: SharedSettingsPatch.(SettingChoice<T>) -> SharedSettingsPatch,
): SharedPreferenceField {
    val fallback = parent overrideOr systemValue
    val fallbackKey = (fallback as? SettingChoice.Set)?.let { "set:${valueKey(it.value)}" }
    val selectedKey = when (selected) {
        SettingChoice.Default -> "default"
        SettingChoice.Unset -> "unset"
        is SettingChoice.Set -> "set:${valueKey(selected.value)}"
    }
    val prefix = if (allowUnset) 2 else 1
    val items = ArrayList<SharedPreferenceOption>(values.size + prefix + 1)
    val optionValues = ArrayList<T>(values.size)
    items.add(SharedPreferenceOption("default", "", this))
    if (allowUnset) items.add(SharedPreferenceOption("unset", "Unset", this))
    var inheritedName: String? = null
    var hasSelected = selectedKey == "default" || (allowUnset && selectedKey == "unset")
    for ((value, name) in values) {
        val optionKey = "set:${valueKey(value)}"
        optionValues.add(value)
        val origin = owner?.invoke(value).originLabel()
        items.add(SharedPreferenceOption(optionKey, name, this, origin))
        if (inheritedName == null && optionKey == fallbackKey) inheritedName = name
        if (!hasSelected && optionKey == selectedKey) hasSelected = true
    }
    val source = if (parent == SettingChoice.Default) "System" else "Tenant"
    val defaultLabel = when (fallback) {
        SettingChoice.Default -> if (allowUnset) "Provider default" else "Client default"
        SettingChoice.Unset -> "Default ($source: Unset)"
        is SettingChoice.Set -> "Default ($source: ${inheritedName ?: "Unavailable"})"
    }
    items[0] = SharedPreferenceOption("default", defaultLabel, this, when (fallback) {
        SettingChoice.Default -> if (allowUnset) "Provider" else "Client"
        else -> source
    })
    if (!hasSelected) items.add(SharedPreferenceOption(selectedKey, "Unavailable", null))
    return SharedPreferenceField(key, label, selectedKey, SharedPreferenceOptions(items, optionValues, allowUnset, replace))
}
