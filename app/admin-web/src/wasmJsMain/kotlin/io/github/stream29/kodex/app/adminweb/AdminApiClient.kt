@file:OptIn(
    kotlin.js.ExperimentalWasmJsInterop::class,
    kotlin.time.ExperimentalTime::class,
    kotlinx.serialization.ExperimentalSerializationApi::class,
)

package io.github.stream29.kodex.app.adminweb

import io.github.stream29.kodex.admin.contract.AdminAcceptedResponse
import io.github.stream29.kodex.admin.contract.AdminActiveTurnRecord
import io.github.stream29.kodex.admin.contract.AdminAuditLogRecord
import io.github.stream29.kodex.admin.contract.AdminAuditOutcome
import io.github.stream29.kodex.admin.contract.AdminAuditTargetType
import io.github.stream29.kodex.admin.contract.AdminBrowserSessionRecord
import io.github.stream29.kodex.admin.contract.AdminChangeRoleRequest
import io.github.stream29.kodex.admin.contract.AdminCreateInvitationRequest
import io.github.stream29.kodex.admin.contract.AdminCreateTenantRequest
import io.github.stream29.kodex.admin.contract.AdminCreateTenantResponse
import io.github.stream29.kodex.admin.contract.AdminDeviceTokenRecord
import io.github.stream29.kodex.admin.contract.AdminEnvironmentRecord
import io.github.stream29.kodex.admin.contract.AdminErrorCode
import io.github.stream29.kodex.admin.contract.AdminErrorResponse
import io.github.stream29.kodex.admin.contract.AdminIssuedInvitation
import io.github.stream29.kodex.admin.contract.AdminLoginRequest
import io.github.stream29.kodex.admin.contract.AdminPage
import io.github.stream29.kodex.admin.contract.AdminRenameTenantRequest
import io.github.stream29.kodex.admin.contract.AdminResetPasswordRequest
import io.github.stream29.kodex.admin.contract.AdminRevokeResponse
import io.github.stream29.kodex.admin.contract.AdminRoutes
import io.github.stream29.kodex.admin.contract.AdminRuntimeOverview
import io.github.stream29.kodex.admin.contract.AdminSessionStatus
import io.github.stream29.kodex.admin.contract.AdminSystemPolicy
import io.github.stream29.kodex.admin.contract.AdminSystemStatus
import io.github.stream29.kodex.admin.contract.AdminTenantDetail
import io.github.stream29.kodex.admin.contract.AdminTenantSummary
import io.github.stream29.kodex.admin.contract.AdminUpdateSystemPolicyRequest
import io.github.stream29.kodex.admin.contract.AdminUserDetail
import io.github.stream29.kodex.admin.contract.AdminUserStatus
import io.github.stream29.kodex.admin.contract.AdminUserSummary
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

internal val AdminWireJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

internal class AdminApiException(
    val status: Int,
    val error: AdminErrorResponse?,
    override val message: String,
) : RuntimeException(message) {
    val code: AdminErrorCode? get() = error?.code
    val isUnauthenticated: Boolean get() = status == 401 && code == AdminErrorCode.Unauthenticated
    val isOwnerConfirmationRequired: Boolean get() = status == 409 && code == AdminErrorCode.OwnerConfirmationRequired
}

internal class AdminApiClient(
    private val onUnauthenticated: () -> Unit,
) {
    suspend fun getSession(): AdminSessionStatus =
        get(AdminRoutes.AuthSession, AdminSessionStatus.serializer(), notifyUnauth = false)

    suspend fun login(token: String): AdminSessionStatus =
        post(
            path = AdminRoutes.AuthLogin,
            body = AdminLoginRequest(token),
            requestSerializer = AdminLoginRequest.serializer(),
            responseSerializer = AdminSessionStatus.serializer(),
            notifyUnauth = false,
        )

    suspend fun logout(): AdminSessionStatus =
        request(
            method = "POST",
            path = AdminRoutes.AuthLogout,
            bodyJson = null,
            responseSerializer = AdminSessionStatus.serializer(),
            notifyUnauth = false,
        )

    suspend fun runtimeOverview(): AdminRuntimeOverview =
        get(AdminRoutes.RuntimeOverview, AdminRuntimeOverview.serializer())

    suspend fun runtimeActiveTurns(): List<AdminActiveTurnRecord> =
        get(AdminRoutes.RuntimeActiveTurns, ListSerializer(AdminActiveTurnRecord.serializer()))

    suspend fun listTenants(
        query: String?,
        includeDeleting: Boolean,
        limit: Int,
        offset: Int,
    ): AdminPage<AdminTenantSummary> = get(
        buildQuery(
            AdminRoutes.Tenants,
            "q" to query?.trim()?.takeIf(String::isNotEmpty),
            "includeDeleting" to includeDeleting.toString(),
            "limit" to limit.toString(),
            "offset" to offset.toString(),
        ),
        AdminPage.serializer(AdminTenantSummary.serializer()),
    )

    suspend fun getTenantDetail(tenantId: TenantId): AdminTenantDetail =
        get("${AdminRoutes.Tenants}/${encodeSegment(tenantId.value)}", AdminTenantDetail.serializer())

    suspend fun createTenant(request: AdminCreateTenantRequest): AdminCreateTenantResponse =
        post(
            AdminRoutes.Tenants,
            request,
            AdminCreateTenantRequest.serializer(),
            AdminCreateTenantResponse.serializer(),
        )

    suspend fun renameTenant(tenantId: TenantId, name: String): AdminTenantSummary =
        request(
            method = "PATCH",
            path = "${AdminRoutes.Tenants}/${encodeSegment(tenantId.value)}",
            bodyJson = AdminWireJson.encodeToString(AdminRenameTenantRequest.serializer(), AdminRenameTenantRequest(name)),
            responseSerializer = AdminTenantSummary.serializer(),
        )

    suspend fun createInvitation(tenantId: TenantId, role: TenantRole, expiresInHours: Int): AdminIssuedInvitation =
        post(
            "${AdminRoutes.Tenants}/${encodeSegment(tenantId.value)}/invitations",
            AdminCreateInvitationRequest(role, expiresInHours),
            AdminCreateInvitationRequest.serializer(),
            AdminIssuedInvitation.serializer(),
        )

    suspend fun revokeInvitation(tenantId: TenantId, inviteId: String): AdminRevokeResponse =
        request(
            method = "POST",
            path = "${AdminRoutes.Tenants}/${encodeSegment(tenantId.value)}/invitations/${encodeSegment(inviteId)}/revoke",
            bodyJson = null,
            responseSerializer = AdminRevokeResponse.serializer(),
        )

    suspend fun deleteTenant(tenantId: TenantId): AdminAcceptedResponse =
        request(
            method = "DELETE",
            path = "${AdminRoutes.Tenants}/${encodeSegment(tenantId.value)}",
            bodyJson = null,
            responseSerializer = AdminAcceptedResponse.serializer(),
        )

    suspend fun listUsers(
        tenantId: TenantId?,
        role: TenantRole?,
        status: AdminUserStatus?,
        query: String?,
        limit: Int,
        offset: Int,
    ): AdminPage<AdminUserSummary> = get(
        buildQuery(
            AdminRoutes.Users,
            "tenantId" to tenantId?.value?.trim()?.takeIf(String::isNotEmpty),
            "role" to role?.wireName(),
            "status" to status?.wireName(),
            "q" to query?.trim()?.takeIf(String::isNotEmpty),
            "limit" to limit.toString(),
            "offset" to offset.toString(),
        ),
        AdminPage.serializer(AdminUserSummary.serializer()),
    )

    suspend fun getUserDetail(userId: UserId): AdminUserDetail =
        get("${AdminRoutes.Users}/${encodeSegment(userId.value)}", AdminUserDetail.serializer())

    suspend fun resetUserPassword(userId: UserId, newPassword: String): AdminRevokeResponse =
        post(
            "${AdminRoutes.Users}/${encodeSegment(userId.value)}/reset-password",
            AdminResetPasswordRequest(newPassword),
            AdminResetPasswordRequest.serializer(),
            AdminRevokeResponse.serializer(),
        )

    suspend fun logoutAllUserSessions(userId: UserId): AdminRevokeResponse =
        request(
            method = "POST",
            path = "${AdminRoutes.Users}/${encodeSegment(userId.value)}/logout-all",
            bodyJson = null,
            responseSerializer = AdminRevokeResponse.serializer(),
        )

    suspend fun changeUserRole(
        userId: UserId,
        role: TenantRole,
        replaceExistingOwner: Boolean,
        confirmWithoutOwner: Boolean,
    ): AdminUserSummary = post(
        "${AdminRoutes.Users}/${encodeSegment(userId.value)}/role",
        AdminChangeRoleRequest(role, replaceExistingOwner, confirmWithoutOwner),
        AdminChangeRoleRequest.serializer(),
        AdminUserSummary.serializer(),
    )

    suspend fun deleteUser(userId: UserId, confirmWithoutOwner: Boolean): AdminAcceptedResponse =
        request(
            method = "DELETE",
            path = buildQuery(
                "${AdminRoutes.Users}/${encodeSegment(userId.value)}",
                "confirmWithoutOwner" to confirmWithoutOwner.toString(),
            ),
            bodyJson = null,
            responseSerializer = AdminAcceptedResponse.serializer(),
        )

    suspend fun listEnvironments(
        tenantId: TenantId?,
        userId: UserId?,
        includeRevoked: Boolean,
        limit: Int,
        offset: Int,
    ): AdminPage<AdminEnvironmentRecord> = get(
        buildQuery(
            AdminRoutes.Environments,
            "tenantId" to tenantId?.value?.trim()?.takeIf(String::isNotEmpty),
            "userId" to userId?.value?.trim()?.takeIf(String::isNotEmpty),
            "includeRevoked" to includeRevoked.toString(),
            "limit" to limit.toString(),
            "offset" to offset.toString(),
        ),
        AdminPage.serializer(AdminEnvironmentRecord.serializer()),
    )

    suspend fun revokeEnvironment(environmentId: EnvironmentId): AdminRevokeResponse =
        request(
            method = "POST",
            path = "${AdminRoutes.Environments}/${encodeSegment(environmentId.value)}/revoke",
            bodyJson = null,
            responseSerializer = AdminRevokeResponse.serializer(),
        )

    suspend fun listDeviceTokens(
        tenantId: TenantId?,
        userId: UserId?,
        environmentId: EnvironmentId?,
        role: TokenRole?,
        includeRevoked: Boolean,
        limit: Int,
        offset: Int,
    ): AdminPage<AdminDeviceTokenRecord> = get(
        buildQuery(
            AdminRoutes.DeviceTokens,
            "tenantId" to tenantId?.value?.trim()?.takeIf(String::isNotEmpty),
            "userId" to userId?.value?.trim()?.takeIf(String::isNotEmpty),
            "environmentId" to environmentId?.value?.trim()?.takeIf(String::isNotEmpty),
            "role" to role?.name,
            "includeRevoked" to includeRevoked.toString(),
            "limit" to limit.toString(),
            "offset" to offset.toString(),
        ),
        AdminPage.serializer(AdminDeviceTokenRecord.serializer()),
    )

    suspend fun revokeDeviceToken(tokenId: String): AdminRevokeResponse =
        request(
            method = "POST",
            path = "${AdminRoutes.DeviceTokens}/${encodeSegment(tokenId)}/revoke",
            bodyJson = null,
            responseSerializer = AdminRevokeResponse.serializer(),
        )

    suspend fun listBrowserSessions(
        tenantId: TenantId?,
        userId: UserId?,
        includeRevoked: Boolean,
        limit: Int,
        offset: Int,
    ): AdminPage<AdminBrowserSessionRecord> = get(
        buildQuery(
            AdminRoutes.BrowserSessions,
            "tenantId" to tenantId?.value?.trim()?.takeIf(String::isNotEmpty),
            "userId" to userId?.value?.trim()?.takeIf(String::isNotEmpty),
            "includeRevoked" to includeRevoked.toString(),
            "limit" to limit.toString(),
            "offset" to offset.toString(),
        ),
        AdminPage.serializer(AdminBrowserSessionRecord.serializer()),
    )

    suspend fun revokeBrowserSession(sessionIdHash: String): AdminRevokeResponse =
        request(
            method = "POST",
            path = "${AdminRoutes.BrowserSessions}/${encodeSegment(sessionIdHash)}/revoke",
            bodyJson = null,
            responseSerializer = AdminRevokeResponse.serializer(),
        )

    suspend fun getSystemStatus(): AdminSystemStatus =
        get(AdminRoutes.SystemStatus, AdminSystemStatus.serializer())

    suspend fun getSystemPolicy(): AdminSystemPolicy =
        get(AdminRoutes.SystemPolicy, AdminSystemPolicy.serializer())

    suspend fun updateSystemPolicy(invitationsEnabled: Boolean): AdminSystemPolicy =
        request(
            method = "PUT",
            path = AdminRoutes.SystemPolicy,
            bodyJson = AdminWireJson.encodeToString(
                AdminUpdateSystemPolicyRequest.serializer(),
                AdminUpdateSystemPolicyRequest(invitationsEnabled),
            ),
            responseSerializer = AdminSystemPolicy.serializer(),
        )

    suspend fun listAuditLogs(
        from: Instant?,
        to: Instant?,
        action: String?,
        targetType: AdminAuditTargetType?,
        targetId: String?,
        outcome: AdminAuditOutcome?,
        limit: Int,
        offset: Int,
    ): AdminPage<AdminAuditLogRecord> = get(
        buildQuery(
            AdminRoutes.AuditLogs,
            "from" to from?.toString(),
            "to" to to?.toString(),
            "action" to action?.trim()?.takeIf(String::isNotEmpty),
            "targetType" to targetType?.wireName(),
            "targetId" to targetId?.trim()?.takeIf(String::isNotEmpty),
            "outcome" to outcome?.wireName(),
            "limit" to limit.toString(),
            "offset" to offset.toString(),
        ),
        AdminPage.serializer(AdminAuditLogRecord.serializer()),
    )

    private suspend fun <R> get(
        path: String,
        responseSerializer: KSerializer<R>,
        notifyUnauth: Boolean = true,
    ): R = request("GET", path, null, responseSerializer, notifyUnauth)

    private suspend fun <B, R> post(
        path: String,
        body: B,
        requestSerializer: KSerializer<B>,
        responseSerializer: KSerializer<R>,
        notifyUnauth: Boolean = true,
    ): R = request(
        method = "POST",
        path = path,
        bodyJson = AdminWireJson.encodeToString(requestSerializer, body),
        responseSerializer = responseSerializer,
        notifyUnauth = notifyUnauth,
    )

    private suspend fun <R> request(
        method: String,
        path: String,
        bodyJson: String?,
        responseSerializer: KSerializer<R>,
        notifyUnauth: Boolean = true,
    ): R {
        val controller = newAbortControllerJs()
        try {
            val raw = fetchAdminJsonJs(path, method, bodyJson, controller).await<AdminFetchResultJs>()
            val status = raw.status
            val text = raw.body
            if (status in 200..299) {
                return AdminWireJson.decodeFromString(responseSerializer, text)
            }
            val parsedError = runCatching {
                AdminWireJson.decodeFromString(AdminErrorResponse.serializer(), text)
            }.getOrNull()
            val message = parsedError?.message?.takeIf(String::isNotBlank)
                ?: "请求失败（HTTP $status）"
            val exception = AdminApiException(status, parsedError, message)
            if (notifyUnauth && exception.isUnauthenticated) {
                onUnauthenticated()
            }
            throw exception
        } catch (failure: AdminApiException) {
            throw failure
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException) throw failure
            throw AdminApiException(0, null, "网络请求失败：${failure.message ?: "请检查连接"}")
        } finally {
            abortControllerJs(controller)
        }
    }
}

internal fun TenantRole.wireName(): String = when (this) {
    TenantRole.Owner -> "owner"
    TenantRole.Admin -> "admin"
    TenantRole.Member -> "member"
}

internal fun AdminUserStatus.wireName(): String = when (this) {
    AdminUserStatus.Active -> "active"
    AdminUserStatus.Deleting -> "deleting"
}

internal fun AdminAuditTargetType.wireName(): String = when (this) {
    AdminAuditTargetType.Tenant -> "tenant"
    AdminAuditTargetType.User -> "user"
    AdminAuditTargetType.Invitation -> "invitation"
    AdminAuditTargetType.Environment -> "environment"
    AdminAuditTargetType.DeviceToken -> "device_token"
    AdminAuditTargetType.BrowserSession -> "browser_session"
    AdminAuditTargetType.Policy -> "policy"
    AdminAuditTargetType.AdminSession -> "admin_session"
}

internal fun AdminAuditOutcome.wireName(): String = when (this) {
    AdminAuditOutcome.Succeeded -> "succeeded"
    AdminAuditOutcome.Accepted -> "accepted"
    AdminAuditOutcome.Rejected -> "rejected"
    AdminAuditOutcome.Failed -> "failed"
}

private fun buildQuery(base: String, vararg params: Pair<String, String?>): String {
    val active = params.filter { !it.second.isNullOrEmpty() }
    if (active.isEmpty()) return base
    return active.joinToString(separator = "&", prefix = "$base?") { (k, v) ->
        "${encodeSegment(k)}=${encodeSegment(v!!)}"
    }
}

internal fun encodeSegment(value: String): String = encodeURIComponentJs(value)

internal suspend fun copyTextToClipboard(text: String): Boolean =
    runCatching { copyToClipboardJs(text).await<JsAny?>(); true }.getOrDefault(false)

private external interface AdminFetchResultJs : JsAny {
    val status: Int
    val body: String
}

@JsFun("() => new AbortController()")
private external fun newAbortControllerJs(): JsAny

@JsFun("(controller) => { try { controller.abort(); } catch {} }")
private external fun abortControllerJs(controller: JsAny)

@JsFun("(value) => encodeURIComponent(value)")
private external fun encodeURIComponentJs(value: String): String

@JsFun("""(text) => {
    if (navigator?.clipboard?.writeText) return navigator.clipboard.writeText(text);
    return Promise.reject(new Error('Clipboard unavailable'));
}""")
private external fun copyToClipboardJs(text: String): Promise<JsString?>

@JsFun("""(url, method, body, controller) => (async () => {
    const headers = { Accept: 'application/json' };
    if (body !== null) headers['Content-Type'] = 'application/json';
    const response = await fetch(url, {
        method,
        headers,
        body,
        mode: 'same-origin',
        credentials: 'same-origin',
        redirect: 'error',
        cache: 'no-store',
        signal: controller.signal,
    });
    const text = await response.text();
    return { status: response.status | 0, body: text };
})()""")
private external fun fetchAdminJsonJs(
    url: String,
    method: String,
    body: String?,
    controller: JsAny,
): Promise<AdminFetchResultJs>
