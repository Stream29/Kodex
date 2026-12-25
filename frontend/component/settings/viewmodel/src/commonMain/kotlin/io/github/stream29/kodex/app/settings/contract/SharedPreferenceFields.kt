package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.SettingsModelOptions
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.selectableModel
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.isDownwardClosedReference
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

// A CAS receipt and an SSE snapshot may arrive in either order, independently for each layer.
internal fun SharedPreferencesDependencies.project(
    state: SharedPreferencesState,
    snapshot: SharedSettingsSnapshot,
): SharedPreferencesState {
    if (state.closed) return state
    fun latest(incoming: SharedPreferencesLayer) = state.pages[incoming.scope]?.layer
        ?.takeIf { it.revision > incoming.revision } ?: incoming
    val user = latest(SharedPreferencesLayer(SettingsScope.User, snapshot.userRevision, snapshot.userPatch,
        snapshot.userCustomContextDirs, snapshot.rejectedTenantContextDirs))
    val tenant = latest(SharedPreferencesLayer(SettingsScope.Tenant, snapshot.tenantRevision, snapshot.tenantPatch,
        snapshot.tenantContextDirs))
    return state.copy(pages = mapOf(user.scope to page(user, tenant), tenant.scope to page(tenant, null)))
}

private fun SharedPreferencesDependencies.page(
    layer: SharedPreferencesLayer,
    tenant: SharedPreferencesLayer?,
): SharedPreferencesPage {
    val personal = layer.scope == SettingsScope.User
    val patch = layer.patch
    val parent = tenant?.patch ?: emptyPatch
    // The RPC pool is already caller-visible. Tenant defaults must additionally exclude private resources.
    fun visible(owner: ResourceOwner?): Boolean = owner != null && (personal || owner !is ResourceOwner.User)
    val hosts = environments.value.filter {
        visible(it.owner) && it.owner != ResourceOwner.Platform && it.status != EnvironmentStatus.Revoked
    }.associateBy { it.environmentId.value }
    val clients = acpClients.value.filter { client ->
        val host = hosts[client.environmentId]?.owner ?: return@filter false
        val owner = client.owner ?: return@filter false
        visible(owner) && owner.isDownwardClosedReference(host)
    }
    val catalogs = providerCatalogs.value.filter { visible(it.provider.owner) && it.provider.health == ProviderHealth.Active }
    fun providers(capability: ProviderCapability) = catalogs.map { it.provider }
        .filter { capability in it.capabilities }.associate { it.id to it.label }
    val runners = linkedMapOf<SharedRunnerDefault, String>()
    val titles = linkedMapOf<SharedSessionTitleDefault, String>()
    for (entry in catalogs) {
        val provider = entry.provider
        if (ProviderCapability.Llm !in provider.capabilities || provider.protocol.responsesProtocol == null) continue
        val choices = SettingsModelOptions(entry, null)
        for (model in choices.models) {
            val label = "${choices.labels[model] ?: model.value} (${provider.label})"
            runners[SharedRunnerDefault.Responses(provider.id, model)] = label
            titles[SharedSessionTitleDefault(provider.id, model)] = label
        }
    }
    for (client in clients) runners[SharedRunnerDefault.Acp(client.id)] = "${client.name} (ACP)"

    val sessions = buildList {
        add(field("newLineKey", "New line key", patch.newLineKey, keys, parent.newLineKey, system.newLineKey) {
            patch.copy(newLineKey = it)
        })
        add(field("defaultEnvironment", "Default environment", patch.defaultEnvironment,
            hosts.mapValues { it.value.displayName }, parent.defaultEnvironment, system.defaultEnvironment) {
            patch.copy(defaultEnvironment = it)
        })
        add(field("defaultRunner", "Default model", patch.defaultRunner, runners, parent.defaultRunner, system.defaultRunner) {
            patch.copy(defaultRunner = it)
        })
        when (val runner = (patch.defaultRunner as? SettingChoice.Set)?.value) {
            is SharedRunnerDefault.Responses -> {
                val row = catalogs.find { it.provider.id == runner.providerId }?.selectableModel(runner.model)
                if (row != null) {
                    add(field("defaultRunner.effort", "Reasoning effort", runner.reasoningEffort, row.effortLabels()) {
                        patch.copy(defaultRunner = SettingChoice.Set(runner.copy(reasoningEffort = it)))
                    })
                    add(field("defaultRunner.tier", "Service tier", runner.serviceTier, row.tiers.associateWith { it.name }) {
                        patch.copy(defaultRunner = SettingChoice.Set(runner.copy(serviceTier = it)))
                    })
                }
            }
            is SharedRunnerDefault.Acp -> {
                val client = clients.find { it.id == runner.clientConfigId }
                for (option in client?.cachedConfigOptions.orEmpty().distinctBy { it.id }) {
                    if (option.options.isEmpty()) continue
                    val selected = runner.opts[option.id]?.let { SettingChoice.Set(it) } ?: SettingChoice.Default
                    add(field("defaultRunner.acp:${option.id}", option.name, selected,
                        option.options.associate { it.value to it.name }, allowUnset = false) { choice ->
                        val opts = if (choice is SettingChoice.Set) runner.opts + (option.id to choice.value)
                            else runner.opts - option.id
                        patch.copy(defaultRunner = SettingChoice.Set(runner.copy(opts = opts)))
                    })
                }
            }
            null -> Unit
        }
        add(field("sessionTitle", "Automatic session title", patch.sessionTitle, titles, parent.sessionTitle, system.sessionTitle) {
            patch.copy(sessionTitle = it)
        })
        val title = (patch.sessionTitle as? SettingChoice.Set)?.value
        if (title != null) {
            val row = catalogs.find { it.provider.id == title.providerId }?.selectableModel(title.model)
            if (row != null) add(field("sessionTitle.effort", "Title reasoning effort", title.reasoningEffort, row.effortLabels()) {
                patch.copy(sessionTitle = SettingChoice.Set(title.copy(reasoningEffort = it)))
            })
        }
    }
    val routing = listOf(
        field("webSearchProvider", "Web search provider", patch.webSearchProvider, providers(ProviderCapability.WebSearch),
            parent.webSearchProvider, system.webSearchProvider) { patch.copy(webSearchProvider = it) },
        field("imageProvider", "Image generation provider", patch.imageProvider, providers(ProviderCapability.Image),
            parent.imageProvider, system.imageProvider) { patch.copy(imageProvider = it) },
    )
    val context = listOf(
        field("environmentAgentsHome", "Environment agents home (~/.agents/)", patch.environmentAgentsHome, switches,
            parent.environmentAgentsHome, system.environmentAgentsHome) { patch.copy(environmentAgentsHome = it) },
        field("gitRoot", "Git root (<git-root>/)", patch.gitRoot, switches, parent.gitRoot, system.gitRoot) {
            patch.copy(gitRoot = it)
        },
    )
    return SharedPreferencesPage(
        layer, mapOf("Sessions & input" to sessions, "Provider preferences" to routing, "Context" to context),
        tenant?.directories.orEmpty(),
    )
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

private fun <T : Any> field(
    key: String, label: String, selected: SettingChoice<T>, values: Map<T, String>,
    parent: SettingChoice<T> = SettingChoice.Default, systemValue: SettingChoice<T> = SettingChoice.Default,
    allowUnset: Boolean = true, replace: (SettingChoice<T>) -> SharedSettingsPatch,
): SharedPreferenceField {
    val choices = values.map { (value, name) ->
        SharedPreferenceOption("set:${valueKey(value)}", name, replace(SettingChoice.Set(value)))
    }
    val fallback = parent overrideOr systemValue
    val source = if (parent == SettingChoice.Default) "System" else "Tenant"
    val defaultLabel = when (fallback) {
        SettingChoice.Default -> if (allowUnset) "Provider default" else "Client default"
        SettingChoice.Unset -> "Default ($source: Unset)"
        is SettingChoice.Set -> {
            val name = choices.find { it.key == "set:${valueKey(fallback.value)}" }?.label ?: "Unavailable"
            "Default ($source: $name)"
        }
    }
    val selectedKey = when (selected) {
        SettingChoice.Default -> "default"
        SettingChoice.Unset -> "unset"
        is SettingChoice.Set -> "set:${valueKey(selected.value)}"
    }
    return SharedPreferenceField(key, label, selectedKey, buildList {
        add(SharedPreferenceOption("default", defaultLabel, replace(SettingChoice.Default)))
        if (allowUnset) add(SharedPreferenceOption("unset", "Unset", replace(SettingChoice.Unset)))
        addAll(choices)
        if (none { it.key == selectedKey }) add(SharedPreferenceOption(selectedKey, "Unavailable", null))
    })
}
