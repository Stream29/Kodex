package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.app.backend.persistence.AdmissionPresealedException
import io.github.stream29.kodex.app.backend.persistence.BusinessCommandAdmission
import io.github.stream29.kodex.app.backend.persistence.CloudCommandAdmission
import io.github.stream29.kodex.app.backend.persistence.CloudMcpOAuthCallbackPath
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.app.backend.persistence.PostgresOAuthAttemptStore
import io.github.stream29.kodex.app.backend.persistence.RedisIpAttemptLimiter
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.auth.AuthenticatedPrincipal
import io.github.stream29.kodex.auth.BrowserAuthMethod
import io.github.stream29.kodex.auth.EffectiveRequestOrigin
import io.github.stream29.kodex.auth.PasskeyRelyingParty
import io.github.stream29.kodex.auth.TenantInvitationService
import io.github.stream29.kodex.auth.TenantMembershipService
import io.github.stream29.kodex.auth.VerifiedDeviceToken
import io.github.stream29.kodex.auth.isValidAuthority
import io.github.stream29.kodex.auth.originsMatch
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.businessProtocolError
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.EnvironmentCliDownloadPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestPath
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.contract.http.AuthRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.SubjectHeader
import io.github.stream29.kodex.rpc.contract.http.encodeExpectedSubject
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.contract.http.requiresExpectedSubject
import io.github.stream29.kodex.rpc.models.AcceptTenantInvitationRequest
import io.github.stream29.kodex.rpc.models.AuthSession
import io.github.stream29.kodex.rpc.models.EmailCodeResult
import io.github.stream29.kodex.rpc.models.InvitationAcceptance
import io.github.stream29.kodex.rpc.models.InviteEmailCodeRequest
import io.github.stream29.kodex.rpc.models.TenantInvitationPreview
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.application.isHandled
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.Routing
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.util.AttributeKey
import io.ktor.util.toMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The shared client owns the connection and reconnect lifecycle. Keep the PING failure for /readyz. */
internal class CloudRedisReadiness(private val client: SharedRedisClient) {
    suspend fun check(): Boolean {
        val conn = client.connectStrings()
        check(conn.async().ping().awaitRedisCancellable().equals("PONG", ignoreCase = true)) {
            "Redis did not return PONG."
        }
        return true
    }
}

internal suspend fun runReadinessChecks(
    protocolVersion: String? = null,
    isDraining: () -> Boolean,
    timeout: Duration = 2.seconds,
    checkPostgres: suspend () -> Boolean,
    checkRedis: suspend () -> Boolean,
    checkTurnWakeupWorker: (suspend () -> Boolean)?,
): ReadyzResponse = coroutineScope {
    if (isDraining()) return@coroutineScope ReadyzResponse("not_ready", protocolVersion)
    fun probe(component: String, check: suspend () -> Boolean) = async {
        val failure = try {
            when (withTimeoutOrNull(timeout) { check() }) {
                true -> null
                false -> "Probe reported not ready."
                null -> "Readiness probe timed out after $timeout."
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failure.businessDiagnostic()
        }
        if (failure != null) httpRoutesLogger.warn { "Readiness failed for $component: ${failure.singleLineDiagnostic()}" }
        failure == null
    }
    val pg = probe("postgres", checkPostgres)
    val redis = probe("redis", checkRedis)
    val worker = checkTurnWakeupWorker?.let { probe("turn_wakeup_worker", it) }
    val pgOk = pg.await()
    val redisOk = redis.await()
    val workerOk = worker?.await()
    val workerStillReady = checkTurnWakeupWorker?.let { recheck ->
        if (workerOk == true) {
            try {
                withTimeoutOrNull(timeout) { recheck() } == true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        } else {
            workerOk
        }
    }
    val ready = pgOk && redisOk && workerStillReady != false && !isDraining()
    ReadyzResponse(if (ready) "ready" else "not_ready", protocolVersion, pgOk, redisOk, workerStillReady)
}

private val httpRoutesLogger = KotlinLogging.logger {}

internal fun Routing.installCloudHealthRoutes(
    protocolVersion: String,
    backendInstanceId: () -> String,
    checkPostgresReady: suspend () -> Boolean,
    checkRedisReady: suspend () -> Boolean,
    checkTurnWakeupWorkerReady: (suspend () -> Boolean)?,
    isDraining: () -> Boolean = { false },
    readinessTimeout: Duration = 2.seconds,
    webRelease: () -> String? = { null },
) {
    route("/healthz") {
        install(NoStoreHeadersPlugin)
        install(PureResponseWritePlugin)
        get {
            call.trackBusinessDisconnect()
            val payload = HealthzResponse(
                status = "ok",
                businessProtocol = protocolVersion,
                backendInstanceId = backendInstanceId(),
            )
            call.respondWithPureWrite(
                routeLabel = "GET /healthz",
                status = HttpStatusCode.OK,
                logger = httpRoutesLogger,
                payload = payload,
            )
        }.markHttpRequestClass(HttpRequestClass.Probe)
    }

    route("/readyz") {
        install(NoStoreHeadersPlugin)
        install(PureResponseWritePlugin)
        get {
            call.trackBusinessDisconnect()
            val payload = runReadinessChecks(
                protocolVersion = protocolVersion,
                isDraining = isDraining,
                timeout = readinessTimeout,
                checkPostgres = checkPostgresReady,
                checkRedis = checkRedisReady,
                checkTurnWakeupWorker = checkTurnWakeupWorkerReady,
            )
            val status = if (payload.ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
            if (payload.ready) {
                webRelease()?.let { release ->
                    call.response.header(KodexWebReleaseHeader, release)
                }
            }
            call.respondWithPureWrite(
                routeLabel = "GET /readyz",
                status = status,
                logger = httpRoutesLogger,
                payload = payload,
            )
        }.markHttpRequestClass(HttpRequestClass.Probe)
    }
}

private val AuthBeforeSuccessWriteKey = AttributeKey<() -> Unit>("kodex.auth.before-success-write")

/**
 * Admits one non-replayable command after protocol, origin, subject, and bounded body checks.
 * Fails with `BackendStopping.beforeOperation()` before touching Redis when the host is stopping,
 * then enforces a single valid, first-seen `X-Kodex-Command-Nonce` (rejecting transparent retries).
 */
internal suspend fun RoutingCall.admitFirstCommand(
    admission: CloudAdmission,
    commandAdmission: BusinessCommandAdmission,
) {
    try {
        admission.ensureAdmission()
    } catch (failure: BackendStopping) {
        throw failure.beforeOperation()
    } catch (_: AdmissionPresealedException) {
        throw AdmissionPresealedException(operationNotStarted = true)
    }
    commandAdmission.requireFirst(request.headers.getAll(BusinessCommandNonceHeader))
}

internal fun <B, R> Route.authEndpoint(
    protocolVersion: String,
    spec: BusinessHttpRoute<Unit, B, R>,
    handleRequest: suspend RoutingCall.(B) -> R,
) = authEndpoint(protocolVersion, spec, prepare = { Unit }) { _, body -> handleRequest(body) }

internal fun <C, B, R> Route.authEndpoint(
    protocolVersion: String,
    spec: BusinessHttpRoute<Unit, B, R>,
    prepare: suspend RoutingCall.() -> C,
    admitCommand: (suspend RoutingCall.() -> Unit)? = null,
    handleRequest: suspend RoutingCall.(C, B) -> R,
) {
    route(spec.pathTemplate, HttpMethod.parse(spec.method.name)) {
        install(NoStoreHeadersPlugin)
        handle {
            call.trackBusinessDisconnect()
            val requestId = call.publicFailure().requestId
            val unknownOnUnexpected = if (spec.recovery == BusinessRecovery.NeverReplay) BusinessEffect.Unknown else null

            var readingBody = false
            var admittingCommand = false
            val (prepared, body) = try {
                translateAuthRejection {
                    // Reject missing, duplicate, or wrong protocol headers before auth or reading the body.
                    call.requireProtocolHeader(protocolVersion)
                    val context = call.prepare()
                    readingBody = true
                    val decoded = call.readBody(spec)
                    readingBody = false
                    if (admitCommand != null) {
                        admittingCommand = true
                        admitCommand(call)
                    }
                    context to decoded
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: StorageHandoff) {
                val effect = if (spec.recovery == BusinessRecovery.RetrySameQuery) null else BusinessEffect.Unknown
                call.respondAuthErrorSafe(
                    spec.id, requestId, BusinessError(BusinessErrorCode.UPGRADE_REQUIRED, requestId, effect),
                )
                return@handle
            } catch (presealed: AdmissionPresealedException) {
                val effect = when {
                    spec.recovery == BusinessRecovery.RetrySameQuery -> null
                    presealed.operationNotStarted -> BusinessEffect.NotApplied
                    else -> unknownOnUnexpected
                }
                call.respondAuthErrorSafe(
                    spec.id, requestId, BusinessError(BusinessErrorCode.UPGRADE_REQUIRED, requestId, effect),
                )
                return@handle
            } catch (failure: BusinessRejected) {
                call.respondAuthRejection(spec.id, requestId, failure)
                return@handle
            } catch (failure: BackendStopping) {
                val effect = if (failure.operationNotStarted) BusinessEffect.NotApplied else unknownOnUnexpected
                call.respondAuthRejection(
                    spec.id, requestId, BusinessRejected(BusinessErrorCode.UNAVAILABLE, effect, cause = failure),
                )
                return@handle
            } catch (failure: Exception) {
                if (readingBody && (call.isDisconnectedRead(failure) || failure.isClosedBusinessTransport())) {
                    httpRoutesLogger.debug(failure.forDiagnosticLog()) {
                        "Auth request read interrupted for ${spec.id} (requestId=$requestId)"
                    }
                    return@handle
                }
                val effect = if (admittingCommand) unknownOnUnexpected else BusinessEffect.NotApplied
                httpRoutesLogger.error(failure.forDiagnosticLog()) {
                    "Auth preflight failed for ${spec.id} (requestId=$requestId, effect=$effect)"
                }
                call.respondAuthErrorSafe(
                    spec.id, requestId, BusinessError(BusinessErrorCode.INTERNAL, requestId, effect),
                )
                return@handle
            }

            val payload = try {
                val result = translateAuthRejection { call.handleRequest(prepared, body) }
                if (spec.successStatus == HttpStatusCode.NoContent.value) null else spec.encodeValue(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: StorageHandoff) {
                val effect = if (spec.recovery == BusinessRecovery.RetrySameQuery) null else BusinessEffect.Unknown
                call.respondAuthErrorSafe(
                    spec.id, requestId, BusinessError(BusinessErrorCode.UPGRADE_REQUIRED, requestId, effect),
                )
                return@handle
            } catch (presealed: AdmissionPresealedException) {
                val effect = when {
                    spec.recovery == BusinessRecovery.RetrySameQuery -> null
                    presealed.operationNotStarted -> BusinessEffect.NotApplied
                    else -> unknownOnUnexpected
                }
                call.respondAuthErrorSafe(
                    spec.id, requestId, BusinessError(BusinessErrorCode.UPGRADE_REQUIRED, requestId, effect),
                )
                return@handle
            } catch (failure: BusinessRejected) {
                call.respondAuthRejection(spec.id, requestId, failure)
                return@handle
            } catch (failure: BackendStopping) {
                val effect = if (failure.operationNotStarted) BusinessEffect.NotApplied else unknownOnUnexpected
                call.respondAuthRejection(
                    spec.id, requestId, BusinessRejected(BusinessErrorCode.UNAVAILABLE, effect, cause = failure),
                )
                return@handle
            } catch (failure: Exception) {
                val code = if (
                    spec == AuthRoutes.lookupTenantInvitation &&
                    failure is PostgresFailure &&
                    failure.kind == PostgresErrorKind.ConnectionException
                ) {
                    httpRoutesLogger.warn(failure.forDiagnosticLog()) {
                        "Auth PG connection failure for ${spec.id} (requestId=$requestId, effect=$unknownOnUnexpected)"
                    }
                    BusinessErrorCode.UNAVAILABLE
                } else {
                    httpRoutesLogger.error(failure.forDiagnosticLog()) {
                        "Auth handler or encoding failed for ${spec.id} (requestId=$requestId, effect=$unknownOnUnexpected)"
                    }
                    BusinessErrorCode.INTERNAL
                }
                call.respondAuthErrorSafe(
                    spec.id, requestId, BusinessError(code, requestId, unknownOnUnexpected),
                )
                return@handle
            }

            val status = HttpStatusCode.fromValue(spec.successStatus)
            try {
                if (payload == null) {
                    call.respond(status)
                } else {
                    if (call.peerClosed()) return@handle
                    call.attributes.getOrNull(AuthBeforeSuccessWriteKey)?.invoke()
                    call.respondText(payload, ContentType.Application.Json, status)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (writeFailure: Exception) {
                if (call.response.isCommitted || call.isDisconnectedWrite(writeFailure) || writeFailure.isClosedBusinessTransport()) {
                    httpRoutesLogger.debug(writeFailure.forDiagnosticLog()) {
                        "Auth response write interrupted for ${spec.id} (requestId=$requestId)"
                    }
                    return@handle
                }
                httpRoutesLogger.error(writeFailure.forDiagnosticLog()) {
                    "Auth response write failed for ${spec.id} (requestId=$requestId, effect=$unknownOnUnexpected)"
                }
                call.respondAuthErrorSafe(
                    spec.id, requestId, BusinessError(BusinessErrorCode.INTERNAL, requestId, unknownOnUnexpected),
                )
            }
        }
    }
}

private suspend fun RoutingCall.respondAuthRejection(operationId: String, requestId: String, failure: BusinessRejected) {
    if (failure.code == BusinessErrorCode.INTERNAL) {
        httpRoutesLogger.error((failure.cause ?: failure).forDiagnosticLog()) {
            "Auth endpoint internal failure for $operationId (requestId=$requestId, effect=${failure.effect})"
        }
    }
    if (response.isCommitted || peerClosed()) return
    val details = failure.retryAfterSeconds?.let { seconds ->
        response.header(HttpHeaders.RetryAfter, seconds.toString())
        buildJsonObject { put("retry_after_seconds", seconds) }
    }
    // Never include a decoder diagnostic, a credential, or a database error in a public rejection.
    respondAuthErrorSafe(operationId, requestId, BusinessError(failure.code, requestId, failure.effect, details))
}

private suspend fun RoutingCall.respondAuthErrorSafe(operationId: String, requestId: String, error: BusinessError) {
    if (response.isCommitted || peerClosed()) return
    try {
        respondText(
            BusinessJson.encode(BusinessError.serializer(), error),
            ContentType.Application.Json,
            HttpStatusCode.fromValue(error.code.status),
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (writeFailure: Exception) {
        if (!response.isCommitted && !isDisconnectedWrite(writeFailure) && !writeFailure.isClosedBusinessTransport()) {
            httpRoutesLogger.error(writeFailure.forDiagnosticLog()) {
                "Auth endpoint could not write error response for $operationId (requestId=$requestId)"
            }
        }
    }
}

private class IssuedBrowserLogin(val sessionId: String, val session: AuthSession)

internal class CloudAuthFacade(
    private val root: Route,
    private val protocolVersion: String,
    val config: CloudBackendServerConfig,
    private val proxies: TrustedProxyAllowlist,
    val database: PostgresDatabase,
    private val tokens: PostgresAuthTokenStore,
    private val registry: AgentCliCredentialRegistry,
    val auth: AuthService,
    private val membership: TenantMembershipService,
    private val backendId: String,
    private val admission: CloudAdmission,
    private val commandAdmission: CloudCommandAdmission,
) {
    suspend fun buildSession(origin: EffectiveRequestOrigin, current: UserContext?, label: String?): AuthSession {
        val passkeyAvailable = PasskeyRelyingParty.from(origin) != null
        if (current == null) return AuthSession(false, protocolVersion, passkeyAvailable = passkeyAvailable)
        val profile = membership.sessionProfile(current)
            ?.takeIf { it.user == current }
            ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        return AuthSession(
            authenticated = true,
            businessProtocol = protocolVersion,
            tokenLabel = label,
            backendInstanceId = backendId,
            passkeyAvailable = passkeyAvailable,
            userId = profile.user.userId,
            username = profile.username,
            email = profile.email,
            displayName = profile.displayName,
            tenantId = profile.user.tenantId,
            tenantName = profile.tenantName,
            role = profile.user.role,
        )
    }

    suspend fun verifyIssuedLogin(origin: EffectiveRequestOrigin, id: String): AuthSession = try {
        val verified = withContext(database.ioDispatcher) { auth.verifyBrowserSession(id) }
            ?: throw IllegalStateException("Committed browser session could not be verified.")
        buildSession(origin, verified.user, verified.token?.label)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (handoff: StorageHandoff) {
        throw handoff
    } catch (failure: Exception) {
        throw BusinessRejected(BusinessErrorCode.INTERNAL, BusinessEffect.Unknown, cause = failure)
    }

    inner class Request(val call: RoutingCall, val origin: EffectiveRequestOrigin, val principal: AuthenticatedPrincipal?) {
        val ip: String get() = clientIpRateLimitKey(call, proxies)
        val user: UserContext get() = principal?.user ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)

        suspend fun session(current: UserContext?, label: String?): AuthSession =
            buildSession(origin, current, label)

        fun applySessionCookie(id: String) {
            val maxAgeSeconds = config.sessionTtlSeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            call.attributes.put(AuthBeforeSuccessWriteKey) {
                call.appendBrowserSessionCookie(id, maxAgeSeconds, origin.isSecure)
            }
        }

        suspend fun finishLogin(id: String): AuthSession {
            val result = verifyIssuedLogin(origin, id)
            applySessionCookie(id)
            return result
        }
    }

    private fun resolveRequestOrigin(call: RoutingCall, requireOrigin: Boolean): EffectiveRequestOrigin {
        if (!config.publicBaseUrl.isNullOrBlank()) return resolveEffectiveOrigin(call, config, proxies)
        val hosts = call.request.headers.getAll(HttpHeaders.Host)
        val authority = call.businessHttp2Authority()
        if (hosts != null && hosts.singleOrNull()?.let(::isValidAuthority) != true) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        if (authority?.let(::isValidAuthority) == false) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        if ((requireOrigin || call.request.headers.getAll(HttpHeaders.Origin) != null) && hosts == null && authority == null) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        val origin = try {
            resolveObservedOrigin(call, config, proxies, http2Authority = authority)
        } catch (_: IllegalArgumentException) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        if (hosts != null && authority != null) {
            val scheme = origin.scheme
            if (!originsMatch("$scheme://${hosts.single()}", "$scheme://$authority")) {
                rejectBusiness(BusinessErrorCode.FORBIDDEN)
            }
        }
        return origin
    }

    suspend fun request(
        call: RoutingCall,
        requireOrigin: Boolean,
        resolveSession: Boolean,
        rejectExplicitAuthorization: Boolean = false,
        rejectAuthenticatedSession: Boolean = false,
    ): Request {
        val origin = resolveRequestOrigin(call, requireOrigin)
        val supplied = call.request.headers.getAll(HttpHeaders.Origin)
        if ((requireOrigin || supplied != null) && supplied?.singleOrNull()?.let { originsMatch(it, origin.origin) } != true) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        val explicit = call.request.headers.getAll(HttpHeaders.Authorization)?.isNotEmpty() == true
        if (rejectExplicitAuthorization && explicit) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        val principal = if (resolveSession || explicit) call.resolveOptionalSessionPrincipal(database, tokens, registry) else null
        if (explicit && principal == null) rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        if (rejectAuthenticatedSession && principal != null) rejectBusiness(BusinessErrorCode.FORBIDDEN)
        if (principal != null && principal.role != TokenRole.FrontendClient) rejectBusiness(BusinessErrorCode.FORBIDDEN)
        return Request(call, origin, principal)
    }

    fun <B, R> endpoint(
        spec: BusinessHttpRoute<Unit, B, R>,
        requireOrigin: Boolean = false,
        rejectExplicitAuthorization: Boolean = false,
        rejectAuthenticatedSession: Boolean = false,
        admitCommand: Boolean = false,
        action: suspend Request.(B) -> R,
    ) {
        require(!admitCommand || spec.recovery == BusinessRecovery.NeverReplay) {
            "Command admission requires a NeverReplay route: ${spec.id}"
        }
        val authenticated = spec in AuthRoutes.authenticated || spec.requiresExpectedSubject
        val resolveSession = authenticated || spec == AuthRoutes.session || rejectAuthenticatedSession
        root.authEndpoint(
            protocolVersion = protocolVersion,
            spec = spec,
            prepare = {
                val context = this@CloudAuthFacade.request(
                    this,
                    requireOrigin = requireOrigin,
                    resolveSession = resolveSession,
                    rejectExplicitAuthorization = rejectExplicitAuthorization,
                    rejectAuthenticatedSession = rejectAuthenticatedSession,
                )
                if (authenticated && context.principal == null) rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                if (authenticated && context.principal?.viaCookie == true && request.headers[HttpHeaders.Origin] == null) {
                    rejectBusiness(BusinessErrorCode.FORBIDDEN)
                }
                if (spec.requiresExpectedSubject) {
                    val expected = request.headers.getAll(SubjectHeader)?.singleOrNull()
                    val subjectUser = context.principal?.user ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                    if (expected != encodeExpectedSubject(backendId, subjectUser.userId, subjectUser.tenantId)) {
                        rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                    }
                }
                context
            },
            admitCommand = if (admitCommand) {
                { admitFirstCommand(admission, commandAdmission) }
            } else {
                null
            },
        ) { context, body ->
            context.action(body)
        }
    }
}

private suspend fun runHostLookupInvitation(
    admission: CloudAdmission,
    invitations: TenantInvitationService,
    ip: String,
    token: String,
): TenantInvitationPreview = admission.runAnonymous(cancelWithCaller = true) {
    invitations.lookup(ip, token)
}

private suspend fun runHostSendInvitationEmailCode(
    admission: CloudAdmission,
    invitations: TenantInvitationService,
    ip: String,
    input: InviteEmailCodeRequest,
): EmailCodeResult = admission.runAnonymous(cancelWithCaller = false) {
    invitations.sendEmailCode(ip, input)
}

private suspend fun runHostAcceptInvitation(
    admission: CloudAdmission,
    facade: CloudAuthFacade,
    tokens: PostgresAuthTokenStore,
    invitations: TenantInvitationService,
    sessionTtlSeconds: Long,
    ip: String,
    origin: EffectiveRequestOrigin,
    input: AcceptTenantInvitationRequest,
): IssuedBrowserLogin? = admission.runAnonymous(cancelWithCaller = false) {
    val accepted = invitations.accept(ip, input) {
        tokens.issueSession(this, BrowserAuthMethod.Password, sessionTtlSeconds)
    } ?: return@runAnonymous null
    IssuedBrowserLogin(accepted.issued, facade.verifyIssuedLogin(origin, accepted.issued))
}

internal fun Routing.installCloudHttpRoutes(
    protocolVersion: String,
    config: CloudBackendServerConfig,
    sharedRedis: SharedRedisClient,
    trustedProxies: TrustedProxyAllowlist,
    database: PostgresDatabase,
    tokenStore: PostgresAuthTokenStore,
    agentCliRegistry: AgentCliCredentialRegistry,
    auth: AuthService,
    membership: TenantMembershipService,
    invitations: TenantInvitationService,
    activeHub: EnvironmentConnectionHub,
    oauthAttempts: PostgresOAuthAttemptStore?,
    onBrowserSessionRevoked: suspend (sessionId: String) -> Unit,
    checkRedisReady: suspend () -> Boolean,
    checkTurnWakeupWorkerReady: (suspend () -> Boolean)?,
    webAssets: CloudWebAssetIndex = CloudWebAssetIndex.load(config),
    isDraining: () -> Boolean = { false },
    admission: CloudAdmission,
    commandAdmission: CloudCommandAdmission,
) {
    // Ktor reuses these route nodes when the handlers are registered. Parent validators
    // run before the nested bearer authentication and only once per HTTP handshake.
    fun limitPublicRoute(path: String, bucket: String, perMinute: Int) {
        val limiter = RedisIpAttemptLimiter(sharedRedis, config.commandAdmissionNamespace, bucket, perMinute, 1.minutes)
        route(path) {
            install(createRouteScopedPlugin("IpLimit-$bucket") {
                onCallValidators { call ->
                    if (!call.isHandled) call.allowIpAttempt(limiter, trustedProxies)
                }
            })
        }
    }
    limitPublicRoute(AgentConnectWebSocketPath, "agent-handshake", 60)
    limitPublicRoute(EnvironmentCliManifestPath, "cli-manifest", 120)
    limitPublicRoute("$EnvironmentCliDownloadPrefix/{asset}", "cli-asset", 30)
    val loginLimiter = RedisIpAttemptLimiter(sharedRedis, config.commandAdmissionNamespace, "token-login", 10, 5.minutes)

    installCloudHealthRoutes(
        protocolVersion = protocolVersion,
        backendInstanceId = { activeHub.channel.backendInstanceId.value },
        checkPostgresReady = {
            database.isReady()
        },
        checkRedisReady = checkRedisReady,
        checkTurnWakeupWorkerReady = checkTurnWakeupWorkerReady,
        isDraining = isDraining,
        webRelease = { webAssets.release },
    )

    val facade = CloudAuthFacade(
        this, protocolVersion, config, trustedProxies, database, tokenStore, agentCliRegistry,
        auth, membership, activeHub.channel.backendInstanceId.value, admission, commandAdmission,
    )
    with(facade) {
        endpoint(AuthRoutes.session) {
            webAssets.release?.let { release ->
                call.response.header(KodexWebReleaseHeader, release)
            }
            config.publicStaticBaseUrl?.let { call.response.header(KodexStaticOriginHeader, it) }
            session(principal?.user, principal?.label)
        }
        installCloudPasswordRoutes()
        installCloudPasskeyRoutes(sharedRedis)
        installCloudDeviceAuthApi()
        endpoint(AuthRoutes.loginToken) { input ->
            if (!loginLimiter.tryAcquire(ip)) rejectBusiness(BusinessErrorCode.RATE_LIMITED)
            val token = input.token.trim()
            if (agentCliRegistry.isCliToken(token)) rejectBusiness(BusinessErrorCode.FORBIDDEN)
            val id = withContext(database.ioDispatcher) {
                val verified = auth.verifyDeviceToken(token) ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                if (verified !is VerifiedDeviceToken.Personal) rejectBusiness(BusinessErrorCode.FORBIDDEN)
                tokenStore.createBrowserSession(verified, config.sessionTtlSeconds)
            }
            finishLogin(id)
        }
        endpoint(AuthRoutes.logout) {
            val sessionId = call.sessions.get<CloudSessionCookie>()?.sessionId?.trim()
            if (!sessionId.isNullOrEmpty()) {
                withContext(database.ioDispatcher) { auth.revokeBrowserSession(sessionId) }
                onBrowserSessionRevoked(sessionId)
            }
            call.appendBrowserSessionCookie(value = "", maxAgeSeconds = 0, secure = origin.isSecure)
        }
        endpoint(AuthRoutes.lookupTenantInvitation, requireOrigin = true) { input ->
            val requestIp = ip
            val token = input.token
            call.withClientDisconnectCancellation {
                runHostLookupInvitation(admission, invitations, requestIp, token)
            }
        }
        endpoint(
            AuthRoutes.sendInvitationEmailCode,
            requireOrigin = true,
            rejectExplicitAuthorization = true,
            rejectAuthenticatedSession = true,
            admitCommand = true,
        ) { input ->
            val requestIp = ip
            call.withClientDisconnectCancellation {
                runHostSendInvitationEmailCode(admission, invitations, requestIp, input)
            }
        }
        endpoint(
            AuthRoutes.acceptTenantInvitation,
            requireOrigin = true,
            rejectExplicitAuthorization = true,
            rejectAuthenticatedSession = true,
            admitCommand = true,
        ) { input ->
            val requestIp = ip
            val requestOrigin = origin
            val issued = call.withClientDisconnectCancellation {
                runHostAcceptInvitation(
                    admission, facade, tokenStore, invitations, config.sessionTtlSeconds,
                    requestIp, requestOrigin, input,
                )
            }
            if (issued == null) {
                InvitationAcceptance()
            } else {
                applySessionCookie(issued.sessionId)
                InvitationAcceptance(issued.session)
            }
        }
    }

    installCloudDeviceApproval(facade)

    if (oauthAttempts != null) {
        route(CloudMcpOAuthCallbackPath) {
            install(NoStoreHeadersPlugin)
            get {
                call.response.header("Referrer-Policy", "no-referrer")
                val accepted = try {
                    oauthAttempts.handleCallback(call.request.queryParameters.toMap())
                } catch (_: StorageHandoff) {
                    call.respondText(
                        text = OAuthCallbackUpgradeRequiredHtml,
                        contentType = ContentType.Text.Html.withParameter("charset", "utf-8"),
                        status = HttpStatusCode.UpgradeRequired,
                    )
                    return@get
                }
                val html = if (accepted) OAuthCallbackSuccessHtml else OAuthCallbackRejectedHtml
                val status = if (accepted) HttpStatusCode.OK else HttpStatusCode.BadRequest
                call.respondText(
                    text = html,
                    contentType = ContentType.Text.Html.withParameter("charset", "utf-8"),
                    status = status,
                )
            }
        }
    }
}

internal fun Routing.installCloudStaticWebRoutes(
    config: CloudBackendServerConfig,
    protocolVersion: String,
    webAssets: CloudWebAssetIndex = CloudWebAssetIndex.load(config),
) {
    // Never fall back unmatched /api or /api/* routes or methods to SPA index.html.
    route("/api/{...}") {
        install(NoStoreHeadersPlugin)
        handle {
            val error = businessProtocolError(protocolVersion, call.request.headers.getAll(BusinessProtocolHeader))
            if (error == null) {
                call.respond(HttpStatusCode.NotFound)
            } else {
                call.respondText(
                    BusinessJson.encode(BusinessError.serializer(), BusinessError(error, call.publicFailure().requestId)),
                    ContentType.Application.Json,
                    HttpStatusCode.fromValue(error.status),
                )
            }
        }
    }
    installCloudWebAssetsRoutes(webAssets, config.publicStaticBaseUrl)
}

private val OAuthCallbackUpgradeRequiredHtml: String = """
    <!doctype html>
    <html lang="en">
    <head><meta charset="utf-8"><title>Upgrade Required</title></head>
    <body>
    <h1>Upgrade required</h1>
    <p>This backend instance is upgrading. Please retry shortly.</p>
    </body>
    </html>
""".trimIndent()

private val OAuthCallbackSuccessHtml: String = """
    <!doctype html>
    <html lang="en">
    <head><meta charset="utf-8"><title>Kodex Authorization Complete</title></head>
    <body>
    <h1>Authorization received</h1>
    <p>You may close this window and return to Kodex.</p>
    </body>
    </html>
""".trimIndent()

private val OAuthCallbackRejectedHtml: String = """
    <!doctype html>
    <html lang="en">
    <head><meta charset="utf-8"><title>Kodex Authorization Rejected</title></head>
    <body>
    <h1>Authorization callback rejected</h1>
    <p>This authorization link is invalid, expired, or has already been used.</p>
    </body>
    </html>
""".trimIndent()
