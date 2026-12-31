package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * Each CAS replaces precisely one layer, including all of its directory lists.
 * Inline callers supply all four CAS fields; remote `--file` callers supply [jsonFile] (plus optional
 * [callerHint]) for post-authorization VFS evaluation and `CliUserSettingsDocument` decoding.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class CompareAndSetUserSettingsRequest(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val expectedRevision: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val patch: SharedSettingsPatch? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val rejectedTenantContextDirs: List<AgentCwd>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val userCustomContextDirs: List<AgentCwd>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val jsonFile: RemoteFileRef? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val callerHint: CallerHint? = null,
) {
    init {
        val inlinePresent = expectedRevision != null || patch != null ||
            rejectedTenantContextDirs != null || userCustomContextDirs != null
        val filePresent = jsonFile != null
        require(inlinePresent xor filePresent) {
            "CompareAndSetUserSettingsRequest requires either inline CAS fields or jsonFile."
        }
        if (inlinePresent) {
            require(
                expectedRevision != null &&
                    patch != null &&
                    rejectedTenantContextDirs != null &&
                    userCustomContextDirs != null,
            ) {
                "Inline CompareAndSetUserSettingsRequest requires expectedRevision, patch, rejectedTenantContextDirs, and userCustomContextDirs."
            }
            require(callerHint == null) {
                "Inline CompareAndSetUserSettingsRequest must not specify callerHint without jsonFile."
            }
            (patch.defaultWorkspace as? SettingChoice.Set)?.value?.let(::requireSettingsDirectory)
            rejectedTenantContextDirs.forEach(::requireSettingsDirectory)
            userCustomContextDirs.forEach(::requireSettingsDirectory)
        }
    }

    public companion object {
        public fun fromFile(
            jsonFile: RemoteFileRef,
            callerHint: CallerHint? = null,
        ): CompareAndSetUserSettingsRequest = CompareAndSetUserSettingsRequest(
            jsonFile = jsonFile,
            callerHint = callerHint,
        )
    }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class CompareAndSetTenantSettingsRequest(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val expectedRevision: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val patch: SharedSettingsPatch? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val tenantContextDirs: List<AgentCwd>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val jsonFile: RemoteFileRef? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val callerHint: CallerHint? = null,
) {
    init {
        val inlinePresent = expectedRevision != null || patch != null || tenantContextDirs != null
        val filePresent = jsonFile != null
        require(inlinePresent xor filePresent) {
            "CompareAndSetTenantSettingsRequest requires either inline CAS fields or jsonFile."
        }
        if (inlinePresent) {
            require(expectedRevision != null && patch != null && tenantContextDirs != null) {
                "Inline CompareAndSetTenantSettingsRequest requires expectedRevision, patch, and tenantContextDirs."
            }
            require(callerHint == null) {
                "Inline CompareAndSetTenantSettingsRequest must not specify callerHint without jsonFile."
            }
            (patch.defaultWorkspace as? SettingChoice.Set)?.value?.let(::requireSettingsDirectory)
            tenantContextDirs.forEach(::requireSettingsDirectory)
        }
    }

    public companion object {
        public fun fromFile(
            jsonFile: RemoteFileRef,
            callerHint: CallerHint? = null,
        ): CompareAndSetTenantSettingsRequest = CompareAndSetTenantSettingsRequest(
            jsonFile = jsonFile,
            callerHint = callerHint,
        )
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
    public val environmentId: String? = null,
    public val command: String,
    public val enabled: Boolean,
    public val hookId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val expectedSha256: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val environmentName: String? = null,
) {
    init {
        require((environmentId != null) xor (environmentName != null)) {
            "SaveUserNotificationHookRequest requires exactly one of environmentId or environmentName."
        }
        require(environmentId == null || environmentId.isNotBlank()) {
            "SaveUserNotificationHookRequest.environmentId must not be blank."
        }
        require(environmentName == null || environmentName.isNotBlank()) {
            "SaveUserNotificationHookRequest.environmentName must not be blank."
        }
        if (hookId == null) {
            require(expectedSha256 == null) { "Create request must not specify expectedSha256." }
        } else {
            require(environmentId != null && environmentName == null) {
                "Edit request requires environmentId rather than environmentName."
            }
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
