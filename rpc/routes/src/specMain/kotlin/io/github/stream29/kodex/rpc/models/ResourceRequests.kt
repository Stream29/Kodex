package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import kotlinx.serialization.Serializable

/** Each CAS replaces precisely one layer, including all of its directory lists. */
@Serializable
public data class CompareAndSetUserSettingsRequest(
    public val expectedRevision: Long,
    public val patch: SharedSettingsPatch,
    public val rejectedTenantContextDirs: List<String>,
    public val userCustomContextDirs: List<String>,
)

@Serializable
public data class CompareAndSetTenantSettingsRequest(
    public val expectedRevision: Long,
    public val patch: SharedSettingsPatch,
    public val tenantContextDirs: List<String>,
)

/** Look up by the original name and match the ID before applying a rename or retaining secrets. */
@Serializable
public data class McpServerEditTarget(public val serverName: String, public val serverId: String)

/** A missing target means create only. */
@Serializable
public class SaveMcpServerRequest(
    public val draft: McpServerDraft,
    public val expected: McpServerEditTarget? = null,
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
