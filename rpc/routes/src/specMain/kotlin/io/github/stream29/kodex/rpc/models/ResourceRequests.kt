package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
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

@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class SaveUserNotificationHookRequest(
    public val kind: UserNotificationHookKind,
    public val name: String,
    public val environmentId: String,
    public val command: String,
    public val enabled: Boolean,
    public val hookId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val expectedSha256: String? = null,
) {
    init {
        if (hookId == null) {
            require(expectedSha256 == null) { "Create request must not specify expectedSha256." }
        } else {
            require(hookId.isNotBlank()) { "Edit request requires a non-blank hookId." }
            require(
                expectedSha256 != null &&
                    expectedSha256.length == 64 &&
                    expectedSha256.all { it in '0'..'9' || it in 'a'..'f' },
            ) {
                "Edit request requires a 64-character lowercase hex expectedSha256."
            }
        }
    }
}
