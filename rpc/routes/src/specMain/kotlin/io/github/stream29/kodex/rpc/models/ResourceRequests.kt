package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import kotlinx.serialization.Serializable

/** Each CAS replaces precisely one layer, including all of its directory lists. */
@Serializable
public data class CompareAndSetUserSettingsRequest(
    public val expectedRevision: Long,
    public val patch: SharedSettingsPatch,
    public val rejectedTenantContextDirs: List<AgentCwd>,
    public val userCustomContextDirs: List<AgentCwd>,
) {
    init {
        (patch.defaultWorkspace as? SettingChoice.Set)?.value?.let(::requireSettingsDirectory)
        rejectedTenantContextDirs.forEach(::requireSettingsDirectory)
        userCustomContextDirs.forEach(::requireSettingsDirectory)
    }
}

@Serializable
public data class CompareAndSetTenantSettingsRequest(
    public val expectedRevision: Long,
    public val patch: SharedSettingsPatch,
    public val tenantContextDirs: List<AgentCwd>,
) {
    init {
        (patch.defaultWorkspace as? SettingChoice.Set)?.value?.let(::requireSettingsDirectory)
        tenantContextDirs.forEach(::requireSettingsDirectory)
    }
}

/** Resolve the original name in the authorized scope and reject a same-name replacement. */
@Serializable
public data class McpServerTarget(public val serverName: String, public val serverId: String)

/** Match the original server identity and durable row generation captured when opening an editor. */
@Serializable
public data class McpServerExpectation(public val target: McpServerTarget, public val generation: Long)

/** A missing expected baseline means create only. */
@Serializable
public class SaveMcpServerRequest(
    public val draft: McpServerDraft,
    public val expected: McpServerExpectation? = null,
    public val scope: ResourceScope? = null,
)

@Serializable
public data class SaveUserNotificationHookRequest(
    public val kind: UserNotificationHookKind,
    public val name: String,
    public val environmentId: String,
    public val command: String,
    public val enabled: Boolean,
    public val hookId: String? = null,
)
