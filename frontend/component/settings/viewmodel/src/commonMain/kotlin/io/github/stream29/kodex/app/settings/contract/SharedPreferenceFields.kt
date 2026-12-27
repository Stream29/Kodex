package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.SettingsModelOptions
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.isDownwardClosedReference
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedRunnerDefault
import io.github.stream29.kodex.rpc.models.SharedSessionTitleDefault
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.evalSharedSettings
import io.github.stream29.kodex.rpc.models.overrideOr

private val emptyPatch = SharedSettingsPatch()
private val system = evalSharedSettings(emptyPatch, emptyPatch)
private val switches = mapOf(true to "Enabled", false to "Disabled")
private val keys = mapOf(NewLineKey.ShiftEnter to "Shift+Enter", NewLineKey.Enter to "Enter")

internal data class SharedPreferenceHostRow(
    val id: String,
    val displayName: String,
    val owner: ResourceOwner,
)

internal data class SharedPreferenceProjectionInput(
    val user: SharedPreferencesLayer,
    val tenant: SharedPreferencesLayer,
    val hosts: List<SharedPreferenceHostRow>,
    val providerCatalogs: List<ProviderCatalogEntry>,
    val acpClients: List<AcpClientConfig>,
)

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
        if (owner == ResourceOwner.Platform || env.status == EnvironmentStatus.Revoked) return@mapNotNull null
        SharedPreferenceHostRow(env.environmentId.value, env.displayName, owner)
    }
    return SharedPreferenceProjectionInput(user, tenant, hosts, providerCatalogs.value, acpClients.value)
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
    fun visible(owner: ResourceOwner?): Boolean = owner != null && (personal || owner !is ResourceOwner.User)
    val hostsById = hosts.filter { personal || it.owner !is ResourceOwner.User }.associateBy { it.id }
    val clients = acpClients.filter { client ->
        val host = hostsById[client.environmentId]?.owner ?: return@filter false
        val owner = client.owner ?: return@filter false
        visible(owner) && owner.isDownwardClosedReference(host)
    }
    val catalogs = providerCatalogs.filter { visible(it.provider.owner) && it.provider.health == ProviderHealth.Active }
    val owners = catalogs.associate { it.provider.id to it.provider.owner }
    val clientOwners = clients.associate { it.id to it.owner }
    fun providers(capability: ProviderCapability) = catalogs
        .filter { entry ->
            capability in entry.provider.capabilities &&
                (capability != ProviderCapability.WebSearch ||
                    entry.catalogStatus.source != ModelCatalogSource.Remote ||
                    entry.webSearchModel != null)
        }
        .associate { it.provider.id to it.provider.label }
    val runner = (patch.defaultRunner as? SettingChoice.Set)?.value
    val responsesRunner = runner as? SharedRunnerDefault.Responses
    val title = (patch.sessionTitle as? SettingChoice.Set)?.value
    val runnerCatalogIndex = responsesRunner?.let { r -> catalogs.indexOfFirst { it.provider.id == r.providerId } } ?: -1
    val titleCatalogIndex = title?.let { t -> catalogs.indexOfFirst { it.provider.id == t.providerId } } ?: -1
    var runnerModelRow: ProviderModelPickerRow? = null
    var titleModelRow: ProviderModelPickerRow? = null
    val runners = linkedMapOf<SharedRunnerDefault, String>()
    val titles = linkedMapOf<SharedSessionTitleDefault, String>()
    for (index in catalogs.indices) {
        val entry = catalogs[index]
        val provider = entry.provider
        val isTopLevel = ProviderCapability.Llm in provider.capabilities && provider.protocol.responsesProtocol != null
        val isRunnerMatch = index == runnerCatalogIndex
        val isTitleMatch = index == titleCatalogIndex
        if (!isTopLevel && !isRunnerMatch && !isTitleMatch) continue
        val choices = SettingsModelOptions(entry)
        if (isTopLevel && choices.rows.isNotEmpty()) {
            val labels = choices.labels()
            for (row in choices.rows) {
                val model = row.row.model.slug
                val label = "${labels[model] ?: model.value} (${provider.label})"
                runners[SharedRunnerDefault.Responses(provider.id, model)] = label
                titles[SharedSessionTitleDefault(provider.id, model)] = label
            }
        }
        if (isRunnerMatch && responsesRunner != null) {
            runnerModelRow = choices.selectableModel(responsesRunner.model)
        }
        if (isTitleMatch && title != null) {
            titleModelRow = choices.selectableModel(title.model)
        }
    }
    for (client in clients) runners[SharedRunnerDefault.Acp(client.id)] = "${client.name} (ACP)"

    val sessions = buildList {
        add(patch.field("newLineKey", "New line key", patch.newLineKey, keys, parent.newLineKey, system.newLineKey) {
            copy(newLineKey = it)
        })
        add(patch.field("defaultEnvironment", "Default environment", patch.defaultEnvironment,
            hostsById.mapValues { it.value.displayName }, parent.defaultEnvironment, system.defaultEnvironment,
            owner = { hostsById[it]?.owner }) {
            copy(defaultEnvironment = it)
        })
        add(patch.field("defaultRunner", "Default model", patch.defaultRunner, runners, parent.defaultRunner, system.defaultRunner,
            owner = { when (it) {
                is SharedRunnerDefault.Responses -> owners[it.providerId]
                is SharedRunnerDefault.Acp -> clientOwners[it.clientConfigId]
            } }) {
            copy(defaultRunner = it)
        })
        when (runner) {
            is SharedRunnerDefault.Responses -> {
                val row = runnerModelRow
                if (row != null) {
                    add(patch.field("defaultRunner.effort", "Reasoning effort", runner.reasoningEffort, row.effortLabels()) {
                        copy(defaultRunner = SettingChoice.Set(runner.copy(reasoningEffort = it)))
                    })
                    add(patch.field("defaultRunner.tier", "Service tier", runner.serviceTier, row.tiers.associateWith { it.name }) {
                        copy(defaultRunner = SettingChoice.Set(runner.copy(serviceTier = it)))
                    })
                }
            }
            is SharedRunnerDefault.Acp -> {
                val client = clients.find { it.id == runner.clientConfigId }
                for (option in client?.cachedConfigOptions.orEmpty().distinctBy { it.id }) {
                    if (option.options.isEmpty()) continue
                    val optionId = option.id
                    val selected = runner.opts[optionId]?.let { SettingChoice.Set(it) } ?: SettingChoice.Default
                    add(patch.field("defaultRunner.acp:$optionId", option.name, selected,
                        option.options.associate { it.value to it.name }, allowUnset = false) { choice ->
                        val opts = if (choice is SettingChoice.Set) runner.opts + (optionId to choice.value)
                            else runner.opts - optionId
                        copy(defaultRunner = SettingChoice.Set(runner.copy(opts = opts)))
                    })
                }
            }
            null -> Unit
        }
        add(patch.field("sessionTitle", "Automatic session title", patch.sessionTitle, titles, parent.sessionTitle, system.sessionTitle,
            owner = { owners[it.providerId] }) {
            copy(sessionTitle = it)
        })
        if (title != null) {
            val row = titleModelRow
            if (row != null) add(patch.field("sessionTitle.effort", "Title reasoning effort", title.reasoningEffort, row.effortLabels()) {
                copy(sessionTitle = SettingChoice.Set(title.copy(reasoningEffort = it)))
            })
        }
    }
    val routing = listOf(
        patch.field("webSearchProvider", "Web search provider", patch.webSearchProvider, providers(ProviderCapability.WebSearch),
            parent.webSearchProvider, system.webSearchProvider, owner = owners::get) { copy(webSearchProvider = it) },
        patch.field("imageProvider", "Image generation provider", patch.imageProvider, providers(ProviderCapability.Image),
            parent.imageProvider, system.imageProvider, owner = owners::get) { copy(imageProvider = it) },
    )
    val context = listOf(
        patch.field("environmentAgentsHome", "Environment agents home (~/.agents/)", patch.environmentAgentsHome, switches,
            parent.environmentAgentsHome, system.environmentAgentsHome) { copy(environmentAgentsHome = it) },
        patch.field("gitRoot", "Git root (<git-root>/)", patch.gitRoot, switches, parent.gitRoot, system.gitRoot) {
            copy(gitRoot = it)
        },
    )
    return SharedPreferencesPage(
        layer, mapOf("Sessions & input" to sessions, "Provider preferences" to routing, "Context" to context),
        tenant?.directories.orEmpty(),
    )
}

internal fun SharedPreferencesPage.selectPatch(fieldKey: String, optionKey: String): SharedSettingsPatch? {
    val field = sections.values.firstNotNullOfOrNull { fields -> fields.find { it.key == fieldKey } } ?: return null
    if (field.selectedKey == optionKey) return null
    val index = field.options.indexOfFirst { it.key == optionKey }
    if (index < 0) return null
    return (field.options as? SharedPreferenceOptions<*>)?.selectAt(index)
}

private fun ProviderModelPickerRow.effortLabels(): Map<ReasoningEffort, String> =
    efforts.associateTo(linkedMapOf<ReasoningEffort, String>()) { it to it.wireName }

// Model identity excludes its nested options. Selecting the current row must not reset those options.
private fun valueKey(value: Any): String = when (value) {
    is SharedRunnerDefault.Responses -> "${value.providerId.length}:${value.providerId}:${value.model.value}"
    is SharedSessionTitleDefault -> "${value.providerId.length}:${value.providerId}:${value.model.value}"
    is SharedRunnerDefault.Acp -> "acp:${value.clientConfigId}"
    is ReasoningEffort -> value.wireName
    else -> value.toString()
}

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
        val origin = when (owner?.invoke(value)) {
            is ResourceOwner.User -> "User"
            is ResourceOwner.Tenant -> "Tenant"
            ResourceOwner.Platform -> "Platform"
            null -> null
        }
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
