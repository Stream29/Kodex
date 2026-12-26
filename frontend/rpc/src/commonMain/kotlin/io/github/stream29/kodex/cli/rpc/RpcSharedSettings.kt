package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.responsesProviderFor
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CompareAndSetUserSettingsRequest
import io.github.stream29.kodex.rpc.models.EffectiveSharedSettings
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedRunnerDefault
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.effective
import io.github.stream29.kodex.rpc.models.effectiveContextDirs

/** Within one subject each revision identifies a whole layer, not necessarily a pair read together. */
internal fun mergeSharedSettings(
    current: SharedSettingsSnapshot,
    incoming: SharedSettingsSnapshot,
): SharedSettingsSnapshot {
    if (current.userRevision >= incoming.userRevision && current.tenantRevision >= incoming.tenantRevision) return current
    if (incoming.userRevision >= current.userRevision && incoming.tenantRevision >= current.tenantRevision) return incoming

    val user = if (current.userRevision > incoming.userRevision) current else incoming
    val tenant = if (current.tenantRevision > incoming.tenantRevision) current else incoming
    return user.copy(
        tenantRevision = tenant.tenantRevision,
        tenantPatch = tenant.tenantPatch,
        tenantContextDirs = tenant.tenantContextDirs,
    )
}

internal val <T> SettingChoice<T>.selected: T? get() = (this as? SettingChoice.Set)?.value

internal val SharedSettingsSnapshot.runtimeNewLineKey: NewLineKey
    get() = effective.runtimeNewLineKey

private val EffectiveSharedSettings.runtimeNewLineKey: NewLineKey
    get() = newLineKey.selected ?: NewLineKey.ShiftEnter

internal fun EffectiveSharedSettings.newSessionDefaults(
    catalogs: List<ProviderCatalogEntry>,
): KodexNewSessionSettings {
    val runner = when (val choice = defaultRunner.selected) {
        is SharedRunnerDefault.Acp -> AgentProviderConfig.Acp(choice.clientConfigId, choice.opts)
        is SharedRunnerDefault.Responses -> if (choice.reasoningEffort == SettingChoice.Unset ||
            choice.serviceTier == SettingChoice.Unset
        ) null else catalogs.responsesProviderFor(choice.providerId)?.chooseResponses(
            model = choice.model,
            reasoningEffort = choice.reasoningEffort.selected,
            serviceTier = choice.serviceTier.selected,
        )
        null -> null
    }
    return KodexNewSessionSettings(
        defaultEnvironmentId = defaultEnvironment.selected,
        // The legacy type has no null runner. RpcSessionDraft treats an unbound ID as unselected.
        providerConfig = runner ?: KodexNewSessionSettings().providerConfig,
    )
}

internal data class RuntimeSettings(
    val snapshot: SharedSettingsSnapshot,
    val catalogs: List<ProviderCatalogEntry>,
) {
    val newSession: KodexNewSessionSettings = snapshot.effective.newSessionDefaults(catalogs)

    val backend: BackendSettings by lazy {
        val settings = snapshot.effective
        val title = settings.sessionTitle.selected
            ?.takeUnless { it.reasoningEffort == SettingChoice.Unset }
            ?.let {
                catalogs.responsesProviderFor(it.providerId)?.chooseResponses(
                    model = it.model,
                    reasoningEffort = it.reasoningEffort.selected,
                    forTitle = true,
                )
            }
        BackendSettings(
            newLineKey = settings.runtimeNewLineKey,
            newSession = newSession,
            toolRouting = ToolRoutingSettings(
                settings.webSearchProvider.selected,
                settings.imageProvider.selected,
            ),
            sessionTitle = title?.let { SessionTitleSettings(it.providerId, it.model, it.reasoningEffort) }
                ?: SessionTitleSettings(),
            contextSources = AgentContextSourceSettings(
                agentsHomeEnabled = settings.environmentAgentsHome.selected == true,
                kodexHomeEnabled = false,
                codexHomeEnabled = false,
                gitRootEnabled = settings.gitRoot.selected == true,
                customSources = snapshot.effectiveContextDirs.map { AgentContextCustomSource(it) },
            ),
            mcpServers = emptyMap(),
        )
    }
}

private fun <T : Any> SettingChoice<T>.edit(before: T?, after: T?, providerDefault: T? = null): SettingChoice<T> = when {
    before == after -> this
    after == null -> SettingChoice.Unset
    this == SettingChoice.Default && after == providerDefault -> this
    else -> SettingChoice.Set(after)
}

internal fun SharedSettingsSnapshot.userSettingsEdit(
    before: BackendSettings,
    after: BackendSettings,
    catalogs: List<ProviderCatalogEntry>,
): CompareAndSetUserSettingsRequest {
    require(before.copy(newSession = after.newSession, newLineKey = after.newLineKey) == after) {
        "Only session defaults and input preferences can be edited through this projection."
    }
    val patch = userPatch.copy(
        newLineKey = userPatch.newLineKey.edit(before.newLineKey, after.newLineKey),
        defaultEnvironment = userPatch.defaultEnvironment.edit(
            before.newSession.defaultEnvironmentId, after.newSession.defaultEnvironmentId,
        ),
        defaultRunner = editRunner(before.newSession.providerConfig, after.newSession.providerConfig, catalogs),
    )
    return CompareAndSetUserSettingsRequest(
        expectedRevision = userRevision,
        patch = patch,
        rejectedTenantContextDirs = rejectedTenantContextDirs,
        userCustomContextDirs = userCustomContextDirs,
    )
}

private fun SharedSettingsSnapshot.editRunner(
    before: AgentProviderSelection,
    after: AgentProviderSelection,
    catalogs: List<ProviderCatalogEntry>,
): SettingChoice<SharedRunnerDefault> {
    if (before == after) return userPatch.defaultRunner
    val runner = when (after) {
        is AgentProviderConfig.Acp -> SharedRunnerDefault.Acp(after.clientConfigId, after.configOverrides)
        is AgentProviderConfig.Gemini -> error("Gemini selections are local to the draft.")
        is AgentProviderSelection.Responses -> {
            val id = after.providerId ?: return SettingChoice.Unset
            // Editing an inherited runner creates one User tuple, not overrides of individual Tenant fields.
            val original = effective.defaultRunner.selected as? SharedRunnerDefault.Responses
            if (original?.providerId == id && before is AgentProviderSelection.Responses && before.providerId == id) {
                // A model change can also change the resolved provider default without an explicit effort edit.
                val defaults = if (before.model != after.model) {
                    catalogs.responsesProviderFor(id)?.chooseResponses(model = after.model)
                } else null
                original.copy(
                    model = after.model,
                    reasoningEffort = original.reasoningEffort.edit(
                        before.reasoningEffort, after.reasoningEffort, defaults?.reasoningEffort,
                    ),
                    serviceTier = original.serviceTier.edit(before.serviceTier, after.serviceTier, defaults?.serviceTier),
                )
            } else SharedRunnerDefault.Responses(
                id, after.model, SettingChoice.Set(after.reasoningEffort), SettingChoice.Set(after.serviceTier),
            )
        }
    }
    return SettingChoice.Set(runner)
}
