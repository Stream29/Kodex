@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.adminbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.admin.contract.AdminActiveTurnRecord
import io.github.stream29.kodex.admin.contract.AdminAuditActions
import io.github.stream29.kodex.admin.contract.AdminAuditOutcome
import io.github.stream29.kodex.admin.contract.AdminAuditTargetType
import io.github.stream29.kodex.admin.contract.AdminChangeRoleRequest
import io.github.stream29.kodex.admin.contract.AdminCreateInvitationRequest
import io.github.stream29.kodex.admin.contract.AdminCreateTenantMode
import io.github.stream29.kodex.admin.contract.AdminCreateTenantRequest
import io.github.stream29.kodex.admin.contract.AdminCreateTenantResponse
import io.github.stream29.kodex.admin.contract.AdminDeleteUserRequest
import io.github.stream29.kodex.admin.contract.AdminErrorCode
import io.github.stream29.kodex.admin.contract.AdminErrorResponse
import io.github.stream29.kodex.admin.contract.AdminHealthResponse
import io.github.stream29.kodex.admin.contract.AdminIssuedInvitation
import io.github.stream29.kodex.admin.contract.AdminLoginRequest
import io.github.stream29.kodex.admin.contract.AdminReadyResponse
import io.github.stream29.kodex.admin.contract.AdminRenameTenantRequest
import io.github.stream29.kodex.admin.contract.AdminResetPasswordRequest
import io.github.stream29.kodex.admin.contract.AdminRevokeResponse
import io.github.stream29.kodex.admin.contract.AdminRoutes
import io.github.stream29.kodex.admin.contract.AdminRuntimeOverview
import io.github.stream29.kodex.admin.contract.AdminSessionStatus
import io.github.stream29.kodex.admin.contract.AdminSystemStatus
import io.github.stream29.kodex.admin.contract.AdminUpdateSystemPolicyRequest
import io.github.stream29.kodex.admin.contract.AdminUserStatus
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.app.backend.persistence.AdminAuditContext
import io.github.stream29.kodex.app.backend.persistence.AdminOperationException
import io.github.stream29.kodex.app.backend.persistence.PostgresAdminStore
import io.github.stream29.kodex.app.backend.persistence.RedisEnvironmentOwnerDirectory
import io.github.stream29.kodex.app.backend.persistence.RedisIpAttemptLimiter
import io.github.stream29.kodex.app.backend.persistence.readClusterInstanceHeartbeats
import io.github.stream29.kodex.auth.AdminPasswordHash
import io.github.stream29.kodex.auth.TrustedProxyAllowlist
import io.github.stream29.kodex.auth.parseIpLiteralBytesOrNull
import io.github.stream29.kodex.auth.randomUrlSafeToken
import io.github.stream29.kodex.auth.sha256Hex
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.validUserId
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.normalizeDisplayName
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.isHandled
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.io.File
import java.util.UUID
import java.util.zip.GZIPInputStream
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val routesLogger = KotlinLogging.logger {}
private val StrictCreateTenantJson: Json = Json(AdminWireJson) {
    ignoreUnknownKeys = false
}

internal class AdminBackendDependencies(
    val config: AdminBackendConfig,
    val trustedProxies: TrustedProxyAllowlist,
    val database: PostgresDatabase,
    val redis: SharedRedisClient,
    val turnStore: TurnStore,
    val adminStore: PostgresAdminStore,
    val sessionStore: RedisAdminSessionStore,
    val loginLimiter: RedisIpAttemptLimiter,
    val owners: RedisEnvironmentOwnerDirectory,
    val revokeUser: (UserId) -> Unit,
    val revokeAll: () -> Unit,
    val checkPostgresReady: suspend () -> Boolean,
    val checkRedisReady: suspend () -> Boolean,
) {
    val hashPermits = Semaphore(4)
}

internal fun Application.installAdminRoutes(deps: AdminBackendDependencies) {
    routing {
        get(AdminRoutes.Healthz) {
            call.respondNoStore(HttpStatusCode.OK, AdminHealthResponse("ok", AdminBackendBuildInfo.version))
        }
        get(AdminRoutes.Readyz) {
            val pg = runCatching { deps.checkPostgresReady() }.getOrDefault(false)
            val rd = runCatching { deps.checkRedisReady() }.getOrDefault(false)
            val status = if (pg && rd) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
            call.respondNoStore(
                status,
                AdminReadyResponse(if (pg && rd) "ready" else "not_ready", AdminBackendBuildInfo.version, pg, rd),
            )
        }

        route(AdminRoutes.ApiPrefix) {
            install(createRouteScopedPlugin("AdminApiOriginGuard") {
                onCall { call ->
                    if (call.isHandled) return@onCall
                    val method = call.request.httpMethod
                    if (method != HttpMethod.Get && method != HttpMethod.Head && method != HttpMethod.Options) {
                        call.ensureAllowedOrigin(deps.config, deps.trustedProxies)
                    }
                }
            })

            // Public session status and login endpoints.
            get("/auth/session") {
                val secure = resolveAdminOrigin(call, deps.config, deps.trustedProxies).isSecure
                val status = deps.sessionStore.lookup(call.readAdminSessionCookie(secure))
                call.respondNoStore(HttpStatusCode.OK, status)
            }

            post("/auth/login") {
                val secure = resolveAdminOrigin(call, deps.config, deps.trustedProxies).isSecure
                val rateKey = adminClientIp(call, deps.trustedProxies)
                val sourceIp = auditSourceIp(call, deps.trustedProxies)
                if (!deps.loginLimiter.tryAcquire(rateKey)) {
                    recordAuditSafe(deps, sourceIp, AdminAuditActions.LoginRateLimited, AdminAuditTargetType.AdminSession, "login", AdminAuditOutcome.Rejected)
                    call.respondNoStore(
                        HttpStatusCode.TooManyRequests,
                        AdminErrorResponse(AdminErrorCode.RateLimited, "Too many login attempts. Try again later.", call.callId),
                    )
                    return@post
                }
                val request = call.receive<AdminLoginRequest>()
                if (!verifyAdminTokenConstantTime(request.token.trim(), deps.config.adminToken)) {
                    recordAuditSafe(deps, sourceIp, AdminAuditActions.LoginFailed, AdminAuditTargetType.AdminSession, "login", AdminAuditOutcome.Rejected)
                    call.respondNoStore(
                        HttpStatusCode.Unauthorized,
                        AdminErrorResponse(AdminErrorCode.InvalidCredentials, "Invalid admin credentials.", call.callId),
                    )
                    return@post
                }
                val (sessionId, status) = deps.sessionStore.create()
                call.writeAdminSessionCookie(sessionId, deps.config.sessionTtlSeconds.toInt(), secure)
                recordAuditSafe(deps, sourceIp, AdminAuditActions.LoginSucceeded, AdminAuditTargetType.AdminSession, "login", AdminAuditOutcome.Succeeded)
                call.respondNoStore(HttpStatusCode.OK, status)
            }

            // Authenticated admin API routes (scoped strictly inside AdminRoutes.ApiPrefix).
            install(createRouteScopedPlugin("AdminApiSessionGuard") {
                onCall { call ->
                    if (call.isHandled) return@onCall
                    val path = call.request.path()
                    if (path == AdminRoutes.AuthSession || path == AdminRoutes.AuthLogin) return@onCall
                    val secure = resolveAdminOrigin(call, deps.config, deps.trustedProxies).isSecure
                    val status = deps.sessionStore.lookup(call.readAdminSessionCookie(secure))
                    if (!status.authenticated) {
                        call.respondNoStore(
                            HttpStatusCode.Unauthorized,
                            AdminErrorResponse(AdminErrorCode.Unauthenticated, "Admin session required.", call.callId),
                        )
                    }
                }
            })

            route("") {

                post("/auth/logout") {
                    val secure = resolveAdminOrigin(call, deps.config, deps.trustedProxies).isSecure
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    deps.sessionStore.delete(call.readAdminSessionCookie(secure))
                    call.clearAdminSessionCookie(secure)
                    recordAuditSafe(deps, sourceIp, AdminAuditActions.Logout, AdminAuditTargetType.AdminSession, "logout", AdminAuditOutcome.Succeeded)
                    call.respondNoStore(HttpStatusCode.OK, AdminSessionStatus(authenticated = false))
                }

                // --- Tenant Governance ---
                get("/tenants") {
                    val (limit, offset) = call.pageParams()
                    val query = call.request.queryParameters["q"]
                    val includeDeleting = call.request.queryParameters["includeDeleting"]?.toBooleanStrictOrNull() ?: true
                    call.respondNoStore(HttpStatusCode.OK, deps.adminStore.listTenants(query, includeDeleting, limit, offset))
                }

                get("/tenants/{tenantId}") {
                    val tenantId = call.requireTenantId("tenantId") ?: return@get
                    val detail = deps.adminStore.getTenantDetail(tenantId)
                        ?: return@get call.respondNotFound("Tenant not found.")
                    call.respondNoStore(HttpStatusCode.OK, detail)
                }

                post("/tenants") {
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    val request = try {
                        StrictCreateTenantJson.decodeFromString(
                            AdminCreateTenantRequest.serializer(),
                            call.receiveText(),
                        )
                    } catch (_: SerializationException) {
                        return@post call.respondInvalid("Invalid create tenant request body.")
                    } catch (_: IllegalArgumentException) {
                        return@post call.respondInvalid("Invalid create tenant request body.")
                    }
                    if (request.name.isBlank() || '\u0000' in request.name) {
                        return@post call.respondInvalid("Tenant name must not be blank.")
                    }
                    when (val mode = request.mode) {
                        is AdminCreateTenantMode.DirectOwner -> {
                            val canonicalUsername = (parseLoginIdentity(mode.username) as? LoginIdentity.Username)?.value
                                ?: return@post call.respondInvalid(
                                    "Username must be 1-64 lowercase ASCII characters ([a-z0-9][a-z0-9._-]{0,63}) and not a UUID.",
                                )
                            val normalizedDisplay = normalizeDisplayName(mode.displayName)
                                ?: return@post call.respondInvalid(
                                    "Display name must not be empty or contain control characters.",
                                )
                            val password = mode.password.toCharArray()
                            val hash = try {
                                if (!AdminPasswordHash.isValidNewPassword(password)) {
                                    return@post call.respondInvalid("Password must be 12-1024 characters and not blank.")
                                }
                                if (!deps.hashPermits.tryAcquire()) {
                                    return@post call.respondNoStore(
                                        HttpStatusCode.ServiceUnavailable,
                                        AdminErrorResponse(AdminErrorCode.InternalError, "Password hasher is busy; retry shortly.", call.callId),
                                    )
                                }
                                try {
                                    withContext(Dispatchers.Default) { AdminPasswordHash.hash(password) }
                                } finally {
                                    deps.hashPermits.release()
                                }
                            } finally {
                                password.fill('\u0000')
                            }
                            val summary = deps.adminStore.createTenantWithDirectOwner(
                                tenantName = request.name,
                                ownerUsername = canonicalUsername,
                                ownerDisplayName = normalizedDisplay,
                                passwordHash = hash,
                                sourceIp = sourceIp,
                            )
                            call.respondNoStore(
                                HttpStatusCode.Created,
                                AdminCreateTenantResponse(summary, ownerUserId = summary.ownerUserId),
                            )
                        }

                        is AdminCreateTenantMode.OwnerInvite -> {
                            if (mode.expiresInHours !in 1..720) {
                                return@post call.respondInvalid("expiresInHours must be in 1..720.")
                            }
                            val inviteId = UUID.randomUUID().toString()
                            val rawToken = randomUrlSafeToken(32)
                            val (summary, invite) = deps.adminStore.createTenantWithOwnerInvite(
                                tenantName = request.name,
                                inviteId = inviteId,
                                expiresInHours = mode.expiresInHours,
                                tokenHash = sha256Hex(rawToken),
                                sourceIp = sourceIp,
                            )
                            call.respondNoStore(
                                HttpStatusCode.Created,
                                AdminCreateTenantResponse(
                                    tenant = summary,
                                    issuedInvitation = AdminIssuedInvitation(invite, rawToken, "/invite#token=$rawToken"),
                                ),
                            )
                        }
                    }
                }

                patch("/tenants/{tenantId}") {
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    val tenantId = call.requireTenantId("tenantId") ?: return@patch
                    val request = call.receive<AdminRenameTenantRequest>()
                    if (request.name.isBlank() || '\u0000' in request.name) {
                        return@patch call.respondInvalid("Tenant name must not be blank.")
                    }
                    call.respondNoStore(HttpStatusCode.OK, deps.adminStore.renameTenant(tenantId, request.name, sourceIp))
                }

                post("/tenants/{tenantId}/invitations") {
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    val tenantId = call.requireTenantId("tenantId") ?: return@post
                    val request = call.receive<AdminCreateInvitationRequest>()
                    if (request.expiresInHours !in 1..720) {
                        return@post call.respondInvalid("expiresInHours must be in 1..720.")
                    }
                    val inviteId = UUID.randomUUID().toString()
                    val rawToken = randomUrlSafeToken(32)
                    val invite = deps.adminStore.createInvitation(
                        tenantId = tenantId,
                        role = request.role,
                        inviteId = inviteId,
                        expiresInHours = request.expiresInHours,
                        tokenHash = sha256Hex(rawToken),
                        sourceIp = sourceIp,
                    )
                    call.respondNoStore(
                        HttpStatusCode.Created,
                        AdminIssuedInvitation(invite, rawToken, "/invite#token=$rawToken"),
                    )
                }

                post("/tenants/{tenantId}/invitations/{inviteId}/revoke") {
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    val tenantId = call.requireTenantId("tenantId") ?: return@post
                    val inviteId = call.parameters["inviteId"]?.trim()?.takeIf(String::isNotEmpty)
                        ?: return@post call.respondInvalid("inviteId is required.")
                    val revoked = deps.adminStore.revokeInvitation(tenantId, inviteId, sourceIp)
                    call.respondNoStore(HttpStatusCode.OK, AdminRevokeResponse(revoked, inviteId, if (revoked) 1L else 0L))
                }

                delete("/tenants/{tenantId}") {
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    val tenantId = call.requireTenantId("tenantId") ?: return@delete
                    val result = deps.adminStore.beginTenantDeletion(tenantId, sourceIp)
                    // Post-commit broadcasts across API/Worker replicas.
                    for (userId in result.affectedUserIds) deps.revokeUser(userId)
                    deps.revokeAll()
                    for (envId in result.revokedEnvironmentIds) {
                        runCatching { deps.owners.signal(deps.owners.takeover(envId)) }
                    }
                    if (result.revokedEnvironmentIds.isNotEmpty()) {
                        runCatching { deps.owners.signal(deps.owners.changes) }
                    }
                    call.respondNoStore(HttpStatusCode.Accepted, result.response)
                }

                // --- User Governance ---
                get("/users") {
                    val (limit, offset) = call.pageParams()
                    val tenantId = when (val parsed = call.optionalTenantIdQuery("tenantId")) {
                        OptionalQueryId.Absent -> null
                        is OptionalQueryId.Present -> parsed.value
                        OptionalQueryId.Invalid -> return@get
                    }
                    val role = call.request.queryParameters["role"]?.let(::parseTenantRoleOrNull)
                    val status = call.request.queryParameters["status"]?.let(::parseUserStatusOrNull)
                    val query = call.request.queryParameters["q"]
                    call.respondNoStore(HttpStatusCode.OK, deps.adminStore.listUsers(tenantId, role, status, query, limit, offset))
                }

                get("/users/{userId}") {
                    val userId = call.requireUserId("userId") ?: return@get
                    val detail = deps.adminStore.getUserDetail(userId)
                        ?: return@get call.respondNotFound("User not found.")
                    call.respondNoStore(HttpStatusCode.OK, detail)
                }

                post("/users/{userId}/reset-password") {
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    val userId = call.requireUserId("userId") ?: return@post
                    val request = call.receive<AdminResetPasswordRequest>()
                    val password = request.newPassword.toCharArray()
                    val hash = try {
                        if (!AdminPasswordHash.isValidNewPassword(password)) {
                            return@post call.respondInvalid("Password must be 12-1024 characters and not blank.")
                        }
                        if (!deps.hashPermits.tryAcquire()) {
                            return@post call.respondNoStore(
                                HttpStatusCode.ServiceUnavailable,
                                AdminErrorResponse(AdminErrorCode.InternalError, "Password hasher is busy; retry shortly.", call.callId),
                            )
                        }
                        try {
                            withContext(Dispatchers.Default) { AdminPasswordHash.hash(password) }
                        } finally {
                            deps.hashPermits.release()
                        }
                    } finally {
                        password.fill('\u0000')
                    }
                    val revokedSessions = deps.adminStore.resetUserPassword(userId, hash, sourceIp)
                    deps.revokeUser(userId)
                    call.respondNoStore(HttpStatusCode.OK, AdminRevokeResponse(true, userId.value, revokedSessions))
                }

                post("/users/{userId}/logout-all") {
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    val userId = call.requireUserId("userId") ?: return@post
                    val revoked = deps.adminStore.logoutAllUserSessions(userId, sourceIp)
                    deps.revokeUser(userId)
                    call.respondNoStore(HttpStatusCode.OK, AdminRevokeResponse(true, userId.value, revoked))
                }

                post("/users/{userId}/role") {
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    val userId = call.requireUserId("userId") ?: return@post
                    val request = call.receive<AdminChangeRoleRequest>()
                    val result = deps.adminStore.changeUserRole(
                        userId = userId,
                        nextRole = request.role,
                        replaceExistingOwner = request.replaceExistingOwner,
                        confirmWithoutOwner = request.confirmWithoutOwner,
                        sourceIp = sourceIp,
                    )
                    deps.revokeUser(userId)
                    result.demotedOwnerId?.let(deps.revokeUser)
                    call.respondNoStore(HttpStatusCode.OK, result.user)
                }

                delete("/users/{userId}") {
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    val userId = call.requireUserId("userId") ?: return@delete
                    val confirmWithoutOwner = call.request.queryParameters["confirmWithoutOwner"]?.toBooleanStrictOrNull()
                        ?: runCatching { call.receive<AdminDeleteUserRequest>().confirmWithoutOwner }.getOrDefault(false)
                    val result = deps.adminStore.beginUserDeletion(userId, confirmWithoutOwner, sourceIp)
                    deps.revokeUser(userId)
                    deps.revokeAll()
                    call.respondNoStore(HttpStatusCode.Accepted, result.response)
                }

                // --- Runtime & Environments ---
                get("/runtime/overview") {
                    val pgHealthy = runCatching { deps.checkPostgresReady() }.getOrDefault(false)
                    val redisHealthy = runCatching { deps.checkRedisReady() }.getOrDefault(false)
                    val instances = if (redisHealthy) runCatching { readClusterInstanceHeartbeats(deps.redis) }.getOrDefault(emptyList()) else emptyList()
                    val activeTurnCount = if (redisHealthy) runCatching { deps.turnStore.listActiveAgents(null).size.toLong() }.getOrDefault(0L) else 0L
                    val counts = if (pgHealthy) runCatching { deps.adminStore.readSystemCounts() }.getOrNull() else null
                    val onlineEnvs = if (pgHealthy && redisHealthy) {
                        val activeEnvIds = deps.adminStore.listEnvironments(null, null, includeRevoked = false, limit = 500, offset = 0)
                            .items.map { it.first.environmentId }
                        runCatching { deps.owners.snapshot(activeEnvIds).size.toLong() }.getOrDefault(0L)
                    } else 0L
                    call.respondNoStore(
                        HttpStatusCode.OK,
                        AdminRuntimeOverview(
                            postgresHealthy = pgHealthy,
                            redisHealthy = redisHealthy,
                            schemaVersion = counts?.schemaVersion,
                            instances = instances,
                            totalSseStreams = instances.sumOf { it.sseStreams.toLong() },
                            activeTurnCount = activeTurnCount,
                            onlineEnvironmentCount = onlineEnvs,
                            totalEnvironmentCount = counts?.totalEnvironmentCount ?: 0L,
                            tenantCount = counts?.tenantCount ?: 0L,
                            activeUserCount = counts?.activeUserCount ?: 0L,
                            deletingUserCount = counts?.deletingUserCount ?: 0L,
                            deletingTenantCount = counts?.deletingTenantCount ?: 0L,
                        ),
                    )
                }

                get("/runtime/active-turns") {
                    val agentIds = deps.turnStore.listActiveAgents(null).sortedBy { it.value }
                    val owners = deps.adminStore.lookupAgentOwners(agentIds.mapTo(mutableSetOf()) { it.value })
                    val items = agentIds.map { id ->
                        val state = deps.turnStore.getTurnState(id)
                        val ownership = owners[id.value]
                        when (state) {
                            is TurnState.Active -> AdminActiveTurnRecord(
                                agentId = id.value,
                                tenantId = ownership?.tenantId,
                                ownerUserId = ownership?.ownerUserId,
                                state = state.phase.javaClass.simpleName.lowercase(),
                                leaseId = state.leaseId.value,
                                expiresAt = null,
                            )
                            TurnState.NotActive -> AdminActiveTurnRecord(
                                agentId = id.value,
                                tenantId = ownership?.tenantId,
                                ownerUserId = ownership?.ownerUserId,
                                state = "not_active",
                            )
                        }
                    }
                    call.respondNoStore(HttpStatusCode.OK, items)
                }

                get("/environments") {
                    val (limit, offset) = call.pageParams()
                    val tenantId = when (val parsed = call.optionalTenantIdQuery("tenantId")) {
                        OptionalQueryId.Absent -> null
                        is OptionalQueryId.Present -> parsed.value
                        OptionalQueryId.Invalid -> return@get
                    }
                    val userId = when (val parsed = call.optionalUserIdQuery("userId")) {
                        OptionalQueryId.Absent -> null
                        is OptionalQueryId.Present -> parsed.value
                        OptionalQueryId.Invalid -> return@get
                    }
                    val includeRevoked = call.request.queryParameters["includeRevoked"]?.toBooleanStrictOrNull() ?: true
                    val page = deps.adminStore.listEnvironments(tenantId, userId, includeRevoked, limit, offset)
                    val activeIds = page.items.filter { it.second }.map { it.first.environmentId }
                    val liveOwners = runCatching { deps.owners.snapshot(activeIds) }.getOrDefault(emptyMap())
                    val enriched = page.items.map { (record, _) ->
                        val live = liveOwners[record.environmentId]
                        record.copy(online = live != null && record.revokedAt == null, ownerInstanceId = live?.replicaId)
                    }
                    call.respondNoStore(HttpStatusCode.OK, io.github.stream29.kodex.admin.contract.AdminPage(enriched, page.total, page.limit, page.offset))
                }

                post("/environments/{environmentId}/revoke") {
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    val envId = call.parameters["environmentId"]?.trim()?.takeIf(String::isNotEmpty)?.let(::EnvironmentId)
                        ?: return@post call.respondInvalid("environmentId is required.")
                    val result = deps.adminStore.revokeEnvironmentAdmin(envId, sourceIp)
                    if (result.revoked) {
                        result.ownerUserId?.let(deps.revokeUser)
                        deps.revokeAll()
                        runCatching { deps.owners.signal(deps.owners.takeover(envId)) }
                        runCatching { deps.owners.signal(deps.owners.changes) }
                    }
                    call.respondNoStore(
                        HttpStatusCode.OK,
                        AdminRevokeResponse(result.revoked, envId.value, result.revokedTokenIds.size.toLong()),
                    )
                }

                get("/access/device-tokens") {
                    val (limit, offset) = call.pageParams()
                    val tenantId = when (val parsed = call.optionalTenantIdQuery("tenantId")) {
                        OptionalQueryId.Absent -> null
                        is OptionalQueryId.Present -> parsed.value
                        OptionalQueryId.Invalid -> return@get
                    }
                    val userId = when (val parsed = call.optionalUserIdQuery("userId")) {
                        OptionalQueryId.Absent -> null
                        is OptionalQueryId.Present -> parsed.value
                        OptionalQueryId.Invalid -> return@get
                    }
                    val envId = call.request.queryParameters["environmentId"]?.trim()?.takeIf(String::isNotEmpty)?.let(::EnvironmentId)
                    val role = call.request.queryParameters["role"]?.let(::parseTokenRoleOrNull)
                    val includeRevoked = call.request.queryParameters["includeRevoked"]?.toBooleanStrictOrNull() ?: true
                    call.respondNoStore(HttpStatusCode.OK, deps.adminStore.listDeviceTokens(tenantId, userId, envId, role, includeRevoked, limit, offset))
                }

                post("/access/device-tokens/{tokenId}/revoke") {
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    val tokenId = call.parameters["tokenId"]?.trim()?.takeIf(String::isNotEmpty)
                        ?: return@post call.respondInvalid("tokenId is required.")
                    val result = deps.adminStore.revokeDeviceTokenAdmin(tokenId, sourceIp)
                    if (result.revoked) {
                        result.userId?.let(deps.revokeUser)
                        result.boundEnvironmentId?.let { envId ->
                            deps.revokeAll()
                            runCatching { deps.owners.signal(deps.owners.takeover(envId)) }
                        }
                    }
                    call.respondNoStore(HttpStatusCode.OK, AdminRevokeResponse(result.revoked, tokenId, result.revokedSessionCount))
                }

                get("/access/browser-sessions") {
                    val (limit, offset) = call.pageParams()
                    val tenantId = when (val parsed = call.optionalTenantIdQuery("tenantId")) {
                        OptionalQueryId.Absent -> null
                        is OptionalQueryId.Present -> parsed.value
                        OptionalQueryId.Invalid -> return@get
                    }
                    val userId = when (val parsed = call.optionalUserIdQuery("userId")) {
                        OptionalQueryId.Absent -> null
                        is OptionalQueryId.Present -> parsed.value
                        OptionalQueryId.Invalid -> return@get
                    }
                    val includeRevoked = call.request.queryParameters["includeRevoked"]?.toBooleanStrictOrNull() ?: false
                    call.respondNoStore(HttpStatusCode.OK, deps.adminStore.listBrowserSessions(tenantId, userId, includeRevoked, limit, offset))
                }

                post("/access/browser-sessions/{sessionId}/revoke") {
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    val sessionIdHash = call.parameters["sessionId"]?.trim()?.takeIf(String::isNotEmpty)
                        ?: return@post call.respondInvalid("sessionId is required.")
                    val result = deps.adminStore.revokeBrowserSessionAdmin(sessionIdHash, sourceIp)
                    if (result.revoked) {
                        result.userId?.let(deps.revokeUser)
                    }
                    call.respondNoStore(HttpStatusCode.OK, AdminRevokeResponse(result.revoked, sessionIdHash, if (result.revoked) 1L else 0L))
                }

                // --- System Config & Audit ---
                get("/system/status") {
                    val pgHealthy = runCatching { deps.checkPostgresReady() }.getOrDefault(false)
                    val redisHealthy = runCatching { deps.checkRedisReady() }.getOrDefault(false)
                    val counts = if (pgHealthy) runCatching { deps.adminStore.readSystemCounts() }.getOrNull() else null
                    call.respondNoStore(
                        HttpStatusCode.OK,
                        AdminSystemStatus(
                            version = AdminBackendBuildInfo.version,
                            bindHost = deps.config.host,
                            bindPort = deps.config.port,
                            tlsEnabled = deps.config.tls != null,
                            insecureHttp = deps.config.insecureHttp,
                            trustedProxyCount = deps.config.trustedProxies.size,
                            sessionTtlSeconds = deps.config.sessionTtlSeconds,
                            postgresHealthy = pgHealthy,
                            redisHealthy = redisHealthy,
                            schemaVersion = counts?.schemaVersion,
                            invitationsEnabled = counts?.invitationsEnabled ?: true,
                            tenantCount = counts?.tenantCount ?: 0L,
                            activeUserCount = counts?.activeUserCount ?: 0L,
                            deletingUserCount = counts?.deletingUserCount ?: 0L,
                            activeDeviceTokenCount = counts?.activeDeviceTokenCount ?: 0L,
                            activeSessionCount = counts?.activeSessionCount ?: 0L,
                            pendingInvitationCount = counts?.pendingInvitationCount ?: 0L,
                        ),
                    )
                }

                get("/system/policy") {
                    call.respondNoStore(HttpStatusCode.OK, deps.adminStore.getSystemPolicy())
                }

                put("/system/policy") {
                    val sourceIp = auditSourceIp(call, deps.trustedProxies)
                    val request = call.receive<AdminUpdateSystemPolicyRequest>()
                    call.respondNoStore(HttpStatusCode.OK, deps.adminStore.updateSystemPolicy(request.invitationsEnabled, sourceIp))
                }

                get("/audit-logs") {
                    val (limit, offset) = call.pageParams()
                    val from = call.request.queryParameters["from"]?.let { runCatching { Instant.parse(it) }.getOrNull() }
                    val to = call.request.queryParameters["to"]?.let { runCatching { Instant.parse(it) }.getOrNull() }
                    val action = call.request.queryParameters["action"]
                    val targetType = call.request.queryParameters["targetType"]?.let(::parseAuditTargetTypeOrNull)
                    val targetId = call.request.queryParameters["targetId"]
                    val outcome = call.request.queryParameters["outcome"]?.let(::parseAuditOutcomeOrNull)
                    call.respondNoStore(HttpStatusCode.OK, deps.adminStore.listAuditLogs(from, to, action, targetType, targetId, outcome, limit, offset))
                }
            }
        }

        // Static hosting for `app/admin-web`: external --static-dir overrides embedded static/admin/.
        get("/") {
            call.respondRedirect(AdminRoutes.StaticPrefix + "/", permanent = false)
        }
        get(AdminRoutes.StaticPrefix) {
            call.respondRedirect(AdminRoutes.StaticPrefix + "/", permanent = false)
        }
        get("${AdminRoutes.StaticPrefix}/{tail...}") {
            serveAdminStatic(call, deps.config.staticDir)
        }
    }
}

private suspend fun recordAuditSafe(
    deps: AdminBackendDependencies,
    sourceIp: String,
    action: String,
    targetType: AdminAuditTargetType,
    targetId: String,
    outcome: AdminAuditOutcome,
    detail: Map<String, String> = emptyMap(),
) {
    runCatching {
        deps.adminStore.recordAudit(AdminAuditContext(sourceIp, action, targetType, targetId), outcome, detail)
    }.onFailure { failure ->
        routesLogger.warn(failure) { "Failed to persist admin audit log for action=$action outcome=$outcome" }
    }
}

private suspend fun serveAdminStatic(call: ApplicationCall, externalStaticDir: String?) {
    val tail = call.parameters.getAll("tail")?.joinToString("/")?.trim('/').orEmpty()
    val relative = tail.ifEmpty { "index.html" }
    if (".." in relative || '\u0000' in relative || '\\' in relative) {
        call.respondNoStore(HttpStatusCode.BadRequest, AdminErrorResponse(AdminErrorCode.InvalidRequest, "Invalid asset path."))
        return
    }
    val type = contentTypeFor(relative)
    val cacheControl = "no-cache"
    if (externalStaticDir != null) {
        val root = File(externalStaticDir).canonicalFile
        val plain = File(root, relative).canonicalFile
        val gz = File(root, "$relative.gz").canonicalFile
        if (plain.path.startsWith(root.path + File.separator) && plain.isFile) {
            call.response.header(HttpHeaders.CacheControl, cacheControl)
            call.response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
            call.respondFile(plain)
            return
        }
        if (gz.path.startsWith(root.path + File.separator) && gz.isFile) {
            call.response.header(HttpHeaders.CacheControl, cacheControl)
            call.response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
            if (acceptsGzip(call)) {
                call.response.header(HttpHeaders.ContentEncoding, "gzip")
                call.response.header(HttpHeaders.ContentType, type.toString())
                call.respondFile(gz)
            } else {
                val bytes = gz.inputStream().buffered().use { raw -> GZIPInputStream(raw).use { it.readBytes() } }
                call.respondBytes(bytes, type)
            }
            return
        }
    }
    val cl = AdminBackendBuildInfo::class.java.classLoader
    val resourcePath = "static/admin/$relative"
    val gzStream = cl?.getResourceAsStream("$resourcePath.gz")
    if (gzStream != null) {
        call.response.header(HttpHeaders.CacheControl, cacheControl)
        call.response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
        if (acceptsGzip(call)) {
            val bytes = gzStream.use { it.readBytes() }
            call.response.header(HttpHeaders.ContentEncoding, "gzip")
            call.respondBytes(bytes, type)
        } else {
            val bytes = gzStream.buffered().use { raw -> GZIPInputStream(raw).use { it.readBytes() } }
            call.respondBytes(bytes, type)
        }
        return
    }
    val plainStream = cl?.getResourceAsStream(resourcePath)
    if (plainStream != null) {
        val bytes = plainStream.use { it.readBytes() }
        call.response.header(HttpHeaders.CacheControl, cacheControl)
        call.response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
        call.respondBytes(bytes, type)
        return
    }
    call.respondNoStore(
        HttpStatusCode.NotFound,
        AdminErrorResponse(AdminErrorCode.NotFound, "Admin static asset not found."),
    )
}

private fun acceptsGzip(call: ApplicationCall): Boolean =
    call.request.headers[HttpHeaders.AcceptEncoding]?.contains("gzip", ignoreCase = true) == true

private fun contentTypeFor(path: String): ContentType = when (path.substringAfterLast('.', "").lowercase()) {
    "html" -> ContentType.Text.Html
    "js", "mjs" -> ContentType.Application.JavaScript
    "css" -> ContentType.Text.CSS
    "wasm" -> ContentType("application", "wasm")
    "json", "map" -> ContentType.Application.Json
    "webmanifest" -> ContentType("application", "manifest+json")
    "ttf" -> ContentType("font", "ttf")
    "svg" -> ContentType.Image.SVG
    "png" -> ContentType.Image.PNG
    "txt" -> ContentType.Text.Plain
    else -> ContentType.Application.OctetStream
}

private fun auditSourceIp(call: ApplicationCall, proxies: TrustedProxyAllowlist): String {
    val peer = call.request.local
    val peerAddress = peer.remoteAddress
    val chain = if (proxies.isTrustedPeer(peer)) {
        call.request.headers.getAll("X-Forwarded-For").orEmpty().joinToString(",")
            .takeIf { it.length <= 4096 && it.isNotBlank() }
            ?.split(',')?.map(String::trim).orEmpty()
    } else emptyList()
    val client = chain.takeIf { addresses -> addresses.all { parseIpLiteralBytesOrNull(it) != null } }
        ?.lastOrNull { !proxies.isTrusted(it) } ?: peerAddress
    return client.filterNot { it.isISOControl() }.take(128).ifEmpty { "unknown" }
}

private fun ApplicationCall.pageParams(): Pair<Int, Int> {
    val limit = (request.queryParameters["limit"]?.toIntOrNull() ?: AdminRoutes.DefaultPageLimit)
        .coerceIn(1, AdminRoutes.MaxPageLimit)
    val offset = (request.queryParameters["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
    return limit to offset
}

private sealed interface OptionalQueryId<out T> {
    data object Absent : OptionalQueryId<Nothing>
    data class Present<T>(val value: T) : OptionalQueryId<T>
    data object Invalid : OptionalQueryId<Nothing>
}

private suspend fun ApplicationCall.optionalTenantIdQuery(param: String): OptionalQueryId<TenantId> {
    val raw = request.queryParameters[param] ?: return OptionalQueryId.Absent
    if (raw.isEmpty()) return OptionalQueryId.Absent
    return runCatching { TenantId(raw) }.fold(
        onSuccess = { OptionalQueryId.Present(it) },
        onFailure = {
            respondInvalid("Invalid $param.")
            OptionalQueryId.Invalid
        },
    )
}

private suspend fun ApplicationCall.optionalUserIdQuery(param: String): OptionalQueryId<UserId> {
    val raw = request.queryParameters[param] ?: return OptionalQueryId.Absent
    if (raw.isEmpty()) return OptionalQueryId.Absent
    if (!validUserId(raw)) {
        respondInvalid("Invalid $param.")
        return OptionalQueryId.Invalid
    }
    return OptionalQueryId.Present(UserId(raw))
}

private suspend fun ApplicationCall.requireTenantId(param: String): TenantId? {
    val raw = parameters[param] ?: run {
        respondInvalid("Invalid $param.")
        return null
    }
    return runCatching { TenantId(raw) }.getOrElse {
        respondInvalid("Invalid $param.")
        null
    }
}

private suspend fun ApplicationCall.requireUserId(param: String): UserId? {
    val raw = parameters[param]
    if (raw == null || !validUserId(raw)) {
        respondInvalid("Invalid $param.")
        return null
    }
    return UserId(raw)
}

private suspend fun ApplicationCall.respondNotFound(message: String) =
    respondNoStore(HttpStatusCode.NotFound, AdminErrorResponse(AdminErrorCode.NotFound, message, callId))

private suspend fun ApplicationCall.respondInvalid(message: String) =
    respondNoStore(HttpStatusCode.BadRequest, AdminErrorResponse(AdminErrorCode.InvalidRequest, message, callId))

private fun parseTenantRoleOrNull(raw: String): TenantRole? = when (raw.trim().lowercase()) {
    "owner" -> TenantRole.Owner
    "admin" -> TenantRole.Admin
    "member" -> TenantRole.Member
    else -> null
}

private fun parseUserStatusOrNull(raw: String): AdminUserStatus? = when (raw.trim().lowercase()) {
    "active" -> AdminUserStatus.Active
    "deleting" -> AdminUserStatus.Deleting
    else -> null
}

private fun parseTokenRoleOrNull(raw: String): TokenRole? =
    TokenRole.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }

private fun parseAuditTargetTypeOrNull(raw: String): AdminAuditTargetType? = when (raw.trim().lowercase()) {
    "tenant" -> AdminAuditTargetType.Tenant
    "user" -> AdminAuditTargetType.User
    "invitation" -> AdminAuditTargetType.Invitation
    "environment" -> AdminAuditTargetType.Environment
    "device_token" -> AdminAuditTargetType.DeviceToken
    "browser_session" -> AdminAuditTargetType.BrowserSession
    "policy" -> AdminAuditTargetType.Policy
    "admin_session" -> AdminAuditTargetType.AdminSession
    else -> null
}

private fun parseAuditOutcomeOrNull(raw: String): AdminAuditOutcome? = when (raw.trim().lowercase()) {
    "succeeded" -> AdminAuditOutcome.Succeeded
    "accepted" -> AdminAuditOutcome.Accepted
    "rejected" -> AdminAuditOutcome.Rejected
    "failed" -> AdminAuditOutcome.Failed
    else -> null
}

internal fun AdminOperationException.httpStatus(): HttpStatusCode = when (code) {
    AdminErrorCode.Unauthenticated, AdminErrorCode.InvalidCredentials -> HttpStatusCode.Unauthorized
    AdminErrorCode.RateLimited -> HttpStatusCode.TooManyRequests
    AdminErrorCode.ForbiddenOrigin -> HttpStatusCode.Forbidden
    AdminErrorCode.NotFound -> HttpStatusCode.NotFound
    AdminErrorCode.Conflict, AdminErrorCode.TenantDeleting, AdminErrorCode.UserDeleting,
    AdminErrorCode.OwnerConfirmationRequired, AdminErrorCode.InvitationsDisabled -> HttpStatusCode.Conflict
    AdminErrorCode.InvalidRequest -> HttpStatusCode.BadRequest
    AdminErrorCode.InternalError -> HttpStatusCode.InternalServerError
}
