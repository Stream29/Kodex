package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CompareAndSetUserSettingsRequest
import io.github.stream29.kodex.rpc.models.EffectiveSharedSettings
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.effective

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

internal fun SharedSettingsSnapshot.backendSettings(): BackendSettings {
    val settings = effective
    return BackendSettings(
        toolRouting = ToolRoutingSettings(
            settings.webSearchProvider.selected,
            settings.imageProvider.selected,
        ),
        contextSources = AgentContextSourceSettings(
            agentsHomeEnabled = settings.environmentAgentsHome.selected == true,
            kodexHomeEnabled = false,
            codexHomeEnabled = false,
            gitRootEnabled = settings.gitRoot.selected == true,
            // Cross-environment AgentCwd roots live on SharedSettingsSnapshot.effectiveContextDirs;
            // never flatten them into bare paths or concatenated strings for legacy AgentContextCustomSource.
            customSources = emptyList(),
        ),
        defaultEnvironmentId = settings.defaultWorkspace.selected?.environmentId,
        mcpServers = emptyMap(),
        newLineKey = settings.runtimeNewLineKey,
    )
}

private fun <T : Any> SettingChoice<T>.edit(before: T?, after: T?): SettingChoice<T> = when {
    before == after -> this
    after == null -> SettingChoice.Unset
    else -> SettingChoice.Set(after)
}

internal fun SharedSettingsSnapshot.userSettingsEdit(
    before: BackendSettings,
    after: BackendSettings,
): CompareAndSetUserSettingsRequest {
    require(before.copy(newLineKey = after.newLineKey) == after) {
        "Only input preferences can be edited through this projection."
    }
    // Preserve defaultWorkspace, defaultRunner and sessionTitle verbatim, including legacy read-only entries.
    val patch = userPatch.copy(
        newLineKey = userPatch.newLineKey.edit(before.newLineKey, after.newLineKey),
    )
    return CompareAndSetUserSettingsRequest(
        expectedRevision = userRevision,
        patch = patch,
        rejectedTenantContextDirs = rejectedTenantContextDirs,
        userCustomContextDirs = userCustomContextDirs,
    )
}
