@file:OptIn(
    kotlin.js.ExperimentalWasmJsInterop::class,
    kotlin.time.ExperimentalTime::class,
    kotlinx.serialization.ExperimentalSerializationApi::class,
)

package io.github.stream29.kodex.app.adminweb

import io.github.stream29.kodex.admin.contract.AdminAcceptedResponse
import io.github.stream29.kodex.admin.contract.AdminActiveTurnRecord
import io.github.stream29.kodex.admin.contract.AdminAuditLogFilter
import io.github.stream29.kodex.admin.contract.AdminAuditLogRecord
import io.github.stream29.kodex.admin.contract.AdminAuditOutcome
import io.github.stream29.kodex.admin.contract.AdminAuditTargetType
import io.github.stream29.kodex.admin.contract.AdminBrowserSessionFilter
import io.github.stream29.kodex.admin.contract.AdminBrowserSessionRecord
import io.github.stream29.kodex.admin.contract.AdminChangeRoleRequest
import io.github.stream29.kodex.admin.contract.AdminCreateInvitationRequest
import io.github.stream29.kodex.admin.contract.AdminCreateTenantRequest
import io.github.stream29.kodex.admin.contract.AdminCreateTenantResponse
import io.github.stream29.kodex.admin.contract.AdminDeviceTokenFilter
import io.github.stream29.kodex.admin.contract.AdminDeviceTokenRecord
import io.github.stream29.kodex.admin.contract.AdminEnvironmentFilter
import io.github.stream29.kodex.admin.contract.AdminEnvironmentRecord
import io.github.stream29.kodex.admin.contract.AdminErrorCode
import io.github.stream29.kodex.admin.contract.AdminErrorResponse
import io.github.stream29.kodex.admin.contract.AdminIssuedInvitation
import io.github.stream29.kodex.admin.contract.AdminLoginRequest
import io.github.stream29.kodex.admin.contract.AdminPage
import io.github.stream29.kodex.admin.contract.AdminPageQuery
import io.github.stream29.kodex.admin.contract.AdminPageRequest
import io.github.stream29.kodex.admin.contract.AdminRenameTenantRequest
import io.github.stream29.kodex.admin.contract.AdminResetPasswordRequest
import io.github.stream29.kodex.admin.contract.AdminRevokeResponse
import io.github.stream29.kodex.admin.contract.AdminRoutes
import io.github.stream29.kodex.admin.contract.AdminRuntimeOverview
import io.github.stream29.kodex.admin.contract.AdminSessionStatus
import io.github.stream29.kodex.admin.contract.AdminSystemPolicy
import io.github.stream29.kodex.admin.contract.AdminSystemStatus
import io.github.stream29.kodex.admin.contract.AdminTenantDetail
import io.github.stream29.kodex.admin.contract.AdminTenantFilter
import io.github.stream29.kodex.admin.contract.AdminTenantSummary
import io.github.stream29.kodex.admin.contract.AdminUpdateSystemPolicyRequest
import io.github.stream29.kodex.admin.contract.AdminUserDetail
import io.github.stream29.kodex.admin.contract.AdminUserFilter
import io.github.stream29.kodex.admin.contract.AdminUserStatus
import io.github.stream29.kodex.admin.contract.AdminUserSummary
import io.github.stream29.kodex.admin.contract.encodeAdminAuditLogQuery
import io.github.stream29.kodex.admin.contract.encodeAdminBrowserSessionQuery
import io.github.stream29.kodex.admin.contract.encodeAdminDeviceTokenQuery
import io.github.stream29.kodex.admin.contract.encodeAdminEnvironmentQuery
import io.github.stream29.kodex.admin.contract.encodeAdminTenantQuery
import io.github.stream29.kodex.admin.contract.encodeAdminUserQuery
import io.github.stream29.kodex.admin.contract.wireName as contractWireName
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.utils.browser.BrowserStreamLimitExceededException
import io.github.stream29.kodex.utils.browser.abortBrowserController
import io.github.stream29.kodex.utils.browser.browserAbortSignal
import io.github.stream29.kodex.utils.browser.createBrowserAbortController
import io.github.stream29.kodex.utils.browser.readBoundedBrowserStream
import kotlin.js.JsAny
import kotlin.js.JsName
import kotlin.js.Promise
import kotlin.js.toJsString
import kotlin.js.unsafeCast
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.w3c.fetch.ERROR
import org.w3c.fetch.Headers
import org.w3c.fetch.NO_STORE
import org.w3c.fetch.RequestCache
import org.w3c.fetch.RequestCredentials
import org.w3c.fetch.RequestMode
import org.w3c.fetch.RequestRedirect
import org.w3c.fetch.Response
import org.w3c.fetch.SAME_ORIGIN

internal val AdminWireJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

internal class AdminApiException(
    val status: Int,
    val error: AdminErrorResponse?,
    override val message: String,
    val decodeFailed: Boolean = false,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {
    val code: AdminErrorCode? get() = error?.code
    val isUnauthenticated: Boolean get() = status == 401 && code == AdminErrorCode.Unauthenticated
    val isOwnerConfirmationRequired: Boolean get() = status == 409 && code == AdminErrorCode.OwnerConfirmationRequired
    val isNotFound: Boolean get() = status == 404 && code == AdminErrorCode.NotFound
    val isOutcomeUnknown: Boolean get() = status == 0 || status >= 500
}

internal class AdminApiClient(
    private val currentSessionEpoch: () -> Long,
    private val onUnauthenticated: (sessionEpoch: Long) -> Unit,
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
    ): AdminPage<AdminTenantSummary> {
        val pageQuery = AdminPageQuery(
            filter = AdminTenantFilter(
                query = query,
                includeDeleting = includeDeleting,
            ),
            page = AdminPageRequest(limit = limit, offset = offset),
        )
        return get(
            buildQuery(AdminRoutes.Tenants, encodeAdminTenantQuery(pageQuery)),
            AdminPage.serializer(AdminTenantSummary.serializer()),
        )
    }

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
    ): AdminPage<AdminUserSummary> {
        val pageQuery = AdminPageQuery(
            filter = AdminUserFilter(
                tenantId = tenantId,
                role = role,
                status = status,
                query = query,
            ),
            page = AdminPageRequest(limit = limit, offset = offset),
        )
        return get(
            buildQuery(AdminRoutes.Users, encodeAdminUserQuery(pageQuery)),
            AdminPage.serializer(AdminUserSummary.serializer()),
        )
    }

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
                listOf("confirmWithoutOwner" to confirmWithoutOwner.toString()),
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
    ): AdminPage<AdminEnvironmentRecord> {
        val pageQuery = AdminPageQuery(
            filter = AdminEnvironmentFilter(
                tenantId = tenantId,
                userId = userId,
                includeRevoked = includeRevoked,
            ),
            page = AdminPageRequest(limit = limit, offset = offset),
        )
        return get(
            buildQuery(AdminRoutes.Environments, encodeAdminEnvironmentQuery(pageQuery)),
            AdminPage.serializer(AdminEnvironmentRecord.serializer()),
        )
    }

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
    ): AdminPage<AdminDeviceTokenRecord> {
        val pageQuery = AdminPageQuery(
            filter = AdminDeviceTokenFilter(
                tenantId = tenantId,
                userId = userId,
                environmentId = environmentId,
                role = role,
                includeRevoked = includeRevoked,
            ),
            page = AdminPageRequest(limit = limit, offset = offset),
        )
        return get(
            buildQuery(AdminRoutes.DeviceTokens, encodeAdminDeviceTokenQuery(pageQuery)),
            AdminPage.serializer(AdminDeviceTokenRecord.serializer()),
        )
    }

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
    ): AdminPage<AdminBrowserSessionRecord> {
        val pageQuery = AdminPageQuery(
            filter = AdminBrowserSessionFilter(
                tenantId = tenantId,
                userId = userId,
                includeRevoked = includeRevoked,
            ),
            page = AdminPageRequest(limit = limit, offset = offset),
        )
        return get(
            buildQuery(AdminRoutes.BrowserSessions, encodeAdminBrowserSessionQuery(pageQuery)),
            AdminPage.serializer(AdminBrowserSessionRecord.serializer()),
        )
    }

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
    ): AdminPage<AdminAuditLogRecord> {
        val pageQuery = AdminPageQuery(
            filter = AdminAuditLogFilter(
                from = from,
                to = to,
                action = action,
                targetType = targetType,
                targetId = targetId,
                outcome = outcome,
            ),
            page = AdminPageRequest(limit = limit, offset = offset),
        )
        return get(
            buildQuery(AdminRoutes.AuditLogs, encodeAdminAuditLogQuery(pageQuery)),
            AdminPage.serializer(AdminAuditLogRecord.serializer()),
        )
    }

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
        val controller = createBrowserAbortController()
        val requestSessionEpoch = currentSessionEpoch()
        try {
            val response = try {
                fetchAdminResponse(path, method, bodyJson, controller)
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                if (failure is CancellationException) throw failure
                throw AdminApiException(
                    status = 0,
                    error = null,
                    message = "网络请求失败：${failure.message ?: "请检查连接"}",
                    cause = failure,
                )
            }
            currentCoroutineContext().ensureActive()
            val status = response.status.toInt() and 0xFFFF
            if (status in 200..299) {
                val text = try {
                    readAdminResponseText(response, AdminMaxSuccessResponseBytes, controller)
                } catch (failure: AdminUtf8DecodeException) {
                    throw AdminApiException(
                        status = status,
                        error = null,
                        message = "已收到服务端响应（HTTP $status），但响应体解码失败：${failure.message ?: "无效的 UTF-8 编码"}",
                        decodeFailed = true,
                        cause = failure,
                    )
                } catch (failure: BrowserStreamLimitExceededException) {
                    throw AdminApiException(
                        status = status,
                        error = null,
                        message = "已收到服务端响应（HTTP $status），但响应体解码失败：响应体积超出上限",
                        decodeFailed = true,
                        cause = failure,
                    )
                } catch (failure: Throwable) {
                    currentCoroutineContext().ensureActive()
                    if (failure is CancellationException) throw failure
                    throw AdminApiException(
                        status = 0,
                        error = null,
                        message = "网络请求失败：${failure.message ?: "请检查连接"}",
                        cause = failure,
                    )
                }
                currentCoroutineContext().ensureActive()
                return try {
                    AdminWireJson.decodeFromString(responseSerializer, text)
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    throw AdminApiException(
                        status = status,
                        error = null,
                        message = "已收到服务端响应（HTTP $status），但响应体解码失败：${failure.message ?: "格式不匹配"}",
                        decodeFailed = true,
                        cause = failure,
                    )
                }
            }
            val errorText = try {
                readAdminResponseText(response, AdminMaxErrorResponseBytes, controller)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: AdminUtf8DecodeException) {
                null
            } catch (_: BrowserStreamLimitExceededException) {
                null
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                throw AdminApiException(
                    status = 0,
                    error = null,
                    message = "网络请求失败：${failure.message ?: "请检查连接"}",
                    cause = failure,
                )
            }
            val parsedError = errorText?.let { raw ->
                runCatching {
                    AdminWireJson.decodeFromString(AdminErrorResponse.serializer(), raw)
                }.getOrNull()
            }
            val message = parsedError?.message?.takeIf(String::isNotBlank)
                ?: "请求失败（HTTP $status）"
            val exception = AdminApiException(status, parsedError, message)
            if (notifyUnauth && exception.isUnauthenticated) {
                currentCoroutineContext().ensureActive()
                onUnauthenticated(requestSessionEpoch)
            }
            throw exception
        } finally {
            abortBrowserController(controller)
        }
    }
}

internal fun TenantRole.wireName(): String = contractWireName()

internal fun AdminUserStatus.wireName(): String = contractWireName()

internal fun AdminAuditTargetType.wireName(): String = contractWireName()

internal fun AdminAuditOutcome.wireName(): String = contractWireName()

private fun buildQuery(base: String, params: List<Pair<String, String>>): String {
    if (params.isEmpty()) return base
    return params.joinToString(separator = "&", prefix = "$base?") { (k, v) ->
        "${encodeSegment(k)}=${encodeSegment(v)}"
    }
}

internal fun encodeSegment(value: String): String = encodeUriComponentNative(value)

internal suspend fun copyTextToClipboard(text: String): Boolean {
    val clipboard = AdminApiGlobalThis.navigator?.clipboard ?: return false
    if (AdminApiReflect.get(clipboard, "writeText") !is AdminApiJsFunction) return false
    return try {
        clipboard.writeText(text).await<JsAny?>()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        false
    }
}

private const val AdminMaxErrorResponseBytes: Int = 65_536
private const val AdminMaxSuccessResponseBytes: Int = 16 * 1024 * 1024

private class AdminUtf8DecodeException(cause: Throwable) : IllegalStateException(cause)

@JsName("globalThis")
private external object AdminApiGlobalThis : JsAny {
    val navigator: AdminNavigatorJs?
    fun fetch(input: String, init: JsAny?): Promise<Response>
}

private external interface AdminNavigatorJs : JsAny {
    val clipboard: AdminClipboardJs?
}

private external interface AdminClipboardJs : JsAny {
    fun writeText(text: String): Promise<JsAny?>
}

@JsName("Object")
private external class AdminApiPlainObject : JsAny

@JsName("Reflect")
private external object AdminApiReflect : JsAny {
    fun get(target: JsAny, propertyKey: String): JsAny?
}

@JsName("Function")
private external class AdminApiJsFunction : JsAny

@JsName("encodeURIComponent")
private external fun encodeUriComponentNative(value: String): String

private external interface AdminFetchInitJs : JsAny {
    var method: String
    var headers: JsAny
    var body: JsAny
    var mode: RequestMode
    var credentials: RequestCredentials
    var redirect: RequestRedirect
    var cache: RequestCache
    var signal: JsAny
}

private external interface AdminTextDecoderOptionsJs : JsAny { var fatal: Boolean }
private external interface AdminTextDecodeOptionsJs : JsAny { var stream: Boolean }

@JsName("TextDecoder")
private external class AdminTextDecoder(label: String, options: AdminTextDecoderOptionsJs) : JsAny {
    fun decode(): String
    fun decode(input: JsAny, options: AdminTextDecodeOptionsJs): String
}

private suspend fun fetchAdminResponse(
    url: String,
    method: String,
    body: String?,
    controller: JsAny,
): Response {
    val headers = Headers()
    headers.set("Accept", "application/json")
    if (body != null) headers.set("Content-Type", "application/json")
    val init = AdminApiPlainObject().unsafeCast<AdminFetchInitJs>().apply {
        this.method = method
        this.headers = headers
        if (body != null) this.body = body.toJsString()
        this.mode = RequestMode.SAME_ORIGIN
        this.credentials = RequestCredentials.SAME_ORIGIN
        this.redirect = RequestRedirect.ERROR
        this.cache = RequestCache.NO_STORE
        this.signal = browserAbortSignal(controller)
    }
    return AdminApiGlobalThis.fetch(url, init).await()
}

private suspend fun readAdminResponseText(
    response: Response,
    maxBytes: Int,
    controller: JsAny,
): String {
    val body = response.body ?: return ""
    if (AdminApiReflect.get(body, "getReader") !is AdminApiJsFunction) {
        val text = response.text().await().toString()
        if (text.length > maxBytes) {
            throw BrowserStreamLimitExceededException(maxBytes, text.length.toLong())
        }
        return text
    }
    val decoderOpts = AdminApiPlainObject().unsafeCast<AdminTextDecoderOptionsJs>().apply { fatal = true }
    val decoder = AdminTextDecoder("utf-8", decoderOpts)
    val streamOpts = AdminApiPlainObject().unsafeCast<AdminTextDecodeOptionsJs>().apply { stream = true }
    val raw = StringBuilder()
    readBoundedBrowserStream(
        stream = body,
        maxBytes = maxBytes,
        abortController = controller,
    ) { chunk, _, _ ->
        try {
            raw.append(decoder.decode(chunk, streamOpts))
        } catch (cause: Throwable) {
            throw AdminUtf8DecodeException(cause)
        }
    }
    try {
        raw.append(decoder.decode())
    } catch (cause: Throwable) {
        throw AdminUtf8DecodeException(cause)
    }
    return raw.toString()
}
