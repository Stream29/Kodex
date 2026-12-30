package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.auth.AgentCliHostLiveness
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.auth.AuthenticatedPrincipal
import io.github.stream29.kodex.auth.BusinessCredential
import io.github.stream29.kodex.auth.CallerIdentity
import io.github.stream29.kodex.auth.classifyCaller
import io.github.stream29.kodex.auth.isValidAuthority
import io.github.stream29.kodex.auth.originsMatch
import io.github.stream29.kodex.auth.verifyBrowserSession
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.businessProtocolError
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.toBusinessRejected
import io.github.stream29.kodex.identity.UserContext
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.routing.RoutingCall
import kotlinx.coroutines.withContext

internal const val BusinessCsrfHeader = BusinessProtocolHeader

internal fun ApplicationCall.hasValidProtocolHeader(protocolVersion: String): Boolean =
    businessProtocolError(protocolVersion, request.headers.getAll(BusinessProtocolHeader)) == null

internal fun ApplicationCall.requireProtocolHeader(protocolVersion: String) {
    if (!hasValidProtocolHeader(protocolVersion)) {
        rejectBusiness(BusinessErrorCode.UPGRADE_REQUIRED)
    }
}

internal inline fun <T> translateAuthRejection(block: () -> T): T = try {
    block()
} catch (failure: AuthRejected) {
    throw failure.toBusinessRejected()
}

internal enum class BusinessCaller { OperatorBearer, OperatorCookie, AgentCli, EnvironmentAgent, Unauthenticated }

/** A Cloud upstream request is never classified by a desktop page's loopback cookie. */
internal class CloudBusinessAuthentication(
    private val protocolVersion: String,
    private val config: CloudBackendServerConfig,
    private val proxies: TrustedProxyAllowlist,
    private val agentCli: AgentCliCredentialRegistry,
    private val resolvePrincipal: suspend (RoutingCall) -> AuthenticatedPrincipal?,
    private val browserUser: suspend (String) -> UserContext?,
    private val tokenUser: suspend (String) -> UserContext?,
    private val isLiveHost: AgentCliHostLiveness,
) : BusinessAuthenticator {
    constructor(
        protocolVersion: String,
        config: CloudBackendServerConfig,
        proxies: TrustedProxyAllowlist,
        database: PostgresDatabase,
        tokens: PostgresAuthTokenStore,
        agentCli: AgentCliCredentialRegistry,
        isLiveHost: AgentCliHostLiveness,
    ) : this(
        protocolVersion, config, proxies, agentCli,
        { it.resolveOptionalSessionPrincipal(database, tokens, agentCli) },
        { id -> withContext(database.ioDispatcher) { tokens.verifyBrowserSession(id)?.user } },
        { id -> withContext(database.ioDispatcher) { tokens.tokenUser(id) } },
        isLiveHost,
    )

    override suspend fun authenticate(call: RoutingCall): CloudBusinessIdentity {
        // Business endpoints require a single header even for reads. CLI has its own version gate.
        call.requireProtocolHeader(protocolVersion)
        return when (val identity = authenticateCaller(call)) {
            is CallerIdentity.OperatorCookie -> CloudBusinessIdentity(BusinessCaller.OperatorCookie, identity.user, identity.credential)
            is CallerIdentity.OperatorBearer -> CloudBusinessIdentity(BusinessCaller.OperatorBearer, identity.user, identity.credential)
            is CallerIdentity.AgentCli -> CloudBusinessIdentity(BusinessCaller.AgentCli, identity.user, identity.credential, identity.host)
            is CallerIdentity.EnvironmentAgent -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
    }

    /** For POST /cli: a scope-bearing AgentCli identity can never be mistaken for an operator. */
    suspend fun authenticateCli(call: RoutingCall): CallerIdentity.Cli =
        when (val identity = authenticateCaller(call)) {
            is CallerIdentity.Cli -> identity
            is CallerIdentity.OperatorCookie, is CallerIdentity.EnvironmentAgent -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }

    suspend fun authenticateCaller(call: RoutingCall): CallerIdentity = translateAuthRejection {
        // This is also the identity reader used by the existing auth facade. It does not fall back
        // when any Authorization header was present, including duplicate/malformed values.
        val principal = resolvePrincipal(call)
            ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        classifyCaller(principal, agentCli, isLiveHost, browserUser, tokenUser) { requireCookieOrigin(call) }
    }

    private fun requireCookieOrigin(call: RoutingCall) {
        val headers = call.request.headers
        if (headers.getAll(HttpHeaders.Host)?.let { it.singleOrNull()?.let(::isValidAuthority) != true } == true) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        val authority = call.businessHttp2Authority()
        if (authority?.let(::isValidAuthority) == false || (authority == null && headers[HttpHeaders.Host] == null)) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        val observed = try {
            resolveObservedOrigin(call, config, proxies, http2Authority = authority).origin
        } catch (_: IllegalArgumentException) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        val expected = if (config.publicBaseUrl.isNullOrBlank()) observed else resolveEffectiveOrigin(call, config, proxies).origin
        val scheme = observed.substringBefore("://")
        val host = headers[HttpHeaders.Host]
        if (!originsMatch(observed, expected) ||
            (host != null && authority != null && !originsMatch("$scheme://$host", "$scheme://$authority"))
        ) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        val supplied = headers.getAll(HttpHeaders.Origin)
        val sameOrigin = supplied?.singleOrNull()?.let { originsMatch(it, expected) } == true
        val allowed = if (call.request.httpMethod == HttpMethod.Post || call.request.httpMethod == HttpMethod.Put) {
            sameOrigin && call.hasValidProtocolHeader(protocolVersion)
        } else {
            if (supplied != null) sameOrigin
            else headers.getAll("Sec-Fetch-Site")?.singleOrNull() == "same-origin"
        }
        if (!allowed) rejectBusiness(BusinessErrorCode.FORBIDDEN)
    }
}

internal class CloudBusinessIdentity(
    val caller: BusinessCaller,
    val user: UserContext,
    val credential: BusinessCredential? = null,
    val host: AgentCliHostKey? = null,
) {
    suspend fun recheckProcessCredential() {
        if (caller == BusinessCaller.AgentCli && credential?.verify() != true) {
            rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        }
    }
}
